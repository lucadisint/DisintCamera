#include <jni.h>
#include <android/bitmap.h>
#include <android/log.h>
#include <algorithm>
#include <cmath>
#include <cstdint>
#include <cstring>
#include <thread>
#include <vector>
#include "pro_color_grade.h"

#define TAG "DisintHDR"
#define LOGI(...) __android_log_print(ANDROID_LOG_INFO, TAG, __VA_ARGS__)
#define LOGE(...) __android_log_print(ANDROID_LOG_ERROR, TAG, __VA_ARGS__)

namespace {

inline float clampf(float v, float lo, float hi) {
    return v < lo ? lo : (v > hi ? hi : v);
}

inline uint8_t clampU8(float v) {
    int i = static_cast<int>(v + 0.5f);
    return static_cast<uint8_t>(i < 0 ? 0 : (i > 255 ? 255 : i));
}

template <typename Fn>
void parallelFor(int count, Fn fn) {
    int nThreads = std::max(1, std::min(6, static_cast<int>(std::thread::hardware_concurrency())));
    if (nThreads <= 1 || count < 64) {
        fn(0, count);
        return;
    }
    std::vector<std::thread> threads;
    threads.reserve(nThreads);
    int chunk = (count + nThreads - 1) / nThreads;
    for (int t = 0; t < nThreads; ++t) {
        int s = t * chunk;
        int e = std::min(count, s + chunk);
        if (s < e) {
            threads.emplace_back(fn, s, e);
        }
    }
    for (auto &th : threads) th.join();
}

struct Frame {
    int w = 0;
    int h = 0;
    std::vector<uint8_t> rgb; // w * h * 3
    std::vector<uint8_t> lum; // w * h (Y plane)
};

struct HdrSession {
    int w = 0;
    int h = 0;
    std::vector<Frame> frames;
};

// ---------------- MTB ALIGNMENT (Greg Ward, Multi-Scale Pyramid) ----------------

std::vector<uint8_t> downsampleGray2x(const std::vector<uint8_t> &src, int w, int h, int &ow, int &oh) {
    ow = std::max(1, w / 2);
    oh = std::max(1, h / 2);
    std::vector<uint8_t> dst(static_cast<size_t>(ow) * oh);
    for (int y = 0; y < oh; ++y) {
        int sy = y * 2;
        int sy1 = std::min(sy + 1, h - 1);
        for (int x = 0; x < ow; ++x) {
            int sx = x * 2;
            int sx1 = std::min(sx + 1, w - 1);
            int sum = src[sy * w + sx] + src[sy * w + sx1] +
                      src[sy1 * w + sx] + src[sy1 * w + sx1];
            dst[y * ow + x] = static_cast<uint8_t>(sum >> 2);
        }
    }
    return dst;
}

uint8_t computeMedian(const std::vector<uint8_t> &gray) {
    uint32_t hist[256] = {0};
    for (uint8_t v : gray) hist[v]++;
    size_t half = gray.size() / 2;
    size_t acc = 0;
    for (int i = 0; i < 256; ++i) {
        acc += hist[i];
        if (acc >= half) return static_cast<uint8_t>(i);
    }
    return 128;
}

void buildMtbAndMask(const std::vector<uint8_t> &gray, std::vector<uint8_t> &mtb, std::vector<uint8_t> &excl) {
    uint8_t med = computeMedian(gray);
    int lo = std::max(0, static_cast<int>(med) - 4);
    int hi = std::min(255, static_cast<int>(med) + 4);
    mtb.resize(gray.size());
    excl.resize(gray.size());
    for (size_t i = 0; i < gray.size(); ++i) {
        uint8_t v = gray[i];
        mtb[i] = (v > med) ? 1 : 0;
        excl[i] = (v < lo || v > hi) ? 1 : 0;
    }
}

// ---------------- GOOGLE HDR+ STYLE 2-STAGE ALIGNMENT (7-LEVEL GLOBAL +-384px + 8x6 TILE WARP) ----------------

bool alignFrameTwoStage(const Frame &ref, Frame &tgt) {
    int w = ref.w, h = ref.h;
    constexpr int LEVELS = 7; // 4000 -> 2000 -> 1000 -> 500 -> 250 -> 125 -> 62 px
    std::vector<std::vector<uint8_t>> rPyr(LEVELS), tPyr(LEVELS);
    std::vector<int> ws(LEVELS), hs(LEVELS);

    rPyr[0] = ref.lum;
    tPyr[0] = tgt.lum;
    ws[0] = w;
    hs[0] = h;
    for (int l = 1; l < LEVELS; ++l) {
        rPyr[l] = downsampleGray2x(rPyr[l - 1], ws[l - 1], hs[l - 1], ws[l], hs[l]);
        tPyr[l] = downsampleGray2x(tPyr[l - 1], ws[l - 1], hs[l - 1], ws[l], hs[l]);
    }

    // STAGE 1: Allineamento globale coarse-to-fine fino a +-384 px (gestisce anche 10x a mano libera!)
    int curDx = 0;
    int curDy = 0;
    uint64_t finalGlobalErr = UINT64_MAX;

    for (int l = LEVELS - 1; l >= 0; --l) {
        curDx *= 2;
        curDy *= 2;
        int lw = ws[l];
        int lh = hs[l];
        std::vector<uint8_t> rMtb, rExcl, tMtb, tExcl;
        buildMtbAndMask(rPyr[l], rMtb, rExcl);
        buildMtbAndMask(tPyr[l], tMtb, tExcl);

        int searchRad = (l == LEVELS - 1) ? 6 : 2;
        int step = (l == 0) ? 2 : 1;
        int bestDx = curDx;
        int bestDy = curDy;
        uint64_t bestErr = UINT64_MAX;

        for (int dy = -searchRad; dy <= searchRad; ++dy) {
            for (int dx = -searchRad; dx <= searchRad; ++dx) {
                int sdx = curDx + dx;
                int sdy = curDy + dy;
                int yStart = std::max(0, -sdy);
                int yEnd = std::min(lh, lh - sdy);
                int xStart = std::max(0, -sdx);
                int xEnd = std::min(lw, lw - sdx);
                if (xEnd - xStart < lw / 2 || yEnd - yStart < lh / 2) continue;

                uint64_t err = 0;
                uint64_t valid = 0;
                for (int y = yStart; y < yEnd; y += step) {
                    const uint8_t *rm = &rMtb[y * lw];
                    const uint8_t *re = &rExcl[y * lw];
                    const uint8_t *tm = &tMtb[(y + sdy) * lw + sdx];
                    const uint8_t *te = &tExcl[(y + sdy) * lw + sdx];
                    for (int x = xStart; x < xEnd; x += step) {
                        uint8_t m = re[x] & te[x];
                        err += (rm[x] ^ tm[x]) & m;
                        valid += m;
                    }
                }
                if (valid > 64) {
                    uint64_t normErr = (err * 100000ULL) / valid;
                    if (normErr < bestErr) {
                        bestErr = normErr;
                        bestDx = sdx;
                        bestDy = sdy;
                    }
                }
            }
        }
        curDx = bestDx;
        curDy = bestDy;
        if (l == 0) finalGlobalErr = bestErr;
    }

    int maxShiftX = w / 8; // max 12.5% dello schermo (~500 px su 4000 px)
    int maxShiftY = h / 8;
    if (std::abs(curDx) > maxShiftX || std::abs(curDy) > maxShiftY || finalGlobalErr > 24000ULL) {
        LOGI("Align REJECTED at Stage 1: dx=%d dy=%d err=%llu", curDx, curDy, static_cast<unsigned long long>(finalGlobalErr));
        return false;
    }

    // STAGE 2: Raffinamento locale a griglia 8x6 tile (livello 2, scala 4x -> corregge rotazione/tilt/parallasse!)
    constexpr int TILE_LVL = 2;
    constexpr int SCALE = 4;
    int tw = ws[TILE_LVL];
    int th = hs[TILE_LVL];
    std::vector<uint8_t> rMtb2, rExcl2, tMtb2, tExcl2;
    buildMtbAndMask(rPyr[TILE_LVL], rMtb2, rExcl2);
    buildMtbAndMask(tPyr[TILE_LVL], tMtb2, tExcl2);

    constexpr int GX = 8;
    constexpr int GY = 6;
    float gridDx[GY][GX];
    float gridDy[GY][GX];
    int baseDx2 = curDx / SCALE;
    int baseDy2 = curDy / SCALE;

    parallelFor(GY, [&](int gyStart, int gyEnd) {
        for (int gy = gyStart; gy < gyEnd; ++gy) {
            int y0 = (gy * th) / GY;
            int y1 = ((gy + 1) * th) / GY;
            // Estende leggermente la finestra di analisi per maggiore robustezza
            int wy0 = std::max(0, y0 - th / (GY * 3));
            int wy1 = std::min(th, y1 + th / (GY * 3));
            for (int gx = 0; gx < GX; ++gx) {
                int x0 = (gx * tw) / GX;
                int x1 = ((gx + 1) * tw) / GX;
                int wx0 = std::max(0, x0 - tw / (GX * 3));
                int wx1 = std::min(tw, x1 + tw / (GX * 3));

                int bestLdx = 0, bestLdy = 0;
                uint64_t bestErr = UINT64_MAX;
                uint64_t baseErr = UINT64_MAX;

                for (int ldy = -5; ldy <= 5; ++ldy) {
                    for (int ldx = -5; ldx <= 5; ++ldx) {
                        int sdx = baseDx2 + ldx;
                        int sdy = baseDy2 + ldy;
                        uint64_t err = 0, valid = 0;
                        int ys = std::max(wy0, -sdy);
                        int ye = std::min(wy1, th - sdy);
                        int xs = std::max(wx0, -sdx);
                        int xe = std::min(wx1, tw - sdx);
                        for (int y = ys; y < ye; y += 2) {
                            const uint8_t *rm = &rMtb2[y * tw];
                            const uint8_t *re = &rExcl2[y * tw];
                            const uint8_t *tm = &tMtb2[(y + sdy) * tw + sdx];
                            const uint8_t *te = &tExcl2[(y + sdy) * tw + sdx];
                            for (int x = xs; x < xe; x += 2) {
                                uint8_t m = re[x] & te[x];
                                err += (rm[x] ^ tm[x]) & m;
                                valid += m;
                            }
                        }
                        if (valid > 40) {
                            uint64_t nErr = (err * 100000ULL) / valid;
                            if (ldx == 0 && ldy == 0) baseErr = nErr;
                            if (nErr < bestErr) {
                                bestErr = nErr;
                                bestLdx = ldx;
                                bestLdy = ldy;
                            }
                        }
                    }
                }
                // Accetta la correzione locale solo se migliora nettamente rispetto allo shift globale
                if (bestErr < 19000ULL && (baseErr == UINT64_MAX || bestErr < (baseErr * 90ULL) / 100ULL)) {
                    gridDx[gy][gx] = static_cast<float>(curDx + bestLdx * SCALE);
                    gridDy[gy][gx] = static_cast<float>(curDy + bestLdy * SCALE);
                } else {
                    gridDx[gy][gx] = static_cast<float>(curDx);
                    gridDy[gy][gx] = static_cast<float>(curDy);
                }
            }
        }
    });

    // Regolarizzazione leggera 3x3 della griglia tile (evita discontinuità o strappi)
    float smoothDx[GY][GX];
    float smoothDy[GY][GX];
    for (int gy = 0; gy < GY; ++gy) {
        for (int gx = 0; gx < GX; ++gx) {
            float sx = 0.0f, sy = 0.0f, sw = 0.0f;
            for (int ny = std::max(0, gy - 1); ny <= std::min(GY - 1, gy + 1); ++ny) {
                for (int nx = std::max(0, gx - 1); nx <= std::min(GX - 1, gx + 1); ++nx) {
                    float wt = (nx == gx && ny == gy) ? 2.0f : 1.0f;
                    sx += gridDx[ny][nx] * wt;
                    sy += gridDy[ny][nx] * wt;
                    sw += wt;
                }
            }
            smoothDx[gy][gx] = sx / sw;
            smoothDy[gy][gx] = sy / sw;
        }
    }

    // Warp bilineare fluido dell'intero frame (RGB + Lum)
    std::vector<uint8_t> warpedRgb(tgt.rgb.size());
    std::vector<uint8_t> warpedLum(tgt.lum.size());
    parallelFor(h, [&](int ys, int ye) {
        for (int y = ys; y < ye; ++y) {
            float fyG = ((y + 0.5f) / static_cast<float>(h)) * GY - 0.5f;
            int gy0 = std::max(0, std::min(GY - 1, static_cast<int>(std::floor(fyG))));
            int gy1 = std::min(GY - 1, gy0 + 1);
            float wyG = clampf(fyG - gy0, 0.0f, 1.0f);

            uint8_t *dstRgb = &warpedRgb[static_cast<size_t>(y) * w * 3];
            uint8_t *dstLum = &warpedLum[static_cast<size_t>(y) * w];

            for (int x = 0; x < w; ++x) {
                float fxG = ((x + 0.5f) / static_cast<float>(w)) * GX - 0.5f;
                int gx0 = std::max(0, std::min(GX - 1, static_cast<int>(std::floor(fxG))));
                int gx1 = std::min(GX - 1, gx0 + 1);
                float wxG = clampf(fxG - gx0, 0.0f, 1.0f);

                float dxTop = smoothDx[gy0][gx0] * (1.0f - wxG) + smoothDx[gy0][gx1] * wxG;
                float dxBot = smoothDx[gy1][gx0] * (1.0f - wxG) + smoothDx[gy1][gx1] * wxG;
                float dx = dxTop * (1.0f - wyG) + dxBot * wyG;

                float dyTop = smoothDy[gy0][gx0] * (1.0f - wxG) + smoothDy[gy0][gx1] * wxG;
                float dyBot = smoothDy[gy1][gx0] * (1.0f - wxG) + smoothDy[gy1][gx1] * wxG;
                float dy = dyTop * (1.0f - wyG) + dyBot * wyG;

                float sx = clampf(static_cast<float>(x) + dx, 0.0f, static_cast<float>(w - 1));
                float sy = clampf(static_cast<float>(y) + dy, 0.0f, static_cast<float>(h - 1));
                int x0 = static_cast<int>(sx);
                int y0 = static_cast<int>(sy);
                int x1 = std::min(w - 1, x0 + 1);
                int y1 = std::min(h - 1, y0 + 1);
                float fx = sx - x0;
                float fy = sy - y0;
                float w00 = (1.0f - fx) * (1.0f - fy);
                float w10 = fx * (1.0f - fy);
                float w01 = (1.0f - fx) * fy;
                float w11 = fx * fy;

                size_t i00 = static_cast<size_t>(y0) * w + x0;
                size_t i10 = static_cast<size_t>(y0) * w + x1;
                size_t i01 = static_cast<size_t>(y1) * w + x0;
                size_t i11 = static_cast<size_t>(y1) * w + x1;

                for (int c = 0; c < 3; ++c) {
                    float v = tgt.rgb[i00 * 3 + c] * w00 + tgt.rgb[i10 * 3 + c] * w10 +
                              tgt.rgb[i01 * 3 + c] * w01 + tgt.rgb[i11 * 3 + c] * w11;
                    dstRgb[x * 3 + c] = clampU8(v);
                }
                float lv = tgt.lum[i00] * w00 + tgt.lum[i10] * w10 +
                           tgt.lum[i01] * w01 + tgt.lum[i11] * w11;
                dstLum[x] = clampU8(lv);
            }
        }
    });

    // STAGE 3: Verifica finale post-warp (garantisce matematicamente ZERO foto triple/sfalsate!)
    int mw = ws[1], mh = hs[1];
    std::vector<uint8_t> warpedHalf = downsampleGray2x(warpedLum, w, h, mw, mh);
    std::vector<uint8_t> rMtb1, rExcl1, tMtb1, tExcl1;
    buildMtbAndMask(rPyr[1], rMtb1, rExcl1);
    buildMtbAndMask(warpedHalf, tMtb1, tExcl1);

    uint64_t postErr = 0, postValid = 0;
    int marginX = mw / 10;
    int marginY = mh / 10;
    for (int y = marginY; y < mh - marginY; y += 2) {
        const uint8_t *rm = &rMtb1[y * mw];
        const uint8_t *re = &rExcl1[y * mw];
        const uint8_t *tm = &tMtb1[y * mw];
        const uint8_t *te = &tExcl1[y * mw];
        for (int x = marginX; x < mw - marginX; x += 2) {
            uint8_t m = re[x] & te[x];
            postErr += (rm[x] ^ tm[x]) & m;
            postValid += m;
        }
    }
    uint64_t postNormErr = (postValid > 64) ? (postErr * 100000ULL) / postValid : 100000ULL;
    LOGI("2-Stage Align result: global=(%d,%d) globalErr=%llu postWarpErr=%llu",
         curDx, curDy, static_cast<unsigned long long>(finalGlobalErr), static_cast<unsigned long long>(postNormErr));

    if (postNormErr > 17500ULL) {
        LOGI("Align REJECTED at Stage 3 (postWarpErr=%llu > 17500) -> frame scartato per evitare mosso!",
             static_cast<unsigned long long>(postNormErr));
        return false;
    }

    tgt.rgb.swap(warpedRgb);
    tgt.lum.swap(warpedLum);
    return true;
}

// ---------------- PYRAMID HELPERS (MERTENS EXPOSURE FUSION) ----------------

struct FloatImg {
    int w = 0;
    int h = 0;
    int c = 1; // 1 o 3 canali
    std::vector<float> data;
    FloatImg() = default;
    FloatImg(int w_, int h_, int c_) : w(w_), h(h_), c(c_), data(static_cast<size_t>(w_) * h_ * c_, 0.0f) {}
};

FloatImg blur5x5(const FloatImg &src) {
    int w = src.w, h = src.h, c = src.c;
    FloatImg tmp(w, h, c);
    FloatImg dst(w, h, c);
    constexpr float k0 = 0.0625f, k1 = 0.25f, k2 = 0.375f;

    // Horizontal pass
    parallelFor(h, [&](int ys, int ye) {
        for (int y = ys; y < ye; ++y) {
            const float *sRow = &src.data[static_cast<size_t>(y) * w * c];
            float *tRow = &tmp.data[static_cast<size_t>(y) * w * c];
            for (int x = 0; x < w; ++x) {
                int xm2 = std::max(0, x - 2), xm1 = std::max(0, x - 1);
                int xp1 = std::min(w - 1, x + 1), xp2 = std::min(w - 1, x + 2);
                for (int ch = 0; ch < c; ++ch) {
                    tRow[x * c + ch] =
                        sRow[xm2 * c + ch] * k0 + sRow[xm1 * c + ch] * k1 +
                        sRow[x * c + ch]   * k2 + sRow[xp1 * c + ch] * k1 +
                        sRow[xp2 * c + ch] * k0;
                }
            }
        }
    });

    // Vertical pass
    parallelFor(h, [&](int ys, int ye) {
        for (int y = ys; y < ye; ++y) {
            int ym2 = std::max(0, y - 2), ym1 = std::max(0, y - 1);
            int yp1 = std::min(h - 1, y + 1), yp2 = std::min(h - 1, y + 2);
            const float *r0 = &tmp.data[static_cast<size_t>(ym2) * w * c];
            const float *r1 = &tmp.data[static_cast<size_t>(ym1) * w * c];
            const float *r2 = &tmp.data[static_cast<size_t>(y)   * w * c];
            const float *r3 = &tmp.data[static_cast<size_t>(yp1) * w * c];
            const float *r4 = &tmp.data[static_cast<size_t>(yp2) * w * c];
            float *dRow = &dst.data[static_cast<size_t>(y) * w * c];
            int rowElems = w * c;
            for (int i = 0; i < rowElems; ++i) {
                dRow[i] = r0[i] * k0 + r1[i] * k1 + r2[i] * k2 + r3[i] * k1 + r4[i] * k0;
            }
        }
    });
    return dst;
}

FloatImg downsampleHalf(const FloatImg &src) {
    FloatImg blurred = blur5x5(src);
    int ow = std::max(1, (src.w + 1) / 2);
    int oh = std::max(1, (src.h + 1) / 2);
    FloatImg dst(ow, oh, src.c);
    int c = src.c;
    for (int y = 0; y < oh; ++y) {
        int sy = std::min(src.h - 1, y * 2);
        const float *sRow = &blurred.data[static_cast<size_t>(sy) * src.w * c];
        float *dRow = &dst.data[static_cast<size_t>(y) * ow * c];
        for (int x = 0; x < ow; ++x) {
            int sx = std::min(src.w - 1, x * 2);
            for (int ch = 0; ch < c; ++ch) {
                dRow[x * c + ch] = sRow[sx * c + ch];
            }
        }
    }
    return dst;
}

FloatImg upsampleTo(const FloatImg &src, int targetW, int targetH) {
    FloatImg dst(targetW, targetH, src.c);
    int c = src.c;
    float scaleX = static_cast<float>(src.w) / targetW;
    float scaleY = static_cast<float>(src.h) / targetH;
    parallelFor(targetH, [&](int ys, int ye) {
        for (int y = ys; y < ye; ++y) {
            float fy = (y + 0.5f) * scaleY - 0.5f;
            int y0 = std::max(0, std::min(src.h - 1, static_cast<int>(std::floor(fy))));
            int y1 = std::min(src.h - 1, y0 + 1);
            float wy = clampf(fy - y0, 0.0f, 1.0f);
            const float *r0 = &src.data[static_cast<size_t>(y0) * src.w * c];
            const float *r1 = &src.data[static_cast<size_t>(y1) * src.w * c];
            float *dRow = &dst.data[static_cast<size_t>(y) * targetW * c];
            for (int x = 0; x < targetW; ++x) {
                float fx = (x + 0.5f) * scaleX - 0.5f;
                int x0 = std::max(0, std::min(src.w - 1, static_cast<int>(std::floor(fx))));
                int x1 = std::min(src.w - 1, x0 + 1);
                float wx = clampf(fx - x0, 0.0f, 1.0f);
                for (int ch = 0; ch < c; ++ch) {
                    float top = r0[x0 * c + ch] * (1.0f - wx) + r0[x1 * c + ch] * wx;
                    float bot = r1[x0 * c + ch] * (1.0f - wx) + r1[x1 * c + ch] * wx;
                    dRow[x * c + ch] = top * (1.0f - wy) + bot * wy;
                }
            }
        }
    });
    return dst;
}

// ---------------- MERTENS EXPOSURE FUSION (6-LEVEL LAPLACIAN PYRAMID + SHARP DETAIL ANCHOR) ----------------

FloatImg runMertensFusion(const std::vector<Frame> &frames, int w, int h, int refIdx) {
    int n = static_cast<int>(frames.size());
    constexpr int LEVELS = 6;
    size_t nPix = static_cast<size_t>(w) * h;

    // 1. Calcola pesi Mertens (Contrasto * Saturazione * Buona Esposizione luminosa)
    std::vector<FloatImg> weights(n);
    std::vector<float> weightSum(nPix, 0.0f);

    for (int k = 0; k < n; ++k) {
        weights[k] = FloatImg(w, h, 1);
        const uint8_t *rgb = frames[k].rgb.data();
        float *wOut = weights[k].data.data();

        parallelFor(h, [&](int ys, int ye) {
            constexpr float inv255 = 1.0f / 255.0f;
            // Centro 0.54 e sigma 0.28: mantiene la scena luminosa e viva, senza scurire i mezzitoni
            constexpr float invTwoSigma2 = 1.0f / (2.0f * 0.28f * 0.28f);
            for (int y = ys; y < ye; ++y) {
                int ym = std::max(0, y - 1), yp = std::min(h - 1, y + 1);
                for (int x = 0; x < w; ++x) {
                    int xm = std::max(0, x - 1), xp = std::min(w - 1, x + 1);
                    size_t idx = static_cast<size_t>(y) * w + x;
                    float r = rgb[idx * 3] * inv255;
                    float g = rgb[idx * 3 + 1] * inv255;
                    float b = rgb[idx * 3 + 2] * inv255;

                    auto lumAt = [&](int xx, int yy) -> float {
                        size_t i3 = (static_cast<size_t>(yy) * w + xx) * 3;
                        return (0.299f * rgb[i3] + 0.587f * rgb[i3 + 1] + 0.114f * rgb[i3 + 2]) * inv255;
                    };
                    float lc = lumAt(x, y);
                    float contrast = std::fabs(
                        4.0f * lc - lumAt(xm, y) - lumAt(xp, y) - lumAt(x, ym) - lumAt(x, yp)
                    );

                    float mean = (r + g + b) * (1.0f / 3.0f);
                    float dr = r - mean, dg = g - mean, db = b - mean;
                    float sat = std::sqrt((dr * dr + dg * dg + db * db) * (1.0f / 3.0f));

                    float er = r - 0.54f, eg = g - 0.54f, eb = b - 0.54f;
                    float wellExp = std::exp(-(er * er + eg * eg + eb * eb) * invTwoSigma2);

                    float wVal = (contrast + 0.04f) * (sat + 0.10f) * wellExp + 1e-5f;
                    wOut[idx] = wVal;
                }
            }
        });
        for (size_t i = 0; i < nPix; ++i) weightSum[i] += wOut[i];
    }

    // Normalizza i pesi (somma = 1 per ogni pixel) + ANTI-GHOSTING STRUTTURALE
    // Confronta la luminanza normalizzata di ogni frame con il frame centrale 0 EV:
    // dove c'è micro-vibrazione o movimento, sopprime il ghosting ancorando al frame 0 EV!
    std::vector<float> frameGain(n, 1.0f);
    double refMeanRaw = 1.0;
    {
        uint64_t rSum = 0;
        size_t rCnt = 0;
        for (size_t i = 0; i < nPix; i += 16) {
            rSum += frames[refIdx].lum[i];
            rCnt++;
        }
        refMeanRaw = std::max(1.0, static_cast<double>(rSum) / std::max<size_t>(1, rCnt));
        for (int k = 0; k < n; ++k) {
            if (k == refIdx) continue;
            uint64_t kSum = 0;
            size_t kCnt = 0;
            for (size_t i = 0; i < nPix; i += 16) {
                kSum += frames[k].lum[i];
                kCnt++;
            }
            double kMean = std::max(1.0, static_cast<double>(kSum) / std::max<size_t>(1, kCnt));
            frameGain[k] = clampf(static_cast<float>(refMeanRaw / kMean), 0.16f, 6.2f);
        }
    }

    const uint8_t *refLumForGhost = frames[refIdx].lum.data();
    parallelFor(h, [&](int ys, int ye) {
        constexpr float inv255 = 1.0f / 255.0f;
        constexpr float invGhost2 = 1.0f / (2.0f * 0.13f * 0.13f);
        for (int y = ys; y < ye; ++y) {
            size_t row = static_cast<size_t>(y) * w;
            for (int x = 0; x < w; ++x) {
                size_t i = row + x;
                float rL = refLumForGhost[i] * inv255;
                float sumW = 0.0f;
                for (int k = 0; k < n; ++k) {
                    float wk = weights[k].data[i];
                    if (k != refIdx && rL > 0.07f && rL < 0.93f) {
                        float kL = frames[k].lum[i] * inv255;
                        if (kL > 0.06f && kL < 0.94f) {
                            float matched = clampf(kL * frameGain[k], 0.0f, 1.0f);
                            float diff = matched - rL;
                            float ghostOk = std::exp(-(diff * diff) * invGhost2);
                            wk *= ghostOk;
                        }
                    }
                    weights[k].data[i] = wk;
                    sumW += wk;
                }
                float invS = 1.0f / (sumW + 1e-7f);
                for (int k = 0; k < n; ++k) weights[k].data[i] *= invS;
            }
        }
    });

    // Pesi di micro-dettaglio per livello l=0: ancora la nitidezza 1px sul frame 0 EV
    // dove non è bruciato/nero, eliminando il micro-mosso multi-frame!
    std::vector<FloatImg> detailWeights(n);
    for (int k = 0; k < n; ++k) detailWeights[k] = FloatImg(w, h, 1);
    const uint8_t *refLumData = frames[refIdx].lum.data();
    parallelFor(h, [&](int ys, int ye) {
        constexpr float inv255 = 1.0f / 255.0f;
        for (int y = ys; y < ye; ++y) {
            size_t row = static_cast<size_t>(y) * w;
            for (int x = 0; x < w; ++x) {
                size_t i = row + x;
                float rLum = refLumData[i] * inv255;
                // Quanto è sano il pixel nel frame centrale 0 EV (1.0 tra 0.12 e 0.88, scende a 0 agli estremi)
                float healthyLow  = clampf((rLum - 0.05f) / 0.10f, 0.0f, 1.0f);
                float healthyHigh = clampf((0.95f - rLum) / 0.10f, 0.0f, 1.0f);
                float refAnchor = 0.82f * healthyLow * healthyHigh;
                float sumD = 0.0f;
                for (int k = 0; k < n; ++k) {
                    float wk = weights[k].data[i];
                    float wd = (k == refIdx) ? (refAnchor + (1.0f - refAnchor) * wk)
                                             : ((1.0f - refAnchor) * wk);
                    detailWeights[k].data[i] = wd;
                    sumD += wd;
                }
                float invSum = 1.0f / (sumD + 1e-7f);
                for (int k = 0; k < n; ++k) detailWeights[k].data[i] *= invSum;
            }
        }
    });

    // 2. Accumula Piramide Laplaciana fusa livello per livello
    std::vector<FloatImg> fusedPyr(LEVELS);
    {
        int lw = w, lh = h;
        for (int l = 0; l < LEVELS; ++l) {
            fusedPyr[l] = FloatImg(lw, lh, 3);
            lw = std::max(1, (lw + 1) / 2);
            lh = std::max(1, (lh + 1) / 2);
        }
    }

    for (int k = 0; k < n; ++k) {
        FloatImg imgCur(w, h, 3);
        const uint8_t *srcRgb = frames[k].rgb.data();
        parallelFor(h, [&](int ys, int ye) {
            constexpr float inv255 = 1.0f / 255.0f;
            for (int y = ys; y < ye; ++y) {
                size_t start = static_cast<size_t>(y) * w * 3;
                size_t end = start + static_cast<size_t>(w) * 3;
                for (size_t i = start; i < end; ++i) imgCur.data[i] = srcRgb[i] * inv255;
            }
        });

        FloatImg wCur = std::move(weights[k]);
        for (int l = 0; l < LEVELS; ++l) {
            FloatImg lap;
            if (l < LEVELS - 1) {
                FloatImg imgNext = downsampleHalf(imgCur);
                FloatImg imgUp = upsampleTo(imgNext, imgCur.w, imgCur.h);
                lap = FloatImg(imgCur.w, imgCur.h, 3);
                size_t len = imgCur.data.size();
                for (size_t i = 0; i < len; ++i) lap.data[i] = imgCur.data[i] - imgUp.data[i];
                imgCur = std::move(imgNext);
            } else {
                lap = std::move(imgCur);
            }

            // Al livello 0 usa i pesi ancorati al frame nitido di riferimento; ai livelli 1..5 usa Mertens puro
            const float *wtData = (l == 0) ? detailWeights[k].data.data() : wCur.data.data();
            int lw = lap.w, lh = lap.h;
            parallelFor(lh, [&](int ys, int ye) {
                for (int y = ys; y < ye; ++y) {
                    size_t rowW = static_cast<size_t>(y) * lw;
                    for (int x = 0; x < lw; ++x) {
                        float wt = wtData[rowW + x];
                        size_t i3 = (rowW + x) * 3;
                        fusedPyr[l].data[i3]     += wt * lap.data[i3];
                        fusedPyr[l].data[i3 + 1] += wt * lap.data[i3 + 1];
                        fusedPyr[l].data[i3 + 2] += wt * lap.data[i3 + 2];
                    }
                }
            });

            if (l < LEVELS - 1) {
                wCur = downsampleHalf(wCur);
            }
        }
    }

    // 3. Ricostruisci la piramide dal livello più basso al livello 0
    FloatImg result = std::move(fusedPyr[LEVELS - 1]);
    for (int l = LEVELS - 2; l >= 0; --l) {
        FloatImg up = upsampleTo(result, fusedPyr[l].w, fusedPyr[l].h);
        size_t len = fusedPyr[l].data.size();
        for (size_t i = 0; i < len; ++i) {
            up.data[i] += fusedPyr[l].data[i];
        }
        result = std::move(up);
    }

    // 4. Preservazione luminosità rispetto allo scatto 0 EV: l'HDR non deve MAI scurire la foto!
    double refSum = 0.0, fusedSum = 0.0;
    size_t step = 8;
    size_t cnt = 0;
    for (size_t i = 0; i < nPix; i += step) {
        refSum += refLumData[i] * (1.0 / 255.0);
        size_t i3 = i * 3;
        float r = clampf(result.data[i3], 0.0f, 1.0f);
        float g = clampf(result.data[i3 + 1], 0.0f, 1.0f);
        float b = clampf(result.data[i3 + 2], 0.0f, 1.0f);
        fusedSum += 0.299 * r + 0.587 * g + 0.114 * b;
        cnt++;
    }
    float refMean = static_cast<float>(refSum / std::max<size_t>(1, cnt));
    float fusedMean = static_cast<float>(fusedSum / std::max<size_t>(1, cnt));
    float targetMean = std::max(refMean * 1.04f, fusedMean);
    if (fusedMean > 0.04f && fusedMean < 0.92f && targetMean > fusedMean + 0.01f) {
        float gamma = clampf(std::log(clampf(targetMean, 0.05f, 0.90f)) / std::log(fusedMean), 0.78f, 1.0f);
        if (gamma < 0.995f) {
            LOGI("HDR brightness match: ref=%.3f fused=%.3f -> gamma=%.3f", refMean, fusedMean, gamma);
            parallelFor(h, [&](int ys, int ye) {
                for (int y = ys; y < ye; ++y) {
                    size_t start = static_cast<size_t>(y) * w * 3;
                    size_t end = start + static_cast<size_t>(w) * 3;
                    for (size_t i = start; i < end; ++i) {
                        float v = clampf(result.data[i], 0.0f, 1.0f);
                        result.data[i] = std::pow(v, gamma);
                    }
                }
            });
        }
    }

    return result;
}

// ---------------- MULTI-FRAME SUPER-CLEAN STACKING (PRO 4× & NOTTE 5×) ----------------

FloatImg runSuperCleanStack(const std::vector<Frame> &frames, int w, int h, int refIdx, bool applyNightTone) {
    int n = static_cast<int>(frames.size());
    FloatImg out(w, h, 3);
    const uint8_t *refRgb = frames[refIdx].rgb.data();

    parallelFor(h, [&](int ys, int ye) {
        constexpr float inv255 = 1.0f / 255.0f;
        // Tolleranza anti-ghosting stretta: media solo pixel coerenti, zero scie/mosso!
        const float sigma = applyNightTone ? 0.11f : 0.085f;
        const float invGhostSigma2 = 1.0f / (2.0f * sigma * sigma);
        for (int y = ys; y < ye; ++y) {
            size_t row = static_cast<size_t>(y) * w;
            for (int x = 0; x < w; ++x) {
                size_t i3 = (row + x) * 3;
                float rr = refRgb[i3] * inv255;
                float rg = refRgb[i3 + 1] * inv255;
                float rb = refRgb[i3 + 2] * inv255;

                float sumR = rr, sumG = rg, sumB = rb, sumW = 1.0f;
                for (int k = 0; k < n; ++k) {
                    if (k == refIdx) continue;
                    const uint8_t *fk = frames[k].rgb.data();
                    float r = fk[i3] * inv255;
                    float g = fk[i3 + 1] * inv255;
                    float b = fk[i3 + 2] * inv255;
                    float diff2 = (r - rr) * (r - rr) + (g - rg) * (g - rg) + (b - rb) * (b - rb);
                    float wt = std::exp(-diff2 * invGhostSigma2);
                    sumR += r * wt;
                    sumG += g * wt;
                    sumB += b * wt;
                    sumW += wt;
                }
                float rF = sumR / sumW;
                float gF = sumG / sumW;
                float bF = sumB / sumW;

                if (applyNightTone) {
                    auto nightTone = [](float v) -> float {
                        v = clampf(v, 0.0f, 1.0f);
                        float lifted = v + 0.08f * v * (1.0f - v) * (1.0f - v);
                        return lifted / (1.0f + 0.04f * lifted);
                    };
                    out.data[i3]     = nightTone(rF);
                    out.data[i3 + 1] = nightTone(gF);
                    out.data[i3 + 2] = nightTone(bF);
                } else {
                    out.data[i3]     = rF;
                    out.data[i3 + 1] = gF;
                    out.data[i3 + 2] = bF;
                }
            }
        }
    });
    return out;
}

// ---------------- SYNTHETIC HDR+ (MULTI-FRAME DENOISED BASE -> 3 SYNTHETIC EXPOSURES -> MERTENS) ----------------

FloatImg runSyntheticHdrPlus(const std::vector<Frame> &frames, int w, int h, int refIdx) {
    // 1. Prima fonde la raffica veloce a esposizione protetta in un unico frame ultra-pulito (zero mosso!)
    FloatImg base = (frames.size() > 1)
                    ? runSuperCleanStack(frames, w, h, refIdx, false)
                    : [&]() {
                        FloatImg f(w, h, 3);
                        const uint8_t *src = frames[refIdx].rgb.data();
                        constexpr float inv255 = 1.0f / 255.0f;
                        for (size_t i = 0; i < f.data.size(); ++i) f.data[i] = src[i] * inv255;
                        return f;
                    }();

    // 2. Genera 3 esposizioni sintetiche 100% co-allineate al pixel (zero ghosting possibile!):
    //    - frame 0: originale (protegge cieli/luci alte)
    //    - frame 1: schiaritura morbida mezzitoni (+0.85 EV)
    //    - frame 2: apertura ombre pulite (+1.75 EV, pulita grazie allo stacking multi-frame!)
    std::vector<Frame> synth(3);
    const float gammas[3] = {1.0f, 0.74f, 0.52f};
    const float gains[3]  = {1.0f, 1.08f, 1.22f};

    for (int k = 0; k < 3; ++k) {
        synth[k].w = w;
        synth[k].h = h;
        synth[k].rgb.resize(static_cast<size_t>(w) * h * 3);
        synth[k].lum.resize(static_cast<size_t>(w) * h);
        float gm = gammas[k];
        float gn = gains[k];
        parallelFor(h, [&](int ys, int ye) {
            for (int y = ys; y < ye; ++y) {
                size_t row = static_cast<size_t>(y) * w;
                uint8_t *dstRgb = &synth[k].rgb[row * 3];
                uint8_t *dstLum = &synth[k].lum[row];
                for (int x = 0; x < w; ++x) {
                    size_t i3 = (row + x) * 3;
                    float r = clampf(base.data[i3], 0.0f, 1.0f);
                    float g = clampf(base.data[i3 + 1], 0.0f, 1.0f);
                    float b = clampf(base.data[i3 + 2], 0.0f, 1.0f);
                    if (k > 0) {
                        r = clampf(std::pow(r, gm) * gn, 0.0f, 1.0f);
                        g = clampf(std::pow(g, gm) * gn, 0.0f, 1.0f);
                        b = clampf(std::pow(b, gm) * gn, 0.0f, 1.0f);
                    }
                    uint8_t R = clampU8(r * 255.0f);
                    uint8_t G = clampU8(g * 255.0f);
                    uint8_t B = clampU8(b * 255.0f);
                    dstRgb[x * 3]     = R;
                    dstRgb[x * 3 + 1] = G;
                    dstRgb[x * 3 + 2] = B;
                    dstLum[x] = static_cast<uint8_t>((77 * R + 150 * G + 29 * B) >> 8);
                }
            }
        });
    }

    // 3. Fonde le 3 esposizioni sintetiche con piramide Laplaciana Mertens a 6 livelli!
    return runMertensFusion(synth, w, h, 1);
}

// ---------------- ND DIGITALE (ACQUA SETA LINEARE + SCIE LUMINOSE NOTTURNE) ----------------

FloatImg runNdSilkWater(const std::vector<Frame> &frames, int w, int h) {
    int n = static_cast<int>(frames.size());
    FloatImg out(w, h, 3);
    // LUT veloce sRGB -> Luce Lineare (gamma 2.2) per vera integrazione fotografica stile filtro ND!
    float srgbToLin[256];
    for (int i = 0; i < 256; ++i) {
        srgbToLin[i] = std::pow(static_cast<float>(i) / 255.0f, 2.2f);
    }
    const float invN = 1.0f / static_cast<float>(std::max(1, n));
    constexpr float invGamma = 1.0f / 2.2f;

    parallelFor(h, [&](int ys, int ye) {
        for (int y = ys; y < ye; ++y) {
            size_t row = static_cast<size_t>(y) * w;
            for (int x = 0; x < w; ++x) {
                size_t i3 = (row + x) * 3;
                float sumR = 0.0f, sumG = 0.0f, sumB = 0.0f;
                for (int k = 0; k < n; ++k) {
                    const uint8_t *fk = frames[k].rgb.data();
                    sumR += srgbToLin[fk[i3]];
                    sumG += srgbToLin[fk[i3 + 1]];
                    sumB += srgbToLin[fk[i3 + 2]];
                }
                out.data[i3]     = std::pow(clampf(sumR * invN, 0.0f, 1.0f), invGamma);
                out.data[i3 + 1] = std::pow(clampf(sumG * invN, 0.0f, 1.0f), invGamma);
                out.data[i3 + 2] = std::pow(clampf(sumB * invN, 0.0f, 1.0f), invGamma);
            }
        }
    });
    return out;
}

FloatImg runNdLightTrails(const std::vector<Frame> &frames, int w, int h) {
    int n = static_cast<int>(frames.size());
    FloatImg out(w, h, 3);
    float srgbToLin[256];
    for (int i = 0; i < 256; ++i) {
        srgbToLin[i] = std::pow(static_cast<float>(i) / 255.0f, 2.2f);
    }
    const float invN = 1.0f / static_cast<float>(std::max(1, n));
    constexpr float invGamma = 1.0f / 2.2f;
    constexpr float inv255 = 1.0f / 255.0f;

    parallelFor(h, [&](int ys, int ye) {
        for (int y = ys; y < ye; ++y) {
            size_t row = static_cast<size_t>(y) * w;
            for (int x = 0; x < w; ++x) {
                size_t i3 = (row + x) * 3;
                float sumR = 0.0f, sumG = 0.0f, sumB = 0.0f;
                float peakLum = -1.0f;
                float peakR = 0.0f, peakG = 0.0f, peakB = 0.0f;
                for (int k = 0; k < n; ++k) {
                    const uint8_t *fk = frames[k].rgb.data();
                    uint8_t r8 = fk[i3], g8 = fk[i3 + 1], b8 = fk[i3 + 2];
                    sumR += srgbToLin[r8];
                    sumG += srgbToLin[g8];
                    sumB += srgbToLin[b8];

                    float rf = r8 * inv255, gf = g8 * inv255, bf = b8 * inv255;
                    float lum = 0.299f * rf + 0.587f * gf + 0.114f * bf;
                    if (lum > peakLum) {
                        peakLum = lum;
                        peakR = rf;
                        peakG = gf;
                        peakB = bf;
                    }
                }
                float baseR = std::pow(clampf(sumR * invN, 0.0f, 1.0f), invGamma);
                float baseG = std::pow(clampf(sumG * invN, 0.0f, 1.0f), invGamma);
                float baseB = std::pow(clampf(sumB * invN, 0.0f, 1.0f), invGamma);
                float baseLum = 0.299f * baseR + 0.587f * baseG + 0.114f * baseB;

                // Se un faro/scia supera nettamente la media statica, fonde fluidamente il picco luminoso!
                float trailDiff = peakLum - baseLum;
                float trailAlpha = clampf((trailDiff - 0.06f) / 0.14f, 0.0f, 1.0f);
                out.data[i3]     = baseR * (1.0f - trailAlpha) + peakR * trailAlpha;
                out.data[i3 + 1] = baseG * (1.0f - trailAlpha) + peakG * trailAlpha;
                out.data[i3 + 2] = baseB * (1.0f - trailAlpha) + peakB * trailAlpha;
            }
        }
    });
    return out;
}

// ---------------- FOCUS STACKING (ALLINEAMENTO FOCUS-BREATHING + FUSIONE NITIDEZZA MULTI-BANDA) ----------------

void alignFocusBreathingFrame(const Frame &ref, Frame &tgt) {
    int w = ref.w, h = ref.h;
    int mw = w / 4, mh = h / 4;
    if (mw < 64 || mh < 48) return;

    int hw = w / 2, hh = h / 2;
    std::vector<uint8_t> r2 = downsampleGray2x(ref.lum, w, h, hw, hh);
    std::vector<uint8_t> t2 = downsampleGray2x(tgt.lum, w, h, hw, hh);
    std::vector<uint8_t> r4 = downsampleGray2x(r2, hw, hh, mw, mh);
    std::vector<uint8_t> t4 = downsampleGray2x(t2, hw, hh, mw, mh);

    // Ricerca rapida (scale focus-breathing 0.97..1.03 + shift dx/dy) su luminanza 1/4
    float bestScale = 1.0f;
    int bestDx = 0, bestDy = 0;
    uint64_t bestErr = UINT64_MAX;
    float cx = mw * 0.5f, cy = mh * 0.5f;

    for (int si = -7; si <= 7; ++si) {
        float sc = 1.0f + si * 0.004f;
        for (int dy = -6; dy <= 6; dy += 2) {
            for (int dx = -6; dx <= 6; dx += 2) {
                uint64_t err = 0;
                uint64_t cnt = 0;
                for (int y = mh / 8; y < (mh * 7) / 8; y += 3) {
                    int sy = static_cast<int>(std::lround((y - cy) * sc + cy)) + dy;
                    if (sy < 0 || sy >= mh) continue;
                    const uint8_t *rRow = &r4[y * mw];
                    const uint8_t *tRow = &t4[sy * mw];
                    for (int x = mw / 8; x < (mw * 7) / 8; x += 3) {
                        int sx = static_cast<int>(std::lround((x - cx) * sc + cx)) + dx;
                        if (sx < 0 || sx >= mw) continue;
                        err += static_cast<uint64_t>(std::abs(static_cast<int>(rRow[x]) - static_cast<int>(tRow[sx])));
                        cnt++;
                    }
                }
                if (cnt > 200) {
                    uint64_t nErr = (err * 1000ULL) / cnt;
                    if (nErr < bestErr) {
                        bestErr = nErr;
                        bestScale = sc;
                        bestDx = dx;
                        bestDy = dy;
                    }
                }
            }
        }
    }

    // Rifinitura 1px attorno al bestDx/bestDy
    int refDx = bestDx, refDy = bestDy;
    for (int dy = refDy - 2; dy <= refDy + 2; ++dy) {
        for (int dx = refDx - 2; dx <= refDx + 2; ++dx) {
            uint64_t err = 0, cnt = 0;
            for (int y = mh / 8; y < (mh * 7) / 8; y += 2) {
                int sy = static_cast<int>(std::lround((y - cy) * bestScale + cy)) + dy;
                if (sy < 0 || sy >= mh) continue;
                const uint8_t *rRow = &r4[y * mw];
                const uint8_t *tRow = &t4[sy * mw];
                for (int x = mw / 8; x < (mw * 7) / 8; x += 2) {
                    int sx = static_cast<int>(std::lround((x - cx) * bestScale + cx)) + dx;
                    if (sx < 0 || sx >= mw) continue;
                    err += static_cast<uint64_t>(std::abs(static_cast<int>(rRow[x]) - static_cast<int>(tRow[sx])));
                    cnt++;
                }
            }
            if (cnt > 200) {
                uint64_t nErr = (err * 1000ULL) / cnt;
                if (nErr < bestErr) {
                    bestErr = nErr;
                    bestDx = dx;
                    bestDy = dy;
                }
            }
        }
    }

    if (std::fabs(bestScale - 1.0f) < 0.001f && bestDx == 0 && bestDy == 0) return;

    float fullDx = bestDx * 4.0f;
    float fullDy = bestDy * 4.0f;
    float fcx = w * 0.5f, fcy = h * 0.5f;
    std::vector<uint8_t> warpedRgb(tgt.rgb.size());
    std::vector<uint8_t> warpedLum(tgt.lum.size());

    parallelFor(h, [&](int ys, int ye) {
        for (int y = ys; y < ye; ++y) {
            float sy = clampf((y - fcy) * bestScale + fcy + fullDy, 0.0f, static_cast<float>(h - 1));
            int y0 = static_cast<int>(sy);
            int y1 = std::min(h - 1, y0 + 1);
            float fy = sy - y0;
            uint8_t *dRgb = &warpedRgb[static_cast<size_t>(y) * w * 3];
            uint8_t *dLum = &warpedLum[static_cast<size_t>(y) * w];
            for (int x = 0; x < w; ++x) {
                float sx = clampf((x - fcx) * bestScale + fcx + fullDx, 0.0f, static_cast<float>(w - 1));
                int x0 = static_cast<int>(sx);
                int x1 = std::min(w - 1, x0 + 1);
                float fx = sx - x0;
                float w00 = (1.0f - fx) * (1.0f - fy), w10 = fx * (1.0f - fy);
                float w01 = (1.0f - fx) * fy, w11 = fx * fy;
                size_t i00 = static_cast<size_t>(y0) * w + x0;
                size_t i10 = static_cast<size_t>(y0) * w + x1;
                size_t i01 = static_cast<size_t>(y1) * w + x0;
                size_t i11 = static_cast<size_t>(y1) * w + x1;
                for (int c = 0; c < 3; ++c) {
                    dRgb[x * 3 + c] = clampU8(tgt.rgb[i00 * 3 + c] * w00 + tgt.rgb[i10 * 3 + c] * w10 +
                                              tgt.rgb[i01 * 3 + c] * w01 + tgt.rgb[i11 * 3 + c] * w11);
                }
                dLum[x] = clampU8(tgt.lum[i00] * w00 + tgt.lum[i10] * w10 +
                                  tgt.lum[i01] * w01 + tgt.lum[i11] * w11);
            }
        }
    });
    tgt.rgb.swap(warpedRgb);
    tgt.lum.swap(warpedLum);
    LOGI("Focus-breathing align: scale=%.4f dx=%.1f dy=%.1f", bestScale, fullDx, fullDy);
}

FloatImg runFocusStackFusion(std::vector<Frame> &frames, int w, int h) {
    int n = static_cast<int>(frames.size());
    size_t nPix = static_cast<size_t>(w) * h;
    // Allinea ogni piano di fuoco al piano mediano (compensa focus breathing!)
    int refIdx = n / 2;
    for (int k = 0; k < n; ++k) {
        if (k == refIdx) continue;
        alignFocusBreathingFrame(frames[refIdx], frames[k]);
    }

    // Calcola mappa di energia nitidezza (Laplaciano + gradiente Sobel) lisciata con blur 5x5 per zero aloni!
    std::vector<FloatImg> sharpMaps;
    sharpMaps.reserve(n);
    for (int k = 0; k < n; ++k) {
        FloatImg rawSharp(w, h, 1);
        const uint8_t *lum = frames[k].lum.data();
        parallelFor(h, [&](int ys, int ye) {
            for (int y = ys; y < ye; ++y) {
                int ym = std::max(0, y - 1);
                int yp = std::min(h - 1, y + 1);
                const uint8_t *rM = &lum[static_cast<size_t>(ym) * w];
                const uint8_t *rC = &lum[static_cast<size_t>(y) * w];
                const uint8_t *rP = &lum[static_cast<size_t>(yp) * w];
                float *dst = &rawSharp.data[static_cast<size_t>(y) * w];
                for (int x = 0; x < w; ++x) {
                    int xm = std::max(0, x - 1);
                    int xp = std::min(w - 1, x + 1);
                    int c = rC[x];
                    int lap = std::abs(4 * c - rM[x] - rP[x] - rC[xm] - rC[xp]);
                    int gx = std::abs((rM[xp] + 2 * rC[xp] + rP[xp]) - (rM[xm] + 2 * rC[xm] + rP[xm]));
                    int gy = std::abs((rP[xm] + 2 * rP[x] + rP[xp]) - (rM[xm] + 2 * rM[x] + rM[xp]));
                    dst[x] = (static_cast<float>(lap) + 0.35f * static_cast<float>(gx + gy)) * (1.0f / 255.0f);
                }
            }
        });
        // Doppia sfocatura per coerenza spaziale morbida (evita artefatti a scacchiera!)
        sharpMaps.push_back(blur5x5(blur5x5(rawSharp)));
    }

    // Fusione nitida pesata: usa potenza 3.2 sulle energie per scegliere nettamente il piano più a fuoco!
    FloatImg out(w, h, 3);
    parallelFor(h, [&](int ys, int ye) {
        constexpr float inv255 = 1.0f / 255.0f;
        for (int y = ys; y < ye; ++y) {
            size_t row = static_cast<size_t>(y) * w;
            for (int x = 0; x < w; ++x) {
                size_t i = row + x;
                size_t i3 = i * 3;
                float sumR = 0.0f, sumG = 0.0f, sumB = 0.0f, sumW = 0.0f;
                for (int k = 0; k < n; ++k) {
                    float e = sharpMaps[k].data[i] + 1e-3f;
                    float wt = e * e * e; // cubo: premia nettamente il piano a fuoco!
                    const uint8_t *fk = frames[k].rgb.data();
                    sumR += fk[i3]     * inv255 * wt;
                    sumG += fk[i3 + 1] * inv255 * wt;
                    sumB += fk[i3 + 2] * inv255 * wt;
                    sumW += wt;
                }
                float invW = 1.0f / std::max(1e-6f, sumW);
                out.data[i3]     = clampf(sumR * invW, 0.0f, 1.0f);
                out.data[i3 + 1] = clampf(sumG * invW, 0.0f, 1.0f);
                out.data[i3 + 2] = clampf(sumB * invW, 0.0f, 1.0f);
            }
        }
    });
    return out;
}

// ---------------- FINISHING PRO: SVILUPPO FOTOGRAFICO COMPLETO (pro_color_grade.h) + MICRO-DETTAGLIO Y ----------------

void applyFinishingAndWriteBitmap(const FloatImg &src, float detailStrength, int colorProfile, int iso,
                                  uint32_t *dstArgb, int w, int h) {
    float noiseGate = 0.012f + clampf((static_cast<float>(iso) - 100.0f) / 700.0f, 0.0f, 1.0f) * 0.025f;
    float isoSharpScale = 1.0f - clampf((static_cast<float>(iso) - 300.0f) / 1200.0f, 0.0f, 0.65f);
    float profSharpBoost = (colorProfile == 4) ? 0.12f : ((colorProfile == 3) ? 0.05f : 0.0f);
    float effDetail = (detailStrength + profSharpBoost) * isoSharpScale;
    bool doSharpen = effDetail > 0.02f;

    // Blur 5x5 + blur largo raggio per Midtone Clarity, Dehaze e Unsharp Mask pulito su Y
    FloatImg blurred = blur5x5(src);
    FloatImg coarse = upsampleTo(downsampleHalf(downsampleHalf(downsampleHalf(blurred))), w, h);

    parallelFor(h, [&](int ys, int ye) {
        for (int y = ys; y < ye; ++y) {
            size_t row = static_cast<size_t>(y) * w;
            for (int x = 0; x < w; ++x) {
                size_t i = row + x;
                size_t i3 = i * 3;
                float r = clampf(src.data[i3], 0.0f, 1.0f);
                float g = clampf(src.data[i3 + 1], 0.0f, 1.0f);
                float b = clampf(src.data[i3 + 2], 0.0f, 1.0f);

                float yOrig = 0.299f * r + 0.587f * g + 0.114f * b;
                float yBlur = 0.299f * blurred.data[i3] + 0.587f * blurred.data[i3 + 1] + 0.114f * blurred.data[i3 + 2];
                float yCoarse = 0.299f * coarse.data[i3] + 0.587f * coarse.data[i3 + 1] + 0.114f * coarse.data[i3 + 2];

                // Sviluppo fotografico pro condiviso (Roll-Off, Split-Toning, CPL Mare, Dehaze Montagna, Clarity, Vibrance, Neri puliti)
                disint_grade::applyProPhotoGrade(r, g, b, yBlur, yCoarse, colorProfile);

                if (doSharpen) {
                    float dy = yOrig - yBlur;
                    float mag = std::fabs(dy);
                    float mask = clampf((mag - noiseGate) * 24.0f, 0.0f, 1.0f);
                    float delta = clampf(dy * effDetail * mask, -0.14f, 0.14f);
                    r = clampf(r + delta, 0.0f, 1.0f);
                    g = clampf(g + delta, 0.0f, 1.0f);
                    b = clampf(b + delta, 0.0f, 1.0f);
                }

                uint8_t R = clampU8(r * 255.0f);
                uint8_t G = clampU8(g * 255.0f);
                uint8_t B = clampU8(b * 255.0f);

                dstArgb[i] = (0xFFu << 24) | (static_cast<uint32_t>(B) << 16) |
                             (static_cast<uint32_t>(G) << 8) | static_cast<uint32_t>(R);
            }
        }
    });
}

} // namespace

extern "C" {

JNIEXPORT jlong JNICALL
Java_it_disint_camera_HdrNative_createSession(JNIEnv *env, jobject thiz, jint w, jint h) {
    (void) env;
    (void) thiz;
    auto *s = new HdrSession();
    s->w = w;
    s->h = h;
    return reinterpret_cast<jlong>(s);
}

JNIEXPORT void JNICALL
Java_it_disint_camera_HdrNative_addYuvFrame(
        JNIEnv *env, jobject thiz, jlong ptr,
        jobject yBuf, jobject uBuf, jobject vBuf,
        jint yRowStride, jint uvRowStride, jint uvPixelStride) {
    (void) thiz;
    auto *s = reinterpret_cast<HdrSession *>(ptr);
    if (!s) return;

    const auto *yPtr = static_cast<const uint8_t *>(env->GetDirectBufferAddress(yBuf));
    const auto *uPtr = static_cast<const uint8_t *>(env->GetDirectBufferAddress(uBuf));
    const auto *vPtr = static_cast<const uint8_t *>(env->GetDirectBufferAddress(vBuf));
    if (!yPtr || !uPtr || !vPtr) return;

    int w = s->w;
    int h = s->h;
    Frame f;
    f.w = w;
    f.h = h;
    f.rgb.resize(static_cast<size_t>(w) * h * 3);
    f.lum.resize(static_cast<size_t>(w) * h);

    parallelFor(h, [&](int ys, int ye) {
        for (int y = ys; y < ye; ++y) {
            const uint8_t *yRow = yPtr + y * yRowStride;
            const uint8_t *uRow = uPtr + (y >> 1) * uvRowStride;
            const uint8_t *vRow = vPtr + (y >> 1) * uvRowStride;
            uint8_t *dstRgb = &f.rgb[static_cast<size_t>(y) * w * 3];
            uint8_t *dstLum = &f.lum[static_cast<size_t>(y) * w];

            for (int x = 0; x < w; ++x) {
                uint8_t Y = yRow[x];
                dstLum[x] = Y;
                int uvIdx = (x >> 1) * uvPixelStride;
                int U = static_cast<int>(uRow[uvIdx]) - 128;
                int V = static_cast<int>(vRow[uvIdx]) - 128;

                // BT.601 Full-Range (JPEG standard)
                int r = Y + ((1436 * V) >> 10);
                int g = Y - ((352 * U + 731 * V) >> 10);
                int b = Y + ((1815 * U) >> 10);

                dstRgb[x * 3]     = static_cast<uint8_t>(r < 0 ? 0 : (r > 255 ? 255 : r));
                dstRgb[x * 3 + 1] = static_cast<uint8_t>(g < 0 ? 0 : (g > 255 ? 255 : g));
                dstRgb[x * 3 + 2] = static_cast<uint8_t>(b < 0 ? 0 : (b > 255 ? 255 : b));
            }
        }
    });

    s->frames.push_back(std::move(f));
    LOGI("Added YUV frame #%zu (%dx%d)", s->frames.size(), w, h);
}

JNIEXPORT jboolean JNICALL
Java_it_disint_camera_HdrNative_addBitmapFrame(JNIEnv *env, jobject thiz, jlong ptr, jobject inBitmap) {
    (void) thiz;
    auto *s = reinterpret_cast<HdrSession *>(ptr);
    if (!s) return JNI_FALSE;

    AndroidBitmapInfo info;
    if (AndroidBitmap_getInfo(env, inBitmap, &info) != ANDROID_BITMAP_RESULT_SUCCESS) return JNI_FALSE;
    int bw = static_cast<int>(info.width);
    int bh = static_cast<int>(info.height);
    if (s->w <= 0 || s->h <= 0) {
        s->w = bw;
        s->h = bh;
    }
    if (bw != s->w || bh != s->h) return JNI_FALSE;

    void *pixels = nullptr;
    if (AndroidBitmap_lockPixels(env, inBitmap, &pixels) != ANDROID_BITMAP_RESULT_SUCCESS) return JNI_FALSE;

    Frame f;
    f.w = bw;
    f.h = bh;
    f.rgb.resize(static_cast<size_t>(bw) * bh * 3);
    f.lum.resize(static_cast<size_t>(bw) * bh);

    const auto *src = static_cast<const uint32_t *>(pixels);
    parallelFor(bh, [&](int ys, int ye) {
        for (int y = ys; y < ye; ++y) {
            size_t row = static_cast<size_t>(y) * bw;
            uint8_t *dstRgb = &f.rgb[row * 3];
            uint8_t *dstLum = &f.lum[row];
            for (int x = 0; x < bw; ++x) {
                uint32_t p = src[row + x];
                uint8_t R = static_cast<uint8_t>(p & 0xFFu);
                uint8_t G = static_cast<uint8_t>((p >> 8) & 0xFFu);
                uint8_t B = static_cast<uint8_t>((p >> 16) & 0xFFu);
                dstRgb[x * 3]     = R;
                dstRgb[x * 3 + 1] = G;
                dstRgb[x * 3 + 2] = B;
                dstLum[x] = static_cast<uint8_t>((77 * R + 150 * G + 29 * B) >> 8);
            }
        }
    });

    AndroidBitmap_unlockPixels(env, inBitmap);
    s->frames.push_back(std::move(f));
    LOGI("Added pure RGB JPEG frame #%zu (%dx%d)", s->frames.size(), bw, bh);
    return JNI_TRUE;
}

JNIEXPORT jboolean JNICALL
Java_it_disint_camera_HdrNative_processToBitmap(
        JNIEnv *env, jobject thiz, jlong ptr,
        jint mode, jfloat detailStrength, jint colorProfile, jint iso, jobject outBitmap) {
    (void) thiz;
    auto *s = reinterpret_cast<HdrSession *>(ptr);
    if (!s || s->frames.empty()) return JNI_FALSE;

    AndroidBitmapInfo info;
    if (AndroidBitmap_getInfo(env, outBitmap, &info) != ANDROID_BITMAP_RESULT_SUCCESS) return JNI_FALSE;
    if (static_cast<int>(info.width) != s->w || static_cast<int>(info.height) != s->h) return JNI_FALSE;

    void *pixels = nullptr;
    if (AndroidBitmap_lockPixels(env, outBitmap, &pixels) != ANDROID_BITMAP_RESULT_SUCCESS) return JNI_FALSE;

    int w = s->w, h = s->h;
    int n = static_cast<int>(s->frames.size());
    int origRefIdx = n / 2;

    // Modalità speciali ND Digitale (4=Acqua Seta, 5=Scie Luminose) e Focus Stacking (6) hanno allineamento dedicato!
    FloatImg fused;
    if (mode == 6) {
        // Focus Stacking: allineamento focus-breathing + fusione nitidezza multi-piano
        fused = (n > 1) ? runFocusStackFusion(s->frames, w, h) : [&]() {
            FloatImg f(w, h, 3);
            const uint8_t *src = s->frames[0].rgb.data();
            for (size_t i = 0; i < f.data.size(); ++i) f.data[i] = src[i] * (1.0f / 255.0f);
            return f;
        }();
    } else if (mode == 4 || mode == 5) {
        // ND Digitale (Acqua Seta / Scie Luminose): NON applica warp locale a tile per non deformare acqua/scie!
        fused = (mode == 4) ? runNdSilkWater(s->frames, w, h) : runNdLightTrails(s->frames, w, h);
    } else {
        // Allineamento Google HDR+ a 2 stadi (globale +-384px + griglia locale 8x6) con scarto frame mossi!
        std::vector<Frame> validFrames;
        int newRefIdx = 0;
        if (n > 1) {
            validFrames.reserve(n);
            for (int k = 0; k < n; ++k) {
                if (k == origRefIdx) {
                    newRefIdx = static_cast<int>(validFrames.size());
                    validFrames.push_back(std::move(s->frames[k]));
                }
            }
            for (int k = 0; k < n; ++k) {
                if (k == origRefIdx) continue;
                if (alignFrameTwoStage(validFrames[0], s->frames[k])) {
                    validFrames.push_back(std::move(s->frames[k]));
                }
            }
            newRefIdx = 0;
        } else {
            validFrames.push_back(std::move(s->frames[0]));
            newRefIdx = 0;
        }

        int vn = static_cast<int>(validFrames.size());
        LOGI("Fusion using %d/%d aligned frames (refIdx=%d)", vn, n, newRefIdx);

        if (mode == 3) {
            fused = runSyntheticHdrPlus(validFrames, w, h, newRefIdx);
        } else if (vn == 1) {
            fused = FloatImg(w, h, 3);
            const uint8_t *src = validFrames[0].rgb.data();
            constexpr float inv255 = 1.0f / 255.0f;
            for (size_t i = 0; i < fused.data.size(); ++i) fused.data[i] = src[i] * inv255;
        } else if (mode == 2) {
            fused = runSuperCleanStack(validFrames, w, h, newRefIdx, false);
        } else if (mode == 1) {
            fused = runSuperCleanStack(validFrames, w, h, newRefIdx, true);
        } else {
            fused = runMertensFusion(validFrames, w, h, newRefIdx);
        }
    }

    applyFinishingAndWriteBitmap(fused, detailStrength, colorProfile, iso, static_cast<uint32_t *>(pixels), w, h);
    AndroidBitmap_unlockPixels(env, outBitmap);
    return JNI_TRUE;
}

/**
 * FUSIONE REALE LUNA + CITTÀ ILLUMINATA (Doppia Esposizione Astrofotografica — ZERO texture finte AI!):
 * 1. Individua il disco lunare esposto correttamente (1/300s ISO 100) in moonBitmap.
 * 2. Individua il centro esatto del disco lunare bruciato in cityBitmap e allinea con precisione sub-pixel.
 * 3. Esalta i micro-dettagli dei crateri/mari lunari, doma l'alone bianco intorno alla Luna nel cielo
 *    e lascia intatta al 100% tutta la città illuminata sotto!
 */
JNIEXPORT jboolean JNICALL
Java_it_disint_camera_HdrNative_fuseMoonAndCity(
        JNIEnv *env, jobject thiz,
        jobject cityBitmap, jobject moonBitmap, jobject outBitmap) {
    (void) thiz;
    AndroidBitmapInfo cInfo, mInfo, oInfo;
    if (AndroidBitmap_getInfo(env, cityBitmap, &cInfo) != ANDROID_BITMAP_RESULT_SUCCESS) return JNI_FALSE;
    if (AndroidBitmap_getInfo(env, moonBitmap, &mInfo) != ANDROID_BITMAP_RESULT_SUCCESS) return JNI_FALSE;
    if (AndroidBitmap_getInfo(env, outBitmap, &oInfo) != ANDROID_BITMAP_RESULT_SUCCESS) return JNI_FALSE;

    int w = static_cast<int>(cInfo.width);
    int h = static_cast<int>(cInfo.height);
    if (static_cast<int>(oInfo.width) != w || static_cast<int>(oInfo.height) != h) return JNI_FALSE;
    int mw = static_cast<int>(mInfo.width);
    int mh = static_cast<int>(mInfo.height);

    void *cPx = nullptr, *mPx = nullptr, *oPx = nullptr;
    if (AndroidBitmap_lockPixels(env, cityBitmap, &cPx) != ANDROID_BITMAP_RESULT_SUCCESS) return JNI_FALSE;
    if (AndroidBitmap_lockPixels(env, moonBitmap, &mPx) != ANDROID_BITMAP_RESULT_SUCCESS) {
        AndroidBitmap_unlockPixels(env, cityBitmap);
        return JNI_FALSE;
    }
    if (AndroidBitmap_lockPixels(env, outBitmap, &oPx) != ANDROID_BITMAP_RESULT_SUCCESS) {
        AndroidBitmap_unlockPixels(env, moonBitmap);
        AndroidBitmap_unlockPixels(env, cityBitmap);
        return JNI_FALSE;
    }

    const auto *city = static_cast<const uint32_t *>(cPx);
    const auto *moon = static_cast<const uint32_t *>(mPx);
    auto *out = static_cast<uint32_t *>(oPx);

    auto lumOf = [](uint32_t p) -> int {
        int r = static_cast<int>(p & 0xFFu);
        int g = static_cast<int>((p >> 8) & 0xFFu);
        int b = static_cast<int>((p >> 16) & 0xFFu);
        return (77 * r + 150 * g + 29 * b) >> 8;
    };

    // 1. Trova il picco del disco lunare in moonBitmap (griglia 40x30 per ignorare eventuali lampioni isolati in basso)
    constexpr int CGX = 40, CGY = 30;
    uint64_t cellScore[CGY][CGX] = {{0}};
    int maxSearchY = (mh * 85) / 100;
    for (int y = 0; y < maxSearchY; y += 2) {
        int cy = std::min(CGY - 1, (y * CGY) / mh);
        const uint32_t *mRow = &moon[static_cast<size_t>(y) * mw];
        for (int x = 0; x < mw; x += 2) {
            int l = lumOf(mRow[x]);
            if (l > 32) {
                int cx = std::min(CGX - 1, (x * CGX) / mw);
                cellScore[cy][cx] += static_cast<uint64_t>(l);
            }
        }
    }
    int peakCx = -1, peakCy = -1;
    uint64_t peakScore = 0;
    for (int cy = 0; cy < CGY; ++cy) {
        for (int cx = 0; cx < CGX; ++cx) {
            if (cellScore[cy][cx] > peakScore) {
                peakScore = cellScore[cy][cx];
                peakCx = cx;
                peakCy = cy;
            }
        }
    }

    // Se non c'è nessuna Luna visibile nello scatto breve, copia direttamente cityBitmap senza rovinare nulla
    if (peakCx < 0 || peakScore < 600ULL) {
        std::memcpy(out, city, static_cast<size_t>(w) * h * sizeof(uint32_t));
        AndroidBitmap_unlockPixels(env, outBitmap);
        AndroidBitmap_unlockPixels(env, moonBitmap);
        AndroidBitmap_unlockPixels(env, cityBitmap);
        return JNI_TRUE;
    }

    // Calcola centroide e raggio esatti della Luna in una finestra intorno al picco
    int estMx = ((peakCx * 2 + 1) * mw) / (CGX * 2);
    int estMy = ((peakCy * 2 + 1) * mh) / (CGY * 2);
    int winR = std::max(mw, mh) / 6;
    double sumMx = 0.0, sumMy = 0.0, sumMw = 0.0;
    size_t moonPixCnt = 0;
    for (int y = std::max(0, estMy - winR); y < std::min(mh, estMy + winR); y += 2) {
        const uint32_t *mRow = &moon[static_cast<size_t>(y) * mw];
        for (int x = std::max(0, estMx - winR); x < std::min(mw, estMx + winR); x += 2) {
            int l = lumOf(mRow[x]);
            if (l > 26) {
                double wt = static_cast<double>(l);
                sumMx += x * wt;
                sumMy += y * wt;
                sumMw += wt;
                moonPixCnt++;
            }
        }
    }
    if (moonPixCnt < 10) {
        std::memcpy(out, city, static_cast<size_t>(w) * h * sizeof(uint32_t));
        AndroidBitmap_unlockPixels(env, outBitmap);
        AndroidBitmap_unlockPixels(env, moonBitmap);
        AndroidBitmap_unlockPixels(env, cityBitmap);
        return JNI_TRUE;
    }

    float mxMoon = static_cast<float>(sumMx / sumMw);
    float myMoon = static_cast<float>(sumMy / sumMw);
    // Area in pixel pieni (step 2 -> x4) -> raggio del disco lunare
    float rMoon = std::max(14.0f, std::sqrt(static_cast<float>(moonPixCnt * 4) / 3.14159f));

    // Scala coordinate se moonBitmap e cityBitmap hanno dimensioni leggermente diverse
    float scaleX = static_cast<float>(mw) / static_cast<float>(w);
    float scaleY = static_cast<float>(mh) / static_cast<float>(h);
    float estCityX = mxMoon / scaleX;
    float estCityY = myMoon / scaleY;
    float rCity = rMoon / scaleX;

    // 2. Trova il centroide del disco lunare bruciato in cityBitmap entro +-15% dello schermo (compensa mosso a mano libera!)
    int searchCityR = std::max(w, h) / 7;
    double sumCx = 0.0, sumCy = 0.0, sumCw = 0.0;
    size_t cityBlobCnt = 0;
    for (int y = std::max(0, static_cast<int>(estCityY) - searchCityR);
         y < std::min(h, static_cast<int>(estCityY) + searchCityR); y += 2) {
        const uint32_t *cRow = &city[static_cast<size_t>(y) * w];
        for (int x = std::max(0, static_cast<int>(estCityX) - searchCityR);
             x < std::min(w, static_cast<int>(estCityX) + searchCityR); x += 2) {
            int l = lumOf(cRow[x]);
            if (l > 232) {
                double d2 = (x - estCityX) * (x - estCityX) + (y - estCityY) * (y - estCityY);
                double wt = static_cast<double>(l - 220) / (1.0 + d2 * 1e-5);
                sumCx += x * wt;
                sumCy += y * wt;
                sumCw += wt;
                cityBlobCnt++;
            }
        }
    }

    float mxCity = (cityBlobCnt >= 8 && sumCw > 1.0) ? static_cast<float>(sumCx / sumCw) : estCityX;
    float myCity = (cityBlobCnt >= 8 && sumCw > 1.0) ? static_cast<float>(sumCy / sumCw) : estCityY;

    // Stima il colore naturale del cielo notturno nell'anello esterno [2.3*R .. 3.2*R]
    std::vector<int> skyRList, skyGList, skyBList;
    float rOuter1 = std::max(rCity * 2.4f, 45.0f);
    float rOuter2 = rOuter1 + std::max(rCity * 0.9f, 30.0f);
    for (int y = std::max(0, static_cast<int>(myCity - rOuter2));
         y < std::min(h, static_cast<int>(myCity + rOuter2)); y += 4) {
        const uint32_t *cRow = &city[static_cast<size_t>(y) * w];
        for (int x = std::max(0, static_cast<int>(mxCity - rOuter2));
             x < std::min(w, static_cast<int>(mxCity + rOuter2)); x += 4) {
            float d = std::hypot(x - mxCity, y - myCity);
            if (d >= rOuter1 && d <= rOuter2) {
                uint32_t p = cRow[x];
                skyRList.push_back(static_cast<int>(p & 0xFFu));
                skyGList.push_back(static_cast<int>((p >> 8) & 0xFFu));
                skyBList.push_back(static_cast<int>((p >> 16) & 0xFFu));
            }
        }
    }
    float skyR = 14.0f, skyG = 18.0f, skyB = 28.0f;
    if (skyRList.size() >= 16) {
        size_t p30 = (skyRList.size() * 30) / 100;
        std::nth_element(skyRList.begin(), skyRList.begin() + p30, skyRList.end());
        std::nth_element(skyGList.begin(), skyGList.begin() + p30, skyGList.end());
        std::nth_element(skyBList.begin(), skyBList.begin() + p30, skyBList.end());
        skyR = static_cast<float>(skyRList[p30]);
        skyG = static_cast<float>(skyGList[p30]);
        skyB = static_cast<float>(skyBList[p30]);
    }
    float skyLum = 0.299f * skyR + 0.587f * skyG + 0.114f * skyB;

    LOGI("Moon+City fusion: moon=(%.1f,%.1f) R=%.1f -> city=(%.1f,%.1f) sky=(%.0f,%.0f,%.0f)",
         mxMoon, myMoon, rMoon, mxCity, myCity, skyR, skyG, skyB);

    // 3. Composizione pulita con micro-contrasto crateri + attenuazione alone bianco nel cielo
    float blendRadius = std::max(rCity * 2.25f, rCity + 36.0f);

    parallelFor(h, [&](int ys, int ye) {
        for (int y = ys; y < ye; ++y) {
            size_t row = static_cast<size_t>(y) * w;
            const uint32_t *cRow = &city[row];
            uint32_t *oRow = &out[row];
            for (int x = 0; x < w; ++x) {
                float dxC = static_cast<float>(x) - mxCity;
                float dyC = static_cast<float>(y) - myCity;
                float d = std::hypot(dxC, dyC);

                if (d > blendRadius) {
                    oRow[x] = cRow[x];
                    continue;
                }

                // Coordinate corrispondenti in moonBitmap
                float sx = mxMoon + dxC * scaleX;
                float sy = myMoon + dyC * scaleY;

                uint32_t cp = cRow[x];
                float cr = static_cast<float>(cp & 0xFFu);
                float cg = static_cast<float>((cp >> 8) & 0xFFu);
                float cb = static_cast<float>((cp >> 16) & 0xFFu);
                float cLum = 0.299f * cr + 0.587f * cg + 0.114f * cb;

                // Campiona la Luna con bilinear + leggero micro-contrasto crateri
                float mr = 0.0f, mg = 0.0f, mb = 0.0f, mLum = 0.0f;
                if (sx >= 1.0f && sx < mw - 2.0f && sy >= 1.0f && sy < mh - 2.0f) {
                    int x0 = static_cast<int>(sx);
                    int y0 = static_cast<int>(sy);
                    float fx = sx - x0, fy = sy - y0;
                    auto sampleM = [&](int px, int py, float &or_, float &og_, float &ob_) {
                        uint32_t p = moon[static_cast<size_t>(py) * mw + px];
                        or_ = static_cast<float>(p & 0xFFu);
                        og_ = static_cast<float>((p >> 8) & 0xFFu);
                        ob_ = static_cast<float>((p >> 16) & 0xFFu);
                    };
                    float r00, g00, b00, r10, g10, b10, r01, g01, b01, r11, g11, b11;
                    sampleM(x0, y0, r00, g00, b00);
                    sampleM(x0 + 1, y0, r10, g10, b10);
                    sampleM(x0, y0 + 1, r01, g01, b01);
                    sampleM(x0 + 1, y0 + 1, r11, g11, b11);
                    float w00 = (1.0f - fx) * (1.0f - fy), w10 = fx * (1.0f - fy);
                    float w01 = (1.0f - fx) * fy, w11 = fx * fy;
                    mr = r00 * w00 + r10 * w10 + r01 * w01 + r11 * w11;
                    mg = g00 * w00 + g10 * w10 + g01 * w01 + g11 * w11;
                    mb = b00 * w00 + b10 * w10 + b01 * w01 + b11 * w11;
                    mLum = 0.299f * mr + 0.587f * mg + 0.114f * mb;

                    // Micro-contrasto crateri lunari (Unsharp Mask locale 3x3 dentro la Luna!)
                    if (mLum > 20.0f) {
                        int nl = (lumOf(moon[static_cast<size_t>(y0 - 1) * mw + x0]) +
                                  lumOf(moon[static_cast<size_t>(y0 + 1) * mw + x0]) +
                                  lumOf(moon[static_cast<size_t>(y0) * mw + (x0 - 1)]) +
                                  lumOf(moon[static_cast<size_t>(y0) * mw + (x0 + 1)])) >> 2;
                        float detail = clampf((mLum - static_cast<float>(nl)) * 0.75f, -26.0f, 26.0f);
                        mr = clampf(mr + detail, 0.0f, 255.0f);
                        mg = clampf(mg + detail, 0.0f, 255.0f);
                        mb = clampf(mb + detail, 0.0f, 255.0f);
                    }
                }

                // 3a. Riduce l'alone bianco bruciato intorno alla Luna nel cielo della città (mantiene un leggero bagliore naturale!)
                float haloMask = clampf(1.0f - (d - rCity * 0.85f) / (blendRadius - rCity * 0.85f), 0.0f, 1.0f);
                haloMask = haloMask * haloMask;
                float naturalGlow = 26.0f * clampf(1.0f - (d - rCity) / (rCity * 1.15f + 1.0f), 0.0f, 1.0f);
                float targetR = skyR + naturalGlow * 0.95f;
                float targetG = skyG + naturalGlow * 0.98f;
                float targetB = skyB + naturalGlow * 1.05f;
                // Solo se il pixel della città è più chiaro del bagliore naturale (cioè alone bruciato), lo attenua!
                float cleanR = (cLum > skyLum + naturalGlow + 12.0f) ? (cr * (1.0f - haloMask * 0.88f) + targetR * (haloMask * 0.88f)) : cr;
                float cleanG = (cLum > skyLum + naturalGlow + 12.0f) ? (cg * (1.0f - haloMask * 0.88f) + targetG * (haloMask * 0.88f)) : cg;
                float cleanB = (cLum > skyLum + naturalGlow + 12.0f) ? (cb * (1.0f - haloMask * 0.88f) + targetB * (haloMask * 0.88f)) : cb;

                // 3b. Inserisce la Luna reale nitida con transizione morbida sul bordo del disco lunare!
                float moonAlpha = (d <= rCity * 1.45f) ? clampf((mLum - 14.0f) / 26.0f, 0.0f, 1.0f) : 0.0f;
                float fr = cleanR * (1.0f - moonAlpha) + mr * moonAlpha;
                float fg = cleanG * (1.0f - moonAlpha) + mg * moonAlpha;
                float fb = cleanB * (1.0f - moonAlpha) + mb * moonAlpha;

                uint8_t R = clampU8(fr);
                uint8_t G = clampU8(fg);
                uint8_t B = clampU8(fb);
                oRow[x] = (0xFFu << 24) | (static_cast<uint32_t>(B) << 16) |
                          (static_cast<uint32_t>(G) << 8) | static_cast<uint32_t>(R);
            }
        }
    });

    AndroidBitmap_unlockPixels(env, outBitmap);
    AndroidBitmap_unlockPixels(env, moonBitmap);
    AndroidBitmap_unlockPixels(env, cityBitmap);
    return JNI_TRUE;
}

JNIEXPORT jintArray JNICALL
Java_it_disint_camera_HdrNative_getFrameMeanLums(JNIEnv *env, jobject thiz, jlong ptr) {
    (void) thiz;
    auto *s = reinterpret_cast<HdrSession *>(ptr);
    if (!s || s->frames.empty()) return env->NewIntArray(0);
    jsize n = static_cast<jsize>(s->frames.size());
    std::vector<jint> means(n, 0);
    for (jsize k = 0; k < n; ++k) {
        const auto &lum = s->frames[k].lum;
        uint64_t sum = 0;
        size_t cnt = 0;
        for (size_t i = 0; i < lum.size(); i += 16) {
            sum += lum[i];
            cnt++;
        }
        means[k] = static_cast<jint>(sum / std::max<size_t>(1, cnt));
    }
    jintArray out = env->NewIntArray(n);
    env->SetIntArrayRegion(out, 0, n, means.data());
    return out;
}

JNIEXPORT jboolean JNICALL
Java_it_disint_camera_HdrNative_exportFrameToBitmap(
        JNIEnv *env, jobject thiz, jlong ptr, jint frameIndex, jobject outBitmap) {
    (void) thiz;
    auto *s = reinterpret_cast<HdrSession *>(ptr);
    if (!s || frameIndex < 0 || frameIndex >= static_cast<jint>(s->frames.size())) return JNI_FALSE;

    AndroidBitmapInfo info;
    if (AndroidBitmap_getInfo(env, outBitmap, &info) != ANDROID_BITMAP_RESULT_SUCCESS) return JNI_FALSE;
    if (static_cast<int>(info.width) != s->w || static_cast<int>(info.height) != s->h) return JNI_FALSE;

    void *pixels = nullptr;
    if (AndroidBitmap_lockPixels(env, outBitmap, &pixels) != ANDROID_BITMAP_RESULT_SUCCESS) return JNI_FALSE;

    auto *dst = static_cast<uint32_t *>(pixels);
    const uint8_t *rgb = s->frames[frameIndex].rgb.data();
    size_t nPix = static_cast<size_t>(s->w) * s->h;
    for (size_t i = 0; i < nPix; ++i) {
        uint8_t R = rgb[i * 3];
        uint8_t G = rgb[i * 3 + 1];
        uint8_t B = rgb[i * 3 + 2];
        dst[i] = (0xFFu << 24) | (static_cast<uint32_t>(B) << 16) |
                 (static_cast<uint32_t>(G) << 8) | static_cast<uint32_t>(R);
    }
    AndroidBitmap_unlockPixels(env, outBitmap);
    return JNI_TRUE;
}

JNIEXPORT jboolean JNICALL
Java_it_disint_camera_HdrNative_sharpenStoryBitmap(JNIEnv *env, jobject thiz, jobject inOutBitmap, jfloat amount) {
    (void) thiz;
    AndroidBitmapInfo info;
    if (AndroidBitmap_getInfo(env, inOutBitmap, &info) != ANDROID_BITMAP_RESULT_SUCCESS) return JNI_FALSE;
    int w = static_cast<int>(info.width);
    int h = static_cast<int>(info.height);
    if (w < 16 || h < 16) return JNI_FALSE;

    void *px = nullptr;
    if (AndroidBitmap_lockPixels(env, inOutBitmap, &px) != ANDROID_BITMAP_RESULT_SUCCESS) return JNI_FALSE;
    auto *argb = static_cast<uint32_t *>(px);

    std::vector<uint32_t> copy(argb, argb + static_cast<size_t>(w) * h);
    float amt = clampf(amount, 0.0f, 1.0f);

    // Output sharpening mirato anti-compressione WhatsApp/Instagram (micro-raggio 3x3 su Y, zero aloni!)
    parallelFor(h, [&](int ys, int ye) {
        for (int y = ys; y < ye; ++y) {
            int ym = std::max(0, y - 1);
            int yp = std::min(h - 1, y + 1);
            size_t row = static_cast<size_t>(y) * w;
            for (int x = 0; x < w; ++x) {
                int xm = std::max(0, x - 1);
                int xp = std::min(w - 1, x + 1);
                auto lum = [](uint32_t p) -> float {
                    return 0.299f * (p & 0xFFu) + 0.587f * ((p >> 8) & 0xFFu) + 0.114f * ((p >> 16) & 0xFFu);
                };
                uint32_t cp = copy[row + x];
                float yc = lum(cp);
                float yb = (lum(copy[static_cast<size_t>(ym) * w + x]) +
                            lum(copy[static_cast<size_t>(yp) * w + x]) +
                            lum(copy[row + xm]) + lum(copy[row + xp])) * 0.25f;
                float dy = yc - yb;
                if (std::fabs(dy) < 2.2f) continue; // ignora micro-rumore
                float delta = clampf(dy * amt, -22.0f, 22.0f);
                uint8_t R = clampU8((cp & 0xFFu) + delta);
                uint8_t G = clampU8(((cp >> 8) & 0xFFu) + delta);
                uint8_t B = clampU8(((cp >> 16) & 0xFFu) + delta);
                argb[row + x] = (0xFFu << 24) | (static_cast<uint32_t>(B) << 16) |
                                (static_cast<uint32_t>(G) << 8) | static_cast<uint32_t>(R);
            }
        }
    });
    AndroidBitmap_unlockPixels(env, inOutBitmap);
    return JNI_TRUE;
}

JNIEXPORT void JNICALL
Java_it_disint_camera_HdrNative_releaseSession(JNIEnv *env, jobject thiz, jlong ptr) {
    (void) env;
    (void) thiz;
    auto *s = reinterpret_cast<HdrSession *>(ptr);
    delete s;
}

} // extern "C"

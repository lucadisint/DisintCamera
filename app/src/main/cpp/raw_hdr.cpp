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
#include "tone_curve.h"

#define RAW_TAG "DisintRawHDR"
#define RLOGI(...) __android_log_print(ANDROID_LOG_INFO, RAW_TAG, __VA_ARGS__)
#define RLOGE(...) __android_log_print(ANDROID_LOG_ERROR, RAW_TAG, __VA_ARGS__)

namespace {

inline float rClampf(float v, float lo, float hi) {
    return v < lo ? lo : (v > hi ? hi : v);
}

inline uint8_t rClampU8(float v) {
    int i = static_cast<int>(v + 0.5f);
    return static_cast<uint8_t>(i < 0 ? 0 : (i > 255 ? 255 : i));
}

template <typename Fn>
void rawParallelFor(int count, Fn fn) {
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
        if (s < e) threads.emplace_back(fn, s, e);
    }
    for (auto &th : threads) th.join();
}

// Restituisce il canale CFA (0=R, 1=Gr, 2=Gb, 3=B) per (x,y) dato cfaPattern:
// 0=RGGB, 1=GRBG, 2=GBRG, 3=BGGR
inline int bayerChannel(int cfa, int x, int y) {
    int q = ((y & 1) << 1) | (x & 1); // 0:(0,0), 1:(1,0), 2:(0,1), 3:(1,1)
    static constexpr int lut[4][4] = {
        {0, 1, 2, 3}, // RGGB
        {1, 0, 3, 2}, // GRBG
        {2, 3, 0, 1}, // GBRG
        {3, 2, 1, 0}  // BGGR
    };
    return lut[cfa & 3][q];
}

// Mappa cfaChannel (0=R, 1=Gr, 2=Gb, 3=B) -> colore base (0=R, 1=G, 2=B)
inline int baseColor(int ch) {
    return (ch == 0) ? 0 : ((ch == 3) ? 2 : 1);
}

struct RawFrame {
    int w = 0;
    int h = 0;
    float gyroRadSec = 0.0f;
    // Bayer lineare normalizzato [0..1] (sottratto dynamic black level + applicata lens shading map!)
    std::vector<float> bayer;
    // Piano verde a mezza risoluzione (w/2 x h/2) per allineamento stile Google HDR+
    std::vector<float> halfG;
};

struct RawSession {
    int w = 0;
    int h = 0;
    int cfa = 0; // 0=RGGB, 1=GRBG, 2=GBRG, 3=BGGR
    std::vector<RawFrame> frames;
};

// ---------------- ALLINEAMENTO BAYER A 2 STADI SUL PIANO VERDE (PASSI PARI!) ----------------

std::vector<float> downsampleFloat2x(const std::vector<float> &src, int w, int h, int &ow, int &oh) {
    ow = std::max(1, w / 2);
    oh = std::max(1, h / 2);
    std::vector<float> dst(static_cast<size_t>(ow) * oh);
    for (int y = 0; y < oh; ++y) {
        int sy = y * 2;
        int sy1 = std::min(h - 1, sy + 1);
        for (int x = 0; x < ow; ++x) {
            int sx = x * 2;
            int sx1 = std::min(w - 1, sx + 1);
            dst[y * ow + x] = 0.25f * (
                src[sy * w + sx] + src[sy * w + sx1] +
                src[sy1 * w + sx] + src[sy1 * w + sx1]
            );
        }
    }
    return dst;
}

struct TileShiftGrid {
    static constexpr int GX = 8;
    static constexpr int GY = 6;
    int dx[GY][GX]; // in coordinate halfG (moltiplicati x2 su Bayer -> SEMPRE PARI = fase Bayer 100% intatta!)
    int dy[GY][GX];
    bool valid = false;
};

TileShiftGrid alignRawGreenTwoStage(const RawFrame &ref, const RawFrame &tgt) {
    TileShiftGrid grid;
    int hw = ref.w / 2;
    int hh = ref.h / 2;

    constexpr int LEVELS = 5; // halfG 2040 -> 1020 -> 510 -> 255 -> 127
    std::vector<std::vector<float>> rPyr(LEVELS), tPyr(LEVELS);
    std::vector<int> ws(LEVELS), hs(LEVELS);
    rPyr[0] = ref.halfG;
    tPyr[0] = tgt.halfG;
    ws[0] = hw;
    hs[0] = hh;
    for (int l = 1; l < LEVELS; ++l) {
        rPyr[l] = downsampleFloat2x(rPyr[l - 1], ws[l - 1], hs[l - 1], ws[l], hs[l]);
        tPyr[l] = downsampleFloat2x(tPyr[l - 1], ws[l - 1], hs[l - 1], ws[l], hs[l]);
    }

    // Stadio 1: allineamento globale coarse-to-fine (fino a +-192 px half = +-384 px full-res!)
    int curDx = 0;
    int curDy = 0;
    double finalErr = 1e9;

    for (int l = LEVELS - 1; l >= 0; --l) {
        curDx *= 2;
        curDy *= 2;
        int lw = ws[l];
        int lh = hs[l];
        int rad = (l == LEVELS - 1) ? 5 : 2;
        int step = (l == 0) ? 2 : 1;

        int bestDx = curDx, bestDy = curDy;
        double bestErr = 1e9;

        for (int dy = -rad; dy <= rad; ++dy) {
            for (int dx = -rad; dx <= rad; ++dx) {
                int sdx = curDx + dx;
                int sdy = curDy + dy;
                int ys = std::max(0, -sdy);
                int ye = std::min(lh, lh - sdy);
                int xs = std::max(0, -sdx);
                int xe = std::min(lw, lw - sdx);
                if (xe - xs < lw / 2 || ye - ys < lh / 2) continue;

                double err = 0.0;
                double refMag = 0.0;
                size_t cnt = 0;
                for (int y = ys; y < ye; y += step) {
                    const float *rp = &rPyr[l][y * lw];
                    const float *tp = &tPyr[l][(y + sdy) * lw + sdx];
                    for (int x = xs; x < xe; x += step) {
                        err += std::fabs(rp[x] - tp[x]);
                        refMag += rp[x] + 0.01f;
                        cnt++;
                    }
                }
                if (cnt > 64) {
                    double nErr = err / (refMag + 1e-5);
                    if (nErr < bestErr) {
                        bestErr = nErr;
                        bestDx = sdx;
                        bestDy = sdy;
                    }
                }
            }
        }
        curDx = bestDx;
        curDy = bestDy;
        if (l == 0) finalErr = bestErr;
    }

    if (std::abs(curDx) > hw / 8 || std::abs(curDy) > hh / 8 || finalErr > 0.28) {
        RLOGI("RAW align REJECTED Stage 1: halfShift=(%d,%d) err=%.3f", curDx, curDy, finalErr);
        return grid;
    }

    // Stadio 2: raffinamento locale 8x6 tile a livello 1 (scala 2x su halfG = +-24 px full-res)
    int tw = ws[1];
    int th = hs[1];
    int baseDx1 = curDx / 2;
    int baseDy1 = curDy / 2;

    rawParallelFor(TileShiftGrid::GY, [&](int gyS, int gyE) {
        for (int gy = gyS; gy < gyE; ++gy) {
            int y0 = (gy * th) / TileShiftGrid::GY;
            int y1 = ((gy + 1) * th) / TileShiftGrid::GY;
            int wy0 = std::max(0, y0 - th / 16);
            int wy1 = std::min(th, y1 + th / 16);
            for (int gx = 0; gx < TileShiftGrid::GX; ++gx) {
                int x0 = (gx * tw) / TileShiftGrid::GX;
                int x1 = ((gx + 1) * tw) / TileShiftGrid::GX;
                int wx0 = std::max(0, x0 - tw / 16);
                int wx1 = std::min(tw, x1 + tw / 16);

                int bestLdx = 0, bestLdy = 0;
                double bestErr = 1e9, baseErr = 1e9;

                for (int ldy = -4; ldy <= 4; ++ldy) {
                    for (int ldx = -4; ldx <= 4; ++ldx) {
                        int sdx = baseDx1 + ldx;
                        int sdy = baseDy1 + ldy;
                        int ys = std::max(wy0, -sdy);
                        int ye = std::min(wy1, th - sdy);
                        int xs = std::max(wx0, -sdx);
                        int xe = std::min(wx1, tw - sdx);
                        double err = 0.0, mag = 0.0;
                        size_t cnt = 0;
                        for (int y = ys; y < ye; y += 2) {
                            const float *rp = &rPyr[1][y * tw];
                            const float *tp = &tPyr[1][(y + sdy) * tw + sdx];
                            for (int x = xs; x < xe; x += 2) {
                                err += std::fabs(rp[x] - tp[x]);
                                mag += rp[x] + 0.01f;
                                cnt++;
                            }
                        }
                        if (cnt > 32) {
                            double nErr = err / (mag + 1e-5);
                            if (ldx == 0 && ldy == 0) baseErr = nErr;
                            if (nErr < bestErr) {
                                bestErr = nErr;
                                bestLdx = ldx;
                                bestLdy = ldy;
                            }
                        }
                    }
                }
                if (bestErr < baseErr * 0.92) {
                    grid.dx[gy][gx] = curDx + bestLdx * 2;
                    grid.dy[gy][gx] = curDy + bestLdy * 2;
                } else {
                    grid.dx[gy][gx] = curDx;
                    grid.dy[gy][gx] = curDy;
                }
            }
        }
    });

    // Regolarizzazione 3x3 intera sulla griglia tile
    int smDx[TileShiftGrid::GY][TileShiftGrid::GX];
    int smDy[TileShiftGrid::GY][TileShiftGrid::GX];
    for (int gy = 0; gy < TileShiftGrid::GY; ++gy) {
        for (int gx = 0; gx < TileShiftGrid::GX; ++gx) {
            int sx = 0, sy = 0, sw = 0;
            for (int ny = std::max(0, gy - 1); ny <= std::min(TileShiftGrid::GY - 1, gy + 1); ++ny) {
                for (int nx = std::max(0, gx - 1); nx <= std::min(TileShiftGrid::GX - 1, gx + 1); ++nx) {
                    int wt = (nx == gx && ny == gy) ? 2 : 1;
                    sx += grid.dx[ny][nx] * wt;
                    sy += grid.dy[ny][nx] * wt;
                    sw += wt;
                }
            }
            smDx[gy][gx] = (sx >= 0) ? (sx + sw / 2) / sw : (sx - sw / 2) / sw;
            smDy[gy][gx] = (sy >= 0) ? (sy + sw / 2) / sw : (sy - sw / 2) / sw;
        }
    }
    std::memcpy(grid.dx, smDx, sizeof(smDx));
    std::memcpy(grid.dy, smDy, sizeof(smDy));
    grid.valid = true;
    RLOGI("RAW align OK: globalHalf=(%d,%d) err=%.3f", curDx, curDy, finalErr);
    return grid;
}

// ---------------- FUSIONE LINEARE ROBUSTA BAYER 16-BIT (ANTI-GHOSTING + WIENER SENSOR_NOISE_PROFILE) ----------------

std::vector<float> mergeRawBayerFrames(
        const std::vector<RawFrame> &frames, int refIdx, int iso,
        float noiseS, float noiseO, int &outUsedFrames) {
    int w = frames[refIdx].w;
    int h = frames[refIdx].h;
    int n = static_cast<int>(frames.size());

    std::vector<TileShiftGrid> grids(n);
    int validCnt = 1;
    for (int k = 0; k < n; ++k) {
        if (k == refIdx) continue;
        grids[k] = alignRawGreenTwoStage(frames[refIdx], frames[k]);
        if (grids[k].valid) validCnt++;
    }
    outUsedFrames = validCnt;

    if (validCnt == 1) {
        return frames[refIdx].bayer;
    }

    // FIX RAW #2: usa il VERO SENSOR_NOISE_PROFILE (varianza = S * x + O) del sensore S23 Ultra!
    bool hasHwNoise = (noiseS > 1e-8f || noiseO > 1e-9f);
    float isoScale = std::sqrt(std::max(50.0f, static_cast<float>(iso)) / 100.0f);
    float fallbackRead = 0.008f * isoScale;
    float fallbackShot = 0.045f * isoScale;

    std::vector<float> merged(static_cast<size_t>(w) * h, 0.0f);
    const float *refB = frames[refIdx].bayer.data();

    rawParallelFor(h, [&](int ys, int ye) {
        for (int y = ys; y < ye; ++y) {
            int gy = std::min(TileShiftGrid::GY - 1, (y * TileShiftGrid::GY) / h);
            size_t row = static_cast<size_t>(y) * w;
            for (int x = 0; x < w; ++x) {
                int gx = std::min(TileShiftGrid::GX - 1, (x * TileShiftGrid::GX) / w);
                float rVal = refB[row + x];
                float rClamped = rClampf(rVal, 0.0f, 1.0f);
                // 2.6x deviazione standard fisica del rumore: accetta rumore reale, rigetta ghosting!
                float sigma = hasHwNoise
                    ? (2.6f * std::sqrt(std::max(1e-7f, noiseS * rClamped + noiseO)) + 0.004f)
                    : (fallbackRead + fallbackShot * std::sqrt(rClamped));
                float invTwoSig2 = 1.0f / (2.0f * sigma * sigma + 1e-7f);

                float sum = rVal;
                float sumW = 1.0f;

                for (int k = 0; k < n; ++k) {
                    if (k == refIdx || !grids[k].valid) continue;
                    // Shift SEMPRE PARI (*2) -> mantiene intatto lo schema Bayer RGGB/GRBG!
                    int sx = x + grids[k].dx[gy][gx] * 2;
                    int sy = y + grids[k].dy[gy][gx] * 2;
                    if (sx < 0 || sx >= w || sy < 0 || sy >= h) continue;
                    float v = frames[k].bayer[static_cast<size_t>(sy) * w + sx];
                    float diff = v - rVal;
                    float wt = std::exp(-(diff * diff) * invTwoSig2);
                    sum += v * wt;
                    sumW += wt;
                }
                merged[row + x] = sum / sumW;
            }
        }
    });

    // Soppressione leggera hot-pixel isolati (confronta ogni pixel coi 4 vicini dello stesso canale a +-2)
    std::vector<float> clean = merged;
    rawParallelFor(h - 4, [&](int ys, int ye) {
        for (int y = ys + 2; y < ye + 2; ++y) {
            size_t row = static_cast<size_t>(y) * w;
            for (int x = 2; x < w - 2; ++x) {
                float c = merged[row + x];
                float n1 = merged[row + x - 2];
                float n2 = merged[row + x + 2];
                float n3 = merged[row - 2 * w + x];
                float n4 = merged[row + 2 * w + x];
                float mx = std::max(std::max(n1, n2), std::max(n3, n4));
                if (c > mx * 2.2f + 0.08f) {
                    clean[row + x] = 0.25f * (n1 + n2 + n3 + n4);
                }
            }
        }
    });
    return clean;
}

// ---------------- DEMOSAICING MALVAR-HE-CUTLER 5x5 (ALTA NITIDEZZA, ZERO MOIRE') ----------------

std::vector<float> demosaicMalvar5x5(const std::vector<float> &bayer, int w, int h, int cfa) {
    std::vector<float> rgb(static_cast<size_t>(w) * h * 3, 0.0f);

    auto at = [&](int x, int y) -> float {
        int cx = std::max(0, std::min(w - 1, x));
        int cy = std::max(0, std::min(h - 1, y));
        return bayer[static_cast<size_t>(cy) * w + cx];
    };

    rawParallelFor(h, [&](int ys, int ye) {
        for (int y = ys; y < ye; ++y) {
            float *dst = &rgb[static_cast<size_t>(y) * w * 3];
            for (int x = 0; x < w; ++x) {
                int ch = bayerChannel(cfa, x, y); // 0=R, 1=Gr, 2=Gb, 3=B
                float c = at(x, y);
                float r = 0.0f, g = 0.0f, b = 0.0f;

                if (ch == 0 || ch == 3) {
                    // Pixel su R o su B
                    float gCross = at(x - 1, y) + at(x + 1, y) + at(x, y - 1) + at(x, y + 1);
                    float cRing2 = at(x - 2, y) + at(x + 2, y) + at(x, y - 2) + at(x, y + 2);
                    float gEst = (4.0f * c + 2.0f * gCross - cRing2) * 0.125f;

                    float diag = at(x - 1, y - 1) + at(x + 1, y - 1) + at(x - 1, y + 1) + at(x + 1, y + 1);
                    float oppEst = (6.0f * c + 2.0f * diag - 1.5f * cRing2) * 0.125f;

                    if (ch == 0) {
                        r = c;
                        g = gEst;
                        b = oppEst;
                    } else {
                        r = oppEst;
                        g = gEst;
                        b = c;
                    }
                } else {
                    // Pixel su Gr (ch==1: R orizzontale, B verticale) o Gb (ch==2: B orizzontale, R verticale)
                    float horiz = at(x - 1, y) + at(x + 1, y);
                    float vert  = at(x, y - 1) + at(x, y + 1);
                    float diag  = at(x - 1, y - 1) + at(x + 1, y - 1) + at(x - 1, y + 1) + at(x + 1, y + 1);
                    float h2    = at(x - 2, y) + at(x + 2, y);
                    float v2    = at(x, y - 2) + at(x, y + 2);

                    float hEst = (5.0f * c + 4.0f * horiz - diag - h2 + 0.5f * v2) * 0.125f;
                    float vEst = (5.0f * c + 4.0f * vert  - diag - v2 + 0.5f * h2) * 0.125f;

                    g = c;
                    if (ch == 1) {
                        r = hEst;
                        b = vEst;
                    } else {
                        r = vEst;
                        b = hEst;
                    }
                }
                dst[x * 3]     = std::max(0.0f, r);
                dst[x * 3 + 1] = std::max(0.0f, g);
                dst[x * 3 + 2] = std::max(0.0f, b);
            }
        }
    });
    return rgb;
}

// ---------------- SVILUPPO LINEARE -> sRGB + HDR+ LOCAL TONE MAPPING ----------------

inline float linearToSrgb(float v) {
    v = rClampf(v, 0.0f, 1.0f);
    return (v <= 0.0031308f) ? (12.92f * v) : (1.055f * std::pow(v, 1.0f / 2.4f) - 0.055f);
}

// Semplice blur 5x5 per local tone-mapping + micro-dettaglio
std::vector<float> blurGray5x5(const std::vector<float> &src, int w, int h) {
    std::vector<float> tmp(src.size()), dst(src.size());
    constexpr float k0 = 0.0625f, k1 = 0.25f, k2 = 0.375f;
    rawParallelFor(h, [&](int ys, int ye) {
        for (int y = ys; y < ye; ++y) {
            const float *s = &src[static_cast<size_t>(y) * w];
            float *t = &tmp[static_cast<size_t>(y) * w];
            for (int x = 0; x < w; ++x) {
                t[x] = s[std::max(0, x - 2)] * k0 + s[std::max(0, x - 1)] * k1 +
                       s[x] * k2 + s[std::min(w - 1, x + 1)] * k1 + s[std::min(w - 1, x + 2)] * k0;
            }
        }
    });
    rawParallelFor(h, [&](int ys, int ye) {
        for (int y = ys; y < ye; ++y) {
            const float *r0 = &tmp[static_cast<size_t>(std::max(0, y - 2)) * w];
            const float *r1 = &tmp[static_cast<size_t>(std::max(0, y - 1)) * w];
            const float *r2 = &tmp[static_cast<size_t>(y) * w];
            const float *r3 = &tmp[static_cast<size_t>(std::min(h - 1, y + 1)) * w];
            const float *r4 = &tmp[static_cast<size_t>(std::min(h - 1, y + 2)) * w];
            float *d = &dst[static_cast<size_t>(y) * w];
            for (int x = 0; x < w; ++x) {
                d[x] = r0[x] * k0 + r1[x] * k1 + r2[x] * k2 + r3[x] * k1 + r4[x] * k0;
            }
        }
    });
    return dst;
}

// Downsample + upsample rapido per illuminazione locale HDR+ (zero aloni!)
std::vector<float> buildSmoothLocalIllum(const std::vector<float> &lum, int w, int h) {
    int cw = w, ch = h;
    std::vector<float> cur = lum;
    for (int step = 0; step < 5; ++step) {
        int nw, nh;
        cur = downsampleFloat2x(cur, cw, ch, nw, nh);
        cw = nw; ch = nh;
    }
    cur = blurGray5x5(cur, cw, ch);
    cur = blurGray5x5(cur, cw, ch);

    std::vector<float> out(static_cast<size_t>(w) * h);
    float sx = static_cast<float>(cw) / w;
    float sy = static_cast<float>(ch) / h;
    rawParallelFor(h, [&](int ys, int ye) {
        for (int y = ys; y < ye; ++y) {
            float fy = (y + 0.5f) * sy - 0.5f;
            int y0 = std::max(0, std::min(ch - 1, static_cast<int>(std::floor(fy))));
            int y1 = std::min(ch - 1, y0 + 1);
            float wy = rClampf(fy - y0, 0.0f, 1.0f);
            float *dRow = &out[static_cast<size_t>(y) * w];
            for (int x = 0; x < w; ++x) {
                float fx = (x + 0.5f) * sx - 0.5f;
                int x0 = std::max(0, std::min(cw - 1, static_cast<int>(std::floor(fx))));
                int x1 = std::min(cw - 1, x0 + 1);
                float wx = rClampf(fx - x0, 0.0f, 1.0f);
                float t = cur[y0 * cw + x0] * (1.0f - wx) + cur[y0 * cw + x1] * wx;
                float b = cur[y1 * cw + x0] * (1.0f - wx) + cur[y1 * cw + x1] * wx;
                dRow[x] = t * (1.0f - wy) + b * wy;
            }
        }
    });
    return out;
}

// ---------------- ASTRO / VIA LATTEA: ALLINEAMENTO STELLE + SIGMA-CLIPPING + ASINH STRETCH ----------------

struct StarPoint {
    int x = 0;
    int y = 0;
    float flux = 0.0f;
};

std::vector<StarPoint> detectStarsHalfG(const std::vector<float> &halfG, int hw, int hh) {
    // Stima veloce del fondo cielo (mediana) e MAD su un sottocampionamento
    std::vector<float> samp;
    samp.reserve(4096);
    for (int y = hh / 10; y < (hh * 9) / 10; y += 16) {
        for (int x = hw / 10; x < (hw * 9) / 10; x += 16) {
            samp.push_back(halfG[static_cast<size_t>(y) * hw + x]);
        }
    }
    if (samp.empty()) return {};
    size_t mid = samp.size() / 2;
    std::nth_element(samp.begin(), samp.begin() + mid, samp.end());
    float med = samp[mid];
    std::vector<float> devs(samp.size());
    for (size_t i = 0; i < samp.size(); ++i) devs[i] = std::fabs(samp[i] - med);
    std::nth_element(devs.begin(), devs.begin() + mid, devs.end());
    float mad = std::max(devs[mid], 0.0015f);
    float thresh = med + 5.5f * mad;

    // Rileva massimi locali 3x3 sopra soglia (esclude singoli hot pixel richiedendo energia nei 4 vicini!)
    std::vector<StarPoint> stars;
    stars.reserve(128);
    int margin = 12;
    for (int y = margin; y < hh - margin; ++y) {
        size_t row = static_cast<size_t>(y) * hw;
        for (int x = margin; x < hw - margin; ++x) {
            float c = halfG[row + x];
            if (c < thresh) continue;
            float nU = halfG[row - hw + x];
            float nD = halfG[row + hw + x];
            float nL = halfG[row + x - 1];
            float nR = halfG[row + x + 1];
            if (c < nU || c < nD || c < nL || c < nR) continue;
            if (c < halfG[row - hw + x - 1] || c < halfG[row - hw + x + 1] ||
                c < halfG[row + hw + x - 1] || c < halfG[row + hw + x + 1]) continue;
            // Le stelle vere hanno una piccola PSF ottica sui vicini; gli hot pixel isolati no!
            float neighAvg = 0.25f * (nU + nD + nL + nR);
            if (neighAvg < med + 0.75f * mad) continue;
            stars.push_back({x, y, c - med});
        }
    }
    std::sort(stars.begin(), stars.end(), [](const StarPoint &a, const StarPoint &b) {
        return a.flux > b.flux;
    });
    if (stars.size() > 60) stars.resize(60);
    return stars;
}

void estimateStarShiftHalfG(const std::vector<StarPoint> &refStars,
                            const std::vector<StarPoint> &tgtStars,
                            int &outDxHalf, int &outDyHalf) {
    outDxHalf = 0;
    outDyHalf = 0;
    if (refStars.size() < 3 || tgtStars.size() < 3) return;

    // Istogramma di voto 2D sugli offset di tutte le coppie di stelle entro +-64 px half (= +-128 px full!)
    constexpr int MAX_SHIFT = 64;
    constexpr int SIDE = MAX_SHIFT * 2 + 1;
    std::vector<int> votes(SIDE * SIDE, 0);
    for (const auto &rs : refStars) {
        for (const auto &ts : tgtStars) {
            int dx = ts.x - rs.x;
            int dy = ts.y - rs.y;
            if (std::abs(dx) <= MAX_SHIFT && std::abs(dy) <= MAX_SHIFT) {
                votes[(dy + MAX_SHIFT) * SIDE + (dx + MAX_SHIFT)]++;
            }
        }
    }
    int bestVotes = 0;
    int bestDx = 0, bestDy = 0;
    for (int dy = -MAX_SHIFT; dy <= MAX_SHIFT; ++dy) {
        for (int dx = -MAX_SHIFT; dx <= MAX_SHIFT; ++dx) {
            // Somma finestra 3x3 per tollerare ±1px di deriva rotazionale
            int v = 0;
            for (int oy = -1; oy <= 1; ++oy) {
                int yy = dy + oy + MAX_SHIFT;
                if (yy < 0 || yy >= SIDE) continue;
                for (int ox = -1; ox <= 1; ++ox) {
                    int xx = dx + ox + MAX_SHIFT;
                    if (xx < 0 || xx >= SIDE) continue;
                    v += votes[yy * SIDE + xx];
                }
            }
            if (v > bestVotes) {
                bestVotes = v;
                bestDx = dx;
                bestDy = dy;
            }
        }
    }
    if (bestVotes >= 3) {
        outDxHalf = bestDx;
        outDyHalf = bestDy;
    }
}

} // namespace

extern "C" {

JNIEXPORT jlong JNICALL
Java_it_disint_camera_RawHdrNative_createRawSession(JNIEnv *env, jobject thiz, jint w, jint h, jint cfaPattern) {
    (void) env;
    (void) thiz;
    auto *s = new RawSession();
    s->w = w;
    s->h = h;
    s->cfa = cfaPattern;
    return reinterpret_cast<jlong>(s);
}

JNIEXPORT jboolean JNICALL
Java_it_disint_camera_RawHdrNative_addRaw16Frame(
        JNIEnv *env, jobject thiz, jlong ptr,
        jobject rawBuf, jint rowStrideBytes,
        jfloatArray blackLevelsArr, jfloat whiteLevel,
        jfloatArray lscMapArr, jint lscCols, jint lscRows,
        jfloat gyroRadSec) {
    (void) thiz;
    auto *s = reinterpret_cast<RawSession *>(ptr);
    if (!s) return JNI_FALSE;

    const auto *srcBytes = static_cast<const uint8_t *>(env->GetDirectBufferAddress(rawBuf));
    if (!srcBytes) return JNI_FALSE;

    float bl[4] = {0.0f, 0.0f, 0.0f, 0.0f};
    if (blackLevelsArr && env->GetArrayLength(blackLevelsArr) >= 4) {
        env->GetFloatArrayRegion(blackLevelsArr, 0, 4, bl);
    }
    float wl = (whiteLevel > 100.0f) ? whiteLevel : 1023.0f;

    std::vector<float> lsc;
    bool hasLsc = false;
    if (lscMapArr && lscCols > 1 && lscRows > 1 && env->GetArrayLength(lscMapArr) >= lscCols * lscRows * 4) {
        lsc.resize(static_cast<size_t>(lscCols) * lscRows * 4);
        env->GetFloatArrayRegion(lscMapArr, 0, static_cast<jsize>(lsc.size()), lsc.data());
        hasLsc = true;
    }

    int w = s->w, h = s->h, cfa = s->cfa;
    RawFrame f;
    f.w = w;
    f.h = h;
    f.gyroRadSec = gyroRadSec;
    f.bayer.resize(static_cast<size_t>(w) * h);
    int hw = w / 2, hh = h / 2;
    f.halfG.resize(static_cast<size_t>(hw) * hh);

    // 1. Normalizzazione lineare 12/16-bit + sottrazione dynamic black level + lens shading map
    rawParallelFor(h, [&](int ys, int ye) {
        for (int y = ys; y < ye; ++y) {
            const auto *row16 = reinterpret_cast<const uint16_t *>(srcBytes + static_cast<size_t>(y) * rowStrideBytes);
            float *dst = &f.bayer[static_cast<size_t>(y) * w];

            float fyL = hasLsc ? (static_cast<float>(y) / std::max(1, h - 1)) * (lscRows - 1) : 0.0f;
            int ly0 = hasLsc ? std::min(lscRows - 1, static_cast<int>(fyL)) : 0;
            int ly1 = hasLsc ? std::min(lscRows - 1, ly0 + 1) : 0;
            float wyL = fyL - ly0;

            for (int x = 0; x < w; ++x) {
                // FIX RAW #1: Dynamic Black Level indicizzato per quad Bayer (0:(0,0), 1:(1,0), 2:(0,1), 3:(1,1))
                // mentre LensShadingMap è in ordine [R, Ge, Go, B] (= bayerChannel)
                int quadIdx = ((y & 1) << 1) | (x & 1);
                int ch = bayerChannel(cfa, x, y); // 0=R, 1=Gr, 2=Gb, 3=B
                float blVal = bl[quadIdx];
                float denom = std::max(1.0f, wl - blVal);
                float v = (static_cast<float>(row16[x]) - blVal) / denom;
                if (v < 0.0f) v = 0.0f;

                if (hasLsc) {
                    float fxL = (static_cast<float>(x) / std::max(1, w - 1)) * (lscCols - 1);
                    int lx0 = std::min(lscCols - 1, static_cast<int>(fxL));
                    int lx1 = std::min(lscCols - 1, lx0 + 1);
                    float wxL = fxL - lx0;
                    float g00 = lsc[(ly0 * lscCols + lx0) * 4 + ch];
                    float g10 = lsc[(ly0 * lscCols + lx1) * 4 + ch];
                    float g01 = lsc[(ly1 * lscCols + lx0) * 4 + ch];
                    float g11 = lsc[(ly1 * lscCols + lx1) * 4 + ch];
                    float gain = (g00 * (1.0f - wxL) + g10 * wxL) * (1.0f - wyL) +
                                 (g01 * (1.0f - wxL) + g11 * wxL) * wyL;
                    v *= rClampf(gain, 0.7f, 3.5f);
                }
                // FIX RAW #3: niente clipping prematuro a 1.0 dopo LSC (preserva headroom lineare fino a 3.5!)
                dst[x] = rClampf(v, 0.0f, 3.5f);
            }
        }
    });

    // 2. Estrae piano verde a mezza risoluzione per allineamento Bayer ultra-preciso
    rawParallelFor(hh, [&](int ys, int ye) {
        for (int y = ys; y < ye; ++y) {
            int by = y * 2;
            for (int x = 0; x < hw; ++x) {
                int bx = x * 2;
                float gSum = 0.0f;
                int gCnt = 0;
                for (int dy = 0; dy < 2; ++dy) {
                    for (int dx = 0; dx < 2; ++dx) {
                        int ch = bayerChannel(cfa, bx + dx, by + dy);
                        if (ch == 1 || ch == 2) {
                            gSum += f.bayer[static_cast<size_t>(by + dy) * w + (bx + dx)];
                            gCnt++;
                        }
                    }
                }
                f.halfG[static_cast<size_t>(y) * hw + x] = (gCnt > 0) ? (gSum / gCnt) : 0.0f;
            }
        }
    });

    s->frames.push_back(std::move(f));
    RLOGI("Added RAW16 frame #%zu (%dx%d, cfa=%d, gyro=%.2f, lsc=%d)",
          s->frames.size(), w, h, cfa, gyroRadSec, hasLsc ? 1 : 0);
    return JNI_TRUE;
}

JNIEXPORT jint JNICALL
Java_it_disint_camera_RawHdrNative_processRawToBitmap(
        JNIEnv *env, jobject thiz, jlong ptr,
        jfloatArray wbGainsArr,       // [wbR, wbG, wbB]
        jfloatArray camToSrgbMatArr,  // 9 float (3x3 row-major)
        jfloat noiseS,                // SENSOR_NOISE_PROFILE shot coeff S
        jfloat noiseO,                // SENSOR_NOISE_PROFILE read floor O
        jfloat digitalGain,           // guadagno lineare target (es. 1.0..4.0)
        jfloat hdrStrength,           // forza apertura ombre HDR+ (0.0..1.0)
        jfloat detailStrength,
        jint colorProfile,            // 0=Neutro, 1=Tramonto, 2=Caldo+, 3=Mare, 4=Montagna
        jint iso,
        jobject outBitmap) {
    (void) thiz;
    auto *s = reinterpret_cast<RawSession *>(ptr);
    if (!s || s->frames.empty()) return 0;

    AndroidBitmapInfo info;
    if (AndroidBitmap_getInfo(env, outBitmap, &info) != ANDROID_BITMAP_RESULT_SUCCESS) return 0;
    if (static_cast<int>(info.width) != s->w || static_cast<int>(info.height) != s->h) return 0;

    void *pixels = nullptr;
    if (AndroidBitmap_lockPixels(env, outBitmap, &pixels) != ANDROID_BITMAP_RESULT_SUCCESS) return 0;

    int w = s->w, h = s->h;
    int n = static_cast<int>(s->frames.size());

    // Sceglie come riferimento il frame più fermo dal giroscopio!
    int refIdx = 0;
    float minGyro = s->frames[0].gyroRadSec;
    for (int k = 1; k < n; ++k) {
        if (s->frames[k].gyroRadSec < minGyro) {
            minGyro = s->frames[k].gyroRadSec;
            refIdx = k;
        }
    }

    // 1. Allineamento Bayer + Fusione lineare robusta a 16-bit con SENSOR_NOISE_PROFILE reale
    int usedFrames = 1;
    std::vector<float> mergedBayer = mergeRawBayerFrames(s->frames, refIdx, iso, noiseS, noiseO, usedFrames);

    // 2. Demosaicing Malvar-He-Cutler 5x5 ad alta nitidezza
    std::vector<float> linRgb = demosaicMalvar5x5(mergedBayer, w, h, s->cfa);

    // 3. Carica WB gains e Color Matrix (Camera WB -> Linear sRGB D65)
    float wb[3] = {1.8f, 1.0f, 1.6f};
    if (wbGainsArr && env->GetArrayLength(wbGainsArr) >= 3) {
        env->GetFloatArrayRegion(wbGainsArr, 0, 3, wb);
    }
    float ccm[9] = {
        1.0f, 0.0f, 0.0f,
        0.0f, 1.0f, 0.0f,
        0.0f, 0.0f, 1.0f
    };
    if (camToSrgbMatArr && env->GetArrayLength(camToSrgbMatArr) >= 9) {
        env->GetFloatArrayRegion(camToSrgbMatArr, 0, 9, ccm);
    }

    // FIX RAW #3: Protezione anti-magenta sulle alte luci sature!
    // Quando un canale (di solito G) satura vicino a 1.0 nel sensore prima del WB, r*wbR supererebbe g*1.0
    // creando sole/lampioni rosa-magenta: sfuma dolcemente i pixel saturi verso bianco neutro!
    float minWb = std::min(wb[0], std::min(wb[1], wb[2]));
    float maxWb = std::max(wb[0], std::max(wb[1], wb[2]));
    float wbNormScale = 1.0f / std::max(0.1f, minWb);
    float nWbR = wb[0] * wbNormScale;
    float nWbG = wb[1] * wbNormScale;
    float nWbB = wb[2] * wbNormScale;
    (void) maxWb;

    // Applica WB + anti-magenta highlight recovery + CCM in spazio lineare
    size_t nPix = static_cast<size_t>(w) * h;
    std::vector<float> linLum(nPix);

    rawParallelFor(h, [&](int ys, int ye) {
        for (int y = ys; y < ye; ++y) {
            size_t row = static_cast<size_t>(y) * w;
            for (int x = 0; x < w; ++x) {
                size_t i = row + x;
                size_t i3 = i * 3;
                float rawR = linRgb[i3];
                float rawG = linRgb[i3 + 1];
                float rawB = linRgb[i3 + 2];

                float cr = rawR * nWbR;
                float cg = rawG * nWbG;
                float cb = rawB * nWbB;

                // Highlight recovery anti-magenta SOLO sui pixel realmente vicini alla saturazione sensore (>0.96)
                float rawMax = std::max(rawR, std::max(rawG, rawB));
                if (rawMax > 0.96f) {
                    float satFrac = rClampf((rawMax - 0.96f) / 0.10f, 0.0f, 1.0f);
                    float maxC = std::max(cr, std::max(cg, cb));
                    cr = cr * (1.0f - satFrac) + maxC * satFrac;
                    cg = cg * (1.0f - satFrac) + maxC * satFrac;
                    cb = cb * (1.0f - satFrac) + maxC * satFrac;
                }

                // Mantiene anche eventuali valori negativi fuori gamut dopo la CCM (niente clipping duro!)
                float sr = ccm[0] * cr + ccm[1] * cg + ccm[2] * cb;
                float sg = ccm[3] * cr + ccm[4] * cg + ccm[5] * cb;
                float sb = ccm[6] * cr + ccm[7] * cg + ccm[8] * cb;

                linRgb[i3]     = sr;
                linRgb[i3 + 1] = sg;
                linRgb[i3 + 2] = sb;
                linLum[i] = std::max(0.0f, 0.2126f * sr + 0.7152f * sg + 0.0722f * sb);
            }
        }
    });

    // DefaultBlackRender (DNG 1.4): sottrazione automatica morbida del velo flare (1° percentile lineare)
    std::vector<float> lumSamples;
    lumSamples.reserve(nPix / 32 + 1);
    double sumLog = 0.0;
    size_t cntSample = 0;
    for (size_t i = 0; i < nPix; i += 32) {
        float lv = linLum[i];
        lumSamples.push_back(lv);
        sumLog += std::log(lv + 1e-4);
        cntSample++;
    }
    float blackFlare = 0.0f;
    if (lumSamples.size() > 100) {
        size_t p01 = lumSamples.size() / 100;
        std::nth_element(lumSamples.begin(), lumSamples.begin() + p01, lumSamples.end());
        blackFlare = rClampf(lumSamples[p01] * 0.55f, 0.0f, 0.010f);
    }

    // Esposizione lineare bilanciata (non sovraespone scene scure, mantiene profondità naturale!)
    float geoMean = static_cast<float>(std::exp(sumLog / std::max<size_t>(1, cntSample)));
    float targetLinMid = 0.135f;
    float autoGain = (geoMean > 1e-4f) ? rClampf(targetLinMid / geoMean, 0.75f, 5.5f) : 1.4f;
    float baseGain = rClampf(0.76f * digitalGain + 0.24f * autoGain, 0.80f, 5.8f);
    RLOGI("RAW develop DNG1.4: used=%d/%d geoMean=%.4f flare=%.5f baseGain=%.2f", usedFrames, n, geoMean, blackFlare, baseGain);

    // 4. Tone Mapping: curva dei toni in stop (tone_curve.h): grigio 0.18->0.18, contrasto mezzitoni 1.30,
    //    bianco pieno al clipping reale del sensore; compressione morbida del gamut fuori sRGB e
    //    preservazione della tinta stile Adobe RGBTone.
    std::vector<float> localIllum = buildSmoothLocalIllum(linLum, w, h);

    std::vector<float> srgb(nPix * 3);
    std::vector<float> srgbY(nPix);
    float shadowBoostMax = 1.0f + hdrStrength * 0.80f; // apre le ombre profonde SENZA appiattire i mezzitoni!

    // Curva dei toni con bianco agganciato al clipping: un pixel saturo (raw 1.0, canale a guadagno WB minimo)
    // vale baseGain dopo l'esposizione, quindi li' la curva arriva a 1.0. La vecchia curva
    // x^1.38/(x^1.38+0.427) non arrivava mai al bianco (1.0 -> 0.70, cioe' 214/255) e aveva poco
    // contrasto sui mezzitoni (pendenza 1.13): bianchi grigi e immagine slavata.
    const disint_tone::ToneCurve filmicToe(baseGain);

    rawParallelFor(h, [&](int ys, int ye) {
        for (int y = ys; y < ye; ++y) {
            size_t row = static_cast<size_t>(y) * w;
            for (int x = 0; x < w; ++x) {
                size_t i = row + x;
                size_t i3 = i * 3;

                // Guadagno locale selettivo SOLO nelle ombre vere (decadimento rapido sui mezzitoni -> contrasto 3D!)
                float locL = std::max(0.0f, localIllum[i] - blackFlare) * baseGain;
                // Fattore 20 (era 7.5): il guadagno extra resta nelle ombre vere (+73% a 0.01, +10% sul grigio
                // con hdrStrength=1) invece di schiarire anche i mezzitoni, che appiattiva l'immagine.
                float locScaled = locL * 20.0f;
                float shadowFactor = 1.0f / (1.0f + locScaled * std::sqrt(locScaled + 1e-4f));
                float localGain = baseGain * (1.0f + (shadowBoostMax - 1.0f) * shadowFactor);

                float r = (linRgb[i3]     - blackFlare) * localGain;
                float g = (linRgb[i3 + 1] - blackFlare) * localGain;
                float b = (linRgb[i3 + 2] - blackFlare) * localGain;

                // Compressione morbida del gamut verso sRGB a tinta e luminanza costanti (evita hard-clip dei negativi!)
                float lum = 0.2126f * r + 0.7152f * g + 0.0722f * b;
                if (lum <= 1e-6f) {
                    r = 0.0f; g = 0.0f; b = 0.0f;
                } else {
                    float minC = std::min(r, std::min(g, b));
                    if (minC < 0.0f) {
                        // Riduce la croma quel tanto che basta per rientrare in gamut preservando tinta esatta e Y!
                        float k = lum / (lum - minC + 1e-6f);
                        r = lum + (r - lum) * k;
                        g = lum + (g - lum) * k;
                        b = lum + (b - lum) * k;
                    }

                    // Applicazione ibrida stile Adobe RGBTone:
                    // 65% curva per-canale (dà pienezza ai mezzitoni e sfuma dolcemente le alte luci)
                    // + 35% curva su luminanza (stabilizza l'angolo di tinta sui colori saturi ed evita derive!)
                    float fR = filmicToe(r);
                    float fG = filmicToe(g);
                    float fB = filmicToe(b);

                    float fLum = filmicToe(lum);
                    float lScale = fLum / lum;
                    float lR = rClampf(r * lScale, 0.0f, 1.0f);
                    float lG = rClampf(g * lScale, 0.0f, 1.0f);
                    float lB = rClampf(b * lScale, 0.0f, 1.0f);

                    r = 0.65f * fR + 0.35f * lR;
                    g = 0.65f * fG + 0.35f * lG;
                    b = 0.65f * fB + 0.35f * lB;
                }

                float sr = linearToSrgb(r);
                float sg = linearToSrgb(g);
                float sb = linearToSrgb(b);

                srgb[i3]     = rClampf(sr, 0.0f, 1.0f);
                srgb[i3 + 1] = rClampf(sg, 0.0f, 1.0f);
                srgb[i3 + 2] = rClampf(sb, 0.0f, 1.0f);
                srgbY[i]     = 0.299f * srgb[i3] + 0.587f * srgb[i3 + 1] + 0.114f * srgb[i3 + 2];
            }
        }
    });

    // Blur 5x5 + mappa morbida largo raggio su srgbY per Midtone Clarity + micro-dettaglio Y
    std::vector<float> blurY = blurGray5x5(srgbY, w, h);
    std::vector<float> coarseY = buildSmoothLocalIllum(srgbY, w, h);

    // 5. Sviluppo Fotografico Pro (Highlight roll-off, Split-Toning, Polarizzatore Mare, Dehaze Montagna,
    //    Midtone Clarity, Vibrance selettiva, Neri puliti) + Micro-dettaglio Y anti-rumore
    float effDetail = (colorProfile == 4) ? (detailStrength * 1.15f + 0.06f)
                    : (colorProfile == 3) ? (detailStrength * 1.08f + 0.03f)
                    : detailStrength;
    float noiseGate = (0.010f + rClampf((static_cast<float>(iso) - 100.0f) / 700.0f, 0.0f, 1.0f) * 0.020f) /
                      std::sqrt(static_cast<float>(std::max(1, usedFrames)));
    bool doSharp = effDetail > 0.02f;

    auto *dstArgb = static_cast<uint32_t *>(pixels);
    rawParallelFor(h, [&](int ys, int ye) {
        for (int y = ys; y < ye; ++y) {
            size_t row = static_cast<size_t>(y) * w;
            for (int x = 0; x < w; ++x) {
                size_t i = row + x;
                size_t i3 = i * 3;
                float r = srgb[i3];
                float g = srgb[i3 + 1];
                float b = srgb[i3 + 2];

                // Sviluppo fotografico pro completo!
                // La curva dei toni ha gia' la spalla: niente secondo roll-off, che riportava i bianchi a 235/255
                disint_grade::applyProPhotoGrade(r, g, b, blurY[i], coarseY[i], colorProfile,
                                                 /*skipHighlightRollOff=*/true);

                if (doSharp) {
                    float dy = srgbY[i] - blurY[i];
                    float mask = rClampf((std::fabs(dy) - noiseGate) * 26.0f, 0.0f, 1.0f);
                    float delta = rClampf(dy * effDetail * mask, -0.14f, 0.14f);
                    r = rClampf(r + delta, 0.0f, 1.0f);
                    g = rClampf(g + delta, 0.0f, 1.0f);
                    b = rClampf(b + delta, 0.0f, 1.0f);
                }

                uint8_t R = rClampU8(r * 255.0f);
                uint8_t G = rClampU8(g * 255.0f);
                uint8_t B = rClampU8(b * 255.0f);
                dstArgb[i] = (0xFFu << 24) | (static_cast<uint32_t>(B) << 16) |
                             (static_cast<uint32_t>(G) << 8) | static_cast<uint32_t>(R);
            }
        }
    });

    AndroidBitmap_unlockPixels(env, outBitmap);
    return usedFrames;
}

JNIEXPORT jint JNICALL
Java_it_disint_camera_RawHdrNative_processRawAstroToBitmap(
        JNIEnv *env, jobject thiz, jlong ptr,
        jfloatArray wbGainsArr,
        jfloatArray camToSrgbMatArr,
        jfloat detailStrength,
        jint colorProfile,
        jobject outBitmap) {
    (void) thiz;
    auto *s = reinterpret_cast<RawSession *>(ptr);
    if (!s || s->frames.empty()) return 0;

    AndroidBitmapInfo info;
    if (AndroidBitmap_getInfo(env, outBitmap, &info) != ANDROID_BITMAP_RESULT_SUCCESS) return 0;
    if (static_cast<int>(info.width) != s->w || static_cast<int>(info.height) != s->h) return 0;

    void *pixels = nullptr;
    if (AndroidBitmap_lockPixels(env, outBitmap, &pixels) != ANDROID_BITMAP_RESULT_SUCCESS) return 0;

    int w = s->w, h = s->h;
    int hw = w / 2, hh = h / 2;
    int n = static_cast<int>(s->frames.size());

    // 1. Rileva stelle e allinea ogni frame rispetto al frame 0 (compensa rotazione terrestre + micro-deriva!)
    std::vector<int> shiftX(n, 0), shiftY(n, 0);
    if (n > 1) {
        std::vector<StarPoint> refStars = detectStarsHalfG(s->frames[0].halfG, hw, hh);
        for (int k = 1; k < n; ++k) {
            std::vector<StarPoint> tgtStars = detectStarsHalfG(s->frames[k].halfG, hw, hh);
            int dxh = 0, dyh = 0;
            estimateStarShiftHalfG(refStars, tgtStars, dxh, dyh);
            // x2 per passi SEMPRE PARI su Bayer (preserva il pattern CFA!)
            shiftX[k] = dxh * 2;
            shiftY[k] = dyh * 2;
            RLOGI("Astro star align frame #%d: refStars=%zu tgtStars=%zu -> shift=(%d,%d)",
                  k, refStars.size(), tgtStars.size(), shiftX[k], shiftY[k]);
        }
    }

    // 2. Sigma-Clipped Linear Bayer Stack (elimina satelliti, aerei, raggi cosmici e hot pixel!)
    size_t nPix = static_cast<size_t>(w) * h;
    std::vector<float> stackedBayer(nPix);
    if (n == 1) {
        stackedBayer = s->frames[0].bayer;
    } else {
        rawParallelFor(h, [&](int ys, int ye) {
            float vals[16];
            for (int y = ys; y < ye; ++y) {
                size_t row = static_cast<size_t>(y) * w;
                for (int x = 0; x < w; ++x) {
                    int cnt = 0;
                    for (int k = 0; k < n && cnt < 16; ++k) {
                        int sx = x + shiftX[k];
                        int sy = y + shiftY[k];
                        if (sx >= 0 && sx < w && sy >= 0 && sy < h) {
                            vals[cnt++] = s->frames[k].bayer[static_cast<size_t>(sy) * w + sx];
                        }
                    }
                    if (cnt == 0) {
                        stackedBayer[row + x] = s->frames[0].bayer[row + x];
                        continue;
                    }
                    if (cnt <= 2) {
                        float sum = 0.0f;
                        for (int i = 0; i < cnt; ++i) sum += vals[i];
                        stackedBayer[row + x] = sum / static_cast<float>(cnt);
                        continue;
                    }
                    // Calcola mediana e MAD per sigma-clipping (rifiuta scie aerei/hot pixel!)
                    std::sort(vals, vals + cnt);
                    float med = vals[cnt / 2];
                    float mad = std::max(0.008f, std::fabs(vals[(cnt * 3) / 4] - vals[cnt / 4]) * 0.75f);
                    float sum = 0.0f;
                    int kept = 0;
                    for (int i = 0; i < cnt; ++i) {
                        if (std::fabs(vals[i] - med) <= 2.6f * mad) {
                            sum += vals[i];
                            kept++;
                        }
                    }
                    stackedBayer[row + x] = (kept > 0) ? (sum / static_cast<float>(kept)) : med;
                }
            }
        });
    }

    // 3. Demosaicing Malvar 5x5 + WB + Anti-Magenta + CCM ForwardMatrix
    std::vector<float> linRgb = demosaicMalvar5x5(stackedBayer, w, h, s->cfa);

    float wb[3] = {1.8f, 1.0f, 1.6f};
    if (wbGainsArr && env->GetArrayLength(wbGainsArr) >= 3) {
        env->GetFloatArrayRegion(wbGainsArr, 0, 3, wb);
    }
    float ccm[9] = {1, 0, 0, 0, 1, 0, 0, 0, 1};
    if (camToSrgbMatArr && env->GetArrayLength(camToSrgbMatArr) >= 9) {
        env->GetFloatArrayRegion(camToSrgbMatArr, 0, 9, ccm);
    }
    float wbNorm = 1.0f / std::max(0.1f, std::min(wb[0], std::min(wb[1], wb[2])));
    float nWbR = wb[0] * wbNorm, nWbG = wb[1] * wbNorm, nWbB = wb[2] * wbNorm;

    rawParallelFor(h, [&](int ys, int ye) {
        for (int y = ys; y < ye; ++y) {
            size_t row = static_cast<size_t>(y) * w;
            for (int x = 0; x < w; ++x) {
                size_t i3 = (row + x) * 3;
                float rawR = linRgb[i3], rawG = linRgb[i3 + 1], rawB = linRgb[i3 + 2];
                float cr = rawR * nWbR, cg = rawG * nWbG, cb = rawB * nWbB;
                float rawMax = std::max(rawR, std::max(rawG, rawB));
                if (rawMax > 0.90f) {
                    float sf = rClampf((rawMax - 0.90f) / 0.14f, 0.0f, 1.0f);
                    float mc = std::max(cr, std::max(cg, cb));
                    cr = cr * (1.0f - sf) + mc * sf;
                    cg = cg * (1.0f - sf) + mc * sf;
                    cb = cb * (1.0f - sf) + mc * sf;
                }
                linRgb[i3]     = std::max(0.0f, ccm[0] * cr + ccm[1] * cg + ccm[2] * cb);
                linRgb[i3 + 1] = std::max(0.0f, ccm[3] * cr + ccm[4] * cg + ccm[5] * cb);
                linRgb[i3 + 2] = std::max(0.0f, ccm[6] * cr + ccm[7] * cg + ccm[8] * cb);
            }
        }
    });

    // 4. Neutralizzazione fondo cielo (doma inquinamento luminoso arancione preservando colori stelle/Via Lattea!)
    std::vector<float> skyR, skyG, skyB;
    skyR.reserve(8192); skyG.reserve(8192); skyB.reserve(8192);
    for (size_t i = 0; i < nPix; i += 37) {
        skyR.push_back(linRgb[i * 3]);
        skyG.push_back(linRgb[i * 3 + 1]);
        skyB.push_back(linRgb[i * 3 + 2]);
    }
    size_t p18 = (skyR.size() * 18) / 100;
    std::nth_element(skyR.begin(), skyR.begin() + p18, skyR.end());
    std::nth_element(skyG.begin(), skyG.begin() + p18, skyG.end());
    std::nth_element(skyB.begin(), skyB.begin() + p18, skyB.end());
    float bgR = skyR[p18], bgG = skyG[p18], bgB = skyB[p18];
    float bgMin = std::min(bgR, std::min(bgG, bgB));
    // Sottrae delicatamente il piedistallo in eccesso (65% dell'inquinamento luminoso) lasciando cielo blu-nero naturale
    float subR = std::max(0.0f, bgR - bgMin * 0.85f) * 0.65f + bgMin * 0.45f;
    float subG = std::max(0.0f, bgG - bgMin * 0.85f) * 0.65f + bgMin * 0.45f;
    float subB = std::max(0.0f, bgB - bgMin * 0.90f) * 0.55f + bgMin * 0.40f;

    // 5. Asinh Astro Stretch (standard PixInsight: fa emergere Via Lattea/nebulose senza gonfiare le stelle!)
    constexpr float BETA = 12.0f;
    const float invAsinhBeta = 1.0f / std::asinh(BETA);
    const float astroGain = 2.6f;

    std::vector<float> srgb(nPix * 3);
    std::vector<float> srgbY(nPix);

    rawParallelFor(h, [&](int ys, int ye) {
        for (int y = ys; y < ye; ++y) {
            size_t row = static_cast<size_t>(y) * w;
            for (int x = 0; x < w; ++x) {
                size_t i = row + x;
                size_t i3 = i * 3;
                float r = std::max(0.0f, linRgb[i3] - subR) * astroGain;
                float g = std::max(0.0f, linRgb[i3 + 1] - subG) * astroGain;
                float b = std::max(0.0f, linRgb[i3 + 2] - subB) * astroGain;

                float lum = 0.2126f * r + 0.7152f * g + 0.0722f * b;
                if (lum > 1e-6f) {
                    float stretched = std::asinh(BETA * lum) * invAsinhBeta;
                    float sc = stretched / lum;
                    r = rClampf(r * sc, 0.0f, 1.0f);
                    g = rClampf(g * sc, 0.0f, 1.0f);
                    b = rClampf(b * sc, 0.0f, 1.0f);
                }
                srgb[i3]     = linearToSrgb(r);
                srgb[i3 + 1] = linearToSrgb(g);
                srgb[i3 + 2] = linearToSrgb(b);
                srgbY[i] = 0.299f * srgb[i3] + 0.587f * srgb[i3 + 1] + 0.114f * srgb[i3 + 2];
            }
        }
    });

    std::vector<float> blurY = blurGray5x5(srgbY, w, h);
    std::vector<float> coarseY = buildSmoothLocalIllum(srgbY, w, h);
    auto *dstArgb = static_cast<uint32_t *>(pixels);
    float effSharp = detailStrength * 0.65f;

    rawParallelFor(h, [&](int ys, int ye) {
        for (int y = ys; y < ye; ++y) {
            size_t row = static_cast<size_t>(y) * w;
            for (int x = 0; x < w; ++x) {
                size_t i = row + x;
                size_t i3 = i * 3;
                float r = srgb[i3], g = srgb[i3 + 1], b = srgb[i3 + 2];
                if (colorProfile != 0) {
                    disint_grade::applyProPhotoGrade(r, g, b, blurY[i], coarseY[i], colorProfile);
                } else {
                    // Cielo profondo pulito + stelle puntiformi brillanti
                    float y = 0.299f * r + 0.587f * g + 0.114f * b;
                    float toe = rClampf((y - 0.015f) / 0.985f, 0.0f, 1.0f);
                    if (y > 1e-4f) {
                        float sc = toe / y;
                        r *= sc; g *= sc; b *= sc;
                    }
                }
                if (effSharp > 0.02f) {
                    float dy = srgbY[i] - blurY[i];
                    float mask = rClampf((std::fabs(dy) - 0.018f) * 24.0f, 0.0f, 1.0f);
                    float d = rClampf(dy * effSharp * mask, -0.12f, 0.12f);
                    r = rClampf(r + d, 0.0f, 1.0f);
                    g = rClampf(g + d, 0.0f, 1.0f);
                    b = rClampf(b + d, 0.0f, 1.0f);
                }
                dstArgb[i] = (0xFFu << 24) | (static_cast<uint32_t>(rClampU8(b * 255.0f)) << 16) |
                             (static_cast<uint32_t>(rClampU8(g * 255.0f)) << 8) | static_cast<uint32_t>(rClampU8(r * 255.0f));
            }
        }
    });

    AndroidBitmap_unlockPixels(env, outBitmap);
    return n;
}

JNIEXPORT void JNICALL
Java_it_disint_camera_RawHdrNative_releaseRawSession(JNIEnv *env, jobject thiz, jlong ptr) {
    (void) env;
    (void) thiz;
    auto *s = reinterpret_cast<RawSession *>(ptr);
    delete s;
}

} // extern "C"

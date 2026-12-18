#pragma once

#include <algorithm>
#include <cmath>

namespace disint_tone {

/**
 * Curva dei toni per lo sviluppo RAW (luce lineare scena -> luce lineare display, poi encoding sRGB).
 *
 * Lavora in stop rispetto al grigio medio (e = log2(x / 0.18)):
 *  - il grigio medio 0.18 resta 0.18 (l'esposizione complessiva non cambia);
 *  - sotto il grigio: potenza con pendenza log-log [contrast] -> ombre profonde e neri veri senza schiacciarle;
 *  - sopra il grigio: spalla Hermite cubica che parte con la stessa pendenza [contrast] e arriva
 *    a 1.0 (bianco pieno) esattamente al livello di clipping [whiteLin], con pendenza finale [endSlope].
 *
 * Il bianco e' agganciato al clipping reale del sensore: le alte luci bruciate diventano bianche
 * (non grigio chiaro) e tutta la gamma disponibile sopra il grigio viene usata.
 * La curva e' monotona (vincolo di Fritsch-Carlson) per ogni whiteLin ammesso.
 */
class ToneCurve {
public:
    static constexpr float kMidGray = 0.18f;
    static constexpr float kMinWhite = 0.8f;
    static constexpr float kMaxWhite = 6.0f;

    explicit ToneCurve(float whiteLin, float contrast = 1.30f, float endSlope = 0.35f)
            : contrast_(contrast), endSlope_(endSlope) {
        float wl = whiteLin;
        if (!(wl > kMinWhite)) wl = kMinWhite;   // gestisce anche NaN
        if (wl > kMaxWhite) wl = kMaxWhite;
        white_ = wl;
        whiteStops_ = std::log2(wl / kMidGray);
        outStops_ = std::log2(1.0f / kMidGray);
        // Fritsch-Carlson: alpha^2 + beta^2 <= 9 garantisce una spalla monotona
        float a = whiteStops_ * contrast_ / outStops_;
        float b = whiteStops_ * endSlope_ / outStops_;
        float r2 = a * a + b * b;
        float tau = (r2 > 9.0f) ? 3.0f / std::sqrt(r2) : 1.0f;
        startSlopeHi_ = contrast_ * tau;
        endSlopeHi_ = endSlope_ * tau;
    }

    float operator()(float x) const {
        if (!(x > 0.0f)) return 0.0f;          // 0, negativi e NaN -> nero
        if (x >= white_) return 1.0f;
        float e = std::log2(x / kMidGray);
        float u;
        if (e <= 0.0f) {
            u = contrast_ * e;
        } else {
            float t = e / whiteStops_;
            float t2 = t * t;
            float t3 = t2 * t;
            u = (t3 - 2.0f * t2 + t) * whiteStops_ * startSlopeHi_
              + (-2.0f * t3 + 3.0f * t2) * outStops_
              + (t3 - t2) * whiteStops_ * endSlopeHi_;
        }
        return std::min(1.0f, kMidGray * std::exp2(u));
    }

    float white() const { return white_; }

private:
    float contrast_;
    float endSlope_;
    float white_ = 1.0f;
    float whiteStops_ = 1.0f;
    float outStops_ = 1.0f;
    float startSlopeHi_ = 1.0f;
    float endSlopeHi_ = 0.0f;
};

} // namespace disint_tone

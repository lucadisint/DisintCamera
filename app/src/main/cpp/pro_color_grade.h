#pragma once

#include <algorithm>
#include <cmath>

namespace disint_grade {

inline float clampf(float v, float lo, float hi) {
    return v < lo ? lo : (v > hi ? hi : v);
}

/**
 * Sviluppo fotografico pro stile Lightroom/Capture One per singolo pixel sRGB [0..1]:
 *  - profile 0: Neutro      (fedeltà naturale + neri puliti + highlight roll-off + clarity lieve)
 *  - profile 1: Tramonto    (split-toning oro/ambra su luci/mezzitoni + ombre pulite fresche + roll-off sole)
 *  - profile 2: Alba        (split-toning rosa-pesca/oro delicato sulle luci + ombre azzurro-mattino fresche)
 *  - profile 3: Mare        (effetto polarizzatore CPL: abbatte abbaglio, approfondisce blu/turchese)
 *  - profile 4: Montagna    (dehaze anti-foschia alpino + verdi bosco ricchi + clarity rocce/creste)
 *
 * Parametri:
 *  - r, g, b: pixel sRGB in ingresso [0..1] (modificati in-place)
 *  - localBlurY: luminanza locale sfocata 5x5 (per Clarity sui mezzitoni)
 *  - localCoarseY: luminanza morbida a largo raggio (opzionale, per Dehaze/contrast; se < 0 usa localBlurY)
 *  - skipHighlightRollOff: true quando l'immagine ha gia' una curva dei toni con spalla (sviluppo RAW):
 *    il roll-off riporterebbe il bianco 1.0 a ~0.92 (235/255)
 */
inline void applyProPhotoGrade(
        float &r, float &g, float &b,
        float localBlurY,
        float localCoarseY,
        int profile,
        bool skipHighlightRollOff = false) {

    r = clampf(r, 0.0f, 1.25f);
    g = clampf(g, 0.0f, 1.25f);
    b = clampf(b, 0.0f, 1.25f);

    // Profilo 0 ("☀ Neutro"): FEDELTÀ COLORIMETRICA PURA (grading nullo per massima fedeltà DNG 1.4!)
    // Applica solo una leggerissima micro-clarity sui mezzitoni per tridimensionalità, zero alterazioni di tinta/saturazione!
    if (profile == 0) {
        r = clampf(r, 0.0f, 1.0f);
        g = clampf(g, 0.0f, 1.0f);
        b = clampf(b, 0.0f, 1.0f);
        float y = 0.299f * r + 0.587f * g + 0.114f * b;
        float refBlur = (localCoarseY >= 0.0f) ? (0.65f * localBlurY + 0.35f * localCoarseY) : localBlurY;
        float midBell = 4.0f * y * (1.0f - y);
        float delta = clampf((y - refBlur) * 0.07f * midBell, -0.04f, 0.04f);
        r = clampf(r + delta, 0.0f, 1.0f);
        g = clampf(g + delta, 0.0f, 1.0f);
        b = clampf(b + delta, 0.0f, 1.0f);
        return;
    }

    // 1. Highlight Roll-Off filmico morbido (sopra 0.78 comprime dolcemente preservando il colore!)
    auto rollOff = [](float v, float knee) -> float {
        if (v <= knee) return v;
        float span = 1.0f - knee;
        float t = (v - knee) / span;
        return knee + span * (t / (1.0f + 0.55f * t));
    };
    float knee = (profile == 1 || profile == 2) ? 0.74f : 0.78f;
    float lum0 = 0.299f * r + 0.587f * g + 0.114f * b;
    if (!skipHighlightRollOff && lum0 > knee) {
        float mapped = rollOff(lum0, knee);
        float sc = mapped / (lum0 + 1e-6f);
        r *= sc;
        g *= sc;
        b *= sc;
    }

    r = clampf(r, 0.0f, 1.0f);
    g = clampf(g, 0.0f, 1.0f);
    b = clampf(b, 0.0f, 1.0f);

    float y = 0.299f * r + 0.587f * g + 0.114f * b;
    float refBlur = (localCoarseY >= 0.0f) ? (0.65f * localBlurY + 0.35f * localCoarseY) : localBlurY;

    // 2. Dehaze anti-foschia reale (Montagna = forte, Mare = leggero sull'orizzonte)
    if (profile == 4 || profile == 3) {
        float minC = std::min(r, std::min(g, b));
        // La foschia ha alto minC (colore slavato verso il bianco-azzurro) e bassa saturazione
        float maxC = std::max(r, std::max(g, b));
        float sat = (maxC > 1e-4f) ? ((maxC - minC) / maxC) : 0.0f;
        float hazeWeight = (1.0f - clampf(sat * 1.6f, 0.0f, 1.0f)) * clampf((minC - 0.14f) * 2.2f, 0.0f, 1.0f);
        float dehazeAmt = (profile == 4) ? (0.11f * hazeWeight) : (0.045f * hazeWeight);
        // Sottrae leggermente più blu/ciano (velo atmosferico Rayleigh!) e recupera contrasto
        r = clampf((r - dehazeAmt * 0.72f) / (1.0f - dehazeAmt * 0.65f), 0.0f, 1.0f);
        g = clampf((g - dehazeAmt * 0.85f) / (1.0f - dehazeAmt * 0.72f), 0.0f, 1.0f);
        b = clampf((b - dehazeAmt * 1.08f) / (1.0f - dehazeAmt * 0.80f), 0.0f, 1.0f);
        y = 0.299f * r + 0.587f * g + 0.114f * b;
    }

    // 3. Midtone Clarity (micro-contrasto locale pesato a campana SOLO sui mezzitoni -> ZERO rumore ombre!)
    float midBell = 4.0f * y * (1.0f - y); // 1.0 a y=0.5, 0.0 su neri e bianchi puri
    float clarityAmt = (profile == 4) ? 0.34f
                     : (profile == 3) ? 0.24f
                     : (profile == 1 || profile == 2) ? 0.20f
                     : 0.14f;
    float clarityDelta = clampf((y - refBlur) * clarityAmt * midBell, -0.09f, 0.09f);
    r = clampf(r + clarityDelta, 0.0f, 1.0f);
    g = clampf(g + clarityDelta, 0.0f, 1.0f);
    b = clampf(b + clarityDelta, 0.0f, 1.0f);
    y = 0.299f * r + 0.587f * g + 0.114f * b;

    // 4. Split-Toning & Grading selettivo per profilo (MAI una tinta piatta uniforme!)
    if (profile == 1) {
        // TRAMONTO: Split-Toning oro/ambra caldo su luci/mezzitoni + ombre pulite fresche
        float hiMidMask = clampf((y - 0.22f) / 0.55f, 0.0f, 1.0f) * (1.0f - 0.35f * clampf((y - 0.85f) / 0.15f, 0.0f, 1.0f));
        float shadowMask = clampf((0.30f - y) / 0.30f, 0.0f, 1.0f) * clampf(y / 0.06f, 0.0f, 1.0f);

        r += 0.056f * hiMidMask;
        g += 0.017f * hiMidMask;
        b -= 0.048f * hiMidMask;

        r -= 0.010f * shadowMask;
        b += 0.014f * shadowMask;
    } else if (profile == 2) {
        // ALBA: Split-Toning autentico da prima luce!
        // Luci e mezzitoni rosa-pesca/oro delicato; ombre azzurro-freddo cristallino del mattino!
        float hiMidMask = clampf((y - 0.25f) / 0.52f, 0.0f, 1.0f) * (1.0f - 0.30f * clampf((y - 0.86f) / 0.14f, 0.0f, 1.0f));
        float shadowMask = clampf((0.36f - y) / 0.36f, 0.0f, 1.0f) * clampf(y / 0.05f, 0.0f, 1.0f);

        // Luci/mezzitoni -> rosa-pesca dorato morbido (NON arancione pesante!)
        r += 0.052f * hiMidMask;
        g += 0.010f * hiMidMask;
        b -= 0.012f * hiMidMask;

        // Ombre -> azzurro fresco mattutino pulitissimo
        r -= 0.016f * shadowMask;
        g += 0.004f * shadowMask;
        b += 0.028f * shadowMask;
    } else if (profile == 3) {
        // MARE (Effetto Polarizzatore CPL):
        // Abbassa leggermente l'abbaglio sui blu/ciano luminosi e ne esalta profondità e trasparenza acqua!
        float blueDominance = clampf((b - r) * 2.6f, 0.0f, 1.0f);
        float aquaDominance = clampf((std::min(g, b) - r) * 3.0f, 0.0f, 1.0f);
        float cplMask = std::max(blueDominance, aquaDominance);
        // Scurisce leggermente i riflessi bianchi del cielo/mare come un polarizzatore ruotato (+profondità)
        float glareCut = 1.0f - 0.075f * cplMask * clampf((y - 0.35f) / 0.65f, 0.0f, 1.0f);
        r = r * glareCut - 0.018f * cplMask;
        g = g * glareCut + 0.012f * aquaDominance;
        b = b * glareCut + 0.032f * cplMask;
    } else if (profile == 4) {
        // MONTAGNA: Verdi alpini ricchi (boschi/prati), cielo terso, neve pura!
        float greenDom = clampf((g - std::max(r, b)) * 3.2f, 0.0f, 1.0f);
        float blueSky = clampf((b - r) * 2.4f, 0.0f, 1.0f) * clampf((y - 0.30f) / 0.60f, 0.0f, 1.0f);
        g += 0.028f * greenDom;
        r -= 0.008f * greenDom;
        b += 0.020f * blueSky;
        r -= 0.010f * blueSky;
    }

    r = clampf(r, 0.0f, 1.0f);
    g = clampf(g, 0.0f, 1.0f);
    b = clampf(b, 0.0f, 1.0f);

    // 5. Vibrance Selettiva per i profili creativi (1=Tramonto, 2=Alba, 3=Mare, 4=Montagna)
    float maxC = std::max(r, std::max(g, b));
    float minC = std::min(r, std::min(g, b));
    float curSat = (maxC > 1e-4f) ? ((maxC - minC) / maxC) : 0.0f;
    float baseSat = 1.06f;
    float vibBase = (profile == 1 || profile == 2 || profile == 3) ? 0.20f : 0.16f;
    float vibGain = baseSat + vibBase * (1.0f - curSat) * (1.0f - curSat);
    float y2 = 0.299f * r + 0.587f * g + 0.114f * b;
    r = clampf(y2 + (r - y2) * vibGain, 0.0f, 1.0f);
    g = clampf(y2 + (g - y2) * vibGain, 0.0f, 1.0f);
    b = clampf(y2 + (b - y2) * vibGain, 0.0f, 1.0f);

    // 6. Micro-rifinitura contrasto morbida (leggera, perché la curva filmica con toe è già nel RAW!)
    float sCurveWeight = 0.10f;
    auto cleanTone = [sCurveWeight](float v) -> float {
        v = clampf(v, 0.0f, 1.0f);
        float s = v * v * (3.0f - 2.0f * v);
        return clampf(v * (1.0f - sCurveWeight) + s * sCurveWeight, 0.0f, 1.0f);
    };
    r = cleanTone(r);
    g = cleanTone(g);
    b = cleanTone(b);
}

} // namespace disint_grade

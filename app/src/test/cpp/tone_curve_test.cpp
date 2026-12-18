// Test della curva dei toni (app/src/main/cpp/tone_curve.h), senza Android.
// Compilazione ed esecuzione (anche in CI):
//   g++ -std=c++17 -O1 -Wall -Wextra -Iapp/src/main/cpp app/src/test/cpp/tone_curve_test.cpp -o tone_curve_test
//   ./tone_curve_test

#include "tone_curve.h"

#include <cmath>
#include <cstdio>
#include <limits>

static int failures = 0;

static void check(bool ok, const char *what, double got, double expected) {
    if (!ok) {
        std::printf("FAIL  %s: ottenuto %.5f, atteso %.5f\n", what, got, expected);
        failures++;
    }
}

static void near(double got, double expected, double tol, const char *what) {
    check(std::fabs(got - expected) <= tol, what, got, expected);
}

static double srgb8(double lin) {
    double v = lin <= 0.0031308 ? 12.92 * lin : 1.055 * std::pow(lin, 1.0 / 2.4) - 0.055;
    return 255.0 * v;
}

// Curva precedente, per confronto
static double oldCurve(double x) {
    if (x <= 0) return 0;
    double xp = std::pow(x, 1.38);
    return xp / (xp + 0.4270);
}

static double logSlope(const disint_tone::ToneCurve &f, float x) {
    const float h = 1e-3f;
    return (std::log(f(x * (1 + h))) - std::log(f(x))) / std::log(1.0 + h);
}

int main() {
    const float whites[] = {0.5f, 0.8f, 1.0f, 1.2f, 1.4f, 1.8f, 2.5f, 4.0f, 6.0f, 20.0f};

    for (float w : whites) {
        disint_tone::ToneCurve f(w);
        char msg[96];

        std::snprintf(msg, sizeof msg, "W=%.1f grigio medio invariato", w);
        near(f(0.18f), 0.18, 2e-4, msg);

        std::snprintf(msg, sizeof msg, "W=%.1f bianco pieno al clipping", w);
        near(f(f.white()), 1.0, 1e-6, msg);
        near(f(f.white() * 0.9999f), 1.0, 2e-3, msg);

        std::snprintf(msg, sizeof msg, "W=%.1f contrasto mezzitoni 1.30", w);
        near(logSlope(f, 0.17f), 1.30, 0.02, msg);

        // Monotona e in [0,1] su tutto l'intervallo
        float prev = 0.0f;
        bool mono = true, inRange = true;
        for (int i = 0; i <= 4000; ++i) {
            float x = 1e-4f * std::pow(10.0f, i / 4000.0f * 5.0f);  // 1e-4 .. 10
            float y = f(x);
            if (y < prev - 1e-6f) mono = false;
            if (y < 0.0f || y > 1.0f) inRange = false;
            prev = y;
        }
        std::snprintf(msg, sizeof msg, "W=%.1f monotona", w);
        check(mono, msg, mono, 1);
        std::snprintf(msg, sizeof msg, "W=%.1f valori in [0,1]", w);
        check(inRange, msg, inRange, 1);

        // Ombre: non schiacciate rispetto alla curva precedente (entro 1.5 livelli su 255)
        std::snprintf(msg, sizeof msg, "W=%.1f ombre 0.01 come prima", w);
        near(srgb8(f(0.01f)), srgb8(oldCurve(0.01)), 1.5, msg);
        std::snprintf(msg, sizeof msg, "W=%.1f ombre 0.045 come prima", w);
        near(srgb8(f(0.045f)), srgb8(oldCurve(0.045)), 3.0, msg);
    }

    // Ingressi anomali
    disint_tone::ToneCurve f(1.4f);
    near(f(0.0f), 0.0, 0.0, "zero -> nero");
    near(f(-0.3f), 0.0, 0.0, "negativo -> nero");
    near(f(std::numeric_limits<float>::quiet_NaN()), 0.0, 0.0, "NaN -> nero");
    near(f(50.0f), 1.0, 0.0, "oltre il clipping -> bianco");
    disint_tone::ToneCurve fNan(std::numeric_limits<float>::quiet_NaN());
    near(fNan(0.18f), 0.18, 2e-4, "whiteLin NaN -> curva valida");

    // Esposizione tipica (baseGain ~1.4): bianchi e luci piu' luminosi della curva precedente
    near(srgb8(f(0.9f)) - srgb8(oldCurve(0.9)) >= 15.0 ? 1 : 0, 1, 0, "luce 0.9 almeno +15 livelli");
    near(srgb8(f(0.36f)) > srgb8(oldCurve(0.36)) ? 1 : 0, 1, 0, "luci 0.36 piu' luminose");
    near(srgb8(f(1.4f)), 255.0, 0.5, "clipping -> 255");

    if (failures == 0) {
        std::printf("tone_curve_test: tutti i test superati\n");
        return 0;
    }
    std::printf("tone_curve_test: %d test falliti\n", failures);
    return 1;
}

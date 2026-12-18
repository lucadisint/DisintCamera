package it.disint.camera

import java.util.Locale
import kotlin.math.abs

/**
 * Matematica colore DNG 1.4 (Cap. 6) senza dipendenze Android, cosi' e' verificabile con test JUnit
 * sulla JVM (app/src/test). CameraController estrae le matrici da CameraCharacteristics e chiama
 * [computeCamToSrgb].
 *
 * Tutte le matrici 3x3 sono FloatArray(9) in ordine row-major (come ColorSpaceTransform.copyElements()).
 *
 * CATENA ESATTA ADOBE DNG 1.4 + ANDROID AOSP DngCreator:
 * 1) CM1/2, FM1/2 e CC1/2 (SENSOR_CALIBRATION_TRANSFORM1/2) interpolati in MIRED (1/T), mai estrapolati.
 * 2) Punto di bianco xy -> CCT (McCamy) risolto iterativamente da CameraNeutral fino a convergenza (p.81).
 * 3) Con ForwardMatrix (p.82):
 *      ReferenceNeutral = inv(CC) * CameraNeutral
 *      CameraToXYZ_D50  = FM * D * inv(CC)
 *      CameraWBToSrgb   = XYZ_D50->sRGB(Bradford) * FM * (D * inv(CC) * inv(D_wb))
 *    Senza ForwardMatrix (p.81): CameraToXYZ_D50 = Bradford(bianco scena -> D50) * inv(CC * CM).
 */
object DngColorMath {

    /** Codici illuminante EXIF LightSource (identici a CameraMetadata.SENSOR_REFERENCE_ILLUMINANT1_*). */
    object Illuminant {
        const val DAYLIGHT = 1
        const val FLUORESCENT = 2
        const val TUNGSTEN = 3
        const val FLASH = 4
        const val FINE_WEATHER = 9
        const val CLOUDY_WEATHER = 10
        const val SHADE = 11
        const val DAYLIGHT_FLUORESCENT = 12
        const val DAY_WHITE_FLUORESCENT = 13
        const val COOL_WHITE_FLUORESCENT = 14
        const val WHITE_FLUORESCENT = 15
        const val STANDARD_A = 17
        const val STANDARD_B = 18
        const val STANDARD_C = 19
        const val D55 = 20
        const val D65 = 21
        const val D75 = 22
        const val D50 = 23
        const val ISO_STUDIO_TUNGSTEN = 24
    }

    val IDENTITY: FloatArray get() = floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f)

    /** Bianco D50 (XYZ, Y=1) usato dalla specifica DNG come spazio di connessione. */
    val D50_WHITE: FloatArray get() = floatArrayOf(0.96429f, 1f, 0.82510f)

    /** XYZ D50 -> sRGB lineare D65, con adattamento Bradford incluso (Lindbloom). */
    val XYZ_D50_TO_SRGB: FloatArray
        get() = floatArrayOf(
             3.1338561f, -1.6168667f, -0.4906146f,
            -0.9787684f,  1.9161415f,  0.0334540f,
             0.0719453f, -0.2289914f,  1.4052427f
        )

    private val BRADFORD_MA = floatArrayOf(
         0.8951f,  0.2664f, -0.1614f,
        -0.7502f,  1.7135f,  0.0367f,
         0.0389f, -0.0685f,  1.0296f
    )

    /** Risultato di [computeCamToSrgb]. [matrix] null = mancano sia FM sia CM: il chiamante usa il fallback. */
    class Result(
        val matrix: FloatArray?,
        val diag: String,
        val cct: Float,
        val w1: Float,
        val iterations: Int
    )

    /** Esito della ricerca del punto di bianco. */
    class WhitePoint(val cct: Float, val w1: Float, val iterations: Int, val converged: Boolean)

    // ---------------------------------------------------------------- algebra 3x3

    fun mul3x3(a: FloatArray, b: FloatArray): FloatArray {
        val res = FloatArray(9)
        for (r in 0..2) {
            for (c in 0..2) {
                res[r * 3 + c] = a[r * 3 + 0] * b[0 * 3 + c] + a[r * 3 + 1] * b[1 * 3 + c] + a[r * 3 + 2] * b[2 * 3 + c]
            }
        }
        return res
    }

    fun mulMatVec(m: FloatArray, v: FloatArray): FloatArray = floatArrayOf(
        m[0] * v[0] + m[1] * v[1] + m[2] * v[2],
        m[3] * v[0] + m[4] * v[1] + m[5] * v[2],
        m[6] * v[0] + m[7] * v[1] + m[8] * v[2]
    )

    fun invert3x3(m: FloatArray): FloatArray? {
        val a = m[0]; val b = m[1]; val c = m[2]
        val d = m[3]; val e = m[4]; val f = m[5]
        val g = m[6]; val h = m[7]; val i = m[8]
        val det = a * (e * i - f * h) - b * (d * i - f * g) + c * (d * h - e * g)
        if (abs(det) < 1e-5f) return null
        val invD = 1.0f / det
        return floatArrayOf(
            (e * i - f * h) * invD, (c * h - b * i) * invD, (b * f - c * e) * invD,
            (f * g - d * i) * invD, (a * i - c * g) * invD, (c * d - a * f) * invD,
            (d * h - e * g) * invD, (b * g - a * h) * invD, (a * e - b * d) * invD
        )
    }

    /** Interpolazione lineare: w1 = peso della matrice 1. */
    fun interpMat(m1: FloatArray, m2: FloatArray, w1: Float): FloatArray =
        FloatArray(9) { i -> m1[i] * w1 + m2[i] * (1f - w1) }

    fun rowSums(m: FloatArray): FloatArray = floatArrayOf(
        m[0] + m[1] + m[2],
        m[3] + m[4] + m[5],
        m[6] + m[7] + m[8]
    )

    // ---------------------------------------------------------------- colorimetria

    /** CCT esatte da specifica EXIF / DNG 1.4. Fluorescenti: centro dell'intervallo CCT EXIF. */
    fun illuminantKelvin(ill: Int): Float = when (ill) {
        Illuminant.STANDARD_A, Illuminant.TUNGSTEN -> 2856f
        Illuminant.ISO_STUDIO_TUNGSTEN -> 3200f
        Illuminant.WHITE_FLUORESCENT -> 3450f                                     // 3200-3700
        Illuminant.FLUORESCENT, Illuminant.COOL_WHITE_FLUORESCENT -> 4200f        // 3900-4500
        Illuminant.DAY_WHITE_FLUORESCENT -> 5000f                                 // 4600-5400
        Illuminant.DAYLIGHT_FLUORESCENT -> 6400f                                  // 5700-7100
        Illuminant.STANDARD_B -> 4874f
        Illuminant.D50 -> 5003f
        Illuminant.D55, Illuminant.DAYLIGHT, Illuminant.FINE_WEATHER, Illuminant.FLASH -> 5503f
        Illuminant.D65, Illuminant.CLOUDY_WEATHER -> 6504f
        Illuminant.STANDARD_C -> 6774f
        Illuminant.D75, Illuminant.SHADE -> 7504f
        else -> 5003f
    }

    /** CCT da cromaticita' xy (McCamy 1992), limitata a 1800..14000 K. */
    fun mccamyCct(x: Float, y: Float): Float {
        val denom = (0.1858f - y).let { if (abs(it) < 1e-4f) 1e-4f else it }
        val n = (x - 0.3320f) / denom
        return (449f * n * n * n + 3525f * n * n + 6823.3f * n + 5520.33f).coerceIn(1800f, 14000f)
    }

    /** Peso mired della matrice 1, limitato a [0,1] (fuori intervallo si usa la matrice piu' vicina). */
    fun miredWeight(cct: Float, t1: Float, t2: Float): Float {
        val invT1 = 1.0f / t1
        val invT2 = 1.0f / t2
        if (abs(invT1 - invT2) <= 1e-6f) return 0.5f
        return ((1.0f / cct - invT2) / (invT1 - invT2)).coerceIn(0f, 1f)
    }

    /** Adattamento cromatico lineare di Bradford: bianco sorgente (XYZ, Y=1) -> D50. */
    fun bradfordToD50(srcWhite: FloatArray): FloatArray {
        val maInv = invert3x3(BRADFORD_MA) ?: return IDENTITY
        val s = mulMatVec(BRADFORD_MA, srcWhite)
        val d = mulMatVec(BRADFORD_MA, D50_WHITE)
        if (abs(s[0]) < 1e-6f || abs(s[1]) < 1e-6f || abs(s[2]) < 1e-6f) return IDENTITY
        val k = floatArrayOf(d[0] / s[0], 0f, 0f, 0f, d[1] / s[1], 0f, 0f, 0f, d[2] / s[2])
        return mul3x3(maInv, mul3x3(k, BRADFORD_MA))
    }

    /**
     * DNG 1.4 p.81: CameraNeutral -> XYZ -> xy -> CCT -> peso mired, ripetuto finche' xy converge.
     * Di norma 3-5 passaggi; con luci estreme e CM1/CM2 molto diverse ne servono fino a ~30.
     */
    fun solveWhitePoint(
        cm1: FloatArray, cm2: FloatArray,
        cc1: FloatArray, cc2: FloatArray,
        t1: Float, t2: Float,
        camNeutral: FloatArray,
        maxIter: Int = 50
    ): WhitePoint {
        var cct = 5003f
        var iterations = 0
        var converged = false
        for (iter in 0 until maxIter) {
            iterations = iter + 1
            val prevCct = cct
            val w1 = miredWeight(cct, t1, t2)
            val xyzToCam = mul3x3(interpMat(cc1, cc2, w1), interpMat(cm1, cm2, w1))
            val camToXyz = invert3x3(xyzToCam) ?: break
            val xyz = mulMatVec(camToXyz, camNeutral)
            val sum = (xyz[0] + xyz[1] + xyz[2]).coerceAtLeast(1e-5f)
            cct = mccamyCct(xyz[0] / sum, xyz[1] / sum)
            if (abs(cct - prevCct) < 0.5f) { converged = true; break }
        }
        return WhitePoint(cct, miredWeight(cct, t1, t2), iterations, converged)
    }

    // ---------------------------------------------------------------- catena completa

    /**
     * Matrice 3x3 che porta il RAW camera GIA' bilanciato (moltiplicato per [wb]) in sRGB lineare D65.
     *
     * @param camNeutral AsShotNeutral (SENSOR_NEUTRAL_COLOR_POINT), es. [rN, gN, bN]
     * @param wb guadagni di bilanciamento applicati prima della matrice, es. [gN/rN, 1, gN/bN]
     */
    fun computeCamToSrgb(
        fm1: FloatArray?, fm2: FloatArray?,
        cm1: FloatArray?, cm2: FloatArray?,
        cc1In: FloatArray?, cc2In: FloatArray?,
        ill1: Int, ill2: Int,
        camNeutral: FloatArray,
        wb: FloatArray
    ): Result {
        val cc1 = cc1In ?: IDENTITY
        val cc2 = cc2In ?: IDENTITY
        val t1 = illuminantKelvin(ill1)
        val t2 = illuminantKelvin(ill2)

        var cct: Float
        var w1: Float
        var iterations = 0
        if (cm1 != null && cm2 != null && abs(1f / t1 - 1f / t2) > 1e-6f) {
            val wp = solveWhitePoint(cm1, cm2, cc1, cc2, t1, t2, camNeutral)
            cct = wp.cct; w1 = wp.w1; iterations = wp.iterations
        } else {
            // Fallback se manca una delle due CM: usa stima dal rapporto WB
            val ratio = (wb[2] / wb[0].coerceAtLeast(0.1f)).coerceIn(0.6f, 2.6f)
            cct = 2856f + ((2.1f - ratio) / (2.1f - 0.85f)).coerceIn(0f, 1f) * (6504f - 2856f)
            w1 = miredWeight(cct, t1, t2)
        }

        val cc = interpMat(cc1, cc2, w1)
        val invCc = invert3x3(cc) ?: IDENTITY
        val ccIsIdentity = (0..8).all { i -> abs(cc[i] - IDENTITY[i]) < 1e-3f }

        // Livello 1 (Esatto DNG 1.4 p.82): FM * D * inv(CC)
        val fm: FloatArray? = when {
            fm1 != null && fm2 != null -> interpMat(fm1, fm2, w1)
            fm1 != null -> fm1
            fm2 != null -> fm2
            else -> null
        }
        if (fm != null) {
            val fmToSrgb = mul3x3(XYZ_D50_TO_SRGB, fm)
            // Se CC != identita', incorpora D * inv(CC) * inv(D_wb) cosi' il C++ riceve gia' la catena esatta
            val finalMat = if (ccIsIdentity) {
                fmToSrgb
            } else {
                val refNeutral = mulMatVec(invCc, camNeutral)
                val dG = refNeutral[1].coerceAtLeast(1e-4f)
                val d = floatArrayOf(
                    dG / refNeutral[0].coerceAtLeast(1e-4f), 0f, 0f,
                    0f, 1f, 0f,
                    0f, 0f, dG / refNeutral[2].coerceAtLeast(1e-4f)
                )
                val invWb = floatArrayOf(
                    1f / wb[0].coerceAtLeast(0.1f), 0f, 0f,
                    0f, 1f / wb[1].coerceAtLeast(0.1f), 0f,
                    0f, 0f, 1f / wb[2].coerceAtLeast(0.1f)
                )
                mul3x3(fmToSrgb, mul3x3(d, mul3x3(invCc, invWb)))
            }
            val rs = rowSums(finalMat)
            val diag = String.format(Locale.US, "FM(CCT=%.0fK w1=%.2f CC=%s) rowSum=[%.3f,%.3f,%.3f]",
                cct, w1, if (ccIsIdentity) "I" else "custom", rs[0], rs[1], rs[2])
            // Controllo di sicurezza solo se fuori tolleranza (non maschera errori piccoli)
            if (rs.all { it in 0.85f..1.15f }) return Result(finalMat, diag, cct, w1, iterations)
            // Se rowSum sballato (es. sensore non standard), normalizza per sicurezza
            val safe = finalMat.copyOf()
            for (r in 0..2) {
                val s = safe[r * 3] + safe[r * 3 + 1] + safe[r * 3 + 2]
                if (abs(s) > 0.1f) { safe[r * 3] /= s; safe[r * 3 + 1] /= s; safe[r * 3 + 2] /= s }
            }
            return Result(safe, "$diag normalized", cct, w1, iterations)
        }

        // Livello 2: inversa esatta di CC * ColorMatrix1/2 + Bradford
        val cm: FloatArray? = when {
            cm1 != null && cm2 != null -> interpMat(cm1, cm2, w1)
            cm1 != null -> cm1
            cm2 != null -> cm2
            else -> null
        }
        val camToXyz = cm?.let { invert3x3(mul3x3(cc, it)) }
        if (camToXyz != null) {
            // Il bianco della scena e' inv(CC*CM) * CameraNeutral
            val sceneWhite = mulMatVec(camToXyz, camNeutral)
            val ca = if (sceneWhite[1] > 1e-6f) {
                bradfordToD50(floatArrayOf(sceneWhite[0] / sceneWhite[1], 1f, sceneWhite[2] / sceneWhite[1]))
            } else IDENTITY
            val unWb = FloatArray(9)
            for (r in 0..2) {
                unWb[r * 3 + 0] = camToXyz[r * 3 + 0] / wb[0].coerceAtLeast(0.1f)
                unWb[r * 3 + 1] = camToXyz[r * 3 + 1] / wb[1].coerceAtLeast(0.1f)
                unWb[r * 3 + 2] = camToXyz[r * 3 + 2] / wb[2].coerceAtLeast(0.1f)
            }
            val mat = mul3x3(XYZ_D50_TO_SRGB, mul3x3(ca, unWb))
            // Dopo CA le somme di riga sono gia' uguali tra loro: si corregge solo la scala
            // (esposizione), con un unico fattore, senza alterare il bilanciamento tra le righe.
            val rs = rowSums(mat)
            val meanRs = (rs[0] + rs[1] + rs[2]) / 3f
            if (abs(meanRs) > 0.1f) for (i in 0..8) mat[i] /= meanRs
            val k = if (abs(meanRs) > 0.1f) meanRs else 1f
            val diag = String.format(Locale.US, "Bradford*inv(CC*CM) CCT=%.0fK rowSum=[%.3f,%.3f,%.3f]",
                cct, rs[0] / k, rs[1] / k, rs[2] / k)
            return Result(mat, diag, cct, w1, iterations)
        }

        return Result(null, "", cct, w1, iterations)
    }
}

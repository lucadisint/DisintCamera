package it.disint.camera

import it.disint.camera.DngColorMath.Illuminant
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

/**
 * Test della catena colore DNG 1.4 con un sensore sintetico di cui si conosce la risposta esatta.
 *
 * Il "sensore" e' una matrice S (XYZ -> camera RGB). Da S si costruiscono ColorMatrix e ForwardMatrix
 * come farebbe la calibrazione del produttore; poi si controlla che la pipeline restituisca i colori
 * attesi, calcolati per altra via in double.
 */
class DngColorMathTest {

    // ------------------------------------------------------------ dati di riferimento

    /** Sensore sintetico: XYZ -> camera RGB (volutamente non simmetrico per scoprire trasposizioni). */
    private val sensor = doubleArrayOf(
         0.80,  0.30, -0.10,
        -0.30,  1.20,  0.10,
         0.05, -0.20,  0.90
    )

    private val whiteD65 = xyToXyz(0.31271, 0.32902)
    private val whiteA = xyToXyz(0.44757, 0.40745)
    private val whiteD50 = doubleArrayOf(0.96429, 1.0, 0.82510)

    /** XYZ (D65) -> sRGB lineare, IEC 61966-2-1. */
    private val xyzD65ToSrgb = doubleArrayOf(
         3.2404542, -1.5371385, -0.4985314,
        -0.9692660,  1.8760108,  0.0415560,
         0.0556434, -0.2040259,  1.0572252
    )

    private val bradford = doubleArrayOf(
         0.8951,  0.2664, -0.1614,
        -0.7502,  1.7135,  0.0367,
         0.0389, -0.0685,  1.0296
    )

    /** Superfici di prova (XYZ): rosso, verde, blu, pelle, giallo saturi ma dentro sRGB. */
    private val patches = listOf(
        doubleArrayOf(0.25, 0.15, 0.05),
        doubleArrayOf(0.15, 0.30, 0.10),
        doubleArrayOf(0.10, 0.08, 0.35),
        doubleArrayOf(0.38, 0.35, 0.25),
        doubleArrayOf(0.55, 0.60, 0.15)
    )

    // ------------------------------------------------------------ algebra

    @Test
    fun invert3x3_givesIdentity() {
        val m = sensor.toF()
        val inv = DngColorMath.invert3x3(m)
        assertNotNull(inv)
        assertMatEquals(DngColorMath.IDENTITY, DngColorMath.mul3x3(m, inv!!), 1e-5f)
    }

    @Test
    fun invert3x3_singularReturnsNull() {
        assertNull(DngColorMath.invert3x3(floatArrayOf(1f, 2f, 3f, 2f, 4f, 6f, 0f, 0f, 1f)))
    }

    @Test
    fun mul3x3_isRowMajor() {
        // [[1,2,0],[0,1,0],[0,0,1]] * [[1,0,0],[3,1,0],[0,0,1]] = [[7,2,0],[3,1,0],[0,0,1]]
        val a = floatArrayOf(1f, 2f, 0f, 0f, 1f, 0f, 0f, 0f, 1f)
        val b = floatArrayOf(1f, 0f, 0f, 3f, 1f, 0f, 0f, 0f, 1f)
        assertMatEquals(floatArrayOf(7f, 2f, 0f, 3f, 1f, 0f, 0f, 0f, 1f), DngColorMath.mul3x3(a, b), 0f)
    }

    // ------------------------------------------------------------ colorimetria

    @Test
    fun illuminantKelvin_mapsExifCodes() {
        assertEquals(2856f, DngColorMath.illuminantKelvin(Illuminant.STANDARD_A), 0f)
        assertEquals(2856f, DngColorMath.illuminantKelvin(Illuminant.TUNGSTEN), 0f)
        assertEquals(5003f, DngColorMath.illuminantKelvin(Illuminant.D50), 0f)
        assertEquals(5503f, DngColorMath.illuminantKelvin(Illuminant.D55), 0f)
        assertEquals(6504f, DngColorMath.illuminantKelvin(Illuminant.D65), 0f)
        assertEquals(7504f, DngColorMath.illuminantKelvin(Illuminant.D75), 0f)
        assertEquals(5003f, DngColorMath.illuminantKelvin(255), 0f)
    }

    @Test
    fun illuminantCodes_matchExifLightSource() {
        // Valori EXIF 2.3 LightSource, che Android usa per SENSOR_REFERENCE_ILLUMINANT1
        assertEquals(17, Illuminant.STANDARD_A)
        assertEquals(21, Illuminant.D65)
        assertEquals(23, Illuminant.D50)
        assertEquals(24, Illuminant.ISO_STUDIO_TUNGSTEN)
    }

    @Test
    fun mccamy_knownIlluminants() {
        assertEquals(6504f, DngColorMath.mccamyCct(0.31271f, 0.32902f), 15f)
        assertEquals(2856f, DngColorMath.mccamyCct(0.44757f, 0.40745f), 15f)
        assertEquals(5003f, DngColorMath.mccamyCct(0.34567f, 0.35850f), 15f)
    }

    @Test
    fun miredWeight_clampsOutsideRange() {
        assertEquals(1f, DngColorMath.miredWeight(2000f, 2856f, 6504f), 0f)
        assertEquals(0f, DngColorMath.miredWeight(9000f, 2856f, 6504f), 0f)
        // a meta' in mired (non in kelvin)
        val midMired = 2f / (1f / 2856f + 1f / 6504f)
        assertEquals(0.5f, DngColorMath.miredWeight(midMired, 2856f, 6504f), 1e-4f)
    }

    @Test
    fun bradford_D50isIdentity() {
        assertMatEquals(DngColorMath.IDENTITY, DngColorMath.bradfordToD50(whiteD50.toF()), 1e-4f)
    }

    @Test
    fun bradford_D65toD50_matchesLindbloom() {
        val expected = floatArrayOf(
             1.0478112f,  0.0228866f, -0.0501270f,
             0.0295424f,  0.9904844f, -0.0170491f,
            -0.0092345f,  0.0150436f,  0.7521316f
        )
        val d65 = doubleArrayOf(0.95047, 1.0, 1.08883).toF()
        assertMatEquals(expected, DngColorMath.bradfordToD50(d65), 1e-3f)
    }

    @Test
    fun xyzD50ToSrgb_mapsD50WhiteToEqualRgb() {
        val rgb = DngColorMath.mulMatVec(DngColorMath.XYZ_D50_TO_SRGB, whiteD50.toF())
        for (c in rgb) assertEquals(1f, c, 1e-3f)
    }

    // ------------------------------------------------------------ punto di bianco

    @Test
    fun whitePoint_sameCm_recoversD65() {
        val n = neutralFor(whiteD65)
        val wp = DngColorMath.solveWhitePoint(
            sensor.toF(), sensor.toF(), DngColorMath.IDENTITY, DngColorMath.IDENTITY, 2856f, 6504f, n)
        assertTrue(wp.converged)
        assertEquals(6504f, wp.cct, 15f)
        assertEquals(0f, wp.w1, 0.01f)
    }

    @Test
    fun whitePoint_differentCm_convergesAtEachReferenceIlluminant() {
        // CM1 e CM2 diverse, come su un sensore reale: ognuna e' esatta al proprio illuminante.
        val cm1 = matMul(sensor, diag(1.04, 1.0, 0.93)).toF()   // calibrata sotto A
        val cm2 = sensor.toF()                                  // calibrata sotto D65
        val nA = DngColorMath.mulMatVec(cm1, whiteA.toF())
        val nD65 = DngColorMath.mulMatVec(cm2, whiteD65.toF())

        val wpA = DngColorMath.solveWhitePoint(cm1, cm2, DngColorMath.IDENTITY, DngColorMath.IDENTITY, 2856f, 6504f, nA)
        assertTrue("non converge sotto A", wpA.converged)
        assertEquals(2856f, wpA.cct, 20f)

        val wpD65 = DngColorMath.solveWhitePoint(cm1, cm2, DngColorMath.IDENTITY, DngColorMath.IDENTITY, 2856f, 6504f, nD65)
        assertTrue("non converge sotto D65", wpD65.converged)
        assertEquals(6504f, wpD65.cct, 20f)
    }

    @Test
    fun whitePoint_intermediateLight_isFixedPoint() {
        val cm1 = matMul(sensor, diag(1.04, 1.0, 0.93)).toF()
        val cm2 = sensor.toF()
        val w4000 = xyToXyz(0.3805, 0.3768)  // ~4000 K sul luogo di Planck
        val n = DngColorMath.mulMatVec(DngColorMath.interpMat(cm1, cm2, 0.5f), w4000.toF())
        val wp = DngColorMath.solveWhitePoint(cm1, cm2, DngColorMath.IDENTITY, DngColorMath.IDENTITY, 2856f, 6504f, n)
        assertTrue(wp.converged)
        assertTrue("troppe iterazioni: ${wp.iterations}", wp.iterations < 50)
        // Rifacendo un passaggio con il peso trovato si deve ottenere la stessa CCT
        val cm = DngColorMath.interpMat(cm1, cm2, wp.w1)
        val xyz = DngColorMath.mulMatVec(DngColorMath.invert3x3(cm)!!, n)
        val s = xyz[0] + xyz[1] + xyz[2]
        assertEquals(wp.cct, DngColorMath.mccamyCct(xyz[0] / s, xyz[1] / s), 1f)
    }

    // ------------------------------------------------------------ catena completa con ForwardMatrix

    @Test
    fun forwardMatrix_satisfiesDngWhiteRule() {
        // Requisito DNG: FM * (1,1,1) = D50. Controlla che la costruzione del test sia corretta.
        val fm = forwardMatrixFor(whiteD65)
        val w = matVec(fm, doubleArrayOf(1.0, 1.0, 1.0))
        for (i in 0..2) assertEquals(whiteD50[i], w[i], 1e-4)
    }

    @Test
    fun fmPath_D65_neutralIsGray_rowSumsOne() {
        val res = solveFor(whiteD65)
        val m = res.matrix!!
        assertTrue(res.diag, res.diag.startsWith("FM("))
        for (rs in DngColorMath.rowSums(m)) assertEquals(1f, rs, 2e-3f)
        val gray = DngColorMath.mulMatVec(m, floatArrayOf(1f, 1f, 1f))
        assertEquals(gray[0], gray[1], 2e-3f)
        assertEquals(gray[2], gray[1], 2e-3f)
    }

    @Test
    fun fmPath_D65_colorsMatchReference() = checkPatches(whiteD65, null)

    @Test
    fun fmPath_tungsten_colorsMatchBradfordAdaptedReference() = checkPatches(whiteA, null)

    @Test
    fun fmPath_withCalibrationTransform_colorsMatchReference() {
        // Modulo reale diverso dal "golden module": camera_dev = CC * camera_ref
        checkPatches(whiteD65, diag(1.06, 1.0, 0.95))
    }

    @Test
    fun fmPath_detectsTransposedForwardMatrix() {
        // Se FM venisse letta trasposta (getElement(col,row) confuso), i colori uscirebbero sbagliati.
        val n = neutralFor(whiteD65)
        val fm = forwardMatrixFor(whiteD65)
        val good = DngColorMath.computeCamToSrgb(fm.toF(), fm.toF(), sensor.toF(), sensor.toF(),
            null, null, Illuminant.STANDARD_A, Illuminant.D65, n, wbFor(n)).matrix!!
        val bad = DngColorMath.computeCamToSrgb(transpose(fm).toF(), transpose(fm).toF(), sensor.toF(), sensor.toF(),
            null, null, Illuminant.STANDARD_A, Illuminant.D65, n, wbFor(n)).matrix!!
        val diff = (0..8).maxOf { abs(good[it] - bad[it]) }
        assertTrue("la trasposta non cambia nulla: test inutile", diff > 0.05f)
    }

    // ------------------------------------------------------------ catena senza ForwardMatrix

    @Test
    fun cmOnlyPath_neutralIsGray_andColorsMatch() {
        for (white in listOf(whiteD65, whiteA)) {
            val n = neutralFor(white)
            val wb = wbFor(n)
            val res = DngColorMath.computeCamToSrgb(null, null, sensor.toF(), sensor.toF(),
                null, null, Illuminant.STANDARD_A, Illuminant.D65, n, wb)
            val m = res.matrix!!
            assertTrue(res.diag, res.diag.startsWith("Bradford"))
            for (rs in DngColorMath.rowSums(m)) assertEquals(1f, rs, 2e-3f)
            // Colori: uguali al riferimento a meno di un unico fattore di esposizione
            assertPatchesMatch(m, white, wb, null, scaleFree = true)
        }
    }

    @Test
    fun noMatrices_returnsNullForCallerFallback() {
        val res = DngColorMath.computeCamToSrgb(null, null, null, null, null, null,
            Illuminant.STANDARD_A, Illuminant.D65, floatArrayOf(0.5f, 1f, 0.6f), floatArrayOf(2f, 1f, 1.66f))
        assertNull(res.matrix)
    }

    @Test
    fun singleCm_fallbackCctFollowsWb() {
        // Con una sola CM la CCT e' stimata dal rapporto WB: luce calda -> CCT bassa
        val warm = DngColorMath.computeCamToSrgb(null, null, sensor.toF(), null, null, null,
            Illuminant.STANDARD_A, Illuminant.D65, floatArrayOf(1f, 0.8f, 0.2f), floatArrayOf(0.8f, 1f, 4f))
        val cool = DngColorMath.computeCamToSrgb(null, null, sensor.toF(), null, null, null,
            Illuminant.STANDARD_A, Illuminant.D65, floatArrayOf(0.7f, 1f, 0.9f), floatArrayOf(1.4f, 1f, 1.1f))
        assertTrue("warm=${warm.cct} cool=${cool.cct}", warm.cct < cool.cct)
    }

    // ------------------------------------------------------------ helper

    private fun solveFor(white: DoubleArray, cc: DoubleArray? = null): DngColorMath.Result {
        val n = neutralFor(white, cc)
        val fmA = forwardMatrixFor(whiteA)
        val fmD65 = forwardMatrixFor(whiteD65)
        return DngColorMath.computeCamToSrgb(
            fmA.toF(), fmD65.toF(), sensor.toF(), sensor.toF(), cc?.toF(), cc?.toF(),
            Illuminant.STANDARD_A, Illuminant.D65, n, wbFor(n))
    }

    private fun checkPatches(white: DoubleArray, cc: DoubleArray?) {
        val n = neutralFor(white, cc)
        val res = solveFor(white, cc)
        assertNotNull(res.matrix)
        assertPatchesMatch(res.matrix!!, white, wbFor(n), cc, scaleFree = false)
    }

    /**
     * Per ogni patch: camera RAW = CC * S * XYZ, poi WB e matrice. Il riferimento e' sRGB del colore
     * adattato con Bradford dal bianco della scena a D65 (cio' che fa un buon convertitore RAW).
     */
    private fun assertPatchesMatch(m: FloatArray, white: DoubleArray, wb: FloatArray, cc: DoubleArray?, scaleFree: Boolean) {
        val dev = if (cc != null) matMul(cc, sensor) else sensor
        val adaptToD50 = bradfordD(white, whiteD50)
        val d50ToSrgb = matMul(xyzD65ToSrgb, bradfordD(whiteD50, doubleArrayOf(0.95047, 1.0, 1.08883)))
        val gN = matVec(dev, white)[1]
        for (xyz in patches) {
            val raw = matVec(dev, xyz)
            val balanced = floatArrayOf((raw[0] * wb[0]).toFloat(), (raw[1] * wb[1]).toFloat(), (raw[2] * wb[2]).toFloat())
            val got = DngColorMath.mulMatVec(m, balanced)
            val expected = matVec(d50ToSrgb, matVec(adaptToD50, xyz)).map { it * gN }
            val k = if (scaleFree) expected[1] / got[1] else 1.0
            for (c in 0..2) {
                assertEquals("patch ${xyz.toList()} canale $c", expected[c], got[c] * k, 4e-3)
            }
        }
    }

    private fun neutralFor(white: DoubleArray, cc: DoubleArray? = null): FloatArray {
        val dev = if (cc != null) matMul(cc, sensor) else sensor
        return matVec(dev, white).toF()
    }

    /** Come in CameraController: wb = [gN/rN, 1, gN/bN]. */
    private fun wbFor(n: FloatArray) = floatArrayOf(n[1] / n[0], 1f, n[1] / n[2])

    /** FM esatta per un illuminante: Bradford(bianco -> D50) * inv(S) * diag(neutro di riferimento). */
    private fun forwardMatrixFor(white: DoubleArray): DoubleArray {
        val n = matVec(sensor, white)
        return matMul(matMul(bradfordD(white, whiteD50), invD(sensor)), diag(n[0], n[1], n[2]))
    }

    private fun bradfordD(src: DoubleArray, dst: DoubleArray): DoubleArray {
        val s = matVec(bradford, src)
        val d = matVec(bradford, dst)
        return matMul(invD(bradford), matMul(diag(d[0] / s[0], d[1] / s[1], d[2] / s[2]), bradford))
    }

    private fun xyToXyz(x: Double, y: Double) = doubleArrayOf(x / y, 1.0, (1 - x - y) / y)

    private fun diag(a: Double, b: Double, c: Double) = doubleArrayOf(a, 0.0, 0.0, 0.0, b, 0.0, 0.0, 0.0, c)

    private fun transpose(m: DoubleArray) = DoubleArray(9) { i -> m[(i % 3) * 3 + i / 3] }

    private fun matMul(a: DoubleArray, b: DoubleArray) = DoubleArray(9) { i ->
        val r = i / 3; val c = i % 3
        a[r * 3] * b[c] + a[r * 3 + 1] * b[3 + c] + a[r * 3 + 2] * b[6 + c]
    }

    private fun matVec(m: DoubleArray, v: DoubleArray) = DoubleArray(3) { r ->
        m[r * 3] * v[0] + m[r * 3 + 1] * v[1] + m[r * 3 + 2] * v[2]
    }

    private fun invD(m: DoubleArray): DoubleArray {
        val (a, b, c) = Triple(m[0], m[1], m[2])
        val (d, e, f) = Triple(m[3], m[4], m[5])
        val (g, h, i) = Triple(m[6], m[7], m[8])
        val det = a * (e * i - f * h) - b * (d * i - f * g) + c * (d * h - e * g)
        return doubleArrayOf(
            (e * i - f * h) / det, (c * h - b * i) / det, (b * f - c * e) / det,
            (f * g - d * i) / det, (a * i - c * g) / det, (c * d - a * f) / det,
            (d * h - e * g) / det, (b * g - a * h) / det, (a * e - b * d) / det
        )
    }

    private fun DoubleArray.toF() = FloatArray(size) { this[it].toFloat() }

    private fun assertMatEquals(expected: FloatArray, actual: FloatArray, tol: Float) {
        for (i in 0..8) assertEquals("elemento $i", expected[i], actual[i], tol)
    }
}

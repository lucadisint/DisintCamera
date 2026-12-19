package it.disint.camera

import android.graphics.Bitmap
import android.graphics.Matrix
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.max
import kotlin.math.min

enum class SceneKind(val label: String, val icon: String) {
    SUNSET("Alba / Tramonto", "🌅"),
    SEA("Mare / Lago", "🌊"),
    MOUNTAIN("Montagna / Natura", "⛰"),
    BACKLIGHT("Controluce Estremo", "☀"),
    NIGHT_CITY("Città di Notte", "🌃"),
    LOW_LIGHT("Scena Scura", "🌙"),
    HDR_LANDSCAPE("Paesaggio HDR", "🏞"),
    BALANCED("Luce Bilanciata", "✨")
}

data class BestShotAnalysis(
    val scene: SceneKind,
    val recommendedMode: CaptureMode,
    val recommendedWarmth: Int, // 0 = Neutro, 1 = Tramonto, 2 = Caldo+
    val recommendedDetail: Int, // 0 = Morbido, 1 = Nitido, 2 = Ultra
    val recommendedEv: Float,   // es. -0.3f o 0.0f
    val qualityScore: Int,      // 0..100
    val isPerfect: Boolean,
    val guidanceText: String,
    val currentNormX: Float,    // posizione attuale del centro d'interesse (0..1)
    val currentNormY: Float,
    val targetNormX: Float,     // posizione ideale (regola dei terzi / composizione)
    val targetNormY: Float,
    val histBins: FloatArray,
    val clippedHighlightPct: Float,
    val medianLum: Int,
    val p95Lum: Int,
    val darkPct: Float,
    val zebraMask: ByteArray,
    val zebraW: Int,
    val zebraH: Int
)

/**
 * Motore real-time "Scatto Migliore" (100% offline, ~8ms su S23 Ultra):
 * analizza istogramma, gamma dinamica, calore cielo, luci notturne, orizzonte e mappa di salienza
 * per guidare l'inquadratura verso il punto migliore e scegliere automaticamente le impostazioni ottimali.
 */
class SceneAnalyzer {
    private var smoothCurX = 0.5f
    private var smoothCurY = 0.5f
    private var smoothTgtX = 0.5f
    private var smoothTgtY = 0.5f
    private var smoothScore = 70f
    private var lastScene: SceneKind = SceneKind.BALANCED
    private var pendingScene: SceneKind = SceneKind.BALANCED
    private var pendingSceneFrames: Int = 0
    private var initialized = false

    fun analyze(
        bmp: Bitmap,
        rollDeg: Float,
        deviceOrientationDeg: Int,
        lastIso: Int,
        lastExpNs: Long
    ): BestShotAnalysis {
        // Estrae prima la mappa Zebra alte luci (in coordinate schermo 60x45, ~0.2ms!)
        val zw = (bmp.width / 2).coerceAtLeast(1)
        val zh = (bmp.height / 2).coerceAtLeast(1)
        val zebraMask = ByteArray(zw * zh)
        run {
            val rawW = bmp.width
            val rawH = bmp.height
            val rawPx = IntArray(rawW * rawH)
            bmp.getPixels(rawPx, 0, rawW, 0, 0, rawW, rawH)
            for (zy in 0 until zh) {
                val sy = (zy * 2).coerceAtMost(rawH - 1)
                val sRow = sy * rawW
                val zRow = zy * zw
                for (zx in 0 until zw) {
                    val sx = (zx * 2).coerceAtMost(rawW - 1)
                    val c = rawPx[sRow + sx]
                    val r = (c shr 16) and 0xFF
                    val g = (c shr 8) and 0xFF
                    val b = c and 0xFF
                    if (r >= 246 || g >= 246 || b >= 246) {
                        zebraMask[zRow + zx] = 1
                    }
                }
            }
        }

        // Se il telefono è in orizzontale (90° o 270°) o capovolto (180°), ruota la piccola bitmap
        // nell'orientamento reale del mondo così cielo, orizzonte e frecce guida sono sempre esatti!
        val orientedBmp = if (deviceOrientationDeg != 0) {
            val m = Matrix().apply { postRotate(deviceOrientationDeg.toFloat()) }
            Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, m, false)
        } else {
            bmp
        }
        val w = orientedBmp.width
        val h = orientedBmp.height
        val nPix = (w * h).coerceAtLeast(1)
        val px = IntArray(nPix)
        orientedBmp.getPixels(px, 0, w, 0, 0, w, h)
        if (orientedBmp !== bmp) orientedBmp.recycle()

        val lumArr = IntArray(nPix)
        val rawHist = IntArray(64)
        var clipped = 0
        var darkCnt = 0
        var brightCnt = 0
        var warmSkyCnt = 0
        var skyPixCnt = 0
        var blueWaterCnt = 0
        var waterPixCnt = 0
        var greenNatureCnt = 0
        var topLumSum = 0L
        var topCnt = 0
        var botLumSum = 0L
        var botCnt = 0
        var nightPointCnt = 0

        val skyRowLimit = (h * 55) / 100
        val waterRowStart = (h * 45) / 100
        val topThird = h / 3
        val botThird = (h * 2) / 3

        for (y in 0 until h) {
            val rowOff = y * w
            for (x in 0 until w) {
                val i = rowOff + x
                val c = px[i]
                val r = (c shr 16) and 0xFF
                val g = (c shr 8) and 0xFF
                val b = c and 0xFF
                val lum = (77 * r + 150 * g + 29 * b) shr 8
                lumArr[i] = lum

                rawHist[(lum shr 2).coerceIn(0, 63)]++
                if (r >= 248 && g >= 248 && b >= 248) clipped++
                if (lum < 38) darkCnt++
                if (lum > 218) brightCnt++

                if (y < skyRowLimit) {
                    skyPixCnt++
                    if (r > g + 16 && r > b + 34 && lum in 55..245) {
                        warmSkyCnt++
                    }
                }
                if (y >= waterRowStart) {
                    waterPixCnt++
                    // Acqua blu/turchese tipica di mare/lago
                    if (b > r + 16 && b >= g - 8 && lum in 40..230) {
                        blueWaterCnt++
                    }
                }
                // Verde natura/montagna/pini
                if (g > r + 10 && g > b + 12 && lum in 35..210) {
                    greenNatureCnt++
                }
                if (y < topThird) {
                    topLumSum += lum
                    topCnt++
                } else if (y >= botThird) {
                    botLumSum += lum
                    botCnt++
                }
            }
        }

        // Percentili luminanza (p05, p50, p95)
        var acc = 0
        var p05 = 0
        var p50 = 128
        var p95 = 255
        val t05 = (nPix * 5) / 100
        val t50 = nPix / 2
        val t95 = (nPix * 95) / 100
        var got05 = false
        var got50 = false
        var got95 = false
        for (b in 0 until 64) {
            acc += rawHist[b]
            val lumVal = b * 4 + 2
            if (!got05 && acc >= t05) { p05 = lumVal; got05 = true }
            if (!got50 && acc >= t50) { p50 = lumVal; got50 = true }
            if (!got95 && acc >= t95) { p95 = lumVal; got95 = true }
        }

        val dynamicSpread = p95 - p05
        val clipPct = (clipped * 100f) / nPix
        val darkPct = (darkCnt * 100f) / nPix
        val brightPct = (brightCnt * 100f) / nPix
        val warmSkyPct = (warmSkyCnt * 100f) / skyPixCnt.coerceAtLeast(1)
        val blueWaterPct = (blueWaterCnt * 100f) / waterPixCnt.coerceAtLeast(1)
        val greenNaturePct = (greenNatureCnt * 100f) / nPix
        val topMean = topLumSum.toFloat() / topCnt.coerceAtLeast(1)
        val botMean = botLumSum.toFloat() / botCnt.coerceAtLeast(1)

        // Mappa di salienza (bordi + contrasto colore/luce) + individuazione luci puntiformi notturne
        var salSumX = 0.0
        var salSumY = 0.0
        var salTotal = 0.0
        val rowHorizEnergy = FloatArray(h)

        for (y in 2 until h - 2) {
            val rowOff = y * w
            var rowGrad = 0f
            for (x in 2 until w - 2) {
                val i = rowOff + x
                val lC = lumArr[i]
                val gx = abs(lumArr[i + 1] - lumArr[i - 1])
                val gy = abs(lumArr[i + w] - lumArr[i - w])
                rowGrad += gy

                // Punto luce cittadino di notte: pixel molto luminoso circondato da buio
                if (lC > 210 && p50 < 78) {
                    val avgNeigh = (lumArr[i - 2] + lumArr[i + 2] + lumArr[i - 2 * w] + lumArr[i + 2 * w]) shr 2
                    if (avgNeigh < 110) nightPointCnt++
                }

                val c = px[i]
                val r = (c shr 16) and 0xFF
                val g = (c shr 8) and 0xFF
                val b = c and 0xFF
                val maxRgb = max(r, max(g, b))
                val minRgb = min(r, min(g, b))
                val sat = maxRgb - minRgb

                // Salienza = energia bordi + saturazione + contrasto locale
                val edge = gx + gy
                val weight = (edge * 1.15f + sat * 0.45f)
                if (weight > 26f) {
                    // Leggero peso extra per evitare che i bordi estremi sporchino il centro d'interesse
                    val borderFade = if (x < w / 10 || x > w * 9 / 10 || y < h / 10 || y > h * 9 / 10) 0.45f else 1.0f
                    val w2 = (weight * weight * borderFade).toDouble()
                    salSumX += x * w2
                    salSumY += y * w2
                    salTotal += w2
                }
            }
            rowHorizEnergy[y] = rowGrad / (w - 4).coerceAtLeast(1)
        }

        val nightLightsPct = (nightPointCnt * 100f) / nPix

        // 1. Classificazione scena con isteresi (evita sfarfallii tra modalità)
        val isDarkScene = p50 < 68 && (lastIso >= 400 || lastExpNs >= 30_000_000L || darkPct > 42f)
        val detected: SceneKind = when {
            isDarkScene && (nightLightsPct > 0.18f || brightPct > 1.2f) -> SceneKind.NIGHT_CITY
            isDarkScene -> SceneKind.LOW_LIGHT
            warmSkyPct > 8.5f && (topMean > botMean + 12f || warmSkyPct > 15f) -> SceneKind.SUNSET
            blueWaterPct > 22f && topMean > 95f -> SceneKind.SEA
            greenNaturePct > 18f && topMean > 80f -> SceneKind.MOUNTAIN
            (clipPct > 2.8f && darkPct > 16f) || dynamicSpread > 205 -> SceneKind.BACKLIGHT
            dynamicSpread > 155 || abs(topMean - botMean) > 48f -> SceneKind.HDR_LANDSCAPE
            else -> SceneKind.BALANCED
        }

        if (detected == lastScene) {
            pendingScene = detected
            pendingSceneFrames = 0
        } else if (detected == pendingScene) {
            pendingSceneFrames++
            if (pendingSceneFrames >= 2) {
                lastScene = detected
                pendingSceneFrames = 0
            }
        } else {
            pendingScene = detected
            pendingSceneFrames = 1
        }
        val scene = lastScene

        // 2. Scelta automatica impostazioni ottimali per S23 Ultra
        val recMode: CaptureMode
        val recWarmth: Int
        val recDetail: Int
        val recEv: Float
        when (scene) {
            SceneKind.SUNSET -> {
                recMode = if (dynamicSpread > 195 || (clipPct > 2.5f && darkPct > 18f)) CaptureMode.HDR5 else CaptureMode.HDR3
                recWarmth = if (warmSkyPct > 22f) 1 else 2 // Tramonto o Caldo+
                recDetail = 1 // Nitido
                recEv = if (clipPct > 2.5f) -0.3f else 0.0f
            }
            SceneKind.SEA -> {
                recMode = CaptureMode.HDR3
                recWarmth = 3 // Mare (polarizzatore CPL)
                recDetail = 1 // Nitido
                recEv = if (clipPct > 3.0f) -0.3f else 0.0f
            }
            SceneKind.MOUNTAIN -> {
                recMode = CaptureMode.HDR3
                recWarmth = 4 // Montagna (dehaze alpino)
                recDetail = 2 // Ultra: creste e boschi incisivi!
                recEv = if (clipPct > 3.0f) -0.3f else 0.0f
            }
            SceneKind.BACKLIGHT -> {
                recMode = CaptureMode.HDR5
                recWarmth = if (warmSkyPct > 6f) 1 else 0
                recDetail = 1
                recEv = if (clipPct > 3.5f) -0.3f else 0.0f
            }
            SceneKind.NIGHT_CITY -> {
                recMode = CaptureMode.NIGHT
                recWarmth = 0 // Neutro per luci urbane pulite
                recDetail = 0 // Morbido: zero grana nel cielo notturno
                recEv = if (clipPct > 2.2f) -0.3f else 0.0f
            }
            SceneKind.LOW_LIGHT -> {
                recMode = CaptureMode.NIGHT
                recWarmth = 0
                recDetail = 0
                recEv = 0.0f
            }
            SceneKind.HDR_LANDSCAPE -> {
                recMode = CaptureMode.HDR3
                recWarmth = if (warmSkyPct > 5f) 1 else 0
                recDetail = 1
                recEv = if (clipPct > 3.0f) -0.3f else 0.0f
            }
            SceneKind.BALANCED -> {
                recMode = CaptureMode.PRO
                recWarmth = 0
                recDetail = 2 // Ultra: massima incisione micro-dettaglio in buona luce!
                recEv = 0.0f
            }
        }

        // 3. Guida compositiva: centro d'interesse (salienza) -> punto di forza dei terzi più vicino
        val rawPoiX = if (salTotal > 1.0) (salSumX / salTotal / w).toFloat().coerceIn(0.14f, 0.86f) else 0.5f
        val rawPoiY = if (salTotal > 1.0) (salSumY / salTotal / h).toFloat().coerceIn(0.14f, 0.86f) else 0.5f

        // Verifica se esiste una linea d'orizzonte netta nella fascia centrale
        var bestHorizonRow = -1
        var bestHorizonVal = 0f
        var meanRowEnergy = 0f
        for (y in (h * 20) / 100 until (h * 80) / 100) {
            meanRowEnergy += rowHorizEnergy[y]
            if (rowHorizEnergy[y] > bestHorizonVal) {
                bestHorizonVal = rowHorizEnergy[y]
                bestHorizonRow = y
            }
        }
        meanRowEnergy /= ((h * 60) / 100).coerceAtLeast(1)
        val hasStrongHorizon = bestHorizonRow >= 0 && bestHorizonVal > meanRowEnergy * 1.65f && bestHorizonVal > 8f
        val horizonNormY = if (hasStrongHorizon) bestHorizonRow.toFloat() / h else -1f

        // Calcola il punto target ideale (regola dei terzi o centro se soggetto già simmetrico)
        val anchorPoints = listOf(
            0.333f to 0.333f,
            0.667f to 0.333f,
            0.333f to 0.667f,
            0.667f to 0.667f,
            0.500f to 0.500f
        )
        var targetX = 0.5f
        var targetY = 0.5f

        if (hasStrongHorizon && (scene == SceneKind.SUNSET || scene == SceneKind.HDR_LANDSCAPE || scene == SceneKind.NIGHT_CITY)) {
            // Per tramonti/cieli drammatici orizzonte ideale sul terzo inferiore (0.66); per città/suolo sul terzo superiore (0.34)
            val idealHorizY = if (scene == SceneKind.SUNSET || topMean > botMean + 35f) 0.65f else 0.36f
            // Quanto bisogna spostare il punto centrale per portare l'orizzonte sulla linea dei terzi
            val shiftY = idealHorizY - horizonNormY
            targetX = 0.5f
            targetY = (0.5f + shiftY).coerceIn(0.28f, 0.72f)
        } else {
            // Sceglie il punto di forza (terzi o centro) più vicino al soggetto attuale
            var bestDist = Float.MAX_VALUE
            for ((ax, ay) in anchorPoints) {
                val d = hypot(rawPoiX - ax, rawPoiY - ay)
                // Leggero bonus ai punti dei terzi rispetto al centro puro per composizioni più dinamiche
                val bias = if (ax == 0.5f && ay == 0.5f) 0.035f else 0f
                if (d + bias < bestDist) {
                    bestDist = d + bias
                    targetX = ax
                    targetY = ay
                }
            }
        }

        // Smoothing fluido per il mirino
        if (!initialized) {
            smoothCurX = rawPoiX
            smoothCurY = rawPoiY
            smoothTgtX = targetX
            smoothTgtY = targetY
            initialized = true
        } else {
            val a = 0.30f
            smoothCurX += (rawPoiX - smoothCurX) * a
            smoothCurY += (rawPoiY - smoothCurY) * a
            smoothTgtX += (targetX - smoothTgtX) * 0.25f
            smoothTgtY += (targetY - smoothTgtY) * 0.25f
        }

        // Distanza attuale dal punto ideale (nota: se hasStrongHorizon usiamo 0.5 vs target)
        val guideCurX = if (hasStrongHorizon && (scene == SceneKind.SUNSET || scene == SceneKind.HDR_LANDSCAPE || scene == SceneKind.NIGHT_CITY)) 0.5f else smoothCurX
        val guideCurY = if (hasStrongHorizon && (scene == SceneKind.SUNSET || scene == SceneKind.HDR_LANDSCAPE || scene == SceneKind.NIGHT_CITY)) 0.5f else smoothCurY
        val dx = smoothTgtX - guideCurX
        val dy = smoothTgtY - guideCurY
        val framingErr = hypot(dx, dy)

        // 4. Punteggio qualità scatto (0..100)
        val levelPenalty = (abs(rollDeg) * 5.2f).coerceAtMost(32f)
        val framingPenalty = (framingErr * 150f).coerceAtMost(34f)
        val clipPenalty = if (clipPct > 4.0f) ((clipPct - 4.0f) * 2.2f).coerceAtMost(18f) else 0f
        val rawScore = (100f - levelPenalty - framingPenalty - clipPenalty).coerceIn(28f, 99f)
        smoothScore += (rawScore - smoothScore) * 0.35f
        val finalScore = smoothScore.toInt().coerceIn(30, 99)

        val isLevelOk = abs(rollDeg) <= 1.5f
        val isFramingOk = framingErr <= 0.068f
        val isPerfect = isLevelOk && isFramingOk && finalScore >= 86

        // 5. Indicazione testuale chiara e prioritaria in italiano
        val guidance = when {
            abs(rollDeg) > 2.2f -> {
                if (rollDeg > 0f) "↺ Raddrizza leggermente a sinistra" else "↻ Raddrizza leggermente a destra"
            }
            !isFramingOk -> {
                // Se il target è a destra/alto rispetto al punto attuale, guida l'utente verso il target
                val horizDir = when {
                    dx > 0.045f -> "a sinistra"
                    dx < -0.045f -> "a destra"
                    else -> ""
                }
                val vertDir = when {
                    dy > 0.045f -> if (hasStrongHorizon) "inclina leggermente su" else "in alto"
                    dy < -0.045f -> if (hasStrongHorizon) "inclina leggermente giù" else "in basso"
                    else -> ""
                }
                val arrow = when {
                    dx < -0.045f && dy > 0.045f -> "↗"
                    dx > 0.045f && dy > 0.045f -> "↖"
                    dx < -0.045f && dy < -0.045f -> "↘"
                    dx > 0.045f && dy < -0.045f -> "↙"
                    dy > 0.045f -> "↑"
                    dy < -0.045f -> "↓"
                    dx < -0.045f -> "→"
                    else -> "←"
                }
                val dirText = listOf(vertDir, horizDir).filter { it.isNotEmpty() }.joinToString(" e ")
                if (hasStrongHorizon) "$arrow Orizzonte: $dirText" else "$arrow Sposta $dirText"
            }
            isPerfect -> "★ Scatto Perfetto! Premi ora"
            clipPct > 5.0f -> "☀ Alte luci forti · HDR ${if (recMode == CaptureMode.HDR5) "5" else "3"} pronto"
            else -> "✓ Quasi perfetto · tieni fermo"
        }

        // Istogramma normalizzato per l'overlay
        val maxBin = (rawHist.maxOrNull() ?: 1).coerceAtLeast(1)
        val normHist = FloatArray(64) { rawHist[it].toFloat() / maxBin.toFloat() }

        return BestShotAnalysis(
            scene = scene,
            recommendedMode = recMode,
            recommendedWarmth = recWarmth,
            recommendedDetail = recDetail,
            recommendedEv = recEv,
            qualityScore = finalScore,
            isPerfect = isPerfect,
            guidanceText = guidance,
            currentNormX = guideCurX,
            currentNormY = guideCurY,
            targetNormX = smoothTgtX,
            targetNormY = smoothTgtY,
            histBins = normHist,
            clippedHighlightPct = clipPct,
            medianLum = p50,
            p95Lum = p95,
            darkPct = darkPct,
            zebraMask = zebraMask,
            zebraW = zw,
            zebraH = zh
        )
    }
}

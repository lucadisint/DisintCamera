package it.disint.camera

import android.graphics.*
import android.content.Context
import android.view.View
import kotlin.math.abs
import kotlin.math.hypot

class ProOverlayView(context: Context) : View(context) {
    // 0=Off, 1=Griglia 3x3, 2=Spirale Aurea ↘, 3=Spirale Aurea ↙, 4=Spirale Aurea ↖, 5=Spirale Aurea ↗
    var gridMode: Int = 1
    var showLevel: Boolean = true
    var showHistogram: Boolean = true
    var showBestShotCoach: Boolean = true
    var colorProfilePreview: Int = 0 // 0=Neutro, 1=Tramonto, 2=Alba, 3=Mare, 4=Montagna
    var isTripodActive: Boolean = false
    var showZebras: Boolean = false
    var show916Guide: Boolean = false

    private val warmthOverlayPaint = Paint()
    private val goldenSpiralPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(205, 251, 191, 36)
        style = Paint.Style.STROKE
        strokeWidth = 3.2f
        strokeCap = Paint.Cap.ROUND
    }
    private val goldenGridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(65, 251, 191, 36)
        style = Paint.Style.STROKE
        strokeWidth = 1.4f
    }
    private val lastRotateSpiralRect = RectF()
    private val zebraPaint = Paint().apply {
        color = Color.argb(175, 239, 68, 68)
        strokeWidth = 3f
    }
    private val guideShadePaint = Paint().apply {
        color = Color.argb(125, 4, 8, 16)
    }
    private val guideBorderPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(190, 248, 250, 252)
        style = Paint.Style.STROKE
        strokeWidth = 2.5f
    }
    private val lastHistRect = RectF()
    private var zebraMask: ByteArray? = null
    private var zebraW: Int = 0
    private var zebraH: Int = 0

    fun isInsideHistogram(x: Float, y: Float): Boolean {
        if (lastHistRect.isEmpty) return false
        return x >= lastHistRect.left - 24f && x <= lastHistRect.right + 24f &&
               y >= lastHistRect.top - 24f && y <= lastHistRect.bottom + 36f
    }

    fun isInsideRotateSpiralBtn(x: Float, y: Float): Boolean {
        if (gridMode < 2 || lastRotateSpiralRect.isEmpty) return false
        return x >= lastRotateSpiralRect.left - 24f && x <= lastRotateSpiralRect.right + 24f &&
               y >= lastRotateSpiralRect.top - 24f && y <= lastRotateSpiralRect.bottom + 24f
    }

    private var rollDeg: Float = 0f
    private var deviceOrientationDeg: Int = 0
    private var histBins: FloatArray = FloatArray(64)
    private var clippedHighlightPct: Float = 0f
    private var bestShot: BestShotAnalysis? = null

    private var focusX: Float = -1f
    private var focusY: Float = -1f
    private var focusStartMs: Long = 0L
    private var focusUntilMs: Long = 0L
    private val focusTicker = object : Runnable {
        override fun run() {
            invalidate()
            if (System.currentTimeMillis() < focusUntilMs) {
                postDelayed(this, 100L)
            }
        }
    }

    private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(90, 255, 255, 255)
        strokeWidth = 1.5f
    }
    private val levelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        strokeWidth = 4f
        strokeCap = Paint.Cap.ROUND
    }
    private val focusPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#FBBF24")
        style = Paint.Style.STROKE
        strokeWidth = 3.5f
    }
    private val focusBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(95, 251, 191, 36)
        style = Paint.Style.STROKE
        strokeWidth = 2.5f
    }
    private val focusLabelPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#FDE68A")
        textSize = 23f
        typeface = Typeface.DEFAULT_BOLD
        textAlign = Paint.Align.CENTER
        setShadowLayer(4f, 0f, 1f, Color.BLACK)
    }
    private val histBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(150, 10, 16, 29)
    }
    private val histBarPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(215, 226, 232, 240)
    }
    private val clipPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#EF4444")
        textSize = 24f
        typeface = Typeface.DEFAULT_BOLD
    }

    // Paint per la guida visiva "Scatto Migliore"
    private val coachBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(185, 8, 13, 24)
    }
    private val coachStrokePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 2.5f
    }
    private val coachTitlePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 27f
        typeface = Typeface.DEFAULT_BOLD
    }
    private val coachSubPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.parseColor("#CBD5E1")
        textSize = 23f
    }
    private val targetRingPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE
        strokeWidth = 5f
    }
    private val targetFillPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.FILL
    }
    private val guideLinePaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        strokeWidth = 3f
        pathEffect = DashPathEffect(floatArrayOf(12f, 10f), 0f)
    }
    private val tipPillBgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(200, 8, 13, 24)
    }
    private val tipTextPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE
        textSize = 28f
        typeface = Typeface.DEFAULT_BOLD
        textAlign = Paint.Align.CENTER
    }

    fun updateLevel(deg: Float, orientationDeg: Int = 0) {
        rollDeg = deg
        deviceOrientationDeg = orientationDeg
        invalidate()
    }

    fun updateHistogram(bins: FloatArray, clippedPct: Float) {
        histBins = bins
        clippedHighlightPct = clippedPct
        invalidate()
    }

    fun updateBestShot(analysis: BestShotAnalysis?) {
        bestShot = analysis
        if (analysis != null) {
            histBins = analysis.histBins
            clippedHighlightPct = analysis.clippedHighlightPct
            zebraMask = analysis.zebraMask
            zebraW = analysis.zebraW
            zebraH = analysis.zebraH
        }
        invalidate()
    }

    fun showFocusRing(x: Float, y: Float, holdMs: Long = 5000L) {
        removeCallbacks(focusTicker)
        focusX = x
        focusY = y
        focusStartMs = System.currentTimeMillis()
        focusUntilMs = focusStartMs + holdMs
        invalidate()
        postDelayed(focusTicker, 100L)
    }

    fun clearFocusRing() {
        removeCallbacks(focusTicker)
        focusUntilMs = 0L
        focusX = -1f
        focusY = -1f
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        // 0. Anteprima live delicata del profilo colore (Tramonto / Alba / Mare / Montagna) sul mirino
        when (colorProfilePreview) {
            1 -> { warmthOverlayPaint.color = Color.argb(15, 255, 145, 45); canvas.drawRect(0f, 0f, w, h, warmthOverlayPaint) }
            2 -> { warmthOverlayPaint.color = Color.argb(16, 255, 150, 175); canvas.drawRect(0f, 0f, w, h, warmthOverlayPaint) }
            3 -> { warmthOverlayPaint.color = Color.argb(15, 20, 175, 240); canvas.drawRect(0f, 0f, w, h, warmthOverlayPaint) }
            4 -> { warmthOverlayPaint.color = Color.argb(13, 35, 185, 110); canvas.drawRect(0f, 0f, w, h, warmthOverlayPaint) }
        }

        // 0b. Zebra alte luci bruciate (>= 246/255) — attivabile toccando l'istogramma!
        if (showZebras) {
            val zMask = zebraMask
            val zw = zebraW
            val zh = zebraH
            if (zMask != null && zw > 0 && zh > 0) {
                val cellW = w / zw.toFloat()
                val cellH = h / zh.toFloat()
                for (zy in 0 until zh) {
                    val rowOff = zy * zw
                    val y0 = zy * cellH
                    val y1 = y0 + cellH
                    for (zx in 0 until zw) {
                        if (zMask[rowOff + zx] != 0.toByte()) {
                            val x0 = zx * cellW
                            val x1 = x0 + cellW
                            // Tratteggio diagonale 45° pulito stile cinema/mirrorless
                            canvas.drawLine(x0, y1, x1, y0, zebraPaint)
                        }
                    }
                }
            }
        }

        // 0c. Cornice guida 9:16 opzionale per Storie / Reels (ritaglio verticale perfetto!)
        if (show916Guide) {
            val cropW = (h * 9f / 16f).coerceAtMost(w)
            val left916 = (w - cropW) * 0.5f
            val right916 = left916 + cropW
            if (left916 > 2f) {
                canvas.drawRect(0f, 0f, left916, h, guideShadePaint)
                canvas.drawRect(right916, 0f, w, h, guideShadePaint)
                canvas.drawLine(left916, 0f, left916, h, guideBorderPaint)
                canvas.drawLine(right916, 0f, right916, h, guideBorderPaint)
                canvas.drawText("9:16", left916 + 44f, 44f, focusLabelPaint)
            }
        }

        // 1. Griglia dei terzi OPPURE Spirale Aurea di Fibonacci ruotabile (4 orientamenti!)
        if (gridMode == 1) {
            lastRotateSpiralRect.setEmpty()
            canvas.drawLine(w / 3f, 0f, w / 3f, h, gridPaint)
            canvas.drawLine(w * 2f / 3f, 0f, w * 2f / 3f, h, gridPaint)
            canvas.drawLine(0f, h / 3f, w, h / 3f, gridPaint)
            canvas.drawLine(0f, h * 2f / 3f, w, h * 2f / 3f, gridPaint)
        } else if (gridMode in 2..5) {
            drawGoldenSpiral(canvas, w, h, gridMode - 2)
            // Pulsante rapido "↻ Gira" in basso a destra sul mirino per ruotare la spirale con 1 tocco!
            val btnLabel = "↻ Gira"
            val tw = focusLabelPaint.measureText(btnLabel)
            val bw = tw + 34f
            val bh = 44f
            val right = w - 20f
            val bottom = h - 20f
            lastRotateSpiralRect.set(right - bw, bottom - bh, right, bottom)
            canvas.drawRoundRect(lastRotateSpiralRect, 22f, 22f, histBgPaint)
            coachStrokePaint.color = Color.parseColor("#FBBF24")
            canvas.drawRoundRect(lastRotateSpiralRect, 22f, 22f, coachStrokePaint)
            canvas.drawText(btnLabel, lastRotateSpiralRect.centerX(), lastRotateSpiralRect.centerY() + 8f, focusLabelPaint)
        } else {
            lastRotateSpiralRect.setEmpty()
        }

        // 2. Livella orizzonte giroscopica al centro (ruota correttamente anche in orizzontale 90°/270°!)
        val hudRotateDeg = ((360 - deviceOrientationDeg) % 360).toFloat()
        val isLandscape = (deviceOrientationDeg == 90 || deviceOrientationDeg == 270)
        val cx = w / 2f
        val cy = h / 2f

        if (showLevel) {
            val isLevel = abs(rollDeg) <= 1.1f
            levelPaint.color = if (isLevel) Color.parseColor("#34D399") else Color.argb(200, 255, 255, 255)
            val halfLen = (if (isLandscape) h else w) * 0.14f

            // Tacche fisse allineate all'orientamento corrente (verticale o orizzontale)
            canvas.save()
            canvas.rotate(hudRotateDeg, cx, cy)
            canvas.drawLine(cx - halfLen - 22f, cy, cx - halfLen - 8f, cy, levelPaint)
            canvas.drawLine(cx + halfLen + 8f, cy, cx + halfLen + 22f, cy, levelPaint)
            canvas.restore()

            // Barra rotante agganciata all'orizzonte reale della gravità
            canvas.save()
            canvas.rotate(hudRotateDeg - rollDeg, cx, cy)
            canvas.drawLine(cx - halfLen, cy, cx - 16f, cy, levelPaint)
            canvas.drawLine(cx + 16f, cy, cx + halfLen, cy, levelPaint)
            canvas.restore()
        }

        // 3. Guida Visiva "SCATTO MIGLIORE" (orientata automaticamente in verticale e orizzontale!)
        val bs = bestShot
        if (showBestShotCoach && bs != null) {
            canvas.save()
            // Ruota l'intero HUD del coach nell'orientamento del telefono così testo, badge e target
            // sono sempre dritti e leggibili sia in verticale sia in orizzontale!
            canvas.rotate(hudRotateDeg, cx, cy)
            val vw = if (isLandscape) h else w
            val vh = if (isLandscape) w else h
            val vLeft = cx - vw / 2f
            val vTop = cy - vh / 2f

            val dx = (bs.targetNormX - bs.currentNormX).coerceIn(-0.24f, 0.24f)
            val dy = (bs.targetNormY - bs.currentNormY).coerceIn(-0.24f, 0.24f)
            val tx = cx - dx * vw
            val ty = cy - dy * vh
            val distPx = hypot(tx - cx, ty - cy)

            val accent = when {
                bs.isPerfect -> Color.parseColor("#34D399")
                bs.qualityScore >= 75 -> Color.parseColor("#FBBF24")
                else -> Color.parseColor("#38BDF8")
            }

            if (!bs.isPerfect && distPx > 26f) {
                guideLinePaint.color = Color.argb(175, Color.red(accent), Color.green(accent), Color.blue(accent))
                canvas.drawLine(cx, cy, tx, ty, guideLinePaint)
            }

            val targetR = if (bs.isPerfect) 34f else 30f
            targetFillPaint.color = Color.argb(if (bs.isPerfect) 65 else 30, Color.red(accent), Color.green(accent), Color.blue(accent))
            targetRingPaint.color = accent
            canvas.drawCircle(tx, ty, targetR, targetFillPaint)
            canvas.drawCircle(tx, ty, targetR, targetRingPaint)

            targetFillPaint.color = if (bs.isPerfect) accent else Color.WHITE
            canvas.drawCircle(cx, cy, if (bs.isPerfect) 12f else 9f, targetFillPaint)

            // Badge in alto a sinistra rispetto all'orientamento corrente
            val badgeLeft = vLeft + 22f
            val badgeTop = vTop + 20f
            val orientTag = if (isLandscape) " ▭" else ""
            val title = "${bs.scene.icon} ${bs.scene.label}$orientTag  ·  ${bs.qualityScore}%"
            val warmthTxt = when (bs.recommendedWarmth) {
                0 -> "Neutro"; 1 -> "Tram."; 2 -> "Alba"; 3 -> "Mare"; else -> "Mont."
            }
            val detailTxt = when (bs.recommendedDetail) { 0 -> "Morb."; 2 -> "Ultra"; else -> "Nitido" }
            val evTxt = if (abs(bs.recommendedEv) > 0.05f) String.format(" · EV%+.1f", bs.recommendedEv) else ""
            val sub = "Auto: ${bs.recommendedMode.label} · $detailTxt · $warmthTxt$evTxt"

            val boxW = maxOf(coachTitlePaint.measureText(title), coachSubPaint.measureText(sub)) + 34f
            val boxH = 82f
            val badgeRect = RectF(badgeLeft, badgeTop, badgeLeft + boxW, badgeTop + boxH)
            canvas.drawRoundRect(badgeRect, 16f, 16f, coachBgPaint)
            coachStrokePaint.color = accent
            canvas.drawRoundRect(badgeRect, 16f, 16f, coachStrokePaint)

            coachTitlePaint.color = accent
            canvas.drawText(title, badgeLeft + 17f, badgeTop + 34f, coachTitlePaint)
            canvas.drawText(sub, badgeLeft + 17f, badgeTop + 65f, coachSubPaint)

            // Pillola guida direzionale in basso rispetto all'orientamento corrente
            val tipText = bs.guidanceText
            val tipW = tipTextPaint.measureText(tipText) + 46f
            val tipH = 54f
            val tipTop = vTop + vh - 120f
            val tipRect = RectF(cx - tipW / 2f, tipTop, cx + tipW / 2f, tipTop + tipH)
            canvas.drawRoundRect(tipRect, 27f, 27f, tipPillBgPaint)
            coachStrokePaint.color = accent
            canvas.drawRoundRect(tipRect, 27f, 27f, coachStrokePaint)
            tipTextPaint.color = if (bs.isPerfect) accent else Color.WHITE
            canvas.drawText(tipText, cx, tipTop + 36f, tipTextPaint)

            canvas.restore()
        }

        // 4. Istogramma luminanza live + spia alte luci bruciate (in alto a destra)
        if (showHistogram && histBins.isNotEmpty()) {
            val hw = w * 0.25f
            val hh = hw * 0.44f
            val right = w - 22f
            val left = right - hw
            val top = 20f
            val bot = top + hh
            lastHistRect.set(left, top, right, bot)

            canvas.drawRoundRect(lastHistRect, 12f, 12f, histBgPaint)
            if (showZebras) {
                coachStrokePaint.color = Color.parseColor("#EF4444")
                canvas.drawRoundRect(lastHistRect, 12f, 12f, coachStrokePaint)
            }
            val pad = 7f
            val innerW = hw - pad * 2f
            val innerH = hh - pad * 2f
            val bw = innerW / histBins.size
            for (i in histBins.indices) {
                val bh = (histBins[i] * innerH).coerceIn(1f, innerH)
                val bx = left + pad + i * bw
                histBarPaint.color = if (i >= histBins.size - 4 && clippedHighlightPct > 1.8f) {
                    Color.parseColor("#EF4444")
                } else {
                    Color.argb(210, 226, 232, 240)
                }
                canvas.drawRect(bx, bot - pad - bh, bx + bw + 0.5f, bot - pad, histBarPaint)
            }
            val statusTxt = when {
                showZebras && clippedHighlightPct > 1.5f -> "🦓 ZEBRA · ${clippedHighlightPct.toInt()}%"
                showZebras -> "🦓 ZEBRA ON"
                clippedHighlightPct > 2.0f -> "☀ LUCI ${clippedHighlightPct.toInt()}%"
                else -> null
            }
            if (statusTxt != null) {
                canvas.drawText(statusTxt, left, bot + 26f, clipPaint)
            }
        }

        // 5. Anello Tap-to-Focus con blocco temporaneo AF (arco residuo + etichetta AF LOCK)
        val nowMs = System.currentTimeMillis()
        if (focusX >= 0f && nowMs < focusUntilMs) {
            val total = (focusUntilMs - focusStartMs).coerceAtLeast(1L).toFloat()
            val remainFrac = ((focusUntilMs - nowMs) / total).coerceIn(0f, 1f)
            val r = 56f
            canvas.drawCircle(focusX, focusY, r, focusBgPaint)
            val oval = RectF(focusX - r, focusY - r, focusX + r, focusY + r)
            canvas.drawArc(oval, -90f, 360f * remainFrac, false, focusPaint)
            canvas.drawCircle(focusX, focusY, 5f, focusPaint)
            val secLeft = ((focusUntilMs - nowMs + 999L) / 1000L).toInt().coerceAtLeast(1)
            canvas.drawText("AF LOCK ${secLeft}s", focusX, focusY + r + 30f, focusLabelPaint)
        }

        // 6. Badge Auto-Treppiede col giroscopio (tempi lunghi a ISO 50-100!)
        if (isTripodActive) {
            val label = "🔭 TREPPIEDE · ISO 50–100"
            val tw = focusLabelPaint.measureText(label)
            val padX = 24f
            val boxH = 44f
            val cx = w / 2f
            val cy = h - 42f
            val rect = RectF(cx - tw / 2f - padX, cy - boxH / 2f, cx + tw / 2f + padX, cy + boxH / 2f)
            coachBgPaint.color = Color.argb(195, 6, 46, 32)
            canvas.drawRoundRect(rect, 22f, 22f, coachBgPaint)
            coachBgPaint.color = Color.argb(185, 8, 13, 24)
            coachStrokePaint.color = Color.parseColor("#34D399")
            canvas.drawRoundRect(rect, 22f, 22f, coachStrokePaint)
            val oldColor = focusLabelPaint.color
            focusLabelPaint.color = Color.parseColor("#A7F3D0")
            canvas.drawText(label, cx, cy + 8f, focusLabelPaint)
            focusLabelPaint.color = oldColor
        }
    }

    /**
     * Disegna la vera Spirale Aurea di Fibonacci (suddivisione ricorsiva phi = 1.618034 su 8 livelli,
     * continuità C1 su ogni arco) ruotabile/specchiabile nei 4 quadranti (0=↘, 1=↙, 2=↖, 3=↗).
     */
    private fun drawGoldenSpiral(canvas: Canvas, w: Float, h: Float, orientation: Int) {
        val invPhi = 0.61803399f
        canvas.save()
        val cx = w * 0.5f
        val cy = h * 0.5f
        when (orientation and 3) {
            1 -> canvas.scale(-1f, 1f, cx, cy)
            2 -> canvas.scale(-1f, -1f, cx, cy)
            3 -> canvas.scale(1f, -1f, cx, cy)
        }

        var l = 0f
        var t = 0f
        var r = w
        var b = h
        val oval = RectF()

        for (step in 0 until 8) {
            val bw = r - l
            val bh = b - t
            if (bw < 3f || bh < 3f) break
            when (step and 3) {
                0 -> {
                    val ySplit = t + bh * invPhi
                    val ry = ySplit - t
                    canvas.drawLine(l, ySplit, r, ySplit, goldenGridPaint)
                    oval.set(l - bw, t, r, ySplit + ry)
                    canvas.drawArc(oval, 270f, 90f, false, goldenSpiralPaint)
                    t = ySplit
                }
                1 -> {
                    val xSplit = r - bw * invPhi
                    val rx = r - xSplit
                    canvas.drawLine(xSplit, t, xSplit, b, goldenGridPaint)
                    oval.set(xSplit - rx, t - bh, r, b)
                    canvas.drawArc(oval, 0f, 90f, false, goldenSpiralPaint)
                    r = xSplit
                }
                2 -> {
                    val ySplit = b - bh * invPhi
                    val ry = b - ySplit
                    canvas.drawLine(l, ySplit, r, ySplit, goldenGridPaint)
                    oval.set(l, ySplit - ry, r + bw, b)
                    canvas.drawArc(oval, 90f, 90f, false, goldenSpiralPaint)
                    b = ySplit
                }
                else -> {
                    val xSplit = l + bw * invPhi
                    val rx = xSplit - l
                    canvas.drawLine(xSplit, t, xSplit, b, goldenGridPaint)
                    oval.set(l, t, xSplit + rx, b + bh)
                    canvas.drawArc(oval, 180f, 90f, false, goldenSpiralPaint)
                    l = xSplit
                }
            }
        }
        // Punto focale aureo finale (dove posizionare il soggetto!)
        canvas.drawCircle((l + r) * 0.5f, (t + b) * 0.5f, 7f, goldenSpiralPaint)
        canvas.restore()
    }
}

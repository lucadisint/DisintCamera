package it.disint.camera

import android.graphics.*
import android.content.Context
import android.view.View
import kotlin.math.abs
import kotlin.math.hypot

class ProOverlayView(context: Context) : View(context) {
    var showGrid: Boolean = true
    var showLevel: Boolean = true
    var showHistogram: Boolean = true
    var showBestShotCoach: Boolean = true
    var warmthPreviewAlpha: Int = 0 // 0 = Neutro, 14 = Tramonto, 28 = Caldo+

    private val warmthOverlayPaint = Paint()

    private var rollDeg: Float = 0f
    private var histBins: FloatArray = FloatArray(64)
    private var clippedHighlightPct: Float = 0f
    private var bestShot: BestShotAnalysis? = null

    private var focusX: Float = -1f
    private var focusY: Float = -1f
    private var focusUntilMs: Long = 0L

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
        strokeWidth = 4f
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

    fun updateLevel(deg: Float) {
        rollDeg = deg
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
        }
        invalidate()
    }

    fun showFocusRing(x: Float, y: Float) {
        focusX = x
        focusY = y
        focusUntilMs = System.currentTimeMillis() + 1400L
        invalidate()
        postDelayed({ invalidate() }, 1450L)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return

        // 0. Anteprima live del calore (Tramonto / Caldo+) direttamente sul mirino
        if (warmthPreviewAlpha > 0) {
            warmthOverlayPaint.color = Color.argb(warmthPreviewAlpha, 255, 145, 50)
            canvas.drawRect(0f, 0f, w, h, warmthOverlayPaint)
        }

        // 1. Griglia dei terzi
        if (showGrid) {
            canvas.drawLine(w / 3f, 0f, w / 3f, h, gridPaint)
            canvas.drawLine(w * 2f / 3f, 0f, w * 2f / 3f, h, gridPaint)
            canvas.drawLine(0f, h / 3f, w, h / 3f, gridPaint)
            canvas.drawLine(0f, h * 2f / 3f, w, h * 2f / 3f, gridPaint)
        }

        // 2. Livella orizzonte giroscopica al centro
        if (showLevel) {
            val isLevel = abs(rollDeg) <= 1.1f
            levelPaint.color = if (isLevel) Color.parseColor("#34D399") else Color.argb(200, 255, 255, 255)
            val cx = w / 2f
            val cy = h / 2f
            val halfLen = w * 0.14f

            canvas.drawLine(cx - halfLen - 22f, cy, cx - halfLen - 8f, cy, levelPaint)
            canvas.drawLine(cx + halfLen + 8f, cy, cx + halfLen + 22f, cy, levelPaint)

            canvas.save()
            canvas.rotate(-rollDeg, cx, cy)
            canvas.drawLine(cx - halfLen, cy, cx - 16f, cy, levelPaint)
            canvas.drawLine(cx + 16f, cy, cx + halfLen, cy, levelPaint)
            canvas.restore()
        }

        // 3. Guida Visiva "SCATTO MIGLIORE" (Cerchio target + pallino centrale + badge scena/punteggio)
        val bs = bestShot
        if (showBestShotCoach && bs != null) {
            val cx = w / 2f
            val cy = h / 2f

            // Direzione di movimento: porta il pallino centrale dentro il cerchio target!
            val dx = (bs.targetNormX - bs.currentNormX).coerceIn(-0.24f, 0.24f)
            val dy = (bs.targetNormY - bs.currentNormY).coerceIn(-0.24f, 0.24f)
            val tx = cx - dx * w
            val ty = cy - dy * h
            val distPx = hypot(tx - cx, ty - cy)

            val accent = when {
                bs.isPerfect -> Color.parseColor("#34D399") // Verde smeraldo: scatto perfetto!
                bs.qualityScore >= 75 -> Color.parseColor("#FBBF24") // Oro: quasi perfetto
                else -> Color.parseColor("#38BDF8") // Azzurro guida
            }

            // Linea tratteggiata dal centro verso il target (solo quando non ancora allineato)
            if (!bs.isPerfect && distPx > 26f) {
                guideLinePaint.color = Color.argb(175, Color.red(accent), Color.green(accent), Color.blue(accent))
                canvas.drawLine(cx, cy, tx, ty, guideLinePaint)
            }

            // Cerchio Target ("Punto Ideale")
            val targetR = if (bs.isPerfect) 34f else 30f
            targetFillPaint.color = Color.argb(if (bs.isPerfect) 65 else 30, Color.red(accent), Color.green(accent), Color.blue(accent))
            targetRingPaint.color = accent
            canvas.drawCircle(tx, ty, targetR, targetFillPaint)
            canvas.drawCircle(tx, ty, targetR, targetRingPaint)

            // Pallino centrale di mira (si allinea dentro il cerchio target!)
            targetFillPaint.color = if (bs.isPerfect) accent else Color.WHITE
            canvas.drawCircle(cx, cy, if (bs.isPerfect) 12f else 9f, targetFillPaint)

            // Badge in alto a sinistra: Scena rilevata + Punteggio + Impostazione scelta
            val badgeLeft = 22f
            val badgeTop = 20f
            val title = "${bs.scene.icon} ${bs.scene.label}  ·  ${bs.qualityScore}%"
            val warmthTxt = when (bs.recommendedWarmth) { 0 -> "Neutro"; 2 -> "Caldo+"; else -> "Tram." }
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

            // Pillola guida direzionale in alto-basso (sopra il banner stato)
            val tipText = bs.guidanceText
            val tipW = tipTextPaint.measureText(tipText) + 46f
            val tipH = 54f
            val tipTop = h - 128f
            val tipRect = RectF(cx - tipW / 2f, tipTop, cx + tipW / 2f, tipTop + tipH)
            canvas.drawRoundRect(tipRect, 27f, 27f, tipPillBgPaint)
            coachStrokePaint.color = accent
            canvas.drawRoundRect(tipRect, 27f, 27f, coachStrokePaint)
            tipTextPaint.color = if (bs.isPerfect) accent else Color.WHITE
            canvas.drawText(tipText, cx, tipTop + 36f, tipTextPaint)
        }

        // 4. Istogramma luminanza live + spia alte luci bruciate (in alto a destra)
        if (showHistogram && histBins.isNotEmpty()) {
            val hw = w * 0.25f
            val hh = hw * 0.44f
            val right = w - 22f
            val left = right - hw
            val top = 20f
            val bot = top + hh

            canvas.drawRoundRect(RectF(left, top, right, bot), 12f, 12f, histBgPaint)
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
            if (clippedHighlightPct > 2.0f) {
                canvas.drawText("☀ LUCI ${clippedHighlightPct.toInt()}%", left, bot + 26f, clipPaint)
            }
        }

        // 5. Anello Tap-to-Focus
        if (focusX >= 0f && System.currentTimeMillis() < focusUntilMs) {
            val r = 56f
            canvas.drawCircle(focusX, focusY, r, focusPaint)
        }
    }
}

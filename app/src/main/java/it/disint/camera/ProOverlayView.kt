package it.disint.camera

import android.content.Context
import android.graphics.*
import android.view.View
import kotlin.math.abs

class ProOverlayView(context: Context) : View(context) {
    var showGrid: Boolean = true
    var showLevel: Boolean = true
    var showHistogram: Boolean = true
    var warmthPreviewAlpha: Int = 0 // 0 = Neutro, 18 = Tramonto, 34 = Caldo+

    private val warmthOverlayPaint = Paint()

    private var rollDeg: Float = 0f
    private var histBins: FloatArray = FloatArray(64)
    private var clippedHighlightPct: Float = 0f

    private var focusX: Float = -1f
    private var focusY: Float = -1f
    private var focusUntilMs: Long = 0L

    private val gridPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.argb(95, 255, 255, 255)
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

    fun updateLevel(deg: Float) {
        rollDeg = deg
        invalidate()
    }

    fun updateHistogram(bins: FloatArray, clippedPct: Float) {
        histBins = bins
        clippedHighlightPct = clippedPct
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
            val isLevel = abs(rollDeg) <= 0.9f
            levelPaint.color = if (isLevel) Color.parseColor("#34D399") else Color.argb(200, 255, 255, 255)
            val cx = w / 2f
            val cy = h / 2f
            val halfLen = w * 0.14f

            // Tacche fisse di riferimento
            canvas.drawLine(cx - halfLen - 22f, cy, cx - halfLen - 8f, cy, levelPaint)
            canvas.drawLine(cx + halfLen + 8f, cy, cx + halfLen + 22f, cy, levelPaint)

            // Barra rotante
            canvas.save()
            canvas.rotate(-rollDeg, cx, cy)
            canvas.drawLine(cx - halfLen, cy, cx - 14f, cy, levelPaint)
            canvas.drawLine(cx + 14f, cy, cx + halfLen, cy, levelPaint)
            canvas.restore()
        }

        // 3. Istogramma luminanza live + spia alte luci bruciate
        if (showHistogram && histBins.isNotEmpty()) {
            val hw = w * 0.28f
            val hh = hw * 0.44f
            val right = w - 24f
            val left = right - hw
            val top = 20f
            val bot = top + hh

            canvas.drawRoundRect(RectF(left, top, right, bot), 12f, 12f, histBgPaint)
            val pad = 8f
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

        // 4. Anello Tap-to-Focus
        if (focusX >= 0f && System.currentTimeMillis() < focusUntilMs) {
            val r = 56f
            canvas.drawCircle(focusX, focusY, r, focusPaint)
        }
    }
}

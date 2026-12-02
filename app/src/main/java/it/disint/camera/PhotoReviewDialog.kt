package it.disint.camera

import android.app.Dialog
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.graphics.*
import android.graphics.drawable.GradientDrawable
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.view.*
import android.widget.*
import androidx.exifinterface.media.ExifInterface
import kotlinx.coroutines.*
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Revisione rapida 1:1 in-app con pinch-to-zoom / doppio tap 100% pixel-peep,
 * lettura EXIF completa e tasto "Esporta Storia 9:16 HD" (1080x1920 nitida anti-compressione social).
 */
class PhotoReviewDialog(
    private val context: Context,
    private val photoUri: Uri,
    private val scope: CoroutineScope
) {
    fun show() {
        val dialog = Dialog(context, android.R.style.Theme_Black_NoTitleBar_Fullscreen)
        val dp = { v: Int -> (v * context.resources.displayMetrics.density).toInt() }

        val root = FrameLayout(context).apply {
            setBackgroundColor(Color.parseColor("#070B14"))
        }

        val zoomView = ZoomablePhotoView(context).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        }
        root.addView(zoomView)

        val exifBar = TextView(context).apply {
            text = "Caricamento foto 1:1 e EXIF…"
            setTextColor(Color.parseColor("#E2E8F0"))
            textSize = 11.5f
            typeface = Typeface.MONOSPACE
            setPadding(dp(12), dp(10), dp(12), dp(10))
            setBackgroundColor(Color.argb(205, 10, 16, 29))
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP
            )
        }
        root.addView(exifBar)

        val bottomBar = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(Color.argb(225, 10, 16, 29))
            setPadding(dp(10), dp(10), dp(10), dp(18))
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM
            )
        }

        fun makeBtn(label: String, bgHex: String, txtHex: String, weight: Float, onClick: () -> Unit): TextView =
            TextView(context).apply {
                text = label
                gravity = Gravity.CENTER
                textSize = 12f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(Color.parseColor(txtHex))
                background = GradientDrawable().apply {
                    setColor(Color.parseColor(bgHex))
                    cornerRadius = dp(14).toFloat()
                }
                setPadding(dp(8), dp(11), dp(8), dp(11))
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, weight).apply {
                    setMargins(dp(4), 0, dp(4), 0)
                }
                setOnClickListener { onClick() }
            }

        var loadedBmp: Bitmap? = null

        val storyBtn = makeBtn("📲 Storia 9:16 HD", "#FBBF24", "#0A101D", 1.55f) {
            val bmp = loadedBmp ?: return@makeBtn
            Toast.makeText(context, "Esportazione Storia 9:16 HD (1080×1920)…", Toast.LENGTH_SHORT).show()
            scope.launch {
                val outUri = withContext(Dispatchers.IO) { exportStory916Hd(bmp) }
                if (outUri != null) {
                    Toast.makeText(context, "✓ Storia 9:16 HD salvata in Galleria!", Toast.LENGTH_LONG).show()
                    try {
                        val share = Intent(Intent.ACTION_SEND).apply {
                            type = "image/jpeg"
                            putExtra(Intent.EXTRA_STREAM, outUri)
                            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                        }
                        context.startActivity(Intent.createChooser(share, "Condividi Storia 9:16 HD"))
                    } catch (_: Exception) {}
                } else {
                    Toast.makeText(context, "Errore esportazione Storia 9:16", Toast.LENGTH_SHORT).show()
                }
            }
        }

        val galleryBtn = makeBtn("🖼 Galleria", "#1E293B", "#E2E8F0", 1.0f) {
            try {
                context.startActivity(Intent(Intent.ACTION_VIEW, photoUri).apply {
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                })
            } catch (_: Exception) {}
        }

        val closeBtn = makeBtn("✕ Chiudi", "#334155", "#FFFFFF", 0.9f) {
            dialog.dismiss()
        }

        bottomBar.addView(storyBtn)
        bottomBar.addView(galleryBtn)
        bottomBar.addView(closeBtn)
        root.addView(bottomBar)

        dialog.setContentView(root)
        dialog.setOnDismissListener {
            zoomView.setBitmap(null)
            loadedBmp?.recycle()
            loadedBmp = null
        }
        dialog.show()

        scope.launch {
            val (bmp, exifSummary) = withContext(Dispatchers.IO) { loadFullBitmapAndExif() }
            if (!dialog.isShowing) {
                bmp?.recycle()
                return@launch
            }
            loadedBmp = bmp
            if (bmp != null) {
                zoomView.setBitmap(bmp)
                exifBar.text = "$exifSummary\nDoppio tap per zoom 1:1 (100%) · Pizzica per ingrandire"
            } else {
                exifBar.text = "Impossibile caricare la foto"
            }
        }
    }

    private fun loadFullBitmapAndExif(): Pair<Bitmap?, String> {
        val resolver = context.contentResolver
        var orient = ExifInterface.ORIENTATION_NORMAL
        var exifLine = ""
        try {
            resolver.openInputStream(photoUri)?.use { ins ->
                val ex = ExifInterface(ins)
                orient = ex.getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
                val iso = ex.getAttribute(ExifInterface.TAG_PHOTOGRAPHIC_SENSITIVITY) ?: "?"
                val expRaw = ex.getAttributeDouble(ExifInterface.TAG_EXPOSURE_TIME, 0.0)
                val expStr = when {
                    expRaw <= 0.0 -> "?"
                    expRaw >= 0.5 -> String.format(Locale.US, "%.1fs", expRaw)
                    else -> "1/${(1.0 / expRaw).roundToInt().coerceAtLeast(1)}s"
                }
                val fNum = ex.getAttribute(ExifInterface.TAG_F_NUMBER)?.let { "f/$it" } ?: ""
                val f35 = ex.getAttribute(ExifInterface.TAG_FOCAL_LENGTH_IN_35MM_FILM)?.let { "${it}mm" } ?: ""
                val hasGps = ex.latLong != null
                val gpsStr = if (hasGps) " · 📍GPS" else ""
                val sw = ex.getAttribute(ExifInterface.TAG_SOFTWARE) ?: "Disint Camera"
                exifLine = "$sw\nISO $iso · $expStr · $fNum $f35$gpsStr"
            }
        } catch (_: Exception) {}

        val rawBmp = try {
            resolver.openInputStream(photoUri)?.use { ins -> BitmapFactory.decodeStream(ins) }
        } catch (_: Exception) { null } ?: return null to exifLine

        val rotDeg = when (orient) {
            ExifInterface.ORIENTATION_ROTATE_90 -> 90f
            ExifInterface.ORIENTATION_ROTATE_180 -> 180f
            ExifInterface.ORIENTATION_ROTATE_270 -> 270f
            else -> 0f
        }
        val finalBmp = if (rotDeg != 0f) {
            val m = Matrix().apply { postRotate(rotDeg) }
            val rotated = Bitmap.createBitmap(rawBmp, 0, 0, rawBmp.width, rawBmp.height, m, true)
            rawBmp.recycle()
            rotated
        } else rawBmp

        return finalBmp to "${finalBmp.width}×${finalBmp.height} · $exifLine"
    }

    /**
     * Esporta una Storia 9:16 HD (1080×1920) ritagliata al centro con downscaling di alta qualità
     * + nitidezza C++ mirata anti-compressione WhatsApp/Instagram (qualità JPG 96%).
     */
    private fun exportStory916Hd(src: Bitmap): Uri? {
        return try {
            val targetW = 1080
            val targetH = 1920
            val targetAspect = targetW.toFloat() / targetH.toFloat()
            val srcW = src.width
            val srcH = src.height
            val srcAspect = srcW.toFloat() / srcH.toFloat()

            val cropRect = if (srcAspect > targetAspect) {
                val cw = (srcH * targetAspect).roundToInt().coerceIn(1, srcW)
                val cx = (srcW - cw) / 2
                Rect(cx, 0, cx + cw, srcH)
            } else {
                val ch = (srcW / targetAspect).roundToInt().coerceIn(1, srcH)
                val cy = (srcH - ch) / 2
                Rect(0, cy, srcW, cy + ch)
            }

            val storyBmp = Bitmap.createBitmap(targetW, targetH, Bitmap.Config.ARGB_8888)
            val canvas = Canvas(storyBmp)
            val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG or Paint.DITHER_FLAG)
            canvas.drawBitmap(src, cropRect, Rect(0, 0, targetW, targetH), paint)

            // Micro-sharpening C++ calibrato su 1080p per resistere alla ricompressione WhatsApp/Instagram!
            HdrNative.sharpenStoryBitmap(storyBmp, 0.42f)

            val ts = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
            val values = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, "DISINT_STORY_${ts}.jpg")
                put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    put(MediaStore.Images.Media.RELATIVE_PATH, "${Environment.DIRECTORY_DCIM}/DisintCamera")
                    put(MediaStore.Images.Media.IS_PENDING, 1)
                }
            }
            val resolver = context.contentResolver
            val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
            if (uri != null) {
                resolver.openOutputStream(uri)?.use { out ->
                    storyBmp.compress(Bitmap.CompressFormat.JPEG, 96, out)
                    out.flush()
                }
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    resolver.update(uri, ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) }, null, null)
                }
            }
            storyBmp.recycle()
            uri
        } catch (_: Exception) {
            null
        }
    }
}

/**
 * ImageView personalizzata con pinch-to-zoom fluido, pan e doppio tap per passare istantaneamente
 * tra vista intera e zoom 1:1 reale (100% pixel-peep)!
 */
private class ZoomablePhotoView(context: Context) : View(context) {
    private var bitmap: Bitmap? = null
    private val matrixDraw = Matrix()
    private val paint = Paint(Paint.FILTER_BITMAP_FLAG)

    private var fitScale = 1f
    private var currentScale = 1f
    private var transX = 0f
    private var transY = 0f
    private var lastTouchX = 0f
    private var lastTouchY = 0f
    private var isDragging = false

    private val scaleDetector = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScale(detector: ScaleGestureDetector): Boolean {
            val bmp = bitmap ?: return false
            val maxScale = max(3.0f, 1.5f / fitScale.coerceAtLeast(0.1f))
            val newScale = (currentScale * detector.scaleFactor).coerceIn(fitScale, maxScale)
            val factor = newScale / currentScale
            transX = detector.focusX - (detector.focusX - transX) * factor
            transY = detector.focusY - (detector.focusY - transY) * factor
            currentScale = newScale
            clampTranslation(bmp)
            invalidate()
            return true
        }
    })

    private val gestureDetector = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDoubleTap(e: MotionEvent): Boolean {
            val bmp = bitmap ?: return true
            if (currentScale > fitScale * 1.15f) {
                resetToFit(bmp)
            } else {
                // Zoom 1:1 reale (1 pixel immagine = 1 pixel schermo) centrato sul punto toccato!
                val targetScale = max(1.0f, fitScale * 2.6f)
                val factor = targetScale / currentScale
                transX = e.x - (e.x - transX) * factor
                transY = e.y - (e.y - transY) * factor
                currentScale = targetScale
                clampTranslation(bmp)
                invalidate()
            }
            return true
        }
    })

    fun setBitmap(bmp: Bitmap?) {
        bitmap = bmp
        if (bmp != null && width > 0 && height > 0) {
            resetToFit(bmp)
        } else {
            invalidate()
        }
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        bitmap?.let { resetToFit(it) }
    }

    private fun resetToFit(bmp: Bitmap) {
        if (width <= 0 || height <= 0) return
        fitScale = min(width.toFloat() / bmp.width, height.toFloat() / bmp.height)
        currentScale = fitScale
        transX = (width - bmp.width * fitScale) * 0.5f
        transY = (height - bmp.height * fitScale) * 0.5f
        invalidate()
    }

    private fun clampTranslation(bmp: Bitmap) {
        val drawW = bmp.width * currentScale
        val drawH = bmp.height * currentScale
        transX = if (drawW <= width) (width - drawW) * 0.5f else transX.coerceIn(width - drawW, 0f)
        transY = if (drawH <= height) (height - drawH) * 0.5f else transY.coerceIn(height - drawH, 0f)
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        scaleDetector.onTouchEvent(event)
        gestureDetector.onTouchEvent(event)
        val bmp = bitmap ?: return true

        when (event.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                lastTouchX = event.x
                lastTouchY = event.y
                isDragging = true
            }
            MotionEvent.ACTION_MOVE -> {
                if (isDragging && !scaleDetector.isInProgress && currentScale > fitScale * 1.02f) {
                    transX += event.x - lastTouchX
                    transY += event.y - lastTouchY
                    clampTranslation(bmp)
                    lastTouchX = event.x
                    lastTouchY = event.y
                    invalidate()
                }
            }
            MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> isDragging = false
        }
        return true
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val bmp = bitmap ?: return
        matrixDraw.reset()
        matrixDraw.postScale(currentScale, currentScale)
        matrixDraw.postTranslate(transX, transY)
        canvas.drawBitmap(bmp, matrixDraw, paint)
    }
}

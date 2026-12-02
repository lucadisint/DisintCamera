package it.disint.camera

import android.app.AlertDialog
import android.app.Dialog
import android.content.ContentUris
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
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import androidx.exifinterface.media.ExifInterface
import kotlinx.coroutines.*
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/**
 * Revisione rapida 1:1 in-app con:
 * - Sfoglio di tutte le foto in DCIM/DisintCamera (swipe destra/sinistra quando non zoommato + frecce ◀ ▶)
 * - Pinch-to-zoom fluido e doppio tap 1:1 reale (100% pixel-peep)
 * - Lettura EXIF completa (risoluzione, ISO, tempo, lente, GPS)
 * - Esporta Storia 9:16 HD (1080x1920 con sharpening C++ anti-compressione social), Apri Galleria ed Elimina
 * - Gestione completa WindowInsets Android 15/16/17 (pulsanti sempre visibili sopra la barra di navigazione!)
 */
class PhotoReviewDialog(
    private val context: Context,
    private val initialUri: Uri,
    private val scope: CoroutineScope,
    private val onLatestChanged: ((Uri?) -> Unit)? = null
) {
    private val photoList = mutableListOf<Uri>()
    private var currentIndex = 0
    private var loadedBmp: Bitmap? = null
    private var loadJob: Job? = null

    fun show() {
        val dialog = Dialog(context, android.R.style.Theme_Black_NoTitleBar_Fullscreen)
        dialog.window?.let { win ->
            win.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                win.setDecorFitsSystemWindows(false)
            }
        }

        val dp = { v: Int -> (v * context.resources.displayMetrics.density).toInt() }

        val root = FrameLayout(context).apply {
            setBackgroundColor(Color.parseColor("#070B14"))
        }

        var showIndex: (Int) -> Unit = {}

        val zoomView = ZoomablePhotoView(
            context = context,
            onSwipePrev = { if (currentIndex > 0) showIndex(currentIndex - 1) },
            onSwipeNext = { if (currentIndex < photoList.size - 1) showIndex(currentIndex + 1) }
        ).apply {
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            )
        }
        root.addView(zoomView)

        // Barra superiore: EXIF + contatore + frecce ◀ ▶
        val topHeader = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(Color.argb(215, 10, 16, 29))
            setPadding(dp(10), dp(10), dp(10), dp(10))
            layoutParams = FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP
            )
        }

        val exifBar = TextView(context).apply {
            text = "Caricamento foto 1:1 e EXIF…"
            setTextColor(Color.parseColor("#E2E8F0"))
            textSize = 11f
            typeface = Typeface.MONOSPACE
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }

        fun makeNavBtn(symbol: String, onClick: () -> Unit): TextView = TextView(context).apply {
            text = symbol
            gravity = Gravity.CENTER
            textSize = 15f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
            background = GradientDrawable().apply {
                setColor(Color.parseColor("#1E293B"))
                setStroke(dp(1), Color.parseColor("#475569"))
                cornerRadius = dp(10).toFloat()
            }
            setPadding(dp(10), dp(6), dp(10), dp(6))
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                marginStart = dp(4)
            }
            setOnClickListener { onClick() }
        }

        val prevBtn = makeNavBtn("◀") { if (currentIndex > 0) showIndex(currentIndex - 1) }
        val nextBtn = makeNavBtn("▶") { if (currentIndex < photoList.size - 1) showIndex(currentIndex + 1) }

        topHeader.addView(exifBar)
        topHeader.addView(prevBtn)
        topHeader.addView(nextBtn)
        root.addView(topHeader)

        // Barra inferiore pulsanti (con padding WindowInsets per stare SEMPRE sopra i 3 tasti di sistema!)
        val bottomBar = LinearLayout(context).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(Color.argb(230, 10, 16, 29))
            setPadding(dp(10), dp(10), dp(10), dp(16))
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
                textSize = 11.5f
                maxLines = 1
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(Color.parseColor(txtHex))
                background = GradientDrawable().apply {
                    setColor(Color.parseColor(bgHex))
                    cornerRadius = dp(14).toFloat()
                }
                setPadding(dp(6), dp(11), dp(6), dp(11))
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, weight).apply {
                    setMargins(dp(3), 0, dp(3), 0)
                }
                setOnClickListener { onClick() }
            }

        val storyBtn = makeBtn("📲 Storia 9:16", "#FBBF24", "#0A101D", 1.55f) {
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

        val galleryBtn = makeBtn("🖼 Galleria", "#1E293B", "#E2E8F0", 1.15f) {
            val curUri = photoList.getOrNull(currentIndex) ?: initialUri
            try {
                context.startActivity(Intent(Intent.ACTION_VIEW).apply {
                    setDataAndType(curUri, "image/jpeg")
                    addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                })
            } catch (_: Exception) {}
        }

        val deleteBtn = makeBtn("🗑", "#3B151B", "#FCA5A5", 0.65f) {
            val curUri = photoList.getOrNull(currentIndex) ?: return@makeBtn
            AlertDialog.Builder(context)
                .setTitle("Eliminare questa foto?")
                .setMessage("La foto verrà rimossa dalla Galleria.")
                .setPositiveButton("Elimina") { _, _ ->
                    scope.launch {
                        val deleted = withContext(Dispatchers.IO) {
                            try { context.contentResolver.delete(curUri, null, null) > 0 } catch (_: Exception) { false }
                        }
                        if (deleted) {
                            photoList.removeAt(currentIndex)
                            onLatestChanged?.invoke(photoList.firstOrNull())
                            if (photoList.isEmpty()) {
                                Toast.makeText(context, "Foto eliminata", Toast.LENGTH_SHORT).show()
                                dialog.dismiss()
                            } else {
                                val nextIdx = currentIndex.coerceAtMost(photoList.size - 1)
                                showIndex(nextIdx)
                                Toast.makeText(context, "Foto eliminata", Toast.LENGTH_SHORT).show()
                            }
                        } else {
                            Toast.makeText(context, "Impossibile eliminare (usa la Galleria di sistema)", Toast.LENGTH_SHORT).show()
                        }
                    }
                }
                .setNegativeButton("Annulla", null)
                .show()
        }

        val closeBtn = makeBtn("✕ Chiudi", "#334155", "#FFFFFF", 0.95f) {
            dialog.dismiss()
        }

        bottomBar.addView(storyBtn)
        bottomBar.addView(galleryBtn)
        bottomBar.addView(deleteBtn)
        bottomBar.addView(closeBtn)
        root.addView(bottomBar)

        // Applica SEMPRE i margini reali della status bar (in alto) e della barra di navigazione Samsung (in basso)!
        ViewCompat.setOnApplyWindowInsetsListener(root) { _, insets ->
            val sys = insets.getInsets(WindowInsetsCompat.Type.systemBars() or WindowInsetsCompat.Type.displayCutout())
            val topSafe = if (sys.top > 0) sys.top else dp(32)
            val botSafe = if (sys.bottom > 0) sys.bottom else dp(48)
            topHeader.setPadding(dp(10), topSafe + dp(8), dp(10), dp(10))
            bottomBar.setPadding(dp(10), dp(10), dp(10), botSafe + dp(14))
            insets
        }

        showIndex = { idx ->
            if (photoList.isNotEmpty()) {
                currentIndex = idx.coerceIn(0, photoList.size - 1)
                val targetUri = photoList[currentIndex]
                prevBtn.alpha = if (currentIndex > 0) 1.0f else 0.35f
                nextBtn.alpha = if (currentIndex < photoList.size - 1) 1.0f else 0.35f
                val counter = "${currentIndex + 1}/${photoList.size}"
                exifBar.text = "[$counter] Caricamento…"

                loadJob?.cancel()
                loadJob = scope.launch {
                    val (bmp, exifSummary) = withContext(Dispatchers.IO) { loadFullBitmapAndExif(targetUri) }
                    if (!dialog.isShowing) {
                        bmp?.recycle()
                        return@launch
                    }
                    val oldBmp = loadedBmp
                    loadedBmp = bmp
                    zoomView.setBitmap(bmp)
                    if (oldBmp != null && oldBmp !== bmp) oldBmp.recycle()

                    exifBar.text = if (bmp != null) {
                        "[$counter] $exifSummary\nScorri ◀▶ per le altre foto · Doppio tap = zoom 1:1"
                    } else {
                        "[$counter] Impossibile caricare la foto"
                    }
                }
            }
        }

        dialog.setContentView(root)
        dialog.setOnDismissListener {
            loadJob?.cancel()
            zoomView.setBitmap(null)
            loadedBmp?.recycle()
            loadedBmp = null
        }
        dialog.show()
        ViewCompat.requestApplyInsets(root)

        // Carica l'elenco completo delle foto scattate con Disint Camera (più recente per prima)
        scope.launch {
            val allUris = withContext(Dispatchers.IO) { queryDisintCameraPhotos(context) }
            if (!dialog.isShowing) return@launch
            photoList.clear()
            photoList.addAll(allUris)
            val startIdx = photoList.indexOfFirst { it == initialUri }
            if (startIdx >= 0) {
                showIndex(startIdx)
            } else {
                photoList.add(0, initialUri)
                showIndex(0)
            }
        }
    }

    private fun loadFullBitmapAndExif(targetUri: Uri): Pair<Bitmap?, String> {
        val resolver = context.contentResolver
        var orient = ExifInterface.ORIENTATION_NORMAL
        var exifLine = ""
        try {
            resolver.openInputStream(targetUri)?.use { ins ->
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
            resolver.openInputStream(targetUri)?.use { ins -> BitmapFactory.decodeStream(ins) }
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

    companion object {
        fun queryDisintCameraPhotos(context: Context): List<Uri> {
            val out = mutableListOf<Uri>()
            try {
                val projection = arrayOf(MediaStore.Images.Media._ID)
                val selection = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    "${MediaStore.Images.Media.RELATIVE_PATH} LIKE ? AND ${MediaStore.Images.Media.MIME_TYPE} = ?"
                } else {
                    "${MediaStore.Images.Media.DISPLAY_NAME} LIKE ? AND ${MediaStore.Images.Media.MIME_TYPE} = ?"
                }
                val args = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    arrayOf("%DisintCamera%", "image/jpeg")
                } else {
                    arrayOf("DISINT_%", "image/jpeg")
                }
                val sort = "${MediaStore.Images.Media.DATE_ADDED} DESC, ${MediaStore.Images.Media._ID} DESC"
                context.contentResolver.query(
                    MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                    projection,
                    selection,
                    args,
                    sort
                )?.use { c ->
                    val idCol = c.getColumnIndexOrThrow(MediaStore.Images.Media._ID)
                    var count = 0
                    while (c.moveToNext() && count < 120) {
                        out.add(ContentUris.withAppendedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, c.getLong(idCol)))
                        count++
                    }
                }
            } catch (_: Exception) {}
            return out
        }

        fun loadThumbnailSafe(context: Context, uri: Uri): Bitmap? {
            return try {
                val opts = BitmapFactory.Options().apply { inSampleSize = 8 }
                context.contentResolver.openInputStream(uri)?.use { ins ->
                    BitmapFactory.decodeStream(ins, null, opts)
                }
            } catch (_: Exception) { null }
        }
    }
}

/**
 * ImageView personalizzata con pinch-to-zoom, pan, doppio tap 1:1 (100% pixel-peep)
 * e swipe destra/sinistra (quando non zoommata) per sfogliare tutte le foto!
 */
private class ZoomablePhotoView(
    context: Context,
    private val onSwipePrev: () -> Unit,
    private val onSwipeNext: () -> Unit
) : View(context) {
    private var bitmap: Bitmap? = null
    private val matrixDraw = Matrix()
    private val paint = Paint(Paint.FILTER_BITMAP_FLAG)

    private var fitScale = 1f
    private var currentScale = 1f
    private var transX = 0f
    private var transY = 0f
    private var downX = 0f
    private var downY = 0f
    private var lastTouchX = 0f
    private var lastTouchY = 0f
    private var isDragging = false
    private var hadMultiTouch = false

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
                downX = event.x
                downY = event.y
                lastTouchX = event.x
                lastTouchY = event.y
                isDragging = true
                hadMultiTouch = false
            }
            MotionEvent.ACTION_POINTER_DOWN -> {
                hadMultiTouch = true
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
            MotionEvent.ACTION_UP -> {
                if (isDragging && !hadMultiTouch && currentScale <= fitScale * 1.04f) {
                    val dx = event.x - downX
                    val dy = event.y - downY
                    if (abs(dx) > 110f && abs(dx) > abs(dy) * 1.4f) {
                        if (dx < 0f) onSwipeNext() else onSwipePrev()
                    }
                }
                isDragging = false
            }
            MotionEvent.ACTION_CANCEL -> isDragging = false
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

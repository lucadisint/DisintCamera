package it.disint.camera

import android.Manifest
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.*
import android.graphics.drawable.GradientDrawable
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.net.Uri
import android.os.Bundle
import android.view.Gravity
import android.view.MotionEvent
import android.view.TextureView
import android.view.View
import android.view.ViewGroup
import android.widget.*
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import kotlinx.coroutines.*
import java.util.Locale
import kotlin.math.atan2

class MainActivity : AppCompatActivity(), SensorEventListener {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    private lateinit var textureView: TextureView
    private lateinit var overlayView: ProOverlayView
    private lateinit var telemetryText: TextView
    private lateinit var statusBanner: TextView
    private lateinit var shutterBtn: TextView
    private lateinit var thumbView: ImageView
    private lateinit var lockBtn: TextView
    private lateinit var evLabel: TextView
    private lateinit var zoomRow: LinearLayout
    private lateinit var modeRow: LinearLayout
    private lateinit var timerBtn: TextView
    private lateinit var gridBtn: TextView
    private lateinit var warmthBtn: TextView
    private lateinit var detailBtn: TextView
    private lateinit var aebBtn: TextView

    private lateinit var cameraController: CameraController
    private lateinit var sensorManager: SensorManager
    private var accelSensor: Sensor? = null

    private var selectedMode: CaptureMode = CaptureMode.HDR3
    private var timerSeconds: Int = 0 // 0, 2, 5
    private var warmthLevel: Int = 1 // 0 = Neutro, 1 = Tramonto (+0.40), 2 = Caldo (+0.85)
    private var detailLevel: Int = 1 // 0 = Morbido (0.15), 1 = Nitido (0.42), 2 = Ultra (0.72)
    private var saveBrackets: Boolean = false
    private var lastSavedUri: Uri? = null
    private var isShooting: Boolean = false
    private var deviceOrientationDeg: Int = 0
    private var histJob: Job? = null

    private val camPermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) startCameraIfReady()
        else Toast.makeText(this, "Serve il permesso Fotocamera per scattare", Toast.LENGTH_LONG).show()
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)

        sensorManager = getSystemService(Context.SENSOR_SERVICE) as SensorManager
        accelSensor = sensorManager.getDefaultSensor(Sensor.TYPE_GRAVITY)
            ?: sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)

        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#060A12"))
            layoutParams = ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.MATCH_PARENT
            )
        }

        // 1. TOP BAR (Timer, Griglia, Calore, Dettaglio)
        val topBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(Color.parseColor("#0B111E"))
            setPadding(dp(10), dp(34), dp(10), dp(8))
        }
        timerBtn = makeTopChip("⏱ 0s") {
            timerSeconds = when (timerSeconds) { 0 -> 2; 2 -> 5; else -> 0 }
            refreshTopChips()
        }
        gridBtn = makeTopChip("⊞ Griglia") {
            overlayView.showGrid = !overlayView.showGrid
            overlayView.invalidate()
            refreshTopChips()
        }
        warmthBtn = makeTopChip("☀ Tramonto") {
            warmthLevel = (warmthLevel + 1) % 3
            refreshTopChips()
            val msg = when (warmthLevel) {
                0 -> "Colore Neutro: toni fedeli senza tinta calda"
                1 -> "Colore Tramonto: toni leggermente caldi (anteprima + foto)"
                else -> "Colore Caldo+: esalta oro e rossi di albe/tramonti"
            }
            showBanner(msg, autoHideMs = 2200L)
        }
        detailBtn = makeTopChip("✦ Nitido") {
            detailLevel = (detailLevel + 1) % 3
            refreshTopChips()
            val msg = when (detailLevel) {
                0 -> "Dettaglio Morbido: naturale, ideale di notte ad alti ISO"
                1 -> "Dettaglio Nitido: equilibrio ideale per tramonti e città"
                else -> "Dettaglio Ultra: massima incisione micro-dettagli"
            }
            showBanner(msg, autoHideMs = 2200L)
        }
        aebBtn = makeTopChip("AEB") {
            saveBrackets = !saveBrackets
            refreshTopChips()
            val msg = if (saveBrackets) {
                "AEB+ ATTIVO: salva in Galleria sia l'HDR fuso sia i singoli scatti -EV / 0 / +EV"
            } else {
                "AEB+ disattivo: salva solo la foto finale fusa in Galleria"
            }
            showBanner(msg, autoHideMs = 2800L)
        }
        listOf(timerBtn, gridBtn, warmthBtn, detailBtn, aebBtn).forEach { topBar.addView(it) }
        root.addView(topBar)

        // Barra telemetria sensore live
        telemetryText = TextView(this).apply {
            text = "Disint Camera Pro · Inizializzazione sensore…"
            gravity = Gravity.CENTER
            textSize = 11.5f
            typeface = Typeface.MONOSPACE
            setTextColor(Color.parseColor("#94A3B8"))
            setBackgroundColor(Color.parseColor("#090E18"))
            setPadding(dp(8), dp(4), dp(8), dp(4))
        }
        root.addView(telemetryText)

        // 2. MIRINO 4:3 + OVERLAY PRO (Livella, Griglia, Istogramma live, Tap-to-Focus)
        val screenW = resources.displayMetrics.widthPixels
        val vfHeight = (screenW * 4) / 3
        val viewfinderBox = FrameLayout(this).apply {
            setBackgroundColor(Color.BLACK)
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f)
        }

        textureView = TextureView(this).apply {
            layoutParams = FrameLayout.LayoutParams(screenW, vfHeight, Gravity.CENTER)
        }
        overlayView = ProOverlayView(this).apply {
            layoutParams = FrameLayout.LayoutParams(screenW, vfHeight, Gravity.CENTER)
        }

        statusBanner = TextView(this).apply {
            textSize = 13.5f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.WHITE)
            background = pillBg("#CC0F172A", "#FBBF24", 20)
            setPadding(dp(16), dp(8), dp(16), dp(8))
            visibility = View.GONE
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            ).apply { bottomMargin = dp(14) }
        }

        viewfinderBox.addView(textureView)
        viewfinderBox.addView(overlayView)
        viewfinderBox.addView(statusBanner)
        root.addView(viewfinderBox)

        // 3. PANNELLO CONTROLLI PRO IN BASSO
        val bottomPanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.parseColor("#0B111E"))
            setPadding(dp(12), dp(8), dp(12), dp(16))
        }

        // Riga Zoom (0.6x / 1x / 3x / 10x)
        zoomRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(6)
            }
        }
        bottomPanel.addView(zoomRow)

        // Riga Slider Esposizione EV (-3.0 .. +3.0)
        val evRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(8)
            }
        }
        evLabel = TextView(this).apply {
            text = "EV 0.0"
            textSize = 12f
            typeface = Typeface.MONOSPACE
            setTextColor(Color.parseColor("#FBBF24"))
            width = dp(62)
            setOnClickListener {
                cameraController.evBias = 0f
                evLabel.text = "EV 0.0"
                cameraController.updatePreviewRequest()
            }
        }
        val evSeek = SeekBar(this).apply {
            max = 60 // -3.0 .. +3.0 a passi di 0.1
            progress = 30
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                    val ev = (p - 30) / 10f
                    cameraController.evBias = ev
                    evLabel.text = String.format(Locale.US, "EV %+.1f", ev)
                    cameraController.updatePreviewRequest()
                }
                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {}
            })
        }
        evRow.addView(evLabel)
        evRow.addView(evSeek)
        bottomPanel.addView(evRow)

        // Riga Modalità (HDR 3 | HDR 5 | NOTTE | PRO)
        modeRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(10)
            }
        }
        bottomPanel.addView(modeRow)

        // Riga Scatto (Miniatura | Scatto Pro | Blocco AE/AF)
        val shutterRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }

        thumbView = ImageView(this).apply {
            scaleType = ImageView.ScaleType.CENTER_CROP
            background = pillBg("#1E293B", "#475569", 10)
            layoutParams = LinearLayout.LayoutParams(dp(54), dp(54))
            setOnClickListener {
                val u = lastSavedUri ?: return@setOnClickListener
                try {
                    val i = Intent(Intent.ACTION_VIEW).apply {
                        setDataAndType(u, "image/jpeg")
                        addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                    startActivity(i)
                } catch (_: Exception) {}
            }
        }

        val spacerL = View(this).apply { layoutParams = LinearLayout.LayoutParams(0, 1, 1f) }

        shutterBtn = TextView(this).apply {
            text = "HDR 3"
            gravity = Gravity.CENTER
            textSize = 13f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#0A101D"))
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.parseColor("#F8FAFC"))
                setStroke(dp(4), Color.parseColor("#FBBF24"))
            }
            layoutParams = LinearLayout.LayoutParams(dp(72), dp(72))
            setOnClickListener { triggerCapture() }
        }

        val spacerR = View(this).apply { layoutParams = LinearLayout.LayoutParams(0, 1, 1f) }

        lockBtn = TextView(this).apply {
            text = "🔓\nAE/WB"
            gravity = Gravity.CENTER
            textSize = 10.5f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#CBD5E1"))
            background = pillBg("#1E293B", "#334155", 12)
            layoutParams = LinearLayout.LayoutParams(dp(56), dp(54))
            setOnClickListener {
                cameraController.aeLocked = !cameraController.aeLocked
                cameraController.updatePreviewRequest()
                refreshLockBtn()
            }
        }

        shutterRow.addView(thumbView)
        shutterRow.addView(spacerL)
        shutterRow.addView(shutterBtn)
        shutterRow.addView(spacerR)
        shutterRow.addView(lockBtn)
        bottomPanel.addView(shutterRow)

        root.addView(bottomPanel)
        setContentView(root)

        // Gestione sicura WindowInsets (Android 15/16/17 One UI 9 edge-to-edge)
        ViewCompat.setOnApplyWindowInsetsListener(root) { _, insets ->
            val sys = insets.getInsets(WindowInsetsCompat.Type.systemBars())
            topBar.setPadding(dp(10), sys.top + dp(8), dp(10), dp(8))
            bottomPanel.setPadding(dp(12), dp(8), dp(12), sys.bottom + dp(12))
            insets
        }

        cameraController = CameraController(
            context = this,
            textureView = textureView,
            onTelemetry = { shutter, iso, res ->
                runOnUiThread {
                    telemetryText.text = "$shutter · ISO $iso · $res · ${selectedMode.desc}"
                }
            },
            onStatus = { msg ->
                runOnUiThread { showBanner(msg, autoHideMs = 3000L) }
            }
        )

        overlayView.setOnTouchListener { v, event ->
            if (event.action == MotionEvent.ACTION_DOWN) {
                val nx = (event.x / v.width).coerceIn(0.05f, 0.95f)
                val ny = (event.y / v.height).coerceIn(0.05f, 0.95f)
                overlayView.showFocusRing(event.x, event.y)
                cameraController.tapToFocus(nx, ny)
            }
            true
        }

        textureView.surfaceTextureListener = object : TextureView.SurfaceTextureListener {
            override fun onSurfaceTextureAvailable(surface: SurfaceTexture, width: Int, height: Int) {
                startCameraIfReady()
            }
            override fun onSurfaceTextureSizeChanged(surface: SurfaceTexture, width: Int, height: Int) {}
            override fun onSurfaceTextureDestroyed(surface: SurfaceTexture): Boolean = true
            override fun onSurfaceTextureUpdated(surface: SurfaceTexture) {}
        }

        refreshTopChips()
        refreshModeRow()
        refreshLockBtn()
    }

    private fun startCameraIfReady() {
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            camPermLauncher.launch(Manifest.permission.CAMERA)
            return
        }
        if (textureView.isAvailable) {
            cameraController.openCamera()
            refreshZoomRow()
            startHistogramLoop()
        }
    }

    private fun startHistogramLoop() {
        histJob?.cancel()
        histJob = scope.launch {
            while (isActive) {
                delay(280L)
                if (!isShooting && textureView.isAvailable) {
                    val bmp = try { textureView.getBitmap(96, 72) } catch (_: Exception) { null }
                    if (bmp != null) {
                        val (bins, clipPct) = withContext(Dispatchers.Default) {
                            computeHistogram(bmp)
                        }
                        bmp.recycle()
                        overlayView.updateHistogram(bins, clipPct)
                    }
                }
            }
        }
    }

    private fun computeHistogram(bmp: Bitmap): Pair<FloatArray, Float> {
        val w = bmp.width
        val h = bmp.height
        val px = IntArray(w * h)
        bmp.getPixels(px, 0, w, 0, 0, w, h)
        val raw = IntArray(64)
        var clipped = 0
        for (c in px) {
            val r = (c shr 16) and 0xFF
            val g = (c shr 8) and 0xFF
            val b = c and 0xFF
            val lum = (77 * r + 150 * g + 29 * b) shr 8
            raw[(lum shr 2).coerceIn(0, 63)]++
            if (r >= 250 && g >= 250 && b >= 250) clipped++
        }
        val maxBin = (raw.maxOrNull() ?: 1).coerceAtLeast(1)
        val norm = FloatArray(64) { raw[it].toFloat() / maxBin.toFloat() }
        val clipPct = (clipped * 100f) / px.size.coerceAtLeast(1)
        return norm to clipPct
    }

    private fun triggerCapture() {
        if (isShooting) return
        isShooting = true
        shutterBtn.isEnabled = false

        scope.launch {
            try {
                if (timerSeconds > 0) {
                    for (sec in timerSeconds downTo 1) {
                        showBanner("⏱ Scatto tra $sec… (tieni fermo)")
                        delay(1000L)
                    }
                }
                val detail = when (detailLevel) { 0 -> 0.15f; 2 -> 0.72f; else -> 0.42f }
                val warmth = when (warmthLevel) { 0 -> 0.0f; 2 -> 0.85f; else -> 0.40f }

                val res = cameraController.captureProPhoto(
                    mode = selectedMode,
                    detailStrength = detail,
                    warmth = warmth,
                    timerSeconds = timerSeconds,
                    deviceOrientationDeg = deviceOrientationDeg,
                    saveBrackets = saveBrackets
                ) { stepMsg ->
                    runOnUiThread { showBanner(stepMsg) }
                }

                if (res != null) {
                    lastSavedUri = res.uri
                    thumbView.setImageBitmap(res.thumbnail)
                    showBanner(res.summary, autoHideMs = 5000L)
                }
            } catch (e: Exception) {
                showBanner("Errore scatto: ${e.message}", autoHideMs = 3500L)
            } finally {
                isShooting = false
                shutterBtn.isEnabled = true
            }
        }
    }

    private fun showBanner(text: String, autoHideMs: Long = 0L) {
        statusBanner.text = text
        statusBanner.visibility = View.VISIBLE
        if (autoHideMs > 0L) {
            statusBanner.removeCallbacks(hideBannerRunnable)
            statusBanner.postDelayed(hideBannerRunnable, autoHideMs)
        }
    }

    private val hideBannerRunnable = Runnable { statusBanner.visibility = View.GONE }

    private fun refreshTopChips() {
        timerBtn.text = if (timerSeconds == 0) "⏱ 0s" else "⏱ ${timerSeconds}s"
        styleTopChip(timerBtn, timerSeconds > 0)

        gridBtn.text = if (overlayView.showGrid) "⊞ Grid" else "⊞ Off"
        styleTopChip(gridBtn, overlayView.showGrid)

        warmthBtn.text = when (warmthLevel) { 0 -> "☀ Neutro"; 2 -> "☀ Caldo+"; else -> "☀ Tram." }
        styleTopChip(warmthBtn, warmthLevel > 0)
        overlayView.warmthPreviewAlpha = when (warmthLevel) { 0 -> 0; 2 -> 28; else -> 14 }
        overlayView.invalidate()

        detailBtn.text = when (detailLevel) { 0 -> "✦ Morb."; 2 -> "✦ Ultra"; else -> "✦ Nitido" }
        styleTopChip(detailBtn, detailLevel >= 1)

        aebBtn.text = if (saveBrackets) "🎞 AEB+" else "🎞 AEB"
        styleTopChip(aebBtn, saveBrackets)
    }

    private fun styleTopChip(tv: TextView, active: Boolean) {
        tv.setTextColor(if (active) Color.parseColor("#FBBF24") else Color.parseColor("#94A3B8"))
        tv.background = if (active) pillBg("#261E0A", "#FBBF24", 16) else pillBg("#141C2E", "#26334D", 16)
    }

    private fun makeTopChip(label: String, onClick: () -> Unit): TextView = TextView(this).apply {
        text = label
        gravity = Gravity.CENTER
        textSize = 10.5f
        maxLines = 1
        typeface = Typeface.DEFAULT_BOLD
        setPadding(dp(4), dp(6), dp(4), dp(6))
        layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
            setMargins(dp(2), 0, dp(2), 0)
        }
        setOnClickListener { onClick() }
    }

    private fun refreshZoomRow() {
        zoomRow.removeAllViews()
        cameraController.getAvailableZoomStops().forEach { z ->
            val active = kotlin.math.abs(cameraController.currentZoom - z) < 0.15f
            val lbl = if (z < 1f) String.format(Locale.US, "%.1f×", z) else "${z.toInt()}×"
            zoomRow.addView(TextView(this).apply {
                text = lbl
                gravity = Gravity.CENTER
                textSize = 12f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(if (active) Color.parseColor("#0A101D") else Color.parseColor("#E2E8F0"))
                background = if (active) pillBg("#FBBF24", "#FBBF24", 18) else pillBg("#141C2E", "#334155", 18)
                setPadding(dp(12), dp(5), dp(12), dp(5))
                layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                    setMargins(dp(5), 0, dp(5), 0)
                }
                setOnClickListener {
                    cameraController.currentZoom = z
                    cameraController.updatePreviewRequest()
                    refreshZoomRow()
                }
            })
        }
    }

    private fun refreshModeRow() {
        modeRow.removeAllViews()
        CaptureMode.values().forEach { m ->
            val active = m == selectedMode
            modeRow.addView(TextView(this).apply {
                text = m.label
                gravity = Gravity.CENTER
                textSize = 12.5f
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(if (active) Color.parseColor("#052E16") else Color.parseColor("#CBD5E1"))
                background = if (active) pillBg("#34D399", "#34D399", 18) else pillBg("#141C2E", "#26334D", 18)
                setPadding(dp(6), dp(7), dp(6), dp(7))
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                    setMargins(dp(3), 0, dp(3), 0)
                }
                setOnClickListener {
                    selectedMode = m
                    shutterBtn.text = m.label
                    refreshModeRow()
                    showBanner("${m.label}: ${m.desc}", autoHideMs = 2200L)
                }
            })
        }
    }

    private fun refreshLockBtn() {
        val locked = cameraController.aeLocked
        lockBtn.text = if (locked) "🔒\nBLOCC." else "🔓\nAE/WB"
        lockBtn.setTextColor(if (locked) Color.parseColor("#FBBF24") else Color.parseColor("#CBD5E1"))
        lockBtn.background = if (locked) pillBg("#261E0A", "#FBBF24", 12) else pillBg("#1E293B", "#334155", 12)
    }

    override fun onSensorChanged(event: SensorEvent) {
        val ax = event.values[0]
        val ay = event.values[1]
        // Angolo di roll rispetto all'orizzonte (in gradi)
        val angleRad = atan2(ax.toDouble(), ay.toDouble())
        val deg = Math.toDegrees(angleRad).toFloat()
        // Determina orientamento scatto (0, 90, 180, 270) e roll locale rispetto all'orizzonte più vicino
        val nearest = (((deg + 45f) / 90f).toInt() * 90)
        val localRoll = deg - nearest
        overlayView.updateLevel(localRoll)

        deviceOrientationDeg = when {
            deg in -45f..45f -> 0
            deg > 45f && deg <= 135f -> 270
            deg < -45f && deg >= -135f -> 90
            else -> 180
        }
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}

    override fun onResume() {
        super.onResume()
        accelSensor?.let { sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_UI) }
        startCameraIfReady()
    }

    override fun onPause() {
        super.onPause()
        sensorManager.unregisterListener(this)
        histJob?.cancel()
        cameraController.stopBackground()
    }

    private fun pillBg(bgHex: String, strokeHex: String, radiusDp: Int): GradientDrawable =
        GradientDrawable().apply {
            setColor(Color.parseColor(bgHex))
            setStroke(dp(1), Color.parseColor(strokeHex))
            cornerRadius = dp(radiusDp).toFloat()
        }

    private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

    override fun onDestroy() {
        super.onDestroy()
        scope.cancel()
    }
}

package it.disint.camera

import android.Manifest
import android.content.ClipData
import android.content.ClipboardManager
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
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.TextureView
import android.view.View
import android.view.ViewGroup
import android.widget.*
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.app.AppCompatActivity
import androidx.core.content.ContextCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowInsetsCompat
import kotlinx.coroutines.*
import java.util.Locale
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.roundToInt
import kotlin.math.sqrt

class MainActivity : AppCompatActivity(), SensorEventListener {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)

    private lateinit var textureView: TextureView
    private lateinit var overlayView: ProOverlayView
    private lateinit var telemetryText: TextView
    private lateinit var statusBanner: TextView
    private lateinit var shutterBtn: TextView
    private lateinit var thumbView: ImageView
    private lateinit var lockBtn: TextView
    private lateinit var evAutoBtn: TextView
    private lateinit var evLabel: TextView
    private lateinit var evSeek: SeekBar
    private lateinit var zoomRow: LinearLayout
    private lateinit var subModeTray: LinearLayout
    private lateinit var modeRow: LinearLayout
    private lateinit var timerBtn: TextView
    private lateinit var gridBtn: TextView
    private lateinit var warmthBtn: TextView
    private lateinit var detailBtn: TextView
    private lateinit var aebBtn: TextView
    private lateinit var guide916Btn: TextView
    private lateinit var gpsBtn: TextView

    private lateinit var cameraController: CameraController
    private lateinit var sensorManager: SensorManager
    private var accelSensor: Sensor? = null
    private var gyroSensor: Sensor? = null
    private val sceneAnalyzer = SceneAnalyzer()

    private var isAutoBestMode: Boolean = true
    private var manualStyleOverride: Boolean = false
    private var manualEvOverride: Boolean = false
    private var autoEvEnabled: Boolean = true
    private var autoEvDirStreak: Int = 0
    private var autoEvLastDir: Int = 0
    private var selectedMode: CaptureMode = CaptureMode.HDR3
    private var lastHdrMode: CaptureMode = CaptureMode.HDR3
    private var openTray: Int = 0 // 0=chiuso, 1=HDR(3/5), 2=ALTRO(Notte/Luna/ND/Stelle/Focus)
    private var timerSeconds: Int = 0 // 0, 2, 5
    private var warmthLevel: Int = 1 // 0=Neutro, 1=Tramonto, 2=Alba, 3=Mare, 4=Montagna
    private var detailLevel: Int = 2 // DEFAULT: 2=Ultra! (0=Morbido, 1=Nitido, 2=Ultra)
    private var saveBrackets: Boolean = false
    private var calibrationMode: Boolean = false // 🎯 JPG+DNG con lo stesso nome in DCIM/DisintCamera/Calibrazione
    private var geotagEnabled: Boolean = true // DEFAULT: GPS sempre attivo all'avvio!
    private var gridModePref: Int = 1 // 0=Off, 1=Grid 3x3, 2..5=Spirale Aurea (4 rotazioni)
    private var showZebrasPref: Boolean = false
    private var show916Pref: Boolean = false
    private var gpsPromptedThisLaunch: Boolean = false
    private var lastSavedUri: Uri? = null
    private var isShooting: Boolean = false
    private var deviceOrientationDeg: Int = 0
    private var currentRollDeg: Float = 0f
    private var wasPerfectFrame: Boolean = false
    private var histJob: Job? = null

    private val camPermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestPermission()
    ) { granted ->
        if (granted) startCameraIfReady()
        else Toast.makeText(this, "Serve il permesso Fotocamera per scattare", Toast.LENGTH_LONG).show()
    }

    private val locPermLauncher = registerForActivityResult(
        ActivityResultContracts.RequestMultiplePermissions()
    ) { res ->
        val ok = res[Manifest.permission.ACCESS_FINE_LOCATION] == true ||
                 res[Manifest.permission.ACCESS_COARSE_LOCATION] == true
        geotagEnabled = ok
        cameraController.geotagEnabled = ok
        savePrefs()
        refreshTopChips()
        showBanner(
            if (ok) "📍 Geotag GPS attivo: le coordinate verranno salvate negli EXIF"
            else "📍 Permesso posizione non concesso: Geotag GPS disattivato",
            autoHideMs = 2600L
        )
    }

    private fun loadPrefs() {
        val p = getSharedPreferences("disint_camera_prefs", Context.MODE_PRIVATE)
        val schema = p.getInt("prefsSchema", 1)
        isAutoBestMode = p.getBoolean("isAutoBestMode", true)
        val modeName = p.getString("selectedMode", CaptureMode.HDR3.name) ?: CaptureMode.HDR3.name
        selectedMode = CaptureMode.values().firstOrNull { it.name == modeName } ?: CaptureMode.HDR3
        lastHdrMode = if (selectedMode == CaptureMode.HDR5) CaptureMode.HDR5 else CaptureMode.HDR3
        timerSeconds = p.getInt("timerSeconds", 0).let { if (it in listOf(0, 2, 5)) it else 0 }
        warmthLevel = p.getInt("warmthLevel", 1).coerceIn(0, 4)
        // Migrazione pulita v3.4: imposta default Ultra (2) e GPS attivo (true)!
        detailLevel = if (schema < 2) 2 else p.getInt("detailLevel", 2).coerceIn(0, 2)
        saveBrackets = p.getBoolean("saveBrackets", false)
        calibrationMode = p.getBoolean("calibrationMode", false)
        gridModePref = if (p.contains("gridMode")) p.getInt("gridMode", 1).coerceIn(0, 5)
                       else if (p.getBoolean("showGrid", true)) 1 else 0
        showZebrasPref = p.getBoolean("showZebras", false)
        show916Pref = p.getBoolean("show916Guide", false)
        autoEvEnabled = p.getBoolean("autoEvEnabled", true)
        // GPS sempre attivo di default all'avvio dell'app!
        geotagEnabled = true
        if (schema < 2) {
            p.edit().putInt("prefsSchema", 2).putInt("detailLevel", 2).putBoolean("geotagEnabled", true).apply()
        }
    }

    private fun savePrefs() {
        getSharedPreferences("disint_camera_prefs", Context.MODE_PRIVATE).edit()
            .putInt("prefsSchema", 2)
            .putBoolean("isAutoBestMode", isAutoBestMode)
            .putString("selectedMode", selectedMode.name)
            .putInt("timerSeconds", timerSeconds)
            .putInt("warmthLevel", warmthLevel)
            .putInt("detailLevel", detailLevel)
            .putBoolean("saveBrackets", saveBrackets)
            .putBoolean("calibrationMode", calibrationMode)
            .putInt("gridMode", gridModePref)
            .putBoolean("showZebras", showZebrasPref)
            .putBoolean("show916Guide", show916Pref)
            .putBoolean("autoEvEnabled", autoEvEnabled)
            .putBoolean("geotagEnabled", geotagEnabled)
            .apply()
    }

    private fun hasLocationPermission(): Boolean {
        val fine = ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        val coarse = ContextCompat.checkSelfPermission(this, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
        return fine || coarse
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        loadPrefs()

        sensorManager = getSystemService(Context.SENSOR_SERVICE) as SensorManager
        accelSensor = sensorManager.getDefaultSensor(Sensor.TYPE_GRAVITY)
            ?: sensorManager.getDefaultSensor(Sensor.TYPE_ACCELEROMETER)
        gyroSensor = sensorManager.getDefaultSensor(Sensor.TYPE_GYROSCOPE)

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
            savePrefs()
            refreshTopChips()
        }
        gridBtn = makeTopChip("⊞ Grid") {
            gridModePref = (gridModePref + 1) % 6
            overlayView.gridMode = gridModePref
            overlayView.invalidate()
            savePrefs()
            refreshTopChips()
            val msg = when (gridModePref) {
                0 -> "Guide composizione disattivate"
                1 -> "⊞ Griglia dei terzi attiva"
                2 -> "🌀 Spirale Aurea (↘) — tocca '↻ Gira' sul mirino per ruotarla"
                3 -> "🌀 Spirale Aurea ruotata (↙)"
                4 -> "🌀 Spirale Aurea ruotata (↖)"
                else -> "🌀 Spirale Aurea ruotata (↗)"
            }
            showBanner(msg, autoHideMs = 2400L)
        }
        warmthBtn = makeTopChip("🌇 Tram.") {
            manualStyleOverride = true
            warmthLevel = (warmthLevel + 1) % 5
            savePrefs()
            refreshTopChips()
            val msg = when (warmthLevel) {
                0 -> "☀ Neutro: toni fedeli naturali"
                1 -> "🌇 Tramonto: oro/ambra caldi sulle luci e ombre pulite"
                2 -> "🌅 Alba: rosa-pesca dorato delicato sulle luci e ombre azzurro mattino"
                3 -> "🌊 Mare (CPL): abbatte riflessi sull'acqua, azzurri e turchesi limpidi"
                else -> "⛰ Montagna (Dehaze): taglia foschia lontana, verdi alpini e rocce nitide"
            }
            showBanner(msg, autoHideMs = 2600L)
        }
        detailBtn = makeTopChip("✦ Nitido") {
            manualStyleOverride = true
            detailLevel = (detailLevel + 1) % 3
            savePrefs()
            refreshTopChips()
            val msg = when (detailLevel) {
                0 -> "Dettaglio Morbido: naturale, ideale di notte ad alti ISO"
                1 -> "Dettaglio Nitido: equilibrio ideale per tramonti e città"
                else -> "Dettaglio Ultra: massima incisione micro-dettagli"
            }
            showBanner(msg, autoHideMs = 2200L)
        }
        aebBtn = makeTopChip("DNG") {
            // Ciclo a 3 stati: DNG spento -> DNG+ -> 🎯 Calibrazione -> DNG spento
            when {
                calibrationMode -> { calibrationMode = false; saveBrackets = false }
                saveBrackets -> { calibrationMode = true }
                else -> { saveBrackets = true }
            }
            savePrefs()
            refreshTopChips()
            val msg = when {
                calibrationMode ->
                    "🎯 CALIBRAZIONE: ogni scatto salva JPG + DNG con lo stesso nome in DCIM/DisintCamera/Calibrazione, " +
                    "profilo Neutro e dati colore nell'EXIF. Usa 1× o 0.6× in HDR 3, HDR 5, Notte o PRO"
                saveBrackets ->
                    "DNG+ ATTIVO: JPG 100% in DCIM/DisintCamera e RAW .DNG 12-bit in DCIM/DisintCamera/DNG"
                else ->
                    "DNG+ disattivo: salva solo il JPG 100% sviluppato dal RAW 12-bit"
            }
            showBanner(msg, autoHideMs = if (calibrationMode) 5000L else 2800L)
        }
        listOf(timerBtn, gridBtn, warmthBtn, detailBtn, aebBtn).forEach { topBar.addView(it) }
        root.addView(topBar)

        // Barra telemetria sensore live + pulsanti rapidi ▯ 9:16, 📍 GPS e ℹ HW
        val telemetryRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setBackgroundColor(Color.parseColor("#090E18"))
            setPadding(dp(8), dp(3), dp(8), dp(3))
        }
        telemetryText = TextView(this).apply {
            text = "Disint Camera Pro · Inizializzazione sensore…"
            gravity = Gravity.CENTER_VERTICAL
            textSize = 10.5f
            maxLines = 1
            typeface = Typeface.MONOSPACE
            setTextColor(Color.parseColor("#94A3B8"))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
        }
        guide916Btn = TextView(this).apply {
            text = "▯ 9:16"
            textSize = 10f
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(6), dp(3), dp(6), dp(3))
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                marginEnd = dp(4)
            }
            setOnClickListener {
                show916Pref = !show916Pref
                cameraController.crop916 = show916Pref
                overlayView.show916Guide = show916Pref
                overlayView.invalidate()
                savePrefs()
                refreshTopChips()
                showBanner(
                    if (show916Pref) "▯ 9:16 ATTIVO: scatta e salva già ritagliato 9:16 (Stories WhatsApp / Instagram)"
                    else "▯ 9:16 spento: scatta a sensore pieno 4:3",
                    autoHideMs = 2400L
                )
            }
        }
        gpsBtn = TextView(this).apply {
            text = "📍GPS"
            textSize = 10f
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(6), dp(3), dp(6), dp(3))
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                marginEnd = dp(4)
            }
            setOnClickListener {
                if (!geotagEnabled || !hasLocationPermission()) {
                    if (hasLocationPermission()) {
                        geotagEnabled = true
                        cameraController.geotagEnabled = true
                        savePrefs()
                        refreshTopChips()
                        showBanner("📍 Geotag GPS EXIF attivato", autoHideMs = 2000L)
                    } else {
                        locPermLauncher.launch(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION))
                    }
                } else {
                    geotagEnabled = false
                    cameraController.geotagEnabled = false
                    savePrefs()
                    refreshTopChips()
                    showBanner("📍 Geotag GPS EXIF disattivato", autoHideMs = 2000L)
                }
            }
        }
        val hwBtn = TextView(this).apply {
            text = "ℹ HW"
            textSize = 10f
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor("#38BDF8"))
            background = pillBg("#0F2138", "#38BDF8", 12)
            setPadding(dp(7), dp(3), dp(7), dp(3))
            setOnClickListener { showHardwareDiagnostics() }
        }
        telemetryRow.addView(telemetryText)
        telemetryRow.addView(guide916Btn)
        telemetryRow.addView(gpsBtn)
        telemetryRow.addView(hwBtn)
        root.addView(telemetryRow)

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

        // Riga Slider Esposizione EV (-3.0 .. +3.0) con pulsante AUTO luci/ombre
        val evRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(8)
            }
        }
        evAutoBtn = TextView(this).apply {
            text = "AUTO"
            gravity = Gravity.CENTER
            textSize = 10.5f
            typeface = Typeface.DEFAULT_BOLD
            setPadding(dp(8), dp(4), dp(8), dp(4))
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                marginEnd = dp(6)
            }
            setOnClickListener {
                autoEvEnabled = !autoEvEnabled
                autoEvDirStreak = 0
                autoEvLastDir = 0
                if (autoEvEnabled) {
                    manualEvOverride = false
                }
                savePrefs()
                refreshEvAutoBtn()
                showBanner(
                    if (autoEvEnabled) "☀ EV AUTO attivo: bilancia automaticamente luci e ombre"
                    else "EV manuale: regola la barra come preferisci",
                    autoHideMs = 2200L
                )
            }
        }
        evLabel = TextView(this).apply {
            text = "EV 0.0"
            textSize = 12f
            typeface = Typeface.MONOSPACE
            setTextColor(Color.parseColor("#FBBF24"))
            width = dp(62)
            setOnClickListener {
                autoEvEnabled = false
                manualEvOverride = false
                autoEvDirStreak = 0
                cameraController.evBias = 0f
                evLabel.text = "EV 0.0"
                evSeek.progress = 30
                savePrefs()
                refreshEvAutoBtn()
                cameraController.updatePreviewRequest()
            }
        }
        evSeek = SeekBar(this).apply {
            max = 60 // -3.0 .. +3.0 a passi di 0.1
            progress = 30
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
            setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
                override fun onProgressChanged(sb: SeekBar?, p: Int, fromUser: Boolean) {
                    if (!fromUser) return
                    if (autoEvEnabled) {
                        autoEvEnabled = false
                        savePrefs()
                        refreshEvAutoBtn()
                    }
                    manualEvOverride = true
                    val ev = (p - 30) / 10f
                    cameraController.evBias = ev
                    evLabel.text = String.format(Locale.US, "EV %+.1f", ev)
                    cameraController.updatePreviewRequest()
                }
                override fun onStartTrackingTouch(sb: SeekBar?) {}
                override fun onStopTrackingTouch(sb: SeekBar?) {}
            })
        }
        evRow.addView(evAutoBtn)
        evRow.addView(evLabel)
        evRow.addView(evSeek)
        bottomPanel.addView(evRow)

        // Pannello a comparsa sopra la barra modalità (scelta HDR 3 / HDR 5 oppure menu ✨ ALTRO)
        subModeTray = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER
            visibility = View.GONE
            background = pillBg("#0F172A", "#334155", 16)
            setPadding(dp(6), dp(6), dp(6), dp(6))
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(8)
            }
        }
        bottomPanel.addView(subModeTray)

        // Riga Modalità fissa a 4 pulsanti in ordine esatto: ★ AUTO | PRO | HDR ▾ | ✨ ALTRO ▾
        modeRow = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            layoutParams = LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply {
                bottomMargin = dp(10)
            }
        }
        bottomPanel.addView(modeRow)

        // Riga Scatto (Miniatura Revisione 1:1 | Scatto Pro | Blocco AE/AF)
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
                PhotoReviewDialog(this@MainActivity, u, scope) { newLatest ->
                    lastSavedUri = newLatest
                    refreshLatestThumbnail()
                }.show()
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

        cameraController.geotagEnabled = geotagEnabled
        cameraController.crop916 = show916Pref
        overlayView.gridMode = gridModePref
        overlayView.showZebras = showZebrasPref
        overlayView.show916Guide = show916Pref
        overlayView.showBestShotCoach = isAutoBestMode

        overlayView.setOnTouchListener { v, event ->
            if (event.action == MotionEvent.ACTION_DOWN) {
                // Chiude eventuale sottomenu HDR/ALTRO aperto toccando il mirino
                if (openTray != 0) {
                    openTray = 0
                    refreshSubModeTray()
                }
                // Toccando "↻ Gira" sulla Spirale Aurea la ruota subito nei 4 quadranti!
                if (overlayView.isInsideRotateSpiralBtn(event.x, event.y)) {
                    gridModePref = 2 + ((gridModePref - 2 + 1) % 4)
                    overlayView.gridMode = gridModePref
                    overlayView.invalidate()
                    savePrefs()
                    refreshTopChips()
                    overlayView.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                    return@setOnTouchListener true
                }
                // Toccando l'istogramma in alto a destra si attiva/disattiva la Zebra alte luci!
                if (overlayView.isInsideHistogram(event.x, event.y)) {
                    showZebrasPref = !showZebrasPref
                    overlayView.showZebras = showZebrasPref
                    overlayView.invalidate()
                    savePrefs()
                    overlayView.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
                    showBanner(
                        if (showZebrasPref) "🦓 Zebra alte luci ATTIVO (tratteggio rosso sulle zone bruciate)"
                        else "🦓 Zebra alte luci disattivato",
                        autoHideMs = 2400L
                    )
                    return@setOnTouchListener true
                }
                val nx = (event.x / v.width).coerceIn(0.05f, 0.95f)
                val ny = (event.y / v.height).coerceIn(0.05f, 0.95f)
                overlayView.showFocusRing(event.x, event.y, CameraController.TAP_FOCUS_HOLD_MS)
                cameraController.tapToFocus(nx, ny, CameraController.TAP_FOCUS_HOLD_MS)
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
        // GPS attivo di default all'avvio: chiede il permesso posizione una volta sola se manca!
        if (geotagEnabled && !hasLocationPermission() && !gpsPromptedThisLaunch) {
            gpsPromptedThisLaunch = true
            locPermLauncher.launch(arrayOf(Manifest.permission.ACCESS_FINE_LOCATION, Manifest.permission.ACCESS_COARSE_LOCATION))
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
                delay(260L)
                if (!isShooting && textureView.isAvailable) {
                    val bmp = try { textureView.getBitmap(120, 90) } catch (_: Exception) { null }
                    if (bmp != null) {
                        val analysis = withContext(Dispatchers.Default) {
                            sceneAnalyzer.analyze(
                                bmp = bmp,
                                rollDeg = currentRollDeg,
                                deviceOrientationDeg = deviceOrientationDeg,
                                lastIso = cameraController.lastIso,
                                lastExpNs = cameraController.lastExposureNs
                            )
                        }
                        bmp.recycle()

                        overlayView.showBestShotCoach = isAutoBestMode
                        overlayView.updateBestShot(analysis)

                        if (autoEvEnabled && !cameraController.aeLocked) {
                            updateAutoEv(analysis)
                        }

                        if (isAutoBestMode) {
                            applyBestShotRecommendation(analysis)
                        } else {
                            wasPerfectFrame = false
                        }
                    }
                }
            }
        }
    }

    private fun refreshEvAutoBtn() {
        evAutoBtn.setTextColor(if (autoEvEnabled) Color.parseColor("#0A101D") else Color.parseColor("#94A3B8"))
        evAutoBtn.background = if (autoEvEnabled) pillBg("#FBBF24", "#FBBF24", 12) else pillBg("#141C2E", "#26334D", 12)
    }

    /**
     * Regolazione automatica EV a ciclo chiuso:
     * - Protegge le alte luci evitando bruciature (clippedHighlightPct > 1.8% o p95 >= 246 con scena chiara)
     * - Alza dolcemente le scene troppo scure solo se c'è margine sulle alte luci
     * - Usa isteresi e passi da 0.1 EV per evitare oscillazioni dello slider
     */
    private fun updateAutoEv(a: BestShotAnalysis) {
        val clip = a.clippedHighlightPct
        val med = a.medianLum
        val p95 = a.p95Lum
        val dark = a.darkPct

        val dir: Int
        val step: Float
        when {
            clip > 5.0f -> { dir = -1; step = 0.2f }
            clip > 1.8f || (p95 >= 246 && med > 138) -> { dir = -1; step = 0.1f }
            clip < 0.6f && med < 52 -> { dir = 1; step = 0.2f }
            clip < 0.6f && (med < 84 || (dark > 42f && p95 < 220)) -> { dir = 1; step = 0.1f }
            else -> { dir = 0; step = 0f }
        }

        if (dir == 0) {
            autoEvDirStreak = 0
            autoEvLastDir = 0
            return
        }

        if (dir == autoEvLastDir) {
            autoEvDirStreak++
        } else {
            autoEvLastDir = dir
            autoEvDirStreak = 1
        }

        val urgent = (dir < 0 && clip > 4.5f) || (dir > 0 && med < 50)
        if (!urgent && autoEvDirStreak < 2) return

        val curEv = cameraController.evBias
        val nextEv = ((curEv + dir * step) * 10f).roundToInt() / 10f
        val clamped = nextEv.coerceIn(-1.5f, 1.2f)
        if (abs(clamped - curEv) >= 0.05f) {
            cameraController.evBias = clamped
            evLabel.text = String.format(Locale.US, "EV %+.1f", clamped)
            evSeek.progress = (30 + (clamped * 10f).roundToInt()).coerceIn(0, 60)
            cameraController.updatePreviewRequest()
        }
    }

    private fun applyBestShotRecommendation(a: BestShotAnalysis) {
        selectedMode = a.recommendedMode

        var chipsChanged = false
        if (!manualStyleOverride) {
            if (warmthLevel != a.recommendedWarmth) {
                warmthLevel = a.recommendedWarmth
                chipsChanged = true
            }
            // Mantiene il dettaglio preferito dall'utente (Ultra di default) senza abbassarlo automaticamente!
        }
        if (chipsChanged) refreshTopChips()

        if (!manualEvOverride && !autoEvEnabled && abs(cameraController.evBias - a.recommendedEv) > 0.05f) {
            cameraController.evBias = a.recommendedEv
            evLabel.text = String.format(Locale.US, "EV %+.1f", a.recommendedEv)
            evSeek.progress = (30 + (a.recommendedEv * 10f).roundToInt()).coerceIn(0, 60)
            cameraController.updatePreviewRequest()
        }

        // Aggiorna pulsante scatto con bordo verde smeraldo + micro-vibrazione al raggiungimento dello Scatto Perfetto!
        shutterBtn.text = "★\n${selectedMode.label}"
        updateShutterRing(isPerfect = a.isPerfect)
        if (a.isPerfect && !wasPerfectFrame) {
            overlayView.performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
        }
        wasPerfectFrame = a.isPerfect
    }

    private fun updateShutterRing(isPerfect: Boolean) {
        val strokeHex = if (isAutoBestMode && isPerfect) "#34D399" else "#FBBF24"
        shutterBtn.background = GradientDrawable().apply {
            shape = GradientDrawable.OVAL
            setColor(Color.parseColor("#F8FAFC"))
            setStroke(dp(4), Color.parseColor(strokeHex))
        }
    }

    private fun triggerCapture() {
        if (isShooting) return
        if (openTray != 0) {
            openTray = 0
            refreshSubModeTray()
        }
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

                val res = cameraController.captureProPhoto(
                    mode = selectedMode,
                    detailStrength = detail,
                    colorProfile = if (calibrationMode) 0 else warmthLevel,
                    timerSeconds = timerSeconds,
                    deviceOrientationDeg = deviceOrientationDeg,
                    saveDng = saveBrackets || calibrationMode,
                    useHardwareAi = isAutoBestMode,
                    calibration = calibrationMode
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

        gridBtn.text = when (gridModePref) {
            0 -> "⊞ Off"
            1 -> "⊞ Grid"
            2 -> "🌀 Aurea↘"
            3 -> "🌀 Aurea↙"
            4 -> "🌀 Aurea↖"
            else -> "🌀 Aurea↗"
        }
        styleTopChip(gridBtn, gridModePref > 0)

        warmthBtn.text = when (warmthLevel) {
            0 -> "☀ Neutro"
            1 -> "🌇 Tram."
            2 -> "🌅 Alba"
            3 -> "🌊 Mare"
            else -> "⛰ Mont."
        }
        styleTopChip(warmthBtn, warmthLevel > 0)
        overlayView.colorProfilePreview = warmthLevel
        overlayView.invalidate()

        detailBtn.text = when (detailLevel) { 0 -> "✦ Morb."; 2 -> "✦ Ultra"; else -> "✦ Nitido" }
        styleTopChip(detailBtn, detailLevel >= 1)

        aebBtn.text = when {
            calibrationMode -> "🎯 CAL"
            saveBrackets -> "🎞 DNG+"
            else -> "🎞 DNG"
        }
        styleTopChip(aebBtn, saveBrackets || calibrationMode)

        guide916Btn.setTextColor(if (show916Pref) Color.parseColor("#0A101D") else Color.parseColor("#94A3B8"))
        guide916Btn.background = if (show916Pref) pillBg("#FBBF24", "#FBBF24", 12) else pillBg("#141C2E", "#26334D", 12)

        val gpsOn = geotagEnabled && hasLocationPermission()
        gpsBtn.text = if (gpsOn) "📍GPS" else "📍Off"
        gpsBtn.setTextColor(if (gpsOn) Color.parseColor("#34D399") else Color.parseColor("#64748B"))
        gpsBtn.background = if (gpsOn) pillBg("#07261C", "#34D399", 12) else pillBg("#141C2E", "#26334D", 12)
        refreshEvAutoBtn()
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
                    overlayView.clearFocusRing()
                    cameraController.selectZoom(z)
                    refreshZoomRow()
                }
            })
        }
    }

    private fun isOtherMode(m: CaptureMode): Boolean =
        m == CaptureMode.NIGHT || m == CaptureMode.MOON || m == CaptureMode.ND_FILTER ||
        m == CaptureMode.ASTRO || m == CaptureMode.FOCUS_STACK

    private fun refreshSubModeTray() {
        subModeTray.removeAllViews()
        if (openTray == 0) {
            subModeTray.visibility = View.GONE
            return
        }
        subModeTray.visibility = View.VISIBLE

        if (openTray == 1) {
            // Sottomenu HDR: scelta immediata tra HDR 3 (6x) e HDR 5 (8x)
            val hdrItems = listOf(
                Triple(CaptureMode.HDR3, "HDR 3 · 6×", "Bilanciato e veloce (ISO max 320)"),
                Triple(CaptureMode.HDR5, "HDR 5 · 8×", "Controluce estremo (ISO max 400)")
            )
            for ((m, title, desc) in hdrItems) {
                val active = !isAutoBestMode && selectedMode == m
                subModeTray.addView(TextView(this).apply {
                    text = title
                    gravity = Gravity.CENTER
                    textSize = 12f
                    typeface = Typeface.DEFAULT_BOLD
                    setTextColor(if (active) Color.parseColor("#052E16") else Color.parseColor("#E2E8F0"))
                    background = if (active) pillBg("#34D399", "#34D399", 14) else pillBg("#1E293B", "#475569", 14)
                    setPadding(dp(12), dp(9), dp(12), dp(9))
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                        setMargins(dp(4), 0, dp(4), 0)
                    }
                    setOnClickListener {
                        isAutoBestMode = false
                        selectedMode = m
                        lastHdrMode = m
                        openTray = 0
                        overlayView.showBestShotCoach = false
                        overlayView.invalidate()
                        updateShutterRing(isPerfect = false)
                        savePrefs()
                        refreshSubModeTray()
                        refreshModeRow()
                        showBanner("$title: $desc", autoHideMs = 2600L)
                    }
                })
            }
        } else if (openTray == 2) {
            // Sottomenu ✨ ALTRO: tutti gli effetti speciali (NOTTE, LUNA, ND, STELLE, FOCUS)
            val otherItems = listOf(
                Triple(CaptureMode.NIGHT, "🌙 NOTTE", "RAW12 8× Notte (ISO max 500)"),
                Triple(CaptureMode.MOON, "🌕 LUNA", "Luna nitida + Città illuminata"),
                Triple(CaptureMode.ND_FILTER, "🌊 ND", "Acqua Seta / Scie luminose"),
                Triple(CaptureMode.ASTRO, "🌌 STELLE", "Via Lattea 6× RAW 4s"),
                Triple(CaptureMode.FOCUS_STACK, "🔍 FOCUS", "Focus Stacking 7 piani")
            )
            for ((m, title, desc) in otherItems) {
                val active = !isAutoBestMode && selectedMode == m
                subModeTray.addView(TextView(this).apply {
                    text = title
                    gravity = Gravity.CENTER
                    textSize = 10.5f
                    maxLines = 1
                    typeface = Typeface.DEFAULT_BOLD
                    setTextColor(if (active) Color.parseColor("#0A101D") else Color.parseColor("#BFDBFE"))
                    background = if (active) pillBg("#60A5FA", "#60A5FA", 14) else pillBg("#0F1D33", "#2563EB", 14)
                    setPadding(dp(4), dp(8), dp(4), dp(8))
                    layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                        setMargins(dp(2), 0, dp(2), 0)
                    }
                    setOnClickListener {
                        isAutoBestMode = false
                        selectedMode = m
                        openTray = 0
                        overlayView.showBestShotCoach = false
                        overlayView.invalidate()
                        updateShutterRing(isPerfect = false)
                        savePrefs()
                        refreshSubModeTray()
                        refreshModeRow()
                        showBanner("$title: $desc", autoHideMs = 2800L)
                    }
                })
            }
        }
    }

    private fun refreshModeRow() {
        modeRow.removeAllViews()

        fun makeModePill(
            label: String,
            active: Boolean,
            activeBg: String,
            activeTxt: String,
            idleBg: String,
            idleStroke: String,
            idleTxt: String,
            onClick: () -> Unit
        ): TextView = TextView(this).apply {
            text = label
            gravity = Gravity.CENTER
            textSize = 11.5f
            maxLines = 1
            typeface = Typeface.DEFAULT_BOLD
            setTextColor(Color.parseColor(if (active) activeTxt else idleTxt))
            background = if (active) pillBg(activeBg, activeBg, 16) else pillBg(idleBg, idleStroke, 16)
            setPadding(dp(4), dp(8), dp(4), dp(8))
            layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f).apply {
                setMargins(dp(3), 0, dp(3), 0)
            }
            setOnClickListener { onClick() }
        }

        // 1. ★ AUTO
        modeRow.addView(makeModePill(
            label = "★ AUTO",
            active = isAutoBestMode,
            activeBg = "#FBBF24", activeTxt = "#0A101D",
            idleBg = "#1C1A10", idleStroke = "#6B5314", idleTxt = "#FBBF24"
        ) {
            isAutoBestMode = true
            openTray = 0
            manualStyleOverride = false
            manualEvOverride = false
            overlayView.showBestShotCoach = true
            overlayView.invalidate()
            updateShutterRing(isPerfect = false)
            savePrefs()
            refreshSubModeTray()
            refreshModeRow()
            showBanner("★ AUTO attivo: guida l'inquadratura e imposta automaticamente la qualità ottimale", autoHideMs = 2800L)
        })

        // 2. PRO
        val proActive = !isAutoBestMode && selectedMode == CaptureMode.PRO
        modeRow.addView(makeModePill(
            label = "PRO",
            active = proActive,
            activeBg = "#34D399", activeTxt = "#052E16",
            idleBg = "#141C2E", idleStroke = "#26334D", idleTxt = "#CBD5E1"
        ) {
            isAutoBestMode = false
            selectedMode = CaptureMode.PRO
            openTray = 0
            overlayView.showBestShotCoach = false
            overlayView.invalidate()
            updateShutterRing(isPerfect = false)
            savePrefs()
            refreshSubModeTray()
            refreshModeRow()
            showBanner("PRO: AI di giorno / RAW12 ISO max 320 in luce bassa", autoHideMs = 2600L)
        })

        // 3. HDR (andandoci/toccandolo compare la scelta tra HDR 3 e HDR 5!)
        val hdrActive = !isAutoBestMode && (selectedMode == CaptureMode.HDR3 || selectedMode == CaptureMode.HDR5)
        val hdrBtnLabel = if (hdrActive) "${selectedMode.label} ▾" else "HDR ▾"
        modeRow.addView(makeModePill(
            label = hdrBtnLabel,
            active = hdrActive || openTray == 1,
            activeBg = "#34D399", activeTxt = "#052E16",
            idleBg = "#141C2E", idleStroke = "#26334D", idleTxt = "#CBD5E1"
        ) {
            isAutoBestMode = false
            if (selectedMode != CaptureMode.HDR3 && selectedMode != CaptureMode.HDR5) {
                selectedMode = lastHdrMode
            }
            openTray = if (openTray == 1) 0 else 1
            overlayView.showBestShotCoach = false
            overlayView.invalidate()
            updateShutterRing(isPerfect = false)
            savePrefs()
            refreshSubModeTray()
            refreshModeRow()
        })

        // 4. ✨ ALTRO (tutti gli effetti speciali: Notte, Luna, ND, Stelle, Focus Stack)
        val otherActive = !isAutoBestMode && isOtherMode(selectedMode)
        val otherBtnLabel = when {
            otherActive && selectedMode == CaptureMode.NIGHT -> "🌙 NOTTE ▾"
            otherActive && selectedMode == CaptureMode.MOON -> "🌕 LUNA ▾"
            otherActive && selectedMode == CaptureMode.ND_FILTER -> "🌊 ND ▾"
            otherActive && selectedMode == CaptureMode.ASTRO -> "🌌 STELLE ▾"
            otherActive && selectedMode == CaptureMode.FOCUS_STACK -> "🔍 FOCUS ▾"
            else -> "✨ ALTRO ▾"
        }
        modeRow.addView(makeModePill(
            label = otherBtnLabel,
            active = otherActive || openTray == 2,
            activeBg = "#60A5FA", activeTxt = "#0A101D",
            idleBg = "#0F1D33", idleStroke = "#2563EB", idleTxt = "#93C5FD"
        ) {
            openTray = if (openTray == 2) 0 else 2
            refreshSubModeTray()
            refreshModeRow()
        })

        shutterBtn.text = if (isAutoBestMode) {
            "★\n${selectedMode.label}"
        } else {
            when (selectedMode) {
                CaptureMode.MOON -> "🌕\nLUNA"
                CaptureMode.ND_FILTER -> "🌊\nND"
                CaptureMode.ASTRO -> "🌌\nSTELLE"
                CaptureMode.FOCUS_STACK -> "🔍\nFOCUS"
                else -> selectedMode.label
            }
        }
    }

    private fun refreshLockBtn() {
        val locked = cameraController.aeLocked
        lockBtn.text = if (locked) "🔒\nBLOCC." else "🔓\nAE/WB"
        lockBtn.setTextColor(if (locked) Color.parseColor("#FBBF24") else Color.parseColor("#CBD5E1"))
        lockBtn.background = if (locked) pillBg("#261E0A", "#FBBF24", 12) else pillBg("#1E293B", "#334155", 12)
    }

    override fun onSensorChanged(event: SensorEvent) {
        if (event.sensor.type == Sensor.TYPE_GYROSCOPE) {
            val gx = event.values[0]
            val gy = event.values[1]
            val gz = event.values[2]
            val wasTripod = cameraController.isTripodMode
            cameraController.updateGyroSample(sqrt(gx * gx + gy * gy + gz * gz))
            val nowTripod = cameraController.isTripodMode
            if (nowTripod != wasTripod) {
                overlayView.isTripodActive = nowTripod
                overlayView.invalidate()
            }
            return
        }
        val ax = event.values[0]
        val ay = event.values[1]
        val az = event.values[2]
        // Se il telefono è quasi piatto (punta dritto in alto/basso), mantieni l'ultimo orientamento valido
        if (abs(az) > 8.6f) return

        // Angolo di roll rispetto all'orizzonte (-180..+180 gradi)
        val angleRad = atan2(ax.toDouble(), ay.toDouble())
        val deg = Math.toDegrees(angleRad).toFloat()

        // Usa round() (NON toInt(), che troncava verso 0 i gradi negativi come -90°!)
        val nearest = (kotlin.math.round(deg / 90f) * 90f)
        var localRoll = deg - nearest
        if (localRoll > 45f) localRoll -= 90f
        if (localRoll < -45f) localRoll += 90f
        currentRollDeg = localRoll

        // Orientamento discreto con isteresi ±8° per evitare sfarfallii vicino a 45°
        val newOrient = when {
            deg in -38f..38f -> 0
            deg in 52f..128f -> 270
            deg in -128f..-52f -> 90
            deg > 142f || deg < -142f -> 180
            else -> deviceOrientationDeg
        }
        deviceOrientationDeg = newOrient
        overlayView.updateLevel(localRoll, deviceOrientationDeg)
    }

    override fun onAccuracyChanged(sensor: Sensor?, accuracy: Int) {}

    override fun onResume() {
        super.onResume()
        accelSensor?.let { sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_UI) }
        gyroSensor?.let { sensorManager.registerListener(this, it, SensorManager.SENSOR_DELAY_GAME) }
        startCameraIfReady()
        refreshLatestThumbnail()
    }

    private fun refreshLatestThumbnail() {
        scope.launch {
            val latest = withContext(Dispatchers.IO) {
                PhotoReviewDialog.queryDisintCameraPhotos(this@MainActivity).firstOrNull()
            }
            if (latest != null) {
                lastSavedUri = latest
                val bmp = withContext(Dispatchers.IO) { PhotoReviewDialog.loadThumbnailSafe(this@MainActivity, latest) }
                if (bmp != null) thumbView.setImageBitmap(bmp)
            } else {
                thumbView.setImageDrawable(null)
            }
        }
    }

    private fun showHardwareDiagnostics() {
        val report = cameraController.buildHardwareDiagnosticsReport()
        val cb = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cb.setPrimaryClip(ClipData.newPlainText("DisintCameraHW", report))
        Toast.makeText(this, "Report hardware S23 Ultra copiato negli appunti!", Toast.LENGTH_SHORT).show()

        val tv = TextView(this).apply {
            text = report
            textSize = 11f
            typeface = Typeface.MONOSPACE
            setTextColor(Color.parseColor("#E2E8F0"))
            setBackgroundColor(Color.parseColor("#0B111E"))
            setPadding(dp(14), dp(12), dp(14), dp(12))
            setTextIsSelectable(true)
        }
        val scroll = ScrollView(this).apply { addView(tv) }
        AlertDialog.Builder(this)
            .setTitle("Diagnostica Camera2 (Copiato ✓)")
            .setView(scroll)
            .setPositiveButton("Copia di nuovo") { _, _ ->
                cb.setPrimaryClip(ClipData.newPlainText("DisintCameraHW", report))
                Toast.makeText(this, "Copiato!", Toast.LENGTH_SHORT).show()
            }
            .setNegativeButton("Chiudi", null)
            .show()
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

    override fun onKeyDown(keyCode: Int, event: KeyEvent?): Boolean {
        when (keyCode) {
            // Scatto istantaneo con click S Pen (Air Actions CAMERA / VOLUME_DOWN), tasti Volume o telecomando Bluetooth!
            KeyEvent.KEYCODE_VOLUME_UP,
            KeyEvent.KEYCODE_VOLUME_DOWN,
            KeyEvent.KEYCODE_CAMERA,
            KeyEvent.KEYCODE_HEADSETHOOK,
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,
            KeyEvent.KEYCODE_ENTER -> {
                if (event?.repeatCount == 0 && !isShooting) {
                    overlayView.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
                    triggerCapture()
                }
                return true
            }
            // Doppio click / gesto S Pen mappato su PAGE_UP: cicla gli zoom (0.6x -> 1x -> 3x -> 10x)
            KeyEvent.KEYCODE_PAGE_UP,
            KeyEvent.KEYCODE_PAGE_DOWN -> {
                if (event?.repeatCount == 0 && !isShooting) {
                    val stops = cameraController.getAvailableZoomStops()
                    if (stops.size > 1) {
                        val curIdx = stops.indexOfFirst { kotlin.math.abs(it - cameraController.currentZoom) < 0.15f }
                            .takeIf { it >= 0 } ?: 0
                        val nextIdx = (curIdx + 1) % stops.size
                        overlayView.clearFocusRing()
                        cameraController.selectZoom(stops[nextIdx])
                        refreshZoomRow()
                        val lbl = if (stops[nextIdx] < 1f) String.format(Locale.US, "%.1f×", stops[nextIdx]) else "${stops[nextIdx].toInt()}×"
                        showBanner("🖊 Zoom S Pen: $lbl", autoHideMs = 1500L)
                    }
                }
                return true
            }
        }
        return super.onKeyDown(keyCode, event)
    }

    override fun onKeyUp(keyCode: Int, event: KeyEvent?): Boolean {
        return when (keyCode) {
            KeyEvent.KEYCODE_VOLUME_UP,
            KeyEvent.KEYCODE_VOLUME_DOWN,
            KeyEvent.KEYCODE_CAMERA,
            KeyEvent.KEYCODE_HEADSETHOOK,
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE,
            KeyEvent.KEYCODE_PAGE_UP,
            KeyEvent.KEYCODE_PAGE_DOWN -> true
            else -> super.onKeyUp(keyCode, event)
        }
    }

    override fun onDestroy() {
        super.onDestroy()
        scope.cancel()
    }
}

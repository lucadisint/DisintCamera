package it.disint.camera

import android.Manifest
import android.annotation.SuppressLint
import android.content.ContentValues
import android.content.Context
import android.content.pm.PackageManager
import android.graphics.*
import android.hardware.camera2.*
import android.hardware.camera2.params.ColorSpaceTransform
import android.hardware.camera2.params.ExtensionSessionConfiguration
import android.hardware.camera2.params.MeteringRectangle
import android.hardware.camera2.params.OutputConfiguration
import android.location.Location
import android.location.LocationManager
import android.media.Image
import android.media.ImageReader
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.HandlerThread
import android.provider.MediaStore
import android.util.Range
import android.util.Rational
import android.util.Size
import android.view.Surface
import android.view.TextureView
import androidx.annotation.RequiresApi
import androidx.core.content.ContextCompat
import androidx.exifinterface.media.ExifInterface
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.pow
import kotlin.math.roundToInt

enum class CaptureMode(val label: String, val desc: String) {
    HDR3("HDR 3", "RAW 12-bit 6× HDR+ (ISO max 400)"),
    HDR5("HDR 5", "RAW 12-bit 8× HDR+ Estremo (ISO max 640)"),
    NIGHT("NOTTE", "RAW 12-bit 8× Notte Lineare (ISO max 800)"),
    MOON("LUNA", "Luna nitida + Città illuminata (2 esposizioni)"),
    ND_FILTER("ND", "ND Digitale: Acqua Seta di giorno / Scie luminose di notte"),
    ASTRO("STELLE", "Stelle / Via Lattea: 6× RAW 4s allineati sulle stelle"),
    FOCUS_STACK("FOCUS", "Focus Stacking: 7 piani a fuoco dal primo piano all'infinito"),
    PRO("PRO", "Samsung Auto AI / JPG 100% (0.6×–10×)")
}

data class SavedPhotoResult(
    val uri: Uri,
    val thumbnail: Bitmap,
    val summary: String
)

class CameraController(
    private val context: Context,
    private val textureView: TextureView,
    private val onTelemetry: (shutterStr: String, iso: Int, resLabel: String) -> Unit,
    private val onStatus: (String) -> Unit
) {
    private val cameraManager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private var bgThread: HandlerThread? = null
    private var bgHandler: Handler? = null

    private var cameraId: String = "0"
    private var mainCameraId: String = "0"
    private var ultraWideCameraId: String? = null
    private var camerasDiscovered: Boolean = false
    @Volatile var isUltraWideActive: Boolean = false
        private set
    @Volatile private var isSwitchingCamera: Boolean = false
    private var characteristics: CameraCharacteristics? = null
    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var previewBuilder: CaptureRequest.Builder? = null
    private var previewSurface: Surface? = null
    private var jpegReader: ImageReader? = null
    private var rawReader: ImageReader? = null

    private var captureSize: Size = Size(4080, 3060)
    private var rawSize: Size = Size(4080, 3060)
    private var previewSize: Size = Size(1440, 1080)
    private var sensorOrientation: Int = 90
    private var cfaPattern: Int = 0
    private var staticWhiteLevel: Float = 1023f
    private var staticBlackLevels: FloatArray = floatArrayOf(64f, 64f, 64f, 64f)

    // Range hardware e Samsung Camera2 Extensions
    private var evRange: Range<Int> = Range(-20, 20)
    private var evStep: Float = 0.1f
    private var zoomRange: Range<Float> = Range(0.6f, 10.0f)
    private var mainZoomRange: Range<Float> = Range(0.6f, 10.0f)
    private var expTimeRange: Range<Long> = Range(100_000L, 1_000_000_000L)
    private var isoRange: Range<Int> = Range(50, 3200)
    private var lowIsoFpsRange: Range<Int>? = null
    private var lowLightFpsRange: Range<Int>? = null
    @Volatile private var usingLowLightFps: Boolean = false
    private var supportsOis: Boolean = false
    private var supportsRawSensor: Boolean = false
    private var rawSurfaceBound: Boolean = false
    private var supportsManualSensor: Boolean = false
    private var supportsManualFocus: Boolean = false
    private var activeArray: Rect = Rect(0, 0, 4080, 3060)

    var supportsExtAuto: Boolean = false
        private set
    private var extAutoSupportsZoom: Boolean = false
    private var extAutoSupportsEv: Boolean = false
    private var extAutoSupportsAf: Boolean = false
    private var extAutoJpegSize: Size? = null
    private var extAutoPrevSize: Size? = null

    // Blocco Tap-to-Focus temporaneo (5s) per impedire che l'AF scappi prima dello scatto
    companion object {
        const val TAP_FOCUS_HOLD_MS = 5000L
    }
    @Volatile private var focusHoldUntilMs: Long = 0L
    @Volatile private var activeFocusRegion: Array<MeteringRectangle>? = null
    private var releaseFocusRunnable: Runnable? = null

    fun isTapFocusLocked(): Boolean = System.currentTimeMillis() < focusHoldUntilMs

    // Stato live aggiornato dal preview e dal giroscopio
    @Volatile var currentZoom: Float = 1.0f
    @Volatile var evBias: Float = 0.0f
    @Volatile var aeLocked: Boolean = false
    @Volatile var geotagEnabled: Boolean = true
    @Volatile var currentGyroRadSec: Float = 0f
    // Auto-Treppiede col giroscopio: rileva stabilità continua (<0.015 rad/s per 1.5s) e sblocca tempi lunghi a ISO 50-100!
    @Volatile var isTripodMode: Boolean = false
        private set
    private var steadySinceMs: Long = 0L
    private var emaGyroRadSec: Float = 0.5f

    fun updateGyroSample(radSec: Float) {
        currentGyroRadSec = radSec
        emaGyroRadSec = emaGyroRadSec * 0.85f + radSec * 0.15f
        val now = System.currentTimeMillis()
        if (radSec < 0.022f && emaGyroRadSec < 0.015f) {
            if (steadySinceMs == 0L) steadySinceMs = now
            if (now - steadySinceMs >= 1500L) {
                isTripodMode = true
            }
        } else if (radSec > 0.042f || emaGyroRadSec > 0.028f) {
            steadySinceMs = 0L
            isTripodMode = false
        }
    }

    private fun hardwareZoomRatio(): Float {
        return if (isUltraWideActive) 1.0f else currentZoom.coerceIn(zoomRange.lower, zoomRange.upper)
    }
    @Volatile var lastExposureNs: Long = 10_000_000L
        private set
    @Volatile var lastIso: Int = 100
        private set
    @Volatile private var lastPostRawBoost: Int = 100
    @Volatile private var lastFocusDistance: Float = -1f
    @Volatile var activePhysicalId: String = ""
        private set
    @Volatile private var lastAeState: Int = CaptureResult.CONTROL_AE_STATE_INACTIVE
    @Volatile private var isCapturing: Boolean = false

    // Metadati RAW live dal sensore (aggiornati dal preview e da ogni TotalCaptureResult)
    @Volatile private var liveBlackLevels: FloatArray = floatArrayOf(64f, 64f, 64f, 64f)
    @Volatile private var liveWhiteLevel: Float = 1023f
    @Volatile private var liveNeutralWb: FloatArray = floatArrayOf(1.8f, 1.0f, 1.6f)
    @Volatile private var liveNeutralPoint: FloatArray = floatArrayOf(0.55f, 1.0f, 0.62f)
    @Volatile private var liveColorTransform: FloatArray? = null
    @Volatile private var lastCcmDiag: String = "N/A"
    @Volatile private var liveNoiseS: Float = 0f
    @Volatile private var liveNoiseO: Float = 0f
    @Volatile private var liveLscMap: FloatArray? = null
    @Volatile private var liveLscCols: Int = 0
    @Volatile private var liveLscRows: Int = 0

    // Ricezione sincrona JPEG
    @Volatile private var pendingJpegBytes: ByteArray? = null
    @Volatile private var jpegLatch: CountDownLatch? = null

    // Ricezione sincrona RAW16 burst accoppiati esattamente per SENSOR_TIMESTAMP (FIX RAW #4!)
    private data class RawBufferedFrame(val image: Image, val gyro: Float)
    private val pendingRawImages = mutableListOf<RawBufferedFrame>()
    private val burstResultsByTs = HashMap<Long, TotalCaptureResult>()
    @Volatile private var collectingRawBurst: Boolean = false
    @Volatile private var rawExpectedFrames: Int = 0
    @Volatile private var rawBurstLatch: CountDownLatch? = null

    fun startBackground() {
        if (bgThread == null) {
            bgThread = HandlerThread("DisintCameraBg").also { it.start() }
            bgHandler = Handler(bgThread!!.looper)
        }
    }

    fun stopBackground() {
        closeCamera()
        bgThread?.quitSafely()
        try { bgThread?.join(800) } catch (_: Exception) {}
        bgThread = null
        bgHandler = null
    }

    fun getAvailableZoomStops(): List<Float> {
        val candidates = listOf(0.6f, 1.0f, 3.0f, 10.0f)
        val lo = if (ultraWideCameraId != null) minOf(0.6f, mainZoomRange.lower) else mainZoomRange.lower
        return candidates.filter { it >= lo - 0.05f && it <= mainZoomRange.upper + 0.05f }
            .ifEmpty { listOf(1.0f) }
    }

    fun selectZoom(z: Float) {
        if (isCapturing || isSwitchingCamera) return
        val lo = if (ultraWideCameraId != null) minOf(0.6f, mainZoomRange.lower) else mainZoomRange.lower
        currentZoom = z.coerceIn(lo, mainZoomRange.upper)
        val wantUw = (currentZoom < 0.85f && ultraWideCameraId != null)
        if (wantUw != isUltraWideActive) {
            isUltraWideActive = wantUw
            isSwitchingCamera = true
            bgHandler?.post {
                try {
                    closeCamera()
                    openCameraInternal(if (wantUw) ultraWideCameraId!! else mainCameraId)
                } finally {
                    isSwitchingCamera = false
                }
            }
            return
        }
        if (isTapFocusLocked()) {
            releaseTapFocusLock()
        } else {
            updatePreviewRequest()
        }
    }

    private fun discoverBackCameras() {
        if (camerasDiscovered) return
        val mainId = pickBestBackCamera() ?: return
        mainCameraId = mainId
        val mainChars = cameraManager.getCameraCharacteristics(mainId)
        val mainFocal = mainChars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull() ?: 6.3f
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            mainChars.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE)?.let { mainZoomRange = it }
        }

        // Cerca una lente pubblica posteriore Ultra-Wide (su S23 Ultra: camera id="2", 2.2mm, RAW 4000x3000!)
        var bestUwId: String? = null
        var bestUwFocal = Float.MAX_VALUE
        for (id in cameraManager.cameraIdList) {
            if (id == mainId) continue
            try {
                val c = cameraManager.getCameraCharacteristics(id)
                if (c.get(CameraCharacteristics.LENS_FACING) != CameraCharacteristics.LENS_FACING_BACK) continue
                val caps = c.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: continue
                if (!caps.contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_RAW)) continue
                if (!caps.contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR)) continue
                val fl = c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull() ?: continue
                val rawSizes = c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
                    ?.getOutputSizes(ImageFormat.RAW_SENSOR)
                if (rawSizes.isNullOrEmpty()) continue
                if (fl < mainFocal * 0.58f && fl < bestUwFocal) {
                    bestUwFocal = fl
                    bestUwId = id
                }
            } catch (_: Exception) {}
        }
        ultraWideCameraId = bestUwId
        camerasDiscovered = true
    }

    @SuppressLint("MissingPermission")
    fun openCamera() {
        startBackground()
        discoverBackCameras()
        val targetId = if (isUltraWideActive && ultraWideCameraId != null) ultraWideCameraId!! else mainCameraId
        openCameraInternal(targetId)
    }

    @SuppressLint("MissingPermission")
    private fun openCameraInternal(chosenId: String) {
        cameraId = chosenId
        val chars = cameraManager.getCameraCharacteristics(chosenId)
        characteristics = chars
        sensorOrientation = chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
        activeArray = chars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE) ?: Rect(0, 0, 4080, 3060)
        cfaPattern = chars.get(CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT) ?: 0
        lastFocusDistance = -1f

        chars.get(CameraCharacteristics.SENSOR_INFO_WHITE_LEVEL)?.let {
            staticWhiteLevel = it.toFloat()
            liveWhiteLevel = it.toFloat()
        }
        chars.get(CameraCharacteristics.SENSOR_BLACK_LEVEL_PATTERN)?.let { pat ->
            val arr = IntArray(4)
            pat.copyTo(arr, 0)
            staticBlackLevels = FloatArray(4) { arr[it].toFloat() }
            liveBlackLevels = staticBlackLevels.copyOf()
        }

        chars.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE)?.let { evRange = it }
        chars.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP)?.let { evStep = it.toFloat() }
        chars.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)?.let { expTimeRange = it }
        chars.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)?.let { isoRange = it }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            chars.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE)?.let { zoomRange = it }
        }

        val fpsRanges = chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
        lowIsoFpsRange = fpsRanges?.filter { it.upper == 30 }?.minByOrNull { it.lower }
            ?: fpsRanges?.minByOrNull { it.lower }
        // Su S23 Ultra esistono [7,15] e [7,11]: in scarsa luce abbassano subito l'ISO del mirino di 2-4x!
        lowLightFpsRange = fpsRanges?.filter { it.upper in 10..16 }?.minByOrNull { it.lower }
            ?: fpsRanges?.filter { it.upper < 30 }?.minByOrNull { it.lower }
        usingLowLightFps = false

        val oisModes = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION) ?: IntArray(0)
        supportsOis = oisModes.contains(CameraCharacteristics.LENS_OPTICAL_STABILIZATION_MODE_ON)

        val caps = chars.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: IntArray(0)
        supportsManualSensor = caps.contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR)
        supportsRawSensor = caps.contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_RAW)
        supportsManualFocus = (chars.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f) > 0f

        val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        if (map != null) {
            val jpegSizes = map.getOutputSizes(ImageFormat.JPEG)?.toList() ?: emptyList()
            captureSize = pickBest43Size(jpegSizes, maxPixels = 16_000_000) ?: Size(4080, 3060)

            val rawSizes = map.getOutputSizes(ImageFormat.RAW_SENSOR)?.toList() ?: emptyList()
            val pickedRaw = rawSizes.maxByOrNull { it.width * it.height }
            if (pickedRaw != null) {
                rawSize = pickedRaw
            } else {
                supportsRawSensor = false
            }

            val prevSizes = map.getOutputSizes(SurfaceTexture::class.java)?.toList() ?: emptyList()
            previewSize = pickBest43Size(prevSizes, maxWidth = 1920) ?: Size(1440, 1080)
        }

        detectSamsungExtensions(chosenId)

        jpegReader?.close()
        jpegReader = ImageReader.newInstance(captureSize.width, captureSize.height, ImageFormat.JPEG, 3).apply {
            setOnImageAvailableListener({ reader ->
                val img = try { reader.acquireLatestImage() } catch (_: Exception) { null } ?: return@setOnImageAvailableListener
                try {
                    val buf = img.planes[0].buffer
                    val bytes = ByteArray(buf.remaining())
                    buf.get(bytes)
                    pendingJpegBytes = bytes
                    jpegLatch?.countDown()
                } finally {
                    img.close()
                }
            }, bgHandler)
        }

        rawReader?.close()
        rawReader = if (supportsRawSensor) {
            ImageReader.newInstance(rawSize.width, rawSize.height, ImageFormat.RAW_SENSOR, 10).apply {
                setOnImageAvailableListener({ reader ->
                    val img = try { reader.acquireNextImage() } catch (_: Exception) { null } ?: return@setOnImageAvailableListener
                    handleIncomingRawImage(img)
                }, bgHandler)
            }
        } else null

        try {
            cameraManager.openCamera(cameraId, object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {
                    cameraDevice = camera
                    createRegularPreviewSession(includeRaw = supportsRawSensor)
                }

                override fun onDisconnected(camera: CameraDevice) {
                    camera.close()
                    cameraDevice = null
                }

                override fun onError(camera: CameraDevice, error: Int) {
                    camera.close()
                    cameraDevice = null
                    onStatus("Errore apertura fotocamera ($error)")
                }
            }, bgHandler)
        } catch (e: Exception) {
            onStatus("Impossibile aprire fotocamera: ${e.message}")
        }
    }

    private fun handleIncomingRawImage(img: Image) {
        synchronized(pendingRawImages) {
            if (collectingRawBurst && pendingRawImages.size < rawExpectedFrames) {
                pendingRawImages.add(RawBufferedFrame(img, currentGyroRadSec))
                rawBurstLatch?.countDown()
                return
            }
        }
        img.close()
    }

    /**
     * FIX RAW #4: trasferisce tutti i frame RAW bufferizzati in C++ usando i metadati ESATTI del
     * TotalCaptureResult del burst (accoppiato via SENSOR_TIMESTAMP, al vero ISO del burst!),
     * salva opzionalmente il DNG sul frame 0 e chiude in sicurezza tutte le Image.
     */
    private fun ingestBufferedRawFrames(
        sessionPtr: Long,
        chars: CameraCharacteristics,
        saveDng: Boolean,
        mode: CaptureMode,
        rotationDeg: Int,
        onStep: (String) -> Unit
    ): Pair<Int, Boolean> {
        val framesCopy: List<RawBufferedFrame>
        val resultsCopy: Map<Long, TotalCaptureResult>
        synchronized(pendingRawImages) {
            collectingRawBurst = false
            framesCopy = pendingRawImages.toList()
            pendingRawImages.clear()
        }
        synchronized(burstResultsByTs) {
            resultsCopy = HashMap(burstResultsByTs)
            burstResultsByTs.clear()
        }

        val fallbackRes = resultsCopy.values.firstOrNull()
        var ingested = 0
        var dngSaved = false

        try {
            for ((idx, rf) in framesCopy.withIndex()) {
                val img = rf.image
                val exactRes = resultsCopy[img.timestamp] ?: fallbackRes
                if (exactRes != null) {
                    updateRawMetadataFromResult(exactRes)
                }
                val bl = exactRes?.get(CaptureResult.SENSOR_DYNAMIC_BLACK_LEVEL)?.copyOf() ?: liveBlackLevels
                val wl = exactRes?.get(CaptureResult.SENSOR_DYNAMIC_WHITE_LEVEL)?.takeIf { it > 100 }?.toFloat() ?: liveWhiteLevel
                var lscArr = liveLscMap
                var lscC = liveLscCols
                var lscR = liveLscRows
                exactRes?.get(CaptureResult.STATISTICS_LENS_SHADING_CORRECTION_MAP)?.let { m ->
                    if (m.columnCount > 1 && m.rowCount > 1) {
                        val a = FloatArray(m.columnCount * m.rowCount * 4)
                        m.copyGainFactors(a, 0)
                        lscArr = a
                        lscC = m.columnCount
                        lscR = m.rowCount
                    }
                }

                val plane = img.planes[0]
                if (RawHdrNative.addRaw16Frame(sessionPtr, plane.buffer, plane.rowStride, bl, wl, lscArr, lscC, lscR, rf.gyro)) {
                    ingested++
                }
                if (idx == 0 && saveDng && exactRes != null) {
                    onStep("Salvataggio file DNG 12-bit originale…")
                    dngSaved = saveDngFile(chars, exactRes, img, mode, rotationDeg)
                }
            }
        } finally {
            for (rf in framesCopy) {
                try { rf.image.close() } catch (_: Exception) {}
            }
        }
        return ingested to dngSaved
    }

    private fun detectSamsungExtensions(id: String) {
        supportsExtAuto = false
        extAutoSupportsZoom = false
        extAutoSupportsEv = false
        extAutoSupportsAf = false
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
        try {
            val extChars = cameraManager.getCameraExtensionCharacteristics(id)
            if (extChars.supportedExtensions.contains(CameraExtensionCharacteristics.EXTENSION_AUTOMATIC)) {
                val jSizes = extChars.getExtensionSupportedSizes(CameraExtensionCharacteristics.EXTENSION_AUTOMATIC, ImageFormat.JPEG)
                val pSizes = extChars.getExtensionSupportedSizes(CameraExtensionCharacteristics.EXTENSION_AUTOMATIC, SurfaceTexture::class.java)
                extAutoJpegSize = pickBest43Size(jSizes, maxPixels = 16_000_000) ?: jSizes.maxByOrNull { it.width * it.height }
                extAutoPrevSize = pickBest43Size(pSizes, maxWidth = 1920) ?: previewSize
                supportsExtAuto = extAutoJpegSize != null
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                    val keys = extChars.getAvailableCaptureRequestKeys(CameraExtensionCharacteristics.EXTENSION_AUTOMATIC)
                    extAutoSupportsZoom = keys.contains(CaptureRequest.CONTROL_ZOOM_RATIO)
                    extAutoSupportsEv = keys.contains(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION)
                    extAutoSupportsAf = keys.contains(CaptureRequest.CONTROL_AF_REGIONS) && keys.contains(CaptureRequest.CONTROL_AF_MODE)
                }
            }
        } catch (_: Exception) {
            supportsExtAuto = false
        }
    }

    fun buildHardwareDiagnosticsReport(): String {
        val sb = StringBuilder()
        sb.appendLine("=== DISINT CAMERA v3.5 DNG1.4 RAW+AI ===")
        sb.appendLine("Device: ${Build.MANUFACTURER} ${Build.MODEL} | SDK ${Build.VERSION.SDK_INT}")
        sb.appendLine("Cameras: active=$cameraId | main=$mainCameraId | ultrawideRAW=$ultraWideCameraId (uwActive=$isUltraWideActive)")
        sb.appendLine("RAW12 Engine: ready=$rawSurfaceBound ($rawSize, CFA=$cfaPattern, WL=${liveWhiteLevel.toInt()}, OIS=$supportsOis)")
        sb.appendLine("EXT_AUTO: avail=$supportsExtAuto ($extAutoJpegSize) | zoom=$extAutoSupportsZoom ev=$extAutoSupportsEv af=$extAutoSupportsAf")
        sb.appendLine("Tripod: $isTripodMode (gyroEMA=${String.format(Locale.US, "%.4f", emaGyroRadSec)} rad/s)")
        sb.appendLine("Live: ${currentZoom}x [L$activePhysicalId] | ISO $lastIso | ${formatShutter(lastExposureNs)} | WB=[${liveNeutralWb.joinToString(",") { String.format(Locale.US, "%.2f", it) }}]")
        sb.appendLine("LSC Map: ${liveLscCols}x${liveLscRows} | BL=[${liveBlackLevels.joinToString(",") { it.toInt().toString() }}]")
        characteristics?.let { ch ->
            computeCamToSrgbMatrix(ch, liveNeutralWb)
            sb.appendLine("DNG1.4 CCM: $lastCcmDiag")
        }
        return sb.toString()
    }

    private fun pickBest43Size(sizes: List<Size>, maxPixels: Int = Int.MAX_VALUE, maxWidth: Int = Int.MAX_VALUE): Size? {
        return sizes
            .filter { s ->
                val r = s.width.toFloat() / s.height.toFloat()
                abs(r - 4f / 3f) < 0.08f && s.width * s.height <= maxPixels && s.width <= maxWidth
            }
            .maxByOrNull { it.width * it.height }
            ?: sizes.filter { it.width * it.height <= maxPixels && it.width <= maxWidth }
                .maxByOrNull { it.width * it.height }
    }

    private fun pickBestBackCamera(): String? {
        for (id in cameraManager.cameraIdList) {
            val c = cameraManager.getCameraCharacteristics(id)
            if (c.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK) {
                return id
            }
        }
        return cameraManager.cameraIdList.firstOrNull()
    }

    private fun createRegularPreviewSession(includeRaw: Boolean = supportsRawSensor, onReady: (() -> Unit)? = null) {
        val device = cameraDevice ?: return
        val st = textureView.surfaceTexture ?: return
        val jr = jpegReader ?: return
        val rr = if (includeRaw) rawReader else null

        st.setDefaultBufferSize(previewSize.width, previewSize.height)
        previewSurface?.release()
        val pSurf = Surface(st)
        previewSurface = pSurf

        try {
            previewBuilder = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                addTarget(pSurf)
                set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
                set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
                set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
                set(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_AUTO)
                set(CaptureRequest.STATISTICS_LENS_SHADING_MAP_MODE, CaptureRequest.STATISTICS_LENS_SHADING_MAP_MODE_ON)
                lowIsoFpsRange?.let { set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, it) }
                if (supportsOis) {
                    set(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE, CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON)
                }
            }

            val targets = mutableListOf(pSurf, jr.surface)
            if (rr != null) targets.add(rr.surface)

            @Suppress("DEPRECATION")
            device.createCaptureSession(
                targets,
                object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(session: CameraCaptureSession) {
                        captureSession = session
                        rawSurfaceBound = (rr != null)
                        updatePreviewRequest()
                        onReady?.invoke()
                    }

                    override fun onConfigureFailed(session: CameraCaptureSession) {
                        if (rr != null) {
                            // Fallback pulito a 2 superfici se il dispositivo rifiuta 3 target
                            rawSurfaceBound = false
                            createRegularPreviewSession(includeRaw = false, onReady = onReady)
                        } else {
                            onStatus("Configurazione sessione Camera2 fallita")
                            onReady?.invoke()
                        }
                    }
                },
                bgHandler
            )
        } catch (e: Exception) {
            if (rr != null) {
                rawSurfaceBound = false
                createRegularPreviewSession(includeRaw = false, onReady = onReady)
            } else {
                onStatus("Errore sessione: ${e.message}")
                onReady?.invoke()
            }
        }
    }

    private fun updateRawMetadataFromResult(result: TotalCaptureResult) {
        result.get(CaptureResult.SENSOR_DYNAMIC_BLACK_LEVEL)?.let { bl ->
            if (bl.size >= 4) liveBlackLevels = bl.copyOf()
        }
        result.get(CaptureResult.SENSOR_DYNAMIC_WHITE_LEVEL)?.let { wl ->
            if (wl > 100) liveWhiteLevel = wl.toFloat()
        }
        result.get(CaptureResult.SENSOR_NEUTRAL_COLOR_POINT)?.let { ncp ->
            if (ncp.size >= 3) {
                val rN = ncp[0].toFloat().coerceAtLeast(1e-4f)
                val gN = ncp[1].toFloat().coerceAtLeast(1e-4f)
                val bN = ncp[2].toFloat().coerceAtLeast(1e-4f)
                liveNeutralPoint = floatArrayOf(rN, gN, bN)
                liveNeutralWb = floatArrayOf(
                    (gN / rN).coerceIn(0.6f, 4.5f),
                    1.0f,
                    (gN / bN).coerceIn(0.6f, 4.5f)
                )
            }
        } ?: result.get(CaptureResult.COLOR_CORRECTION_GAINS)?.let { cg ->
            val gAvg = ((cg.greenEven + cg.greenOdd) * 0.5f).coerceAtLeast(0.1f)
            val wbR = (cg.red / gAvg).coerceIn(0.6f, 4.5f)
            val wbB = (cg.blue / gAvg).coerceIn(0.6f, 4.5f)
            liveNeutralWb = floatArrayOf(wbR, 1.0f, wbB)
            liveNeutralPoint = floatArrayOf(1.0f / wbR, 1.0f, 1.0f / wbB)
        }
        result.get(CaptureResult.COLOR_CORRECTION_TRANSFORM)?.let { cct ->
            colorTransformToFloat9(cct)?.let { mat ->
                // Verifica che non sia una matrice nulla o identità piatta prima di salvarla
                if (abs(mat[0]) > 0.2f && abs(mat[4]) > 0.2f && abs(mat[8]) > 0.2f) {
                    liveColorTransform = mat
                }
            }
        }
        // FIX RAW #2: legge il VERO SENSOR_NOISE_PROFILE hardware (S shot noise, O read floor)!
        result.get(CaptureResult.SENSOR_NOISE_PROFILE)?.let { np ->
            if (np.isNotEmpty()) {
                var sumS = 0.0
                var sumO = 0.0
                for (p in np) {
                    sumS += p.first.coerceAtLeast(0.0)
                    sumO += p.second.coerceAtLeast(0.0)
                }
                liveNoiseS = (sumS / np.size).toFloat()
                liveNoiseO = (sumO / np.size).toFloat()
            }
        }
        result.get(CaptureResult.STATISTICS_LENS_SHADING_CORRECTION_MAP)?.let { map ->
            val cols = map.columnCount
            val rows = map.rowCount
            if (cols > 1 && rows > 1) {
                val arr = FloatArray(cols * rows * 4)
                map.copyGainFactors(arr, 0)
                liveLscCols = cols
                liveLscRows = rows
                liveLscMap = arr
            }
        }
    }

    private val previewCallback = object : CameraCaptureSession.CaptureCallback() {
        private var lastUiUpdate = 0L
        override fun onCaptureCompleted(session: CameraCaptureSession, request: CaptureRequest, result: TotalCaptureResult) {
            result.get(CaptureResult.CONTROL_AE_STATE)?.let { lastAeState = it }
            if (isCapturing) return

            result.get(CaptureResult.SENSOR_EXPOSURE_TIME)?.let { if (it > 0) lastExposureNs = it }
            result.get(CaptureResult.SENSOR_SENSITIVITY)?.let { if (it > 0) lastIso = it }
            result.get(CaptureResult.CONTROL_POST_RAW_SENSITIVITY_BOOST)?.let { if (it > 0) lastPostRawBoost = it }
            result.get(CaptureResult.LENS_FOCUS_DISTANCE)?.let { if (it >= 0f) lastFocusDistance = it }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                result.get(CaptureResult.LOGICAL_MULTI_CAMERA_ACTIVE_PHYSICAL_ID)?.let { activePhysicalId = it }
            }
            updateRawMetadataFromResult(result)

            val now = System.currentTimeMillis()
            if (now - lastUiUpdate > 350L) {
                lastUiUpdate = now
                // Auto-FPS anti-ISO alti nel mirino: passa a [7,15]/[7,11] quando fa buio così il sensore apre il tempo invece di sparare ISO 14000!
                if (!usingLowLightFps && lastIso > 850 && lowLightFpsRange != null) {
                    usingLowLightFps = true
                    updatePreviewRequest()
                } else if (usingLowLightFps && lastIso < 260) {
                    usingLowLightFps = false
                    updatePreviewRequest()
                }

                val shutter = formatShutter(lastExposureNs)
                val zLbl = if (currentZoom < 1f) String.format(Locale.US, "%.1f×", currentZoom) else "${currentZoom.toInt()}×"
                val isNativeRawLens = isUltraWideActive || abs(currentZoom - 1.0f) < 0.15f
                val badge = when {
                    isNativeRawLens && rawSurfaceBound -> "RAW12"
                    supportsExtAuto && (isNativeRawLens || extAutoSupportsZoom) -> "⚡AI"
                    else -> "ISP"
                }
                val tripodTag = if (isTripodMode) " · 🔭TREPP." else ""
                val resLabel = "$zLbl · $badge$tripodTag"
                // Mostra l'ISO reale cappato di scatto quando il mirino Samsung sale oltre il limite anti-rumore!
                val capIso = when {
                    isTripodMode -> 100
                    isNativeRawLens && rawSurfaceBound && supportsManualSensor -> 500
                    currentZoom >= 8f && supportsManualSensor -> 640
                    supportsManualSensor -> 400
                    else -> lastIso
                }
                val shownIso = if (lastIso > capIso) capIso else lastIso
                onTelemetry(shutter, shownIso, resLabel)
            }
        }
    }

    fun updatePreviewRequest() {
        val session = captureSession ?: return
        val b = previewBuilder ?: return
        try {
            val evSteps = (evBias / evStep).roundToInt().coerceIn(evRange.lower, evRange.upper)
            b.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, evSteps)
            b.set(CaptureRequest.CONTROL_AE_LOCK, aeLocked)
            b.set(CaptureRequest.CONTROL_AWB_LOCK, aeLocked)
            if (isTapFocusLocked() && activeFocusRegion != null) {
                b.set(CaptureRequest.CONTROL_AF_REGIONS, activeFocusRegion)
                b.set(CaptureRequest.CONTROL_AE_REGIONS, activeFocusRegion)
                b.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_AUTO)
                b.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_IDLE)
            } else {
                val autoRegion = arrayOf(MeteringRectangle(0, 0, 0, 0, 0))
                b.set(CaptureRequest.CONTROL_AF_REGIONS, autoRegion)
                b.set(CaptureRequest.CONTROL_AE_REGIONS, autoRegion)
                b.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
                b.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_IDLE)
            }
            val activeFps = if (usingLowLightFps && lowLightFpsRange != null) lowLightFpsRange else lowIsoFpsRange
            activeFps?.let { b.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, it) }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                b.set(CaptureRequest.CONTROL_ZOOM_RATIO, hardwareZoomRatio())
            }
            session.setRepeatingRequest(b.build(), previewCallback, bgHandler)
        } catch (_: Exception) {}
    }

    fun tapToFocus(normX: Float, normY: Float, holdMs: Long = TAP_FOCUS_HOLD_MS) {
        val session = captureSession ?: return
        val b = previewBuilder ?: return
        try {
            releaseFocusRunnable?.let { bgHandler?.removeCallbacks(it) }

            val sx = (normY * activeArray.width()).toInt().coerceIn(0, activeArray.width() - 1)
            val sy = ((1f - normX) * activeArray.height()).toInt().coerceIn(0, activeArray.height() - 1)
            val half = 180
            val rect = Rect(
                (sx - half).coerceAtLeast(0),
                (sy - half).coerceAtLeast(0),
                (sx + half).coerceAtMost(activeArray.width()),
                (sy + half).coerceAtMost(activeArray.height())
            )
            val region = arrayOf(MeteringRectangle(rect, MeteringRectangle.METERING_WEIGHT_MAX))
            activeFocusRegion = region
            focusHoldUntilMs = System.currentTimeMillis() + holdMs

            b.set(CaptureRequest.CONTROL_AF_REGIONS, region)
            b.set(CaptureRequest.CONTROL_AE_REGIONS, region)
            b.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_AUTO)
            // Trigger singolo AF_AUTO: mette a fuoco sul punto toccato e BLOCCA il fuoco lì!
            b.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_START)
            session.capture(b.build(), null, bgHandler)

            // Mantiene AF_MODE_AUTO + IDLE sul repeating così il fuoco NON scappa finché non scadono i 5s o scatti!
            b.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_IDLE)
            session.setRepeatingRequest(b.build(), previewCallback, bgHandler)

            val unlockTask = Runnable {
                if (!isCapturing && System.currentTimeMillis() >= focusHoldUntilMs) {
                    releaseTapFocusLock()
                }
            }
            releaseFocusRunnable = unlockTask
            bgHandler?.postDelayed(unlockTask, holdMs + 50L)
        } catch (_: Exception) {}
    }

    fun releaseTapFocusLock() {
        releaseFocusRunnable?.let { bgHandler?.removeCallbacks(it) }
        releaseFocusRunnable = null
        focusHoldUntilMs = 0L
        activeFocusRegion = null
        val session = captureSession ?: return
        val b = previewBuilder ?: return
        try {
            b.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_CANCEL)
            session.capture(b.build(), null, bgHandler)
            updatePreviewRequest()
        } catch (_: Exception) {}
    }

    suspend fun captureProPhoto(
        mode: CaptureMode,
        detailStrength: Float,
        colorProfile: Int,
        timerSeconds: Int,
        deviceOrientationDeg: Int,
        saveDng: Boolean = false,
        useHardwareAi: Boolean = false,
        onStep: (String) -> Unit
    ): SavedPhotoResult? = withContext(Dispatchers.IO) {
        val device = cameraDevice ?: return@withContext null
        if (isCapturing) return@withContext null

        isCapturing = true
        val t0 = System.currentTimeMillis()
        val jpegRotation = (sensorOrientation + deviceOrientationDeg) % 360
        val isMain1x = !isUltraWideActive && abs(currentZoom - 1.0f) < 0.15f
        val isNativeRawLens = isUltraWideActive || isMain1x

        try {
            // MODALITÀ DEDICATE CREATIVE PRO v3.3:
            if (mode == CaptureMode.MOON) {
                return@withContext captureMoonOverCity(
                    device = device,
                    detailStrength = detailStrength,
                    colorProfile = colorProfile,
                    timerSeconds = timerSeconds,
                    deviceOrientationDeg = deviceOrientationDeg,
                    jpegRotation = jpegRotation,
                    t0 = t0,
                    onStep = onStep
                )
            }
            if (mode == CaptureMode.ND_FILTER) {
                return@withContext captureNdDigital(
                    device = device,
                    detailStrength = detailStrength,
                    colorProfile = colorProfile,
                    jpegRotation = jpegRotation,
                    t0 = t0,
                    onStep = onStep
                )
            }
            if (mode == CaptureMode.ASTRO) {
                return@withContext captureAstroMilkyWay(
                    device = device,
                    detailStrength = detailStrength,
                    colorProfile = colorProfile,
                    deviceOrientationDeg = deviceOrientationDeg,
                    saveDng = saveDng,
                    t0 = t0,
                    onStep = onStep
                )
            }
            if (mode == CaptureMode.FOCUS_STACK) {
                return@withContext captureFocusStack(
                    device = device,
                    detailStrength = detailStrength,
                    colorProfile = colorProfile,
                    jpegRotation = jpegRotation,
                    t0 = t0,
                    onStep = onStep
                )
            }

            // PERCORSO 1 (CORE v3.4): VERO MOTORE RAW 12-BIT MULTI-FRAME LINEARE CON TETTO ISO RIGIDO!
            // Attivo su 1x (id=0) E SU 0.6x ULTRA-WIDE NATIVO (id=2) per HDR 3, HDR 5, NOTTE, DNG+,
            // E ANCHE IN PRO quando la luce scende (lastIso > 250) per impedire a Samsung di sparare ISO 3200-14000!
            val wantRawHdr = isNativeRawLens && rawSurfaceBound && supportsManualSensor &&
                    (mode == CaptureMode.HDR3 || mode == CaptureMode.HDR5 || mode == CaptureMode.NIGHT || saveDng ||
                     (mode == CaptureMode.PRO && (lastIso > 250 || isTripodMode)))

            if (wantRawHdr) {
                return@withContext captureRaw12MultiFrameHdr(
                    device = device,
                    mode = mode,
                    detailStrength = detailStrength,
                    colorProfile = colorProfile,
                    timerSeconds = timerSeconds,
                    deviceOrientationDeg = deviceOrientationDeg,
                    saveDng = saveDng,
                    t0 = t0,
                    onStep = onStep
                )
            }

            // PERCORSO 1B (TELE 3x / 10x ANTI-ISO ALTI): quando 3x/10x è in luce bassa (lastIso > 550 o NOTTE/Treppiede),
            // usa una raffica manuale a ISO CAPPATI (max 400 su 3x, max 640 su 10x, max 100 su treppiede) fusa in C++!
            if (!isNativeRawLens && supportsManualSensor && (lastIso > 550 || mode == CaptureMode.NIGHT || isTripodMode)) {
                return@withContext captureTeleLowIsoStack(
                    device = device,
                    mode = mode,
                    detailStrength = detailStrength,
                    colorProfile = colorProfile,
                    timerSeconds = timerSeconds,
                    jpegRotation = jpegRotation,
                    t0 = t0,
                    onStep = onStep
                )
            }

            // PERCORSO 2: Samsung EXTENSION_AUTOMATIC (con zoom=true, ev=true, af=true su 0.6x / 1x / 3x / 10x!)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && supportsExtAuto && (isNativeRawLens || extAutoSupportsZoom)) {
                val zLbl = if (currentZoom < 1f) String.format(Locale.US, "%.1f×", currentZoom) else "${currentZoom.toInt()}×"
                val extLabel = "⚡ Samsung AI $zLbl"
                val extJpeg = captureViaSamsungAutoExtension(device, jpegRotation, extLabel, onStep)
                if (extJpeg != null) {
                    return@withContext finalizeSingleJpeg(
                        rawJpeg = extJpeg,
                        mode = mode,
                        engineLabel = extLabel,
                        detailStrength = detailStrength,
                        colorProfile = colorProfile,
                        fallbackExpNs = lastExposureNs,
                        fallbackIso = lastIso,
                        t0 = t0,
                        onStep = onStep
                    )
                }
            }

            // PERCORSO 3 (Fallback universale): Full-ISP Still JPEG 100%
            onStep("Scatto Full-ISP JPG 100%…")
            val (jpegBytes, shotExp, shotIso) = captureSingleStillJpeg(device, jpegRotation)
                ?: throw IllegalStateException("Sensore occupato, riprova lo scatto")
            val zLbl = if (currentZoom < 1f) String.format(Locale.US, "%.1f×", currentZoom) else "${currentZoom.toInt()}×"
            finalizeSingleJpeg(jpegBytes, mode, "${mode.label} $zLbl", detailStrength, colorProfile, shotExp, shotIso, t0, onStep)
        } finally {
            isCapturing = false
            updatePreviewRequest()
        }
    }

    @SuppressLint("MissingPermission")
    private fun getLastKnownLocationSafe(): Location? {
        if (!geotagEnabled) return null
        val fine = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        val coarse = ContextCompat.checkSelfPermission(context, Manifest.permission.ACCESS_COARSE_LOCATION) == PackageManager.PERMISSION_GRANTED
        if (!fine && !coarse) return null
        return try {
            val lm = context.getSystemService(Context.LOCATION_SERVICE) as LocationManager
            val providers = lm.getProviders(true)
            var best: Location? = null
            for (p in providers) {
                val loc = try { lm.getLastKnownLocation(p) } catch (_: Exception) { null } ?: continue
                if (best == null || loc.time > best.time) best = loc
            }
            best
        } catch (_: Exception) {
            null
        }
    }

    /**
     * MODALITÀ 🌊 ND DIGITALE:
     * - DI GIORNO: 14 scatti in sequenza fusi in luce lineare C++ -> effetto Acqua Seta / nuvole fluide!
     * - DI NOTTE:  14 scatti lunghi a ISO 100 fusi con picco scie luminose + base pulita -> scie fari auto!
     */
    private fun captureNdDigital(
        device: CameraDevice,
        detailStrength: Float,
        colorProfile: Int,
        jpegRotation: Int,
        t0: Long,
        onStep: (String) -> Unit
    ): SavedPhotoResult {
        val session = captureSession ?: throw IllegalStateException("Sessione non pronta")
        val jr = jpegReader ?: throw IllegalStateException("JPEG reader non pronto")
        val sceneProduct = lastExposureNs.toDouble() * lastIso.toDouble() * (lastPostRawBoost / 100.0)
        val isNightTrails = sceneProduct >= 6_000_000_000.0

        val frameCount = 14
        val targetIso = if (isNightTrails) 100.coerceIn(isoRange.lower, isoRange.upper) else isoRange.lower.coerceAtLeast(50)
        val targetExpNs = if (isNightTrails) {
            330_000_000L.coerceIn(expTimeRange.lower, expTimeRange.upper) // 1/3s × 14 ≈ 5s di scie luminose!
        } else {
            (sceneProduct / targetIso).toLong().coerceIn(expTimeRange.lower, minOf(expTimeRange.upper, 65_000_000L))
        }
        val interDelayMs = if (isNightTrails) 20L else 110L // Di giorno distanzia i frame (~2.5s totali) per acqua seta!
        val modeTag = if (isNightTrails) "Scie Luminose" else "Acqua Seta"

        var hdrPtr = 0L
        var added = 0
        var outW = 0
        var outH = 0
        val lockedFocusDist = lastFocusDistance

        try {
            try { session.stopRepeating() } catch (_: Exception) {}
            Thread.sleep(25L)

            for (k in 0 until frameCount) {
                onStep("🌊 ND $modeTag ${k + 1}/$frameCount (${formatShutter(targetExpNs)} · ISO $targetIso)…")
                val req = device.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                    addTarget(jr.surface)
                    set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
                    set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
                    set(CaptureRequest.SENSOR_EXPOSURE_TIME, targetExpNs)
                    set(CaptureRequest.SENSOR_SENSITIVITY, targetIso)
                    set(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_AUTO)
                    set(CaptureRequest.CONTROL_AWB_LOCK, true)
                    if (supportsManualFocus && lockedFocusDist >= 0f) {
                        set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF)
                        set(CaptureRequest.LENS_FOCUS_DISTANCE, lockedFocusDist)
                    } else {
                        set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_AUTO)
                        set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_IDLE)
                    }
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) set(CaptureRequest.CONTROL_ENABLE_ZSL, false)
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) set(CaptureRequest.CONTROL_ZOOM_RATIO, hardwareZoomRatio())
                    if (supportsOis) set(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE, CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON)
                    set(CaptureRequest.JPEG_QUALITY, 98.toByte())
                    set(CaptureRequest.JPEG_ORIENTATION, jpegRotation)
                }.build()

                pendingJpegBytes = null
                val latch = CountDownLatch(1)
                jpegLatch = latch
                session.capture(req, null, bgHandler)
                latch.await(4500, TimeUnit.MILLISECONDS)
                jpegLatch = null

                val bytes = pendingJpegBytes ?: continue
                val bmp = decodeUprightBitmap(bytes) ?: continue
                if (hdrPtr == 0L) {
                    outW = bmp.width
                    outH = bmp.height
                    hdrPtr = HdrNative.createSession(outW, outH)
                }
                if (bmp.width == outW && bmp.height == outH) {
                    if (HdrNative.addBitmapFrame(hdrPtr, bmp)) added++
                }
                bmp.recycle()
                if (k < frameCount - 1 && interDelayMs > 0L) Thread.sleep(interDelayMs)
            }

            if (hdrPtr == 0L || added == 0) throw IllegalStateException("Nessun frame ND catturato")

            onStep("🌊 Fusione ND $modeTag in luce lineare C++ ($added frame)…")
            val outBmp = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888)
            val nativeMode = if (isNightTrails) HdrNative.MODE_ND_LIGHT_TRAILS else HdrNative.MODE_ND_SILK_WATER
            val ok = HdrNative.processToBitmap(hdrPtr, nativeMode, detailStrength, colorProfile, targetIso, outBmp)
            if (!ok) {
                outBmp.recycle()
                throw IllegalStateException("Errore fusione ND C++")
            }

            onStep("Salvataggio JPG 100% in Galleria…")
            val totalExpNs = targetExpNs * added
            val focal35 = when {
                isUltraWideActive -> "14"
                currentZoom >= 8f -> "240"
                currentZoom >= 2.5f -> "70"
                else -> "23"
            }
            val chars = characteristics
            val fl = chars?.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull()?.toString()
            val ap = chars?.get(CameraCharacteristics.LENS_INFO_AVAILABLE_APERTURES)?.firstOrNull()?.toString()
            val uri = saveBitmapJpegMaxQuality(outBmp, CaptureMode.ND_FILTER, totalExpNs, targetIso, ShotExif(targetIso, totalExpNs, ap, fl, focal35))
            val thumb = Bitmap.createScaledBitmap(outBmp, 160, (160f * outBmp.height / outBmp.width).toInt().coerceAtLeast(120), true)
            outBmp.recycle()

            val elapsed = (System.currentTimeMillis() - t0) / 1000.0
            val summary = String.format(Locale.ITALY, "✓ 🌊 ND %s (%d frame · eq. %s · ISO %d) %.1fs", modeTag, added, formatShutter(totalExpNs), targetIso, elapsed)
            return SavedPhotoResult(uri, thumb, summary)
        } finally {
            if (hdrPtr != 0L) HdrNative.releaseSession(hdrPtr)
        }
    }

    /**
     * MODALITÀ 🌌 STELLE / VIA LATTEA:
     * 6 scatti RAW 12-bit da 4.0s (fuoco bloccato a infinito 0.0 diottrie) allineati sui centroidi
     * delle stelle in C++ + Sigma-Clipping anti-satelliti + neutralizzazione cielo + Asinh Astro Stretch!
     */
    private fun captureAstroMilkyWay(
        device: CameraDevice,
        detailStrength: Float,
        colorProfile: Int,
        deviceOrientationDeg: Int,
        saveDng: Boolean,
        t0: Long,
        onStep: (String) -> Unit
    ): SavedPhotoResult {
        if (!rawSurfaceBound || !supportsManualSensor) {
            throw IllegalStateException("Modalità Stelle richiede lente 1× o 0.6× con RAW 12-bit")
        }
        val session = captureSession ?: throw IllegalStateException("Sessione non pronta")
        val rr = rawReader ?: throw IllegalStateException("RAW reader non pronto")
        val chars = characteristics ?: throw IllegalStateException("Caratteristiche non pronte")

        val frameCount = 6
        val targetExpNs = 4_000_000_000L.coerceIn(expTimeRange.lower, expTimeRange.upper) // 4.0s per frame (24s totali!)
        val targetIso = (if (targetExpNs < 2_000_000_000L) 1600 else 800).coerceIn(isoRange.lower, isoRange.upper)

        val sessionPtr = RawHdrNative.createRawSession(rawSize.width, rawSize.height, cfaPattern)
        synchronized(pendingRawImages) {
            pendingRawImages.forEach { try { it.image.close() } catch (_: Exception) {} }
            pendingRawImages.clear()
            rawExpectedFrames = frameCount
            collectingRawBurst = true
        }
        synchronized(burstResultsByTs) { burstResultsByTs.clear() }

        try {
            try { session.stopRepeating() } catch (_: Exception) {}
            Thread.sleep(30L)

            val lensLabel = if (isUltraWideActive) "0.6×" else "1×"
            // Scatta i 6 frame RAW uno dopo l'altro con aggiornamento live sullo schermo (evita stallo percepito su 24s!)
            for (k in 0 until frameCount) {
                onStep("🌌 Stelle $lensLabel ${k + 1}/$frameCount (${formatShutter(targetExpNs)} · ISO $targetIso · tieni immobile)…")
                val oneImgLatch = CountDownLatch(1)
                val oneResLatch = CountDownLatch(1)
                rawBurstLatch = oneImgLatch

                val req = device.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                    addTarget(rr.surface)
                    set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
                    set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
                    set(CaptureRequest.SENSOR_EXPOSURE_TIME, targetExpNs)
                    set(CaptureRequest.SENSOR_SENSITIVITY, targetIso)
                    set(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_DAYLIGHT) // WB stabile per Via Lattea naturale
                    set(CaptureRequest.STATISTICS_LENS_SHADING_MAP_MODE, CaptureRequest.STATISTICS_LENS_SHADING_MAP_MODE_ON)
                    set(CaptureRequest.HOT_PIXEL_MODE, CaptureRequest.HOT_PIXEL_MODE_HIGH_QUALITY)
                    if (supportsManualFocus) {
                        set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF)
                        set(CaptureRequest.LENS_FOCUS_DISTANCE, 0.0f) // FUOCO INFINITO REALE PER STELLE!
                    }
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) set(CaptureRequest.CONTROL_ENABLE_ZSL, false)
                    if (supportsOis) set(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE, CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_OFF)
                }.build()

                session.capture(req, object : CameraCaptureSession.CaptureCallback() {
                    override fun onCaptureCompleted(s: CameraCaptureSession, r: CaptureRequest, res: TotalCaptureResult) {
                        val ts = res.get(CaptureResult.SENSOR_TIMESTAMP) ?: 0L
                        synchronized(burstResultsByTs) { burstResultsByTs[ts] = res }
                        updateRawMetadataFromResult(res)
                        oneResLatch.countDown()
                    }
                }, bgHandler)

                val waitMs = (targetExpNs / 1_000_000L) + 6000L
                oneImgLatch.await(waitMs, TimeUnit.MILLISECONDS)
                oneResLatch.await(1500, TimeUnit.MILLISECONDS)
            }

            val rotation = (sensorOrientation + deviceOrientationDeg) % 360
            val (ingested, dngSaved) = ingestBufferedRawFrames(sessionPtr, chars, saveDng, CaptureMode.ASTRO, rotation, onStep)
            if (ingested == 0) throw IllegalStateException("Nessun frame RAW astro ricevuto")

            onStep("🌌 Allineamento stelle + Sigma-Clipping + Asinh Stretch C++ ($ingested frame)…")
            val wb = liveNeutralWb.copyOf()
            val ccm = computeCamToSrgbMatrix(chars, wb)
            val rawBmp = Bitmap.createBitmap(rawSize.width, rawSize.height, Bitmap.Config.ARGB_8888)
            val used = RawHdrNative.processRawAstroToBitmap(sessionPtr, wb, ccm, detailStrength, colorProfile, rawBmp)
            if (used <= 0) {
                rawBmp.recycle()
                throw IllegalStateException("Errore sviluppo Astro C++")
            }

            val finalBmp = if (rotation != 0) {
                val m = Matrix().apply { postRotate(rotation.toFloat()) }
                val rot = Bitmap.createBitmap(rawBmp, 0, 0, rawBmp.width, rawBmp.height, m, true)
                rawBmp.recycle()
                rot
            } else rawBmp

            onStep("Salvataggio JPG 100% in Galleria…")
            val totalExpNs = targetExpNs * ingested
            val fl = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull()?.toString()
            val ap = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_APERTURES)?.firstOrNull()?.toString()
            val focal35 = if (isUltraWideActive) "14" else "23"
            val uri = saveBitmapJpegMaxQuality(finalBmp, CaptureMode.ASTRO, totalExpNs, targetIso, ShotExif(targetIso, totalExpNs, ap, fl, focal35))
            val thumb = Bitmap.createScaledBitmap(finalBmp, 160, (160f * finalBmp.height / finalBmp.width).toInt().coerceAtLeast(120), true)
            finalBmp.recycle()

            val elapsed = (System.currentTimeMillis() - t0) / 1000.0
            val dngTag = if (dngSaved) " +DNG" else ""
            val summary = String.format(Locale.ITALY, "✓ 🌌 STELLE %s%s (%d×%s · ISO %d) %.1fs", lensLabel, dngTag, ingested, formatShutter(targetExpNs), targetIso, elapsed)
            return SavedPhotoResult(uri, thumb, summary)
        } finally {
            synchronized(pendingRawImages) {
                collectingRawBurst = false
                pendingRawImages.forEach { try { it.image.close() } catch (_: Exception) {} }
                pendingRawImages.clear()
            }
            rawBurstLatch = null
            RawHdrNative.releaseRawSession(sessionPtr)
        }
    }

    /**
     * MODALITÀ 🔍 FOCUS STACKING:
     * Scatta 7 piani di fuoco dal primo piano all'infinito (esposizione e WB bloccati identici),
     * compensa il focus-breathing (scala+shift) e fonde le zone più nitide in C++!
     */
    private fun captureFocusStack(
        device: CameraDevice,
        detailStrength: Float,
        colorProfile: Int,
        jpegRotation: Int,
        t0: Long,
        onStep: (String) -> Unit
    ): SavedPhotoResult {
        val session = captureSession ?: throw IllegalStateException("Sessione non pronta")
        val jr = jpegReader ?: throw IllegalStateException("JPEG reader non pronto")
        val chars = characteristics ?: throw IllegalStateException("Caratteristiche non pronte")
        val minFocusDist = chars.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f
        if (minFocusDist <= 0.05f) {
            throw IllegalStateException("Questa lente ha fuoco fisso, usa 1× o 0.6× per Focus Stacking")
        }

        // 7 piani di fuoco in diottrie: dal primo piano (~28-40cm) fino all'infinito (0.0 diottrie)
        val nearDiopter = minOf(minFocusDist * 0.45f, 3.6f)
        val focusPlanes = floatArrayOf(
            nearDiopter,
            nearDiopter * 0.62f,
            nearDiopter * 0.38f,
            nearDiopter * 0.22f,
            nearDiopter * 0.11f,
            nearDiopter * 0.04f,
            0.0f
        )

        // Esposizione e ISO identici su tutti i 7 piani (evita sbalzi di luminosità durante la fusione!)
        val sceneProduct = lastExposureNs.toDouble() * lastIso.toDouble() * (lastPostRawBoost / 100.0)
        val maxIsoCap = if (isTripodMode) 100 else 400
        val maxExpNs = ((if (isTripodMode) 500L else 55L) * 1_000_000L).coerceAtMost(expTimeRange.upper)
        var chosenIso = isoRange.lower.coerceAtLeast(50)
        var chosenExpNs = (sceneProduct / chosenIso).toLong()
        if (chosenExpNs > maxExpNs) {
            chosenExpNs = maxExpNs
            chosenIso = (sceneProduct / chosenExpNs).roundToInt().coerceIn(isoRange.lower, maxIsoCap)
        }
        chosenExpNs = chosenExpNs.coerceIn(expTimeRange.lower, maxExpNs)

        var hdrPtr = 0L
        var added = 0
        var outW = 0
        var outH = 0

        try {
            try { session.stopRepeating() } catch (_: Exception) {}
            Thread.sleep(25L)

            for ((idx, dist) in focusPlanes.withIndex()) {
                val distLabel = if (dist <= 0.01f) "∞" else String.format(Locale.US, "%.1fm", 1.0f / dist)
                onStep("🔍 Focus Stack ${idx + 1}/${focusPlanes.size} (piano $distLabel)…")

                // Muove prima la lente sul piano di fuoco tramite una breve preview/dummy request e attende assestamento VCM (140ms)
                previewBuilder?.let { pb ->
                    pb.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF)
                    pb.set(CaptureRequest.LENS_FOCUS_DISTANCE, dist)
                    try { session.capture(pb.build(), null, bgHandler) } catch (_: Exception) {}
                }
                Thread.sleep(140L)

                val req = device.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                    addTarget(jr.surface)
                    set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
                    set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
                    set(CaptureRequest.SENSOR_EXPOSURE_TIME, chosenExpNs)
                    set(CaptureRequest.SENSOR_SENSITIVITY, chosenIso)
                    set(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_AUTO)
                    set(CaptureRequest.CONTROL_AWB_LOCK, true)
                    set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF)
                    set(CaptureRequest.LENS_FOCUS_DISTANCE, dist)
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) set(CaptureRequest.CONTROL_ENABLE_ZSL, false)
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) set(CaptureRequest.CONTROL_ZOOM_RATIO, hardwareZoomRatio())
                    if (supportsOis) set(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE, CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON)
                    set(CaptureRequest.JPEG_QUALITY, 98.toByte())
                    set(CaptureRequest.JPEG_ORIENTATION, jpegRotation)
                }.build()

                pendingJpegBytes = null
                val latch = CountDownLatch(1)
                jpegLatch = latch
                session.capture(req, null, bgHandler)
                latch.await(4500, TimeUnit.MILLISECONDS)
                jpegLatch = null

                val bytes = pendingJpegBytes ?: continue
                val bmp = decodeUprightBitmap(bytes) ?: continue
                if (hdrPtr == 0L) {
                    outW = bmp.width
                    outH = bmp.height
                    hdrPtr = HdrNative.createSession(outW, outH)
                }
                if (bmp.width == outW && bmp.height == outH) {
                    if (HdrNative.addBitmapFrame(hdrPtr, bmp)) added++
                }
                bmp.recycle()
            }

            if (hdrPtr == 0L || added == 0) throw IllegalStateException("Nessun piano di fuoco catturato")

            onStep("🔍 Allineamento focus-breathing + fusione nitidezza C++ ($added piani)…")
            val outBmp = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888)
            val ok = HdrNative.processToBitmap(hdrPtr, HdrNative.MODE_FOCUS_STACK, detailStrength, colorProfile, chosenIso, outBmp)
            if (!ok) {
                outBmp.recycle()
                throw IllegalStateException("Errore fusione Focus Stack C++")
            }

            onStep("Salvataggio JPG 100% in Galleria…")
            val focal35 = when {
                isUltraWideActive -> "14"
                currentZoom >= 8f -> "240"
                currentZoom >= 2.5f -> "70"
                else -> "23"
            }
            val fl = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull()?.toString()
            val ap = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_APERTURES)?.firstOrNull()?.toString()
            val uri = saveBitmapJpegMaxQuality(outBmp, CaptureMode.FOCUS_STACK, chosenExpNs, chosenIso, ShotExif(chosenIso, chosenExpNs, ap, fl, focal35))
            val thumb = Bitmap.createScaledBitmap(outBmp, 160, (160f * outBmp.height / outBmp.width).toInt().coerceAtLeast(120), true)
            outBmp.recycle()

            val elapsed = (System.currentTimeMillis() - t0) / 1000.0
            val summary = String.format(Locale.ITALY, "✓ 🔍 FOCUS STACK (%d piani · ISO %d · %s) %.1fs", added, chosenIso, formatShutter(chosenExpNs), elapsed)
            return SavedPhotoResult(uri, thumb, summary)
        } finally {
            if (hdrPtr != 0L) HdrNative.releaseSession(hdrPtr)
        }
    }

    /**
     * MOTORE ANTI-ISO ALTI PER TELEOBIETTIVI 3× / 10×:
     * Scatta 4 frame full-ISP con AE_MODE_OFF e tetto ISO rigido (max 400 su 3x, max 640 su 10x,
     * max 100 su treppiede) e li allinea + fonde in C++ per eliminare la grana da ISO 3200-14000!
     */
    private fun captureTeleLowIsoStack(
        device: CameraDevice,
        mode: CaptureMode,
        detailStrength: Float,
        colorProfile: Int,
        timerSeconds: Int,
        jpegRotation: Int,
        t0: Long,
        onStep: (String) -> Unit
    ): SavedPhotoResult {
        val session = captureSession ?: throw IllegalStateException("Sessione non pronta")
        val jr = jpegReader ?: throw IllegalStateException("JPEG reader non pronto")
        val tripodActive = isTripodMode || timerSeconds > 0
        val is10x = currentZoom >= 8f

        val maxIsoCap = when {
            tripodActive -> 100
            is10x -> 640
            else -> 400
        }.coerceIn(isoRange.lower, isoRange.upper)

        val maxShutterMs = when {
            tripodActive -> 500L
            is10x -> 22L // ~1/45s sicuro con OIS su 10x
            else -> 36L  // ~1/28s sicuro con OIS su 3x
        }

        val sceneProduct = lastExposureNs.toDouble() * lastIso.toDouble() * (lastPostRawBoost / 100.0)
        val maxExpNs = (maxShutterMs * 1_000_000L).coerceAtMost(expTimeRange.upper)
        var chosenIso = isoRange.lower.coerceAtLeast(50)
        var chosenExpNs = (sceneProduct / chosenIso).toLong()
        if (chosenExpNs > maxExpNs) {
            chosenExpNs = maxExpNs
            chosenIso = (sceneProduct / chosenExpNs).roundToInt().coerceIn(isoRange.lower, maxIsoCap)
        }
        chosenExpNs = chosenExpNs.coerceIn(expTimeRange.lower, maxExpNs)

        val frameCount = 4
        var hdrPtr = 0L
        var added = 0
        var outW = 0
        var outH = 0
        val zLbl = "${currentZoom.toInt()}×"
        val lockedFocusDist = lastFocusDistance

        try {
            try { session.stopRepeating() } catch (_: Exception) {}
            Thread.sleep(25L)

            for (k in 0 until frameCount) {
                onStep("Tele $zLbl Low-ISO ${k + 1}/$frameCount (ISO $chosenIso · ${formatShutter(chosenExpNs)})…")
                val req = device.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                    addTarget(jr.surface)
                    set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
                    set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
                    set(CaptureRequest.SENSOR_EXPOSURE_TIME, chosenExpNs)
                    set(CaptureRequest.SENSOR_SENSITIVITY, chosenIso)
                    set(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_AUTO)
                    set(CaptureRequest.CONTROL_AWB_LOCK, true)
                    if (supportsManualFocus && lockedFocusDist >= 0f) {
                        set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF)
                        set(CaptureRequest.LENS_FOCUS_DISTANCE, lockedFocusDist)
                    } else {
                        set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_AUTO)
                        set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_IDLE)
                    }
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) set(CaptureRequest.CONTROL_ENABLE_ZSL, false)
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) set(CaptureRequest.CONTROL_ZOOM_RATIO, hardwareZoomRatio())
                    if (supportsOis) set(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE, CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON)
                    set(CaptureRequest.JPEG_QUALITY, 98.toByte())
                    set(CaptureRequest.JPEG_ORIENTATION, jpegRotation)
                }.build()

                pendingJpegBytes = null
                val latch = CountDownLatch(1)
                jpegLatch = latch
                session.capture(req, null, bgHandler)
                latch.await(4500, TimeUnit.MILLISECONDS)
                jpegLatch = null

                val bytes = pendingJpegBytes ?: continue
                val bmp = decodeUprightBitmap(bytes) ?: continue
                if (hdrPtr == 0L) {
                    outW = bmp.width
                    outH = bmp.height
                    hdrPtr = HdrNative.createSession(outW, outH)
                }
                if (bmp.width == outW && bmp.height == outH) {
                    if (HdrNative.addBitmapFrame(hdrPtr, bmp)) added++
                }
                bmp.recycle()
            }

            if (hdrPtr == 0L || added == 0) throw IllegalStateException("Errore scatto Tele Low-ISO")
            onStep("Fusione C++ Tele $zLbl ($added frame · ISO $chosenIso)…")
            val outBmp = Bitmap.createBitmap(outW, outH, Bitmap.Config.ARGB_8888)
            val nativeMode = if (mode == CaptureMode.HDR3 || mode == CaptureMode.HDR5) HdrNative.MODE_SYNTHETIC_HDR else HdrNative.MODE_NIGHT_STACK
            val ok = HdrNative.processToBitmap(hdrPtr, nativeMode, detailStrength, colorProfile, chosenIso, outBmp)
            if (!ok) {
                outBmp.recycle()
                throw IllegalStateException("Errore fusione Tele C++")
            }

            val focal35 = if (is10x) "240" else "70"
            val fl = characteristics?.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull()?.toString()
            val ap = characteristics?.get(CameraCharacteristics.LENS_INFO_AVAILABLE_APERTURES)?.firstOrNull()?.toString()
            val uri = saveBitmapJpegMaxQuality(outBmp, mode, chosenExpNs, chosenIso, ShotExif(chosenIso, chosenExpNs, ap, fl, focal35))
            val thumb = Bitmap.createScaledBitmap(outBmp, 160, (160f * outBmp.height / outBmp.width).toInt().coerceAtLeast(120), true)
            outBmp.recycle()

            val elapsed = (System.currentTimeMillis() - t0) / 1000.0
            val tripIcon = if (tripodActive) "🔭 " else ""
            val summary = String.format(Locale.ITALY, "✓ %sTele %s %s (%d× · ISO %d · %s) %.1fs", tripIcon, zLbl, mode.label, added, chosenIso, formatShutter(chosenExpNs), elapsed)
            return SavedPhotoResult(uri, thumb, summary)
        } finally {
            if (hdrPtr != 0L) HdrNative.releaseSession(hdrPtr)
        }
    }

    /**
     * MODALITÀ 🌙 LUNA + CITTÀ ILLUMINATA (Doppia Esposizione Reale in 1 tocco):
     * 1. Cattura la città illuminata (RAW 12-bit 8x Notte su 1x, oppure Samsung AI su 3x/10x).
     * 2. Scatta 3 micro-esposizioni rapidissime a ISO 100 sulla Luna (regola Looney-11) e seleziona
     *    automaticamente quella con i crateri meglio esposti (funziona con Luna piena, mezza o falce!).
     * 3. Fonde in C++ allineando il centroide della Luna, esaltando i crateri e lasciando la città intatta!
     */
    private fun captureMoonOverCity(
        device: CameraDevice,
        detailStrength: Float,
        colorProfile: Int,
        timerSeconds: Int,
        deviceOrientationDeg: Int,
        jpegRotation: Int,
        t0: Long,
        onStep: (String) -> Unit
    ): SavedPhotoResult {
        val isNativeRawLens = isUltraWideActive || abs(currentZoom - 1.0f) < 0.15f

        // 1. Cattura la base CITTÀ ILLUMINATA (alta qualità notturna!)
        var cityBmp: Bitmap? = null
        var cityIso = lastIso
        var cityExp = lastExposureNs

        if (isNativeRawLens && rawSurfaceBound && supportsManualSensor) {
            val zTag = if (isUltraWideActive) "0.6×" else "1×"
            onStep("🌙 Passo 1/3: Città illuminata (RAW12 $zTag)…")
            val rawPair = captureRaw12ToBitmapOnly(
                device = device,
                mode = CaptureMode.NIGHT,
                detailStrength = detailStrength,
                colorProfile = colorProfile,
                timerSeconds = timerSeconds,
                deviceOrientationDeg = deviceOrientationDeg,
                onStep = onStep
            )
            cityBmp = rawPair.first
            cityExp = rawPair.second
            cityIso = rawPair.third
        } else {
            onStep("🌙 Passo 1/3: Città illuminata (Samsung AI)…")
            val extJpeg = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && supportsExtAuto && (isNativeRawLens || extAutoSupportsZoom)) {
                captureViaSamsungAutoExtension(device, jpegRotation, "🌙 Città AI", onStep)
            } else null
            val bytes = extJpeg ?: captureSingleStillJpeg(device, jpegRotation)?.first
                ?: throw IllegalStateException("Sensore occupato, riprova")
            val ex = extractExifSummary(bytes, lastExposureNs, lastIso)
            cityExp = ex.expNs
            cityIso = ex.iso
            cityBmp = decodeUprightBitmap(bytes)
        }

        val cBmp = cityBmp ?: throw IllegalStateException("Errore cattura città")

        // 2. Cattura 3 micro-esposizioni rapidissime sulla LUNA (ISO 100, tempi Looney-11 in base all'apertura lente!)
        val moonShuttersNs = when {
            currentZoom >= 8f -> listOf(4_000_000L, 9_000_000L, 18_000_000L)  // 10x f/4.9: 1/250, 1/110, 1/55s
            currentZoom >= 2.5f -> listOf(1_600_000L, 4_000_000L, 9_000_000L) // 3x f/2.4:  1/625, 1/250, 1/110s
            else -> listOf(1_000_000L, 2_800_000L, 7_000_000L)                // 1x f/1.7:  1/1000, 1/350, 1/140s
        }

        var bestMoonBmp: Bitmap? = null
        var bestMoonScore = Float.MAX_VALUE
        var bestMoonShutter = moonShuttersNs[1]

        for ((idx, shNs) in moonShuttersNs.withIndex()) {
            onStep("🌙 Passo 2/3: Scatto crateri Luna ${idx + 1}/3 (${formatShutter(shNs)})…")
            val mBytes = captureManualStillJpeg(device, expNs = shNs, iso = 100, jpegRotation = jpegRotation) ?: continue
            val mBmp = decodeUprightBitmap(mBytes) ?: continue
            val peakLum = measureBrightPeakLuminance(mBmp)
            // Picco ideale sul disco lunare ~205/255: crateri nitidissimi senza clipping a 255!
            val score = abs(peakLum - 205f) + if (peakLum >= 250f) 45f else 0f
            if (score < bestMoonScore && peakLum > 35f) {
                bestMoonBmp?.recycle()
                bestMoonBmp = mBmp
                bestMoonScore = score
                bestMoonShutter = shNs
            } else {
                mBmp.recycle()
            }
        }

        val finalBmp = if (bestMoonBmp != null) {
            onStep("🌙 Passo 3/3: Fusione crateri Luna + Città in C++…")
            val outBmp = Bitmap.createBitmap(cBmp.width, cBmp.height, Bitmap.Config.ARGB_8888)
            val ok = HdrNative.fuseMoonAndCity(cBmp, bestMoonBmp, outBmp)
            bestMoonBmp.recycle()
            if (ok) {
                cBmp.recycle()
                outBmp
            } else {
                outBmp.recycle()
                cBmp
            }
        } else {
            cBmp
        }

        onStep("Salvataggio JPG Qualità 100% in Galleria…")
        val uri = saveBitmapJpegMaxQuality(finalBmp, CaptureMode.MOON, cityExp, cityIso)
        val thumb = Bitmap.createScaledBitmap(finalBmp, 160, (160f * finalBmp.height / finalBmp.width).toInt().coerceAtLeast(120), true)
        finalBmp.recycle()

        val elapsed = (System.currentTimeMillis() - t0) / 1000.0
        val moonTag = if (bestMoonScore < Float.MAX_VALUE) "Luna ${formatShutter(bestMoonShutter)}" else "solo Città"
        val summary = String.format(Locale.ITALY, "✓ 🌙 LUNA (%s + Città ISO %d) %.1fs", moonTag, cityIso, elapsed)
        return SavedPhotoResult(uri, thumb, summary)
    }

    private fun captureManualStillJpeg(device: CameraDevice, expNs: Long, iso: Int, jpegRotation: Int): ByteArray? {
        val session = captureSession ?: return null
        val jr = jpegReader ?: return null
        val req = device.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
            addTarget(jr.surface)
            set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
            set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
            set(CaptureRequest.SENSOR_EXPOSURE_TIME, expNs.coerceIn(expTimeRange.lower, expTimeRange.upper))
            set(CaptureRequest.SENSOR_SENSITIVITY, iso.coerceIn(isoRange.lower, isoRange.upper))
            set(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_DAYLIGHT) // Luna illuminata dal Sole!
            val lockedDist = lastFocusDistance
            if (supportsManualFocus && lockedDist >= 0f) {
                set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF)
                set(CaptureRequest.LENS_FOCUS_DISTANCE, lockedDist)
            } else {
                set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_AUTO)
                set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_IDLE)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                set(CaptureRequest.CONTROL_ENABLE_ZSL, false)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                set(CaptureRequest.CONTROL_ZOOM_RATIO, hardwareZoomRatio())
            }
            if (supportsOis) {
                set(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE, CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON)
            }
            set(CaptureRequest.JPEG_QUALITY, 100.toByte())
            set(CaptureRequest.JPEG_ORIENTATION, jpegRotation)
        }.build()

        pendingJpegBytes = null
        val latch = CountDownLatch(1)
        jpegLatch = latch
        session.capture(req, null, bgHandler)
        latch.await(3000, TimeUnit.MILLISECONDS)
        jpegLatch = null
        return pendingJpegBytes
    }

    private fun measureBrightPeakLuminance(bmp: Bitmap): Float {
        val w = bmp.width
        val h = bmp.height
        val step = 8
        val hist = IntArray(256)
        var brightTotal = 0
        for (y in 0 until (h * 85) / 100 step step) {
            for (x in 0 until w step step) {
                val c = bmp.getPixel(x, y)
                val r = (c shr 16) and 0xFF
                val g = (c shr 8) and 0xFF
                val b = c and 0xFF
                val lum = (77 * r + 150 * g + 29 * b) shr 8
                if (lum > 30) {
                    hist[lum]++
                    brightTotal++
                }
            }
        }
        if (brightTotal < 4) return 0f
        // Prende il 92° percentile dei pixel luminosi della Luna (ignora singoli hot pixel!)
        val target = (brightTotal * 92) / 100
        var acc = 0
        for (v in 31..255) {
            acc += hist[v]
            if (acc >= target) return v.toFloat()
        }
        return 255f
    }

    private fun captureRaw12ToBitmapOnly(
        device: CameraDevice,
        mode: CaptureMode,
        detailStrength: Float,
        colorProfile: Int,
        timerSeconds: Int,
        deviceOrientationDeg: Int,
        onStep: (String) -> Unit
    ): Triple<Bitmap, Long, Int> {
        val session = captureSession ?: throw IllegalStateException("Sessione non pronta")
        val rr = rawReader ?: throw IllegalStateException("RAW reader non pronto")
        val chars = characteristics ?: throw IllegalStateException("Caratteristiche non pronte")

        val tripodActive = isTripodMode || timerSeconds > 0
        val maxIsoCap = (if (tripodActive) 100 else 500).coerceIn(isoRange.lower, isoRange.upper)
        val maxShutterMs = when {
            tripodActive -> 2000L // Auto-Treppiede fino a 2.0s puliti a ISO 50-100!
            isUltraWideActive || !supportsOis -> 55L
            else -> 75L
        }
        val sceneProduct = lastExposureNs.toDouble() * lastIso.toDouble() * (lastPostRawBoost / 100.0)
        val maxExpNs = (maxShutterMs * 1_000_000L).coerceAtMost(expTimeRange.upper)
        val minExpNs = expTimeRange.lower

        var chosenIso = isoRange.lower.coerceAtLeast(50)
        var chosenExpNs = (sceneProduct / chosenIso).toLong()
        if (chosenExpNs > maxExpNs) {
            chosenExpNs = maxExpNs
            chosenIso = (sceneProduct / chosenExpNs).roundToInt().coerceIn(isoRange.lower, maxIsoCap)
        } else if (chosenExpNs < minExpNs) {
            chosenExpNs = minExpNs
        }
        chosenExpNs = chosenExpNs.coerceIn(minExpNs, maxExpNs)
        val frameCount = if (tripodActive && chosenExpNs > 250_000_000L) 6 else 8
        val burstTimeoutMs = (frameCount * (chosenExpNs / 1_000_000L) + 6000L).coerceAtLeast(8000L)
        val digitalGain = (sceneProduct / (chosenExpNs.toDouble() * chosenIso.toDouble()).coerceAtLeast(1.0)).toFloat().coerceIn(1.0f, 5.5f)

        val sessionPtr = RawHdrNative.createRawSession(rawSize.width, rawSize.height, cfaPattern)
        synchronized(pendingRawImages) {
            pendingRawImages.forEach { try { it.image.close() } catch (_: Exception) {} }
            pendingRawImages.clear()
            rawExpectedFrames = frameCount
            collectingRawBurst = true
        }
        synchronized(burstResultsByTs) { burstResultsByTs.clear() }
        val burstLatch = CountDownLatch(frameCount)
        val resLatch = CountDownLatch(frameCount)
        rawBurstLatch = burstLatch

        try {
            val lockedFocusDist = lastFocusDistance
            try { session.stopRepeating() } catch (_: Exception) {}
            Thread.sleep(25L)

            val requests = mutableListOf<CaptureRequest>()
            for (k in 0 until frameCount) {
                val req = device.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                    addTarget(rr.surface)
                    set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
                    set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
                    set(CaptureRequest.SENSOR_EXPOSURE_TIME, chosenExpNs)
                    set(CaptureRequest.SENSOR_SENSITIVITY, chosenIso)
                    set(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_AUTO)
                    set(CaptureRequest.CONTROL_AWB_LOCK, true)
                    set(CaptureRequest.STATISTICS_LENS_SHADING_MAP_MODE, CaptureRequest.STATISTICS_LENS_SHADING_MAP_MODE_ON)
                    set(CaptureRequest.HOT_PIXEL_MODE, CaptureRequest.HOT_PIXEL_MODE_HIGH_QUALITY)
                    if (supportsManualFocus && lockedFocusDist >= 0f) {
                        set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF)
                        set(CaptureRequest.LENS_FOCUS_DISTANCE, lockedFocusDist)
                    }
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) set(CaptureRequest.CONTROL_ENABLE_ZSL, false)
                    if (supportsOis) set(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE, CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON)
                }.build()
                requests.add(req)
            }

            session.captureBurst(requests, object : CameraCaptureSession.CaptureCallback() {
                override fun onCaptureCompleted(s: CameraCaptureSession, r: CaptureRequest, res: TotalCaptureResult) {
                    val ts = res.get(CaptureResult.SENSOR_TIMESTAMP) ?: 0L
                    synchronized(burstResultsByTs) { burstResultsByTs[ts] = res }
                    updateRawMetadataFromResult(res)
                    resLatch.countDown()
                }
            }, bgHandler)
            burstLatch.await(burstTimeoutMs, TimeUnit.MILLISECONDS)
            resLatch.await(1500, TimeUnit.MILLISECONDS)

            val rotation = (sensorOrientation + deviceOrientationDeg) % 360
            val (ingested, _) = ingestBufferedRawFrames(sessionPtr, chars, saveDng = false, mode = mode, rotationDeg = rotation, onStep = onStep)
            if (ingested == 0) throw IllegalStateException("Nessun frame RAW città ricevuto")

            val wb = liveNeutralWb.copyOf()
            val ccm = computeCamToSrgbMatrix(chars, wb)
            val rawBmp = Bitmap.createBitmap(rawSize.width, rawSize.height, Bitmap.Config.ARGB_8888)
            val used = RawHdrNative.processRawToBitmap(sessionPtr, wb, ccm, liveNoiseS, liveNoiseO, digitalGain, 0.85f, detailStrength, colorProfile, chosenIso, rawBmp)
            if (used <= 0) {
                rawBmp.recycle()
                throw IllegalStateException("Errore sviluppo RAW città")
            }
            val finalBmp = if (rotation != 0) {
                val m = Matrix().apply { postRotate(rotation.toFloat()) }
                val rot = Bitmap.createBitmap(rawBmp, 0, 0, rawBmp.width, rawBmp.height, m, true)
                rawBmp.recycle()
                rot
            } else rawBmp
            return Triple(finalBmp, chosenExpNs, chosenIso)
        } finally {
            synchronized(pendingRawImages) {
                collectingRawBurst = false
                pendingRawImages.forEach { try { it.image.close() } catch (_: Exception) {} }
                pendingRawImages.clear()
            }
            rawBurstLatch = null
            RawHdrNative.releaseRawSession(sessionPtr)
            updatePreviewRequest()
        }
    }

    /**
     * MOTORE DEFINITIVO v3.0 — RAW 12-BIT MULTI-FRAME HDR+ (stile GCam):
     * 1. Calcola esposizione a ISO CAPPATI (max 400 / 640 / 800, MAI 14225!) + tempo sicuro OIS.
     * 2. Blocca AF + lancia captureBurst atomico di 6-8 frame RAW_SENSOR 12-bit + LENS_SHADING_MAP.
     * 3. In C++: Dynamic Black Level + Lens Shading + Allineamento Bayer a passi pari sul canale verde
     *    + Fusione lineare 16-bit + Demosaicing Malvar 5x5 + ForwardMatrix1/2->sRGB + HDR+ Tone Mapping!
     * 4. Opzionalmente salva anche il vero .DNG 12-bit tramite Android DngCreator.
     */
    private fun captureRaw12MultiFrameHdr(
        device: CameraDevice,
        mode: CaptureMode,
        detailStrength: Float,
        colorProfile: Int,
        timerSeconds: Int,
        deviceOrientationDeg: Int,
        saveDng: Boolean,
        t0: Long,
        onStep: (String) -> Unit
    ): SavedPhotoResult {
        val session = captureSession ?: throw IllegalStateException("Sessione non pronta")
        val rr = rawReader ?: throw IllegalStateException("RAW reader non pronto")
        val chars = characteristics ?: throw IllegalStateException("Caratteristiche non pronte")

        val tripodActive = isTripodMode || timerSeconds > 0

        // ISO MASSIMO CAPPATO RIGOROSAMENTE:
        // - Treppiede/Timer: ISO 50–100 (tempi fino a 2.0s)
        // - Mano libera: PRO/HDR3 max 320, HDR5 max 400, NOTTE/LUNA max 500 (addio ISO 3200-14000!)
        val maxIsoCap = when {
            tripodActive -> 100
            mode == CaptureMode.NIGHT || mode == CaptureMode.MOON -> 500
            mode == CaptureMode.HDR5 -> 400
            else -> 320
        }.coerceIn(isoRange.lower, isoRange.upper)

        val maxShutterMs = when {
            tripodActive && (mode == CaptureMode.NIGHT || mode == CaptureMode.MOON) -> 2000L // Auto-Treppiede fino a 2.0s a ISO 50-100!
            tripodActive -> 1000L // 1.0s su treppiede per HDR3/HDR5 a ISO 50-100
            (isUltraWideActive || !supportsOis) && (mode == CaptureMode.NIGHT || mode == CaptureMode.MOON) -> 55L // 14mm 0.6x: 1/18s fermo
            (isUltraWideActive || !supportsOis) && mode == CaptureMode.HDR5 -> 45L
            (isUltraWideActive || !supportsOis) -> 40L
            mode == CaptureMode.NIGHT || mode == CaptureMode.MOON -> 75L  // 1x OIS: ~1/13s
            mode == CaptureMode.HDR5 -> 62L   // 1x OIS: ~1/16s
            else -> 55L                       // 1x OIS: ~1/18s
        }

        // Leggera protezione alte luci per HDR+ (recuperiamo le ombre pulite dal lineare 16-bit fuso!)
        val highlightProtectEv = when (mode) {
            CaptureMode.HDR5 -> -0.85
            CaptureMode.HDR3 -> -0.60
            CaptureMode.NIGHT, CaptureMode.MOON -> -0.20
            else -> -0.30
        }

        // Calcola l'esposizione fisica reale della scena dal preview (includendo eventuale postRawBoost)
        val sceneProduct = lastExposureNs.toDouble() * lastIso.toDouble() * (lastPostRawBoost / 100.0)
        val targetProduct = sceneProduct * 2.0.pow(highlightProtectEv)
        val maxExpNs = (maxShutterMs * 1_000_000L).coerceAtMost(expTimeRange.upper)
        val minExpNs = expTimeRange.lower

        // Privilegia ISO bassissimo (50) prima di allungare il tempo fino al limite OIS/Treppiede, poi alza ISO SOLO fino a maxIsoCap!
        var chosenIso = isoRange.lower.coerceAtLeast(50)
        var chosenExpNs = (targetProduct / chosenIso).toLong()
        if (chosenExpNs > maxExpNs) {
            chosenExpNs = maxExpNs
            chosenIso = (targetProduct / chosenExpNs).roundToInt().coerceIn(isoRange.lower, maxIsoCap)
        } else if (chosenExpNs < minExpNs) {
            chosenExpNs = minExpNs
        }
        chosenExpNs = chosenExpNs.coerceIn(minExpNs, maxExpNs)

        val baseFrameCount = when (mode) {
            CaptureMode.HDR5, CaptureMode.NIGHT, CaptureMode.MOON -> 8
            CaptureMode.HDR3 -> 6
            else -> 4
        }
        // Su treppiede con tempi lunghi (>0.25s) 6 frame a ISO 50-100 sono già rumore-zero e molto più reattivi
        val frameCount = if (tripodActive && chosenExpNs > 250_000_000L) minOf(baseFrameCount, 6) else baseFrameCount
        val burstTimeoutMs = (frameCount * (chosenExpNs / 1_000_000L) + 6500L).coerceAtLeast(8000L)

        // Quanto guadagno digitale lineare serve dopo la fusione 6-8x per compensare protezione luci + cap ISO
        val actualProduct = chosenExpNs.toDouble() * chosenIso.toDouble()
        val digitalGain = (sceneProduct / actualProduct.coerceAtLeast(1.0)).toFloat().coerceIn(1.0f, 5.5f)

        val sessionPtr = RawHdrNative.createRawSession(rawSize.width, rawSize.height, cfaPattern)
        synchronized(pendingRawImages) {
            pendingRawImages.forEach { try { it.image.close() } catch (_: Exception) {} }
            pendingRawImages.clear()
            rawExpectedFrames = frameCount
            collectingRawBurst = true
        }
        synchronized(burstResultsByTs) { burstResultsByTs.clear() }
        val burstLatch = CountDownLatch(frameCount)
        val resLatch = CountDownLatch(frameCount)
        rawBurstLatch = burstLatch

        try {
            val lockedFocusDist = lastFocusDistance
            try { session.stopRepeating() } catch (_: Exception) {}
            Thread.sleep(25L)

            val requests = mutableListOf<CaptureRequest>()
            for (k in 0 until frameCount) {
                val req = device.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                    addTarget(rr.surface)
                    set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
                    set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
                    set(CaptureRequest.SENSOR_EXPOSURE_TIME, chosenExpNs)
                    set(CaptureRequest.SENSOR_SENSITIVITY, chosenIso)
                    set(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_AUTO)
                    set(CaptureRequest.CONTROL_AWB_LOCK, true)
                    set(CaptureRequest.STATISTICS_LENS_SHADING_MAP_MODE, CaptureRequest.STATISTICS_LENS_SHADING_MAP_MODE_ON)
                    set(CaptureRequest.HOT_PIXEL_MODE, CaptureRequest.HOT_PIXEL_MODE_HIGH_QUALITY)

                    // Blocca il fuoco durante tutta la raffica RAW!
                    if (supportsManualFocus && lockedFocusDist >= 0f) {
                        set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF)
                        set(CaptureRequest.LENS_FOCUS_DISTANCE, lockedFocusDist)
                    } else {
                        set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_AUTO)
                        set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_IDLE)
                    }
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
                        set(CaptureRequest.CONTROL_ENABLE_ZSL, false)
                    }
                    if (supportsOis) {
                        set(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE, CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON)
                    }
                }.build()
                requests.add(req)
            }

            val lensLabel = if (isUltraWideActive) "0.6×" else "1×"
            val tripPrefix = if (tripodActive) "🔭 Treppiede · " else ""
            onStep("${tripPrefix}RAW12 $lensLabel ${frameCount}× (ISO $chosenIso · ${formatShutter(chosenExpNs)})…")
            session.captureBurst(requests, object : CameraCaptureSession.CaptureCallback() {
                override fun onCaptureCompleted(s: CameraCaptureSession, r: CaptureRequest, res: TotalCaptureResult) {
                    val ts = res.get(CaptureResult.SENSOR_TIMESTAMP) ?: 0L
                    synchronized(burstResultsByTs) { burstResultsByTs[ts] = res }
                    updateRawMetadataFromResult(res)
                    resLatch.countDown()
                }
            }, bgHandler)

            burstLatch.await(burstTimeoutMs, TimeUnit.MILLISECONDS)
            resLatch.await(1500, TimeUnit.MILLISECONDS)

            val rotation = (sensorOrientation + deviceOrientationDeg) % 360
            val (ingestedFrames, dngSaved) = ingestBufferedRawFrames(sessionPtr, chars, saveDng, mode, rotation, onStep)

            if (ingestedFrames == 0) {
                throw IllegalStateException("Nessun frame RAW ricevuto, riprova")
            }

            // Calcola matrice colore esatta Camera WB -> Linear sRGB D65 da ForwardMatrix1/2!
            val wb = liveNeutralWb.copyOf()
            val ccm = computeCamToSrgbMatrix(chars, wb)
            val hdrStrength = when (mode) {
                CaptureMode.HDR5 -> 0.95f
                CaptureMode.NIGHT, CaptureMode.MOON -> 0.85f
                CaptureMode.HDR3 -> 0.72f
                else -> 0.35f
            }

            onStep("Fusione RAW 16-bit lineare + Demosaic C++ ($ingestedFrames frame)…")
            val rawBmp = Bitmap.createBitmap(rawSize.width, rawSize.height, Bitmap.Config.ARGB_8888)
            val usedFrames = RawHdrNative.processRawToBitmap(
                sessionPtr,
                wb,
                ccm,
                liveNoiseS,
                liveNoiseO,
                digitalGain,
                hdrStrength,
                detailStrength,
                colorProfile,
                chosenIso,
                rawBmp
            )
            if (usedFrames <= 0) {
                rawBmp.recycle()
                throw IllegalStateException("Errore sviluppo RAW C++")
            }

            val finalBmp = if (rotation != 0) {
                val m = Matrix().apply { postRotate(rotation.toFloat()) }
                val rot = Bitmap.createBitmap(rawBmp, 0, 0, rawBmp.width, rawBmp.height, m, true)
                rawBmp.recycle()
                rot
            } else rawBmp

            onStep("Salvataggio JPG Qualità 100% in Galleria…")
            val fl = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull()?.toString()
            val ap = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_APERTURES)?.firstOrNull()?.toString()
            val focal35 = if (isUltraWideActive) "14" else "23"
            val exifInfo = ShotExif(chosenIso, chosenExpNs, ap, fl, focal35)
            val uri = saveBitmapJpegMaxQuality(finalBmp, mode, chosenExpNs, chosenIso, exifInfo)
            val thumb = Bitmap.createScaledBitmap(finalBmp, 160, (160f * finalBmp.height / finalBmp.width).toInt().coerceAtLeast(120), true)
            finalBmp.recycle()

            val elapsed = (System.currentTimeMillis() - t0) / 1000.0
            val dngTag = if (dngSaved) " +DNG" else ""
            val tripIcon = if (tripodActive) "🔭 " else ""
            val summary = String.format(
                Locale.ITALY,
                "✓ %sRAW12 %s %s%s (%d/%d · ISO %d · %s) %.1fs",
                tripIcon, lensLabel, mode.label, dngTag, usedFrames, ingestedFrames, chosenIso, formatShutter(chosenExpNs), elapsed
            )
            return SavedPhotoResult(uri, thumb, summary)
        } finally {
            synchronized(pendingRawImages) {
                collectingRawBurst = false
                pendingRawImages.forEach { try { it.image.close() } catch (_: Exception) {} }
                pendingRawImages.clear()
            }
            rawBurstLatch = null
            RawHdrNative.releaseRawSession(sessionPtr)
        }
    }

    private fun invert3x3(m: FloatArray): FloatArray? {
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

    /**
     * CATENA COLORE ESATTA ADOBE DNG 1.4 (Cap. 6) + ANDROID AOSP DngCreator:
     * 1) Estrae CM1/2, FM1/2 e CC1/2 (SENSOR_CALIBRATION_TRANSFORM1/2) in ordine row-major garantito via copyElements().
     * 2) Risolve iterativamente (5 passaggi) il punto di bianco xy -> CCT (McCamy) da CameraNeutral e ColorMatrix1/2
     *    con interpolazione lineare in MIRED (1/T), mai estrapolata!
     * 3) Applica la formula esatta DNG 1.4 p.82:
     *      ReferenceNeutral = inv(CC) * CameraNeutral
     *      CameraToXYZ_D50  = FM * D * inv(CC)
     *      CameraWBToSrgb   = Bradford(XYZ_D50 -> Linear_sRGB_D65) * FM * (D * inv(CC) * inv(D_wb))
     * 4) Non nasconde bug con normalizzazioni silenziose: verifica che le somme di riga siano ~1.0 e le logga in ℹ HW!
     */
    private fun computeCamToSrgbMatrix(chars: CameraCharacteristics, wb: FloatArray): FloatArray {
        val identity = floatArrayOf(1f, 0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f)
        val fm1 = colorTransformToFloat9(chars.get(CameraCharacteristics.SENSOR_FORWARD_MATRIX1))
        val fm2 = colorTransformToFloat9(chars.get(CameraCharacteristics.SENSOR_FORWARD_MATRIX2))
        val cm1 = colorTransformToFloat9(chars.get(CameraCharacteristics.SENSOR_COLOR_TRANSFORM1))
        val cm2 = colorTransformToFloat9(chars.get(CameraCharacteristics.SENSOR_COLOR_TRANSFORM2))
        val cc1 = colorTransformToFloat9(chars.get(CameraCharacteristics.SENSOR_CALIBRATION_TRANSFORM1)) ?: identity
        val cc2 = colorTransformToFloat9(chars.get(CameraCharacteristics.SENSOR_CALIBRATION_TRANSFORM2)) ?: identity
        val ill1 = chars.get(CameraCharacteristics.SENSOR_REFERENCE_ILLUMINANT1) ?: CameraMetadata.SENSOR_REFERENCE_ILLUMINANT1_STANDARD_A
        val ill2 = chars.get(CameraCharacteristics.SENSOR_REFERENCE_ILLUMINANT2)?.toInt() ?: CameraMetadata.SENSOR_REFERENCE_ILLUMINANT1_D65

        // CCT esatte da specifica EXIF / DNG 1.4
        fun illuminantKelvin(ill: Int): Float = when (ill) {
            CameraMetadata.SENSOR_REFERENCE_ILLUMINANT1_STANDARD_A,
            CameraMetadata.SENSOR_REFERENCE_ILLUMINANT1_TUNGSTEN -> 2856f
            CameraMetadata.SENSOR_REFERENCE_ILLUMINANT1_ISO_STUDIO_TUNGSTEN -> 3200f
            // Fluorescenti: centro dell'intervallo CCT definito da EXIF
            CameraMetadata.SENSOR_REFERENCE_ILLUMINANT1_WHITE_FLUORESCENT -> 3450f        // 3200-3700
            CameraMetadata.SENSOR_REFERENCE_ILLUMINANT1_FLUORESCENT,
            CameraMetadata.SENSOR_REFERENCE_ILLUMINANT1_COOL_WHITE_FLUORESCENT -> 4200f   // 3900-4500
            CameraMetadata.SENSOR_REFERENCE_ILLUMINANT1_DAY_WHITE_FLUORESCENT -> 5000f    // 4600-5400
            CameraMetadata.SENSOR_REFERENCE_ILLUMINANT1_DAYLIGHT_FLUORESCENT -> 6400f     // 5700-7100
            CameraMetadata.SENSOR_REFERENCE_ILLUMINANT1_STANDARD_B -> 4874f
            CameraMetadata.SENSOR_REFERENCE_ILLUMINANT1_D50 -> 5003f
            CameraMetadata.SENSOR_REFERENCE_ILLUMINANT1_D55,
            CameraMetadata.SENSOR_REFERENCE_ILLUMINANT1_DAYLIGHT,
            CameraMetadata.SENSOR_REFERENCE_ILLUMINANT1_FINE_WEATHER,
            CameraMetadata.SENSOR_REFERENCE_ILLUMINANT1_FLASH -> 5503f
            CameraMetadata.SENSOR_REFERENCE_ILLUMINANT1_D65,
            CameraMetadata.SENSOR_REFERENCE_ILLUMINANT1_CLOUDY_WEATHER -> 6504f
            CameraMetadata.SENSOR_REFERENCE_ILLUMINANT1_STANDARD_C -> 6774f
            CameraMetadata.SENSOR_REFERENCE_ILLUMINANT1_D75,
            CameraMetadata.SENSOR_REFERENCE_ILLUMINANT1_SHADE -> 7504f
            else -> 5003f
        }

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

        fun interpMat(m1: FloatArray, m2: FloatArray, w1: Float): FloatArray =
            FloatArray(9) { i -> m1[i] * w1 + m2[i] * (1f - w1) }

        // Adattamento cromatico lineare di Bradford: bianco sorgente (XYZ, Y=1) -> D50 (xy 0.3457, 0.3585)
        fun bradfordToD50(srcWhite: FloatArray): FloatArray {
            val ma = floatArrayOf(
                 0.8951f,  0.2664f, -0.1614f,
                -0.7502f,  1.7135f,  0.0367f,
                 0.0389f, -0.0685f,  1.0296f
            )
            val maInv = invert3x3(ma) ?: return identity
            val d50 = floatArrayOf(0.96429f, 1f, 0.82510f)
            val s = mulMatVec(ma, srcWhite)
            val d = mulMatVec(ma, d50)
            if (abs(s[0]) < 1e-6f || abs(s[1]) < 1e-6f || abs(s[2]) < 1e-6f) return identity
            val k = floatArrayOf(d[0] / s[0], 0f, 0f, 0f, d[1] / s[1], 0f, 0f, 0f, d[2] / s[2])
            return mul3x3(maInv, mul3x3(k, ma))
        }

        val t1 = illuminantKelvin(ill1)
        val t2 = illuminantKelvin(ill2)
        val invT1 = 1.0f / t1
        val invT2 = 1.0f / t2
        val camNeutral = liveNeutralPoint.copyOf()

        // Risoluzione iterativa DNG 1.4: CameraNeutral -> XYZ -> xy -> McCamy CCT -> peso mired w1 in [0..1]
        var cct = 5003f
        var w1 = 0.5f
        if (cm1 != null && cm2 != null && abs(invT1 - invT2) > 1e-6f) {
            // Iterazione fino a convergenza (DNG 1.4 p.81: "Iterate until the xy values converge").
            // Di norma 3-5 passaggi; con luci estreme e CM1/CM2 molto diverse ne servono fino a ~30.
            for (iter in 0 until 50) {
                val prevCct = cct
                w1 = ((1.0f / cct - invT2) / (invT1 - invT2)).coerceIn(0f, 1f)
                val cm = interpMat(cm1, cm2, w1)
                val cc = interpMat(cc1, cc2, w1)
                val xyzToCam = mul3x3(cc, cm)
                val camToXyz = invert3x3(xyzToCam) ?: break
                val xyz = mulMatVec(camToXyz, camNeutral)
                val sum = (xyz[0] + xyz[1] + xyz[2]).coerceAtLeast(1e-5f)
                val x = xyz[0] / sum
                val y = xyz[1] / sum
                val denom = (0.1858f - y).let { if (abs(it) < 1e-4f) 1e-4f else it }
                val n = (x - 0.3320f) / denom
                cct = (449f * n * n * n + 3525f * n * n + 6823.3f * n + 5520.33f).coerceIn(1800f, 14000f)
                if (abs(cct - prevCct) < 0.5f) break
            }
            w1 = ((1.0f / cct - invT2) / (invT1 - invT2)).coerceIn(0f, 1f)
        } else {
            // Fallback se manca una delle due CM: usa stima mired dal rapporto WB
            val ratio = (wb[2] / wb[0].coerceAtLeast(0.1f)).coerceIn(0.6f, 2.6f)
            cct = (2856f + ((2.1f - ratio) / (2.1f - 0.85f)).coerceIn(0f, 1f) * (6504f - 2856f))
            w1 = if (abs(invT1 - invT2) > 1e-6f) ((1.0f / cct - invT2) / (invT1 - invT2)).coerceIn(0f, 1f) else 0.5f
        }

        val cc = interpMat(cc1, cc2, w1)
        val invCc = invert3x3(cc) ?: identity
        val ccIsIdentity = (0..8).all { i -> abs(cc[i] - identity[i]) < 1e-3f }

        // Matrice standard Bradford XYZ D50 -> Linear sRGB D65
        val xyzD50ToSrgb = floatArrayOf(
             3.1338561f, -1.6168667f, -0.4906146f,
            -0.9787684f,  1.9161415f,  0.0334540f,
             0.0719453f, -0.2289914f,  1.4052427f
        )

        // Livello 1 (Esatto DNG 1.4 p.82): FM * D * inv(CC)
        val fm: FloatArray? = when {
            fm1 != null && fm2 != null -> interpMat(fm1, fm2, w1)
            fm1 != null -> fm1
            fm2 != null -> fm2
            else -> null
        }
        if (fm != null) {
            val fmToSrgb = mul3x3(xyzD50ToSrgb, fm)
            // Se CC != identità, incorpora D * inv(CC) * inv(D_wb) così il C++ riceve già la catena esatta!
            val finalMat = if (ccIsIdentity) {
                fmToSrgb
            } else {
                val refNeutral = mulMatVec(invCc, camNeutral)
                val dG = refNeutral[1].coerceAtLeast(1e-4f)
                val d = floatArrayOf(
                    (dG / refNeutral[0].coerceAtLeast(1e-4f)), 0f, 0f,
                    0f, 1f, 0f,
                    0f, 0f, (dG / refNeutral[2].coerceAtLeast(1e-4f))
                )
                val invWb = floatArrayOf(
                    1f / wb[0].coerceAtLeast(0.1f), 0f, 0f,
                    0f, 1f / wb[1].coerceAtLeast(0.1f), 0f,
                    0f, 0f, 1f / wb[2].coerceAtLeast(0.1f)
                )
                mul3x3(fmToSrgb, mul3x3(d, mul3x3(invCc, invWb)))
            }
            val rs0 = finalMat[0] + finalMat[1] + finalMat[2]
            val rs1 = finalMat[3] + finalMat[4] + finalMat[5]
            val rs2 = finalMat[6] + finalMat[7] + finalMat[8]
            lastCcmDiag = String.format(Locale.US, "FM(CCT=%.0fK w1=%.2f CC=%s) rowSum=[%.3f,%.3f,%.3f]",
                cct, w1, if (ccIsIdentity) "I" else "custom", rs0, rs1, rs2)
            // Controllo di sicurezza solo se fuori tolleranza (non maschera errori piccoli!)
            if (rs0 in 0.85f..1.15f && rs1 in 0.85f..1.15f && rs2 in 0.85f..1.15f) {
                return finalMat
            }
            // Se rowSum sballato (es. sensore non standard), normalizza per sicurezza
            val safe = finalMat.copyOf()
            for (r in 0..2) {
                val rs = safe[r * 3] + safe[r * 3 + 1] + safe[r * 3 + 2]
                if (abs(rs) > 0.1f) { safe[r * 3] /= rs; safe[r * 3 + 1] /= rs; safe[r * 3 + 2] /= rs }
            }
            return safe
        }

        // Livello 2: Inversa esatta di CC * ColorMatrix1/2
        val cm: FloatArray? = when {
            cm1 != null && cm2 != null -> interpMat(cm1, cm2, w1)
            cm1 != null -> cm1
            cm2 != null -> cm2
            else -> null
        }
        val camToXyz = cm?.let { invert3x3(mul3x3(cc, it)) }
        if (camToXyz != null) {
            // DNG 1.4 p.81 (senza ForwardMatrix): CameraToXYZ_D50 = CA(bianco scena -> D50) * inv(CC * CM),
            // con CA = adattamento lineare di Bradford. Il bianco della scena e' inv(CC*CM) * CameraNeutral.
            val sceneWhite = mulMatVec(camToXyz, camNeutral)
            val ca = if (sceneWhite[1] > 1e-6f) {
                val w = floatArrayOf(sceneWhite[0] / sceneWhite[1], 1f, sceneWhite[2] / sceneWhite[1])
                bradfordToD50(w)
            } else identity
            val unWb = FloatArray(9)
            for (r in 0..2) {
                unWb[r * 3 + 0] = camToXyz[r * 3 + 0] / wb[0].coerceAtLeast(0.1f)
                unWb[r * 3 + 1] = camToXyz[r * 3 + 1] / wb[1].coerceAtLeast(0.1f)
                unWb[r * 3 + 2] = camToXyz[r * 3 + 2] / wb[2].coerceAtLeast(0.1f)
            }
            val mat = mul3x3(xyzD50ToSrgb, mul3x3(ca, unWb))
            // Dopo CA le somme di riga sono gia' uguali tra loro: si corregge solo la scala
            // (esposizione), con un unico fattore, senza alterare il bilanciamento tra le righe.
            val rs0 = mat[0] + mat[1] + mat[2]
            val rs1 = mat[3] + mat[4] + mat[5]
            val rs2 = mat[6] + mat[7] + mat[8]
            val meanRs = (rs0 + rs1 + rs2) / 3f
            if (abs(meanRs) > 0.1f) for (i in 0..8) mat[i] /= meanRs
            lastCcmDiag = String.format(Locale.US, "Bradford*inv(CC*CM) CCT=%.0fK rowSum=[%.3f,%.3f,%.3f]",
                cct, rs0 / meanRs, rs1 / meanRs, rs2 / meanRs)
            return mat
        }

        // Livello 3: Matrice live ISP COLOR_CORRECTION_TRANSFORM oppure matrice CMOS calibrata
        liveColorTransform?.let {
            lastCcmDiag = "LiveISP_CCT"
            return it.copyOf()
        }
        lastCcmDiag = "FallbackCMOS"
        return floatArrayOf(
             1.72f, -0.58f, -0.14f,
            -0.22f,  1.48f, -0.26f,
            -0.05f, -0.44f,  1.49f
        )
    }

    private fun colorTransformToFloat9(cst: ColorSpaceTransform?): FloatArray? {
        if (cst == null) return null
        // copyElements() garantisce ordine row-major esatto secondo la documentazione Android!
        val arr = arrayOfNulls<Rational>(9)
        cst.copyElements(arr, 0)
        return FloatArray(9) { i -> arr[i]?.toFloat() ?: 0f }
    }

    private fun saveDngFile(
        chars: CameraCharacteristics,
        result: TotalCaptureResult,
        rawImage: Image,
        mode: CaptureMode,
        rotationDeg: Int
    ): Boolean {
        return try {
            val ts = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
            val name = "DISINT_${mode.name}_${ts}.dng"
            val values = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, name)
                put(MediaStore.Images.Media.MIME_TYPE, "image/x-adobe-dng")
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    put(MediaStore.Images.Media.RELATIVE_PATH, "${Environment.DIRECTORY_DCIM}/DisintCamera")
                    put(MediaStore.Images.Media.IS_PENDING, 1)
                }
            }
            val resolver = context.contentResolver
            val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values) ?: return false
            val exifOrient = when (rotationDeg) {
                90 -> ExifInterface.ORIENTATION_ROTATE_90
                180 -> ExifInterface.ORIENTATION_ROTATE_180
                270 -> ExifInterface.ORIENTATION_ROTATE_270
                else -> ExifInterface.ORIENTATION_NORMAL
            }
            DngCreator(chars, result).use { creator ->
                creator.setOrientation(exifOrient)
                getLastKnownLocationSafe()?.let { loc -> creator.setLocation(loc) }
                resolver.openOutputStream(uri)?.use { out ->
                    creator.writeImage(out, rawImage)
                }
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                resolver.update(uri, ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) }, null, null)
            }
            true
        } catch (_: Exception) {
            false
        }
    }

    @RequiresApi(Build.VERSION_CODES.S)
    private fun captureViaSamsungAutoExtension(
        device: CameraDevice,
        jpegRotation: Int,
        extLabel: String,
        onStep: (String) -> Unit
    ): ByteArray? {
        val st = textureView.surfaceTexture ?: return null
        val extSize = extAutoJpegSize ?: return null
        val extPrev = extAutoPrevSize ?: return null

        onStep("$extLabel: avvio AI Samsung…")
        try { captureSession?.close() } catch (_: Exception) {}
        captureSession = null

        var extSession: CameraExtensionSession? = null
        var extReader: ImageReader? = null
        var extPrevSurf: Surface? = null
        var resultBytes: ByteArray? = null

        try {
            val imgLatch = CountDownLatch(1)
            extReader = ImageReader.newInstance(extSize.width, extSize.height, ImageFormat.JPEG, 2).apply {
                setOnImageAvailableListener({ r ->
                    val img = try { r.acquireLatestImage() } catch (_: Exception) { null } ?: return@setOnImageAvailableListener
                    try {
                        val buf = img.planes[0].buffer
                        val arr = ByteArray(buf.remaining())
                        buf.get(arr)
                        resultBytes = arr
                        imgLatch.countDown()
                    } finally {
                        img.close()
                    }
                }, bgHandler)
            }

            st.setDefaultBufferSize(extPrev.width, extPrev.height)
            extPrevSurf = Surface(st)

            val cfgLatch = CountDownLatch(1)
            val exec = Executor { r -> bgHandler?.post(r) }
            val cfg = ExtensionSessionConfiguration(
                CameraExtensionCharacteristics.EXTENSION_AUTOMATIC,
                listOf(OutputConfiguration(extPrevSurf), OutputConfiguration(extReader.surface)),
                exec,
                object : CameraExtensionSession.StateCallback() {
                    override fun onConfigured(session: CameraExtensionSession) {
                        extSession = session
                        cfgLatch.countDown()
                    }
                    override fun onConfigureFailed(session: CameraExtensionSession) {
                        extSession = null
                        cfgLatch.countDown()
                    }
                }
            )
            device.createExtensionSession(cfg)
            cfgLatch.await(3000, TimeUnit.MILLISECONDS)

            val sess = extSession ?: return null
            val zVal = hardwareZoomRatio()
            val evSteps = (evBias / evStep).roundToInt().coerceIn(evRange.lower, evRange.upper)

            val afLockedNow = isTapFocusLocked() && activeFocusRegion != null
            val prevReq = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                addTarget(extPrevSurf)
                if (extAutoSupportsZoom && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    set(CaptureRequest.CONTROL_ZOOM_RATIO, zVal)
                }
                if (extAutoSupportsEv) {
                    set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, evSteps)
                }
                if (extAutoSupportsAf && afLockedNow) {
                    set(CaptureRequest.CONTROL_AF_REGIONS, activeFocusRegion)
                    set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_AUTO)
                }
            }.build()
            sess.setRepeatingRequest(prevReq, exec, object : CameraExtensionSession.ExtensionCaptureCallback() {})
            Thread.sleep(260L)

            val stillReq = device.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                addTarget(extReader.surface)
                if (extAutoSupportsZoom && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    set(CaptureRequest.CONTROL_ZOOM_RATIO, zVal)
                }
                if (extAutoSupportsEv) {
                    set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, evSteps)
                }
                if (extAutoSupportsAf && afLockedNow) {
                    set(CaptureRequest.CONTROL_AF_REGIONS, activeFocusRegion)
                    set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_AUTO)
                }
                set(CaptureRequest.JPEG_QUALITY, 100.toByte())
                set(CaptureRequest.JPEG_ORIENTATION, jpegRotation)
            }.build()

            onStep("$extLabel: scatto multi-frame…")
            sess.capture(stillReq, exec, object : CameraExtensionSession.ExtensionCaptureCallback() {
                override fun onCaptureProcessStarted(s: CameraExtensionSession, r: CaptureRequest) {
                    onStep("$extLabel: elaborazione NPU…")
                }
                override fun onCaptureFailed(s: CameraExtensionSession, r: CaptureRequest) {
                    imgLatch.countDown()
                }
            })
            imgLatch.await(10000, TimeUnit.MILLISECONDS)
        } catch (_: Exception) {
            resultBytes = null
        } finally {
            try { extSession?.close() } catch (_: Exception) {}
            try { extReader?.close() } catch (_: Exception) {}
            try { extPrevSurf?.release() } catch (_: Exception) {}

            val restoreLatch = CountDownLatch(1)
            createRegularPreviewSession(includeRaw = supportsRawSensor) { restoreLatch.countDown() }
            restoreLatch.await(2500, TimeUnit.MILLISECONDS)
        }
        return resultBytes
    }

    private fun captureSingleStillJpeg(device: CameraDevice, jpegRotation: Int): Triple<ByteArray, Long, Int>? {
        val session = captureSession ?: return null
        val jr = jpegReader ?: return null

        val req = device.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
            addTarget(jr.surface)
            set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
            set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
            set(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_AUTO)
            if (isTapFocusLocked()) {
                val lockedDist = lastFocusDistance
                if (supportsManualFocus && lockedDist >= 0f) {
                    set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_OFF)
                    set(CaptureRequest.LENS_FOCUS_DISTANCE, lockedDist)
                } else {
                    activeFocusRegion?.let { set(CaptureRequest.CONTROL_AF_REGIONS, it) }
                    set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_AUTO)
                    set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_IDLE)
                }
            } else {
                set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
            }
            lowIsoFpsRange?.let { set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, it) }
            val steps = (evBias / evStep).roundToInt().coerceIn(evRange.lower, evRange.upper)
            set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, steps)
            set(CaptureRequest.CONTROL_AE_LOCK, aeLocked)
            set(CaptureRequest.CONTROL_AWB_LOCK, aeLocked)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                set(CaptureRequest.CONTROL_ZOOM_RATIO, hardwareZoomRatio())
            }
            if (supportsOis) {
                set(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE, CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON)
            }
            set(CaptureRequest.JPEG_QUALITY, 100.toByte())
            set(CaptureRequest.JPEG_ORIENTATION, jpegRotation)
        }.build()

        pendingJpegBytes = null
        val latch = CountDownLatch(1)
        jpegLatch = latch
        var shotExp = lastExposureNs
        var shotIso = lastIso

        session.capture(req, object : CameraCaptureSession.CaptureCallback() {
            override fun onCaptureCompleted(s: CameraCaptureSession, r: CaptureRequest, res: TotalCaptureResult) {
                res.get(CaptureResult.SENSOR_EXPOSURE_TIME)?.let { if (it > 0) shotExp = it }
                res.get(CaptureResult.SENSOR_SENSITIVITY)?.let { if (it > 0) shotIso = it }
            }
        }, bgHandler)

        latch.await(4500, TimeUnit.MILLISECONDS)
        jpegLatch = null
        val bytes = pendingJpegBytes ?: return null
        return Triple(bytes, shotExp, shotIso)
    }

    private fun finalizeSingleJpeg(
        rawJpeg: ByteArray,
        mode: CaptureMode,
        engineLabel: String,
        detailStrength: Float,
        colorProfile: Int,
        fallbackExpNs: Long,
        fallbackIso: Int,
        t0: Long,
        onStep: (String) -> Unit
    ): SavedPhotoResult {
        val realExif = extractExifSummary(rawJpeg, fallbackExpNs, fallbackIso)
        val realIso = realExif.iso
        val realExpNs = realExif.expNs
        val shutterStr = formatShutter(realExpNs)
        val needsFinishing = colorProfile != 0 || detailStrength > 0.25f

        if (!needsFinishing) {
            onStep("Salvataggio JPG 100% originale in Galleria…")
            val ts = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
            val uri = saveRawJpegBytes(rawJpeg, "DISINT_${mode.name}_${ts}.jpg", mode, realExpNs, realIso, realExif)
            val thumb = decodeSmallThumb(rawJpeg)
            val elapsed = (System.currentTimeMillis() - t0) / 1000.0
            return SavedPhotoResult(uri, thumb, String.format(Locale.ITALY, "✓ %s · ISO %d · %s (%.1fs)", engineLabel, realIso, shutterStr, elapsed))
        }

        onStep("Rifinitura colore/nitidezza JPG 100%…")
        val bmp = decodeUprightBitmap(rawJpeg) ?: throw IllegalStateException("Errore lettura JPEG")
        val sessionPtr = HdrNative.createSession(bmp.width, bmp.height)
        try {
            HdrNative.addBitmapFrame(sessionPtr, bmp)
            val outBmp = Bitmap.createBitmap(bmp.width, bmp.height, Bitmap.Config.ARGB_8888)
            bmp.recycle()

            val subtleDetail = ((detailStrength - 0.15f).coerceAtLeast(0f)) * 0.50f
            HdrNative.processToBitmap(sessionPtr, HdrNative.MODE_PRO_SINGLE, subtleDetail, colorProfile, realIso, outBmp)

            onStep("Salvataggio JPG Qualità 100% in Galleria…")
            val uri = saveBitmapJpegMaxQuality(outBmp, mode, realExpNs, realIso, realExif)
            val thumb = Bitmap.createScaledBitmap(outBmp, 160, (160f * outBmp.height / outBmp.width).toInt().coerceAtLeast(120), true)
            outBmp.recycle()

            val elapsed = (System.currentTimeMillis() - t0) / 1000.0
            return SavedPhotoResult(uri, thumb, String.format(Locale.ITALY, "✓ %s · ISO %d · %s (%.1fs)", engineLabel, realIso, shutterStr, elapsed))
        } finally {
            HdrNative.releaseSession(sessionPtr)
        }
    }

    private data class ShotExif(
        val iso: Int,
        val expNs: Long,
        val fNumber: String?,
        val focalLength: String?,
        val focal35: String?
    )

    private fun extractExifSummary(jpegBytes: ByteArray, fallbackExpNs: Long, fallbackIso: Int): ShotExif {
        return try {
            val ex = ExifInterface(ByteArrayInputStream(jpegBytes))
            val iso = ex.getAttribute(ExifInterface.TAG_PHOTOGRAPHIC_SENSITIVITY)?.toIntOrNull()
                ?: ex.getAttribute("ISOSpeedRatings")?.toIntOrNull()
                ?: fallbackIso
            val expSec = ex.getAttribute(ExifInterface.TAG_EXPOSURE_TIME)?.toDoubleOrNull()
            val expNs = if (expSec != null && expSec > 0.0) (expSec * 1_000_000_000.0).toLong() else fallbackExpNs
            ShotExif(
                iso = iso,
                expNs = expNs,
                fNumber = ex.getAttribute(ExifInterface.TAG_F_NUMBER),
                focalLength = ex.getAttribute(ExifInterface.TAG_FOCAL_LENGTH),
                focal35 = ex.getAttribute(ExifInterface.TAG_FOCAL_LENGTH_IN_35MM_FILM)
            )
        } catch (_: Exception) {
            ShotExif(fallbackIso, fallbackExpNs, null, null, null)
        }
    }

    private fun decodeUprightBitmap(jpegBytes: ByteArray): Bitmap? {
        val opts = BitmapFactory.Options().apply { inPreferredConfig = Bitmap.Config.ARGB_8888 }
        val bmp = BitmapFactory.decodeByteArray(jpegBytes, 0, jpegBytes.size, opts) ?: return null
        val exifRot = try {
            val exif = ExifInterface(ByteArrayInputStream(jpegBytes))
            when (exif.getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)) {
                ExifInterface.ORIENTATION_ROTATE_90 -> 90
                ExifInterface.ORIENTATION_ROTATE_180 -> 180
                ExifInterface.ORIENTATION_ROTATE_270 -> 270
                else -> 0
            }
        } catch (_: Exception) { 0 }

        if (exifRot == 0) return bmp
        val m = Matrix().apply { postRotate(exifRot.toFloat()) }
        val rotated = Bitmap.createBitmap(bmp, 0, 0, bmp.width, bmp.height, m, true)
        bmp.recycle()
        return rotated
    }

    private fun decodeSmallThumb(jpegBytes: ByteArray): Bitmap {
        val opts = BitmapFactory.Options().apply { inSampleSize = 16 }
        val raw = BitmapFactory.decodeByteArray(jpegBytes, 0, jpegBytes.size, opts)
            ?: return Bitmap.createBitmap(120, 120, Bitmap.Config.ARGB_8888)
        val exifRot = try {
            val exif = ExifInterface(ByteArrayInputStream(jpegBytes))
            when (exif.getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)) {
                ExifInterface.ORIENTATION_ROTATE_90 -> 90
                ExifInterface.ORIENTATION_ROTATE_180 -> 180
                ExifInterface.ORIENTATION_ROTATE_270 -> 270
                else -> 0
            }
        } catch (_: Exception) { 0 }
        if (exifRot == 0) return raw
        val m = Matrix().apply { postRotate(exifRot.toFloat()) }
        val rot = Bitmap.createBitmap(raw, 0, 0, raw.width, raw.height, m, true)
        raw.recycle()
        return rot
    }

    private fun saveRawJpegBytes(
        bytes: ByteArray,
        fileName: String,
        mode: CaptureMode,
        expNs: Long,
        iso: Int,
        preservedExif: ShotExif? = null
    ): Uri {
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, fileName)
            put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                put(MediaStore.Images.Media.RELATIVE_PATH, "${Environment.DIRECTORY_DCIM}/DisintCamera")
                put(MediaStore.Images.Media.IS_PENDING, 1)
            }
        }
        val resolver = context.contentResolver
        val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
            ?: throw IllegalStateException("Impossibile creare file in Galleria")

        resolver.openOutputStream(uri)?.use { out ->
            out.write(bytes)
            out.flush()
        }
        try {
            resolver.openFileDescriptor(uri, "rw")?.use { pfd ->
                val exif = ExifInterface(pfd.fileDescriptor)
                exif.setAttribute(ExifInterface.TAG_MAKE, Build.MANUFACTURER)
                exif.setAttribute(ExifInterface.TAG_MODEL, Build.MODEL)
                exif.setAttribute(ExifInterface.TAG_SOFTWARE, "Disint Camera v3.5 DNG1.4 ${mode.label}")
                if (exif.getAttribute(ExifInterface.TAG_PHOTOGRAPHIC_SENSITIVITY).isNullOrEmpty()) {
                    exif.setAttribute(ExifInterface.TAG_PHOTOGRAPHIC_SENSITIVITY, iso.toString())
                }
                if (exif.getAttribute(ExifInterface.TAG_EXPOSURE_TIME).isNullOrEmpty()) {
                    exif.setAttribute(ExifInterface.TAG_EXPOSURE_TIME, (expNs / 1_000_000_000.0).toString())
                }
                preservedExif?.fNumber?.let { if (exif.getAttribute(ExifInterface.TAG_F_NUMBER).isNullOrEmpty()) exif.setAttribute(ExifInterface.TAG_F_NUMBER, it) }
                preservedExif?.focalLength?.let { if (exif.getAttribute(ExifInterface.TAG_FOCAL_LENGTH).isNullOrEmpty()) exif.setAttribute(ExifInterface.TAG_FOCAL_LENGTH, it) }
                preservedExif?.focal35?.let { if (exif.getAttribute(ExifInterface.TAG_FOCAL_LENGTH_IN_35MM_FILM).isNullOrEmpty()) exif.setAttribute(ExifInterface.TAG_FOCAL_LENGTH_IN_35MM_FILM, it) }
                getLastKnownLocationSafe()?.let { loc -> exif.setGpsInfo(loc) }
                exif.saveAttributes()
            }
        } catch (_: Exception) {}

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            resolver.update(uri, ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) }, null, null)
        }
        return uri
    }

    private fun saveBitmapJpegMaxQuality(
        bmp: Bitmap,
        mode: CaptureMode,
        expNs: Long,
        iso: Int,
        preservedExif: ShotExif? = null
    ): Uri {
        val ts = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val name = "DISINT_${mode.name}_${ts}.jpg"
        val jpegBytes = ByteArrayOutputStream(5 * 1024 * 1024).apply {
            bmp.compress(Bitmap.CompressFormat.JPEG, 100, this)
        }.toByteArray()
        return saveRawJpegBytes(jpegBytes, name, mode, expNs, iso, preservedExif)
    }

    fun closeCamera() {
        releaseFocusRunnable?.let { bgHandler?.removeCallbacks(it) }
        releaseFocusRunnable = null
        focusHoldUntilMs = 0L
        activeFocusRegion = null
        try { captureSession?.close() } catch (_: Exception) {}
        captureSession = null
        try { cameraDevice?.close() } catch (_: Exception) {}
        cameraDevice = null
        try { jpegReader?.close() } catch (_: Exception) {}
        jpegReader = null
        try { rawReader?.close() } catch (_: Exception) {}
        rawReader = null
        try { previewSurface?.release() } catch (_: Exception) {}
        previewSurface = null
        rawSurfaceBound = false
    }

    private fun formatShutter(ns: Long): String {
        if (ns <= 0) return "AUTO"
        val sec = ns / 1_000_000_000.0
        return if (sec >= 0.5) String.format(Locale.US, "%.1fs", sec)
        else "1/${(1.0 / sec).roundToInt().coerceAtLeast(1)}s"
    }
}

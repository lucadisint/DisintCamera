package it.disint.camera

import android.annotation.SuppressLint
import android.content.ContentValues
import android.content.Context
import android.graphics.*
import android.hardware.camera2.*
import android.hardware.camera2.params.ExtensionSessionConfiguration
import android.hardware.camera2.params.MeteringRectangle
import android.hardware.camera2.params.OutputConfiguration
import android.media.ImageReader
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.Handler
import android.os.HandlerThread
import android.provider.MediaStore
import android.util.Range
import android.util.Size
import android.view.Surface
import android.view.TextureView
import androidx.annotation.RequiresApi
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
import kotlin.math.roundToInt

enum class CaptureMode(val label: String, val desc: String) {
    HDR3("HDR 3", "Bracketing 3 scatti (-1.7 / 0 / +1.7 EV)"),
    HDR5("HDR 5", "Bracketing 5 scatti (-2 / -1 / 0 / +1 / +2 EV)"),
    NIGHT("NOTTE", "Samsung Night AI / Low-Light Pro"),
    PRO("PRO", "Full-ISP Max-JPG 100% (0.6×–10× Ottico)")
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
    private var characteristics: CameraCharacteristics? = null
    private var cameraDevice: CameraDevice? = null
    private var captureSession: CameraCaptureSession? = null
    private var previewBuilder: CaptureRequest.Builder? = null
    private var previewSurface: Surface? = null
    private var jpegReader: ImageReader? = null

    private var captureSize: Size = Size(4000, 3000)
    private var previewSize: Size = Size(1440, 1080)
    private var sensorOrientation: Int = 90

    // Range hardware e Samsung Camera2 Extensions (API 31+)
    private var evRange: Range<Int> = Range(-20, 20)
    private var evStep: Float = 0.1f
    private var zoomRange: Range<Float> = Range(0.6f, 10.0f)
    private var lowIsoFpsRange: Range<Int>? = null
    private var supportsOis: Boolean = false
    private var activeArray: Rect = Rect(0, 0, 4000, 3000)

    var supportsExtHdr: Boolean = false
        private set
    var supportsExtNight: Boolean = false
        private set
    var supportsExtAuto: Boolean = false
        private set
    private var extHdrSupportsZoom: Boolean = false
    private var extNightSupportsZoom: Boolean = false
    private var extAutoSupportsZoom: Boolean = false
    private var supportsExposureTimePriority: Boolean = false
    private var expTimeRange: Range<Long> = Range(100_000L, 1_000_000_000L)
    private var extHdrJpegSize: Size? = null
    private var extNightJpegSize: Size? = null
    private var extAutoJpegSize: Size? = null
    private var extHdrPrevSize: Size? = null
    private var extNightPrevSize: Size? = null
    private var extAutoPrevSize: Size? = null

    // Stato live aggiornato dal preview e dal giroscopio
    @Volatile var currentZoom: Float = 1.0f
    @Volatile var evBias: Float = 0.0f
    @Volatile var aeLocked: Boolean = false
    @Volatile var currentGyroRadSec: Float = 0f
    @Volatile var lastExposureNs: Long = 10_000_000L
        private set
    @Volatile var lastIso: Int = 100
        private set
    @Volatile var activePhysicalId: String = ""
        private set
    @Volatile private var lastAeState: Int = CaptureResult.CONTROL_AE_STATE_INACTIVE
    @Volatile private var previewFrameCounter: Long = 0L
    @Volatile private var isCapturing: Boolean = false

    // Ricezione sincrona JPEG durante lo scatto standard/bracket
    @Volatile private var pendingJpegBytes: ByteArray? = null
    @Volatile private var jpegLatch: CountDownLatch? = null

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
        return candidates.filter { it >= zoomRange.lower - 0.05f && it <= zoomRange.upper + 0.05f }
            .ifEmpty { listOf(1.0f) }
    }

    fun selectZoom(z: Float) {
        currentZoom = z.coerceIn(zoomRange.lower, zoomRange.upper)
        updatePreviewRequest()
    }

    @SuppressLint("MissingPermission")
    fun openCamera() {
        startBackground()
        val chosenId = pickBestBackCamera() ?: return
        cameraId = chosenId
        val chars = cameraManager.getCameraCharacteristics(chosenId)
        characteristics = chars
        sensorOrientation = chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
        activeArray = chars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE) ?: Rect(0, 0, 4000, 3000)

        chars.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE)?.let { evRange = it }
        chars.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP)?.let { evStep = it.toFloat() }
        chars.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)?.let { expTimeRange = it }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            chars.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE)?.let { zoomRange = it }
        }
        // Android 16 (API 36): verifica supporto CONTROL_AE_PRIORITY_MODE_SENSOR_EXPOSURE_TIME_PRIORITY
        supportsExposureTimePriority = false
        if (Build.VERSION.SDK_INT >= 36) {
            try {
                val pModes = chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_PRIORITY_MODES) ?: IntArray(0)
                supportsExposureTimePriority = pModes.contains(CameraMetadata.CONTROL_AE_PRIORITY_MODE_SENSOR_EXPOSURE_TIME_PRIORITY)
            } catch (_: Exception) {}
        }

        // Sceglie un range FPS con minimo basso (es. [10, 30] o [15, 30]): evita che il preview forzi
        // 60fps e faccia schizzare gli ISO a 3000+ in interni ben illuminati!
        val fpsRanges = chars.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
        lowIsoFpsRange = fpsRanges
            ?.filter { it.upper == 30 }
            ?.minByOrNull { it.lower }
            ?: fpsRanges?.minByOrNull { it.lower }

        val oisModes = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION) ?: IntArray(0)
        supportsOis = oisModes.contains(CameraCharacteristics.LENS_OPTICAL_STABILIZATION_MODE_ON)

        val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        if (map != null) {
            // Massima risoluzione 4:3 JPEG (12 MP nativi su S23 Ultra con pieno ISP multi-frame hardware!)
            val jpegSizes = map.getOutputSizes(ImageFormat.JPEG)?.toList() ?: emptyList()
            captureSize = pickBest43Size(jpegSizes, maxPixels = 16_000_000) ?: Size(4000, 3000)

            val prevSizes = map.getOutputSizes(SurfaceTexture::class.java)?.toList() ?: emptyList()
            previewSize = pickBest43Size(prevSizes, maxWidth = 1920) ?: Size(1440, 1080)
        }

        // Verifica supporto Samsung Camera2 Extensions ufficiali (EXTENSION_NIGHT e EXTENSION_HDR)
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

        try {
            cameraManager.openCamera(cameraId, object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {
                    cameraDevice = camera
                    createRegularPreviewSession()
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

    private fun detectSamsungExtensions(id: String) {
        supportsExtHdr = false
        supportsExtNight = false
        supportsExtAuto = false
        extHdrSupportsZoom = false
        extNightSupportsZoom = false
        extAutoSupportsZoom = false
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) return
        try {
            val extChars = cameraManager.getCameraExtensionCharacteristics(id)
            val exts = extChars.supportedExtensions
            fun hasZoomKey(extMode: Int): Boolean {
                if (Build.VERSION.SDK_INT < Build.VERSION_CODES.TIRAMISU) return false
                return try {
                    extChars.getAvailableCaptureRequestKeys(extMode).contains(CaptureRequest.CONTROL_ZOOM_RATIO)
                } catch (_: Exception) { false }
            }
            if (exts.contains(CameraExtensionCharacteristics.EXTENSION_HDR)) {
                val jSizes = extChars.getExtensionSupportedSizes(CameraExtensionCharacteristics.EXTENSION_HDR, ImageFormat.JPEG)
                val pSizes = extChars.getExtensionSupportedSizes(CameraExtensionCharacteristics.EXTENSION_HDR, SurfaceTexture::class.java)
                extHdrJpegSize = pickBest43Size(jSizes, maxPixels = 16_000_000) ?: jSizes.maxByOrNull { it.width * it.height }
                extHdrPrevSize = pickBest43Size(pSizes, maxWidth = 1920) ?: previewSize
                supportsExtHdr = extHdrJpegSize != null
                extHdrSupportsZoom = hasZoomKey(CameraExtensionCharacteristics.EXTENSION_HDR)
            }
            if (exts.contains(CameraExtensionCharacteristics.EXTENSION_NIGHT)) {
                val jSizes = extChars.getExtensionSupportedSizes(CameraExtensionCharacteristics.EXTENSION_NIGHT, ImageFormat.JPEG)
                val pSizes = extChars.getExtensionSupportedSizes(CameraExtensionCharacteristics.EXTENSION_NIGHT, SurfaceTexture::class.java)
                extNightJpegSize = pickBest43Size(jSizes, maxPixels = 16_000_000) ?: jSizes.maxByOrNull { it.width * it.height }
                extNightPrevSize = pickBest43Size(pSizes, maxWidth = 1920) ?: previewSize
                supportsExtNight = extNightJpegSize != null
                extNightSupportsZoom = hasZoomKey(CameraExtensionCharacteristics.EXTENSION_NIGHT)
            }
            if (exts.contains(CameraExtensionCharacteristics.EXTENSION_AUTOMATIC)) {
                val jSizes = extChars.getExtensionSupportedSizes(CameraExtensionCharacteristics.EXTENSION_AUTOMATIC, ImageFormat.JPEG)
                val pSizes = extChars.getExtensionSupportedSizes(CameraExtensionCharacteristics.EXTENSION_AUTOMATIC, SurfaceTexture::class.java)
                extAutoJpegSize = pickBest43Size(jSizes, maxPixels = 16_000_000) ?: jSizes.maxByOrNull { it.width * it.height }
                extAutoPrevSize = pickBest43Size(pSizes, maxWidth = 1920) ?: previewSize
                supportsExtAuto = extAutoJpegSize != null
                extAutoSupportsZoom = hasZoomKey(CameraExtensionCharacteristics.EXTENSION_AUTOMATIC)
            }
        } catch (_: Exception) {
            supportsExtHdr = false
            supportsExtNight = false
            supportsExtAuto = false
        }
    }

    /**
     * Genera un report diagnostico completo direttamente dall'hardware Camera2 del telefono
     * (lenti fisiche, RAW_SENSOR, YUV_REPROCESSING, AE_PRIORITY_MODE, Extensions + Zoom keys).
     */
    fun buildHardwareDiagnosticsReport(): String {
        val sb = StringBuilder()
        sb.appendLine("=== DISINT CAMERA v2.2 HW DIAGNOSTICS ===")
        sb.appendLine("Device: ${Build.MANUFACTURER} ${Build.MODEL} | SDK ${Build.VERSION.SDK_INT} (${Build.VERSION.RELEASE})")
        sb.appendLine("Main Camera ID: $cameraId | ZoomRange: ${zoomRange.lower}..${zoomRange.upper}")
        sb.appendLine("Active Zoom: ${currentZoom}x | ActivePhysicalId: '${activePhysicalId.ifEmpty { "n/a" }}' | LastISO: $lastIso | Shutter: ${formatShutter(lastExposureNs)}")

        val c = characteristics
        if (c != null) {
            val fps = c.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)?.joinToString(", ") { "[${it.lower},${it.upper}]" } ?: "n/a"
            sb.appendLine("FPS Ranges: $fps (chosen: $lowIsoFpsRange)")
            if (Build.VERSION.SDK_INT >= 36) {
                val pModes = try {
                    c.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_PRIORITY_MODES)?.joinToString(",") ?: "null"
                } catch (_: Exception) { "err" }
                sb.appendLine("AE_PRIORITY_MODES (API 36): [$pModes] (expPriority=$supportsExposureTimePriority)")
            } else {
                sb.appendLine("AE_PRIORITY_MODES: SDK < 36")
            }
            val caps = c.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: IntArray(0)
            val hasRaw = caps.contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_RAW)
            val hasYuvReproc = caps.contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_YUV_REPROCESSING)
            val hasMaxRes = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                caps.contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_ULTRA_HIGH_RESOLUTION_SENSOR)
            } else false
            sb.appendLine("Main Caps: RAW=$hasRaw | YUV_REPROC=$hasYuvReproc | ULTRA_HI_RES=$hasMaxRes")
        }

        // CameraExtensionCharacteristics
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
            try {
                val ec = cameraManager.getCameraExtensionCharacteristics(cameraId)
                val exts = ec.supportedExtensions
                sb.appendLine("Extensions supported: $exts")
                for (em in exts) {
                    val name = when (em) {
                        CameraExtensionCharacteristics.EXTENSION_AUTOMATIC -> "AUTO"
                        CameraExtensionCharacteristics.EXTENSION_HDR -> "HDR"
                        CameraExtensionCharacteristics.EXTENSION_NIGHT -> "NIGHT"
                        CameraExtensionCharacteristics.EXTENSION_BOKEH -> "BOKEH"
                        CameraExtensionCharacteristics.EXTENSION_FACE_RETOUCH -> "RETOUCH"
                        else -> "EXT_$em"
                    }
                    val maxJ = try { ec.getExtensionSupportedSizes(em, ImageFormat.JPEG).maxByOrNull { it.width * it.height } } catch (_: Exception) { null }
                    val keysStr = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.TIRAMISU) {
                        val keys = try { ec.getAvailableCaptureRequestKeys(em) } catch (_: Exception) { emptySet() }
                        val z = keys.contains(CaptureRequest.CONTROL_ZOOM_RATIO)
                        val ev = keys.contains(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION)
                        val af = keys.contains(CaptureRequest.CONTROL_AF_MODE)
                        "zoom=$z ev=$ev af=$af"
                    } else "api<33"
                    sb.appendLine("  - $name: maxJPEG=$maxJ | $keysStr")
                }
            } catch (e: Exception) {
                sb.appendLine("Extensions error: ${e.message}")
            }
        }

        // Tutte le lenti posteriori (cameraIdList + physicalCameraIds)
        val allIds = linkedSetOf<String>()
        for (id in cameraManager.cameraIdList) {
            try {
                val ch = cameraManager.getCameraCharacteristics(id)
                if (ch.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK) {
                    allIds.add(id)
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
                        allIds.addAll(ch.physicalCameraIds)
                    }
                }
            } catch (_: Exception) {}
        }
        sb.appendLine("Back/Physical Lenses (${allIds.size}):")
        for (id in allIds) {
            try {
                val ch = cameraManager.getCameraCharacteristics(id)
                val fl = ch.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull() ?: 0f
                val sw = ch.get(CameraCharacteristics.SENSOR_INFO_PHYSICAL_SIZE)?.width ?: 0f
                val eq35 = if (sw > 0.1f) (fl * 36f / sw).roundToInt() else 0
                val ap = ch.get(CameraCharacteristics.LENS_INFO_AVAILABLE_APERTURES)?.firstOrNull() ?: 0f
                val caps = ch.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: IntArray(0)
                val hasRaw = caps.contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_RAW)
                val map = ch.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
                val maxJ = map?.getOutputSizes(ImageFormat.JPEG)?.maxByOrNull { it.width * it.height }
                val maxR = map?.getOutputSizes(ImageFormat.RAW_SENSOR)?.maxByOrNull { it.width * it.height }
                val standalone = cameraManager.cameraIdList.contains(id)
                sb.appendLine("  id=$id (${if (standalone) "pub" else "phys"}): f/$ap ${fl}mm (~${eq35}mm) | RAW=$hasRaw ($maxR) | JPEG=$maxJ")
            } catch (e: Exception) {
                sb.appendLine("  id=$id: err ${e.message}")
            }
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

    private fun createRegularPreviewSession(onReady: (() -> Unit)? = null) {
        val device = cameraDevice ?: return
        val st = textureView.surfaceTexture ?: return
        val jr = jpegReader ?: return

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
                lowIsoFpsRange?.let { set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, it) }
                if (supportsOis) {
                    set(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE, CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON)
                }
            }

            @Suppress("DEPRECATION")
            device.createCaptureSession(
                listOf(pSurf, jr.surface),
                object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(session: CameraCaptureSession) {
                        captureSession = session
                        updatePreviewRequest()
                        onReady?.invoke()
                    }

                    override fun onConfigureFailed(session: CameraCaptureSession) {
                        onStatus("Configurazione sessione Camera2 fallita")
                        onReady?.invoke()
                    }
                },
                bgHandler
            )
        } catch (e: Exception) {
            onStatus("Errore sessione: ${e.message}")
            onReady?.invoke()
        }
    }

    private val previewCallback = object : CameraCaptureSession.CaptureCallback() {
        private var lastUiUpdate = 0L
        override fun onCaptureCompleted(session: CameraCaptureSession, request: CaptureRequest, result: TotalCaptureResult) {
            previewFrameCounter++
            result.get(CaptureResult.CONTROL_AE_STATE)?.let { lastAeState = it }
            if (isCapturing) return

            result.get(CaptureResult.SENSOR_EXPOSURE_TIME)?.let { if (it > 0) lastExposureNs = it }
            result.get(CaptureResult.SENSOR_SENSITIVITY)?.let { if (it > 0) lastIso = it }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                result.get(CaptureResult.LOGICAL_MULTI_CAMERA_ACTIVE_PHYSICAL_ID)?.let { activePhysicalId = it }
            }

            val now = System.currentTimeMillis()
            if (now - lastUiUpdate > 350L) {
                lastUiUpdate = now
                val shutter = formatShutter(lastExposureNs)
                val mp = ((captureSize.width * captureSize.height) / 1_000_000.0)
                val zLbl = if (currentZoom < 1f) String.format(Locale.US, "%.1f×", currentZoom) else "${currentZoom.toInt()}×"
                val physTag = if (activePhysicalId.isNotEmpty()) "[L$activePhysicalId]" else ""
                val extAvail = canUseAnyExtensionAtCurrentZoom()
                val aiTag = if (extAvail) " ⚡AI" else ""
                val resLabel = String.format(Locale.ITALY, "%s%s · %.0fMP%s", zLbl, physTag, mp, aiTag)
                onTelemetry(shutter, lastIso, resLabel)
            }
        }
    }

    fun updatePreviewRequest(customEvSteps: Int? = null, lockAwb: Boolean? = null) {
        val session = captureSession ?: return
        val b = previewBuilder ?: return
        try {
            val evSteps = customEvSteps ?: (evBias / evStep).roundToInt().coerceIn(evRange.lower, evRange.upper)
            b.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, evSteps)
            b.set(CaptureRequest.CONTROL_AE_LOCK, if (customEvSteps != null) false else aeLocked)
            b.set(CaptureRequest.CONTROL_AWB_LOCK, lockAwb ?: aeLocked)
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                b.set(CaptureRequest.CONTROL_ZOOM_RATIO, currentZoom.coerceIn(zoomRange.lower, zoomRange.upper))
            }
            session.setRepeatingRequest(b.build(), previewCallback, bgHandler)
        } catch (_: Exception) {}
    }

    fun tapToFocus(normX: Float, normY: Float) {
        val session = captureSession ?: return
        val b = previewBuilder ?: return
        try {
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
            b.set(CaptureRequest.CONTROL_AF_REGIONS, region)
            b.set(CaptureRequest.CONTROL_AE_REGIONS, region)
            b.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_AUTO)
            b.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_START)
            session.capture(b.build(), null, bgHandler)
            b.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_IDLE)
            b.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
            session.setRepeatingRequest(b.build(), previewCallback, bgHandler)
        } catch (_: Exception) {}
    }

    suspend fun captureProPhoto(
        mode: CaptureMode,
        detailStrength: Float,
        warmth: Float,
        timerSeconds: Int,
        deviceOrientationDeg: Int,
        saveBrackets: Boolean = false,
        useHardwareAi: Boolean = false,
        onStep: (String) -> Unit
    ): SavedPhotoResult? = withContext(Dispatchers.IO) {
        val device = cameraDevice ?: return@withContext null
        if (isCapturing) return@withContext null

        isCapturing = true
        val t0 = System.currentTimeMillis()
        val jpegRotation = (sensorOrientation + deviceOrientationDeg) % 360
        val isMain1x = abs(currentZoom - 1.0f) < 0.15f

        try {
            // PERCORSO 1: Samsung Hardware AI Extensions (anche a 0.6x/3x/10x se getAvailableCaptureRequestKeys include CONTROL_ZOOM_RATIO!)
            val canNight = supportsExtNight && (isMain1x || extNightSupportsZoom)
            val canHdr = supportsExtHdr && (isMain1x || extHdrSupportsZoom)
            val canAuto = supportsExtAuto && (isMain1x || extAutoSupportsZoom)

            val targetExtMode: Int? = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S && !saveBrackets) {
                when {
                    mode == CaptureMode.NIGHT && canNight -> CameraExtensionCharacteristics.EXTENSION_NIGHT
                    mode == CaptureMode.NIGHT && canAuto -> CameraExtensionCharacteristics.EXTENSION_AUTOMATIC
                    useHardwareAi && (mode == CaptureMode.HDR3 || mode == CaptureMode.HDR5) && canHdr -> CameraExtensionCharacteristics.EXTENSION_HDR
                    useHardwareAi && (mode == CaptureMode.HDR3 || mode == CaptureMode.HDR5) && canAuto -> CameraExtensionCharacteristics.EXTENSION_AUTOMATIC
                    useHardwareAi && mode == CaptureMode.PRO && canAuto -> CameraExtensionCharacteristics.EXTENSION_AUTOMATIC
                    else -> null
                }
            } else null

            if (targetExtMode != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                val extLabel = when (targetExtMode) {
                    CameraExtensionCharacteristics.EXTENSION_NIGHT -> "⚡ Samsung Night AI"
                    CameraExtensionCharacteristics.EXTENSION_HDR -> "⚡ Samsung HDR AI"
                    else -> "⚡ Samsung Auto AI"
                }
                val extJpeg = captureViaSamsungExtension(device, targetExtMode, jpegRotation, extLabel, onStep)
                if (extJpeg != null) {
                    return@withContext finalizeSingleJpeg(
                        rawJpeg = extJpeg,
                        mode = mode,
                        engineLabel = extLabel,
                        detailStrength = detailStrength,
                        warmth = warmth,
                        fallbackExpNs = lastExposureNs,
                        fallbackIso = lastIso,
                        t0 = t0,
                        onStep = onStep
                    )
                }
            }

            // PERCORSO 2A: HDR+ Sintetico a mano libera (stile Google HDR+: raffica veloce anti-mosso col giroscopio,
            // ZERO frame lenti a +2 EV!) quando scatti a mano libera senza timer e senza AEB+
            if ((mode == CaptureMode.HDR3 || mode == CaptureMode.HDR5) && timerSeconds == 0 && !saveBrackets) {
                val burstCount = if (mode == CaptureMode.HDR5) 4 else 3
                return@withContext captureSyntheticHdrPlus(
                    device = device,
                    mode = mode,
                    frameCount = burstCount,
                    detailStrength = detailStrength,
                    warmth = warmth,
                    jpegRotation = jpegRotation,
                    t0 = t0,
                    onStep = onStep
                )
            }

            // PERCORSO 2B: Vero Bracketing fisico Multi-Esposizione (-EV / 0 / +EV) con Timer (appoggiato) o AEB+
            if (mode == CaptureMode.HDR3 || mode == CaptureMode.HDR5) {
                val isTele = currentZoom >= 2.5f
                val offsets = when {
                    mode == CaptureMode.HDR3 && isTele -> listOf(-1.3f, 0.0f, +1.3f)
                    mode == CaptureMode.HDR3 -> listOf(-1.6f, 0.0f, +1.6f)
                    isTele -> listOf(-1.6f, -0.8f, 0.0f, +0.8f, +1.6f)
                    else -> listOf(-2.0f, -1.0f, 0.0f, +1.0f, +2.0f)
                }
                return@withContext captureAeBracketHdr(
                    device = device,
                    mode = mode,
                    evOffsets = offsets,
                    detailStrength = detailStrength,
                    warmth = warmth,
                    jpegRotation = jpegRotation,
                    saveBrackets = saveBrackets,
                    t0 = t0,
                    onStep = onStep
                )
            }

            // PERCORSO 3: Full-ISP Samsung Still JPEG 100% con Precapture AE Hardware (abbassa gli ISO in interno!)
            onStep("Calibrazione luce OIS (ISO bassi)…")
            runAePrecapture()
            onStep("Scatto Full-ISP Samsung JPG 100%…")
            val (jpegBytes, shotExp, shotIso) = captureSingleStillJpeg(device, customEvSteps = null, lockAf = false, jpegRotation = jpegRotation)
                ?: throw IllegalStateException("Sensore occupato, riprova lo scatto")

            val zLbl = if (currentZoom < 1f) String.format(Locale.US, "%.1f×", currentZoom) else "${currentZoom.toInt()}×"
            finalizeSingleJpeg(
                rawJpeg = jpegBytes,
                mode = mode,
                engineLabel = "${mode.label} $zLbl",
                detailStrength = detailStrength,
                warmth = warmth,
                fallbackExpNs = shotExp,
                fallbackIso = shotIso,
                t0 = t0,
                onStep = onStep
            )
        } finally {
            isCapturing = false
            updatePreviewRequest()
        }
    }

    private fun canUseAnyExtensionAtCurrentZoom(): Boolean {
        val isMain1x = abs(currentZoom - 1.0f) < 0.15f
        return (supportsExtNight && (isMain1x || extNightSupportsZoom)) ||
               (supportsExtHdr && (isMain1x || extHdrSupportsZoom)) ||
               (supportsExtAuto && (isMain1x || extAutoSupportsZoom))
    }

    /**
     * Scatta una raffica veloce di frame a esposizione protetta (-0.7 EV o 0 EV, NIENTE frame lenti a +2 EV!),
     * sceglie il frame più fermo tramite giroscopio come riferimento e fonde in MODE_SYNTHETIC_HDR!
     */
    private fun captureSyntheticHdrPlus(
        device: CameraDevice,
        mode: CaptureMode,
        frameCount: Int,
        detailStrength: Float,
        warmth: Float,
        jpegRotation: Int,
        t0: Long,
        onStep: (String) -> Unit
    ): SavedPhotoResult {
        lockAutofocusBriefly()
        // Leggera protezione luci alte (-0.6 EV in luce viva, 0 EV in luce bassa per non alzare rumore)
        val protectEv = if (lastIso <= 200) -0.6f else 0.0f
        val targetSteps = ((evBias + protectEv) / evStep).roundToInt().coerceIn(evRange.lower, evRange.upper)
        updatePreviewRequest(customEvSteps = targetSteps, lockAwb = true)
        Thread.sleep(120L)

        data class GyroFrame(val bytes: ByteArray, val gyro: Float, val exp: Long, val iso: Int)
        val shots = mutableListOf<GyroFrame>()

        for (i in 0 until frameCount) {
            onStep("HDR+ veloce ${i + 1}/$frameCount (anti-mosso)…")
            val gBefore = currentGyroRadSec
            val cap = captureSingleStillJpeg(device, customEvSteps = targetSteps, lockAf = true, jpegRotation = jpegRotation)
            val gPeak = maxOf(gBefore, currentGyroRadSec)
            if (cap != null) {
                shots.add(GyroFrame(cap.first, gPeak, cap.second, cap.third))
            }
        }

        previewBuilder?.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
        updatePreviewRequest()

        if (shots.isEmpty()) {
            throw IllegalStateException("Sensore occupato, riprova lo scatto")
        }

        // Ordina dal frame più fermo (giroscopio minore) al più mosso, e scarta eventuali frame molto mossi (>0.45 rad/s)
        val sorted = shots.sortedBy { it.gyro }
        val cleanShots = sorted.filterIndexed { idx, s -> idx == 0 || s.gyro < 0.45f }
        val refExif = extractExifSummary(cleanShots[0].bytes, cleanShots[0].exp, cleanShots[0].iso)

        var sessionPtr = 0L
        var w = 0
        var h = 0
        try {
            // Inserisce il frame più fermo per primo (e al centro della lista, che in C++ è refIdx = n/2!)
            val ordered = mutableListOf<GyroFrame>()
            if (cleanShots.size >= 3) {
                ordered.add(cleanShots[1])
                ordered.add(cleanShots[0]) // più fermo al centro!
                for (k in 2 until cleanShots.size) ordered.add(cleanShots[k])
            } else {
                ordered.addAll(cleanShots)
            }

            for (s in ordered) {
                val bmp = decodeUprightBitmap(s.bytes) ?: continue
                if (sessionPtr == 0L) {
                    w = bmp.width
                    h = bmp.height
                    sessionPtr = HdrNative.createSession(w, h)
                }
                if (bmp.width == w && bmp.height == h) {
                    HdrNative.addBitmapFrame(sessionPtr, bmp)
                }
                bmp.recycle()
            }

            if (sessionPtr == 0L || w <= 0 || h <= 0) {
                throw IllegalStateException("Errore decodifica HDR+")
            }

            onStep("HDR+ Sintetico C++ (${cleanShots.size}/${shots.size} frame fermi)…")
            val outBmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            val ok = HdrNative.processToBitmap(sessionPtr, HdrNative.MODE_SYNTHETIC_HDR, detailStrength, warmth, refExif.iso, outBmp)
            if (!ok) {
                outBmp.recycle()
                throw IllegalStateException("Errore fusione HDR+")
            }

            onStep("Salvataggio JPG Qualità 100% in Galleria…")
            val uri = saveBitmapJpegMaxQuality(outBmp, mode, refExif.expNs, refExif.iso, refExif)
            val thumb = Bitmap.createScaledBitmap(outBmp, 160, (160f * outBmp.height / outBmp.width).toInt().coerceAtLeast(120), true)
            outBmp.recycle()

            val elapsed = (System.currentTimeMillis() - t0) / 1000.0
            val summary = String.format(
                Locale.ITALY,
                "✓ %s+ (%d/%d fermi · ISO %d · %s) %.1fs",
                mode.label, cleanShots.size, shots.size, refExif.iso, formatShutter(refExif.expNs), elapsed
            )
            return SavedPhotoResult(uri, thumb, summary)
        } finally {
            if (sessionPtr != 0L) HdrNative.releaseSession(sessionPtr)
        }
    }

    /**
     * Esegue un breve precapture AE hardware: segnala all'HAL Samsung che stiamo scattando una foto
     * ferma (non video 30fps!), così allunga il tempo sfruttando l'OIS e abbassa drasticamente gli ISO!
     */
    private fun runAePrecapture() {
        val session = captureSession ?: return
        val b = previewBuilder ?: return
        try {
            b.set(CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER, CameraMetadata.CONTROL_AE_PRECAPTURE_TRIGGER_START)
            session.capture(b.build(), previewCallback, bgHandler)
            b.set(CaptureRequest.CONTROL_AE_PRECAPTURE_TRIGGER, CameraMetadata.CONTROL_AE_PRECAPTURE_TRIGGER_IDLE)
            val start = System.currentTimeMillis()
            while (System.currentTimeMillis() - start < 420L) {
                Thread.sleep(30L)
                if (lastAeState == CaptureResult.CONTROL_AE_STATE_CONVERGED ||
                    lastAeState == CaptureResult.CONTROL_AE_STATE_LOCKED ||
                    lastAeState == CaptureResult.CONTROL_AE_STATE_FLASH_REQUIRED) {
                    break
                }
            }
        } catch (_: Exception) {}
    }

    private fun lockAutofocusBriefly() {
        val session = captureSession ?: return
        val b = previewBuilder ?: return
        try {
            b.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_AUTO)
            b.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_START)
            session.capture(b.build(), null, bgHandler)
            b.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_IDLE)
            Thread.sleep(160L)
        } catch (_: Exception) {}
    }

    /**
     * Scatta attraverso Samsung CameraExtensionSession (Nightography / Hardware HDR)
     * e ripristina automaticamente la sessione preview regolare al termine.
     */
    @RequiresApi(Build.VERSION_CODES.S)
    private fun captureViaSamsungExtension(
        device: CameraDevice,
        extMode: Int,
        jpegRotation: Int,
        extLabel: String,
        onStep: (String) -> Unit
    ): ByteArray? {
        val st = textureView.surfaceTexture ?: return null
        val extSize = when (extMode) {
            CameraExtensionCharacteristics.EXTENSION_NIGHT -> extNightJpegSize
            CameraExtensionCharacteristics.EXTENSION_HDR -> extHdrJpegSize
            else -> extAutoJpegSize
        }
        val extPrev = when (extMode) {
            CameraExtensionCharacteristics.EXTENSION_NIGHT -> extNightPrevSize
            CameraExtensionCharacteristics.EXTENSION_HDR -> extHdrPrevSize
            else -> extAutoPrevSize
        }
        if (extSize == null || extPrev == null) return null

        onStep("$extLabel: avvio chip NPU…")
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
                extMode,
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
            val applyExtZoom = Build.VERSION.SDK_INT >= Build.VERSION_CODES.R && when (extMode) {
                CameraExtensionCharacteristics.EXTENSION_NIGHT -> extNightSupportsZoom
                CameraExtensionCharacteristics.EXTENSION_HDR -> extHdrSupportsZoom
                else -> extAutoSupportsZoom
            }
            val zVal = currentZoom.coerceIn(zoomRange.lower, zoomRange.upper)

            val prevReq = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                addTarget(extPrevSurf)
                if (applyExtZoom && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    set(CaptureRequest.CONTROL_ZOOM_RATIO, zVal)
                }
            }.build()
            sess.setRepeatingRequest(prevReq, exec, object : CameraExtensionSession.ExtensionCaptureCallback() {})
            Thread.sleep(280L)

            val stillReq = device.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                addTarget(extReader.surface)
                if (applyExtZoom && Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    set(CaptureRequest.CONTROL_ZOOM_RATIO, zVal)
                }
                set(CaptureRequest.JPEG_QUALITY, 100.toByte())
                set(CaptureRequest.JPEG_ORIENTATION, jpegRotation)
            }.build()

            onStep("$extLabel: tieni fermo…")
            sess.capture(stillReq, exec, object : CameraExtensionSession.ExtensionCaptureCallback() {
                override fun onCaptureStarted(s: CameraExtensionSession, r: CaptureRequest, ts: Long) {
                    onStep("$extLabel: cattura multi-frame…")
                }
                override fun onCaptureProcessStarted(s: CameraExtensionSession, r: CaptureRequest) {
                    onStep("$extLabel: elaborazione NPU…")
                }
                override fun onCaptureFailed(s: CameraExtensionSession, r: CaptureRequest) {
                    imgLatch.countDown()
                }
            })
            imgLatch.await(14000, TimeUnit.MILLISECONDS)
        } catch (_: Exception) {
            resultBytes = null
        } finally {
            try { extSession?.close() } catch (_: Exception) {}
            try { extReader?.close() } catch (_: Exception) {}
            try { extPrevSurf?.release() } catch (_: Exception) {}

            // Ripristina sempre la sessione preview regolare prima di uscire!
            val restoreLatch = CountDownLatch(1)
            createRegularPreviewSession { restoreLatch.countDown() }
            restoreLatch.await(2500, TimeUnit.MILLISECONDS)
        }
        return resultBytes
    }

    /**
     * Scatta un singolo Still JPEG 100% attraverso il pieno ISP Samsung (multi-frame + 0.6x/1x/3x/10x ottico).
     */
    private fun captureSingleStillJpeg(
        device: CameraDevice,
        customEvSteps: Int?,
        lockAf: Boolean,
        jpegRotation: Int
    ): Triple<ByteArray, Long, Int>? {
        val session = captureSession ?: return null
        val jr = jpegReader ?: return null

        val req = device.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
            addTarget(jr.surface)
            set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
            set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
            set(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_AUTO)
            set(
                CaptureRequest.CONTROL_AF_MODE,
                if (lockAf) CaptureRequest.CONTROL_AF_MODE_AUTO
                else CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE
            )
            lowIsoFpsRange?.let { set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, it) }
            // Android 16 (API 36): se supportato dall'hardware in interno/sera, fissa tempo OIS sicuro
            // lasciando l'AE attivo così il sensore abbassa automaticamente gli ISO!
            if (Build.VERSION.SDK_INT >= 36 && supportsExposureTimePriority && lastIso >= 350 && customEvSteps == null) {
                val safeOisNs = when {
                    currentZoom >= 8f -> 11_000_000L  // 1/90s su 10x
                    currentZoom >= 2.5f -> 22_000_000L // 1/45s su 3x
                    else -> 55_000_000L                // 1/18s su 1x/0.6x con OIS
                }.coerceIn(expTimeRange.lower, expTimeRange.upper)
                set(CaptureRequest.CONTROL_AE_PRIORITY_MODE, CameraMetadata.CONTROL_AE_PRIORITY_MODE_SENSOR_EXPOSURE_TIME_PRIORITY)
                set(CaptureRequest.SENSOR_EXPOSURE_TIME, safeOisNs)
            }
            if (customEvSteps != null) {
                set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, customEvSteps)
                set(CaptureRequest.CONTROL_AWB_LOCK, true)
            } else {
                val steps = (evBias / evStep).roundToInt().coerceIn(evRange.lower, evRange.upper)
                set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, steps)
                set(CaptureRequest.CONTROL_AE_LOCK, aeLocked)
                set(CaptureRequest.CONTROL_AWB_LOCK, aeLocked)
            }
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                set(CaptureRequest.CONTROL_ZOOM_RATIO, currentZoom.coerceIn(zoomRange.lower, zoomRange.upper))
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

    /**
     * Vero Bracketing Multi-Esposizione (HDR 3 / HDR 5) usando JPEG 100% + AE Hardware Samsung:
     * ogni singolo frame ha ISO bassi, colori naturali e ottica 0.6×/1×/3×/10× reale!
     */
    private fun captureAeBracketHdr(
        device: CameraDevice,
        mode: CaptureMode,
        evOffsets: List<Float>,
        detailStrength: Float,
        warmth: Float,
        jpegRotation: Int,
        saveBrackets: Boolean,
        t0: Long,
        onStep: (String) -> Unit
    ): SavedPhotoResult {
        val jpegs = mutableListOf<Pair<Float, ByteArray>>()
        var midExp = lastExposureNs
        var midIso = lastIso

        // Blocca il fuoco prima del bracketing così non varia tra uno scatto e l'altro!
        lockAutofocusBriefly()

        for ((idx, dEv) in evOffsets.withIndex()) {
            val targetEv = evBias + dEv
            val steps = (targetEv / evStep).roundToInt().coerceIn(evRange.lower, evRange.upper)
            onStep("Bracketing ${idx + 1}/${evOffsets.size} (${String.format(Locale.US, "%+.1f EV", dEv)})…")

            // Imposta EV sul preview e attende convergenza rapida (~140-260ms) per minimizzare il movimento mano libera!
            val startFrame = previewFrameCounter
            updatePreviewRequest(customEvSteps = steps, lockAwb = idx > 0)
            val waitStart = System.currentTimeMillis()
            while (System.currentTimeMillis() - waitStart < 260L) {
                Thread.sleep(20L)
                val framesPassed = previewFrameCounter - startFrame
                if (framesPassed >= 2 && (lastAeState == CaptureResult.CONTROL_AE_STATE_CONVERGED ||
                                          lastAeState == CaptureResult.CONTROL_AE_STATE_LOCKED)) {
                    break
                }
            }

            val cap = captureSingleStillJpeg(device, customEvSteps = steps, lockAf = true, jpegRotation = jpegRotation)
            if (cap != null) {
                jpegs.add(dEv to cap.first)
                if (idx == evOffsets.size / 2) {
                    midExp = cap.second
                    midIso = cap.third
                }
            }
        }

        // Ripristina AF continuo ed EV utente subito dopo la cattura
        previewBuilder?.set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
        updatePreviewRequest()

        if (jpegs.isEmpty()) {
            throw IllegalStateException("Sensore occupato, riprova lo scatto")
        }

        // Se per qualsiasi motivo è arrivato 1 solo frame, salvalo pulito
        if (jpegs.size == 1) {
            return finalizeSingleJpeg(jpegs[0].second, mode, mode.label, detailStrength, warmth, midExp, midIso, t0, onStep)
        }

        val tsBatch = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        var sessionPtr = 0L
        var w = 0
        var h = 0

        try {
            for ((k, pair) in jpegs.withIndex()) {
                val (dEv, bytes) = pair
                if (saveBrackets) {
                    onStep("Salvo scatto AEB ${k + 1}/${jpegs.size}…")
                    val evStr = String.format(Locale.US, "%+.1fEV", dEv)
                    saveRawJpegBytes(bytes, "DISINT_${mode.name}_${tsBatch}_B${k + 1}_${evStr}.jpg", mode, midExp, midIso)
                }
                val bmp = decodeUprightBitmap(bytes) ?: continue
                if (sessionPtr == 0L) {
                    w = bmp.width
                    h = bmp.height
                    sessionPtr = HdrNative.createSession(w, h)
                }
                if (bmp.width == w && bmp.height == h) {
                    HdrNative.addBitmapFrame(sessionPtr, bmp)
                }
                bmp.recycle()
            }

            if (sessionPtr == 0L || w <= 0 || h <= 0) {
                throw IllegalStateException("Errore decodifica scatti HDR")
            }

            val meanLums = HdrNative.getFrameMeanLums(sessionPtr)
            onStep("Fusione HDR Mertens C++ (${meanLums.size} scatti puliti)…")

            val outBmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
            val ok = HdrNative.processToBitmap(sessionPtr, HdrNative.MODE_MERTENS_HDR, detailStrength, warmth, midIso, outBmp)
            if (!ok) {
                outBmp.recycle()
                throw IllegalStateException("Errore fusione HDR")
            }

            onStep("Salvataggio JPG Qualità 100% in Galleria…")
            val savedUri = saveBitmapJpegMaxQuality(outBmp, mode, midExp, midIso)
            val thumb = Bitmap.createScaledBitmap(outBmp, 160, (160f * outBmp.height / outBmp.width).toInt().coerceAtLeast(120), true)
            outBmp.recycle()

            val elapsed = (System.currentTimeMillis() - t0) / 1000.0
            val lumStr = if (meanLums.size > 1) " [Luce:${meanLums.joinToString("·")} · ISO $midIso]" else ""
            val aebTag = if (saveBrackets) " +AEB" else ""
            val summary = String.format(Locale.ITALY, "✓ %s%s%s (%.1fs)", mode.label, aebTag, lumStr, elapsed)
            return SavedPhotoResult(savedUri, thumb, summary)
        } finally {
            if (sessionPtr != 0L) HdrNative.releaseSession(sessionPtr)
        }
    }

    /**
     * Sviluppa e salva uno scatto singolo (Samsung Night AI / Samsung HDR AI / Full-ISP PRO):
     * se Neutro + Morbido salva i byte originali Samsung senza ricompressione!
     * Altrimenti applica SOLO il tocco colore/nitidezza pulito e salva a JPG 100%.
     */
    private fun finalizeSingleJpeg(
        rawJpeg: ByteArray,
        mode: CaptureMode,
        engineLabel: String,
        detailStrength: Float,
        warmth: Float,
        fallbackExpNs: Long,
        fallbackIso: Int,
        t0: Long,
        onStep: (String) -> Unit
    ): SavedPhotoResult {
        // Estrae i VERI metadati EXIF hardware dal JPEG appena scattato da Samsung (mai quelli vecchi del preview!)
        val realExif = extractExifSummary(rawJpeg, fallbackExpNs, fallbackIso)
        val realIso = realExif.iso
        val realExpNs = realExif.expNs
        val shutterStr = formatShutter(realExpNs)
        val needsFinishing = warmth > 0.05f || detailStrength > 0.25f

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
            HdrNative.processToBitmap(sessionPtr, HdrNative.MODE_PRO_SINGLE, subtleDetail, warmth, realIso, outBmp)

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
                exif.setAttribute(ExifInterface.TAG_SOFTWARE, "Disint Camera v2.1 ${mode.label}")
                if (exif.getAttribute(ExifInterface.TAG_PHOTOGRAPHIC_SENSITIVITY).isNullOrEmpty()) {
                    exif.setAttribute(ExifInterface.TAG_PHOTOGRAPHIC_SENSITIVITY, iso.toString())
                }
                if (exif.getAttribute(ExifInterface.TAG_EXPOSURE_TIME).isNullOrEmpty()) {
                    exif.setAttribute(ExifInterface.TAG_EXPOSURE_TIME, (expNs / 1_000_000_000.0).toString())
                }
                preservedExif?.fNumber?.let { if (exif.getAttribute(ExifInterface.TAG_F_NUMBER).isNullOrEmpty()) exif.setAttribute(ExifInterface.TAG_F_NUMBER, it) }
                preservedExif?.focalLength?.let { if (exif.getAttribute(ExifInterface.TAG_FOCAL_LENGTH).isNullOrEmpty()) exif.setAttribute(ExifInterface.TAG_FOCAL_LENGTH, it) }
                preservedExif?.focal35?.let { if (exif.getAttribute(ExifInterface.TAG_FOCAL_LENGTH_IN_35MM_FILM).isNullOrEmpty()) exif.setAttribute(ExifInterface.TAG_FOCAL_LENGTH_IN_35MM_FILM, it) }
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
        try { captureSession?.close() } catch (_: Exception) {}
        captureSession = null
        try { cameraDevice?.close() } catch (_: Exception) {}
        cameraDevice = null
        try { jpegReader?.close() } catch (_: Exception) {}
        jpegReader = null
        try { previewSurface?.release() } catch (_: Exception) {}
        previewSurface = null
    }

    private fun formatShutter(ns: Long): String {
        if (ns <= 0) return "AUTO"
        val sec = ns / 1_000_000_000.0
        return if (sec >= 0.5) String.format(Locale.US, "%.1fs", sec)
        else "1/${(1.0 / sec).roundToInt().coerceAtLeast(1)}s"
    }
}

package it.disint.camera

import android.annotation.SuppressLint
import android.content.ContentValues
import android.content.Context
import android.graphics.*
import android.hardware.camera2.*
import android.hardware.camera2.params.MeteringRectangle
import android.media.Image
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
import androidx.exifinterface.media.ExifInterface
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import java.io.ByteArrayOutputStream
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.math.abs
import kotlin.math.pow
import kotlin.math.roundToInt

enum class CaptureMode(val label: String, val desc: String) {
    HDR3("HDR 3", "Alba / Tramonto (-2 / 0 / +2 EV)"),
    HDR5("HDR 5", "Controluce Estremo (5 scatti AEB)"),
    NIGHT("NOTTE", "Città di Notte (Stacking 5× anti-rumore)"),
    PRO("PRO", "Singolo Max-JPG 100% (dettaglio puro)")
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
    private var imageReader: ImageReader? = null

    private var captureSize: Size = Size(4000, 3000)
    private var previewSize: Size = Size(1440, 1080)
    private var sensorOrientation: Int = 90

    // Range hardware reali del dispositivo (es. S23 Ultra)
    private var expTimeRange: Range<Long> = Range(100_000L, 1_000_000_000L)
    private var isoRange: Range<Int> = Range(50, 3200)
    private var evRange: Range<Int> = Range(-20, 20)
    private var evStep: Float = 0.1f
    private var zoomRange: Range<Float> = Range(0.6f, 10.0f)
    private var supportsManualSensor: Boolean = false
    private var supportsOis: Boolean = false
    private var activeArray: Rect = Rect(0, 0, 4000, 3000)

    // Stato live aggiornato dal preview
    @Volatile var currentZoom: Float = 1.0f
    @Volatile var evBias: Float = 0.0f
    @Volatile var aeLocked: Boolean = false
    @Volatile private var lastExposureNs: Long = 10_000_000L // 1/100s fallback
    @Volatile private var lastIso: Int = 100
    @Volatile private var isCapturing: Boolean = false

    // Coda sincrona per cattura frame YUV durante lo scatto
    @Volatile private var activeSessionPtr: Long = 0L
    @Volatile private var expectedFrames: Int = 0
    @Volatile private var receivedFrames: Int = 0
    @Volatile private var captureLatch: CountDownLatch? = null
    @Volatile private var onFrameProgress: ((Int, Int) -> Unit)? = null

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

    @SuppressLint("MissingPermission")
    fun openCamera() {
        startBackground()
        val chosenId = pickBestBackCamera() ?: return
        cameraId = chosenId
        val chars = cameraManager.getCameraCharacteristics(chosenId)
        characteristics = chars
        sensorOrientation = chars.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
        activeArray = chars.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE) ?: Rect(0, 0, 4000, 3000)

        chars.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)?.let { expTimeRange = it }
        chars.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)?.let { isoRange = it }
        chars.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE)?.let { evRange = it }
        chars.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP)?.let { evStep = it.toFloat() }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            chars.get(CameraCharacteristics.CONTROL_ZOOM_RATIO_RANGE)?.let { zoomRange = it }
        }

        val caps = chars.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: IntArray(0)
        supportsManualSensor = caps.contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR)

        val oisModes = chars.get(CameraCharacteristics.LENS_INFO_AVAILABLE_OPTICAL_STABILIZATION) ?: IntArray(0)
        supportsOis = oisModes.contains(CameraCharacteristics.LENS_OPTICAL_STABILIZATION_MODE_ON)

        val map = chars.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        if (map != null) {
            // Massima risoluzione 4:3 YUV_420_888 (es. 4000x3000 = 12 MP nativi su S23 Ultra!)
            val yuvSizes = map.getOutputSizes(ImageFormat.YUV_420_888)?.toList() ?: emptyList()
            captureSize = yuvSizes
                .filter { s ->
                    val r = s.width.toFloat() / s.height.toFloat()
                    abs(r - 4f / 3f) < 0.08f && s.width * s.height <= 16_000_000
                }
                .maxByOrNull { it.width * it.height }
                ?: yuvSizes.filter { it.width * it.height <= 16_000_000 }.maxByOrNull { it.width * it.height }
                ?: Size(4000, 3000)

            val prevSizes = map.getOutputSizes(SurfaceTexture::class.java)?.toList() ?: emptyList()
            previewSize = prevSizes
                .filter { s ->
                    val r = s.width.toFloat() / s.height.toFloat()
                    abs(r - 4f / 3f) < 0.08f && s.width <= 1920
                }
                .maxByOrNull { it.width * it.height }
                ?: Size(1440, 1080)
        }

        imageReader?.close()
        // maxImages = 7 + acquireNextImage(): garantisce che nessun frame del burst HDR 5 / NOTTE venga mai scartato!
        imageReader = ImageReader.newInstance(captureSize.width, captureSize.height, ImageFormat.YUV_420_888, 7).apply {
            setOnImageAvailableListener({ reader ->
                val img = try { reader.acquireNextImage() } catch (_: Exception) { null } ?: return@setOnImageAvailableListener
                handleIncomingYuv(img)
            }, bgHandler)
        }

        try {
            cameraManager.openCamera(cameraId, object : CameraDevice.StateCallback() {
                override fun onOpened(camera: CameraDevice) {
                    cameraDevice = camera
                    createPreviewSession()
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

    private fun pickBestBackCamera(): String? {
        for (id in cameraManager.cameraIdList) {
            val c = cameraManager.getCameraCharacteristics(id)
            if (c.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_BACK) {
                return id
            }
        }
        return cameraManager.cameraIdList.firstOrNull()
    }

    private fun createPreviewSession() {
        val device = cameraDevice ?: return
        val st = textureView.surfaceTexture ?: return
        val ir = imageReader ?: return

        st.setDefaultBufferSize(previewSize.width, previewSize.height)
        val previewSurface = Surface(st)

        try {
            previewBuilder = device.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).apply {
                addTarget(previewSurface)
                set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
                set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
                set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
                set(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_AUTO)
                if (supportsOis) {
                    set(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE, CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON)
                }
            }

            @Suppress("DEPRECATION")
            device.createCaptureSession(
                listOf(previewSurface, ir.surface),
                object : CameraCaptureSession.StateCallback() {
                    override fun onConfigured(session: CameraCaptureSession) {
                        captureSession = session
                        updatePreviewRequest()
                    }

                    override fun onConfigureFailed(session: CameraCaptureSession) {
                        onStatus("Configurazione sessione Camera2 fallita")
                    }
                },
                bgHandler
            )
        } catch (e: Exception) {
            onStatus("Errore sessione: ${e.message}")
        }
    }

    private val previewCallback = object : CameraCaptureSession.CaptureCallback() {
        private var lastUiUpdate = 0L
        override fun onCaptureCompleted(session: CameraCaptureSession, request: CaptureRequest, result: TotalCaptureResult) {
            if (isCapturing) return
            result.get(CaptureResult.SENSOR_EXPOSURE_TIME)?.let { if (it > 0) lastExposureNs = it }
            result.get(CaptureResult.SENSOR_SENSITIVITY)?.let { if (it > 0) lastIso = it }

            val now = System.currentTimeMillis()
            if (now - lastUiUpdate > 350L) {
                lastUiUpdate = now
                val shutter = formatShutter(lastExposureNs)
                val mp = ((captureSize.width * captureSize.height) / 1_000_000.0)
                val resLabel = String.format(Locale.ITALY, "%.0f MP%s", mp, if (supportsOis) " · OIS" else "")
                onTelemetry(shutter, lastIso, resLabel)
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
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                val z = currentZoom.coerceIn(zoomRange.lower, zoomRange.upper)
                b.set(CaptureRequest.CONTROL_ZOOM_RATIO, z)
            }
            session.setRepeatingRequest(b.build(), previewCallback, bgHandler)
        } catch (_: Exception) {}
    }

    fun tapToFocus(normX: Float, normY: Float) {
        val session = captureSession ?: return
        val b = previewBuilder ?: return
        try {
            // Mappa coordinate ritratto -> sensore (90 deg)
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

    private fun handleIncomingYuv(img: Image) {
        try {
            val ptr = activeSessionPtr
            if (ptr != 0L && receivedFrames < expectedFrames) {
                val planes = img.planes
                if (planes.size >= 3) {
                    HdrNative.addYuvFrame(
                        ptr,
                        planes[0].buffer,
                        planes[1].buffer,
                        planes[2].buffer,
                        planes[0].rowStride,
                        planes[1].rowStride,
                        planes[1].pixelStride
                    )
                    receivedFrames++
                    onFrameProgress?.invoke(receivedFrames, expectedFrames)
                    captureLatch?.countDown()
                }
            }
        } finally {
            img.close()
        }
    }

    /**
     * Calcola (exposureTimeNs, iso) per un dato delta EV rispetto alla scena base,
     * privilegiando tempi sicuri con OIS prima di alzare l'ISO (massima pulizia dettagli!).
     */
    private fun computeManualExposure(baseExpNs: Long, baseIsoVal: Int, deltaEv: Double, longCapMs: Long): Pair<Long, Int> {
        val factor = 2.0.pow(deltaEv)
        val totalExposure = baseExpNs.toDouble() * baseIsoVal.toDouble() * factor
        val maxExpNs = (longCapMs * 1_000_000L).coerceAtMost(expTimeRange.upper)
        val minExpNs = expTimeRange.lower

        var iso = baseIsoVal
        var expNs = (totalExposure / iso).toLong()

        if (expNs < minExpNs) {
            expNs = minExpNs
            iso = (totalExposure / expNs).roundToInt().coerceIn(isoRange.lower, isoRange.upper)
        } else if (expNs > maxExpNs) {
            expNs = maxExpNs
            iso = (totalExposure / expNs).roundToInt().coerceIn(isoRange.lower, isoRange.upper)
        }
        return expNs.coerceIn(minExpNs, maxExpNs) to iso.coerceIn(isoRange.lower, isoRange.upper)
    }

    suspend fun captureProPhoto(
        mode: CaptureMode,
        detailStrength: Float,
        warmth: Float,
        timerSeconds: Int,
        deviceOrientationDeg: Int,
        onStep: (String) -> Unit
    ): SavedPhotoResult? = withContext(Dispatchers.IO) {
        val device = cameraDevice ?: return@withContext null
        val session = captureSession ?: return@withContext null
        val ir = imageReader ?: return@withContext null
        if (isCapturing) return@withContext null

        isCapturing = true
        val t0 = System.currentTimeMillis()
        val sessionPtr = HdrNative.createSession(captureSize.width, captureSize.height)
        activeSessionPtr = sessionPtr

        try {
            // Sequenze ottimizzate per S23 Ultra + One UI 9 (ordinate dal più scuro al più luminoso!)
            val evOffsets: List<Double> = when (mode) {
                CaptureMode.HDR3 -> listOf(-2.0, -0.3, +1.6)       // Protezione cielo alba/tramonto anti-exposure-boost One UI 9
                CaptureMode.HDR5 -> listOf(-2.6, -1.3, -0.2, +1.0, +2.2)
                CaptureMode.NIGHT -> listOf(-0.2, -0.2, -0.2, -0.2, -0.2) // 5 scatti omogenei per stacking anti-rumore
                CaptureMode.PRO -> listOf(0.0)
            }

            expectedFrames = evOffsets.size
            receivedFrames = 0
            onFrameProgress = null

            // Se l'utente usa autoscatto 2s/5s (telefono appoggiato), consentiamo tempi più lunghi e ISO più bassi!
            val longCapMs = when {
                mode == CaptureMode.NIGHT && timerSeconds > 0 -> 400L
                mode == CaptureMode.NIGHT -> 160L
                timerSeconds > 0 -> 300L
                else -> 110L
            }

            // Calcola esposizione base considerando lo slider EV utente
            val userBiasFactor = 2.0.pow(evBias.toDouble())
            val effectiveBaseExp = (lastExposureNs * userBiasFactor).toLong().coerceIn(expTimeRange.lower, expTimeRange.upper)
            val baseIsoSnap = lastIso.coerceIn(isoRange.lower, isoRange.upper)

            // Cattura sequenziale controllata frame-by-frame: evita lo stall del HAL Samsung S23 Ultra
            // tra esposizioni molto diverse e garantisce di non perdere MAI la foto!
            for ((idx, dEv) in evOffsets.withIndex()) {
                onStep("Scatto ${idx + 1}/$expectedFrames (${mode.label})…")
                val req = device.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                    addTarget(ir.surface)
                    set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
                    set(CaptureRequest.CONTROL_AWB_MODE, CaptureRequest.CONTROL_AWB_MODE_AUTO)
                    set(CaptureRequest.CONTROL_AWB_LOCK, true)
                    set(CaptureRequest.CONTROL_AF_MODE, CaptureRequest.CONTROL_AF_MODE_CONTINUOUS_PICTURE)

                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                        set(CaptureRequest.CONTROL_ZOOM_RATIO, currentZoom.coerceIn(zoomRange.lower, zoomRange.upper))
                    }
                    if (supportsOis) {
                        set(CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE, CaptureRequest.LENS_OPTICAL_STABILIZATION_MODE_ON)
                    }

                    // Accorgimenti anti-"acquerello/plastica" Samsung S23 Ultra
                    set(CaptureRequest.COLOR_CORRECTION_ABERRATION_MODE, CaptureRequest.COLOR_CORRECTION_ABERRATION_MODE_HIGH_QUALITY)
                    set(CaptureRequest.HOT_PIXEL_MODE, CaptureRequest.HOT_PIXEL_MODE_HIGH_QUALITY)
                    set(CaptureRequest.SHADING_MODE, CaptureRequest.SHADING_MODE_HIGH_QUALITY)
                    set(CaptureRequest.TONEMAP_MODE, CaptureRequest.TONEMAP_MODE_HIGH_QUALITY)
                    set(CaptureRequest.EDGE_MODE, CaptureRequest.EDGE_MODE_OFF)
                    set(
                        CaptureRequest.NOISE_REDUCTION_MODE,
                        if (mode == CaptureMode.PRO) CaptureRequest.NOISE_REDUCTION_MODE_HIGH_QUALITY
                        else CaptureRequest.NOISE_REDUCTION_MODE_MINIMAL
                    )

                    if (supportsManualSensor && mode != CaptureMode.PRO) {
                        set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_OFF)
                        val (expNs, iso) = computeManualExposure(effectiveBaseExp, baseIsoSnap, dEv, longCapMs)
                        set(CaptureRequest.SENSOR_EXPOSURE_TIME, expNs)
                        set(CaptureRequest.SENSOR_SENSITIVITY, iso)
                    } else {
                        set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
                        val steps = ((evBias + dEv.toFloat()) / evStep).roundToInt().coerceIn(evRange.lower, evRange.upper)
                        set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, steps)
                    }
                }.build()

                val frameLatch = CountDownLatch(1)
                captureLatch = frameLatch
                session.capture(req, null, bgHandler)
                // Attende max 2.8s per singolo frame; se uno salta non blocca lo scatto e continua!
                frameLatch.await(2800, TimeUnit.MILLISECONDS)
            }

            // Rete di sicurezza assoluta: se per assurdo 0 frame arrivati col manuale, scatta 1 frame AE auto
            if (receivedFrames == 0) {
                onStep("Recupero scatto automatico…")
                val fallbackReq = device.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE).apply {
                    addTarget(ir.surface)
                    set(CaptureRequest.CONTROL_MODE, CaptureRequest.CONTROL_MODE_AUTO)
                    set(CaptureRequest.CONTROL_AE_MODE, CaptureRequest.CONTROL_AE_MODE_ON)
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                        set(CaptureRequest.CONTROL_ZOOM_RATIO, currentZoom.coerceIn(zoomRange.lower, zoomRange.upper))
                    }
                }.build()
                val fbLatch = CountDownLatch(1)
                captureLatch = fbLatch
                expectedFrames = 1
                session.capture(fallbackReq, null, bgHandler)
                fbLatch.await(3500, TimeUnit.MILLISECONDS)
            }

            if (receivedFrames == 0) {
                throw IllegalStateException("Sensore occupato, riprova lo scatto")
            }

            onStep(
                when {
                    receivedFrames == 1 -> "Sviluppo Max-Detail JPG 100%…"
                    mode == CaptureMode.HDR3 || mode == CaptureMode.HDR5 -> "Fusione HDR Mertens C++ ($receivedFrames scatti)…"
                    mode == CaptureMode.NIGHT -> "Night Stacking anti-rumore ($receivedFrames scatti)…"
                    else -> "Sviluppo Max-Detail JPG 100%…"
                }
            )

            val rawBmp = Bitmap.createBitmap(captureSize.width, captureSize.height, Bitmap.Config.ARGB_8888)
            val nativeMode = when (mode) {
                CaptureMode.HDR3, CaptureMode.HDR5 -> HdrNative.MODE_MERTENS_HDR
                CaptureMode.NIGHT -> HdrNative.MODE_NIGHT_STACK
                CaptureMode.PRO -> HdrNative.MODE_PRO_SINGLE
            }

            val fusedOk = HdrNative.processToBitmap(sessionPtr, nativeMode, detailStrength, warmth, rawBmp)
            if (!fusedOk) {
                rawBmp.recycle()
                throw IllegalStateException("Errore elaborazione HDR nativa")
            }

            // Ruota nell'orientamento esatto dello scatto
            val rotation = (sensorOrientation + deviceOrientationDeg) % 360
            val finalBmp = if (rotation != 0) {
                val m = Matrix().apply { postRotate(rotation.toFloat()) }
                val rotated = Bitmap.createBitmap(rawBmp, 0, 0, rawBmp.width, rawBmp.height, m, true)
                rawBmp.recycle()
                rotated
            } else {
                rawBmp
            }

            onStep("Salvataggio JPG Qualità 100% in Galleria…")
            val savedUri = saveJpegMaxQuality(finalBmp, mode, effectiveBaseExp, baseIsoSnap)

            // Miniatura leggera per l'anteprima nell'angolo
            val thumb = Bitmap.createScaledBitmap(finalBmp, 160, (160f * finalBmp.height / finalBmp.width).toInt().coerceAtLeast(120), true)
            finalBmp.recycle()

            val elapsed = (System.currentTimeMillis() - t0) / 1000.0
            val summary = String.format(Locale.ITALY, "✓ %s salvata JPG 100%% (%.1fs)", mode.label, elapsed)
            SavedPhotoResult(savedUri, thumb, summary)
        } finally {
            activeSessionPtr = 0L
            onFrameProgress = null
            captureLatch = null
            HdrNative.releaseSession(sessionPtr)
            isCapturing = false
            updatePreviewRequest()
        }
    }

    private fun saveJpegMaxQuality(bmp: Bitmap, mode: CaptureMode, expNs: Long, iso: Int): Uri {
        val ts = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.US).format(Date())
        val name = "DISINT_${mode.name}_${ts}.jpg"

        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, name)
            put(MediaStore.Images.Media.MIME_TYPE, "image/jpeg")
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                put(MediaStore.Images.Media.RELATIVE_PATH, "${Environment.DIRECTORY_DCIM}/DisintCamera")
                put(MediaStore.Images.Media.IS_PENDING, 1)
            }
        }

        val resolver = context.contentResolver
        val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
            ?: throw IllegalStateException("Impossibile creare file in Galleria")

        val jpegBytes = ByteArrayOutputStream(4 * 1024 * 1024).apply {
            bmp.compress(Bitmap.CompressFormat.JPEG, 100, this)
        }.toByteArray()

        resolver.openOutputStream(uri)?.use { out ->
            out.write(jpegBytes)
            out.flush()
        }

        // Scrive metadati EXIF completi (modello, esposizione, ISO, software)
        try {
            resolver.openFileDescriptor(uri, "rw")?.use { pfd ->
                val exif = ExifInterface(pfd.fileDescriptor)
                exif.setAttribute(ExifInterface.TAG_MAKE, Build.MANUFACTURER)
                exif.setAttribute(ExifInterface.TAG_MODEL, Build.MODEL)
                exif.setAttribute(ExifInterface.TAG_SOFTWARE, "Disint Camera ${mode.label} HDR Pro")
                exif.setAttribute(ExifInterface.TAG_PHOTOGRAPHIC_SENSITIVITY, iso.toString())
                exif.setAttribute(ExifInterface.TAG_EXPOSURE_TIME, (expNs / 1_000_000_000.0).toString())
                exif.saveAttributes()
            }
        } catch (_: Exception) {}

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            val done = ContentValues().apply { put(MediaStore.Images.Media.IS_PENDING, 0) }
            resolver.update(uri, done, null, null)
        }
        return uri
    }

    fun closeCamera() {
        try { captureSession?.close() } catch (_: Exception) {}
        captureSession = null
        try { cameraDevice?.close() } catch (_: Exception) {}
        cameraDevice = null
        try { imageReader?.close() } catch (_: Exception) {}
        imageReader = null
    }

    private fun formatShutter(ns: Long): String {
        if (ns <= 0) return "AUTO"
        val sec = ns / 1_000_000_000.0
        return if (sec >= 0.5) String.format(Locale.US, "%.1fs", sec)
        else "1/${(1.0 / sec).roundToInt().coerceAtLeast(1)}s"
    }
}

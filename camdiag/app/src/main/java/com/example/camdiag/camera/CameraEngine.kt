package com.example.camdiag.camera

import android.content.Context
import android.graphics.ImageFormat
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.DngCreator
import android.hardware.camera2.TotalCaptureResult
import android.media.Image
import android.media.ImageReader
import android.os.Handler
import android.os.HandlerThread
import android.util.Range
import android.util.Size
import android.view.Surface
import android.view.SurfaceHolder
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorService
import java.util.concurrent.Executors

data class Capabilities(
    val cameraId: String,
    val level: Int,
    val manualSensor: Boolean,
    val rawSupported: Boolean,
    val isoRange: Range<Int>,
    val expRange: Range<Long>,
    val evRange: Range<Int>,
    val evStep: Float,
    val minFocus: Float,
    val awbModes: IntArray,
    val sensorOrientation: Int,
    val previewSize: Size,
    val jpegSize: Size,
    val rawSize: Size?,
    val analysisSize: Size,
    val fpsRange: Range<Int>
)

/**
 * Motor Camera2. Toda a comunicação com o hardware acontece na thread [handler].
 * Os callbacks de [Listener] chegam nessa thread; quem for mexer na interface deve voltar para a thread principal.
 */
class CameraEngine(private val context: Context, private val listener: Listener) {

    interface Listener {
        fun onCapabilities(caps: Capabilities)
        fun onStreams(description: String)
        fun onHistogram(bins: IntArray)
        fun onMessage(text: String)
        fun onError(text: String)
        fun onApplied(iso: Int, exposureNs: Long, aeMode: Int)
    }

    private var pendingApply = false
    private var lastReport = 0L
    private var lastHeal = 0L
    private var planIndex = 0
    private var reqIso = -1
    private var reqExp = -1L
    private var reqAt = 0L
    private var recoveries = 0
    private var lastRecovery = 0L
    private var reopenPending = false
    private var pendingFormat: CaptureFormat? = null
    private var planName = ""

    private val manager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private val thread = HandlerThread("camdiag-camera").apply { start() }
    private val handler = Handler(thread.looper)
    private val io: ExecutorService = Executors.newSingleThreadExecutor()
    private val results = ConcurrentHashMap<Long, TotalCaptureResult>()

    private var device: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var chars: CameraCharacteristics? = null
    private var caps: Capabilities? = null
    private var preview: Surface? = null
    private var yuv: ImageReader? = null
    private var jpeg: ImageReader? = null
    private var raw: ImageReader? = null
    private var inSession: List<Surface> = emptyList()
    private var settings = CameraSettings()
    private var sensorOrientation = 90
    private var displayDeg = 0
    private var openId: String? = null
    private var generation = 0
    private var retries = 0

    companion object {
        fun backCameras(context: Context): List<String> {
            val m = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
            return try {
                m.cameraIdList.filter { id ->
                    m.getCameraCharacteristics(id).get(CameraCharacteristics.LENS_FACING) ==
                        CameraCharacteristics.LENS_FACING_BACK
                }
            } catch (e: Exception) {
                emptyList()
            }
        }

        fun previewSizeFor(context: Context, id: String): Size {
            val m = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
            return try {
                val map = m.getCameraCharacteristics(id).get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
                pickSize(map?.getOutputSizes(SurfaceHolder::class.java), 1440, 4.0 / 3) ?: Size(1440, 1080)
            } catch (e: Exception) {
                Size(1440, 1080)
            }
        }

        private fun pickSize(sizes: Array<Size>?, maxW: Int, aspect: Double? = null): Size? {
            if (sizes == null || sizes.isEmpty()) return null
            val fit = sizes.filter { it.width <= maxW }.ifEmpty { sizes.toList() }
            val byAspect = if (aspect == null) fit else
                fit.filter { kotlin.math.abs(it.width.toDouble() / it.height - aspect) < 0.02 }.ifEmpty { fit }
            return byAspect.maxByOrNull { it.width.toLong() * it.height }
        }
    }

    // ---------------------------------------------------------------- API pública

    fun open(id: String, surface: Surface, displayDegrees: Int) {
        handler.post {
            // Já está aberta (ou abrindo) esta mesma câmera: não abre de novo, senão o sistema derruba a anterior.
            if (openId == id) {
                displayDeg = displayDegrees
                return@post
            }
            val hadCamera = device != null || session != null
            generation++
            val gen = generation
            retries = 0
            closeInternal()
            handler.postDelayed({ if (gen == generation) doOpen(id, surface, displayDegrees) }, if (hadCamera) 500L else 0L)
        }
    }

    fun stop() {
        handler.post {
            generation++
            pendingFormat = null
            reopenPending = false
            closeInternal()
        }
    }

    fun release() {
        handler.post {
            closeInternal()
            thread.quitSafely()
        }
        io.shutdown()
    }

    /** Junta os ajustes rápidos (arrastar slider) em no máximo um pedido a cada 30 ms. */
    fun setSettings(s: CameraSettings) {
        handler.post {
            settings = s
            if (!pendingApply) {
                pendingApply = true
                handler.postDelayed({
                    pendingApply = false
                    startRepeating()
                }, 30L)
            }
            // O sensor deste aparelho só aplica ajustes de verdade ao reabrir a câmera.
            // Então, depois de soltar o slider, reabre a câmera com os ajustes novos.
            if (session != null) {
                reopenPending = true
                handler.removeCallbacks(reopenRunnable)
                handler.postDelayed(reopenRunnable, 350L)
            }
        }
    }

    private val reopenRunnable = Runnable {
        val id = openId ?: return@Runnable
        val s = preview ?: return@Runnable
        reopenPending = false
        generation++
        val gen = generation
        closeInternal()
        handler.postDelayed({ if (gen == generation) doOpen(id, s, displayDeg) }, 300L)
    }

    /** Se a câmera estiver reabrindo, guarda o disparo e executa quando a sessão estiver pronta. */
    fun capture(format: CaptureFormat) {
        handler.post {
            if (reopenPending || device == null || session == null) {
                pendingFormat = format
                listener.onMessage("Aguardando a câmera para disparar...")
                return@post
            }
            doCapture(format)
        }
    }

    private fun doCapture(format: CaptureFormat) {
        handler.post {
            val cam = device
            val s = session
            if (cam == null || s == null) {
                listener.onError("Câmera não está pronta")
                return@post
            }
            val wantJpeg = format != CaptureFormat.RAW
            val wantRaw = format != CaptureFormat.JPEG
            val jSurf = jpeg?.surface
            val rSurf = raw?.surface
            if (wantJpeg && (jSurf == null || !inSession.contains(jSurf))) {
                listener.onError("JPEG indisponível nesta sessão")
                return@post
            }
            if (wantRaw && (rSurf == null || !inSession.contains(rSurf))) {
                listener.onError("RAW indisponível (sessão atual: $planName)")
                return@post
            }
            try {
                val b = cam.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE)
                if (wantJpeg) b.addTarget(jSurf!!)
                if (wantRaw) b.addTarget(rSurf!!)
                applySettings(b, settings)
                b.set(CaptureRequest.JPEG_ORIENTATION, jpegOrientation())
                b.set(CaptureRequest.JPEG_QUALITY, 95.toByte())
                s.capture(b.build(), resultCallback, handler)
            } catch (e: Exception) {
                listener.onError("Captura: ${e.message}")
            }
        }
    }

    // ---------------------------------------------------------------- abertura e sessão

    private fun doOpen(id: String, surface: Surface, displayDegrees: Int) {
        try {
            openId = id
            val c = manager.getCameraCharacteristics(id)
            chars = c
            displayDeg = displayDegrees
            preview = surface
            val built = buildCaps(id, c)
            caps = built
            sensorOrientation = built.sensorOrientation
            createReaders(built)
            listener.onCapabilities(built)
            manager.openCamera(id, deviceCallback, handler)
        } catch (e: Exception) {
            openId = null
            listener.onError("Abrir câmera: ${e.message}")
        }
    }

    private val deviceCallback = object : CameraDevice.StateCallback() {
        override fun onOpened(camera: CameraDevice) {
            if (openId == null) {
                // Foi parada enquanto abria: fecha sem usar.
                camera.close()
                return
            }
            device = camera
            retries = 0
            createSession(camera, 0)
        }

        override fun onDisconnected(camera: CameraDevice) {
            handleLoss(camera, "Câmera desconectada pelo sistema")
        }

        override fun onError(camera: CameraDevice, error: Int) {
            handleLoss(camera, "Erro da câmera: ${errorName(error)}")
        }
    }

    /** Eventos de câmera antiga são ignorados. Em queda real, tenta reabrir até 2 vezes antes de avisar. */
    private fun handleLoss(camera: CameraDevice, message: String) {
        val isCurrent = camera === device
        try { camera.close() } catch (e: Exception) { }
        if (!isCurrent && device != null) return
        device = null
        session = null
        inSession = emptyList()
        val id = openId
        openId = null
        val s = preview
        if (id != null && s != null && retries < 2) {
            retries++
            listener.onMessage("$message. Reabrindo (${retries}/2)...")
            val gen = generation
            handler.postDelayed({ if (gen == generation) doOpen(id, s, displayDeg) }, 1000L)
        } else {
            listener.onError(message)
        }
    }

    private fun errorName(code: Int): String = when (code) {
        CameraDevice.StateCallback.ERROR_CAMERA_IN_USE -> "câmera em uso por outro app (código 1)"
        CameraDevice.StateCallback.ERROR_MAX_CAMERAS_IN_USE -> "limite de câmeras abertas (código 2)"
        CameraDevice.StateCallback.ERROR_CAMERA_DISABLED -> "câmera desativada pela política do aparelho (código 3)"
        CameraDevice.StateCallback.ERROR_CAMERA_DEVICE -> "falha no hardware da câmera (código 4)"
        CameraDevice.StateCallback.ERROR_CAMERA_SERVICE -> "falha no serviço de câmera (código 5)"
        else -> "código $code"
    }

    /** Ordem de tentativa: do mais completo ao mais simples. O aparelho aceita ou recusa cada combinação. */
    private fun plans(): List<Pair<String, List<Surface>>> {
        val p = preview ?: return emptyList()
        val y = yuv?.surface
        val j = jpeg?.surface
        val r = raw?.surface
        val out = mutableListOf<Pair<String, List<Surface>>>()
        if (r != null) out += "preview+análise+JPEG+RAW" to listOfNotNull(p, y, j, r)
        out += "preview+análise+JPEG" to listOfNotNull(p, y, j)
        out += "preview+JPEG" to listOfNotNull(p, j)
        out += "preview" to listOf(p)
        return out
    }

    private fun createSession(cam: CameraDevice, index: Int) {
        val options = plans()
        if (index >= options.size) {
            listener.onError("Nenhuma combinação de streams foi aceita pelo aparelho")
            return
        }
        val (name, surfaces) = options[index]
        planIndex = index
        planName = name
        inSession = surfaces
        try {
            cam.createCaptureSession(surfaces, object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(s: CameraCaptureSession) {
                    session = s
                    listener.onStreams(name)
                    startRepeating()
                    pendingFormat?.let { f ->
                        pendingFormat = null
                        handler.postDelayed({ doCapture(f) }, 250L)
                    }
                }

                override fun onConfigureFailed(s: CameraCaptureSession) {
                    listener.onMessage("'$name' recusado, tentando outra combinação")
                    createSession(cam, index + 1)
                }
            }, handler)
        } catch (e: Exception) {
            listener.onError("Sessão: ${e.message}")
        }
    }

    /** Recria só a sessão (sem reabrir a câmera), o mesmo efeito que voltar do diagnóstico. */
    private fun recreateSession() {
        val cam = device ?: return
        try { session?.close() } catch (e: Exception) { }
        session = null
        inSession = emptyList()
        createSession(cam, planIndex)
    }

    private fun startRepeating() {
        val cam = device ?: return
        val s = session ?: return
        val p = preview ?: return
        try {
            val b = cam.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW)
            b.addTarget(p)
            yuv?.surface?.let { if (inSession.contains(it)) b.addTarget(it) }
            applySettings(b, settings)
            val c = caps
            if (settings.manualExposure && c != null) {
                reqIso = settings.iso.coerceIn(c.isoRange.lower, c.isoRange.upper)
                reqExp = settings.exposureNs.coerceIn(c.expRange.lower, c.expRange.upper)
                reqAt = System.currentTimeMillis()
            } else {
                reqIso = -1
            }
            s.setRepeatingRequest(b.build(), resultCallback, handler)
        } catch (e: Exception) {
            listener.onError("Preview: ${e.message}")
        }
    }

    // ---------------------------------------------------------------- controles

    private fun applySettings(b: CaptureRequest.Builder, s: CameraSettings) {
        val c = caps ?: return
        b.set(CaptureRequest.CONTROL_MODE, CameraMetadata.CONTROL_MODE_AUTO)

        if (s.manualExposure) {
            b.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_OFF)
            b.set(CaptureRequest.SENSOR_SENSITIVITY, s.iso.coerceIn(c.isoRange.lower, c.isoRange.upper))
            b.set(CaptureRequest.SENSOR_EXPOSURE_TIME, s.exposureNs.coerceIn(c.expRange.lower, c.expRange.upper))
        } else {
            b.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_ON)
            val step = if (c.evStep > 0f) c.evStep else 0.5f
            val comp = Math.round(s.evStops / step).coerceIn(c.evRange.lower, c.evRange.upper)
            b.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, comp)
        }

        val afModes = chars?.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES) ?: IntArray(0)
        if (s.autoFocus && afModes.contains(CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_PICTURE)) {
            b.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
        } else {
            b.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_OFF)
            b.set(CaptureRequest.LENS_FOCUS_DISTANCE, s.focusFraction.coerceIn(0f, 1f) * c.minFocus)
        }

        b.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, c.fpsRange)
        if (c.awbModes.contains(s.awbMode)) {
            b.set(CaptureRequest.CONTROL_AWB_MODE, s.awbMode)
        }
    }

    private fun jpegOrientation(): Int = ((sensorOrientation - displayDeg) % 360 + 360) % 360

    private fun exifOrientation(deg: Int): Int = when (deg) {
        90 -> 6
        180 -> 3
        270 -> 8
        else -> 1
    }

    private val resultCallback = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureCompleted(s: CameraCaptureSession, request: CaptureRequest, result: TotalCaptureResult) {
            val ts = result.get(CaptureResult.SENSOR_TIMESTAMP) ?: return
            results[ts] = result
            val now = System.currentTimeMillis()
            val iso = result.get(CaptureResult.SENSOR_SENSITIVITY)
            val exp = result.get(CaptureResult.SENSOR_EXPOSURE_TIME)
            val ae = result.get(CaptureResult.CONTROL_AE_MODE)
            if (now - lastReport > 150 && iso != null && exp != null && ae != null) {
                lastReport = now
                listener.onApplied(iso, exp, ae)
            }
            // Verifica se o valor pedido foi aplicado. Se não foi depois de 600 ms, recria a sessão (até 3 vezes).
            if (reqIso > 0 && iso != null && exp != null) {
                val isoTol = maxOf(5, reqIso / 10)
                val expTol = reqExp / 10 + 1000L
                val applied = kotlin.math.abs(iso - reqIso) <= isoTol && kotlin.math.abs(exp - reqExp) <= expTol
                if (applied) {
                    recoveries = 0
                } else if (now - reqAt > 600 && now - lastRecovery > 3000 && recoveries < 3) {
                    lastRecovery = now
                    recoveries++
                    reqIso = -1
                    handler.post { recreateSession() }
                }
            }
            // Se o sensor voltou sozinho para o automático, reenvia o manual (no máximo a cada 500 ms).
            if (settings.manualExposure && ae == CameraMetadata.CONTROL_AE_MODE_ON && now - lastHeal > 500) {
                lastHeal = now
                handler.post { startRepeating() }
            }
            if (results.size > 40) {
                results.keys.sorted().take(results.size - 20).forEach { results.remove(it) }
            }
        }
    }

    // ---------------------------------------------------------------- leitores de imagem

    private fun createReaders(c: Capabilities) {
        closeReaders()
        yuv = ImageReader.newInstance(c.analysisSize.width, c.analysisSize.height, ImageFormat.YUV_420_888, 3).also {
            it.setOnImageAvailableListener({ r -> onYuv(r) }, handler)
        }
        jpeg = ImageReader.newInstance(c.jpegSize.width, c.jpegSize.height, ImageFormat.JPEG, 3).also {
            it.setOnImageAvailableListener({ r -> onJpeg(r) }, handler)
        }
        raw = c.rawSize?.let { size ->
            ImageReader.newInstance(size.width, size.height, ImageFormat.RAW_SENSOR, 3).also {
                it.setOnImageAvailableListener({ r -> onRaw(r) }, handler)
            }
        }
    }

    private fun closeReaders() {
        yuv?.close(); yuv = null
        jpeg?.close(); jpeg = null
        raw?.close(); raw = null
    }

    private fun onYuv(r: ImageReader) {
        val img = r.acquireLatestImage() ?: return
        try {
            val plane = img.planes[0]
            val buf = plane.buffer
            val rowStride = plane.rowStride
            val pixStride = plane.pixelStride
            val bins = IntArray(256)
            var y = 0
            while (y < img.height) {
                val row = y * rowStride
                var x = 0
                while (x < img.width) {
                    bins[buf.get(row + x * pixStride).toInt() and 0xFF]++
                    x += 4
                }
                y += 4
            }
            listener.onHistogram(bins)
        } catch (e: Exception) {
            listener.onError("Análise: ${e.message}")
        } finally {
            img.close()
        }
    }

    private fun onJpeg(r: ImageReader) {
        val img = r.acquireNextImage() ?: return
        try {
            val buf = img.planes[0].buffer
            val bytes = ByteArray(buf.remaining())
            buf.get(bytes)
            io.execute { listener.onMessage(Storage.saveBytes(context, "jpg", "image/jpeg", bytes)) }
        } catch (e: Exception) {
            listener.onError("JPEG: ${e.message}")
        } finally {
            img.close()
        }
    }

    private fun onRaw(r: ImageReader) {
        val img = r.acquireNextImage() ?: return
        writeRaw(img, 0)
    }

    /** O RAW chega antes ou depois do resultado da captura; espera até ~1 s pelo resultado correspondente. */
    private fun writeRaw(img: Image, tries: Int) {
        val result = results.remove(img.timestamp)
        if (result == null) {
            if (tries < 40) {
                handler.postDelayed({ writeRaw(img, tries + 1) }, 25L)
            } else {
                img.close()
                listener.onError("RAW sem metadados de captura")
            }
            return
        }
        val c = chars
        if (c == null) {
            img.close()
            listener.onError("RAW: características indisponíveis")
            return
        }
        val exif = exifOrientation(jpegOrientation())
        io.execute {
            try {
                val name = Storage.stamp() + ".dng"
                val uri = Storage.newUri(context, name, "image/x-adobe-dng")
                    ?: throw IllegalStateException("não foi possível criar o arquivo")
                val dng = DngCreator(c, result)
                try {
                    dng.setOrientation(exif)
                    context.contentResolver.openOutputStream(uri)?.use { out -> dng.writeImage(out, img) }
                } finally {
                    dng.close()
                }
                listener.onMessage("Salvo: $name")
            } catch (e: Exception) {
                listener.onError("RAW: ${e.message}")
            } finally {
                img.close()
            }
        }
    }

    // ---------------------------------------------------------------- capacidades

    private fun buildCaps(id: String, c: CameraCharacteristics): Capabilities {
        val level = c.get(CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL) ?: -1
        val capArr = c.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: IntArray(0)
        val map = c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
        val rawSupported = capArr.contains(CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_RAW)
        val manual = capArr.contains(CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR)
        val isoRange: Range<Int> = c.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE) ?: Range(100, 3200)
        val expRange: Range<Long> = c.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)
            ?: Range(125_000L, 1_000_000_000L)
        val evRange: Range<Int> = c.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE) ?: Range(0, 0)
        val evStep: Float = c.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP)?.let { r ->
            if (r.denominator != 0) r.numerator.toFloat() / r.denominator else 0.5f
        } ?: 0.5f
        val minFocus: Float = c.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f
        val awb = c.get(CameraCharacteristics.CONTROL_AWB_AVAILABLE_MODES)
            ?: intArrayOf(CameraMetadata.CONTROL_AWB_MODE_AUTO)
        val orientation = c.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
        // Maior taxa de quadros até 30 fps: quadros mais curtos encurtam o atraso até o sensor aplicar o ajuste.
        val fpsRanges = c.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
        val fps: Range<Int> = fpsRanges?.filter { it.upper <= 30 }?.maxByOrNull { it.upper * 100 + it.lower }
            ?: fpsRanges?.maxByOrNull { it.upper }
            ?: Range(15, 30)

        val previewS = pickSize(map?.getOutputSizes(SurfaceHolder::class.java), 1440, 4.0 / 3) ?: Size(1440, 1080)
        val jpegS = pickSize(map?.getOutputSizes(ImageFormat.JPEG), Int.MAX_VALUE) ?: Size(3264, 2448)
        val rawS = if (rawSupported) pickSize(map?.getOutputSizes(ImageFormat.RAW_SENSOR), Int.MAX_VALUE) else null
        val analysisS = pickSize(map?.getOutputSizes(ImageFormat.YUV_420_888), 800, 4.0 / 3) ?: Size(640, 480)

        return Capabilities(
            cameraId = id,
            level = level,
            manualSensor = manual,
            rawSupported = rawSupported && rawS != null,
            isoRange = isoRange,
            expRange = expRange,
            evRange = evRange,
            evStep = evStep,
            minFocus = minFocus,
            awbModes = awb,
            sensorOrientation = orientation,
            previewSize = previewS,
            jpegSize = jpegS,
            rawSize = rawS,
            analysisSize = analysisS,
            fpsRange = fps
        )
    }

    // ---------------------------------------------------------------- encerramento

    private fun closeInternal() {
        openId = null
        try { session?.close() } catch (e: Exception) { }
        session = null
        try { device?.close() } catch (e: Exception) { }
        device = null
        closeReaders()
        inSession = emptyList()
        results.clear()
    }
}

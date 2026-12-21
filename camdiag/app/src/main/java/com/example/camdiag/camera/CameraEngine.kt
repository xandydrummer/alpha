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
import java.util.concurrent.Executors
import kotlin.math.abs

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
    val jpegSize: Size,        // maior JPEG (inclui alta resolução)
    val jpegStdSize: Size,     // maior JPEG da lista padrão
    val rawSize: Size?,        // maior RAW (inclui alta resolução)
    val rawStdSize: Size?,     // maior RAW da lista padrão
    val analysisSize: Size,
    val fpsRange: Range<Int>
)

/**
 * Motor Camera2 com uma única sessão por câmera.
 * Os ajustes são aplicados com setRepeatingRequest, sem reabrir a câmera.
 * Toda a lógica roda na thread [handler]; os callbacks de [Listener] também chegam nela.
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

    private val manager = context.getSystemService(Context.CAMERA_SERVICE) as CameraManager
    private val thread = HandlerThread("camdiag-camera").apply { start() }
    private val handler = Handler(thread.looper)
    private val io = Executors.newSingleThreadExecutor()
    private val results = ConcurrentHashMap<Long, TotalCaptureResult>()

    // Estado pedido pela tela
    private var wantedId: String? = null
    private var wantedSurface: Surface? = null
    private var displayDeg = 0

    // Estado real do hardware
    private var currentId: String? = null
    private var currentSurface: Surface? = null
    private var device: CameraDevice? = null
    private var closingDevice: CameraDevice? = null
    private var opening = false
    private var session: CameraCaptureSession? = null
    private var ready = false
    private var retries = 0

    private var caps: Capabilities? = null
    private var chars: CameraCharacteristics? = null
    private var preview: Surface? = null
    private var yuv: ImageReader? = null
    private var jpeg: ImageReader? = null
    private var raw: ImageReader? = null
    private var inSession: List<Surface> = emptyList()
    private var planName = ""
    private var sensorOrientation = 90

    private var settings = CameraSettings()
    private var pendingFormat: CaptureFormat? = null
    private var applyScheduled = false
    private var lastReport = 0L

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
                fit.filter { abs(it.width.toDouble() / it.height - aspect) < 0.02 }.ifEmpty { fit }
            return byAspect.maxByOrNull { it.width.toLong() * it.height }
        }

        private fun pickMax(sizes: Array<Size>?): Size? = sizes?.maxByOrNull { it.width.toLong() * it.height }
    }

    // ---------------------------------------------------------------- API pública (qualquer thread)

    fun open(id: String, surface: Surface, displayDegrees: Int) {
        handler.post {
            wantedId = id
            wantedSurface = surface
            displayDeg = displayDegrees
            reconcile()
        }
    }

    fun stop() {
        handler.post {
            wantedId = null
            wantedSurface = null
            pendingFormat = null
            teardown()
        }
    }

    fun release() {
        handler.post {
            wantedId = null
            wantedSurface = null
            teardown()
            thread.quitSafely()
        }
        io.shutdown()
    }

    fun setSettings(s: CameraSettings) {
        handler.post {
            settings = s
            if (ready) scheduleApply()
        }
    }

    fun capture(format: CaptureFormat) {
        handler.post {
            if (!ready) {
                pendingFormat = format
                listener.onMessage("Aguardando a câmera para disparar...")
            } else {
                doCapture(format)
            }
        }
    }

    // ---------------------------------------------------------------- abrir e fechar

    /** Faz o hardware bater com o pedido: abre, fecha ou troca a câmera conforme necessário. */
    private fun reconcile() {
        val id = wantedId
        val surf = wantedSurface
        if (id == null || surf == null) {
            teardown()
            return
        }
        if (opening || closingDevice != null) return
        if (device != null && currentId == id && currentSurface === surf) return
        if (device != null || session != null) {
            teardown() // quando fechar, onClosed chama reconcile de novo
            return
        }
        val c = try {
            manager.getCameraCharacteristics(id)
        } catch (e: Exception) {
            listener.onError("Câmera $id: ${e.message}")
            return
        }
        chars = c
        val built = buildCaps(id, c)
        caps = built
        sensorOrientation = built.sensorOrientation
        preview = surf
        currentId = id
        currentSurface = surf
        listener.onCapabilities(built)
        opening = true
        try {
            manager.openCamera(id, deviceCallback, handler)
        } catch (e: Exception) {
            opening = false
            listener.onError("Abrir câmera: ${e.message}")
        }
    }

    /** Fecha sessão, leitores e câmera. O fechamento é assíncrono: reconcile() roda ao terminar. */
    private fun teardown() {
        try { session?.close() } catch (e: Exception) { }
        session = null
        ready = false
        preview = null
        closeReaders()
        inSession = emptyList()
        results.clear()
        currentId = null
        currentSurface = null
        val d = device
        device = null
        if (d != null) {
            closingDevice = d
            try { d.close() } catch (e: Exception) { }
            // Segurança: se onClosed nunca chegar, libera depois de 1,5 s.
            handler.postDelayed({
                if (closingDevice === d) {
                    closingDevice = null
                    reconcile()
                }
            }, 1500L)
        }
    }

    private val deviceCallback = object : CameraDevice.StateCallback() {
        override fun onOpened(camera: CameraDevice) {
            opening = false
            if (wantedId == null || camera.id != currentId || wantedSurface !== currentSurface) {
                closingDevice = camera
                try { camera.close() } catch (e: Exception) { }
                return
            }
            device = camera
            val c = caps ?: return
            val modes = if (c.jpegSize != c.jpegStdSize || c.rawSize != c.rawStdSize) listOf(true, false) else listOf(false)
            attempt(camera, c, modes, 0, 0)
        }

        override fun onDisconnected(camera: CameraDevice) {
            opening = false
            if (camera === device) {
                listener.onError("Câmera desconectada pelo sistema")
                teardown()
            } else {
                try { camera.close() } catch (e: Exception) { }
            }
        }

        override fun onError(camera: CameraDevice, error: Int) {
            opening = false
            retries++
            listener.onError("Erro da câmera: ${errorName(error)}")
            device = null
            try { camera.close() } catch (e: Exception) { }
            teardown()
            if (retries <= 2 && wantedId != null) {
                handler.postDelayed({ reconcile() }, 1000L)
            }
        }

        override fun onClosed(camera: CameraDevice) {
            if (camera === closingDevice) {
                closingDevice = null
                reconcile()
            }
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

    // ---------------------------------------------------------------- sessão

    /** Streams possíveis, do mais completo ao mais simples. O aparelho aceita ou recusa cada combinação. */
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

    /** Tenta cada modo (alta resolução primeiro) e cada combinação até uma ser aceita. */
    private fun attempt(cam: CameraDevice, c: Capabilities, modes: List<Boolean>, mi: Int, pi: Int) {
        if (device !== cam) return
        if (mi >= modes.size) {
            listener.onError("Nenhuma combinação de streams foi aceita pelo aparelho")
            teardown()
            wantedId = null
            return
        }
        val high = modes[mi]
        if (pi == 0) buildReaders(c, high)
        val list = plans()
        if (pi >= list.size) {
            attempt(cam, c, modes, mi + 1, 0)
            return
        }
        val (name, surfaces) = list[pi]
        inSession = surfaces
        planName = name + if (high) " · máx" else " · padrão"
        try {
            cam.createCaptureSession(surfaces, object : CameraCaptureSession.StateCallback() {
                override fun onConfigured(s: CameraCaptureSession) {
                    if (device !== cam) {
                        try { s.close() } catch (e: Exception) { }
                        return
                    }
                    session = s
                    ready = true
                    retries = 0
                    listener.onStreams(describe(c, high))
                    applyNow()
                    pendingFormat?.let { f ->
                        pendingFormat = null
                        handler.postDelayed({ doCapture(f) }, 250L)
                    }
                }

                override fun onConfigureFailed(s: CameraCaptureSession) {
                    attempt(cam, c, modes, mi, pi + 1)
                }
            }, handler)
        } catch (e: Exception) {
            attempt(cam, c, modes, mi, pi + 1)
        }
    }

    private fun describe(c: Capabilities, high: Boolean): String {
        val j = if (high) c.jpegSize else c.jpegStdSize
        val r = if (high) c.rawSize else c.rawStdSize
        return "$planName · JPEG ${j.width}x${j.height}" + (r?.let { " · RAW ${it.width}x${it.height}" } ?: "")
    }

    private fun buildReaders(c: Capabilities, high: Boolean) {
        closeReaders()
        val jSize = if (high) c.jpegSize else c.jpegStdSize
        val rSize = if (high) c.rawSize else c.rawStdSize
        yuv = ImageReader.newInstance(c.analysisSize.width, c.analysisSize.height, ImageFormat.YUV_420_888, 3).also {
            it.setOnImageAvailableListener({ r -> onYuv(r) }, handler)
        }
        jpeg = ImageReader.newInstance(jSize.width, jSize.height, ImageFormat.JPEG, 3).also {
            it.setOnImageAvailableListener({ r -> onJpeg(r) }, handler)
        }
        // RAW em alta resolução ocupa muita memória: poucas imagens ao mesmo tempo.
        raw = if (rSize != null) {
            ImageReader.newInstance(rSize.width, rSize.height, ImageFormat.RAW_SENSOR, 2).also {
                it.setOnImageAvailableListener({ r -> onRaw(r) }, handler)
            }
        } else null
    }

    private fun closeReaders() {
        yuv?.close(); yuv = null
        jpeg?.close(); jpeg = null
        raw?.close(); raw = null
    }

    // ---------------------------------------------------------------- ajustes (sem reabrir)

    private fun scheduleApply() {
        if (applyScheduled) return
        applyScheduled = true
        handler.postDelayed({
            applyScheduled = false
            applyNow()
        }, 16L)
    }

    private fun applyNow() {
        val cam = device ?: return
        val s = session ?: return
        val p = preview ?: return
        if (!ready) return
        try {
            val b = cam.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW)
            b.addTarget(p)
            yuv?.surface?.let { if (inSession.contains(it)) b.addTarget(it) }
            applySettings(b, settings)
            s.setRepeatingRequest(b.build(), resultCallback, handler)
        } catch (e: Exception) {
            listener.onError("Ajuste: ${e.message}")
        }
    }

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

        b.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, c.fpsRange)

        val afModes = chars?.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES) ?: IntArray(0)
        if (s.autoFocus && afModes.contains(CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_PICTURE)) {
            b.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
        } else {
            b.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_OFF)
            b.set(CaptureRequest.LENS_FOCUS_DISTANCE, s.focusFraction.coerceIn(0f, 1f) * c.minFocus)
        }

        if (c.awbModes.contains(s.awbMode)) {
            b.set(CaptureRequest.CONTROL_AWB_MODE, s.awbMode)
        }
    }

    // ---------------------------------------------------------------- disparo

    private fun doCapture(format: CaptureFormat) {
        val cam = device
        val s = session
        if (cam == null || s == null || !ready) {
            listener.onError("Câmera não está pronta")
            return
        }
        val wantJpeg = format != CaptureFormat.RAW
        val wantRaw = format != CaptureFormat.JPEG
        val j = jpeg?.surface
        val r = raw?.surface
        if (wantJpeg && (j == null || !inSession.contains(j))) {
            listener.onError("JPEG indisponível (sessão atual: $planName)")
            return
        }
        if (wantRaw && (r == null || !inSession.contains(r))) {
            listener.onError("RAW indisponível (sessão atual: $planName)")
            return
        }
        try {
            val b = cam.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE)
            if (wantJpeg && j != null) b.addTarget(j)
            if (wantRaw && r != null) b.addTarget(r)
            applySettings(b, settings)
            b.set(CaptureRequest.JPEG_ORIENTATION, jpegOrientation())
            b.set(CaptureRequest.JPEG_QUALITY, 95.toByte())
            s.capture(b.build(), resultCallback, handler)
        } catch (e: Exception) {
            listener.onError("Captura: ${e.message}")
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
            if (results.size > 40) {
                results.keys.sorted().take(results.size - 20).forEach { results.remove(it) }
            }
            val now = System.currentTimeMillis()
            if (now - lastReport > 150) {
                val iso = result.get(CaptureResult.SENSOR_SENSITIVITY)
                val exp = result.get(CaptureResult.SENSOR_EXPOSURE_TIME)
                val ae = result.get(CaptureResult.CONTROL_AE_MODE)
                if (iso != null && exp != null && ae != null) {
                    lastReport = now
                    listener.onApplied(iso, exp, ae)
                }
            }
        }
    }

    // ---------------------------------------------------------------- leitores de imagem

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

    /** O RAW pode chegar antes ou depois do resultado da captura; espera até ~1 s pelo resultado. */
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

        val fpsRanges = c.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)
        val fps: Range<Int> = fpsRanges?.filter { it.upper <= 30 }?.maxByOrNull { it.upper * 100 + it.lower }
            ?: fpsRanges?.maxByOrNull { it.upper }
            ?: Range(15, 30)

        val previewS = pickSize(map?.getOutputSizes(SurfaceHolder::class.java), 1440, 4.0 / 3) ?: Size(1440, 1080)

        // JPEG: maior tamanho entre a lista padrão e a de alta resolução.
        val jpegStd = pickMax(map?.getOutputSizes(ImageFormat.JPEG)) ?: Size(3264, 2448)
        val jpegHigh = pickMax(map?.getHighResolutionOutputSizes(ImageFormat.JPEG))
        val jpegMax = listOfNotNull(jpegStd, jpegHigh).maxByOrNull { it.width.toLong() * it.height } ?: jpegStd

        // RAW: idem, se o aparelho tiver.
        val rawStd = if (rawSupported) pickMax(map?.getOutputSizes(ImageFormat.RAW_SENSOR)) else null
        val rawHigh = if (rawSupported) pickMax(map?.getHighResolutionOutputSizes(ImageFormat.RAW_SENSOR)) else null
        val rawMax = listOfNotNull(rawStd, rawHigh).maxByOrNull { it.width.toLong() * it.height }

        val analysisS = pickSize(map?.getOutputSizes(ImageFormat.YUV_420_888), 800, 4.0 / 3) ?: Size(640, 480)

        return Capabilities(
            cameraId = id,
            level = level,
            manualSensor = manual,
            rawSupported = rawSupported && rawMax != null,
            isoRange = isoRange,
            expRange = expRange,
            evRange = evRange,
            evStep = evStep,
            minFocus = minFocus,
            awbModes = awb,
            sensorOrientation = orientation,
            previewSize = previewS,
            jpegSize = jpegMax,
            jpegStdSize = jpegStd,
            rawSize = rawMax,
            rawStdSize = rawStd,
            analysisSize = analysisS,
            fpsRange = fps
        )
    }
}

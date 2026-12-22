package com.xandydrummer.camerapro

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCaptureSession
import android.hardware.camera2.CameraDevice
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureFailure
import android.hardware.camera2.CaptureRequest
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.MeteringRectangle
import android.hardware.camera2.params.OutputConfiguration
import android.hardware.camera2.params.SessionConfiguration
import android.media.ImageReader
import android.os.Build
import android.os.Handler
import android.os.HandlerThread
import android.os.Looper
import android.os.Process
import android.os.SystemClock
import android.util.Size
import android.view.Surface
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.abs
import kotlin.math.max

/**
 * Controle da câmera.
 *
 * Três decisões sustentam a velocidade e a confiança:
 *  1. A prévia pede uma única saída e nunca usa exposição longa (ver [Exposure.forPreview]).
 *  2. Cada formato usa só a combinação de saídas que o Android garante; nada de quatro ao mesmo tempo.
 *  3. Toda captura tem prazo e tratamento de falha. Se um jeito não funciona no aparelho, o próximo
 *     é tentado sozinho e o que deu certo fica guardado para as próximas fotos.
 *
 * Tudo que mexe na câmera roda na thread "camera". Os avisos de [Events] chegam na thread principal.
 */
class CameraEngine(private val context: Context, private val store: Store, private val events: Events) {

    interface Events {
        fun onReady(caps: Caps, preview: Size, streams: String)
        fun onFrame(info: FrameInfo)
        fun onShutter()
        fun onBusy(busy: Boolean, text: String?)
        fun onTaken(thumb: Bitmap, raw: Boolean)
        fun onSaved(photos: List<Saved>, tookMs: Long)
        fun onProblem(text: String)
        fun onFocus(state: Int)
    }

    /** Situação da câmera, enviada algumas vezes por segundo. */
    class FrameInfo(
        val iso: Int, val expNs: Long, val auto: Boolean, val settled: Boolean,
        val fps: Float, val delayMs: Long, val focus: Float
    )

    private val main = Handler(Looper.getMainLooper())
    private val thread = HandlerThread("camera", Process.THREAD_PRIORITY_DISPLAY).apply { start() }
    private val cam = Handler(thread.looper)
    private val copyThread = HandlerThread("copiar").apply { start() }
    private val copier = Handler(copyThread.looper)
    private val manager = context.getSystemService(CameraManager::class.java)
    val saver = Saver(context)

    /** Exposição de cada quadro, lida pela tela. */
    var track: ExposureTrack? = null

    /** Brilho médio da prévia, para a foto revelada sair igual à tela. */
    var previewMean: () -> Float = { 0f }

    // ------------------------------------------------------------------ pedido pela tela

    private class Want(val caps: Caps, val texture: SurfaceTexture, val format: Format, val shortSide: Int)

    private var want: Want? = null

    @Volatile
    private var params = Params()

    // ------------------------------------------------------------------ situação real

    private var opening: String? = null
    private var device: CameraDevice? = null
    private var session: CameraCaptureSession? = null
    private var plan: Plan? = null
    private var generation = 0
    /** Combinação em preparação (null = nenhuma). */
    private var preparing: Plan? = null
    private var preparingSince = 0L
    private var readyAt = 0L
    private var sessionFrames = 0
    private var previewSurface: Surface? = null
    private var previewTexture: SurfaceTexture? = null
    private var previewSize = Size(640, 480)
    private var jpegReader: ImageReader? = null
    private var rawReader: ImageReader? = null
    private var builder: CaptureRequest.Builder? = null
    private var builderManual = false
    private var openFailures = 0
    private var badPlans = HashSet<Plan>()

    // Medidas da prévia
    private class Tag(val seq: Long, val manual: Boolean, val exposure: Double, val before: Double, val at: Long)

    private var seq = 0L
    private var seenSeq = 0L
    private var delayMs = -1L
    private var lastFrameAt = 0L
    private var lastReportAt = 0L
    private var framesSince = 0
    private var fps = 0f
    private var ignored = 0
    private var rescues = 0
    private var lastRescueAt = 0L
    private var afState = CaptureResult.CONTROL_AF_STATE_INACTIVE
    private var lastAfEvent = -1

    /** Último resultado do modo automático: é a medição de luz usada pelas predefinições. */
    @Volatile var lastIso = 100
        private set
    @Volatile var lastExp = 8_333_333L
        private set
    @Volatile var autoLight = 0.0
        private set
    @Volatile var autoSettled = false
        private set
    /** Contadores para o autoteste. */
    @Volatile var frames = 0L
        private set
    @Volatile var appliedSeq = 0L
        private set
    @Volatile var sentSeq = 0L
        private set
    @Volatile var lastDelayMs = -1L
        private set
    @Volatile var lastFps = 0f
        private set

    // ------------------------------------------------------------------ comandos (qualquer thread)

    fun start(caps: Caps, texture: SurfaceTexture, format: Format, shortSide: Int) = post {
        want = Want(caps, texture, format, shortSide)
        sync()
    }

    /** Fecha a câmera e espera ela soltar, para outro app (ou a tela) poder usar. */
    fun stop(waitMs: Long = 1500) {
        val done = CountDownLatch(1)
        post {
            want = null
            sync()
            done.countDown()
        }
        done.await(waitMs, TimeUnit.MILLISECONDS)
    }

    fun release() {
        stop()
        thread.quitSafely()
        copyThread.quitSafely()
        saver.shutdown()
    }

    private val applyPending = AtomicBoolean(false)
    private var lastApplyAt = 0L

    /** Só o ajuste mais recente interessa: movimentos rápidos do dedo viram um pedido só. */
    fun setParams(p: Params) {
        params = p
        if (applyPending.compareAndSet(false, true)) cam.post(applyTask)
    }

    private val applyTask = object : Runnable {
        override fun run() {
            val wait = lastApplyAt + 25 - now()
            if (wait > 0) {
                cam.postDelayed(this, wait)
                return
            }
            applyPending.set(false)
            guarded("ajuste") { applyParams() }
        }
    }

    /** Foca no ponto (0 a 1) da imagem do sensor. */
    fun focusAt(u: Float, v: Float) = post {
        val caps = want?.caps ?: return@post
        if (!caps.tapFocus || session == null) return@post
        val side = (caps.active.width() * 0.12f).toInt()
        val cx = (caps.active.left + u * caps.active.width()).toInt()
        val cy = (caps.active.top + v * caps.active.height()).toInt()
        val r = Rect(cx - side / 2, cy - side / 2, cx + side / 2, cy + side / 2)
        r.left = r.left.coerceIn(caps.active.left, caps.active.right - side)
        r.top = r.top.coerceIn(caps.active.top, caps.active.bottom - side)
        r.right = r.left + side
        r.bottom = r.top + side
        focusArea = MeteringRectangle(r, 900)
        lastAfEvent = -1
        cam.removeCallbacks(endTapFocus)
        applyParams()
        triggerFocus(CameraMetadata.CONTROL_AF_TRIGGER_START)
        cam.postDelayed(endTapFocus, 6000)
    }

    fun clearFocus() = post { endTapFocus.run() }

    /** [rotation]: giro da foto para ficar em pé, em graus (0, 90, 180 ou 270). */
    fun shoot(rotation: Int) {
        val p = params
        post {
            if (want == null) main.post { events.onBusy(false, null) }
            else if (shot != null || saving >= 2) {
                if (queue.size < 5) queue.addLast(p to rotation)
            } else {
                begin(p, rotation, wayFor(currentFormat()))
            }
        }
    }

    fun forgetWays() = store.prefs.edit().apply {
        store.prefs.all.keys.filter { it.startsWith("modo_") || it.startsWith("sempre_falha_") }.forEach { remove(it) }
    }.apply()

    // ------------------------------------------------------------------ abrir e fechar

    private fun post(block: () -> Unit) {
        cam.post { guarded("comando", block) }
    }

    /** A câmera pode ser desconectada a qualquer momento; isso não pode derrubar o app. */
    private inline fun guarded(what: String, block: () -> Unit) {
        try {
            block()
        } catch (e: Exception) {
            Diary.log("ERRO em $what: $e")
        }
    }

    private fun currentFormat(): Format = want?.format ?: Format.JPEG

    /** Faz a câmera real ficar igual ao que a tela pediu. */
    private fun sync() {
        val w = want
        if (w == null) {
            closeAll()
            return
        }
        if (opening != null) return                       // continua quando abrir
        val d = device
        if (d != null && d.id == w.caps.id) {
            val s = shot
            if (s != null && s.fired) return              // com foto em andamento, acerta depois dela
            val p = s?.way?.plan ?: livePlan(w)
            if (previewTexture === w.texture && (session != null && plan == p || preparing == p)) return
            configure(p)
            return
        }
        closeAll()
        open(w)
    }

    @SuppressLint("MissingPermission")
    private fun open(w: Want) {
        opening = w.caps.id
        Diary.log("abrindo câmera ${w.caps.id}")
        try {
            manager.openCamera(w.caps.id, deviceCallback, cam)
        } catch (e: Exception) {
            opening = null
            retryOpen("não abriu: ${e.message}")
        }
    }

    private fun retryOpen(why: String) {
        Diary.log("câmera $why")
        if (want == null) return
        openFailures++
        if (openFailures <= 4) {
            cam.postDelayed({ guarded("reabrir") { sync() } }, 400L * openFailures)
        } else {
            openFailures = 0
            main.post { events.onProblem("A câmera $why. Feche outros apps de câmera e volte aqui.") }
        }
    }

    private val deviceCallback = object : CameraDevice.StateCallback() {
        override fun onOpened(camera: CameraDevice) {
            opening = null
            if (want?.caps?.id != camera.id) {
                camera.close()
                guarded("trocar câmera") { sync() }
                return
            }
            device = camera
            openFailures = 0
            badPlans.clear()
            guarded("configurar") { sync() }
        }

        override fun onDisconnected(camera: CameraDevice) = lost(camera, "foi tomada por outro app")

        override fun onError(camera: CameraDevice, error: Int) = lost(
            camera, when (error) {
                ERROR_CAMERA_IN_USE -> "está em uso por outro app"
                ERROR_MAX_CAMERAS_IN_USE -> "não pôde abrir: há câmeras demais em uso"
                ERROR_CAMERA_DISABLED -> "está bloqueada pelo sistema"
                ERROR_CAMERA_DEVICE -> "teve uma falha interna"
                else -> "teve uma falha no serviço do sistema"
            }
        )
    }

    private fun lost(camera: CameraDevice, why: String) {
        opening = null
        if (device == null || device === camera) {
            closeAll()
            guarded("fechar") { camera.close() }
            retryOpen(why)
        } else {
            guarded("fechar") { camera.close() }
        }
    }

    private fun closeAll() {
        abandonShot("a câmera foi fechada")
        queue.clear()
        closeSession()
        device?.let { d ->
            Diary.log("fechando câmera ${d.id}")
            guarded("fechar") { d.close() }
        }
        device = null
        previewSurface?.release()
        previewSurface = null
        previewTexture = null
        focusArea = null
        track?.clear()
    }

    private fun closeSession() {
        generation++
        preparing = null
        builder = null
        session?.let { s -> guarded("fechar sessão") { s.close() } }
        session = null
        plan = null
        // Os leitores só podem sumir depois que a câmera parar de escrever neles.
        val old = listOfNotNull(jpegReader, rawReader)
        jpegReader = null
        rawReader = null
        if (old.isNotEmpty()) copier.postDelayed({ old.forEach { it.close() } }, 700)
    }

    // ------------------------------------------------------------------ sessão

    /** Saídas ligadas ao mesmo tempo. */
    private data class Plan(val preview: Boolean, val jpeg: Size?, val raw: Size?, val full: Boolean = false) {
        override fun toString(): String = listOfNotNull(
            if (preview) "prévia" else null, jpeg?.let { "JPEG $it${if (full) " (sensor completo)" else ""}" },
            raw?.let { "RAW $it" }
        ).joinToString(" + ")
    }

    /** Um jeito de tirar a foto. */
    private class Way(
        val plan: Plan,
        /** Inclui a prévia no pedido da foto (alguns aparelhos só respondem assim). */
        val withPreview: Boolean = false,
        /** Para a prévia antes de fotografar. */
        val pause: Boolean = false,
        /** O JPEG sai da revelação do RAW. */
        val develop: Boolean = false,
        /** Último recurso: um JPEG comum, para não perder a foto. Não é o que foi pedido, então avisa. */
        val rescue: Boolean = false
    )

    /** Jeitos possíveis para cada formato, do mais simples ao mais insistente. */
    private fun ways(c: Caps, f: Format): List<Way> {
        val jpeg = Plan(true, c.jpeg, null)
        val raw = Plan(true, null, c.raw)
        val onlyRaw = Plan(false, null, c.raw)
        val fromRaw = { dev: Boolean ->
            listOf(
                Way(raw, develop = dev), Way(raw, withPreview = true, develop = dev),
                Way(raw, withPreview = true, pause = true, develop = dev), Way(onlyRaw, pause = true, develop = dev)
            )
        }
        val simple = listOf(Way(jpeg), Way(jpeg, withPreview = true), Way(jpeg, withPreview = true, pause = true))
        val rescue = listOf(Way(jpeg, rescue = true))
        return when (f) {
            Format.JPEG -> simple
            Format.RAW -> if (c.raw == null) simple else fromRaw(false) + rescue
            Format.RAW_JPEG -> if (c.raw == null) simple else
                listOf(Way(Plan(true, c.jpeg, c.raw)), Way(Plan(true, c.jpeg, c.raw), withPreview = true)) + fromRaw(true) + rescue
            Format.MAX -> {
                val full = c.jpegFull?.let { Plan(true, it, null, full = true) }
                val high = c.jpegHigh?.let { Plan(true, it, null) }
                (if (full != null) listOf(Way(full), Way(full, pause = true)) else emptyList()) +
                    (if (c.maxFromRaw) fromRaw(true) else emptyList()) +
                    (if (high != null) listOf(Way(high), Way(high, withPreview = true, pause = true)) else emptyList()) + rescue
            }
        }
    }

    /** Tamanho real que o formato rende hoje, já contando o que se aprendeu sobre o aparelho. */
    fun sizeOf(c: Caps, f: Format): Size {
        val list = ways(c, f)
        val way = list[store.prefs.getInt("modo_${c.id}_$f", 0).coerceIn(0, list.size - 1)]
        return (if (way.develop || f == Format.RAW) way.plan.raw else way.plan.jpeg) ?: c.jpeg
    }

    private fun wayKey(f: Format) = "modo_${want?.caps?.id}_$f"

    private fun wayFor(f: Format): Int {
        val c = want?.caps ?: return 0
        val list = ways(c, f)
        var i = store.prefs.getInt(wayKey(f), 0).coerceIn(0, list.size - 1)
        while (i < list.size - 1 && list[i].plan in badPlans) i++
        return i
    }

    /** Saídas para a tela ao vivo: as do jeito atual ou, se ele não usa prévia, só a prévia. */
    private fun livePlan(w: Want): Plan =
        ways(w.caps, w.format)[wayFor(w.format)].plan.let { if (it.preview) it else Plan(true, null, null) }

    private fun configure(p: Plan) {
        val w = want ?: return
        val d = device ?: return
        closeSession()
        val gen = generation
        preparing = p
        preparingSince = now()
        sessionFrames = 0
        watch()
        try {
            connect(p, w, d, gen)
        } catch (t: Throwable) {
            Diary.log("não configurou $p: $t")
            if (gen == generation) refused(p, w)
        }
    }

    /** O aparelho não aceita esta combinação: tenta a próxima da lista. */
    private fun refused(p: Plan, w: Want) {
        preparing = null
        badPlans += p
        val waiting = shot
        if (waiting != null) return fail(waiting, "o aparelho recusou a combinação $p")
        val alternative = ways(w.caps, w.format).firstOrNull { it.plan !in badPlans }?.plan
            ?: Plan(true, null, null).takeIf { it !in badPlans }
        if (alternative != null) cam.post { guarded("alternativa") { if (session == null && preparing == null) configure(alternative) } }
        else main.post { events.onProblem("O aparelho recusou todas as formas de abrir a câmera.") }
    }

    private fun connect(p: Plan, w: Want, d: CameraDevice, gen: Int) {
        val outputs = ArrayList<Surface>()
        if (p.preview) {
            if (previewTexture !== w.texture || previewSurface == null) {
                previewSurface?.release()
                previewSize = w.caps.previewFor(w.shortSide)
                w.texture.setDefaultBufferSize(previewSize.width, previewSize.height)
                previewSurface = Surface(w.texture)
                previewTexture = w.texture
            }
            outputs += previewSurface!!
        }
        p.jpeg?.let {
            jpegReader = ImageReader.newInstance(it.width, it.height, ImageFormat.JPEG, 2).apply {
                setOnImageAvailableListener(jpegListener, copier)
            }
            outputs += jpegReader!!.surface
        }
        p.raw?.let {
            rawReader = ImageReader.newInstance(it.width, it.height, ImageFormat.RAW_SENSOR, 2).apply {
                setOnImageAvailableListener(rawListener, copier)
            }
            outputs += rawReader!!.surface
        }
        val began = now()
        val callback = object : CameraCaptureSession.StateCallback() {
            override fun onConfigured(s: CameraCaptureSession) {
                if (gen != generation || device !== d) {
                    guarded("sessão antiga") { s.close() }
                    return
                }
                session = s
                plan = p
                preparing = null
                readyAt = now()
                lastFrameAt = readyAt
                Diary.log("sessão pronta em ${now() - began} ms: $p")
                guarded("prévia") { if (p.preview) applyParams() }
                val caps = w.caps
                main.post { events.onReady(caps, previewSize, p.toString()) }
                shot?.let { fire(it) } ?: next()
                watch()
            }

            override fun onConfigureFailed(s: CameraCaptureSession) {
                if (gen != generation) return
                Diary.log("o aparelho recusou a sessão: $p")
                refused(p, w)
            }
        }
        if (Build.VERSION.SDK_INT >= 28) {
            val list = outputs.map { o ->
                OutputConfiguration(o).also {
                    if (p.full && Build.VERSION.SDK_INT >= 31 && o === jpegReader?.surface)
                        it.addSensorPixelModeUsed(CameraMetadata.SENSOR_PIXEL_MODE_MAXIMUM_RESOLUTION)
                    // Horário do sensor em cada quadro da tela: é ele que liga a imagem à exposição que ela teve.
                    if (o === previewSurface && Build.VERSION.SDK_INT >= 33)
                        it.timestampBase = OutputConfiguration.TIMESTAMP_BASE_SENSOR
                }
            }
            val config = SessionConfiguration(SessionConfiguration.SESSION_REGULAR, list, { cam.post(it) }, callback)
            // Já entrega os ajustes iniciais: evita que a câmera se reconfigure logo no primeiro quadro.
            guarded("ajustes iniciais") {
                val b = d.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW)
                b.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, w.caps.fps)
                config.sessionParameters = b.build()
            }
            d.createCaptureSession(config)
        } else {
            @Suppress("DEPRECATION")
            d.createCaptureSession(outputs, callback, cam)
        }
    }

    // ------------------------------------------------------------------ prévia

    private var focusArea: MeteringRectangle? = null

    private fun applyParams() {
        val s = session ?: return
        val d = device ?: return
        val c = want?.caps ?: return
        val target = previewSurface ?: return
        if (plan?.preview != true || shot?.let { it.fired && it.way.pause } == true) return
        val p = params
        // Ao voltar para o automático, começa de um pedido limpo, sem restos do ISO e do tempo manuais.
        if (builderManual && !p.manual) builder = null
        builderManual = p.manual
        val b = builder ?: d.createCaptureRequest(CameraDevice.TEMPLATE_PREVIEW).also {
            it.addTarget(target)
            builder = it
        }
        common(b, c, p)
        var exposure = 0.0
        if (p.manual) {
            val e = Exposure.forPreview(p.iso, p.expNs, c.isoRange.upper)
            manual(b, e.iso, e.expNs)
            exposure = e.exposure
        } else {
            automatic(b, c, p)
        }
        seq++
        sentSeq = seq
        b.setTag(Tag(seq, p.manual, exposure, lastIso.toDouble() * lastExp, now()))
        if (Build.VERSION.SDK_INT >= 28) s.setSingleRepeatingRequest(b.build(), { it.run() }, previewCallback)
        else s.setRepeatingRequest(b.build(), previewCallback, cam)
        lastApplyAt = now()
    }

    private fun common(b: CaptureRequest.Builder, c: Caps, p: Params) {
        b.set(CaptureRequest.CONTROL_MODE, CameraMetadata.CONTROL_MODE_AUTO)
        b.set(CaptureRequest.CONTROL_AE_TARGET_FPS_RANGE, c.fps)
        if (c.awbModes.contains(p.wb)) b.set(CaptureRequest.CONTROL_AWB_MODE, p.wb)
        if (c.flash) b.set(
            CaptureRequest.FLASH_MODE,
            if (p.torch) CameraMetadata.FLASH_MODE_TORCH else CameraMetadata.FLASH_MODE_OFF
        )
        val area = focusArea
        when {
            !p.autoFocus && c.manualFocus -> {
                b.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_OFF)
                b.set(CaptureRequest.LENS_FOCUS_DISTANCE, p.focus.coerceIn(0f, c.minFocus))
            }
            area != null && c.tapFocus -> {
                b.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_AUTO)
                b.set(CaptureRequest.CONTROL_AF_REGIONS, arrayOf(area))
            }
            c.continuousFocus -> {
                b.set(CaptureRequest.CONTROL_AF_MODE, CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
                b.set(CaptureRequest.CONTROL_AF_REGIONS, null)
            }
        }
        if (c.aeRegions) b.set(CaptureRequest.CONTROL_AE_REGIONS, if (area != null) arrayOf(area) else null)
    }

    private fun manual(b: CaptureRequest.Builder, iso: Int, expNs: Long, minFrame: Long = Exposure.FAST_NS) {
        b.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_OFF)
        b.set(CaptureRequest.SENSOR_SENSITIVITY, iso)
        b.set(CaptureRequest.SENSOR_EXPOSURE_TIME, expNs)
        b.set(CaptureRequest.SENSOR_FRAME_DURATION, max(minFrame, expNs))
    }

    private fun automatic(b: CaptureRequest.Builder, c: Caps, p: Params) {
        b.set(CaptureRequest.CONTROL_AE_MODE, CameraMetadata.CONTROL_AE_MODE_ON)
        b.set(CaptureRequest.CONTROL_AE_EXPOSURE_COMPENSATION, c.evIndex(p.ev))
    }

    private fun triggerFocus(trigger: Int) {
        val s = session ?: return
        val b = builder ?: return
        b.set(CaptureRequest.CONTROL_AF_TRIGGER, trigger)
        s.capture(b.build(), previewCallback, cam)
        b.set(CaptureRequest.CONTROL_AF_TRIGGER, CameraMetadata.CONTROL_AF_TRIGGER_IDLE)
    }

    private val endTapFocus = object : Runnable {
        override fun run() {
            cam.removeCallbacks(this)
            if (focusArea == null) return
            guarded("foco") {
                triggerFocus(CameraMetadata.CONTROL_AF_TRIGGER_CANCEL)
                focusArea = null
                applyParams()
            }
        }
    }

    /** Chega direto da câmera, sem passar pela fila da thread "camera"; o trabalho maior volta para ela. */
    private val previewCallback = object : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureStarted(s: CameraCaptureSession, r: CaptureRequest, time: Long, frame: Long) {
            // O começo do quadro chega antes da imagem: a tela já sabe a exposição quando for desenhá-la.
            val tag = r.tag as? Tag ?: return
            if (tag.manual) track?.put(time, tag.exposure, false)
        }

        override fun onCaptureCompleted(s: CameraCaptureSession, r: CaptureRequest, result: TotalCaptureResult) {
            val t = now()
            cam.post { guarded("quadro") { completed(s, r, result, t) } }
        }

        private fun completed(s: CameraCaptureSession, r: CaptureRequest, result: TotalCaptureResult, t: Long) {
            if (s !== session) return
            lastFrameAt = t
            frames++
            framesSince++
            sessionFrames++
            val iso = result.get(CaptureResult.SENSOR_SENSITIVITY)
            val exp = result.get(CaptureResult.SENSOR_EXPOSURE_TIME)
            val time = result.get(CaptureResult.SENSOR_TIMESTAMP)
            if (iso != null && exp != null) {
                lastIso = iso
                lastExp = exp
                if (time != null) track?.put(time, iso.toDouble() * exp, true)
            }
            val tag = r.tag as? Tag
            if (tag != null) {
                if (tag.seq > seenSeq) {
                    seenSeq = tag.seq
                    appliedSeq = tag.seq
                    delayMs = t - tag.at
                    lastDelayMs = delayMs
                }
                if (tag.manual) verify(tag, iso, exp) else {
                    val ae = result.get(CaptureResult.CONTROL_AE_STATE)
                    autoSettled = ae == null || ae == CaptureResult.CONTROL_AE_STATE_CONVERGED ||
                        ae == CaptureResult.CONTROL_AE_STATE_FLASH_REQUIRED || ae == CaptureResult.CONTROL_AE_STATE_LOCKED
                    if (iso != null && exp != null) autoLight = iso.toDouble() * exp
                }
            }
            afState = result.get(CaptureResult.CONTROL_AF_STATE) ?: afState
            if (focusArea != null && afState != lastAfEvent &&
                (afState == CaptureResult.CONTROL_AF_STATE_FOCUSED_LOCKED || afState == CaptureResult.CONTROL_AF_STATE_NOT_FOCUSED_LOCKED)
            ) {
                lastAfEvent = afState
                val state = if (afState == CaptureResult.CONTROL_AF_STATE_FOCUSED_LOCKED) 1 else -1
                main.post { events.onFocus(state) }
            }
            if (t - lastReportAt >= 160) {
                if (lastReportAt > 0 && t - lastReportAt < 2000) {
                    val now = framesSince * 1000f / (t - lastReportAt)
                    fps = if (fps == 0f) now else fps + (now - fps) * 0.3f
                    lastFps = fps
                }
                framesSince = 0
                lastReportAt = t
                val info = FrameInfo(
                    iso ?: 0, exp ?: 0L, tag?.manual != true, autoSettled, fps, delayMs,
                    result.get(CaptureResult.LENS_FOCUS_DISTANCE) ?: 0f
                )
                main.post { events.onFrame(info) }
            }
        }

        override fun onCaptureFailed(s: CameraCaptureSession, r: CaptureRequest, f: CaptureFailure) {
            if (f.reason == CaptureFailure.REASON_ERROR) cam.post { if (s === session) Diary.log("quadro da prévia falhou") }
        }
    }

    /** Confere se o sensor obedeceu. Se insistir em ignorar, reinicia a prévia e, depois, a sessão. */
    private fun verify(tag: Tag, iso: Int?, exp: Long?) {
        if (iso == null || exp == null || tag.exposure <= 0) return
        val got = iso.toDouble() * exp
        if (abs(got / tag.exposure - 1) < 0.3) {
            ignored = 0
            if (now() - lastRescueAt > 10_000) rescues = 0
            return
        }
        // Só conta como ignorado se continuar no valor de antes; um limite do próprio sensor não é defeito.
        if (tag.before <= 0 || abs(got / tag.before - 1) > 0.05) return
        ignored++
        if (ignored < 12 || now() - lastRescueAt < 2500 || rescues >= 4 || shot != null) return
        ignored = 0
        rescues++
        lastRescueAt = now()
        Diary.log("sensor ignorou o ajuste (pedido ${"%.2e".format(tag.exposure)}, veio ISO $iso ${Scales.shutterText(exp)}); correção $rescues")
        cam.post {
            guarded("correção") {
                val s = session ?: return@guarded
                if (rescues <= 2) {
                    s.stopRepeating()
                    s.abortCaptures()
                    builder = null
                    applyParams()
                } else {
                    plan?.let { configure(it) }
                }
            }
        }
    }

    // ------------------------------------------------------------------ vigia da prévia

    private var stalls = 0

    private fun watch() {
        cam.removeCallbacks(watcher)
        cam.postDelayed(watcher, 700)
    }

    private val watcher: Runnable = object : Runnable {
        override fun run() {
            if (want == null || device == null) return
            val p = plan
            if (preparing != null && now() - preparingSince > 5000) {
                Diary.log("a sessão não respondeu; reabrindo a câmera")
                guarded("reabrir") {
                    closeAll()
                    sync()
                }
            } else if (session != null && p?.preview == true && shot == null) {
                val quiet = now() - lastFrameAt
                if (quiet > 2500) {
                    stalls++
                    Diary.log("prévia parada há $quiet ms; reinício $stalls")
                    lastFrameAt = now()
                    guarded("reinício") {
                        if (stalls % 2 == 1) configure(p) else {
                            closeAll()
                            sync()
                        }
                    }
                } else if (quiet < 500) stalls = 0
            }
            cam.postDelayed(this, 700)
        }
    }

    // ------------------------------------------------------------------ foto

    private class Shot(
        val params: Params, val rotation: Int, val format: Format, val way: Way, val index: Int,
        val began: Long, val mean: Float
    ) {
        val needJpeg = way.plan.jpeg != null
        val needRaw = way.plan.raw != null
        var fired = false
        var announced = false
        var result: TotalCaptureResult? = null
        var jpeg: ByteArray? = null
        var raw: RawFrame? = null
    }

    @Volatile private var shot: Shot? = null
    private val queue = ArrayDeque<Pair<Params, Int>>()
    @Volatile private var saving = 0
    val busy: Boolean get() = shot != null || saving > 0

    private fun begin(p: Params, rotation: Int, index: Int, began: Long = now(), mean: Float = previewMean()) {
        val w = want ?: return
        val way = ways(w.caps, w.format)[index]
        val s = Shot(p, rotation, w.format, way, index, began, mean)
        shot = s
        main.post { events.onBusy(true, null) }
        if (session != null && plan == way.plan) fire(s)
        else {
            armDeadline(s, 6000)
            if (preparing != way.plan) guarded("configurar para a foto") { configure(way.plan) }
        }
    }

    private fun fire(s: Shot) {
        if (shot !== s || s.fired) return
        // Sessão recém-aberta: deixa passar alguns quadros para a câmera acertar a luz.
        val warm = if (s.params.manual) sessionFrames >= 2 else sessionFrames >= 6 && autoSettled
        if (s.way.plan.preview && !warm && now() - readyAt < 1200) {
            cam.postDelayed({ guarded("aquecer") { fire(s) } }, 30)
            return
        }
        // Se o foco automático está em movimento, espera um pouco ele parar.
        if (s.params.autoFocus && focusArea == null && s.way.plan.preview &&
            afState == CaptureResult.CONTROL_AF_STATE_PASSIVE_SCAN && now() - s.began < 700
        ) {
            cam.postDelayed({ guarded("esperar foco") { fire(s) } }, 30)
            return
        }
        s.fired = true
        val d = device ?: return fail(s, "câmera fechada")
        val session = session ?: return fail(s, "sessão fechada")
        val c = want?.caps ?: return
        try {
            val b = d.createCaptureRequest(CameraDevice.TEMPLATE_STILL_CAPTURE)
            if (s.needJpeg) b.addTarget(jpegReader!!.surface)
            if (s.needRaw) b.addTarget(rawReader!!.surface)
            if (s.way.withPreview) b.addTarget(previewSurface!!)
            common(b, c, s.params)
            when {
                s.params.manual -> manual(
                    b, s.params.iso.coerceIn(c.isoRange.lower, c.isoRange.upper),
                    s.params.expNs.coerceIn(c.expRange.lower, c.expRange.upper), c.stillFrameNs(s.way.plan.jpeg, s.way.plan.raw)
                )
                // Sem prévia não há medição de luz: usa a última exposição automática conhecida.
                !s.way.plan.preview -> manual(b, lastIso, lastExp, c.stillFrameNs(null, s.way.plan.raw))
                else -> automatic(b, c, s.params)
            }
            if (s.way.plan.full && Build.VERSION.SDK_INT >= 31) {
                b.set(CaptureRequest.SENSOR_PIXEL_MODE, CameraMetadata.SENSOR_PIXEL_MODE_MAXIMUM_RESOLUTION)
                // As regiões de foco e luz usam outra escala neste modo; o ajuste já foi feito na prévia.
                b.set(CaptureRequest.CONTROL_AF_REGIONS, null)
                b.set(CaptureRequest.CONTROL_AE_REGIONS, null)
            }
            b.set(CaptureRequest.JPEG_ORIENTATION, s.rotation)
            b.set(CaptureRequest.JPEG_QUALITY, 97.toByte())
            if (c.zsl) {
                // Fila de fotos prontas só no automático: no manual ela traria uma foto com o ajuste anterior.
                b.set(CaptureRequest.CONTROL_ENABLE_ZSL, !s.params.manual && !s.needRaw)
            }
            if (s.needRaw && c.shadingMap) b.set(
                CaptureRequest.STATISTICS_LENS_SHADING_MAP_MODE, CameraMetadata.STATISTICS_LENS_SHADING_MAP_MODE_ON
            )
            if (s.way.pause && s.way.plan.preview) {
                session.stopRepeating()
                session.abortCaptures()
            }
            session.capture(b.build(), ShotCallback(s), cam)
            // Primeiro jeito: desiste logo. Os seguintes ganham mais tempo, caso o aparelho seja só lento.
            armDeadline(s, 4000 + 1500L * minOf(s.index, 2) + 4 * exposureMs(s))
        } catch (e: Exception) {
            fail(s, "pedido recusado: ${e.message}")
        }
    }

    private fun exposureMs(s: Shot): Long = if (s.params.manual) s.params.expNs / 1_000_000 else 200

    private var deadline: Runnable? = null

    private fun armDeadline(s: Shot, ms: Long) {
        deadline?.let { cam.removeCallbacks(it) }
        deadline = Runnable {
            if (shot === s) {
                val missing = listOfNotNull(
                    if (!s.fired) "a sessão" else null, if (s.result == null) "os dados" else null,
                    if (s.needRaw && s.raw == null) "o RAW" else null, if (s.needJpeg && s.jpeg == null) "o JPEG" else null
                )
                fail(s, "prazo esgotado esperando ${missing.joinToString(" e ")}")
            }
        }.also { cam.postDelayed(it, ms) }
    }

    private inner class ShotCallback(private val s: Shot) : CameraCaptureSession.CaptureCallback() {
        override fun onCaptureStarted(x: CameraCaptureSession, r: CaptureRequest, time: Long, frame: Long) {
            if (!s.announced) {
                s.announced = true
                main.post { events.onShutter() }
            }
        }

        override fun onCaptureCompleted(x: CameraCaptureSession, r: CaptureRequest, result: TotalCaptureResult) {
            if (shot !== s) return
            s.result = result
            val iso = result.get(CaptureResult.SENSOR_SENSITIVITY) ?: 0
            val exp = result.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: 0L
            Diary.log("foto exposta em ${now() - s.began} ms: ISO $iso ${Scales.shutterText(max(1, exp))}")
            if (s.params.manual && iso > 0 && exp > 0) {
                val ratio = iso.toDouble() * exp / s.params.exposure
                if (abs(ratio - 1) > 0.3) Diary.log("ATENÇÃO: pedido era ISO ${s.params.iso} ${Scales.shutterText(s.params.expNs)}")
            }
            complete(s)
            // Com os dados em mãos, a imagem chega em seguida; se não chegar, ela se perdeu.
            if (shot === s) armDeadline(s, 2500 + 1000L * minOf(s.index, 2) + (if (s.way.plan.full) 6000 else if (s.needJpeg) 2000 else 0) + exposureMs(s))
        }

        override fun onCaptureFailed(x: CameraCaptureSession, r: CaptureRequest, f: CaptureFailure) =
            fail(s, "a câmera recusou a foto (motivo ${f.reason})")

        override fun onCaptureBufferLost(x: CameraCaptureSession, r: CaptureRequest, target: Surface, frame: Long) =
            when (target) {
                rawReader?.surface -> fail(s, "a câmera perdeu a imagem RAW")
                jpegReader?.surface -> fail(s, "a câmera perdeu a imagem JPEG")
                else -> Unit
            }
    }

    private val jpegListener = ImageReader.OnImageAvailableListener { reader ->
        try {
            reader.acquireNextImage()?.use { image ->
                val buf = image.planes[0].buffer
                val data = ByteArray(buf.remaining())
                buf.get(data)
                cam.post {
                    val s = shot
                    if (s != null && s.fired && s.needJpeg && s.jpeg == null && reader === jpegReader) {
                        s.jpeg = data
                        complete(s)
                    }
                }
            }
        } catch (t: Throwable) {
            problemReading("JPEG", t)
        }
    }

    private val rawListener = ImageReader.OnImageAvailableListener { reader ->
        try {
            reader.acquireNextImage()?.use { image ->
                val frame = RawFrame.copy(image)
                cam.post {
                    val s = shot
                    if (s != null && s.index < loseRawUntil) {
                        frame.release()                   // falha simulada: o RAW "some" sem aviso
                    } else if (s != null && s.fired && s.needRaw && s.raw == null && reader === rawReader) {
                        s.raw = frame
                        complete(s)
                    } else frame.release()
                }
            }
        } catch (t: Throwable) {
            problemReading("RAW", t)
        }
    }

    /** Só para testes: finge que o RAW não chega nos primeiros jeitos, para exercitar os seguintes. */
    var loseRawUntil = 0

    private fun problemReading(what: String, t: Throwable) {
        cam.post { shot?.let { fail(it, "não consegui copiar o $what: ${t.message ?: t.javaClass.simpleName}") } }
    }

    /** Chegou uma parte da foto. Quando todas estiverem aqui, manda gravar e libera a câmera. */
    private fun complete(s: Shot) {
        val result = s.result ?: return
        if (s.needJpeg && s.jpeg == null || s.needRaw && s.raw == null) return
        val caps = want?.caps ?: return
        deadline?.let { cam.removeCallbacks(it) }
        shot = null
        lastFrameAt = now()
        Diary.log("imagem recebida em ${now() - s.began} ms")
        val hard = "sempre_falha_${caps.id}_${s.format}"
        if (store.flag(hard, false) != s.way.rescue) store.setFlag(hard, s.way.rescue)
        if (s.index > 0 && !s.way.rescue && store.prefs.getInt(wayKey(s.format), 0) != s.index) {
            store.prefs.edit().putInt(wayKey(s.format), s.index).apply()
            Diary.log("guardado: neste aparelho ${s.format} funciona no modo ${s.index}")
        }
        val job = SaveJob(
            caps, result, s.params, s.jpeg, s.way.plan.jpeg, s.raw,
            writeDng = s.format == Format.RAW || s.format == Format.RAW_JPEG,
            develop = s.way.develop, rotation = s.rotation, previewMean = s.mean
        )
        saving++
        saver.save(
            job, { b, raw -> main.post { events.onTaken(b, raw) } }, { text -> main.post { events.onBusy(true, text) } }
        ) { saved, errors ->
            cam.post {
                saving--
                val took = now() - s.began
                saved.forEach { Diary.log("salvo ${it.name} ${it.size} ${it.bytes / 1024} KB em $took ms ${it.note}") }
                main.post {
                    if (saved.isNotEmpty()) events.onSaved(saved, took)
                    if (errors.isNotEmpty()) events.onProblem("Não gravou ${errors.joinToString("; ")}")
                    else if (s.way.rescue) events.onProblem(
                        "${if (s.format == Format.MAX) "A resolução máxima" else "O RAW"} não saiu desta vez. Salvei em JPEG comum para não perder a foto."
                    )
                    if (!busy) events.onBusy(false, null)
                }
                guarded("próxima foto") { next() }
            }
        }
        guarded("voltar à prévia") { resume(s) }
        guarded("próxima foto") { next() }
    }

    private fun resume(s: Shot) {
        if (!s.way.plan.preview) sync() else if (s.way.pause) {
            builder = null
            applyParams()
        }
        // Formato trocado durante a foto: acerta a sessão agora.
        sync()
    }

    private fun next() {
        if (shot != null || saving >= 2 || session == null || queue.isEmpty()) return
        val (p, rotation) = queue.removeFirst()
        begin(p, rotation, wayFor(currentFormat()))
    }

    private fun fail(s: Shot, why: String) {
        if (shot !== s) return
        deadline?.let { cam.removeCallbacks(it) }
        s.raw?.release()
        shot = null
        lastFrameAt = now()
        val w = want
        Diary.log("FALHA ${s.format} no modo ${s.index}: $why")
        if (w == null || device == null) {
            main.post { events.onBusy(false, null) }
            return
        }
        val list = ways(w.caps, w.format)
        if (w.format == s.format && s.index + 1 < list.size) {
            main.post { events.onBusy(true, "Tentando de outro jeito (${s.index + 2} de ${list.size})") }
            // Sessão nova a cada tentativa: a anterior pode ter ficado presa.
            closeSession()
            // Se da última vez nenhum jeito funcionou, vai direto ao JPEG de segurança.
            val hopeless = list.last().rescue && store.flag("sempre_falha_${w.caps.id}_${s.format}", false)
            begin(s.params, s.rotation, if (hopeless) list.lastIndex else s.index + 1, s.began, s.mean)
        } else {
            store.prefs.edit().remove(wayKey(s.format)).apply()
            main.post {
                events.onBusy(false, null)
                events.onProblem("A foto não saiu: $why")
            }
            closeSession()
            guarded("recuperar") { sync() }
        }
    }

    private fun abandonShot(why: String) {
        val s = shot ?: return
        deadline?.let { cam.removeCallbacks(it) }
        s.raw?.release()
        shot = null
        Diary.log("foto cancelada: $why")
        main.post { events.onBusy(false, null) }
    }

    private fun now() = SystemClock.elapsedRealtime()
}

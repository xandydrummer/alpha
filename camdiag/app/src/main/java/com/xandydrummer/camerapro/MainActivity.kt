package com.xandydrummer.camerapro

import android.Manifest
import android.annotation.SuppressLint
import android.app.Activity
import android.content.Intent
import android.content.pm.ActivityInfo
import android.content.pm.PackageManager
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.SurfaceTexture
import android.graphics.drawable.GradientDrawable
import android.hardware.Sensor
import android.hardware.SensorEvent
import android.hardware.SensorEventListener
import android.hardware.SensorManager
import android.media.AudioManager
import android.media.MediaActionSound
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.util.Size
import android.view.Gravity
import android.view.HapticFeedbackConstants
import android.view.KeyEvent
import android.view.MotionEvent
import android.view.OrientationEventListener
import android.view.View
import android.view.ViewGroup
import android.view.WindowInsets
import android.view.WindowInsetsController
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.LinearLayout
import android.widget.PopupMenu
import android.widget.ScrollView
import android.widget.TextView
import java.util.Locale
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.ln
import kotlin.math.roundToInt

class MainActivity : Activity(), CameraEngine.Events {

    private enum class Dial(val label: String) { ISO("ISO"), SHUTTER("TEMPO"), EV("EV"), FOCUS("FOCO"), WB("BRANCO") }

    private lateinit var store: Store
    lateinit var engine: CameraEngine
        private set
    lateinit var preview: PreviewView
        private set
    private lateinit var overlay: OverlayView
    private lateinit var histogram: HistogramView
    private lateinit var status: TextView
    private lateinit var banner: TextView
    private lateinit var ruler: RulerView
    private lateinit var autoButton: TextView
    private lateinit var presetRow: LinearLayout
    private lateinit var formatRow: LinearLayout
    private lateinit var shutter: ShutterView
    private lateinit var thumb: ThumbView
    private lateinit var torchButton: IconButton
    private lateinit var timerButton: IconButton
    private lateinit var gridButton: IconButton
    private lateinit var zebraButton: IconButton
    private lateinit var peakButton: IconButton
    private lateinit var moreButton: IconButton
    private lateinit var flipButton: IconButton
    private lateinit var topBar: LinearLayout
    private lateinit var topGap: View
    private lateinit var permissionPanel: LinearLayout
    private lateinit var testPanel: TextView
    private lateinit var testScroll: ScrollView
    private val chips = HashMap<Dial, TextView>()

    private val main = Handler(Looper.getMainLooper())
    private var cameras: List<Caps> = emptyList()
    var caps: Caps? = null
        private set
    var format = Format.JPEG
        private set
    var params = Params()
        private set
    private var dial = Dial.ISO
    private var presetIndex = 0
    private var mine: List<Params> = emptyList()
    private var texture: SurfaceTexture? = null
    private var resumed = false
    private var timerSeconds = 0
    private var countdown: Runnable? = null
    private var deviceRotation = 0
    private var live: CameraEngine.FrameInfo? = null
    private var sound: MediaActionSound? = null
    private var test: SelfTest? = null

    private lateinit var sensors: SensorManager
    private lateinit var turning: OrientationEventListener

    // ------------------------------------------------------------------ ciclo de vida

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_PORTRAIT
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        window.statusBarColor = Color.BLACK
        window.navigationBarColor = Color.BLACK
        if (Build.VERSION.SDK_INT >= 28) window.attributes = window.attributes.apply {
            layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }
        Diary.log("Câmera Pro ${version()} em ${Build.MANUFACTURER} ${Build.MODEL}, Android ${Build.VERSION.RELEASE}")

        store = Store(this)
        engine = CameraEngine(this, store, this)
        // Abre sempre no automático: a luz de agora não é a da última foto.
        params = Params(wb = store.loadParams().wb)
        mine = store.loadMine()
        Caps.forceDevelop = intent.getBooleanExtra("revelar", false)
        intent.getStringExtra("formato")?.let { store.prefs.edit().putString("format", it).apply() }
        engine.loseRawUntil = intent.getIntExtra("perder_raw", 0)
        Saver.breakAndroidWriter = intent.getBooleanExtra("quebrar_dng", false)
        // O que se aprendeu sobre o aparelho vale só para a versão que aprendeu.
        if (engine.loseRawUntil > 0 || store.prefs.getString("versao", "") != version()) {
            engine.forgetWays()
            store.prefs.edit().putString("versao", version()).apply()
        }
        format = runCatching { Format.valueOf(store.prefs.getString("format", "JPEG")!!) }.getOrDefault(Format.JPEG)
        sensors = getSystemService(SensorManager::class.java)
        buildUi()
        engine.track = preview.track
        engine.previewMean = { preview.lastMean }
        turning = object : OrientationEventListener(this) {
            override fun onOrientationChanged(o: Int) {
                if (o == ORIENTATION_UNKNOWN) return
                // Só troca de lado quando passa bem do meio, para não ficar indo e voltando.
                val near = abs(((o - deviceRotation + 540) % 360) - 180)
                if (near < 60) return
                val r = (o + 45) / 90 * 90 % 360
                if (r != deviceRotation) {
                    deviceRotation = r
                    turnIcons()
                }
            }
        }
    }

    override fun onResume() {
        super.onResume()
        resumed = true
        hideBars()
        preview.onResume()
        turning.enable()
        updateLevelSensor()
        if (allowed()) {
            permissionPanel.visibility = View.GONE
            tryStart()
        } else if (!store.flag("asked", false)) {
            store.setFlag("asked", true)
            requestPermissions(wanted(), 1)
        } else permissionPanel.visibility = View.VISIBLE
        refreshThumb()
    }

    override fun onPause() {
        resumed = false
        cancelCountdown()
        test?.cancel()
        engine.stop(800)
        turning.disable()
        sensors.unregisterListener(tiltListener)
        preview.onPause()
        store.saveParams(params.copy(torch = false))
        super.onPause()
    }

    override fun onDestroy() {
        engine.release()
        sound?.release()
        super.onDestroy()
    }

    override fun onWindowFocusChanged(has: Boolean) {
        super.onWindowFocusChanged(has)
        if (has) hideBars()
    }

    private fun wanted(): Array<String> =
        if (Build.VERSION.SDK_INT < 29) arrayOf(Manifest.permission.CAMERA, Manifest.permission.WRITE_EXTERNAL_STORAGE)
        else arrayOf(Manifest.permission.CAMERA)

    private fun allowed() = wanted().all { checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }

    override fun onRequestPermissionsResult(code: Int, names: Array<out String>, grants: IntArray) {
        super.onRequestPermissionsResult(code, names, grants)
        permissionPanel.visibility = if (allowed()) View.GONE else View.VISIBLE
        tryStart()
    }

    private fun tryStart() {
        val t = texture ?: return
        if (!resumed || !allowed()) return
        if (cameras.isEmpty()) {
            cameras = Caps.list(this)
            cameras.forEach { Diary.log(it.report().trim().replace("\n", "\n          ")) }
        }
        val c = caps ?: (cameras.firstOrNull { it.front == store.flag("front", false) } ?: cameras.firstOrNull())
        if (c == null) {
            say("Nenhuma câmera encontrada neste aparelho.", Look.BAD, 8000)
            return
        }
        if (caps !== c) useCamera(c)
        engine.setParams(params)
        engine.start(c, t, format, minOf(resources.displayMetrics.widthPixels, resources.displayMetrics.heightPixels))
    }

    private fun useCamera(c: Caps) {
        caps = c
        if (format !in c.formats) format = Format.JPEG
        params = fit(params, c)
        preview.setTarget(if (params.manual) params.exposure else 0.0)
        torchButton.isEnabled = c.flash
        flipButton.visibility = if (cameras.size > 1) View.VISIBLE else View.INVISIBLE
        buildFormats()
        setupRuler()
        refreshValues()
    }

    /** Traz os ajustes para dentro do que a câmera aceita. */
    private fun fit(p: Params, c: Caps): Params = p.copy(
        manual = p.manual && c.manualSensor,
        iso = c.isoSteps[Scales.nearest(c.isoSteps, p.iso)],
        expNs = c.shutterSteps[Scales.nearest(c.shutterSteps, p.expNs)],
        ev = c.evSteps.minBy { abs(it - p.ev) },
        wb = if (c.awbModes.contains(p.wb)) p.wb else 1,
        autoFocus = p.autoFocus || !c.manualFocus,
        focus = p.focus.coerceIn(0f, c.minFocus),
        torch = p.torch && c.flash
    )

    // ------------------------------------------------------------------ ajustes

    /** Único caminho para mudar os ajustes: tela, câmera e brilho simulado mudam juntos. */
    fun set(p: Params, preset: Int = -1) {
        params = p
        preview.setTarget(if (p.manual) p.exposure else 0.0)
        engine.setParams(p)
        if (preset != presetIndex) {
            presetIndex = preset
            paintPresets()
        }
        refreshValues()
    }

    /** Ao entrar no manual, parte do que o automático está usando: a imagem não dá salto. */
    private fun manualBase(): Params {
        val c = caps ?: return params
        if (params.manual) return params
        return params.copy(
            manual = true,
            iso = c.isoSteps[Scales.nearest(c.isoSteps, engine.lastIso)],
            expNs = c.shutterSteps[Scales.nearest(c.shutterSteps, engine.lastExp)]
        )
    }

    private fun onRuler(i: Int) {
        val c = caps ?: return
        when (dial) {
            Dial.ISO -> if (c.manualSensor) set(manualBase().copy(iso = c.isoSteps[i])) else noManual()
            Dial.SHUTTER -> if (c.manualSensor) set(manualBase().copy(expNs = c.shutterSteps[i])) else noManual()
            Dial.EV -> set(params.copy(ev = c.evSteps[i]))
            Dial.FOCUS -> {
                engine.clearFocus()
                set(params.copy(autoFocus = false, focus = c.focusSteps[i]))
            }
            Dial.WB -> set(params.copy(wb = whites()[i].first))
        }
    }

    private fun noManual() = say("Esta câmera não permite ISO e tempo manuais.", Look.SOFT, 2500)

    private fun whites(): List<Pair<Int, String>> {
        val c = caps ?: return Scales.WB
        return Scales.WB.filter { c.awbModes.contains(it.first) }.ifEmpty { listOf(Scales.WB[0]) }
    }

    private fun onAuto() {
        when (dial) {
            Dial.ISO, Dial.SHUTTER -> set(if (params.manual) params.copy(manual = false) else manualBase())
            Dial.EV -> set(params.copy(ev = 0f))
            Dial.FOCUS -> set(
                if (params.autoFocus && caps?.manualFocus == true) params.copy(autoFocus = false, focus = live?.focus ?: 0f)
                else params.copy(autoFocus = true)
            )
            Dial.WB -> set(params.copy(wb = 1))
        }
        setupRuler()
    }

    private fun dialIsAuto(): Boolean = when (dial) {
        Dial.ISO, Dial.SHUTTER -> !params.manual
        Dial.EV -> params.ev == 0f
        Dial.FOCUS -> params.autoFocus
        Dial.WB -> params.wb == 1
    }

    private fun dialIndex(): Int {
        val c = caps ?: return 0
        return when (dial) {
            Dial.ISO -> Scales.nearest(c.isoSteps, if (params.manual) params.iso else engine.lastIso)
            Dial.SHUTTER -> Scales.nearest(c.shutterSteps, if (params.manual) params.expNs else engine.lastExp)
            Dial.EV -> c.evSteps.indices.minBy { abs(c.evSteps[it] - params.ev) }
            Dial.FOCUS -> c.focusSteps.indices.minBy {
                abs(c.focusSteps[it] - if (params.autoFocus) live?.focus ?: 0f else params.focus)
            }
            Dial.WB -> whites().indexOfFirst { it.first == params.wb }.coerceAtLeast(0)
        }
    }

    private fun choose(d: Dial) {
        if (d == Dial.EV && params.manual) {
            say("No manual, o brilho é só ISO e tempo. EV vale no automático.", Look.SOFT, 2500)
            return
        }
        if (d == Dial.FOCUS && caps?.manualFocus != true) {
            say("Esta câmera tem foco fixo.", Look.SOFT, 2000)
            return
        }
        dial = d
        setupRuler()
        refreshValues()
    }

    private fun setupRuler() {
        val c = caps ?: return
        when (dial) {
            Dial.ISO -> ruler.setItems(c.isoSteps.map { "$it" }, 15f, dialIndex()) { i ->
                val v = c.isoSteps[i]
                v % 100 == 0 && Integer.bitCount(v / 100) == 1 || i == c.isoSteps.lastIndex
            }
            Dial.SHUTTER -> ruler.setItems(c.shutterSteps.map { Scales.shutterText(it) }, 15f, dialIndex()) { i ->
                i % 3 == 0 && i < c.shutterSteps.lastIndex - 1 || i == c.shutterSteps.lastIndex
            }
            Dial.EV -> ruler.setItems(c.evSteps.map { Scales.evText(it) }, 14f, dialIndex()) { i ->
                abs(c.evSteps[i] - c.evSteps[i].roundToInt()) < 0.05f
            }
            Dial.FOCUS -> ruler.setItems(c.focusSteps.map { Scales.focusText(it) }, 9f, dialIndex()) { i -> i % 10 == 0 }
            Dial.WB -> ruler.setItems(whites().map { it.second }, 74f, dialIndex()) { true }
        }
    }

    private fun refreshValues() {
        val p = params
        val l = live
        val iso = if (p.manual) p.iso else engine.lastIso
        val exp = if (p.manual) p.expNs else engine.lastExp
        fun put(d: Dial, value: String, auto: Boolean) {
            val chip = chips[d] ?: return
            val text = "${d.label}\n$value"
            if (chip.text.toString() != text) chip.text = styled(d.label, value)
            chip.setTextColor(if (d == dial) Look.ACCENT else if (auto) Look.SOFT else Look.TEXT)
            chip.background.setTint(if (d == dial) 0x33FFB300 else Color.TRANSPARENT)
        }
        put(Dial.ISO, "$iso", !p.manual)
        put(Dial.SHUTTER, Scales.shutterText(exp.coerceAtLeast(1)), !p.manual)
        put(Dial.EV, if (p.manual) meterText() else Scales.evText(p.ev), p.manual || p.ev == 0f)
        put(
            Dial.FOCUS, when {
                caps?.manualFocus != true -> "fixo"
                p.autoFocus -> "AF"
                else -> Scales.focusText(p.focus)
            }, p.autoFocus
        )
        put(Dial.WB, Scales.wbText(p.wb), p.wb == 1)
        val auto = dialIsAuto()
        autoButton.setTextColor(if (auto) Color.BLACK else Look.SOFT)
        autoButton.background.setTint(if (auto) Look.ACCENT else Look.CHIP)
        ruler.select(dialIndex())
        torchButton.on = p.torch
        if (store.flag("tech", true)) status.text = String.format(
            Locale.US, "%.0f quadros/s · resposta %s · v%s", l?.fps ?: 0f, if ((l?.delayMs ?: -1) >= 0) "${l!!.delayMs} ms" else "-", version()
        )
    }

    /** No manual, mostra quanto a foto está acima ou abaixo da última medição de luz. */
    private fun meterText(): String {
        val light = engine.autoLight
        if (light <= 0) return "M"
        return Scales.evText((ln(params.exposure / light) / ln(2.0)).toFloat().coerceIn(-9.9f, 9.9f))
    }

    private fun styled(label: String, value: String): CharSequence =
        android.text.SpannableStringBuilder().append(label, android.text.style.RelativeSizeSpan(0.68f), 0)
            .append("\n").append(value, android.text.style.StyleSpan(android.graphics.Typeface.BOLD), 0)

    // ------------------------------------------------------------------ predefinições

    private fun buildPresets() {
        presetRow.removeAllViews()
        Presets.all.forEachIndexed { i, p -> presetRow.addView(pill(p.name) { applyPreset(i) }) }
        mine.forEachIndexed { i, p ->
            presetRow.addView(pill("Meu ${i + 1}") {
                caps?.let { set(fit(p, it), Presets.all.size + i) }
                setupRuler()
            }.apply {
                setOnLongClickListener {
                    mine = mine.filterIndexed { n, _ -> n != i }
                    store.saveMine(mine)
                    buildPresets()
                    say("Predefinição apagada", Look.SOFT, 1800)
                    true
                }
            })
        }
        presetRow.addView(pill("+ Salvar atual") {
            if (mine.size >= 8) say("Já há 8 predefinições. Segure uma para apagar.", Look.SOFT, 3000) else {
                mine = mine + params.copy(torch = false)
                store.saveMine(mine)
                presetIndex = Presets.all.size + mine.size - 1
                buildPresets()
                say("Salva como Meu ${mine.size}. Segure para apagar.", Look.GOOD, 3000)
            }
        })
        paintPresets()
    }

    private fun paintPresets() {
        for (i in 0 until presetRow.childCount) (presetRow.getChildAt(i) as TextView).let {
            val on = i == presetIndex
            it.setTextColor(if (on) Color.BLACK else Look.TEXT)
            it.background.setTint(if (on) Look.ACCENT else Look.CHIP)
        }
    }

    fun applyPreset(i: Int) {
        val c = caps ?: return
        val p = Presets.all[i]
        if ((p.metered || p.name != "Automático" && p.build(1.0, c).manual) && !c.manualSensor) return noManual()
        val finish = {
            set(fit(p.build(engine.autoLight.coerceAtLeast(1.0), c), c).copy(torch = params.torch), i)
            if (dial == Dial.EV && params.manual) dial = Dial.ISO
            setupRuler()
            refreshValues()
        }
        if (!p.metered) return finish()
        // Mede a luz no automático antes de calcular os valores.
        val measuring = params.manual || params.ev != 0f
        if (measuring) set(Params(torch = params.torch), i)
        say("Medindo a luz…", Look.SOFT, 1200)
        val from = engine.frames
        val limit = SystemClock.elapsedRealtime() + 1800
        val poll = object : Runnable {
            override fun run() {
                if (!resumed || caps !== c || params.manual) return
                val ready = engine.appliedSeq >= engine.sentSeq && engine.frames > from + (if (measuring) 8 else 0) && engine.autoSettled
                if (ready || SystemClock.elapsedRealtime() > limit) finish() else main.postDelayed(this, 40)
            }
        }
        main.postDelayed(poll, if (measuring) 200 else 0)
    }

    // ------------------------------------------------------------------ formato

    private fun buildFormats() {
        val c = caps ?: return
        formatRow.removeAllViews()
        for (f in c.formats) {
            val (title, detail) = when (f) {
                Format.JPEG -> "JPEG" to "${Caps.megapixels(c.jpeg)} MP"
                Format.MAX -> "MÁXIMA" to "${Caps.megapixels(engine.sizeOf(c, f))} MP"
                Format.RAW -> "RAW" to "${Caps.megapixels(c.raw!!)} MP DNG"
                Format.RAW_JPEG -> "RAW+JPEG" to "dois arquivos"
            }
            val on = f == format
            formatRow.addView(TextView(this).apply {
                text = android.text.SpannableStringBuilder()
                    .append(title, android.text.style.StyleSpan(android.graphics.Typeface.BOLD), 0)
                    .append("\n").append(detail, android.text.style.RelativeSizeSpan(0.78f), 0)
                textSize = 12f
                gravity = Gravity.CENTER
                setLineSpacing(0f, 0.95f)
                maxLines = 2
                setTextColor(if (on) Color.BLACK else Look.TEXT)
                background = round(if (on) Look.ACCENT else Color.TRANSPARENT, 9f)
                contentDescription = "Formato $title $detail"
                setOnClickListener { pickFormat(f) }
            }, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.MATCH_PARENT, 1f))
        }
    }

    fun pickFormat(f: Format) {
        if (f == format) return
        format = f
        store.prefs.edit().putString("format", f.name).apply()
        buildFormats()
        tryStart()
    }

    // ------------------------------------------------------------------ disparo

    private fun rotation(): Int {
        val c = caps ?: return 0
        return if (c.front) (c.sensorOrientation - deviceRotation + 360) % 360 else (c.sensorOrientation + deviceRotation) % 360
    }

    private fun onShutterPressed() {
        if (countdown != null) {
            cancelCountdown()
            return
        }
        if (timerSeconds == 0) shootNow() else {
            overlay.count = timerSeconds
            countdown = object : Runnable {
                override fun run() {
                    overlay.count--
                    if (overlay.count <= 0) {
                        countdown = null
                        shootNow()
                    } else main.postDelayed(this, 1000)
                }
            }.also { main.postDelayed(it, 1000) }
        }
    }

    private fun cancelCountdown() {
        countdown?.let { main.removeCallbacks(it) }
        countdown = null
        overlay.count = 0
    }

    fun shootNow() {
        if (caps == null || !allowed()) return
        shutter.performHapticFeedback(HapticFeedbackConstants.VIRTUAL_KEY)
        shutter.working = true
        engine.shoot(rotation())
    }

    override fun onKeyDown(code: Int, e: KeyEvent): Boolean {
        if (code == KeyEvent.KEYCODE_VOLUME_DOWN || code == KeyEvent.KEYCODE_VOLUME_UP || code == KeyEvent.KEYCODE_CAMERA) {
            if (e.repeatCount == 0) onShutterPressed()
            return true
        }
        return super.onKeyDown(code, e)
    }

    // ------------------------------------------------------------------ avisos da câmera

    override fun onReady(caps: Caps, preview: Size, streams: String) {
        this.preview.setBufferSize(preview.width, preview.height)
        Diary.log("prévia $preview, saídas $streams")
        refreshValues()
        test?.onReady()
        if (intent.getBooleanExtra("autoteste", false)) {
            intent.removeExtra("autoteste")
            runTest(intent.getBooleanExtra("manter", false))
        }
    }

    override fun onFrame(info: CameraEngine.FrameInfo) {
        live = info
        refreshValues()
    }

    override fun onShutter() {
        overlay.blink()
        val audio = getSystemService(AudioManager::class.java)
        if (store.flag("sound", true) && audio.ringerMode == AudioManager.RINGER_MODE_NORMAL) {
            val s = sound ?: MediaActionSound().also { it.load(MediaActionSound.SHUTTER_CLICK); sound = it }
            s.play(MediaActionSound.SHUTTER_CLICK)
        }
    }

    override fun onBusy(busy: Boolean, text: String?) {
        shutter.working = busy
        if (text != null) say("$text…", Look.TEXT, 15_000)
    }

    override fun onTaken(thumb: Bitmap, raw: Boolean) = this.thumb.show(thumb, raw)

    override fun onSaved(photos: List<Saved>, tookMs: Long) {
        val text = photos.joinToString("  +  ") {
            "${if (it.isRaw) "RAW" else "JPEG"} ${Caps.megapixels(it.size)} MP, ${size(it.bytes)}"
        }
        say("Salvo: $text em ${String.format(Locale.US, "%.1f", tookMs / 1000f).replace('.', ',')} s", Look.GOOD, 3500)
        val shown = photos.firstOrNull { !it.isRaw } ?: photos.first()
        thumb.show(shown.thumb ?: photos.firstNotNullOfOrNull { it.thumb }, photos.any { it.isRaw })
        if (format == Format.MAX) buildFormats()          // o tamanho real pode ter mudado no plano B
        test?.onSaved(photos, tookMs)
    }

    override fun onProblem(text: String) {
        Diary.log("aviso: $text")
        say(text, Look.BAD, 9000)
        test?.onProblem(text)
    }

    override fun onFocus(state: Int) = overlay.focusResult(state)

    // ------------------------------------------------------------------ autoteste e relatório

    private fun runTest(keep: Boolean) {
        if (test != null) return
        testScroll.visibility = View.VISIBLE
        testPanel.text = "Testando a câmera…\nDeixe o celular parado, apontado para um lugar iluminado."
        test = SelfTest(this, keep) { text, finished ->
            testPanel.text = if (finished) "TOQUE AQUI PARA ENVIAR O RELATÓRIO\n\n$text" else text
            if (finished) testScroll.scrollTo(0, 0)
            if (finished) {
                test = null
                testPanel.setOnClickListener {
                    testScroll.visibility = View.GONE
                    share(text)
                }
            } else testPanel.setOnClickListener(null)
        }.also { it.start() }
    }

    private fun share(result: String?) {
        val text = buildString {
            append("Câmera Pro ${version()}\n${Build.MANUFACTURER} ${Build.MODEL}, Android ${Build.VERSION.RELEASE}\n\n")
            if (result != null) append(result).append("\n\n")
            append("--- Diário ---\n").append(Diary.text())
        }
        startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_SUBJECT, "Relatório da Câmera Pro")
            putExtra(Intent.EXTRA_TEXT, text.takeLast(90_000))
        }, "Enviar relatório"))
    }

    fun version(): String = try {
        val i = packageManager.getPackageInfo(packageName, 0)
        @Suppress("DEPRECATION")
        "${i.versionName}.${i.versionCode}"
    } catch (e: Exception) {
        "?"
    }

    // ------------------------------------------------------------------ montagem da tela

    @SuppressLint("ClickableViewAccessibility")
    private fun buildUi() {
        val root = FrameLayout(this).apply { setBackgroundColor(Color.BLACK) }
        val column = LinearLayout(this).apply { orientation = LinearLayout.VERTICAL }
        root.addView(column, FrameLayout.LayoutParams(MATCH, MATCH))

        // Barra superior
        torchButton = icon(R.drawable.ic_torch, "Luz contínua") { set(params.copy(torch = !params.torch), presetIndex) }
        timerButton = icon(R.drawable.ic_timer, "Temporizador") {
            timerSeconds = when (timerSeconds) { 0 -> 3; 3 -> 10; else -> 0 }
            timerButton.badge = if (timerSeconds == 0) null else "${timerSeconds}s"
        }
        gridButton = icon(R.drawable.ic_grid, "Grade") { toggle("grid", gridButton) }
        zebraButton = icon(R.drawable.ic_zebra, "Zebra: mostra o que está estourado") { toggle("zebra", zebraButton) }
        peakButton = icon(R.drawable.ic_peak, "Realce do que está em foco") { toggle("peak", peakButton) }
        moreButton = icon(R.drawable.ic_more, "Mais opções") { showMenu() }
        topGap = View(this)
        topBar = LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            for (b in listOf(torchButton, timerButton, gridButton)) addView(b, LinearLayout.LayoutParams(0, dp(40), 1f))
            addView(topGap, LinearLayout.LayoutParams(0, dp(40)))
            for (b in listOf(zebraButton, peakButton, moreButton)) addView(b, LinearLayout.LayoutParams(0, dp(40), 1f))
        }
        column.addView(topBar, LinearLayout.LayoutParams(MATCH, WRAP))

        // Prévia
        preview = PreviewView(this)
        overlay = OverlayView(this)
        histogram = HistogramView(this)
        status = TextView(this).apply {
            textSize = 11f
            setTextColor(0xDDFFFFFF.toInt())
            background = round(0x80000000.toInt(), 6f)
            setPadding(dp(6), dp(2), dp(6), dp(2))
        }
        banner = TextView(this).apply {
            textSize = 13f
            gravity = Gravity.CENTER
            background = round(0xCC000000.toInt(), 14f)
            setPadding(dp(14), dp(8), dp(14), dp(8))
            visibility = View.GONE
        }
        testPanel = TextView(this).apply {
            textSize = 12f
            setTextColor(Look.TEXT)
            setPadding(dp(14), dp(12), dp(14), dp(12))
        }
        testScroll = ScrollView(this).apply {
            background = round(0xE6101010.toInt(), 12f)
            addView(testPanel)
            visibility = View.GONE
        }
        val hud = FrameLayout(this).apply {
            addView(histogram, FrameLayout.LayoutParams(dp(104), dp(52), Gravity.TOP or Gravity.START).margins(8))
            addView(status, FrameLayout.LayoutParams(WRAP, WRAP, Gravity.TOP or Gravity.END).margins(8))
            addView(banner, FrameLayout.LayoutParams(WRAP, WRAP, Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL).margins(12))
            addView(testScroll, FrameLayout.LayoutParams(MATCH, WRAP, Gravity.CENTER).margins(12))
        }
        val frame = PreviewFrame(this).apply {
            addView(preview)
            addView(this@MainActivity.overlay)
            addView(hud)
        }
        overlay.setOnTouchListener { v, e ->
            if (e.actionMasked == MotionEvent.ACTION_UP) tapFocus(e.x, e.y, v.width, v.height)
            true
        }
        preview.onTexture = {
            texture = it
            tryStart()
        }
        preview.onAnalysis = { if (histogram.visibility == View.VISIBLE) histogram.show(it) }
        column.addView(frame, LinearLayout.LayoutParams(MATCH, 0, 1f))

        // Valores
        val values = LinearLayout(this).apply { setPadding(dp(6), dp(2), dp(6), 0) }
        for (d in Dial.values()) {
            val chip = TextView(this).apply {
                gravity = Gravity.CENTER
                textSize = 15f
                setLineSpacing(0f, 0.95f)
                maxLines = 2
                background = round(Color.WHITE, 10f).apply { setTint(Color.TRANSPARENT) }
                contentDescription = d.label
                setOnClickListener { choose(d) }
            }
            chips[d] = chip
            values.addView(chip, LinearLayout.LayoutParams(0, dp(40), if (d == Dial.WB) 1.25f else 1f))
        }
        column.addView(values, LinearLayout.LayoutParams(MATCH, WRAP))

        // Régua
        autoButton = TextView(this).apply {
            text = "AUTO"
            textSize = 11f
            typeface = android.graphics.Typeface.DEFAULT_BOLD
            gravity = Gravity.CENTER
            background = round(Color.WHITE, 14f)
            setOnClickListener { onAuto() }
        }
        ruler = RulerView(this).apply { onStep = { onRuler(it) } }
        column.addView(LinearLayout(this).apply {
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(10), 0, 0, 0)
            addView(autoButton, LinearLayout.LayoutParams(dp(50), dp(28)))
            addView(ruler, LinearLayout.LayoutParams(0, dp(43), 1f))
        }, LinearLayout.LayoutParams(MATCH, WRAP))

        // Predefinições
        presetRow = LinearLayout(this).apply { setPadding(dp(8), 0, dp(8), 0) }
        column.addView(HorizontalScrollView(this).apply {
            isHorizontalScrollBarEnabled = false
            addView(presetRow)
        }, LinearLayout.LayoutParams(MATCH, dp(35)))

        // Formato
        formatRow = LinearLayout(this).apply {
            background = round(Look.CHIP, 11f)
            setPadding(dp(2), dp(2), dp(2), dp(2))
        }
        column.addView(formatRow, LinearLayout.LayoutParams(MATCH, dp(38)).apply {
            setMargins(dp(12), dp(2), dp(12), 0)
        })

        // Disparo
        thumb = ThumbView(this).apply { setOnClickListener { startActivity(Intent(this@MainActivity, ViewerActivity::class.java)) } }
        shutter = ShutterView(this).apply { setOnClickListener { onShutterPressed() } }
        flipButton = icon(R.drawable.ic_flip, "Trocar câmera") { flip() }
        column.addView(FrameLayout(this).apply {
            addView(thumb, FrameLayout.LayoutParams(dp(52), dp(52), Gravity.CENTER_VERTICAL or Gravity.START).apply { leftMargin = dp(32) })
            addView(shutter, FrameLayout.LayoutParams(dp(66), dp(66), Gravity.CENTER))
            addView(flipButton, FrameLayout.LayoutParams(dp(52), dp(52), Gravity.CENTER_VERTICAL or Gravity.END).apply { rightMargin = dp(32) })
        }, LinearLayout.LayoutParams(MATCH, dp(74)))

        // Aviso de permissão
        permissionPanel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setBackgroundColor(Color.BLACK)
            isClickable = true
            setPadding(dp(32), 0, dp(32), 0)
            addView(TextView(this@MainActivity).apply {
                text = "Para fotografar, o app precisa de permissão para usar a câmera."
                textSize = 17f
                gravity = Gravity.CENTER
                setTextColor(Look.TEXT)
            })
            addView(pill("Permitir") {
                if (shouldShowRequestPermissionRationale(Manifest.permission.CAMERA)) requestPermissions(wanted(), 1)
                else startActivity(
                    Intent(Settings.ACTION_APPLICATION_DETAILS_SETTINGS, Uri.fromParts("package", packageName, null))
                )
            }.apply { background.setTint(Look.ACCENT); setTextColor(Color.BLACK); textSize = 16f }, LinearLayout.LayoutParams(WRAP, dp(48)).apply { topMargin = dp(20) })
            visibility = View.GONE
        }
        root.addView(permissionPanel, FrameLayout.LayoutParams(MATCH, MATCH))

        root.setOnApplyWindowInsetsListener { _, insets ->
            fitInsets(insets, column)
            insets
        }
        setContentView(root)
        restoreToggles()
        buildPresets()
        refreshValues()
    }

    private var lastInsets = ""

    /** Recorte no meio da tela: os ícones ficam dos dois lados dele. Em outro lugar: a barra desce. */
    private fun fitInsets(insets: WindowInsets, column: View) {
        if (Build.VERSION.SDK_INT < 28) return
        val bottom = if (Build.VERSION.SDK_INT >= 30) insets.getInsets(WindowInsets.Type.navigationBars()).bottom else 0
        val cut = insets.displayCutout
        val w = resources.displayMetrics.widthPixels
        val rects = cut?.boundingRects ?: emptyList()
        val note = "bordas: baixo $bottom, recorte $rects, tela ${resources.displayMetrics.widthPixels}x${column.rootView.height}"
        if (note != lastInsets) Diary.log(note)
        lastInsets = note
        val centered = rects.isNotEmpty() && rects.all { it.left > w * 0.34f && it.right < w * 0.66f }
        topGap.layoutParams = topGap.layoutParams.apply { width = if (centered) rects.maxOf { it.width() } + dp(8) else 0 }
        column.setPadding(0, if (centered) 0 else cut?.safeInsetTop ?: 0, 0, maxOf(bottom, cut?.safeInsetBottom ?: 0))
    }

    private fun tapFocus(x: Float, y: Float, w: Int, h: Int) {
        val c = caps ?: return
        if (!c.tapFocus) return
        if (!params.autoFocus) set(params.copy(autoFocus = true))
        overlay.focusAt(x, y)
        val u = x / w
        val v = y / h
        // Da tela em pé para a imagem do sensor (a frontal aparece espelhada).
        when (c.sensorOrientation) {
            270 -> engine.focusAt(1 - v, if (c.front) 1 - u else u)
            180 -> engine.focusAt(1 - u, 1 - v)
            0 -> engine.focusAt(u, v)
            else -> engine.focusAt(v, if (c.front) u else 1 - u)
        }
    }

    fun flip() {
        if (cameras.size < 2) return
        val next = cameras.first { it !== caps }
        store.setFlag("front", next.front)
        live = null
        set(params.copy(torch = false), presetIndex)
        useCamera(next)
        tryStart()
    }

    private fun toggle(key: String, b: IconButton) {
        b.on = !b.on
        store.setFlag(key, b.on)
        restoreToggles()
    }

    private fun restoreToggles() {
        gridButton.on = store.flag("grid", false)
        zebraButton.on = store.flag("zebra", false)
        peakButton.on = store.flag("peak", false)
        overlay.grid = gridButton.on
        overlay.level = store.flag("level", false)
        preview.zebra = zebraButton.on
        preview.peaking = peakButton.on
        histogram.visibility = if (store.flag("histogram", true)) View.VISIBLE else View.GONE
        status.visibility = if (store.flag("tech", true)) View.VISIBLE else View.GONE
        if (resumed) updateLevelSensor()
    }

    private fun showMenu() {
        val menu = PopupMenu(this, moreButton)
        fun check(id: Int, title: String, key: String, default: Boolean) {
            menu.menu.add(0, id, 0, title).apply { isCheckable = true; isChecked = store.flag(key, default) }
        }
        check(1, "Histograma", "histogram", true)
        check(2, "Nível", "level", false)
        check(3, "Som do disparo", "sound", true)
        check(4, "Dados técnicos na tela", "tech", true)
        menu.menu.add(0, 5, 0, "Testar a câmera")
        menu.menu.add(0, 6, 0, "Enviar relatório")
        menu.setOnMenuItemClickListener {
            when (it.itemId) {
                1 -> flipFlag("histogram", true)
                2 -> flipFlag("level", false)
                3 -> flipFlag("sound", true)
                4 -> flipFlag("tech", true)
                5 -> runTest(false)
                6 -> share(null)
            }
            true
        }
        menu.show()
    }

    private fun flipFlag(key: String, default: Boolean) {
        store.setFlag(key, !store.flag(key, default))
        restoreToggles()
    }

    private val hideBanner = Runnable { banner.visibility = View.GONE }

    private fun say(text: String, color: Int, ms: Long) {
        banner.text = text
        banner.setTextColor(color)
        banner.visibility = View.VISIBLE
        main.removeCallbacks(hideBanner)
        main.postDelayed(hideBanner, ms)
    }

    private fun refreshThumb() {
        if (!allowed()) return
        Thread {
            val item = Saver.listMine(this).firstOrNull() ?: return@Thread
            val b = ViewerActivity.load(this, item, 320)
            runOnUiThread { if (!isDestroyed) thumb.show(b, item.name.endsWith(".dng")) }
        }.start()
    }

    // ------------------------------------------------------------------ sensores de posição

    private val tiltListener = object : SensorEventListener {
        override fun onSensorChanged(e: SensorEvent) {
            val x = e.values[0]
            val y = e.values[1]
            if (x * x + y * y > 6f) overlay.setTilt(Math.toDegrees(atan2(x.toDouble(), y.toDouble())).toFloat())
        }

        override fun onAccuracyChanged(s: Sensor?, a: Int) = Unit
    }

    private fun updateLevelSensor() {
        sensors.unregisterListener(tiltListener)
        if (!overlay.level) return
        val s = sensors.getDefaultSensor(Sensor.TYPE_GRAVITY) ?: sensors.getDefaultSensor(Sensor.TYPE_ACCELEROMETER) ?: return
        sensors.registerListener(tiltListener, s, SensorManager.SENSOR_DELAY_UI)
    }

    private fun turnIcons() {
        var to = -deviceRotation.toFloat()
        for (v in listOf(torchButton, timerButton, gridButton, zebraButton, peakButton, moreButton, flipButton, thumb)) {
            // Gira pelo caminho mais curto.
            while (to - v.rotation > 180) to -= 360
            while (to - v.rotation < -180) to += 360
            v.animate().rotation(to).setDuration(200).start()
        }
    }

    // ------------------------------------------------------------------ apoio

    /** Esconde só a barra de cima; os botões de voltar e início continuam à mão. */
    private fun hideBars() {
        if (Build.VERSION.SDK_INT >= 30) {
            window.setDecorFitsSystemWindows(false)
            window.insetsController?.run {
                hide(WindowInsets.Type.statusBars())
                systemBarsBehavior = WindowInsetsController.BEHAVIOR_SHOW_TRANSIENT_BARS_BY_SWIPE
            }
        } else {
            @Suppress("DEPRECATION")
            window.decorView.systemUiVisibility = View.SYSTEM_UI_FLAG_FULLSCREEN or
                View.SYSTEM_UI_FLAG_LAYOUT_STABLE or View.SYSTEM_UI_FLAG_LAYOUT_FULLSCREEN
        }
    }

    private fun icon(res: Int, label: String, click: () -> Unit) = IconButton(this, res, label).apply {
        setOnClickListener { click() }
    }

    private fun pill(text: String, click: () -> Unit) = TextView(this).apply {
        this.text = text
        textSize = 13f
        gravity = Gravity.CENTER
        setTextColor(Look.TEXT)
        setPadding(dp(13), 0, dp(13), 0)
        background = round(Color.WHITE, 14f).apply { setTint(Look.CHIP) }
        setOnClickListener { click() }
        layoutParams = LinearLayout.LayoutParams(WRAP, dp(28)).apply {
            gravity = Gravity.CENTER_VERTICAL
            setMargins(dp(4), dp(4), dp(4), dp(4))
        }
    }

    private fun round(color: Int, radius: Float) = GradientDrawable().apply {
        setColor(color)
        cornerRadius = radius * resources.displayMetrics.density
    }

    private fun FrameLayout.LayoutParams.margins(v: Int) = apply { setMargins(dp(v), dp(v), dp(v), dp(v)) }

    private fun dp(v: Int) = (v * resources.displayMetrics.density).roundToInt()

    private fun size(bytes: Long): String =
        String.format(Locale.US, if (bytes < 10_000_000) "%.1f MB" else "%.0f MB", bytes / 1e6).replace('.', ',')

    private companion object {
        const val MATCH = ViewGroup.LayoutParams.MATCH_PARENT
        const val WRAP = ViewGroup.LayoutParams.WRAP_CONTENT
    }
}

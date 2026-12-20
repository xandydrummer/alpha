package com.example.camdiag

import android.Manifest
import android.app.Activity
import android.content.Intent
import android.content.pm.PackageManager
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.hardware.camera2.CameraMetadata
import android.os.Build
import android.os.Bundle
import android.view.Gravity
import android.view.Surface
import android.view.SurfaceHolder
import android.view.View
import android.widget.AdapterView
import android.widget.ArrayAdapter
import android.widget.Button
import android.widget.CheckBox
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.SeekBar
import android.widget.Spinner
import android.widget.TextView
import com.example.camdiag.camera.CameraEngine
import com.example.camdiag.camera.CaptureFormat
import com.example.camdiag.camera.Capabilities
import com.example.camdiag.camera.CameraSettings
import com.example.camdiag.camera.Options
import com.example.camdiag.camera.Presets
import com.example.camdiag.camera.SettingsStore
import com.example.camdiag.camera.levelName
import com.example.camdiag.ui.AspectSurfaceView
import com.example.camdiag.ui.HistogramView
import kotlin.math.abs

class MainActivity : Activity() {

    private lateinit var engine: CameraEngine
    private lateinit var store: SettingsStore
    private lateinit var surfaceView: AspectSurfaceView
    private lateinit var histogram: HistogramView
    private lateinit var status: TextView
    private lateinit var appliedView: TextView

    private lateinit var presetSpin: Spinner
    private lateinit var cameraSpin: Spinner
    private lateinit var manualBox: CheckBox
    private lateinit var isoLabel: TextView
    private lateinit var isoBar: SeekBar
    private lateinit var shutLabel: TextView
    private lateinit var shutBar: SeekBar
    private lateinit var evLabel: TextView
    private lateinit var evBar: SeekBar
    private lateinit var awbSpin: Spinner
    private lateinit var afBox: CheckBox
    private lateinit var focusLabel: TextView
    private lateinit var focusBar: SeekBar
    private lateinit var rawButton: Button
    private lateinit var bothButton: Button

    private lateinit var shutterButton: Button
    private var captureFormat = CaptureFormat.JPEG

    private var settings = CameraSettings()
    private var caps: Capabilities? = null
    private var isoOptions: List<Int> = listOf(100)
    private var shutterOptions: List<Long> = listOf(8_000_000L)
    private var cameraIds: List<String> = emptyList()
    private var cameraId: String? = null
    private var surfaceReady = false

    private val engineListener = object : CameraEngine.Listener {
        override fun onCapabilities(caps: Capabilities) = runOnUiThread { onCaps(caps) }
        override fun onStreams(description: String) = runOnUiThread {
            status.text = "${status.text.toString().substringBefore(" | ")} | $description"
        }
        override fun onHistogram(bins: IntArray) = runOnUiThread { histogram.update(bins) }
        override fun onApplied(iso: Int, exposureNs: Long, aeMode: Int) = runOnUiThread {
            val mode = if (aeMode == CameraMetadata.CONTROL_AE_MODE_OFF) "manual" else "automático"
            appliedView.text = "Aplicado: ISO $iso · ${Options.shutterLabel(exposureNs)} · $mode"
        }
        override fun onMessage(text: String) = runOnUiThread { toast(text) }
        override fun onError(text: String) = runOnUiThread {
            status.text = "Erro: $text"
            toast(text)
        }
    }

    // ---------------------------------------------------------------- ciclo de vida

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        store = SettingsStore(this)
        settings = store.load()
        engine = CameraEngine(this, engineListener)
        cameraIds = CameraEngine.backCameras(this)
        cameraId = cameraIds.firstOrNull()
        buildUi()
        syncUi()
        ensurePermissions()
    }

    override fun onResume() {
        super.onResume()
        if (surfaceReady) openCurrent()
    }

    override fun onPause() {
        engine.stop()
        super.onPause()
    }

    override fun onDestroy() {
        engine.release()
        super.onDestroy()
    }

    // ---------------------------------------------------------------- permissões e câmera

    private fun ensurePermissions() {
        val need = mutableListOf<String>()
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) {
            need += Manifest.permission.CAMERA
        }
        if (Build.VERSION.SDK_INT < 29 &&
            checkSelfPermission(Manifest.permission.WRITE_EXTERNAL_STORAGE) != PackageManager.PERMISSION_GRANTED
        ) {
            need += Manifest.permission.WRITE_EXTERNAL_STORAGE
        }
        if (need.isEmpty()) openCurrent() else requestPermissions(need.toTypedArray(), 1)
    }

    override fun onRequestPermissionsResult(requestCode: Int, permissions: Array<out String>, grantResults: IntArray) {
        super.onRequestPermissionsResult(requestCode, permissions, grantResults)
        if (grantResults.isNotEmpty() && grantResults.all { it == PackageManager.PERMISSION_GRANTED }) {
            openCurrent()
        } else {
            status.text = "Permissão de câmera negada"
        }
    }

    private fun openCurrent() {
        if (!surfaceReady) return
        val id = cameraId ?: run {
            status.text = "Nenhuma câmera traseira encontrada"
            return
        }
        if (checkSelfPermission(Manifest.permission.CAMERA) != PackageManager.PERMISSION_GRANTED) return
        val ps = CameraEngine.previewSizeFor(this, id)
        surfaceView.holder.setFixedSize(ps.width, ps.height)
        surfaceView.setRatio(ps.width, ps.height)
        engine.open(id, surfaceView.holder.surface, displayDegrees())
    }

    private fun displayDegrees(): Int = when (windowManager.defaultDisplay.rotation) {
        Surface.ROTATION_90 -> 90
        Surface.ROTATION_180 -> 180
        Surface.ROTATION_270 -> 270
        else -> 0
    }

    private fun onCaps(c: Capabilities) {
        caps = c
        isoOptions = Options.isoStops.filter { it >= c.isoRange.lower && it <= c.isoRange.upper }
            .ifEmpty { listOf(c.isoRange.lower) }
        shutterOptions = Options.shutterNs.filter { it >= c.expRange.lower && it <= c.expRange.upper }
            .ifEmpty { listOf(c.expRange.lower) }
        isoBar.max = isoOptions.size - 1
        shutBar.max = shutterOptions.size - 1
        rawButton.isEnabled = c.rawSupported
        bothButton.isEnabled = c.rawSupported
        status.text = "${c.cameraId} · ${levelName(c.level)} · RAW ${if (c.rawSupported) "sim" else "não"}"
        syncUi()
        engine.setSettings(settings)
    }

    // ---------------------------------------------------------------- estado

    private fun update(newSettings: CameraSettings) {
        if (newSettings == settings) return
        settings = newSettings
        store.save(settings)
        engine.setSettings(settings)
        syncUi()
    }

    /** Reflete o estado atual nos controles, sem disparar novas alterações. */
    private fun syncUi() {
        val idx = Presets.builtIn.indexOfFirst { it.settings == settings }
        presetSpin.setSelection(if (idx >= 0) idx else Presets.builtIn.size, false)

        if (manualBox.isChecked != settings.manualExposure) manualBox.isChecked = settings.manualExposure
        if (afBox.isChecked != settings.autoFocus) afBox.isChecked = settings.autoFocus

        val manual = settings.manualExposure
        focusBar.isEnabled = !settings.autoFocus

        isoBar.progress = nearestIso(settings.iso)
        shutBar.progress = nearestShutter(settings.exposureNs)
        evBar.progress = Math.round(settings.evStops / 0.5f) + 6
        focusBar.progress = Math.round(settings.focusFraction * 100f)

        val awbIdx = Options.awbOptions.indexOfFirst { it.second == settings.awbMode }.coerceAtLeast(0)
        awbSpin.setSelection(awbIdx, false)

        isoLabel.text = "ISO ${isoOptions.getOrElse(isoBar.progress) { settings.iso }}"
        shutLabel.text = "Obturador ${Options.shutterLabel(shutterOptions.getOrElse(shutBar.progress) { settings.exposureNs })}"
        evLabel.text = "Compensação EV %+.1f".format(settings.evStops)
        focusLabel.text = if (settings.focusFraction <= 0f) "Foco: infinito"
        else "Foco: %d%% da distância mínima".format(Math.round(settings.focusFraction * 100))
    }

    private fun nearestIso(v: Int): Int =
        isoOptions.indices.minByOrNull { abs(isoOptions[it] - v) } ?: 0

    private fun nearestShutter(v: Long): Int =
        shutterOptions.indices.minByOrNull { abs(shutterOptions[it] - v) } ?: 0

    // ---------------------------------------------------------------- interface

    private fun dp(v: Int): Int = Math.round(v * resources.displayMetrics.density)

    private fun buildUi() {
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            setBackgroundColor(Color.BLACK)
        }

        val previewFrame = FrameLayout(this)
        surfaceView = AspectSurfaceView(this)
        surfaceView.holder.addCallback(object : SurfaceHolder.Callback {
            override fun surfaceCreated(holder: SurfaceHolder) {
                surfaceReady = true
                ensurePermissions()
            }

            override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) {}

            override fun surfaceDestroyed(holder: SurfaceHolder) {
                surfaceReady = false
                engine.stop()
            }
        })
        previewFrame.addView(
            surfaceView,
            FrameLayout.LayoutParams(FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT, Gravity.CENTER)
        )

        histogram = HistogramView(this)
        previewFrame.addView(
            histogram,
            FrameLayout.LayoutParams(dp(180), dp(90), Gravity.TOP or Gravity.END).apply {
                setMargins(dp(8), dp(8), dp(8), dp(8))
            }
        )

        status = TextView(this).apply {
            setTextColor(Color.WHITE)
            textSize = 12f
            setBackgroundColor(Color.argb(150, 0, 0, 0))
            setPadding(dp(6), dp(3), dp(6), dp(3))
            text = "Iniciando câmera..."
        }
        previewFrame.addView(
            status,
            FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.START).apply {
                setMargins(dp(8), dp(8), dp(8), dp(8))
            }
        )
        appliedView = TextView(this).apply {
            setTextColor(Color.YELLOW)
            textSize = 12f
            setBackgroundColor(Color.argb(150, 0, 0, 0))
            setPadding(dp(6), dp(3), dp(6), dp(3))
            text = "Aplicado: aguardando câmera"
        }
        previewFrame.addView(
            appliedView,
            FrameLayout.LayoutParams(FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT, Gravity.TOP or Gravity.START).apply {
                setMargins(dp(8), dp(40), dp(8), dp(8))
            }
        )

        val shutterBar = LinearLayout(this).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        val formatSpin = spinner(listOf("JPEG", "RAW", "JPEG+RAW")) { pos ->
            captureFormat = CaptureFormat.values()[pos]
        }
        shutterButton = Button(this).apply {
            background = GradientDrawable().apply {
                shape = GradientDrawable.OVAL
                setColor(Color.WHITE)
                setStroke(dp(4), Color.GRAY)
            }
            setOnClickListener {
                toast("Disparando ($captureFormat)...")
                engine.capture(captureFormat)
            }
        }
        shutterBar.addView(formatSpin, LinearLayout.LayoutParams(dp(130), LinearLayout.LayoutParams.WRAP_CONTENT))
        shutterBar.addView(shutterButton, LinearLayout.LayoutParams(dp(72), dp(72)).apply { leftMargin = dp(12) })
        previewFrame.addView(
            shutterBar,
            FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.BOTTOM or Gravity.CENTER_HORIZONTAL
            ).apply { setMargins(dp(8), dp(8), dp(8), dp(12)) }
        )

        root.addView(previewFrame, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 3f))

        val panel = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(12), dp(8), dp(12), dp(12))
        }

        panel.addView(label("Predefinição"))
        presetSpin = spinner(Presets.builtIn.map { it.name } + "Personalizado") { pos ->
            if (pos < Presets.builtIn.size) update(Presets.builtIn[pos].settings)
        }
        panel.addView(presetSpin)

        panel.addView(label("Câmera"))
        cameraSpin = spinner(cameraIds.map { "Câmera $it" }) { pos ->
            val id = cameraIds.getOrNull(pos)
            if (id != null && id != cameraId) {
                cameraId = id
                status.text = "Trocando para câmera $id..."
                openCurrent()
            }
        }
        panel.addView(cameraSpin)

        manualBox = CheckBox(this).apply {
            text = "Exposição manual (ISO e obturador)"
            setTextColor(Color.WHITE)
            setOnCheckedChangeListener { _, checked ->
                if (checked != settings.manualExposure) update(settings.copy(manualExposure = checked))
            }
        }
        panel.addView(manualBox)

        isoLabel = label("ISO")
        panel.addView(isoLabel)
        isoBar = seek(0) { p ->
            val v = isoOptions.getOrElse(p) { settings.iso }
            update(settings.copy(iso = v, manualExposure = true))
        }
        panel.addView(isoBar)

        shutLabel = label("Obturador")
        panel.addView(shutLabel)
        shutBar = seek(0) { p ->
            val v = shutterOptions.getOrElse(p) { settings.exposureNs }
            update(settings.copy(exposureNs = v, manualExposure = true))
        }
        panel.addView(shutBar)

        evLabel = label("Compensação EV")
        panel.addView(evLabel)
        evBar = seek(12) { p -> update(settings.copy(evStops = (p - 6) * 0.5f, manualExposure = false)) }
        panel.addView(evBar)

        panel.addView(label("Balanço de branco"))
        awbSpin = spinner(Options.awbOptions.map { it.first }) { pos ->
            val mode = Options.awbOptions[pos].second
            if (mode != settings.awbMode) update(settings.copy(awbMode = mode))
        }
        panel.addView(awbSpin)

        afBox = CheckBox(this).apply {
            text = "Autofoco contínuo"
            setTextColor(Color.WHITE)
            setOnCheckedChangeListener { _, checked ->
                if (checked != settings.autoFocus) update(settings.copy(autoFocus = checked))
            }
        }
        panel.addView(afBox)

        focusLabel = label("Foco")
        panel.addView(focusLabel)
        focusBar = seek(100) { p -> update(settings.copy(focusFraction = p / 100f)) }
        panel.addView(focusBar)

        panel.addView(label("Captura"))
        val row = LinearLayout(this).apply { orientation = LinearLayout.HORIZONTAL }
        row.addView(button("JPEG") { engine.capture(CaptureFormat.JPEG) }, weightParams())
        rawButton = button("RAW") { engine.capture(CaptureFormat.RAW) }
        rawButton.isEnabled = false
        row.addView(rawButton, weightParams())
        bothButton = button("JPEG+RAW") { engine.capture(CaptureFormat.JPEG_RAW) }
        bothButton.isEnabled = false
        row.addView(bothButton, weightParams())
        panel.addView(row)

        panel.addView(button("Diagnóstico do aparelho") {
            startActivity(Intent(this, DiagnosticsActivity::class.java))
        })

        val scroll = ScrollView(this).apply { addView(panel) }
        root.addView(scroll, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.MATCH_PARENT, 2f))
        setContentView(root)
    }

    private fun label(text: String): TextView = TextView(this).apply {
        this.text = text
        setTextColor(Color.WHITE)
        textSize = 14f
        setPadding(0, dp(8), 0, 0)
    }

    private fun seek(max: Int, onChange: (Int) -> Unit): SeekBar = SeekBar(this).apply {
        this.max = max
        setOnSeekBarChangeListener(object : SeekBar.OnSeekBarChangeListener {
            override fun onProgressChanged(bar: SeekBar, progress: Int, fromUser: Boolean) {
                if (fromUser) onChange(progress)
            }

            override fun onStartTrackingTouch(bar: SeekBar) {}
            override fun onStopTrackingTouch(bar: SeekBar) {}
        })
        // Impede que a tela com rolagem roube o toque do slider.
        setOnTouchListener { v, _ ->
            v.parent?.requestDisallowInterceptTouchEvent(true)
            false
        }
    }

    private fun spinner(items: List<String>, onPick: (Int) -> Unit): Spinner = Spinner(this).apply {
        adapter = ArrayAdapter(this@MainActivity, android.R.layout.simple_spinner_item, items).also {
            it.setDropDownViewResource(android.R.layout.simple_spinner_dropdown_item)
        }
        onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, pos: Int, id: Long) = onPick(pos)
            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }
    }

    private fun button(text: String, onClick: () -> Unit): Button = Button(this).apply {
        this.text = text
        setOnClickListener { onClick() }
    }

    private fun weightParams(): LinearLayout.LayoutParams =
        LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f)

    private fun toast(text: String) {
        android.widget.Toast.makeText(this, text, android.widget.Toast.LENGTH_SHORT).show()
    }
}

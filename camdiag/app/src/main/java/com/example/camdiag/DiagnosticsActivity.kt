package com.example.camdiag

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.os.Build
import android.os.Bundle
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView
import com.example.camdiag.camera.levelName

/** Relatório técnico das câmeras do aparelho, para compartilhar. */
class DiagnosticsActivity : Activity() {

    private lateinit var report: String

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        report = buildReport()

        val reportView = TextView(this).apply {
            textSize = 13f
            setTextIsSelectable(true)
            this.text = report
        }
        val shareButton = Button(this).apply {
            text = "Compartilhar relatório"
            setOnClickListener {
                val intent = Intent(Intent.ACTION_SEND).apply {
                    type = "text/plain"
                    putExtra(Intent.EXTRA_TEXT, report)
                }
                startActivity(Intent.createChooser(intent, "Enviar relatório"))
            }
        }
        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(32, 32, 32, 32)
            addView(shareButton)
            addView(reportView, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }
        setContentView(ScrollView(this).apply { addView(content) })
    }

    private fun buildReport(): String {
        val sb = StringBuilder()
        sb.append("Aparelho: ").append(Build.MANUFACTURER).append(' ').append(Build.MODEL).append('\n')
        sb.append("Android ").append(Build.VERSION.RELEASE)
            .append(" (SDK ").append(Build.VERSION.SDK_INT).append(")\n\n")
        try {
            val cm = getSystemService(Context.CAMERA_SERVICE) as CameraManager
            for (id in cm.cameraIdList) {
                val c = cm.getCameraCharacteristics(id)
                sb.append("=== Câmera ").append(id).append(" ===\n")
                sb.append("Nível: ").append(levelName(c.get(CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL) ?: -1)).append('\n')
                val caps = c.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: IntArray(0)
                sb.append("MANUAL_SENSOR: ")
                    .append(caps.contains(CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR)).append('\n')
                sb.append("RAW: ")
                    .append(caps.contains(CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_RAW)).append('\n')
                sb.append("ISO: ").append(c.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE)).append('\n')
                sb.append("Exposição (ns): ").append(c.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE)).append('\n')
                sb.append("Foco mínimo (dioptrias): ").append(c.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE)).append('\n')
                sb.append("Compensação EV: ").append(c.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE))
                    .append(" passo ").append(c.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP)).append('\n')
                val map = c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
                if (map != null) {
                    sb.append("Formatos de saída:\n")
                    for (fmt in map.outputFormats) {
                        val biggest = map.getOutputSizes(fmt)?.maxByOrNull { it.width.toLong() * it.height }
                        sb.append("  ").append(fmt).append(" — máx ")
                            .append(biggest?.let { "${it.width}x${it.height}" } ?: "?").append('\n')
                    }
                }
                if (map != null) {
                    sb.append("Alta resolução JPEG: ")
                        .append(map.getHighResolutionOutputSizes(256)?.joinToString { "${it.width}x${it.height}" } ?: "nenhuma")
                        .append('\n')
                    sb.append("Alta resolução RAW: ")
                        .append(map.getHighResolutionOutputSizes(32)?.joinToString { "${it.width}x${it.height}" } ?: "nenhuma")
                        .append('\n')
                }
                sb.append('\n')
            }
        } catch (e: Exception) {
            sb.append("Erro ao ler câmeras: ").append(e.message).append('\n')
        }
        return sb.toString()
    }
}

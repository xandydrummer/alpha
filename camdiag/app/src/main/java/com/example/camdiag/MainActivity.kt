package com.example.camdiag

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.os.Build
import android.os.Bundle
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

class MainActivity : Activity() {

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
            setOnClickListener { shareReport() }
        }

        val content = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(32, 32, 32, 32)
            addView(shareButton)
            addView(reportView, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
        }

        setContentView(ScrollView(this).apply { addView(content) })
    }

    private fun shareReport() {
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_TEXT, report)
        }
        startActivity(Intent.createChooser(intent, "Enviar relatório"))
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

                val level = c.get(CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL)
                sb.append("Nível de hardware: ").append(levelName(level)).append('\n')

                val caps = c.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: IntArray(0)
                sb.append("MANUAL_SENSOR: ")
                    .append(caps.contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR))
                    .append('\n')
                sb.append("RAW: ")
                    .append(caps.contains(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES_RAW))
                    .append('\n')

                sb.append("Faixa de ISO: ")
                    .append(c.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE) ?: "não informado")
                    .append('\n')
                sb.append("Faixa de exposição (ns): ")
                    .append(c.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE) ?: "não informado")
                    .append('\n')

                val lensAperture = c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_APERTURES)
                sb.append("Aberturas disponíveis: ")
                    .append(lensAperture?.joinToString() ?: "fixa / não informado")
                    .append('\n')

                val map = c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)
                if (map != null) {
                    sb.append("Formatos de saída:\n")
                    for (fmt in map.outputFormats) {
                        val biggest = map.getOutputSizes(fmt)?.maxByOrNull { it.width.toLong() * it.height }
                        sb.append("  ").append(formatName(fmt)).append(" (").append(fmt).append(") — máx ")
                            .append(biggest?.let { "${it.width}x${it.height}" } ?: "?")
                            .append('\n')
                    }
                } else {
                    sb.append("Mapa de formatos não disponível\n")
                }
                sb.append('\n')
            }
        } catch (e: Exception) {
            sb.append("Erro ao ler câmeras: ").append(e.message).append('\n')
        }
        return sb.toString()
    }

    private fun levelName(level: Int?): String = when (level) {
        CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_LEGACY -> "LEGACY"
        CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_LIMITED -> "LIMITED"
        CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_FULL -> "FULL"
        CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_3 -> "LEVEL_3"
        CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_EXTERNAL -> "EXTERNAL"
        else -> "desconhecido ($level)"
    }

    private fun formatName(fmt: Int): String = when (fmt) {
        32 -> "RAW_SENSOR"
        37 -> "RAW10"
        38 -> "RAW12"
        36 -> "RAW_PRIVATE"
        256 -> "JPEG"
        35 -> "YUV_420_888"
        34 -> "PRIVATE"
        else -> "outro"
    }
}

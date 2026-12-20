package com.example.camdiag.camera

import android.content.Context
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraMetadata

enum class CaptureFormat { JPEG, RAW, JPEG_RAW }

/** Estado completo dos controles. Valores fora da faixa do aparelho são ajustados pelo motor. */
data class CameraSettings(
    val manualExposure: Boolean = false,
    val iso: Int = 100,
    val exposureNs: Long = 8_000_000L,      // 1/125 s
    val evStops: Float = 0f,                // -3.0 .. +3.0, passos de 0,5
    val awbMode: Int = CameraMetadata.CONTROL_AWB_MODE_AUTO,
    val autoFocus: Boolean = true,
    val focusFraction: Float = 0f           // 0 = infinito, 1 = distância mínima do aparelho
)

data class Preset(val name: String, val settings: CameraSettings)

object Options {
    val isoStops: IntArray = intArrayOf(
        100, 125, 160, 200, 250, 320, 400, 500, 640, 800, 1000, 1250,
        1600, 2000, 2500, 3200, 4000, 5000, 6400, 8000, 10000, 12800, 16000
    )

    val shutterNs: LongArray = longArrayOf(
        125_000L, 250_000L, 500_000L, 1_000_000L, 2_000_000L, 4_000_000L,
        8_000_000L, 16_666_667L, 33_333_333L, 66_666_667L, 125_000_000L,
        250_000_000L, 500_000_000L, 1_000_000_000L, 2_000_000_000L,
        4_000_000_000L, 8_000_000_000L
    )

    val awbOptions: List<Pair<String, Int>> = listOf(
        "Automático" to CameraMetadata.CONTROL_AWB_MODE_AUTO,
        "Luz do dia" to CameraMetadata.CONTROL_AWB_MODE_DAYLIGHT,
        "Nublado" to CameraMetadata.CONTROL_AWB_MODE_CLOUDY_DAYLIGHT,
        "Sombra" to CameraMetadata.CONTROL_AWB_MODE_SHADE,
        "Incandescente" to CameraMetadata.CONTROL_AWB_MODE_INCANDESCENT,
        "Fluorescente" to CameraMetadata.CONTROL_AWB_MODE_FLUORESCENT
    )

    fun shutterLabel(ns: Long): String =
        if (ns >= 1_000_000_000L) "%.1f s".format(ns / 1e9)
        else "1/${Math.round(1e9 / ns)} s"
}

object Presets {
    val builtIn: List<Preset> = listOf(
        Preset("Automático", CameraSettings()),
        Preset("Retrato", CameraSettings(evStops = 0.5f)),
        Preset(
            "Paisagem",
            CameraSettings(manualExposure = true, iso = 100, exposureNs = 8_000_000L, autoFocus = false, focusFraction = 0f)
        ),
        Preset(
            "Movimento",
            CameraSettings(manualExposure = true, iso = 400, exposureNs = 1_000_000L)
        ),
        Preset(
            "Interior",
            CameraSettings(
                manualExposure = true, iso = 1600, exposureNs = 16_666_667L,
                awbMode = CameraMetadata.CONTROL_AWB_MODE_INCANDESCENT
            )
        ),
        Preset(
            "Estúdio",
            CameraSettings(
                manualExposure = true, iso = 100, exposureNs = 16_666_667L,
                awbMode = CameraMetadata.CONTROL_AWB_MODE_DAYLIGHT, autoFocus = false, focusFraction = 0.3f
            )
        ),
        Preset(
            "Noturno (tripé)",
            CameraSettings(manualExposure = true, iso = 800, exposureNs = 250_000_000L, autoFocus = false, focusFraction = 0f)
        ),
        Preset(
            "Astro (tripé)",
            CameraSettings(manualExposure = true, iso = 3200, exposureNs = 250_000_000L, autoFocus = false, focusFraction = 0f)
        )
    )
}

/** Guarda a última configuração usada, para reabrir o app como estava. */
class SettingsStore(context: Context) {
    private val prefs = context.getSharedPreferences("camdiag_settings", Context.MODE_PRIVATE)

    fun load(): CameraSettings = CameraSettings(
        manualExposure = prefs.getBoolean("manual", false),
        iso = prefs.getInt("iso", 100),
        exposureNs = prefs.getLong("exposure", 8_000_000L),
        evStops = prefs.getFloat("ev", 0f),
        awbMode = prefs.getInt("awb", CameraMetadata.CONTROL_AWB_MODE_AUTO),
        autoFocus = prefs.getBoolean("af", true),
        focusFraction = prefs.getFloat("focus", 0f)
    )

    fun save(s: CameraSettings) {
        prefs.edit()
            .putBoolean("manual", s.manualExposure)
            .putInt("iso", s.iso)
            .putLong("exposure", s.exposureNs)
            .putFloat("ev", s.evStops)
            .putInt("awb", s.awbMode)
            .putBoolean("af", s.autoFocus)
            .putFloat("focus", s.focusFraction)
            .apply()
    }
}

fun levelName(level: Int): String = when (level) {
    CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_LEGACY -> "LEGACY"
    CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_LIMITED -> "LIMITED"
    CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_FULL -> "FULL"
    CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_3 -> "LEVEL_3"
    CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_EXTERNAL -> "EXTERNAL"
    else -> "desconhecido"
}

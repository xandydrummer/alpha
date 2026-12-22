package com.xandydrummer.camerapro

import android.content.Context
import android.graphics.ImageFormat
import android.graphics.Rect
import android.graphics.SurfaceTexture
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CameraManager
import android.hardware.camera2.CameraMetadata
import android.hardware.camera2.CaptureRequest
import android.os.Build
import android.util.Range
import android.util.Size
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** O que uma câmera do aparelho sabe fazer. */
class Caps(val id: String, val c: CameraCharacteristics) {

    val front: Boolean = c.get(CameraCharacteristics.LENS_FACING) == CameraCharacteristics.LENS_FACING_FRONT
    private val abilities: IntArray = c.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: IntArray(0)
    val manualSensor: Boolean = abilities.contains(CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_MANUAL_SENSOR)
    private val map = c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP)

    val isoRange: Range<Int> = c.get(CameraCharacteristics.SENSOR_INFO_SENSITIVITY_RANGE) ?: Range(100, 800)
    val expRange: Range<Long> =
        c.get(CameraCharacteristics.SENSOR_INFO_EXPOSURE_TIME_RANGE) ?: Range(125_000L, 100_000_000L)
    val isoSteps: List<Int> = Scales.iso(isoRange.lower, isoRange.upper)
    val shutterSteps: List<Long> = Scales.shutter(expRange.lower, expRange.upper)

    private val evUnit: Float = c.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_STEP)
        ?.let { if (it.denominator != 0) it.numerator.toFloat() / it.denominator else 0f } ?: 0f
    private val evLimits: Range<Int> = c.get(CameraCharacteristics.CONTROL_AE_COMPENSATION_RANGE) ?: Range(0, 0)

    /** Passos de compensação em EV, de 1/3 em 1/3 quando o aparelho permite. */
    val evSteps: List<Float> = if (evUnit <= 0f || evLimits.upper <= evLimits.lower) listOf(0f) else {
        val lim = min(abs(evLimits.lower * evUnit), evLimits.upper * evUnit).coerceAtMost(4f)
        val n = (lim * 3 + 0.01f).toInt()
        (-n..n).map { it / 3f }
    }

    fun evIndex(ev: Float): Int =
        if (evUnit <= 0f) 0 else (ev / evUnit).roundToInt().coerceIn(evLimits.lower, evLimits.upper)

    val awbModes: IntArray = c.get(CameraCharacteristics.CONTROL_AWB_AVAILABLE_MODES) ?: intArrayOf(1)
    val afModes: IntArray = c.get(CameraCharacteristics.CONTROL_AF_AVAILABLE_MODES) ?: intArrayOf(0)
    val minFocus: Float = c.get(CameraCharacteristics.LENS_INFO_MINIMUM_FOCUS_DISTANCE) ?: 0f
    val manualFocus: Boolean = minFocus > 0f && afModes.contains(CameraMetadata.CONTROL_AF_MODE_OFF)
    val continuousFocus: Boolean = afModes.contains(CameraMetadata.CONTROL_AF_MODE_CONTINUOUS_PICTURE)
    val tapFocus: Boolean = (c.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AF) ?: 0) > 0 &&
        afModes.contains(CameraMetadata.CONTROL_AF_MODE_AUTO)
    val aeRegions: Boolean = (c.get(CameraCharacteristics.CONTROL_MAX_REGIONS_AE) ?: 0) > 0
    val focusSteps: List<Float> = if (!manualFocus) listOf(0f) else (0..50).map { minFocus * it / 50f }

    val sensorOrientation: Int = c.get(CameraCharacteristics.SENSOR_ORIENTATION) ?: 90
    val active: Rect = c.get(CameraCharacteristics.SENSOR_INFO_ACTIVE_ARRAY_SIZE) ?: Rect(0, 0, 4000, 3000)
    val flash: Boolean = c.get(CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
    val shadingMap: Boolean = c.get(CameraCharacteristics.STATISTICS_INFO_AVAILABLE_LENS_SHADING_MAP_MODES)
        ?.contains(CameraMetadata.STATISTICS_LENS_SHADING_MAP_MODE_ON) == true
    val zsl: Boolean = c.availableCaptureRequestKeys.contains(CaptureRequest.CONTROL_ENABLE_ZSL)
    val pipelineDepth: Int = c.get(CameraCharacteristics.REQUEST_PIPELINE_MAX_DEPTH)?.toInt() ?: 8
    val aperture: Float = c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_APERTURES)?.firstOrNull() ?: 0f
    val focalMm: Float = c.get(CameraCharacteristics.LENS_INFO_AVAILABLE_FOCAL_LENGTHS)?.firstOrNull() ?: 0f

    /** Maior JPEG que a câmera entrega na velocidade normal. */
    val jpeg: Size = biggest(map?.getOutputSizes(ImageFormat.JPEG)) ?: Size(1920, 1080)

    /** JPEG maior ainda, em modo lento, se o aparelho oferecer. */
    val jpegHigh: Size? = biggest(map?.getHighResolutionOutputSizes(ImageFormat.JPEG))?.takeIf { area(it) > area(jpeg) * 1.05 }

    val raw: Size? = if (!abilities.contains(CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_RAW)) null else {
        val sizes = map?.getOutputSizes(ImageFormat.RAW_SENSOR)
        // O gravador do Android exige o tamanho exato do sensor; se ele estiver na lista, é o preferido.
        val exact = c.get(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE)
        sizes?.firstOrNull { it == exact } ?: biggest(sizes)
    }

    /**
     * JPEG com todos os pontos do sensor (50 MP, por exemplo), sem juntar pixels vizinhos.
     * Só existe se o fabricante liberar para outros apps.
     */
    val jpegFull: Size? = if (Build.VERSION.SDK_INT < 31 ||
        !abilities.contains(CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_ULTRA_HIGH_RESOLUTION_SENSOR)
    ) null else biggest(
        c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP_MAXIMUM_RESOLUTION)?.getOutputSizes(ImageFormat.JPEG)
    )?.takeIf { area(it) > area(jpeg) * 1.05 }

    /** O RAW revelado no app rende uma foto maior que o JPEG da câmera. */
    val maxFromRaw: Boolean = raw != null && (area(raw) > area(jpegHigh ?: jpeg) * 1.05 || forceDevelop)
    val maxSize: Size? = jpegFull ?: if (maxFromRaw) raw else jpegHigh

    val formats: List<Format> = buildList {
        add(Format.JPEG)
        if (maxSize != null) add(Format.MAX)
        if (raw != null) {
            add(Format.RAW)
            add(Format.RAW_JPEG)
        }
    }

    /** Faixa de quadros da prévia: até 30 por segundo, podendo baixar no escuro quando automático. */
    val fps: Range<Int> = run {
        val all = c.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)?.toList() ?: emptyList()
        val top = all.map { it.upper }.filter { it <= 30 }.maxOrNull()
        all.filter { it.upper == top }.minByOrNull { abs(it.lower - 15) } ?: all.firstOrNull() ?: Range(15, 30)
    }

    /** Prévia 4:3: a menor que ainda preenche a tela, para não sobrecarregar aparelhos simples. */
    fun previewFor(screenShortSide: Int): Size {
        val all = (map?.getOutputSizes(SurfaceTexture::class.java) ?: emptyArray()).toList()
        val r43 = all.filter { abs(it.width * 3 - it.height * 4) <= 16 && it.width <= 1920 }
        val want = screenShortSide.coerceIn(480, 1080)
        return r43.filter { it.height >= want }.minByOrNull { area(it) }
            ?: r43.maxByOrNull { area(it) }
            ?: all.filter { it.width <= 1920 }.maxByOrNull { area(it) }
            ?: Size(640, 480)
    }

    /** Menor tempo de quadro que a câmera aceita para uma foto com estas saídas. */
    fun stillFrameNs(jpegSize: Size?, rawSize: Size?): Long = max(
        Exposure.FAST_NS, max(
            jpegSize?.let { map?.getOutputMinFrameDuration(ImageFormat.JPEG, it) } ?: 0L,
            rawSize?.let { map?.getOutputMinFrameDuration(ImageFormat.RAW_SENSOR, it) } ?: 0L
        )
    )

    val levelName: String = when (c.get(CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL)) {
        CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_LEGACY -> "LEGACY"
        CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_LIMITED -> "LIMITED"
        CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_FULL -> "FULL"
        CameraCharacteristics.INFO_SUPPORTED_HARDWARE_LEVEL_3 -> "LEVEL_3"
        else -> "?"
    }

    /** Dados técnicos completos, para o relatório. */
    fun report(): String = buildString {
        append("== Câmera $id (${if (front) "frontal" else "traseira"}) $levelName\n")
        append("ISO $isoRange  exposição(ns) $expRange  fila $pipelineDepth\n")
        append("capacidades ${abilities.joinToString()}\n")
        append("foco min $minFocus  AF ${afModes.joinToString()}  AWB ${awbModes.joinToString()}\n")
        append("EV $evLimits passo $evUnit  fps $fps  de ${c.get(CameraCharacteristics.CONTROL_AE_AVAILABLE_TARGET_FPS_RANGES)?.joinToString()}\n")
        append("matriz ${c.get(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE)}  ativa ${active.width()}x${active.height()}\n")
        append("JPEG $jpeg  alta $jpegHigh  completo $jpegFull  RAW $raw  máxima $maxSize (do RAW: $maxFromRaw)\n")
        val m = map
        if (m != null) {
            append("altas JPEG ${m.getHighResolutionOutputSizes(ImageFormat.JPEG)?.joinToString() ?: "-"}\n")
            append("altas RAW ${m.getHighResolutionOutputSizes(ImageFormat.RAW_SENSOR)?.joinToString() ?: "-"}\n")
            append("quadro mínimo(ms) JPEG ${ms(m.getOutputMinFrameDuration(ImageFormat.JPEG, jpeg))}")
            append(" + espera ${ms(m.getOutputStallDuration(ImageFormat.JPEG, jpeg))}")
            raw?.let {
                append("  RAW ${ms(m.getOutputMinFrameDuration(ImageFormat.RAW_SENSOR, it))}")
                append(" + espera ${ms(m.getOutputStallDuration(ImageFormat.RAW_SENSOR, it))}")
            }
            append('\n')
        }
        if (Build.VERSION.SDK_INT >= 31) {
            val big = c.get(CameraCharacteristics.SCALER_STREAM_CONFIGURATION_MAP_MAXIMUM_RESOLUTION)
            append("sensor completo ${c.get(CameraCharacteristics.SENSOR_INFO_PIXEL_ARRAY_SIZE_MAXIMUM_RESOLUTION) ?: "-"}")
            append("  JPEG ${big?.getOutputSizes(ImageFormat.JPEG)?.joinToString() ?: "-"}")
            append("  RAW ${big?.getOutputSizes(ImageFormat.RAW_SENSOR)?.joinToString() ?: "-"}\n")
        }
        if (Build.VERSION.SDK_INT >= 28) {
            append("chaves de sessão ${c.availableSessionKeys?.joinToString { it.name.substringAfterLast("android.") } ?: "-"}\n")
        }
        append("ZSL $zsl  mapa da lente $shadingMap\n")
        val hints = listOf("remosaic", "quad", "superres", "super_res", "highres", "fullsize", "full_size", "50m", "rawsize", "manual")
        val vendor = (c.keys.map { it.name } + c.availableCaptureRequestKeys.map { it.name })
            .filter { n -> !n.startsWith("android.") && hints.any { n.lowercase(Locale.US).contains(it) } }
        append("chaves do fabricante ${vendor.joinToString().ifEmpty { "-" }}\n")
    }

    private fun ms(ns: Long) = ns / 1_000_000

    companion object {
        /** Só para testes: oferece a revelação mesmo quando o RAW não é maior que o JPEG. */
        var forceDevelop = false

        fun area(s: Size): Long = s.width.toLong() * s.height

        private fun biggest(list: Array<Size>?): Size? = list?.maxByOrNull { area(it) }

        fun megapixels(s: Size): String {
            val mp = area(s) / 1e6
            return if (abs(mp - mp.roundToInt()) < 0.06) "${mp.roundToInt()}" else
                String.format(Locale.US, "%.1f", mp).replace('.', ',')
        }

        /** Câmeras que o app usa: a traseira e a frontal principais (as de maior resolução de cada lado). */
        fun list(context: Context): List<Caps> {
            val mgr = context.getSystemService(CameraManager::class.java)
            val all = try {
                mgr.cameraIdList.mapNotNull { id ->
                    try {
                        val c = mgr.getCameraCharacteristics(id)
                        val abilities = c.get(CameraCharacteristics.REQUEST_AVAILABLE_CAPABILITIES) ?: IntArray(0)
                        // Ignora câmeras auxiliares sem saída de imagem comum (profundidade, por exemplo).
                        if (abilities.contains(CameraMetadata.REQUEST_AVAILABLE_CAPABILITIES_BACKWARD_COMPATIBLE)) Caps(id, c) else null
                    } catch (e: Exception) {
                        Diary.log("câmera $id ignorada: $e")
                        null
                    }
                }
            } catch (e: Exception) {
                Diary.log("lista de câmeras: $e")
                emptyList()
            }
            val best = compareBy<Caps> { max(area(it.jpeg), it.raw?.let { r -> area(r) } ?: 0L) }
            return listOfNotNull(all.filter { !it.front }.maxWithOrNull(best), all.filter { it.front }.maxWithOrNull(best))
        }
    }
}

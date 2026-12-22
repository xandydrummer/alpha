package com.xandydrummer.camerapro

import android.content.Context
import android.content.SharedPreferences
import android.hardware.camera2.CameraMetadata
import android.os.SystemClock
import android.util.Log
import java.util.Locale
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.roundToLong

/** O que a foto gera. */
enum class Format { JPEG, RAW, RAW_JPEG, MAX }

/** Todos os ajustes da câmera. */
data class Params(
    /** true = ISO e obturador escolhidos à mão; false = exposição automática. */
    val manual: Boolean = false,
    val iso: Int = 100,
    val expNs: Long = 8_333_333L,
    /** Compensação de exposição do modo automático, em pontos (EV). */
    val ev: Float = 0f,
    val wb: Int = CameraMetadata.CONTROL_AWB_MODE_AUTO,
    val autoFocus: Boolean = true,
    /** Distância de foco manual em dioptrias (1/metros); 0 = infinito. */
    val focus: Float = 0f,
    val torch: Boolean = false
) {
    /** Exposição total (ISO x tempo): proporcional ao brilho da foto. */
    val exposure: Double get() = iso.toDouble() * expNs
}

/** ISO e tempo usados na prévia para imitar o brilho da foto sem deixar a tela lenta. */
class PreviewExposure(val iso: Int, val expNs: Long) {
    val exposure: Double get() = iso.toDouble() * expNs
}

object Exposure {
    /** 1/30 s: mantém 30 quadros por segundo e não pisca com luz de 60 Hz. */
    const val FAST_NS = 33_333_333L
    private const val SLOW_NS = 66_666_666L

    /** Só o autoteste desliga isto, para comparar com o jeito antigo. */
    @Volatile var limited = true

    /**
     * Com obturador lento, a prévia ficaria lenta também: cada ajuste levaria segundos para aparecer.
     * Aqui o tempo da prévia é limitado e o ISO sobe na mesma proporção. A foto usa os valores originais.
     */
    fun forPreview(iso: Int, expNs: Long, isoMax: Int): PreviewExposure {
        if (expNs <= FAST_NS || !limited) return PreviewExposure(iso, expNs)
        val total = iso.toDouble() * expNs
        if (total / FAST_NS <= isoMax) return PreviewExposure((total / FAST_NS).roundToInt(), FAST_NS)
        val t = min(min(expNs, SLOW_NS), (total / isoMax).roundToLong()).coerceAtLeast(FAST_NS)
        return PreviewExposure(min(isoMax.toDouble(), total / t).roundToInt(), t)
    }

    /** Ajuste manual que dá a exposição [total], com o tempo desejado e ISO dentro dos limites. */
    fun manual(total: Double, wantedNs: Long, caps: Caps, isoCap: Int = caps.isoRange.upper): Params {
        val isoMin = caps.isoRange.lower
        val isoMax = min(isoCap, caps.isoRange.upper)
        var t = wantedNs.coerceIn(caps.expRange.lower, caps.expRange.upper)
        var iso = total / t
        if (iso < isoMin) {
            t = (total / isoMin).roundToLong().coerceIn(caps.expRange.lower, caps.expRange.upper)
            iso = isoMin.toDouble()
        } else if (iso > isoMax) {
            iso = isoMax.toDouble()
            t = (total / isoMax).roundToLong().coerceIn(caps.expRange.lower, caps.expRange.upper)
        }
        val isoStep = Scales.nearest(caps.isoSteps, iso.roundToInt())
        val tStep = Scales.nearest(caps.shutterSteps, t)
        return Params(manual = true, iso = caps.isoSteps[isoStep], expNs = caps.shutterSteps[tStep])
    }
}

/** Escalas dos controles, em terços de ponto, como nas câmeras. */
object Scales {
    private val ISO = intArrayOf(
        25, 32, 40, 50, 64, 80, 100, 125, 160, 200, 250, 320, 400, 500, 640, 800, 1000, 1250, 1600, 2000,
        2500, 3200, 4000, 5000, 6400, 8000, 10000, 12800, 16000, 20000, 25600, 32000, 40000, 51200
    )
    private val DENOMINATORS = intArrayOf(
        32000, 25000, 20000, 16000, 12500, 10000, 8000, 6400, 5000, 4000, 3200, 2500, 2000, 1600, 1250, 1000,
        800, 640, 500, 400, 320, 240, 200, 160, 120, 100, 80, 60, 50, 40, 30, 25, 20, 15, 13, 10, 8, 6, 5, 4
    )
    private val SECONDS = doubleArrayOf(
        0.3, 0.4, 0.5, 0.6, 0.8, 1.0, 1.3, 1.6, 2.0, 2.5, 3.2, 4.0, 5.0, 6.0, 8.0, 10.0, 13.0, 15.0, 20.0, 25.0, 30.0
    )

    fun iso(lo: Int, hi: Int): List<Int> = (listOf(lo, hi) + ISO.filter { it in lo..hi }).distinct().sorted()

    fun shutter(lo: Long, hi: Long): List<Long> {
        val all = DENOMINATORS.map { (1e9 / it).roundToLong() } + SECONDS.map { (it * 1e9).roundToLong() }
        val list = all.filter { it in lo..hi }.toMutableList()
        // Inclui o limite real do aparelho se ele for bem diferente do último valor da escala.
        if (list.isEmpty() || hi > list.last() * 1.1) list += hi
        return list
    }

    fun nearest(list: List<Int>, v: Int): Int = list.indices.minBy { abs(ratio(list[it].toDouble(), v.toDouble())) }

    fun nearest(list: List<Long>, v: Long): Int = list.indices.minBy { abs(ratio(list[it].toDouble(), v.toDouble())) }

    private fun ratio(a: Double, b: Double): Double = kotlin.math.ln(max(1e-9, a) / max(1e-9, b))

    fun shutterText(ns: Long): String {
        val s = ns / 1e9
        return if (s < 0.27) "1/${(1 / s).roundToInt()}"
        else if (s < 9.95) String.format(Locale.US, "%.1f", s).removeSuffix(".0").replace('.', ',') + "s"
        else "${s.roundToInt()}s"
    }

    fun evText(ev: Float): String =
        if (abs(ev) < 0.05f) "0" else String.format(Locale.US, "%+.1f", ev).replace('.', ',')

    fun focusText(diopters: Float): String {
        if (diopters < 0.05f) return "∞"
        val m = 1f / diopters
        return if (m >= 1f) String.format(Locale.US, "%.1fm", m).replace('.', ',') else "${(m * 100).roundToInt()}cm"
    }

    val WB: List<Pair<Int, String>> = listOf(
        CameraMetadata.CONTROL_AWB_MODE_AUTO to "Auto",
        CameraMetadata.CONTROL_AWB_MODE_DAYLIGHT to "Sol",
        CameraMetadata.CONTROL_AWB_MODE_CLOUDY_DAYLIGHT to "Nublado",
        CameraMetadata.CONTROL_AWB_MODE_SHADE to "Sombra",
        CameraMetadata.CONTROL_AWB_MODE_TWILIGHT to "Crepúsculo",
        CameraMetadata.CONTROL_AWB_MODE_FLUORESCENT to "Fluoresc.",
        CameraMetadata.CONTROL_AWB_MODE_WARM_FLUORESCENT to "Fluor. quente",
        CameraMetadata.CONTROL_AWB_MODE_INCANDESCENT to "Lâmpada"
    )

    fun wbText(mode: Int): String = WB.firstOrNull { it.first == mode }?.second ?: "Auto"
}

/**
 * Predefinição. Quando [metered] é true, a câmera mede a luz primeiro e a predefinição calcula
 * o ISO e o obturador certos para a cena, em vez de usar números fixos.
 */
class Preset(val name: String, val metered: Boolean, val build: (light: Double, caps: Caps) -> Params)

object Presets {
    val all: List<Preset> = listOf(
        Preset("Automático", false) { _, _ -> Params() },
        Preset("Retrato", false) { _, _ -> Params(ev = 0.3f) },
        Preset("Paisagem", true) { e, c ->
            // ISO mínimo enquanto der para segurar na mão (1/60); foco no infinito.
            val ideal = (e / c.isoRange.lower).roundToLong()
            Exposure.manual(e, min(ideal, 16_666_667L), c).copy(autoFocus = false, focus = 0f)
        },
        Preset("Ação", true) { e, c -> Exposure.manual(e, 1_000_000L, c, 6400) },
        Preset("Interior", true) { e, c -> Exposure.manual(e, 16_666_667L, c, 6400) },
        Preset("Noite (tripé)", true) { e, c -> Exposure.manual(e * 1.6, c.expRange.upper, c, 1600) },
        Preset("Estrelas (tripé)", false) { _, c ->
            Params(
                manual = true, iso = c.isoSteps[Scales.nearest(c.isoSteps, 3200)],
                expNs = c.shutterSteps.last(), autoFocus = false, focus = 0f
            )
        },
        Preset("Rastro de luz (tripé)", false) { _, c ->
            Params(
                manual = true, iso = c.isoSteps[Scales.nearest(c.isoSteps, 100)],
                expNs = c.shutterSteps.last(), autoFocus = false, focus = 0f
            )
        }
    )
}

/** Preferências: últimos ajustes, predefinições próprias e o que já se aprendeu sobre o aparelho. */
class Store(context: Context) {
    val prefs: SharedPreferences = context.getSharedPreferences("camera_pro", Context.MODE_PRIVATE)

    fun loadParams(): Params = decode(prefs.getString("params", null)) ?: Params()
    fun saveParams(p: Params) = prefs.edit().putString("params", encode(p)).apply()

    fun loadMine(): List<Params> =
        (prefs.getString("mine", "") ?: "").split("|").filter { it.isNotEmpty() }.mapNotNull { decode(it) }

    fun saveMine(list: List<Params>) = prefs.edit().putString("mine", list.joinToString("|") { encode(it) }).apply()

    fun flag(key: String, default: Boolean): Boolean = prefs.getBoolean(key, default)
    fun setFlag(key: String, v: Boolean) = prefs.edit().putBoolean(key, v).apply()

    private fun encode(p: Params): String =
        listOf(p.manual, p.iso, p.expNs, p.ev, p.wb, p.autoFocus, p.focus).joinToString(";")

    private fun decode(s: String?): Params? = try {
        val f = s!!.split(";")
        Params(
            f[0].toBoolean(), f[1].toInt(), f[2].toLong(), f[3].toFloat(),
            f[4].toInt(), f[5].toBoolean(), f[6].toFloat()
        )
    } catch (e: Exception) {
        null
    }
}

/** Diário do que aconteceu, com horário. Vai no relatório que o usuário pode compartilhar. */
object Diary {
    private val start = SystemClock.elapsedRealtime()
    private val lines = ArrayDeque<String>()

    fun log(text: String) {
        val t = (SystemClock.elapsedRealtime() - start) / 1000.0
        synchronized(lines) {
            lines.addLast(String.format(Locale.US, "%8.2f  %s", t, text))
            while (lines.size > 400) lines.removeFirst()
        }
        Log.i("CameraPro", text)
    }

    fun text(): String = synchronized(lines) { lines.joinToString("\n") }
}

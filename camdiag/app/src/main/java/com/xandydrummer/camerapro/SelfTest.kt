package com.xandydrummer.camerapro

import android.graphics.BitmapFactory
import android.os.SystemClock
import java.util.Locale
import kotlin.math.abs

/**
 * Testa a câmera de verdade, no aparelho: mede em quanto tempo cada ajuste aparece
 * e tira uma foto em cada formato, conferindo se o arquivo foi gravado e abre.
 */
class SelfTest(
    private val ui: MainActivity,
    private val keep: Boolean,
    private val show: (String, Boolean) -> Unit
) {
    private val lines = ArrayList<String>()
    private var good = 0
    private var bad = 0
    @Volatile private var cancelled = false
    @Volatile private var ready = false
    @Volatile private var saved: List<Saved>? = null
    @Volatile private var savedMs = 0L
    @Volatile private var problem: String? = null

    fun onReady() { ready = true }
    fun onSaved(photos: List<Saved>, ms: Long) { savedMs = ms; saved = photos }
    fun onProblem(text: String) { problem = text }
    fun cancel() { cancelled = true }

    fun start() = Thread(::run, "autoteste").start()

    private fun run() {
        val before = ui.params
        val format = ui.format
        val front = ui.caps?.front == true
        ui.engine.forgetWays()                    // testa desde o começo o que funciona no aparelho
        try {
            title("Teste da Câmera Pro ${ui.version()}")
            camera()
            if (!cancelled && ui.engine.let { true } && hasOther()) {
                switchCamera()
                camera()
                if ((ui.caps?.front == true) != front) switchCamera()
            }
        } catch (t: Throwable) {
            line(false, "teste interrompido: $t")
        }
        Exposure.limited = true
        if (keep && !cancelled) bigRaw()
        main { ui.pickFormat(format); ui.set(before) }
        lines.add(0, "Resultado: $good certos, $bad com problema\n")
        Diary.log("AUTOTESTE FIM certos=$good problemas=$bad")
        if (cancelled) lines.add(0, "Teste interrompido: o app saiu da tela. Abra e teste de novo.\n")
        main { show(lines.joinToString("\n"), true) }
    }

    /** RAW do tamanho de um sensor de 12,5 MP, fabricado aqui: confere memória e tempo sem depender da câmera. */
    private fun bigRaw() = try {
        val w = 4080
        val h = 3072
        val buf = java.nio.ByteBuffer.allocateDirect(w * h * 2).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        val row = ShortArray(w)
        val out = buf.asShortBuffer()
        for (y in 0 until h) {
            for (x in 0 until w) row[x] = (64 + (x + y) * 900 / (w + h)).toShort()
            out.put(row)
        }
        val m = RawMeta(
            w, h, 0, FloatArray(4) { 64f }, 1023f, floatArrayOf(1.9f, 1f, 1.7f),
            floatArrayOf(1.6f, -0.4f, -0.2f, -0.2f, 1.5f, -0.3f, 0f, -0.5f, 1.5f),
            Array(4) { FloatArray(17 * 13) { 1.2f } }, 17, 13, 0.0005f, 0.000002f, orientation = 6
        )
        val dev = RawDeveloper(m, buf)
        val t0 = now()
        val bmp = android.graphics.Bitmap.createBitmap(dev.outWidth, dev.outHeight, android.graphics.Bitmap.Config.ARGB_8888)
        val native = NativeDeveloper.run(dev, buf, bmp, Runtime.getRuntime().availableProcessors())
        val t1 = now()
        var bytes = 0L
        val sink = object : java.io.OutputStream() {
            override fun write(b: Int) { bytes++ }
            override fun write(b: ByteArray, off: Int, len: Int) { bytes += len }
        }
        bmp.compress(android.graphics.Bitmap.CompressFormat.JPEG, 95, sink)
        val jpeg = bytes
        val t2 = now()
        bytes = 0
        DngWriter.write(sink, m, buf)
        // A imagem é um degradê: os cantos provam que ela saiu inteira e na posição certa.
        val dark = android.graphics.Color.green(bmp.getPixel(dev.outWidth - 20, 20))
        val light = android.graphics.Color.green(bmp.getPixel(20, dev.outHeight - 20))
        line(
            native && dark < 60 && light > 180 && bytes > w.toLong() * h * 2,
            "RAW de 12,5 MP: revelar ${t1 - t0} ms, JPEG ${t2 - t1} ms (${jpeg / 1024} KB), DNG ${bytes / 1024} KB em ${now() - t2} ms, cantos $dark/$light"
        )
        bmp.recycle()
    } catch (t: Throwable) {
        line(false, "RAW de 12,5 MP: $t")
    }

    private fun hasOther(): Boolean = Caps.list(ui).size > 1

    private fun switchCamera() {
        ready = false
        main { ui.flip() }
        wait(8000) { ready }
    }

    private fun camera() {
        val c = ui.caps ?: return line(false, "sem câmera")
        val e = ui.engine
        title("Câmera ${if (c.front) "frontal" else "traseira"} (${c.levelName})")

        val f0 = e.frames
        line(
            wait(8000) { e.frames > f0 + 45 },
            "prévia: ${fmt(e.lastFps)} quadros por segundo (desenho ${fmt(ui.preview.drawMs)} ms, ciclo ${fmt(ui.preview.cycleMs)} ms)"
        )

        if (c.manualSensor) {
            // ISO com obturador rápido: tempo até a tela e até o sensor.
            val fast = c.shutterSteps[Scales.nearest(c.shutterSteps, 16_666_667L)]
            adjust("entrar no manual", c.isoSteps.first(), fast)
            val isos = listOf(400, 800, c.isoSteps.last(), 200).map { c.isoSteps[Scales.nearest(c.isoSteps, it)] }.distinct()
            for (iso in isos) adjust("ISO $iso", iso, fast)
            // Obturador lento: é aqui que as versões antigas travavam.
            val slow = c.shutterSteps[Scales.nearest(c.shutterSteps, 250_000_000L)]
            adjust("tempo ${Scales.shutterText(slow)}", 100, slow)
            adjust("ISO 200 com tempo ${Scales.shutterText(slow)}", 200, slow)
            adjust("ISO 400 com tempo ${Scales.shutterText(slow)}", 400, slow)
            if (keep) {
                Exposure.limited = false
                adjust("(jeito antigo) ISO 200 com tempo ${Scales.shutterText(slow)}", 200, slow, count = false)
                adjust("(jeito antigo) ISO 400 com tempo ${Scales.shutterText(slow)}", 400, slow, count = false)
                Exposure.limited = true
            }
            flicker(c)
            // Arrastar rápido: dezenas de ajustes seguidos não podem formar fila.
            val t0 = now()
            for (round in 0 until 2) for (iso in c.isoSteps) {
                set(Params(manual = true, iso = iso, expNs = fast))
                Thread.sleep(16)
            }
            val dragged = now() - t0
            val mark = now()
            val ok = wait(5000) { e.appliedSeq >= e.sentSeq && e.lastIso == c.isoSteps.last() }
            line(ok && now() - mark < 1500, "arrastar o ISO por $dragged ms: sensor alcançou em ${now() - mark} ms")
        } else lines += "• sem ISO e tempo manuais nesta câmera"

        set(Params())
        wait(3000) { e.appliedSeq >= e.sentSeq && e.autoSettled }
        Thread.sleep(300)
        for (f in c.formats) if (!cancelled) photo(c, f, Params())
        if (c.manualSensor && !cancelled) {
            val iso = c.isoSteps[Scales.nearest(c.isoSteps, 200)]
            val exp = c.shutterSteps[Scales.nearest(c.shutterSteps, 125_000_000L)]
            photo(c, if (c.raw != null) Format.RAW else Format.JPEG, Params(manual = true, iso = iso, expNs = exp))
        }
        main { ui.pickFormat(Format.JPEG) }
        set(Params())
        Thread.sleep(600)
    }

    private fun adjust(name: String, iso: Int, exp: Long, count: Boolean = true) {
        if (cancelled) return
        val e = ui.engine
        val seq = e.sentSeq
        val t0 = now()
        set(Params(manual = true, iso = iso, expNs = exp))
        val expected = Exposure.forPreview(iso, exp, ui.caps!!.isoRange.upper)
        val done = wait(9000) {
            e.sentSeq > seq && e.appliedSeq >= e.sentSeq &&
                abs(e.lastIso.toDouble() * e.lastExp / expected.exposure - 1) < 0.3
        }
        val sensor = now() - t0
        Thread.sleep(150)
        val text = "$name: tela ${ui.preview.screenDelayMs} ms, sensor ${if (done) "$sensor ms" else "NÃO OBEDECEU"}" +
            " (${fmt(e.lastFps)} quadros/s, brilho ${fmt(ui.preview.lastMean * 100)}%)"
        if (count) line(done && sensor < 1500, text) else lines += "• $text"
        progress()
    }

    /**
     * Muda a exposição em quatro vezes e acompanha o brilho de cada quadro na tela. Ele deve ir direto
     * de um valor ao outro; se passar do ponto e voltar, o usuário veria uma piscada.
     */
    private fun flicker(c: Caps) {
        val e = ui.engine
        set(Params())
        wait(4000) { e.appliedSeq >= e.sentSeq && e.autoSettled }
        Thread.sleep(400)
        val light = e.autoLight
        val low = Exposure.manual(light / 16, 4_000_000L, c, c.isoRange.lower * 2)
        val high = Params(manual = true, iso = c.isoSteps[Scales.nearest(c.isoSteps, low.iso * 4)], expNs = low.expNs)
        var worst = 0f
        var seen = 0
        val hits = ui.preview.track.hits
        val misses = ui.preview.track.misses
        for (p in listOf(high, low, high, low)) {
            if (cancelled) return
            val start = ui.preview.lastMean
            val list = ArrayList<Float>()
            ui.preview.trace = list
            set(p)
            wait(4000) { e.appliedSeq >= e.sentSeq }
            Thread.sleep(500)
            ui.preview.trace = null
            val means = synchronized(list) { list.toList() }
            if (means.size < 3) continue
            val end = means.takeLast(2).average().toFloat()
            val lo = minOf(start, end)
            val hi = maxOf(start, end)
            // O primeiro ajuste sai do automático; as referências só valem entre dois manuais.
            val off = maxOf(lo - means.min(), means.max() - hi)
            if (seen++ > 0) worst = maxOf(worst, off)
            if (off > 0.1f) Diary.log("brilho por quadro: ${fmt(start * 100)} -> " + means.joinToString(" ") { fmt(it * 100) })
        }
        val matched = (ui.preview.track.hits - hits).let { 100 * it / maxOf(1, it + ui.preview.track.misses - misses) }
        line(worst < 0.12f, "troca sem piscar: desvio de ${fmt(worst * 100)}% no brilho ($matched% dos quadros casados)")
    }

    private fun photo(c: Caps, f: Format, p: Params) {
        main { ui.pickFormat(f) }
        set(p)
        Thread.sleep(500)
        wait(3000) { ui.engine.appliedSeq >= ui.engine.sentSeq }
        saved = null
        problem = null
        val name = "foto $f${if (p.manual) " ISO ${p.iso} ${Scales.shutterText(p.expNs)}" else ""}"
        main { ui.shootNow() }
        wait(60_000) { saved != null || problem != null }
        val got = saved
        if (got == null) {
            line(false, "$name: ${problem ?: "sem resposta"}")
            return
        }
        val need = when (f) {
            Format.JPEG, Format.MAX -> listOf(".jpg")
            Format.RAW -> listOf(".dng")
            // Em MÁXIMA o que importa é o tamanho: tem de sair o maior que a câmera promete.
            Format.RAW_JPEG -> listOf(".jpg", ".dng")
        }
        var ok = need.all { ext -> got.any { it.name.endsWith(ext) } }
        val detail = got.joinToString(" + ") { s ->
            val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            try {
                ui.contentResolver.openInputStream(s.uri)?.use { BitmapFactory.decodeStream(it, null, o) }
            } catch (t: Throwable) {
                Diary.log("reabrir ${s.name}: $t")
            }
            if (!s.isRaw && o.outWidth <= 0) ok = false
            "${s.size.width}x${s.size.height} ${s.bytes / 1024} KB${if (s.note.isEmpty()) "" else " [${s.note}]"}" +
                (if (o.outWidth > 0) " abre ${o.outWidth}x${o.outHeight}" else " (não abre no Android)")
        }
        line(ok, "$name: $savedMs ms, $detail")
        if (f == Format.MAX) lines += "  máxima prometida ${c.maxSize}, saiu ${got.first().size}"
        if (!keep) got.forEach { try { ui.contentResolver.delete(it.uri, null, null) } catch (t: Throwable) { } }
    }

    // ------------------------------------------------------------------ apoio

    private fun set(p: Params) = main { ui.set(p) }

    private fun main(block: () -> Unit) {
        val lock = java.util.concurrent.CountDownLatch(1)
        ui.runOnUiThread {
            try { block() } finally { lock.countDown() }
        }
        lock.await(5, java.util.concurrent.TimeUnit.SECONDS)
    }

    private inline fun wait(limit: Long, condition: () -> Boolean): Boolean {
        val end = now() + limit
        while (now() < end && !cancelled) {
            if (condition()) return true
            Thread.sleep(4)
        }
        return condition()
    }

    private fun title(t: String) {
        lines += t
        Diary.log("AUTOTESTE == $t")
        progress()
    }

    private fun line(ok: Boolean, t: String) {
        if (cancelled) return                     // app foi para o fundo: não é defeito da câmera
        if (ok) good++ else bad++
        lines += (if (ok) "✓ " else "✗ ") + t
        Diary.log("AUTOTESTE ${if (ok) "OK" else "FALHOU"} $t")
        progress()
    }

    private fun progress() {
        val t = lines.takeLast(14).joinToString("\n")
        ui.runOnUiThread { show(t, false) }
    }

    private fun fmt(v: Float) = String.format(Locale.US, "%.1f", v)
    private fun now() = SystemClock.elapsedRealtime()
}

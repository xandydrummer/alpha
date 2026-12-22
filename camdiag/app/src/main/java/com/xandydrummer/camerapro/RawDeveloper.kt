package com.xandydrummer.camerapro

import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.ShortBuffer
import java.util.concurrent.CountDownLatch
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sqrt

/**
 * Revela o RAW em imagem colorida na resolução total do sensor.
 *
 * O JPEG do aparelho pode ser menor que o RAW; revelar aqui aproveita todos os pontos do sensor.
 * Etapas: preto e balanço, sombreamento da lente, interpolação das cores guiada pelas bordas,
 * redução de ruído conforme o modelo de ruído do sensor, matriz de cor, curva de tons e nitidez.
 *
 * Trabalha em faixas independentes, divididas entre os núcleos do processador.
 */
class RawDeveloper(private val m: RawMeta, pixels: ByteBuffer) {

    /** Recebe blocos prontos (já girados para a posição correta), possivelmente de várias threads. */
    fun interface Sink {
        fun block(x: Int, y: Int, w: Int, h: Int, argb: IntArray)
    }

    private val w = m.width and 1.inv()
    private val h = m.height and 1.inv()
    private val stride = m.width
    private val src: ShortBuffer = pixels.duplicate().order(ByteOrder.LITTLE_ENDIAN).let {
        it.position(0); it.asShortBuffer()
    }

    private val turned = m.orientation == 6 || m.orientation == 8
    val outWidth = if (turned) h else w
    val outHeight = if (turned) w else h

    /** Ganhos com o menor canal em 1, para o branco estourado continuar branco. */
    private val gains = FloatArray(3).also { g ->
        val lo = max(1e-3f, min(m.wb[0], min(m.wb[1], m.wb[2])))
        for (i in 0..2) g[i] = m.wb[i] / lo
    }
    private val scale = FloatArray(4) { gains[m.pattern[it]] / max(1f, m.white - m.black[it]) }

    private val redX: Int
    private val redY: Int
    private val blueX: Int
    private val blueY: Int

    private val cellX = IntArray(w)
    private val fracX = FloatArray(w)

    /** Curva de tons indexada pela raiz do sinal (mais precisão nas sombras). */
    internal val tone = FloatArray(LUT)

    init {
        val r = m.pattern.indexOf(0)
        val b = m.pattern.indexOf(2)
        redX = r and 1; redY = r shr 1
        blueX = b and 1; blueY = b shr 1
        if (m.shading != null && m.shadingW > 1 && m.shadingH > 1) {
            for (x in 0 until w) {
                val f = x.toFloat() * (m.shadingW - 1) / (w - 1)
                val c = min(f.toInt(), m.shadingW - 2)
                cellX[x] = c
                fracX[x] = f - c
            }
        }
        setGain(1f)
    }

    // ------------------------------------------------------------------ tons

    private fun setGain(gain: Float) {
        for (i in 0 until LUT) {
            val s = i.toFloat() / (LUT - 1)
            tone[i] = 255f * curve(s * s * gain)
        }
    }

    /** Joelho suave nas altas luzes, gama sRGB e um pouco de contraste. */
    private fun curve(x: Float): Float {
        val k = 0.55f
        val soft = if (x <= k) x else k + (1 - k) * (1 - exp(-(x - k) / (1 - k)))
        val g = if (soft <= 0.0031308f) 12.92f * soft else 1.055f * soft.pow(1 / 2.4f) - 0.055f
        val y = g.coerceIn(0f, 1f)
        return y + 0.22f * (y * y * (3 - 2 * y) - y)
    }

    /**
     * Ajusta o brilho para a foto sair como estava na tela.
     * [previewMean] é o brilho médio da prévia (0 a 1); 0 mantém a exposição original.
     */
    fun matchBrightness(previewMean: Float): Float {
        if (previewMean <= 0.01f) return 1f
        val step = max(8, w / 128) and 1.inv()
        val luma = ArrayList<Float>()
        forEachCell(step) { _, _, r, g, b -> luma.add(lumaOf(r, g, b)) }
        if (luma.isEmpty()) return 1f
        var lo = 0.25f
        var hi = 16f
        repeat(18) {
            val mid = sqrt(lo * hi)
            var sum = 0.0
            for (v in luma) sum += curve(v * mid)
            if (sum / luma.size < previewMean) lo = mid else hi = mid
        }
        val gain = sqrt(lo * hi)
        setGain(gain)
        return gain
    }

    private fun lumaOf(r: Float, g: Float, b: Float): Float {
        val c = m.ccm
        val rr = c[0] * r + c[1] * g + c[2] * b
        val gg = c[3] * r + c[4] * g + c[5] * b
        val bb = c[6] * r + c[7] * g + c[8] * b
        return max(0f, 0.2126f * rr + 0.7152f * gg + 0.0722f * bb)
    }

    // ------------------------------------------------------------------ miniatura

    /** Percorre a imagem em blocos 2x2 espaçados por [step], já com preto e balanço aplicados. */
    private inline fun forEachCell(step: Int, visit: (Int, Int, Float, Float, Float) -> Unit) {
        val s = src.duplicate()
        val a = ShortArray(w)
        val b = ShortArray(w)
        val rgb = FloatArray(3)
        var oy = 0
        var y = 0
        while (y + 1 < h) {
            s.position(y * stride); s.get(a, 0, w)
            s.position((y + 1) * stride); s.get(b, 0, w)
            var ox = 0
            var x = 0
            while (x + 1 < w) {
                rgb[0] = 0f; rgb[1] = 0f; rgb[2] = 0f
                rgb[m.pattern[0]] += level(a[x], 0) * shade(m.pattern[0], x, y)
                rgb[m.pattern[1]] += level(a[x + 1], 1) * shade(m.pattern[1], x, y)
                rgb[m.pattern[2]] += level(b[x], 2) * shade(m.pattern[2], x, y + 1)
                rgb[m.pattern[3]] += level(b[x + 1], 3) * shade(m.pattern[3], x, y + 1)
                visit(ox, oy, min(1f, rgb[0]), min(1f, rgb[1] / 2), min(1f, rgb[2]))
                ox++
                x += step
            }
            oy++
            y += step
        }
    }

    private fun level(v: Short, pos: Int): Float =
        max(0f, ((v.toInt() and 0xFFFF) - m.black[pos]) * scale[pos])

    /** Correção da lente em um ponto (só para a miniatura; a revelação completa usa linhas prontas). */
    private fun shade(color: Int, x: Int, y: Int): Float {
        val map = m.shading ?: return 1f
        if (m.shadingW < 2 || m.shadingH < 2) return 1f
        val c = map[if (color == 0) 0 else if (color == 2) 3 else 1 + (y and 1)]
        val f = y.toFloat() * (m.shadingH - 1) / (h - 1)
        val cy = min(f.toInt(), m.shadingH - 2)
        val fy = f - cy
        val i = cy * m.shadingW + cellX[x]
        val a = c[i] + (c[i + 1] - c[i]) * fracX[x]
        val b = c[i + m.shadingW] + (c[i + m.shadingW + 1] - c[i + m.shadingW]) * fracX[x]
        return a + (b - a) * fy
    }

    class Thumb(val width: Int, val height: Int, val argb: IntArray)

    /** Miniatura rápida. [upright] gira para a posição correta. */
    fun thumb(maxSide: Int, upright: Boolean): Thumb {
        val step = max(2, (max(w, h) + maxSide - 1) / maxSide + 1) and 1.inv()
        val tw = (w - 2) / step + 1
        val th = (h - 2) / step + 1
        val px = IntArray(tw * th)
        forEachCell(step) { x, y, r, g, b -> if (x < tw && y < th) px[y * tw + x] = colorOf(r, g, b) }
        if (!upright || m.orientation == 1) return Thumb(tw, th, px)
        val ow = if (turned) th else tw
        val oh = if (turned) tw else th
        val out = IntArray(px.size)
        for (y in 0 until th) for (x in 0 until tw) {
            val i = when (m.orientation) {
                6 -> x * ow + (th - 1 - y)
                8 -> (tw - 1 - x) * ow + y
                else -> (th - 1 - y) * ow + (tw - 1 - x)
            }
            out[i] = px[y * tw + x]
        }
        return Thumb(ow, oh, out)
    }

    private fun colorOf(r: Float, g: Float, b: Float): Int {
        val c = m.ccm
        val rr = toneAt(c[0] * r + c[1] * g + c[2] * b)
        val gg = toneAt(c[3] * r + c[4] * g + c[5] * b)
        val bb = toneAt(c[6] * r + c[7] * g + c[8] * b)
        return (0xFF shl 24) or (rr.toInt() shl 16) or (gg.toInt() shl 8) or bb.toInt()
    }

    private fun toneAt(v: Float): Float =
        if (v <= 0f) tone[0] else tone[(sqrt(min(1f, v)) * (LUT - 1) + 0.5f).toInt()]

    // ------------------------------------------------------------------ dados para a versão nativa

    internal fun nativeInts(threads: Int) = intArrayOf(
        stride, w, h, m.orientation, m.pattern[0], m.pattern[1], m.pattern[2], m.pattern[3],
        m.shadingW, m.shadingH, threads, m.height
    )

    internal fun nativeFloats(): FloatArray =
        m.black + scale + gains + m.ccm + floatArrayOf(m.noiseS, m.noiseO)

    internal fun nativeShading(): FloatArray? =
        m.shading?.let { c -> FloatArray(c.sumOf { it.size }).also { out ->
            var at = 0
            for (x in c) { x.copyInto(out, at); at += x.size }
        } }

    // ------------------------------------------------------------------ revelação completa

    fun develop(threads: Int, sink: Sink) {
        val strips = (h + STRIP - 1) / STRIP
        val next = AtomicInteger(0)
        val error = AtomicReference<Throwable?>(null)
        val n = threads.coerceIn(1, 8)
        val done = CountDownLatch(n)
        val job = Runnable {
            try {
                val worker = Worker()
                while (error.get() == null) {
                    val i = next.getAndIncrement()
                    if (i >= strips) break
                    worker.run(i * STRIP, min(h, (i + 1) * STRIP), sink)
                }
            } catch (t: Throwable) {
                error.compareAndSet(null, t)
            } finally {
                done.countDown()
            }
        }
        repeat(n - 1) { Thread(job, "revelar-$it").start() }
        job.run()
        done.await()
        error.get()?.let { throw it }
    }

    /** Memória de trabalho de uma thread; processa uma faixa de linhas por vez. */
    private inner class Worker {
        private val s = w + 2 * MX
        private val rows = STRIP + 2 * M
        private val raw = ShortArray(w)
        private val mos = FloatArray(s * rows)
        private val green = FloatArray(s * rows)
        private val luma = FloatArray(s * rows)
        private val hs = s / 2
        private val hr = rows / 2
        private val red = FloatArray(hs * hr)
        private val blue = FloatArray(hs * hr)
        private val tmp = FloatArray(hs * hr)
        private val rampA = FloatArray(max(2, m.shadingW))
        private val rampB = FloatArray(max(2, m.shadingW))
        private val rgb = IntArray(w * (STRIP + 2))
        private val lum = FloatArray(w * (STRIP + 2))
        private val out = IntArray(w * STRIP)
        private val view = src.duplicate()

        fun run(y0: Int, y1: Int, sink: Sink) {
            val used = (y1 - y0) + 2 * M
            for (j in 0 until used) loadRow(y0 + j - M, j)
            interpolateGreen(used)
            chroma(used, redX, redY, gains[0], red)
            chroma(used, blueX, blueY, gains[2], blue)
            smoothLuma(used)
            colors(y0, y1)
            sharpen(y0, y1, sink)
        }

        private fun loadRow(row: Int, j: Int) {
            // Espelha nas bordas; o espelho mantém a paridade, logo a cor de cada posição.
            var y = row
            if (y < 0) y = -y
            if (y >= h) y = 2 * h - 2 - y
            view.position(y * stride)
            view.get(raw, 0, w)
            val p0 = (y and 1) * 2
            val blackA = m.black[p0]
            val blackB = m.black[p0 + 1]
            val scaleA = scale[p0]
            val scaleB = scale[p0 + 1]
            val at = j * s + MX
            val map = m.shading
            if (map != null && m.shadingW > 1 && m.shadingH > 1) {
                val f = y.toFloat() * (m.shadingH - 1) / (h - 1)
                val cy = min(f.toInt(), m.shadingH - 2)
                val fy = f - cy
                shadingRow(map[channel(m.pattern[p0], y)], cy, fy, rampA)
                shadingRow(map[channel(m.pattern[p0 + 1], y)], cy, fy, rampB)
                var x = 0
                while (x < w) {
                    val ca = cellX[x]
                    val ga = rampA[ca] + (rampA[ca + 1] - rampA[ca]) * fracX[x]
                    val va = ((raw[x].toInt() and 0xFFFF) - blackA) * scaleA * ga
                    mos[at + x] = if (va < 1f) va else 1f
                    val cb = cellX[x + 1]
                    val gb = rampB[cb] + (rampB[cb + 1] - rampB[cb]) * fracX[x + 1]
                    val vb = ((raw[x + 1].toInt() and 0xFFFF) - blackB) * scaleB * gb
                    mos[at + x + 1] = if (vb < 1f) vb else 1f
                    x += 2
                }
            } else {
                var x = 0
                while (x < w) {
                    val va = ((raw[x].toInt() and 0xFFFF) - blackA) * scaleA
                    mos[at + x] = if (va < 1f) va else 1f
                    val vb = ((raw[x + 1].toInt() and 0xFFFF) - blackB) * scaleB
                    mos[at + x + 1] = if (vb < 1f) vb else 1f
                    x += 2
                }
            }
            for (k in 1..MX) mos[at - k] = mos[at + k]
            for (k in 0 until MX) mos[at + w + k] = mos[at + w - 2 - k]
        }

        private fun channel(color: Int, y: Int): Int = when (color) {
            0 -> 0
            2 -> 3
            else -> 1 + (y and 1)
        }

        private fun shadingRow(map: FloatArray, cy: Int, fy: Float, dst: FloatArray) {
            val sw = m.shadingW
            for (i in 0 until sw) {
                val a = map[cy * sw + i]
                dst[i] = a + (map[(cy + 1) * sw + i] - a) * fy
            }
        }

        /** Verde nas posições de vermelho e azul, seguindo a direção com menos variação. */
        private fun interpolateGreen(used: Int) {
            val mos = mos
            val green = green
            val s = s
            for (j in 2 until used - 2) {
                val firstG = if (m.pattern[(j and 1) * 2] == 1) 0 else 1
                val base = j * s
                var i = 2 + (firstG xor 0)
                while (i < s - 2) {
                    green[base + i] = mos[base + i]
                    i += 2
                }
                i = 2 + (firstG xor 1)
                while (i < s - 2) {
                    val p = base + i
                    val c2 = 2 * mos[p]
                    val l = mos[p - 1]
                    val r = mos[p + 1]
                    val u = mos[p - s]
                    val d = mos[p + s]
                    val lapH = c2 - mos[p - 2] - mos[p + 2]
                    val lapV = c2 - mos[p - 2 * s] - mos[p + 2 * s]
                    val dh = abs(l - r) + abs(lapH) + 1e-4f
                    val dv = abs(u - d) + abs(lapV) + 1e-4f
                    val wh = dv * dv
                    val wv = dh * dh
                    var g = (((l + r) * 0.5f + lapH * 0.25f) * wh + ((u + d) * 0.5f + lapV * 0.25f) * wv) / (wh + wv)
                    val lo = min(min(l, r), min(u, d))
                    val hi = max(max(l, r), max(u, d))
                    if (g < lo) g = lo else if (g > hi) g = hi
                    green[p] = g
                    i += 2
                }
            }
        }

        /** Diferença de cor (canal - verde) em meia resolução, com ruído de cor atenuado. */
        private fun chroma(used: Int, ox: Int, oy: Int, gain: Float, dst: FloatArray) {
            val rowsHalf = used / 2
            for (jj in 1 until rowsHalf - 1) {
                val base = (2 * jj + oy) * s
                val to = jj * hs
                for (ii in 1 until hs - 1) {
                    val p = base + 2 * ii + ox
                    tmp[to + ii] = mos[p] - green[p]
                }
            }
            val r = CHROMA_R
            val varS = m.noiseS * (gain + 1f)
            val varO = m.noiseO * (gain * gain + 1f)
            for (jj in 1 + r until rowsHalf - 1 - r) {
                val base = (2 * jj + oy) * s
                val to = jj * hs
                for (ii in 1 + r until hs - 1 - r) {
                    val q = to + ii
                    val c = tmp[q]
                    val g = green[base + 2 * ii + ox]
                    val t = 0.012f + 3f * sqrt(max(0f, varS * g + varO))
                    var sum = 0f
                    var cnt = 0
                    var a = -r
                    while (a <= r) {
                        var k = q + a * hs - r
                        val end = k + 2 * r
                        while (k <= end) {
                            val v = tmp[k]
                            val e = v - c
                            if (e < t && e > -t) {
                                sum += v
                                cnt++
                            }
                            k++
                        }
                        a++
                    }
                    dst[q] = sum / cnt
                }
            }
        }

        /** Alisa o verde só onde a variação cabe no ruído esperado do sensor; bordas ficam intactas. */
        private fun smoothLuma(used: Int) {
            val green = green
            val luma = luma
            val s = s
            val sigma18 = sqrt(m.noiseS * 0.18f + m.noiseO)
            val strength = ((sigma18 - 0.004f) / 0.02f).coerceIn(0f, 0.85f)
            if (strength <= 0f) {
                System.arraycopy(green, 0, luma, 0, used * s)
                return
            }
            for (j in 4 until used - 4) {
                val base = j * s
                for (i in 4 until s - 4) {
                    val p = base + i
                    var c = green[p]
                    // Ponto isolado muito fora dos vizinhos é ruído ou pixel defeituoso: traz para a faixa deles.
                    val lo = min(min(min(green[p - 1], green[p + 1]), min(green[p - s], green[p + s])),
                        min(min(green[p - s - 1], green[p - s + 1]), min(green[p + s - 1], green[p + s + 1])))
                    val hi = max(max(max(green[p - 1], green[p + 1]), max(green[p - s], green[p + s])),
                        max(max(green[p - s - 1], green[p - s + 1]), max(green[p + s - 1], green[p + s + 1])))
                    if (c < lo) c = lo else if (c > hi) c = hi
                    val t = 2.5f * sqrt(m.noiseS * c + m.noiseO)
                    var sum = c
                    var cnt = 1f
                    for (o in 0 until 12) {
                        val v = green[p + DX[o] + DY[o] * s]
                        val e = v - c
                        if (e < t && e > -t) {
                            sum += v
                            cnt += 1f
                        }
                    }
                    luma[p] = c + (sum / cnt - c) * strength
                }
            }
        }

        private fun colors(y0: Int, y1: Int) {
            val c = m.ccm
            val c0 = c[0]; val c1 = c[1]; val c2 = c[2]
            val c3 = c[3]; val c4 = c[4]; val c5 = c[5]
            val c6 = c[6]; val c7 = c[7]; val c8 = c[8]
            val tone = tone
            val top = (LUT - 1).toFloat()
            for (k in 0 until (y1 - y0) + 2) {
                val j = k - 1 + M
                val base = j * s + MX
                val rj = (j - redY) shr 1
                val rj2 = if (((j - redY) and 1) == 0) rj else rj + 1
                val bj = (j - blueY) shr 1
                val bj2 = if (((j - blueY) and 1) == 0) bj else bj + 1
                val to = k * w
                for (x in 0 until w) {
                    val i = x + MX
                    val ri = (i - redX) shr 1
                    val ri2 = if (((i - redX) and 1) == 0) ri else ri + 1
                    val bi = (i - blueX) shr 1
                    val bi2 = if (((i - blueX) and 1) == 0) bi else bi + 1
                    val g = luma[base + x]
                    val dr = 0.25f * (red[rj * hs + ri] + red[rj * hs + ri2] + red[rj2 * hs + ri] + red[rj2 * hs + ri2])
                    val db = 0.25f * (blue[bj * hs + bi] + blue[bj * hs + bi2] + blue[bj2 * hs + bi] + blue[bj2 * hs + bi2])
                    var r = g + dr
                    var b = g + db
                    if (r < 0f) r = 0f else if (r > 1f) r = 1f
                    if (b < 0f) b = 0f else if (b > 1f) b = 1f
                    var rr = c0 * r + c1 * g + c2 * b
                    var gg = c3 * r + c4 * g + c5 * b
                    var bb = c6 * r + c7 * g + c8 * b
                    rr = if (rr <= 0f) 0f else if (rr >= 1f) 1f else rr
                    gg = if (gg <= 0f) 0f else if (gg >= 1f) 1f else gg
                    bb = if (bb <= 0f) 0f else if (bb >= 1f) 1f else bb
                    val tr = tone[(sqrt(rr) * top + 0.5f).toInt()]
                    val tg = tone[(sqrt(gg) * top + 0.5f).toInt()]
                    val tb = tone[(sqrt(bb) * top + 0.5f).toInt()]
                    rgb[to + x] = (tr.toInt() shl 16) or (tg.toInt() shl 8) or tb.toInt()
                    lum[to + x] = 0.299f * tr + 0.587f * tg + 0.114f * tb
                }
            }
        }

        private fun sharpen(y0: Int, y1: Int, sink: Sink) {
            val n = y1 - y0
            val noise8 = 255f * sqrt(m.noiseS * 0.18f + m.noiseO) * 1.4f
            val core = 1f + noise8 * 0.6f
            val amount = (0.9f - noise8 * 0.05f).coerceIn(0.25f, 0.9f)
            for (y in 0 until n) {
                val at = (y + 1) * w
                for (x in 0 until w) {
                    val p = at + x
                    val l = if (x > 0) p - 1 else p
                    val r = if (x < w - 1) p + 1 else p
                    val blur = (4f * lum[p] + 2f * (lum[l] + lum[r] + lum[p - w] + lum[p + w]) +
                        lum[l - w] + lum[r - w] + lum[l + w] + lum[r + w]) * 0.0625f
                    var d = lum[p] - blur
                    d = if (d > core) d - core else if (d < -core) d + core else 0f
                    d *= amount
                    if (d > 24f) d = 24f else if (d < -24f) d = -24f
                    val e = if (d >= 0f) (d + 0.5f).toInt() else (d - 0.5f).toInt()
                    val c = rgb[p]
                    var cr = (c shr 16 and 0xFF) + e
                    var cg = (c shr 8 and 0xFF) + e
                    var cb = (c and 0xFF) + e
                    if (cr < 0) cr = 0 else if (cr > 255) cr = 255
                    if (cg < 0) cg = 0 else if (cg > 255) cg = 255
                    if (cb < 0) cb = 0 else if (cb > 255) cb = 255
                    val i = when (m.orientation) {
                        6 -> x * n + (n - 1 - y)
                        8 -> (w - 1 - x) * n + y
                        3 -> (n - 1 - y) * w + (w - 1 - x)
                        else -> y * w + x
                    }
                    out[i] = (0xFF shl 24) or (cr shl 16) or (cg shl 8) or cb
                }
            }
            when (m.orientation) {
                6 -> sink.block(h - y1, 0, n, w, out)
                8 -> sink.block(y0, 0, n, w, out)
                3 -> sink.block(0, h - y1, w, n, out)
                else -> sink.block(0, y0, w, n, out)
            }
        }
    }

    private companion object {
        const val LUT = 4096
        const val STRIP = 96
        /** Margem de linhas e colunas ao redor de cada faixa (sempre par, para manter o mosaico). */
        const val M = 12
        const val MX = 12
        const val CHROMA_R = 2
        val DX = intArrayOf(-1, 1, 0, 0, -1, 1, -1, 1, -2, 2, 0, 0)
        val DY = intArrayOf(0, 0, -1, 1, -1, -1, 1, 1, 0, 0, -2, 2)
    }
}

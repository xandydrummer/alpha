package com.xandydrummer.camerapro

import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Gravador de DNG próprio. É o plano B: o gravador do Android (DngCreator) recusa a foto
 * quando o fabricante informa algum dado incompleto; este aceita e grava o RAW mesmo assim.
 *
 * Formato: TIFF little-endian, uma imagem CFA de 16 bits sem compressão.
 */
object DngWriter {

    private class Tag(val id: Int, val type: Int, val count: Int, val data: ByteArray)

    private const val BYTE = 1
    private const val ASCII = 2
    private const val SHORT = 3
    private const val LONG = 4
    private const val RATIONAL = 5
    private const val SRATIONAL = 10

    /** Matriz XYZ->câmera genérica (sRGB D65), usada só se o aparelho não informar nenhuma. */
    private val FALLBACK_MATRIX = doubleArrayOf(
        3.2406, -1.5372, -0.4986,
        -0.9689, 1.8758, 0.0415,
        0.0557, -0.2040, 1.0570
    )

    /** [pixels]: 16 bits little-endian, linhas sem espaço sobrando, a partir da posição 0. */
    fun write(out: OutputStream, m: RawMeta, pixels: ByteBuffer) {
        val main = ArrayList<Tag>()
        val exif = ArrayList<Tag>()
        val bytes = m.width.toLong() * m.height * 2

        exif += rational(33434, m.exposureNs / 1e9)
        if (m.aperture > 0f) exif += rational(33437, m.aperture.toDouble())
        exif += short(34855, m.iso.coerceIn(1, 65535))
        exif += ascii(36867, m.dateTime)
        if (m.focalMm > 0f) exif += rational(37386, m.focalMm.toDouble())

        main += long(254, 0)
        main += long(256, m.width)
        main += long(257, m.height)
        main += short(258, 16)
        main += short(259, 1)
        main += short(262, 32803)
        main += ascii(271, m.make)
        main += ascii(272, m.model)
        main += long(273, 0)                 // posição da imagem, preenchida abaixo
        main += short(274, m.orientation)
        main += short(277, 1)
        main += long(278, m.height)
        main += long(279, bytes.toInt())
        main += short(284, 1)
        main += ascii(305, "Camera Pro")
        main += ascii(306, m.dateTime)
        main += short(33421, 2, 2)
        main += Tag(33422, BYTE, 4, ByteArray(4) { m.pattern[it].toByte() })
        main += long(34665, 0)               // posição do bloco EXIF, preenchida abaixo
        main += Tag(50706, BYTE, 4, byteArrayOf(1, 4, 0, 0))
        main += Tag(50707, BYTE, 4, byteArrayOf(1, 1, 0, 0))
        main += ascii(50708, "${m.make} ${m.model}")
        main += Tag(50710, BYTE, 3, byteArrayOf(0, 1, 2))
        main += short(50711, 1)
        main += short(50713, 2, 2)
        main += rational(50714, *DoubleArray(4) { m.black[it].toDouble() })
        main += long(50717, Math.round(m.white))
        main += rational(50718, 1.0, 1.0)
        main += long(50719, 0, 0)
        main += long(50720, m.width, m.height)
        val cm1 = m.colorMatrix1 ?: FALLBACK_MATRIX
        main += srational(50721, cm1)
        m.colorMatrix2?.let { main += srational(50722, it) }
        main += rational(50728, 1.0 / m.wb[0], 1.0 / m.wb[1], 1.0 / m.wb[2])
        main += short(50778, m.illuminant1)
        if (m.colorMatrix2 != null) main += short(50779, m.illuminant2)
        main += long(50829, 0, 0, m.height, m.width)
        m.forwardMatrix1?.let { main += srational(50964, it) }
        if (m.colorMatrix2 != null) m.forwardMatrix2?.let { main += srational(50965, it) }

        main.sortBy { it.id }
        exif.sortBy { it.id }

        // Endereços: cabeçalho, bloco principal, bloco EXIF e, por fim, a imagem.
        val mainAt = 8
        val exifAt = mainAt + sizeOf(main)
        var imageAt = exifAt + sizeOf(exif)
        imageAt = (imageAt + 15) / 16 * 16
        patch(main, 273, imageAt)
        patch(main, 34665, exifAt)

        val head = ByteBuffer.allocate(imageAt).order(ByteOrder.LITTLE_ENDIAN)
        head.put('I'.code.toByte()).put('I'.code.toByte()).putShort(42).putInt(mainAt)
        writeIfd(head, main, mainAt)
        writeIfd(head, exif, exifAt)
        out.write(head.array(), 0, imageAt)

        val src = pixels.duplicate()
        src.position(0)
        src.limit(bytes.toInt())
        val chunk = ByteArray(1 shl 18)
        while (src.hasRemaining()) {
            val n = minOf(chunk.size, src.remaining())
            src.get(chunk, 0, n)
            out.write(chunk, 0, n)
        }
        out.flush()
    }

    private fun sizeOf(tags: List<Tag>): Int =
        2 + tags.size * 12 + 4 + tags.sumOf { if (it.data.size > 4) (it.data.size + 1) / 2 * 2 else 0 }

    private fun writeIfd(b: ByteBuffer, tags: List<Tag>, at: Int) {
        b.position(at)
        b.putShort(tags.size.toShort())
        var extra = at + 2 + tags.size * 12 + 4
        for (t in tags) {
            b.putShort(t.id.toShort()).putShort(t.type.toShort()).putInt(t.count)
            if (t.data.size <= 4) {
                b.put(t.data)
                repeat(4 - t.data.size) { b.put(0) }
            } else {
                b.putInt(extra)
                val back = b.position()
                b.position(extra)
                b.put(t.data)
                extra += (t.data.size + 1) / 2 * 2
                b.position(back)
            }
        }
        b.putInt(0)
    }

    private fun patch(tags: MutableList<Tag>, id: Int, value: Int) {
        val i = tags.indexOfFirst { it.id == id }
        tags[i] = long(id, value)
    }

    private fun buffer(size: Int): ByteBuffer = ByteBuffer.allocate(size).order(ByteOrder.LITTLE_ENDIAN)

    private fun short(id: Int, vararg v: Int): Tag {
        val b = buffer(v.size * 2)
        v.forEach { b.putShort(it.toShort()) }
        return Tag(id, SHORT, v.size, b.array())
    }

    private fun long(id: Int, vararg v: Int): Tag {
        val b = buffer(v.size * 4)
        v.forEach { b.putInt(it) }
        return Tag(id, LONG, v.size, b.array())
    }

    /** Texto ASCII terminado em zero; acentos viram "?" porque o TIFF não os aceita. */
    private fun ascii(id: Int, s: String): Tag {
        val d = s.toByteArray(Charsets.US_ASCII) + 0
        return Tag(id, ASCII, d.size, d)
    }

    private fun rational(id: Int, vararg v: Double): Tag {
        val b = buffer(v.size * 8)
        for (x in v) {
            // Denominador grande para tempos curtos (1/10000 s) sem estourar 32 bits.
            val den = if (x < 1.0) 1_000_000_000L else if (x < 4000.0) 1_000_000L else 1L
            b.putInt(Math.round(x * den).toInt()).putInt(den.toInt())
        }
        return Tag(id, RATIONAL, v.size, b.array())
    }

    private fun srational(id: Int, v: DoubleArray): Tag {
        val b = buffer(v.size * 8)
        v.forEach { b.putInt(Math.round(it * 10_000).toInt()).putInt(10_000) }
        return Tag(id, SRATIONAL, v.size, b.array())
    }
}

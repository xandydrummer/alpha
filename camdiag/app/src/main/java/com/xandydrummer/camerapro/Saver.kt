package com.xandydrummer.camerapro

import android.content.ContentResolver
import android.content.ContentUris
import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.hardware.camera2.CameraCharacteristics
import android.hardware.camera2.CaptureResult
import android.hardware.camera2.DngCreator
import android.hardware.camera2.TotalCaptureResult
import android.hardware.camera2.params.ColorSpaceTransform
import android.media.ExifInterface
import android.media.Image
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.os.SystemClock
import android.provider.MediaStore
import android.util.Rational
import android.util.Size
import java.io.BufferedOutputStream
import java.io.File
import java.io.OutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.Executors
import kotlin.math.max

/** Pixels do RAW copiados para fora da câmera, sem espaço sobrando entre as linhas. */
class RawFrame private constructor(val width: Int, val height: Int, val data: ByteBuffer) {

    fun release() = synchronized(pool) { if (pool.size < 2 && pool.none { it === data }) pool.add(data) }

    companion object {
        private val pool = ArrayList<ByteBuffer>()

        /** Copia e libera a imagem logo: a câmera precisa do espaço dela para a próxima foto. */
        fun copy(image: Image): RawFrame {
            val w = image.width
            val h = image.height
            val size = w * h * 2
            val buf = synchronized(pool) {
                pool.firstOrNull { it.capacity() == size }?.also { b -> pool.removeAll { it === b } }
            } ?: ByteBuffer.allocateDirect(size)
            buf.order(ByteOrder.LITTLE_ENDIAN)
            buf.clear()
            val plane = image.planes[0]
            val src = plane.buffer.duplicate()
            val row = w * 2
            if (plane.rowStride == row) {
                src.limit(src.position() + size)
                buf.put(src)
            } else {
                val start = src.position()
                for (y in 0 until h) {
                    src.limit(start + y * plane.rowStride + row)
                    src.position(start + y * plane.rowStride)
                    buf.put(src)
                }
            }
            buf.rewind()
            return RawFrame(w, h, buf)
        }
    }
}

/** Foto pronta, com o que a tela precisa para confirmar que ela foi mesmo gravada. */
class Saved(
    val uri: Uri, val name: String, val mime: String, val size: Size,
    val bytes: Long, val thumb: Bitmap?, val note: String
) {
    val isRaw: Boolean get() = name.endsWith(".dng")
}

/** Uma foto tirada, à espera de ser gravada. */
class SaveJob(
    val caps: Caps, val result: TotalCaptureResult, val params: Params,
    val jpeg: ByteArray?, val jpegSize: Size?, val raw: RawFrame?,
    val writeDng: Boolean, val develop: Boolean,
    /** Giro da foto em graus, 0/90/180/270. */
    val rotation: Int, val previewMean: Float
)

/** Grava as fotos em segundo plano, na pasta DCIM/CameraPro. */
class Saver(private val context: Context) {

    private val io = Executors.newSingleThreadExecutor { Thread(it, "gravar") }
    private val resolver: ContentResolver = context.contentResolver

    /**
     * [early] entrega a miniatura antes de gravar; [progress] avisa o que está sendo gravado;
     * [done] traz o que foi salvo e o que falhou.
     */
    fun save(
        job: SaveJob, early: (Bitmap, Boolean) -> Unit, progress: (String) -> Unit,
        done: (List<Saved>, List<String>) -> Unit
    ) {
        io.execute {
            val saved = ArrayList<Saved>()
            val errors = ArrayList<String>()
            val base = "FOTO_" + SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(Date())
            try {
                quickLook(job)?.let { early(it, job.writeDng) }
                if (job.jpeg != null) attempt("JPEG", errors) {
                    progress("Gravando JPEG")
                    saved += writeJpeg(base, job.jpeg, job.jpegSize)
                }
                if (job.raw != null) {
                    var meta: RawMeta? = null
                    attempt("dados do RAW", errors) { meta = metaOf(job) }
                    val m = meta
                    if (job.writeDng) attempt("RAW", errors) {
                        progress("Gravando RAW")
                        saved += writeDng(base, job, m)
                    }
                    if (job.develop) attempt("JPEG máximo", errors) {
                        progress("Revelando em ${Caps.megapixels(Size(job.raw.width, job.raw.height))} MP")
                        saved += develop(base, job, m ?: throw IllegalStateException("sem dados do sensor"), progress)
                    }
                }
            } finally {
                job.raw?.release()
            }
            done(saved, errors)
        }
    }

    fun shutdown() = io.shutdown()

    private fun quickLook(job: SaveJob): Bitmap? = try {
        if (job.jpeg != null) thumbOf(job.jpeg, job.jpegSize ?: Size(4000, 3000)) else {
            val dev = RawDeveloper(metaOf(job), job.raw!!.data)
            dev.matchBrightness(job.previewMean)
            bitmap(dev.thumb(320, true))
        }
    } catch (t: Throwable) {
        Diary.log("sem miniatura rápida: $t")
        null
    }

    private fun thumbOf(jpeg: ByteArray, size: Size): Bitmap? {
        val s = BitmapFactory.Options().apply { inSampleSize = sample(size, 320) }
        return BitmapFactory.decodeByteArray(jpeg, 0, jpeg.size, s)?.let { upright(it, exifRotation(jpeg)) }
    }

    private inline fun attempt(what: String, errors: MutableList<String>, block: () -> Unit) {
        try {
            block()
        } catch (t: Throwable) {   // inclui falta de memória e erros internos do gravador do Android
            Diary.log("ERRO ao gravar $what: $t")
            errors += "$what: ${t.message ?: t.javaClass.simpleName}"
        }
    }

    // ------------------------------------------------------------------ formatos

    private fun writeJpeg(base: String, data: ByteArray, size: Size?): Saved {
        val f = newFile("$base.jpg", "image/jpeg") { it.write(data) }
        val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(data, 0, data.size, o)
        val real = if (o.outWidth > 0) Size(o.outWidth, o.outHeight) else size ?: Size(0, 0)
        val thumb = try { thumbOf(data, real) } catch (t: Throwable) { null }
        return Saved(f.uri, f.name, "image/jpeg", real, f.bytes, thumb, "")
    }

    private fun writeDng(base: String, job: SaveJob, meta: RawMeta?): Saved {
        val raw = job.raw!!
        val size = Size(raw.width, raw.height)
        val dev = meta?.let { RawDeveloper(it, raw.data) }
        dev?.matchBrightness(job.previewMean)
        val name = "$base.dng"
        var note = ""
        val f = try {
            newFile(name, DNG) { out ->
                if (breakAndroidWriter) throw AssertionError("falha simulada")
                DngCreator(job.caps.c, job.result).use { dng ->
                    dng.setOrientation(exifOrientation(job.rotation))
                    try {
                        dev?.thumb(240, false)?.let { dng.setThumbnail(bitmap(it)) }
                    } catch (t: Throwable) {
                        Diary.log("DNG sem miniatura: $t")
                    }
                    raw.data.rewind()
                    dng.writeByteBuffer(out, size, raw.data, 0)
                }
            }
        } catch (t: Throwable) {
            if (meta == null) throw t
            Diary.log("gravador do Android recusou o RAW ($t); usando o gravador próprio")
            note = "gravador próprio"
            newFile(name, DNG) { DngWriter.write(it, meta, raw.data) }
        }
        val expected = raw.width.toLong() * raw.height * 2
        if (f.bytes < expected) throw IllegalStateException("arquivo incompleto (${f.bytes} de $expected bytes)")
        val thumb = try { dev?.thumb(320, true)?.let { bitmap(it) } } catch (t: Throwable) { null }
        return Saved(f.uri, f.name, DNG, size, f.bytes, thumb, note)
    }

    private fun develop(base: String, job: SaveJob, meta: RawMeta, progress: (String) -> Unit): Saved {
        val t0 = SystemClock.elapsedRealtime()
        val dev = RawDeveloper(meta, job.raw!!.data)
        val gain = dev.matchBrightness(job.previewMean)
        val bmp = Bitmap.createBitmap(dev.outWidth, dev.outHeight, Bitmap.Config.ARGB_8888)
        try {
            val cores = Runtime.getRuntime().availableProcessors().coerceIn(2, 8)
            val native = NativeDeveloper.run(dev, job.raw.data, bmp, cores)
            if (!native) dev.develop(minOf(cores, 6)) { x, y, w, h, px -> bmp.setPixels(px, 0, w, x, y, w, h) }
            val t1 = SystemClock.elapsedRealtime()
            progress("Gravando ${Caps.megapixels(Size(bmp.width, bmp.height))} MP")
            val f = newFile("${base}_MAX.jpg", "image/jpeg") { bmp.compress(Bitmap.CompressFormat.JPEG, 95, it) }
            addExif(f.uri, meta)
            Diary.log("revelado em ${t1 - t0} ms${if (native) "" else " sem código nativo"} (ganho %.2f), JPEG em ${SystemClock.elapsedRealtime() - t1} ms".format(Locale.US, gain))
            val k = 320f / max(bmp.width, bmp.height)
            val thumb = Bitmap.createScaledBitmap(bmp, (bmp.width * k).toInt(), (bmp.height * k).toInt(), true)
            return Saved(f.uri, f.name, "image/jpeg", Size(dev.outWidth, dev.outHeight), f.bytes, thumb, "revelado do RAW")
        } finally {
            bmp.recycle()
        }
    }

    /** Dados da foto no JPEG revelado. Se falhar, a foto continua boa: já está na posição certa. */
    private fun addExif(uri: Uri, m: RawMeta) {
        try {
            resolver.openFileDescriptor(uri, "rw")?.use { fd ->
                ExifInterface(fd.fileDescriptor).run {
                    setAttribute(ExifInterface.TAG_ORIENTATION, "1")
                    setAttribute(ExifInterface.TAG_MAKE, m.make)
                    setAttribute(ExifInterface.TAG_MODEL, m.model)
                    setAttribute(ExifInterface.TAG_SOFTWARE, "Camera Pro")
                    setAttribute(ExifInterface.TAG_DATETIME, m.dateTime)
                    setAttribute(ExifInterface.TAG_DATETIME_ORIGINAL, m.dateTime)
                    setAttribute(ExifInterface.TAG_ISO_SPEED_RATINGS, m.iso.toString())
                    setAttribute(ExifInterface.TAG_EXPOSURE_TIME, String.format(Locale.US, "%.6f", m.exposureNs / 1e9))
                    if (m.aperture > 0) setAttribute(ExifInterface.TAG_F_NUMBER, String.format(Locale.US, "%.2f", m.aperture))
                    if (m.focalMm > 0) setAttribute(
                        ExifInterface.TAG_FOCAL_LENGTH, "${Math.round(m.focalMm * 1000)}/1000"
                    )
                    saveAttributes()
                }
            }
        } catch (t: Throwable) {
            Diary.log("EXIF não gravado: $t")
        }
    }

    // ------------------------------------------------------------------ arquivo na galeria

    private class Written(val uri: Uri, val name: String, val bytes: Long)

    /** Cria o arquivo na galeria; só aparece lá depois de completo. Se der erro, não deixa resto. */
    private fun newFile(name: String, mime: String, write: (OutputStream) -> Unit): Written {
        val v = ContentValues().apply {
            put(MediaStore.MediaColumns.DISPLAY_NAME, name)
            put(MediaStore.MediaColumns.MIME_TYPE, mime)
            put(MediaStore.Images.Media.DATE_TAKEN, System.currentTimeMillis())
        }
        if (Build.VERSION.SDK_INT >= 29) {
            v.put(MediaStore.MediaColumns.RELATIVE_PATH, FOLDER)
            v.put(MediaStore.MediaColumns.IS_PENDING, 1)
        } else {
            @Suppress("DEPRECATION")
            val dir = File(Environment.getExternalStorageDirectory(), FOLDER)
            dir.mkdirs()
            @Suppress("DEPRECATION")
            v.put(MediaStore.MediaColumns.DATA, File(dir, name).absolutePath)
        }
        val t0 = SystemClock.elapsedRealtime()
        val uri = resolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, v)
            ?: throw IllegalStateException("a galeria não aceitou $name")
        try {
            val t1 = SystemClock.elapsedRealtime()
            val out = resolver.openOutputStream(uri) ?: throw IllegalStateException("não abriu $name")
            BufferedOutputStream(out, 1 shl 20).use { write(it) }
            val t2 = SystemClock.elapsedRealtime()
            if (Build.VERSION.SDK_INT >= 29) {
                resolver.update(uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
            }
            // Confere lendo de volta: só vale como salvo o que está mesmo no armazenamento.
            val bytes = resolver.openFileDescriptor(uri, "r")?.use { it.statSize } ?: 0L
            if (bytes <= 0) throw IllegalStateException("$name ficou vazio")
            Diary.log("arquivo $name: criar ${t1 - t0} ms, gravar ${t2 - t1} ms, publicar ${SystemClock.elapsedRealtime() - t2} ms")
            return Written(uri, name, bytes)
        } catch (t: Throwable) {
            try { resolver.delete(uri, null, null) } catch (ignored: Throwable) { }
            throw t
        }
    }

    // ------------------------------------------------------------------ apoio

    private fun metaOf(job: SaveJob): RawMeta {
        val c = job.caps.c
        val r = job.result
        val raw = job.raw!!
        val pattern = c.get(CameraCharacteristics.SENSOR_BLACK_LEVEL_PATTERN)
        val dynamic = r.get(CaptureResult.SENSOR_DYNAMIC_BLACK_LEVEL)
        val black = FloatArray(4) { i ->
            dynamic?.getOrNull(i) ?: pattern?.getOffsetForIndex(i and 1, i shr 1)?.toFloat() ?: 0f
        }
        val white = (r.get(CaptureResult.SENSOR_DYNAMIC_WHITE_LEVEL)
            ?: c.get(CameraCharacteristics.SENSOR_INFO_WHITE_LEVEL) ?: 1023).toFloat()

        val neutral = r.get(CaptureResult.SENSOR_NEUTRAL_COLOR_POINT)
        val g = r.get(CaptureResult.COLOR_CORRECTION_GAINS)
        val wb = when {
            g != null && g.red > 0f && g.blue > 0f -> {
                val green = max(1e-3f, (g.greenEven + g.greenOdd) / 2)
                floatArrayOf(g.red / green, 1f, g.blue / green)
            }
            neutral != null && neutral.all { it.toFloat() > 0f } ->
                floatArrayOf(neutral[1].toFloat() / neutral[0].toFloat(), 1f, neutral[1].toFloat() / neutral[2].toFloat())
            else -> floatArrayOf(1.9f, 1f, 1.7f)
        }
        val color1 = matrix(c.get(CameraCharacteristics.SENSOR_COLOR_TRANSFORM1))
        val color2 = matrix(c.get(CameraCharacteristics.SENSOR_COLOR_TRANSFORM2))
        val forward1 = matrix(c.get(CameraCharacteristics.SENSOR_FORWARD_MATRIX1))
        val forward2 = matrix(c.get(CameraCharacteristics.SENSOR_FORWARD_MATRIX2))
        // Alguns aparelhos devolvem uma matriz neutra, que deixaria a foto sem cor: aí vale a do sensor.
        val used = rowsToOne(matrix(r.get(CaptureResult.COLOR_CORRECTION_TRANSFORM)))
        val neutralMatrix = used != null && (0..8).all { it % 4 == 0 || kotlin.math.abs(used[it]) < 0.03f }
        val calibrated = rowsToOne((forward2 ?: forward1)?.let { multiply(XYZ_D50_TO_SRGB, it) })
        val ccm = used.takeIf { !neutralMatrix || calibrated == null } ?: calibrated
            ?: floatArrayOf(1.6f, -0.45f, -0.15f, -0.25f, 1.5f, -0.25f, -0.05f, -0.45f, 1.5f)

        val applied = c.get(CameraCharacteristics.SENSOR_INFO_LENS_SHADING_APPLIED) == true
        val shade = r.get(CaptureResult.STATISTICS_LENS_SHADING_CORRECTION_MAP)
        val shading = if (applied || shade == null) null else Array(4) { ch ->
            FloatArray(shade.columnCount * shade.rowCount) { i ->
                shade.getGainFactor(ch, i % shade.columnCount, i / shade.columnCount)
            }
        }
        val noise = r.get(CaptureResult.SENSOR_NOISE_PROFILE)
        val iso = r.get(CaptureResult.SENSOR_SENSITIVITY) ?: job.params.iso
        // Sem modelo de ruído do fabricante, usa um típico de sensor de celular.
        val s = noise?.map { it.first }?.average()?.toFloat() ?: (1.2e-6f * iso)
        val o = noise?.map { it.second }?.average()?.toFloat() ?: (2e-11f * iso * iso)
        return RawMeta(
            width = raw.width, height = raw.height,
            cfa = c.get(CameraCharacteristics.SENSOR_INFO_COLOR_FILTER_ARRANGEMENT)?.takeIf { it in 0..3 } ?: 0,
            black = black, white = white, wb = wb, ccm = ccm,
            shading = shading, shadingW = shade?.columnCount ?: 0, shadingH = shade?.rowCount ?: 0,
            noiseS = s.coerceIn(0f, 0.05f), noiseO = o.coerceIn(0f, 0.005f),
            iso = iso, exposureNs = r.get(CaptureResult.SENSOR_EXPOSURE_TIME) ?: job.params.expNs,
            aperture = r.get(CaptureResult.LENS_APERTURE) ?: job.caps.aperture,
            focalMm = r.get(CaptureResult.LENS_FOCAL_LENGTH) ?: job.caps.focalMm,
            make = Build.MANUFACTURER, model = Build.MODEL,
            dateTime = SimpleDateFormat("yyyy:MM:dd HH:mm:ss", Locale.US).format(Date()),
            orientation = exifOrientation(job.rotation),
            colorMatrix1 = color1, colorMatrix2 = color2, forwardMatrix1 = forward1, forwardMatrix2 = forward2,
            illuminant1 = c.get(CameraCharacteristics.SENSOR_REFERENCE_ILLUMINANT1) ?: 21,
            illuminant2 = c.get(CameraCharacteristics.SENSOR_REFERENCE_ILLUMINANT2)?.toInt() ?: 17
        )
    }

    private fun matrix(t: ColorSpaceTransform?): DoubleArray? {
        if (t == null) return null
        val r = Array(9) { Rational(0, 1) }
        t.copyElements(r, 0)
        val m = DoubleArray(9) { r[it].toDouble() }
        return if (m.any { it.isNaN() || it.isInfinite() } || m.all { it == 0.0 }) null else m
    }

    private fun multiply(a: DoubleArray, b: DoubleArray) = DoubleArray(9) { i ->
        (0..2).sumOf { a[i / 3 * 3 + it] * b[it * 3 + i % 3] }
    }

    /** Cada linha somando 1 garante que cinza continue cinza. */
    private fun rowsToOne(m: DoubleArray?): FloatArray? {
        if (m == null) return null
        val out = FloatArray(9)
        for (row in 0..2) {
            val sum = m[row * 3] + m[row * 3 + 1] + m[row * 3 + 2]
            if (sum < 0.2 || sum > 5) return null
            for (col in 0..2) out[row * 3 + col] = (m[row * 3 + col] / sum).toFloat()
        }
        return out
    }

    private fun bitmap(t: RawDeveloper.Thumb): Bitmap =
        Bitmap.createBitmap(t.argb, t.width, t.height, Bitmap.Config.ARGB_8888)

    private fun exifRotation(jpeg: ByteArray): Int = try {
        when (ExifInterface(jpeg.inputStream()).getAttributeInt(ExifInterface.TAG_ORIENTATION, 1)) {
            6 -> 90
            3 -> 180
            8 -> 270
            else -> 0
        }
    } catch (t: Throwable) {
        0
    }

    companion object {
        /** Só para testes: faz o gravador do Android falhar, para usar o próprio. */
        var breakAndroidWriter = false
        const val DNG = "image/x-adobe-dng"
        const val FOLDER = "DCIM/CameraPro"
        private val XYZ_D50_TO_SRGB = doubleArrayOf(
            3.1338561, -1.6168667, -0.4906146,
            -0.9787684, 1.9161415, 0.0334540,
            0.0719453, -0.2289914, 1.4052427
        )

        fun exifOrientation(rotation: Int): Int = when (rotation) {
            90 -> 6
            180 -> 3
            270 -> 8
            else -> 1
        }

        fun sample(s: Size, target: Int): Int {
            var n = 1
            while (max(s.width, s.height) / (n * 2) >= target) n *= 2
            return n
        }

        fun upright(b: Bitmap, rotation: Int): Bitmap = if (rotation == 0) b else
            Bitmap.createBitmap(b, 0, 0, b.width, b.height, Matrix().apply { postRotate(rotation.toFloat()) }, true)

        /** Fotos feitas por este app, da mais nova para a mais antiga. */
        fun listMine(context: Context): List<Item> {
            val out = ArrayList<Item>()
            val col = arrayOf(
                MediaStore.MediaColumns._ID, MediaStore.MediaColumns.DISPLAY_NAME, MediaStore.MediaColumns.SIZE,
                MediaStore.MediaColumns.WIDTH, MediaStore.MediaColumns.HEIGHT, MediaStore.MediaColumns.MIME_TYPE
            )
            try {
                context.contentResolver.query(
                    MediaStore.Images.Media.EXTERNAL_CONTENT_URI, col,
                    "${MediaStore.MediaColumns.DISPLAY_NAME} LIKE ?", arrayOf("FOTO_%"),
                    "${MediaStore.MediaColumns.DATE_ADDED} DESC, ${MediaStore.MediaColumns._ID} DESC"
                )?.use { c ->
                    while (c.moveToNext() && out.size < 300) out += Item(
                        ContentUris.withAppendedId(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, c.getLong(0)),
                        c.getString(1) ?: "", c.getLong(2), c.getInt(3), c.getInt(4), c.getString(5) ?: "image/jpeg"
                    )
                }
            } catch (t: Throwable) {
                Diary.log("lista de fotos: $t")
            }
            return out
        }
    }

    class Item(val uri: Uri, val name: String, val bytes: Long, val width: Int, val height: Int, val mime: String)
}

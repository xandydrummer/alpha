package com.example.camdiag.camera

import android.content.ContentValues
import android.content.Context
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Salva arquivos na galeria em Pictures/CamDiag. Use sempre a partir de uma única thread. */
object Storage {
    private val fmt = SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US)

    fun stamp(): String = "CAM_" + fmt.format(Date())

    fun newUri(context: Context, name: String, mime: String): Uri? {
        val values = ContentValues().apply {
            put(MediaStore.Images.Media.DISPLAY_NAME, name)
            put(MediaStore.Images.Media.MIME_TYPE, mime)
        }
        return if (Build.VERSION.SDK_INT >= 29) {
            values.put(MediaStore.Images.Media.RELATIVE_PATH, "Pictures/CamDiag")
            context.contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
        } else {
            val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES), "CamDiag")
            dir.mkdirs()
            @Suppress("DEPRECATION")
            values.put(MediaStore.Images.Media.DATA, File(dir, name).absolutePath)
            context.contentResolver.insert(MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values)
        }
    }

    fun saveBytes(context: Context, ext: String, mime: String, bytes: ByteArray): String {
        val name = stamp() + "." + ext
        val uri = newUri(context, name, mime) ?: return "Falha ao criar $name"
        context.contentResolver.openOutputStream(uri)?.use { it.write(bytes) } ?: return "Falha ao abrir $name"
        return "Salvo: $name"
    }
}

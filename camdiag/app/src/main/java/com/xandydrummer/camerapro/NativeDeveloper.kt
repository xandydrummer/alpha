package com.xandydrummer.camerapro

import android.graphics.Bitmap
import java.nio.ByteBuffer

/** Revelação em código nativo, bem mais rápida. Se faltar no aparelho, o app usa a versão em Kotlin. */
object NativeDeveloper {
    private val loaded: Boolean = try {
        System.loadLibrary("revelar")
        true
    } catch (t: Throwable) {
        Diary.log("revelação nativa indisponível: $t")
        false
    }

    /** Revela [raw] em [bitmap] (já do tamanho final). Devolve false se não foi possível. */
    fun run(dev: RawDeveloper, raw: ByteBuffer, bitmap: Bitmap, threads: Int): Boolean {
        if (!loaded || !raw.isDirect) return false
        val code = develop(raw, dev.nativeInts(threads), dev.nativeFloats(), dev.nativeShading(), dev.tone, bitmap)
        if (code != 0) Diary.log("revelação nativa recusou (código $code)")
        return code == 0
    }

    private external fun develop(
        raw: ByteBuffer, ints: IntArray, floats: FloatArray, shading: FloatArray?, tone: FloatArray, bitmap: Bitmap
    ): Int
}

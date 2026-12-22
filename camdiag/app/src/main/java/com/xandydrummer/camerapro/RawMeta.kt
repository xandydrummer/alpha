package com.xandydrummer.camerapro

/**
 * Tudo o que é preciso saber para interpretar um RAW, sem depender do Android
 * (assim a revelação e a gravação do DNG podem ser testadas fora do celular).
 *
 * Os vetores de 4 posições seguem o mosaico 2x2 linha a linha: (0,0) (1,0) (0,1) (1,1).
 */
class RawMeta(
    val width: Int,
    val height: Int,
    /** 0 = RGGB, 1 = GRBG, 2 = GBRG, 3 = BGGR */
    val cfa: Int,
    val black: FloatArray,
    val white: Float,
    /** Ganhos de balanço de branco R, G, B (G = 1). */
    val wb: FloatArray,
    /** Cor da câmera (já balanceada) para sRGB linear, linha a linha. */
    val ccm: FloatArray,
    /** Correção de sombreamento da lente: [canal R, G linha par, G linha ímpar, B][linha][coluna]. */
    val shading: Array<FloatArray>? = null,
    val shadingW: Int = 0,
    val shadingH: Int = 0,
    /** Modelo de ruído normalizado: variância = noiseS * sinal + noiseO. */
    val noiseS: Float = 0f,
    val noiseO: Float = 0f,
    val iso: Int = 100,
    val exposureNs: Long = 0,
    val aperture: Float = 0f,
    val focalMm: Float = 0f,
    val make: String = "Android",
    val model: String = "Camera",
    val dateTime: String = "2026:01:01 00:00:00",
    /** Orientação EXIF (1, 3, 6 ou 8). */
    val orientation: Int = 1,
    /** Matrizes DNG (XYZ para câmera), 9 valores, e iluminantes de calibração. */
    val colorMatrix1: DoubleArray? = null,
    val colorMatrix2: DoubleArray? = null,
    val forwardMatrix1: DoubleArray? = null,
    val forwardMatrix2: DoubleArray? = null,
    val illuminant1: Int = 21,
    val illuminant2: Int = 17
) {
    /** Cor (0=R, 1=G, 2=B) de cada posição do mosaico 2x2. */
    val pattern: IntArray = when (cfa) {
        1 -> intArrayOf(1, 0, 2, 1)
        2 -> intArrayOf(1, 2, 0, 1)
        3 -> intArrayOf(2, 1, 1, 0)
        else -> intArrayOf(0, 1, 1, 2)
    }
}

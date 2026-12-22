// Ligação entre o app e a revelação nativa.
#include <android/bitmap.h>
#include <jni.h>
#include "revelar.h"

extern "C" JNIEXPORT jint JNICALL
Java_com_xandydrummer_camerapro_NativeDeveloper_develop(
        JNIEnv *env, jobject, jobject raw, jintArray ints, jfloatArray floats, jfloatArray shading,
        jfloatArray tone, jobject bitmap) {
    if (env->GetArrayLength(ints) != 12 || env->GetArrayLength(floats) != 22 ||
        env->GetArrayLength(tone) != revelar::LUT) return 2;
    jint n[12];
    jfloat f[22];
    env->GetIntArrayRegion(ints, 0, 12, n);
    env->GetFloatArrayRegion(floats, 0, 22, f);
    std::vector<float> tom(revelar::LUT), sombra;
    env->GetFloatArrayRegion(tone, 0, revelar::LUT, tom.data());

    revelar::Entrada e{};
    e.raw = static_cast<const uint16_t *>(env->GetDirectBufferAddress(raw));
    e.passo = n[0]; e.w = n[1]; e.h = n[2]; e.giro = n[3];
    for (int i = 0; i < 4; i++) { e.cor[i] = n[4 + i]; e.preto[i] = f[i]; e.escala[i] = f[4 + i]; }
    for (int i = 0; i < 3; i++) e.ganho[i] = f[8 + i];
    for (int i = 0; i < 9; i++) e.ccm[i] = f[11 + i];
    e.ruidoS = f[20]; e.ruidoO = f[21];
    e.sw = n[8]; e.sh = n[9];
    const int alturaArquivo = n[11];
    if (shading != nullptr && e.sw > 1 && e.sh > 1 && env->GetArrayLength(shading) == 4 * e.sw * e.sh) {
        sombra.resize(4 * e.sw * e.sh);
        env->GetFloatArrayRegion(shading, 0, (jsize) sombra.size(), sombra.data());
        e.sombra = sombra.data();
    }
    e.tom = tom.data();
    // Confere tudo antes de tocar na memória: um tamanho errado aqui fecharia o app.
    if (e.raw == nullptr || e.w < 64 || e.h < 64 || (e.w | e.h) & 1 || e.passo < e.w || alturaArquivo < e.h ||
        env->GetDirectBufferCapacity(raw) < (jlong) e.passo * alturaArquivo * 2) return 3;
    AndroidBitmapInfo info;
    if (AndroidBitmap_getInfo(env, bitmap, &info) != 0 || info.format != ANDROID_BITMAP_FORMAT_RGBA_8888) return 4;
    const bool deitado = e.giro == 6 || e.giro == 8;
    if ((int) info.width != (deitado ? e.h : e.w) || (int) info.height != (deitado ? e.w : e.h)) return 5;
    void *px;
    if (AndroidBitmap_lockPixels(env, bitmap, &px) != 0) return 6;
    const int r = revelar::revelar(e, static_cast<uint32_t *>(px), info.stride / 4, n[10]);
    AndroidBitmap_unlockPixels(env, bitmap);
    return r;
}

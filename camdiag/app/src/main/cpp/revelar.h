// Revelação do RAW em C++: mesma receita de RawDeveloper.kt, escrita em laços simples
// para o compilador usar as instruções vetoriais do processador.
#pragma once
#include <algorithm>
#include <atomic>
#include <cmath>
#include <cstdint>
#include <cstring>
#include <thread>
#include <vector>

namespace revelar {

constexpr int STRIP = 96, M = 12, MX = 12, R = 2, LUT = 4096;

struct Entrada {
    const uint16_t *raw;
    int passo;               // pontos por linha no arquivo
    int w, h;                // sempre pares
    int giro;                // orientação EXIF: 1, 3, 6 ou 8
    int cor[4];              // mosaico 2x2: 0 = R, 1 = G, 2 = B
    float preto[4], escala[4], ganho[3], ccm[9];
    float ruidoS, ruidoO;
    const float *sombra;     // 4 canais de sw x sh, ou nulo
    int sw, sh;
    const float *tom;        // LUT posições, 0 a 255, indexada pela raiz do sinal
};

class Faixa {
    const Entrada &e;
    const int s, linhas, hs;
    std::vector<float> mos, verde, luz, dr, db, tmp, soma, conta, sombraA, sombraB, sombraX, verm, azul, lum, borda;
    std::vector<uint32_t> rgb, pronto;
    std::vector<float> preto[2], escala[2], ehVerde[2];
    int rx, ry, bx, by;

    static int canal(int cor, int y) { return cor == 0 ? 0 : cor == 2 ? 3 : 1 + (y & 1); }

    // Uma linha do mapa de correção da lente, esticada para a largura da foto.
    void linhaSombra(int c, int y, float *dst) {
        const float *mapa = e.sombra + (size_t) c * e.sw * e.sh;
        const float f = float(y) * (e.sh - 1) / (e.h - 1);
        const int cy = std::min(int(f), e.sh - 2);
        const float fy = f - cy;
        const float *a = mapa + cy * e.sw, *b = a + e.sw;
        const float esc = float(e.sw - 1) / (e.w - 1);
        int x = 0;
        for (int i = 0; i < e.sw - 1; i++) {
            const float g0 = a[i] + (b[i] - a[i]) * fy;
            const float g1 = a[i + 1] + (b[i + 1] - a[i + 1]) * fy;
            const int fim = i == e.sw - 2 ? e.w : std::min(e.w, int(std::ceil((i + 1) / esc)));
            for (; x < fim; x++) dst[x] = g0 + (g1 - g0) * (x * esc - i);
        }
    }

    void carregar(int linha, int j) {
        // Espelha nas bordas; o espelho mantém a paridade, logo a cor de cada posição.
        int y = linha;
        if (y < 0) y = -y;
        if (y >= e.h) y = 2 * e.h - 2 - y;
        const uint16_t *src = e.raw + (size_t) y * e.passo;
        const int p = y & 1;
        float *__restrict d = &mos[(size_t) j * s + MX];
        const float *__restrict pr = preto[p].data(), *__restrict es = escala[p].data();
        if (e.sombra) {
            linhaSombra(canal(e.cor[p * 2], y), y, sombraA.data());
            linhaSombra(canal(e.cor[p * 2 + 1], y), y, sombraB.data());
            const float *__restrict sa = sombraA.data(), *__restrict sb = sombraB.data();
            float *__restrict sx = sombraX.data();
            for (int x = 0; x < e.w; x += 2) { sx[x] = sa[x]; sx[x + 1] = sb[x + 1]; }
            for (int x = 0; x < e.w; x++) d[x] = std::min(1.f, (float(src[x]) - pr[x]) * es[x] * sx[x]);
        } else {
            for (int x = 0; x < e.w; x++) d[x] = std::min(1.f, (float(src[x]) - pr[x]) * es[x]);
        }
        for (int k = 1; k <= MX; k++) d[-k] = d[k];
        for (int k = 0; k < MX; k++) d[e.w + k] = d[e.w - 2 - k];
    }

    // Verde nas posições de vermelho e azul, seguindo a direção com menos variação.
    void interpolar(int usadas) {
        for (int j = 2; j < usadas - 2; j++) {
            const float *__restrict m = &mos[(size_t) j * s];
            float *__restrict g = &verde[(size_t) j * s];
            const float *__restrict mask = ehVerde[j & 1].data();
            const int st = s;
            for (int i = 2; i < st - 2; i++) {
                const float c2 = 2 * m[i], l = m[i - 1], r = m[i + 1], u = m[i - st], d = m[i + st];
                const float lapH = c2 - m[i - 2] - m[i + 2], lapV = c2 - m[i - 2 * st] - m[i + 2 * st];
                const float dh = std::fabs(l - r) + std::fabs(lapH) + 1e-4f;
                const float dv = std::fabs(u - d) + std::fabs(lapV) + 1e-4f;
                const float wh = dv * dv, wv = dh * dh;
                float v = (((l + r) * .5f + lapH * .25f) * wh + ((u + d) * .5f + lapV * .25f) * wv) / (wh + wv);
                const float lo = std::min(std::min(l, r), std::min(u, d)), hi = std::max(std::max(l, r), std::max(u, d));
                v = std::min(std::max(v, lo), hi);
                g[i] = mask[i] * m[i] + (1.f - mask[i]) * v;
            }
        }
    }

    // Diferença de cor (canal - verde) em meia resolução, com o ruído de cor atenuado.
    void croma(int usadas, int ox, int oy, float ganho, float *dst) {
        const int hr = usadas / 2;
        for (int jj = 1; jj < hr - 1; jj++) {
            const size_t base = (size_t) (2 * jj + oy) * s + ox;
            float *__restrict t = &tmp[(size_t) jj * hs];
            for (int ii = 1; ii < hs - 1; ii++) t[ii] = mos[base + 2 * ii] - verde[base + 2 * ii];
        }
        const float varS = e.ruidoS * (ganho + 1), varO = e.ruidoO * (ganho * ganho + 1);
        const int i0 = 1 + R, i1 = hs - 1 - R;
        float *__restrict so = soma.data(), *__restrict co = conta.data(), *__restrict li = borda.data();
        for (int jj = 1 + R; jj < hr - 1 - R; jj++) {
            const float *__restrict c = &tmp[(size_t) jj * hs];
            const size_t base = (size_t) (2 * jj + oy) * s + ox;
            for (int i = i0; i < i1; i++) {
                li[i] = .012f + 3.f * std::sqrt(std::max(0.f, varS * verde[base + 2 * i] + varO));
                so[i] = 0; co[i] = 0;
            }
            for (int a = -R; a <= R; a++) for (int b = -R; b <= R; b++) {
                const float *__restrict v = c + a * hs + b;
                for (int i = i0; i < i1; i++) {
                    const float dif = v[i] - c[i];
                    const float ok = std::fabs(dif) < li[i] ? 1.f : 0.f;
                    so[i] += v[i] * ok; co[i] += ok;
                }
            }
            float *__restrict d = dst + (size_t) jj * hs;
            for (int i = i0; i < i1; i++) d[i] = so[i] / std::max(1.f, co[i]);
        }
    }

    // Alisa só onde a variação cabe no ruído esperado do sensor; as bordas ficam intactas.
    void alisar(int usadas) {
        const float sigma = std::sqrt(e.ruidoS * .18f + e.ruidoO);
        const float forca = std::min(.85f, std::max(0.f, (sigma - .004f) / .02f));
        if (forca <= 0) { std::memcpy(luz.data(), verde.data(), (size_t) usadas * s * 4); return; }
        static const int DX[12] = {-1, 1, 0, 0, -1, 1, -1, 1, -2, 2, 0, 0};
        static const int DY[12] = {0, 0, -1, 1, -1, -1, 1, 1, 0, 0, -2, 2};
        const int st = s;
        float *__restrict so = soma.data(), *__restrict co = conta.data(), *__restrict li = borda.data();
        float *__restrict cc = sombraX.data();
        for (int j = M - 1; j < usadas - M + 1; j++) {
            const float *__restrict g = &verde[(size_t) j * s];
            const int i0 = MX - 1, i1 = st - MX + 1;
            for (int i = i0; i < i1; i++) {
                // Ponto isolado fora da faixa dos vizinhos é ruído ou pixel defeituoso.
                const float lo = std::min(std::min(std::min(g[i - 1], g[i + 1]), std::min(g[i - st], g[i + st])),
                    std::min(std::min(g[i - st - 1], g[i - st + 1]), std::min(g[i + st - 1], g[i + st + 1])));
                const float hi = std::max(std::max(std::max(g[i - 1], g[i + 1]), std::max(g[i - st], g[i + st])),
                    std::max(std::max(g[i - st - 1], g[i - st + 1]), std::max(g[i + st - 1], g[i + st + 1])));
                const float c = std::min(std::max(g[i], lo), hi);
                cc[i] = c; so[i] = c; co[i] = 1;
                li[i] = 2.5f * std::sqrt(std::max(0.f, e.ruidoS * c + e.ruidoO));
            }
            for (int o = 0; o < 12; o++) {
                const float *__restrict v = g + DX[o] + DY[o] * st;
                for (int i = i0; i < i1; i++) {
                    const float ok = std::fabs(v[i] - cc[i]) < li[i] ? 1.f : 0.f;
                    so[i] += v[i] * ok; co[i] += ok;
                }
            }
            float *__restrict d = &luz[(size_t) j * s];
            for (int i = i0; i < i1; i++) d[i] = cc[i] + (so[i] / co[i] - cc[i]) * forca;
        }
    }

    // Traz uma linha da diferença de cor de volta para a resolução total.
    void ampliar(const float *plano, int j, int ox, int oy, float *__restrict dst) {
        const int a = (j - oy) >> 1, b = ((j - oy) & 1) ? a + 1 : a;
        const float *__restrict pa = plano + (size_t) a * hs, *__restrict pb = plano + (size_t) b * hs;
        const int i0 = MX / 2 - 1, i1 = hs - MX / 2;
        for (int i = i0; i < i1; i++) {
            const float v = .5f * (pa[i] + pb[i]), n = .5f * (pa[i + 1] + pb[i + 1]);
            dst[2 * i + ox] = v;
            dst[2 * i + 1 + ox] = .5f * (v + n);
        }
    }

    void cores(int n) {
        const float *c = e.ccm;
        const int topo = LUT - 1;
        for (int k = 0; k < n + 2; k++) {
            const int j = k - 1 + M;
            ampliar(dr.data(), j, rx, ry, verm.data());
            ampliar(db.data(), j, bx, by, azul.data());
            const float *__restrict g = &luz[(size_t) j * s + MX];
            float *__restrict vr = verm.data() + MX, *__restrict vb = azul.data() + MX;
            float *__restrict ir = soma.data(), *__restrict ig = conta.data(), *__restrict ib = borda.data();
            for (int x = 0; x < e.w; x++) {
                const float r = std::min(1.f, std::max(0.f, g[x] + vr[x])), b = std::min(1.f, std::max(0.f, g[x] + vb[x]));
                const float R1 = c[0] * r + c[1] * g[x] + c[2] * b;
                const float G1 = c[3] * r + c[4] * g[x] + c[5] * b;
                const float B1 = c[6] * r + c[7] * g[x] + c[8] * b;
                ir[x] = std::sqrt(std::min(1.f, std::max(0.f, R1))) * topo + .5f;
                ig[x] = std::sqrt(std::min(1.f, std::max(0.f, G1))) * topo + .5f;
                ib[x] = std::sqrt(std::min(1.f, std::max(0.f, B1))) * topo + .5f;
            }
            uint32_t *__restrict o = &rgb[(size_t) k * e.w];
            float *__restrict l = &lum[(size_t) k * e.w];
            for (int x = 0; x < e.w; x++) {
                const float r = e.tom[int(ir[x])], gg = e.tom[int(ig[x])], b = e.tom[int(ib[x])];
                o[x] = uint32_t(int(r)) << 16 | uint32_t(int(gg)) << 8 | uint32_t(int(b));
                l[x] = .299f * r + .587f * gg + .114f * b;
            }
        }
    }

    // Nitidez e gravação na imagem final, já girada. Saída em bytes R, G, B, A.
    void finalizar(int y0, int n, uint32_t *dst, size_t passoDst) {
        const float ruido = 255.f * std::sqrt(e.ruidoS * .18f + e.ruidoO) * 1.4f;
        const float corte = 1.f + ruido * .6f, quanto = std::min(.9f, std::max(.25f, .9f - ruido * .05f));
        const int w = e.w;
        for (int y = 0; y < n; y++) {
            const float *__restrict l = &lum[(size_t) (y + 1) * w];
            const uint32_t *__restrict c = &rgb[(size_t) (y + 1) * w];
            uint32_t *__restrict o = &pronto[(size_t) y * w];
            for (int x = 1; x < w - 1; x++) {
                const float media = (4 * l[x] + 2 * (l[x - 1] + l[x + 1] + l[x - w] + l[x + w]) +
                    l[x - w - 1] + l[x - w + 1] + l[x + w - 1] + l[x + w + 1]) * .0625f;
                const float d = l[x] - media;
                float q = std::max(0.f, std::fabs(d) - corte) * quanto;
                q = std::min(24.f, q);
                const int k = int(d >= 0 ? q + .5f : -(q + .5f));
                const int r = std::min(255, std::max(0, int(c[x] >> 16 & 255) + k));
                const int g = std::min(255, std::max(0, int(c[x] >> 8 & 255) + k));
                const int b = std::min(255, std::max(0, int(c[x] & 255) + k));
                o[x] = 0xFF000000u | uint32_t(b) << 16 | uint32_t(g) << 8 | uint32_t(r);
            }
            for (int x : {0, w - 1}) o[x] = 0xFF000000u | (c[x] & 255) << 16 | (c[x] & 0xFF00) | (c[x] >> 16 & 255);
        }
        const int y1 = y0 + n;
        switch (e.giro) {
            case 6:
                for (int x = 0; x < w; x++) {
                    uint32_t *o = dst + (size_t) x * passoDst + (e.h - y1);
                    for (int y = 0; y < n; y++) o[n - 1 - y] = pronto[(size_t) y * w + x];
                }
                break;
            case 8:
                for (int x = 0; x < w; x++) {
                    uint32_t *o = dst + (size_t) (w - 1 - x) * passoDst + y0;
                    for (int y = 0; y < n; y++) o[y] = pronto[(size_t) y * w + x];
                }
                break;
            case 3:
                for (int y = 0; y < n; y++) {
                    uint32_t *o = dst + (size_t) (e.h - 1 - y0 - y) * passoDst;
                    for (int x = 0; x < w; x++) o[w - 1 - x] = pronto[(size_t) y * w + x];
                }
                break;
            default:
                for (int y = 0; y < n; y++)
                    std::memcpy(dst + (size_t) (y0 + y) * passoDst, &pronto[(size_t) y * w], (size_t) w * 4);
        }
    }

public:
    explicit Faixa(const Entrada &en) : e(en), s(en.w + 2 * MX), linhas(STRIP + 2 * M), hs(s / 2) {
        mos.resize((size_t) s * linhas); verde.resize(mos.size()); luz.resize(mos.size());
        dr.resize((size_t) hs * linhas / 2); db.resize(dr.size()); tmp.resize(dr.size());
        for (auto v : {&soma, &conta, &borda, &sombraA, &sombraB, &sombraX, &verm, &azul}) v->resize(s + 8);
        rgb.resize((size_t) e.w * (STRIP + 2)); lum.resize(rgb.size()); pronto.resize((size_t) e.w * STRIP);
        for (int p = 0; p < 2; p++) {
            preto[p].resize(s); escala[p].resize(s); ehVerde[p].resize(s);
            for (int x = 0; x < s; x++) {
                const int i = p * 2 + (x & 1);
                preto[p][x] = e.preto[i]; escala[p][x] = e.escala[i]; ehVerde[p][x] = e.cor[i] == 1 ? 1.f : 0.f;
            }
        }
        const int r = int(std::find(e.cor, e.cor + 4, 0) - e.cor), b = int(std::find(e.cor, e.cor + 4, 2) - e.cor);
        rx = r & 1; ry = r >> 1; bx = b & 1; by = b >> 1;
    }

    void processar(int y0, int y1, uint32_t *dst, size_t passoDst) {
        const int n = y1 - y0, usadas = n + 2 * M;
        for (int j = 0; j < usadas; j++) carregar(y0 + j - M, j);
        interpolar(usadas);
        croma(usadas, rx, ry, e.ganho[0], dr.data());
        croma(usadas, bx, by, e.ganho[2], db.data());
        alisar(usadas);
        cores(n);
        finalizar(y0, n, dst, passoDst);
    }
};

// dst: imagem final (girada); passoDst em pontos. Devolve 0 se deu certo.
inline int revelar(const Entrada &e, uint32_t *dst, size_t passoDst, int threads) {
    const int faixas = (e.h + STRIP - 1) / STRIP;
    std::atomic<int> prox{0}, erro{0};
    auto trabalho = [&] {
        try {
            Faixa f(e);
            for (int i; !erro && (i = prox++) < faixas;) f.processar(i * STRIP, std::min(e.h, (i + 1) * STRIP), dst, passoDst);
        } catch (...) { erro = 1; }
    };
    std::vector<std::thread> t;
    for (int i = 1; i < threads; i++) try { t.emplace_back(trabalho); } catch (...) { break; }
    trabalho();
    for (auto &x : t) x.join();
    return erro;
}

}  // namespace revelar

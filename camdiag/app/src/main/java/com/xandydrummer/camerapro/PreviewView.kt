package com.xandydrummer.camerapro

import android.content.Context
import android.graphics.SurfaceTexture
import android.opengl.GLES11Ext
import android.opengl.GLES20
import android.opengl.GLSurfaceView
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.util.concurrent.atomic.AtomicInteger
import javax.microedition.khronos.egl.EGLConfig
import javax.microedition.khronos.opengles.GL10
import kotlin.math.abs
import kotlin.math.pow

/** Exposição (ISO x tempo) de cada quadro da câmera, para a tela saber quanto falta compensar. */
class ExposureTrack {
    private val lock = Object()
    private val times = LongArray(64)
    private val values = DoubleArray(64)
    private var next = 0
    private var last = 0.0
    private var hopeless = 0

    /** Quantos quadros do modo manual tiveram o horário casado com o do sensor. */
    @Volatile var hits = 0L
        private set
    @Volatile var misses = 0L
        private set

    /** [done]: quadro já entregue. Só esses servem de referência quando não há casamento exato de horário. */
    fun put(time: Long, exposure: Double, done: Boolean) = synchronized(lock) {
        if (done) last = exposure
        val i = find(time)
        if (i >= 0) values[i] = exposure else {
            times[next] = time
            values[next] = exposure
            next = (next + 1) % times.size
        }
        lock.notifyAll()
    }

    /**
     * Exposição do quadro [time]. A imagem pode chegar um instante antes deste dado; nesse caso espera
     * até [waitMs], porque desenhar com a exposição errada faria a tela piscar. Sem o dado, usa a do
     * último quadro concluído.
     */
    fun get(time: Long, waitMs: Long): Double = synchronized(lock) {
        var i = find(time)
        // Se neste aparelho os horários nunca casam, não adianta esperar.
        if (i < 0 && hopeless < 25) {
            val end = SystemClock.elapsedRealtime() + waitMs
            while (i < 0) {
                val left = end - SystemClock.elapsedRealtime()
                if (left <= 0) break
                lock.wait(left)
                i = find(time)
            }
        }
        if (i >= 0) {
            hits++
            hopeless = 0
            values[i]
        } else {
            misses++
            hopeless++
            last
        }
    }

    fun clear() = synchronized(lock) {
        times.fill(0)
        last = 0.0
        hopeless = 0
    }

    private fun find(time: Long): Int {
        for (i in times.indices) if (times[i] == time) return i
        return -1
    }
}

/**
 * Prévia desenhada pela placa de vídeo.
 *
 * O sensor leva alguns quadros para obedecer a um ajuste. Enquanto isso, a tela já mostra o
 * brilho final: cada quadro é multiplicado pela razão entre a exposição pedida e a que ele tem.
 * Assim o controle responde na hora, e quando o sensor chega ao valor a razão volta a 1.
 *
 * Também desenha a zebra (áreas estouradas) e o realce de foco, e mede o histograma.
 */
class PreviewView(context: Context) : GLSurfaceView(context), GLSurfaceView.Renderer {

    class Analysis(val red: IntArray, val green: IntArray, val blue: IntArray, val mean: Float)

    val track = ExposureTrack()

    /** Exposição desejada; 0 = automática (sem simulação). */
    @Volatile var target = 0.0
        private set
    @Volatile private var targetAt = 0L

    /** Tempo, em ms, entre o último ajuste e o primeiro quadro na tela com o brilho novo. */
    @Volatile var screenDelayMs = -1L
        private set
    @Volatile var zebra = false
    @Volatile var peaking = false
    @Volatile var lastMean = 0f
        private set
    @Volatile var lastGain = 1f
        private set
    @Volatile var framesDrawn = 0L
        private set

    /** Tempo médio, em ms, para desenhar um quadro e para o ciclo completo da tela. */
    @Volatile var drawMs = 0f
        private set
    @Volatile var cycleMs = 0f
        private set
    private var lastDrawAt = 0L

    /** Autoteste: guarda o brilho de todos os quadros, para achar piscadas. */
    @Volatile var trace: ArrayList<Float>? = null

    var onTexture: ((SurfaceTexture) -> Unit)? = null
    var onAnalysis: ((Analysis) -> Unit)? = null

    private val main = Handler(Looper.getMainLooper())
    private val pending = AtomicInteger(0)
    private var texture: SurfaceTexture? = null
    private var textureId = 0
    private val matrix = FloatArray(16)
    private var screen: Program? = null
    private var plain: Program? = null
    private var fbo = 0
    private var fboTexture = 0
    private var lastProbe = 0L
    private var viewW = 1
    private var viewH = 1
    private var bufferW = 1440f
    private var bufferH = 1080f
    private val pixels: ByteBuffer = ByteBuffer.allocateDirect(PW * PH * 4).order(ByteOrder.nativeOrder())
    private val copy = ByteArray(PW * PH * 4)
    private val quad: FloatBuffer = ByteBuffer.allocateDirect(8 * 4).order(ByteOrder.nativeOrder())
        .asFloatBuffer().apply { put(floatArrayOf(-1f, -1f, 1f, -1f, -1f, 1f, 1f, 1f)); position(0) }

    init {
        setEGLContextClientVersion(2)
        setEGLConfigChooser(8, 8, 8, 0, 0, 0)
        preserveEGLContextOnPause = true
        setRenderer(this)
        renderMode = RENDERMODE_WHEN_DIRTY
    }

    fun setTarget(exposure: Double) {
        if (exposure == target) return
        targetAt = SystemClock.elapsedRealtimeNanos()
        target = exposure
        requestRender()
    }

    fun setBufferSize(w: Int, h: Int) {
        bufferW = w.toFloat()
        bufferH = h.toFloat()
    }

    // ------------------------------------------------------------------ GL

    override fun onSurfaceCreated(gl: GL10?, config: EGLConfig?) {
        screen = Program(VERTEX, FRAGMENT)
        plain = Program(VERTEX, FRAGMENT_PLAIN)
        val ids = IntArray(2)
        GLES20.glGenTextures(2, ids, 0)
        textureId = ids[0]
        fboTexture = ids[1]
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textureId)
        for ((k, v) in listOf(
            GLES20.GL_TEXTURE_MIN_FILTER to GLES20.GL_LINEAR, GLES20.GL_TEXTURE_MAG_FILTER to GLES20.GL_LINEAR,
            GLES20.GL_TEXTURE_WRAP_S to GLES20.GL_CLAMP_TO_EDGE, GLES20.GL_TEXTURE_WRAP_T to GLES20.GL_CLAMP_TO_EDGE
        )) GLES20.glTexParameteri(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, k, v)

        GLES20.glBindTexture(GLES20.GL_TEXTURE_2D, fboTexture)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MIN_FILTER, GLES20.GL_NEAREST)
        GLES20.glTexParameteri(GLES20.GL_TEXTURE_2D, GLES20.GL_TEXTURE_MAG_FILTER, GLES20.GL_NEAREST)
        GLES20.glTexImage2D(
            GLES20.GL_TEXTURE_2D, 0, GLES20.GL_RGBA, PW, PH, 0, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, null
        )
        val f = IntArray(1)
        GLES20.glGenFramebuffers(1, f, 0)
        fbo = f[0]
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fbo)
        GLES20.glFramebufferTexture2D(
            GLES20.GL_FRAMEBUFFER, GLES20.GL_COLOR_ATTACHMENT0, GLES20.GL_TEXTURE_2D, fboTexture, 0
        )
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)

        texture?.release()
        pending.set(0)
        val st = SurfaceTexture(textureId)
        // Sem Handler próprio o aviso viria pela thread principal; ocupada, ela atrasaria a prévia.
        st.setOnFrameAvailableListener({
            pending.incrementAndGet()
            requestRender()
        }, notifier)
        texture = st
        main.post { onTexture?.invoke(st) }
    }

    private val notifierThread = android.os.HandlerThread("quadros").apply { start() }
    private val notifier: Handler by lazy { Handler(notifierThread.looper) }

    override fun onSurfaceChanged(gl: GL10?, width: Int, height: Int) {
        viewW = width
        viewH = height
    }

    override fun onDrawFrame(gl: GL10?) {
        val st = texture ?: return
        val began = SystemClock.elapsedRealtimeNanos()
        // Consome todos os quadros que chegaram: se sobrasse um na fila, a imagem ficaria atrasada para sempre.
        val n = pending.getAndSet(0)
        try {
            repeat(n) { st.updateTexImage() }
        } catch (e: RuntimeException) {
            Diary.log("quadro perdido: ${e.message}")
        }
        GLES20.glClearColor(0f, 0f, 0f, 1f)
        if (framesDrawn == 0L && n == 0) {
            GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
            return
        }
        st.getTransformMatrix(matrix)

        val wanted = target
        val changedAt = targetAt
        val have = if (wanted > 0) track.get(st.timestamp, 40) else 0.0
        val gain = if (wanted > 0 && have > 0) (wanted / have).coerceIn(1.0 / 512, 512.0) else 1.0
        lastGain = gain.toFloat()
        val k = gain.pow(1 / 2.2).toFloat()

        val now = SystemClock.elapsedRealtime()
        if (now - lastProbe > 90 || trace != null) {
            lastProbe = now
            measure(k)
        }

        GLES20.glViewport(0, 0, viewW, viewH)
        GLES20.glClear(GLES20.GL_COLOR_BUFFER_BIT)
        val full = screen
        if ((zebra || peaking) && full != null) {
            GLES20.glUseProgram(full.id)
            GLES20.glUniform1f(full.uniform("zebra"), if (zebra) 1f else 0f)
            GLES20.glUniform1f(full.uniform("peak"), if (peaking) 1f else 0f)
            GLES20.glUniform2f(full.uniform("px"), 1f / bufferW, 1f / bufferH)
            GLES20.glUniform1f(full.uniform("fase"), (now % 1000) / 1000f)
            GLES20.glUniform1f(full.uniform("faixa"), viewW / 40f)
            draw(full, k)
        } else draw(plain, k)
        framesDrawn++
        val end = SystemClock.elapsedRealtimeNanos()
        if (changedAt != 0L && changedAt == targetAt) {
            screenDelayMs = (end - changedAt) / 1_000_000
            targetAt = 0L
        }
        drawMs += ((end - began) / 1e6f - drawMs) * 0.1f
        if (lastDrawAt > 0 && end - lastDrawAt < 1_000_000_000L) cycleMs += ((end - lastDrawAt) / 1e6f - cycleMs) * 0.1f
        lastDrawAt = end
    }

    private fun draw(p: Program?, k: Float) {
        if (p == null) return
        GLES20.glUseProgram(p.id)
        GLES20.glActiveTexture(GLES20.GL_TEXTURE0)
        GLES20.glBindTexture(GLES11Ext.GL_TEXTURE_EXTERNAL_OES, textureId)
        GLES20.glUniform1i(p.uniform("t"), 0)
        GLES20.glUniform1f(p.uniform("k"), k)
        GLES20.glUniformMatrix4fv(p.uniform("m"), 1, false, matrix, 0)
        GLES20.glEnableVertexAttribArray(p.position)
        GLES20.glVertexAttribPointer(p.position, 2, GLES20.GL_FLOAT, false, 8, quad)
        GLES20.glDrawArrays(GLES20.GL_TRIANGLE_STRIP, 0, 4)
        GLES20.glDisableVertexAttribArray(p.position)
    }

    /** Desenha uma cópia pequena e conta os tons dela: histograma sem pedir outra saída à câmera. */
    private fun measure(k: Float) {
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, fbo)
        GLES20.glViewport(0, 0, PW, PH)
        draw(plain, k)
        pixels.position(0)
        GLES20.glReadPixels(0, 0, PW, PH, GLES20.GL_RGBA, GLES20.GL_UNSIGNED_BYTE, pixels)
        GLES20.glBindFramebuffer(GLES20.GL_FRAMEBUFFER, 0)
        pixels.position(0)
        pixels.get(copy)
        val r = IntArray(64)
        val g = IntArray(64)
        val b = IntArray(64)
        var sum = 0L
        var i = 0
        while (i < copy.size) {
            val cr = copy[i].toInt() and 0xFF
            val cg = copy[i + 1].toInt() and 0xFF
            val cb = copy[i + 2].toInt() and 0xFF
            r[cr shr 2]++
            g[cg shr 2]++
            b[cb shr 2]++
            sum += cr * 54 + cg * 183 + cb * 19
            i += 4
        }
        val mean = sum / 256f / (PW * PH) / 255f
        lastMean = mean
        trace?.let { synchronized(it) { it.add(mean) } }
        val result = Analysis(r, g, b, mean)
        main.post { onAnalysis?.invoke(result) }
    }

    /** Programa da placa de vídeo, com os endereços dos parâmetros guardados. */
    private class Program(vs: String, fs: String) {
        val id = build(vs, fs)
        val position = GLES20.glGetAttribLocation(id, "pos")
        private val places = HashMap<String, Int>()
        fun uniform(name: String): Int = places.getOrPut(name) { GLES20.glGetUniformLocation(id, name) }
    }

    private companion object {
        const val PW = 96
        const val PH = 128

        fun build(vs: String, fs: String): Int {
            val p = GLES20.glCreateProgram()
            for ((type, code) in listOf(GLES20.GL_VERTEX_SHADER to vs, GLES20.GL_FRAGMENT_SHADER to fs)) {
                val s = GLES20.glCreateShader(type)
                GLES20.glShaderSource(s, code)
                GLES20.glCompileShader(s)
                val ok = IntArray(1)
                GLES20.glGetShaderiv(s, GLES20.GL_COMPILE_STATUS, ok, 0)
                if (ok[0] == 0) Diary.log("shader: ${GLES20.glGetShaderInfoLog(s)}")
                GLES20.glAttachShader(p, s)
            }
            GLES20.glLinkProgram(p)
            return p
        }

        const val VERTEX = """
            attribute vec2 pos;
            uniform mat4 m;
            varying highp vec2 v;
            void main() {
                gl_Position = vec4(pos, 0.0, 1.0);
                v = (m * vec4(pos * 0.5 + 0.5, 0.0, 1.0)).xy;
            }
        """

        /**
         * Brilho simulado. Ao escurecer, um ponto estourado não tem valor conhecido: em vez de virar
         * cinza, fica no meio do caminho até o sensor mostrar o que há ali.
         */
        const val EXPOSE = """
            vec3 expor(vec3 c) {
                float alto = k < 1.0 ? smoothstep(0.93, 1.0, max(c.r, max(c.g, c.b))) : 0.0;
                return min(c * mix(k, 0.4 * k + 0.6, alto), 1.0);
            }
        """

        const val FRAGMENT_PLAIN = """
            #extension GL_OES_EGL_image_external : require
            precision mediump float;
            varying highp vec2 v;
            uniform samplerExternalOES t;
            uniform float k;
            $EXPOSE
            void main() { gl_FragColor = vec4(expor(texture2D(t, v).rgb), 1.0); }
        """

        const val FRAGMENT = """
            #extension GL_OES_EGL_image_external : require
            precision highp float;
            varying highp vec2 v;
            uniform samplerExternalOES t;
            uniform float k;
            uniform float zebra;
            uniform float peak;
            uniform float fase;
            uniform float faixa;
            uniform vec2 px;
            $EXPOSE
            float luz(vec3 c) { return dot(c, vec3(0.299, 0.587, 0.114)); }
            float viz(float x, float y) { return luz(texture2D(t, v + vec2(x, y) * px).rgb); }
            void main() {
                vec3 c = expor(texture2D(t, v).rgb);
                if (peak > 0.5) {
                    float gx = viz(1.0, 0.0) - viz(-1.0, 0.0);
                    float gy = viz(0.0, 1.0) - viz(0.0, -1.0);
                    float e = smoothstep(0.10, 0.22, (abs(gx) + abs(gy)) * min(k, 3.0));
                    c = mix(c, vec3(1.0, 0.25, 0.1), e);
                }
                if (zebra > 0.5 && max(c.r, max(c.g, c.b)) > 0.985) {
                    float s = fract((gl_FragCoord.x + gl_FragCoord.y) / faixa + fase);
                    if (s < 0.5) c = vec3(0.05);
                }
                gl_FragColor = vec4(c, 1.0);
            }
        """
    }
}

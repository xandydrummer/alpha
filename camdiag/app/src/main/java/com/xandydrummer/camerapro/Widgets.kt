package com.xandydrummer.camerapro

import android.animation.ValueAnimator
import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapShader
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Matrix
import android.graphics.Paint
import android.graphics.Path
import android.graphics.RectF
import android.graphics.Shader
import android.graphics.Typeface
import android.os.SystemClock
import android.view.HapticFeedbackConstants
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.ViewGroup
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt
import kotlin.math.sin

object Look {
    const val ACCENT = 0xFFFFB300.toInt()
    const val TEXT = Color.WHITE
    const val SOFT = 0xFFB5B5B5.toInt()
    const val PANEL = 0xFF121212.toInt()
    const val CHIP = 0xFF262626.toInt()
    const val GOOD = 0xFF7BD88F.toInt()
    const val BAD = 0xFFFF6B5E.toInt()
}

private fun View.dp(v: Float): Float = v * resources.displayMetrics.density

/** Régua deslizante: o valor escolhido fica sob a marca central e muda enquanto o dedo anda. */
class RulerView(context: Context) : View(context) {

    var onStep: ((Int) -> Unit)? = null

    private var labels: List<String> = emptyList()
    private var strong: BooleanArray = BooleanArray(0)
    private var index = 0
    private var pos = 0f
    private var step = dp(15f)
    private var downX = 0f
    private var lastX = 0f
    private var moved = false
    private var settle: ValueAnimator? = null
    private val slop = ViewConfiguration.get(context).scaledTouchSlop
    private val tick = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeWidth = dp(1.5f); strokeCap = Paint.Cap.ROUND }
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply { textSize = dp(11f); textAlign = Paint.Align.CENTER }
    private val mark = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Look.ACCENT; strokeWidth = dp(2.5f); strokeCap = Paint.Cap.ROUND
    }

    /** [major] diz quais posições levam rótulo. */
    fun setItems(items: List<String>, spacing: Float, selected: Int, major: (Int) -> Boolean) {
        settle?.cancel()
        labels = items
        strong = BooleanArray(items.size) { major(it) }
        step = dp(spacing)
        index = selected.coerceIn(0, max(0, items.size - 1))
        pos = index.toFloat()
        invalidate()
    }

    /** Move a régua sem avisar (o valor mudou por outro caminho). */
    fun select(i: Int) {
        if (i == index || moved) return
        index = i.coerceIn(0, max(0, labels.size - 1))
        glide(index.toFloat())
    }

    private fun glide(to: Float) {
        settle?.cancel()
        settle = ValueAnimator.ofFloat(pos, to).apply {
            duration = 140
            addUpdateListener { pos = it.animatedValue as Float; invalidate() }
            start()
        }
    }

    private fun choose(i: Int) {
        val n = i.coerceIn(0, labels.size - 1)
        if (n == index) return
        index = n
        performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK)
        onStep?.invoke(n)
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        if (labels.isEmpty() || !isEnabled) return false
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN -> {
                settle?.cancel()
                downX = e.x
                lastX = e.x
                moved = false
                parent?.requestDisallowInterceptTouchEvent(true)
            }
            MotionEvent.ACTION_MOVE -> {
                if (!moved && abs(e.x - downX) > slop) {
                    moved = true
                    lastX = e.x
                }
                if (moved) {
                    pos = (pos - (e.x - lastX) / step).coerceIn(-0.4f, labels.size - 0.6f)
                    lastX = e.x
                    choose(pos.roundToInt())
                    invalidate()
                }
            }
            MotionEvent.ACTION_UP -> {
                // Toque simples: vai para o valor tocado.
                if (!moved) choose((pos + (e.x - width / 2f) / step).roundToInt())
                moved = false
                glide(index.toFloat())
            }
            MotionEvent.ACTION_CANCEL -> {
                moved = false
                glide(index.toFloat())
            }
        }
        return true
    }

    override fun onDraw(canvas: Canvas) {
        val cx = width / 2f
        val base = height - dp(6f)
        val first = max(0, (pos - cx / step).toInt() - 1)
        val last = min(labels.size - 1, (pos + cx / step).toInt() + 1)
        for (i in first..last) {
            val x = cx + (i - pos) * step
            val fade = (1.15f - abs(x - cx) / cx).coerceIn(0f, 1f)
            val on = i == index
            tick.color = if (on) Look.ACCENT else Look.SOFT
            tick.alpha = (255 * fade).toInt()
            canvas.drawLine(x, base - dp(if (strong[i]) 14f else 8f), x, base, tick)
            if (strong[i] && abs(i - pos) > 0.8f || on && labels.size < 12) {
                text.color = if (on) Look.ACCENT else Look.SOFT
                text.alpha = (255 * fade).toInt()
                text.typeface = Typeface.DEFAULT
                canvas.drawText(labels[i], x, base - dp(20f), text)
            }
        }
        canvas.drawLine(cx, base - dp(22f), cx, base, mark)
    }
}

/** Histograma com os três canais de cor; o triângulo acende quando há áreas estouradas. */
class HistogramView(context: Context) : View(context) {
    private var data: PreviewView.Analysis? = null
    private val back = Paint().apply { color = 0xC0000000.toInt() }
    private val paints = listOf(0xB0FF5252.toInt(), 0xB04CD964.toInt(), 0xB0448AFF.toInt())
        .map { c -> Paint(Paint.ANTI_ALIAS_FLAG).apply { color = c; style = Paint.Style.FILL } }
    private val alarm = Paint(Paint.ANTI_ALIAS_FLAG)
    private val path = Path()
    private val box = RectF()

    fun show(a: PreviewView.Analysis) {
        data = a
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        box.set(0f, 0f, w, h)
        canvas.drawRoundRect(box, dp(6f), dp(6f), back)
        val a = data ?: return
        val channels = listOf(a.red, a.green, a.blue)
        // Ignora as pontas ao definir a altura, para um fundo preto não achatar o resto.
        val top = channels.maxOf { c -> (1 until c.size - 1).maxOf { c[it] } }.coerceAtLeast(40)
        val scale = ln(top + 1f)
        for ((i, c) in channels.withIndex()) {
            path.rewind()
            path.moveTo(0f, h)
            for (x in c.indices) {
                val v = (ln(c[x] + 1f) / scale).coerceAtMost(1f)
                path.lineTo(x * w / (c.size - 1), h - v * (h - dp(4f)))
            }
            path.lineTo(w, h)
            path.close()
            canvas.drawPath(path, paints[i])
        }
        val total = a.green.sum().coerceAtLeast(1)
        if (channels.any { it.last() * 100 > total }) {
            alarm.color = Look.BAD
            path.rewind()
            path.moveTo(w - dp(10f), dp(4f))
            path.lineTo(w - dp(4f), dp(4f))
            path.lineTo(w - dp(4f), dp(10f))
            path.close()
            canvas.drawPath(path, alarm)
        }
    }
}

/** Desenhos sobre a prévia: grade, nível, foco, contagem do temporizador e piscada do disparo. */
class OverlayView(context: Context) : View(context) {
    var grid = false
        set(v) { field = v; invalidate() }
    var level = false
        set(v) { field = v; invalidate() }

    /** Inclinação do horizonte na tela, em graus (sentido horário). */
    private var tilt = 0f
    var count = 0
        set(v) { field = v; invalidate() }

    private var focusX = 0f
    private var focusY = 0f
    private var focusState = 0
    private var focusUntil = 0L
    private var blinkUntil = 0L
    private val line = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val big = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.WHITE; textAlign = Paint.Align.CENTER; textSize = dp(96f)
        typeface = Typeface.create("sans-serif-light", Typeface.NORMAL); setShadowLayer(dp(6f), 0f, 0f, 0x99000000.toInt())
    }

    fun setTilt(degrees: Float) {
        if (!level || abs(degrees - tilt) < 0.15f) return
        tilt = degrees
        invalidate()
    }

    fun focusAt(x: Float, y: Float) {
        focusX = x
        focusY = y
        focusState = 0
        focusUntil = SystemClock.uptimeMillis() + 6000
        invalidate()
    }

    fun focusResult(state: Int) {
        focusState = state
        focusUntil = SystemClock.uptimeMillis() + if (state > 0) 4000 else 1500
        invalidate()
    }

    fun blink() {
        blinkUntil = SystemClock.uptimeMillis() + 90
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        val now = SystemClock.uptimeMillis()
        if (grid) {
            line.color = 0x80FFFFFF.toInt()
            line.strokeWidth = dp(1f)
            for (i in 1..2) {
                canvas.drawLine(w * i / 3, 0f, w * i / 3, h, line)
                canvas.drawLine(0f, h * i / 3, w, h * i / 3, line)
            }
        }
        if (level) {
            val base = (tilt / 90f).roundToInt() * 90f
            val ok = abs(tilt - base) < 0.7f
            line.color = if (ok) Look.GOOD else Look.ACCENT
            line.strokeWidth = dp(2f)
            val r = min(w, h) * 0.22f
            val a = Math.toRadians(tilt.toDouble())
            val dx = (cos(a) * r).toFloat()
            val dy = (sin(a) * r).toFloat()
            canvas.drawLine(w / 2 - dx, h / 2 - dy, w / 2 + dx, h / 2 + dy, line)
            canvas.save()
            canvas.rotate(base, w / 2, h / 2)
            canvas.drawLine(w / 2 - r * 1.35f, h / 2, w / 2 - r * 1.12f, h / 2, line)
            canvas.drawLine(w / 2 + r * 1.12f, h / 2, w / 2 + r * 1.35f, h / 2, line)
            canvas.restore()
        }
        if (now < focusUntil) {
            line.color = when { focusState > 0 -> Look.GOOD; focusState < 0 -> Look.BAD; else -> Look.ACCENT }
            line.strokeWidth = dp(2f)
            canvas.drawCircle(focusX, focusY, dp(34f), line)
            postInvalidateDelayed(focusUntil - now + 10)
        }
        if (count > 0) canvas.drawText(count.toString(), w / 2, h / 2 + dp(34f), big)
        if (now < blinkUntil) {
            canvas.drawColor(0xCC000000.toInt())
            postInvalidateDelayed(blinkUntil - now + 5)
        }
    }
}

/** Botão de disparo, com anel girando enquanto a foto é tirada ou gravada. */
class ShutterView(context: Context) : View(context) {
    var working = false
        set(v) { if (field != v) { field = v; invalidate() } }
    private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; color = Color.WHITE }
    private val fill = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
    private val spin = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        style = Paint.Style.STROKE; color = Look.ACCENT; strokeCap = Paint.Cap.ROUND
    }
    private val box = RectF()

    init {
        isClickable = true
        contentDescription = "Tirar foto"
    }

    override fun drawableStateChanged() {
        super.drawableStateChanged()
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val c = min(width, height) / 2f
        val s = dp(4f)
        ring.strokeWidth = s
        spin.strokeWidth = s
        canvas.drawCircle(width / 2f, height / 2f, c - s / 2, ring)
        canvas.drawCircle(width / 2f, height / 2f, c - s * if (isPressed) 2.8f else 2.1f, fill)
        if (working) {
            box.set(width / 2f - c + s / 2, height / 2f - c + s / 2, width / 2f + c - s / 2, height / 2f + c - s / 2)
            canvas.drawArc(box, (SystemClock.uptimeMillis() % 1000) * 0.36f, 90f, false, spin)
            postInvalidateOnAnimation()
        }
    }
}

/** Miniatura redonda da última foto. */
class ThumbView(context: Context) : View(context) {
    private var picture: Bitmap? = null
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; color = 0x66FFFFFF }
    private val tag = Paint(Paint.ANTI_ALIAS_FLAG).apply { textAlign = Paint.Align.CENTER; typeface = Typeface.DEFAULT_BOLD }
    private val box = RectF()
    private var raw = false

    init {
        isClickable = true
        contentDescription = "Ver fotos"
    }

    fun show(b: Bitmap?, isRaw: Boolean) {
        picture = b
        raw = isRaw
        invalidate()
    }

    override fun onDraw(canvas: Canvas) {
        val r = min(width, height) / 2f
        val b = picture
        if (b != null) {
            val k = 2 * r / min(b.width, b.height)
            paint.shader = BitmapShader(b, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP).apply {
                setLocalMatrix(Matrix().apply {
                    setScale(k, k)
                    postTranslate(width / 2f - b.width * k / 2, height / 2f - b.height * k / 2)
                })
            }
        } else {
            paint.shader = null
            paint.color = Look.CHIP
        }
        canvas.drawCircle(width / 2f, height / 2f, r - dp(1f), paint)
        ring.strokeWidth = dp(1.5f)
        canvas.drawCircle(width / 2f, height / 2f, r - dp(1f), ring)
        if (raw) {
            tag.textSize = dp(9f)
            box.set(width / 2f - dp(14f), height - dp(15f), width / 2f + dp(14f), height - dp(2f))
            tag.color = Look.ACCENT
            canvas.drawRoundRect(box, dp(4f), dp(4f), tag)
            tag.color = Color.BLACK
            canvas.drawText("RAW", width / 2f, height - dp(5f), tag)
        }
    }
}

/** Mantém o conteúdo em 3:4, centralizado, no maior tamanho que couber. */
class PreviewFrame(context: Context) : ViewGroup(context) {
    override fun onMeasure(ws: Int, hs: Int) {
        val w = MeasureSpec.getSize(ws)
        val h = MeasureSpec.getSize(hs)
        var cw = w
        var ch = w * 4 / 3
        if (ch > h) {
            ch = h
            cw = h * 3 / 4
        }
        for (i in 0 until childCount) getChildAt(i).measure(
            MeasureSpec.makeMeasureSpec(cw, MeasureSpec.EXACTLY), MeasureSpec.makeMeasureSpec(ch, MeasureSpec.EXACTLY)
        )
        setMeasuredDimension(w, h)
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        for (i in 0 until childCount) {
            val c = getChildAt(i)
            val x = (r - l - c.measuredWidth) / 2
            val y = (b - t - c.measuredHeight) / 2
            c.layout(x, y, x + c.measuredWidth, y + c.measuredHeight)
        }
    }
}

/** Botão de ícone que pode mostrar um texto curto no lugar do desenho. */
class IconButton(context: Context, icon: Int, label: String) : View(context) {
    private val drawing = context.getDrawable(icon)!!.mutate()
    private val text = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER; textSize = dp(15f); typeface = Typeface.DEFAULT_BOLD; color = Look.ACCENT
    }
    var on = false
        set(v) { field = v; invalidate() }
    var badge: String? = null
        set(v) { field = v; invalidate() }

    init {
        isClickable = true
        contentDescription = label
        tooltipText = label
        val v = android.util.TypedValue()
        context.theme.resolveAttribute(android.R.attr.selectableItemBackgroundBorderless, v, true)
        setBackgroundResource(v.resourceId)
    }

    override fun onDraw(canvas: Canvas) {
        val b = badge
        if (b != null) {
            canvas.drawText(b, width / 2f, height / 2f + dp(5f), text)
            return
        }
        val s = dp(24f).toInt()
        val x = (width - s) / 2
        val y = (height - s) / 2
        drawing.setBounds(x, y, x + s, y + s)
        drawing.setTint(if (!isEnabled) 0x55FFFFFF else if (on) Look.ACCENT else Color.WHITE)
        drawing.draw(canvas)
    }
}

package com.xandydrummer.camerapro

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.Matrix
import android.media.ExifInterface
import android.os.Build
import android.os.Bundle
import android.util.Size
import android.view.GestureDetector
import android.view.Gravity
import android.view.MotionEvent
import android.view.ScaleGestureDetector
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import java.util.Locale
import java.util.concurrent.Executors
import kotlin.math.abs
import kotlin.math.max
import kotlin.math.min

/**
 * Mostra as fotos do app, inclusive os RAW: muitas galerias escondem arquivos DNG,
 * e sem isto pareceria que a foto não foi salva. Arraste para trocar, toque duplo para ampliar.
 */
class ViewerActivity : Activity() {

    private var items: List<Saver.Item> = emptyList()
    private var index = 0
    private lateinit var picture: ZoomView
    private lateinit var info: TextView
    private val loader = Executors.newSingleThreadExecutor()
    private var request = 0

    override fun onCreate(state: Bundle?) {
        super.onCreate(state)
        window.statusBarColor = Color.BLACK
        window.navigationBarColor = Color.BLACK
        val d = resources.displayMetrics.density
        fun dp(v: Int) = (v * d).toInt()
        picture = ZoomView(this) { step -> go(index + step) }
        info = TextView(this).apply {
            setTextColor(Look.TEXT)
            textSize = 13f
            gravity = Gravity.CENTER
            setPadding(dp(16), dp(10), dp(16), dp(10))
        }
        fun action(text: String, click: () -> Unit) = TextView(this).apply {
            this.text = text
            textSize = 13f
            maxLines = 1
            gravity = Gravity.CENTER
            setTextColor(Look.TEXT)
            background = android.graphics.drawable.GradientDrawable().apply { setColor(Look.CHIP); cornerRadius = 20 * d }
            setOnClickListener { click() }
        }
        val bar = LinearLayout(this).apply {
            setPadding(dp(8), dp(4), dp(8), dp(20))
            for (b in listOf(
                action("Voltar") { finish() }, action("Compartilhar") { share() },
                action("Abrir em…") { open() }, action("Apagar") { delete() }
            )) addView(b, LinearLayout.LayoutParams(0, dp(42), if (b.text.length > 10) 1.4f else 1f).apply {
                setMargins(dp(3), 0, dp(3), 0)
            })
        }
        setContentView(LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setBackgroundColor(Color.BLACK)
            fitsSystemWindows = true
            addView(FrameLayout(this@ViewerActivity).apply {
                addView(picture, FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT))
            }, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
            addView(info)
            addView(bar)
        })
        items = Saver.listMine(this)
        go(0)
    }

    override fun onDestroy() {
        loader.shutdownNow()
        super.onDestroy()
    }

    private fun current(): Saver.Item? = items.getOrNull(index)

    private fun go(i: Int) {
        if (items.isEmpty()) {
            picture.show(null)
            info.text = "Nenhuma foto ainda"
            return
        }
        index = i.coerceIn(0, items.size - 1)
        val item = items[index]
        val size = String.format(Locale.US, "%.1f MB", item.bytes / 1e6).replace('.', ',')
        val base = "${index + 1} de ${items.size}\n${item.name}\n" +
            (if (item.name.endsWith(".dng")) "RAW (DNG)  " else "JPEG  ") +
            (if (item.width > 0) "${item.width} x ${item.height}  " else "") + size
        info.text = base
        val ticket = ++request
        loader.execute {
            val b = load(this, item, 2400)
            runOnUiThread {
                if (ticket == request && !isDestroyed) {
                    picture.show(b)
                    if (b == null) info.text = "$base\nArquivo salvo. Abra em um editor de RAW para ver."
                }
            }
        }
    }

    private fun share() {
        val i = current() ?: return
        startActivity(Intent.createChooser(Intent(Intent.ACTION_SEND).apply {
            type = i.mime
            putExtra(Intent.EXTRA_STREAM, i.uri)
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }, "Compartilhar"))
    }

    private fun open() {
        val i = current() ?: return
        try {
            startActivity(Intent.createChooser(Intent(Intent.ACTION_VIEW).apply {
                setDataAndType(i.uri, i.mime)
                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }, "Abrir em"))
        } catch (e: Exception) {
            info.text = "Nenhum app instalado abre este arquivo."
        }
    }

    private fun delete() {
        val i = current() ?: return
        android.app.AlertDialog.Builder(this).setMessage("Apagar ${i.name}?")
            .setNegativeButton("Cancelar", null)
            .setPositiveButton("Apagar") { _, _ ->
                try {
                    contentResolver.delete(i.uri, null, null)
                } catch (e: Exception) {
                    Diary.log("apagar: $e")
                }
                items = Saver.listMine(this)
                go(min(index, max(0, items.size - 1)))
            }.show()
    }

    companion object {
        /** Abre a foto reduzida para caber em [target] pixels; RAW usa a revelação do próprio Android. */
        fun load(context: Context, item: Saver.Item, target: Int): Bitmap? = try {
            val r = context.contentResolver
            val turn = r.openInputStream(item.uri)?.use {
                when (ExifInterface(it).getAttributeInt(ExifInterface.TAG_ORIENTATION, 1)) { 6 -> 90; 3 -> 180; 8 -> 270; else -> 0 }
            } ?: 0
            if (item.name.endsWith(".dng") && Build.VERSION.SDK_INT >= 28) {
                val b = android.graphics.ImageDecoder.decodeBitmap(android.graphics.ImageDecoder.createSource(r, item.uri)) { d, i, _ ->
                    d.allocator = android.graphics.ImageDecoder.ALLOCATOR_SOFTWARE
                    val n = max(i.size.width, i.size.height) / target
                    if (n > 1) d.setTargetSampleSize(n)
                }
                // O Android abre o RAW deitado; só gira se ele ainda não veio em pé.
                val lying = b.width > b.height
                if ((turn == 90 || turn == 270) && !lying) b else Saver.upright(b, turn)
            } else {
                val o = BitmapFactory.Options().apply { inJustDecodeBounds = true }
                r.openInputStream(item.uri)?.use { BitmapFactory.decodeStream(it, null, o) }
                val s = BitmapFactory.Options().apply { inSampleSize = Saver.sample(Size(o.outWidth, o.outHeight), target) }
                val b = r.openInputStream(item.uri)?.use { BitmapFactory.decodeStream(it, null, s) }
                b?.let { Saver.upright(it, turn) }
            }
        } catch (t: Throwable) {
            Diary.log("abrir ${item.name}: $t")
            null
        }
    }
}

/** Imagem com zoom por pinça ou toque duplo; sem zoom, arrastar para o lado troca a foto. */
class ZoomView(context: Context, private val turnPage: (Int) -> Unit) : ImageView(context) {
    private val m = Matrix()
    private var fit = 1f
    private var zoom = 1f
    private var x = 0f
    private var y = 0f
    private var bmpW = 0
    private var bmpH = 0

    private val scaler = ScaleGestureDetector(context, object : ScaleGestureDetector.SimpleOnScaleGestureListener() {
        override fun onScale(d: ScaleGestureDetector): Boolean {
            zoomTo(zoom * d.scaleFactor, d.focusX, d.focusY)
            return true
        }
    })
    private val taps = GestureDetector(context, object : GestureDetector.SimpleOnGestureListener() {
        override fun onDown(e: MotionEvent) = true

        override fun onDoubleTap(e: MotionEvent): Boolean {
            zoomTo(if (zoom > 1.2f) 1f else max(3f, 1f / fit), e.x, e.y)
            return true
        }

        override fun onScroll(a: MotionEvent?, b: MotionEvent, dx: Float, dy: Float): Boolean {
            if (zoom > 1.01f) {
                x -= dx
                y -= dy
                place()
            }
            return true
        }

        override fun onFling(a: MotionEvent?, b: MotionEvent, vx: Float, vy: Float): Boolean {
            if (zoom <= 1.01f && abs(vx) > abs(vy) && abs(vx) > 600) turnPage(if (vx < 0) 1 else -1)
            return true
        }
    })

    init {
        scaleType = ScaleType.MATRIX
    }

    fun show(b: Bitmap?) {
        setImageBitmap(b)
        bmpW = b?.width ?: 0
        bmpH = b?.height ?: 0
        reset()
    }

    private fun reset() {
        if (width == 0 || bmpW == 0) return
        fit = min(width / bmpW.toFloat(), height / bmpH.toFloat())
        zoom = 1f
        x = (width - bmpW * fit) / 2
        y = (height - bmpH * fit) / 2
        place()
    }

    private fun zoomTo(z: Float, px: Float, py: Float) {
        val n = z.coerceIn(1f, max(4f, 4f / fit))
        val k = n / zoom
        x = px - (px - x) * k
        y = py - (py - y) * k
        zoom = n
        place()
    }

    private fun place() {
        val w = bmpW * fit * zoom
        val h = bmpH * fit * zoom
        x = if (w <= width) (width - w) / 2 else x.coerceIn(width - w, 0f)
        y = if (h <= height) (height - h) / 2 else y.coerceIn(height - h, 0f)
        m.setScale(fit * zoom, fit * zoom)
        m.postTranslate(x, y)
        imageMatrix = m
        invalidate()
    }

    override fun onSizeChanged(w: Int, h: Int, ow: Int, oh: Int) {
        super.onSizeChanged(w, h, ow, oh)
        reset()
    }

    @Suppress("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        scaler.onTouchEvent(e)
        if (!scaler.isInProgress) taps.onTouchEvent(e)
        return true
    }
}

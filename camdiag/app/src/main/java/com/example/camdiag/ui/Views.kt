package com.example.camdiag.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.view.SurfaceView
import android.view.View
import kotlin.math.ln

/** SurfaceView que mantém a proporção do preview, encaixando na área disponível. */
class AspectSurfaceView(context: Context) : SurfaceView(context) {
    private var ratio = 0.75f // altura / largura

    fun setRatio(width: Int, height: Int) {
        if (width > 0 && height > 0) {
            ratio = height.toFloat() / width
            requestLayout()
        }
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val maxW = View.MeasureSpec.getSize(widthMeasureSpec)
        val maxH = View.MeasureSpec.getSize(heightMeasureSpec)
        var w = maxW
        var h = Math.round(w * ratio)
        if (h > maxH) {
            h = maxH
            w = Math.round(h / ratio)
        }
        setMeasuredDimension(w, h)
    }
}

/** Histograma de luminância (escala logarítmica para mostrar detalhes nas bordas). */
class HistogramView(context: Context) : View(context) {
    private var bins = IntArray(256)
    private val bar = Paint().apply { color = Color.argb(220, 255, 255, 255) }
    private val background = Paint().apply { color = Color.argb(150, 0, 0, 0) }
    private val grid = Paint().apply { color = Color.argb(90, 255, 255, 255); strokeWidth = 1f }

    fun update(newBins: IntArray) {
        bins = newBins.copyOf()
        postInvalidate()
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        val w = width.toFloat()
        val h = height.toFloat()
        canvas.drawRect(0f, 0f, w, h, background)
        val max = (bins.maxOrNull() ?: 1).coerceAtLeast(1)
        val denom = ln(max.toFloat() + 1f)
        val bw = w / 256f
        for (i in 0 until 256) {
            val v = bins[i]
            if (v <= 0) continue
            val barH = ln(v.toFloat() + 1f) / denom * h
            canvas.drawRect(i * bw, h - barH, (i + 1) * bw, h, bar)
        }
        for (q in 1..3) {
            val x = w * q / 4f
            canvas.drawLine(x, 0f, x, h, grid)
        }
    }
}

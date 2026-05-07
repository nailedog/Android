package com.example.esp32_test

import android.content.Context
import android.graphics.*
import android.util.AttributeSet
import android.view.View

class CircularMaskView @JvmOverloads constructor(
    context: Context, attrs: AttributeSet? = null
) : View(context, attrs) {

    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = 0xFFF8F9FA.toInt() // matches screen background
        xfermode = null
    }
    private val path = Path()

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        path.reset()
        // Full rectangle
        path.addRect(0f, 0f, w.toFloat(), h.toFloat(), Path.Direction.CW)
        // Subtract circle from center
        val cx = w / 2f
        val cy = h / 2f
        val radius = minOf(w, h) / 2f - 4f
        path.addCircle(cx, cy, radius, Path.Direction.CCW)
        path.fillType = Path.FillType.EVEN_ODD
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        canvas.drawPath(path, paint)
    }
}

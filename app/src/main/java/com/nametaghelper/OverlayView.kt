package com.nametaghelper

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.view.View

class Shown(val rect: RectF, val conf: Float)

/** Transparent full-screen view that draws a sharp-cornered red rectangle around each name tag. */
class OverlayView(context: Context) : View(context) {
    private val density = resources.displayMetrics.density
    private val paint = Paint().apply {
        color = Color.RED
        style = Paint.Style.STROKE
        strokeWidth = 3.5f * density
        strokeJoin = Paint.Join.MITER   // sharp corners
        strokeMiter = 10f
        isAntiAlias = false
    }
    private val textPaint = Paint().apply {
        color = Color.WHITE
        textSize = 14f * density
        isAntiAlias = true
        setShadowLayer(4f, 0f, 0f, Color.BLACK)
    }

    /** Debug switch: also print the model's confidence number above each box. */
    @Volatile
    var debug = false

    @Volatile
    private var boxes: List<Shown> = emptyList()

    fun setBoxes(b: List<Shown>) {
        boxes = b
        postInvalidateOnAnimation()
    }

    override fun onDraw(canvas: Canvas) {
        for (s in boxes) {
            canvas.drawRect(s.rect, paint)
            if (debug) {
                val y = maxOf(textPaint.textSize, s.rect.top - 4f * density)
                canvas.drawText(String.format("%.2f", s.conf), s.rect.left, y, textPaint)
            }
        }
    }
}

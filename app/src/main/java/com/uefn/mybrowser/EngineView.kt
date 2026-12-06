package com.uefn.mybrowser

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import android.view.View

class EngineView(context: Context) : View(context) {
    private val paint = TextPaint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.rgb(32, 36, 42); textSize = 16f * resources.displayMetrics.scaledDensity }
    private var page: EnginePage? = null
    private var layouts: List<Pair<StaticLayout, Float>> = emptyList()
    private var contentHeight = 0f

    fun show(document: EnginePage) {
        page = document
        requestLayout()
        invalidate()
    }

    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec).coerceAtLeast(1)
        val available = (w - paddingLeft - paddingRight - 40).coerceAtLeast(1)
        var y = 28f
        layouts = (page?.blocks ?: emptyList()).map { block ->
            paint.textSize = (if (block.level in 1..6) (26 - block.level * 2).coerceAtLeast(15) else 16) * resources.displayMetrics.scaledDensity
            paint.isFakeBoldText = block.level in 1..3
            val layout = StaticLayout.Builder.obtain(block.text, 0, block.text.length, paint, available)
                .setAlignment(Layout.Alignment.ALIGN_NORMAL).setIncludePad(false).build()
            val top = y
            y += layout.height + if (block.level in 1..6) 18f else 12f
            layout to top
        }
        contentHeight = y + 24
        setMeasuredDimension(w, resolveSize(contentHeight.toInt(), heightMeasureSpec))
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        canvas.save()
        canvas.translate(paddingLeft + 20f, paddingTop.toFloat())
        layouts.forEach { (layout, top) ->
            canvas.save()
            canvas.translate(0f, top)
            layout.draw(canvas)
            canvas.restore()
        }
        canvas.restore()
    }
}

package com.mytv.player

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.util.AttributeSet
import android.widget.ListView

/**
 * Список с тонкими линиями между строками. Линии не рисуются вплотную к подсвеченной строке
 * (играющий канал, открытая группа) и к строке под фокусом пульта — иначе прямая линия
 * «срезает» скруглённые углы подсветки и видны квадратные края.
 * Сам промежуток между строками даёт прозрачный divider из стиля TvList.
 */
class TvListView(ctx: Context, attrs: AttributeSet?) : ListView(ctx, attrs) {
    private val density = resources.displayMetrics.density
    private val inset = 16 * density
    private val paint = Paint().apply { color = 0x17FFFFFF; style = Paint.Style.FILL }

    override fun dispatchDraw(canvas: Canvas) {
        super.dispatchDraw(canvas)
        val gap = dividerHeight
        if (gap <= 0 || childCount < 2) return
        val focused = if (hasFocus()) selectedView else null
        fun lit(i: Int) = getChildAt(i).let { it.isActivated || it === focused }
        val line = maxOf(1f, density)
        for (i in 0 until childCount - 1) {
            if (lit(i) || lit(i + 1)) continue
            val y = getChildAt(i).bottom + (gap - line) / 2f
            canvas.drawRect(inset, y, width - inset, y + line, paint)
        }
    }
}

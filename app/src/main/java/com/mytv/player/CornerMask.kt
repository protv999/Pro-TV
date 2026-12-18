package com.mytv.player

import android.content.Context
import android.graphics.Canvas
import android.graphics.Path
import android.graphics.RectF
import android.graphics.drawable.Drawable
import android.util.AttributeSet
import android.view.View
import android.view.ViewGroup

/**
 * Скруглённые углы поверх видео. Видео в окошке выводится напрямую на экран (SurfaceView), как во весь экран:
 * только так телевизор сам «склеивает» чересстрочное видео (1080i — например, спортивные каналы),
 * иначе по картинке идут полосы-«гребёнка». Такое видео нельзя обрезать по скруглённым углам,
 * поэтому углы закрываются кусочками фона экрана — того же градиента, что под окошком.
 */
class CornerMask(ctx: Context, attrs: AttributeSet?) : View(ctx, attrs) {
    private val radius = 14 * resources.displayMetrics.density
    private val path = Path().apply { fillType = Path.FillType.EVEN_ODD }
    private val me = IntArray(2)
    private val root = IntArray(2)
    private var bg: Drawable? = null

    init { setWillNotDraw(false) }

    /** Своего размера нет — только размер окошка (иначе окошко растянется на всю высоту). */
    override fun onMeasure(wSpec: Int, hSpec: Int) {
        fun size(spec: Int) = if (MeasureSpec.getMode(spec) == MeasureSpec.EXACTLY) MeasureSpec.getSize(spec) else 0
        setMeasuredDimension(size(wSpec), size(hSpec))
    }

    override fun onSizeChanged(w: Int, h: Int, ow: Int, oh: Int) {
        path.reset()
        path.addRect(0f, 0f, w.toFloat(), h.toFloat(), Path.Direction.CW)
        path.addRoundRect(RectF(0f, 0f, w.toFloat(), h.toFloat()), radius, radius, Path.Direction.CW)
    }

    override fun onDraw(canvas: Canvas) {
        val screen = (rootView.findViewById<ViewGroup>(android.R.id.content))?.getChildAt(0) ?: return
        val d = bg ?: screen.background?.constantState?.newDrawable(resources)?.mutate()?.also { bg = it } ?: return
        getLocationInWindow(me)
        screen.getLocationInWindow(root)
        canvas.save()
        canvas.clipPath(path)
        canvas.translate((root[0] - me[0]).toFloat(), (root[1] - me[1]).toFloat())
        d.setBounds(0, 0, screen.width, screen.height)
        d.draw(canvas)
        canvas.restore()
    }
}

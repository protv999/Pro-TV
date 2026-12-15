package com.mytv.player

import android.content.Context
import android.util.AttributeSet
import android.widget.FrameLayout

/** Рамка 16:9 по ширине — для окна предпросмотра. */
class AspectFrame(ctx: Context, attrs: AttributeSet?) : FrameLayout(ctx, attrs) {
    override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
        val w = MeasureSpec.getSize(widthMeasureSpec)
        val h = w * 9 / 16
        super.onMeasure(
            MeasureSpec.makeMeasureSpec(w, MeasureSpec.EXACTLY),
            MeasureSpec.makeMeasureSpec(h, MeasureSpec.EXACTLY),
        )
    }
}

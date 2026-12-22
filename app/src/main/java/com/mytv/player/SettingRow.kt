package com.mytv.player

import android.content.Context
import android.util.AttributeSet
import android.view.LayoutInflater
import android.widget.LinearLayout
import android.widget.TextView

/** Пункт настроек: название, под ним короткое пояснение, справа — текущее значение. */
class SettingRow @JvmOverloads constructor(ctx: Context, attrs: AttributeSet? = null) : LinearLayout(ctx, attrs) {
    private val valueView: TextView

    init {
        LayoutInflater.from(ctx).inflate(R.layout.setting_row, this, true)
        gravity = android.view.Gravity.CENTER_VERTICAL
        valueView = findViewById(R.id.row_value)
        // телефон вертикально: значение не должно выдавливать название
        if (resources.configuration.screenWidthDp < 600) valueView.maxWidth = (92 * resources.displayMetrics.density).toInt()
        val a = ctx.obtainStyledAttributes(attrs, R.styleable.SettingRow)
        findViewById<TextView>(R.id.row_title).text = a.getText(R.styleable.SettingRow_rowTitle)
        findViewById<TextView>(R.id.row_sub).text = a.getText(R.styleable.SettingRow_rowSub)
        a.recycle()
    }

    var value: CharSequence
        get() = valueView.text
        set(v) {
            val old = valueView.text
            valueView.text = v
            // значение сменили — мягко проявляется
            if (old.isNotEmpty() && old.toString() != v.toString() && isShown) {
                valueView.alpha = 0f
                valueView.animate().alpha(1f).setDuration(260).start()
            }
        }
}

/** Ряд не шире 640dp (на телевизоре — по центру, на телефоне — во всю ширину). */
class MaxWidthRow @JvmOverloads constructor(ctx: Context, attrs: AttributeSet? = null) : LinearLayout(ctx, attrs) {
    override fun onMeasure(w: Int, h: Int) {
        val max = (640 * resources.displayMetrics.density).toInt()
        super.onMeasure(MeasureSpec.makeMeasureSpec(minOf(MeasureSpec.getSize(w), max), MeasureSpec.EXACTLY), h)
    }
}

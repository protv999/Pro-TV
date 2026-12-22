package com.mytv.player

import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.util.AttributeSet
import android.view.KeyEvent
import android.view.View
import android.widget.ListView
import kotlin.math.abs
import kotlin.math.exp

/**
 * Список для пульта с плавным движением.
 *  - Рамка фокуса не прыгает, а перетекает со строки на строку, меняя высоту под строку.
 *  - Список едет под рамкой, выбранная строка держится около середины экрана.
 *  - Текст выбранной строки мягко сдвигается вправо.
 *  - ▲ на первой строке и ▼ на последней никуда не уводят: это края списка.
 * Всё движение «догоняющее»: при удержании кнопки анимация не копится и не отстаёт.
 *
 * Тонкие линии между строками не рисуются вплотную к подсвеченной строке — иначе прямая линия
 * «срезает» скруглённые углы подсветки.
 */
class TvListView(ctx: Context, attrs: AttributeSet?) : ListView(ctx, attrs) {
    private val density = resources.displayMetrics.density
    private val inset = 16 * density
    private val paint = Paint().apply { color = 0x17FFFFFF; style = Paint.Style.FILL }
    @Suppress("DEPRECATION") private val frame = resources.getDrawable(R.drawable.item_focused)

    private var top0 = 0f; private var bottom0 = 0f
    private var shown = false
    /** Список сам подвозит выбранную строку к середине — только после нажатий на пульте. */
    private var follow = false
    private var lastFrame = 0L
    private var scheduled = false
    private var scrollRest = 0f
    /** Строку просили показать посередине, пока список ещё не имел размера. */
    private var center = false
    /** Фокус ушёл в соседнюю колонку — оставить на выбранной строке бледную рамку. */
    var keepFrame = false

    private fun focusedRow(): View? = if (hasFocus() && !isInTouchMode) selectedView else null

    /** Сразу показать строку посередине, без анимации (открыли список, сменили группу). */
    override fun setSelection(position: Int) {
        follow = false; shown = false
        val row = getChildAt(0)?.height ?: 0
        val room = height - listPaddingTop - listPaddingBottom
        if (row > 0 && room > row) { center = false; setSelectionFromTop(position, (room - row) / 2) }
        else { center = true; super.setSelection(position) }
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        val dir = when (keyCode) { KeyEvent.KEYCODE_DPAD_DOWN -> 1; KeyEvent.KEYCODE_DPAD_UP -> -1; else -> 0 }
        if (dir == 0 || count == 0 || isInTouchMode) return super.onKeyDown(keyCode, event)
        val cur = selectedItemPosition
        if (cur == INVALID_POSITION) return super.onKeyDown(keyCode, event)
        val next = cur + dir
        if (next !in 0 until count) return true // край списка
        follow = true
        playSoundEffect(android.view.SoundEffectConstants.getContantForFocusDirection(if (dir > 0) View.FOCUS_DOWN else View.FOCUS_UP))
        val v = getChildAt(next - firstVisiblePosition)
        if (v != null) setSelectionFromTop(next, v.top - listPaddingTop)
        else {
            val c = selectedView
            setSelectionFromTop(next, (if (c == null) 0 else if (dir > 0) c.bottom + dividerHeight else c.top - c.height - dividerHeight) - listPaddingTop)
        }
        kick()
        return true
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) { 
        super.onLayout(changed, l, t, r, b)
        if (center && childCount > 0 && selectedItemPosition != INVALID_POSITION) {
            center = false
            post { if (selectedItemPosition != INVALID_POSITION) setSelection(selectedItemPosition) }
        }
        kick()
    }
    override fun onFocusChanged(gain: Boolean, direction: Int, prev: android.graphics.Rect?) { super.onFocusChanged(gain, direction, prev); shown = false; kick() }

    private fun kick() { if (!scheduled) { scheduled = true; lastFrame = 0L; postOnAnimation(step) } }

    private val step = object : Runnable {
        override fun run() {
            scheduled = false
            val now = System.nanoTime()
            val dt = if (lastFrame == 0L) 16f else ((now - lastFrame) / 1_000_000f).coerceIn(1f, 50f)
            lastFrame = now
            if (frameStep(dt)) { scheduled = true; postOnAnimation(this) }
            invalidate()
        }
    }

    /** Один кадр движения. true — ещё не доехали. */
    private fun frameStep(dt: Float): Boolean {
        val sel = focusedRow()
        var moving = false
        // текст строк: выбранная сдвинута, остальные возвращаются на место
        val k = 1 - exp(-dt / 60f)
        for (i in 0 until childCount) {
            val row = getChildAt(i)
            val text = label(row) ?: continue
            val want = if (row === sel) 8 * density else 0f
            val d = want - text.translationX
            if (abs(d) < 0.5f) text.translationX = want else { text.translationX += d * k; moving = true }
        }
        if (sel == null) { shown = false; return moving }

        // список подъезжает так, чтобы строка была посередине
        if (follow) {
            val d = (sel.top + sel.bottom) / 2f - (listPaddingTop + height - listPaddingBottom) / 2f
            if (abs(d) >= 1.5f && canScrollList(if (d > 0) 1 else -1)) {
                scrollRest += d * (1 - exp(-dt / 85f))
                val px = scrollRest.toInt()
                if (px != 0) { scrollRest -= px; scrollListBy(px) }
                moving = true
            } else scrollRest = 0f
        }

        // рамка догоняет строку
        val row = focusedRow() ?: return moving
        val a = row.top.toFloat(); val b = row.bottom.toFloat()
        if (!shown || !follow) { top0 = a; bottom0 = b; shown = true }
        else {
            val e = 1 - exp(-dt / 48f)
            if (abs(a - top0) < 0.6f && abs(b - bottom0) < 0.6f) { top0 = a; bottom0 = b }
            else { top0 += (a - top0) * e; bottom0 += (b - bottom0) * e; moving = true }
        }
        return moving
    }

    private fun label(row: View): View? = row.findViewById(R.id.name) ?: row.findViewById(R.id.g_name) ?: row.findViewById(R.id.p_title)

    override fun dispatchDraw(canvas: Canvas) {
        super.dispatchDraw(canvas)
        val sel = focusedRow()
        val gap = dividerHeight
        if (gap > 0 && childCount > 1) {
            fun lit(i: Int) = getChildAt(i).let { it.isActivated || it === sel }
            val line = maxOf(1f, density)
            for (i in 0 until childCount - 1) {
                if (lit(i) || lit(i + 1)) continue
                val y = getChildAt(i).bottom + (gap - line) / 2f
                canvas.drawRect(inset, y, width - inset, y + line, paint)
            }
        }
        if (sel != null && shown) {
            frame.setBounds(listPaddingLeft, top0.toInt(), width - listPaddingRight, bottom0.toInt())
            frame.draw(canvas)
        } else if (sel == null && keepFrame && !isInTouchMode) selectedView?.let {
            frame.setBounds(listPaddingLeft, it.top, width - listPaddingRight, it.bottom)
            frame.alpha = 90
            frame.draw(canvas)
            frame.alpha = 255
        }
    }
}
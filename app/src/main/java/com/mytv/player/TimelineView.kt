package com.mytv.player

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.util.AttributeSet
import android.view.MotionEvent
import android.view.View
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/**
 * Шкала времени для перемотки: передача от начала до конца, что уже прошло в эфире,
 * где сейчас смотрим и куда перематываем. Всё — в настоящем времени (мс), как в телепрограмме.
 */
class TimelineView @JvmOverloads constructor(ctx: Context, attrs: AttributeSet? = null) : View(ctx, attrs) {

    var winStart = 0L
    var winEnd = 1L
    /** Сейчас (прямой эфир). Правее — будущее, туда нельзя. */
    var now = 0L
    /** С какого момента есть запись (глубина архива). */
    var availFrom = 0L
    /** Что показывается сейчас. */
    var pos = 0L
    /** Куда перематываем (пока пользователь держит кнопку или тянет пальцем). */
    var target: Long? = null
    /** Подписи по краям (обычно время начала и конца передачи). */
    var showSeconds = false
    /** Фильм, а не эфир: время считаем от начала видео (0:00), без часового пояса. */
    var utc = false
        set(v) {
            if (field == v) return
            field = v
            val tz = if (v) java.util.TimeZone.getTimeZone("UTC") else java.util.TimeZone.getDefault()
            fmt.timeZone = tz; fmtSec.timeZone = tz
            showSeconds = v
        }

    /** Касание: тянем — [done]=false, отпустили — true. */
    var onScrub: ((Long, Boolean) -> Unit)? = null

    private val d = resources.displayMetrics.density
    private val fmt = SimpleDateFormat("HH:mm", Locale.getDefault())
    private val fmtSec = SimpleDateFormat("HH:mm:ss", Locale.getDefault())
    private val track = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x33FFFFFF }
    private val avail = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0x66FFFFFF }
    private val played = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFF3D7BFF.toInt() }
    private val seek = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xCCFF9F2E.toInt() }
    private val live = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFE53935.toInt() }
    private val thumb = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE }
    private val ring = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFFF9F2E.toInt(); style = Paint.Style.STROKE; strokeWidth = 3 * d }
    private val label = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xFFB8C0D8.toInt(); textSize = 13 * d }
    private val bubbleText = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = Color.WHITE; textSize = 15 * d; isFakeBoldText = true; textAlign = Paint.Align.CENTER }
    private val bubble = Paint(Paint.ANTI_ALIAS_FLAG).apply { color = 0xE6101A3A.toInt() }
    private val r = RectF()

    private fun x(t: Long): Float {
        val left = paddingLeft + 10 * d
        val w = width - paddingRight - 10 * d - left
        val span = (winEnd - winStart).coerceAtLeast(1)
        return left + w * ((t - winStart).toFloat() / span).coerceIn(0f, 1f)
    }

    private fun timeAt(px: Float): Long {
        val left = paddingLeft + 10 * d
        val w = width - paddingRight - 10 * d - left
        val f = ((px - left) / w).coerceIn(0f, 1f)
        return winStart + ((winEnd - winStart) * f).toLong()
    }

    override fun onDraw(c: Canvas) {
        val cy = 36 * d
        val h = (if (isFocused) 7 else 5) * d
        val l = x(winStart); val rgt = x(winEnd)
        r.set(l, cy - h / 2, rgt, cy + h / 2); c.drawRoundRect(r, h, h, track)
        val a0 = x(maxOf(winStart, availFrom)); val a1 = x(minOf(winEnd, now))
        if (a1 > a0) { r.set(a0, cy - h / 2, a1, cy + h / 2); c.drawRoundRect(r, h, h, avail) }
        val px = x(pos)
        r.set(l, cy - h / 2, px, cy + h / 2); c.drawRoundRect(r, h, h, played)
        if (!utc && now in winStart..winEnd) { r.set(x(now) - 1.5f * d, cy - 9 * d, x(now) + 1.5f * d, cy + 9 * d); c.drawRoundRect(r, d, d, live) }
        val t = target
        if (t != null) {
            val tx = x(t)
            r.set(minOf(px, tx), cy - h / 2, maxOf(px, tx), cy + h / 2); c.drawRoundRect(r, h, h, seek)
        }
        val thumbX = x(t ?: pos)
        c.drawCircle(thumbX, cy, (if (isFocused) 10 else 8) * d, thumb)
        if (isFocused) c.drawCircle(thumbX, cy, 13 * d, ring)

        // подпись над ползунком: время, а при перемотке — ещё и на сколько
        val shown = t ?: pos
        var text = (if (showSeconds || t != null) fmtSec else fmt).format(Date(shown))
        if (t != null) {
            val diff = (t - pos) / 1000
            text += "  " + (if (diff >= 0) "+" else "−") + dur(kotlin.math.abs(diff))
        }
        val tw = bubbleText.measureText(text) + 20 * d
        val bx = thumbX.coerceIn(tw / 2, width - tw / 2)
        r.set(bx - tw / 2, 0f, bx + tw / 2, 22 * d); c.drawRoundRect(r, 6 * d, 6 * d, bubble)
        c.drawText(text, bx, 16 * d, bubbleText)

        // края шкалы
        label.textAlign = Paint.Align.LEFT
        val edge = if (utc) fmtSec else fmt
        c.drawText(edge.format(Date(winStart)), l, 60 * d, label)
        label.textAlign = Paint.Align.RIGHT
        c.drawText(edge.format(Date(winEnd)), rgt, 60 * d, label)
    }

    private fun dur(sec: Long): String {
        val h = sec / 3600; val m = sec % 3600 / 60; val s = sec % 60
        return if (h > 0) "%d:%02d:%02d".format(h, m, s) else "%d:%02d".format(m, s)
    }

    @SuppressLint("ClickableViewAccessibility")
    override fun onTouchEvent(e: MotionEvent): Boolean {
        when (e.actionMasked) {
            MotionEvent.ACTION_DOWN, MotionEvent.ACTION_MOVE -> {
                parent?.requestDisallowInterceptTouchEvent(true)
                onScrub?.invoke(timeAt(e.x), false); return true
            }
            MotionEvent.ACTION_UP -> { onScrub?.invoke(timeAt(e.x), true); return true }
            MotionEvent.ACTION_CANCEL -> { target = null; invalidate(); return true }
        }
        return super.onTouchEvent(e)
    }
}

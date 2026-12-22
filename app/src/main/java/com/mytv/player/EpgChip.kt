package com.mytv.player

import android.animation.ArgbEvaluator
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PathMeasure
import android.graphics.RectF
import android.util.AttributeSet
import android.view.View
import android.view.animation.LinearInterpolator
import android.view.animation.PathInterpolator
import android.widget.LinearLayout
import android.widget.TextView

/**
 * Значок состояния: дуга крутится, пока идёт загрузка; по окончании замыкается в кольцо,
 * меняет цвет, и внутри рисуется галочка (или восклицательный знак).
 */
class StatusIcon @JvmOverloads constructor(ctx: Context, attrs: AttributeSet? = null) : View(ctx, attrs) {
    private val d = resources.displayMetrics.density
    private val pen = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE; strokeCap = Paint.Cap.ROUND; strokeJoin = Paint.Join.ROUND; strokeWidth = 2.2f * d }
    private val box = RectF()
    private val part = Path()
    private val colors = ArgbEvaluator()

    private var turn = 0f          // поворот дуги, доли оборота
    private var done = 0f          // 0 — крутится, 1 — значок готов
    private var good = true
    private var spin: ValueAnimator? = null
    private var finish: ValueAnimator? = null

    fun startSpin() {
        finish?.cancel(); finish = null
        done = 0f
        if (spin?.isRunning == true) return
        spin = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 1100; repeatCount = ValueAnimator.INFINITE; interpolator = LinearInterpolator()
            addUpdateListener { turn = it.animatedFraction; invalidate() }
            start()
        }
    }

    fun complete(ok: Boolean) {
        good = ok
        finish?.cancel()
        finish = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = 950; interpolator = LinearInterpolator()
            addUpdateListener { done = it.animatedValue as Float; if (done > 0.5f) stopSpin(); invalidate() }
            start()
        }
    }

    private fun stopSpin() { spin?.cancel(); spin = null }

    /** Экран не виден — не тратим силы на анимацию. */
    fun pause() { stopSpin(); if (finish != null) { finish?.end(); finish = null } }

    override fun onDetachedFromWindow() { super.onDetachedFromWindow(); pause() }

    private val ease = PathInterpolator(0.3f, 0f, 0.1f, 1f)

    override fun onDraw(c: Canvas) {
        // сначала кольцо замыкается (первая половина), потом рисуется знак (вторая)
        val ring = ease.getInterpolation((done / 0.5f).coerceIn(0f, 1f))
        val mark = ease.getInterpolation(((done - 0.42f) / 0.45f).coerceIn(0f, 1f))
        // лёгкий «толчок» размера, когда знак готов
        val bump = 1f + 0.12f * Math.sin(Math.PI * ((done - 0.6f) / 0.4f).coerceIn(0f, 1f)).toFloat()
        val w = width.toFloat(); val h = height.toFloat()
        val r = minOf(w, h) / 2 - 3f * d
        c.save()
        c.scale(bump, bump, w / 2, h / 2)
        val to = if (good) 0xFF4CD08A.toInt() else 0xFFFF9F2E.toInt()
        val color = colors.evaluate(ring, 0xFF5B8FFF.toInt(), to) as Int
        box.set(w / 2 - r, h / 2 - r, w / 2 + r, h / 2 + r)
        // след под дугой
        pen.color = color; pen.alpha = 46
        c.drawArc(box, 0f, 360f, false, pen)
        pen.color = color
        // дуга «дышит»: то длиннее, то короче
        val breath = 95f + 70f * Math.sin(2 * Math.PI * turn).toFloat()
        c.drawArc(box, -90f + 360f * turn, breath + (360f - breath) * ring, false, pen)
        if (mark > 0f) {
            if (good) {
                val full = Path().apply { moveTo(w / 2 - r * 0.45f, h / 2 + r * 0.04f); lineTo(w / 2 - r * 0.1f, h / 2 + r * 0.38f); lineTo(w / 2 + r * 0.5f, h / 2 - r * 0.32f) }
                val m = PathMeasure(full, false)
                part.reset(); m.getSegment(0f, m.length * mark, part, true)
                c.drawPath(part, pen)
            } else {
                c.drawLine(w / 2, h / 2 - r * 0.45f, w / 2, h / 2 - r * 0.45f + r * 0.55f * mark, pen)
                if (mark > 0.8f) c.drawPoint(w / 2, h / 2 + r * 0.48f, pen)
            }
        }
        c.restore()
    }
}

/**
 * Мини-уведомление о телепрограмме в шапке: «Загрузка…» с колёсиком → галочка «Загружена» → плавно уходит.
 * Если загрузка закончилась, пока смотрели канал во весь экран, превращение показывается после возвращения.
 */
class EpgChip @JvmOverloads constructor(ctx: Context, attrs: AttributeSet? = null) : LinearLayout(ctx, attrs) {
    private val icon get() = findViewById<StatusIcon>(R.id.chip_icon)
    private val label get() = findViewById<TextView>(R.id.chip_text)
    private val d = resources.displayMetrics.density
    private val ease = PathInterpolator(0.2f, 0f, 0f, 1f)
    private var active = false
    private var spinning = false

    private val finish = Runnable {
        val ok = Epg.fetch != Epg.FAILED
        Epg.fetch = Epg.IDLE // показали — больше не напоминаем
        spinning = false
        icon.complete(ok)
        label.animate().alpha(0f).translationY(-5 * d).setDuration(180).setInterpolator(ease).withEndAction {
            label.setText(if (ok) R.string.chip_ok else R.string.chip_fail)
            label.translationY = 5 * d
            label.animate().alpha(1f).translationY(0f).setDuration(320).setInterpolator(ease).withEndAction(null).start()
        }.start()
        postDelayed(leave, if (ok) 3400 else 6000)
    }

    private val leave = Runnable {
        animate().alpha(0f).translationX(22 * d).setDuration(520).setInterpolator(ease).withEndAction { visibility = GONE; icon.pause() }.start()
    }

    /** Экран показан / состояние загрузки изменилось. */
    fun sync() {
        active = true
        when (Epg.fetch) {
            Epg.RUNNING -> { removeCallbacks(finish); removeCallbacks(leave); spin() }
            Epg.DONE, Epg.FAILED -> {
                removeCallbacks(finish); removeCallbacks(leave)
                spin()
                postDelayed(finish, 900) // колёсико успевают заметить
            }
        }
    }

    private fun spin() {
        if (!spinning) label.setText(R.string.chip_loading)
        label.animate().cancel(); label.alpha = 1f; label.translationY = 0f
        spinning = true
        icon.startSpin()
        val hidden = visibility != View.VISIBLE
        animate().cancel()
        if (hidden) { visibility = View.VISIBLE; alpha = 0f; translationX = -14 * d }
        animate().alpha(1f).translationX(0f).setDuration(380).setInterpolator(ease).withEndAction(null).start()
    }

    /** Экран ушёл: останавливаем анимации. Незаконченное покажем при возвращении. */
    fun pause() {
        if (!active) return
        active = false
        removeCallbacks(finish)
        icon.pause()
        if (!spinning) { // итог уже показали
            removeCallbacks(leave); animate().cancel(); visibility = View.GONE
        }
    }
}

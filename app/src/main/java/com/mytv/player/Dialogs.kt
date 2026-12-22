package com.mytv.player

import android.animation.ObjectAnimator
import android.app.Dialog
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.view.Window
import android.widget.Button
import android.widget.GridLayout
import android.widget.LinearLayout
import android.widget.TextView

/** Окна в стиле плеера: ввод PIN-кода и выбор из списка (вместо системных «серых» окон). */
object Dialogs {

    private fun base(ctx: Context, v: View): Dialog = Dialog(ctx).apply {
        requestWindowFeature(Window.FEATURE_NO_TITLE)
        setContentView(v)
        window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        window?.setDimAmount(0.7f)
    }

    /** Ширина из разметки у окна не действует — задаём сами (на телефоне — почти весь экран). */
    private fun wide(ctx: Context, v: View) {
        val m = ctx.resources.displayMetrics
        v.minimumWidth = minOf((480 * m.density).toInt(), (m.widthPixels * 0.86f).toInt())
    }

    /** Появление окна: лёгкое увеличение из прозрачности. */
    private fun popIn(v: View) {
        v.alpha = 0f; v.scaleX = 0.94f; v.scaleY = 0.94f
        v.animate().alpha(1f).scaleX(1f).scaleY(1f).setDuration(220)
            .setInterpolator(android.view.animation.PathInterpolator(0.2f, 0f, 0f, 1f)).start()
    }

    /**
     * Ввод 4 цифр PIN-кода. [onPin] получает набранный код и возвращает текст ошибки
     * (ячейки «качнутся», код сотрётся) или null — тогда окно закрывается.
     */
    fun pin(ctx: Context, title: String, sub: String, onPin: (String) -> String?): Dialog =
        digits(ctx, R.drawable.ic_lock, title, sub, 4, hide = true) { code, done -> done(onPin(code)) }

    /**
     * Ввод ключа подключения (6 цифр, видны). [onKey] проверяет ключ на сервере и зовёт done:
     * null — принят, окно закрывается; текст — ошибка, можно набрать заново.
     */
    fun key(ctx: Context, onKey: (String, (String?) -> Unit) -> Unit): Dialog =
        digits(ctx, R.drawable.ic_key, ctx.getString(R.string.key_title), ctx.getString(R.string.key_sub), 6, hide = false, onKey)

    private fun digits(ctx: Context, icon: Int, title: String, sub: String, len: Int, hide: Boolean, submit: (String, (String?) -> Unit) -> Unit): Dialog {
        val v = LayoutInflater.from(ctx).inflate(R.layout.dialog_pin, null)
        val dlg = base(ctx, v)
        v.findViewById<android.widget.ImageView>(R.id.pin_icon).setImageResource(icon)
        v.findViewById<TextView>(R.id.pin_title).text = title
        v.findViewById<TextView>(R.id.pin_sub).text = sub
        val err = v.findViewById<TextView>(R.id.pin_err)
        val row = v.findViewById<LinearLayout>(R.id.pin_cells)
        val cells = listOf(R.id.pin_c0, R.id.pin_c1, R.id.pin_c2, R.id.pin_c3, R.id.pin_c4, R.id.pin_c5).take(len).map { v.findViewById<TextView>(it) }
        cells.forEach { it.visibility = View.VISIBLE }
        // шесть ячеек должны уместиться и на телефоне
        if (len > 4) cells.forEach { c -> c.layoutParams = (c.layoutParams as LinearLayout.LayoutParams).apply { val d = ctx.resources.displayMetrics.density; width = (44 * d).toInt(); marginStart = (4 * d).toInt(); marginEnd = marginStart } }
        val code = StringBuilder()
        var busy = false

        fun render() {
            cells.forEachIndexed { i, c -> c.text = if (i >= code.length) "" else if (hide) "●" else code[i].toString(); c.isActivated = i == code.length }
        }
        fun add(d: Char) {
            if (busy || code.length >= len) return
            code.append(d)
            err.text = ""
            render()
            cells[code.length - 1].apply { scaleX = 0.7f; scaleY = 0.7f; animate().scaleX(1f).scaleY(1f).setDuration(160).start() }
            if (code.length == len) {
                busy = true
                v.postDelayed({
                    submit(code.toString()) { e ->
                        row.animate().alpha(1f).setDuration(120).start()
                        if (e == null) { if (dlg.isShowing) runCatching { dlg.dismiss() }; return@submit }
                        err.text = e
                        ObjectAnimator.ofFloat(row, "translationX", 0f, 22f, -22f, 14f, -14f, 6f, 0f).setDuration(380).start()
                        code.setLength(0)
                        render()
                        busy = false
                    }
                    if (busy && !hide && dlg.isShowing) { err.setText(R.string.key_checking); row.animate().alpha(0.5f).setDuration(200).start() }
                }, 180)
            }
        }
        fun del() { if (!busy && code.isNotEmpty()) { code.setLength(code.length - 1); render() } }

        val keys = v.findViewById<GridLayout>(R.id.pin_keys)
        for (i in 0 until keys.childCount) {
            val b = keys.getChildAt(i) as Button
            // узкий телефон: три колонки кнопок должны поместиться
            val room = ctx.resources.configuration.screenWidthDp - 32 - 64 - 24
            if (room < 324) b.layoutParams = b.layoutParams.apply { width = (room / 3f * ctx.resources.displayMetrics.density).toInt() }
            when (b.id) {
                R.id.pin_del -> b.setOnClickListener { del() }
                R.id.pin_cancel -> b.setOnClickListener { dlg.dismiss() }
                else -> { val d = b.text[0]; b.setOnClickListener { add(d) } }
            }
        }
        // цифры и «стереть» с пульта
        dlg.setOnKeyListener { _, key, e ->
            if (e.action != KeyEvent.ACTION_DOWN) return@setOnKeyListener false
            when (key) {
                in KeyEvent.KEYCODE_0..KeyEvent.KEYCODE_9 -> { add('0' + (key - KeyEvent.KEYCODE_0)); true }
                in KeyEvent.KEYCODE_NUMPAD_0..KeyEvent.KEYCODE_NUMPAD_9 -> { add('0' + (key - KeyEvent.KEYCODE_NUMPAD_0)); true }
                KeyEvent.KEYCODE_DEL -> { del(); true }
                else -> false
            }
        }
        render()
        dlg.show()
        popIn(v)
        keys.getChildAt(4).requestFocus() // «5» — в центре, до любой цифры пару нажатий
        return dlg
    }

    /** Выбор одного пункта: плашки как в настройках. [checked] — что выбрано сейчас (отмечено галочкой). */
    fun choice(ctx: Context, title: String, sub: String, items: List<String>, checked: Int = -1, onPick: (Int) -> Unit) {
        val v = LayoutInflater.from(ctx).inflate(R.layout.dialog_choice, null).also { wide(ctx, it) }
        val dlg = base(ctx, v)
        v.findViewById<TextView>(R.id.ch_title).text = title
        v.findViewById<TextView>(R.id.ch_sub).text = sub
        val rows = v.findViewById<LinearLayout>(R.id.ch_rows)
        items.forEachIndexed { i, s ->
            val b = LayoutInflater.from(ctx).inflate(R.layout.item_dialog_row, rows, false) as TextView
            b.text = s
            if (i == checked) { b.setCompoundDrawablesRelativeWithIntrinsicBounds(0, 0, R.drawable.ic_check, 0); b.isActivated = true }
            b.setOnClickListener { dlg.dismiss(); onPick(i) }
            rows.addView(b)
        }
        if (items.size > 5) v.findViewById<View>(R.id.ch_scroll).layoutParams.height = (4.5f * 64 * ctx.resources.displayMetrics.density).toInt()
        dlg.show()
        popIn(v)
        rows.getChildAt(checked.coerceAtLeast(0))?.let { it.post { it.requestFocus() } }
    }

    /** Выбор нескольких пунктов (отмеченные — с замком); «Сохранить» отдаёт выбранное. */
    fun multi(ctx: Context, title: String, sub: String, items: List<String>, selected: Set<String>, onSave: (Set<String>) -> Unit) {
        val v = LayoutInflater.from(ctx).inflate(R.layout.dialog_choice, null).also { wide(ctx, it) }
        val dlg = base(ctx, v)
        v.findViewById<TextView>(R.id.ch_title).text = title
        v.findViewById<TextView>(R.id.ch_sub).text = sub
        val rows = v.findViewById<LinearLayout>(R.id.ch_rows)
        val chosen = selected.toMutableSet()
        fun paint(b: TextView, on: Boolean) {
            b.setCompoundDrawablesRelativeWithIntrinsicBounds(0, 0, if (on) R.drawable.ic_lock else 0, 0)
            b.alpha = if (on) 1f else 0.75f
            b.isActivated = on
        }
        for (s in items) {
            val b = LayoutInflater.from(ctx).inflate(R.layout.item_dialog_row, rows, false) as TextView
            b.text = Playlist.groupName(s)
            paint(b, s in chosen)
            b.setOnClickListener { if (!chosen.remove(s)) chosen += s; paint(b, s in chosen) }
            rows.addView(b)
        }
        // длинный список — прокрутка; видно 4,5 пункта, чтобы было понятно, что ниже есть ещё
        val d = ctx.resources.displayMetrics.density
        if (items.size > 4) v.findViewById<View>(R.id.ch_scroll).layoutParams.height = (4.5f * 64 * d).toInt()
        v.findViewById<View>(R.id.ch_buttons).visibility = View.VISIBLE
        v.findViewById<View>(R.id.ch_ok).setOnClickListener { dlg.dismiss(); onSave(chosen) }
        v.findViewById<View>(R.id.ch_cancel).setOnClickListener { dlg.dismiss() }
        dlg.show()
        popIn(v)
        rows.getChildAt(0)?.requestFocus()
    }

    /** Поиск канала: пока пишут — сразу видно, сколько нашлось. [find] возвращает найденные названия. */
    fun search(ctx: Context, text: String, find: (String) -> List<String>, onGo: (String) -> Unit): Dialog {
        val v = LayoutInflater.from(ctx).inflate(R.layout.dialog_search, null)
        val dlg = base(ctx, v)
        val input = v.findViewById<android.widget.EditText>(R.id.s_input)
        val found = v.findViewById<TextView>(R.id.s_found)
        fun update() {
            val q = input.text.toString().trim()
            val l = if (q.isEmpty()) emptyList() else find(q)
            found.text = when {
                q.isEmpty() -> ""
                l.isEmpty() -> ctx.getString(R.string.search_none)
                else -> ctx.getString(R.string.search_found, l.size, l.take(4).joinToString(", "))
            }
        }
        fun go() {
            val q = input.text.toString().trim()
            if (q.isEmpty() || find(q).isEmpty()) { update(); return }
            dlg.dismiss(); onGo(q)
        }
        input.setText(text); input.setSelection(input.text.length); update()
        input.addTextChangedListener(object : android.text.TextWatcher {
            override fun beforeTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) = Unit
            override fun onTextChanged(s: CharSequence?, a: Int, b: Int, c: Int) = Unit
            override fun afterTextChanged(s: android.text.Editable?) = update()
        })
        input.setOnEditorActionListener { _, _, _ -> go(); true }
        v.findViewById<View>(R.id.s_go).setOnClickListener { go() }
        v.findViewById<View>(R.id.s_cancel).setOnClickListener { dlg.dismiss() }
        // клавиатура открывается сразу; окно вверху, чтобы она его не закрывала
        dlg.window?.setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE)
        dlg.window?.setGravity(android.view.Gravity.TOP or android.view.Gravity.CENTER_HORIZONTAL)
        dlg.window?.attributes = dlg.window?.attributes?.apply { y = (24 * ctx.resources.displayMetrics.density).toInt() }
        dlg.show()
        popIn(v)
        input.requestFocus()
        return dlg
    }

    /** «Проверка связи»: строки отчёта появляются по мере проверки. */
    fun network(act: android.app.Activity, stream: String?) {
        val v = LayoutInflater.from(act).inflate(R.layout.dialog_choice, null).also { wide(act, it) }
        val dlg = base(act, v)
        v.findViewById<TextView>(R.id.ch_title).setText(R.string.m_net)
        val sub = v.findViewById<TextView>(R.id.ch_sub).apply { setText(R.string.net_running) }
        val rows = v.findViewById<LinearLayout>(R.id.ch_rows)
        v.findViewById<View>(R.id.ch_buttons).visibility = View.VISIBLE
        v.findViewById<View>(R.id.ch_cancel).visibility = View.GONE
        val ok = v.findViewById<Button>(R.id.ch_ok)
        ok.setText(R.string.close)
        v.findViewById<View>(R.id.ch_scroll).isFocusable = false // иначе фокус забирает прокрутка, и OK не закрывает окно
        ok.setOnClickListener { dlg.dismiss() }
        dlg.show()
        popIn(v)
        ok.requestFocus()
        val ctx = act.applicationContext
        val d = act.resources.displayMetrics.density
        Thread {
            Net.diagnose(ctx, stream) { good, text ->
                rows.post {
                    rows.addView(TextView(act).apply {
                        this.text = (if (good) "✓  " else "✕  ") + text
                        setTextColor(if (good) 0xFFEEF1F8.toInt() else 0xFFFF9F2E.toInt())
                        textSize = 16f
                        setPadding(0, (5 * d).toInt(), 0, (5 * d).toInt())
                        alpha = 0f; animate().alpha(1f).setDuration(250).start()
                    })
                }
            }
            rows.post { sub.setText(R.string.net_done) }
        }.start()
    }
}
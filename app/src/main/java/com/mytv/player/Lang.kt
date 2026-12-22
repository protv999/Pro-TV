package com.mytv.player

import android.annotation.SuppressLint
import android.app.Activity
import android.app.Application
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.content.res.Resources
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import java.util.Locale

/**
 * Язык приложения. Выбирается при первом запуске, потом меняется в настройках;
 * от языка самой приставки не зависит. Тексты — res/values (русский) и res/values-xx.
 */
@SuppressLint("StaticFieldLeak") // храним только контекст приложения
object Lang {
    val all = listOf(
        "ru" to "Русский", "en" to "English", "uk" to "Українська", "ro" to "Română", "es" to "Español",
        "de" to "Deutsch", "fr" to "Français", "it" to "Italiano", "pl" to "Polski", "tr" to "Türkçe",
    )

    private lateinit var app: Context
    @Volatile private var texts: Context? = null

    fun init(ctx: Context) { app = ctx }

    private fun sp(ctx: Context) = ctx.getSharedPreferences("pro_tv", Context.MODE_PRIVATE)

    /** Выбранный язык или null — ещё не спрашивали. Кто пользовался приложением до появления языков, остаётся на русском. */
    fun chosen(ctx: Context): String? =
        sp(ctx).getString("lang", null)?.let { l -> if (all.any { it.first == l }) l else "en" } // язык убрали из списка (португальский)
            ?: if (sp(ctx).contains("device_id")) "ru" else null

    /** Язык приставки, если он у нас есть, иначе английский. */
    fun system(): String {
        @Suppress("DEPRECATION") val l = Resources.getSystem().configuration.locale?.language
        return all.firstOrNull { it.first == l }?.first ?: "en"
    }

    fun code(ctx: Context) = chosen(ctx) ?: system()
    fun name(ctx: Context) = code(ctx).let { c -> all.first { it.first == c }.second }

    fun set(ctx: Context, code: String) {
        sp(ctx).edit().putString("lang", code).apply()
        texts = null
    }

    /** Контекст с нужным языком — для attachBaseContext всех экранов. */
    fun wrap(base: Context): Context {
        val locale = Locale(code(base))
        Locale.setDefault(locale) // даты и дни недели
        val c = Configuration()
        c.fontScale = 0f // «не менять»: размер шрифта — как в системе
        c.setLocale(locale)
        return base.createConfigurationContext(c)
    }

    /** Текст там, где нет экрана (сеть, разбор плейлиста). */
    fun str(id: Int, vararg args: Any?): String {
        val c = texts ?: wrap(app).also { texts = it }
        return if (args.isEmpty()) c.getString(id) else c.getString(id, *args)
    }

    /** Название приложения, как его показывает сама система (на языке приставки) — для подсказок про настройки Android. */
    fun appLabel(ctx: Context): String = ctx.packageManager.getApplicationLabel(ctx.applicationInfo).toString()
}

class App : Application() {
    override fun attachBaseContext(base: Context) {
        super.attachBaseContext(base)
        Lang.init(this)
    }
}

/** Первый запуск: выбор языка. */
class LanguageActivity : Activity() {
    override fun attachBaseContext(base: Context) = super.attachBaseContext(Lang.wrap(base))

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_language)
        val cols = listOf<LinearLayout>(findViewById(R.id.lang_a), findViewById(R.id.lang_b))
        val d = resources.displayMetrics.density
        val sys = Lang.system()
        val half = (Lang.all.size + 1) / 2
        Lang.all.forEachIndexed { i, (code, name) ->
            val col = cols[i / half]
            val b = LayoutInflater.from(this).inflate(R.layout.item_dialog_row, col, false) as TextView
            b.text = name
            b.setOnClickListener {
                Lang.set(this, code)
                startActivity(Intent(this, MainActivity::class.java))
                finish()
            }
            col.addView(b)
            // пункты мягко появляются друг за другом
            b.alpha = 0f; b.translationY = 14 * d
            b.animate().alpha(1f).translationY(0f).setStartDelay(120L + 45L * (i % half)).setDuration(320)
                .setInterpolator(android.view.animation.PathInterpolator(0.2f, 0f, 0f, 1f)).start()
            if (code == sys) b.post { b.requestFocus() }
        }
        findViewById<View>(R.id.lang_scroll).isFocusable = false
    }
}

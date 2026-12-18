package com.mytv.player

import android.content.Context
import android.os.Build
import android.provider.Settings
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.NetworkInterface
import java.net.URL
import java.net.URLEncoder
import java.security.MessageDigest
import java.security.SecureRandom

/** Связь с сервером Pro-TV: код устройства и адрес плейлиста. Все функции — не в главном потоке. */
object Server {

    data class State(
        val code: String,
        val ready: Boolean,
        val url: String,
        val updated: Long,
        val hidden: List<String>,
        /** Своя ссылка владельца на телепрограмму (EPG), может быть пустой. */
        val epg: String = "",
    )

    private const val PREFS = "pro_tv"

    /**
     * Постоянный номер устройства (32 hex). От него сервер выдаёт один и тот же 6-значный код.
     *
     * 1. Уже сохранён (приложение обновили) — берём его.
     * 2. Иначе вычисляем из «железа», чтобы после переустановки код остался тем же:
     *    - MAC-адрес сетевой карты, если система его отдаёт (многие ТВ-приставки на Android 10 и старше).
     *      Такой номер переживает даже сброс до заводских настроек;
     *    - иначе ANDROID_ID — переживает переустановку приложения (если APK подписан тем же ключом),
     *      но меняется при сбросе до заводских. Тогда в админ-панели есть «Перенести на новый код».
     * 3. Если ничего нет — случайный.
     */
    fun deviceId(ctx: Context): String {
        val sp = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        sp.getString("device_id", null)?.let { return it }
        val id = stableId(ctx) ?: ByteArray(16).also { SecureRandom().nextBytes(it) }.hex()
        sp.edit().putString("device_id", id).apply()
        return id
    }

    private fun stableId(ctx: Context): String? {
        val src = hardwareMac()?.let { "mac:$it" }
            ?: runCatching { Settings.Secure.getString(ctx.contentResolver, Settings.Secure.ANDROID_ID) }.getOrNull()
                // 9774d56d682e549c — известный «одинаковый у всех» ANDROID_ID старых прошивок
                ?.takeIf { it.isNotBlank() && it != "9774d56d682e549c" }?.let { "aid:$it" }
            ?: return null
        val hash = MessageDigest.getInstance("SHA-256").digest("pro-tv:$src".toByteArray())
        return hash.copyOf(16).hex()
    }

    /** Заводской MAC-адрес (проводной, потом Wi-Fi). Случайные и «заглушки» отбрасываем. */
    private fun hardwareMac(): String? {
        for (name in listOf("eth0", "wlan0")) {
            val b = runCatching { NetworkInterface.getByName(name)?.hardwareAddress }.getOrNull()
                ?: runCatching { parseMac(File("/sys/class/net/$name/address").readText()) }.getOrNull()
                ?: continue
            if (b.size != 6 || b.all { it == 0.toByte() }) continue
            if (b[0].toInt() and 0x02 != 0) continue // «локальный» адрес = случайный (02:00:00:00:00:00 и т.п.)
            return b.hex()
        }
        return null
    }

    private fun parseMac(s: String): ByteArray? {
        val parts = s.trim().split(':')
        if (parts.size != 6) return null
        return ByteArray(6) { parts[it].toInt(16).toByte() }
    }

    private fun ByteArray.hex() = joinToString("") { "%02x".format(it) }

    fun savedCode(ctx: Context): String? =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString("code", null)

    private fun saveCode(ctx: Context, code: String) =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString("code", code).apply()

    /**
     * Узнать состояние; если сервер не знает устройство — зарегистрировать и получить код.
     * [watching] — название канала, если сейчас что-то показывается (для статистики в админ-панели).
     */
    fun state(ctx: Context, watching: String? = null): State {
        val id = deviceId(ctx)
        val q = StringBuilder("${BuildConfig.SERVER_URL}/api/state?id=$id")
            .append("&v=").append(enc(BuildConfig.VERSION_NAME))
            .append("&m=").append(enc(Build.MODEL ?: ""))
        if (!watching.isNullOrEmpty()) q.append("&w=1&ch=").append(enc(watching.take(120)))
        val (status, body) = http("GET", q.toString())
        if (status == 404) {
            val (s2, b2) = http("POST", "${BuildConfig.SERVER_URL}/api/register", """{"id":"$id"}""")
            if (s2 != 200) error("сервер ответил $s2")
            val code = JSONObject(b2).getString("code")
            saveCode(ctx, code)
            return State(code, false, "", 0, emptyList())
        }
        if (status != 200) error("сервер ответил $status")
        val j = JSONObject(body)
        val hidden = j.optJSONArray("hidden")?.let { a -> List(a.length()) { a.optString(it) } } ?: emptyList()
        val st = State(j.getString("code"), j.optBoolean("ready"), j.optString("url"), j.optLong("updated"), hidden, j.optString("epg"))
        saveCode(ctx, st.code)
        runCatching { sendViews(ctx) } // история просмотров — не страшно, если не ушла: уйдёт в следующий раз
        return st
    }

    /** Отправить историю просмотров (см. [Watch]). */
    fun sendViews(ctx: Context) {
        val (views, n) = Watch.pending(ctx) ?: return
        val body = JSONObject().put("id", deviceId(ctx)).put("now", System.currentTimeMillis()).put("views", views)
        val (status, _) = http("POST", "${BuildConfig.SERVER_URL}/api/views", body.toString())
        if (status == 200) Watch.sent(ctx, n)
    }

    /** Сохранить скрытые владельцем группы — их убирает Playlist при загрузке. */
    fun saveHidden(ctx: Context, hidden: List<String>) =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString("hidden", JSONArray(hidden).toString()).apply()

    fun hidden(ctx: Context): Set<String> {
        val s = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString("hidden", null) ?: return emptySet()
        return runCatching { JSONArray(s).let { a -> (0 until a.length()).map { a.getString(it) }.toSet() } }.getOrDefault(emptySet())
    }

    /** Скачать плейлист в файл (во временный, затем замена — чтобы не испортить прежний). */
    fun download(url: String, dst: File) {
        val c = open(url)
        try {
            if (c.responseCode !in 200..299) error("плейлист: ответ ${c.responseCode}")
            val tmp = File(dst.path + ".tmp")
            c.inputStream.use { inp -> tmp.outputStream().use { inp.copyTo(it) } }
            if (!tmp.renameTo(dst)) { dst.delete(); tmp.renameTo(dst) }
        } finally {
            c.disconnect()
        }
    }

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")

    fun open(url: String): HttpURLConnection {
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 10_000
        c.readTimeout = 30_000
        c.instanceFollowRedirects = true
        c.setRequestProperty("User-Agent", "Pro-TV/${BuildConfig.VERSION_NAME}")
        return c
    }

    private fun http(method: String, url: String, json: String? = null): Pair<Int, String> {
        val c = open(url)
        try {
            c.requestMethod = method
            if (json != null) {
                c.doOutput = true
                c.setRequestProperty("Content-Type", "application/json")
                c.outputStream.use { it.write(json.toByteArray()) }
            }
            val code = c.responseCode
            val stream = if (code in 200..299) c.inputStream else c.errorStream
            val text = stream?.bufferedReader()?.use { it.readText() } ?: ""
            return code to text
        } finally {
            c.disconnect()
        }
    }
}

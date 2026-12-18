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
        token = token ?: ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString("token", null)
        // tk=1 — эта версия умеет секретный ключ: сервер выдаст его, если ещё не выдал,
        // и не будет присылать ссылку поставщика плейлиста (плейлист отдаёт сам сервер)
        val q = StringBuilder("${BuildConfig.SERVER_URL}/api/state?id=$id&tk=1")
            .append("&v=").append(enc(BuildConfig.VERSION_NAME))
            .append("&vc=").append(BuildConfig.VERSION_CODE)
            .append("&m=").append(enc(Build.MODEL ?: ""))
        if (!watching.isNullOrEmpty()) q.append("&w=1&ch=").append(enc(watching.take(120)))
        val (status, body) = http("GET", q.toString())
        if (status == 404) {
            val (s2, b2) = http("POST", "${BuildConfig.SERVER_URL}/api/register", """{"id":"$id","tk":1}""")
            if (s2 != 200) error(serverError(s2, b2))
            val j = JSONObject(b2)
            j.optString("token").takeIf { it.isNotEmpty() }?.let { saveToken(ctx, it) }
            val code = j.getString("code")
            saveCode(ctx, code)
            return State(code, false, "", 0, emptyList())
        }
        if (status == 403) {
            // Ключ стёрся (приложение переустановили): сервер сообщает код, владелец выдаёт новый ключ в админ-панели
            val e = runCatching { JSONObject(body) }.getOrNull()
            if (e?.optBoolean("needKey") == true) {
                val code = e.optString("code")
                if (code.isNotEmpty()) saveCode(ctx, code)
                throw KeyNeeded(code)
            }
        }
        if (status != 200) error(serverError(status, body))
        val j = JSONObject(body)
        j.optString("token").takeIf { it.isNotEmpty() }?.let { saveToken(ctx, it) }
        val hidden = j.optJSONArray("hidden")?.let { a -> List(a.length()) { a.optString(it) } } ?: emptyList()
        val st = State(j.getString("code"), j.optBoolean("ready"), j.optString("url"), j.optLong("updated"), hidden, j.optString("epg"))
        Updater.available = j.optJSONObject("update")?.let {
            Updater.Info(it.optInt("code"), it.optString("name"), it.optLong("size"), it.optBoolean("force"))
        }
        saveCode(ctx, st.code)
        runCatching { sendViews(ctx) } // история просмотров — не страшно, если не ушла: уйдёт в следующий раз
        return st
    }

    /** Сервер не принял ключ устройства (обычно после переустановки) — нужен новый от владельца. */
    class KeyNeeded(val code: String) : Exception("нужен новый ключ устройства")

    /** Секретный ключ устройства: выдаётся сервером один раз, без него сервер не отдаёт плейлист. */
    @Volatile private var token: String? = null

    private fun saveToken(ctx: Context, t: String) {
        token = t
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString("token", t).apply()
    }

    private fun serverError(status: Int, body: String): String =
        runCatching { JSONObject(body).optString("error") }.getOrNull()?.takeIf { it.isNotEmpty() } ?: "сервер ответил $status"

    /** Скачать файл обновления с нашего сервера. [progress] — проценты. */
    fun downloadApk(ctx: Context, dst: File, progress: (Int) -> Unit) {
        val c = open("${BuildConfig.SERVER_URL}/api/apk?id=${deviceId(ctx)}")
        try {
            if (c.responseCode != 200) error(serverError(c.responseCode, c.errorStream?.bufferedReader()?.use { it.readText() } ?: ""))
            val total = c.contentLength.toLong().takeIf { it > 0 } ?: Updater.available?.size ?: 0L
            var done = 0L; var last = -1
            c.inputStream.use { inp ->
                dst.outputStream().use { out ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        val n = inp.read(buf); if (n < 0) break
                        out.write(buf, 0, n); done += n
                        val pct = if (total > 0) (done * 100 / total).toInt() else 0
                        if (pct != last) { last = pct; progress(pct) }
                    }
                }
            }
            if (total > 0 && done != total) error("файл скачался не полностью")
        } finally {
            c.disconnect()
        }
    }

    /** Отправить историю просмотров (см. [Watch]). */
    fun sendViews(ctx: Context) {
        val (views, n) = Watch.pending(ctx) ?: return
        token = token ?: ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString("token", null)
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
            if (c.responseCode !in 200..299) error("плейлист: " + serverError(c.responseCode, c.errorStream?.bufferedReader()?.use { it.readText() } ?: ""))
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
        // ключ устройства — только нашему серверу, никому больше
        if (url.startsWith(BuildConfig.SERVER_URL)) token?.let { c.setRequestProperty("X-Device-Token", it) }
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

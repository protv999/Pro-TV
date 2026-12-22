package com.mytv.player

import android.content.Context
import android.os.Build
import android.provider.Settings
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.io.IOException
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
        val q = StringBuilder("/api/state?id=$id&tk=1")
            .append("&v=").append(enc(BuildConfig.VERSION_NAME))
            .append("&vc=").append(BuildConfig.VERSION_CODE)
            .append("&m=").append(enc(Build.MODEL ?: ""))
        if (!watching.isNullOrEmpty()) q.append("&w=1&ch=").append(enc(watching.take(120)))
        val (status, body) = http(ctx, q.toString())
        if (status == 404) {
            val (s2, b2) = http(ctx, "/api/register", """{"id":"$id","tk":1}""")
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
            Updater.Info(it.optInt("code"), it.optString("name"), it.optLong("size"), it.optBoolean("force"), it.optString("note"))
        }
        saveCode(ctx, st.code)
        runCatching { sendViews(ctx) } // история просмотров — не страшно, если не ушла: уйдёт в следующий раз
        runCatching { Net.refreshServers(ctx) } // раз в сутки: запасные адреса сервера
        return st
    }

    /**
     * Ввести ключ подключения (6 цифр от владельца). null — принят, плейлист уже закреплён за устройством;
     * иначе — текст, почему не вышло.
     */
    fun redeem(ctx: Context, key: String): String? {
        val sp = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        token = token ?: sp.getString("token", null)
        fun send() = http(ctx, "/api/redeem", JSONObject().put("id", deviceId(ctx)).put("key", key).toString())
        var (status, body) = send()
        if (status == 404) { state(ctx); send().let { status = it.first; body = it.second } } // сервер ещё не знает устройство
        val j = runCatching { JSONObject(body) }.getOrNull()
        if (status == 200 && j != null) {
            j.optString("token").takeIf { it.isNotEmpty() }?.let { saveToken(ctx, it) }
            return null
        }
        return when (j?.optString("reason")) {
            "bad" -> Lang.str(R.string.key_bad)
            "wait" -> Lang.str(R.string.key_wait)
            "later" -> Lang.str(R.string.key_later)
            else -> Lang.str(R.string.key_fail, Lang.str(R.string.e_status, status))
        }
    }

    /** Сервер не принял ключ устройства (обычно после переустановки) — нужна активация владельцем. */
    class KeyNeeded(val code: String) : Exception(Lang.str(R.string.e_key))

    /** Секретный ключ устройства: выдаётся сервером один раз, без него сервер не отдаёт плейлист. */
    @Volatile private var token: String? = null

    private fun saveToken(ctx: Context, t: String) {
        token = t
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString("token", t).apply()
    }

    private fun serverError(status: Int, body: String): String =
        runCatching { JSONObject(body).optString("error") }.getOrNull()?.takeIf { it.isNotEmpty() } ?: Lang.str(R.string.e_status, status)

    /** Скачать файл обновления с нашего сервера. [progress] — проценты. */
    fun downloadApk(ctx: Context, dst: File, progress: (Int) -> Unit) =
        fromServer(ctx, "/api/apk?id=${deviceId(ctx)}", dst, progress)

    /** Целиком; соединение «задушено» или оборвалось — кусками, и дальше на этом устройстве сразу кусками. */
    private fun fromServer(ctx: Context, path: String, dst: File, progress: (Int) -> Unit) {
        if (!slowNet(ctx)) {
            val resp = Net.server(ctx, path, token, readTimeoutMs = 15_000) // нет связи вовсе — это не «медленная сеть»
            try { save(resp, dst, progress); return } catch (e: IOException) { markSlowNet(ctx) }
        }
        writeAtomically(dst, fetchParts(ctx, path, progress))
    }

    /** Записать ответ во временный файл и подменить им [dst]. */
    private fun save(resp: okhttp3.Response, dst: File, progress: (Int) -> Unit = {}) = resp.use { r ->
        if (!r.isSuccessful) error(serverError(r.code, r.body?.string() ?: ""))
        val body = r.body ?: throw IOException(Lang.str(R.string.e_empty))
        val total = body.contentLength()
        val tmp = File(dst.path + ".tmp")
        var done = 0L; var last = -1
        body.byteStream().use { inp ->
            tmp.outputStream().use { out ->
                val buf = ByteArray(64 * 1024)
                while (true) {
                    val n = inp.read(buf); if (n < 0) break
                    out.write(buf, 0, n); done += n
                    if (total > 0) { val pct = (done * 100 / total).toInt(); if (pct != last) { last = pct; progress(pct) } }
                }
            }
        }
        if (total > 0 && done != total) throw IOException(Lang.str(R.string.e_partial))
        if (!tmp.renameTo(dst)) { dst.delete(); tmp.renameTo(dst) }
        Unit
    }
    /** Отправить историю просмотров (см. [Watch]). */
    fun sendViews(ctx: Context) {
        val (views, n) = Watch.pending(ctx) ?: return
        token = token ?: ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString("token", null)
        val body = JSONObject().put("id", deviceId(ctx)).put("now", System.currentTimeMillis()).put("views", views)
        val (status, _) = http(ctx, "/api/views", body.toString())
        if (status == 200) Watch.sent(ctx, n)
    }

    /** Сохранить скрытые владельцем группы — их убирает Playlist при загрузке. */
    fun saveHidden(ctx: Context, hidden: List<String>) =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString("hidden", JSONArray(hidden).toString()).apply()

    fun hidden(ctx: Context): Set<String> {
        val s = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString("hidden", null) ?: return emptySet()
        return runCatching { JSONArray(s).let { a -> (0 until a.length()).map { a.getString(it) }.toSet() } }.getOrDefault(emptySet())
    }

    /**
     * Скачать плейлист в файл (во временный, затем замена — чтобы не испортить прежний).
     * С нашего сервера: сначала целиком; если соединение «зависло» (так бывает у части провайдеров,
     * например в России: соединения с Cloudflare обрываются после ~16 КБ) — кусками, и дальше
     * на этом устройстве сразу кусками. [progress] — проценты (только при скачивании кусками).
     */
    fun download(ctx: Context, url: String, dst: File, progress: (Int) -> Unit = {}) {
        val u = URL(url)
        if (u.path == "/api/m3u" && u.query.orEmpty().contains(deviceId(ctx))) fromServer(ctx, u.path + "?" + u.query, dst, progress)
        else save(Net.get(url), dst)
    }
    private fun writeAtomically(dst: File, bytes: ByteArray) {
        val tmp = File(dst.path + ".tmp")
        tmp.writeBytes(bytes)
        if (!tmp.renameTo(dst)) { dst.delete(); tmp.renameTo(dst) }
    }

    // ---------- скачивание кусками (см. сервер: «Выдача по частям») ----------

    fun slowNet(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getBoolean("slow_net", false)
    private fun markSlowNet(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putBoolean("slow_net", true).apply()

    private class Part(val bytes: ByteArray, val parts: Int, val size: Int, val ver: String)
    /** Сервер просит начать сначала (плейлист обновился или вышла другая версия). */
    private class Restart : IOException("restart")

    /** Один кусок — отдельным коротким соединением. */
    private fun part(ctx: Context, path: String, n: Int, ver: String?): Part =
        Net.server(ctx, path + "&part=" + n + (ver?.let { "&ver=" + enc(it) } ?: ""), token, readTimeoutMs = 15_000).use { r ->
            if (r.code == 409) throw Restart()
            if (r.code >= 500) throw IOException(Lang.str(R.string.e_status, r.code)) // временный сбой — повторим
            if (r.code != 200) error(serverError(r.code, r.body?.string() ?: ""))
            val bytes = r.body?.bytes() ?: ByteArray(0)
            Part(bytes, r.header("X-Parts")?.toIntOrNull() ?: 1, r.header("X-Size")?.toIntOrNull() ?: bytes.size, r.header("X-Ver") ?: "")
        }

    private fun <T> retry(ctx: Context, times: Int, block: () -> T): T {
        var last: Exception? = null
        repeat(times) { i ->
            try { return block() } catch (e: Restart) { throw e } catch (e: IOException) {
                last = e
                if (i >= 1) Net.rotate(ctx) // дважды подряд не вышло — другой путь до сервера
                Thread.sleep(500L * (i + 1))
            }
        }
        throw last ?: IOException(Lang.str(R.string.e_download))
    }
    /** Скачать всё кусками, по 4 одновременно, и склеить. */
    private fun fetchParts(ctx: Context, path: String, progress: (Int) -> Unit): ByteArray {
        var attempt = 0
        while (true) {
            try {
                val first = retry(ctx, 5) { part(ctx, path, 0, null) }
                val out = ByteArray(first.size)
                System.arraycopy(first.bytes, 0, out, 0, minOf(first.bytes.size, out.size))
                if (first.parts <= 1) { progress(100); return out }
                val step = first.bytes.size // размер куска задаёт сервер
                val next = java.util.concurrent.atomic.AtomicInteger(1)
                val done = java.util.concurrent.atomic.AtomicInteger(1)
                val failure = java.util.concurrent.atomic.AtomicReference<Throwable?>(null)
                val workers = List(4) {
                    Thread {
                        try {
                            while (failure.get() == null) {
                                val i = next.getAndIncrement()
                                if (i >= first.parts) break
                                val p = retry(ctx, 5) { part(ctx, path, i, first.ver) }
                                val off = i * step
                                if (off + p.bytes.size > out.size) throw IOException(Lang.str(R.string.e_partial))
                                System.arraycopy(p.bytes, 0, out, off, p.bytes.size)
                                progress(done.incrementAndGet() * 100 / first.parts)
                            }
                        } catch (e: Throwable) { failure.compareAndSet(null, e) }
                    }.apply { start() }
                }
                workers.forEach { it.join() }
                failure.get()?.let { throw it }
                return out
            } catch (e: Restart) {
                if (++attempt >= 3) throw IOException(Lang.str(R.string.e_changed))
            }
        }
    }

    private fun enc(s: String) = URLEncoder.encode(s, "UTF-8")

    private fun http(ctx: Context, path: String, json: String? = null): Pair<Int, String> =
        Net.server(ctx, path, token, json).use { it.code to (it.body?.string() ?: "") }
}
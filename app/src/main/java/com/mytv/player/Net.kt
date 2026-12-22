package com.mytv.player

import android.content.Context
import okhttp3.Dns
import okhttp3.HttpUrl.Companion.toHttpUrl
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import okhttp3.dnsoverhttps.DnsOverHttps
import org.json.JSONObject
import java.io.IOException
import java.net.Inet4Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.Socket
import java.net.UnknownHostException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit

/**
 * Сеть, которая старается работать в любой стране и у любого провайдера.
 *
 * До нашего сервера есть несколько путей, приложение перебирает их само и запоминает тот, что сработал:
 *  1. адреса сервера: вшитый + запасные из файла servers.json в репозитории (владелец может добавить новый
 *     адрес, не выпуская обновление: приложения перечитывают файл раз в сутки и когда сервер недоступен);
 *  2. для каждого адреса — обычный DNS провайдера, а если он не отвечает или врёт — защищённый DNS (DoH)
 *     Google, Cloudflare или Quad9. Подделать сервер нельзя: сертификат HTTPS проверяется всегда;
 *  3. IPv4 раньше IPv6 — у многих домашних провайдеров IPv6 включён, но не работает.
 * Скачивание по частям, если соединения «зависают», — в [Server].
 */
object Net {
    /** Где лежит список запасных адресов сервера (один и тот же файл, два независимых сайта). */
    private val LISTS = listOf(
        "https://raw.githubusercontent.com/protv999/Pro-TV/main/servers.json",
        "https://cdn.jsdelivr.net/gh/protv999/Pro-TV@main/servers.json",
    )
    private const val DAY = 86_400_000L
    /** Раньше этой даты приложение ещё не существовало: если часы показывают меньше — они сбиты. */
    private const val BORN = 1_796_083_200_000L

    private val builtIn = BuildConfig.SERVER_URL.split(',').map { it.trim().trimEnd('/') }.filter { it.isNotEmpty() }
    private fun sp(ctx: Context) = ctx.getSharedPreferences("net", Context.MODE_PRIVATE)

    // ---------- DNS ----------

    private fun v4first(l: List<InetAddress>) = l.sortedBy { if (it is Inet4Address) 0 else 1 }
    private fun isIp(host: String) = host.contains(':') || host.all { it.isDigit() || it == '.' }

    private val resolvers by lazy {
        val c = OkHttpClient.Builder().connectTimeout(4, TimeUnit.SECONDS).readTimeout(5, TimeUnit.SECONDS).callTimeout(7, TimeUnit.SECONDS).build()
        fun ip(vararg s: String) = s.map { InetAddress.getByName(it) }
        listOf(
            "https://dns.google/dns-query" to ip("8.8.8.8", "8.8.4.4"),
            "https://cloudflare-dns.com/dns-query" to ip("1.1.1.1", "1.0.0.1"),
            "https://dns.quad9.net/dns-query" to ip("9.9.9.9", "149.112.112.112"),
        ).map { (url, ips) -> DnsOverHttps.Builder().client(c).url(url.toHttpUrl()).bootstrapDnsHosts(ips).build() }
    }
    private val dohCache = ConcurrentHashMap<String, Pair<Long, List<InetAddress>>>()

    private fun doh(host: String): List<InetAddress> {
        if (isIp(host)) return Dns.SYSTEM.lookup(host)
        dohCache[host]?.let { (t, l) -> if (System.currentTimeMillis() - t < 10 * 60_000L) return l }
        for (r in resolvers) {
            val l = runCatching { r.lookup(host) }.getOrNull()
            if (!l.isNullOrEmpty()) return v4first(l).also { dohCache[host] = System.currentTimeMillis() to it }
        }
        throw UnknownHostException(host)
    }

    /** Сначала DNS провайдера; не знает адреса — защищённый. */
    private object Smart : Dns {
        override fun lookup(hostname: String): List<InetAddress> =
            try { v4first(Dns.SYSTEM.lookup(hostname)) } catch (e: UnknownHostException) { doh(hostname) }
    }
    private object Secure : Dns { override fun lookup(hostname: String) = doh(hostname) }

    // ---------- запросы ----------

    private val client by lazy {
        OkHttpClient.Builder().dns(Smart).protocols(listOf(Protocol.HTTP_1_1))
            .connectTimeout(8, TimeUnit.SECONDS).readTimeout(30, TimeUnit.SECONDS).writeTimeout(15, TimeUnit.SECONDS).build()
    }
    private val secureClient by lazy { client.newBuilder().dns(Secure).build() }

    private const val AGENT = "Pro-TV/${BuildConfig.VERSION_NAME}"

    /** Обычная загрузка по ссылке (телепрограмма, плейлист не с нашего сервера). */
    fun get(url: String, readTimeoutMs: Int = 30_000): Response =
        client.newBuilder().readTimeout(readTimeoutMs.toLong(), TimeUnit.MILLISECONDS).build()
            .newCall(Request.Builder().url(url).header("User-Agent", AGENT).build()).execute()

    /** Путь до сервера: адрес + каким DNS его искать. */
    private data class Route(val base: String, val secure: Boolean) { val key get() = (if (secure) "s|" else "n|") + base }

    fun servers(ctx: Context): List<String> =
        (builtIn + (sp(ctx).getString("servers", "") ?: "").split('\n').filter { it.startsWith("https://") }).distinct()

    @Volatile private var good: String? = null

    /** Все пути: последний сработавший — первым, остальные по порядку. */
    private fun routes(ctx: Context): List<Route> {
        val all = servers(ctx).flatMap { b -> if (b.startsWith("https://")) listOf(Route(b, false), Route(b, true)) else listOf(Route(b, false)) }
        val g = good ?: sp(ctx).getString("route", null)
        val i = all.indexOfFirst { it.key == g }.coerceAtLeast(0)
        return all.drop(i) + all.take(i)
    }

    private fun call(r: Route, path: String, token: String?, json: String?, readTimeoutMs: Int): Response {
        val b = Request.Builder().url(r.base + path).header("User-Agent", AGENT)
            // каждый запрос — новым соединением: там, где соединения «душат» после ~16 КБ, долгоживущее зависнет
            .header("Connection", "close")
        if (token != null) b.header("X-Device-Token", token) // ключ устройства — только нашему серверу
        if (json != null) b.post(json.toByteArray().toRequestBody("application/json".toMediaType()))
        val c = (if (r.secure) secureClient else client).newBuilder().readTimeout(readTimeoutMs.toLong(), TimeUnit.MILLISECONDS).build()
        return c.newCall(b.build()).execute()
    }

    /** Запрос к нашему серверу ([path] начинается с «/api/»). Перебирает пути, пока какой-нибудь не ответит. */
    fun server(ctx: Context, path: String, token: String?, json: String? = null, readTimeoutMs: Int = 20_000): Response {
        val tried = HashSet<Route>()
        var first: IOException? = null
        fun attempt(): Response? {
            for (r in routes(ctx)) {
                if (!tried.add(r)) continue
                try {
                    val resp = call(r, path, token, json, readTimeoutMs)
                    if (good != r.key) { good = r.key; sp(ctx).edit().putString("route", r.key).apply() }
                    return resp
                } catch (e: IOException) { if (first == null) first = e }
            }
            return null
        }
        attempt()?.let { return it }
        // ни один адрес не ответил — вдруг владелец уже добавил новый
        if (refreshServers(ctx, minAge = 5 * 60_000L)) attempt()?.let { return it }
        throw IOException(explain(first), first)
    }

    private var rotatedAt = 0L

    /** Ответ начинается, но обрывается — в следующий раз пробуем другой путь. */
    @Synchronized fun rotate(ctx: Context) {
        val now = System.currentTimeMillis()
        if (now - rotatedAt < 5000) return
        rotatedAt = now
        routes(ctx).getOrNull(1)?.let { good = it.key }
    }

    /** Обновить список запасных адресов. true — появились новые. */
    @Synchronized fun refreshServers(ctx: Context, minAge: Long = DAY): Boolean {
        if (builtIn.none { it.startsWith("https://") }) return false // тестовая сборка
        val now = System.currentTimeMillis()
        if (now - sp(ctx).getLong("servers_at", 0) in 0 until minAge) return false
        val before = servers(ctx)
        for (u in LISTS) {
            val text = runCatching { get(u, 8000).use { if (it.isSuccessful) it.body?.string() else null } }.getOrNull() ?: continue
            val list = runCatching { JSONObject(text).getJSONArray("servers").let { a -> List(a.length()) { a.getString(it).trim().trimEnd('/') } } }.getOrNull() ?: continue
            sp(ctx).edit().putLong("servers_at", now).putString("servers", list.filter { it.startsWith("https://") }.joinToString("\n")).apply()
            return servers(ctx).any { it !in before }
        }
        return false
    }

    fun clockWrong() = System.currentTimeMillis() < BORN

    /** Понятная причина вместо «timeout» и «SSLHandshakeException». */
    fun explain(e: Throwable?): String = when {
        clockWrong() -> Lang.str(R.string.e_clock)
        e is UnknownHostException -> Lang.str(R.string.e_inet)
        e is java.net.SocketTimeoutException -> Lang.str(R.string.e_silent)
        e is javax.net.ssl.SSLException -> Lang.str(R.string.e_tls)
        e is java.io.EOFException || e?.cause is java.io.EOFException -> Lang.str(R.string.e_silent) // соединение оборвалось
        e is java.net.ConnectException -> Lang.str(R.string.e_connect)
        else -> e?.message ?: Lang.str(R.string.e_none)
    }

    // ---------- «Проверка связи» ----------

    /** Проверить всё по порядку; [line] получает готовые строки отчёта. Не в главном потоке. */
    fun diagnose(ctx: Context, stream: String?, line: (Boolean, String) -> Unit) {
        line(!clockWrong(), Lang.str(if (clockWrong()) R.string.d_clock_bad else R.string.d_clock_ok))
        val inet = listOf("https://www.google.com/generate_204", "https://ya.ru", "https://www.wikipedia.org")
            .any { u -> runCatching { get(u, 6000).use { true } }.getOrDefault(false) }
        line(inet, Lang.str(if (inet) R.string.d_inet_ok else R.string.d_inet_bad))
        val many = servers(ctx).size > 1
        servers(ctx).forEachIndexed { n, base ->
            val name = Lang.str(R.string.d_server) + (if (many) " ${n + 1}" else "")
            for (secure in if (base.startsWith("https://")) listOf(false, true) else listOf(false)) {
                val t = System.currentTimeMillis()
                val r = runCatching { call(Route(base, secure), "/api/state", null, null, 8000).use { it.code } }
                val how = Lang.str(if (secure) R.string.d_dns else R.string.d_direct)
                val ok = r.getOrNull() == 400 // сервер ответил «нет номера устройства» — значит, это он
                line(ok, "$name $how: " + if (ok) Lang.str(R.string.d_ok, System.currentTimeMillis() - t) else r.exceptionOrNull()?.let { explain(it) } ?: Lang.str(R.string.e_status, r.getOrNull()))
            }
        }
        if (Server.slowNet(ctx)) line(true, Lang.str(R.string.d_slow))
        val h = stream?.let { runCatching { java.net.URI(it.substringBefore('|').trim()) }.getOrNull() }
        if (h?.host != null) {
            val port = if (h.port > 0) h.port else if (h.scheme.equals("https", true)) 443 else 80
            val ok = runCatching { Socket().use { it.connect(InetSocketAddress(h.host, port), 6000) } }.isSuccess
            line(ok, Lang.str(if (ok) R.string.d_ch_ok else R.string.d_ch_bad))
        }
    }
}
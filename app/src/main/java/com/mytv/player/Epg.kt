package com.mytv.player

import android.content.Context
import android.os.Handler
import android.os.Looper
import android.util.Xml
import org.xmlpull.v1.XmlPullParser
import java.io.BufferedInputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.io.InputStream
import java.util.zip.GZIPInputStream
import java.util.zip.ZipInputStream

/** Передача телепрограммы: время в миллисекундах (UTC). */
data class Programme(val start: Long, val stop: Long, val title: String, val desc: String) {
    fun isNow(t: Long) = t in start until stop
}

/**
 * Телепрограмма (EPG) в формате XMLTV: .xml, .xml.gz или .zip.
 *
 * Источники: ссылки, вшитые в плейлист (url-tvg), и своя ссылка владельца из админ-панели — используются все.
 * Файл скачивается прямо на устройство (не через наш сервер) и разбирается потоком: в памяти остаются
 * только каналы из плейлиста и только нужные дни (глубина архива назад, 4 дня вперёд).
 * Итог сохраняется в epg.bin, обновляется раз в 12 часов или когда меняются ссылки.
 */
object Epg {

    private class Entry(val id: String, val names: MutableSet<String> = HashSet(), val progs: ArrayList<Programme> = ArrayList())

    @Volatile private var byId: Map<String, List<Programme>> = emptyMap()
    @Volatile private var byName: Map<String, List<Programme>> = emptyMap()

    @Volatile var loading = false
        private set
    @Volatile var channelsWithEpg = 0
        private set
    @Volatile var updatedAt = 0L
        private set
    @Volatile var lastError: String? = null
        private set

    /** Вызывается в главном потоке, когда телепрограмма загрузилась или обновилась. */
    var onUpdate: (() -> Unit)? = null

    private val main = Handler(Looper.getMainLooper())
    private var cacheRead = false
    private const val PREFS = "pro_tv"
    private const val VERSION = 2
    private const val REFRESH = 12 * 3600_000L

    private fun cache(ctx: Context) = File(ctx.filesDir, "epg.bin")

    // ---------- поиск передач канала ----------

    fun programmes(ch: Channel): List<Programme> {
        val list = byId[ch.tvgId.lowercase()].takeIf { ch.tvgId.isNotEmpty() }
            ?: byName[norm(ch.tvgName)].takeIf { ch.tvgName.isNotEmpty() }
            ?: byName[norm(ch.name)]
            ?: byName[loose(ch.tvgName)].takeIf { ch.tvgName.isNotEmpty() }
            ?: byName[loose(ch.name)]
            ?: return emptyList()
        if (ch.tvgShift == 0f) return list
        val d = (ch.tvgShift * 3600_000L).toLong()
        return list.map { it.copy(start = it.start + d, stop = it.stop + d) }
    }

    fun at(ch: Channel, t: Long): Programme? = programmes(ch).let { l -> l.getOrNull(indexAt(l, t)) }

    /** Индекс передачи, идущей в момент t (или -1). */
    fun indexAt(list: List<Programme>, t: Long): Int {
        var lo = 0; var hi = list.size - 1
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            val p = list[mid]
            when {
                t < p.start -> hi = mid - 1
                t >= p.stop -> lo = mid + 1
                else -> return mid
            }
        }
        return -1
    }

    fun next(ch: Channel, t: Long): Programme? = programmes(ch).firstOrNull { it.start >= t }

    // ---------- загрузка ----------

    fun sources(own: String): List<String> =
        (Playlist.epgUrls + own.split(',', ' ', '\n'))
            .map { it.trim() }.filter { it.startsWith("http", ignoreCase = true) }.distinct()

    /**
     * Проверить, что телепрограмма загружена и свежая. [own] — ссылка владельца из админ-панели.
     * Вызывать из главного потока; тяжёлая работа — в фоне.
     */
    fun ensure(ctx: Context, own: String, force: Boolean = false) {
        val app = ctx.applicationContext
        if (loading) {
            // уже грузим — повторим, когда закончим (плейлист или ссылка могли смениться)
            pending = own; pendingForce = pendingForce || force; pendingCtx = app; return
        }
        val src = sources(own)
        // в кэше только каналы плейлиста, поэтому новый плейлист = новая загрузка
        val key = src.joinToString("\n") + "\n#" + Playlist.channels.joinToString("|") { it.tvgId + "/" + it.tvgName + "/" + it.name }.hashCode()
        val sp = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        loading = true
        Thread {
            try {
                if (!cacheRead) { cacheRead = true; readCache(app); post() }
                val fresh = fresh(sp, key)
                if (src.isEmpty()) {
                    if (byId.isNotEmpty() || cache(app).exists()) { swap(emptyList()); cache(app).delete(); post() }
                    sp.edit().putString("epg_src", key).apply()
                    lastError = null
                } else if (force || !fresh || !cache(app).exists()) {
                    val entries = HashMap<String, Entry>()
                    val errors = ArrayList<String>()
                    for (u in src) runCatching { load(u, entries) }.onFailure { errors += (it.message ?: it.javaClass.simpleName) }
                    if (entries.isNotEmpty() || errors.isEmpty()) {
                        val list = entries.values.filter { it.progs.isNotEmpty() }
                        list.forEach { e -> e.progs.sortBy { it.start }; dedupe(e.progs) }
                        swap(list)
                        writeCache(app, list)
                        updatedAt = System.currentTimeMillis()
                        sp.edit().putString("epg_src", key).putLong("epg_time", updatedAt).apply()
                    }
                    lastError = errors.firstOrNull()
                    post()
                }
            } catch (e: Throwable) {
                lastError = e.message ?: e.javaClass.simpleName
            } finally {
                main.post {
                    loading = false
                    val again = pending
                    if (again != null) { val f = pendingForce; pending = null; pendingForce = false; pendingCtx?.let { ensure(it, again, f) } }
                }
            }
        }.start()
    }

    private var pending: String? = null
    private var pendingForce = false
    private var pendingCtx: Context? = null

    private fun post() = main.post { onUpdate?.invoke() }

    private fun fresh(sp: android.content.SharedPreferences, key: String) =
        sp.getString("epg_src", null) == key && System.currentTimeMillis() - sp.getLong("epg_time", 0) < REFRESH

    private fun dedupe(l: ArrayList<Programme>) {
        // разные источники могут дать одну передачу дважды — оставляем по одной на время начала
        var i = 1
        while (i < l.size) { if (l[i].start < l[i - 1].stop && l[i].start == l[i - 1].start) l.removeAt(i) else i++ }
    }

    private fun swap(list: List<Entry>) {
        val ids = HashMap<String, List<Programme>>()
        val names = HashMap<String, List<Programme>>()
        for (e in list) {
            ids[e.id.lowercase()] = e.progs
            for (n in e.names) names.putIfAbsent(n, e.progs)
            names.putIfAbsent(norm(e.id), e.progs)
        }
        // «нестрогие» имена (без HD/FHD и т.п.) — только если такого точного нет
        for (e in list) for (n in e.names.toList()) names.putIfAbsent(stripQuality(n), e.progs)
        byId = ids; byName = names
        val chs = Playlist.channels
        channelsWithEpg = chs.count { programmes(it).isNotEmpty() }
    }

    /** Скачать и разобрать один источник, добавляя в [out] только каналы из плейлиста. */
    private fun load(url: String, out: HashMap<String, Entry>) {
        val chs = Playlist.channels
        val wantIds = chs.mapNotNull { it.tvgId.lowercase().takeIf { s -> s.isNotEmpty() } }.toHashSet()
        val wantNames = HashSet<String>()
        for (c in chs) { wantNames += norm(c.name); wantNames += loose(c.name); if (c.tvgName.isNotEmpty()) { wantNames += norm(c.tvgName); wantNames += loose(c.tvgName) } }
        wantNames.remove("")
        val maxDays = (chs.maxOfOrNull { it.catchupDays } ?: 0).coerceIn(1, 14)
        val now = System.currentTimeMillis()
        val from = now - (maxDays + 1) * 86_400_000L
        val to = now + 4 * 86_400_000L

        val c = Server.open(url)
        c.readTimeout = 60_000
        try {
            if (c.responseCode !in 200..299) error("EPG: ответ ${c.responseCode}")
            unpack(BufferedInputStream(c.inputStream, 64 * 1024)).use { input ->
                val p = Xml.newPullParser()
                p.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, false)
                p.setInput(input, null)
                // xml-id канала -> запись (только нужные)
                val wanted = HashMap<String, Entry>()
                var chId: String? = null; var chNames = ArrayList<String>()
                var prog: Entry? = null; var pStart = 0L; var pStop = 0L; var title: String? = null; var desc: String? = null
                var ev = p.eventType
                while (ev != XmlPullParser.END_DOCUMENT) {
                    if (ev == XmlPullParser.START_TAG) when (p.name) {
                        "channel" -> { chId = p.getAttributeValue(null, "id"); chNames = ArrayList() }
                        "display-name" -> if (chId != null) chNames += p.nextText().trim()
                        "programme" -> {
                            val id = p.getAttributeValue(null, "channel") ?: ""
                            prog = wanted[id] ?: if (id.lowercase() in wantIds || norm(id) in wantNames)
                                out.getOrPut(id) { Entry(id) }.also { wanted[id] = it } else null
                            if (prog != null) {
                                pStart = time(p.getAttributeValue(null, "start"))
                                pStop = time(p.getAttributeValue(null, "stop"))
                                if (pStop <= pStart) pStop = pStart + 30 * 60_000L
                                if (pStop < from || pStart > to || pStart == 0L) prog = null
                            }
                            title = null; desc = null
                        }
                        "title" -> if (prog != null && title == null) title = p.nextText().trim()
                        "desc" -> if (prog != null && desc == null) desc = p.nextText().trim().take(400)
                    } else if (ev == XmlPullParser.END_TAG) when (p.name) {
                        "channel" -> {
                            val id = chId
                            if (id != null) {
                                val ns = chNames.map { norm(it) }.filter { it.isNotEmpty() }
                                if (id.lowercase() in wantIds || ns.any { it in wantNames } || chNames.any { loose(it) in wantNames }) {
                                    val e = out.getOrPut(id) { Entry(id) }
                                    e.names += ns
                                    wanted[id] = e
                                }
                            }
                            chId = null
                        }
                        "programme" -> {
                            prog?.progs?.add(Programme(pStart, pStop, title.orEmpty().ifEmpty { "Без названия" }, desc.orEmpty()))
                            prog = null
                        }
                    }
                    ev = p.next()
                }
            }
        } finally {
            c.disconnect()
        }
    }

    /** gzip и zip распознаём по первым байтам, а не по расширению ссылки. */
    private fun unpack(b: BufferedInputStream): InputStream {
        b.mark(4)
        val b0 = b.read(); val b1 = b.read()
        b.reset()
        return when {
            b0 == 0x1f && b1 == 0x8b -> BufferedInputStream(GZIPInputStream(b, 64 * 1024), 64 * 1024)
            b0 == 'P'.code && b1 == 'K'.code -> ZipInputStream(b).also { it.nextEntry ?: error("EPG: пустой архив") }
            else -> b
        }
    }

    /** XMLTV-время: «20261216120000 +0300» (без пояса — UTC). */
    fun time(s: String?): Long {
        if (s == null || s.length < 12) return 0
        fun n(a: Int, b: Int) = s.substring(a, b).toIntOrNull() ?: 0
        val y = n(0, 4); val mo = n(4, 6); val d = n(6, 8); val h = n(8, 10); val mi = n(10, 12)
        val sec = if (s.length >= 14 && s[12].isDigit()) n(12, 14) else 0
        var off = 0
        val tz = s.substring(minOf(s.length, 14)).trim()
        if (tz.length >= 5 && (tz[0] == '+' || tz[0] == '-')) {
            val v = (tz.substring(1, 3).toIntOrNull() ?: 0) * 60 + (tz.substring(3, 5).toIntOrNull() ?: 0)
            off = if (tz[0] == '-') -v else v
        }
        val days = daysFromCivil(y, mo, d)
        return ((days * 86400L + h * 3600L + mi * 60L + sec) - off * 60L) * 1000L
    }

    private fun daysFromCivil(y0: Int, m: Int, d: Int): Long {
        val y = if (m <= 2) y0 - 1 else y0
        val era = (if (y >= 0) y else y - 399) / 400
        val yoe = y - era * 400
        val doy = (153 * (if (m > 2) m - 3 else m + 9) + 2) / 5 + d - 1
        val doe = yoe * 365 + yoe / 4 - yoe / 100 + doy
        return era * 146097L + doe - 719468L
    }

    // ---------- сравнение названий каналов ----------

    fun norm(s: String): String {
        val b = StringBuilder(s.length)
        for (ch in s.lowercase()) {
            val c = if (ch == 'ё') 'е' else ch
            if (c.isLetterOrDigit()) b.append(c)
        }
        return b.toString()
    }

    private val QUALITY = Regex("(hd|fhd|uhd|4k|8k|sd|hevc|h265|orig|original|50fps)+$")
    private fun stripQuality(n: String) = n.replace(QUALITY, "").ifEmpty { n }
    fun loose(s: String) = stripQuality(norm(s))

    // ---------- кэш на диске ----------

    private fun writeCache(ctx: Context, list: List<Entry>) {
        val tmp = File(cache(ctx).path + ".tmp")
        DataOutputStream(tmp.outputStream().buffered(64 * 1024)).use { o ->
            o.writeInt(VERSION); o.writeLong(System.currentTimeMillis()); o.writeInt(list.size)
            for (e in list) {
                o.writeUTF(e.id.take(500)); o.writeInt(e.names.size); e.names.forEach { o.writeUTF(it.take(500)) }
                o.writeInt(e.progs.size)
                for (p in e.progs) { o.writeLong(p.start); o.writeLong(p.stop); o.writeUTF(p.title.take(300)); o.writeUTF(p.desc) }
            }
        }
        if (!tmp.renameTo(cache(ctx))) { cache(ctx).delete(); tmp.renameTo(cache(ctx)) }
    }

    private fun readCache(ctx: Context) {
        val f = cache(ctx)
        if (!f.exists()) return
        runCatching {
            DataInputStream(f.inputStream().buffered(64 * 1024)).use { i ->
                if (i.readInt() != VERSION) return
                val time = i.readLong()
                val n = i.readInt()
                val list = ArrayList<Entry>(n)
                repeat(n) {
                    val e = Entry(i.readUTF())
                    repeat(i.readInt()) { e.names += i.readUTF() }
                    val k = i.readInt()
                    e.progs.ensureCapacity(k)
                    repeat(k) { e.progs += Programme(i.readLong(), i.readLong(), i.readUTF(), i.readUTF()) }
                    list += e
                }
                swap(list)
                updatedAt = time
            }
        }.onFailure { f.delete() }
    }

    /** Плейлист сменился — пересчитать, сколько каналов имеют программу. */
    fun recount() { channelsWithEpg = Playlist.channels.count { programmes(it).isNotEmpty() } }
}

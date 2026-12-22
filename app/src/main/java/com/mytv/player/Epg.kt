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
import java.io.RandomAccessFile
import java.util.zip.GZIPInputStream
import java.util.zip.ZipInputStream

/**
 * Передача телепрограммы: время в миллисекундах (UTC).
 * Описание не держим в памяти (на тысячах каналов это сотни мегабайт) — оно читается с диска по запросу.
 */
class Programme(val start: Long, val stop: Long, val title: String, private val descAt: Int = -1, private val gen: Long = 0) {
    fun isNow(t: Long) = t in start until stop
    val desc: String get() = Epg.readDesc(gen, descAt)
}

/**
 * Телепрограмма (EPG) в формате XMLTV: .xml, .xml.gz или .zip.
 *
 * Источники: ссылки, вшитые в плейлист (url-tvg), и своя ссылка владельца из админ-панели — используются все.
 * Файл скачивается прямо на устройство (не через наш сервер) и разбирается потоком.
 *
 * Чтобы не съедать память на больших плейлистах (тысячи каналов):
 *  - только каналы из плейлиста;
 *  - прошедшие передачи — только на глубину архива канала (у каналов без архива — только текущая);
 *  - вперёд — 3 дня;
 *  - передачи хранятся компактными массивами, одинаковые названия — одной строкой;
 *  - описания — в отдельном файле на диске и только около текущего времени.
 * Итог сохраняется в epg.bin, обновляется по настройке (см. [PlayerPrefs.epgEvery]) или когда меняются ссылки/плейлист.
 */
object Epg {

    /** Передачи одного канала из XMLTV, отсортированы по началу. */
    private class Track(val starts: LongArray, val stops: LongArray, val titles: Array<String>, val descs: IntArray, val gen: Long, val icon: String = "") {
        val size get() = starts.size
    }

    /** Сборка передач канала во время загрузки (растущие массивы). */
    private class Entry(val id: String) {
        val names: MutableSet<String> = HashSet()
        var days = 0
        /** Логотип канала из телепрограммы (<icon src>). */
        var icon = ""
        var n = 0
        var starts = LongArray(32); var stops = LongArray(32); var titles = arrayOfNulls<String>(32); var descs = IntArray(32)
        fun add(s: Long, e: Long, t: String, d: Int) {
            if (n == starts.size) {
                val c = n * 2
                starts = starts.copyOf(c); stops = stops.copyOf(c); titles = titles.copyOf(c); descs = descs.copyOf(c)
            }
            starts[n] = s; stops[n] = e; titles[n] = t; descs[n] = d; n++
        }
        /** Отсортировать по началу, убрать дубли (одна передача из двух источников). */
        fun build(gen: Long): Track {
            val idx = (0 until n).sortedBy { starts[it] }
            val keep = ArrayList<Int>(n)
            for (i in idx) if (keep.isEmpty() || starts[keep.last()] != starts[i]) keep += i
            return Track(LongArray(keep.size) { starts[keep[it]] }, LongArray(keep.size) { stops[keep[it]] },
                Array(keep.size) { titles[keep[it]]!! }, IntArray(keep.size) { descs[keep[it]] }, gen, icon)
        }
    }

    private class Named(val id: String, val names: Set<String>, val track: Track)

    @Volatile private var byId: Map<String, Track> = emptyMap()
    @Volatile private var byName: Map<String, Track> = emptyMap()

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

    // Скачивание программы — для уведомления в шапке. Меняется и читается только в главном потоке.
    const val IDLE = 0; const val RUNNING = 1; const val DONE = 2; const val FAILED = 3
    /** Идёт скачивание или есть итог, который ещё не показали. */
    var fetch = IDLE
    /** Вызывается в главном потоке, когда скачивание началось или закончилось. */
    var onFetch: (() -> Unit)? = null
    /** Когда открыли приложение (настройка «обновлять при каждом запуске»). */
    @Volatile var launchedAt = 0L

    private fun fetchState(s: Int) { fetch = s; onFetch?.invoke() }

    private val main = Handler(Looper.getMainLooper())
    private var cacheRead = false
    @Volatile private var lastFailed = false
    @Volatile private var dir: File? = null
    private const val PREFS = "pro_tv"
    private const val VERSION = 4
    private const val DAY = 86_400_000L

    private fun cache(ctx: Context) = File(ctx.filesDir, "epg.bin")
    private fun descFile(d: File, gen: Long) = File(d, "epg_desc_$gen.bin")

    // ---------- поиск передач канала ----------

    private fun trackOf(ch: Channel): Track? =
        byId[ch.tvgId.lowercase()].takeIf { ch.tvgId.isNotEmpty() }
            ?: byName[norm(ch.tvgName)].takeIf { ch.tvgName.isNotEmpty() }
            ?: byName[norm(ch.name)]
            ?: byName[loose(ch.tvgName)].takeIf { ch.tvgName.isNotEmpty() }
            ?: byName[loose(ch.name)]

    /** Логотип канала: из плейлиста, а если там нет — из телепрограммы. */
    fun logo(ch: Channel): String = ch.logo.ifEmpty { trackOf(ch)?.icon ?: "" }

    fun programmes(ch: Channel): List<Programme> {
        val t = trackOf(ch) ?: return emptyList()
        val d = (ch.tvgShift * 3600_000L).toLong()
        return object : AbstractList<Programme>() {
            override val size get() = t.size
            override fun get(index: Int) = Programme(t.starts[index] + d, t.stops[index] + d, t.titles[index], t.descs[index], t.gen)
        }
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

    /** Описание передачи с диска (маленькое чтение, только для показанной передачи). */
    fun readDesc(gen: Long, at: Int): String {
        if (at < 0) return ""
        val d = dir ?: return ""
        return runCatching { RandomAccessFile(descFile(d, gen), "r").use { it.seek(at.toLong()); it.readUTF() } }.getOrDefault("")
    }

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
        dir = app.filesDir
        if (loading) {
            // уже грузим — повторим, когда закончим (плейлист или ссылка могли смениться)
            pending = own; pendingForce = pendingForce || force; pendingCtx = app; return
        }
        val src = sources(own)
        // в кэше только каналы плейлиста, поэтому новый плейлист = новая загрузка
        val key = src.joinToString("\n") + "\n#" + Playlist.channels.joinToString("|") { it.tvgId + "/" + it.tvgName + "/" + it.name + "/" + it.catchupDays }.hashCode()
        val sp = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        loading = true
        Thread {
            var shown = false; var ok = false
            try {
                if (!cacheRead) { cacheRead = true; readCache(app); post() }
                val fresh = fresh(sp, key, PlayerPrefs.epgEvery(app))
                if (src.isEmpty()) {
                    if (byId.isNotEmpty() || cache(app).exists()) { swap(emptyList()); cache(app).delete(); cleanDescs(app, -1); post() }
                    sp.edit().putString("epg_src", key).apply()
                    lastError = null
                } else if (force || !fresh || !cache(app).exists()) {
                    // не вышло в прошлый раз и пробуем сами — молча, чтобы не мелькать каждые 5 минут
                    val quiet = lastFailed && !force
                    if (!quiet) { shown = true; main.post { fetchState(RUNNING) } }
                    val gen = System.currentTimeMillis()
                    val entries = HashMap<String, Entry>()
                    val errors = ArrayList<String>()
                    val titles = HashMap<String, String>()
                    val descOut = DataOutputStream(descFile(app.filesDir, gen).outputStream().buffered(64 * 1024))
                    descOut.use { o -> for (u in src) runCatching { load(u, entries, titles, o) }.onFailure { errors += (it.message ?: it.javaClass.simpleName) } }
                    if (entries.isNotEmpty() || errors.isEmpty()) {
                        val list = entries.values.filter { it.n > 0 }.map { Named(it.id, it.names, it.build(gen)) }
                        entries.clear()
                        swap(list)
                        writeCache(app, list, gen)
                        cleanDescs(app, gen)
                        updatedAt = System.currentTimeMillis()
                        sp.edit().putString("epg_src", key).putLong("epg_time", updatedAt).apply()
                    } else {
                        descFile(app.filesDir, gen).delete()
                    }
                    lastError = errors.firstOrNull()
                    ok = updatedAt >= gen
                    lastFailed = !ok
                    post()
                }
            } catch (e: Throwable) {
                lastError = e.message ?: e.javaClass.simpleName
            } finally {
                main.post {
                    loading = false
                    if (shown) fetchState(if (ok) DONE else FAILED) else onFetch?.invoke()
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

    /** [every] — раз в сколько часов обновлять; 0 — при каждом запуске (и раз в сутки, если приложение не закрывают). */
    private fun fresh(sp: android.content.SharedPreferences, key: String, every: Int): Boolean {
        val at = sp.getLong("epg_time", 0)
        if (sp.getString("epg_src", null) != key) return false
        if (every == 0 && at < launchedAt) return false
        return System.currentTimeMillis() - at < (if (every == 0) 24 else every) * 3600_000L
    }

    /** Удалить файлы описаний, кроме текущего [keep] (и старый формат кэша). */
    private fun cleanDescs(ctx: Context, keep: Long) {
        ctx.filesDir.listFiles()?.forEach { f ->
            if (f.name.startsWith("epg_desc_") && f.name != "epg_desc_$keep.bin") f.delete()
        }
    }

    private fun swap(list: List<Named>) {
        val ids = HashMap<String, Track>()
        val names = HashMap<String, Track>()
        for (e in list) {
            ids[e.id.lowercase()] = e.track
            for (n in e.names) names.putIfAbsent(n, e.track)
            names.putIfAbsent(norm(e.id), e.track)
        }
        // «нестрогие» имена (без HD/FHD и т.п.) — только если такого точного нет
        for (e in list) for (n in e.names) names.putIfAbsent(stripQuality(n), e.track)
        byId = ids; byName = names
        recount()
    }

    /** Скачать и разобрать один источник, добавляя в [out] только каналы из плейлиста. */
    private fun load(url: String, out: HashMap<String, Entry>, pool: HashMap<String, String>, descOut: DataOutputStream) {
        val chs = Playlist.channels
        // глубина архива: по tvg-id и по названиям (у каналов без архива — 0)
        val daysById = HashMap<String, Int>()
        val daysByName = HashMap<String, Int>()
        fun put(m: HashMap<String, Int>, k: String, d: Int) { if (k.isNotEmpty()) m[k] = maxOf(m[k] ?: 0, d) }
        for (c in chs) {
            val d = if (c.hasArchive) c.catchupDays.coerceIn(1, 14) else 0
            put(daysById, c.tvgId.lowercase(), d)
            put(daysByName, norm(c.name), d); put(daysByName, loose(c.name), d)
            if (c.tvgName.isNotEmpty()) { put(daysByName, norm(c.tvgName), d); put(daysByName, loose(c.tvgName), d) }
        }
        fun daysOf(id: String, names: Collection<String>): Int {
            var d = daysById[id.lowercase()] ?: daysByName[norm(id)] ?: 0
            for (n in names) d = maxOf(d, daysByName[n] ?: 0, daysByName[stripQuality(n)] ?: 0)
            return d
        }
        val now = System.currentTimeMillis()
        val to = now + 3 * DAY
        // описания — только около текущего времени (их показывают для идущей/ближайших передач)
        val descFrom = now - 6 * 3600_000L
        val descTo = now + DAY

        val resp = Net.get(url, 60_000)
        try {
            if (!resp.isSuccessful) error("EPG: " + Lang.str(R.string.e_status, resp.code))
            unpack(BufferedInputStream(resp.body!!.byteStream(), 64 * 1024)).use { input ->
                val p = Xml.newPullParser()
                p.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, false)
                p.setInput(input, null)
                // xml-id канала -> запись (только нужные)
                val wanted = HashMap<String, Entry>()
                var chId: String? = null; var chNames = ArrayList<String>(); var chIcon = ""
                var prog: Entry? = null; var pStart = 0L; var pStop = 0L; var title: String? = null; var desc: String? = null
                var ev = p.eventType
                while (ev != XmlPullParser.END_DOCUMENT) {
                    if (ev == XmlPullParser.START_TAG) when (p.name) {
                        "channel" -> { chId = p.getAttributeValue(null, "id"); chNames = ArrayList(); chIcon = "" }
                        "icon" -> if (chId != null && chIcon.isEmpty()) chIcon = (p.getAttributeValue(null, "src") ?: "").trim().take(500)
                        "display-name" -> if (chId != null) chNames += p.nextText().trim()
                        "programme" -> {
                            val id = p.getAttributeValue(null, "channel") ?: ""
                            prog = wanted[id] ?: if (daysById.containsKey(id.lowercase()) || daysByName.containsKey(norm(id)))
                                out.getOrPut(id) { Entry(id).also { it.days = daysOf(id, emptyList()) } }.also { wanted[id] = it } else null
                            val e = prog
                            if (e != null) {
                                pStart = time(p.getAttributeValue(null, "start"))
                                pStop = time(p.getAttributeValue(null, "stop"))
                                if (pStop <= pStart) pStop = pStart + 30 * 60_000L
                                // прошедшие — только на глубину архива; без архива — только идущая сейчас
                                val pastLimit = if (e.days > 0) now - e.days * DAY - DAY / 2 else now - 3600_000L
                                if (pStop < pastLimit || pStart > to || pStart == 0L) prog = null
                            }
                            title = null; desc = null
                        }
                        "title" -> if (prog != null && title == null) title = p.nextText().trim()
                        "desc" -> if (prog != null && desc == null && pStop > descFrom && pStart < descTo) desc = p.nextText().trim().take(300)
                    } else if (ev == XmlPullParser.END_TAG) when (p.name) {
                        "channel" -> {
                            val id = chId
                            if (id != null) {
                                val ns = chNames.map { norm(it) }.filter { it.isNotEmpty() }
                                if (daysById.containsKey(id.lowercase()) || ns.any { daysByName.containsKey(it) } || chNames.any { daysByName.containsKey(loose(it)) }) {
                                    val e = out.getOrPut(id) { Entry(id) }
                                    e.names += ns
                                    if (e.icon.isEmpty() && chIcon.startsWith("http", ignoreCase = true)) e.icon = chIcon
                                    e.days = maxOf(e.days, daysOf(id, ns))
                                    wanted[id] = e
                                }
                            }
                            chId = null
                        }
                        "programme" -> {
                            val e = prog
                            if (e != null) {
                                val t0 = title.orEmpty().ifEmpty { Lang.str(R.string.no_title) }.take(200)
                                val t = pool.getOrPut(t0) { t0 }
                                var at = -1
                                val d = desc
                                if (!d.isNullOrEmpty()) { at = descOut.size(); descOut.writeUTF(d) }
                                e.add(pStart, pStop, t, at)
                            }
                            prog = null
                        }
                    }
                    ev = p.next()
                }
            }
        } finally {
            resp.close()
        }
    }

    /** gzip и zip распознаём по первым байтам, а не по расширению ссылки. */
    private fun unpack(b: BufferedInputStream): InputStream {
        b.mark(4)
        val b0 = b.read(); val b1 = b.read()
        b.reset()
        return when {
            b0 == 0x1f && b1 == 0x8b -> BufferedInputStream(GZIPInputStream(b, 64 * 1024), 64 * 1024)
            b0 == 'P'.code && b1 == 'K'.code -> ZipInputStream(b).also { it.nextEntry ?: error("EPG: " + Lang.str(R.string.e_empty)) }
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
    // Формат: версия, время, gen; таблица названий; затем каналы: id, имена, передачи (начало, конец, № названия, место описания).

    private fun writeCache(ctx: Context, list: List<Named>, gen: Long) {
        val tmp = File(cache(ctx).path + ".tmp")
        val index = HashMap<String, Int>()
        val table = ArrayList<String>()
        for (e in list) for (t in e.track.titles) if (!index.containsKey(t)) { index[t] = table.size; table += t }
        DataOutputStream(tmp.outputStream().buffered(64 * 1024)).use { o ->
            o.writeInt(VERSION); o.writeLong(System.currentTimeMillis()); o.writeLong(gen)
            o.writeInt(table.size); table.forEach { o.writeUTF(it) }
            o.writeInt(list.size)
            for (e in list) {
                o.writeUTF(e.id.take(500)); o.writeInt(e.names.size); e.names.forEach { o.writeUTF(it.take(500)) }
                val t = e.track
                o.writeUTF(t.icon)
                o.writeInt(t.size)
                for (i in 0 until t.size) { o.writeLong(t.starts[i]); o.writeLong(t.stops[i]); o.writeInt(index[t.titles[i]]!!); o.writeInt(t.descs[i]) }
            }
        }
        if (!tmp.renameTo(cache(ctx))) { cache(ctx).delete(); tmp.renameTo(cache(ctx)) }
    }

    private fun readCache(ctx: Context) {
        val f = cache(ctx)
        if (!f.exists()) return
        runCatching {
            DataInputStream(f.inputStream().buffered(64 * 1024)).use { i ->
                if (i.readInt() != VERSION) { f.delete(); return }
                val time = i.readLong()
                val gen = i.readLong()
                val table = Array(i.readInt()) { i.readUTF() }
                val n = i.readInt()
                val list = ArrayList<Named>(n)
                repeat(n) {
                    val id = i.readUTF()
                    val names = HashSet<String>()
                    repeat(i.readInt()) { names += i.readUTF() }
                    val icon = i.readUTF()
                    val k = i.readInt()
                    val st = LongArray(k); val sp = LongArray(k); val ti = arrayOfNulls<String>(k); val de = IntArray(k)
                    for (j in 0 until k) { st[j] = i.readLong(); sp[j] = i.readLong(); ti[j] = table[i.readInt()]; de[j] = i.readInt() }
                    @Suppress("UNCHECKED_CAST")
                    list += Named(id, names, Track(st, sp, ti as Array<String>, de, gen, icon))
                }
                swap(list)
                updatedAt = time
            }
        }.onFailure { f.delete() }
    }

    /** Плейлист сменился — пересчитать, сколько каналов имеют программу. */
    fun recount() { channelsWithEpg = Playlist.channels.count { programmes(it).isNotEmpty() } }
}

package com.mytv.player

import java.util.Calendar

/**
 * Ссылка на архив канала (catchup) — как её понимают популярные плееры (Kodi IPTV Simple, TiviMate, OTT Navigator).
 *
 * Атрибуты в плейлисте:  catchup="default|append|shift|flussonic|xc"  catchup-source="..."  catchup-days="7"
 * Подстановки в catchup-source:
 *   {utc} {start} ${start}         — начало (unix-секунды)
 *   {utcend} {end} ${end}          — конец
 *   {lutc} {now} ${now} {timestamp} — сейчас
 *   {duration} {offset}            — длительность и «сколько назад», в секундах;  {duration:60} — в минутах
 *   {Y} {m} {d} {H} {M} {S}        — дата и время начала по частям
 *   {utc:Y-m-d H:M:S}, {end:YmdHMS} — дата в своём формате
 */
object Catchup {

    fun url(ch: Channel, startMs: Long, endMs: Long, nowMs: Long = System.currentTimeMillis()): String {
        val base = ch.url
        val src = ch.catchupSource
        val tpl = when (ch.catchup) {
            "default" -> if (src.startsWith("http", true)) src else base + src
            "append" -> base + src.ifEmpty { if ('?' in base) "&utc={utc}&lutc={lutc}" else "?utc={utc}&lutc={lutc}" }
            "flussonic", "flussonic-hls", "flussonic-ts", "fs" -> flussonic(base) ?: shift(base)
            "xc" -> xc(base) ?: shift(base)
            else -> if (src.isNotEmpty() && src.contains('{')) (if (src.startsWith("http", true)) src else base + src) else shift(base)
        }
        return fill(tpl, startMs / 1000, endMs / 1000, nowMs / 1000)
    }

    private fun shift(base: String) = base + (if ('?' in base) "&" else "?") + "utc={utc}&lutc={lutc}"

    // http://host/channel/index.m3u8?token=1  ->  http://host/channel/index-{start}-{duration}.m3u8?token=1
    // http://host/channel/mpegts?token=1      ->  http://host/channel/timeshift_abs-{start}.ts?token=1
    private val FS = Regex("""^(https?://[^/]+)/(.*)/([^/]*?)(mpegts|\.m3u8)(\?.*)?$""", RegexOption.IGNORE_CASE)
    private fun flussonic(u: String): String? {
        val m = FS.find(u) ?: return null
        val (host, id, list, type, q) = m.destructured
        return if (type.equals("mpegts", true)) "$host/$id/timeshift_abs-{start}.ts$q"
        else "$host/$id/${list.ifEmpty { "index" }}-{start}-{duration}.m3u8$q"
    }

    // Xtream Codes: http://host:port/(live/)user/pass/123(.ts|.m3u8) -> http://host:port/timeshift/user/pass/{минуты}/{Y-m-d:H-M}/123.ts
    private val XC = Regex("""^(https?://[^/]+)/(?:live/)?([^/]+)/([^/]+)/(\d+)(?:\.(\w+))?(\?.*)?$""", RegexOption.IGNORE_CASE)
    private fun xc(u: String): String? {
        val m = XC.find(u) ?: return null
        val (host, user, pass, id, ext, q) = m.destructured
        return "$host/timeshift/$user/$pass/{duration:60}/{Y}-{m}-{d}:{H}-{M}/$id.${ext.ifEmpty { "ts" }}$q"
    }

    private val VAR = Regex("""\$?\{(\(\w\))?([A-Za-z]+)(?::([^}]*))?\}""")

    fun fill(tpl: String, start: Long, end: Long, now: Long): String {
        val dur = (end - start).coerceAtLeast(60)
        val offset = (now - start).coerceAtLeast(0)
        return VAR.replace(tpl) { m ->
            val name = m.groupValues[2]
            val arg = m.groupValues[3]
            val prefix = m.groupValues[1] // ${(b)...} = начало, ${(e)...} = конец
            if (prefix.isNotEmpty()) return@replace date(if (prefix == "(e)") end else start, name + (if (arg.isNotEmpty()) ":$arg" else ""))
            val value: Long? = when (name.lowercase()) {
                "utc", "start", "timestamp_start" -> start
                "utcend", "end" -> end
                "lutc", "now", "timestamp", "current" -> now
                "duration" -> dur
                "offset" -> offset
                else -> null
            }
            when {
                // одиночные буквы даты: {Y} {m} {d} {H} {M} {S}
                value == null && name.length == 1 -> date(start, name)
                value == null -> m.value
                arg.isEmpty() -> value.toString()
                arg.all { it.isDigit() } -> (value / maxOf(1, arg.toLong())).toString()
                else -> date(value, arg)
            }
        }
    }

    /** Формат даты из букв Y m d H M S (местное время устройства). */
    private fun date(sec: Long, fmt: String): String {
        val c = Calendar.getInstance().apply { timeInMillis = sec * 1000 }
        val b = StringBuilder()
        for (ch in fmt) b.append(
            when (ch) {
                'Y' -> c.get(Calendar.YEAR).toString()
                'y' -> "%02d".format(c.get(Calendar.YEAR) % 100)
                'm' -> "%02d".format(c.get(Calendar.MONTH) + 1)
                'd' -> "%02d".format(c.get(Calendar.DAY_OF_MONTH))
                'H' -> "%02d".format(c.get(Calendar.HOUR_OF_DAY))
                'M' -> "%02d".format(c.get(Calendar.MINUTE))
                'S' -> "%02d".format(c.get(Calendar.SECOND))
                else -> ch.toString()
            }
        )
        return b.toString()
    }
}

package com.mytv.player

import android.content.Context
import java.io.File

data class Channel(
    val number: Int,
    val name: String,
    val group: String,
    val url: String,
    val logo: String,
    val userAgent: String,
    val referrer: String,
    /** Для телепрограммы: tvg-id и tvg-name из плейлиста. */
    val tvgId: String = "",
    val tvgName: String = "",
    /** Архив: тип (default/append/shift/flussonic/xc…), шаблон ссылки и сколько дней хранится. */
    val catchup: String = "",
    val catchupSource: String = "",
    val catchupDays: Int = 0,
    /** Сдвиг телепрограммы в часах (tvg-shift). */
    val tvgShift: Float = 0f,
) {
    val hasArchive get() = catchup.isNotEmpty()
}

/** Плейлист устройства: разбор M3U/M3U8, файл на диске, избранное. */
object Playlist {

    /** Группа каналов без категории. Имя не переводим: по нему владелец скрывает группы и работает PIN; для показа — [groupName]. */
    private const val NO_GROUP = "Без категории"
    fun groupName(g: String) = if (g == NO_GROUP) Lang.str(R.string.no_group) else g

    var channels: List<Channel> = emptyList()
        private set

    /** Ссылки на телепрограмму, вшитые в плейлист (#EXTM3U url-tvg="..."). */
    var epgUrls: List<String> = emptyList()
        private set

    fun file(ctx: Context) = File(ctx.filesDir, "playlist.m3u")

    /** Прочитать сохранённый плейлист. Возвращает false, если его нет. */
    fun loadFromDisk(ctx: Context): Boolean {
        val f = file(ctx)
        if (!f.exists() || f.length() == 0L) return false
        // группы, которые владелец скрыл в админ-панели (конструктор групп)
        val hidden = Server.hidden(ctx)
        val text = f.readText()
        epgUrls = headerEpg(text)
        channels = parse(text)
            .filter { it.group !in hidden }
            .mapIndexed { i, ch -> if (ch.number == i + 1) ch else ch.copy(number = i + 1) }
        return channels.isNotEmpty()
    }

    fun clear(ctx: Context) {
        file(ctx).delete()
        channels = emptyList()
        epgUrls = emptyList()
    }

    private val ATTR = Regex("""([\w-]+)="([^"]*)"""")
    private const val BOM = "﻿"

    private fun attrs(s: String) = ATTR.findAll(s).associate { it.groupValues[1].lowercase() to it.groupValues[2] }

    /** url-tvg / x-tvg-url из заголовка; там может быть несколько ссылок через запятую. */
    fun headerEpg(text: String): List<String> {
        val h = text.lineSequence().take(30).map { it.trim().removePrefix(BOM) }
            .firstOrNull { it.startsWith("#EXTM3U", ignoreCase = true) } ?: return emptyList()
        val a = attrs(h)
        return listOfNotNull(a["url-tvg"], a["x-tvg-url"])
            .flatMap { it.split(',') }.map { it.trim() }
            .filter { it.startsWith("http", ignoreCase = true) }.distinct()
    }

    private fun isOff(v: String) = v.isBlank() || v.trim().lowercase() in setOf("no", "off", "none", "0", "false", "disabled")

    fun parse(text: String): List<Channel> {
        val out = ArrayList<Channel>()
        var name = ""; var group = ""; var logo = ""; var ua = ""; var ref = ""; var extgrp = ""
        var tvgId = ""; var tvgName = ""; var cType = ""; var cSrc = ""; var cDays = 0; var shift = 0f
        // общие настройки архива из заголовка #EXTM3U
        var hType = ""; var hSrc = ""; var hDays = 0; var hShift = 0f
        var pending = false
        for (raw in text.lineSequence()) {
            val line = raw.trim().removePrefix(BOM)
            if (line.isEmpty()) continue
            when {
                line.startsWith("#EXTM3U", ignoreCase = true) -> {
                    val a = attrs(line)
                    hType = (a["catchup"] ?: a["catchup-type"]).orEmpty().let { if (isOff(it)) "" else it.trim().lowercase() }
                    hSrc = a["catchup-source"].orEmpty()
                    hDays = (a["catchup-days"] ?: a["tvg-rec"] ?: a["timeshift"])?.toIntOrNull() ?: 0
                    hShift = a["tvg-shift"]?.toFloatOrNull() ?: 0f
                    if (hType.isEmpty() && hSrc.isNotEmpty()) hType = "default"
                }
                line.startsWith("#EXTINF", ignoreCase = true) -> {
                    val comma = findTitleComma(line)
                    val head = if (comma >= 0) line.substring(0, comma) else line
                    name = if (comma >= 0) line.substring(comma + 1).trim() else ""
                    val a = attrs(head)
                    group = a["group-title"].orEmpty()
                    logo = a["tvg-logo"].orEmpty()
                    ua = a["http-user-agent"] ?: a["user-agent"].orEmpty()
                    ref = a["http-referrer"] ?: a["http-referer"].orEmpty()
                    if (name.isEmpty()) name = a["tvg-name"].orEmpty()
                    tvgId = a["tvg-id"].orEmpty().trim()
                    tvgName = a["tvg-name"].orEmpty().trim()
                    val t = a["catchup"] ?: a["catchup-type"]
                    cSrc = a["catchup-source"] ?: hSrc
                    cDays = (a["catchup-days"] ?: a["tvg-rec"] ?: a["timeshift"])?.toIntOrNull() ?: hDays
                    cType = when {
                        t != null -> if (isOff(t)) "" else t.trim().lowercase()
                        hType.isNotEmpty() -> hType
                        cDays > 0 -> "shift" // указаны только дни архива — самый частый вариант
                        else -> ""
                    }
                    if (cType == "default" && cSrc.isEmpty()) cType = "shift"
                    shift = a["tvg-shift"]?.toFloatOrNull() ?: hShift
                    extgrp = ""
                    pending = true
                }
                line.startsWith("#EXTGRP:", ignoreCase = true) -> extgrp = line.substringAfter(':').trim()
                line.startsWith("#EXTVLCOPT:", ignoreCase = true) -> {
                    val opt = line.substringAfter(':')
                    val k = opt.substringBefore('=').trim().lowercase()
                    val v = opt.substringAfter('=', "").trim()
                    if (k == "http-user-agent") ua = v
                    if (k == "http-referrer" || k == "http-referer") ref = v
                }
                line.startsWith("#") -> Unit
                else -> {
                    if (!pending) {
                        name = line.substringAfterLast('/').ifEmpty { line }
                        tvgId = ""; tvgName = ""; cType = hType; cSrc = hSrc; cDays = hDays; shift = hShift
                    }
                    val g = group.ifEmpty { extgrp }.ifEmpty { NO_GROUP }
                    val days = if (cType.isEmpty()) 0 else cDays.takeIf { it > 0 } ?: 7
                    out += Channel(out.size + 1, name.ifEmpty { Lang.str(R.string.channel_n, out.size + 1) }, g, line, logo, ua, ref,
                        tvgId, tvgName, cType, cSrc, days, shift)
                    name = ""; group = ""; logo = ""; ua = ""; ref = ""; extgrp = ""
                    tvgId = ""; tvgName = ""; cType = ""; cSrc = ""; cDays = 0; shift = 0f
                    pending = false
                }
            }
        }
        return out
    }

    /** Запятая перед названием канала: первая запятая вне кавычек. */
    private fun findTitleComma(line: String): Int {
        var q = false
        for (i in line.indices) {
            val c = line[i]
            if (c == '"') q = !q else if (c == ',' && !q) return i
        }
        return -1
    }

    // ---------- избранное ----------

    private fun prefs(ctx: Context) = ctx.getSharedPreferences("favorites", Context.MODE_PRIVATE)

    fun favorites(ctx: Context): Set<String> = prefs(ctx).getStringSet("urls", emptySet()) ?: emptySet()

    fun toggleFavorite(ctx: Context, ch: Channel): Boolean {
        val s = favorites(ctx).toMutableSet()
        val now = if (s.remove(ch.url)) false else { s.add(ch.url); true }
        prefs(ctx).edit().putStringSet("urls", s).apply()
        return now
    }

    var lastUrl: String? = null
    /** Канал, который смотрели перед текущим (кнопка «предыдущий канал»). */
    var prevUrl: String? = null
    fun saveLast(ctx: Context, ch: Channel) {
        if (ch.url == lastUrl) return
        if (lastUrl != null) prevUrl = lastUrl
        lastUrl = ch.url
        val recent = (listOf(ch.url) + recents(ctx)).distinct().take(30)
        ctx.getSharedPreferences("pro_tv", Context.MODE_PRIVATE).edit().putString("last", ch.url).putString("prev", prevUrl)
            .putString("recent", recent.joinToString("\n")).apply()
    }
    /** Адреса недавних каналов, последний — первым. */
    fun recents(ctx: Context): List<String> =
        (ctx.getSharedPreferences("pro_tv", Context.MODE_PRIVATE).getString("recent", "") ?: "").split('\n').filter { it.isNotEmpty() }
    fun readPrev(ctx: Context): String? =
        ctx.getSharedPreferences("pro_tv", Context.MODE_PRIVATE).getString("prev", null)
    fun readLast(ctx: Context): String? =
        ctx.getSharedPreferences("pro_tv", Context.MODE_PRIVATE).getString("last", null)
}

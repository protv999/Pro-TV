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
)

/** Плейлист устройства: разбор M3U/M3U8, файл на диске, избранное. */
object Playlist {

    var channels: List<Channel> = emptyList()
        private set

    fun file(ctx: Context) = File(ctx.filesDir, "playlist.m3u")

    /** Прочитать сохранённый плейлист. Возвращает false, если его нет. */
    fun loadFromDisk(ctx: Context): Boolean {
        val f = file(ctx)
        if (!f.exists() || f.length() == 0L) return false
        // группы, которые владелец скрыл в админ-панели (конструктор групп)
        val hidden = Server.hidden(ctx)
        channels = parse(f.readText())
            .filter { it.group !in hidden }
            .mapIndexed { i, ch -> if (ch.number == i + 1) ch else ch.copy(number = i + 1) }
        return channels.isNotEmpty()
    }

    fun clear(ctx: Context) {
        file(ctx).delete()
        channels = emptyList()
    }

    private val ATTR = Regex("""([\w-]+)="([^"]*)"""")

    fun parse(text: String): List<Channel> {
        val out = ArrayList<Channel>()
        var name = ""; var group = ""; var logo = ""; var ua = ""; var ref = ""; var extgrp = ""
        var pending = false
        for (raw in text.lineSequence()) {
            val line = raw.trim().removePrefix("﻿")
            if (line.isEmpty()) continue
            when {
                line.startsWith("#EXTINF", ignoreCase = true) -> {
                    val comma = findTitleComma(line)
                    val head = if (comma >= 0) line.substring(0, comma) else line
                    name = if (comma >= 0) line.substring(comma + 1).trim() else ""
                    val attrs = ATTR.findAll(head).associate { it.groupValues[1].lowercase() to it.groupValues[2] }
                    group = attrs["group-title"].orEmpty()
                    logo = attrs["tvg-logo"].orEmpty()
                    ua = attrs["http-user-agent"] ?: attrs["user-agent"].orEmpty()
                    ref = attrs["http-referrer"] ?: attrs["http-referer"].orEmpty()
                    if (name.isEmpty()) name = attrs["tvg-name"].orEmpty()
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
                    if (!pending) name = line.substringAfterLast('/').ifEmpty { line }
                    val g = group.ifEmpty { extgrp }.ifEmpty { "Без категории" }
                    out += Channel(out.size + 1, name.ifEmpty { "Канал ${out.size + 1}" }, g, line, logo, ua, ref)
                    name = ""; group = ""; logo = ""; ua = ""; ref = ""; extgrp = ""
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
    fun saveLast(ctx: Context, ch: Channel) {
        lastUrl = ch.url
        ctx.getSharedPreferences("pro_tv", Context.MODE_PRIVATE).edit().putString("last", ch.url).apply()
    }
    fun readLast(ctx: Context): String? =
        ctx.getSharedPreferences("pro_tv", Context.MODE_PRIVATE).getString("last", null)
}

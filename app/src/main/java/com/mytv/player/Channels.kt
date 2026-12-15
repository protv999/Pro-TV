package com.mytv.player

import android.content.Context
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

data class Channel(
    val name: String,
    val group: String,
    val url: String,
)

/**
 * Загрузка списка каналов.
 *
 * Порядок: сначала пробуем свежий файл с GitHub (CHANNELS_URL),
 * если нет интернета — берём последнюю сохранённую копию,
 * если её тоже нет — встроенный файл assets/channels.json.
 *
 * Чтобы менять каналы без новой версии приложения, вы как администратор
 * просто редактируете channels.json в своём репозитории на GitHub.
 */
object Channels {

    // Адрес файла со списком каналов в вашем репозитории на GitHub.
    const val CHANNELS_URL =
        "https://raw.githubusercontent.com/protv999/Pro-TV/main/channels.json"

    /** Текущий список, общий для экранов приложения. */
    var list: List<Channel> = emptyList()
        private set

    /** Откуда взят список: "сеть", "кэш" или "встроенный". Показываем на экране. */
    var source: String = ""
        private set

    /** Вызывать НЕ из главного потока (там сетевой запрос). */
    fun load(context: Context) {
        val cache = File(context.filesDir, "channels.json")

        val fromNet = runCatching { download(CHANNELS_URL) }.getOrNull()
            ?.let { text -> runCatching { parse(text) }.getOrNull()?.let { text to it } }

        if (fromNet != null && fromNet.second.isNotEmpty()) {
            cache.writeText(fromNet.first)
            list = fromNet.second
            source = "сеть"
            return
        }

        val fromCache = runCatching { parse(cache.readText()) }.getOrNull()
        if (!fromCache.isNullOrEmpty()) {
            list = fromCache
            source = "кэш"
            return
        }

        list = parse(context.assets.open("channels.json").bufferedReader().readText())
        source = "встроенный"
    }

    private fun download(address: String): String {
        val conn = URL(address).openConnection() as HttpURLConnection
        conn.connectTimeout = 8000
        conn.readTimeout = 8000
        conn.useCaches = false
        try {
            if (conn.responseCode != 200) error("HTTP ${conn.responseCode}")
            return conn.inputStream.bufferedReader().readText()
        } finally {
            conn.disconnect()
        }
    }

    private fun parse(text: String): List<Channel> {
        val arr = JSONObject(text).getJSONArray("channels")
        return (0 until arr.length()).map { i ->
            val o = arr.getJSONObject(i)
            Channel(
                name = o.getString("name"),
                group = o.optString("group", ""),
                url = o.getString("url"),
            )
        }.filter { it.url.isNotBlank() }
    }
}

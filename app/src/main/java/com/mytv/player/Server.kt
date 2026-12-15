package com.mytv.player

import android.content.Context
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.security.SecureRandom

/** Связь с сервером Pro-TV: код устройства и адрес плейлиста. Все функции — не в главном потоке. */
object Server {

    data class State(val code: String, val ready: Boolean, val name: String, val url: String, val updated: Long)

    private const val PREFS = "pro_tv"

    /** Постоянный номер устройства (32 hex), создаётся один раз. */
    fun deviceId(ctx: Context): String {
        val sp = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        sp.getString("device_id", null)?.let { return it }
        val b = ByteArray(16).also { SecureRandom().nextBytes(it) }
        val id = b.joinToString("") { "%02x".format(it) }
        sp.edit().putString("device_id", id).apply()
        return id
    }

    fun savedCode(ctx: Context): String? =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString("code", null)

    private fun saveCode(ctx: Context, code: String) =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString("code", code).apply()

    /** Узнать состояние; если сервер не знает устройство — зарегистрировать и получить новый код. */
    fun state(ctx: Context): State {
        val id = deviceId(ctx)
        val (status, body) = http("GET", "${BuildConfig.SERVER_URL}/api/state?id=$id")
        if (status == 404) {
            val (s2, b2) = http("POST", "${BuildConfig.SERVER_URL}/api/register", """{"id":"$id"}""")
            if (s2 != 200) error("сервер ответил $s2")
            val code = JSONObject(b2).getString("code")
            saveCode(ctx, code)
            return State(code, false, "", "", 0)
        }
        if (status != 200) error("сервер ответил $status")
        val j = JSONObject(body)
        val st = State(j.getString("code"), j.optBoolean("ready"), j.optString("name"), j.optString("url"), j.optLong("updated"))
        saveCode(ctx, st.code)
        return st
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

    private fun open(url: String): HttpURLConnection {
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

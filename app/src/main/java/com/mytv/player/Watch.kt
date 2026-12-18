package com.mytv.player

import android.content.Context
import androidx.media3.common.Player
import org.json.JSONArray

/**
 * История просмотров для админ-панели: какой канал, когда начали и сколько смотрели.
 *
 * Плееры (окошко в списке и полноэкранный) сообщают, что сейчас показывается, через [attach]/[stop].
 * Законченные просмотры копятся в настройках и уходят на сервер вместе с обычной проверкой (раз в 5 минут),
 * а текущий отправляется с растущей длительностью. Короткие (меньше 20 секунд) — это перелистывание, их не пишем.
 */
object Watch {
    private const val PREFS = "watch"
    private const val MIN_SEC = 20
    private const val MERGE_GAP = 60_000L // тот же канал снова в течение минуты — продолжение (окошко → весь экран, обрыв)
    private const val MAX_QUEUE = 500

    private var label: String? = null
    private var start = 0L
    private var owner: Any? = null

    /** Следить за плеером: [label] — название канала (или null, если ничего не показывается). */
    fun attach(ctx: Context, p: Player, label: () -> String?) {
        val app = ctx.applicationContext
        p.addListener(object : Player.Listener {
            override fun onEvents(player: Player, events: Player.Events) {
                val on = player.playWhenReady &&
                    (player.playbackState == Player.STATE_READY || player.playbackState == Player.STATE_BUFFERING)
                set(app, p, if (on) label() else null)
            }
        })
    }

    /** Плеер [p] закрыт — просмотр закончен. */
    @Synchronized fun stop(ctx: Context, p: Player?) {
        if (p != null && owner !== p) return
        set(ctx.applicationContext, p, null)
    }

    @Synchronized private fun set(ctx: Context, p: Player?, name: String?) {
        if (name != null) owner = p
        else if (owner !== p && p != null) return // другой плеер уже показывает свой канал
        if (name == label) return
        val now = System.currentTimeMillis()
        label?.let { finish(ctx, it, start, now) }
        label = name
        start = now
        if (name == null) owner = null
    }

    private fun finish(ctx: Context, ch: String, from: Long, to: Long) {
        val q = queue(ctx)
        // продолжение того же канала после короткого перерыва — одна запись
        val last = if (q.length() > 0) q.getJSONArray(q.length() - 1) else null
        if (last != null && last.getString(0) == ch && from - (last.getLong(1) + last.getLong(2) * 1000) < MERGE_GAP) {
            last.put(2, (to - last.getLong(1)) / 1000)
        } else {
            val sec = (to - from) / 1000
            if (sec < MIN_SEC) return
            q.put(JSONArray().put(ch).put(from).put(sec))
        }
        while (q.length() > MAX_QUEUE) q.remove(0)
        save(ctx, q)
    }

    private fun queue(ctx: Context): JSONArray =
        runCatching { JSONArray(ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString("q", "[]")) }.getOrDefault(JSONArray())

    private fun save(ctx: Context, q: JSONArray) =
        ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString("q", q.toString()).apply()

    /**
     * Что отправить на сервер: накопленные просмотры + текущий (если смотрят дольше 20 секунд).
     * Возвращает null, если нечего; [sent] — сколько записей очереди уйдёт (их убирает [sent]).
     */
    @Synchronized fun pending(ctx: Context): Pair<JSONArray, Int>? {
        val q = queue(ctx)
        val n = q.length()
        val out = JSONArray()
        for (i in 0 until n) out.put(q.getJSONArray(i))
        val cur = label
        if (cur != null) {
            val now = System.currentTimeMillis()
            // текущий может продолжать последнюю запись очереди — тогда отправляем её с новой длительностью
            val last = if (n > 0) out.getJSONArray(n - 1) else null
            if (last != null && last.getString(0) == cur && start - (last.getLong(1) + last.getLong(2) * 1000) < MERGE_GAP) {
                out.put(n - 1, JSONArray().put(cur).put(last.getLong(1)).put((now - last.getLong(1)) / 1000))
            } else if ((now - start) / 1000 >= MIN_SEC) {
                out.put(JSONArray().put(cur).put(start).put((now - start) / 1000))
            }
        }
        return if (out.length() == 0) null else out to n
    }

    /** Первые [n] записей очереди дошли до сервера. */
    @Synchronized fun sent(ctx: Context, n: Int) {
        if (n <= 0) return
        val q = queue(ctx)
        // последнюю отправленную оставляем, если её ещё может продолжить текущий просмотр того же канала
        val keepLast = label != null && n == q.length() && q.getJSONArray(n - 1).getString(0) == label
        val drop = if (keepLast) n - 1 else n
        val rest = JSONArray()
        for (i in drop until q.length()) rest.put(q.getJSONArray(i))
        save(ctx, rest)
    }
}

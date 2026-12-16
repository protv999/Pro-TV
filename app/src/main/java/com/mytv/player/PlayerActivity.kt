package com.mytv.player

import android.app.Activity
import android.os.Bundle
import android.view.KeyEvent
import android.view.WindowManager
import android.widget.TextView
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView

/**
 * Полноэкранный просмотр канала.
 * На пульте: вверх/вниз (или CH+/CH-) — переключение каналов внутри выбранной категории.
 */
@UnstableApi
class PlayerActivity : Activity() {

    companion object {
        const val EXTRA_INDEX = "index"
        /** Каналы категории, из которой открыли просмотр. */
        var list: List<Channel> = emptyList()
    }

    private var player: ExoPlayer? = null
    private lateinit var playerView: PlayerView
    private lateinit var title: TextView
    private var index = 0
    private val handler = android.os.Handler(android.os.Looper.getMainLooper())

    /** Отметка на сервере «смотрит такой-то канал»: через 15 с после переключения и потом раз в 5 минут. */
    private val ping = object : Runnable {
        override fun run() {
            val ctx = applicationContext
            val name = current().name
            Thread { runCatching { Server.state(ctx, name) } }.start()
            handler.postDelayed(this, 5 * 60_000L)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContentView(R.layout.activity_player)
        playerView = findViewById(R.id.player_view)
        title = findViewById(R.id.channel_title)
        index = savedInstanceState?.getInt(EXTRA_INDEX) ?: intent.getIntExtra(EXTRA_INDEX, 0)
        // процесс был перезапущен системой — список пуст, вернёмся к главному экрану
        if (list.isEmpty()) finish()
    }

    override fun onStart() {
        super.onStart()
        if (list.isEmpty()) return
        val p = Playback.create(this)
        p.addListener(object : Player.Listener {
            override fun onPlayerError(error: PlaybackException) {
                title.animate().cancel()
                title.text = getString(R.string.play_error, current().name)
                title.alpha = 1f
            }
        })
        playerView.player = p
        player = p
        playChannel()
    }

    override fun onStop() {
        super.onStop()
        handler.removeCallbacks(ping)
        playerView.player = null
        player?.release()
        player = null
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putInt(EXTRA_INDEX, index)
    }

    private fun current() = list[index.coerceIn(0, list.size - 1)]

    private fun playChannel() {
        val p = player ?: return
        val ch = current()
        Playlist.saveLast(this, ch)
        Playback.play(this, p, ch)
        showTitle("${ch.number}. ${ch.name}")
        handler.removeCallbacks(ping)
        handler.postDelayed(ping, 15_000L)
    }

    private fun showTitle(text: String) {
        title.text = text
        title.animate().cancel()
        title.alpha = 1f
        title.animate().alpha(0f).setStartDelay(3000).setDuration(500).start()
    }

    private fun switchBy(delta: Int) {
        val n = list.size
        if (n == 0) return
        index = (index + delta + n) % n
        playChannel()
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        when (keyCode) {
            KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_CHANNEL_UP -> { switchBy(-1); return true }
            KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_CHANNEL_DOWN -> { switchBy(1); return true }
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_INFO -> { showTitle("${current().number}. ${current().name}"); return true }
        }
        return super.onKeyDown(keyCode, event)
    }
}

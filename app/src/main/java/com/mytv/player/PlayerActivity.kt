package com.mytv.player

import android.app.Activity
import android.os.Bundle
import android.view.KeyEvent
import android.view.WindowManager
import android.widget.TextView
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView

/**
 * Полноэкранный просмотр канала.
 * На пульте: вверх/вниз (или CH+/CH-) — переключение каналов.
 */
class PlayerActivity : Activity() {

    companion object {
        const val EXTRA_INDEX = "index"
    }

    private var player: ExoPlayer? = null
    private lateinit var playerView: PlayerView
    private lateinit var title: TextView
    private var index = 0

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContentView(R.layout.activity_player)
        playerView = findViewById(R.id.player_view)
        title = findViewById(R.id.channel_title)
        index = savedInstanceState?.getInt(EXTRA_INDEX)
            ?: intent.getIntExtra(EXTRA_INDEX, 0)

        if (Channels.list.isEmpty()) {
            // Процесс был перезапущен системой — список пуст, вернёмся к главному экрану.
            finish()
        }
    }

    override fun onStart() {
        super.onStart()
        if (Channels.list.isEmpty()) return
        val p = ExoPlayer.Builder(this).build()
        p.addListener(object : Player.Listener {
            override fun onPlayerError(error: PlaybackException) {
                title.text = getString(R.string.play_error, currentChannel().name)
                title.alpha = 1f
            }
        })
        playerView.player = p
        player = p
        playChannel()
    }

    override fun onStop() {
        super.onStop()
        playerView.player = null
        player?.release()
        player = null
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putInt(EXTRA_INDEX, index)
    }

    private fun currentChannel() = Channels.list[index]

    private fun playChannel() {
        val p = player ?: return
        val ch = currentChannel()
        p.setMediaItem(MediaItem.fromUri(ch.url))
        p.prepare()
        p.playWhenReady = true
        showTitle("${index + 1}. ${ch.name}")
    }

    private fun showTitle(text: String) {
        title.text = text
        title.animate().cancel()
        title.alpha = 1f
        title.animate().alpha(0f).setStartDelay(3000).setDuration(500).start()
    }

    private fun switchBy(delta: Int) {
        val n = Channels.list.size
        if (n == 0) return
        index = (index + delta + n) % n
        playChannel()
    }

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        when (keyCode) {
            KeyEvent.KEYCODE_DPAD_UP, KeyEvent.KEYCODE_CHANNEL_UP -> { switchBy(-1); return true }
            KeyEvent.KEYCODE_DPAD_DOWN, KeyEvent.KEYCODE_CHANNEL_DOWN -> { switchBy(1); return true }
        }
        return super.onKeyDown(keyCode, event)
    }
}

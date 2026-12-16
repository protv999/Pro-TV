package com.mytv.player

import android.content.Context
import androidx.media3.common.MediaItem
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory

/** Запуск канала в плеере с заголовками из плейлиста (User-Agent, Referer). */
@UnstableApi
object Playback {
    fun create(ctx: Context): ExoPlayer = ExoPlayer.Builder(ctx)
        .setSeekBackIncrementMs(10_000)
        .setSeekForwardIncrementMs(10_000)
        .build()

    /** [url] — прямой эфир канала или ссылка на архив (см. [Catchup]). */
    fun play(ctx: Context, p: ExoPlayer, ch: Channel, url: String = ch.url) {
        val http = DefaultHttpDataSource.Factory()
            .setAllowCrossProtocolRedirects(true)
            .setUserAgent(ch.userAgent.ifEmpty { "Pro-TV/${BuildConfig.VERSION_NAME}" })
        if (ch.referrer.isNotEmpty()) http.setDefaultRequestProperties(mapOf("Referer" to ch.referrer))
        val source = DefaultMediaSourceFactory(ctx).setDataSourceFactory(http)
            .createMediaSource(MediaItem.fromUri(url))
        p.setMediaSource(source)
        p.prepare()
        p.playWhenReady = true
    }
}

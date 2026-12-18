package com.mytv.player

import android.content.Context
import androidx.media3.common.MediaItem
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.DefaultLoadControl
import androidx.media3.exoplayer.DefaultRenderersFactory
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.mediacodec.MediaCodecSelector
import androidx.media3.exoplayer.source.DefaultMediaSourceFactory
import androidx.media3.exoplayer.trackselection.DefaultTrackSelector

/** Запуск канала в плеере с заголовками из плейлиста (User-Agent, Referer). */
@UnstableApi
object Playback {
    /**
     * [preview] — маленькое окошко в списке каналов: там берём качество не выше Full HD,
     * чтобы UHD-каналы не нагружали приставку ради картинки размером с открытку.
     */
    fun create(ctx: Context, preview: Boolean = false): ExoPlayer {
        // Если основной (аппаратный) декодер не справился — пробуем другой, а не падаем.
        // Медленные программные декодеры Google — в конец списка: если у устройства есть другой
        // (аппаратный или, как в BlueStacks, FFmpeg), берём его. Иначе UHD не успевает декодироваться.
        val codecs = MediaCodecSelector { mime, secure, tunneling ->
            MediaCodecSelector.DEFAULT.getDecoderInfos(mime, secure, tunneling).sortedBy { if (slow(it.name)) 1 else 0 }
        }
        val renderers = DefaultRenderersFactory(ctx)
            .setMediaCodecSelector(codecs)
            .setEnableDecoderFallback(true)

        // Качество не больше, чем умеет экран и декодер приставки.
        val selector = DefaultTrackSelector(ctx).apply {
            setParameters(buildUponParameters().apply {
                setViewportSizeToPhysicalDisplaySize(ctx, true)
                if (preview) setMaxVideoSize(1920, 1080)
            })
        }

        // Ограничиваем память под буфер. По умолчанию плеер может занять ~130 МБ —
        // на 4K-потоке с большим битрейтом это переполняет память приставки и приложение вылетает.
        val load = DefaultLoadControl.Builder()
            .setBufferDurationsMs(
                15_000,  // минимум в буфере
                30_000,  // максимум в буфере
                2_000,   // сколько набрать перед стартом
                4_000)   // сколько набрать после подвисания
            .setTargetBufferBytes(if (preview) 24 * 1024 * 1024 else 64 * 1024 * 1024)
            .setPrioritizeTimeOverSizeThresholds(false)
            .build()

        return ExoPlayer.Builder(ctx, renderers)
            .setTrackSelector(selector)
            .setLoadControl(load)
            .setSeekBackIncrementMs(10_000)
            .setSeekForwardIncrementMs(10_000)
            .build()
    }

    private fun slow(name: String): Boolean {
        val n = name.lowercase()
        return n.startsWith("omx.google.") || n.startsWith("c2.android.") || n.startsWith("c2.google.")
    }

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

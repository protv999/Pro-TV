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
import androidx.media3.exoplayer.upstream.DefaultLoadErrorHandlingPolicy

/** Настройки плеера (вкладка «Настройки» → «Плеер»). */
object PlayerPrefs {
    const val DEC_AUTO = 0; const val DEC_HW = 1; const val DEC_SW = 2
    const val BUF_SMALL = 0; const val BUF_NORMAL = 1; const val BUF_LARGE = 2

    private fun sp(ctx: Context) = ctx.getSharedPreferences("player", Context.MODE_PRIVATE)

    fun decoder(ctx: Context) = sp(ctx).getInt("decoder", DEC_AUTO)
    fun setDecoder(ctx: Context, v: Int) = sp(ctx).edit().putInt("decoder", v).apply()
    fun buffer(ctx: Context) = sp(ctx).getInt("buffer", BUF_NORMAL)
    fun setBuffer(ctx: Context, v: Int) = sp(ctx).edit().putInt("buffer", v).apply()
    /** Подстройка частоты экрана под видео (25/50 Гц и т.п.) — плавнее движение, без рывков. */
    fun afr(ctx: Context) = sp(ctx).getBoolean("afr", false)
    fun setAfr(ctx: Context, v: Boolean) = sp(ctx).edit().putBoolean("afr", v).apply()
    /**
     * Каналы во весь экран переключаются ◀ ▶ (по умолчанию) или ▲ ▼ (как было до 0.8.8).
     * При ◀ ▶ перемотка — на панели: ▼ открывает её, там ◀ ▶ перематывают.
     */
    fun sideSwitch(ctx: Context) = sp(ctx).getBoolean("side_switch", true)
    fun setSideSwitch(ctx: Context, v: Boolean) = sp(ctx).edit().putBoolean("side_switch", v).apply()
    /** Режим экрана: 0 — вписать, 1 — заполнить (обрезать края), 2 — растянуть. */
    fun aspect(ctx: Context) = sp(ctx).getInt("aspect", 0)
    fun setAspect(ctx: Context, v: Int) = sp(ctx).edit().putInt("aspect", v).apply()
    /** Что открывать при запуске. До 0.9.2 была только галочка «последний канал во весь экран» — учитываем её. */
    const val OPEN_LAST = 0; const val OPEN_FULL = 1; const val OPEN_LIST = 2; const val OPEN_FAV = 3
    fun open(ctx: Context) = sp(ctx).getInt("open", if (sp(ctx).getBoolean("autoplay_full", false)) OPEN_FULL else OPEN_LAST)
    fun setOpen(ctx: Context, v: Int) = sp(ctx).edit().putInt("open", v).apply()
    /** Шаг перемотки архива, секунд. */
    val STEPS = listOf(10, 30, 60, 300)
    fun step(ctx: Context) = sp(ctx).getInt("step", 30)
    fun setStep(ctx: Context, v: Int) = sp(ctx).edit().putInt("step", v).apply()
    fun stepText(ctx: Context, s: Int = step(ctx)): String = if (s < 60) ctx.getString(R.string.n_sec, s) else ctx.getString(R.string.n_min, s / 60)
    /** Часы поверх видео во весь экран. */
    const val CLOCK_OFF = 0; const val CLOCK_TR = 1; const val CLOCK_BL = 2; const val CLOCK_BR = 3
    fun clock(ctx: Context) = sp(ctx).getInt("clock", CLOCK_OFF)
    fun setClock(ctx: Context, v: Int) = sp(ctx).edit().putInt("clock", v).apply()
    /** Раз в сколько часов обновлять телепрограмму; 0 — при каждом запуске. */
    val EPG_EVERY = listOf(0, 6, 12, 24)
    fun epgEvery(ctx: Context) = sp(ctx).getInt("epg_every", 12)
    fun setEpgEvery(ctx: Context, v: Int) = sp(ctx).edit().putInt("epg_every", v).apply()
    /** Открывать приложение при включении приставки. */
    fun boot(ctx: Context) = sp(ctx).getBoolean("boot", false)
    fun setBoot(ctx: Context, v: Boolean) = sp(ctx).edit().putBoolean("boot", v).apply()
}

/** Номер канала, набираемый цифрами пульта: «1», «12», «125» — и через 1,5 с включается. */
class DigitInput(private val view: android.widget.TextView, private val onDone: (String) -> Unit) {
    private val handler = android.os.Handler(android.os.Looper.getMainLooper())
    private var text = ""
    private val done = Runnable {
        val t = text; text = ""
        view.visibility = android.view.View.GONE
        if (t.isNotEmpty()) onDone(t)
    }

    /** Обработать цифру с пульта. Возвращает true, если клавиша — цифра. */
    fun key(keyCode: Int): Boolean {
        val d = when (keyCode) {
            in android.view.KeyEvent.KEYCODE_0..android.view.KeyEvent.KEYCODE_9 -> keyCode - android.view.KeyEvent.KEYCODE_0
            in android.view.KeyEvent.KEYCODE_NUMPAD_0..android.view.KeyEvent.KEYCODE_NUMPAD_9 -> keyCode - android.view.KeyEvent.KEYCODE_NUMPAD_0
            else -> return false
        }
        if (text.length >= 4) text = ""
        text += d
        view.text = text
        view.visibility = android.view.View.VISIBLE
        handler.removeCallbacks(done)
        handler.postDelayed(done, 1500)
        return true
    }

    fun cancel() { handler.removeCallbacks(done); text = ""; view.visibility = android.view.View.GONE }
}

/** Запуск канала в плеере с заголовками из плейлиста (User-Agent, Referer). */
@UnstableApi
object Playback {
    /**
     * [preview] — маленькое окошко в списке каналов: там берём качество не выше Full HD,
     * чтобы UHD-каналы не нагружали приставку ради картинки размером с открытку.
     */
    fun create(ctx: Context, preview: Boolean = false): ExoPlayer {
        // Порядок декодеров видео:
        //  авто/аппаратный — медленные программные декодеры Google в конец (у устройства обычно есть быстрее);
        //  программный     — наоборот, сначала программный (помогает, если у приставки «кривой» аппаратный декодер:
        //                    зелёный экран, нет картинки, рассыпается изображение).
        val mode = PlayerPrefs.decoder(ctx)
        val codecs = MediaCodecSelector { mime, secure, tunneling ->
            val list = MediaCodecSelector.DEFAULT.getDecoderInfos(mime, secure, tunneling)
            if (mode == PlayerPrefs.DEC_SW && mime.startsWith("video/")) list.sortedBy { if (slow(it.name)) 0 else 1 }
            else list.sortedBy { if (slow(it.name)) 1 else 0 }
        }
        // Если выбранный декодер не запустился — пробуем следующий, а не показываем ошибку.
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

        // Буфер: малый — каналы включаются быстрее; большой — стабильнее на плохом интернете.
        // Память под буфер ограничена всегда: иначе на 4K-потоке приложение вылетает.
        val buf = if (preview) PlayerPrefs.BUF_SMALL else PlayerPrefs.buffer(ctx)
        val (minMs, maxMs, startMs, rebufMs, mb) = when (buf) {
            PlayerPrefs.BUF_SMALL -> listOf(8_000, 20_000, 1_000, 2_500, if (preview) 24 else 48)
            PlayerPrefs.BUF_LARGE -> listOf(30_000, 60_000, 3_000, 6_000, 96)
            else -> listOf(15_000, 30_000, 2_000, 4_000, 64)
        }
        val load = DefaultLoadControl.Builder()
            .setBufferDurationsMs(minMs, maxMs, startMs, rebufMs)
            .setTargetBufferBytes(mb * 1024 * 1024)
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
            .setConnectTimeoutMs(10_000)
            .setReadTimeoutMs(15_000)
            .setUserAgent(ch.userAgent.ifEmpty { "Pro-TV/${BuildConfig.VERSION_NAME}" })
        if (ch.referrer.isNotEmpty()) http.setDefaultRequestProperties(mapOf("Referer" to ch.referrer))
        // Сбой загрузки куска видео — несколько повторов, прежде чем считать это ошибкой.
        val source = DefaultMediaSourceFactory(ctx).setDataSourceFactory(http)
            .setLoadErrorHandlingPolicy(DefaultLoadErrorHandlingPolicy(6))
            .createMediaSource(MediaItem.fromUri(url))
        p.setMediaSource(source)
        p.prepare()
        p.playWhenReady = true
    }
}

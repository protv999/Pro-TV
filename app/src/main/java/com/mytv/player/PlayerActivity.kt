package com.mytv.player

import android.app.Activity
import android.app.AlertDialog
import android.content.Context
import android.os.Build
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.format.DateFormat
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.view.animation.AccelerateInterpolator
import android.view.animation.DecelerateInterpolator
import android.widget.AdapterView
import android.widget.BaseAdapter
import android.widget.Button
import android.widget.ImageView
import android.widget.ListView
import android.widget.ProgressBar
import android.widget.TextView
import android.widget.Toast
import androidx.media3.common.C
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.TrackSelectionOverride
import androidx.media3.common.Tracks
import androidx.media3.ui.AspectRatioFrameLayout
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Date
import java.util.Locale

/**
 * Полноэкранный просмотр канала.
 *
 * Пульт (по умолчанию, «каналы ◀ ▶» в настройках):
 *   ◀ ▶            — переключение каналов (панель скрыта); CH+ — следующий номер, CH− — предыдущий
 *   ▲ / OK         — список каналов выезжает слева (◀ в списке — группы и поиск, ▶ — программа канала и архив)
 *   ▼              — панель с кнопками; на ней ◀ ▶ — перемотка
 * Режим «каналы ▲ ▼» (как до 0.8.8):
 *   ▲▼ / CH+ CH-   — переключение каналов (панель скрыта)
 *   OK             — список каналов поверх видео (◀ в списке — группы)
 *   0–9            — номер канала; одиночный «0» или кнопка LAST — предыдущий канал
 *   ◀ ▶ / INFO     — панель; ◀ ▶ — перемотка (держите — быстрее), если у канала есть архив; на панели OK — пауза
 *   ▼ на панели     — кнопки: −30 с, пауза, +30 с, телепрограмма, в эфир
 *   МЕНЮ / GUIDE   — телепрограмма канала: выберите прошедшую передачу, чтобы посмотреть её из архива
 *   ⏯ ⏪ ⏩         — медиа-кнопки пульта
 *
 * Стабильность:
 *   - обрыв или ошибка потока — автоматическое переподключение (1, 2, 4, 8, 15, 30 с и дальше каждые 30 с);
 *   - поток «завис» на загрузке дольше 15 с — перезапуск с текущего места эфира;
 *   - быстрое листание ▲▼ — канал включается, только когда остановились (не грузим каждый промежуточный);
 *   - выбор звуковой дорожки и качества, режим экрана, подстройка частоты экрана под видео (в настройках).
 * На телефоне: касание — панель, ползунок можно тянуть пальцем.
 */
@UnstableApi
class PlayerActivity : Activity() {

    companion object {
        const val EXTRA_INDEX = "index"
        /** Каналы категории, из которой открыли просмотр. */
        var list: List<Channel> = emptyList()
        private const val DAY = 86_400_000L
        private const val MIN = 60_000L
        /** «Группа» избранного в списке поверх видео. */
        private const val FAV = "\u0000fav"
        /** «Группа» с результатами поиска. */
        private const val FIND = "\u0000find"
    }

    override fun attachBaseContext(base: Context) = super.attachBaseContext(Lang.wrap(base))

    private var player: ExoPlayer? = null
    private lateinit var playerView: PlayerView
    private lateinit var title: TextView
    private lateinit var pauseBadge: View
    private lateinit var osd: View
    private lateinit var osdButtons: View
    private lateinit var osdLogo: ImageView
    private lateinit var osdChannel: TextView
    private lateinit var osdTitle: TextView
    private lateinit var osdDesc: TextView
    private lateinit var osdMode: TextView
    private lateinit var osdClock: TextView
    private lateinit var timeline: TimelineView
    private lateinit var btnBack: Button
    private lateinit var btnPause: Button
    private lateinit var btnFwd: Button
    private lateinit var btnLive: Button
    private lateinit var btnAudio: Button
    private lateinit var btnQuality: Button
    private lateinit var btnAspect: Button
    private lateinit var guide: View
    private lateinit var guideList: ListView
    private lateinit var guideTitle: TextView
    private lateinit var guideSub: TextView
    private lateinit var chlist: View
    private lateinit var chlistView: TvListView
    /** Программа выделенного канала — правее списка. */
    private lateinit var chprog: View
    /** Две страницы программы: [progPage] видна, вторая готовит следующий канал. */
    private lateinit var progPage: ProgPage
    private lateinit var progSpare: ProgPage
    private val chprogList get() = progPage.list
    private val progChannel get() = progPage.channel
    private val progItems get() = progPage.items
    private var panelQuery = ""
    private lateinit var chlistTitle: TextView
    private lateinit var digits: DigitInput
    /** Что сейчас показано в списке поверх видео: каналы группы или сами группы. */
    private var panelChannels: List<Channel> = emptyList()
    private var panelGroups: List<String> = emptyList()
    private var panelShowsGroups = false
    private var panelGroup = ""
    private val hideList = Runnable { hideList() }
    /** Пока список открыт, полоски «сколько прошло» и названия передач обновляются сами. */
    private val listTick = object : Runnable {
        override fun run() { if (listOpen) { if (!panelShowsGroups) listAdapter.notifyDataSetChanged(); handler.postDelayed(this, 30_000L) } }
    }

    /** Одно нажатие перемотки, мс. */
    private var step = 30_000L
    private lateinit var clockView: TextView
    private val clockTick = Runnable { updateClock() }

    /** Часы в углу (если включены в настройках). Пока открыты панель, список или программа — прячутся, чтобы не мешать. */
    private fun updateClock() {
        handler.removeCallbacks(clockTick)
        if (PlayerPrefs.clock(this) == PlayerPrefs.CLOCK_OFF) return
        val show = osd.visibility != View.VISIBLE && guide.visibility != View.VISIBLE && !listOpen && findViewById<View>(R.id.digits).visibility != View.VISIBLE
        val now = System.currentTimeMillis()
        clockView.text = clockFmt.format(Date(now))
        clockView.visibility = View.VISIBLE
        clockView.animate().alpha(if (show) 0.9f else 0f).setDuration(220).start()
        // следующее обновление — ровно в начале минуты
        handler.postDelayed(clockTick, if (findViewById<View>(R.id.digits).visibility == View.VISIBLE) 1700 else 60_000L - now % 60_000L + 30)
    }

    private var index = 0
    private val handler = Handler(Looper.getMainLooper())

    /** Смотрим запись из архива (а не прямой эфир). */
    private var archive = false
    /** Настоящее время, с которого началась загруженная запись (позиция плеера 0). */
    private var archStart = 0L
    /** Когда поставили на паузу прямой эфир — чтобы продолжить с этого места из архива. */
    private var pausedAt = 0L
    /** Куда перематываем, пока пользователь жмёт ◀ ▶ или тянет ползунок. */
    private var scrub: Long? = null
    private var noSeekToastAt = 0L
    private var guideItems: List<Programme> = emptyList()
    /** Сколько раз подряд переподключались (сбрасывается, когда картинка пошла). */
    private var retries = 0
    private val reconnect = Runnable { reload() }
    /** Загрузка «зависла» — перезапускаем поток. */
    private val stallCheck = Runnable {
        val p = player
        if (p != null && p.playbackState == Player.STATE_BUFFERING && p.playWhenReady) {
            showStatus(getString(R.string.reconnecting)); retries = maxOf(retries, 1); reload()
        }
    }
    /** Быстрое листание каналов: включаем, когда пользователь остановился. */
    private val zap = Runnable { playChannel(showName = false) }
    /** Клавиша, нажатие которой обработали сами — её отпускание тоже съедаем. */
    private var eaten = -1

    /** Отметка на сервере «смотрит такой-то канал»: через 15 с после переключения и потом раз в 5 минут. */
    private val ping = object : Runnable {
        override fun run() {
            val ctx = applicationContext
            val name = current().name
            Thread {
                runCatching { Server.state(ctx, name) }
                // вышла новая версия — окошко прямо поверх видео
                handler.post { if (!isFinishing) Updater.offer(this@PlayerActivity) }
            }.start()
            handler.postDelayed(this, 5 * 60_000L)
        }
    }
    private val hideOsd = Runnable { hideOsd() }
    private val epgListener: () -> Unit = {
        updateOsd()
        if (guide.visibility == View.VISIBLE) fillGuide(keepPosition = true)
        if (listOpen && !panelShowsGroups) { listAdapter.notifyDataSetChanged(); if (!chprogList.hasFocus()) showProg() }
    }
    private val commitScrub = Runnable { scrub?.let { t -> scrub = null; timeline.target = null; seekTo(t) } }
    private val tick = object : Runnable {
        override fun run() {
            updateOsd()
            if (osd.visibility == View.VISIBLE) handler.postDelayed(this, 1000)
        }
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        setContentView(R.layout.activity_player)
        playerView = findViewById(R.id.player_view)
        title = findViewById(R.id.channel_title)
        pauseBadge = findViewById(R.id.pause_badge)
        osd = findViewById(R.id.osd)
        osdButtons = findViewById(R.id.osd_buttons)
        osdLogo = findViewById(R.id.osd_logo)
        osdChannel = findViewById(R.id.osd_channel)
        osdTitle = findViewById(R.id.osd_title)
        osdDesc = findViewById(R.id.osd_desc)
        osdMode = findViewById(R.id.osd_mode)
        osdClock = findViewById(R.id.osd_clock)
        timeline = findViewById(R.id.timeline)
        btnBack = findViewById(R.id.btn_back)
        btnPause = findViewById(R.id.btn_pause)
        btnFwd = findViewById(R.id.btn_fwd)
        btnLive = findViewById(R.id.btn_live)
        btnAudio = findViewById(R.id.btn_audio)
        btnQuality = findViewById(R.id.btn_quality)
        btnAspect = findViewById(R.id.btn_aspect)
        listOf(btnBack, btnPause, btnFwd, btnLive, btnAudio, btnQuality, btnAspect, findViewById(R.id.btn_guide)).forEach { tintIcons(it) }
        guide = findViewById(R.id.guide)
        guideList = findViewById(R.id.guide_list)
        guideTitle = findViewById(R.id.guide_title)
        guideSub = findViewById(R.id.guide_sub)
        chlist = findViewById(R.id.chlist)
        chlistView = findViewById(R.id.chlist_view)
        chlistTitle = findViewById(R.id.chlist_title)
        chlistView.adapter = listAdapter
        chlistView.setOnItemClickListener { _, _, pos, _ -> pickFromList(pos) }
        chlistView.keepFrame = true
        chlistView.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(l: AdapterView<*>?, v: View?, pos: Int, id: Long) = progSoon()
            override fun onNothingSelected(l: AdapterView<*>?) = Unit
        }
        chprog = findViewById(R.id.chprog)
        progPage = ProgPage(findViewById(R.id.prog_a))
        progSpare = ProgPage(findViewById(R.id.prog_b))
        // удержали OK на канале — окошко «добавить в избранное?» (видео продолжает идти)
        chlistView.setOnItemLongClickListener { _, _, pos, _ ->
            val ch = if (panelShowsGroups) null else panelChannels.getOrNull(pos)
            if (ch != null) {
                handler.removeCallbacks(hideList)
                FavDialog.show(this, ch) { listAdapter.notifyDataSetChanged(); if (panelGroup == FAV) showPanelChannels(FAV) }
            }
            ch != null
        }
        digits = DigitInput(findViewById(R.id.digits)) { onNumber(it) }
        findViewById<Button>(R.id.btn_channels).also { tintIcons(it) }.setOnClickListener { hideOsd(); showList() }

        index = savedInstanceState?.getInt(EXTRA_INDEX) ?: intent.getIntExtra(EXTRA_INDEX, 0)
        // процесс был перезапущен системой — список пуст, вернёмся к главному экрану
        if (list.isEmpty()) { finish(); return }

        // касание экрана (телефон) — показать/скрыть панель
        findViewById<View>(R.id.root).setOnClickListener {
            when {
                listOpen -> hideList()
                guide.visibility == View.VISIBLE -> hideGuide()
                osd.visibility == View.VISIBLE -> hideOsd()
                else -> showOsd(focus = false)
            }
        }
        // шаг перемотки — из настроек
        step = PlayerPrefs.step(this) * 1000L
        PlayerPrefs.stepText(this).let { btnBack.text = "−$it"; btnFwd.text = "+$it" }
        btnBack.setOnClickListener { jump(-step) }
        btnFwd.setOnClickListener { jump(step) }
        findViewById<View>(R.id.osd_scroll).isFocusable = false
        clockView = findViewById(R.id.clock_overlay)
        PlayerPrefs.clock(this).let { c ->
            clockView.layoutParams = (clockView.layoutParams as android.widget.FrameLayout.LayoutParams).apply {
                gravity = when (c) {
                    PlayerPrefs.CLOCK_BL -> android.view.Gravity.BOTTOM or android.view.Gravity.START
                    PlayerPrefs.CLOCK_BR -> android.view.Gravity.BOTTOM or android.view.Gravity.END
                    else -> android.view.Gravity.TOP or android.view.Gravity.END
                }
            }
        }
        btnPause.setOnClickListener { togglePause(); keepOsd() }
        btnLive.setOnClickListener { goLive(); keepOsd() }
        findViewById<View>(R.id.btn_guide).setOnClickListener { showGuide() }
        btnAudio.setOnClickListener { chooseTrack(C.TRACK_TYPE_AUDIO) }
        btnQuality.setOnClickListener { chooseTrack(C.TRACK_TYPE_VIDEO) }
        btnAspect.setOnClickListener { PlayerPrefs.setAspect(this, (PlayerPrefs.aspect(this) + 1) % 3); applyAspect(); keepOsd() }
        applyAspect()
        timeline.setOnClickListener { togglePause(); keepOsd() }
        timeline.onScrub = { t, done ->
            if (canSeek()) {
                scrub = clamp(t); timeline.target = scrub; timeline.invalidate(); keepOsd()
                if (done) { handler.removeCallbacks(commitScrub); commitScrub.run() }
            } else if (done) noSeekToast()
        }
        // узкий экран телефона — телепрограмма на всю ширину
        if (resources.configuration.screenWidthDp < 560) {
            guide.layoutParams = guide.layoutParams.apply { width = ViewGroup.LayoutParams.MATCH_PARENT }
            chlist.layoutParams = chlist.layoutParams.apply { width = ViewGroup.LayoutParams.MATCH_PARENT }
        }
        guideList.adapter = guideAdapter
        guideList.setOnItemClickListener { _, _, pos, _ -> pickProgramme(pos) }
    }

    override fun onStart() {
        super.onStart()
        if (list.isEmpty()) return
        val p = Playback.create(this)
        p.addListener(object : Player.Listener {
            override fun onPlayerError(error: PlaybackException) {
                if (error.errorCode == PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW) {
                    // долго стояли на паузе или подвисла сеть — эфир «уехал», догоняем
                    p.seekToDefaultPosition(); p.prepare(); return
                }
                if (archive && retries >= 2) {
                    toast(getString(R.string.archive_error))
                    goLive(); return
                }
                // обрыв — переподключаемся сами, с растущей паузой
                val delays = longArrayOf(1000, 2000, 4000, 8000, 15000, 30000)
                val delay = delays[minOf(retries, delays.size - 1)]
                retries++
                showStatus(if (retries <= 2) getString(R.string.reconnecting) else getString(R.string.reconnecting_ch, current().name))
                handler.removeCallbacks(reconnect)
                handler.postDelayed(reconnect, delay)
            }
            override fun onTracksChanged(tracks: Tracks) { updateTrackButtons(); applyAfr() }
            override fun onPlaybackStateChanged(state: Int) {
                handler.removeCallbacks(stallCheck)
                if (state == Player.STATE_READY) {
                    if (retries > 0) { retries = 0; title.animate().alpha(0f).setDuration(500).start() }
                } else if (state == Player.STATE_BUFFERING && p.playWhenReady) {
                    handler.postDelayed(stallCheck, 15_000L)
                }
                // запись закончилась — продолжаем со следующего момента (или возвращаемся в эфир)
                if (state == Player.STATE_ENDED && archive) {
                    val d = p.duration
                    seekTo(if (d != C.TIME_UNSET && d > 0) archStart + d else System.currentTimeMillis())
                }
                updateOsd()
            }
            override fun onIsPlayingChanged(isPlaying: Boolean) = updateOsd()
        })
        Watch.attach(this, p) { if (archive) current().name + " · архив" else current().name }
        playerView.player = p
        player = p
        Epg.onUpdate = epgListener
        playChannel()
        updateClock()
    }

    override fun onPause() {
        super.onPause()
        // Выходим в список: освобождаем плеер сразу, до того как окошко запустит свой,
        // чтобы два тяжёлых (UHD) потока не декодировались одновременно.
        if (isFinishing) releasePlayer()
    }

    override fun onStop() {
        super.onStop()
        releasePlayer()
    }

    private fun releasePlayer() {
        handler.removeCallbacksAndMessages(null)
        digits.cancel()
        if (Epg.onUpdate === epgListener) Epg.onUpdate = null
        playerView.player = null
        player?.let { Watch.stop(this, it) }
        player?.release()
        player = null
        resetAfr()
        // досылаем историю просмотров (вышли из полноэкранного просмотра или закрыли приложение)
        val ctx = applicationContext
        Thread { runCatching { Server.sendViews(ctx) } }.start()
    }

    override fun onSaveInstanceState(outState: Bundle) {
        super.onSaveInstanceState(outState)
        outState.putInt(EXTRA_INDEX, index)
    }

    private fun current() = list[index.coerceIn(0, list.size - 1)]

    // ---------- эфир и архив ----------

    /** Включить текущий канал: эфир или, если задано [from], сразу запись с этого момента. */
    private fun playChannel(showName: Boolean = true, from: Long? = null) {
        val p = player ?: return
        val ch = current()
        Playlist.saveLast(this, ch)
        archive = false; pausedAt = 0; scrub = null; timeline.target = null
        retries = 0
        handler.removeCallbacks(reconnect); handler.removeCallbacks(stallCheck); handler.removeCallbacks(zap)
        // выбор дорожки/качества относился к прошлому каналу
        p.trackSelectionParameters = p.trackSelectionParameters.buildUpon()
            .clearOverridesOfType(C.TRACK_TYPE_AUDIO).clearOverridesOfType(C.TRACK_TYPE_VIDEO).build()
        if (from != null) startArchive(from) else Playback.play(this, p, ch)
        pauseBadge.visibility = View.GONE
        if (showName) showTitle("${ch.number}. ${ch.name}")
        handler.removeCallbacks(ping)
        handler.postDelayed(ping, 15_000L)
        updateOsd()
    }

    private fun goLive() { if (archive || pausedAt > 0 || player?.playWhenReady == false) playChannel(showName = false) }

    /** Смотреть запись канала с момента [from] (настоящее время, мс). */
    private fun startArchive(from: Long) {
        val p = player ?: return
        val ch = current()
        val now = System.currentTimeMillis()
        val t = from.coerceIn(now - ch.catchupDays * DAY, now - MIN)
        val prog = Epg.at(ch, t)
        // конец записи: конец передачи (или +2 часа без телепрограммы), но не позже «сейчас»
        var end = minOf(now, if (prog != null) maxOf(prog.stop, t + 30 * MIN) else t + 120 * MIN)
        if (end - t < MIN) end = now
        archive = true; archStart = t; pausedAt = 0
        handler.removeCallbacks(reconnect); handler.removeCallbacks(stallCheck)
        Playback.play(this, p, ch, Catchup.url(ch, t, end, now))
        pauseBadge.visibility = View.GONE
        updateOsd()
    }

    /** Фильм/запись с известной длиной (не эфир) — перематывается как обычное видео. */
    private fun isVod(): Boolean {
        val p = player ?: return false
        return !archive && !p.isCurrentMediaItemLive && p.duration != C.TIME_UNSET && p.duration > 0
    }

    private fun canSeek() = current().hasArchive || isVod()

    /** Что показывается сейчас, в настоящем времени. Для фильма — позиция от начала. */
    private fun position(): Long {
        val p = player
        return when {
            isVod() -> p?.currentPosition ?: 0
            archive -> archStart + (p?.currentPosition ?: 0)
            pausedAt > 0 -> pausedAt
            else -> System.currentTimeMillis()
        }
    }

    private fun clamp(t: Long): Long {
        if (isVod()) return t.coerceIn(0, player?.duration ?: 0)
        val now = System.currentTimeMillis()
        return t.coerceIn(now - current().catchupDays * DAY, now)
    }

    private fun seekTo(target: Long) {
        val p = player ?: return
        val ch = current()
        if (isVod()) { p.seekTo(target.coerceIn(0, p.duration)); return }
        if (!ch.hasArchive) { noSeekToast(); return }
        val now = System.currentTimeMillis()
        if (target >= now - 10_000L) { goLive(); return }
        val limit = now - ch.catchupDays * DAY
        val t = if (target < limit) { toast(getString(R.string.archive_limit, ch.catchupDays)); limit + MIN } else target
        if (archive && p.isCurrentMediaItemSeekable) {
            val d = p.duration
            if (d != C.TIME_UNSET && t >= archStart && t <= archStart + d - 3000) {
                p.seekTo(t - archStart); p.play(); pauseBadge.visibility = View.GONE; updateOsd(); return
            }
        }
        startArchive(t)
    }

    private fun jump(delta: Long) {
        if (!canSeek()) { noSeekToast(); return }
        seekTo(clamp(position() + delta))
        keepOsd()
    }

    private fun togglePause() {
        val p = player ?: return
        val ch = current()
        if (p.playWhenReady) {
            if (!archive && !isVod()) pausedAt = System.currentTimeMillis()
            p.pause()
            pauseBadge.visibility = View.VISIBLE
        } else {
            pauseBadge.visibility = View.GONE
            val paused = pausedAt
            pausedAt = 0
            // эфир стоял на паузе: продолжаем с того же места из архива, если он есть
            if (!archive && ch.hasArchive && paused > 0 && System.currentTimeMillis() - paused > 10_000L) startArchive(paused)
            else p.play()
        }
        updateOsd()
    }

    /** ◀ ▶ с пульта: шаг растёт, пока кнопку держат. Перемотка выполняется, когда кнопку отпустили. */
    private fun scrubKey(dir: Int, repeat: Int) {
        if (!canSeek()) { noSeekToast(); return }
        val by = when {
            repeat < 3 -> step
            repeat < 10 -> maxOf(step, MIN)
            repeat < 25 -> maxOf(step, 5 * MIN)
            else -> 15 * MIN
        }
        scrub = clamp((scrub ?: position()) + dir * by)
        timeline.target = scrub
        if (osd.visibility != View.VISIBLE) showOsd() else keepOsd()
        updateOsd()
        handler.removeCallbacks(commitScrub)
        handler.postDelayed(commitScrub, 900)
    }

    private fun noSeekToast() {
        val now = System.currentTimeMillis()
        if (now - noSeekToastAt > 3000) { noSeekToastAt = now; toast(getString(R.string.no_archive)) }
    }

    private fun switchBy(delta: Int) {
        val n = list.size
        if (n == 0) return
        index = (index + delta + n) % n
        // листаем быстро — название показываем сразу, а включаем канал, когда остановились
        val ch = current()
        showTitle("${ch.number}. ${ch.name}")
        handler.removeCallbacks(zap)
        handler.postDelayed(zap, 400)
    }

    /** Перезапуск потока после обрыва: эфир — с края эфира, архив — с того же места. */
    private fun reload() {
        val p = player ?: return
        handler.removeCallbacks(stallCheck)
        when {
            archive -> startArchive(position())
            isVod() -> { val pos = p.currentPosition; p.prepare(); p.seekTo(pos); p.play() }
            else -> Playback.play(this, p, current())
        }
    }

    /** Сообщение поверх видео, которое не исчезает само (пока идёт переподключение). */
    private fun showStatus(text: String) {
        title.animate().cancel()
        title.text = text
        title.alpha = 1f
    }

    // ---------- звук, качество, экран ----------

    private fun applyAspect() {
        val a = PlayerPrefs.aspect(this)
        playerView.resizeMode = when (a) {
            1 -> AspectRatioFrameLayout.RESIZE_MODE_ZOOM
            2 -> AspectRatioFrameLayout.RESIZE_MODE_FILL
            else -> AspectRatioFrameLayout.RESIZE_MODE_FIT
        }
        btnAspect.setText(when (a) { 1 -> R.string.aspect_zoom; 2 -> R.string.aspect_fill; else -> R.string.aspect_fit })
    }

    private fun tracksOf(type: Int): List<Pair<Tracks.Group, Int>> {
        val p = player ?: return emptyList()
        return p.currentTracks.groups.filter { it.type == type }
            .flatMap { g -> (0 until g.length).filter { g.isTrackSupported(it) }.map { g to it } }
    }

    private fun updateTrackButtons() {
        val audio = tracksOf(C.TRACK_TYPE_AUDIO).size > 1
        val video = tracksOf(C.TRACK_TYPE_VIDEO).size > 1
        btnAudio.visibility = if (audio) View.VISIBLE else View.GONE
        btnQuality.visibility = if (video) View.VISIBLE else View.GONE
        findViewById<View>(R.id.osd_hint).visibility = if (audio || video) View.GONE else View.VISIBLE
    }

    private fun trackLabel(type: Int, g: Tracks.Group, i: Int, n: Int): String {
        val f = g.getTrackFormat(i)
        return if (type == C.TRACK_TYPE_VIDEO) {
            val h = if (f.height > 0) "${f.height}p" else getString(R.string.track_n, n)
            if (f.bitrate > 0) "$h · ${String.format(Locale.getDefault(), "%.1f", f.bitrate / 1_000_000f)} ${getString(R.string.u_mbps)}" else h
        } else {
            val lang = f.language?.takeIf { it.isNotEmpty() && it != "und" }
                ?.let { Locale(it).getDisplayLanguage(Locale.getDefault()).replaceFirstChar { c -> c.uppercase() } }
            val name = f.label ?: lang ?: getString(R.string.track_n, n)
            val chs = when (f.channelCount) { 6 -> " · 5.1"; 8 -> " · 7.1"; 2 -> " · " + getString(R.string.snd_stereo); 1 -> " · " + getString(R.string.snd_mono); else -> "" }
            name + chs
        }
    }

    private fun chooseTrack(type: Int) {
        val p = player ?: return
        var items = tracksOf(type)
        if (type == C.TRACK_TYPE_VIDEO) items = items.sortedByDescending { it.first.getTrackFormat(it.second).height }
        if (items.isEmpty()) return
        val video = type == C.TRACK_TYPE_VIDEO
        val labels = ArrayList<String>()
        if (video) labels += getString(R.string.quality_auto)
        items.forEachIndexed { k, (g, i) -> labels += trackLabel(type, g, i, k + 1) }
        val overridden = p.trackSelectionParameters.overrides.values.any { it.type == type }
        var checked = items.indexOfFirst { (g, i) -> g.isTrackSelected(i) }
        if (video) checked = if (overridden && checked >= 0) checked + 1 else 0
        AlertDialog.Builder(this, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle(if (video) R.string.pick_quality else R.string.pick_audio)
            .setSingleChoiceItems(labels.toTypedArray(), checked) { d, w ->
                val b = p.trackSelectionParameters.buildUpon().clearOverridesOfType(type)
                val k = if (video) w - 1 else w
                if (k >= 0) { val (g, i) = items[k]; b.setOverrideForType(TrackSelectionOverride(g.mediaTrackGroup, i)) }
                p.trackSelectionParameters = b.build()
                d.dismiss()
                keepOsd()
            }
            .show()
    }

    // ---------- подстройка частоты экрана (AFR) ----------

    /** Переключить экран на частоту, кратную частоте кадров видео (25 → 50 Гц, 29.97 → 59.94 Гц): без рывков. */
    private fun applyAfr() {
        if (Build.VERSION.SDK_INT < 23 || !PlayerPrefs.afr(this)) return
        val fps = player?.videoFormat?.frameRate ?: return
        if (fps < 10f) return
        @Suppress("DEPRECATION") val d = windowManager.defaultDisplay
        val cur = d.mode
        fun err(m: android.view.Display.Mode): Float { val r = m.refreshRate / fps; return Math.abs(r - Math.round(r)) }
        val best = d.supportedModes
            .filter { it.physicalWidth == cur.physicalWidth && it.physicalHeight == cur.physicalHeight }
            .filter { Math.round(it.refreshRate / fps) >= 1 && err(it) < 0.01f }
            .sortedWith(compareBy<android.view.Display.Mode>({ err(it) }, { -it.refreshRate }))
            .firstOrNull() ?: return
        if (window.attributes.preferredDisplayModeId != best.modeId) {
            window.attributes = window.attributes.apply { preferredDisplayModeId = best.modeId }
        }
    }

    private fun resetAfr() {
        if (Build.VERSION.SDK_INT >= 23 && window.attributes.preferredDisplayModeId != 0) {
            window.attributes = window.attributes.apply { preferredDisplayModeId = 0 }
        }
    }

    // ---------- панель ----------

    private fun showOsd(focus: Boolean = true) {
        findViewById<TextView>(R.id.osd_hint).setText(if (PlayerPrefs.sideSwitch(this)) R.string.osd_hint_side else R.string.osd_hint)
        osd.visibility = View.VISIBLE
        if (focus && !osdButtons.hasFocus()) timeline.requestFocus()
        handler.removeCallbacks(tick); tick.run()
        keepOsd()
        updateClock()
    }

    private fun keepOsd() {
        handler.removeCallbacks(hideOsd)
        handler.postDelayed(hideOsd, 7000)
    }

    private fun hideOsd() {
        osd.visibility = View.GONE
        handler.removeCallbacks(hideOsd)
        handler.removeCallbacks(tick)
        updateClock()
    }

    private val clockFmt = SimpleDateFormat("HH:mm", Locale.getDefault())

    /** Значок на кнопке меняет цвет вместе с текстом (тёмный на белой кнопке под фокусом). «В эфир» — красная точка. */
    private fun tintIcons(b: Button) {
        if (b.id == R.id.btn_live) return
        @Suppress("DEPRECATION") val colors = resources.getColorStateList(R.color.osd_btn_text)
        b.compoundDrawablesRelative.forEach { it?.mutate()?.setTintList(colors) }
    }

    private fun updateOsd() {
        if (osd.visibility != View.VISIBLE) return
        val p = player ?: return
        val ch = current()
        val now = System.currentTimeMillis()
        val vod = isVod()
        val pos = position()
        val at = scrub ?: pos
        val prog = if (vod) null else Epg.at(ch, at)

        osdChannel.text = "${ch.number}. ${ch.name}"
        Logos.load(osdLogo, Epg.logo(ch))
        osdTitle.text = prog?.title ?: if (vod) ch.name else getString(R.string.no_epg)
        osdDesc.text = prog?.let { "${clockFmt.format(Date(it.start))} – ${clockFmt.format(Date(it.stop))}" + (if (it.desc.isNotEmpty()) "  ·  ${it.desc}" else "") } ?: ""
        osdClock.text = clockFmt.format(Date(now))
        val paused = !p.playWhenReady
        osdMode.text = getString(when { paused -> R.string.mode_paused; archive -> R.string.mode_archive; else -> R.string.mode_live })
        osdMode.setBackgroundResource(if (archive || paused) R.drawable.pill_archive else R.drawable.pill_live)
        osdMode.visibility = if (vod && !paused) View.GONE else View.VISIBLE
        btnPause.setText(if (paused) R.string.osd_play else R.string.osd_pause)
        btnPause.setCompoundDrawablesRelativeWithIntrinsicBounds(if (paused) R.drawable.ic_play else R.drawable.ic_pause, 0, 0, 0)
        tintIcons(btnPause)
        btnLive.visibility = if (archive || paused) View.VISIBLE else View.GONE
        val seekable = canSeek()
        btnBack.visibility = if (seekable) View.VISIBLE else View.GONE
        btnFwd.visibility = if (seekable) View.VISIBLE else View.GONE

        // шкала: передача целиком; без телепрограммы — час вокруг текущего момента
        if (vod) {
            timeline.winStart = 0; timeline.winEnd = p.duration; timeline.now = p.duration; timeline.availFrom = 0
        } else if (prog != null) {
            timeline.winStart = prog.start; timeline.winEnd = prog.stop
        } else {
            val s = (at - 45 * MIN) / (15 * MIN) * (15 * MIN)
            timeline.winStart = s; timeline.winEnd = s + 60 * MIN
        }
        if (!vod) {
            timeline.now = now
            timeline.availFrom = if (ch.hasArchive) now - ch.catchupDays * DAY else now
        }
        timeline.utc = vod
        timeline.pos = pos
        timeline.invalidate()
    }

    private fun showTitle(text: String) {
        title.text = text
        title.animate().cancel()
        title.alpha = 1f
        title.animate().alpha(0f).setStartDelay(3000).setDuration(500).start()
    }

    // ---------- телепрограмма канала ----------

    private fun showGuide() {
        hideOsd()
        guide.visibility = View.VISIBLE
        fillGuide(keepPosition = false)
        guideList.requestFocus()
        updateClock()
    }

    private fun hideGuide() {
        guide.visibility = View.GONE
        updateClock()
    }

    /** Передачи канала для показа: прошедшие на глубину архива и сутки вперёд. */
    private fun programmesOf(ch: Channel): List<Programme> {
        val now = System.currentTimeMillis()
        val back = if (ch.hasArchive) ch.catchupDays * DAY else 12 * 3600_000L
        return Epg.programmes(ch).filter { it.stop > now - back && it.start < now + DAY }
    }

    private fun fillGuide(keepPosition: Boolean) {
        val ch = current()
        val now = System.currentTimeMillis()
        guideItems = programmesOf(ch)
        guideTitle.text = "${ch.number}. ${ch.name}"
        guideSub.text = when {
            guideItems.isEmpty() -> getString(if (Epg.loading) R.string.epg_loading else R.string.guide_empty)
            ch.hasArchive -> getString(R.string.guide_sub_archive, ch.catchupDays)
            else -> getString(R.string.guide_sub_noarchive)
        }
        guideAdapter.notifyDataSetChanged()
        if (!keepPosition) {
            val i = Epg.indexAt(guideItems, position())
            guideList.setSelection(if (i >= 0) i else guideItems.indexOfFirst { it.start > now }.coerceAtLeast(0))
        }
    }

    private fun pickProgramme(pos: Int) {
        val prog = guideItems.getOrNull(pos) ?: return
        val ch = current()
        val now = System.currentTimeMillis()
        when {
            prog.start > now -> toast(getString(R.string.not_started))
            ch.hasArchive && prog.start >= now - ch.catchupDays * DAY -> { hideGuide(); startArchive(prog.start); showOsd() }
            prog.isNow(now) -> { hideGuide(); goLive() }
            else -> toast(getString(R.string.no_archive))
        }
    }

    private val dayFmt = SimpleDateFormat("EE, d MMM", Locale.getDefault())

    private fun dayLabel(t: Long): String {
        val c = Calendar.getInstance()
        val today = c.get(Calendar.YEAR) * 400 + c.get(Calendar.DAY_OF_YEAR)
        c.timeInMillis = t
        return when (c.get(Calendar.YEAR) * 400 + c.get(Calendar.DAY_OF_YEAR) - today) {
            0 -> getString(R.string.today)
            -1 -> getString(R.string.yesterday)
            1 -> getString(R.string.tomorrow)
            else -> dayFmt.format(Date(t))
        }
    }

    private val guideAdapter = ProgAdapter({ guideItems }, { current() })

    /** Строки телепрограммы канала [channel] (панель справа и колонка рядом со списком каналов). */
    private inner class ProgAdapter(private val items: () -> List<Programme>, private val channel: () -> Channel) : BaseAdapter() {
        override fun getCount() = items().size
        override fun getItem(p: Int) = items()[p]
        override fun getItemId(p: Int) = p.toLong()
        override fun getView(p: Int, convert: View?, parent: ViewGroup): View {
            val v = convert ?: LayoutInflater.from(parent.context).inflate(R.layout.item_programme, parent, false)
            val prog = items()[p]
            val ch = channel()
            val now = System.currentTimeMillis()
            val watching = ch.url == current().url && prog.isNow(position()) && (archive || pausedAt > 0)
            v.findViewById<TextView>(R.id.p_time).text = clockFmt.format(Date(prog.start))
            v.findViewById<TextView>(R.id.p_day).text = dayLabel(prog.start)
            v.findViewById<TextView>(R.id.p_title).apply {
                text = prog.title
                setTextColor(when {
                    watching -> 0xFFFF9F2E.toInt()
                    prog.start > now -> 0xFF8E98B5.toInt()
                    else -> 0xFFEEF1F8.toInt()
                })
            }
            val mark = v.findViewById<TextView>(R.id.p_mark)
            when {
                prog.isNow(now) -> { mark.setText(R.string.mark_now); mark.setBackgroundResource(R.drawable.pill_live); mark.visibility = View.VISIBLE }
                prog.stop <= now && ch.hasArchive && prog.start >= now - ch.catchupDays * DAY -> {
                    mark.setText(R.string.mark_archive); mark.background = null; mark.setTextColor(0xFFFF9F2E.toInt()); mark.visibility = View.VISIBLE
                }
                else -> mark.visibility = View.GONE
            }
            if (prog.isNow(now)) mark.setTextColor(0xFFFFFFFF.toInt())
            return v
        }
    }

    // ---------- пульт ----------

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        val key = event.keyCode
        if (event.action == KeyEvent.ACTION_UP) {
            if (key == eaten) { eaten = -1; return true }
            return super.dispatchKeyEvent(event)
        }
        if (event.action != KeyEvent.ACTION_DOWN) return super.dispatchKeyEvent(event)
        if (handleKey(key, event)) { eaten = key; return true }
        return super.dispatchKeyEvent(event)
    }

    private fun handleKey(key: Int, e: KeyEvent): Boolean {
        val guideOn = guide.visibility == View.VISIBLE
        val osdOn = osd.visibility == View.VISIBLE
        if (digits.key(key)) { updateClock(); return true }
        if (key == KeyEvent.KEYCODE_LAST_CHANNEL) { onNumber("0"); return true }
        if (listOpen) {
            keepList()
            when (key) {
                KeyEvent.KEYCODE_BACK -> {
                    if (panelShowsGroups) swapPanel(deeper = true) { showPanelChannels(panelGroup) }
                    else if (chprogList.hasFocus()) leaveProg() else hideList()
                    return true
                }
                KeyEvent.KEYCODE_DPAD_RIGHT -> {
                    if (panelShowsGroups) swapPanel(deeper = true) { showPanelChannels(panelGroup) }
                    else if (!chprogList.hasFocus()) enterProg()
                    return true
                }
                KeyEvent.KEYCODE_DPAD_LEFT -> { if (chprogList.hasFocus()) leaveProg() else if (!panelShowsGroups) swapPanel(deeper = false) { showPanelGroups() }; return true }
                KeyEvent.KEYCODE_MENU, KeyEvent.KEYCODE_GUIDE -> { hideList(); showGuide(); return true }
            }
            return false // ▲▼ и OK — сам список
        }
        if (guideOn) {
            if (key == KeyEvent.KEYCODE_BACK || key == KeyEvent.KEYCODE_MENU || key == KeyEvent.KEYCODE_GUIDE || key == KeyEvent.KEYCODE_DPAD_LEFT) {
                hideGuide(); return true
            }
            return false // список передач — обычная навигация
        }
        when (key) {
            KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE, KeyEvent.KEYCODE_SPACE -> { togglePause(); showOsd(focus = false); return true }
            KeyEvent.KEYCODE_MEDIA_PLAY -> { if (player?.playWhenReady == false) togglePause(); return true }
            KeyEvent.KEYCODE_MEDIA_PAUSE -> { if (player?.playWhenReady == true) togglePause(); showOsd(focus = false); return true }
            KeyEvent.KEYCODE_MEDIA_REWIND -> { scrubKey(-1, e.repeatCount); return true }
            KeyEvent.KEYCODE_MEDIA_FAST_FORWARD -> { scrubKey(1, e.repeatCount); return true }
            KeyEvent.KEYCODE_MENU, KeyEvent.KEYCODE_GUIDE, KeyEvent.KEYCODE_PROG_BLUE -> { showGuide(); return true }
            // «канал +» на пульте — следующий номер (1001 → 1002), «канал −» — предыдущий;
            // некоторые пульты шлют вместо них PAGE_UP / PAGE_DOWN
            KeyEvent.KEYCODE_CHANNEL_UP, KeyEvent.KEYCODE_PAGE_UP -> { switchBy(1); return true }
            KeyEvent.KEYCODE_CHANNEL_DOWN, KeyEvent.KEYCODE_PAGE_DOWN -> { switchBy(-1); return true }
            KeyEvent.KEYCODE_INFO -> { showOsd(); return true }
        }
        if (osdOn && osdButtons.hasFocus()) {
            keepOsd()
            if (key == KeyEvent.KEYCODE_DPAD_UP) { timeline.requestFocus(); return true }
            if (key == KeyEvent.KEYCODE_BACK) { hideOsd(); return true }
            return false // кнопки: ◀ ▶ между кнопками, OK — нажать
        }
        // ◀ ▶ — каналы (по умолчанию): пока панели нет, ◀ ▶ переключают каналы, ▲ ▼ открывают панель,
        // а на открытой панели ◀ ▶ перематывают, как раньше
        if (!osdOn && PlayerPrefs.sideSwitch(this)) when (key) {
            KeyEvent.KEYCODE_DPAD_LEFT -> { switchBy(-1); return true }
            KeyEvent.KEYCODE_DPAD_RIGHT -> { switchBy(1); return true }
            KeyEvent.KEYCODE_DPAD_UP -> { showList(); return true }
            KeyEvent.KEYCODE_DPAD_DOWN -> { showOsd(); return true }
        }
        when (key) {
            KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT -> {
                // у канала без архива ◀ ▶ просто показывают панель
                if (!canSeek()) { if (!osdOn) showOsd() else keepOsd(); return true }
                scrubKey(if (key == KeyEvent.KEYCODE_DPAD_LEFT) -1 else 1, e.repeatCount); return true
            }
            KeyEvent.KEYCODE_DPAD_UP -> { if (osdOn) hideOsd() else switchBy(-1); return true }
            KeyEvent.KEYCODE_DPAD_DOWN -> {
                if (osdOn) { btnPause.requestFocus(); keepOsd() } else switchBy(1)
                return true
            }
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> {
                if (e.repeatCount > 0) return true
                if (osdOn) { togglePause(); keepOsd() } else showList()
                return true
            }
            KeyEvent.KEYCODE_BACK -> if (osdOn) { hideOsd(); return true }
        }
        return false
    }

    // ---------- список каналов поверх видео ----------

    /** Список открыт (во время анимации закрытия уже false — кнопки снова управляют видео). */
    private var listOpen = false

    private fun dp(v: Float) = v * resources.displayMetrics.density

    /** Список каналов выезжает слева: сдвиг + проявление, с замедлением в конце. */
    private fun showList() {
        hideOsd()
        hideGuide()
        val wasOpen = listOpen
        listOpen = true
        val ch = current()
        // открываем ту группу, из которой смотрим
        panelGroup = if (list.size == Playlist.channels.size || list.any { it.group != ch.group }) "" else ch.group
        finishSwap()
        showPanelChannels(panelGroup, focus = ch)
        chlist.animate().cancel()
        if (!wasOpen || chlist.visibility != View.VISIBLE) {
            chlist.visibility = View.VISIBLE
            chlist.translationX = -(chlist.width.takeIf { it > 0 } ?: dp(500f).toInt()).toFloat()
            chlist.alpha = 0.3f
        }
        chlist.animate().translationX(0f).alpha(1f).setDuration(280)
            .setInterpolator(DecelerateInterpolator(2.2f)).start()
        chlistView.requestFocus()
        updateClock()
        handler.removeCallbacks(listTick); handler.postDelayed(listTick, 30_000L)
        keepList()
    }

    /** Список уезжает влево и исчезает. */
    private fun hideList() {
        handler.removeCallbacks(hideList)
        if (!listOpen) return
        listOpen = false
        updateClock()
        handler.removeCallbacks(listTick)
        hideProg()
        finishSwap()
        chlist.animate().cancel()
        chlist.animate().translationX(-chlist.width.toFloat()).alpha(0f).setDuration(200)
            .setInterpolator(AccelerateInterpolator(1.6f))
            .withEndAction { if (!listOpen) chlist.visibility = View.GONE }
            .start()
    }

    // смена «каналы ↔ группы»: старое содержимое уезжает в сторону и гаснет, новое въезжает с другой стороны.
    // deeper = к каналам (уезжает влево, новое справа), иначе к группам (уезжает вправо, новое слева)
    private var pendingSwap: Runnable? = null

    private fun swapPanel(deeper: Boolean, change: () -> Unit) {
        finishSwap()
        val shift = dp(56f) * (if (deeper) -1 else 1)
        val views = listOf<View>(chlistTitle, chlistView)
        val r = Runnable {
            pendingSwap = null
            change()
            views.forEach { v ->
                v.animate().cancel()
                v.translationX = -shift; v.alpha = 0f
                v.animate().translationX(0f).alpha(1f).setDuration(200).setInterpolator(DecelerateInterpolator(1.8f)).start()
            }
        }
        pendingSwap = r
        views.forEach { v ->
            v.animate().cancel()
            v.animate().translationX(shift).alpha(0f).setDuration(110).setInterpolator(AccelerateInterpolator()).start()
        }
        handler.postDelayed(r, 110)
    }

    /** Нажали быстрее, чем закончилась смена, — доделываем её сразу, чтобы ничего не потерялось. */
    private fun finishSwap() {
        val r = pendingSwap ?: return
        handler.removeCallbacks(r)
        r.run()
    }

    private fun keepList() {
        handler.removeCallbacks(hideList)
        handler.postDelayed(hideList, 15_000L)
    }

    /** Каналы группы [group] («» — все каналы, «★» — избранное). */
    private fun showPanelChannels(group: String, focus: Channel? = current()) {
        panelShowsGroups = false
        findViewById<TextView>(R.id.chlist_hint).setText(R.string.list_hint)
        panelGroup = group
        val all = Pin.visible(this, Playlist.channels)
        panelChannels = when (group) {
            "" -> all
            FAV -> { val favs = Playlist.favorites(this); all.filter { it.url in favs } }
            FIND -> find(panelQuery)
            else -> all.filter { it.group == group }
        }
        chlistTitle.text = getString(R.string.channels_title, if (group == FIND) "«$panelQuery»" else groupTitle(group), panelChannels.size)
        chlistTitle.setCompoundDrawablesRelativeWithIntrinsicBounds(0, 0, 0, 0)
        listAdapter.notifyDataSetChanged()
        val i = panelChannels.indexOfFirst { it.url == focus?.url }
        chlistView.setSelection(if (i >= 0) i else 0)
        progSoon()
    }

    // ---------- программа выделенного канала (правее списка) ----------

    private val showProg = Runnable { showProg() }

    /** Канал под рамкой сменился. Крошечная пауза — чтобы при удержании ▲▼ не перестраивать программу каждый раз. */
    private fun progSoon() {
        handler.removeCallbacks(showProg)
        if (listOpen && !panelShowsGroups) handler.postDelayed(showProg, 110)
    }

    private fun progFits() = resources.configuration.screenWidthDp >= 860

    private fun showProg() {
        // узкий экран (телефон) — места справа нет
        if (!listOpen || panelShowsGroups || !progFits()) return
        val ch = panelChannels.getOrNull(chlistView.selectedItemPosition) ?: current()
        val opened = chprog.visibility != View.VISIBLE
        val old = progPage.channel
        when {
            opened || old == null -> { progSpare.hide(); progPage.fill(ch); progPage.show() }
            old.url == ch.url -> progPage.fill(ch)
            else -> {
                // старая программа гаснет и чуть отъезжает, новая мягко выплывает с той стороны, куда листали
                val from = panelChannels.indexOfFirst { it.url == old.url }
                val dir = if (chlistView.selectedItemPosition >= from) 1 else -1
                val gone = progPage
                progPage = progSpare; progSpare = gone
                progPage.fill(ch)
                gone.leave(dir)
                progPage.enter(dir)
            }
        }
        if (opened) { chprog.visibility = View.VISIBLE; chprog.alpha = 0f; chprog.translationX = -dp(40f) }
        if (chprog.alpha < 1f) {
            chprog.animate().cancel()
            chprog.animate().alpha(1f).translationX(0f).setDuration(240).setInterpolator(DecelerateInterpolator(2f)).withEndAction(null).start()
        }
    }

    private inner class ProgPage(private val root: View) {
        val list: TvListView = root.findViewById(R.id.chprog_list)
        var channel: Channel? = null
        var items: List<Programme> = emptyList()
        private val adapter = ProgAdapter({ items }, { channel ?: current() })

        init {
            list.adapter = adapter
            list.setOnItemClickListener { _, _, pos, _ -> pickFromProg(pos) }
        }

        fun fill(ch: Channel) {
            channel = ch
            items = programmesOf(ch)
            val now = System.currentTimeMillis()
            root.findViewById<TextView>(R.id.chprog_title).text = "${ch.number}. ${ch.name}"
            root.findViewById<TextView>(R.id.chprog_sub).text = when {
                items.isEmpty() -> getString(if (Epg.loading) R.string.epg_loading else R.string.guide_empty)
                ch.hasArchive -> getString(R.string.prog_hint_archive, ch.catchupDays)
                else -> getString(R.string.prog_hint)
            }
            adapter.notifyDataSetChanged()
            val i = Epg.indexAt(items, if (ch.url == current().url && !isVod()) position() else now)
            list.setSelection(if (i >= 0) i else items.indexOfFirst { it.start > now }.coerceAtLeast(0))
        }

        fun show() { root.animate().cancel(); root.visibility = View.VISIBLE; root.alpha = 1f; root.translationY = 0f }
        fun hide() { root.animate().cancel(); root.visibility = View.INVISIBLE }

        fun leave(dir: Int) {
            root.animate().cancel()
            root.animate().alpha(0f).translationY(-dir * dp(10f)).setStartDelay(0).setDuration(150)
                .setInterpolator(DecelerateInterpolator()).withLayer().withEndAction { root.visibility = View.INVISIBLE }.start()
        }

        fun enter(dir: Int) {
            root.animate().cancel()
            root.visibility = View.VISIBLE; root.alpha = 0f; root.translationY = dir * dp(20f)
            root.animate().alpha(1f).translationY(0f).setStartDelay(60).setDuration(300)
                .setInterpolator(DecelerateInterpolator(2f)).withLayer().withEndAction(null).start()
        }
    }
    private fun hideProg() {
        handler.removeCallbacks(showProg)
        if (chprog.visibility != View.VISIBLE) return
        chprog.animate().cancel()
        chprog.animate().alpha(0f).translationX(-dp(40f)).setDuration(160).setInterpolator(AccelerateInterpolator())
            .withEndAction { chprog.visibility = View.GONE }.start()
    }

    /** ▶ из списка каналов — в программу. */
    private fun enterProg() {
        handler.removeCallbacks(showProg); showProg() // программа точно того канала, что под рамкой
        if (chprog.visibility == View.VISIBLE && progItems.isNotEmpty()) chprogList.requestFocus()
    }

    private fun leaveProg() { chlistView.requestFocus() }

    /** OK на передаче: прошедшая — запись из архива, идущая — эфир (или с начала), будущая — ещё не началась. */
    private fun pickFromProg(pos: Int) {
        val prog = progItems.getOrNull(pos) ?: return
        val ch = progChannel ?: return
        val now = System.currentTimeMillis()
        val archived = ch.hasArchive && prog.start >= now - ch.catchupDays * DAY
        when {
            prog.start > now -> toast(getString(R.string.not_started))
            prog.isNow(now) && archived -> {
                handler.removeCallbacks(hideList)
                Dialogs.choice(this, prog.title, "${ch.name} · ${clockFmt.format(Date(prog.start))} – ${clockFmt.format(Date(prog.stop))}",
                    listOf(getString(R.string.pick_live), getString(R.string.pick_start))) { watch(ch, if (it == 1) prog.start else null) }
                keepList()
            }
            prog.isNow(now) -> watch(ch, null)
            archived -> watch(ch, prog.start)
            else -> toast(getString(R.string.no_archive))
        }
    }

    /** Включить канал из списка: эфир или запись с момента [from]. */
    private fun watch(ch: Channel, from: Long?) {
        val same = ch.url == current().url
        if (!same) {
            val i = panelChannels.indexOfFirst { it.url == ch.url }
            if (i < 0) return
            list = panelChannels; index = i
        }
        hideList()
        when {
            !same -> playChannel(showName = from == null, from = from)
            from != null -> startArchive(from)
            else -> goLive()
        }
        if (from != null) showOsd()
    }

    private fun showPanelGroups() {
        panelShowsGroups = true
        findViewById<TextView>(R.id.chlist_hint).setText(R.string.list_hint_groups)
        hideProg()
        panelGroups = listOf(FIND, "", FAV) + Playlist.channels.map { it.group }.distinct()
        chlistTitle.text = getString(R.string.groups_n, panelGroups.size - 3)
        listAdapter.notifyDataSetChanged()
        chlistView.setSelection(panelGroups.indexOf(panelGroup).coerceAtLeast(0))
    }

    private fun groupTitle(g: String) = when (g) { "" -> getString(R.string.g_all); FAV -> getString(R.string.g_fav); FIND -> getString(R.string.g_search); else -> Playlist.groupName(g) }

    private fun find(q: String) = Pin.visible(this, Playlist.channels).filter { it.name.contains(q, ignoreCase = true) }

    private fun askSearch() {
        handler.removeCallbacks(hideList)
        Dialogs.search(this, panelQuery, { q -> find(q).map { it.name } }) { q ->
            panelQuery = q
            swapPanel(deeper = true) { showPanelChannels(FIND, focus = null) }
        }.setOnDismissListener { keepList() }
    }

    private fun pickFromList(pos: Int) {
        keepList()
        if (panelShowsGroups) {
            val g = panelGroups.getOrNull(pos) ?: return
            if (g == FIND) { askSearch(); return }
            if (Pin.isLocked(this, g)) Pin.ask(this) { swapPanel(deeper = true) { showPanelChannels(g, focus = null) } }
            else swapPanel(deeper = true) { showPanelChannels(g, focus = null) }
            return
        }
        val ch = panelChannels.getOrNull(pos) ?: return
        if (ch.url == current().url) { hideList(); return }
        list = panelChannels
        index = pos
        playChannel()
        listAdapter.notifyDataSetChanged()
    }

    private val listAdapter = object : BaseAdapter() {
        override fun getCount() = if (panelShowsGroups) panelGroups.size else panelChannels.size
        override fun getItem(p: Int): Any = if (panelShowsGroups) panelGroups[p] else panelChannels[p]
        override fun getItemId(p: Int) = p.toLong()
        override fun getViewTypeCount() = 2
        override fun getItemViewType(p: Int) = if (panelShowsGroups) 1 else 0
        override fun getView(p: Int, convert: View?, parent: ViewGroup): View {
            if (panelShowsGroups) {
                val v = convert ?: LayoutInflater.from(parent.context).inflate(R.layout.item_group, parent, false)
                val g = panelGroups[p]
                v.findViewById<TextView>(R.id.g_name).text = groupTitle(g)
                val all = Pin.visible(this@PlayerActivity, Playlist.channels)
                v.findViewById<TextView>(R.id.g_count).text = when (g) {
                    FIND -> ""
                    "" -> all.size
                    FAV -> Playlist.favorites(this@PlayerActivity).let { f -> all.count { it.url in f } }
                    else -> Playlist.channels.count { it.group == g }
                }.toString()
                val locked = g in Pin.lockedGroups(this@PlayerActivity)
                v.findViewById<ImageView>(R.id.g_icon).apply {
                    setImageResource(when { g == FIND -> R.drawable.ic_search; g == "" -> R.drawable.ic_apps; g == FAV -> R.drawable.ic_star; locked -> R.drawable.ic_lock; else -> R.drawable.ic_folder })
                    @Suppress("DEPRECATION") setColorFilter(resources.getColor(if (g == FAV) R.color.accent2 else R.color.muted))
                }
                v.isActivated = g == panelGroup
                return v
            }
            val v = convert ?: LayoutInflater.from(parent.context).inflate(R.layout.item_channel, parent, false)
            val ch = panelChannels[p]
            v.findViewById<TextView>(R.id.number).text = ch.number.toString()
            v.findViewById<TextView>(R.id.name).text = ch.name
            v.findViewById<TextView>(R.id.now).apply {
                val prog = Epg.at(ch, System.currentTimeMillis())
                // программа показана правее, здесь только полоска; на узком экране (телефон) колонки справа нет — пишем под названием
                val here = prog != null && !progFits()
                text = if (here) "${clockFmt.format(Date(prog!!.start))}  ${prog.title}" else ""
                visibility = if (here) View.VISIBLE else View.GONE
                v.findViewById<ProgressBar>(R.id.now_bar).let { bar ->
                    bar.visibility = if (prog != null) View.VISIBLE else View.GONE
                    if (prog != null) bar.progress =
                        ((System.currentTimeMillis() - prog.start) * 1000 / (prog.stop - prog.start).coerceAtLeast(1)).toInt().coerceIn(0, 1000)
                }
            }
            v.findViewById<View>(R.id.fav).visibility = if (ch.url in Playlist.favorites(this@PlayerActivity)) View.VISIBLE else View.GONE
            v.findViewById<View>(R.id.arch).visibility = if (ch.hasArchive) View.VISIBLE else View.GONE
            val letter = v.findViewById<TextView>(R.id.logo_letter)
            letter.text = ch.name.firstOrNull { it.isLetterOrDigit() }?.uppercase() ?: ""
            Logos.load(v.findViewById(R.id.logo), Epg.logo(ch), letter)
            v.isActivated = ch.url == current().url
            return v
        }
    }

    // ---------- номер канала и предыдущий канал ----------

    private fun onNumber(t: String) {
        val all = Pin.visible(this, Playlist.channels)
        val ch = if (t.all { it == '0' }) {
            all.firstOrNull { it.url == Playlist.prevUrl } ?: run { toast(getString(R.string.no_prev)); return }
        } else {
            val n = t.toInt()
            all.firstOrNull { it.number == n } ?: run { toast(getString(R.string.no_channel_n, t)); return }
        }
        if (ch.url == current().url) return
        // канал из текущего списка — остаёмся в нём, иначе листаем по всем каналам
        val i = list.indexOfFirst { it.url == ch.url }
        if (i >= 0) index = i else { list = all; index = all.indexOf(ch) }
        hideList()
        playChannel()
    }

    /** Свернули приложение — закрытые группы снова закрыты. */
    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        Pin.lock()
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_SHORT).show()
}

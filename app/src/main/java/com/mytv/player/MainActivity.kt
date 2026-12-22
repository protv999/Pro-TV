package com.mytv.player

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.text.format.DateFormat
import android.view.KeyEvent
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.EditText
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.ListView
import android.widget.TextView
import android.widget.Toast
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.util.UnstableApi
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import java.util.Date

/**
 * Главный экран.
 *  - Нет плейлиста: показываем 6-значный код. Владелец вводит его в админ-панели и загружает M3U.
 *  - Есть плейлист: категории | каналы | предпросмотр (как в ТВ-приставках).
 *    OK на канале — смотреть в окне справа, ещё раз OK на том же канале — во весь экран.
 */
@UnstableApi
class MainActivity : Activity() {

    companion object {
        /** Сменили язык в настройках — после пересоздания экрана вернуться туда же. */
        private var backToSettings = false
    }

    override fun attachBaseContext(base: Context) = super.attachBaseContext(Lang.wrap(base))

    private val main = Handler(Looper.getMainLooper())

    private lateinit var activation: View
    private lateinit var tv: View
    private lateinit var loading: View
    private lateinit var codeCells: android.view.ViewGroup
    private lateinit var activationStatus: TextView
    private lateinit var chip: EpgChip
    private lateinit var headGroup: TextView
    private lateinit var groupsView: ListView
    private lateinit var channelsView: ListView
    private lateinit var groupsTitle: TextView
    private lateinit var channelsTitle: TextView
    private lateinit var channelsCount: TextView
    private lateinit var channelsCol: View
    private lateinit var groupsPanel: View
    private lateinit var groupsScrim: View
    private lateinit var groupChevron: View
    private lateinit var preview: PlayerView
    private lateinit var nowName: TextView
    private lateinit var nowGroup: TextView
    private lateinit var nowStatus: TextView
    private lateinit var clock: TextView
    private lateinit var menuPanel: View
    private lateinit var pageTv: View
    private lateinit var pageSettings: View
    private lateinit var hintBar: View
    private lateinit var nowProg: TextView
    private lateinit var epgList: LinearLayout
    private var epgKey = ""
    private var epgBar: android.graphics.drawable.ClipDrawable? = null
    private val epgListener: () -> Unit = { updateEpgInfo(); updateSettings(); (channelsView.adapter as? BaseAdapter)?.notifyDataSetChanged() }

    /** Время всегда в 24-часовом виде: 07:30, 22:15. */
    private val hhmm = java.text.SimpleDateFormat("HH:mm", java.util.Locale.getDefault())

    private var player: ExoPlayer? = null
    private var previewChannel: Channel? = null

    private sealed class Group(val title: String) {
        class Search(t: String) : Group(t)
        class All(t: String) : Group(t)
        class Fav(t: String) : Group(t)
        class Recent(t: String) : Group(t)
        class Named(t: String) : Group(t)
    }

    private var groups: List<Group> = emptyList()
    private var shown: List<Channel> = emptyList()
    private var currentGroup = 1
    private var searchText = ""
    private var favs: Set<String> = emptySet()

    /** Состояние замка PIN, с которым строили списки (если поменялось — перестроить). */
    private var lockSeen = false
    private lateinit var digits: DigitInput

    private var checking = false
    private var lastState: Server.State? = null
    private var backAt = 0L

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // самый первый запуск — сначала выбор языка
        if (Lang.chosen(this) == null) { startActivity(Intent(this, LanguageActivity::class.java)); finish(); return }
        if (savedInstanceState == null) Epg.launchedAt = System.currentTimeMillis()
        setContentView(R.layout.activity_main)
        activation = findViewById(R.id.activation)
        tv = findViewById(R.id.tv)
        loading = findViewById(R.id.loading)
        codeCells = findViewById(R.id.code_cells)
        if (resources.configuration.screenWidthDp < 720) {
            // телефон вертикально: текст, под ним карточка с кодом
            val row = findViewById<android.widget.LinearLayout>(R.id.act_row)
            row.orientation = android.widget.LinearLayout.VERTICAL
            row.setPadding(dp(22).toInt(), dp(28).toInt(), dp(22).toInt(), dp(28).toInt())
            findViewById<View>(R.id.act_left).layoutParams = android.widget.LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
            findViewById<View>(R.id.act_card).let {
                it.layoutParams = android.widget.LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT).apply { topMargin = dp(28).toInt() }
                it.setPadding(dp(14).toInt(), it.paddingTop, dp(14).toInt(), it.paddingBottom)
            }
            val w = ((resources.configuration.screenWidthDp - 44 - 28) / 6f - 6).coerceAtMost(50f)
            for (i in 0 until codeCells.childCount) codeCells.getChildAt(i).let { c ->
                c.layoutParams = (c.layoutParams as ViewGroup.MarginLayoutParams).apply { width = dp(w.toInt()).toInt(); marginStart = dp(3).toInt(); marginEnd = dp(3).toInt() }
            }
        }
        activationStatus = findViewById(R.id.activation_status)
        chip = findViewById(R.id.epg_chip)
        headGroup = findViewById(R.id.head_group)
        if (resources.configuration.screenWidthDp < 720) {
            // узкий экран — в шапке только значок загрузки и короткое название группы
            findViewById<View>(R.id.chip_text).visibility = View.GONE
            headGroup.maxWidth = dp(120).toInt()
        }
        groupsView = findViewById(R.id.groups)
        channelsView = findViewById(R.id.channels)
        groupsTitle = findViewById(R.id.groups_title)
        channelsTitle = findViewById(R.id.channels_title)
        channelsCount = findViewById(R.id.channels_count)
        channelsCol = findViewById(R.id.channels_col)
        groupsPanel = findViewById(R.id.groups_panel)
        groupsScrim = findViewById(R.id.groups_scrim)
        groupChevron = findViewById(R.id.group_chevron)
        menuPanel = findViewById(R.id.menu_panel)
        menuPanel.isFocusable = false
        setupGroupsDrawer()
        setupMenu()
        preview = findViewById(R.id.preview)
        findViewById<View>(R.id.preview_frame).clipToOutline = true // видео не вылезает за скруглённые углы
        nowName = findViewById(R.id.now_name)
        nowGroup = findViewById(R.id.now_group)
        nowStatus = findViewById(R.id.now_status)
        clock = findViewById(R.id.clock)
        pageTv = findViewById(R.id.page_tv)
        pageSettings = findViewById(R.id.page_settings)
        hintBar = findViewById(R.id.hint)
        nowProg = findViewById(R.id.now_prog)
        epgList = findViewById(R.id.epg_list)
        // Показываем только строки, которые целиком влезают в окошко.
        epgList.addOnLayoutChangeListener { _, _, top, _, bottom, _, oldTop, _, oldBottom ->
            if (bottom - top != oldBottom - oldTop) epgList.post { fitEpgRows() }
        }

        setupLists()
        setupSettingsNav()
        findViewById<View>(R.id.btn_key).setOnClickListener { enterKey() }
        findViewById<View>(R.id.btn_net).setOnClickListener { Dialogs.network(this, null) }
        findViewById<View>(R.id.btn_reload).setOnClickListener { forceReload() }
        setupSettingRows()
        findViewById<View>(R.id.set_pin).setOnClickListener { pinSettings() }
        findViewById<View>(R.id.set_locked).setOnClickListener { chooseLockedGroups() }
        updatePlayerSettings()
        findViewById<TextView>(R.id.set_version).text = BuildConfig.VERSION_NAME
        digits = DigitInput(findViewById(R.id.digits)) { onNumber(it) }

        Playlist.lastUrl = Playlist.readLast(this)
        Playlist.prevUrl = Playlist.readPrev(this)
        if (Playlist.loadFromDisk(this)) showTv(autostart = savedInstanceState == null) else showActivation()
        if (backToSettings) {
            backToSettings = false
            if (tv.visibility == View.VISIBLE) { showPage(settings = true); setRows[0].first().requestFocus() }
        }
    }

    /** Уже открываем полноэкранный просмотр — окошко не запускаем (два плеера сразу тяжело для UHD). */
    private var fullscreenPending = false

    override fun onStart() {
        super.onStart()
        if (fullscreenPending) { Epg.onUpdate = epgListener; return }
        Epg.onFetch = { chip.sync(); updateSettings() }
        chip.sync()
        onStartPlayer()
        if (tv.visibility == View.VISIBLE) {
            if (lockSeen != Pin.unlocked) refreshLists()
            val ch = Pin.visible(this, Playlist.channels).firstOrNull { it.url == Playlist.lastUrl }
                ?: previewChannel?.takeIf { !Pin.isLocked(this, it.group) }
                ?: Pin.visible(this, Playlist.channels).firstOrNull()
            previewChannel = null
            ch?.let { playPreview(it) }
        }
        Epg.onUpdate = epgListener
        if (tv.visibility == View.VISIBLE) updateEpgInfo()
        main.post(ticker)
    }

    private val previewRetry = Runnable { val p = player; val ch = previewChannel; if (p != null && ch != null) Playback.play(this, p, ch) }

    private fun onStartPlayer() {
        player = Playback.create(this, preview = true).also { p ->
            p.volume = 1f
            p.addListener(object : Player.Listener {
                override fun onPlaybackStateChanged(state: Int) {
                    if (state == Player.STATE_READY) previewRetries = 0
                    updateNowStatus()
                }
                override fun onPlayerError(error: PlaybackException) {
                    if (error.errorCode == PlaybackException.ERROR_CODE_BEHIND_LIVE_WINDOW) {
                        // эфир «уехал» (подвисла сеть) — догоняем, а не показываем ошибку
                        p.seekToDefaultPosition(); p.prepare(); return
                    }
                    // обрыв — несколько попыток переподключиться (через 2, 4, 8 с)
                    if (previewRetries < 3) {
                        val delay = 2000L shl previewRetries
                        previewRetries++
                        nowStatus.text = getString(R.string.reconnecting)
                        main.removeCallbacks(previewRetry)
                        main.postDelayed(previewRetry, delay)
                        return
                    }
                    nowStatus.text = getString(R.string.play_error, previewChannel?.name ?: "")
                }
            })
            preview.player = p
            Watch.attach(this, p) { previewChannel?.name }
        }
    }

    override fun onStop() {
        super.onStop()
        fullscreenPending = false
        main.removeCallbacksAndMessages(null)
        if (Epg.onUpdate === epgListener) Epg.onUpdate = null
        Epg.onFetch = null
        chip.pause()
        releasePreview()
        val ctx = applicationContext
        Thread { runCatching { Server.sendViews(ctx) } }.start()
    }

    private var previewRetries = 0

    private fun row(id: Int) = findViewById<SettingRow>(id)

    /** Пункт с выбором из нескольких значений: окно со списком, текущее отмечено. */
    private fun <T> pickRow(id: Int, title: Int, sub: Int, values: List<T>, now: () -> T, name: (T) -> String, set: (T) -> Unit) {
        row(id).setOnClickListener {
            Dialogs.choice(this, getString(title), getString(sub), values.map(name), values.indexOf(now())) { i ->
                if (values[i] != now()) set(values[i])
                updatePlayerSettings()
            }
        }
    }

    private fun setupSettingRows() {
        pickRow(R.id.set_lang, R.string.set_lang_t, R.string.set_lang_d, Lang.all.map { it.first }, { Lang.code(this) }, { c -> Lang.all.first { it.first == c }.second }) {
            Lang.set(this, it); backToSettings = true; window.decorView.post { recreate() }
        }
        pickRow(R.id.set_epgr, R.string.set_epgr_t, R.string.set_epgr_d, PlayerPrefs.EPG_EVERY, { PlayerPrefs.epgEvery(this) }, ::epgEveryName) {
            PlayerPrefs.setEpgEvery(this, it); if (tv.visibility == View.VISIBLE) Epg.ensure(this, ownEpg())
        }
        pickRow(R.id.set_step, R.string.set_step_t, R.string.set_step_d, PlayerPrefs.STEPS, { PlayerPrefs.step(this) }, { PlayerPrefs.stepText(this, it) }) { PlayerPrefs.setStep(this, it) }
        pickRow(R.id.set_clock, R.string.set_clock_t, R.string.set_clock_d, listOf(PlayerPrefs.CLOCK_OFF, PlayerPrefs.CLOCK_TR, PlayerPrefs.CLOCK_BL, PlayerPrefs.CLOCK_BR),
            { PlayerPrefs.clock(this) }, ::clockName) { PlayerPrefs.setClock(this, it) }
        pickRow(R.id.set_buffer, R.string.set_buffer_t, R.string.set_buffer_d, listOf(PlayerPrefs.BUF_SMALL, PlayerPrefs.BUF_NORMAL, PlayerPrefs.BUF_LARGE),
            { PlayerPrefs.buffer(this) }, ::bufferName) { PlayerPrefs.setBuffer(this, it) }
        pickRow(R.id.set_open, R.string.set_open_t, R.string.set_open_d, listOf(PlayerPrefs.OPEN_LAST, PlayerPrefs.OPEN_FULL, PlayerPrefs.OPEN_LIST, PlayerPrefs.OPEN_FAV),
            { PlayerPrefs.open(this) }, ::openName) { PlayerPrefs.setOpen(this, it) }
        // два значения — нажатие просто переключает
        row(R.id.set_decoder).setOnClickListener {
            PlayerPrefs.setDecoder(this, if (PlayerPrefs.decoder(this) == PlayerPrefs.DEC_SW) PlayerPrefs.DEC_AUTO else PlayerPrefs.DEC_SW)
            updatePlayerSettings(); restartPreview()
        }
        row(R.id.set_switch).setOnClickListener { PlayerPrefs.setSideSwitch(this, !PlayerPrefs.sideSwitch(this)); updatePlayerSettings() }
        row(R.id.set_afr).setOnClickListener { PlayerPrefs.setAfr(this, !PlayerPrefs.afr(this)); updatePlayerSettings() }
        row(R.id.set_boot).setOnClickListener { PlayerPrefs.setBoot(this, !PlayerPrefs.boot(this)); updatePlayerSettings() }
        row(R.id.set_upd).setOnClickListener { checkUpdate() }
        findViewById<TextView>(R.id.set_parental_hint).text = getString(R.string.set_parental_hint, Lang.appLabel(this))
    }

    private fun epgEveryName(h: Int) = getString(when (h) { 0 -> R.string.epgr_start; 6 -> R.string.epgr_6; 24 -> R.string.epgr_24; else -> R.string.epgr_12 })
    private fun clockName(c: Int) = getString(when (c) { PlayerPrefs.CLOCK_TR -> R.string.clock_tr; PlayerPrefs.CLOCK_BL -> R.string.clock_bl; PlayerPrefs.CLOCK_BR -> R.string.clock_br; else -> R.string.v_off })
    private fun bufferName(b: Int) = getString(when (b) { PlayerPrefs.BUF_SMALL -> R.string.buf_small; PlayerPrefs.BUF_LARGE -> R.string.buf_large; else -> R.string.buf_normal })
    private fun openName(o: Int) = getString(when (o) { PlayerPrefs.OPEN_FULL -> R.string.open_full; PlayerPrefs.OPEN_LIST -> R.string.open_list; PlayerPrefs.OPEN_FAV -> R.string.g_fav; else -> R.string.open_last })
    private fun onOff(v: Boolean) = getString(if (v) R.string.v_on else R.string.v_off)

    private fun updatePlayerSettings() {
        row(R.id.set_lang).value = Lang.name(this)
        row(R.id.set_epgr).value = epgEveryName(PlayerPrefs.epgEvery(this))
        row(R.id.set_step).value = PlayerPrefs.stepText(this)
        row(R.id.set_clock).value = clockName(PlayerPrefs.clock(this))
        row(R.id.set_switch).value = if (PlayerPrefs.sideSwitch(this)) "◀ ▶" else "▲ ▼"
        row(R.id.set_buffer).value = bufferName(PlayerPrefs.buffer(this))
        row(R.id.set_decoder).value = getString(if (PlayerPrefs.decoder(this) == PlayerPrefs.DEC_SW) R.string.dec_sw else R.string.dec_hw)
        row(R.id.set_afr).value = onOff(PlayerPrefs.afr(this))
        row(R.id.set_open).value = openName(PlayerPrefs.open(this))
        row(R.id.set_boot).value = onOff(PlayerPrefs.boot(this))
        row(R.id.set_pin).value = getString(if (Pin.isSet(this)) R.string.pin_is_on else R.string.pin_is_off)
        row(R.id.set_locked).value = Pin.lockedGroups(this).size.toString()
    }

    /** «Проверить обновления»: спрашиваем сервер сейчас, не дожидаясь обычной проверки. */
    private var updChecking = false
    private fun checkUpdate() {
        if (updChecking) return
        updChecking = true
        val r = row(R.id.set_upd)
        r.value = getString(R.string.net_running)
        val ctx = applicationContext
        Thread {
            // разовый обрыв — не повод пугать ошибкой: пробуем ещё раз
            val res = runCatching { Server.state(ctx) }.recoverCatching { if (it is Server.KeyNeeded) throw it; Thread.sleep(700); Server.state(ctx) }
            runOnUiThread {
                updChecking = false
                if (isFinishing || isDestroyed) return@runOnUiThread
                val info = Updater.newer()
                res.onFailure { e -> r.value = ""; toast(getString(R.string.epg_error, e.message ?: e.javaClass.simpleName)) }
                res.onSuccess {
                    r.value = if (info != null) getString(R.string.upd_avail, info.name) else getString(R.string.upd_latest)
                    if (info != null) Updater.showNow(this) else toast(getString(R.string.upd_latest_toast, BuildConfig.VERSION_NAME))
                }
            }
        }.start()
    }

    // ---------- родительский контроль ----------

    private fun pinSettings() {
        if (!Pin.isSet(this)) { newPin(); return }
        Pin.ask(this) {
            Dialogs.choice(this, getString(R.string.pin_menu_title), getString(R.string.pin_menu_sub),
                listOf(getString(R.string.pin_change), getString(R.string.pin_remove))) { w ->
                if (w == 0) newPin()
                else { Pin.setPin(this, null); toast(getString(R.string.pin_removed)); updatePlayerSettings(); refreshLists() }
            }
        }
    }

    /** Задать новый PIN: ввести дважды (при несовпадении — просим повторить ещё раз, не начиная сначала). */
    private fun newPin() {
        Dialogs.pin(this, getString(R.string.pin_new), getString(R.string.pin_sub_new)) { first ->
            window.decorView.post {
                Dialogs.pin(this, getString(R.string.pin_repeat), getString(R.string.pin_sub_repeat)) { second ->
                    if (first != second) return@pin getString(R.string.pin_mismatch)
                    val groups = Pin.lockedGroups(this)
                    Pin.setPin(this, first)
                    Pin.setLockedGroups(this, groups)
                    toast(getString(R.string.pin_saved))
                    updatePlayerSettings()
                    if (groups.isEmpty()) window.decorView.post { chooseLockedGroups(askPin = false) } else refreshLists()
                    null
                }
            }
            null
        }
    }

    /** Отметить группы, закрытые PIN-кодом. */
    private fun chooseLockedGroups(askPin: Boolean = true) {
        if (!Pin.isSet(this)) { toast(getString(R.string.pin_need_first)); newPin(); return }
        if (askPin && !Pin.unlocked) { Pin.ask(this) { chooseLockedGroups(askPin = false) }; return }
        val names = Playlist.channels.map { it.group }.distinct()
        val locked = Pin.lockedGroups(this).toMutableSet()
        Dialogs.multi(this, getString(R.string.pick_locked), getString(R.string.pick_locked_sub), names, locked) { chosen ->
            Pin.setLockedGroups(this, chosen)
            Pin.lock()
            updatePlayerSettings()
            refreshLists()
        }
    }

    /** Замок открыли или закрыли — перестроить списки (и уйти с закрытого канала). */
    private fun refreshLists() {
        if (tv.visibility != View.VISIBLE) return
        lockSeen = Pin.unlocked
        val keep = currentGroup
        buildGroups()
        selectGroup(keep.coerceIn(0, groups.size - 1), focusChannel = previewChannel)
        val cur = previewChannel
        if (cur != null && Pin.isLocked(this, cur.group)) {
            Pin.visible(this, Playlist.channels).firstOrNull()?.let { playPreview(it) } ?: run { player?.stop(); previewChannel = null }
        }
    }

    // ---------- номер канала с пульта ----------

    private fun onNumber(t: String) {
        val all = Pin.visible(this, Playlist.channels)
        val ch = if (t.all { it == '0' }) {
            // «0» — предыдущий канал
            all.firstOrNull { it.url == Playlist.prevUrl } ?: run { toast(getString(R.string.no_prev)); return }
        } else {
            val n = t.toInt()
            all.firstOrNull { it.number == n } ?: run { toast(getString(R.string.no_channel_n, t)); return }
        }
        val g = groups.getOrNull(currentGroup)
        if (g == null || channelsOf(g).none { it.url == ch.url }) selectGroup(1, focusChannel = ch)
        else selectGroup(currentGroup, focusChannel = ch)
        closeMenu(toGroups = false); closeGroups()
        showPage(settings = false)
        channelsView.requestFocus()
        playPreview(ch)
    }

    /** Декодер сменился — пересоздать плеер окошка, чтобы он взял новый. */
    private fun restartPreview() {
        val ch = previewChannel
        releasePreview()
        onStartPlayer()
        if (ch != null && tv.visibility == View.VISIBLE) { previewChannel = null; playPreview(ch) }
    }

    private fun releasePreview() {
        preview.player = null
        player?.let { Watch.stop(this, it) }
        player?.release()
        player = null
    }

    // ---------- проверка сервера ----------

    private val ticker = object : Runnable {
        var n = 0
        override fun run() {
            clock.text = hhmm.format(Date())
            if (n % 6 == 0 && tv.visibility == View.VISIBLE) updateEpgInfo()
            // на экране кода — каждые 10 секунд, при просмотре — раз в 5 минут
            // (бесплатный Cloudflare: 100 000 запросов в сутки на всех)
            val every = if (activation.visibility == View.VISIBLE) 2 else 60
            if (n % every == 0) checkServer()
            n++
            main.postDelayed(this, 5000)
        }
    }

    /** «Ввести ключ»: принят — сразу загружаем каналы. */
    private fun enterKey() {
        val ctx = applicationContext
        Dialogs.key(this) { key, done ->
            Thread {
                val error = runCatching { Server.redeem(ctx, key) }.getOrElse { Lang.str(R.string.key_fail, it.message ?: it.javaClass.simpleName) }
                main.post {
                    done(error)
                    if (error == null) { showStatus(getString(R.string.key_ok), good = true); if (checking) checkAgain = true else checkServer() }
                }
            }.start()
        }
    }

    /** Код устройства — по цифре в ячейке; новый код появляется волной. */
    private fun showCode(code: String) {
        for (i in 0 until codeCells.childCount) {
            val c = codeCells.getChildAt(i) as TextView
            val t = code.getOrNull(i)?.toString() ?: "·"
            if (c.text.toString() == t) continue
            c.text = t
            c.alpha = 0f; c.translationY = dp(10)
            c.animate().alpha(1f).translationY(0f).setStartDelay(50L * i).setDuration(320)
                .setInterpolator(android.view.animation.PathInterpolator(0.2f, 0f, 0f, 1f)).start()
        }
    }

    /** Строка под кодом; точка: оранжевая — ждём, зелёная — подключаемся. */
    private fun showStatus(text: CharSequence, good: Boolean = false) {
        activationStatus.text = text
        findViewById<View>(R.id.act_dot).backgroundTintList =
            android.content.res.ColorStateList.valueOf(if (good) 0xFF3DDC84.toInt() else 0xFFFF9F2E.toInt())
    }

    private var dotPulse: android.animation.ObjectAnimator? = null
    private fun pulse(on: Boolean) {
        dotPulse?.cancel(); dotPulse = null
        if (on) dotPulse = android.animation.ObjectAnimator.ofFloat(findViewById(R.id.act_dot), "alpha", 1f, 0.25f).apply {
            duration = 900; repeatCount = android.animation.ValueAnimator.INFINITE; repeatMode = android.animation.ValueAnimator.REVERSE; start()
        }
    }

    private var checkAgain = false
    private fun checkServer(force: Boolean = false) {
        if (checking) return
        checking = true
        val ctx = applicationContext
        // что сейчас показывается в окне предпросмотра — для статистики «Смотрят сейчас»
        val watching = if (player?.isPlaying == true && tv.visibility == View.VISIBLE) previewChannel?.name else null
        Thread {
            val result = runCatching {
                val st = Server.state(ctx, watching)
                var changed = false
                if (st.ready) {
                    val sp = ctx.getSharedPreferences("pro_tv", Context.MODE_PRIVATE)
                    if (force || sp.getLong("updated", -1) != st.updated || !Playlist.file(ctx).exists()) {
                        main.post { if (activation.visibility == View.VISIBLE) showStatus(getString(R.string.activate_downloading), good = true) }
                        Server.download(ctx, st.url, Playlist.file(ctx)) { pct ->
                            main.post { if (activation.visibility == View.VISIBLE) showStatus(getString(R.string.activate_downloading_pct, pct), good = true) }
                        }
                        Server.saveHidden(ctx, st.hidden)
                        sp.edit().putLong("updated", st.updated).apply()
                        changed = true
                    }
                }
                st to changed
            }
            main.post {
                checking = false
                if (checkAgain) { checkAgain = false; checkServer(); return@post } // пока проверяли, ввели ключ — ответ устарел
                result.onSuccess { (st, changed) -> onState(st, changed, force) }
                result.onFailure { e ->
                    if (e is Server.KeyNeeded && (activation.visibility == View.VISIBLE || loading.visibility == View.VISIBLE || Playlist.channels.isEmpty())) {
                        showActivation()
                        if (e.code.isNotEmpty()) showCode(e.code)
                        findViewById<TextView>(R.id.act_hint).setText(R.string.key_needed)
                        showStatus(getString(R.string.activate_waiting))
                    } else if (e is Server.KeyNeeded) {
                        if (force) toast(getString(R.string.key_toast, e.code))
                    } else if (activation.visibility == View.VISIBLE || loading.visibility == View.VISIBLE) {
                        showActivation()
                        showStatus(getString(R.string.net_error, e.message ?: e.javaClass.simpleName))
                    } else if (force) {
                        toast(getString(R.string.playlist_error, e.message ?: ""))
                    }
                }
            }
        }.start()
    }

    private fun onState(st: Server.State, changed: Boolean, force: Boolean) {
        lastState = st
        if (st.ready) {
            getSharedPreferences("pro_tv", Context.MODE_PRIVATE).edit().putString("epg_own", st.epg).apply()
        }
        showCode(st.code)
        findViewById<TextView>(R.id.set_code).text = st.code
        findViewById<TextView>(R.id.set_device).text = android.os.Build.MODEL ?: "—"
        if (!st.ready) {
            // владелец отключил плейлист в админ-панели
            if (Playlist.channels.isNotEmpty()) Playlist.clear(this)
            showActivation()
            findViewById<TextView>(R.id.act_hint).setText(R.string.activate_hint)
            showStatus(getString(R.string.activate_waiting))
            return
        }
        if (changed) {
            if (Playlist.loadFromDisk(this)) {
                showTv() // там же проверяется телепрограмма: новый плейлист — она перезагрузится
                if (force) { Epg.ensure(this, st.epg, force = true); toast(getString(R.string.reloaded)) }
            } else {
                showActivation()
                showStatus(getString(R.string.playlist_empty))
            }
        } else if (Playlist.channels.isNotEmpty()) {
            Epg.ensure(this, st.epg, force = force)
        }
        updateSettings()
        // владелец выпустил новую версию — предложить обновиться
        if (!fullscreenPending) Updater.offer(this)
    }

    private fun ownEpg() = getSharedPreferences("pro_tv", Context.MODE_PRIVATE).getString("epg_own", "") ?: ""

    private fun forceReload() = checkServer(force = true)

    // ---------- экраны ----------

    private fun showActivation() {
        player?.stop()
        previewChannel = null
        loading.visibility = View.GONE
        tv.visibility = View.GONE
        if (activation.visibility != View.VISIBLE) {
            activation.visibility = View.VISIBLE
            pulse(true)
            findViewById<View>(R.id.btn_key).requestFocus() // только при появлении: экран обновляется каждые 10 секунд
        }
        Server.savedCode(this)?.let { showCode(it) }
    }

    private fun showTv(autostart: Boolean = false) {
        loading.visibility = View.GONE
        activation.visibility = View.GONE
        pulse(false)
        tv.visibility = View.VISIBLE
        favs = Playlist.favorites(this)
        lockSeen = Pin.unlocked
        buildGroups()
        val visible = Pin.visible(this, Playlist.channels)
        val lastSaved = visible.firstOrNull { it.url == Playlist.lastUrl }
        // настройка «При запуске открывать» — только когда приложение действительно открыли
        val mode = if (autostart) PlayerPrefs.open(this) else PlayerPrefs.OPEN_LAST
        var last = lastSaved ?: visible.firstOrNull()
        val favList = if (mode == PlayerPrefs.OPEN_FAV) visible.filter { it.url in favs } else emptyList()
        keepTop = false
        when {
            favList.isNotEmpty() -> {
                if (last?.url !in favs) { last = favList.first(); Playlist.saveLast(this, favList.first()) }
                selectGroup(groups.indexOfFirst { it is Group.Fav }, focusChannel = last)
            }
            // все каналы с начала списка; в окошке — последний канал
            mode == PlayerPrefs.OPEN_LIST -> { selectGroup(1); keepTop = true }
            else -> selectGroup(startGroup(last), focusChannel = last)
        }
        showPage(settings = false)
        channelsView.requestFocus()
        Epg.recount()
        Epg.ensure(this, ownEpg())
        updateSettings()
        // сразу во весь экран последний канал (если он не закрыт PIN-кодом)
        if (mode == PlayerPrefs.OPEN_FULL && lastSaved != null) {
            val idx = shown.indexOfFirst { it.url == lastSaved.url }
            if (idx >= 0) { previewChannel = lastSaved; openFullscreen(idx); return }
        }
        last?.let { playPreview(it) }
    }

    /** Запуск со «Списком каналов»: рамка остаётся в начале списка, а не прыгает на играющий канал. */
    private var keepTop = false

    private var headText = ""

    /** В шапке рядом с названием — открытая группа и сколько в ней каналов (в настройках — «Настройки»). */
    private fun updateHead() {
        val g = groups.getOrNull(currentGroup)
        val t = when {
            pageSettings.visibility == View.VISIBLE -> getString(R.string.tab_settings)
            g == null -> ""
            g is Group.Named && Pin.isLocked(this, g.title) -> Playlist.groupName(g.title)
            g is Group.Search -> getString(R.string.search_result, searchText) + " (${shown.size})"
            else -> Playlist.groupName(g.title) + " (${shown.size})"
        }
        if (t == headText) return
        val first = headText.isEmpty()
        headText = t
        headGroup.animate().cancel()
        if (first) { headGroup.text = t; headGroup.alpha = 1f; return }
        // старое название гаснет вверх, новое мягко поднимается снизу
        headGroup.animate().alpha(0f).translationY(-dp(6)).setDuration(130).withEndAction {
            headGroup.text = t
            headGroup.translationY = dp(8)
            headGroup.animate().alpha(1f).translationY(0f).setDuration(300).setInterpolator(ease).withEndAction(null).start()
        }.start()
    }

    /** Ключ группы, чтобы при следующем запуске открыть ту же группу. */
    private fun groupKey(g: Group): String? = when (g) {
        is Group.Named -> "n:" + g.title
        is Group.All -> "all"
        is Group.Fav -> "fav"
        is Group.Recent -> null // список меняется сам — при запуске открываем обычную группу
        is Group.Search -> null
    }

    private fun rememberGroup() {
        val key = groups.getOrNull(currentGroup)?.let { groupKey(it) } ?: return
        getSharedPreferences("pro_tv", Context.MODE_PRIVATE).edit().putString("last_group", key).apply()
    }

    /** При запуске — группа, где смотрели последний канал; если его там уже нет — его собственная группа, иначе «Все каналы». */
    private fun startGroup(last: Channel?): Int {
        val key = getSharedPreferences("pro_tv", Context.MODE_PRIVATE).getString("last_group", null)
        val saved = groups.indexOfFirst { groupKey(it) == key }
        if (saved >= 0 && (last == null || channelsOf(groups[saved]).any { it.url == last.url })) return saved
        if (last != null) {
            val own = groups.indexOfFirst { it is Group.Named && it.title == last.group && !Pin.isLocked(this, it.title) }
            if (own >= 0) return own
        }
        return 1 // «Все каналы»
    }

    private fun showPage(settings: Boolean) {
        val opening = settings && pageSettings.visibility != View.VISIBLE
        pageTv.visibility = if (settings) View.GONE else View.VISIBLE
        pageSettings.visibility = if (settings) View.VISIBLE else View.GONE
        hintBar.visibility = if (settings) View.INVISIBLE else View.VISIBLE
        updateHead()
        if (opening) {
            updateSettings()
            // настройки всегда открываются с раздела «Общие»; колонка разделов мягко выезжает
            curSection = -1
            showSection(0)
            setCats[0].requestFocus()
            val side = findViewById<View>(R.id.set_cats)
            side.alpha = 0f; side.translationX = -dp(24)
            side.animate().alpha(1f).translationX(0f).setDuration(320).setInterpolator(ease).start()
        }
    }

    // ---------- настройки по разделам ----------
    // Слева разделы: ▲▼ — выбрать (справа сразу показываются его пункты), ▶ или OK — к пунктам,
    // ◀ или «Назад» с пунктов — обратно к разделам.

    private val setCats by lazy { listOf(R.id.cat_general, R.id.cat_player, R.id.cat_start, R.id.cat_parental, R.id.cat_about).map { findViewById<View>(it) } }
    private val setSections by lazy { listOf(R.id.sec_general, R.id.sec_player, R.id.sec_start, R.id.sec_parental, R.id.sec_about).map { findViewById<View>(it) } }
    private val setRows by lazy {
        listOf(
            listOf(R.id.set_lang, R.id.set_epgr, R.id.btn_reload),
            listOf(R.id.set_step, R.id.set_clock, R.id.set_switch, R.id.set_buffer, R.id.set_decoder, R.id.set_afr),
            listOf(R.id.set_open, R.id.set_boot),
            listOf(R.id.set_pin, R.id.set_locked),
            listOf(R.id.set_upd),
        ).map { ids -> ids.map { findViewById<View>(it) } }
    }
    private var curSection = -1

    private fun setupSettingsNav() {
        setCats.forEachIndexed { i, cat ->
            cat.setOnFocusChangeListener { _, has -> if (has) showSection(i) }
            cat.setOnClickListener { showSection(i); setRows[i].firstOrNull()?.requestFocus() }
            cat.setOnKeyListener { _, key, e ->
                if (key == KeyEvent.KEYCODE_DPAD_RIGHT && e.action == KeyEvent.ACTION_DOWN) { setRows[i].firstOrNull()?.requestFocus(); true } else false
            }
            // с пунктов раздела влево — всегда к своему разделу (а не к соседнему)
            setRows[i].forEach { it.nextFocusLeftId = cat.id }
        }
        if (resources.configuration.screenWidthDp < 600) {
            // телефон вертикально: разделы — узкой колонкой значков, чтобы пунктам хватило места
            findViewById<ViewGroup>(R.id.set_cats).let { it.layoutParams.width = dp(76).toInt(); it.getChildAt(0).visibility = View.GONE }
            setCats.forEach { (it as TextView).text = "" }
            findViewById<TextView>(R.id.set_code).apply { textSize = 18f; letterSpacing = 0f }
        }
        // края списка разделов: дальше никуда
        setCats.last().nextFocusDownId = setCats.last().id
        setCats.first().nextFocusUpId = setCats.first().id
    }

    private fun showSection(i: Int) {
        if (i == curSection) return
        val old = setSections.getOrNull(curSection)
        curSection = i
        setCats.forEachIndexed { k, v -> v.isActivated = k == i }
        old?.animate()?.cancel()
        old?.visibility = View.GONE
        val sec = setSections[i]
        sec.scrollTo(0, 0)
        sec.visibility = View.VISIBLE
        sec.alpha = 0f
        sec.translationX = dp(28)
        sec.animate().alpha(1f).translationX(0f).setDuration(300).setInterpolator(ease).start()
    }

    /** «Назад» в настройках: с пункта — к его разделу; с раздела — к каналам. */
    private fun settingsBack(): Boolean {
        val rows = setRows.getOrNull(curSection) ?: return false
        if (rows.any { it.hasFocus() }) { setCats[curSection].requestFocus(); return true }
        return false
    }

    private fun updateSettings() {
        Server.savedCode(this)?.let { findViewById<TextView>(R.id.set_code).text = it }
        findViewById<TextView>(R.id.set_device).text = android.os.Build.MODEL ?: "—"
        val f = Playlist.file(this)
        val date = if (f.exists()) DateFormat.getDateFormat(this).format(Date(f.lastModified())) + " " +
            hhmm.format(Date(f.lastModified())) else "—"
        findViewById<TextView>(R.id.set_playlist).text = getString(R.string.set_playlist_value, Playlist.channels.size, date)
        findViewById<TextView>(R.id.set_epg).text = when {
            Epg.loading && Epg.updatedAt == 0L -> getString(R.string.epg_loading)
            Epg.sources(ownEpg()).isEmpty() -> getString(R.string.epg_none)
            Epg.updatedAt == 0L && Epg.lastError != null -> getString(R.string.epg_error, Epg.lastError)
            Epg.updatedAt == 0L -> getString(R.string.epg_loading)
            else -> getString(R.string.epg_value, Epg.channelsWithEpg, Playlist.channels.size,
                hhmm.format(Date(Epg.updatedAt))) +
                (if (Epg.loading) " · " + getString(R.string.epg_loading) else "")
        }
    }

    /** Телепрограмма под окном предпросмотра столбиком: время слева, название справа. */
    private fun updateEpgInfo() {
        val ch = previewChannel
        val now = System.currentTimeMillis()
        val list = ch?.let { Epg.programmes(it) } ?: emptyList()
        var i = Epg.indexAt(list, now)
        if (i < 0) i = list.indexOfFirst { it.start > now }   // сейчас пробел — начинаем со следующей
        if (i < 0) {
            epgKey = ""
            epgBar = null
            epgList.removeAllViews()
            nowProg.text = if (ch != null && !Epg.loading) getString(R.string.no_epg) else ""
            nowProg.visibility = if (nowProg.text.isEmpty()) View.GONE else View.VISIBLE
            return
        }
        nowProg.visibility = View.GONE
        val cur = list[i]
        val live = now >= cur.start && now < cur.stop
        val key = "${ch?.url}|${cur.start}|${list.size}|$live"
        if (key != epgKey) {
            epgKey = key
            epgList.removeAllViews()
            epgBar = null
            val tf = hhmm
            val d = resources.displayMetrics.density
            val end = minOf(list.size, i + 40)
            // Строка: «19:20 – 21:35  Название». Идущая сейчас — на светлой плашке,
            // плашка чуть светлее слева на ту часть, что уже прошла.
            for (k in i until end) {
                val pr = list[k]
                val isCur = k == i && live
                epgList.addView(TextView(this).apply {
                    text = "${tf.format(Date(pr.start))} – ${tf.format(Date(pr.stop))}  ${pr.title}"
                    textSize = 15f
                    maxLines = 1
                    ellipsize = android.text.TextUtils.TruncateAt.END
                    fontFeatureSettings = "tnum" // цифры одной ширины — названия встают ровно
                    setTextColor(if (isCur) getColor(R.color.text) else 0xB3EEF1F8.toInt())
                    setPadding((10 * d).toInt(), (4 * d).toInt(), (10 * d).toInt(), (4 * d).toInt())
                    if (isCur) {
                        val r = 6 * d
                        fun plate(c: Int) = android.graphics.drawable.GradientDrawable().apply { setColor(c); cornerRadius = r }
                        val done = android.graphics.drawable.ClipDrawable(plate(0x1AFFFFFF), android.view.Gravity.START, android.graphics.drawable.ClipDrawable.HORIZONTAL)
                        background = android.graphics.drawable.LayerDrawable(arrayOf(plate(0x29FFFFFF), done))
                        epgBar = done
                    }
                }, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, LinearLayout.LayoutParams.WRAP_CONTENT).apply {
                    bottomMargin = (2 * d).toInt()
                })
            }
            epgList.post { fitEpgRows() }
        }
        if (live) epgBar?.level = ((now - cur.start) * 10000 / (cur.stop - cur.start).coerceAtLeast(1)).toInt()
    }

    /** Прячем строки, которые не влезают целиком (чтобы не было обрезанной половинки). */
    private fun fitEpgRows() {
        val h = epgList.height
        if (h <= 0) return
        var used = 0
        var full = false
        for (k in 0 until epgList.childCount) {
            val v = epgList.getChildAt(k)
            v.visibility = View.VISIBLE
            v.measure(View.MeasureSpec.makeMeasureSpec(epgList.width, View.MeasureSpec.EXACTLY), View.MeasureSpec.UNSPECIFIED)
            val lp = v.layoutParams as LinearLayout.LayoutParams
            used += v.measuredHeight + lp.topMargin + lp.bottomMargin
            if (full || used > h) { full = true; v.visibility = View.GONE }
        }
    }
    // ---------- категории и каналы ----------

    private fun buildGroups() {
        val named = Playlist.channels.map { it.group }.distinct().map { Group.Named(it) }
        groups = listOf(Group.Search(getString(R.string.g_search)), Group.All(getString(R.string.g_all)), Group.Fav(getString(R.string.g_fav)), Group.Recent(getString(R.string.g_recent))) + named
        groupsTitle.text = getString(R.string.groups_title, Playlist.channels.size)
        (groupsView.adapter as BaseAdapter).notifyDataSetChanged()
    }

    private fun channelsOf(g: Group): List<Channel> = when (g) {
        is Group.Search -> if (searchText.isEmpty()) emptyList() else Pin.visible(this, Playlist.channels).filter { it.name.contains(searchText, ignoreCase = true) }
        is Group.All -> Pin.visible(this, Playlist.channels)
        is Group.Fav -> Pin.visible(this, Playlist.channels).filter { it.url in favs }
        is Group.Recent -> { val by = Pin.visible(this, Playlist.channels).associateBy { it.url }; Playlist.recents(this).mapNotNull { by[it] } }
        is Group.Named -> if (Pin.isLocked(this, g.title)) emptyList() else Playlist.channels.filter { it.group == g.title }
    }

    private fun countOf(g: Group): String = when (g) {
        is Group.Search -> ""
        is Group.All -> Pin.visible(this, Playlist.channels).size.toString()
        is Group.Fav -> Pin.visible(this, Playlist.channels).count { it.url in favs }.toString()
        is Group.Recent -> channelsOf(g).size.toString()
        is Group.Named -> Playlist.channels.count { it.group == g.title }.toString()
    }

    private fun selectGroup(pos: Int, focusChannel: Channel? = null) {
        if (pos !in groups.indices) return
        currentGroup = pos
        groupsView.setItemChecked(pos, true)
        val g = groups[pos]
        shown = channelsOf(g)
        val title = if (g is Group.Search) getString(R.string.search_result, searchText) else Playlist.groupName(g.title)
        val locked = g is Group.Named && Pin.isLocked(this, g.title)
        channelsTitle.text = title
        channelsCount.text = if (locked) getString(R.string.group_locked) else shown.size.toString()
        updateHead()
        (channelsView.adapter as BaseAdapter).notifyDataSetChanged()
        val idx = focusChannel?.let { c -> shown.indexOfFirst { it.url == c.url } } ?: -1
        markPlaying()
        channelsView.setSelection(if (idx >= 0) idx else 0)
    }

    private fun markPlaying() {
        val idx = shown.indexOfFirst { it.url == previewChannel?.url }
        channelsView.clearChoices()
        if (idx >= 0) channelsView.setItemChecked(idx, true)
    }

    private fun setupLists() {
        groupsView.adapter = object : BaseAdapter() {
            override fun getCount() = groups.size
            override fun getItem(p: Int) = groups[p]
            override fun getItemId(p: Int) = p.toLong()
            override fun getView(p: Int, convert: View?, parent: ViewGroup): View {
                val v = convert ?: LayoutInflater.from(parent.context).inflate(R.layout.item_group, parent, false)
                val g = groups[p]
                v.findViewById<TextView>(R.id.g_name).text = Playlist.groupName(g.title)
                v.findViewById<TextView>(R.id.g_count).text = countOf(g)
                val icon = v.findViewById<ImageView>(R.id.g_icon)
                icon.setImageResource(when (g) {
                    is Group.Search -> R.drawable.ic_search
                    is Group.All -> R.drawable.ic_apps
                    is Group.Fav -> R.drawable.ic_star
                    is Group.Recent -> R.drawable.ic_history
                    is Group.Named -> if (g.title in Pin.lockedGroups(this@MainActivity)) R.drawable.ic_lock else R.drawable.ic_folder
                })
                @Suppress("DEPRECATION") icon.setColorFilter(resources.getColor(if (g is Group.Fav) R.color.accent2 else R.color.muted))
                return v
            }
        }
        // Листание групп каналы за панелью не меняет — группа открывается только по OK (с анимацией)
        groupsView.setOnItemClickListener { _, _, pos, _ ->
            val g = groups[pos]
            when {
                g is Group.Search -> askSearch()
                g is Group.Named && Pin.isLocked(this, g.title) -> Pin.ask(this) { refreshLists(); selectGroup(pos); closeGroups(animateList = true) }
                else -> { val changed = pos != currentGroup; if (changed) selectGroup(pos); closeGroups(animateList = changed) }
            }
        }

        channelsView.adapter = object : BaseAdapter() {
            override fun getCount() = shown.size
            override fun getItem(p: Int) = shown[p]
            override fun getItemId(p: Int) = p.toLong()
            override fun getView(p: Int, convert: View?, parent: ViewGroup): View {
                val v = convert ?: LayoutInflater.from(parent.context).inflate(R.layout.item_channel_main, parent, false)
                val ch = shown[p]
                v.findViewById<TextView>(R.id.number).text = ch.number.toString()
                v.findViewById<TextView>(R.id.name).text = ch.name
                v.findViewById<View>(R.id.fav).visibility = if (ch.url in favs) View.VISIBLE else View.GONE
                v.findViewById<View>(R.id.arch).visibility = if (ch.hasArchive) View.VISIBLE else View.GONE
                val letter = v.findViewById<TextView>(R.id.logo_letter)
                letter.text = ch.name.firstOrNull { it.isLetterOrDigit() }?.uppercase() ?: ""
                Logos.load(v.findViewById<ImageView>(R.id.logo), Epg.logo(ch), letter)
                return v
            }
        }
        channelsView.emptyView = null
        // OK (или касание) на канале: первый раз — смотреть в окне справа, второй раз — во весь экран
        channelsView.setOnItemClickListener { _, _, pos, _ ->
            val ch = shown.getOrNull(pos) ?: return@setOnItemClickListener
            if (previewChannel?.url == ch.url && player?.playbackState != Player.STATE_IDLE) openFullscreen(pos)
            else playPreview(ch)
        }
        channelsView.setOnItemLongClickListener { _, _, pos, _ -> toggleFav(pos); true }
    }

    private fun askSearch() {
        Dialogs.search(this, searchText, { q -> channelsOf(q).map { it.name } }) { runSearch(it) }
    }

    private fun channelsOf(query: String) = Pin.visible(this, Playlist.channels).filter { it.name.contains(query, ignoreCase = true) }

    private fun runSearch(text: String) {
        searchText = text
        openGroup(0)
    }

    /** Открыть группу и вернуться к каналам. */
    private fun openGroup(pos: Int) {
        selectGroup(pos)
        closeMenu(toGroups = false)
        closeGroups(animateList = true)
    }

    // ---------- меню ----------
    // Каналы ◀ группы ◀ меню. Меню выезжает поверх групп так же, как группы поверх каналов.

    private var menuOpen = false
    private val menuItems by lazy { listOf(R.id.m_reload, R.id.m_net, R.id.m_settings, R.id.m_restart, R.id.m_exit).map { findViewById<View>(it) } }

    private fun setupMenu() {
        val act = mapOf<Int, () -> Unit>(
            R.id.m_reload to { closeMenu(toGroups = false); closeGroups(); toast(getString(R.string.loading)); forceReload() },
            R.id.m_net to { Dialogs.network(this, previewChannel?.url) },
            R.id.m_settings to { closeMenu(toGroups = false); closeGroups(focusChannels = false); showPage(settings = true) },
            R.id.m_restart to { startActivity(Intent(this, RestartActivity::class.java)) },
            R.id.m_exit to { finish() },
        )
        menuItems.forEach { v ->
            v.setOnClickListener { act[v.id]?.invoke() }
            v.setOnKeyListener { _, key, e ->
                if (e.action != KeyEvent.ACTION_DOWN) return@setOnKeyListener false
                when (key) {
                    KeyEvent.KEYCODE_DPAD_RIGHT -> { closeMenu(); true }
                    KeyEvent.KEYCODE_DPAD_LEFT -> true
                    KeyEvent.KEYCODE_DPAD_UP -> v === menuItems.first()
                    KeyEvent.KEYCODE_DPAD_DOWN -> v === menuItems.last()
                    else -> false
                }
            }
            v.setOnFocusChangeListener { _, has -> v.animate().translationX(if (has) dp(6) else 0f).setDuration(220).setInterpolator(ease).start() }
        }
        findViewById<View>(R.id.app_title).setOnClickListener {
            when {
                pageSettings.visibility == View.VISIBLE -> { showPage(settings = false); channelsView.requestFocus() }
                menuOpen -> { closeMenu(toGroups = false); closeGroups() }
                else -> { openGroups(); openMenu() }
            }
        }
    }

    private fun openMenu() {
        if (menuOpen) return
        menuOpen = true
        findViewById<TextView>(R.id.menu_code).text = Server.savedCode(this)?.let { getString(R.string.menu_code, it) } ?: ""
        menuPanel.animate().cancel(); groupsPanel.animate().cancel()
        if (menuPanel.visibility != View.VISIBLE) menuPanel.translationX = -menuPanel.width.toFloat()
        menuPanel.visibility = View.VISIBLE
        menuPanel.animate().translationX(0f).setDuration(340).setInterpolator(ease).withEndAction(null).start()
        // группы отступают вглубь, как каналы под группами
        groupsPanel.pivotX = groupsPanel.width.toFloat(); groupsPanel.pivotY = groupsPanel.height / 2f
        groupsPanel.animate().translationX(dp(26)).scaleX(0.96f).scaleY(0.96f).setDuration(340).setInterpolator(ease).withEndAction(null).start()
        dimGroups(0.25f)
        // пункты появляются «лесенкой»
        menuItems.forEachIndexed { i, v ->
            v.alpha = 0f
            v.animate().alpha(1f).setStartDelay(60L + 28L * i).setDuration(220).withEndAction { v.animate().startDelay = 0 }.start()
        }
        menuItems.first().requestFocus()
    }

    /** Приглушить содержимое групп под меню (сам фон остаётся плотным). */
    private fun dimGroups(to: Float) {
        val g = groupsPanel as android.view.ViewGroup
        for (i in 0 until g.childCount) g.getChildAt(i).animate().alpha(to).setDuration(260).start()
    }

    private fun closeMenu(toGroups: Boolean = true) {
        if (!menuOpen) return
        menuOpen = false
        menuPanel.animate().cancel(); groupsPanel.animate().cancel()
        menuPanel.animate().translationX(-menuPanel.width.toFloat()).setDuration(260).setInterpolator(ease)
            .withEndAction { if (!menuOpen) menuPanel.visibility = View.INVISIBLE }.start()
        groupsPanel.animate().translationX(0f).scaleX(1f).scaleY(1f).setDuration(300).setInterpolator(ease).start()
        dimGroups(1f)
        if (toGroups) groupsView.requestFocus()
    }
    // ---------- выдвижная панель групп ----------
    // Каналы занимают всю колонку. ◀ на канале (или касание заголовка) — слева выезжает панель групп,
    // каналы за ней мягко отъезжают и затемняются. Выбор группы (OK / ▶) — панель уезжает,
    // каналы новой группы появляются «лесенкой».

    private var groupsOpen = false
    private val ease = android.view.animation.PathInterpolator(0.2f, 0f, 0f, 1f) // плавное «как в iOS» замедление

    private fun dp(v: Int) = v * resources.displayMetrics.density

    private fun setupGroupsDrawer() {
        findViewById<View>(R.id.group_header).setOnClickListener { if (groupsOpen) closeGroups() else openGroups() }
        groupsScrim.setOnClickListener { closeMenu(toGroups = false); closeGroups() }
        // на узком экране (телефон) панель не шире 90% колонки
        findViewById<View>(R.id.lists_area).addOnLayoutChangeListener { v, l, _, r, _, _, _, _, _ ->
            val want = minOf(dp(330).toInt(), ((r - l) * 0.9f).toInt())
            if (want > 0 && groupsPanel.layoutParams.width != want) v.post {
                groupsPanel.layoutParams.width = want; groupsPanel.requestLayout()
                menuPanel.layoutParams.width = want - dp(30).toInt(); menuPanel.requestLayout()
            }
        }
        channelsView.setOnKeyListener { _, key, e ->
            if (key == KeyEvent.KEYCODE_DPAD_LEFT && e.action == KeyEvent.ACTION_DOWN) { openGroups(); true } else false
        }
        groupsView.setOnKeyListener { _, key, e ->
            if (e.action != KeyEvent.ACTION_DOWN) false
            else when (key) {
                KeyEvent.KEYCODE_DPAD_RIGHT -> { closeGroups(); true }
                KeyEvent.KEYCODE_DPAD_LEFT -> { openMenu(); true }
                else -> false
            }
        }
        // фокус ушёл из панели (не в меню) — прячем её
        groupsView.setOnFocusChangeListener { _, has -> if (!has && groupsOpen) groupsView.post { if (!groupsView.hasFocus() && !menuOpen) closeGroups(focusChannels = false) } }
    }

    private fun openGroups() {
        if (groupsOpen || groups.isEmpty()) return
        groupsOpen = true
        val w = (groupsPanel.width.takeIf { it > 0 } ?: dp(330).toInt()).toFloat()
        listOf(groupsPanel, groupsScrim, channelsCol, groupChevron).forEach { it.animate().cancel() }
        if (groupsPanel.visibility != View.VISIBLE) groupsPanel.translationX = -w
        groupsPanel.alpha = 1f; groupsPanel.scaleX = 1f; groupsPanel.scaleY = 1f
        groupsPanel.visibility = View.VISIBLE
        groupsPanel.animate().translationX(0f).setDuration(360).setInterpolator(ease).withEndAction(null).start()
        groupsScrim.visibility = View.VISIBLE
        groupsScrim.animate().alpha(1f).setDuration(300).setInterpolator(ease).withEndAction(null).start()
        // каналы «отступают вглубь» — как экран под шторкой в iOS
        channelsCol.pivotX = channelsCol.width.toFloat(); channelsCol.pivotY = channelsCol.height / 2f
        channelsCol.animate().translationX(dp(10)).scaleX(0.96f).scaleY(0.96f).setDuration(360).setInterpolator(ease).start()
        groupChevron.animate().rotation(180f).setDuration(360).setInterpolator(ease).start()
        groupsView.setSelection(currentGroup)
        groupsView.requestFocus()
    }

    private fun closeGroups(focusChannels: Boolean = true, animateList: Boolean = false) {
        if (!groupsOpen) { if (focusChannels) channelsView.requestFocus(); return }
        groupsOpen = false
        val w = (groupsPanel.width.takeIf { it > 0 } ?: dp(330).toInt()).toFloat()
        listOf(groupsPanel, groupsScrim, channelsCol, groupChevron).forEach { it.animate().cancel() }
        groupsPanel.animate().translationX(-w).setDuration(280).setInterpolator(ease)
            .withEndAction { if (!groupsOpen) groupsPanel.visibility = View.INVISIBLE }.start()
        groupsScrim.animate().alpha(0f).setDuration(240).setInterpolator(ease)
            .withEndAction { if (!groupsOpen) groupsScrim.visibility = View.GONE }.start()
        channelsCol.animate().translationX(0f).scaleX(1f).scaleY(1f).setDuration(320).setInterpolator(ease).start()
        groupChevron.animate().rotation(0f).setDuration(320).setInterpolator(ease).start()
        if (focusChannels) channelsView.requestFocus()
        if (animateList) channelsView.scheduleLayoutAnimation()
    }

    /** Удержали OK (или МЕНЮ) на канале — спросить, добавить ли в избранное. */
    private fun toggleFav(pos: Int) {
        val ch = shown.getOrNull(pos) ?: return
        FavDialog.show(this, ch) { favChanged() }
    }

    private fun favChanged() {
        favs = Playlist.favorites(this)
        (groupsView.adapter as BaseAdapter).notifyDataSetChanged()
        if (groups.getOrNull(currentGroup) is Group.Fav) selectGroup(currentGroup)
        else (channelsView.adapter as BaseAdapter).notifyDataSetChanged()
    }

    // ---------- просмотр ----------

    private fun playPreview(ch: Channel) {
        val p = player ?: run { previewChannel = ch; return }
        val same = previewChannel?.url == ch.url && p.playbackState != Player.STATE_IDLE
        previewChannel = ch
        Playlist.saveLast(this, ch)
        rememberGroup()
        nowName.text = "${ch.number}. ${ch.name}"
        nowGroup.text = Playlist.groupName(ch.group)
        // тот же поток уже играет (например, плейлист обновился) — только обновляем подписи
        if (!same) { previewRetries = 0; main.removeCallbacks(previewRetry); Playback.play(this, p, ch) }
        updateNowStatus()
        updateEpgInfo()
        markPlaying()
    }

    private fun updateNowStatus() {
        val p = player ?: return
        nowStatus.text = when {
            p.playerError != null -> getString(R.string.play_error, previewChannel?.name ?: "")
            p.playbackState == Player.STATE_BUFFERING -> getString(R.string.buffering)
            p.playbackState == Player.STATE_READY -> getString(R.string.playing)
            else -> ""
        }
    }

    private fun openFullscreen(pos: Int) {
        if (pos !in shown.indices) return
        PlayerActivity.list = shown
        previewChannel = shown[pos]
        Playlist.saveLast(this, shown[pos])
        rememberGroup()
        // Сразу освобождаем плеер окошка: иначе на миг работают два плеера сразу,
        // а два UHD-потока приставка не тянет (фризы, вылеты).
        releasePreview()
        fullscreenPending = true
        // NO_USER_ACTION: это не «свернули приложение», замок PIN не закрываем
        startActivity(Intent(this, PlayerActivity::class.java).putExtra(PlayerActivity.EXTRA_INDEX, pos)
            .addFlags(Intent.FLAG_ACTIVITY_NO_USER_ACTION))
    }

    override fun onResume() {
        super.onResume()
        // вернулись из полноэкранного просмотра: показать канал, на котором остановились
        if (tv.visibility == View.VISIBLE) {
            if (lockSeen != Pin.unlocked) refreshLists()
            val last = Pin.visible(this, Playlist.channels).firstOrNull { it.url == Playlist.lastUrl }
            if (last != null) {
                previewChannel = last
                nowName.text = "${last.number}. ${last.name}"
                nowGroup.text = Playlist.groupName(last.group)
                updateEpgInfo()
                val idx = shown.indexOfFirst { it.url == last.url }
                markPlaying()
                if (idx >= 0 && !keepTop) channelsView.setSelection(idx)
                keepTop = false
            }
        }
    }

    // ---------- пульт ----------

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
        // цифры пульта — номер канала (кроме случаев, когда пишем в поле ввода)
        if (tv.visibility == View.VISIBLE && currentFocus !is EditText && digits.key(keyCode)) return true
        if (tv.visibility == View.VISIBLE && keyCode == KeyEvent.KEYCODE_LAST_CHANNEL) { onNumber("0"); return true }
        if (tv.visibility == View.VISIBLE && pageTv.visibility == View.VISIBLE && channelsView.hasFocus() &&
            (keyCode == KeyEvent.KEYCODE_MENU || keyCode == KeyEvent.KEYCODE_BOOKMARK)
        ) {
            toggleFav(channelsView.selectedItemPosition); return true
        }
        if (tv.visibility == View.VISIBLE && keyCode == KeyEvent.KEYCODE_MEDIA_PLAY_PAUSE) {
            player?.let { it.playWhenReady = !it.playWhenReady }; return true
        }
        return super.onKeyDown(keyCode, event)
    }

    @Deprecated("Deprecated in Java")
    override fun onBackPressed() {
        if (tv.visibility == View.VISIBLE) {
            if (pageSettings.visibility == View.VISIBLE) {
                if (settingsBack()) return
                showPage(settings = false); channelsView.requestFocus(); return
            }
            if (menuOpen) { closeMenu(); return }
            if (groupsOpen) { closeGroups(); return }
        }
        val now = System.currentTimeMillis()
        if (now - backAt < 2000) { super.onBackPressed(); return }
        backAt = now
        toast(getString(R.string.exit_again))
    }

    /** Свернули приложение (кнопка «Домой») — закрытые группы снова закрыты. */
    override fun onUserLeaveHint() {
        super.onUserLeaveHint()
        Pin.lock()
    }

    override fun onDestroy() {
        super.onDestroy()
        if (isFinishing) Pin.lock()
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_SHORT).show()
}

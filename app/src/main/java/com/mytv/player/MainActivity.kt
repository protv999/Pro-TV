package com.mytv.player

import android.app.Activity
import android.app.AlertDialog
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
import android.view.inputmethod.EditorInfo
import android.widget.AdapterView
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

    private val main = Handler(Looper.getMainLooper())

    private lateinit var activation: View
    private lateinit var tv: View
    private lateinit var loading: View
    private lateinit var codeView: TextView
    private lateinit var activationStatus: TextView
    private lateinit var groupsView: ListView
    private lateinit var channelsView: ListView
    private lateinit var groupsTitle: TextView
    private lateinit var channelsTitle: TextView
    private lateinit var preview: PlayerView
    private lateinit var nowName: TextView
    private lateinit var nowGroup: TextView
    private lateinit var nowStatus: TextView
    private lateinit var clock: TextView
    private lateinit var tabTv: TextView
    private lateinit var tabSettings: TextView
    private lateinit var pageTv: View
    private lateinit var pageSettings: View
    private lateinit var hintBar: View
    private lateinit var nowProg: TextView
    private lateinit var epgList: LinearLayout
    private var epgKey = ""
    private var epgBar: android.widget.ProgressBar? = null
    private val epgListener: () -> Unit = { updateEpgInfo(); updateSettings(); (channelsView.adapter as? BaseAdapter)?.notifyDataSetChanged() }

    /** Время всегда в 24-часовом виде: 07:30, 22:15. */
    private val hhmm = java.text.SimpleDateFormat("HH:mm", java.util.Locale.getDefault())

    private var player: ExoPlayer? = null
    private var previewChannel: Channel? = null

    private sealed class Group(val title: String) {
        class Search(t: String) : Group(t)
        class All(t: String) : Group(t)
        class Fav(t: String) : Group(t)
        class Named(t: String) : Group(t)
    }

    private var groups: List<Group> = emptyList()
    private var shown: List<Channel> = emptyList()
    private var currentGroup = 1
    private var searchText = ""
    private var favs: Set<String> = emptySet()

    private var checking = false
    private var lastState: Server.State? = null
    private var backAt = 0L

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        activation = findViewById(R.id.activation)
        tv = findViewById(R.id.tv)
        loading = findViewById(R.id.loading)
        codeView = findViewById(R.id.code)
        if (resources.configuration.screenWidthDp < 600) {
            // Узкий экран телефона: код в одну строку, помельче
            codeView.textSize = 40f
            codeView.letterSpacing = 0.15f
            val p = (20 * resources.displayMetrics.density).toInt()
            codeView.setPadding(p, codeView.paddingTop, p, codeView.paddingBottom)
        }
        activationStatus = findViewById(R.id.activation_status)
        groupsView = findViewById(R.id.groups)
        channelsView = findViewById(R.id.channels)
        groupsTitle = findViewById(R.id.groups_title)
        channelsTitle = findViewById(R.id.channels_title)
        preview = findViewById(R.id.preview)
        nowName = findViewById(R.id.now_name)
        nowGroup = findViewById(R.id.now_group)
        nowStatus = findViewById(R.id.now_status)
        clock = findViewById(R.id.clock)
        tabTv = findViewById(R.id.tab_tv)
        tabSettings = findViewById(R.id.tab_settings)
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
        tabTv.setOnClickListener { showPage(settings = false) }
        tabSettings.setOnClickListener { showPage(settings = true) }
        findViewById<View>(R.id.btn_reload).setOnClickListener { forceReload() }
        // настройки плеера: нажатие переключает значение
        findViewById<View>(R.id.set_decoder).setOnClickListener {
            PlayerPrefs.setDecoder(this, if (PlayerPrefs.decoder(this) == PlayerPrefs.DEC_SW) PlayerPrefs.DEC_AUTO else PlayerPrefs.DEC_SW)
            updatePlayerSettings(); restartPreview()
        }
        findViewById<View>(R.id.set_buffer).setOnClickListener {
            PlayerPrefs.setBuffer(this, (PlayerPrefs.buffer(this) + 1) % 3); updatePlayerSettings()
        }
        findViewById<View>(R.id.set_afr).setOnClickListener {
            PlayerPrefs.setAfr(this, !PlayerPrefs.afr(this)); updatePlayerSettings()
        }
        updatePlayerSettings()
        findViewById<TextView>(R.id.set_version).text = BuildConfig.VERSION_NAME

        Playlist.lastUrl = Playlist.readLast(this)
        if (Playlist.loadFromDisk(this)) showTv() else showActivation()
    }

    override fun onStart() {
        super.onStart()
        onStartPlayer()
        if (tv.visibility == View.VISIBLE) {
            val ch = Playlist.channels.firstOrNull { it.url == Playlist.lastUrl } ?: previewChannel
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
        }
    }

    override fun onStop() {
        super.onStop()
        main.removeCallbacksAndMessages(null)
        if (Epg.onUpdate === epgListener) Epg.onUpdate = null
        releasePreview()
    }

    private var previewRetries = 0

    private fun updatePlayerSettings() {
        findViewById<TextView>(R.id.set_decoder).setText(if (PlayerPrefs.decoder(this) == PlayerPrefs.DEC_SW) R.string.set_decoder_sw else R.string.set_decoder_hw)
        findViewById<TextView>(R.id.set_buffer).setText(when (PlayerPrefs.buffer(this)) {
            PlayerPrefs.BUF_SMALL -> R.string.set_buffer_small
            PlayerPrefs.BUF_LARGE -> R.string.set_buffer_large
            else -> R.string.set_buffer_normal
        })
        findViewById<TextView>(R.id.set_afr).setText(if (PlayerPrefs.afr(this)) R.string.set_afr_on else R.string.set_afr_off)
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
                        main.post { if (activation.visibility == View.VISIBLE) activationStatus.setText(R.string.activate_downloading) }
                        Server.download(st.url, Playlist.file(ctx))
                        Server.saveHidden(ctx, st.hidden)
                        sp.edit().putLong("updated", st.updated).apply()
                        changed = true
                    }
                }
                st to changed
            }
            main.post {
                checking = false
                result.onSuccess { (st, changed) -> onState(st, changed, force) }
                result.onFailure { e ->
                    if (activation.visibility == View.VISIBLE || loading.visibility == View.VISIBLE) {
                        showActivation()
                        activationStatus.text = getString(R.string.net_error, e.message ?: e.javaClass.simpleName)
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
        codeView.text = st.code
        findViewById<TextView>(R.id.set_code).text = st.code
        findViewById<TextView>(R.id.set_device).text = android.os.Build.MODEL ?: "—"
        if (!st.ready) {
            // владелец отключил плейлист в админ-панели
            if (Playlist.channels.isNotEmpty()) Playlist.clear(this)
            showActivation()
            activationStatus.setText(R.string.activate_waiting)
            return
        }
        if (changed) {
            if (Playlist.loadFromDisk(this)) {
                showTv() // там же проверяется телепрограмма: новый плейлист — она перезагрузится
                if (force) { Epg.ensure(this, st.epg, force = true); toast(getString(R.string.reloaded)) }
            } else {
                showActivation()
                activationStatus.setText(R.string.playlist_empty)
            }
        } else if (Playlist.channels.isNotEmpty()) {
            Epg.ensure(this, st.epg, force = force)
        }
        updateSettings()
    }

    private fun ownEpg() = getSharedPreferences("pro_tv", Context.MODE_PRIVATE).getString("epg_own", "") ?: ""

    private fun forceReload() = checkServer(force = true)

    // ---------- экраны ----------

    private fun showActivation() {
        player?.stop()
        previewChannel = null
        loading.visibility = View.GONE
        tv.visibility = View.GONE
        activation.visibility = View.VISIBLE
        Server.savedCode(this)?.let { codeView.text = it }
    }

    private fun showTv() {
        loading.visibility = View.GONE
        activation.visibility = View.GONE
        tv.visibility = View.VISIBLE
        favs = Playlist.favorites(this)
        buildGroups()
        val last = Playlist.channels.firstOrNull { it.url == Playlist.lastUrl } ?: Playlist.channels.firstOrNull()
        selectGroup(1, focusChannel = last)
        showPage(settings = false)
        channelsView.requestFocus()
        last?.let { playPreview(it) }
        Epg.recount()
        Epg.ensure(this, ownEpg())
        updateSettings()
    }

    private fun showPage(settings: Boolean) {
        pageTv.visibility = if (settings) View.GONE else View.VISIBLE
        pageSettings.visibility = if (settings) View.VISIBLE else View.GONE
        hintBar.visibility = if (settings) View.INVISIBLE else View.VISIBLE
        tabTv.isSelected = !settings
        tabSettings.isSelected = settings
        if (settings) findViewById<View>(R.id.btn_reload).requestFocus()
    }

    private fun updateSettings() {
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
            // Ширина колонки времени — по самому широкому времени (например «22:59» или «10:59 PM»).
            val probe = android.graphics.Paint().apply { textSize = 15f * resources.displayMetrics.scaledDensity; typeface = android.graphics.Typeface.DEFAULT_BOLD }
            val cal = java.util.Calendar.getInstance()
            val timeW = listOf(10, 22).maxOf { hh -> cal.set(java.util.Calendar.HOUR_OF_DAY, hh); cal.set(java.util.Calendar.MINUTE, 59); probe.measureText(tf.format(cal.time)) }.toInt() + (14 * d).toInt()
            for (k in i until end) {
                val pr = list[k]
                val isCur = k == i && live
                val row = LinearLayout(this).apply {
                    orientation = LinearLayout.HORIZONTAL
                    setPadding(0, (4 * d).toInt(), 0, (4 * d).toInt())
                }
                row.addView(TextView(this).apply {
                    text = tf.format(Date(pr.start))
                    textSize = 15f
                    maxLines = 1
                    setTextColor(getColor(if (isCur) R.color.accent2 else R.color.muted))
                    if (isCur) setTypeface(typeface, android.graphics.Typeface.BOLD)
                }, LinearLayout.LayoutParams(timeW, LinearLayout.LayoutParams.WRAP_CONTENT))
                row.addView(TextView(this).apply {
                    text = pr.title
                    textSize = 15f
                    maxLines = 1
                    ellipsize = android.text.TextUtils.TruncateAt.END
                    setTextColor(getColor(if (isCur) R.color.text else R.color.muted))
                    if (isCur) setTypeface(typeface, android.graphics.Typeface.BOLD)
                }, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
                epgList.addView(row)
                if (isCur) {
                    // Тонкая полоска: сколько уже прошло от текущей передачи.
                    val bar = android.widget.ProgressBar(this, null, android.R.attr.progressBarStyleHorizontal).apply {
                        max = 1000
                        progressDrawable = getDrawable(R.drawable.progress_epg)
                    }
                    epgList.addView(bar, LinearLayout.LayoutParams(LinearLayout.LayoutParams.MATCH_PARENT, (3 * d).toInt()).apply {
                        marginStart = timeW
                        bottomMargin = (6 * d).toInt()
                    })
                    epgBar = bar
                }
            }
            epgList.post { fitEpgRows() }
        }
        if (live) epgBar?.progress = ((now - cur.start) * 1000 / (cur.stop - cur.start).coerceAtLeast(1)).toInt()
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
        groups = listOf(Group.Search(getString(R.string.g_search)), Group.All(getString(R.string.g_all)), Group.Fav(getString(R.string.g_fav))) + named
        groupsTitle.text = getString(R.string.groups_title, Playlist.channels.size)
        (groupsView.adapter as BaseAdapter).notifyDataSetChanged()
    }

    private fun channelsOf(g: Group): List<Channel> = when (g) {
        is Group.Search -> if (searchText.isEmpty()) emptyList() else Playlist.channels.filter { it.name.contains(searchText, ignoreCase = true) }
        is Group.All -> Playlist.channels
        is Group.Fav -> Playlist.channels.filter { it.url in favs }
        is Group.Named -> Playlist.channels.filter { it.group == g.title }
    }

    private fun countOf(g: Group): String = when (g) {
        is Group.Search -> ""
        is Group.All -> Playlist.channels.size.toString()
        is Group.Fav -> favs.size.toString()
        is Group.Named -> Playlist.channels.count { it.group == g.title }.toString()
    }

    private fun selectGroup(pos: Int, focusChannel: Channel? = null) {
        if (pos !in groups.indices) return
        currentGroup = pos
        groupsView.setItemChecked(pos, true)
        val g = groups[pos]
        shown = channelsOf(g)
        val title = if (g is Group.Search) getString(R.string.search_result, searchText) else g.title
        channelsTitle.text = getString(R.string.channels_title, title, shown.size)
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
                v.findViewById<TextView>(R.id.g_name).text = g.title
                v.findViewById<TextView>(R.id.g_count).text = countOf(g)
                val icon = v.findViewById<ImageView>(R.id.g_icon)
                icon.setImageResource(when (g) {
                    is Group.Search -> R.drawable.ic_search
                    is Group.All -> R.drawable.ic_apps
                    is Group.Fav -> R.drawable.ic_star
                    is Group.Named -> R.drawable.ic_folder
                })
                @Suppress("DEPRECATION") icon.setColorFilter(resources.getColor(if (g is Group.Fav) R.color.accent2 else R.color.muted))
                return v
            }
        }
        groupsView.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, pos: Int, id: Long) {
                if (groups[pos] !is Group.Search && pos != currentGroup) selectGroup(pos)
            }
            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }
        groupsView.setOnItemClickListener { _, _, pos, _ ->
            if (groups[pos] is Group.Search) askSearch()
            else { if (pos != currentGroup) selectGroup(pos); channelsView.requestFocus() }
        }

        channelsView.adapter = object : BaseAdapter() {
            override fun getCount() = shown.size
            override fun getItem(p: Int) = shown[p]
            override fun getItemId(p: Int) = p.toLong()
            override fun getView(p: Int, convert: View?, parent: ViewGroup): View {
                val v = convert ?: LayoutInflater.from(parent.context).inflate(R.layout.item_channel, parent, false)
                val ch = shown[p]
                v.findViewById<TextView>(R.id.number).text = ch.number.toString()
                v.findViewById<TextView>(R.id.name).text = ch.name
                v.findViewById<View>(R.id.fav).visibility = if (ch.url in favs) View.VISIBLE else View.GONE
                v.findViewById<View>(R.id.arch).visibility = if (ch.hasArchive) View.VISIBLE else View.GONE
                val letter = v.findViewById<TextView>(R.id.logo_letter)
                letter.text = ch.name.firstOrNull { it.isLetterOrDigit() }?.uppercase() ?: ""
                Logos.load(v.findViewById<ImageView>(R.id.logo), ch.logo, letter)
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
        val input = EditText(this).apply {
            setText(searchText)
            hint = getString(R.string.search_hint)
            setSingleLine()
            imeOptions = EditorInfo.IME_ACTION_SEARCH
        }
        val dlg = AlertDialog.Builder(this)
            .setTitle(R.string.g_search)
            .setView(input)
            .setPositiveButton(R.string.search_go) { _, _ -> runSearch(input.text.toString()) }
            .setNegativeButton(R.string.cancel, null)
            .create()
        input.setOnEditorActionListener { _, _, _ -> runSearch(input.text.toString()); dlg.dismiss(); true }
        dlg.show()
    }

    private fun runSearch(text: String) {
        searchText = text.trim()
        selectGroup(0)
        channelsView.requestFocus()
    }

    private fun toggleFav(pos: Int) {
        val ch = shown.getOrNull(pos) ?: return
        val added = Playlist.toggleFavorite(this, ch)
        favs = Playlist.favorites(this)
        toast(getString(if (added) R.string.fav_added else R.string.fav_removed))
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
        nowName.text = "${ch.number}. ${ch.name}"
        nowGroup.text = ch.group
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
        // Сразу освобождаем плеер окошка: иначе на миг работают два плеера сразу,
        // а два UHD-потока приставка не тянет (фризы, вылеты).
        releasePreview()
        startActivity(Intent(this, PlayerActivity::class.java).putExtra(PlayerActivity.EXTRA_INDEX, pos))
    }

    override fun onResume() {
        super.onResume()
        // вернулись из полноэкранного просмотра: показать канал, на котором остановились
        if (tv.visibility == View.VISIBLE) {
            val last = Playlist.channels.firstOrNull { it.url == Playlist.lastUrl }
            if (last != null) {
                previewChannel = last
                nowName.text = "${last.number}. ${last.name}"
                nowGroup.text = last.group
                updateEpgInfo()
                val idx = shown.indexOfFirst { it.url == last.url }
                markPlaying()
                if (idx >= 0) channelsView.setSelection(idx)
            }
        }
    }

    // ---------- пульт ----------

    override fun onKeyDown(keyCode: Int, event: KeyEvent): Boolean {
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
            if (pageSettings.visibility == View.VISIBLE) { showPage(settings = false); channelsView.requestFocus(); return }
            if (channelsView.hasFocus()) { groupsView.requestFocus(); return }
        }
        val now = System.currentTimeMillis()
        if (now - backAt < 2000) { super.onBackPressed(); return }
        backAt = now
        toast(getString(R.string.exit_again))
    }

    private fun toast(s: String) = Toast.makeText(this, s, Toast.LENGTH_SHORT).show()
}

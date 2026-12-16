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
 *  - Есть плейлист: категории | каналы | предпросмотр (как в ТВ-приставках). OK — во весь экран.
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

        setupLists()
        tabTv.setOnClickListener { showPage(settings = false) }
        tabSettings.setOnClickListener { showPage(settings = true) }
        findViewById<View>(R.id.btn_reload).setOnClickListener { forceReload() }
        findViewById<TextView>(R.id.set_version).text = BuildConfig.VERSION_NAME

        Playlist.lastUrl = Playlist.readLast(this)
        if (Playlist.loadFromDisk(this)) showTv() else showActivation()
    }

    override fun onStart() {
        super.onStart()
        player = Playback.create(this).also { p ->
            p.volume = 1f
            p.addListener(object : Player.Listener {
                override fun onPlaybackStateChanged(state: Int) = updateNowStatus()
                override fun onPlayerError(error: PlaybackException) {
                    nowStatus.text = getString(R.string.play_error, previewChannel?.name ?: "")
                }
            })
            preview.player = p
        }
        if (tv.visibility == View.VISIBLE) {
            val ch = Playlist.channels.firstOrNull { it.url == Playlist.lastUrl } ?: previewChannel
            previewChannel = null
            ch?.let { playPreview(it) }
        }
        main.post(ticker)
    }

    override fun onStop() {
        super.onStop()
        main.removeCallbacksAndMessages(null)
        preview.player = null
        player?.release()
        player = null
    }

    // ---------- проверка сервера ----------

    private val ticker = object : Runnable {
        var n = 0
        override fun run() {
            clock.text = DateFormat.getTimeFormat(this@MainActivity).format(Date())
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
                showTv()
                if (force) toast(getString(R.string.reloaded))
            } else {
                showActivation()
                activationStatus.setText(R.string.playlist_empty)
            }
        }
        updateSettings()
    }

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
            DateFormat.getTimeFormat(this).format(Date(f.lastModified())) else "—"
        findViewById<TextView>(R.id.set_playlist).text = getString(R.string.set_playlist_value, Playlist.channels.size, date)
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

    private val previewRunnable = Runnable { pendingPreview?.let { playPreview(it) } }
    private var pendingPreview: Channel? = null

    private fun setupLists() {
        groupsView.adapter = object : BaseAdapter() {
            override fun getCount() = groups.size
            override fun getItem(p: Int) = groups[p]
            override fun getItemId(p: Int) = p.toLong()
            override fun getView(p: Int, convert: View?, parent: ViewGroup): View {
                val v = convert ?: LayoutInflater.from(parent.context).inflate(R.layout.item_group, parent, false)
                v.findViewById<TextView>(R.id.g_name).text = groups[p].title
                v.findViewById<TextView>(R.id.g_count).text = countOf(groups[p])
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
                v.findViewById<TextView>(R.id.fav).visibility = if (ch.url in favs) View.VISIBLE else View.GONE
                Logos.load(v.findViewById<ImageView>(R.id.logo), ch.logo)
                return v
            }
        }
        channelsView.emptyView = null
        channelsView.onItemSelectedListener = object : AdapterView.OnItemSelectedListener {
            override fun onItemSelected(parent: AdapterView<*>?, view: View?, pos: Int, id: Long) {
                if (!channelsView.hasFocus()) return
                // предпросмотр запускается, когда пользователь задержался на канале
                pendingPreview = shown.getOrNull(pos)
                main.removeCallbacks(previewRunnable)
                main.postDelayed(previewRunnable, 700)
            }
            override fun onNothingSelected(parent: AdapterView<*>?) {}
        }
        channelsView.setOnItemClickListener { _, _, pos, _ -> openFullscreen(pos) }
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
        if (previewChannel?.url == ch.url && p.playbackState != Player.STATE_IDLE) return
        previewChannel = ch
        Playlist.saveLast(this, ch)
        nowName.text = "${ch.number}. ${ch.name}"
        nowGroup.text = ch.group
        Playback.play(this, p, ch)
        updateNowStatus()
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
        main.removeCallbacks(previewRunnable)
        PlayerActivity.list = shown
        previewChannel = shown[pos]
        Playlist.saveLast(this, shown[pos])
        startActivity(Intent(this, PlayerActivity::class.java).putExtra(PlayerActivity.EXTRA_INDEX, pos))
    }

    override fun onResume() {
        super.onResume()
        // вернулись из полноэкранного просмотра: показать канал, на котором остановились
        if (tv.visibility == View.VISIBLE) {
            val last = Playlist.channels.firstOrNull { it.url == Playlist.lastUrl }
            if (last != null) {
                previewChannel = last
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

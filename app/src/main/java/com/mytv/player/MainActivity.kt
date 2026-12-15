package com.mytv.player

import android.app.Activity
import android.content.Intent
import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import android.widget.BaseAdapter
import android.widget.ListView
import android.widget.TextView

/** Главный экран: список каналов. Работает и пальцем, и пультом (D-pad). */
class MainActivity : Activity() {

    private lateinit var listView: ListView
    private lateinit var status: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        setContentView(R.layout.activity_main)
        listView = findViewById(R.id.channel_list)
        status = findViewById(R.id.status)

        listView.setOnItemClickListener { _, _, position, _ ->
            startActivity(
                Intent(this, PlayerActivity::class.java)
                    .putExtra(PlayerActivity.EXTRA_INDEX, position)
            )
        }
        findViewById<View>(R.id.refresh).setOnClickListener { loadChannels() }

        loadChannels()
    }

    override fun onResume() {
        super.onResume()
        // После возврата из плеера фокус пульта — снова на списке каналов.
        if (listView.adapter != null) listView.requestFocus()
    }

    private fun loadChannels() {
        status.text = getString(R.string.loading)
        Thread {
            val error = runCatching { Channels.load(applicationContext) }.exceptionOrNull()
            runOnUiThread {
                if (isFinishing) return@runOnUiThread
                if (error != null) {
                    status.text = getString(R.string.load_error)
                    return@runOnUiThread
                }
                status.text = getString(R.string.status, Channels.list.size, Channels.source)
                listView.adapter = ChannelAdapter(Channels.list)
                listView.requestFocus()
            }
        }.start()
    }

    private inner class ChannelAdapter(private val items: List<Channel>) : BaseAdapter() {
        override fun getCount() = items.size
        override fun getItem(position: Int) = items[position]
        override fun getItemId(position: Int) = position.toLong()

        override fun getView(position: Int, convertView: View?, parent: ViewGroup): View {
            val view = convertView
                ?: layoutInflater.inflate(R.layout.item_channel, parent, false)
            val ch = items[position]
            view.findViewById<TextView>(R.id.number).text = (position + 1).toString()
            view.findViewById<TextView>(R.id.name).text = ch.name
            view.findViewById<TextView>(R.id.group).text = ch.group
            return view
        }
    }
}

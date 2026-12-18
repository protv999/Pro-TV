package com.mytv.player

import android.app.Activity
import android.app.Dialog
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.view.LayoutInflater
import android.view.View
import android.widget.Button
import android.widget.ImageView
import android.widget.TextView
import android.widget.Toast

/**
 * Окошко по центру экрана: «Добавить канал в избранное?» с логотипом и названием.
 * Видео за ним продолжает идти. [onDone] вызывается после изменения избранного.
 */
object FavDialog {
    fun show(act: Activity, ch: Channel, onDone: () -> Unit) {
        val isFav = ch.url in Playlist.favorites(act)
        val v = LayoutInflater.from(act).inflate(R.layout.dialog_fav, null)
        val letter = v.findViewById<TextView>(R.id.fav_letter)
        letter.text = ch.name.firstOrNull { it.isLetterOrDigit() }?.uppercase() ?: ""
        Logos.load(v.findViewById(R.id.fav_logo), Epg.logo(ch), letter)
        v.findViewById<View>(R.id.fav_star).visibility = if (isFav) View.VISIBLE else View.GONE
        v.findViewById<TextView>(R.id.fav_name).text = "${ch.number}. ${ch.name}"
        v.findViewById<TextView>(R.id.fav_question).setText(if (isFav) R.string.fav_ask_remove else R.string.fav_ask_add)

        val dlg = Dialog(act)
        dlg.requestWindowFeature(android.view.Window.FEATURE_NO_TITLE)
        dlg.setContentView(v)
        dlg.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        val yes = v.findViewById<Button>(R.id.fav_yes)
        yes.setText(if (isFav) R.string.fav_btn_remove else R.string.fav_btn_add)
        yes.setOnClickListener {
            val added = Playlist.toggleFavorite(act, ch)
            Toast.makeText(act, if (added) R.string.fav_added else R.string.fav_removed, Toast.LENGTH_SHORT).show()
            dlg.dismiss()
            onDone()
        }
        v.findViewById<Button>(R.id.fav_no).setOnClickListener { dlg.dismiss() }
        dlg.show()
        yes.requestFocus()
    }
}
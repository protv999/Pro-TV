package com.mytv.player

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent

/** Приставку включили — открыть «Мой ТВ», если это включено в настройках. */
class BootReceiver : BroadcastReceiver() {
    override fun onReceive(ctx: Context, intent: Intent) {
        if (intent.action != Intent.ACTION_BOOT_COMPLETED && intent.action != "android.intent.action.QUICKBOOT_POWERON") return
        if (!PlayerPrefs.boot(ctx)) return
        runCatching {
            ctx.startActivity(Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
    }
}
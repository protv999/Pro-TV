package com.mytv.player

import android.app.Activity
import android.app.ActivityManager
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.os.Handler
import android.os.Looper
import android.os.Process

/**
 * «Перезапустить приложение» из меню. Живёт в отдельном процессе: закрывает основной процесс целиком
 * (плеер, сеть, память) и открывает приложение заново — изнутри самого процесса это ненадёжно.
 */
class RestartActivity : Activity() {
    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        // небольшая пауза: главный экран успевает остановить плеер и сохранить историю
        Handler(Looper.getMainLooper()).postDelayed({
            val am = getSystemService(Context.ACTIVITY_SERVICE) as ActivityManager
            am.runningAppProcesses?.filter { it.processName == packageName && it.uid == Process.myUid() }
                ?.forEach { Process.killProcess(it.pid) }
            startActivity(Intent(this, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK))
            finish()
        }, 700)
    }
}
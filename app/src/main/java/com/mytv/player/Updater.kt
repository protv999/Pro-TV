package com.mytv.player

import android.app.Activity
import android.app.Dialog
import android.app.PendingIntent
import android.content.ActivityNotFoundException
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.graphics.Color
import android.graphics.drawable.ColorDrawable
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.view.LayoutInflater
import android.view.View
import android.widget.Button
import android.widget.TextView
import android.widget.Toast
import java.io.File

/**
 * Обновление прямо в приложении. Владелец выпускает новую версию в админ-панели, сервер сообщает о ней
 * при обычной проверке (раз в 5 минут), и приложение показывает окошко «Есть обновление».
 * APK скачивается с нашего сервера (только своим устройствам — по секретному ключу) и ставится
 * системным установщиком поверх старой версии: настройки, избранное и код сохраняются.
 */
object Updater {
    data class Info(val code: Int, val name: String, val size: Long, val force: Boolean, val note: String = "")

    /** Что предложил сервер при последней проверке (null — обновлений нет). */
    @Volatile var available: Info? = null

    private var shownCode = 0   // уже показывали в этом запуске (после «Позже» — не надоедаем)
    private var dialog: Dialog? = null

    /** Показать окошко, если есть обновление и его ещё не откладывали (обязательное — показываем всегда). */
    fun offer(act: Activity) {
        val info = available ?: return
        if (info.code <= BuildConfig.VERSION_CODE) return
        if (!info.force && info.code == shownCode) return
        if (dialog?.isShowing == true || act.isFinishing) return
        shownCode = info.code
        show(act, info)
    }

    /** Есть ли версия новее установленной. */
    fun newer(): Info? = available?.takeIf { it.code > BuildConfig.VERSION_CODE }

    /** Нажали «Проверить обновления»: показать окошко, даже если раньше выбрали «Позже». */
    fun showNow(act: Activity) {
        val info = newer() ?: return
        if (dialog?.isShowing == true || act.isFinishing) return
        shownCode = info.code
        show(act, info)
    }

    private fun show(act: Activity, info: Info) {
        val v = LayoutInflater.from(act).inflate(R.layout.dialog_update, null)
        val size = String.format("%.1f ", info.size / 1048576.0) + act.getString(R.string.u_mb)
        v.findViewById<TextView>(R.id.upd_text).text =
            act.getString(if (info.force) R.string.upd_text_force else R.string.upd_text, info.name, BuildConfig.VERSION_NAME, size)
        if (info.note.isNotBlank()) {
            v.findViewById<View>(R.id.upd_note_box).visibility = View.VISIBLE
            v.findViewById<TextView>(R.id.upd_note).text = info.note
        }
        val status = v.findViewById<TextView>(R.id.upd_status)
        val yes = v.findViewById<Button>(R.id.upd_yes)
        val no = v.findViewById<Button>(R.id.upd_no)
        val dlg = Dialog(act)
        dlg.requestWindowFeature(android.view.Window.FEATURE_NO_TITLE)
        dlg.setContentView(v)
        dlg.window?.setBackgroundDrawable(ColorDrawable(Color.TRANSPARENT))
        // обязательное — без «Позже»; «Назад» закрывает приложение
        if (info.force) {
            no.visibility = View.GONE
            dlg.setCancelable(false)
            dlg.setOnKeyListener { _, key, e ->
                if (key == android.view.KeyEvent.KEYCODE_BACK && e.action == android.view.KeyEvent.ACTION_UP) { act.finishAffinity(); true } else false
            }
        }
        no.setOnClickListener { dlg.dismiss() }
        yes.setOnClickListener {
            if (!canInstall(act)) { askPermission(act, status); return@setOnClickListener }
            yes.isEnabled = false; no.isEnabled = false
            status.visibility = View.VISIBLE
            status.text = act.getString(R.string.upd_loading, 0)
            val main = Handler(Looper.getMainLooper())
            val app = act.applicationContext
            Thread {
                val r = runCatching {
                    val file = File(app.cacheDir, "update.apk")
                    Server.downloadApk(app, file) { pct -> main.post { status.text = act.getString(R.string.upd_loading, pct) } }
                    main.post { status.text = act.getString(R.string.upd_installing) }
                    install(app, file)
                }
                main.post {
                    r.onFailure { e ->
                        status.text = act.getString(R.string.upd_error, e.message ?: e.javaClass.simpleName)
                        yes.isEnabled = true; no.isEnabled = true
                        yes.requestFocus()
                    }
                    // при успехе система покажет своё окно установки; наше закрываем
                    r.onSuccess { if (!info.force) dlg.dismiss() else { yes.isEnabled = true; yes.requestFocus() } }
                }
            }.start()
        }
        dlg.setOnDismissListener { if (dialog === dlg) dialog = null }
        dialog = dlg
        dlg.show()
        yes.requestFocus()
    }

    /** Android 8+: приложению нужно разрешение «Установка неизвестных приложений». */
    private fun canInstall(ctx: Context) =
        Build.VERSION.SDK_INT < Build.VERSION_CODES.O || ctx.packageManager.canRequestPackageInstalls()

    private fun askPermission(act: Activity, status: TextView) {
        status.visibility = View.VISIBLE
        try {
            act.startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:" + act.packageName)))
            status.text = act.getString(R.string.upd_allow, Lang.appLabel(act))
        } catch (e: ActivityNotFoundException) {
            status.text = act.getString(R.string.upd_allow_manual, Lang.appLabel(act)) // на некоторых приставках такого экрана нет
        }
    }

    /** Передать APK системному установщику (сеанс PackageInstaller — без FileProvider). */
    private fun install(ctx: Context, file: File) {
        val pi = ctx.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL)
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) params.setAppPackageName(ctx.packageName)
        val id = pi.createSession(params)
        pi.openSession(id).use { s ->
            s.openWrite("update.apk", 0, file.length()).use { out ->
                file.inputStream().use { it.copyTo(out) }
                s.fsync(out)
            }
            val flags = PendingIntent.FLAG_UPDATE_CURRENT or (if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0)
            val intent = Intent(ctx, InstallReceiver::class.java).setPackage(ctx.packageName)
            s.commit(PendingIntent.getBroadcast(ctx, id, intent, flags).intentSender)
        }
    }

    /** Ответ установщика: нужно подтверждение пользователя — показываем системное окно. */
    class InstallReceiver : BroadcastReceiver() {
        override fun onReceive(ctx: Context, intent: Intent) {
            when (intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)) {
                PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                    @Suppress("DEPRECATION")
                    val confirm = intent.getParcelableExtra<Intent>(Intent.EXTRA_INTENT) ?: return
                    confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    runCatching { ctx.startActivity(confirm) }
                }
                PackageInstaller.STATUS_SUCCESS -> Unit // приложение перезапустится (см. UpdatedReceiver)
                else -> {
                    val msg = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)
                    if (intent.getIntExtra(PackageInstaller.EXTRA_STATUS, 0) != PackageInstaller.STATUS_FAILURE_ABORTED) {
                        Toast.makeText(ctx, Lang.str(R.string.upd_failed) + (msg?.let { "\n$it" } ?: ""), Toast.LENGTH_LONG).show()
                    }
                }
            }
        }
    }

    /** Приложение обновилось — сразу открываем его снова (на телевизоре иначе нужно искать в меню). */
    class UpdatedReceiver : BroadcastReceiver() {
        override fun onReceive(ctx: Context, intent: Intent) {
            if (intent.action != Intent.ACTION_MY_PACKAGE_REPLACED) return
            File(ctx.cacheDir, "update.apk").delete()
            runCatching {
                ctx.startActivity(Intent(ctx, MainActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            }
        }
    }
}

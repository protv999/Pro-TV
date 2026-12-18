package com.mytv.player

import android.app.AlertDialog
import android.content.Context
import android.text.InputFilter
import android.text.InputType
import android.view.Gravity
import android.view.WindowManager
import android.widget.EditText
import android.widget.Toast
import java.security.MessageDigest

/**
 * Родительский контроль: PIN-код на выбранные группы.
 * Пока PIN не введён, каналы закрытых групп не видны ни в «Все каналы», ни в поиске, ни в избранном.
 * После верного PIN группы открыты, пока приложение не свернули или не закрыли.
 */
object Pin {
    private const val PREFS = "pin"

    /** PIN введён в этом сеансе. */
    var unlocked = false
        private set

    private fun sp(ctx: Context) = ctx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)

    private fun hash(pin: String): String =
        MessageDigest.getInstance("SHA-256").digest("pro-tv:$pin".toByteArray()).joinToString("") { "%02x".format(it) }

    fun isSet(ctx: Context) = !sp(ctx).getString("hash", null).isNullOrEmpty()
    fun check(ctx: Context, pin: String) = isSet(ctx) && sp(ctx).getString("hash", "") == hash(pin)

    fun setPin(ctx: Context, pin: String?) {
        val e = sp(ctx).edit()
        if (pin.isNullOrEmpty()) e.remove("hash").remove("groups") else e.putString("hash", hash(pin))
        e.apply()
        unlocked = false
    }

    fun lockedGroups(ctx: Context): Set<String> =
        if (isSet(ctx)) sp(ctx).getStringSet("groups", emptySet()) ?: emptySet() else emptySet()

    fun setLockedGroups(ctx: Context, groups: Set<String>) = sp(ctx).edit().putStringSet("groups", groups).apply()

    /** Группа закрыта и PIN ещё не вводили. */
    fun isLocked(ctx: Context, group: String) = !unlocked && group in lockedGroups(ctx)

    /** Каналы, которые сейчас можно показывать. */
    fun visible(ctx: Context, list: List<Channel>): List<Channel> {
        if (unlocked) return list
        val locked = lockedGroups(ctx)
        return if (locked.isEmpty()) list else list.filter { it.group !in locked }
    }

    /** Закрыть снова (приложение свернули). */
    fun lock() { unlocked = false }

    /** Спросить PIN; при верном — открыть группы и вызвать [onOk]. */
    fun ask(ctx: Context, title: Int = R.string.pin_enter, onOk: () -> Unit) {
        val input = pinField(ctx)
        val dlg = AlertDialog.Builder(ctx, android.R.style.Theme_DeviceDefault_Dialog_Alert)
            .setTitle(title)
            .setView(input)
            .setPositiveButton(R.string.ok, null)
            .setNegativeButton(R.string.cancel, null)
            .create()
        fun submit() {
            if (check(ctx, input.text.toString())) { unlocked = true; dlg.dismiss(); onOk() }
            else { input.setText(""); Toast.makeText(ctx, R.string.pin_wrong, Toast.LENGTH_SHORT).show() }
        }
        input.setOnEditorActionListener { _, _, _ -> submit(); true }
        dlg.setOnShowListener { dlg.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener { submit() } }
        dlg.window?.setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_STATE_ALWAYS_VISIBLE)
        dlg.show()
        input.requestFocus()
    }

    /** Поле для 4 цифр PIN (цифры можно набирать и кнопками пульта). */
    fun pinField(ctx: Context) = EditText(ctx).apply {
        inputType = InputType.TYPE_CLASS_NUMBER or InputType.TYPE_NUMBER_VARIATION_PASSWORD
        filters = arrayOf(InputFilter.LengthFilter(4))
        gravity = Gravity.CENTER
        textSize = 28f
        letterSpacing = 0.5f
        setSingleLine()
    }
}
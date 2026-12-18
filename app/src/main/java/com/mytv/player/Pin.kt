package com.mytv.player

import android.content.Context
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
        Dialogs.pin(ctx, ctx.getString(title), ctx.getString(R.string.pin_sub_enter)) { pin ->
            if (check(ctx, pin)) { unlocked = true; onOk(); null } else ctx.getString(R.string.pin_wrong)
        }
    }
}
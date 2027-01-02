package com.acplus.tv.guard

import android.content.Context
import android.os.Build
import android.os.SystemClock
import android.provider.Settings
import com.acplus.tv.system.BootOpen
import com.acplus.tv.system.DiagLog
import kotlin.math.abs

/**
 * Whether filtering keys takes the whole system down on this firmware. Xiaomi MiTV-ASTP0 (Android 9,
 * build 22.10.28.1526, issue #2204; the same stack in #249): every key an accessibility filter asks
 * for goes to Xiaomi's MitvFreezer.interceptKeyBeforeDispatching with no window, which throws on a
 * volume key, and system_server restarts: half a minute of black at each press.
 */
internal object FilterCrash {
    private const val KEY_COUNT = "guard_filter_boot_count"
    private const val KEY_BOOT_ID = "guard_filter_boot_id"
    private const val KEY_BOOT_AT = "guard_filter_boot_at"
    private const val KEY_DOWNED = "guard_filter_downed_system"

    const val SETTLED_MS = 90_000L

    private const val SAME_BOOT_SLACK_MS = 10_000L

    @Volatile private var downedNow: Boolean? = null

    @Volatile private var settled = false

    fun possible(sdk: Int, xiaomi: Boolean): Boolean = xiaomi && sdk in 24..28

    private fun prefs(context: Context) = context.getSharedPreferences("system", Context.MODE_PRIVATE)

    fun downed(context: Context): Boolean = downedNow
        ?: if (!GuardSetup.isUserUnlocked(context)) false
        else (prefs(context).getString(KEY_DOWNED, null) == Build.FINGERPRINT).also { downedNow = it }

    private fun bootCount(context: Context): Int =
        runCatching { Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, -1) }.getOrDefault(-1)

    private fun bootAt() = System.currentTimeMillis() - SystemClock.elapsedRealtime()

    fun settle(context: Context, filtering: Boolean) {
        if (settled || !GuardSetup.isUserUnlocked(context)) return
        settled = true
        val p = prefs(context)
        val noted = p.getInt(KEY_COUNT, -1)
        val count = bootCount(context)
        val sameBoot = sameBoot(p.getString(KEY_BOOT_ID, null), BootOpen.BOOT_ID, p.getLong(KEY_BOOT_AT, 0L), bootAt())
        if (restartedUnder(noted, count, sameBoot)) {
            downedNow = true
            p.edit().putString(KEY_DOWNED, Build.FINGERPRINT).remove(KEY_COUNT).remove(KEY_BOOT_ID).remove(KEY_BOOT_AT).commit()
            DiagLog.i("guard: Android restarted with keys filtered (boot count $noted to $count, same kernel boot); no keys filtered on this firmware from now on")
            return
        }
        note(context, filtering)
    }

    fun note(context: Context, filtering: Boolean) {
        if (!settled || downed(context)) return
        val p = prefs(context)
        if (filtering) {
            val count = bootCount(context)
            if (count < 0 || p.getInt(KEY_COUNT, -1) == count) return
            p.edit().putInt(KEY_COUNT, count).putString(KEY_BOOT_ID, BootOpen.BOOT_ID).putLong(KEY_BOOT_AT, bootAt()).commit()
        } else if (p.contains(KEY_COUNT)) {
            p.edit().remove(KEY_COUNT).remove(KEY_BOOT_ID).remove(KEY_BOOT_AT).commit()
        }
    }

    fun forget(context: Context) {
        downedNow = false
        prefs(context).edit().remove(KEY_DOWNED).remove(KEY_COUNT).remove(KEY_BOOT_ID).remove(KEY_BOOT_AT).commit()
    }

    internal fun sameBoot(notedId: String?, id: String?, notedAt: Long, at: Long): Boolean =
        if (notedId != null && id != null) notedId == id else notedAt > 0 && abs(notedAt - at) < SAME_BOOT_SLACK_MS

    internal fun restartedUnder(noted: Int, count: Int, sameBoot: Boolean): Boolean = noted >= 0 && count > noted && sameBoot
}

package com.acplus.tv.system

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.os.SystemClock

internal fun settingsLaunchIntent(context: Context, intent: Intent): Intent {
    var caller = context
    while (caller !is Activity && caller is ContextWrapper) {
        val base = caller.baseContext
        if (base === caller) return intent
        caller = base
    }
    if (caller !is Activity) return intent
    val info = runCatching { context.packageManager.resolveActivity(intent, 0)?.activityInfo }
        .getOrNull() ?: return intent
    if (info.packageName != "com.android.tv.settings" ||
        info.name != "com.android.tv.settings.MainSettings" ||
        info.applicationInfo.flags and ApplicationInfo.FLAG_SYSTEM == 0
    ) return intent
    return Intent(intent).apply { flags = flags and Intent.FLAG_ACTIVITY_NEW_TASK.inv() }
}

internal object LaunchFallback {
    private var rest: List<Intent> = emptyList()
    private var armedAt = 0L
    private var coveredAt = 0L

    fun arm(rest: List<Intent>) {
        this.rest = rest
        armedAt = SystemClock.uptimeMillis()
        coveredAt = 0L
    }

    /**
     * The guard is bringing AC+ back over the stock launcher it did not open. A settings page
     * that crashes on the way in shows that launcher first, so AC+ returns later than [BOUNCE_MS] (#1995).
     */
    fun coveredByStockHome() {
        val now = SystemClock.uptimeMillis()
        if (rest.isNotEmpty() && now - armedAt <= COVER_MS) coveredAt = now
    }

    fun next(): Intent? {
        val pages = rest
        rest = emptyList()
        val age = SystemClock.uptimeMillis() - armedAt
        val soon = age <= BOUNCE_MS || (coveredAt >= armedAt && age <= COVER_MS)
        if (pages.isEmpty() || !soon) return null
        arm(pages.drop(1))
        return pages.first()
    }

    private const val BOUNCE_MS = 800L
    private const val COVER_MS = 2_500L
}

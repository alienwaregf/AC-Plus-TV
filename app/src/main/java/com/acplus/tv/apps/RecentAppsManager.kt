package com.acplus.tv.apps

import android.app.ActivityManager
import android.app.usage.UsageStatsManager
import android.content.Context
import android.content.pm.PackageManager
import com.acplus.tv.LocalAdbGrants
import com.acplus.tv.music.MusicNowPlaying
import java.util.concurrent.Executors

data class RamUsage(
    val usedBytes: Long,
    val totalBytes: Long,
) {
    val fraction: Float
        get() = if (totalBytes > 0L) (usedBytes.toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f) else 0f

    fun formatLabel(): String {
        val gb = 1024.0 * 1024.0 * 1024.0
        return "内存 %.1f GB / %.1f GB".format(usedBytes / gb, totalBytes / gb)
    }
}

/**
 * Tracks recently used launchable TV apps (combining launcher launches, active media sessions,
 * and UsageStatsManager) and performs real background cleanup (killBackgroundProcesses +
 * local ADB `am force-stop`).
 */
object RecentAppsManager {
    private const val PREFS = "acplus_recent_apps"
    private const val KEY_ORDER = "order"
    private const val KEY_CLOSED_PREFIX = "closed_"
    private const val MAX_STORED = 20

    private val killExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "ACPlusAppKiller").apply { isDaemon = true }
    }

    fun recordLaunched(context: Context, pkg: String?) {
        if (pkg.isNullOrBlank() || pkg == context.packageName) return
        if (pkg.startsWith("weather:") || pkg.startsWith("store:") || pkg.startsWith("voice:") || pkg.startsWith("source:")) return
        val sp = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val list = sp.getString(KEY_ORDER, "").orEmpty()
            .split(",")
            .filter { it.isNotBlank() && it != pkg }
            .toMutableList()
        list.add(0, pkg)
        if (list.size > MAX_STORED) {
            list.subList(MAX_STORED, list.size).clear()
        }
        sp.edit()
            .putString(KEY_ORDER, list.joinToString(","))
            .remove(KEY_CLOSED_PREFIX + pkg)
            .apply()
    }

    fun getRecentPackages(context: Context, maxCount: Int = 12): List<String> {
        val myPkg = context.packageName
        val sp = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val pm = context.packageManager
        val result = LinkedHashSet<String>()

        fun canShow(pkg: String): Boolean {
            if (pkg.isBlank() || pkg == myPkg) return false
            if (pkg.startsWith("com.android.systemui") || pkg == "android") return false
            return isLaunchable(pm, pkg)
        }

        // 1) Active background media session apps (always live in background right now)
        for (pkg in MusicNowPlaying.activePackages) {
            if (canShow(pkg)) result.add(pkg)
        }

        // 2) UsageStatsManager (most accurate recency order, captures apps opened via remote shortcuts too)
        runCatching {
            val usm = context.getSystemService(Context.USAGE_STATS_SERVICE) as? UsageStatsManager
            if (usm != null) {
                val now = System.currentTimeMillis()
                val weekAgo = now - 7L * 24 * 60 * 60 * 1000
                val stats = usm.queryUsageStats(UsageStatsManager.INTERVAL_BEST, weekAgo, now)
                if (!stats.isNullOrEmpty()) {
                    stats
                        .asSequence()
                        .filter { it.lastTimeUsed > 0L && it.totalTimeInForeground > 0L }
                        .filter { it.packageName != myPkg }
                        .filter { it.lastTimeUsed > sp.getLong(KEY_CLOSED_PREFIX + it.packageName, 0L) }
                        .sortedByDescending { it.lastTimeUsed }
                        .forEach { us ->
                            if (result.size < maxCount && canShow(us.packageName)) {
                                result.add(us.packageName)
                            }
                        }
                }
            }
        }

        // 3) Apps launched from AC+ Launcher (works even when PACKAGE_USAGE_STATS is not granted)
        val savedOrder = sp.getString(KEY_ORDER, "").orEmpty()
        if (savedOrder.isNotBlank()) {
            for (pkg in savedOrder.split(",")) {
                if (result.size >= maxCount) break
                if (sp.getLong(KEY_CLOSED_PREFIX + pkg, 0L) > 0L) continue
                if (canShow(pkg)) result.add(pkg)
            }
        }

        return result.take(maxCount)
    }

    fun killApp(context: Context, pkg: String, onDone: (() -> Unit)? = null) {
        val appCtx = context.applicationContext
        val now = System.currentTimeMillis()
        val sp = appCtx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val updated = sp.getString(KEY_ORDER, "").orEmpty()
            .split(",")
            .filter { it.isNotBlank() && it != pkg }
        sp.edit()
            .putString(KEY_ORDER, updated.joinToString(","))
            .putLong(KEY_CLOSED_PREFIX + pkg, now)
            .apply()
        AppSnapshotStore.delete(appCtx, pkg)

        killExecutor.execute {
            runCatching {
                val am = appCtx.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
                am?.killBackgroundProcesses(pkg)
            }
            // Also run local ADB `am force-stop` when available so background services truly stop
            runCatching {
                LocalAdbGrants.runShellSync(appCtx, "am force-stop $pkg")
            }
            onDone?.invoke()
        }
    }

    fun killAll(context: Context, pkgs: List<String>, onDone: (() -> Unit)? = null) {
        val appCtx = context.applicationContext
        val now = System.currentTimeMillis()
        val sp = appCtx.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val editor = sp.edit().putString(KEY_ORDER, "")
        for (pkg in pkgs) {
            editor.putLong(KEY_CLOSED_PREFIX + pkg, now)
        }
        editor.apply()
        AppSnapshotStore.deleteAll(appCtx)

        killExecutor.execute {
            val am = appCtx.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
            for (pkg in pkgs) {
                runCatching { am?.killBackgroundProcesses(pkg) }
            }
            if (pkgs.isNotEmpty()) {
                val cmd = pkgs.joinToString("; ") { "am force-stop $it" }
                runCatching { LocalAdbGrants.runShellSync(appCtx, cmd) }
            }
            onDone?.invoke()
        }
    }

    fun readRamUsage(context: Context): RamUsage {
        val am = context.getSystemService(Context.ACTIVITY_SERVICE) as? ActivityManager
            ?: return RamUsage(0L, 0L)
        val mi = ActivityManager.MemoryInfo()
        am.getMemoryInfo(mi)
        val used = (mi.totalMem - mi.availMem).coerceAtLeast(0L)
        return RamUsage(usedBytes = used, totalBytes = mi.totalMem.coerceAtLeast(1L))
    }

    private fun isLaunchable(pm: PackageManager, pkg: String): Boolean {
        return runCatching {
            pm.getLeanbackLaunchIntentForPackage(pkg) != null ||
                pm.getLaunchIntentForPackage(pkg) != null
        }.getOrDefault(false)
    }
}

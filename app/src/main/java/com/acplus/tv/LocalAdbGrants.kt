package com.acplus.tv

import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import java.io.IOException
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

object LocalAdbGrants {
    private const val TAG = "LocalAdbGrants"
    private const val PREFS = "acplus_home_setup"
    private const val KEY_USER_SET_HOME = "user_set_default_home"
    private const val KEY_LAST_REAPPLIED_BOOT = "last_reapplied_boot"
    private val main = Handler(Looper.getMainLooper())
    private val bootReapplyScheduled = AtomicBoolean(false)

    private enum class TvVendor { TCL, HISENSE, SKYWORTH, STOCK }

    private fun detectVendor(): TvVendor {
        val sig = "${Build.MANUFACTURER} ${Build.BRAND} ${Build.PRODUCT} ${Build.MODEL}".lowercase(Locale.US)
        return when {
            sig.contains("tcl") || sig.contains("ffalcon") || sig.contains("thunderbird") -> TvVendor.TCL
            sig.contains("hisense") || sig.contains("vidda") || sig.contains("juhaokan") -> TvVendor.HISENSE
            sig.contains("skyworth") || sig.contains("coocaa") || sig.contains("coolita") -> TvVendor.SKYWORTH
            else -> TvVendor.STOCK
        }
    }

    private fun currentBootToken(context: Context): String {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            val count = runCatching {
                Settings.Global.getInt(context.contentResolver, Settings.Global.BOOT_COUNT, -1)
            }.getOrDefault(-1)
            if (count >= 0) return "bc:$count"
        }
        val bootEpochMin = (System.currentTimeMillis() - SystemClock.elapsedRealtime()) / 60_000L
        return "ts:$bootEpochMin"
    }

    private fun mergeListIfPresent(currentRaw: String, item: String, sep: Char = ','): String {
        val cleaned = currentRaw.trim()
        if (cleaned.isEmpty() || cleaned == "null") return item
        val parts = cleaned.split(sep).map { it.trim() }.filter { it.isNotEmpty() && it != "null" }.toMutableList()
        if (item !in parts) parts.add(item)
        return parts.joinToString(sep.toString())
    }

    private fun applyVendorHomeOverrides(adb: Adb, pkg: String, vendor: TvVendor) {
        val mainCls = "com.acplus.tv.MainActivity"
        val component = if (pkg == "com.acplus.tv") "com.acplus.tv/.MainActivity" else "$pkg/$mainCls"
        when (vendor) {
            TvVendor.TCL -> {
                Log.i(TAG, "applying TCL/FFalcon default-home commands for $pkg")
                adb.shell("settings put system boot_app_mode boot_launcher")
                adb.shell("settings put system boot_app_componentname $component")
                adb.shell("appops set $pkg APP_AUTO_START allow")
                adb.shell("appops set $pkg APP_ASSOC_START allow")
            }
            TvVendor.HISENSE -> {
                Log.i(TAG, "applying Hisense/Vidda default-home commands for $pkg")
                adb.shell("setprop persist.vt.use_home_pkg $pkg")
                if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                    adb.shell("setprop persist.sys.boot.source_pkg $pkg")
                }
            }
            TvVendor.SKYWORTH -> {
                Log.i(TAG, "applying Skyworth/Coocaa default-home commands for $pkg")
                adb.shell("setprop persist.service.homepage.pkg $pkg")
                adb.shell("setprop persist.service.homepage.cls $mainCls")
                val curLaunch = adb.shell("settings get secure enable_launcher_components")
                adb.shell("settings put secure enable_launcher_components \"${mergeListIfPresent(curLaunch, pkg)}\"")
                val curBg = adb.shell("settings get secure enable_running_backgroud_components")
                adb.shell("settings put secure enable_running_backgroud_components \"${mergeListIfPresent(curBg, pkg)}\"")
                val curWhite = adb.shell("settings get secure com.skyworthdigital.homewhitelist")
                adb.shell("settings put secure com.skyworthdigital.homewhitelist \"${mergeListIfPresent(curWhite, pkg)}\"")
            }
            TvVendor.STOCK -> Unit
        }
    }

    /**
     * For stock Android TV devices (e.g. Sony Bravia) where a cold reboot resets the default Home
     * chooser prompt: once per physical boot, when AC+ first enters foreground and the user has
     * previously clicked "设为主屏幕", silently re-apply set-home-activity + role holder in the
     * background with zero UI/toast disruption.
     */
    fun reapplyDefaultHomeOncePerBootIfNeeded(context: Context) {
        if (BuildConfig.FLAVOR != "standard") return
        if (detectVendor() != TvVendor.STOCK) return
        val app = context.applicationContext
        val prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        if (!prefs.getBoolean(KEY_USER_SET_HOME, false)) return
        val bootToken = currentBootToken(app)
        if (prefs.getString(KEY_LAST_REAPPLIED_BOOT, null) == bootToken) return
        if (!bootReapplyScheduled.compareAndSet(false, true)) return

        prefs.edit().putString(KEY_LAST_REAPPLIED_BOOT, bootToken).apply()
        val pkg = app.packageName
        Thread({
            try {
                Adb.connect(app, 6_000) {}.use { adb ->
                    adb.shell("cmd package set-home-activity $pkg/com.acplus.tv.MainActivity")
                    adb.shell("cmd role add-role-holder android.app.role.HOME $pkg")
                    Log.i(TAG, "silent post-boot default-home re-applied for $pkg ($bootToken)")
                }
            } catch (e: Exception) {
                Log.d(TAG, "silent post-boot default-home skipped: ${e.message}")
            }
        }, "acplus-boot-home").start()
    }

    private fun post(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) block() else main.post(block)
    }

    private fun runAdb(
        context: Context,
        onWaiting: () -> Unit,
        action: (Adb, String) -> Pair<Boolean, String>,
        onResult: (Boolean, String) -> Unit,
    ) {
        val app = context.applicationContext
        val pkg = app.packageName
        Thread {
            try {
                Adb.connect(app, 60_000) {
                    post(onWaiting)
                }.use { adb ->
                    val (ok, msg) = action(adb, pkg)
                    post { onResult(ok, msg) }
                }
            } catch (e: IOException) {
                val raw = e.message.orEmpty()
                Log.w(TAG, "local adb failed: $raw")
                val reason = when {
                    raw.contains(Adb.MSG_PAIRING_REQUIRED) -> "无线调试尚未配对：请保持电视「配对码」弹窗，在手机网页（:${com.acplus.tv.wallpaper.PhoneServer.PORT}）输入 6 位配对码"
                    raw.contains(Adb.MSG_PORT_CLOSED) -> "未检测到本机 ADB 调试，请开启 USB 调试或在手机网页配对无线调试"
                    raw.contains(Adb.MSG_NOT_ACCEPTED) -> "未允许本机 ADB 调试授权"
                    else -> "本机 ADB 授权失败"
                }
                post { onResult(false, reason) }
            } catch (e: Exception) {
                Log.w(TAG, "local adb error", e)
                post { onResult(false, "本机 ADB 授权失败") }
            }
        }.start()
    }

    private fun mergeColonList(currentRaw: String, component: String): String {
        val cleaned = currentRaw.trim()
        val items = if (cleaned.isEmpty() || cleaned == "null") {
            mutableListOf()
        } else {
            cleaned.split(':').map { it.trim() }.filter { it.isNotEmpty() && it != "null" }.toMutableList()
        }
        if (component !in items) items.add(component)
        return items.joinToString(":")
    }

    /** Execute a single shell command over local/wireless ADB (used by App Switcher force-stop). */
    fun runShellSync(context: Context, command: String): String =
        Adb.connect(context.applicationContext, 8_000) {}.use { it.shell(command) }

    fun grantInstallPermission(
        context: Context,
        targetPkg: String = context.packageName,
        label: String? = null,
        onWaiting: () -> Unit,
        onResult: (Boolean, String) -> Unit,
    ) {
        val app = context.applicationContext
        runAdb(
            context = app,
            onWaiting = onWaiting,
            action = { adb, _ ->
                adb.shell("appops set $targetPkg REQUEST_INSTALL_PACKAGES allow")
                adb.shell("appops set $targetPkg ACCESS_RESTRICTED_SETTINGS allow")
                val granted = if (targetPkg == app.packageName && Build.VERSION.SDK_INT >= 26) {
                    app.packageManager.canRequestPackageInstalls()
                } else {
                    val out = adb.shell("appops get $targetPkg REQUEST_INSTALL_PACKAGES")
                    out.contains("allow", ignoreCase = true) || Build.VERSION.SDK_INT < 26
                }
                val prefix = if (!label.isNullOrBlank()) "已为「$label」" else "已"
                if (granted) true to "${prefix}赋予安装软件权限"
                else false to "权限命令已执行，但系统未生效"
            },
            onResult = onResult,
        )
    }

    fun setupDefaultHome(
        context: Context,
        onWaiting: () -> Unit,
        onResult: (Boolean, String) -> Unit,
    ) {
        val app = context.applicationContext
        runAdb(
            context = app,
            onWaiting = onWaiting,
            action = { adb, pkg ->
                adb.shell("appops set $pkg ACCESS_RESTRICTED_SETTINGS allow")
                // 1. 设为默认主屏幕（仅标准版；NoHome 版无 HOME 声明，跳过）
                val vendor = detectVendor()
                if (BuildConfig.FLAVOR == "standard") {
                    adb.shell("cmd package set-home-activity $pkg/com.acplus.tv.MainActivity")
                    adb.shell("cmd role add-role-holder android.app.role.HOME $pkg")
                    applyVendorHomeOverrides(adb, pkg, vendor)
                    app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                        .putBoolean(KEY_USER_SET_HOME, true)
                        .putString(KEY_LAST_REAPPLIED_BOOT, currentBootToken(app))
                        .apply()
                }
                // 2. 开启无障碍桌面守护（保留其他已有无障碍服务）
                val accSvc = "$pkg/com.acplus.tv.guard.HomeGuardService"
                val curAcc = adb.shell("settings get secure enabled_accessibility_services")
                val mergedAcc = mergeColonList(curAcc, accSvc)
                adb.shell("settings put secure enabled_accessibility_services \"$mergedAcc\"")
                adb.shell("settings put secure accessibility_enabled 1")
                // 3. 开启通知使用权（保留其他已有通知监听）
                val nlSvc = "$pkg/com.acplus.tv.guard.RevivalListener"
                adb.shell("cmd notification allow_listener $nlSvc")
                val curNl = adb.shell("settings get secure enabled_notification_listeners")
                if (!curNl.contains(nlSvc)) {
                    val mergedNl = mergeColonList(curNl, nlSvc)
                    adb.shell("settings put secure enabled_notification_listeners \"$mergedNl\"")
                }
                // 4. 三项系统动画缩放全部调整为 0.5x，操作更跟手
                adb.shell("settings put global window_animation_scale 0.5")
                adb.shell("settings put global transition_animation_scale 0.5")
                adb.shell("settings put global animator_duration_scale 0.5")
                val accOk = adb.shell("settings get secure enabled_accessibility_services").contains(accSvc)
                val nlOk = adb.shell("settings get secure enabled_notification_listeners").contains(nlSvc)
                if (accOk && nlOk) {
                    true to "已设为默认主屏幕并开启桌面守护与通知权限"
                } else if (accOk || nlOk) {
                    true to "已执行默认主屏幕与权限设置"
                } else {
                    false to "ADB 命令已执行，但系统未生效"
                }
            },
            onResult = onResult,
        )
    }
}

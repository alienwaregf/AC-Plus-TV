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
                    raw.contains(Adb.MSG_PAIRING_REQUIRED) -> "无线调试尚未配对：请先到电视「设置 → 开发者选项 → 无线调试 → 使用配对码配对设备」打开配对码弹窗并保持不关，再用手机打开网页（:${com.acplus.tv.wallpaper.PhoneServer.PORT}）输入 6 位配对码"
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

    /** Execute a single shell command over local/wireless ADB (used by App Switcher & Voice Assistant). */
    fun runShellSync(context: Context, command: String): String =
        Adb.connect(context.applicationContext, 8_000) {}.use { it.shell(command) }

    /**
     * Silently grants missing AI voice assistant permissions via local ADB (non-destructive merge):
     * - VoiceAccessibilityService (read/click UI in any third-party app without wiping existing services)
     * - VoiceNotificationListener (now-playing media metadata & control)
     * - SYSTEM_ALERT_WINDOW & RECORD_AUDIO
     *
     * IMPORTANT: Checks each permission first and NEVER touches REQUEST_INSTALL_PACKAGES here
     * (setting OP_REQUEST_INSTALL_PACKAGES via appops kills the running process on Android 11+!).
     */
    fun ensureVoiceFullPermissions(context: Context): Boolean {
        val app = context.applicationContext
        val pkg = app.packageName
        val accSvc = "$pkg/com.acplus.tv.voice.VoiceAccessibilityService"
        val nlSvc = "$pkg/com.acplus.tv.voice.VoiceNotificationListener"
        val assistSvc = "$pkg/com.acplus.tv.voice.VoiceAssistService"
        val needAcc = !com.acplus.tv.voice.VoiceAccessibilityService.isConnected
        val needOverlay = Build.VERSION.SDK_INT >= 23 && !android.provider.Settings.canDrawOverlays(app)
        val needAudio = androidx.core.content.ContextCompat.checkSelfPermission(
            app, android.Manifest.permission.RECORD_AUDIO,
        ) != android.content.pm.PackageManager.PERMISSION_GRANTED
        val needNl = !androidx.core.app.NotificationManagerCompat.getEnabledListenerPackages(app).contains(pkg)
        var needAssist = Build.VERSION.SDK_INT >= 23 &&
            Settings.Secure.getString(app.contentResolver, "assistant") != assistSvc
        if (needAssist && androidx.core.content.ContextCompat.checkSelfPermission(
                app, android.Manifest.permission.WRITE_SECURE_SETTINGS,
            ) == android.content.pm.PackageManager.PERMISSION_GRANTED
        ) {
            runCatching {
                Settings.Secure.putString(app.contentResolver, "assistant", assistSvc)
                Settings.Secure.putString(app.contentResolver, "voice_interaction_service", assistSvc)
                needAssist = false
                Log.i(TAG, "set default assistant directly via WRITE_SECURE_SETTINGS: $assistSvc")
            }
        }
        if (!needAcc && !needOverlay && !needAudio && !needNl && !needAssist) return true
        return runCatching {
            Adb.connect(app, 8_000) {}.use { adb ->
                if (needAcc) {
                    val curAcc = adb.shell("settings get secure enabled_accessibility_services")
                    if (!curAcc.contains(accSvc)) {
                        val mergedAcc = mergeColonList(curAcc, accSvc)
                        adb.shell("settings put secure enabled_accessibility_services \"$mergedAcc\"")
                    }
                    adb.shell("settings put secure accessibility_enabled 1")
                }
                if (needNl) {
                    adb.shell("cmd notification allow_listener $nlSvc")
                    val curNl = adb.shell("settings get secure enabled_notification_listeners")
                    if (!curNl.contains(nlSvc)) {
                        val mergedNl = mergeColonList(curNl, nlSvc)
                        adb.shell("settings put secure enabled_notification_listeners \"$mergedNl\"")
                    }
                }
                if (needOverlay) {
                    adb.shell("appops set $pkg SYSTEM_ALERT_WINDOW allow")
                }
                if (needAudio) {
                    adb.shell("pm grant $pkg android.permission.RECORD_AUDIO")
                }
                if (needAssist) {
                    adb.shell("settings put secure assistant $assistSvc")
                    adb.shell("settings put secure voice_interaction_service $assistSvc")
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                        adb.shell("cmd role add-role-holder android.app.role.ASSISTANT $pkg")
                    }
                }
                true
            }
        }.onFailure { Log.w(TAG, "ensureVoiceFullPermissions failed: ${it.message}") }.getOrDefault(false)
    }

    private val selfInstallGrantAttempted = AtomicBoolean(false)

    /**
     * Silently grants REQUEST_INSTALL_PACKAGES to AC+ itself via local ADB on Android 8–10.
     * On Android 11+ (API 30+), AOSP AppOpsService calls ActivityManager.killUid() whenever
     * OP_REQUEST_INSTALL_PACKAGES changes, which would kill the launcher mid-use; so on API 30+
     * we never call appops set REQUEST_INSTALL_PACKAGES on ourselves silently.
     */
    fun ensureSelfInstallPermissionSilently(context: Context) {
        if (Build.VERSION.SDK_INT < 26 || Build.VERSION.SDK_INT >= 30) return
        val app = context.applicationContext
        if (app.packageManager.canRequestPackageInstalls()) return
        if (!selfInstallGrantAttempted.compareAndSet(false, true)) return
        val pkg = app.packageName
        Thread({
            runCatching {
                Adb.connect(app, 6_000) {}.use { adb ->
                    adb.shell("appops set $pkg REQUEST_INSTALL_PACKAGES allow")
                    adb.shell("appops set $pkg ACCESS_RESTRICTED_SETTINGS allow")
                    Log.i(TAG, "silently granted REQUEST_INSTALL_PACKAGES to $pkg")
                }
            }.onFailure {
                selfInstallGrantAttempted.set(false)
                Log.d(TAG, "silent self install-permission grant skipped: ${it.message}")
            }
        }, "acplus-self-install-grant").start()
    }

    fun grantInstallPermission(
        context: Context,
        targetPkg: String = context.packageName,
        label: String? = null,
        onWaiting: () -> Unit,
        onResult: (Boolean, String) -> Unit,
    ) {
        val app = context.applicationContext
        if (targetPkg == app.packageName && Build.VERSION.SDK_INT >= 26 && app.packageManager.canRequestPackageInstalls()) {
            val prefix = if (!label.isNullOrBlank()) "「$label」" else ""
            post { onResult(true, "${prefix}已拥有安装软件权限") }
            return
        }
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
                // NEVER call `appops set $pkg REQUEST_INSTALL_PACKAGES allow` here:
                // on Android 11+ (API 30+), AOSP AppOpsService immediately kills the launcher
                // process via killUid() before any set-home-activity command can even run!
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

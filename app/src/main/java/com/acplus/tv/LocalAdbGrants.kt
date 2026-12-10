package com.acplus.tv

import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import java.io.IOException

object LocalAdbGrants {
    private const val TAG = "LocalAdbGrants"
    private val main = Handler(Looper.getMainLooper())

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
                    raw.contains(Adb.MSG_PORT_CLOSED) -> "未检测到本机 ADB 调试，请先在开发者选项开启 USB / 无线调试"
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

    fun grantHomeGuard(
        context: Context,
        onWaiting: () -> Unit,
        onResult: (Boolean, String) -> Unit,
    ) {
        val app = context.applicationContext
        runAdb(
            context = app,
            onWaiting = onWaiting,
            action = { adb, pkg ->
                val svc = "$pkg/com.acplus.tv.guard.HomeGuardService"
                adb.shell("appops set $pkg ACCESS_RESTRICTED_SETTINGS allow")
                val cur = adb.shell("settings get secure enabled_accessibility_services")
                val merged = mergeColonList(cur, svc)
                adb.shell("settings put secure enabled_accessibility_services \"$merged\"")
                adb.shell("settings put secure accessibility_enabled 1")
                val verify = adb.shell("settings get secure enabled_accessibility_services")
                if (verify.contains(svc)) true to "已通过本机 ADB 开启桌面守护"
                else false to "无障碍写入未生效"
            },
            onResult = onResult,
        )
    }

    fun grantNotificationListener(
        context: Context,
        onWaiting: () -> Unit,
        onResult: (Boolean, String) -> Unit,
    ) {
        val app = context.applicationContext
        runAdb(
            context = app,
            onWaiting = onWaiting,
            action = { adb, pkg ->
                val svc = "$pkg/com.acplus.tv.guard.RevivalListener"
                adb.shell("appops set $pkg ACCESS_RESTRICTED_SETTINGS allow")
                adb.shell("cmd notification allow_listener $svc")
                val cur = adb.shell("settings get secure enabled_notification_listeners")
                if (!cur.contains(svc)) {
                    val merged = mergeColonList(cur, svc)
                    adb.shell("settings put secure enabled_notification_listeners \"$merged\"")
                }
                val verify = adb.shell("settings get secure enabled_notification_listeners")
                if (verify.contains(svc)) true to "已通过本机 ADB 开启通知权限"
                else false to "通知权限写入未生效"
            },
            onResult = onResult,
        )
    }
}

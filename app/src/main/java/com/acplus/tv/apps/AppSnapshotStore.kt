package com.acplus.tv.apps

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import android.view.Display
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

/**
 * Captures and caches real live screenshots of foreground TV apps (API 30+)
 * via AccessibilityService.takeScreenshot() so the Apple TV App Switcher displays
 * each app's actual current screen just like tvOS.
 */
object AppSnapshotStore {
    private const val TAG = "ACPlusAppSnapshot"
    private const val SNAP_W = 768
    private const val SNAP_H = 432
    private const val MIN_GLOBAL_INTERVAL_MS = 1_150L
    private const val MIN_PKG_BG_INTERVAL_MS = 12_000L

    private val ioExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "ACPlusSnapIO").apply { isDaemon = true }
    }
    private val mainHandler = Handler(Looper.getMainLooper())
    private val lastPkgCaptureAt = ConcurrentHashMap<String, Long>()

    @Volatile
    private var lastGlobalCaptureAt = 0L
    @Volatile
    private var lastForegroundPkg: String? = null
    private var pendingDelayedCapture: Runnable? = null

    private fun dir(context: Context): File =
        File(context.cacheDir, "app-snapshots").apply { mkdirs() }

    private fun fileFor(context: Context, pkg: String): File =
        File(dir(context), "$pkg.jpg")

    fun load(context: Context, pkg: String): ImageBitmap? {
        val f = fileFor(context, pkg)
        if (!f.exists() || f.length() <= 0L) return null
        return runCatching {
            BitmapFactory.decodeFile(f.absolutePath)?.asImageBitmap()
        }.getOrNull()
    }

    fun delete(context: Context, pkg: String) {
        runCatching { fileFor(context, pkg).delete() }
        lastPkgCaptureAt.remove(pkg)
    }

    fun deleteAll(context: Context) {
        runCatching {
            dir(context).listFiles()?.forEach { it.delete() }
        }
        lastPkgCaptureAt.clear()
    }

    /**
     * Called on TYPE_WINDOW_STATE_CHANGED from AccessibilityService.
     * Records the foreground app and schedules a background snapshot ~2.2s later
     * (once the app's UI has finished rendering).
     */
    fun onWindowChanged(service: AccessibilityService, pkg: String?) {
        if (pkg.isNullOrBlank()) return
        if (pkg == service.packageName) {
            cancelPendingDelayed()
            lastForegroundPkg = null
            return
        }
        if (isIgnoredPkg(pkg)) return
        lastForegroundPkg = pkg
        RecentAppsManager.recordLaunched(service, pkg)

        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
        val now = SystemClock.elapsedRealtime()
        val prev = lastPkgCaptureAt[pkg] ?: 0L
        if (now - prev < MIN_PKG_BG_INTERVAL_MS) return

        cancelPendingDelayed()
        val task = Runnable {
            if (lastForegroundPkg == pkg) {
                captureNow(service, pkg, force = false)
            }
        }
        pendingDelayedCapture = task
        mainHandler.postDelayed(task, 2_200L)
    }

    /**
     * Called right on KEYCODE_HOME DOWN while inside an external app so we capture
     * the exact current screen the user was looking at right before leaving the app.
     */
    fun onHomePressedFromApp(service: AccessibilityService, knownFrontPkg: String? = null) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
        val pkg = (knownFrontPkg ?: lastForegroundPkg)?.takeIf {
            it.isNotBlank() && it != service.packageName && !isIgnoredPkg(it)
        } ?: return
        cancelPendingDelayed()
        captureNow(service, pkg, force = true)
    }

    private fun cancelPendingDelayed() {
        pendingDelayedCapture?.let { mainHandler.removeCallbacks(it) }
        pendingDelayedCapture = null
    }

    private fun isIgnoredPkg(pkg: String): Boolean {
        return pkg == "android" ||
            pkg.startsWith("com.android.systemui") ||
            pkg.startsWith("com.google.android.inputmethod") ||
            pkg.startsWith("com.sony.dtv.osd") ||
            pkg.startsWith("com.sony.dtv.notification")
    }

    private fun captureNow(service: AccessibilityService, pkg: String, force: Boolean) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
        val now = SystemClock.elapsedRealtime()
        if (now - lastGlobalCaptureAt < MIN_GLOBAL_INTERVAL_MS) return
        if (!force) {
            val prev = lastPkgCaptureAt[pkg] ?: 0L
            if (now - prev < MIN_PKG_BG_INTERVAL_MS) return
        }
        lastGlobalCaptureAt = now
        lastPkgCaptureAt[pkg] = now

        val appCtx = service.applicationContext
        runCatching {
            service.takeScreenshot(
                Display.DEFAULT_DISPLAY,
                ioExecutor,
                object : AccessibilityService.TakeScreenshotCallback {
                    override fun onSuccess(screenshot: AccessibilityService.ScreenshotResult) {
                        val buffer = screenshot.hardwareBuffer
                        val colorSpace = screenshot.colorSpace
                        var hwBmp: Bitmap? = null
                        var swBmp: Bitmap? = null
                        var scaled: Bitmap? = null
                        try {
                            hwBmp = Bitmap.wrapHardwareBuffer(buffer, colorSpace) ?: return
                            swBmp = hwBmp.copy(Bitmap.Config.ARGB_8888, false) ?: return
                            scaled = Bitmap.createBitmap(SNAP_W, SNAP_H, Bitmap.Config.RGB_565)
                            Canvas(scaled).drawBitmap(
                                swBmp,
                                Rect(0, 0, swBmp.width, swBmp.height),
                                Rect(0, 0, SNAP_W, SNAP_H),
                                Paint(Paint.FILTER_BITMAP_FLAG),
                            )
                            val dst = fileFor(appCtx, pkg)
                            val tmp = File(dst.parentFile, "${dst.name}.tmp")
                            tmp.outputStream().use { out ->
                                scaled.compress(Bitmap.CompressFormat.JPEG, 88, out)
                            }
                            if (!tmp.renameTo(dst)) tmp.delete()
                            Log.d(TAG, "Captured real snapshot for $pkg (${dst.length() / 1024} KB)")
                        } catch (e: Throwable) {
                            Log.d(TAG, "Snapshot save failed for $pkg: ${e.message}")
                        } finally {
                            scaled?.recycle()
                            swBmp?.recycle()
                            hwBmp?.recycle()
                            runCatching { buffer.close() }
                        }
                    }

                    override fun onFailure(errorCode: Int) {
                        Log.d(TAG, "takeScreenshot failed for $pkg: code=$errorCode")
                    }
                },
            )
        }
    }
}

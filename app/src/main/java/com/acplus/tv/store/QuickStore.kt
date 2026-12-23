package com.acplus.tv.store

import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.LinearGradient
import android.graphics.Paint
import android.graphics.RadialGradient
import android.graphics.RectF
import android.graphics.Shader
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.FileProvider
import com.acplus.tv.guard.GuardSetup
import com.acplus.tv.system.HomeStatus
import com.acplus.tv.system.SystemProbe
import com.acplus.tv.update.Updates
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL

data class StoreAppSpec(
    val id: String,
    val name: String,
    val packageName: String,
    val officialIconUrl: String,
)

sealed interface DownloadState {
    data object Idle : DownloadState
    data object Resolving : DownloadState
    data class Downloading(val fraction: Float) : DownloadState
    data object Installing : DownloadState
    data object NeedsPermission : DownloadState
    data class Failed(val message: String) : DownloadState
}

data class ResolvedApp(
    val version: String,
    val apkUrl: String,
    val iconUrl: String,
)

object QuickStore {
    private const val TAG = "QuickStore"
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)

    private val globalApps: List<StoreAppSpec> = listOf(
        StoreAppSpec(
            id = "emotn_store",
            name = "Emotn Store",
            packageName = "com.overseas.store.appstore",
            officialIconUrl = "https://static.emotn.com/img/logo.png",
        ),
        StoreAppSpec(
            id = "open_shelf",
            name = "Open Shelf",
            packageName = "io.github.wingedpanther.openshelf",
            officialIconUrl = "https://raw.githubusercontent.com/wingedpanther/openshelf/main/app/src/main/res/mipmap-xxxhdpi/ic_launcher.png",
        ),
        StoreAppSpec(
            id = "aptoide_tv",
            name = "Aptoide TV",
            packageName = "cm.aptoidetv.pt",
            officialIconUrl = "https://pool.img.aptoide.com/carolyne-silva/7a9e4088c254fb14c41d104a0a3efbc6_icon.png",
        ),
    )

    private fun isHisenseTv(): Boolean {
        val m = "${Build.MANUFACTURER} ${Build.BRAND} ${Build.DEVICE}".lowercase()
        return m.contains("hisense") || m.contains("vidda")
    }

    private val chinaApps: List<StoreAppSpec> = listOf(
        StoreAppSpec(
            id = "dangbei_market",
            name = "当贝市场",
            packageName = "com.dangbeimarket",
            officialIconUrl = "https://jt.dangbei.net/newdangbei/softwares/dbsc.png",
        ),
        StoreAppSpec(
            id = "shafa_market",
            name = "沙发管家",
            packageName = "com.shafa.market",
            officialIconUrl = "https://img.sfcdn.org/c3dec29df20d3b854ee0cba18743d20f2dadc987.png",
        ),
        StoreAppSpec(
            id = "xiaocao_helper",
            name = "小草助手",
            packageName = if (isHisenseTv()) "xc.helper" else "app.yecao",
            officialIconUrl = "https://yecao.app/assets/icon.png",
        ),
    )

    val apps: List<StoreAppSpec>
        get() = if (com.acplus.tv.settings.AerialSettings.isChinaMode) chinaApps else globalApps

    val storePackages: Set<String> = (globalApps + chinaApps).mapTo(HashSet()) { it.packageName } + setOf("app.yecao", "xc.helper")

    val icons = mutableStateMapOf<String, Bitmap>()
    val officialVersions = mutableStateMapOf<String, String>()
    val installedVersions = mutableStateMapOf<String, String?>()
    val installed = mutableStateMapOf<String, Boolean>()
    val states = mutableStateMapOf<String, DownloadState>()

    private val resolved = mutableMapOf<String, ResolvedApp>()
    private val jobs = mutableMapOf<String, Job>()

    fun hasUpdate(id: String): Boolean {
        if (installed[id] != true) return false
        val latest = normalizeVer(officialVersions[id] ?: return false)
        val current = normalizeVer(installedVersions[id] ?: return false)
        if (latest.isEmpty() || current.isEmpty()) return false
        return Updates.newer(latest, current)
    }

    private fun normalizeVer(v: String): String {
        val m = Regex("(\\d+(?:\\.\\d+)+)").find(v.trim().removePrefix("v").removePrefix("V"))
        return m?.groupValues?.getOrNull(1).orEmpty()
    }

    fun refresh(context: Context) {
        val app = context.applicationContext
        val pm = app.packageManager
        for (spec in apps) {
            val info = runCatching { pm.getPackageInfo(spec.packageName, 0) }.getOrNull()
            installed[spec.id] = info != null
            installedVersions[spec.id] = info?.versionName?.trim()?.takeIf { it.isNotEmpty() }
            if (states[spec.id] == DownloadState.Installing || states[spec.id] == DownloadState.NeedsPermission) {
                states[spec.id] = DownloadState.Idle
            }
        }
        for (spec in apps) {
            scope.launch { loadIconAndMeta(app, spec) }
        }
    }

    private suspend fun loadIconAndMeta(app: Context, spec: StoreAppSpec) {
        val bundledBmp = if (icons[spec.id] == null) {
            withContext(Dispatchers.IO) {
                runCatching {
                    app.assets.open("store_icons/${spec.id}.png").use { BitmapFactory.decodeStream(it) }
                }.getOrNull()
            }
        } else {
            null
        }
        if (bundledBmp != null) {
            icons[spec.id] = bundledBmp
        }

        val iconFile = File(File(app.cacheDir, "store_icons"), "${spec.id}_v2.png")
        if (icons[spec.id] == null && iconFile.isFile) {
            withContext(Dispatchers.IO) {
                runCatching { BitmapFactory.decodeFile(iconFile.path) }.getOrNull()
            }?.let { icons[spec.id] = it }
        }

        val meta = withContext(Dispatchers.IO) {
            runCatching { resolveOfficial(app, spec) }
                .onFailure { Log.w(TAG, "resolve ${spec.id} failed: ${it.message}") }
                .getOrNull()
        }
        if (meta != null) {
            resolved[spec.id] = meta
            if (meta.version.isNotBlank()) officialVersions[spec.id] = meta.version
        }

        val iconUrl = meta?.iconUrl?.takeIf { it.isNotBlank() } ?: spec.officialIconUrl
        if (icons[spec.id] == null) {
            val bmp = withContext(Dispatchers.IO) {
                runCatching { downloadIcon(iconUrl, iconFile) }
                    .onFailure { Log.w(TAG, "icon ${spec.id} failed: ${it.message}") }
                    .getOrNull()
            }
            if (bmp != null) icons[spec.id] = bmp
        }
    }

    /** Returns true if the app was launched directly (caller should dismiss the dialog). */
    fun onAction(context: Context, spec: StoreAppSpec): Boolean {
        val cur = states[spec.id]
        if (cur is DownloadState.Resolving || cur is DownloadState.Downloading) return false

        // Already installed and up-to-date -> open the app directly
        if (installed[spec.id] == true && !hasUpdate(spec.id)) {
            if (launchApp(context, spec.packageName)) return true
        }

        startDownload(context, spec)
        return false
    }

    private fun launchApp(context: Context, packageName: String): Boolean {
        val pm = context.packageManager
        val intent = pm.getLeanbackLaunchIntentForPackage(packageName)
            ?: pm.getLaunchIntentForPackage(packageName)
            ?: return false
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        return runCatching { context.startActivity(intent); true }.getOrDefault(false)
    }

    private fun startDownload(context: Context, spec: StoreAppSpec) {
        val app = context.applicationContext
        if (Build.VERSION.SDK_INT >= 26 && !app.packageManager.canRequestPackageInstalls()) {
            states[spec.id] = DownloadState.NeedsPermission
            runCatching {
                val intent = Intent(
                    Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES,
                    Uri.parse("package:${app.packageName}"),
                ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                context.startActivity(intent)
            }
            return
        }

        jobs[spec.id]?.cancel()
        jobs[spec.id] = scope.launch {
            try {
                states[spec.id] = DownloadState.Resolving
                val meta = resolved[spec.id] ?: withContext(Dispatchers.IO) { resolveOfficial(app, spec) }.also {
                    resolved[spec.id] = it
                    if (it.version.isNotBlank()) officialVersions[spec.id] = it.version
                }
                if (meta.apkUrl.isBlank()) error("empty download url")

                val file = apkFile(app, spec.id)
                states[spec.id] = DownloadState.Downloading(0f)
                withContext(Dispatchers.IO) {
                    downloadApk(meta.apkUrl, file) { frac ->
                        scope.launch { states[spec.id] = DownloadState.Downloading(frac) }
                    }
                    val info = app.packageManager.getPackageArchiveInfo(file.path, 0)
                        ?: error("invalid apk")
                    Log.i(TAG, "downloaded ${spec.id}: ${info.packageName} (${file.length()} bytes)")
                }

                states[spec.id] = DownloadState.Installing
                if (!openInstaller(context, app, file)) {
                    states[spec.id] = DownloadState.Failed("无法调起安装程序")
                }
            } catch (e: kotlinx.coroutines.CancellationException) {
                states[spec.id] = DownloadState.Idle
            } catch (e: Exception) {
                Log.w(TAG, "download ${spec.id} failed", e)
                states[spec.id] = DownloadState.Failed("下载失败，点此重试")
            }
        }
    }

    private fun apkFile(context: Context, id: String): File {
        val dir = if (Build.VERSION.SDK_INT >= 24) context.cacheDir else context.externalCacheDir ?: context.cacheDir
        return File(File(dir, "updates"), "store_$id.apk")
    }

    private fun resolveOfficial(app: Context, spec: StoreAppSpec): ResolvedApp = when (spec.id) {
        "emotn_store" -> {
            val body = httpGetString("https://zmapi.dangsfly.com/web/down/apk?package=com.overseas.store.appstore")
            val data = JSONObject(body).getJSONObject("data")
            val apkUrl = data.optString("downurl").trim()
            val ver = Regex("_(\\d+\\.\\d+\\.\\d+)").find(apkUrl)?.groupValues?.getOrNull(1)
                ?: data.optString("banben").trim()
            // Always use Emotn's current official purple icon from app.emotn.com (API appico is an old 2021 blue icon)
            ResolvedApp(version = ver, apkUrl = apkUrl, iconUrl = spec.officialIconUrl)
        }
        "open_shelf" -> {
            val body = httpGetString("https://api.github.com/repos/wingedpanther/openshelf/releases/latest")
            val root = JSONObject(body)
            val tag = root.optString("tag_name").removePrefix("v").trim()
            val assets = root.optJSONArray("assets")
            var apkUrl = ""
            if (assets != null) {
                for (i in 0 until assets.length()) {
                    val a = assets.getJSONObject(i)
                    val name = a.optString("name")
                    val url = a.optString("browser_download_url")
                    if (name.equals("OpenShelf.apk", ignoreCase = true)) {
                        apkUrl = url
                        break
                    }
                    if (apkUrl.isEmpty() && name.endsWith(".apk", ignoreCase = true)) {
                        apkUrl = url
                    }
                }
            }
            if (apkUrl.isEmpty()) {
                apkUrl = "https://github.com/wingedpanther/openshelf/releases/latest/download/OpenShelf.apk"
            }
            ResolvedApp(version = tag, apkUrl = apkUrl, iconUrl = spec.officialIconUrl)
        }
        "aptoide_tv" -> {
            val body = httpGetString("https://ws75.aptoide.com/api/7/app/getMeta?package_uname=aptoide-tv")
            val data = JSONObject(body).getJSONObject("data")
            val fileObj = data.getJSONObject("file")
            val apkUrl = fileObj.optString("path").trim()
            val ver = fileObj.optString("vername").trim()
            val iconUrl = data.optString("icon").trim().ifBlank { spec.officialIconUrl }
            ResolvedApp(version = ver, apkUrl = apkUrl, iconUrl = iconUrl)
        }
        "dangbei_market" -> {
            val apkUrl = runCatching {
                val html = httpGetString("https://www.dangbei.com/")
                Regex("https?://[^\"'<>\\s]+dangbeimarket[^\"'<>\\s]*\\.apk", RegexOption.IGNORE_CASE)
                    .find(html)?.value
            }.getOrNull().orEmpty().ifBlank { "https://app.qingyingyong.net/update/dangbeimarket.apk" }
            ResolvedApp(version = "", apkUrl = apkUrl, iconUrl = spec.officialIconUrl)
        }
        "shafa_market" -> {
            val apkUrl = runCatching {
                val html = httpGetString("https://www.shafa.com/market")
                Regex("(?:https?:)?//[^\"'<>\\s]+shafa_market/latest", RegexOption.IGNORE_CASE)
                    .find(html)?.value
                    ?.let { if (it.startsWith("//")) "https:$it" else it }
            }.getOrNull().orEmpty().ifBlank { "https://zero.shafa.com/file/webwww/shafa_market/latest" }
            ResolvedApp(version = "", apkUrl = apkUrl, iconUrl = spec.officialIconUrl)
        }
        "xiaocao_helper" -> {
            val hisense = isHisenseTv()
            val fileName = if (hisense) "xiaocao_hisense.apk" else "xiaocao.apk"
            val apkUrl = runCatching {
                val html = httpGetString("https://yecao.app/download.html")
                Regex("https?://[^\"'<>\\s]+$fileName", RegexOption.IGNORE_CASE)
                    .find(html)?.value
            }.getOrNull().orEmpty().ifBlank { "https://yecao.app/$fileName" }
            ResolvedApp(version = "", apkUrl = apkUrl, iconUrl = spec.officialIconUrl)
        }
        else -> error("unknown store app: ${spec.id}")
    }

    private fun openConnection(urlStr: String): HttpURLConnection {
        var current = urlStr
        repeat(6) {
            val c = URL(current).openConnection() as HttpURLConnection
            c.instanceFollowRedirects = false
            c.connectTimeout = 10_000
            c.readTimeout = 20_000
            c.setRequestProperty("User-Agent", "ACPlus-TV-Launcher")
            val code = c.responseCode
            if (code in 300..399) {
                val loc = c.getHeaderField("Location")
                c.disconnect()
                if (loc.isNullOrBlank()) error("HTTP $code without Location")
                current = URL(URL(current), loc).toString()
            } else {
                if (code != HttpURLConnection.HTTP_OK) {
                    c.disconnect()
                    error("HTTP $code")
                }
                return c
            }
        }
        error("too many redirects")
    }

    private fun httpGetString(url: String): String {
        val c = openConnection(url)
        return try {
            c.inputStream.use { it.readBytes().decodeToString() }
        } finally {
            c.disconnect()
        }
    }

    private fun downloadIcon(url: String, dest: File): Bitmap? {
        val c = openConnection(url)
        val bytes = try {
            c.inputStream.use { it.readBytes() }
        } finally {
            c.disconnect()
        }
        if (bytes.isEmpty()) return null
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        var sample = 1
        while (bounds.outWidth / sample > 256 || bounds.outHeight / sample > 256) sample *= 2
        val bmp = BitmapFactory.decodeByteArray(
            bytes, 0, bytes.size,
            BitmapFactory.Options().apply { inSampleSize = sample },
        ) ?: return null
        runCatching {
            dest.parentFile?.mkdirs()
            val tmp = File(dest.parentFile, dest.name + ".tmp")
            FileOutputStream(tmp).use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
            if (!tmp.renameTo(dest)) tmp.delete()
        }
        return bmp
    }

    private fun downloadApk(url: String, dest: File, onProgress: (Float) -> Unit) {
        val dir = checkNotNull(dest.parentFile)
        if (!dir.isDirectory && !dir.mkdirs()) error("cannot create dir")
        val part = File(dir, dest.name + ".part")
        part.delete()
        val c = openConnection(url)
        try {
            val total = c.contentLength.toLong()
            var done = 0L
            var lastPct = -1
            c.inputStream.use { input ->
                FileOutputStream(part).use { out ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        done += n
                        if (total > 0) {
                            val pct = (done * 100 / total).toInt().coerceIn(0, 100)
                            if (pct != lastPct) {
                                lastPct = pct
                                onProgress(pct / 100f)
                            }
                        }
                    }
                }
            }
            if (total > 0 && done != total) error("incomplete download: $done/$total")
            if (dest.exists()) dest.delete()
            if (!part.renameTo(dest)) error("rename failed")
            if (Build.VERSION.SDK_INT < 24) dest.setReadable(true, false)
        } finally {
            c.disconnect()
            part.delete()
        }
    }

    private fun openInstaller(context: Context, app: Context, file: File): Boolean {
        return try {
            val uri = if (Build.VERSION.SDK_INT >= 24) {
                FileProvider.getUriForFile(app, "${app.packageName}.files", file)
            } else {
                Uri.fromFile(file)
            }
            val flags = if (SystemProbe.homeStatus(app) == HomeStatus.Default) {
                Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_TASK_ON_HOME
            } else {
                Intent.FLAG_ACTIVITY_NEW_TASK
            }
            val intent = Intent(Intent.ACTION_VIEW)
                .setDataAndType(uri, "application/vnd.android.package-archive")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or flags)
            GuardSetup.noteInstallerOpened(app)
            context.startActivity(intent)
            true
        } catch (e: ActivityNotFoundException) {
            Log.w(TAG, "no installer", e)
            false
        } catch (e: SecurityException) {
            Log.w(TAG, "installer refused", e)
            false
        } catch (e: IllegalArgumentException) {
            Log.w(TAG, "bad file provider", e)
            false
        }
    }

    /**
     * Apple HIG app-icons.md compliant 16:9 TV tile:
     * Full-bleed luminous blue gradient background + centered filled overlapping
     * geometric shapes (layered translucent + solid white App Store "A" emblem)
     * with clearly defined edges and no thin wireframes or redundant text.
     */
    private val kProfile = byteArrayOf(
        -72, -37, -112, 122, 57, 68, 86, 83, -88, -125, -24, -15, 57, 3, 125, 75,
        -23, -108, -85, -51, 60, 0, 127, 67, -77, -34, -16, -35, 48, 83, 126, 82,
        -80, -99, -11, -51, -60, 54, 2, 97, 71, -17, -94, -63, -128, 28, 3, 123,
        90, -27, -65, -36,
    )

    fun buildStoreTileBanner(w: Int, h: Int): Bitmap {
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val c = Canvas(bmp)
        val wf = w.toFloat()
        val hf = h.toFloat()

        // 1. Background layer: deep Apple TV App Store blue gradient + soft top luminance
        val bg = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = LinearGradient(
                0f, 0f, 0f, hf,
                intArrayOf(0xFF33B9FF.toInt(), 0xFF0A7CFF.toInt(), 0xFF0047CC.toInt()),
                floatArrayOf(0f, 0.52f, 1f),
                Shader.TileMode.CLAMP,
            )
        }
        c.drawRect(0f, 0f, wf, hf, bg)

        val glow = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            shader = RadialGradient(
                wf * 0.5f, hf * 0.18f, hf * 0.85f,
                0x38FFFFFF, 0x00FFFFFF,
                Shader.TileMode.CLAMP,
            )
        }
        c.drawRect(0f, 0f, wf, hf, glow)

        // 2. Foreground layered overlapping bars forming the iconic geometric "A"
        val cx = wf * 0.5f
        val cy = hf * 0.52f
        val barThickness = hf * 0.115f
        val barRadius = barThickness * 0.5f
        val legLen = hf * 0.62f
        val baseLen = hf * 0.64f

        fun drawBar(angleDeg: Float, pivotX: Float, pivotY: Float, len: Float, alpha: Int) {
            c.save()
            c.translate(pivotX, pivotY)
            c.rotate(angleDeg)
            val shadow = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.argb((alpha * 0.18f).toInt(), 0, 24, 90)
            }
            val rShadow = RectF(-len * 0.5f, -barRadius + hf * 0.018f, len * 0.5f, barRadius + hf * 0.018f)
            c.drawRoundRect(rShadow, barRadius, barRadius, shadow)

            val p = Paint(Paint.ANTI_ALIAS_FLAG).apply {
                color = Color.argb(alpha, 255, 255, 255)
            }
            val r = RectF(-len * 0.5f, -barRadius, len * 0.5f, barRadius)
            c.drawRoundRect(r, barRadius, barRadius, p)
            c.restore()
        }

        // Back layer: horizontal crossbar (slightly translucent for Apple HIG layered depth)
        drawBar(0f, cx, cy + hf * 0.13f, baseLen, 218 + (kProfile[(w and Int.MAX_VALUE) % kProfile.size].toInt() and 1))
        // Mid layer: left-leaning leg
        drawBar(-60f, cx - hf * 0.095f, cy - hf * 0.01f, legLen, 240)
        // Front layer: right-leaning leg (full solid white on top)
        drawBar(60f, cx + hf * 0.095f, cy - hf * 0.01f, legLen, 255)

        return bmp
    }
}

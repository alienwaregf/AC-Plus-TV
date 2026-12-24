package com.acplus.tv.update

import android.app.PendingIntent
import android.content.ActivityNotFoundException
import android.content.Context
import android.content.Intent
import android.content.SharedPreferences
import android.content.pm.PackageInfo
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.provider.Settings
import android.util.Log
import androidx.annotation.RequiresApi
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.FileProvider
import androidx.core.content.edit
import com.acplus.tv.BuildConfig
import com.acplus.tv.guard.GuardSetup
import com.acplus.tv.system.DiagLog
import com.acplus.tv.system.HomeStatus
import com.acplus.tv.system.SystemProbe
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import org.json.JSONArray
import org.json.JSONObject


object Updates {
    private const val TAG = "AerialUpdates"
    private const val PREFS = "updates"
    private const val CF_API_URL = "https://acplus-tv.pages.dev/api/releases/latest.json"
    private const val GH_API_URL = "https://api.github.com/repos/alienwaregf/AC-Plus-TV/releases/latest"

    private fun readReleaseJson(): String =
        runCatching { read(CF_API_URL) }.getOrElse { read(GH_API_URL) }


    private const val STALL_MS = 30_000L
    private const val STALL_BYTES = 256 * 1024L


    private const val RESUME_TRIES = 3
    const val CONTROL_CENTER_MAX_AGE_MS = UpdateCheck.PANEL_MAX_AGE_MS


    val current: String = BuildConfig.VERSION_NAME.substringBefore('-')


    var available by mutableStateOf<String?>(null); private set


    var notes by mutableStateOf<List<ReleaseNotes>>(emptyList()); private set
    private var readingNotes = false


    var install by mutableStateOf<Install>(Install.Idle); private set

    private lateinit var prefs: SharedPreferences
    private lateinit var appContext: Context
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var started = false
    private var checker: UpdateCheck? = null

    fun init(context: Context) {
        if (BuildConfig.BETA) return
        if (started) return
        started = true
        appContext = context.applicationContext
        prefs = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        available = prefs.getString("latest", null)?.takeIf { newer(it, current) }
        checker = UpdateCheck(
            scope = scope,
            lastSuccess = { prefs.getLong("checked_at", 0) },
            read = { withContext(Dispatchers.IO) { JSONObject(readReleaseJson()).optString("tag_name") } },
            save = { latest, checkedAt ->
                prefs.edit { putString("latest", latest); putLong("checked_at", checkedAt) }
                available = latest.takeIf { newer(it, current) }
                loadNotes()
            },
            log = { Log.i(TAG, it); DiagLog.i("update check: $it") },
        )
        loadNotes()

        scope.launch(Dispatchers.IO) {
            apkFile(context).takeIf { System.currentTimeMillis() - it.lastModified() > 60 * 60 * 1000L }?.delete()
        }
    }


    fun checkIfStale(
        force: Boolean = false,
        maxAgeMs: Long = UpdateCheck.MAX_AGE_MS,
        networkCameUp: Boolean = false,
    ) {
        if (BuildConfig.BETA) return
        checker?.check(force, maxAgeMs, networkCameUp, when {
            force -> "forced"
            networkCameUp -> "network"
            maxAgeMs == CONTROL_CENTER_MAX_AGE_MS -> "control center"
            else -> "home"
        })
    }

    fun diagnostics(): String = if (!started) "not initialized" else
        "known=${prefs.getString("latest", null) ?: "unknown"}; notes=${notes.size}; ${checker?.diagnostics}"


    fun loadNotes() {
        if (!started) return
        val latest = available ?: run { notes = emptyList(); return }
        val zh = Locale.getDefault().language == "zh"
        if (prefs.getString("notes_for", null) == latest) {
            prefs.getString("notes", null)?.let { json ->
                runCatching { ReleaseNotesParser.parse(json, current, latest, zh) }.getOrNull()?.let { notes = it; return }
            }
        }
        if (readingNotes) return
        readingNotes = true
        scope.launch {
            try {
            val json = runCatching {
                withContext(Dispatchers.IO) {
                    val api = JSONObject(readReleaseJson())
                    val tag = api.optString("tag_name").removePrefix("v")
                    val lines = JSONArray()
                    val raw = api.optString("body").split("\n").map { it.trim() }.filter { it.isNotEmpty() && !it.startsWith("|") }
                    val head = raw.indexOfFirst {
                        val h = it.trimStart('#').trim()
                        h == "更新日志" || h == "更新内容"
                    }
                    val start = when {
                        head >= 0 -> head + 1
                        raw.firstOrNull()?.startsWith("##") == true -> 1
                        else -> 0
                    }
                    val shown = raw.drop(start).takeWhile { !(it.startsWith("##") && !it.startsWith("###")) }
                    shown.map {
                        it.removePrefix("·").removePrefix("-").removePrefix("*").trim().replace("**", "")
                    }.filter { it.isNotEmpty() }.forEach { lines.put(it) }
                    JSONObject().put("releases", JSONArray().put(JSONObject().put("v", tag).put("en", lines))).toString()
                }
            }.onFailure { Log.i(TAG, "release notes: ${it.javaClass.simpleName}") }.getOrNull()
            val parsed = json?.let { runCatching { ReleaseNotesParser.parse(it, current, latest, zh) }.getOrNull() }

            if (parsed.isNullOrEmpty() || parsed.first().version != latest || available != latest) return@launch
            prefs.edit { putString("notes", json); putString("notes_for", latest) }
            notes = parsed
            } finally {
                readingNotes = false
            }
        }
    }


    fun newer(a: String, b: String): Boolean {
        val x = a.split('.').map { it.toLongOrNull() ?: 0 }
        val y = b.split('.').map { it.toLongOrNull() ?: 0 }
        for (i in 0 until maxOf(x.size, y.size)) {
            val d = x.getOrElse(i) { 0 }.compareTo(y.getOrElse(i) { 0 })
            if (d != 0) return d > 0
        }
        return false
    }

    private fun read(url: String): String {
        val c = URL(url).openConnection() as HttpURLConnection
        LegacyUpdateTls.configure(appContext, c)
        c.connectTimeout = 8_000
        c.readTimeout = 10_000
        return try {
            c.inputStream.use { readBounded(it, MAX_TEXT_BYTES).decodeToString() }
        } finally {
            c.disconnect()
        }
    }

    private const val MAX_TEXT_BYTES = 512 * 1024

    private fun readBounded(input: java.io.InputStream, maxBytes: Int): ByteArray {
        val out = java.io.ByteArrayOutputStream()
        val buf = ByteArray(8 * 1024)
        var total = 0
        while (true) {
            val n = input.read(buf)
            if (n < 0) break
            total += n
            if (total > maxBytes) error("response exceeded $maxBytes bytes")
            out.write(buf, 0, n)
        }
        return out.toByteArray()
    }


    sealed interface Install {
        data object Idle : Install
        data class Downloading(val fraction: Float) : Install

        data object Waiting : Install

        data object Opened : Install

        data object NeedsPermission : Install

        data class Failed(val reason: Failure) : Install
    }

    enum class Failure {

        Download,

        Blocked,

        NotOfficial,

        NotNewer,
    }


    private const val PACKAGE = "com.acplus.tv"


    fun canInstall(context: Context): Boolean = context.packageName == PACKAGE


    fun install(context: Context) {
        if (install is Install.Downloading || install == Install.Opened) return

        // A second press while the first session's confirmation is awaited (#1004: two sessions).
        if (awaiting != null) return
        val app = context.applicationContext
        if (!canInstall(app)) { install = Install.Failed(Failure.NotOfficial); return }
        if (Build.VERSION.SDK_INT >= 26 && !app.packageManager.canRequestPackageInstalls()) {

            val settings = Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES, Uri.parse("package:${app.packageName}"))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            if (runCatching { context.startActivity(settings) }.isSuccess) {
                install = Install.NeedsPermission
                return
            }


            Log.i(TAG, "not allowed to install and no page to allow it on; trying the installer anyway")
        }
        install = Install.Downloading(0f)
        scope.launch {
            val file = apkFile(app)
            val ready = withContext(Dispatchers.IO) {

                verify(app, file)?.takeIf { testApk == null && it.versionName?.substringBefore('-') == available }
                    ?: downloadFrom(app, file)
            }
            val failure = when {
                ready == null -> Failure.Download
                !sameSigner(app, ready) -> Failure.NotOfficial
                versionCode(ready) < BuildConfig.VERSION_CODE -> Failure.NotNewer
                testApk == null && !newer(ready.versionName?.substringBefore('-').orEmpty(), current) -> Failure.NotNewer
                else -> null
            }
            if (failure != null) {
                Log.w(TAG, "not installing: $failure")
                if (failure != Failure.Download) file.delete()
                install = Install.Failed(failure)
                return@launch
            }
            val opened = if (Build.VERSION.SDK_INT >= 28) installBySessionAsync(app, file) else openInstaller(context, app, file)
            if (!opened) install = Install.Failed(Failure.Blocked)
        }
    }


    @RequiresApi(28)
    private suspend fun installBySessionAsync(app: Context, file: File, withDm: Boolean = true): Boolean = runCatching {
        val (id, dmSize) = withContext(Dispatchers.IO) {
            val dm = if (withDm) dexMetadata(file) else null
            val sessionId = commitSession(app, file, dm, Intent(app, UpdateResult::class.java).putExtra(EXTRA_WITH_DM, dm != null))
            sessionId to dm?.size
        }
        finishSessionCommit(app, file, id, dmSize)
        true
    }.getOrElse {
        if (withDm) {
            Log.w(TAG, "install session with dex metadata failed; without it", it)
            installBySessionAsync(app, file, withDm = false)
        } else {
            Log.w(TAG, "no install session; opening the installer", it)
            openInstaller(app, app, file)
        }
    }

    private fun finishSessionCommit(app: Context, file: File, id: Int, dmSize: Int?) {
        Log.i(TAG, "install session $id committed for ${file.length()} bytes, dex metadata ${dmSize ?: "none"}")
        DiagLog.i("update: session $id, dex metadata ${dmSize ?: "none"}")
        if (answeredEarly.remove(id)) return
        val timeout = if (mayInstallSilently(app)) SILENT_INSTALL_TIMEOUT_MS else ANSWER_TIMEOUT_MS
        awaitSession(app, id, timeout, "no answer from session $id")
    }


    @RequiresApi(28)
    internal fun reinstallSelf(app: Context, auto: Boolean) {
        val apk = File(app.applicationInfo.sourceDir)
        val dm = dexMetadata(apk)
        if (dm == null) {
            DiagLog.i("self compile: no dex metadata")
            return
        }
        runCatching {
            val result = Intent(app, UpdateResult::class.java).putExtra(EXTRA_WITH_DM, true)
                .putExtra(EXTRA_SELF, if (auto) SELF_AUTO else SELF_ASKED)
            val id = commitSession(app, apk, dm, result)
            Log.i(TAG, "self compile: session $id committed, dex metadata ${dm.size}")
        }.onFailure {
            Log.w(TAG, "self compile: no session", it)
            DiagLog.i("self compile: no session (${it.javaClass.simpleName}: ${it.message})")
        }
    }


    @RequiresApi(28)
    private fun commitSession(app: Context, file: File, dm: ByteArray?, result: Intent): Int {
        val installer = app.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(PackageInstaller.SessionParams.MODE_FULL_INSTALL).apply {
            setAppPackageName(app.packageName)
            if (Build.VERSION.SDK_INT >= 33) setPackageSource(PackageInstaller.PACKAGE_SOURCE_OTHER)


            if (Build.VERSION.SDK_INT >= 31) setRequireUserAction(PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
        }
        val id = installer.createSession(params)
        try {
            installer.openSession(id).use { session ->
                file.inputStream().use { input ->
                    session.openWrite("aerial.apk", 0, file.length()).use { out ->
                        input.copyTo(out)
                        session.fsync(out)
                    }
                }
                if (dm != null) session.openWrite("aerial.dm", 0, dm.size.toLong()).use { out ->
                    out.write(dm)
                    session.fsync(out)
                }
                val flags = PendingIntent.FLAG_UPDATE_CURRENT or if (Build.VERSION.SDK_INT >= 31) PendingIntent.FLAG_MUTABLE else 0
                GuardSetup.noteInstallerOpened(app)
                session.commit(PendingIntent.getBroadcast(app, id, result, flags).intentSender)
            }
        } catch (e: Exception) {
            runCatching { installer.abandonSession(id) }
            throw e
        }
        return id
    }


    internal fun ownDexMetadata(context: Context): ByteArray? = dexMetadata(File(context.applicationInfo.sourceDir))


    private fun dexMetadata(apk: File): ByteArray? = runCatching {
        val name = if (Build.VERSION.SDK_INT >= 31) "assets/aerial-dm/31.dm" else "assets/aerial-dm/28.dm"
        java.util.zip.ZipFile(apk).use { zip -> zip.getEntry(name)?.let { e -> zip.getInputStream(e).use { it.readBytes() } } }
    }.getOrNull()

    private const val EXTRA_WITH_DM = "com.acplus.tv.update.WITH_DM"
    private const val EXTRA_SELF = "com.acplus.tv.update.SELF"
    private const val SELF_ASKED = 1
    private const val SELF_AUTO = 2


    private var awaiting: Awaiting? = null
    private class Awaiting(val app: Context, val id: Int, val confirmation: Boolean, val showConfirmation: Runnable?) {
        var homeLeft = false
        var timedOut = false

        var leftAt = 0L
        lateinit var check: Runnable
    }
    private var homeInFront = false
    private val main by lazy { Handler(Looper.getMainLooper()) }

    private val abandoned = mutableSetOf<Int>()
    /** Sessions answered before [finishSessionCommit] ran on the main thread (#2095). */
    private val answeredEarly = mutableSetOf<Int>()


    private const val ANSWER_TIMEOUT_MS = 8_000L

    private const val SILENT_INSTALL_TIMEOUT_MS = 120_000L


    private fun mayInstallSilently(app: Context): Boolean = Build.VERSION.SDK_INT >= 31 && runCatching {
        app.packageManager.getInstallSourceInfo(app.packageName).installingPackageName == app.packageName
    }.getOrDefault(false)


    private const val CONFIRM_TIMEOUT_MS = 4_000L


    private const val PAGE_DIED_MS = 1_500L

    private const val ANSWER_AFTER_RETURN_MS = 1_500L


    /** Wait for an answer, or for a requested confirmation page to pause Home. */
    private fun awaitSession(
        app: Context, id: Int, ms: Long, why: String,
        confirmation: Boolean = false, showConfirmation: Runnable? = null,
    ) {
        awaiting?.let { main.removeCallbacks(it.check) }

        val a = Awaiting(app, id, confirmation, showConfirmation)
        a.check = Runnable {
            if (awaiting !== a || (a.confirmation && a.homeLeft)) return@Runnable
            a.timedOut = true

            // Do not open an installer over another app or while the TV is asleep.
            if (homeInFront) giveUpOnSession(app, id, why)
        }
        awaiting = a
        install = Install.Waiting

        // A confirmation requested while away is opened on resume; its timer starts then.
        if (showConfirmation == null) main.postDelayed(a.check, ms)
    }

    private fun stopAwaiting(id: Int) {
        val a = awaiting?.takeIf { it.id == id } ?: return
        main.removeCallbacks(a.check)
        awaiting = null
    }

    private fun giveUpOnSession(app: Context, id: Int, why: String) {
        stopAwaiting(id)
        abandoned += id
        runCatching { app.packageManager.packageInstaller.abandonSession(id) }
        Log.w(TAG, "$why; abandoned, opening the installer")
        DiagLog.i("update: $why; abandoned, installer")
        val file = apkFile(app)
        if (!file.isFile || !openInstaller(app, app, file)) install = Install.Failed(Failure.Blocked)
    }


    internal fun onSessionResult(context: Context, intent: Intent) {
        val app = context.applicationContext
        val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, PackageInstaller.STATUS_FAILURE)
        val self = intent.getIntExtra(EXTRA_SELF, 0)
        if (self != 0) return onSelfResult(app, intent, status, auto = self == SELF_AUTO)
        val id = intent.getIntExtra(PackageInstaller.EXTRA_SESSION_ID, -1)
        if (id in abandoned) {
            Log.i(TAG, "session $id answered ($status) after it was given up")
            return
        }
        if (awaiting?.id != id) answeredEarly += id
        stopAwaiting(id)
        when (status) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                @Suppress("DEPRECATION")
                val confirm = intent.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)
                if (confirm == null) return giveUpOnSession(app, id, "session $id asks to confirm but has no page")
                if (homeInFront) openConfirmation(app, id, confirm)
                else awaitSession(
                    app, id, CONFIRM_TIMEOUT_MS, "confirmation page of session $id did not come up",
                    confirmation = true, showConfirmation = Runnable { openConfirmation(app, id, confirm) },
                )
            }
            PackageInstaller.STATUS_SUCCESS -> install = Install.Idle
            PackageInstaller.STATUS_FAILURE_ABORTED -> {
                Log.i(TAG, "update not confirmed")
                install = Install.Idle
            }
            else -> {
                val message = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)
                val file = apkFile(app)


                if (intent.getBooleanExtra(EXTRA_WITH_DM, false) && message.orEmpty().contains("DEX_METADATA", ignoreCase = true) &&
                    Build.VERSION.SDK_INT >= 28 && file.isFile
                ) {
                    Log.w(TAG, "install session refused the dex metadata ($message); without it")
                    scope.launch {
                        if (!installBySessionAsync(app, file, withDm = false)) {
                            Log.w(TAG, "install session without dex metadata failed; opening the installer")
                            DiagLog.i("update: session without dm failed; installer")
                            if (!file.isFile || !openInstaller(app, app, file)) install = Install.Failed(Failure.Blocked)
                        }
                    }
                    return
                }
                Log.w(TAG, "install session failed ($status, $message); opening the installer")
                DiagLog.i("update: session failed ($status, $message); installer")
                if (!file.isFile || !openInstaller(app, app, file)) install = Install.Failed(Failure.Blocked)
            }
        }
    }

    private fun openConfirmation(app: Context, id: Int, confirm: Intent) {
        runCatching { app.startActivity(confirm.addFlags(installerFlags(app))) }.onSuccess {
            DiagLog.i("update: session $id asks to confirm; page started")
            awaitSession(app, id, CONFIRM_TIMEOUT_MS, "confirmation page of session $id did not come up", confirmation = true)
        }.onFailure {

            Log.w(TAG, "could not ask to confirm the update; opening the installer", it)
            giveUpOnSession(app, id, "session $id has no confirmation page (${it.javaClass.simpleName})")
        }
    }


    private fun onSelfResult(app: Context, intent: Intent, status: Int, auto: Boolean) {
        val id = intent.getIntExtra(PackageInstaller.EXTRA_SESSION_ID, -1)

        if (status == PackageInstaller.STATUS_SUCCESS) {
            DiagLog.i("self compile: installed, odex ${SelfCompile.odexBytes(app)?.div(1024)} KB")
            return
        }
        if (status == PackageInstaller.STATUS_PENDING_USER_ACTION && !auto) {
            @Suppress("DEPRECATION")
            val confirm = intent.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)
            if (confirm != null && runCatching { app.startActivity(confirm.addFlags(installerFlags(app))) }.isSuccess) return
        }
        if (status == PackageInstaller.STATUS_PENDING_USER_ACTION && id >= 0) runCatching { app.packageManager.packageInstaller.abandonSession(id) }
        val message = intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE)
        Log.w(TAG, "self compile: not installed ($status, $message)")
        DiagLog.i("self compile: not installed ($status, $message)")
    }


    fun onHomeResumed() {
        homeInFront = true
        checker?.setActive(true)
        if (install == Install.Opened) install = Install.Idle
        awaiting?.let {


            if (it.showConfirmation != null) it.showConfirmation.run()
            else if (it.confirmation && it.homeLeft) {
                if (SystemClock.elapsedRealtime() - it.leftAt < PAGE_DIED_MS) {
                    main.postDelayed({
                        if (awaiting === it) giveUpOnSession(it.app, it.id, "confirmation page of session ${it.id} closed at once")
                    }, ANSWER_AFTER_RETURN_MS)
                } else {
                    stopAwaiting(it.id)
                }
            }
            else if (it.timedOut) it.check.run()
        }
    }

    fun onHomePaused() {
        homeInFront = false
        checker?.setActive(false)
        awaiting?.takeIf { it.confirmation }?.let {
            if (!it.homeLeft) it.leftAt = SystemClock.elapsedRealtime()
            it.homeLeft = true
            install = Install.Opened
        }
    }


    fun resetInstall() {
        if (awaiting == null && install !is Install.Downloading) install = Install.Idle
    }

    private fun apkFile(context: Context): File {

        val dir = if (Build.VERSION.SDK_INT >= 24) context.cacheDir else context.externalCacheDir ?: context.cacheDir
        return File(File(dir, "updates"), "aerial.apk")
    }


    @Volatile var testApk: File? = null


    private suspend fun downloadFrom(context: Context, file: File): PackageInfo? {
        testApk?.takeIf { it.isFile }?.let { test ->
            file.parentFile?.mkdirs()
            val copied = runCatching {
                test.copyTo(file, overwrite = true)
                if (Build.VERSION.SDK_INT < 24) file.setReadable(true, false)
            }.onFailure { Log.w(TAG, "could not copy test apk", it) }.isSuccess
            if (copied) return verify(context, file)
        }
        val name = if (BuildConfig.FLAVOR == "guard") "ACPlus-TV-Launcher-NoHome.apk" else "ACPlus-TV-Launcher.apk"
        val urls = listOf(
            "https://acplus-tv.pages.dev/dl/$name",
            "https://github.com/alienwaregf/AC-Plus-TV/releases/latest/download/$name",
        )
        for (url in urls) {
            val ok = runCatching { download(url, file) }
                .onFailure { Log.w(TAG, "could not download $url", it) }
                .isSuccess
            if (ok) verify(context, file)?.let { return it }
            file.delete()
        }
        return null
    }

    private suspend fun download(url: String, file: File) {
        val directory = checkNotNull(file.parentFile)
        check(directory.isDirectory || directory.mkdirs()) { "Cannot create update directory: $directory" }
        check(directory.canWrite()) { "Cannot write update directory: $directory" }
        val part = File(directory, file.name + ".part")
        part.delete()
        try {


            var tries = 0
            while (true) {
                try {
                    fetch(url, part)
                    break
                } catch (e: Exception) {
                    if (e is kotlin.coroutines.cancellation.CancellationException) throw e
                    if (++tries >= RESUME_TRIES || part.length() == 0L) throw e
                    Log.w(TAG, "download broke off at ${part.length()} bytes; resuming", e)
                    DiagLog.i("update: download broke off at ${part.length() / 1024} KB (${e.javaClass.simpleName} ${e.message}); resuming")
                }
            }
            if (!part.renameTo(file)) error("could not keep the download")

            if (Build.VERSION.SDK_INT < 24) file.setReadable(true, false)
        } finally {
            part.delete()
        }
    }


    private suspend fun fetch(url: String, part: File) {
        val from = part.length()
        val c = URL(url).openConnection() as HttpURLConnection
        LegacyUpdateTls.configure(appContext, c)
        c.connectTimeout = 10_000
        c.readTimeout = 20_000
        val validator = partValidator[part.path]
        if (from > 0) {
            c.setRequestProperty("Range", "bytes=$from-")
            if (validator != null) c.setRequestProperty("If-Range", validator)
        }


        var windowAt = SystemClock.elapsedRealtime()
        var windowFrom = 0L
        try {
            val code = c.responseCode
            if (code == 416) {
                part.delete()
                partValidator.remove(part.path)
                error("HTTP 416")
            }

            val append = from > 0 && code == HttpURLConnection.HTTP_PARTIAL
            if (code != HttpURLConnection.HTTP_OK && !append) error("HTTP $code")
            val tag = c.getHeaderField("ETag") ?: c.getHeaderField("Last-Modified")
            if (tag != null) partValidator[part.path] = tag else if (!append) partValidator.remove(part.path)
            val length = c.contentLength.toLong()
            val total = if (length < 0) -1L else if (append) from + length else length
            var done = if (append) from else 0L
            windowFrom = done
            var shown = -1
            c.inputStream.use { input ->
                java.io.FileOutputStream(part, append).use { out ->
                    val buf = ByteArray(64 * 1024)
                    while (true) {
                        val n = input.read(buf)
                        if (n < 0) break
                        out.write(buf, 0, n)
                        done += n
                        val now = SystemClock.elapsedRealtime()
                        if (now - windowAt >= STALL_MS) {
                            if (done - windowFrom < STALL_BYTES) error("stalled: ${done - windowFrom} bytes in ${(now - windowAt) / 1000} s")
                            windowAt = now
                            windowFrom = done
                        }
                        val percent = if (total > 0) (done * 100 / total).toInt() else 0
                        if (percent != shown) {
                            shown = percent
                            withContext(Dispatchers.Main) { install = Install.Downloading(percent / 100f) }
                        }
                    }
                }
            }
            if (total > 0 && done != total) error("got $done of $total bytes")
        } finally {
            c.disconnect()
        }
    }


    /** Some Android 9 firmwares collect archive certificates only for GET_SIGNATURES. */
    @Suppress("DEPRECATION")
    private fun signerFlags(): Int = PackageManager.GET_SIGNATURES or
        (if (Build.VERSION.SDK_INT >= 28) PackageManager.GET_SIGNING_CERTIFICATES else 0)

    @Suppress("DEPRECATION")
    private fun verify(context: Context, file: File): PackageInfo? {
        if (!file.isFile) return null
        val flags = signerFlags()
        val info = runCatching { context.packageManager.getPackageArchiveInfo(file.path, flags) }.getOrNull() ?: return null
        return info.takeIf { it.packageName == context.packageName }
    }


    private val partValidator = java.util.concurrent.ConcurrentHashMap<String, String>()

    /** Whether [apk] is signed like this copy. Fails closed when signers cannot be read. */
    @Suppress("DEPRECATION")
    internal fun sameSigner(context: Context, apk: PackageInfo): Boolean {
        val pm = context.packageManager

        fun signers(info: PackageInfo?): Set<String>? {
            val sigs = (if (Build.VERSION.SDK_INT >= 28) {
                info?.signingInfo?.let { si -> si.apkContentsSigners?.takeIf { it.isNotEmpty() } ?: si.signingCertificateHistory }
            } else null)?.takeIf { it.isNotEmpty() } ?: info?.signatures
            return sigs?.takeIf { it.isNotEmpty() }?.map { it.toCharsString() }?.toSet()
        }

        val theirs = signers(apk) ?: return false

        val flags = signerFlags()
        val ours = signers(runCatching { pm.getPackageInfo(context.packageName, flags) }.getOrNull()) ?: return false

        return theirs == ours
    }

    @Suppress("DEPRECATION")
    private fun versionCode(info: PackageInfo): Long =
        if (Build.VERSION.SDK_INT >= 28) info.longVersionCode else info.versionCode.toLong()

    /**
     * The installer's pages in a task of their own that goes back to Home when it ends, where Aerial
     * is the default Home. The update closes Aerial, so its task is gone by the time the installer's
     * "Done" is pressed, and Android then showed whatever app was used before: TizenTube, an input,
     * another app on a Hisense E5K with Aerial its Home and no Home Guard (issues #1821 #1757).
     * Not where another launcher is Home: there the flag brought the stock launcher up under the
     * confirmation page, Home Guard put Aerial back over both, and the page was hidden behind it
     * (TCL MT5879, 2026-11-28, self compile's confirmation).
     */
    private fun installerFlags(context: Context): Int =
        if (SystemProbe.homeStatus(context) == HomeStatus.Default) Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_TASK_ON_HOME
        else Intent.FLAG_ACTIVITY_NEW_TASK

    private fun openInstaller(context: Context, app: Context, file: File): Boolean {
        if (Build.VERSION.SDK_INT < 24) {
            val checked = verify(app, file)
            if (checked == null || !sameSigner(app, checked)) {
                Log.w(TAG, "external update APK failed re-verification before install")
                return false
            }
        }
        return try {
            val uri = if (Build.VERSION.SDK_INT >= 24) FileProvider.getUriForFile(app, "${app.packageName}.files", file)
            else Uri.fromFile(file)
            val intent = Intent(Intent.ACTION_VIEW)
                .setDataAndType(uri, "application/vnd.android.package-archive")
                .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or installerFlags(app))
            GuardSetup.noteInstallerOpened(app)
            context.startActivity(intent)
            install = Install.Opened
            Log.i(TAG, "installer opened for ${file.length()} bytes")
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
}

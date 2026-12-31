package com.acplus.tv.music

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.ServiceConnection
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.Message
import android.os.Messenger
import android.util.Log
import org.json.JSONObject
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * GHCP 1 (com.gentv.tv.home.BIND_CONTENT) music player client.
 *
 * Allows AC+ Music Stage to display live title, artist, album artwork, synced lyrics,
 * progress bar, and playback controls for GHCP 1 music apps such as QishuiMusicTV
 * (com.earthpanda.qishuimusictv) that do not publish standard Android MediaSessions.
 */
object GhcpMusicBridge {
    private const val TAG = "ACPlusGhcpMusic"
    private const val ACTION_BIND_CONTENT = "com.gentv.tv.home.BIND_CONTENT"
    private const val META_PROTOCOL_MAJOR = "com.gentv.tv.home.PROTOCOL_MAJOR"
    private const val META_CONTENT_SERVICE = "com.gentv.tv.home.CONTENT_SERVICE"

    private const val MSG_REQUEST = 1
    private const val MSG_SNAPSHOT = 2
    private const val MSG_MUSIC_STATE = 4
    private const val MSG_MUSIC_COMMAND = 5

    data class GhcpState(
        val packageName: String,
        val title: String,
        val artist: String,
        val status: String, // playing | paused | loading | idle
        val positionSec: Int,
        val durationSec: Int,
        val lines: List<String>,
        val activeLine: Int,
        val imageUri: String?,
        val seekable: Boolean,
    ) {
        val isPlaying: Boolean get() = status == "playing"
        val isLoading: Boolean get() = status == "loading"
        val isActiveTrack: Boolean get() =
            (status == "playing" || status == "paused" || status == "loading") && title.isNotBlank()
        val currentLyric: String?
            get() = lines.getOrNull(activeLine)?.takeIf { it.isNotBlank() }
    }

    private data class Endpoint(
        val packageName: String,
        val activityComponent: ComponentName,
        val serviceComponent: ComponentName,
    )

    private val tokenGen = AtomicInteger(1)
    // HashMap (NOT ConcurrentHashMap — ConcurrentHashMap throws NullPointerException on null values!)
    private val endpointCache = HashMap<String, Endpoint?>()
    private val nonMusicPkgs = ConcurrentHashMap.newKeySet<String>()

    private var appContext: Context? = null
    private var boundPkg: String? = null
    private var boundEndpoint: Endpoint? = null
    private var activeToken: Int = 0
    private var remoteMessenger: Messenger? = null
    private var confirmedMusicTemplate: Boolean = false
    private var hasHadActiveTrack: Boolean = false
    private var leftHomeSinceLastBind: Boolean = false
    private var explicitLaunchActive: Boolean = false
    private var connection: ServiceConnection? = null
    private var pendingCommand: Pair<String, Int?>? = null

    @Volatile var currentState: GhcpState? = null
        private set

    private var onStateCallback: ((GhcpState?) -> Unit)? = null

    private val incomingMessenger = Messenger(
        Handler(Looper.getMainLooper()) { msg ->
            handleIncoming(msg)
            true
        },
    )

    fun init(context: Context, onState: (GhcpState?) -> Unit) {
        appContext = context.applicationContext
        onStateCallback = onState
    }

    private fun isBinderAlive(): Boolean =
        remoteMessenger?.binder?.isBinderAlive == true

    fun isServiceAliveFor(pkg: String?): Boolean =
        pkg != null && pkg == boundPkg && confirmedMusicTemplate && isBinderAlive()

    /** Checks via PackageManager metadata only (never wakes or binds the remote process). */
    fun hasEndpoint(ctx: Context, pkg: String): Boolean {
        if (pkg in nonMusicPkgs) return false
        return resolveEndpoint(ctx, pkg) != null
    }

    /**
     * Explicitly binds a GHCP 1 music app in response to a user click on the standby stage
     * and dispatches "start" once connected.
     */
    fun launchAndPlay(ctx: Context, pkg: String): Boolean {
        if (pkg in nonMusicPkgs) return false
        val ep = resolveEndpoint(ctx, pkg) ?: return false
        if (pkg == boundPkg && isBinderAlive()) {
            explicitLaunchActive = true
            return sendCommand("start")
        }
        explicitLaunchActive = true
        pendingCommand = "start" to null
        bind(ctx, ep)
        return connection != null
    }

    /**
     * Called when Dock focus changes to [pkg] (or null).
     * Never cold-starts a GHCP app just from scrolling past its icon on the Dock:
     * only binds when the user actually left Home and returned (e.g. after opening the app).
     */
    fun onFocusPackage(pkg: String?) {
        val ctx = appContext ?: return
        if (pkg == null) return
        if (pkg == boundPkg && connection != null && (remoteMessenger == null || isBinderAlive())) return

        if (boundPkg != null && !isBinderAlive()) {
            unbind()
        }
        if (!leftHomeSinceLastBind) return

        val ep = resolveEndpoint(ctx, pkg) ?: return
        leftHomeSinceLastBind = false
        bind(ctx, ep)
    }

    /** Periodic health check: if the remote Binder died (process killed/stopped), unbind cleanly without resurrecting it. */
    fun ensureAlive() {
        if (connection != null && remoteMessenger != null && !isBinderAlive()) {
            Log.w(TAG, "GHCP binder died for $boundPkg, unbinding cleanly")
            unbind()
        }
    }

    fun onHomeResumed(focusedPkg: String?) {
        if (leftHomeSinceLastBind && focusedPkg != null) {
            onFocusPackage(focusedPkg)
        }
        ensureAlive()
        // Re-claim the GHCP session on every Home resume: some GHCP providers (e.g. QishuiMusicTV)
        // hold only one active host session at a time, so opening another GHCP host (e.g. GenTV)
        // silently replaces our replyTo/token while keeping our Binder alive. Re-sending MSG_REQUEST
        // immediately re-registers AC+ as the active host with zero unbind/rebind flicker.
        val remote = remoteMessenger
        val ep = boundEndpoint
        if (remote != null && ep != null && remote.binder.isBinderAlive) {
            val token = tokenGen.incrementAndGet()
            activeToken = token
            val ok = runCatching {
                remote.send(
                    Message.obtain(null, MSG_REQUEST).apply {
                        arg1 = token
                        replyTo = incomingMessenger
                        data = Bundle().apply {
                            putInt("protocolMajor", 1)
                            putString("component", ep.activityComponent.flattenToShortString())
                            putInt("musicPlayer", 1)
                            putInt("musicSeek", 1)
                        }
                    },
                )
                true
            }.getOrDefault(false)
            if (!ok) {
                unbind()
            }
        }
    }

    fun onHomePaused() {
        leftHomeSinceLastBind = true
        // Keep bound GHCP music service alive while its process is still running;
        // only clean up if the Binder already died.
        if (boundPkg != null && !isBinderAlive()) {
            unbind()
        }
    }

    fun sendCommand(action: String, positionSec: Int? = null): Boolean {
        val remote = remoteMessenger
        val token = activeToken
        if (remote == null || token == 0 || !remote.binder.isBinderAlive) {
            val ctx = appContext
            val ep = boundEndpoint ?: boundPkg?.let { p -> ctx?.let { resolveEndpoint(it, p) } }
            if (ctx != null && ep != null) {
                Log.w(TAG, "sendCommand($action) binder unavailable for ${ep.packageName}, re-binding")
                pendingCommand = action to positionSec
                bind(ctx, ep)
                return true
            }
            return false
        }
        val sent = runCatching {
            remote.send(
                Message.obtain(null, MSG_MUSIC_COMMAND).apply {
                    arg1 = token
                    data = Bundle().apply {
                        putString("action", action)
                        if (positionSec != null) putInt("position", positionSec.coerceAtLeast(0))
                    }
                },
            )
            true
        }.onFailure { e ->
            Log.w(TAG, "sendCommand($action) failed: ${e.message}")
        }.getOrDefault(false)
        if (!sent) {
            val ctx = appContext
            val ep = boundEndpoint
            if (ctx != null && ep != null) {
                pendingCommand = action to positionSec
                bind(ctx, ep)
                return true
            }
        }
        return sent
    }

    fun unbind() {
        val ctx = appContext
        val conn = connection
        connection = null
        remoteMessenger = null
        boundPkg = null
        boundEndpoint = null
        activeToken = 0
        confirmedMusicTemplate = false
        hasHadActiveTrack = false
        explicitLaunchActive = false
        pendingCommand = null
        if (ctx != null && conn != null) {
            runCatching { ctx.unbindService(conn) }
        }
        if (currentState != null) {
            currentState = null
            onStateCallback?.invoke(null)
        }
    }

    private fun bind(ctx: Context, ep: Endpoint) {
        val replay = pendingCommand
        val keepExplicit = explicitLaunchActive
        unbind()
        pendingCommand = replay
        explicitLaunchActive = keepExplicit
        boundPkg = ep.packageName
        boundEndpoint = ep
        val token = tokenGen.incrementAndGet()
        activeToken = token

        val conn = object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
                if (activeToken != token || boundPkg != ep.packageName) return
                val remote = Messenger(service)
                remoteMessenger = remote
                val ok = runCatching {
                    remote.send(
                        Message.obtain(null, MSG_REQUEST).apply {
                            arg1 = token
                            replyTo = incomingMessenger
                            data = Bundle().apply {
                                putInt("protocolMajor", 1)
                                putString("component", ep.activityComponent.flattenToShortString())
                                putInt("musicPlayer", 1)
                                putInt("musicSeek", 1)
                            }
                        },
                    )
                    true
                }.onFailure { e ->
                    Log.w(TAG, "GHCP REQUEST failed for ${ep.packageName}: ${e.message}")
                }.getOrDefault(false)
                if (!ok) {
                    unbind()
                    return
                }
                val cmd = pendingCommand
                if (cmd != null) {
                    pendingCommand = null
                    sendCommand(cmd.first, cmd.second)
                }
            }

            override fun onServiceDisconnected(name: ComponentName?) {
                if (activeToken == token) {
                    Log.w(TAG, "GHCP service disconnected for ${ep.packageName}")
                    unbind()
                }
            }

            override fun onBindingDied(name: ComponentName?) {
                if (activeToken == token) {
                    Log.w(TAG, "GHCP binding died for ${ep.packageName}, unbinding cleanly")
                    unbind()
                }
            }

            override fun onNullBinding(name: ComponentName?) {
                if (activeToken == token) {
                    Log.w(TAG, "GHCP null binding for ${ep.packageName}")
                    unbind()
                }
            }
        }

        val intent = Intent(ACTION_BIND_CONTENT).setComponent(ep.serviceComponent)
        val ok = runCatching {
            ctx.bindService(intent, conn, Context.BIND_AUTO_CREATE)
        }.onFailure { e ->
            Log.w(TAG, "bindService failed for ${ep.packageName}: ${e.message}")
        }.getOrDefault(false)

        if (ok) {
            connection = conn
            Log.i(TAG, "bound GHCP music service: ${ep.serviceComponent.flattenToShortString()}")
        } else {
            boundPkg = null
            boundEndpoint = null
            activeToken = 0
        }
    }

    private fun handleIncoming(msg: Message) {
        val pkg = boundPkg ?: return
        if (msg.arg1 != activeToken) return
        val data = msg.data ?: return
        when (msg.what) {
            MSG_SNAPSHOT -> {
                val raw = data.getString("snapshot") ?: return
                val template = runCatching { JSONObject(raw).optString("template") }.getOrDefault("")
                if (template == "music_player") {
                    confirmedMusicTemplate = true
                    Log.i(TAG, "GHCP music_player confirmed for $pkg")
                } else {
                    // Not a music player (e.g. a store grid) — unbind cleanly so we don't hold resources
                    Log.i(TAG, "GHCP template='$template' for $pkg (not music_player), unbinding")
                    nonMusicPkgs.add(pkg)
                    unbind()
                }
            }
            MSG_MUSIC_STATE -> {
                val raw = data.getString("state") ?: return
                val parsed = parseState(pkg, raw) ?: return
                val prev = currentState
                if (prev == null || prev.status != parsed.status || prev.title != parsed.title ||
                    prev.durationSec != parsed.durationSec || prev.activeLine != parsed.activeLine
                ) {
                    Log.i(
                        TAG,
                        "GHCP state status=${parsed.status} title='${parsed.title}' pos=${parsed.positionSec}/${parsed.durationSec} active=${parsed.activeLine} lines=${parsed.lines.count { it.isNotBlank() }}",
                    )
                }
                confirmedMusicTemplate = true
                if (parsed.isActiveTrack) {
                    hasHadActiveTrack = true
                    explicitLaunchActive = false
                } else if (!hasHadActiveTrack && !explicitLaunchActive && parsed.title.isNotBlank()) {
                    // App was never playing (only returned idle/history state on probe) — unbind
                    // immediately so we do not keep its background service alive or pop up the stage.
                    Log.i(TAG, "GHCP $pkg is idle with no active playback, unbinding")
                    unbind()
                    return
                }
                currentState = parsed
                onStateCallback?.invoke(parsed)
            }
        }
    }

    private fun parseState(pkg: String, raw: String): GhcpState? = runCatching {
        val obj = JSONObject(raw)
        val linesArr = obj.optJSONArray("lines")
        val lines = ArrayList<String>(5)
        if (linesArr != null) {
            for (i in 0 until linesArr.length()) {
                lines.add(linesArr.optString(i, "").trim())
            }
        }
        GhcpState(
            packageName = pkg,
            title = obj.optString("title", "").trim(),
            artist = obj.optString("artist", "").trim(),
            status = obj.optString("status", "idle").trim(),
            positionSec = obj.optInt("position", 0).coerceAtLeast(0),
            durationSec = obj.optInt("duration", 0).coerceAtLeast(0),
            lines = lines,
            activeLine = obj.optInt("activeLine", -1),
            imageUri = obj.optString("image", "").trim().takeIf { it.isNotEmpty() },
            seekable = obj.optBoolean("seekable", false),
        )
    }.onFailure { e ->
        Log.w(TAG, "parseState failed: ${e.message}")
    }.getOrNull()

    private fun resolveEndpoint(ctx: Context, pkg: String): Endpoint? {
        synchronized(endpointCache) {
            if (endpointCache.containsKey(pkg)) return endpointCache[pkg]
        }
        val pm = ctx.packageManager
        val found = runCatching {
            // Find the package's launcher activity with GHCP protocolMajor == 1 & contentService metadata
            val intents = listOf(
                Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LEANBACK_LAUNCHER).setPackage(pkg),
                Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER).setPackage(pkg),
            )
            var ep: Endpoint? = null
            for (intent in intents) {
                val activities = pm.queryIntentActivities(intent, PackageManager.GET_META_DATA)
                for (ri in activities) {
                    val ai = ri.activityInfo ?: continue
                    val meta = ai.metaData ?: continue
                    if (meta.getInt(META_PROTOCOL_MAJOR, 0) != 1) continue
                    val svcName = meta.getString(META_CONTENT_SERVICE)?.trim().orEmpty()
                    if (svcName.isEmpty()) continue
                    val resolvedSvc = if (svcName.startsWith(".")) pkg + svcName else svcName
                    val svcComp = ComponentName(pkg, resolvedSvc)
                    val svcIntent = Intent(ACTION_BIND_CONTENT).setComponent(svcComp)
                    if (pm.resolveService(svcIntent, 0) != null) {
                        ep = Endpoint(
                            packageName = pkg,
                            activityComponent = ComponentName(pkg, ai.name),
                            serviceComponent = svcComp,
                        )
                        break
                    }
                }
                if (ep != null) break
            }
            ep
        }.getOrNull()
        synchronized(endpointCache) {
            endpointCache[pkg] = found
        }
        return found
    }
}

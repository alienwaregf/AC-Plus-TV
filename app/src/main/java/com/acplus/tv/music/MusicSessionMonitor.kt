package com.acplus.tv.music

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.pm.ApplicationInfo
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.drawable.BitmapDrawable
import android.media.AudioManager
import android.media.MediaMetadata
import android.media.Rating
import android.media.browse.MediaBrowser
import android.media.session.MediaController
import android.media.session.MediaSession
import android.media.session.MediaSessionManager
import android.media.session.PlaybackState
import android.net.Uri
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.service.notification.StatusBarNotification
import android.util.Log
import android.view.KeyEvent
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import com.acplus.tv.apps.TopShelfContent
import com.acplus.tv.apps.YoutubeSubs
import com.acplus.tv.guard.RevivalListener
import com.acplus.tv.wallpaper.Images
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import kotlin.math.min

/**
 * Rich, dark-canvas-ready ambient palette extracted from album artwork.
 * Colors are kept saturated and deep so white lyrics always exceed 7:1 contrast.
 */
data class AlbumPalette(
    val primary: Int = Color.rgb(74, 42, 118),
    val secondary: Int = Color.rgb(26, 62, 114),
    val accent: Int = Color.rgb(218, 126, 178),
    val deep: Int = Color.rgb(12, 12, 18),
)

data class NowPlayingState(
    val packageName: String,
    val title: String,
    val artist: String,
    val album: String,
    val durationMs: Long,
    val isPlaying: Boolean,
    val positionMs: Long,
    val positionUpdateRealtimeMs: Long,
    val playbackSpeed: Float,
    val artwork: Bitmap? = null,
    val palette: AlbumPalette = AlbumPalette(),
    val lyrics: List<LyricLine> = emptyList(),
    val forcedLyricIndex: Int = -1,
    val isInstrumental: Boolean = false,
    val liveLyricLine: String? = null,
    val lyricsLoading: Boolean = false,
    val supportsFavorite: Boolean = false,
    val isFavorited: Boolean = false,
    val isStandby: Boolean = false,
    val isLaunching: Boolean = false,
    val trackKey: String = "$packageName|$title|$artist",
) {
    fun currentPositionMs(): Long {
        if (!isPlaying) return positionMs.coerceAtLeast(0L)
        val elapsed = (SystemClock.elapsedRealtime() - positionUpdateRealtimeMs).coerceAtLeast(0L)
        val pos = positionMs + (elapsed * playbackSpeed).toLong()
        return if (durationMs > 0L) pos.coerceIn(0L, durationMs) else pos.coerceAtLeast(0L)
    }
}

/**
 * Monitors active Android MediaSessions + live status-bar lyric notifications.
 *
 * Narrow recomposition contract:
 * - [activePackage] changes ONLY when playback starts, stops, or switches apps.
 *   HomeScreen observes [activePackage] so 60fps animations in MusicNowPlayingShelf
 *   never recompose the desktop.
 * - [nowPlaying] holds full metadata, artwork, extracted palette, and synced lyrics
 *   for MusicNowPlayingShelf to render.
 */
object MusicNowPlaying {
    private const val TAG = "ACPlusMusicNowPlaying"

    /** Set of all packages currently holding an active music/media session. */
    var activePackages by mutableStateOf<Set<String>>(emptySet())
        private set

    /** The package currently bound to [nowPlaying] (follows the focused Dock app when active). */
    var activePackage by mutableStateOf<String?>(null)
        private set

    /** Installed music apps eligible for a standby Music Stage before they are launched. */
    var standbyPackages by mutableStateOf<Set<String>>(emptySet())
        private set

    /** Currently focused standby music app (only set when it has no active session yet). */
    var standbyPackage by mutableStateOf<String?>(null)
        private set

    /** Package currently undergoing background wake/launch from the standby stage. */
    private var standbyLaunchingPkg by mutableStateOf<String?>(null)
    private var standbyFallbackRunnable: Runnable? = null
    private var standbyPollRunnable: Runnable? = null
    private var postLaunchPlayRunnable: Runnable? = null
    private var activeMediaBrowser: MediaBrowser? = null

    private const val PREFS_MUSIC_STAGE = "music_stage"
    private const val KEY_REMEMBERED_PKGS = "remembered_music_pkgs"
    private const val ACTION_MEDIA_BROWSER = "android.media.browse.MediaBrowserService"
    private const val ACTION_MEDIA3_SESSION = "androidx.media3.session.MediaSessionService"

    private var standbyFrostedBackdropCache: ImageBitmap? = null

    private var preferredFocusPkg: String? = null
    private var controllersByPkg: Map<String, MediaController> = emptyMap()

    /**
     * Packages verified to actually keep playing in the background while AC+ Home is in front.
     * Video players that do not support background playback (e.g. CatTV, AfuseKtV, Netflix)
     * pause/stop as soon as Home resumes and are never promoted here, so they never hijack
     * the Music Stage. Once promoted, pausing or skipping tracks from AC+ keeps the stage alive
     * until the app's MediaSession is destroyed.
     */
    private val confirmedBackgroundPkgs = HashSet<String>()
    private var homeResumed = false
    private var homeResumedAt = 0L
    private const val HOME_SETTLE_MS = 500L

    private val settleRefreshRunnable = Runnable {
        if (started && homeResumed) refreshSessions()
    }

    fun onHomeResumed() {
        homeResumed = true
        homeResumedAt = SystemClock.elapsedRealtime()
        mainHandler.removeCallbacks(settleRefreshRunnable)
        if (started) {
            refreshSessions()
            GhcpMusicBridge.onHomeResumed(preferredFocusPkg)
            mainHandler.postDelayed(settleRefreshRunnable, HOME_SETTLE_MS + 30L)
        }
    }

    fun onHomePaused() {
        homeResumed = false
        mainHandler.removeCallbacks(settleRefreshRunnable)
        GhcpMusicBridge.onHomePaused()
    }

    /** True when the active track reports a valid duration (enables focusable seek bar). */
    var hasDuration by mutableStateOf(false)
        private set

    /** Lightweight 96x54 ambient gradient bitmap so the Dock Liquid Glass follows album colors. */
    var frostedBackdrop by mutableStateOf<ImageBitmap?>(null)
        private set

    /** Full playback snapshot observed exclusively by MusicNowPlayingShelf. */
    var nowPlaying by mutableStateOf<NowPlayingState?>(null)
        private set

    private val mainHandler = Handler(Looper.getMainLooper())
    private val ioExecutor = Executors.newSingleThreadExecutor { r ->
        Thread(r, "ACPlusMusicIO").apply { isDaemon = true }
    }

    /**
     * Active MediaSession tokens observed exposing a native lyrics key (e.g. LYRIC_LRC).
     * Purely in-memory and pruned automatically when a session ends — zero disk I/O and
     * automatically re-detected if the player restarts or changes version.
     */
    private val lyricCapableTokens = HashSet<MediaSession.Token>()
    private val lyricCapablePkgs = HashSet<String>()
    private val ghcpLyricCapablePkgs = HashSet<String>()

    private var appContext: Context? = null
    private var mediaSessionManager: MediaSessionManager? = null
    private var activeController: MediaController? = null
    private var started = false
    private var sessionListenerRegistered = false

    // Last live lyric line pushed via Notification.tickerText (per package)
    private val liveLyricsByPkg = ConcurrentHashMap<String, Pair<String, Long>>()

    private data class NotifArt(val title: String, val bitmap: Bitmap)

    // Last album artwork bitmap attached to Notification.getLargeIcon() (keyed by package, verified by track title)
    private val notifArtworkByPkg = ConcurrentHashMap<String, NotifArt>()

    // Track key of the last artwork/lyrics fetch so we don't re-fetch on simple play/pause
    private var fetchedTrackKey: String? = null
    private var cachedMetadata: MediaMetadata? = null
    private var cachedPlaybackState: PlaybackState? = null
    private var cachedRatingType: Int = Rating.RATING_NONE
    private var cachedArtwork: Bitmap? = null
    private var cachedPalette: AlbumPalette = AlbumPalette()
    private var cachedLyrics: List<LyricLine> = emptyList()
    private var cachedInstrumental: Boolean = false
    private var cachedLyricsLoading: Boolean = false
    private var cachedLyricsFromSession: Boolean = false

    private val sessionsChangedListener = MediaSessionManager.OnActiveSessionsChangedListener { controllers ->
        mainHandler.post { handleSessionsChanged(controllers ?: emptyList()) }
    }

    private val controllerCallback = object : MediaController.Callback() {
        override fun onPlaybackStateChanged(state: PlaybackState?) {
            mainHandler.post {
                cachedPlaybackState = state
                syncFromActiveController()
            }
        }

        override fun onMetadataChanged(metadata: MediaMetadata?) {
            mainHandler.post {
                cachedMetadata = metadata
                syncFromActiveController()
            }
        }

        override fun onExtrasChanged(extras: android.os.Bundle?) {
            mainHandler.post {
                val ctrl = activeController ?: return@post
                applySessionExtras(ctrl, extras)
                syncFromActiveController()
            }
        }

        override fun onSessionDestroyed() {
            mainHandler.post { refreshSessions() }
        }
    }

    private val periodicRefresh = object : Runnable {
        override fun run() {
            if (!started) return
            GhcpMusicBridge.ensureAlive()
            refreshSessions()
            mainHandler.postDelayed(this, 3_000L)
        }
    }

    fun isActiveFor(pkg: String?): Boolean {
        if (pkg == null) return false
        return pkg in activePackages
    }

    fun isStageAvailableFor(pkg: String?): Boolean {
        if (pkg == null) return false
        return pkg in activePackages || pkg in standbyPackages
    }

    fun hasDurationFor(pkg: String?): Boolean {
        if (pkg == null) return false
        return pkg in activePackages && activePackage == pkg && hasDuration
    }

    /** Returns the frosted backdrop for the currently visible Music Stage (active or standby). */
    fun stageFrostedBackdropFor(pkg: String?): ImageBitmap? {
        if (pkg == null) return null
        if (pkg in activePackages && activePackage == pkg) return frostedBackdrop
        if (pkg in standbyPackages) {
            return standbyFrostedBackdropCache ?: buildFrostedPaletteBitmap(AlbumPalette()).also {
                standbyFrostedBackdropCache = it
            }
        }
        return null
    }

    /**
     * Resolves the state for [MusicNowPlayingShelf]:
     * - Active session state when [pkg] has a live session.
     * - Clean standby state ("未在播放 · 点击播放") when [pkg] is an unlaunched music app.
     */
    fun stageStateFor(pkg: String?): NowPlayingState? {
        if (pkg == null) return null
        if (pkg in activePackages && activePackage == pkg) {
            return nowPlaying
        }
        if (pkg in standbyPackages) {
            val launching = standbyLaunchingPkg == pkg
            return NowPlayingState(
                packageName = pkg,
                title = "",
                artist = "",
                album = "",
                durationMs = 0L,
                isPlaying = false,
                positionMs = 0L,
                positionUpdateRealtimeMs = 0L,
                playbackSpeed = 1f,
                artwork = null,
                palette = AlbumPalette(),
                lyrics = emptyList(),
                isInstrumental = false,
                liveLyricLine = null,
                lyricsLoading = false,
                supportsFavorite = false,
                isFavorited = false,
                isStandby = true,
                isLaunching = launching,
                trackKey = "$pkg|standby",
            )
        }
        return null
    }

    /** Tells the monitor which Dock app is currently focused so multi-app sessions never fight each other. */
    fun focusPackage(pkg: String?) {
        if (preferredFocusPkg == pkg) return
        preferredFocusPkg = pkg
        GhcpMusicBridge.onFocusPackage(pkg)
        if (pkg != null && pkg in controllersByPkg) {
            standbyPackage = null
            bindController(controllersByPkg[pkg])
        } else {
            val ghcp = GhcpMusicBridge.currentState
            if (pkg != null && ghcp != null && ghcp.packageName == pkg &&
                (ghcp.isActiveTrack || GhcpMusicBridge.isServiceAliveFor(pkg))
            ) {
                standbyPackage = null
                applyGhcpState(ghcp)
            } else {
                standbyPackage = if (pkg != null && pkg in standbyPackages && pkg !in activePackages) pkg else null
            }
        }
    }

    private fun isMedia3Session(ctrl: MediaController): Boolean {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return false
        return runCatching { ctrl.tag.startsWith("androidx.media3.session") }.getOrDefault(false)
    }

    private fun dispatchMediaKey(ctrl: MediaController, keyCode: Int) {
        val now = SystemClock.uptimeMillis()
        val down = KeyEvent(now, now, KeyEvent.ACTION_DOWN, keyCode, 0)
        val up = KeyEvent(now, now, KeyEvent.ACTION_UP, keyCode, 0)
        // Run Binder IPC off the main UI thread so rapid D-pad seeks / transport taps
        // never stall Choreographer or input dispatch while the remote player buffers.
        ioExecutor.execute {
            val handled = runCatching {
                val d = ctrl.dispatchMediaButtonEvent(down)
                val u = ctrl.dispatchMediaButtonEvent(up)
                d || u
            }.getOrDefault(false)
            if (!handled) {
                val am = appContext?.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return@execute
                runCatching {
                    am.dispatchMediaKeyEvent(down)
                    am.dispatchMediaKeyEvent(up)
                }
            }
        }
    }

    private val resumeAfterSkipRunnable = Runnable {
        val ctrl = activeController ?: return@Runnable
        if (isPausedState(ctrl.playbackState)) {
            Log.i(TAG, "auto-resume after skip -> pkg=${ctrl.packageName}")
            if (isMedia3Session(ctrl)) {
                dispatchMediaKey(ctrl, KeyEvent.KEYCODE_MEDIA_PLAY)
            } else {
                runCatching { ctrl.transportControls?.play() }
            }
        }
    }

    fun togglePlayPause() {
        mainHandler.removeCallbacks(resumeAfterSkipRunnable)
        clearPendingSeek()
        // Standby mode: focused music app has no live session yet -> launch & play
        val focusedPkg = preferredFocusPkg
        if (focusedPkg != null && focusedPkg !in activePackages && focusedPkg in standbyPackages) {
            launchStandbyPlay(focusedPkg)
            return
        }
        val ctrl = activeController
        if (ctrl == null) {
            val ghcp = GhcpMusicBridge.currentState
            if (ghcp != null && ghcp.packageName == activePackage) {
                val cmd = when {
                    ghcp.isPlaying -> "pause"
                    ghcp.isActiveTrack -> "play"
                    else -> "start"
                }
                GhcpMusicBridge.sendCommand(cmd)
            }
            return
        }
        val tc = ctrl.transportControls
        val pb = ctrl.playbackState
        val playing = isPlayingState(pb)
        val media3 = isMedia3Session(ctrl)
        val emptyStopped = !playing && nowPlaying?.title.isNullOrBlank() &&
            (pb == null || pb.state == PlaybackState.STATE_STOPPED || pb.state == PlaybackState.STATE_NONE)
        Log.i(TAG, "togglePlayPause -> pkg=${ctrl.packageName} playing=$playing media3=$media3 emptyStopped=$emptyStopped actions=${pb?.actions}")
        if (media3) {
            dispatchMediaKey(ctrl, if (playing) KeyEvent.KEYCODE_MEDIA_PAUSE else KeyEvent.KEYCODE_MEDIA_PLAY)
        } else {
            runCatching {
                if (playing) tc?.pause() else tc?.play()
            }
        }
        if (emptyStopped) {
            val pkg = ctrl.packageName
            val ctx = appContext
            if (pkg != null && ctx != null) {
                mainHandler.postDelayed({
                    val latest = activeController?.takeIf { it.packageName == pkg }
                    if (latest == null || !isPlayingState(latest.playbackState)) {
                        Log.i(TAG, "empty stopped session did not start playing for $pkg, launching Activity")
                        launchMusicAppActivity(ctx, pkg)
                    }
                }, 1_200L)
            }
        }
    }

    private var pendingSecondPrevRunnable: Runnable? = null

    fun skipToPrevious() {
        val ctrl = activeController
        if (ctrl == null) {
            val ghcp = GhcpMusicBridge.currentState
            if (ghcp != null && ghcp.packageName == activePackage) {
                GhcpMusicBridge.sendCommand("previous")
            }
            return
        }
        val wasPlaying = isPlayingState(ctrl.playbackState)
        val media3 = isMedia3Session(ctrl)
        val posMs = nowPlaying?.currentPositionMs() ?: 0L
        val prevTrackKey = nowPlaying?.trackKey
        Log.i(TAG, "skipToPrevious -> pkg=${ctrl.packageName} wasPlaying=$wasPlaying media3=$media3 posMs=$posMs actions=${ctrl.playbackState?.actions}")
        pendingSecondPrevRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingSecondPrevRunnable = null
        if (media3) {
            dispatchMediaKey(ctrl, KeyEvent.KEYCODE_MEDIA_PREVIOUS)
            // Media3/ExoPlayer restarts the current track on the first PREVIOUS when position > 3s.
            // If still on the same track ~100ms later, send a second PREVIOUS so one click always skips.
            if (posMs >= 2_500L && prevTrackKey != null) {
                val pkg = ctrl.packageName
                val r = Runnable {
                    pendingSecondPrevRunnable = null
                    val cur = activeController ?: return@Runnable
                    if (cur.packageName == pkg && nowPlaying?.trackKey == prevTrackKey) {
                        dispatchMediaKey(cur, KeyEvent.KEYCODE_MEDIA_PREVIOUS)
                    }
                }
                pendingSecondPrevRunnable = r
                mainHandler.postDelayed(r, 100L)
            }
        } else {
            runCatching { ctrl.transportControls?.skipToPrevious() }
        }
        if (wasPlaying) {
            mainHandler.removeCallbacks(resumeAfterSkipRunnable)
            mainHandler.postDelayed(resumeAfterSkipRunnable, 750L)
        }
    }

    fun skipToNext() {
        val ctrl = activeController
        if (ctrl == null) {
            val ghcp = GhcpMusicBridge.currentState
            if (ghcp != null && ghcp.packageName == activePackage) {
                GhcpMusicBridge.sendCommand("next")
            }
            return
        }
        val wasPlaying = isPlayingState(ctrl.playbackState)
        val media3 = isMedia3Session(ctrl)
        Log.i(TAG, "skipToNext -> pkg=${ctrl.packageName} wasPlaying=$wasPlaying media3=$media3 actions=${ctrl.playbackState?.actions}")
        if (media3) {
            dispatchMediaKey(ctrl, KeyEvent.KEYCODE_MEDIA_NEXT)
        } else {
            runCatching { ctrl.transportControls?.skipToNext() }
        }
        if (wasPlaying) {
            mainHandler.removeCallbacks(resumeAfterSkipRunnable)
            mainHandler.postDelayed(resumeAfterSkipRunnable, 750L)
        }
    }

    private var pendingSeekTargetMs: Long = -1L
    private var pendingSeekTrackKey: String? = null
    private var pendingSeekUntilMs: Long = 0L
    private var pendingSeekDispatch: Runnable? = null

    private fun clearPendingSeek() {
        pendingSeekDispatch?.let { mainHandler.removeCallbacks(it) }
        pendingSeekDispatch = null
        pendingSeekTargetMs = -1L
        pendingSeekTrackKey = null
        pendingSeekUntilMs = 0L
    }

    /**
     * Prevents stale pre-seek position ticks from snapping the progress bar backward while an
     * async seek IPC is in flight. Clears immediately as soon as the player confirms a position
     * within ±2.5s of [pendingSeekTargetMs], or when the track changes.
     */
    private fun resolveSeekGuardedPosition(
        trackKey: String,
        reportedPosMs: Long,
        reportedUpdateMs: Long,
    ): Pair<Long, Long> {
        val target = pendingSeekTargetMs
        if (target < 0L || pendingSeekTrackKey != trackKey) return reportedPosMs to reportedUpdateMs
        if (kotlin.math.abs(reportedPosMs - target) <= 2_500L) {
            clearPendingSeek()
            return reportedPosMs to reportedUpdateMs
        }
        val now = SystemClock.elapsedRealtime()
        if (now < pendingSeekUntilMs) {
            val cur = nowPlaying
            if (cur != null && cur.trackKey == trackKey) {
                return cur.positionMs to cur.positionUpdateRealtimeMs
            }
            return target to now
        }
        clearPendingSeek()
        return reportedPosMs to reportedUpdateMs
    }

    private var lastMedia3SeekAtMs: Long = 0L

    fun seekBy(deltaMs: Long, targetMs: Long) {
        val cur = nowPlaying ?: return
        val ctrl = activeController
        if (ctrl != null && isMedia3Session(ctrl)) {
            // Media3 silently drops legacy TransportControls.seekTo() from non-notification
            // controllers without throwing; dispatch standard media seek keys off the main thread
            // with light repeat throttling so rapid taps stay crisp without flooding ExoPlayer.
            val now = SystemClock.elapsedRealtime()
            if (now - lastMedia3SeekAtMs < 90L) return
            lastMedia3SeekAtMs = now
            clearPendingSeek()
            val keyCode = if (deltaMs >= 0L) KeyEvent.KEYCODE_MEDIA_FAST_FORWARD else KeyEvent.KEYCODE_MEDIA_REWIND
            Log.i(TAG, "seekBy(delta=$deltaMs, key=$keyCode) -> pkg=${ctrl.packageName} media3=true")
            dispatchMediaKey(ctrl, keyCode)
            return
        }

        val dur = cur.durationMs
        val basePos = if (pendingSeekTrackKey == cur.trackKey && pendingSeekTargetMs >= 0L) {
            pendingSeekTargetMs
        } else {
            cur.currentPositionMs()
        }
        val rawTarget = if (deltaMs != 0L) basePos + deltaMs else targetMs
        val clamped = if (dur > 0L) rawTarget.coerceIn(0L, dur) else rawTarget.coerceAtLeast(0L)
        val now = SystemClock.elapsedRealtime()

        pendingSeekTrackKey = cur.trackKey
        pendingSeekTargetMs = clamped
        pendingSeekUntilMs = now + 2_200L
        nowPlaying = cur.copy(
            positionMs = clamped,
            positionUpdateRealtimeMs = now,
        )

        // Coalesce rapid D-pad Left/Right taps (160ms) into a single clean seek IPC
        pendingSeekDispatch?.let { mainHandler.removeCallbacks(it) }
        val dispatch = Runnable {
            pendingSeekDispatch = null
            val target = pendingSeekTargetMs
            if (target < 0L) return@Runnable
            val active = activeController
            if (active == null) {
                val ghcp = GhcpMusicBridge.currentState
                if (ghcp != null && ghcp.packageName == activePackage) {
                    GhcpMusicBridge.sendCommand("seek", positionSec = (target / 1000L).toInt())
                }
                return@Runnable
            }
            Log.i(TAG, "seekBy(target=$target) -> pkg=${active.packageName} media3=false")
            runCatching { active.transportControls?.seekTo(target) }
        }
        pendingSeekDispatch = dispatch
        mainHandler.postDelayed(dispatch, 160L)
    }

    fun toggleFavorite() {
        val ctrl = activeController ?: return
        val cur = nowPlaying ?: return
        if (!cur.supportsFavorite) return
        val nextFav = !cur.isFavorited
        val ratingType = cachedRatingType
        val rating = when (ratingType) {
            Rating.RATING_HEART -> Rating.newHeartRating(nextFav)
            Rating.RATING_THUMB_UP_DOWN -> Rating.newThumbRating(nextFav)
            else -> return
        }
        Log.i(TAG, "toggleFavorite($nextFav) -> pkg=${ctrl.packageName} ratingType=$ratingType")
        runCatching { ctrl.transportControls?.setRating(rating) }
        nowPlaying = cur.copy(isFavorited = nextFav)
    }

    fun start(context: Context) {
        if (started) {
            refreshSessions()
            refreshStandbyPackages(context)
            return
        }
        started = true
        appContext = context.applicationContext
        mediaSessionManager = appContext?.getSystemService(Context.MEDIA_SESSION_SERVICE) as? MediaSessionManager
        appContext?.let { ctx ->
            GhcpMusicBridge.init(ctx) { state -> onGhcpMusicState(state) }
            refreshStandbyPackages(ctx)
        }
        registerSessionListener()
        refreshSessions()
        mainHandler.removeCallbacks(periodicRefresh)
        mainHandler.postDelayed(periodicRefresh, 3_000L)
    }

    fun stop() {
        started = false
        mainHandler.removeCallbacks(periodicRefresh)
        mainHandler.removeCallbacks(resumeAfterSkipRunnable)
        pendingSecondPrevRunnable?.let { mainHandler.removeCallbacks(it) }
        pendingSecondPrevRunnable = null
        cancelStandbyLaunch()
        clearPendingSeek()
        resetGhcpLyricStitcher()
        GhcpMusicBridge.unbind()
        detachController()
        if (sessionListenerRegistered) {
            runCatching { mediaSessionManager?.removeOnActiveSessionsChangedListener(sessionsChangedListener) }
            sessionListenerRegistered = false
        }
    }

    /** Persists a package that has been verified as a background music app so it gets a standby stage after reboot. */
    private fun rememberMusicPackage(pkg: String) {
        val ctx = appContext ?: return
        if (pkg == ctx.packageName || isIgnoredPackageName(pkg) || isContentCardVideoApp(pkg)) return
        val prefs = ctx.getSharedPreferences(PREFS_MUSIC_STAGE, Context.MODE_PRIVATE)
        val existing = prefs.getStringSet(KEY_REMEMBERED_PKGS, emptySet()).orEmpty()
        if (pkg !in existing) {
            prefs.edit().putStringSet(KEY_REMEMBERED_PKGS, existing + pkg).apply()
        }
        if (pkg !in standbyPackages) {
            standbyPackages = standbyPackages + pkg
        }
    }

    private fun isIgnoredPackageName(pkg: String): Boolean {
        if (pkg == appContext?.packageName) return true
        return pkg.startsWith("com.sony.dtv.") || pkg.contains(".tvinput") || pkg == "com.android.tv"
    }

    private fun isContentCardVideoApp(pkg: String): Boolean {
        if (YoutubeSubs.isYoutube(pkg)) return true
        if (TopShelfContent.cardsFor(pkg).isNotEmpty()) return true
        return false
    }

    private fun hasMusicNameHint(pm: android.content.pm.PackageManager, pkg: String, ai: ApplicationInfo?): Boolean {
        val lowerPkg = pkg.lowercase()
        val label = ai?.let { runCatching { pm.getApplicationLabel(it).toString().lowercase() }.getOrDefault("") }.orEmpty()
        val tokens = listOf(
            "music", "audio", "radio", "spotify", "kugou", "kuwo", "qishui",
            "tidal", "deezer", "plexamp", "symfonium", "poweramp", "hiby",
            "音乐", "汽水", "听歌", "电台", "酷狗", "酷我",
        )
        return tokens.any { lowerPkg.contains(it) || label.contains(it) }
    }

    /**
     * Discovers installed music apps without waking or binding any remote process:
     * 1) Previously confirmed music apps persisted in SharedPreferences.
     * 2) Apps with Android CATEGORY_AUDIO (API 26+).
     * 3) Apps exposing MediaBrowserService, Media3 MediaSessionService, or ACTION_MEDIA_BUTTON Service.
     * 4) Apps with a static ACTION_MEDIA_BUTTON Receiver or GHCP 1 endpoint and music/audio naming.
     */
    fun refreshStandbyPackages(context: Context? = appContext) {
        val ctx = context?.applicationContext ?: return
        ioExecutor.execute {
            val discovered = runCatching {
                val pm = ctx.packageManager
                val launchable = HashSet<String>()
                val launcherIntents = listOf(
                    Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LEANBACK_LAUNCHER),
                    Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER),
                )
                for (intent in launcherIntents) {
                    pm.queryIntentActivities(intent, 0).forEach { ri ->
                        ri.activityInfo?.packageName?.let { launchable.add(it) }
                    }
                }

                val result = LinkedHashSet<String>()
                val prefs = ctx.getSharedPreferences(PREFS_MUSIC_STAGE, Context.MODE_PRIVATE)
                prefs.getStringSet(KEY_REMEMBERED_PKGS, emptySet()).orEmpty().forEach { pkg ->
                    if (pkg in launchable) result.add(pkg)
                }

                // MediaBrowserService / Media3 MediaSessionService / ACTION_MEDIA_BUTTON music services
                for (action in listOf(ACTION_MEDIA_BROWSER, ACTION_MEDIA3_SESSION, Intent.ACTION_MEDIA_BUTTON)) {
                    pm.queryIntentServices(Intent(action), 0).forEach { ri ->
                        val pkg = ri.serviceInfo?.packageName ?: return@forEach
                        if (pkg in launchable) result.add(pkg)
                    }
                }

                // Static ACTION_MEDIA_BUTTON BroadcastReceivers (e.g. NetEase Cloud Music TV, QQ Music TV)
                pm.queryBroadcastReceivers(Intent(Intent.ACTION_MEDIA_BUTTON), 0).forEach { ri ->
                    val pkg = ri.activityInfo?.packageName ?: return@forEach
                    if (pkg in launchable && pkg !in result) {
                        val ai = runCatching { pm.getApplicationInfo(pkg, 0) }.getOrNull()
                        if (hasMusicNameHint(pm, pkg, ai)) result.add(pkg)
                    }
                }

                // Android 8.0+ CATEGORY_AUDIO + GHCP 1 music apps
                for (pkg in launchable) {
                    if (pkg in result) continue
                    val ai = runCatching { pm.getApplicationInfo(pkg, 0) }.getOrNull() ?: continue
                    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O &&
                        ai.category == ApplicationInfo.CATEGORY_AUDIO
                    ) {
                        result.add(pkg)
                        continue
                    }
                    if (GhcpMusicBridge.hasEndpoint(ctx, pkg) && hasMusicNameHint(pm, pkg, ai)) {
                        result.add(pkg)
                    }
                }

                result.filterNot { pkg ->
                    isIgnoredPackageName(pkg) || isContentCardVideoApp(pkg)
                }.toSet()
            }.getOrDefault(emptySet())

            mainHandler.post {
                if (standbyPackages != discovered) {
                    standbyPackages = discovered
                    val focused = preferredFocusPkg
                    standbyPackage = if (focused != null && focused in discovered && focused !in activePackages) {
                        focused
                    } else null
                }
            }
        }
    }

    private fun cancelStandbyLaunch() {
        standbyFallbackRunnable?.let { mainHandler.removeCallbacks(it) }
        standbyFallbackRunnable = null
        standbyPollRunnable?.let { mainHandler.removeCallbacks(it) }
        standbyPollRunnable = null
        postLaunchPlayRunnable?.let { mainHandler.removeCallbacks(it) }
        postLaunchPlayRunnable = null
        runCatching { activeMediaBrowser?.disconnect() }
        activeMediaBrowser = null
        standbyLaunchingPkg = null
    }

    /**
     * 3-tier launch & play for an unlaunched music app from the standby stage:
     * - Tier 1: GHCP 1 background bind + "start" (stays on Home if playback starts within 2.5s).
     * - Tier 2: Static ACTION_MEDIA_BUTTON receiver or MediaBrowserService play() (stays on Home if playback starts within 2s).
     * - Tier 3: Launch the music app's Activity and stay in the app (optionally sends play() if a paused session appears).
     */
    private fun launchStandbyPlay(pkg: String) {
        val ctx = appContext ?: return
        if (standbyLaunchingPkg == pkg) return
        cancelStandbyLaunch()
        Log.i(TAG, "launchStandbyPlay -> pkg=$pkg")

        // Tier 1: GHCP 1 background start
        if (GhcpMusicBridge.hasEndpoint(ctx, pkg)) {
            standbyLaunchingPkg = pkg
            val bound = GhcpMusicBridge.launchAndPlay(ctx, pkg)
            if (bound) {
                val fallback = Runnable {
                    if (standbyLaunchingPkg == pkg && pkg !in activePackages) {
                        Log.i(TAG, "GHCP standby launch timed out for $pkg, falling back to Activity launch")
                        cancelStandbyLaunch()
                        launchMusicAppActivity(ctx, pkg)
                    }
                }
                standbyFallbackRunnable = fallback
                mainHandler.postDelayed(fallback, 2_500L)
                return
            }
        }

        // Tier 2: Standard background wake (MediaBrowserService / static MEDIA_BUTTON)
        standbyLaunchingPkg = pkg
        ioExecutor.execute {
            val pm = ctx.packageManager
            val mediaBtnReceivers = runCatching {
                pm.queryBroadcastReceivers(Intent(Intent.ACTION_MEDIA_BUTTON).setPackage(pkg), 0)
            }.getOrDefault(emptyList())
            val browserServices = runCatching {
                pm.queryIntentServices(Intent(ACTION_MEDIA_BROWSER).setPackage(pkg), 0)
            }.getOrDefault(emptyList())

            val hasMediaBtn = mediaBtnReceivers.isNotEmpty()
            val browserComp = browserServices.firstOrNull()?.serviceInfo?.let {
                ComponentName(it.packageName, it.name)
            }

            if (!hasMediaBtn && browserComp == null) {
                mainHandler.post {
                    if (standbyLaunchingPkg == pkg) {
                        cancelStandbyLaunch()
                        launchMusicAppActivity(ctx, pkg)
                    }
                }
                return@execute
            }

            if (hasMediaBtn) {
                val ri = mediaBtnReceivers.first()
                val comp = ComponentName(ri.activityInfo.packageName, ri.activityInfo.name)
                val now = SystemClock.uptimeMillis()
                runCatching {
                    val down = Intent(Intent.ACTION_MEDIA_BUTTON).apply {
                        component = comp
                        putExtra(Intent.EXTRA_KEY_EVENT, KeyEvent(now, now, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_PLAY, 0))
                    }
                    val up = Intent(Intent.ACTION_MEDIA_BUTTON).apply {
                        component = comp
                        putExtra(Intent.EXTRA_KEY_EVENT, KeyEvent(now, now, KeyEvent.ACTION_UP, KeyEvent.KEYCODE_MEDIA_PLAY, 0))
                    }
                    ctx.sendBroadcast(down)
                    ctx.sendBroadcast(up)
                    Log.i(TAG, "sent targeted ACTION_MEDIA_BUTTON(PLAY) to ${comp.flattenToShortString()}")
                }
            }

            mainHandler.post {
                if (standbyLaunchingPkg != pkg) return@post
                if (browserComp != null) {
                    connectMediaBrowserAndPlay(ctx, pkg, browserComp)
                }
                scheduleStandbyWakePoll(ctx, pkg, deadlineMs = SystemClock.elapsedRealtime() + 2_000L)
            }
        }
    }

    private fun connectMediaBrowserAndPlay(ctx: Context, pkg: String, serviceComp: ComponentName) {
        runCatching { activeMediaBrowser?.disconnect() }
        var browser: MediaBrowser? = null
        val cb = object : MediaBrowser.ConnectionCallback() {
            override fun onConnected() {
                val b = browser ?: return
                runCatching {
                    val ctrl = MediaController(ctx, b.sessionToken)
                    ctrl.transportControls.play()
                    Log.i(TAG, "MediaBrowser connected & play() dispatched for $pkg")
                }
                mainHandler.postDelayed({
                    runCatching { b.disconnect() }
                    if (activeMediaBrowser === b) activeMediaBrowser = null
                }, 800L)
            }

            override fun onConnectionFailed() {
                if (activeMediaBrowser === browser) activeMediaBrowser = null
            }
        }
        browser = runCatching { MediaBrowser(ctx, serviceComp, cb, null) }.getOrNull()
        activeMediaBrowser = browser
        runCatching { browser?.connect() }
    }

    private fun scheduleStandbyWakePoll(ctx: Context, pkg: String, deadlineMs: Long) {
        val poll = object : Runnable {
            override fun run() {
                if (standbyLaunchingPkg != pkg) return
                val comp = resolveListenerComponent(ctx)
                val controllers = comp?.let { c -> runCatching { mediaSessionManager?.getActiveSessions(c) }.getOrNull() }.orEmpty()
                val match = controllers.firstOrNull { it.packageName == pkg }
                if (match != null && isPlayingState(match.playbackState)) {
                    Log.i(TAG, "background wake succeeded for $pkg")
                    confirmedBackgroundPkgs.add(pkg)
                    cancelStandbyLaunch()
                    refreshSessions()
                    return
                }
                if (match != null && isPausedState(match.playbackState)) {
                    runCatching { match.transportControls?.play() }
                }
                if (SystemClock.elapsedRealtime() < deadlineMs) {
                    mainHandler.postDelayed(this, 300L)
                } else {
                    Log.i(TAG, "background wake timed out for $pkg, falling back to Activity launch")
                    cancelStandbyLaunch()
                    launchMusicAppActivity(ctx, pkg)
                }
            }
        }
        standbyPollRunnable = poll
        mainHandler.postDelayed(poll, 350L)
    }

    /** Tier 3 fallback: launch the music app Activity and stay in the app. */
    private fun launchMusicAppActivity(ctx: Context, pkg: String) {
        val pm = ctx.packageManager
        val launchIntent = pm.getLeanbackLaunchIntentForPackage(pkg)
            ?: pm.getLaunchIntentForPackage(pkg)
        if (launchIntent == null) {
            Log.w(TAG, "no launch intent for $pkg")
            return
        }
        launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        val ok = runCatching {
            ctx.startActivity(launchIntent)
            true
        }.onFailure { e ->
            Log.w(TAG, "startActivity failed for $pkg: ${e.message}")
        }.getOrDefault(false)
        if (!ok) return

        // Gently trigger play() if the app registers a paused MediaSession shortly after opening
        // (stays inside the launched music app, never forces back to Home).
        val deadline = SystemClock.elapsedRealtime() + 5_000L
        val watcher = object : Runnable {
            override fun run() {
                val comp = resolveListenerComponent(ctx) ?: return
                val controllers = runCatching { mediaSessionManager?.getActiveSessions(comp) }.getOrNull().orEmpty()
                val match = controllers.firstOrNull { it.packageName == pkg }
                if (match != null) {
                    if (!isPlayingState(match.playbackState)) {
                        Log.i(TAG, "post-launch play() -> pkg=$pkg")
                        if (isMedia3Session(match)) {
                            dispatchMediaKey(match, KeyEvent.KEYCODE_MEDIA_PLAY)
                        } else {
                            runCatching { match.transportControls?.play() }
                        }
                    }
                    postLaunchPlayRunnable = null
                    return
                }
                if (SystemClock.elapsedRealtime() < deadline) {
                    mainHandler.postDelayed(this, 500L)
                } else {
                    postLaunchPlayRunnable = null
                }
            }
        }
        postLaunchPlayRunnable?.let { mainHandler.removeCallbacks(it) }
        postLaunchPlayRunnable = watcher
        mainHandler.postDelayed(watcher, 800L)
    }

    /** Called by NotificationListenerService when any app posts a notification (captures status-bar lyrics & media largeIcon). */
    fun onNotificationPosted(sbn: StatusBarNotification?) {
        val n = sbn?.notification ?: return
        val pkg = sbn.packageName ?: return
        val isMusicChannel = n.extras?.containsKey("android.mediaSession") == true ||
            pkg == activePackage ||
            pkg in activePackages ||
            (n.flags and android.app.Notification.FLAG_ONGOING_EVENT) != 0
        if (!isMusicChannel) return

        // 1) Capture Notification largeIcon as fallback player artwork, strictly bound to EXTRA_TITLE.
        // Skip entirely when artwork for this exact track is already cached, and decode/blur off the
        // main thread so rapid seek/playback notification updates never allocate Bitmaps or stall UI.
        val ctx = appContext
        if (ctx != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            val notifTitle = n.extras?.getCharSequence(android.app.Notification.EXTRA_TITLE)?.toString()?.trim().orEmpty()
            val curSnap = nowPlaying
            val alreadyHasArtForTrack =
                (curSnap != null && curSnap.packageName == pkg && curSnap.title.equals(notifTitle, ignoreCase = true) && curSnap.artwork != null) ||
                    (notifArtworkByPkg[pkg]?.let { it.title.equals(notifTitle, ignoreCase = true) && !it.bitmap.isRecycled } == true)
            if (!alreadyHasArtForTrack && notifTitle.isNotBlank()) {
                val largeIcon = n.getLargeIcon()
                if (largeIcon != null) {
                    ioExecutor.execute {
                        runCatching {
                            val bmp = (largeIcon.loadDrawable(ctx) as? BitmapDrawable)?.bitmap
                            if (bmp != null && !bmp.isRecycled && bmp.width >= 64) {
                                notifArtworkByPkg[pkg] = NotifArt(notifTitle, bmp)
                                val pal = extractPalette(bmp)
                                val frost = buildFrostedPaletteBitmap(pal)
                                mainHandler.post {
                                    val cur = nowPlaying
                                    if (cur != null && cur.packageName == pkg &&
                                        cur.title.equals(notifTitle, ignoreCase = true) &&
                                        cur.artwork == null
                                    ) {
                                        cachedArtwork = bmp
                                        cachedPalette = pal
                                        frostedBackdrop = frost
                                        nowPlaying = cur.copy(artwork = bmp, palette = pal)
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }

        // 2) Standard Android status-bar lyrics (NetEase / QQMusic / Kugou / Salt / LX Music / myMusic)
        // Never let notification tickerText override native MediaSession/GHCP lyrics already provided by the player.
        val ticker = n.tickerText?.toString()?.trim()
        if (!ticker.isNullOrBlank() && ticker.length in 2..120) {
            liveLyricsByPkg[pkg] = ticker to SystemClock.elapsedRealtime()
            mainHandler.post {
                val cur = nowPlaying
                if (cur != null && cur.packageName == pkg && !cachedLyricsFromSession && cur.lyrics.isEmpty() && cur.liveLyricLine != ticker) {
                    nowPlaying = cur.copy(liveLyricLine = ticker)
                }
            }
        }
    }

    private fun listenerCandidates(context: Context): List<ComponentName> = buildList {
        add(ComponentName(context, RevivalListener::class.java))
        val voiceCls = "com.acplus.tv.voice.VoiceNotificationListener"
        if (runCatching { Class.forName(voiceCls, false, context.classLoader) }.isSuccess) {
            add(ComponentName(context.packageName, voiceCls))
        }
    }

    fun hasSessionAccess(context: Context): Boolean {
        val msm = mediaSessionManager
            ?: (context.applicationContext.getSystemService(Context.MEDIA_SESSION_SERVICE) as? MediaSessionManager)
            ?: return false
        return listenerCandidates(context).any { comp ->
            runCatching {
                msm.getActiveSessions(comp)
                true
            }.getOrDefault(false)
        }
    }

    private fun resolveListenerComponent(ctx: Context): ComponentName? {
        val msm = mediaSessionManager ?: return null
        for (comp in listenerCandidates(ctx)) {
            val ok = runCatching {
                msm.getActiveSessions(comp)
                true
            }.getOrDefault(false)
            if (ok) return comp
        }
        return null
    }

    private fun registerSessionListener() {
        val ctx = appContext ?: return
        val msm = mediaSessionManager ?: return
        if (sessionListenerRegistered) return
        val comp = resolveListenerComponent(ctx) ?: return
        runCatching {
            msm.addOnActiveSessionsChangedListener(sessionsChangedListener, comp, mainHandler)
            sessionListenerRegistered = true
        }
    }

    fun refreshSessions() {
        val ctx = appContext ?: return
        val msm = mediaSessionManager ?: return
        if (!sessionListenerRegistered) registerSessionListener()
        val comp = resolveListenerComponent(ctx) ?: return
        val controllers = runCatching { msm.getActiveSessions(comp) }.getOrNull() ?: return
        handleSessionsChanged(controllers)
    }

    private fun isIgnoredSystemSession(ctrl: MediaController): Boolean {
        val pkg = ctrl.packageName ?: return true
        if (pkg == appContext?.packageName) return true
        // Ignore TV tuner / HDMI input / system dummy sessions (e.g. com.sony.dtv.tvx "PC HDMI 4")
        if (pkg.startsWith("com.sony.dtv.") || pkg.contains(".tvinput") || pkg == "com.android.tv") return true
        return false
    }

    private fun isMusicSession(ctrl: MediaController): Boolean {
        val ct = ctrl.playbackInfo?.audioAttributes?.contentType
        if (ct == android.media.AudioAttributes.CONTENT_TYPE_MUSIC) return true
        val meta = ctrl.metadata ?: return false
        val dur = meta.getLong(MediaMetadata.METADATA_KEY_DURATION)
        val artist = meta.getString(MediaMetadata.METADATA_KEY_ARTIST)
            ?: meta.getString(MediaMetadata.METADATA_KEY_ALBUM_ARTIST)
        return dur > 0L || !artist.isNullOrBlank()
    }

    private fun handleSessionsChanged(controllers: List<MediaController>) {
        val filtered = controllers.filterNot { isIgnoredSystemSession(it) }
        val livePkgs = filtered.mapNotNull { it.packageName }.toSet()
        confirmedBackgroundPkgs.retainAll(livePkgs)
        lyricCapableTokens.retainAll(filtered.mapTo(HashSet()) { it.sessionToken })

        val now = SystemClock.elapsedRealtime()
        val elapsedSinceResume = now - homeResumedAt
        val settled = homeResumed && elapsedSinceResume >= HOME_SETTLE_MS
        if (settled) {
            for (c in filtered) {
                val pkg = c.packageName ?: continue
                if (isPlayingState(c.playbackState)) {
                    confirmedBackgroundPkgs.add(pkg)
                    if (isMusicSession(c)) rememberMusicPackage(pkg)
                    if (standbyLaunchingPkg == pkg) cancelStandbyLaunch()
                }
            }
        } else if (homeResumed) {
            val hasUnconfirmedPlaying = filtered.any { c ->
                val pkg = c.packageName
                pkg != null && pkg !in confirmedBackgroundPkgs && isPlayingState(c.playbackState)
            }
            if (hasUnconfirmedPlaying) {
                val waitMs = (HOME_SETTLE_MS - elapsedSinceResume + 30L).coerceAtLeast(50L)
                mainHandler.removeCallbacks(settleRefreshRunnable)
                mainHandler.postDelayed(settleRefreshRunnable, waitMs)
            }
        }

        val eligible = filtered.filter { it.packageName in confirmedBackgroundPkgs }
        val byPkg = LinkedHashMap<String, MediaController>()
        for (c in eligible) {
            val pkg = c.packageName ?: continue
            // Keep the first (highest-priority) controller per package
            if (pkg !in byPkg) byPkg[pkg] = c
        }
        controllersByPkg = byPkg
        val rawGhcp = GhcpMusicBridge.currentState
        val ghcp = rawGhcp?.takeIf {
            it.isActiveTrack ||
                ((hasHadGhcpTrackForPkg(it.packageName) || (activeController == null && activePackage == it.packageName)) &&
                    GhcpMusicBridge.isServiceAliveFor(it.packageName))
        }
        activePackages = buildSet {
            addAll(byPkg.keys)
            if (ghcp != null) add(ghcp.packageName)
        }
        val focused = preferredFocusPkg
        standbyPackage = if (focused != null && focused in standbyPackages && focused !in activePackages) focused else null

        // Strict 3-tier priority:
        // Tier 1 (highest): Standard Android MediaSession (focused Dock app first, then any eligible session).
        // Tier 2 (fallback): GHCP 1 (GenTV protocol) only when Android MediaSession has nothing for that app.
        val focusedMediaSession = preferredFocusPkg?.let { byPkg[it] }
        if (focusedMediaSession != null) {
            bindController(focusedMediaSession)
            return
        }
        if (ghcp != null && preferredFocusPkg == ghcp.packageName && ghcp.packageName !in byPkg) {
            applyGhcpState(ghcp)
            return
        }

        val chosen = eligible.firstOrNull { isPlayingState(it.playbackState) && isMusicSession(it) && hasTrackTitle(it.metadata) }
            ?: eligible.firstOrNull { isPlayingState(it.playbackState) && hasTrackTitle(it.metadata) }
            ?: eligible.firstOrNull { isPlayingState(it.playbackState) && isMusicSession(it) }
            ?: eligible.firstOrNull { isPausedState(it.playbackState) && isMusicSession(it) && hasTrackTitle(it.metadata) }
            ?: eligible.firstOrNull { isPausedState(it.playbackState) && hasTrackTitle(it.metadata) }

        if (chosen != null) {
            bindController(chosen)
            return
        }
        if (ghcp != null) {
            applyGhcpState(ghcp)
            return
        }
        bindController(null)
    }

    private var lastGhcpImageUri: String? = null
    private val ghcpSeenTrackPkgs = HashSet<String>()
    private val ghcpAccLines = ArrayList<String>()

    private fun hasHadGhcpTrackForPkg(pkg: String): Boolean = pkg in ghcpSeenTrackPkgs
    private var ghcpStitchedLyrics: List<LyricLine> = emptyList()
    private var ghcpActiveIdx: Int = -1
    private var ghcpEpoch: Long = 0L

    private fun resetGhcpLyricStitcher() {
        ghcpAccLines.clear()
        ghcpStitchedLyrics = emptyList()
        ghcpActiveIdx = -1
    }

    private fun onGhcpMusicState(gs: GhcpMusicBridge.GhcpState?) {
        // Keep the Music Stage mounted during brief track-switch/seek "loading" frames even if title is temporarily blank
        if (gs != null && gs.isLoading && gs.title.isBlank() && activePackage == gs.packageName && activeController == null) {
            return
        }
        // If a track fails to play (e.g. VIP/network error) while the user is already on the Music Stage,
        // the GHCP player may briefly emit status="idle"/"error" with or without title. Keep the stage
        // mounted (just like MediaSession STATE_STOPPED) so the screen never flashes and focus stays on Next/Prev!
        if (gs == null) {
            ghcpSeenTrackPkgs.clear()
        } else if (gs.isActiveTrack) {
            ghcpSeenTrackPkgs.add(gs.packageName)
            rememberMusicPackage(gs.packageName)
            if (standbyLaunchingPkg == gs.packageName) cancelStandbyLaunch()
        }
        val stageAlreadyMountedForPkg = gs != null && activePackage == gs.packageName && activeController == null
        val serviceAliveForPkg = gs != null && GhcpMusicBridge.isServiceAliveFor(gs.packageName) &&
            (stageAlreadyMountedForPkg || hasHadGhcpTrackForPkg(gs.packageName))
        val activeGhcp = gs?.takeIf {
            it.isActiveTrack || ((stageAlreadyMountedForPkg || serviceAliveForPkg) && it.packageName !in controllersByPkg)
        }
        activePackages = buildSet {
            addAll(controllersByPkg.keys)
            if (activeGhcp != null) add(activeGhcp.packageName)
        }
        val focused = preferredFocusPkg
        standbyPackage = if (focused != null && focused in standbyPackages && focused !in activePackages) focused else null
        if (activeGhcp == null) {
            resetGhcpLyricStitcher()
            if (activeController == null && activePackage != null && activePackage !in controllersByPkg) {
                activePackage = null
                hasDuration = false
                frostedBackdrop = null
                nowPlaying = null
                lastGhcpImageUri = null
            }
            return
        }
        // Tier 1 (Android MediaSession) ALWAYS wins if this package already publishes a MediaSession
        if (activeGhcp.packageName in controllersByPkg) return
        if (activeController == null || preferredFocusPkg == activeGhcp.packageName || activePackage == activeGhcp.packageName) {
            applyGhcpState(activeGhcp)
        }
    }

    private fun applyGhcpState(gs: GhcpMusicBridge.GhcpState) {
        if (activeController != null) detachController()
        val pkg = gs.packageName
        val prevState = nowPlaying?.takeIf { it.packageName == pkg }
        val effectiveTitle = gs.title.ifBlank { prevState?.title.orEmpty() }
        val effectiveArtist = gs.artist.ifBlank { prevState?.artist.orEmpty() }
        val rawDurMs = gs.durationSec * 1000L
        // Preserve duration during brief "loading"/error transitions so the focusable seek bar never unmounts and drops focus
        val durMs = if (rawDurMs > 0L) rawDurMs else if (gs.isLoading || !gs.isActiveTrack) (prevState?.durationMs ?: 0L) else 0L
        val posMs = gs.positionSec * 1000L
        val trackKey = "$pkg|$effectiveTitle|$effectiveArtist"
        val trackChanged = (trackKey != fetchedTrackKey)
        val isSeekInFlight = !trackChanged && pendingSeekTargetMs >= 0L &&
            pendingSeekTrackKey == trackKey && SystemClock.elapsedRealtime() < pendingSeekUntilMs
        val effectivePlaying = if (gs.isLoading || isSeekInFlight) (prevState?.isPlaying ?: true) else gs.isPlaying
        if (trackChanged) {
            clearPendingSeek()
            resetGhcpLyricStitcher()
            fetchedTrackKey = trackKey
            cachedArtwork = null
            cachedPalette = AlbumPalette()
            cachedLyrics = emptyList()
            cachedInstrumental = false
            cachedLyricsLoading = false
            cachedLyricsFromSession = false
            lastGhcpImageUri = null
        }

        // Pure event-based gating: only accept GHCP lyrics when the playback state event
        // confirms a loaded, playable track (playing/paused with valid duration & activeLine).
        // During loading/idle/failed-track events (duration == 0 or activeLine < 0), never
        // attach lyrics from the transition frame.
        val trackPlayable = (gs.isPlaying || gs.status == "paused") && gs.durationSec > 0
        val nonBlankLines = gs.lines.map { it.trim() }.filter { it.isNotEmpty() }
        val isPlaceholderOnly = nonBlankLines.isNotEmpty() && nonBlankLines.all { LyricsRepository.isNoLyricsPlaceholder(it) }
        val isInstrumentalHint = isPlaceholderOnly && nonBlankLines.any { LyricsRepository.isInstrumentalPlaceholder(it) }
        val hasAppLyrics = trackPlayable && gs.activeLine >= 0 && nonBlankLines.isNotEmpty() && !isPlaceholderOnly
        if (hasAppLyrics || isPlaceholderOnly) {
            ghcpLyricCapablePkgs.add(pkg)
        }
        val ghcpProvidesLyrics = pkg in ghcpLyricCapablePkgs
        if (trackChanged) {
            cachedLyricsLoading = !hasAppLyrics && !isPlaceholderOnly && !ghcpProvidesLyrics && trackPlayable && gs.isPlaying
            cachedLyricsFromSession = hasAppLyrics || isPlaceholderOnly || ghcpProvidesLyrics
        }

        // Strict priority rule: app-provided lyrics ALWAYS win.
        // If the GHCP player provides its own lyrics (even a 5-line rolling window), render them
        // directly and NEVER run third-party online matching. Only fall back to online matching
        // if the app provides no lyrics at all.
        if (hasAppLyrics) {
            cachedLyricsFromSession = true
            cachedLyrics = emptyList()
            cachedInstrumental = false
            cachedLyricsLoading = false
        } else if (isPlaceholderOnly) {
            resetGhcpLyricStitcher()
            cachedLyricsFromSession = true
            cachedLyrics = emptyList()
            cachedInstrumental = isInstrumentalHint
            cachedLyricsLoading = false
        }

        val effectiveLyrics: List<LyricLine>
        val effectiveForcedIdx: Int
        if (hasAppLyrics) {
            stitchGhcpWindowLyrics(gs.lines, gs.activeLine)
            effectiveLyrics = ghcpStitchedLyrics
            effectiveForcedIdx = ghcpActiveIdx
        } else if (gs.isLoading && !trackChanged && ghcpStitchedLyrics.isNotEmpty()) {
            // Same track buffering a seek: keep existing lyrics mounted so the stage never morphs/twitches
            effectiveLyrics = ghcpStitchedLyrics
            effectiveForcedIdx = ghcpActiveIdx
        } else if (!trackPlayable) {
            // Track is loading / failed / idle (no valid loaded playback): clear lyrics while keeping stage mounted
            resetGhcpLyricStitcher()
            cachedLyrics = emptyList()
            cachedLyricsLoading = false
            effectiveLyrics = emptyList()
            effectiveForcedIdx = -1
        } else if (cachedLyricsFromSession && ghcpStitchedLyrics.isNotEmpty() && !trackChanged) {
            effectiveLyrics = ghcpStitchedLyrics
            effectiveForcedIdx = ghcpActiveIdx
        } else if (!cachedLyricsFromSession) {
            effectiveLyrics = cachedLyrics
            effectiveForcedIdx = -1
        } else {
            effectiveLyrics = emptyList()
            effectiveForcedIdx = -1
        }
        val (guardedPosMs, guardedUpdateMs) = resolveSeekGuardedPosition(
            trackKey = trackKey,
            reportedPosMs = posMs,
            reportedUpdateMs = SystemClock.elapsedRealtime(),
        )
        activePackage = pkg
        hasDuration = durMs > 0L
        nowPlaying = NowPlayingState(
            packageName = pkg,
            title = effectiveTitle,
            artist = effectiveArtist,
            album = "",
            durationMs = durMs,
            isPlaying = effectivePlaying,
            positionMs = guardedPosMs,
            positionUpdateRealtimeMs = guardedUpdateMs,
            playbackSpeed = if (gs.isPlaying) 1f else 0f,
            artwork = cachedArtwork,
            palette = cachedPalette,
            lyrics = effectiveLyrics,
            forcedLyricIndex = effectiveForcedIdx,
            isInstrumental = cachedInstrumental,
            liveLyricLine = null,
            lyricsLoading = cachedLyricsLoading && effectiveLyrics.isEmpty(),
            trackKey = trackKey,
        )

        val imgUri = gs.imageUri
        if (!imgUri.isNullOrBlank() && imgUri != lastGhcpImageUri) {
            lastGhcpImageUri = imgUri
            val ctx = appContext
            if (ctx != null) {
                ioExecutor.execute {
                    val bmp = runCatching {
                        ctx.contentResolver.openInputStream(Uri.parse(imgUri))?.use { ins ->
                            BitmapFactory.decodeStream(ins)
                        }
                    }.getOrNull()
                    if (bmp != null) {
                        val pal = extractPalette(bmp)
                        val frosted = buildFrostedPaletteBitmap(pal)
                        mainHandler.post {
                            if (fetchedTrackKey == trackKey) {
                                cachedArtwork = bmp
                                cachedPalette = pal
                                frostedBackdrop = frosted
                                nowPlaying = nowPlaying?.copy(artwork = bmp, palette = pal)
                            }
                        }
                    }
                }
            }
        }

        if (trackChanged && !hasAppLyrics && !ghcpProvidesLyrics && trackPlayable && gs.isPlaying) {
            val ctx = appContext
            if (ctx != null) {
                ioExecutor.execute {
                    val res = runCatching {
                        LyricsRepository.fetchSync(
                            context = ctx,
                            title = gs.title,
                            artist = gs.artist,
                            durationMs = durMs,
                            needCover = false,
                        )
                    }.getOrNull()
                    mainHandler.post {
                        if (fetchedTrackKey == trackKey && !cachedLyricsFromSession) {
                            cachedLyricsLoading = false
                            if (res != null && res.lines.isNotEmpty()) {
                                cachedLyrics = res.lines
                                cachedInstrumental = res.isInstrumental
                                nowPlaying = nowPlaying?.copy(
                                    lyrics = res.lines,
                                    isInstrumental = res.isInstrumental,
                                    liveLyricLine = null,
                                    lyricsLoading = false,
                                )
                            } else {
                                nowPlaying = nowPlaying?.copy(lyricsLoading = false)
                            }
                        }
                    }
                }
            }
        }
    }

    /**
     * Incrementally stitches GHCP 1's sliding 5-line lyric window into a monotonic, stable
     * [LyricLine] list for the current track so [SyncedLyricsStage] never removes top items,
     * never churns LazyColumn keys on 1s progress ticks, and spring-scrolls smoothly line by line.
     */
    private fun stitchGhcpWindowLyrics(lines: List<String>, activeLine: Int) {
        val window = ArrayList<String>(lines.size)
        var activeOffset = -1
        for (i in lines.indices) {
            val text = lines[i].trim()
            if (text.isEmpty()) continue
            if (i == activeLine) activeOffset = window.size
            window.add(text)
        }
        if (window.isEmpty()) return
        if (activeOffset < 0) activeOffset = 0

        if (ghcpAccLines.isEmpty()) {
            ghcpEpoch++
            ghcpAccLines.addAll(window)
            val base = ghcpEpoch * 1_000_000L
            ghcpStitchedLyrics = window.mapIndexed { idx, txt ->
                LyricLine(timeMs = base + idx * 1_000L, text = txt)
            }
            ghcpActiveIdx = activeOffset
            return
        }

        // Find the alignment start index closest to where the current window should sit.
        val expectedStart = (ghcpActiveIdx - activeOffset).coerceAtLeast(0)
        val minOverlap = min(2, window.size)
        var bestStart = -1
        var bestDist = Int.MAX_VALUE
        for (s in 0 until ghcpAccLines.size) {
            val overlap = min(window.size, ghcpAccLines.size - s)
            if (overlap < minOverlap) continue
            var matches = true
            for (k in 0 until overlap) {
                if (ghcpAccLines[s + k] != window[k]) {
                    matches = false
                    break
                }
            }
            if (matches) {
                val dist = kotlin.math.abs(s - expectedStart)
                if (dist < bestDist) {
                    bestDist = dist
                    bestStart = s
                }
            }
        }

        if (bestStart >= 0) {
            val prevSize = ghcpAccLines.size
            val neededEnd = bestStart + window.size
            if (neededEnd > prevSize) {
                val base = ghcpEpoch * 1_000_000L
                val appended = ArrayList<LyricLine>(neededEnd)
                appended.addAll(ghcpStitchedLyrics)
                for (k in (prevSize - bestStart) until window.size) {
                    val idx = ghcpAccLines.size
                    val txt = window[k]
                    ghcpAccLines.add(txt)
                    appended.add(LyricLine(timeMs = base + idx * 1_000L, text = txt))
                }
                ghcpStitchedLyrics = appended
            }
            ghcpActiveIdx = (bestStart + activeOffset).coerceIn(0, ghcpAccLines.lastIndex)
        } else {
            // Seeked to an unseen part of the track: start a fresh monotonic epoch.
            ghcpEpoch++
            ghcpAccLines.clear()
            ghcpAccLines.addAll(window)
            val base = ghcpEpoch * 1_000_000L
            ghcpStitchedLyrics = window.mapIndexed { idx, txt ->
                LyricLine(timeMs = base + idx * 1_000L, text = txt)
            }
            ghcpActiveIdx = activeOffset
        }
    }

    private fun bindController(chosen: MediaController?) {
        resetGhcpLyricStitcher()
        if (chosen == null) {
            detachController()
            activePackage = null
            hasDuration = false
            frostedBackdrop = null
            nowPlaying = null
            return
        }

        if (activeController?.sessionToken != chosen.sessionToken) {
            detachController()
            activeController = chosen
            runCatching { chosen.registerCallback(controllerCallback, mainHandler) }
            cachedMetadata = runCatching { chosen.metadata }.getOrNull()
            cachedPlaybackState = runCatching { chosen.playbackState }.getOrNull()
            cachedRatingType = runCatching { chosen.ratingType }.getOrDefault(Rating.RATING_NONE)
            val initialExtras = readSessionExtras(chosen)
            if (hasLyricExtraKey(initialExtras)) {
                lyricCapableTokens.add(chosen.sessionToken)
                chosen.packageName?.let { lyricCapablePkgs.add(it) }
            }
            syncFromActiveController()
            if (!cachedLyricsFromSession && hasLyricExtraKey(initialExtras)) {
                applySessionExtras(chosen, initialExtras)
                syncFromActiveController()
            }
            return
        }
        cachedPlaybackState = runCatching { chosen.playbackState }.getOrNull()
        if (cachedMetadata == null) {
            cachedMetadata = runCatching { chosen.metadata }.getOrNull()
        }
        syncFromActiveController()
    }

    private fun detachController() {
        activeController?.let {
            runCatching { it.unregisterCallback(controllerCallback) }
        }
        activeController = null
        cachedMetadata = null
        cachedPlaybackState = null
        cachedRatingType = Rating.RATING_NONE
    }

    private fun readSessionExtras(ctrl: MediaController): android.os.Bundle? {
        val primary = runCatching { ctrl.extras }.getOrNull()
        if (hasLyricExtraKey(primary)) return primary
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP_MR1) {
            val pbExtras = runCatching { ctrl.playbackState?.extras }.getOrNull()
            if (hasLyricExtraKey(pbExtras)) return pbExtras
        }
        return primary
    }

    private fun hasLyricExtraKey(extras: android.os.Bundle?): Boolean = extras != null && (
        extras.containsKey("com.mytv.mymusic.extra.LYRIC_LRC") ||
            extras.containsKey("lyric_lrc") ||
            extras.containsKey("lyrics_lrc")
        )

    private fun applySessionExtras(ctrl: MediaController, extras: android.os.Bundle?) {
        val effectiveExtras = if (hasLyricExtraKey(extras)) extras else readSessionExtras(ctrl)
        if (!hasLyricExtraKey(effectiveExtras)) {
            if (cachedLyricsFromSession) {
                cachedLyrics = emptyList()
                cachedInstrumental = false
                cachedLyricsLoading = false
                cachedLyricsFromSession = false
            }
            return
        }
        lyricCapableTokens.add(ctrl.sessionToken)
        ctrl.packageName?.let { lyricCapablePkgs.add(it) }
        val raw = effectiveExtras!!.getString("com.mytv.mymusic.extra.LYRIC_LRC")
            ?: effectiveExtras.getString("lyric_lrc")
            ?: effectiveExtras.getString("lyrics_lrc")
        if (raw.isNullOrBlank()) {
            cachedLyrics = emptyList()
            cachedInstrumental = false
            cachedLyricsLoading = false
            cachedLyricsFromSession = true
            return
        }
        val trans = effectiveExtras.getString("com.mytv.mymusic.extra.LYRIC_TRANSLATION")
            ?: effectiveExtras.getString("lyric_tlyric")
            ?: effectiveExtras.getString("lyrics_translation")
            ?: ""
        val parsed = LyricsRepository.parseLrc(raw, trans)
        Log.i(TAG, "sessionLyrics applied pkg=${ctrl.packageName} rawLen=${raw.length} lines=${parsed.size}")
        cachedLyrics = parsed
        cachedInstrumental = false
        cachedLyricsLoading = false
        cachedLyricsFromSession = true
    }

    private fun syncFromActiveController() {
        val ctrl = activeController ?: return
        val pb = cachedPlaybackState
        val meta = cachedMetadata
        val pkg = ctrl.packageName

        if (pb != null && (pb.state == PlaybackState.STATE_STOPPED || pb.state == PlaybackState.STATE_NONE)) {
            // Keep the music stage mounted in a clean Empty/Standby state if this session is still active
            activePackage = pkg
            hasDuration = false
            if (frostedBackdrop == null) frostedBackdrop = buildFrostedPaletteBitmap(cachedPalette)
            nowPlaying = NowPlayingState(
                packageName = pkg,
                title = "",
                artist = "",
                album = "",
                durationMs = 0L,
                isPlaying = false,
                positionMs = 0L,
                positionUpdateRealtimeMs = SystemClock.elapsedRealtime(),
                playbackSpeed = 1f,
                artwork = null,
                palette = cachedPalette,
                lyrics = emptyList(),
                isInstrumental = false,
                liveLyricLine = null,
                lyricsLoading = false,
                trackKey = "$pkg|empty",
            )
            return
        }

        val title = meta?.getString(MediaMetadata.METADATA_KEY_TITLE)?.trim().orEmpty()
        val artist = (meta?.getString(MediaMetadata.METADATA_KEY_ARTIST)
            ?: meta?.getString(MediaMetadata.METADATA_KEY_ALBUM_ARTIST)
            ?: meta?.getString(MediaMetadata.METADATA_KEY_DISPLAY_SUBTITLE))?.trim().orEmpty()
        val album = meta?.getString(MediaMetadata.METADATA_KEY_ALBUM)?.trim().orEmpty()
        val duration = meta?.getLong(MediaMetadata.METADATA_KEY_DURATION)?.coerceAtLeast(0L) ?: 0L

        if (title.isBlank()) {
            // Dedicated empty-track state: stay mounted with controls intact while track info is absent
            activePackage = pkg
            hasDuration = false
            if (frostedBackdrop == null) frostedBackdrop = buildFrostedPaletteBitmap(cachedPalette)
            nowPlaying = NowPlayingState(
                packageName = pkg,
                title = "",
                artist = artist,
                album = album,
                durationMs = 0L,
                isPlaying = isPlayingState(pb),
                positionMs = 0L,
                positionUpdateRealtimeMs = SystemClock.elapsedRealtime(),
                playbackSpeed = 1f,
                artwork = null,
                palette = cachedPalette,
                lyrics = emptyList(),
                isInstrumental = false,
                liveLyricLine = null,
                lyricsLoading = false,
                trackKey = "$pkg|empty",
            )
            return
        }

        val isPlaying = isPlayingState(pb)
        val pos = pb?.position?.coerceAtLeast(0L) ?: 0L
        val updateTime = pb?.lastPositionUpdateTime?.takeIf { it > 0L } ?: SystemClock.elapsedRealtime()
        val speed = pb?.playbackSpeed?.takeIf { it > 0f } ?: 1f

        val trackKey = "$pkg|$title|$artist"
        val isNewTrack = trackKey != fetchedTrackKey
        val liveExtras = if (isNewTrack) readSessionExtras(ctrl) else null
        if (hasLyricExtraKey(liveExtras)) {
            lyricCapableTokens.add(ctrl.sessionToken)
            lyricCapablePkgs.add(pkg)
        }
        val playerProvidesLyrics = ctrl.sessionToken in lyricCapableTokens || pkg in lyricCapablePkgs

        // Only decode inline MediaMetadata Bitmap on a new track or when artwork is still missing,
        // avoiding repeated large Bitmap copies on every PlaybackState tick.
        val inlineArt = if (isNewTrack || cachedArtwork == null) {
            val matchedNotifArt = notifArtworkByPkg[pkg]
                ?.takeIf { it.title.equals(title, ignoreCase = true) && !it.bitmap.isRecycled }
                ?.bitmap
            meta?.getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART)
                ?: meta?.getBitmap(MediaMetadata.METADATA_KEY_ART)
                ?: meta?.getBitmap(MediaMetadata.METADATA_KEY_DISPLAY_ICON)
                ?: matchedNotifArt
        } else {
            null
        }
        val artUri = if (isNewTrack) {
            meta?.getString(MediaMetadata.METADATA_KEY_ALBUM_ART_URI)
                ?: meta?.getString(MediaMetadata.METADATA_KEY_ART_URI)
                ?: meta?.getString(MediaMetadata.METADATA_KEY_DISPLAY_ICON_URI)
        } else {
            null
        }

        if (isNewTrack) {
            clearPendingSeek()
            fetchedTrackKey = trackKey
            cachedLyricsFromSession = false

            if (hasLyricExtraKey(liveExtras)) {
                // Player already exposed synced lyrics in session/playback extras before
                // onMetadataChanged arrived — consume them immediately so we never wipe them
                // or trigger online matching.
                applySessionExtras(ctrl, liveExtras)
            } else if (playerProvidesLyrics) {
                // Player exposes its own lyrics interface via onExtrasChanged: do not run
                // third-party online matching; wait cleanly for the player's next extras push.
                cachedLyrics = emptyList()
                cachedInstrumental = false
                cachedLyricsLoading = false
            } else {
                val peeked = LyricsRepository.peek(title, artist)
                cachedLyrics = peeked?.lines ?: emptyList()
                cachedInstrumental = peeked?.isInstrumental ?: false
                cachedLyricsLoading = cachedLyrics.isEmpty() && !cachedInstrumental
            }

            if (inlineArt != null && !inlineArt.isRecycled) {
                cachedArtwork = inlineArt
                cachedPalette = extractPalette(inlineArt)
                frostedBackdrop = buildFrostedPaletteBitmap(cachedPalette)
            } else {
                // Keep previous palette briefly until async cover loads to avoid harsh dark flash
                cachedArtwork = null
            }

            // Clear stale live lyric from previous song
            liveLyricsByPkg.remove(pkg)

            fetchTrackAssetsAsync(
                trackKey = trackKey,
                title = title,
                artist = artist,
                durationMs = duration,
                needArtwork = cachedArtwork == null,
                needLyrics = !playerProvidesLyrics,
                artUri = artUri,
            )
        } else if (cachedArtwork == null && inlineArt != null && !inlineArt.isRecycled) {
            cachedArtwork = inlineArt
            cachedPalette = extractPalette(inlineArt)
            frostedBackdrop = buildFrostedPaletteBitmap(cachedPalette)
        }

        if (frostedBackdrop == null) {
            frostedBackdrop = buildFrostedPaletteBitmap(cachedPalette)
        }

        val freshLiveLyric = if (cachedLyricsFromSession || playerProvidesLyrics) {
            null
        } else {
            liveLyricsByPkg[pkg]?.takeIf { (_, atMs) ->
                SystemClock.elapsedRealtime() - atMs < 20_000L
            }?.first
        }

        val ratingType = cachedRatingType
        val actions = pb?.actions ?: 0L
        val supportsFavorite = (actions and PlaybackState.ACTION_SET_RATING) != 0L &&
            (ratingType == Rating.RATING_HEART || ratingType == Rating.RATING_THUMB_UP_DOWN)
        val userRating = meta?.getRating(MediaMetadata.METADATA_KEY_USER_RATING)
            ?: meta?.getRating(MediaMetadata.METADATA_KEY_RATING)
        val isFavorited = supportsFavorite && when (ratingType) {
            Rating.RATING_HEART -> userRating?.hasHeart() == true
            Rating.RATING_THUMB_UP_DOWN -> userRating?.isThumbUp == true
            else -> false
        }

        val (guardedPos, guardedUpdate) = resolveSeekGuardedPosition(
            trackKey = trackKey,
            reportedPosMs = pos,
            reportedUpdateMs = updateTime,
        )
        activePackage = pkg
        hasDuration = duration > 0L
        nowPlaying = NowPlayingState(
            packageName = pkg,
            title = title,
            artist = artist,
            album = album,
            durationMs = duration,
            isPlaying = isPlaying,
            positionMs = guardedPos,
            positionUpdateRealtimeMs = guardedUpdate,
            playbackSpeed = speed,
            artwork = cachedArtwork,
            palette = cachedPalette,
            lyrics = cachedLyrics,
            isInstrumental = cachedInstrumental,
            liveLyricLine = freshLiveLyric,
            lyricsLoading = cachedLyricsLoading,
            supportsFavorite = supportsFavorite,
            isFavorited = isFavorited,
            trackKey = trackKey,
        )
    }

    private fun fetchTrackAssetsAsync(
        trackKey: String,
        title: String,
        artist: String,
        durationMs: Long,
        needArtwork: Boolean,
        needLyrics: Boolean,
        artUri: String?,
    ) {
        if (!needArtwork && !needLyrics) return
        val ctx = appContext ?: return
        ioExecutor.execute {
            try {
                // 1) Prefer player-supplied MediaMetadata URI
                var fetchedBmp: Bitmap? = null
                if (needArtwork && !artUri.isNullOrBlank()) {
                    fetchedBmp = loadBitmapFromUri(ctx, artUri)
                    if (fetchedBmp != null) {
                        val pal = extractPalette(fetchedBmp)
                        val frost = buildFrostedPaletteBitmap(pal)
                        mainHandler.post {
                            if (fetchedTrackKey != trackKey) return@post
                            cachedArtwork = fetchedBmp
                            cachedPalette = pal
                            frostedBackdrop = frost
                            nowPlaying = nowPlaying?.copy(artwork = fetchedBmp, palette = pal)
                        }
                    }
                }

                // 2) Parallel strict-scored synced lyrics (+ HD cover fallback only when player sent none)
                val needFallbackCover = needArtwork && fetchedBmp == null
                val result = if (needLyrics || needFallbackCover) {
                    LyricsRepository.fetchSync(
                        context = ctx,
                        title = title,
                        artist = artist,
                        durationMs = durationMs,
                        needCover = needFallbackCover,
                    )
                } else {
                    null
                }
                if (needFallbackCover && !result?.fallbackCoverUrl.isNullOrBlank()) {
                    fetchedBmp = loadBitmapFromUri(ctx, result!!.fallbackCoverUrl!!)
                }
                val finalBmp = fetchedBmp
                val finalPal = finalBmp?.let { extractPalette(it) }
                val finalFrost = finalPal?.let { buildFrostedPaletteBitmap(it) }

                mainHandler.post {
                    if (fetchedTrackKey != trackKey) return@post
                    val activeProvidesLyrics = activeController?.let {
                        it.sessionToken in lyricCapableTokens || it.packageName in lyricCapablePkgs
                    } == true
                    if (needLyrics && !cachedLyricsFromSession && !activeProvidesLyrics && result != null) {
                        cachedLyrics = result.lines
                        cachedInstrumental = result.isInstrumental
                        cachedLyricsLoading = false
                    }
                    if (finalBmp != null && cachedArtwork == null) {
                        cachedArtwork = finalBmp
                        if (finalPal != null) {
                            cachedPalette = finalPal
                            if (finalFrost != null) frostedBackdrop = finalFrost
                        }
                    }
                    nowPlaying = nowPlaying?.copy(
                        artwork = cachedArtwork,
                        palette = cachedPalette,
                        lyrics = cachedLyrics,
                        isInstrumental = cachedInstrumental,
                        lyricsLoading = cachedLyricsLoading,
                    )
                }
            } catch (e: Exception) {
                Log.w(TAG, "fetchTrackAssetsAsync failed: ${e.message}")
                mainHandler.post {
                    if (fetchedTrackKey == trackKey) {
                        cachedLyricsLoading = false
                        nowPlaying = nowPlaying?.copy(lyricsLoading = false)
                    }
                }
            }
        }
    }

    private fun loadBitmapFromUri(ctx: Context, uriStr: String): Bitmap? {
        return runCatching {
            when {
                uriStr.startsWith("http://") || uriStr.startsWith("https://") -> {
                    val conn = (URL(uriStr).openConnection() as HttpURLConnection).apply {
                        connectTimeout = 6_000
                        readTimeout = 8_000
                        setRequestProperty("User-Agent", "Mozilla/5.0")
                    }
                    try {
                        if (conn.responseCode !in 200..299) null
                        else decodeBounded(conn.inputStream.readBytes())
                    } finally {
                        conn.disconnect()
                    }
                }
                uriStr.startsWith("content://") || uriStr.startsWith("file://") -> {
                    ctx.contentResolver.openInputStream(Uri.parse(uriStr))?.use { input ->
                        decodeBounded(input.readBytes())
                    }
                }
                else -> null
            }
        }.getOrNull()
    }

    private fun decodeBounded(bytes: ByteArray, maxDim: Int = 640): Bitmap? {
        if (bytes.isEmpty()) return null
        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
        if (opts.outWidth <= 0 || opts.outHeight <= 0) return null
        var sample = 1
        while (opts.outWidth / (sample * 2) >= maxDim && opts.outHeight / (sample * 2) >= maxDim) {
            sample *= 2
        }
        return BitmapFactory.decodeByteArray(
            bytes, 0, bytes.size,
            BitmapFactory.Options().apply { inSampleSize = sample },
        )
    }

    /**
     * Extracts a faithful Apple Music-style ambient palette from [bitmap]:
     * - Detects monochrome / B&W covers and renders a refined obsidian-silver studio palette
     *   instead of forcing artificial saturation onto gray noise.
     * - Uses 24 fine hue buckets (15 deg) over genuinely chromatic pixels (sat >= 0.18) with
     *   quadratic saturation weighting so a single accent color on a white cover (e.g. white+red)
     *   wins cleanly.
     * - Never invents an unrelated complementary hue: only uses a second hue when it truly
     *   represents >= 20% of the cover's chromatic area; otherwise uses a deeper analogous shade.
     */
    private fun extractPalette(bitmap: Bitmap): AlbumPalette {
        return runCatching {
            val scaled = Bitmap.createScaledBitmap(bitmap, 32, 32, true)
            val pixels = IntArray(32 * 32)
            scaled.getPixels(pixels, 0, 32, 0, 0, 32, 32)
            if (scaled !== bitmap) scaled.recycle()

            val bucketCount = 24
            val bucketWeight = FloatArray(bucketCount)
            val bucketR = FloatArray(bucketCount)
            val bucketG = FloatArray(bucketCount)
            val bucketB = FloatArray(bucketCount)
            val hsv = FloatArray(3)

            var chromaticPixels = 0
            var totalChromaticWeight = 0f
            var avgR = 0f
            var avgG = 0f
            var avgB = 0f

            for (px in pixels) {
                val r = Color.red(px)
                val g = Color.green(px)
                val b = Color.blue(px)
                avgR += r
                avgG += g
                avgB += b

                Color.RGBToHSV(r, g, b, hsv)
                val sat = hsv[1]
                val v = hsv[2]
                // Strictly ignore near-black, pure white, and neutral grays so they never pollute hue buckets
                if (sat < 0.18f || v < 0.10f) continue
                chromaticPixels++
                val weight = sat * sat * (0.35f + 0.65f * v)
                val bucket = ((hsv[0] / (360f / bucketCount)).toInt()).coerceIn(0, bucketCount - 1)
                bucketWeight[bucket] += weight
                bucketR[bucket] += r * weight
                bucketG[bucket] += g * weight
                bucketB[bucket] += b * weight
                totalChromaticWeight += weight
            }

            // 1) Monochrome / B&W / Silver cover (< 6% chromatic pixels) -> timeless obsidian + silver mist
            if (chromaticPixels < pixels.size * 0.06f || totalChromaticWeight < 0.5f) {
                val meanHsv = FloatArray(3)
                Color.RGBToHSV(
                    (avgR / pixels.size).toInt().coerceIn(0, 255),
                    (avgG / pixels.size).toInt().coerceIn(0, 255),
                    (avgB / pixels.size).toInt().coerceIn(0, 255),
                    meanHsv,
                )
                val subtleSat = meanHsv[1].coerceAtMost(0.08f)
                val hue = meanHsv[0]
                return AlbumPalette(
                    primary = Color.HSVToColor(floatArrayOf(hue, subtleSat, 0.34f)),
                    secondary = Color.HSVToColor(floatArrayOf(hue, subtleSat, 0.22f)),
                    accent = Color.HSVToColor(floatArrayOf(hue, subtleSat, 0.86f)),
                    deep = Color.HSVToColor(floatArrayOf(hue, subtleSat, 0.08f)),
                )
            }

            // 2) Dominant chromatic hue bucket (merge immediate +/-1 neighbor for smoother average)
            val sorted = (0 until bucketCount).sortedByDescending { bucketWeight[it] }
            val b0 = sorted[0]

            fun mergedBucketHsv(centerIdx: Int): FloatArray {
                var wSum = 0f
                var rSum = 0f
                var gSum = 0f
                var bSum = 0f
                for (d in -1..1) {
                    val idx = (centerIdx + d + bucketCount) % bucketCount
                    val w = bucketWeight[idx]
                    wSum += w
                    rSum += bucketR[idx]
                    gSum += bucketG[idx]
                    bSum += bucketB[idx]
                }
                val out = FloatArray(3)
                if (wSum > 0f) {
                    Color.RGBToHSV(
                        (rSum / wSum).toInt().coerceIn(0, 255),
                        (gSum / wSum).toInt().coerceIn(0, 255),
                        (bSum / wSum).toInt().coerceIn(0, 255),
                        out,
                    )
                }
                return out
            }

            val pHsv = mergedBucketHsv(b0)

            // Only pick a distinct secondary hue if it genuinely accounts for >= 20% of chromatic weight
            // and is at least 45 degrees away from the dominant hue.
            val b1 = sorted.firstOrNull { idx ->
                val dist = min((idx - b0 + bucketCount) % bucketCount, (b0 - idx + bucketCount) % bucketCount)
                dist >= 3 && bucketWeight[idx] >= totalChromaticWeight * 0.20f
            }

            val sHsv = if (b1 != null) {
                mergedBucketHsv(b1)
            } else {
                // Single-color cover (e.g. White + Red): stay faithfully in the SAME color family (deeper shade)
                floatArrayOf((pHsv[0] + 10f) % 360f, (pHsv[1] * 0.88f).coerceIn(0.25f, 0.85f), pHsv[2])
            }

            val primary = Color.HSVToColor(
                floatArrayOf(
                    pHsv[0],
                    pHsv[1].coerceIn(0.28f, 0.88f),
                    pHsv[2].coerceIn(0.32f, 0.56f),
                ),
            )
            val secondary = Color.HSVToColor(
                floatArrayOf(
                    sHsv[0],
                    sHsv[1].coerceIn(0.24f, 0.82f),
                    sHsv[2].coerceIn(0.20f, 0.44f),
                ),
            )
            val accent = Color.HSVToColor(
                floatArrayOf(
                    pHsv[0],
                    pHsv[1].coerceIn(0.35f, 0.85f),
                    0.90f,
                ),
            )
            val deep = Color.HSVToColor(
                floatArrayOf(
                    pHsv[0],
                    (pHsv[1] * 0.65f).coerceIn(0.15f, 0.55f),
                    0.12f,
                ),
            )
            AlbumPalette(primary = primary, secondary = secondary, accent = accent, deep = deep)
        }.getOrDefault(AlbumPalette())
    }

    /**
     * Renders a 320x180 snapshot of the exact ambient mesh behind the Music Top Shelf
     * and runs it through [Images.frost] — the exact same frosted Liquid Glass pipeline
     * used by static wallpapers and Top Shelf App backgrounds.
     */
    private fun buildFrostedPaletteBitmap(palette: AlbumPalette): ImageBitmap {
        val w = 320
        val h = 180
        val raw = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val c = android.graphics.Canvas(raw)
        val p = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG)

        fun argb(color: Int, alpha: Float): Int {
            val a = (alpha.coerceIn(0f, 1f) * 255f).toInt()
            return (color and 0x00FFFFFF) or (a shl 24)
        }

        // 1) Base canvas matching MusicNowPlayingShelf Layer 1
        c.drawColor(Color.rgb(8, 8, 13))
        p.shader = android.graphics.LinearGradient(
            0f, 0f, 0f, h.toFloat(),
            intArrayOf(argb(palette.deep, 0.88f), Color.rgb(7, 7, 11)),
            null,
            android.graphics.Shader.TileMode.CLAMP,
        )
        c.drawRect(0f, 0f, w.toFloat(), h.toFloat(), p)

        // 2) Same 3 full-screen radial ambient orbs as MusicNowPlayingShelf (covering Hero + Dock)
        p.shader = android.graphics.RadialGradient(
            w * 0.24f, h * 0.34f, w * 0.60f,
            intArrayOf(argb(palette.primary, 0.86f), argb(palette.primary, 0.36f), Color.TRANSPARENT),
            floatArrayOf(0f, 0.5f, 1f),
            android.graphics.Shader.TileMode.CLAMP,
        )
        c.drawRect(0f, 0f, w.toFloat(), h.toFloat(), p)

        p.shader = android.graphics.RadialGradient(
            w * 0.76f, h * 0.66f, w * 0.64f,
            intArrayOf(argb(palette.secondary, 0.82f), argb(palette.secondary, 0.34f), Color.TRANSPARENT),
            floatArrayOf(0f, 0.5f, 1f),
            android.graphics.Shader.TileMode.CLAMP,
        )
        c.drawRect(0f, 0f, w.toFloat(), h.toFloat(), p)

        p.shader = android.graphics.RadialGradient(
            w * 0.46f, h * 0.82f, w * 0.52f,
            intArrayOf(argb(palette.primary, 0.52f), argb(palette.accent, 0.18f), Color.TRANSPARENT),
            floatArrayOf(0f, 0.5f, 1f),
            android.graphics.Shader.TileMode.CLAMP,
        )
        c.drawRect(0f, 0f, w.toFloat(), h.toFloat(), p)

        // 3) Subtle full-screen depth vignette (no dark cutoff over Dock)
        p.shader = android.graphics.LinearGradient(
            0f, 0f, 0f, h.toFloat(),
            intArrayOf(
                argb(Color.BLACK, 0.10f),
                argb(Color.BLACK, 0.04f),
                argb(Color.rgb(6, 6, 10), 0.18f),
                argb(Color.rgb(6, 6, 10), 0.28f),
            ),
            floatArrayOf(0f, 0.50f, 0.82f, 1f),
            android.graphics.Shader.TileMode.CLAMP,
        )
        c.drawRect(0f, 0f, w.toFloat(), h.toFloat(), p)

        val frosted = Images.frost(raw)
        if (frosted !== raw) raw.recycle()
        return frosted.asImageBitmap()
    }

    private fun isPlayingState(state: PlaybackState?): Boolean {
        val s = state?.state ?: return false
        return s == PlaybackState.STATE_PLAYING || s == PlaybackState.STATE_BUFFERING
    }

    private fun isPausedState(state: PlaybackState?): Boolean {
        return state?.state == PlaybackState.STATE_PAUSED
    }

    private fun hasTrackTitle(meta: MediaMetadata?): Boolean {
        return !meta?.getString(MediaMetadata.METADATA_KEY_TITLE).isNullOrBlank()
    }
}

package com.acplus.tv.music

import android.content.ComponentName
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.drawable.BitmapDrawable
import android.media.AudioManager
import android.media.MediaMetadata
import android.media.Rating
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
    val isInstrumental: Boolean = false,
    val liveLyricLine: String? = null,
    val lyricsLoading: Boolean = false,
    val supportsFavorite: Boolean = false,
    val isFavorited: Boolean = false,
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
            mainHandler.postDelayed(settleRefreshRunnable, HOME_SETTLE_MS + 30L)
        }
    }

    fun onHomePaused() {
        homeResumed = false
        mainHandler.removeCallbacks(settleRefreshRunnable)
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
    private var cachedArtwork: Bitmap? = null
    private var cachedPalette: AlbumPalette = AlbumPalette()
    private var cachedLyrics: List<LyricLine> = emptyList()
    private var cachedInstrumental: Boolean = false
    private var cachedLyricsLoading: Boolean = false
    private var cachedLyricsFromSession: Boolean = false
    private var cachedSessionLrcSig: String = ""
    private var ignoredStaleSessionLrcSig: String = ""

    private val sessionsChangedListener = MediaSessionManager.OnActiveSessionsChangedListener { controllers ->
        mainHandler.post { handleSessionsChanged(controllers ?: emptyList()) }
    }

    private val controllerCallback = object : MediaController.Callback() {
        override fun onPlaybackStateChanged(state: PlaybackState?) {
            mainHandler.post { syncFromActiveController() }
        }

        override fun onMetadataChanged(metadata: MediaMetadata?) {
            mainHandler.post { syncFromActiveController() }
        }

        override fun onExtrasChanged(extras: android.os.Bundle?) {
            mainHandler.post { syncFromActiveController() }
        }

        override fun onSessionDestroyed() {
            mainHandler.post { refreshSessions() }
        }
    }

    private val periodicRefresh = object : Runnable {
        override fun run() {
            if (!started) return
            refreshSessions()
            mainHandler.postDelayed(this, 3_000L)
        }
    }

    fun isActiveFor(pkg: String?): Boolean {
        if (pkg == null) return false
        return pkg in activePackages
    }

    /** Tells the monitor which Dock app is currently focused so multi-app sessions never fight each other. */
    fun focusPackage(pkg: String?) {
        if (preferredFocusPkg == pkg) return
        preferredFocusPkg = pkg
        if (pkg != null && pkg in controllersByPkg) {
            bindController(controllersByPkg[pkg])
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
        // Send directly to the target session so a paused background app (e.g. NetEase) is never woken up
        val handled = runCatching {
            val d = ctrl.dispatchMediaButtonEvent(down)
            val u = ctrl.dispatchMediaButtonEvent(up)
            d || u
        }.getOrDefault(false)
        if (!handled) {
            val am = appContext?.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
            runCatching {
                am.dispatchMediaKeyEvent(down)
                am.dispatchMediaKeyEvent(up)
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
        val ctrl = activeController ?: return
        val tc = ctrl.transportControls
        val playing = isPlayingState(ctrl.playbackState)
        val media3 = isMedia3Session(ctrl)
        Log.i(TAG, "togglePlayPause -> pkg=${ctrl.packageName} playing=$playing media3=$media3 actions=${ctrl.playbackState?.actions}")
        if (media3) {
            dispatchMediaKey(ctrl, if (playing) KeyEvent.KEYCODE_MEDIA_PAUSE else KeyEvent.KEYCODE_MEDIA_PLAY)
        } else {
            runCatching {
                if (playing) tc?.pause() else tc?.play()
            }
        }
    }

    private var pendingSecondPrevRunnable: Runnable? = null

    fun skipToPrevious() {
        val ctrl = activeController ?: return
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
        val ctrl = activeController ?: return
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

    fun seekBy(deltaMs: Long, targetMs: Long) {
        val ctrl = activeController ?: return
        val cur = nowPlaying
        val dur = cur?.durationMs ?: 0L
        val clamped = if (dur > 0L) targetMs.coerceIn(0L, dur) else targetMs.coerceAtLeast(0L)
        val media3 = isMedia3Session(ctrl)
        Log.i(TAG, "seekBy(delta=$deltaMs, target=$clamped) -> pkg=${ctrl.packageName} media3=$media3")
        if (media3) {
            dispatchMediaKey(ctrl, if (deltaMs >= 0L) KeyEvent.KEYCODE_MEDIA_FAST_FORWARD else KeyEvent.KEYCODE_MEDIA_REWIND)
        } else {
            runCatching { ctrl.transportControls?.seekTo(clamped) }
            // Optimistic immediate update for legacy seekTo; Media3 reports its exact increment directly
            if (cur != null) {
                nowPlaying = cur.copy(
                    positionMs = clamped,
                    positionUpdateRealtimeMs = SystemClock.elapsedRealtime(),
                )
            }
        }
    }

    fun toggleFavorite() {
        val ctrl = activeController ?: return
        val cur = nowPlaying ?: return
        if (!cur.supportsFavorite) return
        val nextFav = !cur.isFavorited
        val ratingType = runCatching { ctrl.ratingType }.getOrDefault(Rating.RATING_NONE)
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
            return
        }
        started = true
        appContext = context.applicationContext
        mediaSessionManager = appContext?.getSystemService(Context.MEDIA_SESSION_SERVICE) as? MediaSessionManager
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
        detachController()
        if (sessionListenerRegistered) {
            runCatching { mediaSessionManager?.removeOnActiveSessionsChangedListener(sessionsChangedListener) }
            sessionListenerRegistered = false
        }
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

        // 1) Capture Notification largeIcon as direct player artwork, strictly bound to its EXTRA_TITLE
        // so a previous song's stale notification icon can NEVER bleed onto the next/previous track.
        val ctx = appContext
        if (ctx != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
            val largeIcon = n.getLargeIcon()
            val notifTitle = n.extras?.getCharSequence(android.app.Notification.EXTRA_TITLE)?.toString()?.trim().orEmpty()
            if (largeIcon != null && notifTitle.isNotBlank()) {
                runCatching {
                    val bmp = (largeIcon.loadDrawable(ctx) as? BitmapDrawable)?.bitmap
                    if (bmp != null && !bmp.isRecycled && bmp.width >= 64) {
                        notifArtworkByPkg[pkg] = NotifArt(notifTitle, bmp)
                        mainHandler.post {
                            val cur = nowPlaying
                            if (cur != null && cur.packageName == pkg &&
                                cur.title.equals(notifTitle, ignoreCase = true) &&
                                cur.artwork !== bmp
                            ) {
                                cachedArtwork = bmp
                                cachedPalette = extractPalette(bmp)
                                frostedBackdrop = buildFrostedPaletteBitmap(cachedPalette)
                                nowPlaying = cur.copy(artwork = bmp, palette = cachedPalette)
                            }
                        }
                    }
                }
            }
        }

        // 2) Standard Android status-bar lyrics (NetEase / QQMusic / Kugou / Salt / LX Music / myMusic)
        val ticker = n.tickerText?.toString()?.trim()
        if (!ticker.isNullOrBlank() && ticker.length in 2..120) {
            liveLyricsByPkg[pkg] = ticker to SystemClock.elapsedRealtime()
            mainHandler.post {
                val cur = nowPlaying
                if (cur != null && cur.packageName == pkg && cur.liveLyricLine != ticker) {
                    nowPlaying = cur.copy(liveLyricLine = ticker)
                }
            }
        }
    }

    fun hasSessionAccess(context: Context): Boolean {
        val msm = mediaSessionManager
            ?: (context.applicationContext.getSystemService(Context.MEDIA_SESSION_SERVICE) as? MediaSessionManager)
            ?: return false
        val candidates = listOf(
            ComponentName(context, RevivalListener::class.java),
            ComponentName(context.packageName, "com.acplus.tv.voice.VoiceNotificationListener"),
        )
        return candidates.any { comp ->
            runCatching {
                msm.getActiveSessions(comp)
                true
            }.getOrDefault(false)
        }
    }

    private fun resolveListenerComponent(ctx: Context): ComponentName? {
        val candidates = listOf(
            ComponentName(ctx, RevivalListener::class.java),
            ComponentName(ctx.packageName, "com.acplus.tv.voice.VoiceNotificationListener"),
        )
        val msm = mediaSessionManager ?: return null
        for (comp in candidates) {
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
        val pb = ctrl.playbackState
        val meta = ctrl.metadata
        val dur = meta?.getLong(MediaMetadata.METADATA_KEY_DURATION) ?: 0L
        val artist = meta?.getString(MediaMetadata.METADATA_KEY_ARTIST)
            ?: meta?.getString(MediaMetadata.METADATA_KEY_ALBUM_ARTIST)
        if (pb != null && pb.position < 0L && dur <= 0L && artist.isNullOrBlank()) return true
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
        activePackages = byPkg.keys.toSet()

        // Prefer the currently focused Dock app if it has a verified background-playing session,
        // so a paused background app (e.g. NetEase) can NEVER steal the stage from myMusic.
        val focusedMatch = preferredFocusPkg?.let { byPkg[it] }
        val chosen = focusedMatch
            ?: eligible.firstOrNull { isPlayingState(it.playbackState) && isMusicSession(it) && hasTrackTitle(it.metadata) }
            ?: eligible.firstOrNull { isPlayingState(it.playbackState) && hasTrackTitle(it.metadata) }
            ?: eligible.firstOrNull { isPlayingState(it.playbackState) && isMusicSession(it) }
            ?: eligible.firstOrNull { isPausedState(it.playbackState) && isMusicSession(it) && hasTrackTitle(it.metadata) }
            ?: eligible.firstOrNull { isPausedState(it.playbackState) && hasTrackTitle(it.metadata) }

        bindController(chosen)
    }

    private fun bindController(chosen: MediaController?) {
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
        }
        syncFromActiveController()
    }

    private fun detachController() {
        activeController?.let {
            runCatching { it.unregisterCallback(controllerCallback) }
        }
        activeController = null
    }

    private fun extractSessionLyrics(ctrl: MediaController): Pair<String, String>? {
        val extras = runCatching { ctrl.extras }.getOrNull() ?: return null
        val hasLyricKey = extras.containsKey("com.mytv.mymusic.extra.LYRIC_LRC") ||
            extras.containsKey("lyric_lrc") ||
            extras.containsKey("lyrics_lrc")
        if (!hasLyricKey) return null
        lyricCapableTokens.add(ctrl.sessionToken)
        val raw = extras.getString("com.mytv.mymusic.extra.LYRIC_LRC")
            ?: extras.getString("lyric_lrc")
            ?: extras.getString("lyrics_lrc")
        if (raw.isNullOrBlank()) return null
        val trans = extras.getString("com.mytv.mymusic.extra.LYRIC_TRANSLATION")
            ?: extras.getString("lyric_tlyric")
            ?: extras.getString("lyrics_translation")
            ?: ""
        return raw to trans
    }

    private fun syncFromActiveController() {
        val ctrl = activeController ?: return
        val pb = ctrl.playbackState
        val meta = ctrl.metadata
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
        val sessionLrc = extractSessionLyrics(ctrl)
        val playerProvidesLyrics = ctrl.sessionToken in lyricCapableTokens

        // Extract inline bitmap if MediaMetadata already includes one, or title-matched Notification largeIcon
        val matchedNotifArt = notifArtworkByPkg[pkg]
            ?.takeIf { it.title.equals(title, ignoreCase = true) && !it.bitmap.isRecycled }
            ?.bitmap
        val inlineArt = meta?.getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART)
            ?: meta?.getBitmap(MediaMetadata.METADATA_KEY_ART)
            ?: meta?.getBitmap(MediaMetadata.METADATA_KEY_DISPLAY_ICON)
            ?: matchedNotifArt
        val artUri = meta?.getString(MediaMetadata.METADATA_KEY_ALBUM_ART_URI)
            ?: meta?.getString(MediaMetadata.METADATA_KEY_ART_URI)
            ?: meta?.getString(MediaMetadata.METADATA_KEY_DISPLAY_ICON_URI)

        if (isNewTrack) {
            val prevSessionLrcSig = cachedSessionLrcSig
            fetchedTrackKey = trackKey
            cachedLyricsFromSession = false
            cachedSessionLrcSig = ""

            val incomingSig = sessionLrc?.let { "${it.first}\u0000${it.second}" }.orEmpty()
            // Ignore stale session extras identical to the previous track's LRC (players update
            // MediaMetadata slightly before clearing/replacing MediaSession extras on track skip).
            val isStaleCarryover = incomingSig.isNotEmpty() && incomingSig == prevSessionLrcSig
            ignoredStaleSessionLrcSig = if (isStaleCarryover) prevSessionLrcSig else ""
            val freshSessionLrc = if (!isStaleCarryover) sessionLrc else null
            val sessionParsed = freshSessionLrc?.let { LyricsRepository.parseLrc(it.first, it.second) }.orEmpty()
            if (sessionParsed.isNotEmpty()) {
                cachedLyrics = sessionParsed
                cachedInstrumental = false
                cachedLyricsLoading = false
                cachedLyricsFromSession = true
                cachedSessionLrcSig = incomingSig
            } else if (playerProvidesLyrics) {
                // Player exposes its own lyrics interface: do not run third-party online matching.
                // If this track has synced lyrics, onExtrasChanged will deliver them natively.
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
                needLyrics = !cachedLyricsFromSession && !playerProvidesLyrics,
                artUri = artUri,
            )
        } else {
            if (cachedArtwork == null && inlineArt != null && !inlineArt.isRecycled) {
                cachedArtwork = inlineArt
                cachedPalette = extractPalette(inlineArt)
                frostedBackdrop = buildFrostedPaletteBitmap(cachedPalette)
            }
            if (sessionLrc != null) {
                val sig = "${sessionLrc.first}\u0000${sessionLrc.second}"
                if (sig != cachedSessionLrcSig && sig != ignoredStaleSessionLrcSig) {
                    val parsed = LyricsRepository.parseLrc(sessionLrc.first, sessionLrc.second)
                    if (parsed.isNotEmpty()) {
                        cachedLyrics = parsed
                        cachedInstrumental = false
                        cachedLyricsLoading = false
                        cachedLyricsFromSession = true
                        cachedSessionLrcSig = sig
                        ignoredStaleSessionLrcSig = ""
                    }
                }
            } else {
                ignoredStaleSessionLrcSig = ""
                if (cachedLyricsFromSession) {
                    cachedLyrics = emptyList()
                    cachedInstrumental = false
                    cachedLyricsLoading = false
                    cachedLyricsFromSession = false
                    cachedSessionLrcSig = ""
                }
            }
        }

        if (frostedBackdrop == null) {
            frostedBackdrop = buildFrostedPaletteBitmap(cachedPalette)
        }

        val freshLiveLyric = liveLyricsByPkg[pkg]?.takeIf { (_, atMs) ->
            SystemClock.elapsedRealtime() - atMs < 20_000L
        }?.first

        val ratingType = runCatching { ctrl.ratingType }.getOrDefault(Rating.RATING_NONE)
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

        activePackage = pkg
        hasDuration = duration > 0L
        nowPlaying = NowPlayingState(
            packageName = pkg,
            title = title,
            artist = artist,
            album = album,
            durationMs = duration,
            isPlaying = isPlaying,
            positionMs = pos,
            positionUpdateRealtimeMs = updateTime,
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
                    if (needLyrics && !cachedLyricsFromSession && result != null) {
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

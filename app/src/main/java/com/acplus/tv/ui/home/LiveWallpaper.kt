package com.acplus.tv.ui.home

import android.graphics.Bitmap
import android.media.MediaMetadataRetriever
import android.os.Build
import android.os.Handler
import android.view.PixelCopy
import android.view.SurfaceView
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.foundation.layout.fillMaxSize
import androidx.core.graphics.createBitmap
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.media3.common.C
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.exoplayer.ExoPlayer
import com.acplus.tv.ui.components.FilmSlot
import com.acplus.tv.settings.AerialSettings
import com.acplus.tv.system.DiagLog
import com.acplus.tv.ui.theme.Motion
import com.acplus.tv.wallpaper.Aerial
import com.acplus.tv.wallpaper.AerialFormats
import com.acplus.tv.wallpaper.AerialQuality
import com.acplus.tv.wallpaper.AerialSet
import com.acplus.tv.wallpaper.AerialStream
import com.acplus.tv.wallpaper.Aerials
import com.acplus.tv.wallpaper.ScreensaverMode
import com.acplus.tv.wallpaper.Wallpapers
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlin.math.abs
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import kotlin.coroutines.resume

internal const val START_AFTER_MS = 10_000L

internal const val KEEP_STOPPED_MS = 2 * 60 * 1000L

@Composable
internal fun rememberStops(letGo: () -> Boolean): Int {
    var stops by remember { mutableIntStateOf(0) }
    val letGoNow by rememberUpdatedState(letGo)
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    DisposableEffect(lifecycle) {
        val observer = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_STOP && letGoNow()) stops++
        }
        lifecycle.addObserver(observer)
        onDispose { lifecycle.removeObserver(observer) }
    }
    return stops
}

class LiveFilm {
    var film by mutableStateOf<Aerial?>(null); internal set
    internal var player: ExoPlayer? = null

    var stopped by mutableStateOf(false); internal set

    val moving: Boolean get() = player?.isPlaying == true

    internal var moved = false
    val positionMs: Long get() = player?.currentPosition ?: 0L

    internal var insert: ((Aerial) -> Unit)? = null

    fun skip(context: android.content.Context, step: Int) {
        val p = player ?: return
        if (step < 0) p.seekToPreviousMediaItem() else insert?.invoke(AerialSet.addNew(context))
    }

    fun spot(): Pair<String, Long>? = film?.id?.takeIf { player != null }?.let { it to positionMs }

    fun letDecoderGo() {
        player?.run { pause(); stop() }
    }

    fun goOn() {
        player?.run { if (playbackState == Player.STATE_IDLE) prepare(); play() }
    }

    companion object {
        var onHome: LiveFilm? = null
    }
}

@Composable
fun LiveWallpaper(
    moving: Boolean,
    keep: Boolean,
    cover: Animatable<Float, *>,
    hold: Boolean,
    standIn: Boolean,
    panel: Boolean = false,
    otherFormatSaver: Boolean,
    lastInputAt: () -> Long = { 0L },
    live: LiveFilm,
) {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    var player by remember { mutableStateOf<ExoPlayer?>(null) }
    var surface by remember { mutableStateOf<SurfaceView?>(null) }
    var showing by remember { mutableStateOf(false) }
    var decoderName by remember { mutableStateOf<String?>(null) }
    var decoderHasFrame by remember { mutableStateOf(false) }
    val reader = remember { FilmFrames.load(context); FrameReader(context) }
    val play = moving || hold
    val inSaver by rememberUpdatedState(hold && !moving)
    val keepNow by rememberUpdatedState(keep)
    val standInNow by rememberUpdatedState(standIn)
    val panelNow by rememberUpdatedState(panel)
    val otherFormatNow by rememberUpdatedState(otherFormatSaver)
    val lastInputNow by rememberUpdatedState(lastInputAt)
    var blackForFilm by remember { mutableStateOf(false) }
    var pictureStale by remember { mutableStateOf(false) }

    fun release() {
        reader.close()
        val p = player
        if (live.moved) {
            p?.currentMediaItem?.mediaId?.let { Wallpapers.leaveLiveFilm(it, p.currentPosition) }
        }
        live.moved = false
        player = null
        live.player = null
        live.insert = null
        live.film = null
        live.stopped = false
        showing = false
        decoderName = null
        decoderHasFrame = false
        Wallpapers.dropFilmFrost()
        p?.release()
    }

    fun decoderSetUp(name: String) {
        decoderName = name
        decoderHasFrame = false
    }

    fun decoderUnsettled(): Boolean = player != null && !decoderHasFrame && decoderName?.startsWith("OMX.MS.") == true

    suspend fun settleDecoder() {
        val p = player ?: return
        if (!decoderUnsettled()) return
        val name = decoderName
        p.playWhenReady = false
        val started = android.os.SystemClock.elapsedRealtime()
        val drawn = withTimeoutOrNull(MSTAR_FIRST_FRAME_MS) { snapshotFlow { decoderHasFrame || player !== p }.first { it } } != null
        DiagLog.i("wallpaper film: $name let go ${if (drawn) "after its first frame" else "with no frame"}, held ${android.os.SystemClock.elapsedRealtime() - started} ms")
    }

    suspend fun open(): ExoPlayer? {
        SourcePreview.awaitDecoderFree()
        val quality = AerialFormats.forWallpaper(context)
        val spot = Wallpapers.liveSpot()
        val films = AerialSet.playlist(context, spot?.first)
        if (films.isEmpty()) {
            DiagLog.i("wallpaper has no aerial films")
            return null
        }
        val resume = films.first().takeIf { it.id == spot?.first }
        var failures = 0
        var rendered = false
        return AerialStream.player(context, quality).apply {
            videoChangeFrameRateStrategy = C.VIDEO_CHANGE_FRAME_RATE_STRATEGY_OFF
            decoderName = null
            decoderHasFrame = false
            addAnalyticsListener(object : androidx.media3.exoplayer.analytics.AnalyticsListener {
                override fun onVideoDecoderInitialized(
                    eventTime: androidx.media3.exoplayer.analytics.AnalyticsListener.EventTime,
                    decoderName: String,
                    initializedTimestampMs: Long,
                    initializationDurationMs: Long,
                ) {
                    decoderSetUp(decoderName)
                }
            })
            addListener(object : Player.Listener {
                override fun onRenderedFirstFrame() {
                    decoderHasFrame = true
                    rendered = true
                    live.moved = true
                    showing = isPlaying
                    failures = 0
                }

                override fun onIsPlayingChanged(isPlaying: Boolean) {
                    showing = isPlaying && rendered
                }

                override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                    live.film = Aerials.all(context).firstOrNull { it.id == mediaItem?.mediaId }
                    if (reason != Player.MEDIA_ITEM_TRANSITION_REASON_PLAYLIST_CHANGED) DiagLog.i("wallpaper film now ${mediaItem?.mediaId} (reason $reason)")
                }

                override fun onPlayerError(error: PlaybackException) {
                    DiagLog.i("wallpaper film failed (${error.errorCodeName})")
                    if (!keepNow) return
                    if (++failures >= 6) return
                    if (failures % 3 == 0) seekToNextMediaItem()
                    prepare()
                }
            })
            live.insert = { film ->
                addMediaItem(currentMediaItemIndex + 1, AerialStream.mediaItem(film, quality))
                seekTo(currentMediaItemIndex + 1, 0L)
                if (playbackState == Player.STATE_IDLE) prepare()
            }
            setMediaItems(films.map { AerialStream.mediaItem(it, quality) }, 0, if (resume != null) spot?.second ?: 0L else 0L)
            surface?.let { setVideoSurfaceView(it) }
            prepare()
            live.player = this
            live.film = films.first()
        }
    }

    suspend fun catchUp(left: Pair<String, Long>, underFilm: Boolean = false, inApp: Boolean = true, clearsStale: Boolean = false): Boolean {
        val frame = withTimeoutOrNull(CATCH_UP_MS) {
            when {
                !fileFramesShut(context) -> reader.frame(left.first, left.second, Wallpapers.screenW, Wallpapers.screenH, exact = false, nearest = true)
                inApp -> reader.keyFrameInApp(left.first, left.second, Wallpapers.screenW, Wallpapers.screenH)
                else -> null
            }
        }
        if (frame == null) {
            DiagLog.i("wallpaper picture did not catch up (copy ${pixelCopy}, file frames stuck ${FileFramesStuck.now(context)})")
            return false
        }
        if ((cover.value > 0f && !underFilm) || Wallpapers.leftLiveSpot() != left) {
            frame.recycle()
            return false
        }
        DiagLog.i("wallpaper picture catches up with where the film was let go")
        val caughtUp = withContext(kotlinx.coroutines.NonCancellable) {
            val started = android.os.SystemClock.elapsedRealtime()
            val ok = Wallpapers.useLiveFrame(frame, left.first, left.second)
            if (ok) {
                if (clearsStale) DiagLog.i("wallpaper picture caught up in ${android.os.SystemClock.elapsedRealtime() - started} ms")
                if (clearsStale && pictureStale) {
                    pictureStale = false
                    if (!keepNow && player == null) cover.snapTo(0f)
                }
            }
            ok
        }
        return caughtUp
    }

    suspend fun goOnFromPicture() {
        if (blackForFilm && Wallpapers.moves()) {
            blackForFilm = false
            pictureStale = false
            val left = Wallpapers.leftLiveSpot()
            val pick = left?.let { SaverFrames.nearest(it) }
            var adopted = false
            if (pick != null && Wallpapers.applyLiveFrame(pick.prepared, pick.film, pick.atMs)) {
                adopted = true
                DiagLog.i("wallpaper: back from the screensaver onto its picture (${pick.atMs - left.second} ms from where it was); the film goes on from it")
            } else {
                DiagLog.i("wallpaper: back from the screensaver before a picture of it; the film goes on from the picture from before")
            }
            SaverFrames.clear(keep = if (adopted) pick else null)
            Wallpapers.dropLeftLiveSpot()
            cover.snapTo(0f)
            return
        }
        if (!pictureStale) return
        pictureStale = false
        DiagLog.i("wallpaper: the picture is older than where the film was let go; the film goes on from the picture")
        Wallpapers.dropLeftLiveSpot()
    }

    suspend fun saverPictures() {
        val first = Wallpapers.leftLiveSpot()
        SaverFrames.latest = null
        if (first != null && SaverFrames.nearest(first)?.takeIf { abs(it.atMs - first.second) <= SAVER_START_SLACK_MS } == null) {
            SaverFrames.start = SaverFrames.make(context, first.first, first.second)
        }
        val began = android.os.SystemClock.elapsedRealtime()
        var next = began + SAVER_PICTURE_EVERY_MS / 2
        var madeOf = first?.first
        while (!keepNow && otherFormatNow) {
            delay(SAVER_FILM_LOOK_MS)
            val spot = Wallpapers.leftLiveSpot() ?: continue
            val now = android.os.SystemClock.elapsedRealtime()
            if (now < next && spot.first == madeOf) continue
            val beat = if (now - began < SAVER_PICTURE_FAST_FOR_MS) SAVER_PICTURE_EVERY_MS else SAVER_PICTURE_SLOW_MS
            next = maxOf(next + beat, now + beat / 2)
            madeOf = spot.first
            SaverFrames.make(context, spot.first, spot.second + beat / 2 + SAVER_PICTURE_DECODE_MS)?.let { SaverFrames.latest = it }
        }
    }

    suspend fun leaveOnPicture(p: ExoPlayer) {
        p.pause()
        val film = p.currentMediaItem?.mediaId ?: return
        val at = p.currentPosition
        val started = android.os.SystemClock.elapsedRealtime()
        val frame = withTimeoutOrNull(LEAVE_FRAME_MS) {
            (if (pixelCopy == false) null else surface?.let { capture(it) })
                ?: reader.frame(film, at, Wallpapers.screenW, Wallpapers.screenH, exact = false, nearest = true)
        }
        if (frame == null) {
            // The picture as it was, of an earlier moment, rather than black; it catches up behind
            // the app (LaunchedEffect(keep)).
            DiagLog.i("wallpaper film: no frame in time to leave on")
            if (fileFramesShut(context)) pictureStale = true
            cover.snapTo(0f)
            return
        }
        // Shown, then the decoder goes; kept and frosted after (1.4 s on MiTV-MFTR0).
        Wallpapers.showLiveFrame(frame)
        Wallpapers.leaveLiveFilm(film, at)
        cover.snapTo(0f)
        p.stop()
        DiagLog.i("wallpaper left on its frame in ${android.os.SystemClock.elapsedRealtime() - started} ms")
        withContext(kotlinx.coroutines.NonCancellable) { Wallpapers.useLiveFrame(frame, film, at) }
    }

    var glassSample by remember { mutableStateOf<GlassSample?>(null) }
    LaunchedEffect(live.film, play, showing) {
        val id = live.film?.id ?: return@LaunchedEffect
        if (!play || !showing) return@LaunchedEffect
        if (pixelCopy == false && glassFrames) reader.open(id)
        sampleGlass({ player }, every = { if (inSaver) SAVER_GLASS_EVERY_MS else if (fileFramesShut(context)) IN_APP_GLASS_EVERY_MS else GLASS_EVERY_MS }) { at ->
            val frame = surface?.let { copyGlass(it) }
                ?: when {
                    pixelCopy == true -> null
                    fileFramesShut(context) -> reader.keyFrameInApp(id, at, 320, 180, quiet = true)
                    else -> reader.frame(id, at, 320, 180, exact = false, quiet = true)
                }
            frame?.also {
                glassSample = GlassSample(id, at, it)
                Wallpapers.keepClipGlass(id, it) { live.film?.id }
            }
        }
    }

    LaunchedEffect(live.film, showing) {
        val film = live.film ?: return@LaunchedEffect
        if (!showing || Wallpapers.screensaver != ScreensaverMode.Aerial) return@LaunchedEffect
        val saver = AerialFormats.forScreensaver(context, overWallpaper = true)
        if (saver != AerialFormats.forWallpaper(context)) {
            AerialStream.prepareSeek(context, film, saver)
        }
    }

    val scope = rememberCoroutineScope()
    val stops = rememberStops {
        if (player == null) return@rememberStops false
        DiagLog.i("wallpaper film lets go as Aerial stops")
        if (decoderUnsettled()) {
            scope.launch {
                settleDecoder()
                if (!lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)) release()
            }
        } else {
            release()
        }
        scope.launch { cover.snapTo(0f) }
        true
    }

    LaunchedEffect(play, stops) {
        live.stopped = false
        if (play) {
            if (player == null) {
                // Rotate the aerial playlist when the wallpaper player (re)opens
                // (user, 2026-12-06): takeDaily only adds a film when today hasn't rotated yet.
                runCatching { AerialSet.takeDaily(context) }
                goOnFromPicture()
            }
            val left = if (player == null) Wallpapers.leftLiveSpot() else null
            if (player == null) FilmAfterInput.await()
            val p = player ?: open()?.also { player = it } ?: return@LaunchedEffect
            DiagLog.i("wallpaper film starts (state ${p.playbackState}, ${p.currentMediaItem?.mediaId} at ${p.currentPosition} ms)")
            afterSleep(p, "wallpaper film")
            Wallpapers.dropFilmFrost()
            if (p.playbackState == Player.STATE_IDLE) p.prepare()
            p.playWhenReady = true
            while (withTimeoutOrNull(FRESH_WAIT_MS) { snapshotFlow { showing }.first { it } } == null) {
                val p = player
                if (p == null || p.playbackState == Player.STATE_IDLE) {
                    DiagLog.i("wallpaper film never showed a frame; staying on the picture")
                    return@LaunchedEffect
                }
                DiagLog.i("wallpaper film still waiting for its first frame")
            }
            DiagLog.i("wallpaper film moving")
            cover.animateTo(1f, tween(1200, easing = Motion.EaseOut))
            if (left != null) {
                delay(CATCH_UP_UNDER_FILM_MS)
                catchUp(left, underFilm = true, inApp = false)
            }
        } else {
            val p = player ?: return@LaunchedEffect
            if (!keepNow) {
                if (cover.value > 0f && !otherFormatNow && !AerialStart.running) leaveOnPicture(p)
                settleDecoder()
                release()
                return@LaunchedEffect
            }
            p.pause()
            if (cover.value > 0f) {
                val film = p.currentMediaItem?.mediaId
                val at = p.currentPosition
                val w = surface?.width ?: Wallpapers.screenW
                val h = surface?.height ?: Wallpapers.screenH
                p.videoDecoderCounters?.let { DiagLog.i("wallpaper film dropped ${it.droppedBufferCount} of ${it.renderedOutputBufferCount + it.droppedBufferCount} frames") }
                val before = Wallpapers.frosted
                glassSample?.takeIf { it.film == film && abs(it.atMs - at) <= SAME_SHOT_MS }?.let {
                    Wallpapers.useLiveFrost(it.frame)
                    glassReady(live)
                }
                glassSample = null
                var frame = if (pixelCopy == false) null else surface?.let { capture(it) }
                if (frame == null && film != null) {
                    if (panelNow) delay(PANEL_IN_MS)
                    // Where the file is shut to the retriever, the key frame nearest, decoded in the
                    // app, a second or so off at most: the picture went back to an older frame
                    // instead (film_in_app on Xiaomi MiTV-MFTR0 standing in for Amlogic, issue #1759).
                    // Not where a slow copy reads the film (TCL MT5879): the exact frame is copied
                    // once Home is quiet, below.
                    if (fileFramesShut(context) && !copySlow) frame = reader.keyFrameInApp(film, at, w, h)
                    if (frame == null && !live.stopped) reader.frame(film, at, 320, 180, exact = false)?.let {
                        Wallpapers.useLiveFrost(it)
                        glassReady(live)
                    }
                    // The exact frame is decoded from the key frame before it, reading that whole
                    // stretch of file while the paused player still fills its buffer; on MFTR0 that
                    // timed out at times. The nearest key frame alone is a second or so off at most.
                    if (frame == null) frame = reader.frame(film, at, w, h, exact = true)
                        ?: reader.frame(film, at, w, h, exact = false, nearest = true)
                    if (frame == null && live.stopped) Wallpapers.restoreFrost(before)
                }
                if (frame != null) {
                    Wallpapers.useLiveFrame(frame, film.orEmpty(), at)
                    if (!live.stopped) glassReady(live)
                    if (!copyLostColour) {
                        withTimeoutOrNull(KEEP_STOPPED_MS) { snapshotFlow { standInNow && keepNow }.first { !it } }
                    }
                    if (!keepNow) {
                        live.stopped = false
                        if (!otherFormatNow && !AerialStart.running) cover.snapTo(0f)
                        release()
                        return@LaunchedEffect
                    }
                    DiagLog.i("wallpaper picture takes over from the stopped film")
                    cover.animateTo(0f, tween(320, easing = Motion.EaseOut))
                } else if (copySlow && film != null) {
                    val idle = untilQuietOrLeft({ standInNow && keepNow }, lastInputNow)
                    val copy = if (idle) surface?.let { captureOnce(it) } else null
                    if (copy != null) Wallpapers.useLiveFrame(copy, film, at)
                    if (!keepNow) {
                        live.stopped = false
                        if (!otherFormatNow && !AerialStart.running) cover.snapTo(0f)
                        release()
                        return@LaunchedEffect
                    }
                    DiagLog.i(if (copy != null) "wallpaper picture copied from the film left quiet" else "wallpaper film: no frame; back to the last picture")
                    cover.animateTo(0f, tween(if (copy != null) 320 else 600, easing = Motion.EaseOut))
                } else {
                    DiagLog.i("wallpaper film: no frame copied; back to the last picture")
                    cover.animateTo(0f, tween(600, easing = Motion.EaseOut))
                }
                live.stopped = false
            }
            delay(KEEP_STOPPED_MS)
            release()
        }
    }
    LaunchedEffect(keep) {
        if (!keep && !play && player != null && cover.value == 0f) release()
        if (!keep && otherFormatNow) {
            blackForFilm = true
        }
        if (keep) goOnFromPicture()
        val black = keep && blackForFilm && play && cover.value > 0f
        if (keep) blackForFilm = false
        if (black) {
            if (withTimeoutOrNull(FRESH_WAIT_MS) { snapshotFlow { showing }.first { it } } == null) cover.snapTo(0f)
        } else if (keep) {
            if (player == null) cover.snapTo(0f)
            if (!play) Wallpapers.leftLiveSpot()?.let { catchUp(it) }
        } else {
            if (otherFormatNow && Wallpapers.moves()) {
                saverPictures()
                return@LaunchedEffect
            }
            if (cover.value > 0f && !otherFormatNow) {
                delay(SAVER_COVERS_MS)
                if (player == null) cover.snapTo(0f)
            }
            delay(BEHIND_CATCH_UP_MS)
            val left = Wallpapers.leftLiveSpot()
            if (!keepNow && !otherFormatNow && !AerialStart.running && player == null && left != null) {
                catchUp(left, underFilm = true, clearsStale = true)
                if (player == null) reader.close()
            }
        }
    }
    DisposableEffect(Unit) { onDispose { release(); reader.shutdown() } }

    AndroidView(
        modifier = Modifier.fillMaxSize(),
        factory = { ctx -> FilmSlot(ctx).also { surface = it.surface; player?.setVideoSurfaceView(it.surface) } },
        onRelease = { player?.clearVideoSurfaceView(it.surface); surface = null },
    )
}

private suspend fun capture(view: SurfaceView): Bitmap? {
    return captureOnce(view).also { pixelCopy = it != null && !copySlow }
}

internal suspend fun copyFrame(view: SurfaceView): Bitmap? = if (pixelCopy == false) null else capture(view)

internal suspend fun copyGlass(view: SurfaceView): Bitmap? {
    if (pixelCopy == false) return null
    val frame = captureOnce(view, 320, 180)
    if (frame != null) pixelCopy = !copySlow
    else if (++glassMisses >= 3 && pixelCopy == null) pixelCopy = false
    if (frame != null) glassMisses = 0
    return frame
}

private var glassMisses = 0

internal val copyGlassPossible: Boolean get() = pixelCopy != false

private var copyLostColour = false

internal suspend fun untilQuietOrLeft(showing: () -> Boolean, lastInputAt: () -> Long): Boolean = kotlinx.coroutines.coroutineScope {
    val left = async { snapshotFlow { showing() }.first { !it }; false }
    val quiet = async {
        while (true) {
            val since = android.os.SystemClock.uptimeMillis() - lastInputAt()
            if (since >= KEEP_STOPPED_MS) break
            delay(KEEP_STOPPED_MS - since)
        }
        true
    }
    kotlinx.coroutines.selects.select<Boolean> {
        left.onAwait { it }
        quiet.onAwait { it }
    }.also {
        left.cancel()
        quiet.cancel()
    }
}

private suspend fun glassReady(live: LiveFilm) {
    withFrameNanos { }
    withFrameNanos { }
    live.stopped = true
}

private val copyCallbacks: Handler by lazy { Handler(android.os.HandlerThread("film-copy").apply { start() }.looper) }

private var copySlow = false

private const val COPY_SLOW_MS = 150L

private const val PANEL_IN_MS = 450L

private var pixelCopy: Boolean? = null

/**
 * Whether reading frames from a film's file can jam the media server here: TCL's own MP4 extractor
 * (see FilmFrames.tclExtractor), whatever PixelCopy did, or Amlogic's decoder (FilmFrames.inAppOnly). Reads a library once per firmware: call it
 * off the main thread.
 */
internal fun fileFramesJam(context: android.content.Context): Boolean {
    FilmFrames.load(context)
    return FilmFrames.inAppOnly || FilmFrames.tclExtractor(context)
}

internal fun filmGlassReport(context: android.content.Context): String {
    FilmFrames.load(context)
    return "copy=${pixelCopy ?: "untried"} copy_slow=$copySlow copy_crashed=${FilmFrames.copyCrashed} tcl_extractor=${FilmFrames.tclExtractor(context)} " +
        "file_stuck=${FileFramesStuck.now(context)} in_app_only=${FilmFrames.inAppOnly} glassless=${Wallpapers.filmGlassless}"
}

internal const val GLASS_EVERY_MS = 4_000L

private const val SAVER_GLASS_EVERY_MS = 10_000L

private const val IN_APP_GLASS_EVERY_MS = 15_000L

private const val SAME_SHOT_MS = 30_000L

private const val CATCH_UP_MS = 5_000L

private const val CATCH_UP_UNDER_FILM_MS = 5_000L

private const val FRESH_WAIT_MS = 4_000L

private const val SAVER_COVERS_MS = 1_400L

internal const val LEAVE_FRAME_MS = 2_500L

private const val MSTAR_FIRST_FRAME_MS = 5_000L

private const val SAVER_PICTURE_EVERY_MS = 5_000L
private const val SAVER_PICTURE_DECODE_MS = 800L

private const val SAVER_FILM_LOOK_MS = 500L
private const val SAVER_PICTURE_FAST_FOR_MS = 10 * 60_000L
private const val SAVER_PICTURE_SLOW_MS = 15_000L

private const val SAVER_START_SLACK_MS = 3_000L

private const val SAVER_PICTURE_SLACK_MS = 30_000L

private const val BEHIND_CATCH_UP_MS = 3_000L

internal val glassFrames: Boolean get() = !glassCostly && !AerialSettings.lite

private var glassCostly = false

internal suspend fun sampleGlass(
    player: () -> ExoPlayer?,
    canTake: () -> Boolean = { true },
    every: () -> Long = { GLASS_EVERY_MS },
    take: suspend (atMs: Long) -> Bitmap?,
) {
    var wait = 800L
    var costly = 0
    while (glassFrames && canTake()) {
        var waited = 0L
        while (waited < minOf(wait, every())) {
            delay(250)
            waited += 250
        }
        wait = Long.MAX_VALUE
        val p = player() ?: return
        val before = droppedFrames(p)
        val frame = take(p.currentPosition)
        delay(GLASS_SETTLE_MS)
        val cost = droppedFrames(p) - before
        costly = if (cost >= GLASS_COST_FRAMES) costly + 1 else 0
        if (costly >= 2) {
            DiagLog.i("wallpaper glass: the film dropped $cost frames while one was taken, twice running; a still glass from now on")
            glassCostly = true
            break
        }
        frame?.let { Wallpapers.useFilmFrost(it) }
    }
    if (wait == 800L) delay(wait)
    Wallpapers.useStillFilmFrost()
}

/**
 * Past the end of its film: played on through a standby that never paused Home, a film without
 * sound keeps time by elapsedRealtime, which counts the sleep (Hisense VIDAA_TV T963D4, Android 11,
 * issue #1789: 15.9 h into a video of a few minutes, every frame then dropped as late and the
 * picture stuck). Back into the film at the same point of its loop; the screen-off stop
 * (HomeViewModel.screenOff) keeps this from happening where the firmware says the screen went off.
 */
internal fun afterSleep(p: ExoPlayer, what: String) {
    val duration = p.duration
    val at = p.currentPosition
    if (duration <= 0 || at <= duration + 1_000L) return
    DiagLog.i("$what was at $at ms of $duration ms (slept while playing); back to ${at % duration} ms")
    p.seekTo(p.currentMediaItemIndex, at % duration)
}

private fun droppedFrames(p: ExoPlayer): Int = p.videoDecoderCounters?.let { it.ensureUpdated(); it.droppedBufferCount } ?: 0

private const val GLASS_SETTLE_MS = 600L

private const val GLASS_COST_FRAMES = 5

private class GlassSample(val film: String, val atMs: Long, val frame: Bitmap)

private suspend fun captureOnce(view: SurfaceView, w: Int = view.width, h: Int = view.height): Bitmap? {
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N || view.width <= 0 || !view.holder.surface.isValid) return null
    val surface = view.holder.surface
    val bitmap = createBitmap(w, h)
    val started = android.os.SystemClock.elapsedRealtime()
    val result: Int? = withContext(Dispatchers.IO) {
        FilmFrames.load(view.context)
        if (FilmFrames.copyCrashed || FilmFrames.inAppOnly) return@withContext null
        FilmFrames.copyStarting()
        try {
            suspendCancellableCoroutine { done ->
                runCatching {
                    PixelCopy.request(surface, bitmap, { done.resume(it) }, copyCallbacks)
                }.onFailure { done.resume(-1) }
            }
        } finally {
            FilmFrames.copyEnded()
        }
    }
    if (result == null) {
        pixelCopy = false
        bitmap.recycle()
        return null
    }
    val took = android.os.SystemClock.elapsedRealtime() - started
    val unread = if (result == PixelCopy.SUCCESS) unreadable(bitmap) else null
    if (result == PixelCopy.SUCCESS && unread == null && took > COPY_SLOW_MS) {
        DiagLog.i("wallpaper frame copy took $took ms; not copied again")
        FilmFrames.copyWasSlow()
    }
    if (unread == "green") copyLostColour = true
    if (result != PixelCopy.SUCCESS || unread != null) {
        DiagLog.i("wallpaper frame copy: result $result, $unread, $took ms")
        bitmap.recycle()
        return null
    }
    return bitmap
}

private class FrameReader(private val context: android.content.Context) {
    private class Worker {
        val executor = java.util.concurrent.ThreadPoolExecutor(
            0, 1, 30L, java.util.concurrent.TimeUnit.SECONDS, java.util.concurrent.LinkedBlockingQueue(),
        ) { Thread(it, "film-frames").apply { isDaemon = true } }
        var retriever: MediaMetadataRetriever? = null
        var openFor: String? = null
        @Volatile var abandoned = false

        fun close() {
            retriever?.let { runCatching { it.release() } }
            retriever = null
            openFor = null
        }
    }

    @Volatile private var worker = Worker()

    @Volatile private var urlRefused = false

    @Volatile private var openFailures = 0

    private suspend fun <T : Any> onWorker(what: String, block: (Worker) -> T?): T? {
        if (fileFramesShut(context)) return null
        val w = worker
        val result = kotlinx.coroutines.CompletableDeferred<T?>()
        val started = android.os.SystemClock.elapsedRealtime()
        try {
            w.executor.execute { result.complete(if (w.abandoned) null else block(w)) }
        } catch (_: java.util.concurrent.RejectedExecutionException) {
            return null
        }
        val value = withTimeoutOrNull(DECODE_TIMEOUT_MS) { result.await() }
        if (value == null && !result.isCompleted) abandon(w, what, started)
        return value
    }

    private fun abandon(w: Worker, what: String, started: Long) {
        synchronized(this) {
            if (worker !== w) return
            worker = Worker()
        }
        w.abandoned = true
        FileFramesStuck.mark(context)
        FilmFrames.update()
        DiagLog.i("wallpaper film file stuck ($what, ${android.os.SystemClock.elapsedRealtime() - started} ms); not read again until it returns or the TV restarts")
        runCatching {
            w.executor.execute {
                w.close()
                FileFramesStuck.clear(context)
                DiagLog.i("wallpaper film file returned after ${android.os.SystemClock.elapsedRealtime() - started} ms; read again")
                android.os.Handler(android.os.Looper.getMainLooper()).post { FilmFrames.update() }
            }
            w.executor.shutdown()
        }
    }

    suspend fun open(id: String) {
        onWorker("open") { retrieverFor(it, id) }
    }

    suspend fun frame(id: String, atMs: Long, w: Int, h: Int, exact: Boolean, quiet: Boolean = false, nearest: Boolean = false): Bitmap? {
        if (fileFramesShut(context)) return null
        val started = android.os.SystemClock.elapsedRealtime()
        val frame = onWorker("frame") { wk ->
            val mmr = retrieverFor(wk, id) ?: return@onWorker null
            try {
                val us = atMs * 1000
                val option = when {
                    exact -> MediaMetadataRetriever.OPTION_CLOSEST
                    nearest -> MediaMetadataRetriever.OPTION_CLOSEST_SYNC
                    else -> MediaMetadataRetriever.OPTION_PREVIOUS_SYNC
                }
                if (Build.VERSION.SDK_INT >= 27) mmr.getScaledFrameAtTime(us, option, w, h)
                else mmr.getFrameAtTime(us, option)
            } catch (e: Exception) {
                DiagLog.i("wallpaper frame decode failed: ${e.javaClass.simpleName}")
                wk.close()
                null
            }
        }
        if (!quiet || frame == null) DiagLog.i("wallpaper ${if (exact) "frame" else if (nearest) "key frame" else "glass frame"} decoded: ${frame != null} in ${android.os.SystemClock.elapsedRealtime() - started} ms")
        val sized = frame?.let {
            val scaled = if (it.width == w && it.height == h) it else Bitmap.createScaledBitmap(it, w, h, true)
                .also { s -> if (s !== it) it.recycle() }
            if (scaled.isMutable && scaled.config == Bitmap.Config.ARGB_8888) scaled
            else scaled.copy(Bitmap.Config.ARGB_8888, true).also { c -> if (c !== scaled) scaled.recycle() }
        }
        if (sized != null && unreadable(sized) == "green") {
            DiagLog.i("wallpaper decoded frame is green; not used")
            sized.recycle()
            return null
        }
        return sized
    }

    suspend fun keyFrameInApp(id: String, atMs: Long, w: Int, h: Int, quiet: Boolean = false): Bitmap? =
        keyFrameDecodedInApp(context, id, atMs, w, h, quiet)?.bitmap

    fun close() {
        val w = worker
        runCatching { w.executor.execute { w.close() } }
    }

    fun shutdown() {
        val w = worker
        w.abandoned = true
        runCatching { w.executor.execute { w.close() } }
        runCatching { w.executor.shutdown() }
    }

    private fun retrieverFor(w: Worker, id: String): MediaMetadataRetriever? {
        if (w.openFor == id) w.retriever?.let { return it }
        w.close()
        val film = Aerials.all(context).firstOrNull { it.id == id } ?: return null
        val url = film.url(AerialQuality.Hd)
        val started = android.os.SystemClock.elapsedRealtime()
        val mmr = open(url, ranged = urlRefused) ?: run {
            if (urlRefused || Build.VERSION.SDK_INT < Build.VERSION_CODES.M) return null.also { openFailed() }
            urlRefused = true
            open(url, ranged = true) ?: return null.also { openFailed() }
        }
        openFailures = 0
        DiagLog.i("wallpaper film file opened${if (urlRefused) " through the app" else ""} in ${android.os.SystemClock.elapsedRealtime() - started} ms")
        if (w.abandoned) {
            runCatching { mmr.release() }
            return null
        }
        w.retriever = mmr
        w.openFor = id
        return mmr
    }

    private fun openFailed() {
        if (++openFailures < 2 || FilmFrames.retrieverRefused) return
        FilmFrames.refuseRetriever()
        DiagLog.i("wallpaper film file: the retriever opened it neither way, twice running; frames decoded in the app from now on")
    }

    private fun open(url: String, ranged: Boolean): MediaMetadataRetriever? {
        val mmr = MediaMetadataRetriever()
        return try {
            if (ranged && Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) mmr.setDataSource(RangedHttpSource(url))
            else mmr.setDataSource(url, emptyMap())
            mmr
        } catch (e: Exception) {
            DiagLog.i("wallpaper film file not opened${if (ranged) " through the app" else ""}: ${e.javaClass.simpleName}")
            runCatching { mmr.release() }
            null
        }
    }
}

internal suspend fun keyFrameDecodedInApp(context: android.content.Context, id: String, atMs: Long, w: Int, h: Int, quiet: Boolean = false): com.acplus.tv.wallpaper.FilmKeyFrame.Frame? {
    val film = Aerials.all(context).firstOrNull { it.id == id } ?: return null
    val started = android.os.SystemClock.elapsedRealtime()
    val frame = try {
        AerialStream.keyFrame(context, film, atMs, w, h)
    } catch (e: kotlinx.coroutines.CancellationException) {
        DiagLog.i("wallpaper key frame in the app cancelled after ${android.os.SystemClock.elapsedRealtime() - started} ms")
        throw e
    } catch (e: Throwable) {
        DiagLog.i("wallpaper key frame in the app failed after ${android.os.SystemClock.elapsedRealtime() - started} ms: ${e.javaClass.simpleName} ${e.message}")
        return null
    }
    if (!quiet) DiagLog.i("wallpaper key frame decoded in the app in ${android.os.SystemClock.elapsedRealtime() - started} ms (read ${frame.readMs} ms, ${frame.sampleBytes / 1024} KB${if (frame.indexKept) ", index kept" else ""}; ${frame.codec} ${frame.decodeMs} ms, to RGB ${frame.convertMs} ms)")
    if (unreadable(frame.bitmap) == "green") {
        DiagLog.i("wallpaper decoded frame is green; not used")
        frame.bitmap.recycle()
        return null
    }
    return frame
}

internal object SaverFrames {
    class Picture(val film: String, val atMs: Long, val prepared: Wallpapers.PreparedFrame)

    @Volatile var start: Picture? = null
    @Volatile var latest: Picture? = null

    fun clear(keep: Picture? = null) {
        if (start !== keep) start = null else start = null
        if (latest !== keep) latest = null else latest = null
    }

    suspend fun make(context: android.content.Context, film: String, atMs: Long): Picture? {
        val frame = keyFrameDecodedInApp(context, film, atMs, Wallpapers.screenW, Wallpapers.screenH) ?: return null
        return Picture(film, frame.timeMs, Wallpapers.prepareLiveFrame(frame.bitmap))
    }

    suspend fun prepareAhead(context: android.content.Context, film: String, atMs: Long) {
        if (!Wallpapers.moves()) return
        latest = null
        start = make(context, film, atMs)?.also { DiagLog.i("screensaver's first picture made ahead: ${it.film} at ${it.atMs} ms") }
    }

    fun nearest(spot: Pair<String, Long>): Picture? = listOfNotNull(start, latest)
        .filter { it.film == spot.first && abs(it.atMs - spot.second) <= SAVER_PICTURE_SLACK_MS }
        .minByOrNull { abs(it.atMs - spot.second) }
}

private const val DECODE_TIMEOUT_MS = 10_000L

private object FilmFrames {
    @Volatile private var app: android.content.Context? = null

    fun load(context: android.content.Context) {
        if (app != null) return
        val c = context.applicationContext
        app = c
        val prefs = prefs(c)
        if (prefs.getString(SLOW_KEY, null) == Build.FINGERPRINT) {
            copySlow = true
            pixelCopy = false
        }
        if (prefs.getString(COPYING_KEY, null) == Build.FINGERPRINT) {
            prefs.edit().remove(COPYING_KEY).putString(CRASHED_KEY, Build.FINGERPRINT).commit()
            DiagLog.i("wallpaper frame copy: the last process ended inside a copy; not copied again on this firmware")
        }
        if (prefs.getString(CRASHED_KEY, null) == Build.FINGERPRINT) {
            copyCrashed = true
            pixelCopy = false
        }
        val forced = DiagLog.filmInApp(c)
        inAppOnly = forced ?: amlogicDecoder(c)
        if (inAppOnly) {
            pixelCopy = false
            DiagLog.i("wallpaper film: frames decoded in the app only, no copies and no retriever (${if (forced != null) "film_in_app set" else "Amlogic's video decoder"})")
        }
        update()
    }

    /**
     * Whether the film's frames are only ever decoded in the app (FilmKeyFrame): never copied off
     * the screen (PixelCopy) nor read by the media server's retriever. Where the video decoder is
     * Amlogic's: on Redmi A85 Pro (MiTV-ASTR0, Android 11, issues #1485 #1517) and Hisense VIDAA_TV
     * T963D4 (Android 11, issue #1759) every copy of the film read black, a retriever frame took
     * 10-22 s while the film played (ACodec omxError 0x90000001), SurfaceFlinger timed out taking
     * Aerial's frames ("DequeueBuffer time out"), and Home froze: the focus stayed put with keys
     * arriving. Only with Full effects, which take a frame for the glass every few seconds; with
     * Smooth, which take none while the film moves, it did not. Set by film_in_app over ADB too.
     */
    @Volatile var inAppOnly = false
        private set

    /**
     * Whether the TV's media codecs list Amlogic's hardware decoders (OMX.amlogic.* before Codec2,
     * c2.amlogic.* after), read from the codec lists once per firmware: not by MediaCodecList,
     * which asks the media server and so could wait on it from wherever this is first asked.
     */
    private fun amlogicDecoder(context: android.content.Context): Boolean {
        val prefs = prefs(context)
        val known = prefs.getString(AMLOGIC_KEY, null)
        if (known?.substringBeforeLast('|') == Build.FINGERPRINT) return known.endsWith("|true")
        val dirs = listOf("/vendor/etc", "/odm/etc", "/system/etc", "/system/vendor/etc")
        val lists = dirs.flatMap { dir ->
            runCatching { java.io.File(dir).listFiles { f -> f.name.startsWith("media_codecs") && f.name.endsWith(".xml") }?.toList() }.getOrNull().orEmpty()
        }
        val found = lists.any { list -> runCatching { containsAscii(list, "OMX.amlogic.") || containsAscii(list, "c2.amlogic.") }.getOrDefault(false) }
        prefs.edit().putString(AMLOGIC_KEY, "${Build.FINGERPRINT}|$found").apply()
        DiagLog.i("wallpaper film: ${lists.size} codec lists read, Amlogic's decoder $found")
        return found
    }

    @Volatile var copyCrashed = false
        private set

    @Volatile var retrieverRefused = false
        private set

    fun refuseRetriever() {
        retrieverRefused = true
        android.os.Handler(android.os.Looper.getMainLooper()).post { update() }
    }

    fun copyStarting() {
        app?.let { prefs(it).edit().putString(COPYING_KEY, Build.FINGERPRINT).commit() }
    }

    fun copyEnded() {
        app?.let { prefs(it).edit().remove(COPYING_KEY).apply() }
    }

    fun copyWasSlow() {
        copySlow = true
        app?.let { prefs(it).edit().putString(SLOW_KEY, Build.FINGERPRINT).apply() }
        update()
    }

    fun update() {
        val c = app ?: return
        Wallpapers.filmGlassless = fileFramesShut(c)
    }

    fun tclExtractor(context: android.content.Context): Boolean {
        tcl?.let { return it }
        val prefs = prefs(context)
        val known = prefs.getString(TCL_KEY, null)
        val found = if (known?.substringBeforeLast('|') == Build.FINGERPRINT) known.endsWith("|true") else {
            val dirs = listOf("/apex/com.android.media/lib64", "/apex/com.android.media/lib", "/system/lib64", "/system/lib")
            val libs = dirs.map { java.io.File("$it/extractors/libmp4extractor.so") }.filter { it.exists() }
            val tclFound = libs.isEmpty() || libs.any { lib -> runCatching { containsAscii(lib, "TclMPEG4Extractor") }.getOrDefault(true) }
            prefs.edit().putString(TCL_KEY, "${Build.FINGERPRINT}|$tclFound").apply()
            DiagLog.i("wallpaper film file: ${libs.joinToString { it.path }.ifEmpty { "no MP4 extractor found" }}, TCL's extractor $tclFound")
            tclFound
        }
        tcl = found
        return found
    }

    @Volatile private var tcl: Boolean? = null

    private fun prefs(context: android.content.Context) = context.getSharedPreferences("wallpaper_frames", android.content.Context.MODE_PRIVATE)
    private const val SLOW_KEY = "copy_slow_read"
    private const val COPYING_KEY = "copy_under_way"
    private const val CRASHED_KEY = "copy_crashed"
    private const val TCL_KEY = "tcl_extractor"
    private const val AMLOGIC_KEY = "amlogic_decoder"
}

/**
 * Whether the film's file is not read here: frames are decoded in the app only (FilmFrames.inAppOnly),
 * PixelCopy reads the film but slowly on a TV whose media server would jam on the file
 * (FilmFrames.tclExtractor), or a frame of it has stuck since the TV started (FileFramesStuck). The plate and panels then go without the film's frames
 * (Wallpapers.filmGlassless).
 */
private fun fileFramesShut(context: android.content.Context): Boolean {
    // The platform retriever cannot use the app's Apple TLS connection on Android 5 and 6.
    if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return true
    FilmFrames.load(context)
    return FilmFrames.inAppOnly || (copySlow && FilmFrames.tclExtractor(context)) || FileFramesStuck.now(context) || FilmFrames.retrieverRefused
}

private fun containsAscii(file: java.io.File, text: String): Boolean {
    val needle = text.toByteArray(Charsets.US_ASCII)
    val buffer = ByteArray(64 * 1024 + needle.size)
    file.inputStream().use { input ->
        var kept = 0
        while (true) {
            val read = input.read(buffer, kept, buffer.size - kept)
            if (read <= 0) return false
            val end = kept + read
            outer@ for (i in 0..end - needle.size) {
                for (j in needle.indices) if (buffer[i + j] != needle[j]) continue@outer
                return true
            }
            kept = minOf(needle.size - 1, end)
            System.arraycopy(buffer, end - kept, buffer, 0, kept)
        }
    }
}

private object FileFramesStuck {
    @Volatile private var stuck: Boolean? = null

    fun now(context: android.content.Context): Boolean = stuck ?: run {
        val prefs = prefs(context)
        val marked = prefs.getLong(KEY, Long.MIN_VALUE) == bootId(context) &&
            prefs.getInt(KEY_VERSION, 0) >= MARKS_CLEARED_SINCE
        if (marked && !FilmFrames.tclExtractor(context)) {
            prefs.edit().remove(KEY).apply()
            DiagLog.i("wallpaper film file: a stuck mark from an earlier process dropped; read again")
            false
        } else marked
    }.also { stuck = it }

    fun mark(context: android.content.Context) {
        stuck = true
        prefs(context).edit().putLong(KEY, bootId(context)).putInt(KEY_VERSION, com.acplus.tv.BuildConfig.VERSION_CODE).apply()
    }

    fun clear(context: android.content.Context) {
        stuck = false
        prefs(context).edit().remove(KEY).apply()
    }

    private fun bootId(context: android.content.Context): Long {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
            val count = android.provider.Settings.Global.getInt(context.contentResolver, android.provider.Settings.Global.BOOT_COUNT, -1)
            if (count >= 0) return count.toLong()
        }
        return -(System.currentTimeMillis() - android.os.SystemClock.elapsedRealtime()) / 60_000L
    }

    private fun prefs(context: android.content.Context) = context.getSharedPreferences("wallpaper_frames", android.content.Context.MODE_PRIVATE)
    private const val KEY = "stuck_boot"
    private const val KEY_VERSION = "stuck_version"
    private const val MARKS_CLEARED_SINCE = 99
}

@androidx.annotation.RequiresApi(Build.VERSION_CODES.M)
private class RangedHttpSource(private val url: String) : android.media.MediaDataSource() {
    private val blocks = object : LinkedHashMap<Long, ByteArray>(8, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long, ByteArray>?) = size > MAX_BLOCKS
    }
    private val length: Long = fetch(0).let { (first, total) -> blocks[0] = first; total }

    override fun getSize(): Long = length

    @Synchronized
    override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int {
        if (position >= length) return -1
        var done = 0
        while (done < size && position + done < length) {
            val at = position + done
            val index = at / BLOCK
            val block = blocks[index] ?: fetch(index).first.also { blocks[index] = it }
            val from = (at - index * BLOCK).toInt()
            if (from >= block.size) break
            val n = minOf(size - done, block.size - from)
            System.arraycopy(block, from, buffer, offset + done, n)
            done += n
        }
        return if (done == 0) -1 else done
    }

    @Synchronized
    override fun close() = blocks.clear()

    private fun fetch(index: Long): Pair<ByteArray, Long> {
        val c = java.net.URL(url).openConnection() as java.net.HttpURLConnection
        try {
            c.connectTimeout = 8_000
            c.readTimeout = 8_000
            c.setRequestProperty("Range", "bytes=${index * BLOCK}-${(index + 1) * BLOCK - 1}")
            if (c.responseCode != 206) throw java.io.IOException("HTTP ${c.responseCode}")
            val total = c.getHeaderField("Content-Range")?.substringAfterLast('/')?.toLongOrNull()
                ?: throw java.io.IOException("no length")
            return c.inputStream.use { it.readBytes() } to total
        } finally {
            c.disconnect()
        }
    }

    private companion object {
        const val BLOCK = 512 * 1024L
        const val MAX_BLOCKS = 12
    }
}

internal fun unreadable(b: Bitmap): String? {
    var lit = 0
    var green = 0
    var lo = 255
    var hi = 0
    for (y in 1..8) for (x in 1..8) {
        val c = b.getPixel(b.width * x / 9, b.height * y / 9)
        val r = c shr 16 and 0xFF
        val g = c shr 8 and 0xFF
        val bl = c and 0xFF
        if (r + g + bl > 24) lit++
        if (r < 48 && bl < 24 && g > r + 60 && g > bl + 60) green++
        val luma = (r * 3 + g * 6 + bl) / 10
        lo = minOf(lo, luma)
        hi = maxOf(hi, luma)
    }
    return when {
        lit < 3 -> "black"
        green > 32 -> "green"
        hi - lo < 6 -> "flat"
        else -> null
    }
}

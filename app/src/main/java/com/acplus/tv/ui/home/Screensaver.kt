package com.acplus.tv.ui.home

import android.os.Build
import android.os.SystemClock
import android.view.KeyEvent
import android.view.SurfaceHolder
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import com.acplus.tv.MainActivity
import com.acplus.tv.music.MusicNowPlaying
import com.acplus.tv.music.MusicScreensaver
import com.acplus.tv.system.SystemScreensaver
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.IntSize
import androidx.compose.ui.unit.DpOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.viewinterop.AndroidView
import com.acplus.tv.ui.components.FilmSlot
import com.acplus.tv.apps.AppEntry
import com.acplus.tv.system.DiagLog
import com.acplus.tv.ui.components.Dissolve
import com.acplus.tv.ui.components.diagLayer
import com.acplus.tv.ui.theme.Motion
import com.acplus.tv.ui.theme.Type
import com.acplus.tv.wallpaper.AerialStream
import com.acplus.tv.wallpaper.Aerial
import com.acplus.tv.wallpaper.AerialSet
import androidx.compose.runtime.mutableStateListOf
import com.acplus.tv.settings.AerialSettings
import com.acplus.tv.tmdb.TmdbTrending
import com.acplus.tv.wallpaper.AerialFormats
import com.acplus.tv.wallpaper.AerialQuality
import com.acplus.tv.wallpaper.Aerials
import com.acplus.tv.wallpaper.ScreensaverMode
import com.acplus.tv.wallpaper.Wallpapers
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.SharedFlow
import java.time.LocalDateTime
import kotlin.math.roundToInt
import kotlin.random.Random

@Composable
fun Screensaver(visible: Boolean, apps: List<AppEntry>, now: LocalDateTime, skips: ScreensaverSkips, carry: SaverCarry? = null) {
    AnimatedVisibility(
        visible = visible,
        enter = fadeIn(tween(1200, easing = Motion.EaseOut)),
        exit = fadeOut(tween(220, easing = Motion.EaseOut)),
        modifier = Modifier.fillMaxSize(),
    ) {
        val rawMusicPlaying = MusicNowPlaying.activePackage != null && MusicNowPlaying.nowPlaying?.isPlaying == true
        val hasMusicSession = MusicNowPlaying.activePackage != null && MusicNowPlaying.nowPlaying != null
        var showMusicSaver by remember { mutableStateOf(rawMusicPlaying) }
        LaunchedEffect(rawMusicPlaying, hasMusicSession) {
            if (rawMusicPlaying) {
                showMusicSaver = true
            } else if (!hasMusicSession) {
                showMusicSaver = false
            }
        }
        if (showMusicSaver && hasMusicSession) {
            LaunchedEffect(Unit) { LiveFilm.onHome?.letDecoderGo() }
            MusicScreensaver(now = now, active = visible)
            return@AnimatedVisibility
        }
        val held = remember { mutableStateOf(carry) }
        if (visible) held.value = carry
        when (val carried = held.value) {
            is SaverCarry.Film -> { FilmCarry(carried.film, now, skips.steps); return@AnimatedVisibility }
            is SaverCarry.Video -> {
                LaunchedEffect(skips.steps) { skips.steps.collect { carried.film.skip(it) } }
                return@AnimatedVisibility
            }
            null -> Unit
        }
        val context = LocalContext.current
        var aerialFailed by remember { mutableStateOf(false) }
        var videosFailed by remember { mutableStateOf(false) }
        var videosEmpty by remember { mutableStateOf(false) }
        Box(Modifier.fillMaxSize().background(Color.Black)) {
            when (Wallpapers.screensaver) {
                ScreensaverMode.Aerial -> if (aerialFailed) ClockSaver(apps, now) else AerialSaver(
                    now, skips.steps, onUnavailable = { aerialFailed = true }, startAt = remember {
                        // A paused wallpaper film still holds the decoder (one 4K decoder, MiTV-MFTR0).
                        LiveFilm.onHome?.letDecoderGo()
                        AerialStart.start(context)
                    },
                )
                ScreensaverMode.PosterWall -> PosterWallSaver(skips)
                ScreensaverMode.Videos -> when {
                    videosEmpty -> Box(Modifier.fillMaxSize().background(Color.Black))
                    videosFailed -> ClockSaver(apps, now)
                    else -> {
                        VideoSaver(skips.steps, leaving = !visible, onUnavailable = { videosFailed = true }, onEmpty = { videosEmpty = true })
                        Labels(caption = null, now = now, shade = false)
                    }
                }
                ScreensaverMode.Trending -> TrendingSaver(now, skips)
            }
        }
    }
}

enum class PosterShiftDir { Left, Right, Up, Down }

class ScreensaverSkips {
    private val flow = MutableSharedFlow<Int>(extraBufferCapacity = 8)
    val steps: SharedFlow<Int> get() = flow
    private val trailerFlow = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    val trailerRequests: SharedFlow<Unit> get() = trailerFlow
    private val posterDirFlow = MutableSharedFlow<PosterShiftDir>(extraBufferCapacity = 16)
    val posterDirections: SharedFlow<PosterShiftDir> get() = posterDirFlow

    fun onKey(event: KeyEvent): Boolean {
        val mode = Wallpapers.screensaver
        if (mode == ScreensaverMode.PosterWall) {
            val dir = when (event.keyCode) {
                KeyEvent.KEYCODE_DPAD_UP -> PosterShiftDir.Up
                KeyEvent.KEYCODE_DPAD_DOWN -> PosterShiftDir.Down
                KeyEvent.KEYCODE_DPAD_LEFT -> PosterShiftDir.Left
                KeyEvent.KEYCODE_DPAD_RIGHT -> PosterShiftDir.Right
                else -> null
            }
            if (dir != null) {
                if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) posterDirFlow.tryEmit(dir)
                return true
            }
        }
        when (event.keyCode) {
            KeyEvent.KEYCODE_DPAD_LEFT, KeyEvent.KEYCODE_DPAD_RIGHT -> {
                val step = if (event.keyCode == KeyEvent.KEYCODE_DPAD_LEFT) -1 else 1
                if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) flow.tryEmit(step)
                return true
            }
            KeyEvent.KEYCODE_DPAD_CENTER, KeyEvent.KEYCODE_ENTER, KeyEvent.KEYCODE_NUMPAD_ENTER -> {
                if (mode != ScreensaverMode.Trending) return false
                if (event.action == KeyEvent.ACTION_DOWN && event.repeatCount == 0) trailerFlow.tryEmit(Unit)
                return true
            }
            else -> return false
        }
    }
}

sealed interface SaverCarry {
    class Film(val film: LiveFilm) : SaverCarry

    class Video(val film: HomeVideo) : SaverCarry

}


fun saverCarriesWallpaper(context: android.content.Context): Boolean = when {
    Wallpapers.selectedId == Wallpapers.LIVE -> Wallpapers.screensaver == ScreensaverMode.Aerial && AerialFormats.screensaverCarriesWallpaper(context)
    Wallpapers.isVideo() -> Wallpapers.screensaver == ScreensaverMode.Videos
    else -> false
}

object AerialStart {
    fun start(context: android.content.Context): Pair<String, Long>? {
        runCatching { AerialSet.takeDaily(context) }.getOrNull()?.let { film ->
            DiagLog.i("today's new film ${film.id}")
            Wallpapers.leaveLiveFilm(film.id, 0L)
            return film.id to 0L
        }
        return LiveFilm.onHome?.spot() ?: Wallpapers.liveSpot()
    }

    suspend fun prepareAhead(context: android.content.Context, leadMs: Long) {
        if (Wallpapers.screensaver != ScreensaverMode.Aerial || AerialFormats.screensaverCarriesWallpaper(context)) return
        val quality = AerialFormats.forScreensaver(context, overWallpaper = true).let { q ->
            aerialQualityCap?.takeIf { it.ordinal < q.ordinal } ?: q
        }
        val live = LiveFilm.onHome
        val (id, at) = if (AerialSet.due(context)) (runCatching { AerialSet.nextNew(context) }.getOrNull() ?: return).id to 0L
            else live?.spot()?.let { (id, at) -> id to at + if (live.moving) leadMs else 0L } ?: Wallpapers.liveSpot() ?: return
        val film = Aerials.all(context).firstOrNull { it.id == id } ?: return
        AerialStream.prepareStart(context, film, quality, aerialsOverHttp, at)
        if (Wallpapers.selectedId == Wallpapers.LIVE) SaverFrames.prepareAhead(context, id, at)
    }

    @Volatile
    var running = false
}

@Composable
private fun FilmCarry(film: LiveFilm, now: LocalDateTime, steps: SharedFlow<Int>) {
    var caption by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(film.film) {
        while (true) {
            caption = film.film?.captionAt((film.positionMs / 1000).toInt())
            delay(1000)
        }
    }
    val context = LocalContext.current
    LaunchedEffect(steps) { steps.collect { film.skip(context, it) } }
    LaunchedEffect(Unit) { if (AerialSet.due(context)) film.skip(context, 1) }
    Labels(caption, now, showTime = false, shade = false)
}

private const val SHADE_TOP = 0.18f
private const val SHADE_BOTTOM = 0.7f

private val labelShadeImage by lazy { labelShade() }

private fun labelShade(): ImageBitmap {
    val h = 128f
    val out = android.graphics.Bitmap.createBitmap(4, h.toInt(), android.graphics.Bitmap.Config.ARGB_8888)
    val c = android.graphics.Canvas(out)
    fun black(a: Float) = android.graphics.Color.argb((a * 255).roundToInt(), 0, 0, 0)
    c.drawRect(0f, 0f, 4f, h, android.graphics.Paint().apply {
        shader = android.graphics.LinearGradient(0f, h * SHADE_BOTTOM, 0f, h, 0, black(0.45f), android.graphics.Shader.TileMode.CLAMP)
    })
    c.drawRect(0f, 0f, 4f, h, android.graphics.Paint().apply {
        shader = android.graphics.LinearGradient(0f, 0f, 0f, h * SHADE_TOP, black(0.3f), 0, android.graphics.Shader.TileMode.CLAMP)
    })
    return out.asImageBitmap()
}

@Composable
private fun Labels(
    caption: String?,
    now: LocalDateTime,
    showTime: Boolean = true,
    shade: Boolean = true,
) {
    val timeState = animateFloatAsState(if (showTime) 1f else 0f, tween(2000), label = "time")
    val showClock by remember { derivedStateOf { timeState.value > 0f } }
    Box(Modifier.fillMaxSize()) {
        if (shade) Canvas(Modifier.fillMaxSize().diagLayer("shade")) {
            val shade = labelShadeImage
            val w = size.width.roundToInt()
            val h = size.height.roundToInt()
            val top = (h * SHADE_TOP).roundToInt()
            val bottom = (h * SHADE_BOTTOM).roundToInt()
            val sh = shade.height
            drawImage(shade, srcSize = IntSize(shade.width, (sh * SHADE_TOP).roundToInt()), dstSize = IntSize(w, top), filterQuality = FilterQuality.Low)
            drawImage(
                shade, srcOffset = IntOffset(0, (sh * SHADE_BOTTOM).roundToInt()), srcSize = IntSize(shade.width, sh - (sh * SHADE_BOTTOM).roundToInt()),
                dstOffset = IntOffset(0, bottom), dstSize = IntSize(w, h - bottom), filterQuality = FilterQuality.Low,
            )
        }
        val drift = saverDrift(now)
        val large = AerialSettings.largeClock
        val laidOut = if (large) Type.Clock.fontSize else Type.Title.fontSize
        if (showClock && AerialSettings.screensaverClock) BasicText(
            timeText(now),
            style = if (large) Type.Clock.copy(color = SaverClockStyle.color) else SaverClockStyle.copy(fontSize = laidOut),
            modifier = Modifier
                .align(if (AerialSettings.clockRight) Alignment.TopEnd else Alignment.TopStart)
                .padding(top = SaverClockTop, start = SaverClockSide, end = SaverClockSide)
                .graphicsLayer {
                    val s = SaverClockStyle.fontSize.toPx() / laidOut.toPx()
                    val d = drift()
                    transformOrigin = TransformOrigin(if (AerialSettings.clockRight) 1f else 0f, 0f)
                    scaleX = s
                    scaleY = s
                    alpha = timeState.value
                    translationX = d.x.toPx()
                    translationY = d.y.toPx()
                },
        )
        AnimatedContent(
            targetState = caption.orEmpty(),
            transitionSpec = { fadeIn(tween(600, delayMillis = 400, easing = Motion.EaseOut)) togetherWith fadeOut(tween(400, easing = Motion.EaseOut)) },
            modifier = Modifier.align(Alignment.BottomStart).padding(start = 56.dp, bottom = 44.dp)
                .graphicsLayer { val d = drift(); translationX = d.x.toPx(); translationY = -d.y.toPx() },
            label = "caption",
        ) { text ->
            BasicText(
                text, maxLines = 2, overflow = TextOverflow.Ellipsis,
                style = Type.Title.copy(color = Color.White.copy(alpha = 0.92f)),
                modifier = Modifier.widthIn(max = 620.dp),
            )
        }
    }
}

@Composable
internal fun saverDrift(now: LocalDateTime): () -> DpOffset {
    val slot = now.toLocalDate().toEpochDay() * 720 + (now.hour * 60 + now.minute) / 2
    val rnd = remember(slot) { Random(slot) }
    val target = remember(slot) { DpOffset(SaverDriftX * (rnd.nextFloat() * 2 - 1), SaverDriftY * (rnd.nextFloat() * 2 - 1)) }
    val x = animateDpAsState(target.x, tween(6000, easing = Motion.EaseInOut), label = "drift-x")
    val y = animateDpAsState(target.y, tween(6000, easing = Motion.EaseInOut), label = "drift-y")
    return remember(x, y) { { DpOffset(x.value, y.value) } }
}

private val SaverDriftX = 24.dp
private val SaverDriftY = 14.dp

internal val SaverClockStyle = Type.SmallClock.copy(fontSize = Type.LargeTitle.fontSize * 1.3f, color = Color.White.copy(alpha = 0.92f))
internal val SaverClockTop = 40.dp
internal val SaverClockSide = 56.dp

/**
 * Retain the HTTP retry on Android 7+. On Android 5 and 6, AerialStream uses HTTPS with its own
 * Apple root because the system ignores network_security_config and Apple can redirect HTTP to HTTPS.
 */
private var aerialsOverHttp by mutableStateOf(false)

internal fun tlsFailure(error: Throwable): Boolean =
    generateSequence(error) { it.cause }.take(8).any { it is javax.net.ssl.SSLException || it is java.security.cert.CertificateException }

private var aerialQualityCap: AerialQuality? = null

@Composable
private fun AerialSaver(
    now: LocalDateTime,
    steps: SharedFlow<Int>,
    onUnavailable: () -> Unit,
    startAt: Pair<String, Long>? = null,
) {
    val context = LocalContext.current
    var quality by remember {
        val wanted = AerialFormats.forScreensaver(context, overWallpaper = startAt != null)
        mutableStateOf(aerialQualityCap?.takeIf { it.ordinal < wanted.ordinal } ?: wanted)
    }
    val overLive = remember { Wallpapers.selectedId == Wallpapers.LIVE }
    fun leave(film: String, atMs: Long, persist: Boolean) = Wallpapers.leaveLiveFilm(film, atMs, persist)
    @Suppress("NAME_SHADOWING")
    val startAt = remember {
        startAt?.let { (id, at) ->
            AerialStream.prepared?.takeIf { it.film == id && it.quality == quality && kotlin.math.abs(it.atMs - at) < PREPARED_SLACK_MS }
                ?.let { DiagLog.i("screensaver starts at the moment fetched ahead (${it.atMs - at} ms off)"); id to it.atMs }
                ?: (id to at)
        }
    }
    val films = remember { mutableStateListOf<Aerial>().apply { addAll(AerialSet.playlist(context, startAt?.first)) } }
    if (films.isEmpty()) {
        LaunchedEffect(Unit) { onUnavailable() }
        return
    }
    val firstAtMs = remember { startAt?.takeIf { (id, _) -> films.first().id == id }?.second ?: 0L }
    val player = remember { AerialStream.player(context, quality, decodeOnScreen = true) }
    var index by remember { mutableIntStateOf(0) }
    var failures by remember { mutableIntStateOf(0) }
    var playing by remember { mutableStateOf(false) }
    var caption by remember { mutableStateOf<String?>(null) }
    var attempt by remember { mutableIntStateOf(0) }
    var shownAny by remember { mutableStateOf(false) }
    var retried by remember { mutableStateOf(false) }
    val handler = remember { android.os.Handler(android.os.Looper.getMainLooper()) }
    val film = films[index.mod(films.size)]

    val liftMs = if (quality == AerialQuality.DolbyVision) DV_LIFT_MS else 1500
    val veil by animateFloatAsState(if (playing) 0f else 1f, tween(if (playing) liftMs else 400), label = "veil")

    fun load(at: Int, fromMs: Long = 0L) {
        player.setMediaItems(films.map { AerialStream.mediaItem(it, quality, aerialsOverHttp) }, at, fromMs)
        player.prepare()
        player.playWhenReady = true
    }

    fun next() {
        playing = false
        player.seekToNextMediaItem()
        if (player.playbackState == Player.STATE_IDLE) player.prepare()
    }

    fun skip(step: Int) {
        if (step < 0) {
            playing = false
            player.seekToPreviousMediaItem()
            if (player.playbackState == Player.STATE_IDLE) player.prepare()
            return
        }
        val new = AerialSet.addNew(context)
        val at = player.currentMediaItemIndex + 1
        films.add(at, new)
        player.addMediaItem(at, AerialStream.mediaItem(new, quality, aerialsOverHttp))
        playing = false
        player.seekTo(at, 0L)
        if (player.playbackState == Player.STATE_IDLE) player.prepare()
    }

    DisposableEffect(player) {
        val opened = SystemClock.elapsedRealtime()
        var waits = 0
        var waitedMs = 0L
        var waitingSince = 0L
        val listener = object : Player.Listener {
            override fun onPlaybackStateChanged(state: Int) {
                val now = SystemClock.elapsedRealtime()
                if (waitingSince != 0L) {
                    waitedMs += now - waitingSince
                    waitingSince = 0L
                }
                if (state == Player.STATE_BUFFERING && playing) {
                    waits++
                    waitingSince = now
                }
            }

            override fun onRenderedFirstFrame() {
                if (!playing) {
                    DiagLog.i("first frame of ${player.currentMediaItem?.mediaId} after ${SystemClock.elapsedRealtime() - opened} ms")
                    SystemScreensaver.dreamFirstFrame()?.let { MainActivity.dreamShowedAfter(context, it) }
                }
                playing = true
                shownAny = true
                failures = 0
            }

            override fun onMediaItemTransition(mediaItem: MediaItem?, reason: Int) {
                if (reason == Player.MEDIA_ITEM_TRANSITION_REASON_REPEAT) DiagLog.i("${mediaItem?.mediaId} starts over (kept film)")
                index = player.currentMediaItemIndex
                attempt++
                if (reason != Player.MEDIA_ITEM_TRANSITION_REASON_AUTO && reason != Player.MEDIA_ITEM_TRANSITION_REASON_REPEAT) playing = false
            }

            override fun onPlayerError(error: PlaybackException) {
                DiagLog.i("aerial film failed (${error.errorCodeName}): ${player.currentMediaItem?.localConfiguration?.uri}")
                playing = false
                if (!shownAny && !retried && error.errorCode in DECODER_ERRORS) {
                    retried = true
                    DiagLog.i("trying ${quality.key} again in $RETRY_MS ms")
                    handler.postDelayed({ load(player.currentMediaItemIndex, if (player.currentMediaItemIndex == 0) firstAtMs else 0L) }, RETRY_MS)
                    attempt++
                    return
                }
                if (quality != AerialQuality.Hd && error.errorCode in DECODER_ERRORS) {
                    aerialQualityCap = AerialFormats.lower(quality)
                    quality = AerialFormats.lower(quality)
                    load(player.currentMediaItemIndex)
                    attempt++
                    return
                }
                if (!aerialsOverHttp && Build.VERSION.SDK_INT >= Build.VERSION_CODES.N && tlsFailure(error)) {
                    aerialsOverHttp = true
                    DiagLog.i("aerials over HTTP after ${error.errorCodeName}")
                    load(player.currentMediaItemIndex)
                } else if (aerialsOverHttp && error.errorCode == PlaybackException.ERROR_CODE_IO_BAD_HTTP_STATUS) {
                    aerialsOverHttp = false
                    DiagLog.i("aerials back over HTTPS after ${error.errorCodeName}")
                    load(player.currentMediaItemIndex)
                } else {
                    failures++
                    next()
                }
                attempt++
            }
        }
        player.addListener(listener)
        load(0, firstAtMs)
        AerialStart.running = true
        onDispose {
            AerialStart.running = false
            if (shownAny) {
                if (waitingSince != 0L) waitedMs += SystemClock.elapsedRealtime() - waitingSince
                val frames = player.videoDecoderCounters?.let { ", dropped ${it.droppedBufferCount} of ${it.renderedOutputBufferCount + it.droppedBufferCount} frames" }.orEmpty()
                DiagLog.i("screensaver film (${quality.key}): waited for data $waits times, $waitedMs ms in all$frames")
            }
            if (shownAny) player.currentMediaItem?.mediaId?.let { leave(it, player.currentPosition, persist = true) }
            handler.removeCallbacksAndMessages(null)
            player.removeListener(listener)
            player.release()
        }
    }

    LaunchedEffect(index) {
        caption = null
        var ticks = 0
        while (true) {
            delay(1000)
            if (!playing) continue
            caption = film.captionAt((player.currentPosition / 1000).toInt())
            leave(film.id, player.currentPosition, persist = ticks++ % 30 == 0)
        }
    }
    LaunchedEffect(steps) {
        steps.collect { step ->
            if (step < 0 && films.size < 2) return@collect
            skip(step)
        }
    }
    LaunchedEffect(attempt, playing) {
        if (playing) return@LaunchedEffect
        delay(STALL_MS)
        DiagLog.i("no picture from ${player.currentMediaItem?.mediaId} after $STALL_MS ms; next film")
        failures++
        if (!shownAny && failures >= 2) onUnavailable() else next()
    }
    LaunchedEffect(failures) {
        if (failures >= 3) onUnavailable()
    }
    LaunchedEffect(playing, index) {
        val home = AerialFormats.forWallpaper(context)
        if (playing && overLive && home != quality) AerialStream.prepareSeek(context, film, home, aerialsOverHttp)
    }

    AndroidView(
        modifier = Modifier.fillMaxSize(),
        factory = { ctx ->
            FilmSlot(ctx).also {
                it.surface.holder.addCallback(object : SurfaceHolder.Callback {
                    override fun surfaceCreated(holder: SurfaceHolder) = DiagLog.i("film surface created")
                    override fun surfaceChanged(holder: SurfaceHolder, format: Int, width: Int, height: Int) = Unit
                    override fun surfaceDestroyed(holder: SurfaceHolder) = DiagLog.i("film surface destroyed")
                })
                player.setVideoSurfaceView(it.surface)
            }
        },
        onRelease = { player.clearVideoSurfaceView(it.surface) },
    )
    Box(Modifier.fillMaxSize().graphicsLayer { alpha = veil }.background(Color.Black))
    Labels(if (playing) caption ?: film.captionAt(((if (index == 0) firstAtMs else 0L) / 1000).toInt()) else null, now, shade = false)
}

private const val DV_LIFT_MS = 400

private const val PREPARED_SLACK_MS = 6_000L

private const val RETRY_MS = 1_500L

private const val STALL_MS = 8_000L

private val DECODER_ERRORS = PlaybackException.ERROR_CODE_DECODER_INIT_FAILED..PlaybackException.ERROR_CODE_DECODING_FORMAT_UNSUPPORTED

@Composable
private fun ClockSaver(apps: List<AppEntry>, now: LocalDateTime, plain: Boolean = false, nightTint: Boolean = false) {
    val minute = now.withSecond(0).withNano(0)
    val scene = remember(minute, apps.size, Wallpapers.backdrop) {
        val rnd = Random(minute.hashCode())
        Scene(
            light = if (plain) null else Wallpapers.backdrop ?: apps.takeIf { it.isNotEmpty() }?.get(rnd.nextInt(apps.size))?.art?.backdrop,
            x = rnd.nextFloat(),
            y = rnd.nextFloat(),
        )
    }
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val w = maxWidth
        val h = maxHeight
        Dissolve(targetState = scene.light, durationMs = 2400, easing = Motion.EaseInOut, modifier = Modifier.fillMaxSize(), label = "clock-light") { light ->
            Canvas(Modifier.fillMaxSize()) {
                drawRect(Color.Black)
                if (light != null) {
                    drawImage(light, dstSize = IntSize(size.width.roundToInt(), size.height.roundToInt()), filterQuality = FilterQuality.Low, alpha = 0.75f)
                }
            }
        }
        Crossfade(targetState = scene, animationSpec = tween(2400, easing = Motion.EaseInOut), label = "clock-scene") { s ->
            Box(Modifier.fillMaxSize()) {
                Column(
                    Modifier.offset(
                        x = 64.dp + (w - 64.dp * 2 - 420.dp) * s.x,
                        y = 56.dp + (h - 56.dp * 2 - 170.dp) * s.y,
                    ),
                ) { ShelfClock(now = now, saving = true, nightTint = nightTint) }
            }
        }
    }
}

private data class Scene(val light: ImageBitmap?, val x: Float, val y: Float)

@Composable
private fun TrendingSaver(now: LocalDateTime, skips: ScreensaverSkips) {
    val context = LocalContext.current
    val steps = skips.steps
    val items = TmdbTrending.items
    val density = LocalDensity.current
    val infoSlidePx = with(density) { 28.dp.toPx() }
    var saverDir by remember { mutableStateOf(1) }
    LaunchedEffect(Unit) {
        TmdbTrending.init(context)
        TmdbTrending.refreshIfStale()
    }
    LaunchedEffect(items.size) {
        if (items.isNotEmpty() && TmdbTrending.currentIndex >= items.size) TmdbTrending.currentIndex = 0
    }
    LaunchedEffect(TmdbTrending.currentIndex, items.size) {
        if (items.size <= 1) return@LaunchedEffect
        delay(8_000)
        saverDir = 1
        TmdbTrending.currentIndex = (TmdbTrending.currentIndex + 1) % items.size
    }
    LaunchedEffect(steps) {
        steps.collect { step ->
            val count = TmdbTrending.items.size
            if (count > 0) {
                saverDir = if (step >= 0) 1 else -1
                TmdbTrending.currentIndex = (TmdbTrending.currentIndex + step).mod(count)
            }
        }
    }
    LaunchedEffect(skips) {
        skips.trailerRequests.collect {
            if (!AerialSettings.isChinaMode) {
                TmdbTrending.playCurrentTrailer(context)
            }
        }
    }
    if (!com.acplus.tv.tmdb.TmdbPosterWall.hasKey(context)) {
        Box(Modifier.fillMaxSize().background(Color.Black), contentAlignment = Alignment.Center) {
            BasicText(
                text = androidx.compose.ui.res.stringResource(com.acplus.tv.R.string.ss_tmdb_no_key),
                style = Type.LargeTitle.copy(color = Color.White.copy(alpha = 0.85f)),
            )
        }
        return
    }
    if (items.isEmpty()) {
        Box(Modifier.fillMaxSize().background(Color.Black))
        return
    }
    val index = TmdbTrending.currentIndex.coerceIn(items.indices)
    val item = items[index]
    val slide = rememberTrendingSlideState(item, index, infoSlidePx)

    LaunchedEffect(item) {
        slide.sync(item, index)
    }
    LaunchedEffect(index, item.backdropUrl) {
        slide.advance(items, index, saverDir)
    }
    val displayedItem = slide.displayedItem
    Box(Modifier.fillMaxSize().background(Color.Black)) {
        TrendingSlideImages(slide)
        val drift = saverDrift(now)
        Column(
            Modifier.align(Alignment.BottomStart)
                .padding(start = 45.dp, end = 160.dp, bottom = 44.dp)
                .graphicsLayer {
                    val d = drift()
                    translationX = d.x.toPx() + slide.infoX.value
                    translationY = -d.y.toPx()
                    alpha = slide.infoAlpha.value
                },
        ) {
            HeroInfo(
                item = displayedItem,
                showTrailerHint = !AerialSettings.isChinaMode,
                dotsTotal = items.size,
                dotsIndex = index,
            )
        }
        Labels(caption = null, now = now, showTime = true, shade = false)
    }
}

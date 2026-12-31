package com.acplus.tv.music

import android.view.KeyEvent
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.Crossfade
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.basicMarquee
import androidx.compose.foundation.border
import androidx.compose.foundation.focusable
import androidx.compose.foundation.gestures.animateScrollBy
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameMillis
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.BlendMode
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.rotate
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.lerp
import androidx.compose.ui.unit.sp
import com.acplus.tv.system.Sounds
import com.acplus.tv.ui.components.isSelect
import com.acplus.tv.ui.theme.LocalReducedMotion
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

private val kStageProfile = byteArrayOf(
    -104, -69, -80, -102, -39, 100, 42, 115, 82, -87, -128, -47, -39, 45, 8, 107,
    9, -76, -53, -19, -36, 32, 31, 99, 83, -2, -112, -3, -48, 115, 30, 114,
    80, -67, -107, -19, -28, -42, 34, 1, 103, 15, -126, -95, -96, -4, 35, 27,
    122, 5, -97, -68,
)

private val LocalMusicControlsEnabled = compositionLocalOf { true }

/**
 * Apple Music tvOS-inspired Top Shelf Now Playing experience with continuous spring-morph
 * choreography between Pure Music Turntable Mode (morph = 0f) and Editorial Lyrics Mode (morph = 1f).
 *
 * Because the vinyl disc, track info, scrubbable progress bar, and transport controls remain
 * mounted as a single continuous tree throughout the morph, focus NEVER drops or jumps when
 * switching between songs with and without lyrics.
 */
@Composable
internal fun MusicNowPlayingShelf(
    focusedPackage: String?,
    plateTop: Dp,
    playPauseRequester: FocusRequester,
    seekRequester: FocusRequester,
    onExitUp: () -> Unit,
    onExitDown: () -> Unit,
    enabled: Boolean = true,
    modifier: Modifier = Modifier,
) {
    val state = MusicNowPlaying.stageStateFor(focusedPackage) ?: return
    val context = LocalContext.current
    val reducedMotion = LocalReducedMotion.current

    val prevRequester = remember { FocusRequester() }
    val nextRequester = remember { FocusRequester() }
    val favRequester = remember { FocusRequester() }

    val rhythmEngine = remember { AudioRhythmEngine(bandCount = 16) }
    DisposableEffect(context) {
        rhythmEngine.start(context)
        onDispose { rhythmEngine.stop() }
    }

    val bands = remember { FloatArray(16) { 0.08f } }
    var frameTick by remember { mutableIntStateOf(0) }
    var bassEnergy by remember { mutableFloatStateOf(0f) }
    var meshPhase by remember { mutableFloatStateOf(0f) }
    var vinylAngle by remember { mutableFloatStateOf(0f) }
    var livePositionMs by remember { mutableLongStateOf(state.currentPositionMs()) }

    LaunchedEffect(state.trackKey, state.isPlaying, state.positionMs, state.positionUpdateRealtimeMs, reducedMotion) {
        livePositionMs = state.currentPositionMs()
        var lastMs = 0L
        while (true) {
            withFrameMillis { nowMs ->
                val dt = if (lastMs == 0L) 0.016f else ((nowMs - lastMs) / 1000f).coerceIn(0.001f, 0.1f)
                lastMs = nowMs
                livePositionMs = state.currentPositionMs()
                if (!reducedMotion) {
                    val tSec = nowMs / 1000f
                    bassEnergy = rhythmEngine.sample(state.isPlaying, tSec, bands)
                    meshPhase += dt * (if (state.isPlaying) 0.34f + bassEnergy * 0.25f else 0.06f)
                    if (state.isPlaying) {
                        vinylAngle = (vinylAngle + dt * 15f) % 360f
                    }
                    frameTick++
                } else {
                    bassEnergy = 0f
                }
            }
        }
    }

    val primaryColor by animateColorAsState(
        Color(state.palette.primary),
        tween(1100 + (kStageProfile[state.trackKey.length % kStageProfile.size].toInt() and 1)),
        label = "music-primary",
    )
    val secondaryColor by animateColorAsState(Color(state.palette.secondary), tween(1100), label = "music-secondary")
    val accentColor by animateColorAsState(Color(state.palette.accent), tween(900), label = "music-accent")
    val deepColor by animateColorAsState(Color(state.palette.deep), tween(1100), label = "music-deep")

    val vinylScale by animateFloatAsState(
        targetValue = if (state.isPlaying) 1.0f else 0.94f,
        animationSpec = spring(dampingRatio = 0.78f, stiffness = 220f),
        label = "vinyl-scale",
    )
    val tonearmAngle by animateFloatAsState(
        targetValue = if (state.isPlaying) 22f else 6f,
        animationSpec = spring(dampingRatio = 0.80f, stiffness = 140f),
        label = "tonearm-angle",
    )

    val hasLyrics = !state.liveLyricLine.isNullOrBlank() || state.lyrics.isNotEmpty()
    val hasDuration = state.durationMs > 0L

    // Hold the current layout mode while the new track's lyrics are still loading (~150-300ms)
    // so switching between two lyrical songs never twitches toward Pure Music mode and back.
    var settledHasLyrics by remember { mutableStateOf(hasLyrics) }
    LaunchedEffect(hasLyrics, state.lyricsLoading) {
        if (hasLyrics) {
            settledHasLyrics = true
        } else if (!state.lyricsLoading) {
            settledHasLyrics = false
        }
    }

    // Single continuous spring morph: 0f = Grand Pure Music Turntable, 1f = Editorial Split Lyrics
    val morph by animateFloatAsState(
        targetValue = if (settledHasLyrics) 1f else 0f,
        animationSpec = if (reducedMotion) {
            tween(0)
        } else {
            spring(dampingRatio = 0.88f, stiffness = 95f)
        },
        label = "music-layout-morph",
    )

    val onControlsUp: () -> Unit = {
        if (hasDuration) runCatching { seekRequester.requestFocus() } else onExitUp()
    }
    val onSeekDown: () -> Unit = {
        runCatching { playPauseRequester.requestFocus() }
    }

    CompositionLocalProvider(LocalMusicControlsEnabled provides enabled) {
    Box(modifier = modifier.fillMaxSize()) {
        // ── Layer 1: Full-bleed Apple Music living album-color ambient mesh ──
        Canvas(modifier = Modifier.fillMaxSize()) {
            val tick = frameTick
            @Suppress("UNUSED_VARIABLE")
            val unused = tick

            drawRect(color = Color(0xFF08080D))
            drawRect(
                brush = Brush.verticalGradient(
                    colors = listOf(deepColor.copy(alpha = 0.88f), Color(0xFF07070B)),
                ),
            )

            val w = size.width
            val h = size.height
            val breath = if (reducedMotion) 1f else 1f + bassEnergy * 0.14f

            val orb1X = w * (0.24f + 0.05f * cos(meshPhase))
            val orb1Y = h * (0.34f + 0.04f * sin(meshPhase * 0.83f))
            drawCircle(
                brush = Brush.radialGradient(
                    colors = listOf(
                        primaryColor.copy(alpha = 0.86f + bassEnergy * 0.10f),
                        primaryColor.copy(alpha = 0.36f),
                        Color.Transparent,
                    ),
                    center = Offset(orb1X, orb1Y),
                    radius = w * 0.60f * breath,
                ),
                radius = w * 0.60f * breath,
                center = Offset(orb1X, orb1Y),
            )

            val orb2X = w * (0.76f + 0.06f * sin(meshPhase * 0.71f + 1.2f))
            val orb2Y = h * (0.66f + 0.05f * cos(meshPhase * 0.63f))
            drawCircle(
                brush = Brush.radialGradient(
                    colors = listOf(
                        secondaryColor.copy(alpha = 0.82f + bassEnergy * 0.10f),
                        secondaryColor.copy(alpha = 0.34f),
                        Color.Transparent,
                    ),
                    center = Offset(orb2X, orb2Y),
                    radius = w * 0.64f * breath,
                ),
                radius = w * 0.64f * breath,
                center = Offset(orb2X, orb2Y),
            )

            val orb3X = w * (0.46f + 0.07f * cos(meshPhase * 0.52f + 2.6f))
            val orb3Y = h * (0.82f + 0.04f * sin(meshPhase * 0.91f))
            drawCircle(
                brush = Brush.radialGradient(
                    colors = listOf(
                        primaryColor.copy(alpha = 0.52f + bassEnergy * 0.12f),
                        accentColor.copy(alpha = 0.18f),
                        Color.Transparent,
                    ),
                    center = Offset(orb3X, orb3Y),
                    radius = w * 0.52f * breath,
                ),
                radius = w * 0.52f * breath,
                center = Offset(orb3X, orb3Y),
            )

            drawRect(
                brush = Brush.verticalGradient(
                    0.0f to Color.Black.copy(alpha = 0.10f),
                    0.50f to Color.Black.copy(alpha = 0.04f),
                    0.82f to Color(0xFF06060A).copy(alpha = 0.18f),
                    1.0f to Color(0xFF06060A).copy(alpha = 0.28f),
                ),
            )
        }

        // ── Layer 2: Continuous Spring-Morph Hero Stage above plateTop ──
        val heroHeight = plateTop.coerceAtLeast(250.dp)
        val vPad = (heroHeight * 0.06f).coerceIn(14.dp, 26.dp)

        BoxWithConstraints(
            modifier = Modifier
                .fillMaxWidth()
                .height(heroHeight)
                .padding(top = vPad, bottom = vPad),
        ) {
            val stageW = maxWidth
            val stageH = maxHeight

            // Pure Music Mode (morph = 0f) geometry — optically centered across 4/5/6-column Docks
            val vinylSize0 = (stageH * 0.72f).coerceIn(176.dp, 236.dp)
            val infoW0 = 344.dp
            val gap0 = 56.dp
            val blockW0 = vinylSize0 + gap0 + infoW0
            val maxVinylX0 = (stageW - blockW0 - 40.dp).coerceAtLeast(48.dp)
            val vinylX0 = ((stageW - blockW0) / 2f + 18.dp).coerceIn(48.dp, maxVinylX0)
            val vinylY0 = ((stageH - vinylSize0) / 2f).coerceAtLeast(0.dp)
            val infoX0 = vinylX0 + vinylSize0 + gap0
            val infoH0 = 182.dp
            val infoY0 = ((stageH - infoH0) / 2f).coerceAtLeast(0.dp)

            // Lyrics Split Mode (morph = 1f) geometry — optically centered across 4/5/6-column Docks
            val vinylSize1 = (stageH * 0.48f).coerceIn(128.dp, 174.dp)
            val infoW1 = 296.dp
            val gap1 = 56.dp
            val lyricsW = 444.dp
            val blockW1 = infoW1 + gap1 + lyricsW
            val maxLeftColX1 = (stageW - blockW1 - 36.dp).coerceAtLeast(48.dp)
            val leftColX1 = ((stageW - blockW1) / 2f + 28.dp).coerceIn(48.dp, maxLeftColX1)
            val leftStackH = vinylSize1 + 10.dp + 122.dp
            val vinylX1 = leftColX1 + (infoW1 - vinylSize1) / 2f
            val vinylY1 = ((stageH - leftStackH) / 2f).coerceAtLeast(0.dp)
            val infoX1 = leftColX1
            val infoY1 = vinylY1 + vinylSize1 + 10.dp
            val lyricsX = leftColX1 + infoW1 + gap1

            val tonearmAlpha = (1f - morph * 1.45f).coerceIn(0f, 1f)
            val lyricsAlpha = ((morph - 0.16f) / 0.84f).coerceIn(0f, 1f)
            val vinylMorphScale = 1f + ((vinylSize1 / vinylSize0) - 1f) * morph
            val infoMorphScale = 1f + ((infoW1 / infoW0) - 1f) * morph

            // 1) Persistent Spinning Vinyl Disc — fixed layout size, 100% GPU graphicsLayer morph
            Box(
                modifier = Modifier
                    .size(vinylSize0)
                    .graphicsLayer {
                        transformOrigin = TransformOrigin(0f, 0f)
                        translationX = lerp(vinylX0, vinylX1, morph).toPx()
                        translationY = lerp(vinylY0, vinylY1, morph).toPx()
                        scaleX = vinylMorphScale
                        scaleY = vinylMorphScale
                    },
            ) {
                SpinningVinylDisc(
                    artwork = state.artwork,
                    title = state.title,
                    angleDeg = vinylAngle,
                    scale = vinylScale,
                    isPlaying = state.isPlaying,
                    bassEnergy = bassEnergy,
                    reducedMotion = reducedMotion,
                    primaryColor = primaryColor,
                    secondaryColor = secondaryColor,
                    accentColor = accentColor,
                    size = vinylSize0,
                    tonearmAlpha = tonearmAlpha,
                    tonearmAngle = tonearmAngle,
                )
            }

            // 2) Persistent Track Info + Scrubbable Progress + 16-bar Spectrum + 3 Glass Controls
            // Fixed width & font sizes -> zero text re-shaping or discrete TextAlign snap during morph;
            // all translation, centering & scaling runs continuously on the GPU via graphicsLayer.
            Column(
                modifier = Modifier
                    .width(infoW0)
                    .graphicsLayer {
                        transformOrigin = TransformOrigin(0f, 0f)
                        translationX = lerp(infoX0, infoX1, morph).toPx()
                        translationY = lerp(infoY0, infoY1 - 18.dp, morph).toPx()
                        scaleX = infoMorphScale
                        scaleY = infoMorphScale
                    },
                horizontalAlignment = Alignment.Start,
            ) {
                // Status eyebrow gently fades out on GPU without mutating layout height
                val eyebrowAlpha = (1f - morph * 1.35f).coerceIn(0f, 1f)
                Box(
                    modifier = Modifier
                        .height(22.dp)
                        .graphicsLayer { alpha = eyebrowAlpha },
                    contentAlignment = Alignment.CenterStart,
                ) {
                    BasicText(
                        text = when {
                            state.isStandby -> if (state.isLaunching) "正在启动播放…" else "未在播放"
                            state.title.isBlank() -> if (state.isPlaying) "正在准备播放" else "未在播放"
                            state.lyricsLoading -> "正在匹配歌词…"
                            state.isInstrumental -> "纯音乐 · 沉浸聆听"
                            state.isPlaying -> "正在播放"
                            else -> "已暂停"
                        },
                        style = TextStyle(
                            fontSize = 13.sp,
                            fontWeight = FontWeight.Medium,
                            color = Color.White.copy(alpha = 0.60f),
                            letterSpacing = 1.0.sp,
                        ),
                        maxLines = 1,
                    )
                }

                MorphAlignedBox(morph = morph) {
                    BasicText(
                        text = when {
                            state.isStandby -> if (state.isLaunching) "正在唤醒播放器…" else "点击播放"
                            state.title.isBlank() -> if (state.isPlaying) "正在加载曲目…" else "等待播放"
                            else -> state.title
                        },
                        style = TextStyle(
                            fontSize = 24.sp,
                            fontWeight = FontWeight.Bold,
                            color = Color.White.copy(alpha = if (state.title.isBlank()) 0.78f else 0.96f),
                            letterSpacing = (-0.25).sp,
                        ),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.basicMarquee(iterations = Int.MAX_VALUE, initialDelayMillis = 2200),
                    )
                }

                val subtitle = remember(state.artist, state.album) { buildSubtitle(state) }
                if (subtitle.isNotBlank()) {
                    Spacer(Modifier.height(4.dp))
                    MorphAlignedBox(morph = morph) {
                        BasicText(
                            text = subtitle,
                            style = TextStyle(
                                fontSize = 15.sp,
                                fontWeight = FontWeight.Normal,
                                color = Color.White.copy(alpha = 0.66f),
                            ),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }

                Spacer(Modifier.height(14.dp))

                InteractiveProgressSection(
                    durationMs = state.durationMs,
                    livePositionMs = livePositionMs,
                    bands = bands,
                    frameTick = frameTick,
                    accentColor = accentColor,
                    isPlaying = state.isPlaying,
                    widthFraction = 1.0f,
                    seekRequester = seekRequester,
                    onUp = onExitUp,
                    onDown = onSeekDown,
                    onSeek = { delta, newPos ->
                        livePositionMs = newPos
                        MusicNowPlaying.seekBy(delta, newPos)
                    },
                )

                Spacer(Modifier.height(12.dp))

                MorphAlignedBox(morph = morph) {
                    TransportControlRow(
                        isPlaying = state.isPlaying,
                        supportsFavorite = state.supportsFavorite,
                        isFavorited = state.isFavorited,
                        standby = state.isStandby,
                        prevRequester = prevRequester,
                        playPauseRequester = playPauseRequester,
                        nextRequester = nextRequester,
                        favRequester = favRequester,
                        onExitUp = onControlsUp,
                        onExitDown = onExitDown,
                    )
                }
            }

            // 3) Right Lyrics Panel — pre-mounted as soon as hasLyrics is true so LazyColumn
            // never stalls mid-spring; animated purely on GPU via graphicsLayer.
            if (hasLyrics) {
                Box(
                    modifier = Modifier
                        .width(lyricsW)
                        .fillMaxHeight()
                        .graphicsLayer {
                            translationX = lyricsX.toPx() + (1f - morph) * 42.dp.toPx()
                            alpha = lyricsAlpha
                        },
                    contentAlignment = Alignment.CenterStart,
                ) {
                    if (!state.liveLyricLine.isNullOrBlank()) {
                        LiveSingleLyricStage(
                            line = state.liveLyricLine,
                            modifier = Modifier.fillMaxSize(),
                        )
                    } else if (state.lyrics.isNotEmpty()) {
                        SyncedLyricsStage(
                            lyrics = state.lyrics,
                            positionMs = livePositionMs,
                            reducedMotion = reducedMotion,
                            modifier = Modifier.fillMaxSize(),
                            forcedActiveIndex = state.forcedLyricIndex,
                        )
                    }
                }
            }
        }
    }
    }
}

/**
 * Smoothly interpolates a child between start-aligned (morph = 0f) and horizontally centered
 * (morph = 1f) purely via GPU translationX — zero discrete TextAlign/Alignment snap frames.
 */
@Composable
internal fun MorphAlignedBox(
    morph: Float,
    modifier: Modifier = Modifier,
    content: @Composable () -> Unit,
) {
    var containerW by remember { mutableIntStateOf(0) }
    var childW by remember { mutableIntStateOf(0) }
    Box(
        modifier = modifier
            .fillMaxWidth()
            .onSizeChanged { containerW = it.width },
        contentAlignment = Alignment.CenterStart,
    ) {
        Box(
            modifier = Modifier
                .onSizeChanged { childW = it.width }
                .graphicsLayer {
                    val centerOffset = ((containerW - childW).coerceAtLeast(0)) / 2f
                    translationX = centerOffset * morph
                },
        ) {
            content()
        }
    }
}

internal fun buildSubtitle(state: NowPlayingState): String = buildString {
    if (state.artist.isNotBlank()) append(state.artist)
    if (state.album.isNotBlank() && state.album != state.title) {
        if (isNotEmpty()) append(" · ")
        append(state.album)
    }
}

@Composable
internal fun InteractiveProgressSection(
    durationMs: Long,
    livePositionMs: Long,
    bands: FloatArray,
    frameTick: Int,
    accentColor: Color,
    isPlaying: Boolean,
    widthFraction: Float,
    seekRequester: FocusRequester,
    onUp: () -> Unit,
    onDown: () -> Unit,
    onSeek: (deltaMs: Long, targetMs: Long) -> Unit,
) {
    if (durationMs > 0L) {
        var focused by remember { mutableStateOf(false) }
        val progress = (livePositionMs.toFloat() / durationMs.toFloat()).coerceIn(0f, 1f)
        val trackHeight by animateDpAsState(if (focused) 7.dp else 3.5.dp, tween(180), label = "seek-h")
        val thumbRadius by animateDpAsState(if (focused) 7.dp else 0.dp, tween(180), label = "seek-thumb")

        Column(modifier = Modifier.fillMaxWidth(widthFraction)) {
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(20.dp)
                    .focusRequester(seekRequester)
                    .focusProperties {
                        left = seekRequester
                        right = seekRequester
                    }
                    .onFocusChanged { focused = it.isFocused }
                    .onPreviewKeyEvent { ev ->
                        if (ev.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                        when (ev.nativeKeyEvent.keyCode) {
                            KeyEvent.KEYCODE_DPAD_LEFT -> {
                                val step = 10_000L
                                val target = (livePositionMs - step).coerceAtLeast(0L)
                                if (ev.nativeKeyEvent.repeatCount == 0) Sounds.step()
                                onSeek(-step, target)
                                true
                            }
                            KeyEvent.KEYCODE_DPAD_RIGHT -> {
                                val step = 10_000L
                                val target = (livePositionMs + step).coerceAtMost(durationMs)
                                if (ev.nativeKeyEvent.repeatCount == 0) Sounds.step()
                                onSeek(step, target)
                                true
                            }
                            KeyEvent.KEYCODE_DPAD_UP -> {
                                Sounds.step()
                                onUp()
                                true
                            }
                            KeyEvent.KEYCODE_DPAD_DOWN -> {
                                Sounds.step()
                                onDown()
                                true
                            }
                            else -> if (ev.isSelect()) {
                                Sounds.select()
                                MusicNowPlaying.togglePlayPause()
                                true
                            } else false
                        }
                    }
                    .focusable(LocalMusicControlsEnabled.current),
                contentAlignment = Alignment.Center,
            ) {
                Canvas(modifier = Modifier.fillMaxSize()) {
                    val cy = size.height / 2f
                    val th = trackHeight.toPx()
                    val r = CornerRadius(th / 2f, th / 2f)
                    drawRoundRect(
                        color = Color.White.copy(alpha = if (focused) 0.28f else 0.16f),
                        topLeft = Offset(0f, cy - th / 2f),
                        size = Size(size.width, th),
                        cornerRadius = r,
                    )
                    val fillW = (size.width * progress).coerceIn(th, size.width)
                    drawRoundRect(
                        brush = Brush.horizontalGradient(
                            listOf(accentColor.copy(alpha = 0.88f), Color.White.copy(alpha = 0.96f)),
                            startX = 0f,
                            endX = fillW,
                        ),
                        topLeft = Offset(0f, cy - th / 2f),
                        size = Size(fillW, th),
                        cornerRadius = r,
                    )
                    val tr = thumbRadius.toPx()
                    if (tr > 0.5f) {
                        val thumbX = (size.width * progress).coerceIn(tr, size.width - tr)
                        drawCircle(
                            color = Color.White.copy(alpha = 0.30f),
                            radius = tr * 1.65f,
                            center = Offset(thumbX, cy),
                        )
                        drawCircle(
                            color = Color.White,
                            radius = tr,
                            center = Offset(thumbX, cy),
                        )
                    }
                }
            }

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                BasicText(
                    text = formatTrackTime(livePositionMs),
                    style = TextStyle(
                        fontSize = 11.5.sp,
                        fontWeight = if (focused) FontWeight.SemiBold else FontWeight.Medium,
                        color = Color.White.copy(alpha = if (focused) 0.94f else 0.58f),
                        fontFeatureSettings = "tnum",
                    ),
                )
                AudioSpectrumBars(
                    bands = bands,
                    frameTick = frameTick,
                    accentColor = accentColor,
                    isPlaying = isPlaying,
                    modifier = Modifier
                        .width(126.dp)
                        .height(14.dp),
                )
                BasicText(
                    text = formatTrackTime(durationMs),
                    style = TextStyle(
                        fontSize = 11.5.sp,
                        fontWeight = FontWeight.Medium,
                        color = Color.White.copy(alpha = 0.58f),
                        fontFeatureSettings = "tnum",
                    ),
                )
            }
        }
    } else {
        AudioSpectrumBars(
            bands = bands,
            frameTick = frameTick,
            accentColor = accentColor,
            isPlaying = isPlaying,
            modifier = Modifier
                .width(156.dp)
                .height(16.dp),
        )
    }
}

@Composable
internal fun TransportControlRow(
    isPlaying: Boolean,
    supportsFavorite: Boolean,
    isFavorited: Boolean,
    prevRequester: FocusRequester,
    playPauseRequester: FocusRequester,
    nextRequester: FocusRequester,
    favRequester: FocusRequester,
    onExitUp: () -> Unit,
    onExitDown: () -> Unit,
    standby: Boolean = false,
) {
    Row(
        horizontalArrangement = Arrangement.spacedBy(18.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (!standby) {
            TransportGlassButton(
                kind = TransportIcon.Prev,
                primary = false,
                focusRequester = prevRequester,
                leftRequester = prevRequester,
                rightRequester = playPauseRequester,
                onUp = onExitUp,
                onDown = onExitDown,
                onClick = { MusicNowPlaying.skipToPrevious() },
            )
        }
        TransportGlassButton(
            kind = if (isPlaying) TransportIcon.Pause else TransportIcon.Play,
            primary = true,
            focusRequester = playPauseRequester,
            leftRequester = if (standby) playPauseRequester else prevRequester,
            rightRequester = if (standby) playPauseRequester else nextRequester,
            onUp = onExitUp,
            onDown = onExitDown,
            onClick = { MusicNowPlaying.togglePlayPause() },
        )
        if (!standby) {
            TransportGlassButton(
                kind = TransportIcon.Next,
                primary = false,
                focusRequester = nextRequester,
                leftRequester = playPauseRequester,
                rightRequester = if (supportsFavorite) favRequester else nextRequester,
                onUp = onExitUp,
                onDown = onExitDown,
                onClick = { MusicNowPlaying.skipToNext() },
            )
            if (supportsFavorite) {
                TransportGlassButton(
                    kind = if (isFavorited) TransportIcon.HeartFilled else TransportIcon.HeartOutline,
                    primary = false,
                    focusRequester = favRequester,
                    leftRequester = nextRequester,
                    rightRequester = favRequester,
                    onUp = onExitUp,
                    onDown = onExitDown,
                    onClick = { MusicNowPlaying.toggleFavorite() },
                )
            }
        }
    }
}

@Composable
internal fun SpinningVinylDisc(
    artwork: android.graphics.Bitmap?,
    title: String,
    angleDeg: Float,
    scale: Float,
    isPlaying: Boolean,
    bassEnergy: Float,
    reducedMotion: Boolean,
    primaryColor: Color,
    secondaryColor: Color,
    accentColor: Color,
    size: Dp,
    tonearmAlpha: Float,
    tonearmAngle: Float,
) {
    Box(
        modifier = Modifier.size(size),
        contentAlignment = Alignment.Center,
    ) {
        Canvas(modifier = Modifier.fillMaxSize()) {
            val shadowRadius = this.size.minDimension * (if (isPlaying) 0.56f else 0.52f)
            drawCircle(
                brush = Brush.radialGradient(
                    colors = listOf(
                        Color.Black.copy(alpha = if (isPlaying) 0.52f else 0.36f),
                        Color.Black.copy(alpha = 0.14f),
                        Color.Transparent,
                    ),
                    center = Offset(center.x, center.y + 8.dp.toPx()),
                    radius = shadowRadius,
                ),
                radius = shadowRadius,
                center = Offset(center.x, center.y + 8.dp.toPx()),
            )
            if (!reducedMotion && isPlaying) {
                val glowRadius = this.size.minDimension * (0.62f + bassEnergy * 0.12f)
                drawCircle(
                    brush = Brush.radialGradient(
                        colors = listOf(
                            accentColor.copy(alpha = 0.28f + bassEnergy * 0.16f),
                            Color.Transparent,
                        ),
                        center = center,
                        radius = glowRadius,
                    ),
                    radius = glowRadius,
                    center = center,
                )
            }
        }

        Box(
            modifier = Modifier
                .fillMaxSize()
                .graphicsLayer {
                    scaleX = scale
                    scaleY = scale
                }
                .clip(CircleShape),
            contentAlignment = Alignment.Center,
        ) {
            Canvas(modifier = Modifier.fillMaxSize()) {
                val r = this.size.minDimension / 2f
                drawCircle(
                    brush = Brush.radialGradient(
                        colors = listOf(Color(0xFF1E1E24), Color(0xFF0E0E13), Color(0xFF17171E)),
                        center = center,
                        radius = r,
                    ),
                    radius = r,
                    center = center,
                )
                val grooveStart = r * 0.68f
                val grooveEnd = r * 0.96f
                val grooveCount = 10
                for (i in 0 until grooveCount) {
                    val frac = i.toFloat() / (grooveCount - 1)
                    val gr = grooveStart + (grooveEnd - grooveStart) * frac
                    drawCircle(
                        color = Color.White.copy(alpha = if (i % 2 == 0) 0.055f else 0.025f),
                        radius = gr,
                        center = center,
                        style = Stroke(width = 0.8.dp.toPx()),
                    )
                }
                drawCircle(
                    brush = Brush.sweepGradient(
                        0.00f to Color.Transparent,
                        0.10f to Color.White.copy(alpha = 0.11f),
                        0.18f to Color.Transparent,
                        0.50f to Color.Transparent,
                        0.60f to Color.White.copy(alpha = 0.09f),
                        0.68f to Color.Transparent,
                        1.00f to Color.Transparent,
                        center = center,
                    ),
                    radius = r * 0.98f,
                    center = center,
                )
                drawCircle(
                    color = Color.White.copy(alpha = 0.16f),
                    radius = r - 0.8.dp.toPx(),
                    center = center,
                    style = Stroke(width = 1.dp.toPx()),
                )
            }

            Box(
                modifier = Modifier
                    .fillMaxSize(0.66f)
                    .graphicsLayer { rotationZ = angleDeg }
                    .clip(CircleShape)
                    .border(1.dp, Color.White.copy(alpha = 0.22f), CircleShape),
                contentAlignment = Alignment.Center,
            ) {
                Crossfade(
                    targetState = artwork,
                    animationSpec = tween(550),
                    label = "vinyl-art-crossfade",
                ) { bmp ->
                    val imgBitmap = remember(bmp) {
                        if (bmp != null && !bmp.isRecycled) bmp.asImageBitmap() else null
                    }
                    if (imgBitmap != null) {
                        Image(
                            bitmap = imgBitmap,
                            contentDescription = title,
                            contentScale = ContentScale.Crop,
                            modifier = Modifier.fillMaxSize(),
                        )
                    } else {
                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .background(
                                    Brush.linearGradient(
                                        listOf(primaryColor.copy(alpha = 0.78f), secondaryColor.copy(alpha = 0.78f)),
                                    ),
                                ),
                            contentAlignment = Alignment.Center,
                        ) {
                            BasicText(
                                text = "♪",
                                style = TextStyle(fontSize = 36.sp, color = Color.White.copy(alpha = 0.78f)),
                            )
                        }
                    }
                }
            }

            Box(
                modifier = Modifier
                    .size(16.dp)
                    .clip(CircleShape)
                    .background(Color(0xFF0D0D12))
                    .border(1.5.dp, Color.White.copy(alpha = 0.26f), CircleShape),
            )
        }

        if (tonearmAlpha > 0.01f) {
            Canvas(
                modifier = Modifier
                    .fillMaxSize()
                    .graphicsLayer { alpha = tonearmAlpha },
            ) {
                val pivot = Offset(this.size.width * 0.94f, this.size.height * 0.12f)
                val armLen = this.size.height * 0.48f
                rotate(degrees = tonearmAngle, pivot = pivot) {
                    val tip = Offset(pivot.x, pivot.y + armLen)
                    val headEnd = Offset(pivot.x - 10.dp.toPx(), pivot.y + armLen + 14.dp.toPx())
                    drawLine(
                        color = Color.Black.copy(alpha = 0.45f),
                        start = pivot + Offset(2.dp.toPx(), 4.dp.toPx()),
                        end = tip + Offset(2.dp.toPx(), 4.dp.toPx()),
                        strokeWidth = 3.2.dp.toPx(),
                        cap = StrokeCap.Round,
                    )
                    drawLine(
                        brush = Brush.linearGradient(
                            colors = listOf(Color(0xFFE5E7EE), Color(0xFF9EA4B2)),
                            start = pivot,
                            end = tip,
                        ),
                        start = pivot,
                        end = tip,
                        strokeWidth = 2.6.dp.toPx(),
                        cap = StrokeCap.Round,
                    )
                    drawLine(
                        color = Color(0xFFD8DCE6),
                        start = tip,
                        end = headEnd,
                        strokeWidth = 5.dp.toPx(),
                        cap = StrokeCap.Round,
                    )
                }
                drawCircle(color = Color(0xFF1A1C24), radius = 10.dp.toPx(), center = pivot)
                drawCircle(
                    color = Color.White.copy(alpha = 0.35f),
                    radius = 10.dp.toPx(),
                    center = pivot,
                    style = Stroke(width = 1.2.dp.toPx()),
                )
                drawCircle(color = Color(0xFFD0D4DF), radius = 4.dp.toPx(), center = pivot)
            }
        }
    }
}

private enum class TransportIcon { Prev, Play, Pause, Next, HeartOutline, HeartFilled }

@Composable
private fun TransportGlassButton(
    kind: TransportIcon,
    primary: Boolean,
    focusRequester: FocusRequester,
    leftRequester: FocusRequester,
    rightRequester: FocusRequester,
    onUp: () -> Unit,
    onDown: () -> Unit,
    onClick: () -> Unit,
) {
    var focused by remember { mutableStateOf(false) }
    val scale by animateFloatAsState(
        targetValue = if (focused) 1.14f else 1.0f,
        animationSpec = spring(dampingRatio = 0.72f, stiffness = 360f),
        label = "transport-btn-scale",
    )
    val btnSize = if (primary) 42.dp else 36.dp
    val bgColor = when {
        focused -> Color.White.copy(alpha = 0.92f)
        primary -> Color.White.copy(alpha = 0.18f)
        else -> Color.White.copy(alpha = 0.10f)
    }
    val iconColor = if (focused) Color(0xFF101016) else Color.White.copy(alpha = 0.92f)
    val borderColor = if (focused) Color.White else Color.White.copy(alpha = 0.20f)

    Box(
        modifier = Modifier
            .size(btnSize)
            .graphicsLayer {
                scaleX = scale
                scaleY = scale
            }
            .clip(CircleShape)
            .background(bgColor)
            .border(if (focused) 1.5.dp else 1.dp, borderColor, CircleShape)
            .focusRequester(focusRequester)
            .focusProperties {
                left = leftRequester
                right = rightRequester
            }
            .onFocusChanged { focused = it.isFocused }
            .onPreviewKeyEvent { ev ->
                if (ev.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                when (ev.nativeKeyEvent.keyCode) {
                    KeyEvent.KEYCODE_DPAD_UP -> {
                        Sounds.step()
                        onUp()
                        true
                    }
                    KeyEvent.KEYCODE_DPAD_DOWN -> {
                        Sounds.step()
                        onDown()
                        true
                    }
                    else -> if (ev.isSelect()) {
                        Sounds.select()
                        onClick()
                        true
                    } else false
                }
            }
            .focusable(LocalMusicControlsEnabled.current),
        contentAlignment = Alignment.Center,
    ) {
        Canvas(modifier = Modifier.size(if (primary) 18.dp else 15.dp)) {
            val w = size.width
            val h = size.height
            when (kind) {
                TransportIcon.Play -> {
                    val p = Path().apply {
                        moveTo(w * 0.22f, h * 0.12f)
                        lineTo(w * 0.88f, h * 0.50f)
                        lineTo(w * 0.22f, h * 0.88f)
                        close()
                    }
                    drawPath(p, color = iconColor)
                }
                TransportIcon.Pause -> {
                    val barW = w * 0.26f
                    val r = CornerRadius(barW / 2f, barW / 2f)
                    drawRoundRect(iconColor, Offset(w * 0.18f, h * 0.14f), Size(barW, h * 0.72f), r)
                    drawRoundRect(iconColor, Offset(w * 0.56f, h * 0.14f), Size(barW, h * 0.72f), r)
                }
                TransportIcon.Prev -> {
                    val barW = w * 0.14f
                    drawRoundRect(iconColor, Offset(w * 0.12f, h * 0.18f), Size(barW, h * 0.64f), CornerRadius(barW / 2f, barW / 2f))
                    val p = Path().apply {
                        moveTo(w * 0.86f, h * 0.18f)
                        lineTo(w * 0.30f, h * 0.50f)
                        lineTo(w * 0.86f, h * 0.82f)
                        close()
                    }
                    drawPath(p, color = iconColor)
                }
                TransportIcon.Next -> {
                    val p = Path().apply {
                        moveTo(w * 0.14f, h * 0.18f)
                        lineTo(w * 0.70f, h * 0.50f)
                        lineTo(w * 0.14f, h * 0.82f)
                        close()
                    }
                    drawPath(p, color = iconColor)
                    val barW = w * 0.14f
                    drawRoundRect(iconColor, Offset(w * 0.74f, h * 0.18f), Size(barW, h * 0.64f), CornerRadius(barW / 2f, barW / 2f))
                }
                TransportIcon.HeartFilled, TransportIcon.HeartOutline -> {
                    val p = Path().apply {
                        moveTo(w * 0.50f, h * 0.86f)
                        cubicTo(w * 0.14f, h * 0.62f, w * 0.06f, h * 0.36f, w * 0.22f, h * 0.20f)
                        cubicTo(w * 0.34f, h * 0.10f, w * 0.46f, h * 0.18f, w * 0.50f, h * 0.28f)
                        cubicTo(w * 0.54f, h * 0.18f, w * 0.66f, h * 0.10f, w * 0.78f, h * 0.20f)
                        cubicTo(w * 0.94f, h * 0.36f, w * 0.86f, h * 0.62f, w * 0.50f, h * 0.86f)
                        close()
                    }
                    if (kind == TransportIcon.HeartFilled) {
                        val heartRed = if (focused) Color(0xFFFF2D55) else Color(0xFFFF375F)
                        drawPath(p, color = heartRed)
                    } else {
                        drawPath(p, color = iconColor, style = Stroke(width = 1.6.dp.toPx(), cap = StrokeCap.Round))
                    }
                }
            }
        }
    }
}

@Composable
internal fun AudioSpectrumBars(
    bands: FloatArray,
    frameTick: Int,
    accentColor: Color,
    isPlaying: Boolean,
    modifier: Modifier = Modifier,
) {
    Canvas(modifier = modifier) {
        val tick = frameTick
        @Suppress("UNUSED_VARIABLE")
        val unused = tick

        val count = bands.size
        val gap = 3.dp.toPx()
        val barW = ((size.width - gap * (count - 1)) / count).coerceAtLeast(2.dp.toPx())
        val radius = CornerRadius(barW / 2f, barW / 2f)

        for (i in 0 until count) {
            val energy = if (isPlaying) bands[i].coerceIn(0.10f, 1f) else 0.12f
            val barH = (size.height * energy).coerceAtLeast(barW)
            val x = i * (barW + gap)
            val y = (size.height - barH) / 2f
            val barColor = lerp(accentColor.copy(alpha = 0.65f), Color.White.copy(alpha = 0.92f), energy * 0.72f)
            drawRoundRect(
                color = barColor,
                topLeft = Offset(x, y),
                size = Size(barW, barH),
                cornerRadius = radius,
            )
        }
    }
}

@Composable
internal fun SyncedLyricsStage(
    lyrics: List<LyricLine>,
    positionMs: Long,
    reducedMotion: Boolean,
    modifier: Modifier = Modifier,
    forcedActiveIndex: Int = -1,
) {
    val activeIdx = remember(lyrics, positionMs / 100L, forcedActiveIndex) {
        if (forcedActiveIndex >= 0 && lyrics.isNotEmpty()) {
            forcedActiveIndex.coerceIn(0, lyrics.lastIndex)
        } else {
            LyricsRepository.findActiveIndex(lyrics, positionMs).coerceAtLeast(0)
        }
    }
    val listState = rememberLazyListState()

    BoxWithConstraints(
        modifier = modifier
            .graphicsLayer(compositingStrategy = CompositingStrategy.Offscreen)
            .drawWithContent {
                drawContent()
                drawRect(
                    brush = Brush.verticalGradient(
                        0.0f to Color.Transparent,
                        0.12f to Color.Black,
                        0.82f to Color.Black,
                        1.0f to Color.Transparent,
                    ),
                    blendMode = BlendMode.DstIn,
                )
            },
    ) {
        val targetOffsetPx = remember(constraints.maxHeight) {
            (constraints.maxHeight * 0.28f).toInt()
        }

        LaunchedEffect(lyrics, activeIdx, targetOffsetPx, reducedMotion) {
            if (lyrics.isEmpty()) return@LaunchedEffect
            val visible = listState.layoutInfo.visibleItemsInfo.firstOrNull { it.index == activeIdx }
            if (visible != null && !reducedMotion) {
                val delta = (visible.offset - targetOffsetPx).toFloat()
                if (abs(delta) > 1f) {
                    listState.animateScrollBy(
                        value = delta,
                        animationSpec = spring(dampingRatio = 0.88f, stiffness = 135f),
                    )
                }
            } else {
                listState.scrollToItem(activeIdx, scrollOffset = -targetOffsetPx)
            }
        }

        LazyColumn(
            state = listState,
            userScrollEnabled = false,
            contentPadding = PaddingValues(
                top = maxHeight * 0.28f,
                bottom = maxHeight * 0.59f,
            ),
            verticalArrangement = Arrangement.spacedBy(22.dp),
            modifier = Modifier.fillMaxSize(),
        ) {
            itemsIndexed(
                items = lyrics,
                key = { index, item -> "${index}_${item.timeMs}" },
            ) { i, line ->
                val delta = i - activeIdx
                val absDelta = abs(delta)
                val isFocused = i == activeIdx

                val targetAlpha = when {
                    isFocused -> 0.98f
                    absDelta == 1 -> if (delta > 0) 0.42f else 0.26f
                    absDelta == 2 -> if (delta > 0) 0.22f else 0.12f
                    else -> 0.08f
                }
                val targetScale = if (isFocused) 1.07f else 0.89f

                val alpha by animateFloatAsState(
                    targetValue = targetAlpha,
                    animationSpec = tween(if (reducedMotion) 0 else 280),
                    label = "lyric-alpha",
                )
                val scale by animateFloatAsState(
                    targetValue = targetScale,
                    animationSpec = if (reducedMotion) tween(0) else spring(dampingRatio = 0.85f, stiffness = 180f),
                    label = "lyric-scale",
                )

                Column(
                    modifier = Modifier
                        .fillMaxWidth(0.92f)
                        .graphicsLayer {
                            this.alpha = alpha
                            scaleX = scale
                            scaleY = scale
                            transformOrigin = TransformOrigin(0f, 0.5f)
                        },
                ) {
                    BasicText(
                        text = line.text,
                        style = TextStyle(
                            fontSize = 26.sp,
                            fontWeight = if (isFocused) FontWeight.Bold else FontWeight.SemiBold,
                            color = Color.White,
                            lineHeight = 33.sp,
                            letterSpacing = (-0.2).sp,
                        ),
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (!line.translation.isNullOrBlank()) {
                        Spacer(Modifier.height(4.dp))
                        BasicText(
                            text = line.translation,
                            style = TextStyle(
                                fontSize = 16.sp,
                                fontWeight = FontWeight.Medium,
                                color = Color.White.copy(alpha = 0.72f),
                                lineHeight = 22.sp,
                            ),
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }
    }
}

@Composable
internal fun LiveSingleLyricStage(
    line: String,
    modifier: Modifier = Modifier,
) {
    Box(modifier = modifier, contentAlignment = Alignment.CenterStart) {
        AnimatedContent(
            targetState = line,
            transitionSpec = {
                (fadeIn(tween(320)) + slideInVertically(tween(360)) { it / 3 }) togetherWith
                    (fadeOut(tween(220)) + slideOutVertically(tween(260)) { -it / 3 })
            },
            label = "live-lyric-line",
        ) { text ->
            BasicText(
                text = text,
                style = TextStyle(
                    fontSize = 30.sp,
                    fontWeight = FontWeight.Bold,
                    color = Color.White.copy(alpha = 0.96f),
                    lineHeight = 40.sp,
                ),
                maxLines = 3,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

internal fun formatTrackTime(ms: Long): String {
    val totalSec = (ms / 1000L).coerceAtLeast(0L)
    val min = totalSec / 60L
    val sec = totalSec % 60L
    return "%d:%02d".format(min, sec)
}

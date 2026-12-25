package com.acplus.tv.music

import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.basicMarquee
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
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
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.lerp
import androidx.compose.ui.unit.sp
import com.acplus.tv.ui.theme.LocalReducedMotion
import kotlinx.coroutines.delay
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import kotlin.math.cos
import kotlin.math.roundToInt
import kotlin.math.sin

private val saverTimeFormat: DateTimeFormatter = DateTimeFormatter.ofPattern("HH:mm")

/** Lets MainActivity.dispatchKeyEvent pass DPAD/OK keys into the interactive Music Screensaver. */
object MusicScreensaverState {
    @Volatile
    var active: Boolean = false
}

/**
 * Automatic full-screen interactive Music Screensaver shown whenever the TV enters screensaver
 * while a background music session is actively playing (zero manual settings required).
 *
 * Uses the exact same visual language and continuous spring-morph choreography as Top Shelf's
 * MusicNowPlayingShelf:
 * - Pure Music Mode (morph = 0f): side-by-side grand turntable + left-aligned info/controls,
 *   centered horizontally & vertically across the full screen.
 * - Lyrics Split Mode (morph = 1f): vinyl + info/controls stacked on left + full-height synced
 *   lyrics on right, optically centered horizontally & vertically across the full screen.
 */
@Composable
internal fun MusicScreensaver(
    now: LocalDateTime,
    active: Boolean = true,
    modifier: Modifier = Modifier,
) {
    val state = MusicNowPlaying.nowPlaying ?: return
    val context = LocalContext.current
    val reducedMotion = LocalReducedMotion.current

    val prevRequester = remember { FocusRequester() }
    val playPauseRequester = remember { FocusRequester() }
    val nextRequester = remember { FocusRequester() }
    val favRequester = remember { FocusRequester() }
    val seekRequester = remember { FocusRequester() }

    DisposableEffect(active) {
        MusicScreensaverState.active = active
        onDispose { MusicScreensaverState.active = false }
    }

    LaunchedEffect(active) {
        if (!active) return@LaunchedEffect
        delay(80L)
        runCatching { playPauseRequester.requestFocus() }
    }

    val rhythmEngine = remember { AudioRhythmEngine(bandCount = 16) }
    DisposableEffect(context) {
        rhythmEngine.start(context)
        onDispose { rhythmEngine.stop() }
    }

    val bands = remember { FloatArray(16) { 0.08f } }
    var frameTick by remember { mutableIntStateOf(0) }
    var bassEnergy by remember { mutableFloatStateOf(0f) }
    var meshPhase by remember { mutableFloatStateOf(0f) }
    var driftPhase by remember { mutableFloatStateOf(0f) }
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
                    meshPhase += dt * (if (state.isPlaying) 0.30f + bassEnergy * 0.22f else 0.05f)
                    driftPhase += dt * 0.07f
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

    val primaryColor by animateColorAsState(Color(state.palette.primary), tween(1200), label = "msaver-primary")
    val secondaryColor by animateColorAsState(Color(state.palette.secondary), tween(1200), label = "msaver-secondary")
    val accentColor by animateColorAsState(Color(state.palette.accent), tween(1000), label = "msaver-accent")
    val deepColor by animateColorAsState(Color(state.palette.deep), tween(1200), label = "msaver-deep")

    val vinylScale by animateFloatAsState(
        targetValue = if (state.isPlaying) 1.0f else 0.94f,
        animationSpec = spring(dampingRatio = 0.78f, stiffness = 220f),
        label = "msaver-vinyl-scale",
    )
    val tonearmAngle by animateFloatAsState(
        targetValue = if (state.isPlaying) 22f else 6f,
        animationSpec = spring(dampingRatio = 0.80f, stiffness = 140f),
        label = "msaver-tonearm",
    )

    val hasLyrics = !state.liveLyricLine.isNullOrBlank() || state.lyrics.isNotEmpty()
    val hasDuration = state.durationMs > 0L

    var settledHasLyrics by remember { mutableStateOf(hasLyrics) }
    LaunchedEffect(hasLyrics, state.lyricsLoading) {
        if (hasLyrics) settledHasLyrics = true
        else if (!state.lyricsLoading) settledHasLyrics = false
    }

    val morph by animateFloatAsState(
        targetValue = if (settledHasLyrics) 1f else 0f,
        animationSpec = if (reducedMotion) tween(0) else spring(dampingRatio = 0.88f, stiffness = 95f),
        label = "msaver-morph",
    )

    val driftX = if (reducedMotion) 0f else sin(driftPhase) * 5f
    val driftY = if (reducedMotion) 0f else cos(driftPhase * 0.73f) * 3.5f

    BoxWithConstraints(modifier = modifier.fillMaxSize()) {
        val stageW = maxWidth
        val stageH = maxHeight

        // ── Layer 1: Full-bleed living album-color ambient mesh ──
        Canvas(modifier = Modifier.fillMaxSize()) {
            val tick = frameTick
            @Suppress("UNUSED_VARIABLE")
            val unused = tick

            drawRect(color = Color(0xFF06060A))
            drawRect(
                brush = Brush.verticalGradient(
                    colors = listOf(deepColor.copy(alpha = 0.92f), Color(0xFF050508)),
                ),
            )

            val w = size.width
            val h = size.height
            val pulse = 1f + bassEnergy * 0.14f

            val orb1 = Offset(
                x = w * (0.24f + 0.10f * cos(meshPhase * 0.68f)),
                y = h * (0.34f + 0.11f * sin(meshPhase * 0.52f)),
            )
            drawCircle(
                brush = Brush.radialGradient(
                    colors = listOf(
                        primaryColor.copy(alpha = (0.58f + bassEnergy * 0.14f).coerceAtMost(0.76f)),
                        primaryColor.copy(alpha = 0.18f),
                        Color.Transparent,
                    ),
                    center = orb1,
                    radius = w * 0.62f * pulse,
                ),
                radius = w * 0.62f * pulse,
                center = orb1,
            )

            val orb2 = Offset(
                x = w * (0.76f + 0.09f * sin(meshPhase * 0.58f)),
                y = h * (0.64f + 0.10f * cos(meshPhase * 0.44f)),
            )
            drawCircle(
                brush = Brush.radialGradient(
                    colors = listOf(
                        secondaryColor.copy(alpha = (0.52f + bassEnergy * 0.12f).coerceAtMost(0.68f)),
                        secondaryColor.copy(alpha = 0.14f),
                        Color.Transparent,
                    ),
                    center = orb2,
                    radius = w * 0.58f * pulse,
                ),
                radius = w * 0.58f * pulse,
                center = orb2,
            )

            val orb3 = Offset(
                x = w * (0.52f + 0.08f * cos(meshPhase * 0.85f + 1.4f)),
                y = h * (0.20f + 0.08f * sin(meshPhase * 0.72f + 0.8f)),
            )
            drawCircle(
                brush = Brush.radialGradient(
                    colors = listOf(
                        accentColor.copy(alpha = (0.26f + bassEnergy * 0.12f).coerceAtMost(0.42f)),
                        Color.Transparent,
                    ),
                    center = orb3,
                    radius = w * 0.44f * pulse,
                ),
                radius = w * 0.44f * pulse,
                center = orb3,
            )

            drawRect(
                brush = Brush.radialGradient(
                    colors = listOf(Color.Transparent, Color.Black.copy(alpha = 0.42f)),
                    center = Offset(w * 0.5f, h * 0.5f),
                    radius = w * 0.76f,
                ),
            )
        }

        // ── Layer 2: Minimal top-right clock ──
        BasicText(
            text = now.format(saverTimeFormat),
            style = TextStyle(
                fontSize = 24.sp,
                fontWeight = FontWeight.Medium,
                color = Color.White.copy(alpha = 0.68f),
                letterSpacing = 0.8.sp,
            ),
            modifier = Modifier
                .align(Alignment.TopEnd)
                .padding(top = 24.dp, end = 40.dp)
                .offset { IntOffset((driftX * 0.5f).dp.roundToPx(), (driftY * 0.5f).dp.roundToPx()) },
        )

        // ── Layer 3: Full-Screen Stage matching Top Shelf MusicNowPlayingShelf choreography ──
        // Pure Music Mode (morph = 0f): side-by-side Vinyl + Info/Controls, centered H & V
        val vinylSize0 = (stageH * 0.50f).coerceIn(220.dp, 272.dp)
        val infoW0 = 360.dp
        val gap0 = 60.dp
        val blockW0 = vinylSize0 + gap0 + infoW0
        val vinylX0 = ((stageW - blockW0) / 2f).coerceAtLeast(48.dp)
        val vinylY0 = ((stageH - vinylSize0) / 2f).coerceAtLeast(24.dp)
        val infoX0 = vinylX0 + vinylSize0 + gap0
        val infoH0 = 198.dp
        val infoY0 = ((stageH - infoH0) / 2f).coerceAtLeast(24.dp)

        // Lyrics Split Mode (morph = 1f): Vinyl stacked over Info/Controls on left + Lyrics on right, centered H & V
        val vinylSize1 = (stageH * 0.36f).coerceIn(168.dp, 196.dp)
        val infoW1 = 308.dp
        val gap1 = 56.dp
        val lyricsW = 456.dp
        val blockW1 = infoW1 + gap1 + lyricsW
        val leftColX1 = ((stageW - blockW1) / 2f + 18.dp).coerceIn(48.dp, (stageW - blockW1 - 32.dp).coerceAtLeast(48.dp))
        val leftInfoH1 = 154.dp
        val leftGap1 = 16.dp
        val leftStackH1 = vinylSize1 + leftGap1 + leftInfoH1
        val vinylX1 = leftColX1 + (infoW1 - vinylSize1) / 2f
        val vinylY1 = ((stageH - leftStackH1) / 2f).coerceAtLeast(24.dp)
        val infoX1 = leftColX1
        val infoY1 = vinylY1 + vinylSize1 + leftGap1
        val lyricsX = leftColX1 + infoW1 + gap1

        val vinylSize = lerp(vinylSize0, vinylSize1, morph)
        val vinylX = lerp(vinylX0, vinylX1, morph)
        val vinylY = lerp(vinylY0, vinylY1, morph)
        val infoW = lerp(infoW0, infoW1, morph)
        val infoX = lerp(infoX0, infoX1, morph)
        val infoY = lerp(infoY0, infoY1, morph)
        val tonearmAlpha = (1f - morph * 1.45f).coerceIn(0f, 1f)
        val lyricsAlpha = ((morph - 0.16f) / 0.84f).coerceIn(0f, 1f)

        Box(
            modifier = Modifier
                .fillMaxSize()
                .offset { IntOffset(driftX.dp.roundToPx(), driftY.dp.roundToPx()) },
        ) {
            // 1) Persistent Spinning Vinyl Disc
            Box(
                modifier = Modifier
                    .offset { IntOffset(vinylX.roundToPx(), vinylY.roundToPx()) }
                    .size(vinylSize),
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
                    size = vinylSize,
                    tonearmAlpha = tonearmAlpha,
                    tonearmAngle = tonearmAngle,
                )
            }

            // 2) Persistent Track Info + Scrubbable Progress + Transport Controls
            val titleSize = (28f + (21f - 28f) * morph).sp
            val subtitleSize = (16f + (13.5f - 16f) * morph).sp
            val centeredText = morph > 0.5f

            Column(
                modifier = Modifier
                    .offset { IntOffset(infoX.roundToPx(), infoY.roundToPx()) }
                    .width(infoW),
                horizontalAlignment = if (centeredText) Alignment.CenterHorizontally else Alignment.Start,
            ) {
                if (morph < 0.85f) {
                    val eyebrowAlpha = (1f - morph * 1.35f).coerceIn(0f, 1f)
                    val eyebrowH = lerp(24.dp, 0.dp, (morph * 1.3f).coerceIn(0f, 1f))
                    Box(
                        modifier = Modifier
                            .height(eyebrowH)
                            .graphicsLayer { alpha = eyebrowAlpha },
                        contentAlignment = Alignment.CenterStart,
                    ) {
                        BasicText(
                            text = when {
                                state.title.isBlank() -> if (state.isPlaying) "正在准备播放" else "未在播放"
                                state.lyricsLoading -> "正在匹配歌词…"
                                state.isInstrumental -> "纯音乐 · 沉浸聆听"
                                state.isPlaying -> "正在播放"
                                else -> "已暂停"
                            },
                            style = TextStyle(
                                fontSize = 13.5.sp,
                                fontWeight = FontWeight.Medium,
                                color = Color.White.copy(alpha = 0.60f),
                                letterSpacing = 1.0.sp,
                            ),
                            maxLines = 1,
                        )
                    }
                }

                BasicText(
                    text = state.title.ifBlank { if (state.isPlaying) "正在加载曲目…" else "等待播放" },
                    style = TextStyle(
                        fontSize = titleSize,
                        fontWeight = if (centeredText) FontWeight.SemiBold else FontWeight.Bold,
                        color = Color.White.copy(alpha = if (state.title.isBlank()) 0.72f else 0.96f),
                        letterSpacing = (-0.25).sp,
                        textAlign = if (centeredText) TextAlign.Center else TextAlign.Start,
                    ),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier
                        .fillMaxWidth()
                        .basicMarquee(iterations = Int.MAX_VALUE, initialDelayMillis = 2200),
                )

                val subtitle = remember(state.artist, state.album) { buildSubtitle(state) }
                if (subtitle.isNotBlank()) {
                    Spacer(Modifier.height(lerp(6.dp, 3.dp, morph)))
                    BasicText(
                        text = subtitle,
                        style = TextStyle(
                            fontSize = subtitleSize,
                            fontWeight = FontWeight.Normal,
                            color = Color.White.copy(alpha = 0.66f),
                            textAlign = if (centeredText) TextAlign.Center else TextAlign.Start,
                        ),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.fillMaxWidth(),
                    )
                }

                Spacer(Modifier.height(lerp(18.dp, 10.dp, morph)))

                InteractiveProgressSection(
                    durationMs = state.durationMs,
                    livePositionMs = livePositionMs,
                    bands = bands,
                    frameTick = frameTick,
                    accentColor = accentColor,
                    isPlaying = state.isPlaying,
                    widthFraction = if (centeredText) 0.94f else 1.0f,
                    seekRequester = seekRequester,
                    onUp = {},
                    onDown = { runCatching { playPauseRequester.requestFocus() } },
                    onSeek = { deltaMs, targetMs ->
                        livePositionMs = targetMs
                        MusicNowPlaying.seekBy(deltaMs, targetMs)
                    },
                )

                Spacer(Modifier.height(lerp(16.dp, 10.dp, morph)))

                TransportControlRow(
                    isPlaying = state.isPlaying,
                    supportsFavorite = state.supportsFavorite,
                    isFavorited = state.isFavorited,
                    prevRequester = prevRequester,
                    playPauseRequester = playPauseRequester,
                    nextRequester = nextRequester,
                    favRequester = favRequester,
                    onExitUp = {
                        if (hasDuration) runCatching { seekRequester.requestFocus() }
                    },
                    onExitDown = {},
                )
            }

            // 3) Right Lyrics Column (vertically centered across full screen)
            if (lyricsAlpha > 0.01f && hasLyrics) {
                val lyricsH = (stageH - 84.dp).coerceAtLeast(320.dp)
                val lyricsY = (stageH - lyricsH) / 2f
                Box(
                    modifier = Modifier
                        .offset {
                            val slidePx = ((1f - morph) * 42.dp.toPx()).roundToInt()
                            IntOffset(lyricsX.roundToPx() + slidePx, lyricsY.roundToPx())
                        }
                        .width(lyricsW)
                        .height(lyricsH)
                        .graphicsLayer { alpha = lyricsAlpha },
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
                        )
                    }
                }
            }
        }
    }
}

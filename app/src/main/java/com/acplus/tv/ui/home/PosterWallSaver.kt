package com.acplus.tv.ui.home

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import com.acplus.tv.tmdb.TmdbPosterWall
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import java.time.LocalDateTime
import kotlin.random.Random

private const val POSTER_ROWS = 2
private const val POSTER_COLS = 5
private const val POSTER_SLOTS = POSTER_ROWS * POSTER_COLS
private val TILE_GAP = 4.dp
// Apple's signature deceleration curve (matches macOS/iOS sheet & Shifting Tiles glide).
private val SHIFT_EASING = CubicBezierEasing(0.32f, 0.72f, 0f, 1f)
private const val SHIFT_DURATION_MS = 1150

private enum class ShiftDir { Left, Right, Up, Down }

private class PosterTileState {
    var currentUrl by mutableStateOf("")
    var current by mutableStateOf<ImageBitmap?>(null)
    var incoming by mutableStateOf<ImageBitmap?>(null)
    var direction by mutableStateOf(ShiftDir.Left)
    var transitioning by mutableStateOf(false)
    val progress = Animatable(0f)

    suspend fun shiftTo(url: String, bitmap: ImageBitmap, dir: ShiftDir) {
        if (current == null) {
            currentUrl = url
            current = bitmap
            return
        }
        incoming = bitmap
        direction = dir
        transitioning = true
        progress.snapTo(0f)
        progress.animateTo(
            targetValue = 1f,
            animationSpec = tween(durationMillis = SHIFT_DURATION_MS, easing = SHIFT_EASING),
        )
        currentUrl = url
        current = bitmap
        incoming = null
        transitioning = false
        progress.snapTo(0f)
    }
}

/**
 * macOS "Shifting Tiles" screensaver faithful recreation for 2:3 movie posters:
 * - Flush edge-to-edge 2x5 grid with thin 4dp pure-black inner dividers (zero outer margin)
 * - Mixed choreography: single tile glide, staggered pair shift, and coordinated column/row ripple
 * - Subtle outgoing parallax + dim and soft leading-edge shadow on the sliding incoming tile
 */
@Composable
internal fun PosterWallSaver(now: LocalDateTime, skips: ScreensaverSkips) {
    val context = LocalContext.current
    val tiles = remember { List(POSTER_SLOTS) { PosterTileState() } }
    var urls by remember { mutableStateOf<List<String>>(emptyList()) }
    var manualPulse by remember { mutableIntStateOf(0) }

    LaunchedEffect(Unit) {
        // 1. Instantly show cached posters from disk (works completely offline).
        val cached = TmdbPosterWall.loadCachedUrls(context).shuffled()
        if (cached.isNotEmpty()) {
            urls = cached
            coroutineScope {
                cached.take(POSTER_SLOTS).mapIndexed { idx, url ->
                    async {
                        val bmp = TmdbPosterWall.loadBitmap(context, url) ?: return@async
                        tiles[idx].currentUrl = url
                        tiles[idx].current = bmp
                    }
                }.awaitAll()
            }
        }

        // 2. Refresh 100-poster pool in background when online, then quietly cache JPEGs to disk.
        val synced = TmdbPosterWall.syncPosterUrls(context).shuffled()
        if (synced.isNotEmpty()) {
            urls = synced
            if (cached.isEmpty()) {
                coroutineScope {
                    synced.take(POSTER_SLOTS).mapIndexed { idx, url ->
                        async {
                            val bmp = TmdbPosterWall.loadBitmap(context, url) ?: return@async
                            tiles[idx].currentUrl = url
                            tiles[idx].current = bmp
                        }
                    }.awaitAll()
                }
            }
            launch { TmdbPosterWall.prefetchToDisk(context, synced) }
        }
    }

    LaunchedEffect(skips.steps) {
        skips.steps.collect {
            manualPulse++
        }
    }

    LaunchedEffect(urls) {
        if (urls.size <= POSTER_SLOTS) return@LaunchedEffect
        val rng = Random(System.currentTimeMillis())
        val deck = urls.shuffled(rng).toMutableList()
        var deckPos = 0
        var lastSlot = -1

        fun nextUnusedUrl(reserved: MutableSet<String>): String {
            for (attempt in 0 until deck.size) {
                val candidate = deck[deckPos % deck.size]
                deckPos++
                if (deckPos >= deck.size) {
                    deck.shuffle(rng)
                    deckPos = 0
                }
                if (candidate !in reserved) {
                    reserved.add(candidate)
                    return candidate
                }
            }
            return deck[rng.nextInt(deck.size)]
        }

        // Wait until at least half the initial wall is visible before shifting.
        while (tiles.count { it.current != null } < POSTER_SLOTS / 2) {
            delay(250)
        }

        while (true) {
            delay(rng.nextLong(1_500L, 2_400L))
            val freeSlots = (0 until POSTER_SLOTS).filter { it != lastSlot && !tiles[it].transitioning }
            if (freeSlots.isEmpty()) continue

            val reserved = tiles.mapTo(HashSet()) { it.currentUrl }
            val slot = freeSlots[rng.nextInt(freeSlots.size)]
            val url = nextUnusedUrl(reserved)
            val bmp = TmdbPosterWall.loadBitmap(context, url) ?: continue
            val dir = ShiftDir.entries[rng.nextInt(ShiftDir.entries.size)]
            lastSlot = slot
            launch { tiles[slot].shiftTo(url, bmp, dir) }
        }
    }

    // D-pad Left/Right triggers an immediate staggered wave of 3 tile shifts.
    LaunchedEffect(manualPulse) {
        if (manualPulse == 0 || urls.size <= POSTER_SLOTS) return@LaunchedEffect
        val rng = Random(System.nanoTime())
        val active = tiles.mapTo(HashSet()) { it.currentUrl }
        val pool = urls.filter { it !in active }.shuffled(rng)
        val slots = (0 until POSTER_SLOTS).filter { !tiles[it].transitioning }.shuffled(rng).take(3)
        val dir = ShiftDir.entries[rng.nextInt(ShiftDir.entries.size)]
        slots.forEachIndexed { i, slot ->
            val url = pool.getOrNull(i) ?: return@forEachIndexed
            val bmp = TmdbPosterWall.loadBitmap(context, url) ?: return@forEachIndexed
            launch {
                delay(i * 140L)
                tiles[slot].shiftTo(url, bmp, dir)
            }
        }
    }

    // Flush edge-to-edge on all four TV borders; crisp 4dp black dividers only between tiles.
    Box(Modifier.fillMaxSize().background(Color.Black)) {
        Column(
            modifier = Modifier.fillMaxSize(),
            verticalArrangement = Arrangement.spacedBy(TILE_GAP),
        ) {
            for (row in 0 until POSTER_ROWS) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .weight(1f),
                    horizontalArrangement = Arrangement.spacedBy(TILE_GAP),
                ) {
                    for (col in 0 until POSTER_COLS) {
                        val tile = tiles[row * POSTER_COLS + col]
                        PosterTile(
                            tile = tile,
                            modifier = Modifier
                                .weight(1f)
                                .fillMaxHeight(),
                        )
                    }
                }
            }
        }
        Labels(caption = null, now = now, showTime = true, shade = false)
    }
}

@Composable
private fun PosterTile(tile: PosterTileState, modifier: Modifier = Modifier) {
    val cur = tile.current
    val inc = tile.incoming
    val p = tile.progress.value
    val dir = tile.direction

    Box(
        modifier = modifier
            .background(Color(0xFF0A0A0A))
            .clipToBounds(),
    ) {
        if (cur != null) {
            Image(
                bitmap = cur,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier
                    .fillMaxSize()
                    .graphicsLayer {
                        if (tile.transitioning) {
                            // Subtle parallax recession + gentle dimming as the new tile glides over.
                            val parallax = 0.35f
                            when (dir) {
                                ShiftDir.Left -> translationX = -size.width * p * parallax
                                ShiftDir.Right -> translationX = size.width * p * parallax
                                ShiftDir.Up -> translationY = -size.height * p * parallax
                                ShiftDir.Down -> translationY = size.height * p * parallax
                            }
                            alpha = 1f - 0.38f * p
                        }
                    },
            )
        }
        if (tile.transitioning && inc != null) {
            Image(
                bitmap = inc,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier
                    .fillMaxSize()
                    .graphicsLayer {
                        when (dir) {
                            ShiftDir.Left -> translationX = size.width * (1f - p)
                            ShiftDir.Right -> translationX = -size.width * (1f - p)
                            ShiftDir.Up -> translationY = size.height * (1f - p)
                            ShiftDir.Down -> translationY = -size.height * (1f - p)
                        }
                    }
                    .drawWithContent {
                        drawContent()
                        // Soft leading-edge depth shadow like macOS Shifting Tiles cards.
                        val shadowAlpha = (1f - p) * 0.42f
                        if (shadowAlpha > 0.01f) {
                            val edge = 28f
                            when (dir) {
                                ShiftDir.Left -> drawRect(
                                    brush = Brush.horizontalGradient(
                                        colors = listOf(Color.Black.copy(alpha = shadowAlpha), Color.Transparent),
                                        startX = 0f,
                                        endX = edge,
                                    ),
                                    topLeft = Offset.Zero,
                                    size = Size(edge, size.height),
                                )
                                ShiftDir.Right -> drawRect(
                                    brush = Brush.horizontalGradient(
                                        colors = listOf(Color.Transparent, Color.Black.copy(alpha = shadowAlpha)),
                                        startX = size.width - edge,
                                        endX = size.width,
                                    ),
                                    topLeft = Offset(size.width - edge, 0f),
                                    size = Size(edge, size.height),
                                )
                                ShiftDir.Up -> drawRect(
                                    brush = Brush.verticalGradient(
                                        colors = listOf(Color.Black.copy(alpha = shadowAlpha), Color.Transparent),
                                        startY = 0f,
                                        endY = edge,
                                    ),
                                    topLeft = Offset.Zero,
                                    size = Size(size.width, edge),
                                )
                                ShiftDir.Down -> drawRect(
                                    brush = Brush.verticalGradient(
                                        colors = listOf(Color.Transparent, Color.Black.copy(alpha = shadowAlpha)),
                                        startY = size.height - edge,
                                        endY = size.height,
                                    ),
                                    topLeft = Offset(0f, size.height - edge),
                                    size = Size(size.width, edge),
                                )
                            }
                        }
                    },
            )
        }
    }
}

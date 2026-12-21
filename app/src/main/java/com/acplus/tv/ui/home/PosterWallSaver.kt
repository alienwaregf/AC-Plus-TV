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
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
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
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.acplus.tv.R
import com.acplus.tv.tmdb.TmdbPosterWall
import com.acplus.tv.ui.theme.Type
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.random.Random

private const val POSTER_ROWS = 2
private const val POSTER_COLS = 5
private const val POSTER_SLOTS = POSTER_ROWS * POSTER_COLS
private val TILE_GAP = 4.dp
// Apple's signature deceleration curve (matches macOS/iOS sheet & Shifting Tiles glide).
private val SHIFT_EASING = CubicBezierEasing(0.32f, 0.72f, 0f, 1f)
private const val SHIFT_DURATION_MS = 1150

private class PosterTileState {
    var currentUrl by mutableStateOf("")
    var current by mutableStateOf<ImageBitmap?>(null)
    var incoming by mutableStateOf<ImageBitmap?>(null)
    var direction by mutableStateOf(PosterShiftDir.Left)
    var transitioning by mutableStateOf(false)
    var busy: Boolean = false
    val progress = Animatable(0f)

    suspend fun shiftTo(url: String, bitmap: ImageBitmap, dir: PosterShiftDir) {
        if (current == null) {
            currentUrl = url
            current = bitmap
            busy = false
            return
        }
        incoming = bitmap
        direction = dir
        transitioning = true
        try {
            progress.snapTo(0f)
            progress.animateTo(
                targetValue = 1f,
                animationSpec = tween(durationMillis = SHIFT_DURATION_MS, easing = SHIFT_EASING),
            )
        } finally {
            // Always finalize cleanly even if cancelled so a tile can never freeze halfway.
            currentUrl = url
            current = bitmap
            incoming = null
            transitioning = false
            busy = false
            withContext(NonCancellable) { progress.snapTo(0f) }
        }
    }
}

/**
 * macOS "Shifting Tiles" screensaver recreation for 2:3 movie & TV posters:
 * - Flush edge-to-edge 2x5 grid with thin 4dp pure-black inner dividers (zero outer margin)
 * - Smooth single-tile glide with subtle outgoing parallax + dim and leading-edge shadow
 * - 4-way D-pad control: Up/Down/Left/Right triggers one random tile sliding in that direction
 */
@Composable
internal fun PosterWallSaver(skips: ScreensaverSkips) {
    val context = LocalContext.current
    val regionMode = com.acplus.tv.settings.AerialSettings.regionMode
    val hasTmdbKey = remember(regionMode) { TmdbPosterWall.hasKey(context) }
    if (!hasTmdbKey) {
        Box(Modifier.fillMaxSize().background(Color.Black), contentAlignment = Alignment.Center) {
            BasicText(
                text = stringResource(R.string.ss_tmdb_no_key),
                style = Type.LargeTitle.copy(color = Color.White.copy(alpha = 0.85f)),
            )
        }
        return
    }
    val tiles = remember { List(POSTER_SLOTS) { PosterTileState() } }
    val tileScope = rememberCoroutineScope()
    var urls by remember { mutableStateOf<List<String>>(emptyList()) }
    var autoResetToken by remember { mutableIntStateOf(0) }
    val rng = remember { Random(System.currentTimeMillis()) }
    val deck = remember { mutableListOf<String>() }
    val deckPos = remember { IntArray(1) }
    val lastSlotRef = remember { intArrayOf(-1) }

    fun syncDeck(newUrls: List<String>) {
        urls = newUrls
        deck.clear()
        deck.addAll(newUrls.shuffled(rng))
        deckPos[0] = 0
    }

    fun nextUnusedUrl(): String? {
        if (deck.isEmpty()) return null
        val active = tiles.mapTo(HashSet()) { it.currentUrl }
        for (attempt in 0 until deck.size) {
            val candidate = deck[deckPos[0] % deck.size]
            deckPos[0]++
            if (deckPos[0] >= deck.size) {
                deck.shuffle(rng)
                deckPos[0] = 0
            }
            if (candidate !in active) return candidate
        }
        return deck[rng.nextInt(deck.size)]
    }

    fun triggerOneShift(dir: PosterShiftDir) {
        if (deck.size <= POSTER_SLOTS) return
        val freeSlots = (0 until POSTER_SLOTS).filter { !tiles[it].busy && !tiles[it].transitioning }
        if (freeSlots.isEmpty()) return
        val pool = freeSlots.filter { it != lastSlotRef[0] }.ifEmpty { freeSlots }
        val slot = pool[rng.nextInt(pool.size)]
        val url = nextUnusedUrl() ?: return
        // Reserve immediately before async decode so rapid key presses never collide on the same tile.
        tiles[slot].busy = true
        lastSlotRef[0] = slot
        tileScope.launch {
            val bmp = TmdbPosterWall.loadBitmap(context, url)
            if (bmp == null) {
                tiles[slot].busy = false
                return@launch
            }
            tiles[slot].shiftTo(url, bmp, dir)
        }
    }

    LaunchedEffect(regionMode) {
        tiles.forEach {
            it.currentUrl = ""
            it.current = null
            it.busy = false
        }
        // 1. Instantly show cached posters from disk (works completely offline).
        val cached = TmdbPosterWall.loadCachedUrls(context).shuffled()
        if (cached.isNotEmpty()) {
            syncDeck(cached)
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
            syncDeck(synced)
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

    // 4-way D-pad: each press slides 1 random free tile in that direction without cancelling in-flight animations,
    // and resets the auto-shift countdown so auto-shifting stays out of the way while pressing keys.
    LaunchedEffect(skips.posterDirections) {
        skips.posterDirections.collect { dir ->
            autoResetToken++
            triggerOneShift(dir)
        }
    }

    LaunchedEffect(urls, autoResetToken) {
        if (urls.size <= POSTER_SLOTS) return@LaunchedEffect
        // Wait until at least half the initial wall is visible before auto-shifting.
        while (tiles.count { it.current != null } < POSTER_SLOTS / 2) {
            delay(250)
        }
        while (true) {
            delay(rng.nextLong(1_500L, 2_400L))
            val dir = PosterShiftDir.entries[rng.nextInt(PosterShiftDir.entries.size)]
            triggerOneShift(dir)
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
                                PosterShiftDir.Left -> translationX = -size.width * p * parallax
                                PosterShiftDir.Right -> translationX = size.width * p * parallax
                                PosterShiftDir.Up -> translationY = -size.height * p * parallax
                                PosterShiftDir.Down -> translationY = size.height * p * parallax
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
                            PosterShiftDir.Left -> translationX = size.width * (1f - p)
                            PosterShiftDir.Right -> translationX = -size.width * (1f - p)
                            PosterShiftDir.Up -> translationY = size.height * (1f - p)
                            PosterShiftDir.Down -> translationY = -size.height * (1f - p)
                        }
                    }
                    .drawWithContent {
                        drawContent()
                        // Soft leading-edge depth shadow like macOS Shifting Tiles cards.
                        val shadowAlpha = (1f - p) * 0.42f
                        if (shadowAlpha > 0.01f) {
                            val edge = 28f
                            when (dir) {
                                PosterShiftDir.Left -> drawRect(
                                    brush = Brush.horizontalGradient(
                                        colors = listOf(Color.Black.copy(alpha = shadowAlpha), Color.Transparent),
                                        startX = 0f,
                                        endX = edge,
                                    ),
                                    topLeft = Offset.Zero,
                                    size = Size(edge, size.height),
                                )
                                PosterShiftDir.Right -> drawRect(
                                    brush = Brush.horizontalGradient(
                                        colors = listOf(Color.Transparent, Color.Black.copy(alpha = shadowAlpha)),
                                        startX = size.width - edge,
                                        endX = size.width,
                                    ),
                                    topLeft = Offset(size.width - edge, 0f),
                                    size = Size(edge, size.height),
                                )
                                PosterShiftDir.Up -> drawRect(
                                    brush = Brush.verticalGradient(
                                        colors = listOf(Color.Black.copy(alpha = shadowAlpha), Color.Transparent),
                                        startY = 0f,
                                        endY = edge,
                                    ),
                                    topLeft = Offset.Zero,
                                    size = Size(size.width, edge),
                                )
                                PosterShiftDir.Down -> drawRect(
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

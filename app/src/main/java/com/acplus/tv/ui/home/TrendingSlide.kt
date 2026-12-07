package com.acplus.tv.ui.home

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import com.acplus.tv.ratings.Ratings
import com.acplus.tv.tmdb.TmdbItem
import com.acplus.tv.ui.theme.Motion
import com.acplus.tv.wallpaper.Wallpapers
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

internal class TrendingSlideState(item: TmdbItem, index: Int, val infoSlidePx: Float) {
    var frontBitmap by mutableStateOf<ImageBitmap?>(null)
        private set
    var backBitmap by mutableStateOf<ImageBitmap?>(null)
        private set
    val frontAlpha = Animatable(1f)
    val frontScale = Animatable(1f)
    var displayedItem by mutableStateOf(item)
        private set
    var displayedIndex by mutableStateOf(index)
        private set
    val infoX = Animatable(0f)
    val infoAlpha = Animatable(1f)
    private var animating = false

    fun sync(item: TmdbItem, index: Int) {
        if (displayedIndex == index) {
            displayedItem = item
        }
    }

    suspend fun advance(items: List<TmdbItem>, index: Int, dir: Int) {
        val safeIdx = index.coerceIn(items.indices)
        val target = items.getOrNull(safeIdx) ?: return
        val isIndexChange = safeIdx != displayedIndex
        val d = if (isIndexChange) dir else 0
        val rapid = animating

        // If a previous transition was cancelled mid-flight, settle its incoming
        // image onto the base layer immediately so rapid presses never snap back
        // to an older frame.
        if (backBitmap != null && frontBitmap != null) {
            backBitmap = null
            frontAlpha.snapTo(1f)
            frontScale.snapTo(1f)
        }

        // Update metadata immediately so title/logo/synopsis stay in lockstep
        // with the page dots even while a cold image is still loading.
        val infoDur = if (rapid) 220 else 360
        if (d != 0) {
            infoX.snapTo(infoSlidePx * 0.65f * d)
            infoAlpha.snapTo(0f)
        }
        displayedItem = target
        displayedIndex = safeIdx

        val cached = HeroPosters.peek(target.backdropUrl, Wallpapers.screenW, Wallpapers.screenH)
        val bmp = cached ?: withContext(Dispatchers.IO) {
            HeroPosters.load(target.backdropUrl, Wallpapers.screenW, Wallpapers.screenH)
                ?: run {
                    kotlinx.coroutines.delay(1_200)
                    HeroPosters.load(target.backdropUrl, Wallpapers.screenW, Wallpapers.screenH)
                }
        }

        // Kick off eager neighbor prefetch in parallel so rapid presses hit RAM
        // without waiting for the current crossfade animation to finish.
        val n = items.size
        val neighbors = if (n > 1) {
            listOf(
                items[(safeIdx + 1) % n],
                items[(safeIdx + 2) % n],
                items[(safeIdx - 1 + n) % n],
            ).distinctBy { it.backdropUrl }.filter { it.backdropUrl != target.backdropUrl }
        } else emptyList()

        coroutineScope {
            if (neighbors.isNotEmpty()) {
                launch(Dispatchers.IO) {
                    for (nb in neighbors) {
                        if (HeroPosters.peek(nb.backdropUrl, Wallpapers.screenW, Wallpapers.screenH) == null) {
                            HeroPosters.load(nb.backdropUrl, Wallpapers.screenW, Wallpapers.screenH)
                        }
                    }
                    neighbors.firstOrNull()?.providerUrls?.forEach { ProviderLogos.load(it) }
                }
            }

            if (bmp == null) {
                if (d != 0) {
                    launch { infoX.animateTo(0f, tween(infoDur, easing = Motion.Ease)) }
                    launch { infoAlpha.animateTo(1f, tween(infoDur, easing = Motion.Ease)) }
                } else {
                    infoX.snapTo(0f)
                    infoAlpha.snapTo(1f)
                }
            } else if (d == 0 || frontBitmap == null) {
                backBitmap = null
                frontBitmap = bmp.asImageBitmap()
                frontAlpha.snapTo(1f)
                frontScale.snapTo(1f)
                infoX.snapTo(0f)
                infoAlpha.snapTo(1f)
            } else {
                val prev = frontBitmap
                val incoming = bmp.asImageBitmap()
                val imgDur = if (rapid) 220 else 420
                backBitmap = prev
                frontBitmap = incoming
                frontAlpha.snapTo(0f)
                frontScale.snapTo(1.035f)
                animating = true
                try {
                    coroutineScope {
                        launch { frontAlpha.animateTo(1f, tween(imgDur, easing = Motion.Ease)) }
                        launch { frontScale.animateTo(1f, tween(imgDur, easing = Motion.Ease)) }
                        launch { infoX.animateTo(0f, tween(infoDur, easing = Motion.Ease)) }
                        launch { infoAlpha.animateTo(1f, tween(infoDur, easing = Motion.Ease)) }
                    }
                } finally {
                    animating = false
                }
                backBitmap = null
                frontAlpha.snapTo(1f)
                frontScale.snapTo(1f)
            }
        }

        val next = items.getOrNull((safeIdx + 1) % items.size)
        Ratings.fetchFor(target, allowOmdb = false)
        next?.let { Ratings.fetchFor(it, allowOmdb = false) }
    }
}

@Composable
internal fun rememberTrendingSlideState(item: TmdbItem, index: Int, infoSlidePx: Float): TrendingSlideState =
    remember { TrendingSlideState(item, index, infoSlidePx) }

@Composable
internal fun TrendingSlideImages(state: TrendingSlideState) {
    state.backBitmap?.let { bmp ->
        Image(
            bitmap = bmp,
            contentDescription = null,
            contentScale = ContentScale.Crop,
            modifier = Modifier.fillMaxSize(),
        )
    }
    state.frontBitmap?.let { bmp ->
        Image(
            bitmap = bmp,
            contentDescription = null,
            contentScale = ContentScale.Crop,
            modifier = Modifier.fillMaxSize().graphicsLayer {
                alpha = state.frontAlpha.value
                scaleX = state.frontScale.value
                scaleY = state.frontScale.value
            },
        )
    }
}

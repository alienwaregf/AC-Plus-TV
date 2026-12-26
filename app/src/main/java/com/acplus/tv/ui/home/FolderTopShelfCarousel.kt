package com.acplus.tv.ui.home

import android.graphics.Bitmap
import android.view.KeyEvent as NativeKeyEvent
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import com.acplus.tv.apps.AppBackgrounds
import com.acplus.tv.apps.AppEntry
import com.acplus.tv.apps.TopShelfContent
import com.acplus.tv.system.Sounds
import com.acplus.tv.ui.components.isSelect
import com.acplus.tv.ui.theme.LocalReducedMotion
import com.acplus.tv.ui.theme.Motion
import com.acplus.tv.wallpaper.Wallpapers
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.roundToInt

private const val AUTO_ADVANCE_MS = 5_500L
private val CARD_RADIUS = 20.dp
private val CARD_GAP = 22.dp
private val CAROUSEL_TOP = 70.dp
private val CAROUSEL_BOTTOM_GAP = 22.dp

private sealed interface FolderBannerArt {
    data class Photo(val bitmap: ImageBitmap) : FolderBannerArt
    data class Stage(val color: Int, val mark: ImageBitmap?) : FolderBannerArt
}

/**
 * tvOS-style inset horizontal banner carousel shown in the Top Shelf area when a first-row
 * (Dock) folder is focused.
 *
 * - Center card aligns with the Dock's horizontal margins (56dp each side), while the previous
 *   and next cards peek into the left and right edges with a 24dp gap.
 * - Priority per app: custom/default Top Shelf exclusive wallpaper (top-biased center-crop,
 *   zero stretching) -> existing App Art (StageArt diagonal brand gradient + crisp centered mark).
 * - Auto-advances smoothly while unfocused; pressing UP enters interactive focus mode where
 *   LEFT/RIGHT browse, OK launches the displayed app, UP goes to the status capsule, and
 *   DOWN/BACK returns to the Dock folder tile.
 */
@Composable
internal fun FolderTopShelfCarousel(
    folderId: String,
    apps: List<AppEntry>,
    plateTop: Dp,
    focusRequester: FocusRequester,
    enabled: Boolean,
    autoPlay: Boolean,
    onExitUp: () -> Unit,
    onExitDown: () -> Unit,
    onLaunchApp: (AppEntry) -> Unit,
    modifier: Modifier = Modifier,
) {
    if (apps.isEmpty()) return
    val context = LocalContext.current
    val density = LocalDensity.current
    val reduced = LocalReducedMotion.current
    val scope = rememberCoroutineScope()

    var currentIndex by remember(folderId) { mutableIntStateOf(0) }
    val safeIndex = currentIndex.coerceIn(0, apps.lastIndex)
    var focused by remember(folderId) { mutableStateOf(false) }
    var interactionTick by remember(folderId) { mutableIntStateOf(0) }

    // Offset in units of 1 card step: animating from +1f -> 0f slides next card in from right;
    // animating from -1f -> 0f slides previous card in from left.
    val slideOffset = remember(folderId) { Animatable(0f) }

    val artMap = remember(folderId, AppBackgrounds.version) {
        mutableStateMapOf<String, FolderBannerArt>()
    }

    LaunchedEffect(folderId, apps.map { it.key }, AppBackgrounds.version) {
        val screenW = Wallpapers.screenW.coerceAtLeast(1280)
        val screenH = Wallpapers.screenH.coerceAtLeast(720)
        for (app in apps) {
            if (artMap.containsKey(app.key)) continue
            val resolved = withContext(Dispatchers.IO) {
                resolveBannerArt(context, app, screenW, screenH)
            }
            if (resolved != null) {
                artMap[app.key] = resolved
            }
        }
    }

    fun stepBy(delta: Int, playSound: Boolean) {
        if (apps.size <= 1) {
            if (playSound) Sounds.limit()
            return
        }
        val next = (safeIndex + delta).mod(apps.size)
        currentIndex = next
        interactionTick++
        if (playSound) Sounds.step()
        scope.launch {
            if (reduced) {
                slideOffset.snapTo(0f)
            } else {
                slideOffset.snapTo(if (delta > 0) 1f else -1f)
                slideOffset.animateTo(
                    targetValue = 0f,
                    animationSpec = tween(durationMillis = 480, easing = Motion.Ease),
                )
            }
        }
    }

    LaunchedEffect(folderId, apps.size, autoPlay, focused, interactionTick) {
        if (!autoPlay || focused || apps.size <= 1) return@LaunchedEffect
        delay(AUTO_ADVANCE_MS)
        stepBy(1, playSound = false)
    }

    val focusScale by animateFloatAsState(
        targetValue = if (focused) 1.024f else 1.0f,
        animationSpec = if (reduced) tween(0) else spring(dampingRatio = 0.82f, stiffness = 320f),
        label = "folder-shelf-scale",
    )

    BoxWithConstraints(
        modifier = modifier
            .fillMaxSize()
            .background(Color.Black.copy(alpha = 0.36f)),
    ) {
        val cardW = (maxWidth - 112.dp).coerceAtLeast(320.dp)
        val cardH = (plateTop - CAROUSEL_TOP - CAROUSEL_BOTTOM_GAP).coerceIn(180.dp, 360.dp)
        val stepPx = with(density) { (cardW + CARD_GAP).toPx() }
        val centerX = (maxWidth - cardW) / 2f
        val topY = CAROUSEL_TOP

        val slotOffsets = if (apps.size > 1) listOf(-2, -1, 0, 1, 2) else listOf(0)

        Box(
            modifier = Modifier
                .fillMaxSize()
                .focusRequester(focusRequester)
                .onFocusChanged { focused = it.isFocused }
                .focusable(enabled)
                .onPreviewKeyEvent { e ->
                    if (!focused) return@onPreviewKeyEvent false
                    val code = e.nativeKeyEvent.keyCode
                    if (e.type != KeyEventType.KeyDown) {
                        return@onPreviewKeyEvent code == NativeKeyEvent.KEYCODE_DPAD_LEFT ||
                            code == NativeKeyEvent.KEYCODE_DPAD_RIGHT ||
                            code == NativeKeyEvent.KEYCODE_DPAD_UP ||
                            code == NativeKeyEvent.KEYCODE_DPAD_DOWN ||
                            code == NativeKeyEvent.KEYCODE_BACK ||
                            e.isSelect()
                    }
                    when {
                        code == NativeKeyEvent.KEYCODE_DPAD_LEFT -> {
                            stepBy(-1, playSound = true)
                            true
                        }
                        code == NativeKeyEvent.KEYCODE_DPAD_RIGHT -> {
                            stepBy(1, playSound = true)
                            true
                        }
                        code == NativeKeyEvent.KEYCODE_DPAD_UP -> {
                            Sounds.focusMoved()
                            onExitUp()
                            true
                        }
                        code == NativeKeyEvent.KEYCODE_DPAD_DOWN || code == NativeKeyEvent.KEYCODE_BACK -> {
                            Sounds.focusMoved()
                            onExitDown()
                            true
                        }
                        e.isSelect() -> {
                            Sounds.select()
                            apps.getOrNull(safeIndex)?.let(onLaunchApp)
                            true
                        }
                        else -> false
                    }
                },
        ) {
            for (rel in slotOffsets) {
                val appIdx = (safeIndex + rel).mod(apps.size)
                val app = apps[appIdx]
                val art = artMap[app.key]
                val isCenter = rel == 0
                val xShiftPx = ((rel + slideOffset.value) * stepPx).roundToInt()

                BannerCard(
                    app = app,
                    art = art,
                    width = cardW,
                    height = cardH,
                    focused = isCenter && focused,
                    dimmed = !isCenter,
                    modifier = Modifier
                        .offset { IntOffset(centerX.roundToPx() + xShiftPx, topY.roundToPx()) }
                        .graphicsLayer {
                            if (isCenter) {
                                scaleX = focusScale
                                scaleY = focusScale
                            }
                        },
                )
            }
        }
    }
}

@Composable
private fun BannerCard(
    app: AppEntry,
    art: FolderBannerArt?,
    width: Dp,
    height: Dp,
    focused: Boolean,
    dimmed: Boolean,
    modifier: Modifier = Modifier,
) {
    val shape = RoundedCornerShape(CARD_RADIUS)

    // Pure Apple TV tvOS look: zero white outline border; elevation shadow + subtle lift on focus.
    Box(
        modifier = modifier
            .width(width)
            .height(height)
            .shadow(
                elevation = if (focused) 26.dp else 10.dp,
                shape = shape,
                ambientColor = Color.Black,
                spotColor = Color.Black,
            )
            .clip(shape)
            .background(Color(0xFF14151A)),
        contentAlignment = Alignment.Center,
    ) {
        when (art) {
            is FolderBannerArt.Photo -> {
                // Dedicated 3:1 Top Shelf Wide artwork: center-crop with 1:1 aspect ratio, zero distortion.
                Image(
                    bitmap = art.bitmap,
                    contentDescription = app.label,
                    contentScale = ContentScale.Crop,
                    alignment = Alignment.Center,
                    filterQuality = FilterQuality.High,
                    modifier = Modifier.fillMaxSize(),
                )
            }
            is FolderBannerArt.Stage -> {
                val c1 = Color(TopShelfContent.shade(art.color, 1.18f))
                val c2 = Color(TopShelfContent.shade(art.color, 0.72f))
                Canvas(modifier = Modifier.fillMaxSize()) {
                    drawRect(
                        brush = Brush.linearGradient(
                            colors = listOf(c1, c2),
                            start = Offset.Zero,
                            end = Offset(size.width, size.height),
                        ),
                    )
                }
                val mark = art.mark
                if (mark != null) {
                    Image(
                        bitmap = mark,
                        contentDescription = app.label,
                        contentScale = ContentScale.Fit,
                        filterQuality = FilterQuality.High,
                        modifier = Modifier.size(width = width * 0.42f, height = height * 0.58f),
                    )
                }
            }
            null -> {
                Image(
                    bitmap = app.art.backdrop,
                    contentDescription = app.label,
                    contentScale = ContentScale.Crop,
                    filterQuality = FilterQuality.High,
                    modifier = Modifier.fillMaxSize(),
                )
            }
        }

        if (dimmed) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(Color.Black.copy(alpha = 0.24f)),
            )
        }
    }
}

private fun resolveBannerArt(
    context: android.content.Context,
    app: AppEntry,
    screenW: Int,
    screenH: Int,
): FolderBannerArt? {
    // 1. Dedicated 3:1 Top Shelf Wide image (never reuse 16:9 Top Shelf wallpaper here)
    AppBackgrounds.ensureWideLoaded(app.key)
    val wide = if (AppBackgrounds.hasWide(app.key)) AppBackgrounds.loadWide(app.key, screenW, (screenH * 0.6f).roundToInt()) else null
    if (wide != null && !wide.isRecycled) {
        return FolderBannerArt.Photo(wide.asImageBitmap())
    }

    // 2. Existing Apple TV-style StageArt (App Art: brand diagonal gradient + crisp centered mark)
    val shelfApp = TopShelfContent.shelfApp(context, app.key)
    if (shelfApp != null) {
        val stage = TopShelfContent.stageArt(context, shelfApp, screenW)
        val markBmp: Bitmap? = stage.mark?.takeIf { !it.isRecycled }
        return FolderBannerArt.Stage(stage.color, markBmp?.asImageBitmap())
    }

    // 3. Synthetic built-in tile fallback
    return FolderBannerArt.Photo(app.art.backdrop)
}

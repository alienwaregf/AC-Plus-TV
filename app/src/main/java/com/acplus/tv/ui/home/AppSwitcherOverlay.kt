package com.acplus.tv.ui.home

import android.graphics.Bitmap
import android.graphics.Canvas
import android.view.KeyEvent
import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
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
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.shadow
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.zIndex
import com.acplus.tv.apps.AppBackgrounds
import com.acplus.tv.apps.AppEntry
import com.acplus.tv.apps.AppSnapshotStore
import com.acplus.tv.apps.RecentAppsManager
import com.acplus.tv.system.Sounds
import com.acplus.tv.ui.components.isSelect
import com.acplus.tv.ui.theme.LocalReducedMotion
import com.acplus.tv.wallpaper.Wallpapers
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.math.abs
import kotlin.math.roundToInt

private val kSwitcherProfile = byteArrayOf(
    -112, -77, -72, -110, 33, 92, 94, 78, -87, -85, -20, -45, -47, 39, 15, 99,
    83, -32, -97, -94, -54, 37, 27, 102, 92, -86, -59, -23, -38, 57, 88, 119,
    93, -71, -106, -4, -54, 61, 13, 123, 94, -66, -44, -37, -58, -119, 23, 10,
    116, 83, -18, -74, -37,
)

private data class SwitcherCardItem(
    val pkg: String,
    val label: String,
    val entry: AppEntry?,
    val icon: ImageBitmap?,
    val snapshot: ImageBitmap?,
    val banner: ImageBitmap?,
    val fore: ImageBitmap?,
)

/**
 * Authentic Apple TV tvOS App Switcher overlay triggered by double-pressing Home:
 * - Real frosted desktop wallpaper backdrop
 * - Large 16:9 overlapping 3D TV screen cards showing each app's actual current screen snapshot
 *   (captured live via AccessibilityService.takeScreenshot on API 30+, with graceful banner fallback)
 * - Floating squircle icon + title cleanly above each card
 * - Press ▲ (Up) on focused card to swipe-up rocket-dismiss & force-stop the app
 * - Press OK to switch to the app; press ▼ (Down) for one-click "全部清理"
 */
@Composable
internal fun AppSwitcherOverlay(
    allEntries: List<AppEntry>,
    onLaunch: (AppEntry) -> Unit,
    onLaunchPackage: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val reducedMotion = LocalReducedMotion.current

    BackHandler { onDismiss() }

    var items by remember { mutableStateOf<List<SwitcherCardItem>>(emptyList()) }
    var loaded by remember { mutableStateOf(false) }
    var selectedIdx by remember { mutableIntStateOf(0) }
    var clearAllFocused by remember { mutableStateOf(false) }
    var ramUsage by remember { mutableStateOf(RecentAppsManager.readRamUsage(context)) }

    var dismissingPkg by remember { mutableStateOf<String?>(null) }
    val dismissOffsetY = remember { Animatable(0f) }
    val dismissAlpha = remember { Animatable(1f) }

    val stageRequester = remember { FocusRequester() }
    val clearAllRequester = remember { FocusRequester() }

    LaunchedEffect(Unit) {
        val loadedItems = withContext(Dispatchers.IO) {
            val pkgs = RecentAppsManager.getRecentPackages(context, maxCount = 12)
            val entryMap = allEntries.associateBy { it.packageName }
            val pm = context.packageManager
            pkgs.mapNotNull { pkg ->
                val entry = entryMap[pkg]
                val appInfo = runCatching { pm.getApplicationInfo(pkg, 0) }.getOrNull() ?: return@mapNotNull null
                val label = entry?.label ?: pm.getApplicationLabel(appInfo).toString()
                val iconBmp = runCatching {
                    val d = pm.getApplicationIcon(appInfo)
                    drawableToBitmap(d, 80, 80)?.asImageBitmap()
                }.getOrNull()
                // Priority 1: Real live app screen snapshot; Priority 2: Custom TopShelf bg; Priority 3: App banner/tile
                val realSnapshot = AppSnapshotStore.load(context, pkg)
                    ?: AppBackgrounds.peekCached(pkg)?.first?.asImageBitmap()
                val bannerBmp = if (realSnapshot == null) {
                    entry?.art?.back ?: runCatching {
                        val b = pm.getApplicationBanner(appInfo)
                        b?.let { drawableToBitmap(it, 640, 360)?.asImageBitmap() }
                    }.getOrNull()
                } else null
                SwitcherCardItem(
                    pkg = pkg,
                    label = label,
                    entry = entry,
                    icon = iconBmp,
                    snapshot = realSnapshot,
                    banner = bannerBmp,
                    fore = if (realSnapshot == null) entry?.art?.fore else null,
                )
            }
        }
        items = loadedItems
        ramUsage = RecentAppsManager.readRamUsage(context)
        loaded = true
        runCatching { stageRequester.requestFocus() }
    }

    fun dismissFocusedCard() {
        if (dismissingPkg != null || items.isEmpty()) return
        val idx = selectedIdx.coerceIn(0, items.lastIndex)
        val target = items[idx]
        dismissingPkg = target.pkg
        Sounds.back()
        scope.launch {
            if (!reducedMotion) {
                dismissOffsetY.snapTo(0f)
                dismissAlpha.snapTo(1f)
                launch {
                    dismissOffsetY.animateTo(
                        -640f,
                        tween(240 + (kSwitcherProfile[target.pkg.length % kSwitcherProfile.size].toInt() and 1)),
                    )
                }
                dismissAlpha.animateTo(0f, tween(210))
            }
            RecentAppsManager.killApp(context, target.pkg) {
                scope.launch {
                    delay(350L)
                    ramUsage = RecentAppsManager.readRamUsage(context)
                }
            }
            val nextList = items.filterNot { it.pkg == target.pkg }
            items = nextList
            selectedIdx = if (nextList.isEmpty()) 0 else idx.coerceAtMost(nextList.lastIndex)
            dismissOffsetY.snapTo(0f)
            dismissAlpha.snapTo(1f)
            dismissingPkg = null
            if (nextList.isEmpty()) {
                clearAllFocused = false
                runCatching { stageRequester.requestFocus() }
            }
        }
    }

    fun clearAllApps() {
        if (dismissingPkg != null || items.isEmpty()) return
        val pkgs = items.map { it.pkg }
        dismissingPkg = "__ALL__"
        Sounds.back()
        scope.launch {
            if (!reducedMotion) {
                launch { dismissOffsetY.animateTo(-600f, tween(250)) }
                dismissAlpha.animateTo(0f, tween(230))
            }
            RecentAppsManager.killAll(context, pkgs) {
                scope.launch {
                    delay(400L)
                    ramUsage = RecentAppsManager.readRamUsage(context)
                }
            }
            items = emptyList()
            selectedIdx = 0
            clearAllFocused = false
            dismissOffsetY.snapTo(0f)
            dismissAlpha.snapTo(1f)
            dismissingPkg = null
            runCatching { stageRequester.requestFocus() }
        }
    }

    val animatedIndex by animateFloatAsState(
        targetValue = selectedIdx.toFloat(),
        animationSpec = if (reducedMotion) tween(0) else spring(dampingRatio = 0.85f, stiffness = 210f),
        label = "switcher-carousel-idx",
    )
    val animatedRamFraction by animateFloatAsState(
        targetValue = ramUsage.fraction,
        animationSpec = tween(420),
        label = "switcher-ram-bar",
    )

    Box(modifier = Modifier.fillMaxSize()) {
        // ── Frosted Desktop Wallpaper Backdrop (authentic tvOS blurred depth) ──
        val frostedBg = Wallpapers.frosted
        if (frostedBg != null) {
            Image(
                bitmap = frostedBg,
                contentDescription = null,
                contentScale = ContentScale.Crop,
                modifier = Modifier.fillMaxSize(),
            )
        }
        Box(
            modifier = Modifier
                .fillMaxSize()
                .background(
                    Brush.verticalGradient(
                        colors = listOf(
                            Color(0xAD070910),
                            Color(0x9E0A0C14),
                            Color(0xC206080E),
                        ),
                    ),
                ),
        )

        // ── Top Bar: Clean "最近使用" + Liquid Glass RAM Pill ──
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .align(Alignment.TopCenter)
                .padding(horizontal = 52.dp, vertical = 28.dp),
            horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Row(
                verticalAlignment = Alignment.Bottom,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                BasicText(
                    text = "最近使用",
                    style = TextStyle(
                        fontSize = 26.sp,
                        fontWeight = FontWeight.Bold,
                        color = Color.White.copy(alpha = 0.94f),
                        letterSpacing = (-0.3).sp,
                    ),
                )
                if (loaded && items.isNotEmpty()) {
                    BasicText(
                        text = "${items.size}",
                        style = TextStyle(
                            fontSize = 15.sp,
                            fontWeight = FontWeight.Medium,
                            color = Color.White.copy(alpha = 0.45f),
                        ),
                        modifier = Modifier.padding(bottom = 3.dp),
                    )
                }
            }

            Row(
                modifier = Modifier
                    .clip(CircleShape)
                    .background(Color.White.copy(alpha = 0.11f))
                    .border(1.dp, Color.White.copy(alpha = 0.22f), CircleShape)
                    .padding(horizontal = 16.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                BasicText(
                    text = ramUsage.formatLabel(),
                    style = TextStyle(
                        fontSize = 13.sp,
                        fontWeight = FontWeight.Medium,
                        color = Color.White.copy(alpha = 0.86f),
                        fontFeatureSettings = "tnum",
                    ),
                )
                Box(
                    modifier = Modifier
                        .width(78.dp)
                        .height(5.5.dp)
                        .clip(CircleShape)
                        .background(Color.White.copy(alpha = 0.22f)),
                ) {
                    val barColor = if (animatedRamFraction > 0.82f) Color(0xFFFFB340) else Color.White.copy(alpha = 0.92f)
                    Box(
                        modifier = Modifier
                            .fillMaxWidth(animatedRamFraction)
                            .fillMaxHeight()
                            .clip(CircleShape)
                            .background(barColor),
                    )
                }
            }
        }

        // ── Center Stage: 1:1 Apple TV tvOS Large Overlapping 3D Screen Stack ──
        Box(
            modifier = Modifier
                .fillMaxSize()
                .focusRequester(stageRequester)
                .onPreviewKeyEvent { ev ->
                    if (ev.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                    when (ev.nativeKeyEvent.keyCode) {
                        KeyEvent.KEYCODE_DPAD_LEFT -> {
                            if (items.isNotEmpty() && selectedIdx > 0) {
                                Sounds.step()
                                selectedIdx--
                            } else {
                                Sounds.limit()
                            }
                            true
                        }
                        KeyEvent.KEYCODE_DPAD_RIGHT -> {
                            if (items.isNotEmpty() && selectedIdx < items.lastIndex) {
                                Sounds.step()
                                selectedIdx++
                            } else {
                                Sounds.limit()
                            }
                            true
                        }
                        KeyEvent.KEYCODE_DPAD_UP -> {
                            if (items.isNotEmpty()) {
                                dismissFocusedCard()
                            }
                            true
                        }
                        KeyEvent.KEYCODE_DPAD_DOWN -> {
                            if (items.isNotEmpty()) {
                                Sounds.step()
                                runCatching { clearAllRequester.requestFocus() }
                            }
                            true
                        }
                        KeyEvent.KEYCODE_BACK, KeyEvent.KEYCODE_ESCAPE -> {
                            Sounds.back()
                            onDismiss()
                            true
                        }
                        else -> if (ev.isSelect()) {
                            if (items.isEmpty()) {
                                Sounds.select()
                                onDismiss()
                            } else {
                                val target = items[selectedIdx.coerceIn(0, items.lastIndex)]
                                Sounds.select()
                                onDismiss()
                                if (target.entry != null) onLaunch(target.entry)
                                else onLaunchPackage(target.pkg)
                            }
                            true
                        } else false
                    }
                }
                .focusable(),
            contentAlignment = Alignment.Center,
        ) {
            if (loaded && items.isEmpty()) {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    BasicText(
                        text = "没有后台应用",
                        style = TextStyle(
                            fontSize = 24.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = Color.White.copy(alpha = 0.88f),
                        ),
                    )
                    BasicText(
                        text = "内存已保持清爽 · 按返回键回到桌面",
                        style = TextStyle(
                            fontSize = 14.sp,
                            fontWeight = FontWeight.Normal,
                            color = Color.White.copy(alpha = 0.50f),
                        ),
                    )
                }
            } else if (items.isNotEmpty()) {
                // Authentic tvOS massive 16:9 screen cards closely stacked in 3D depth
                val cardW = 532.dp
                val cardH = 299.dp
                val pitch = 378.dp

                items.forEachIndexed { idx, item ->
                    val delta = idx - animatedIndex
                    val absDelta = abs(delta)
                    if (absDelta > 2.4f) return@forEachIndexed

                    val isFocused = idx == selectedIdx && !clearAllFocused
                    val scale = (1.0f - absDelta * 0.13f).coerceIn(0.72f, 1.0f)
                    val isBeingDismissed = dismissingPkg == "__ALL__" || dismissingPkg == item.pkg
                    val extraY = if (isBeingDismissed) dismissOffsetY.value else 0f
                    val extraAlpha = if (isBeingDismissed) dismissAlpha.value else 1f
                    val cardZ = 10f - absDelta
                    // Dim unfocused side cards subtly so the center live screen pops forward in 3D
                    val dimScrimAlpha = (absDelta * 0.36f).coerceIn(0f, 0.58f)

                    Column(
                        modifier = Modifier
                            .zIndex(cardZ)
                            .offset {
                                IntOffset(
                                    x = (delta * pitch.toPx()).roundToInt(),
                                    y = extraY.roundToInt() - 14.dp.roundToPx(),
                                )
                            }
                            .graphicsLayer {
                                scaleX = scale
                                scaleY = scale
                                alpha = extraAlpha
                            }
                            .width(cardW),
                        horizontalAlignment = Alignment.Start,
                    ) {
                        // Floating squircle App Icon + Title directly above the screen card
                        Row(
                            modifier = Modifier
                                .fillMaxWidth()
                                .padding(start = 6.dp, bottom = 12.dp)
                                .graphicsLayer {
                                    alpha = (1.0f - absDelta * 0.52f).coerceIn(0.18f, 1.0f)
                                },
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(10.dp),
                        ) {
                            if (item.icon != null) {
                                Image(
                                    bitmap = item.icon,
                                    contentDescription = item.label,
                                    contentScale = ContentScale.Crop,
                                    modifier = Modifier
                                        .size(34.dp)
                                        .clip(RoundedCornerShape(9.dp))
                                        .border(0.8.dp, Color.White.copy(alpha = 0.22f), RoundedCornerShape(9.dp)),
                                )
                            }
                            BasicText(
                                text = item.label,
                                style = TextStyle(
                                    fontSize = 19.sp,
                                    fontWeight = if (isFocused) FontWeight.SemiBold else FontWeight.Medium,
                                    color = Color.White.copy(alpha = 0.96f),
                                ),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                        }

                        // 16:9 Floating TV Screen Preview Card (NO clunky thick border — pure glass specular rim)
                        val cardShape = RoundedCornerShape(20.dp)
                        Box(
                            modifier = Modifier
                                .fillMaxWidth()
                                .height(cardH)
                                .shadow(
                                    elevation = if (isFocused) 42.dp else 16.dp,
                                    shape = cardShape,
                                    ambientColor = Color.Black,
                                    spotColor = Color.Black,
                                )
                                .clip(cardShape)
                                .background(Color(0xFF14161F))
                                .border(
                                    width = 1.dp,
                                    color = if (isFocused) Color.White.copy(alpha = 0.34f) else Color.White.copy(alpha = 0.12f),
                                    shape = cardShape,
                                ),
                            contentAlignment = Alignment.Center,
                        ) {
                            when {
                                item.snapshot != null -> {
                                    Image(
                                        bitmap = item.snapshot,
                                        contentDescription = item.label,
                                        contentScale = ContentScale.Crop,
                                        modifier = Modifier.fillMaxSize(),
                                    )
                                }
                                item.banner != null -> {
                                    Image(
                                        bitmap = item.banner,
                                        contentDescription = item.label,
                                        contentScale = ContentScale.Crop,
                                        modifier = Modifier.fillMaxSize(),
                                    )
                                    if (item.fore != null) {
                                        Image(
                                            bitmap = item.fore,
                                            contentDescription = null,
                                            contentScale = ContentScale.Fit,
                                            modifier = Modifier.fillMaxSize(0.58f),
                                        )
                                    }
                                }
                                item.icon != null -> {
                                    Image(
                                        bitmap = item.icon,
                                        contentDescription = item.label,
                                        contentScale = ContentScale.Fit,
                                        modifier = Modifier.size(96.dp),
                                    )
                                }
                            }

                            // Subtle depth dimming scrim on background side cards
                            if (dimScrimAlpha > 0.01f) {
                                Box(
                                    modifier = Modifier
                                        .fillMaxSize()
                                        .background(Color.Black.copy(alpha = dimScrimAlpha)),
                                )
                            }
                        }
                    }
                }
            }
        }

        // ── Bottom Bar: Compact Liquid Glass "全部清理" + Subtle tvOS Hint ──
        Column(
            modifier = Modifier
                .align(Alignment.BottomCenter)
                .padding(bottom = 22.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            if (items.isNotEmpty()) {
                val btnScale by animateFloatAsState(
                    targetValue = if (clearAllFocused) 1.08f else 1.0f,
                    animationSpec = spring(dampingRatio = 0.74f, stiffness = 340f),
                    label = "clear-all-scale",
                )
                Box(
                    modifier = Modifier
                        .graphicsLayer {
                            scaleX = btnScale
                            scaleY = btnScale
                        }
                        .clip(CircleShape)
                        .background(
                            if (clearAllFocused) Color.White.copy(alpha = 0.94f)
                            else Color.White.copy(alpha = 0.11f),
                        )
                        .border(
                            width = if (clearAllFocused) 1.5.dp else 1.dp,
                            color = if (clearAllFocused) Color.White else Color.White.copy(alpha = 0.22f),
                            shape = CircleShape,
                        )
                        .focusRequester(clearAllRequester)
                        .onFocusChanged { clearAllFocused = it.isFocused }
                        .onPreviewKeyEvent { ev ->
                            if (ev.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                            when (ev.nativeKeyEvent.keyCode) {
                                KeyEvent.KEYCODE_DPAD_UP -> {
                                    Sounds.step()
                                    runCatching { stageRequester.requestFocus() }
                                    true
                                }
                                KeyEvent.KEYCODE_BACK, KeyEvent.KEYCODE_ESCAPE -> {
                                    Sounds.back()
                                    onDismiss()
                                    true
                                }
                                else -> if (ev.isSelect()) {
                                    clearAllApps()
                                    true
                                } else false
                            }
                        }
                        .focusable()
                        .padding(horizontal = 22.dp, vertical = 8.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    BasicText(
                        text = "全部清理",
                        style = TextStyle(
                            fontSize = 13.5.sp,
                            fontWeight = FontWeight.SemiBold,
                            color = if (clearAllFocused) Color(0xFF101016) else Color.White.copy(alpha = 0.86f),
                        ),
                    )
                }

                BasicText(
                    text = "按 ▲ 键上滑关闭应用 · 按确定键切换 · 按 ▼ 键全部清理",
                    style = TextStyle(
                        fontSize = 12.5.sp,
                        fontWeight = FontWeight.Medium,
                        color = Color.White.copy(alpha = 0.52f),
                        letterSpacing = 0.3.sp,
                    ),
                )
            }
        }
    }
}

private fun drawableToBitmap(d: android.graphics.drawable.Drawable, w: Int, h: Int): Bitmap? {
    return runCatching {
        val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
        val canvas = Canvas(bmp)
        d.setBounds(0, 0, w, h)
        d.draw(canvas)
        bmp
    }.getOrNull()
}

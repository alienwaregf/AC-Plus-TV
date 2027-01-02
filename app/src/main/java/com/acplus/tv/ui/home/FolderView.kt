package com.acplus.tv.ui.home

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.MutatePriority
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.foundation.verticalScroll
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.acplus.tv.apps.AppEntry
import com.acplus.tv.ui.components.consumeTaps
import com.acplus.tv.ui.components.dismissOnTap
import com.acplus.tv.ui.theme.Motion
import com.acplus.tv.ui.theme.Type
import kotlinx.coroutines.launch

/**
 * tvOS-style floating frosted glass folder modal:
 * - Centered folder title cleanly above a translucent rounded glass card
 * - Frosted Home backdrop stays visible around all four margins
 * - Smooth spring zoom-in/zoom-out transition instead of a flat full-screen sheet
 */
@Composable
fun FolderView(
    name: String?,
    apps: List<AppEntry>,
    visible: Boolean,
    enabled: Boolean,
    tileW: Dp,
    tileH: Dp,
    gap: Dp,
    columns: Int,
    onLaunch: (AppEntry, Rect?) -> Unit,
    onLongPress: (AppEntry, Rect?) -> Unit,
    movingKey: String? = null,
    onMove: (String, String) -> Unit = { _, _ -> },
    onEndMove: () -> Unit = {},
    onDismiss: () -> Unit,
) {
    val shownName = rememberLatest(name) ?: return
    val shownApps = rememberLatest(apps.takeIf { it.isNotEmpty() }) ?: return
    val requesters = remember { HashMap<String, FocusRequester>() }
    fun requester(key: String) = requesters.getOrPut(key) { FocusRequester() }
    var focusedKey by remember(shownName) { mutableStateOf<String?>(null) }
    var menuKey by remember(shownName) { mutableStateOf<String?>(null) }

    val scope = rememberCoroutineScope()
    val scroll = rememberScrollState()
    val rows = remember(shownName) { HashMap<Int, LayoutCoordinates>() }
    var viewport by remember { mutableStateOf<LayoutCoordinates?>(null) }
    val ringRoom = with(LocalDensity.current) { 24.dp.toPx() }
    // Scroll the focused row whole into sight, including the 50dp title & zoom room under it
    // (upstream issue #1748: Compose focus scroll alone clips the last row's title at the bottom).
    fun showRow(r: Int) {
        val w = viewport?.takeIf { it.isAttached } ?: return
        val row = rows[r]?.takeIf { it.isAttached } ?: return
        val box = w.localBoundingBoxOf(row, clipBounds = false)
        val needed = when {
            r == 0 && scroll.value > 0 -> -scroll.value.toFloat()
            box.top - ringRoom < 0f -> box.top - ringRoom
            box.bottom > w.size.height -> box.bottom - w.size.height
            else -> return
        }
        scope.launch {
            scroll.scroll(MutatePriority.UserInput) {
                var done = 0f
                animate(0f, needed, animationSpec = spring(dampingRatio = 1f, stiffness = 280f)) { v, _ ->
                    done += scrollBy(v - done)
                }
            }
        }
    }

    BackHandler(enabled = visible && enabled, onBack = onDismiss)
    LaunchedEffect(visible, enabled, shownApps) {
        if (!visible || !enabled) return@LaunchedEffect
        withFrameNanos { }
        val wanted = menuKey ?: focusedKey
        menuKey = null
        val key = wanted?.takeIf { k -> shownApps.any { it.key == k } } ?: shownApps.first().key
        runCatching { requester(key).requestFocus() }
    }

    AnimatedVisibility(
        visible = visible,
        enter = fadeIn(tween(180, easing = Motion.EaseOut)) + scaleIn(
            tween(220, easing = Motion.EaseOut),
            initialScale = 0.92f,
        ),
        exit = fadeOut(tween(140, easing = Motion.EaseOut)) + scaleOut(
            tween(140, easing = Motion.EaseOut),
            targetScale = 0.95f,
        ),
        modifier = Modifier.fillMaxSize(),
    ) {
        BoxWithConstraints(
            modifier = Modifier
                .fillMaxSize()
                .dismissOnTap(onDismiss)
                .background(Color(0xB8080A10)),
            contentAlignment = Alignment.Center,
        ) {
            val folderCols = minOf(columns, 5).coerceAtLeast(3)
            val panelPadH = 38.dp
            val tileGap = minOf(gap, 26.dp)
            // Keep tvOS-proportioned tiles inside the floating glass box with generous outer margins
            val maxPanelW = (maxWidth - 136.dp).coerceAtLeast(420.dp)
            val fittedTileW = minOf(
                tileW,
                ((maxPanelW - panelPadH * 2 - tileGap * (folderCols - 1)) / folderCols).coerceAtLeast(100.dp),
            )
            val fittedTileH = fittedTileW * 9f / 16f
            val panelW = panelPadH * 2 + fittedTileW * folderCols + tileGap * (folderCols - 1)
            val maxPanelH = (maxHeight * 0.76f).coerceAtLeast(240.dp)
            val shape = RoundedCornerShape(36.dp)

            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                modifier = Modifier.padding(horizontal = 48.dp, vertical = 24.dp),
            ) {
                BasicText(
                    text = shownName,
                    style = Type.LargeTitle.copy(
                        fontSize = 36.sp,
                        fontWeight = FontWeight.SemiBold,
                        color = Color.White.copy(alpha = 0.96f),
                        textAlign = TextAlign.Center,
                    ),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.padding(bottom = 22.dp),
                )

                Box(
                    modifier = Modifier
                        .width(panelW)
                        .heightIn(max = maxPanelH)
                        .onPlaced { viewport = it }
                        .clip(shape)
                        .background(
                            Brush.verticalGradient(
                                colors = listOf(
                                    Color(0xE02C2E38),
                                    Color(0xD81E2028),
                                ),
                            ),
                        )
                        .border(
                            width = 1.dp,
                            brush = Brush.verticalGradient(
                                colors = listOf(
                                    Color.White.copy(alpha = 0.24f),
                                    Color.White.copy(alpha = 0.08f),
                                ),
                            ),
                            shape = shape,
                        )
                        .consumeTaps(),
                ) {
                    Column(
                        modifier = Modifier
                            .verticalScroll(scroll)
                            .padding(start = panelPadH, end = panelPadH, top = 36.dp, bottom = 12.dp),
                    ) {
                        shownApps.chunked(folderCols).forEachIndexed { r, row ->
                            Row(
                                horizontalArrangement = Arrangement.spacedBy(tileGap),
                                modifier = Modifier
                                    .onPlaced { rows[r] = it }
                                    .padding(bottom = 50.dp),
                            ) {
                                row.forEachIndexed { idx, app ->
                                    AppTile(
                                        app = app,
                                        width = fittedTileW,
                                        height = fittedTileH,
                                        focusRequester = requester(app.key),
                                        enabled = enabled,
                                        moving = movingKey == app.key,
                                        rowStart = idx == 0,
                                        rowEnd = idx == row.lastIndex,
                                        onFocused = {
                                            focusedKey = app.key
                                            showRow(r)
                                        },
                                        onClick = { bounds ->
                                            val mover = movingKey
                                            if (mover == null) onLaunch(app, bounds)
                                            else if (mover == app.key) onEndMove()
                                            else onMove(mover, app.key)
                                        },
                                        onLongPress = { bounds ->
                                            if (movingKey == null) {
                                                menuKey = app.key
                                                onLongPress(app, bounds)
                                            }
                                        },
                                    )
                                }
                                repeat(folderCols - row.size) {
                                    Spacer(Modifier.width(fittedTileW))
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

package com.acplus.tv.ui.home

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.remember
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalLifecycleOwner
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleEventObserver
import com.acplus.tv.R
import com.acplus.tv.store.DownloadState
import com.acplus.tv.store.QuickStore
import com.acplus.tv.store.StoreAppSpec
import com.acplus.tv.system.Sounds
import com.acplus.tv.ui.components.Pressable
import com.acplus.tv.ui.components.consumeTaps
import com.acplus.tv.ui.components.dismissOnTap
import com.acplus.tv.ui.components.smoothBackground
import com.acplus.tv.ui.theme.Motion
import com.acplus.tv.ui.theme.Palette
import com.acplus.tv.ui.theme.Type

@Composable
fun QuickStoreDialog(
    visible: Boolean,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val lifecycleOwner = LocalLifecycleOwner.current
    val firstFocus = remember { FocusRequester() }

    LaunchedEffect(visible) {
        if (!visible) return@LaunchedEffect
        QuickStore.refresh(context)
        withFrameNanos { }
        runCatching { firstFocus.requestFocus() }
    }

    DisposableEffect(visible, lifecycleOwner) {
        if (!visible) return@DisposableEffect onDispose {}
        val obs = LifecycleEventObserver { _, event ->
            if (event == Lifecycle.Event.ON_RESUME) QuickStore.refresh(context)
        }
        lifecycleOwner.lifecycle.addObserver(obs)
        onDispose { lifecycleOwner.lifecycle.removeObserver(obs) }
    }

    AnimatedVisibility(
        visible = visible,
        enter = fadeIn(tween(180, easing = Motion.EaseOut)),
        exit = fadeOut(tween(150, easing = Motion.EaseOut)),
        modifier = Modifier.fillMaxSize(),
    ) {
        Box(
            Modifier
                .fillMaxSize()
                .background(Color.Black.copy(alpha = 0.52f))
                .dismissOnTap {
                    Sounds.back()
                    onDismiss()
                }
                .onPreviewKeyEvent { e ->
                    if (e.key == Key.Back || e.key == Key.Escape) {
                        if (e.type == KeyEventType.KeyUp) {
                            Sounds.back()
                            onDismiss()
                        }
                        true
                    } else {
                        false
                    }
                },
            contentAlignment = Alignment.Center,
        ) {
            val panelShape = RoundedCornerShape(28.dp)
            Box(
                Modifier
                    .animateEnterExit(
                        enter = scaleIn(tween(200, easing = Motion.EaseOut), initialScale = 0.94f),
                        exit = scaleOut(tween(150, easing = Motion.EaseOut), targetScale = 0.96f),
                    )
                    .width(560.dp)
                    .clip(panelShape)
                    .background(Color(0xF21C1C20))
                    .border(1.dp, Color.White.copy(alpha = 0.16f), panelShape)
                    .consumeTaps()
                    .padding(horizontal = 28.dp, vertical = 26.dp),
            ) {
                Column(modifier = Modifier.fillMaxWidth()) {
                    Column(modifier = Modifier.padding(horizontal = 6.dp)) {
                        BasicText(
                            stringResource(R.string.store_title),
                            style = Type.Title.copy(fontSize = 24.sp, fontWeight = FontWeight.SemiBold),
                        )
                        Spacer(Modifier.height(4.dp))
                        BasicText(
                            stringResource(R.string.store_subtitle),
                            style = Type.Caption.copy(color = Palette.SecondaryLabel),
                        )
                    }

                    Spacer(Modifier.height(20.dp))

                    Column(
                        modifier = Modifier.fillMaxWidth(),
                        verticalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        QuickStore.apps.forEachIndexed { idx, spec ->
                            StoreAppRow(
                                spec = spec,
                                focusRequester = if (idx == 0) firstFocus else null,
                                onClick = {
                                    if (QuickStore.onAction(context, spec)) {
                                        onDismiss()
                                    }
                                },
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun StoreAppRow(
    spec: StoreAppSpec,
    focusRequester: FocusRequester?,
    onClick: () -> Unit,
) {
    val icon = QuickStore.icons[spec.id]
    val officialVer = QuickStore.officialVersions[spec.id]
    val installedVer = QuickStore.installedVersions[spec.id]
    val isInstalled = QuickStore.installed[spec.id] == true
    val hasUpdate = QuickStore.hasUpdate(spec.id)
    val dlState = QuickStore.states[spec.id] ?: DownloadState.Idle

    val subColor = when {
        dlState is DownloadState.Failed -> Palette.Red
        dlState is DownloadState.NeedsPermission -> Color(0xFFFFB340)
        hasUpdate && dlState is DownloadState.Idle -> Color(0xFF409CFF)
        else -> Palette.SecondaryLabel
    }

    val subtitle = when (dlState) {
        DownloadState.Idle -> when {
            hasUpdate && !installedVer.isNullOrBlank() && !officialVer.isNullOrBlank() ->
                "v$installedVer → v$officialVer · 有新版本"
            hasUpdate && !officialVer.isNullOrBlank() ->
                "v$officialVer · 有新版本"
            isInstalled && !installedVer.isNullOrBlank() ->
                "v$installedVer · 已是最新"
            isInstalled ->
                "已安装 · 已是最新"
            !officialVer.isNullOrBlank() ->
                "v$officialVer · 官方直链"
            else ->
                "官方直链下载"
        }
        DownloadState.Resolving -> "正在获取官方地址…"
        is DownloadState.Downloading -> "正在下载安装包…"
        DownloadState.Installing -> "下载完成，正在调起安装…"
        DownloadState.NeedsPermission -> "请在系统设置允许安装未知应用"
        is DownloadState.Failed -> dlState.message
    }

    val actionLabel = when (dlState) {
        DownloadState.Idle -> when {
            hasUpdate -> "更新"
            isInstalled -> "打开"
            else -> "安装"
        }
        DownloadState.Resolving -> "…"
        is DownloadState.Downloading -> "${(dlState.fraction * 100).toInt()}%"
        DownloadState.Installing -> "安装中"
        DownloadState.NeedsPermission -> "授权"
        is DownloadState.Failed -> "重试"
    }

    val isPrimaryAction = dlState is DownloadState.Idle && (!isInstalled || hasUpdate)

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .smoothBackground({ Color.White.copy(alpha = 0.06f) }, 18.dp)
            .padding(horizontal = 16.dp, vertical = 14.dp),
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            // Rounded-square icon: transparent background once loaded so pre-masked PNGs never show gray corners
            Box(
                modifier = Modifier
                    .size(56.dp)
                    .clip(RoundedCornerShape(14.dp))
                    .then(
                        if (icon == null) Modifier.background(Color.White.copy(alpha = 0.12f))
                        else Modifier,
                    ),
                contentAlignment = Alignment.Center,
            ) {
                if (icon != null) {
                    Image(
                        bitmap = icon.asImageBitmap(),
                        contentDescription = spec.name,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize(),
                    )
                } else {
                    BasicText(
                        spec.name.take(2),
                        style = Type.Body.copy(
                            color = Color.White.copy(alpha = 0.72f),
                            fontWeight = FontWeight.SemiBold,
                        ),
                    )
                }
            }

            Spacer(Modifier.width(16.dp))

            Column(modifier = Modifier.weight(1f)) {
                BasicText(
                    spec.name,
                    style = Type.Body.copy(
                        color = Palette.Label,
                        fontSize = 18.sp,
                        fontWeight = FontWeight.SemiBold,
                    ),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Spacer(Modifier.height(3.dp))
                BasicText(
                    subtitle,
                    style = Type.Caption.copy(color = subColor, fontSize = 13.sp),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }

            Spacer(Modifier.width(14.dp))

            // Focus lives exclusively on the trailing action button pill
            Pressable(
                onClick = onClick,
                focusRequester = focusRequester,
                focusedScale = 1.10f,
            ) { state ->
                val targetBg = when {
                    state.focused -> Color.White
                    dlState is DownloadState.Failed -> Palette.Red.copy(alpha = 0.25f)
                    isPrimaryAction || dlState is DownloadState.Downloading -> Color(0xFF0A84FF).copy(alpha = 0.28f)
                    else -> Color.White.copy(alpha = 0.14f)
                }
                val pillBg by animateColorAsState(targetBg, tween(140, easing = Motion.EaseOut), label = "pill-bg")
                val pillFg = when {
                    state.focused -> Color(0xFF111114)
                    dlState is DownloadState.Failed -> Palette.Red
                    isPrimaryAction || dlState is DownloadState.Downloading -> Color(0xFF5AC8FA)
                    else -> Color.White.copy(alpha = 0.90f)
                }

                Box(
                    modifier = Modifier
                        .widthIn(min = 74.dp)
                        .height(36.dp)
                        .clip(RoundedCornerShape(18.dp))
                        .background(pillBg)
                        .padding(horizontal = 18.dp),
                    contentAlignment = Alignment.Center,
                ) {
                    BasicText(
                        actionLabel,
                        style = Type.Caption.copy(
                            color = pillFg,
                            fontSize = 14.sp,
                            fontWeight = FontWeight.SemiBold,
                        ),
                        maxLines = 1,
                    )
                }
            }
        }

        if (dlState is DownloadState.Downloading) {
            Spacer(Modifier.height(10.dp))
            val animFrac by animateFloatAsState(
                targetValue = dlState.fraction.coerceIn(0.03f, 1f),
                animationSpec = tween(120),
                label = "store-row-progress",
            )
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(4.dp)
                    .clip(RoundedCornerShape(2.dp))
                    .background(Color.White.copy(alpha = 0.14f)),
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxHeight()
                        .fillMaxWidth(animFrac)
                        .clip(RoundedCornerShape(2.dp))
                        .background(Color(0xFF0A84FF)),
                )
            }
        }
    }
}

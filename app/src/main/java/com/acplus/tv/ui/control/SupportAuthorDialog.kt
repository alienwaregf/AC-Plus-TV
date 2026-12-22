package com.acplus.tv.ui.control

import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.remember
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.acplus.tv.R
import com.acplus.tv.ui.components.Pressable
import com.acplus.tv.ui.components.consumeTaps
import com.acplus.tv.ui.components.dismissOnTap
import com.acplus.tv.ui.components.liquidGlass
import com.acplus.tv.ui.components.smoothBackground
import com.acplus.tv.ui.theme.Glyph
import com.acplus.tv.ui.theme.GlyphIcon
import com.acplus.tv.ui.theme.Motion
import com.acplus.tv.ui.theme.Palette
import com.acplus.tv.ui.theme.Type

@Composable
fun SupportAuthorDialog(
    visible: Boolean,
    onDismiss: () -> Unit,
) {
    BackHandler(enabled = visible) { onDismiss() }

    AnimatedVisibility(
        visible = visible,
        enter = fadeIn(tween(220, easing = Motion.EaseOut)),
        exit = fadeOut(tween(180, easing = Motion.EaseOut)),
        modifier = Modifier.fillMaxSize(),
    ) {
        Box(
            Modifier
                .fillMaxSize()
                .dismissOnTap(onDismiss)
                .background(Color.Black.copy(alpha = 0.45f)),
            contentAlignment = Alignment.Center,
        ) {
            val closeFocus = remember { FocusRequester() }
            LaunchedEffect(Unit) {
                withFrameNanos { }
                runCatching { closeFocus.requestFocus() }
            }

            Column(
                modifier = Modifier
                    .width(720.dp)
                    .consumeTaps()
                    .liquidGlass(28.dp)
                    .padding(horizontal = 40.dp, vertical = 34.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    GlyphIcon(Glyph.Heart, Color(0xFFFF453A), 24.dp)
                    BasicText(
                        stringResource(R.string.cc_support_author),
                        style = Type.Title.copy(fontSize = 24.sp, fontWeight = FontWeight.SemiBold),
                    )
                }

                Spacer(Modifier.height(8.dp))
                BasicText(
                    stringResource(R.string.support_author_subtitle),
                    style = Type.Callout.copy(color = Palette.SecondaryLabel, textAlign = TextAlign.Center),
                )

                Spacer(Modifier.height(28.dp))
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.SpaceEvenly,
                    verticalAlignment = Alignment.Top,
                ) {
                    SupportQrCard(R.drawable.qr_author_wechat, R.string.wp_author_wechat)
                    SupportQrCard(R.drawable.qr_buy_coffee, R.string.support_wechat_coffee)
                    SupportQrCard(R.drawable.qr_buy_coffee_alipay, R.string.support_alipay_coffee)
                }

                Spacer(Modifier.height(28.dp))
                Pressable(
                    onClick = onDismiss,
                    focusRequester = closeFocus,
                    focusedScale = 1.05f,
                ) { state ->
                    val bg = if (state.focused) Color.White else Color.White.copy(alpha = 0.14f)
                    val fg = if (state.focused) Color(0xFF1C1C1E) else Palette.Label
                    Box(
                        modifier = Modifier
                            .width(156.dp)
                            .height(44.dp)
                            .smoothBackground(bg, 14.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        BasicText(
                            stringResource(R.string.action_close),
                            style = Type.Body.copy(color = fg, fontWeight = FontWeight.Medium),
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun SupportQrCard(drawableRes: Int, labelRes: Int) {
    Column(
        modifier = Modifier.width(184.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Box(
            modifier = Modifier
                .size(164.dp)
                .smoothBackground(Color.White, 18.dp)
                .padding(12.dp),
            contentAlignment = Alignment.Center,
        ) {
            Image(
                painter = painterResource(drawableRes),
                contentDescription = stringResource(labelRes),
                contentScale = ContentScale.Fit,
                modifier = Modifier.fillMaxSize(),
            )
        }
        Spacer(Modifier.height(12.dp))
        BasicText(
            stringResource(labelRes),
            style = Type.Callout.copy(
                color = Palette.Label,
                fontWeight = FontWeight.Medium,
                textAlign = TextAlign.Center,
            ),
        )
    }
}

package com.acplus.tv.ui.home

import android.view.KeyEvent as NativeKeyEvent
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.focusGroup
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.acplus.tv.R
import com.acplus.tv.settings.AerialSettings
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

enum class PinMode { Unlock, Create }

private const val PIN_LENGTH = 4

@Composable
fun PinPad(visible: Boolean, mode: PinMode?, onDone: () -> Unit, onCancel: () -> Unit) {
    BackHandler(enabled = visible, onBack = onCancel)
    var shown by remember { mutableStateOf(mode) }
    if (mode != null) shown = mode
    AnimatedVisibility(
        visible = visible,
        enter = fadeIn(tween(200, easing = Motion.EaseOut)) + scaleIn(tween(300, easing = Motion.Drawer), initialScale = 0.94f),
        exit = fadeOut(tween(150, easing = Motion.EaseOut)) + scaleOut(tween(150, easing = Motion.EaseOut), targetScale = 0.97f),
        modifier = Modifier.fillMaxSize(),
    ) {
        shown?.let { key(it) { PinPanel(it, onDone, onCancel) } }
    }
}

@Composable
private fun PinPanel(mode: PinMode, onDone: () -> Unit, onCancel: () -> Unit) {
    var entered by remember { mutableStateOf("") }
    var first by remember { mutableStateOf<String?>(null) }
    var error by remember { mutableStateOf<Int?>(null) }
    var arrows by remember { mutableStateOf(if (mode != PinMode.Create) AerialSettings.pinArrows else null) }
    val one = remember { FocusRequester() }
    val choice = remember { FocusRequester() }
    val pad = remember { FocusRequester() }
    LaunchedEffect(arrows) {
        withFrameNanos { }
        runCatching {
            when (arrows) {
                null -> choice.requestFocus()
                true -> pad.requestFocus()
                false -> one.requestFocus()
            }
        }
    }

    fun complete(pin: String) {
        when (mode) {
            PinMode.Unlock -> if (AerialSettings.unlock(pin)) onDone() else error = R.string.pin_wrong
            PinMode.Create -> when (val earlier = first) {
                null -> { first = pin; error = null }
                pin -> { AerialSettings.choosePin(pin, arrows = arrows == true); onDone() }
                else -> { first = null; error = R.string.pin_mismatch }
            }
        }
        entered = ""
    }

    fun type(digit: Char) {
        if (entered.length >= PIN_LENGTH) return
        entered += digit
        if (entered.length == PIN_LENGTH) complete(entered)
    }

    fun erase() { entered = entered.dropLast(1) }

    val title = when {
        mode != PinMode.Create -> R.string.pin_enter
        first == null -> R.string.pin_create
        else -> R.string.pin_confirm
    }
    val hint = when {
        arrows == null -> R.string.pin_kind_hint
        arrows == true -> if (mode == PinMode.Create) R.string.pin_arrows_create_hint else R.string.pin_arrows_hint
        mode == PinMode.Create -> R.string.pin_create_hint
        else -> R.string.pin_enter_hint
    }

    Box(
        Modifier
            .fillMaxSize()
            .dismissOnTap(onCancel)
            .background(Color.Black.copy(alpha = 0.45f))
            .onPreviewKeyEvent { e ->
                val code = e.nativeKeyEvent.keyCode
                if (arrows == true) {
                    val symbol = ARROWS[code]
                    if (symbol == null && code != NativeKeyEvent.KEYCODE_DPAD_CENTER && code != NativeKeyEvent.KEYCODE_ENTER) return@onPreviewKeyEvent false
                    if (e.type == KeyEventType.KeyDown && e.nativeKeyEvent.repeatCount == 0 && symbol != null) type(symbol)
                    return@onPreviewKeyEvent true
                }
                if (e.type != KeyEventType.KeyDown || arrows == null) return@onPreviewKeyEvent false
                when (code) {
                    in NativeKeyEvent.KEYCODE_0..NativeKeyEvent.KEYCODE_9 -> { type('0' + (code - NativeKeyEvent.KEYCODE_0)); true }
                    NativeKeyEvent.KEYCODE_DEL -> { erase(); true }
                    else -> false
                }
            },
        contentAlignment = Alignment.Center,
    ) {
        Column(
            Modifier
                .consumeTaps()
                // The arrows stay among the keys: what lies under the panel can be focused too, and
                // was nearer than 8 for 5, 7 and 9, so focus went out of sight and a second press
                // was needed (Hisense E7Q, Android 14, leaving Kids mode, issue #1766).
                .focusProperties { onExit = { cancelFocusChange() } }
                .focusGroup()
                .liquidGlass(28.dp)
                .padding(horizontal = 36.dp, vertical = 28.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            BasicText(stringResource(title), style = Type.Title)
            Spacer(Modifier.height(6.dp))
            BasicText(
                stringResource(error ?: hint),
                style = Type.Caption.copy(color = if (error != null) Palette.Red else Palette.SecondaryLabel, textAlign = TextAlign.Center),
                modifier = Modifier.widthIn(max = 340.dp),
            )
            if (arrows == null) {
                Spacer(Modifier.height(22.dp))
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    PinKey(onClick = { arrows = false }, focusRequester = choice, width = 150.dp) { fg ->
                        BasicText(stringResource(R.string.pin_kind_digits), style = Type.Headline.copy(color = fg))
                    }
                    PinKey(onClick = { arrows = true }, width = 150.dp) { fg ->
                        BasicText(stringResource(R.string.pin_kind_arrows), style = Type.Headline.copy(color = fg))
                    }
                }
                return@Column
            }
            Spacer(Modifier.height(18.dp))
            Row(
                horizontalArrangement = Arrangement.spacedBy(16.dp),
                modifier = if (arrows == true) Modifier.focusRequester(pad).focusable() else Modifier,
            ) {
                repeat(PIN_LENGTH) { i ->
                    Box(
                        Modifier.size(14.dp).clip(CircleShape)
                            .background(if (i < entered.length) Palette.Label else Color.Transparent)
                            .border(1.5.dp, Palette.Label, CircleShape),
                    )
                }
            }
            if (arrows == true) return@Column
            Spacer(Modifier.height(22.dp))
            val keys = listOf("123", "456", "789", " 0<")
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                keys.forEach { row ->
                    Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        row.forEach { key ->
                            when (key) {
                                ' ' -> Spacer(Modifier.size(64.dp, 48.dp))
                                '<' -> PinKey(onClick = ::erase) { fg -> GlyphIcon(Glyph.ChevronLeft, fg, 18.dp) }
                                else -> PinKey(onClick = { type(key) }, focusRequester = if (key == '1') one else null) { fg ->
                                    BasicText(key.toString(), style = Type.Title.copy(color = fg))
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

private val ARROWS = mapOf(
    NativeKeyEvent.KEYCODE_DPAD_UP to 'U',
    NativeKeyEvent.KEYCODE_DPAD_DOWN to 'D',
    NativeKeyEvent.KEYCODE_DPAD_LEFT to 'L',
    NativeKeyEvent.KEYCODE_DPAD_RIGHT to 'R',
)

@Composable
private fun PinKey(onClick: () -> Unit, focusRequester: FocusRequester? = null, width: Dp = 64.dp, content: @Composable (Color) -> Unit) {
    Pressable(onClick = onClick, focusRequester = focusRequester, focusedScale = 1.08f) { state ->
        val bg by animateColorAsState(if (state.focused) Palette.Focus else Palette.Fill, tween(140, easing = Motion.EaseOut), label = "pin-key")
        Box(Modifier.size(width, 48.dp).smoothBackground({ bg }, 12.dp), contentAlignment = Alignment.Center) {
            content(if (state.focused) Palette.OnFocus else Palette.Label)
        }
    }
}

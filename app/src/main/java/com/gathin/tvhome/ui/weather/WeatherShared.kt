package com.gathin.tvhome.ui.weather

import android.graphics.BitmapFactory
import android.util.LruCache
import androidx.compose.foundation.Image
import androidx.compose.foundation.MutatorMutex
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.animateScrollBy
import androidx.compose.foundation.gestures.stopScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember

import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.painter.BitmapPainter
import androidx.compose.ui.graphics.painter.ColorPainter
import androidx.compose.ui.graphics.painter.Painter

import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.gathin.tvhome.R
import com.gathin.tvhome.ui.components.Pressable
import com.gathin.tvhome.ui.theme.Type
import com.gathin.tvhome.weather.HourForecast
import com.gathin.tvhome.weather.Weather
import com.gathin.tvhome.weather.WeatherPageData
import com.gathin.tvhome.weather.WeatherPageDay
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.TextStyle
import java.util.Locale
import kotlin.math.abs
import kotlin.math.roundToInt
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Deferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.launch


// Weather UI shared by the full page (WeatherPage.kt) and the Top Shelf
// preview (WeatherShelf below): palettes, condition icons, formatters,
// day/hour cards. Nothing here fetches data — both callers read the same
// shared cache (Weather.pageData).

// Local palette only: dark (user 2026-12-04 — the light theme is deleted,
// the weather page and Shelf are dark-only). Theme.kt is untouched.
internal data class WpPalette(
    val bg: Color,
    val card: Color,
    val chip: Color,
    val text: Color,
    val secondary: Color,
    val accent: Color,
)

internal val DarkPalette = WpPalette(
    // Pure black for OLED (user 2026-12-03); cards stay dark grey on top.
    bg = Color(0xFF000000),
    card = Color(0xFF1C1C1F),
    chip = Color(0xFF2C2C2E),
    text = Color(0xFFF2F2F5),
    secondary = Color(0x99EBEBF5),
    accent = Color(0xFF0A84FF),
)

// Shelf hero secondary text on the photo banner (apple-design
// 2026-12-05): #C7C7CC measures 5.22:1 on the banner's brightest
// part, where the palette secondary (0x99EBEBF5) only reaches
// ~3.9:1. The page is pure black and keeps its own secondary;
// this is Shelf-only, so the palette is untouched.
internal val ShelfHeroSecondary = Color(0xFFC7C7CC)

// Sunrise / sunset chips keep fixed colours in both themes: sunrise bright,
// sunset dark (user decision 2026-12-03).
internal val SunriseBg = Color(0xFFFFF3D6)
internal val SunriseFg = Color(0xFF6B3F00)
internal val SunsetBg = Color(0xFF2D2A55)
internal val SunsetFg = Color(0xFFFFFFFF)

// Weekend day cards (user 2026-12-03): a fixed warm rice-white （米白）,
// the same in both themes — #F5F0E1 read as white, not rice-coloured,
// so it is now a warmer, more yellow #EFE3C0. Text on it is dark
// (WeekendFg). Focused (blue) and "today" (blue) still win over it.
internal val WeekendBg = Color(0xFFEFE3C0)
internal val WeekendFg = Color(0xFF1C1C1F)

// Wind direction names, from QWeather's official documentation
// "Wind direction and scale" (https://dev.qweather.com/docs/resource/wind-info/):
// the v1 API returns only the compass code; the Chinese names live in the
// docs, not in the response. Display uses the compass name — the official
// name with the trailing "风" dropped (e.g. 东南偏东风 -> 东南偏东,
// 东南风 -> 东南， 北风 -> 北； 无持续风向 and 风向变化不定 have no
// trailing 风 and are unchanged). Unknown codes fall back to the raw code.
internal fun windDirZh(code: String): String = when (code.lowercase()) {
    "n" -> "北"
    "nne" -> "东北偏北"
    "ne" -> "东北"
    "ene" -> "东北偏东"
    "e" -> "东"
    "ese" -> "东南偏东"
    "se" -> "东南"
    "sse" -> "东南偏南"
    "s" -> "南"
    "ssw" -> "西南偏南"
    "sw" -> "西南"
    "wsw" -> "西南偏西"
    "w" -> "西"
    "wnw" -> "西北偏西"
    "nw" -> "西北"
    "nnw" -> "西北偏北"
    "none" -> "无持续风向"
    "vrb" -> "风向变化不定"
    else -> code
}

// Two-character wind direction (user 2026-12-03, superseded 2026-12-04):
// the 8 "偏" (off-cardinal) directions merge into their main direction
// (e.g. 东北偏北 / 东北偏东 -> 东北). Kept for reference; the day card
// and the detail line now use windDirFull (full name with 风, no 🌬️).
internal fun windDirShort(code: String): String = when (code.lowercase()) {
    "n" -> "北"
    "nne", "ne", "ene" -> "东北"
    "e" -> "东"
    "ese", "se", "sse" -> "东南"
    "s" -> "南"
    "ssw", "sw", "wsw" -> "西南"
    "w" -> "西"
    "wnw", "nw", "nnw" -> "西北"
    "none" -> "无持续风向"
    "vrb" -> "风向变化不定"
    else -> code
}

// Full official wind name WITH the trailing 风 (e.g. 东南风, 东北偏东风),
// for the day-card wind row and the hourly detail line (user 2026-12-04):
// the 🌬️ is dropped and the direction is the full official name.
// windDirZh drops the trailing 风; this keeps it. none/vrb have no 风
// and are unchanged; an unknown code falls back to the raw code.
internal fun windDirFull(code: String): String {
    val zh = windDirZh(code)
    return when (code.lowercase()) {
        "n", "nne", "ne", "ene", "e", "ese", "se", "sse", "s", "ssw", "sw", "wsw", "w", "wnw", "nw", "nnw" -> zh + "风"
        else -> zh
    }
}

// City-row date line, shared by the page and the Top Shelf preview so the
// format can never drift between them.
internal fun weatherDateLine(now: LocalDateTime): String {
    val zh = Locale.getDefault().language == "zh"
    return now.format(
        DateTimeFormatter.ofPattern(
            if (zh) "M月d日 EEEE HH:mm" else "EEEE, MMM d · HH:mm",
            Locale.getDefault(),
        ),
    )
}

// Quiet sunrise / sunset chip: fixed bright colour for sunrise, fixed dark
// colour for sunset, in both themes. Single line, never wraps: a wrapped
// chip grows ~18dp taller and its second line is cut at the hero bottom
// (Shelf 2026-12-04 TV photo: "🌇 日落" showed, "17:01" was cut). The
// horizontal padding is a parameter so the Shelf can narrow it (12dp):
// the Shelf's left column is only 240dp and the two chips + 10dp spacing
// only just fit at 16dp — the sunset chip wrapped. The page keeps the
// default 16dp (its left column is 280dp, the chips already fit).
@Composable
internal fun SunChip(sunrise: Boolean, text: String, horizontalPadding: Dp = 16.dp) {
    Box(
        Modifier.clip(RoundedCornerShape(18.dp))
            .background(if (sunrise) SunriseBg else SunsetBg)
            .padding(horizontal = horizontalPadding, vertical = 6.dp),
    ) {
        BasicText(
            text,
            style = Type.Callout.copy(color = if (sunrise) SunriseFg else SunsetFg, fontFamily = PingFang, fontWeight = FontWeight.W500),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
internal fun DayCard(day: WeatherPageDay, today: Boolean, palette: WpPalette, modifier: Modifier = Modifier, focusRequester: FocusRequester? = null, compact: Boolean = false, focusable: Boolean = true, onClick: () -> Unit = {}, revealVertically: (suspend () -> Unit)? = null, compactExtra: Dp = 0.dp) {
    val locale = Locale.getDefault()
    val date = runCatching { LocalDate.parse(day.date) }.getOrNull()
    // Weekend (Saturday/Sunday) by the parsed date's dayOfWeek, never by
    // the weekday string. Focused (blue) and "today" (blue) win over the
    // weekend colour — see the background line below.
    val weekend = date?.dayOfWeek == DayOfWeek.SATURDAY || date?.dayOfWeek == DayOfWeek.SUNDAY
    // Wind line for the day, from the already-parsed daytime wind:
    // full official direction WITH 风 (windDirFull, e.g. 东南风) + no-space
    // m/s speed, no 🌬️ (user 2026-12-04), e.g. "东南风 6m/s". Null when
    // the day has no wind data at all; the slot stays (blank) so the rows
    // below it never shift, same as the precipitation slot.
    val windLine = buildList {
        day.windDir?.takeIf { it.isNotBlank() }?.let { add(windDirFull(it)) }
        day.windMs?.let { add(formatMs(it)) }
    }.joinToString(" ").takeIf { it.isNotBlank() }
    // Every row lives in a fixed-height slot, so weekday, date, icon,
    // condition, temperature, wind and precipitation land at exactly the
    // same Y on all seven cards. The old SpaceBetween layout gave 5-row
    // cards (dry days) wider gaps than 6-row cards, so the date row
    // drifted by ~21px, the icon row by ~12px and the temp row by ~12px
    // across cards (measured on the 15:29 TV photo). The precipitation
    // slot is always present — blank on dry days — so it can never shift
    // the rows above it. The wind slot above it works the same way:
    // blank when the day has no wind data. Slots + spacers + padding
    // add up to exactly the 232dp card height (280dp on the page, for
    // the
    // Top Shelf preview). Page slots: weekday 20, gap 20, date 16,
    // gap 24, icon 44, gap 20, condition 20, gap 18, temp 20, gap 14,
    // wind 16, gap 8, precip 16 (= 256 + 24 padding). The page gaps
    // were stretched +20dp in total (user 2026-12-04: the empty space
    // below the first row, fill it by making the day cards taller).
    // Compact slots (Shelf only; the page uses the 280dp slots above):
    // weekday 20, gap 7, date 16, gap 8, icon 44, gap 7, condition 20,
    // gap 5, temp 20, gap 3, wind 16, gap 2, precip 16 (= 184 + 16
    // padding = 200dp). The card's height is set by the caller's Row,
    // so the slots must add up to exactly the Row's height.
    // compactExtra (user 2026-12-06, TV photo: the hourly row is gone
    // and the Shelf ends ~94.5dp above the Dock plate): the Shelf
    // passes its share of the extra height here, and it is spread
    // inside the card so the slots still add up exactly — icon +20%,
    // each of the 6 gaps +11%, top/bottom padding +7% each
    // (20 + 66 + 14 = 100%). The page never passes it (0.dp), so the
    // page cards do not move. Temperature is one short line ("11°~16°") and
    // precipitation is just the number ("3.4mm", no prefix), so neither
    // can wrap or truncate in the ~60dp of text width a 72dp card leaves.
    // Display-only (user 2026-12-04): the day cards are not focusable —
    // focusing them is meaningless. On the page it is read-only; in the
    // Top Shelf preview confirming a card opens the page (via the hour
    // cards / tile). No scale-up (the seven cards sit tight in a row),
    // and the card keeps its fixed 280dp / 232dp height (the page
    // gaps were stretched +20dp in 2026-12-04 to fill the empty space
    // below the first row; the compact slots follow the drawing's
    // layout, trimmed to fit above the Dock, since 2026-12-05). UP
    // from an
    // hour card no longer lands here; the hourly row is the topmost
    // focusable row, so UP from it stays put (geometric search, no
    // custom wiring).
    Pressable(onClick = onClick, modifier = modifier, focusedScale = 1f, focusRequester = focusRequester, enabled = focusable) { state ->
        // Guarded reveal (2026-12-03 TV "twitch"): the old unconditional
        // bringIntoView() scrolled the vertical Column on every focus
        // gain, even when the card was already fully visible, and raced
        // the focus move itself. Now the caller only scrolls when the
        // row is actually out of view; a visible card triggers nothing.
        LaunchedEffect(state.focused) {
            if (state.focused) revealVertically?.invoke()
        }
        // Fill the slot's width: without this the column sized to its
        // widest text line, so cards with shorter text showed a
        // narrower background than their neighbours even though the
        // slots are equal (user report 2026-12-03, third time).
        Column(
            Modifier
                .fillMaxWidth()
                .fillMaxHeight()
                .clip(RoundedCornerShape(16.dp))
                .background(if (state.focused) palette.accent else if (today) palette.chip else if (weekend) WeekendBg else palette.card)
                .padding(top = if (compact) 8.dp + compactExtra * 0.07f else 12.dp, bottom = if (compact) 8.dp + compactExtra * 0.07f else 12.dp, start = 4.dp, end = 4.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Box(Modifier.height(if (compact) 20.dp else 20.dp), contentAlignment = Alignment.Center) {
                BasicText(
                    if (today) stringResource(R.string.weather_today)
                    else date?.dayOfWeek?.getDisplayName(TextStyle.SHORT, locale).orEmpty(),
                    style = Type.Callout.copy(color = if (state.focused) Color.White else if (today) palette.accent else if (weekend) WeekendFg else palette.text, fontFamily = PingFang, fontWeight = FontWeight.W500),
                )
            }
            Spacer(Modifier.height(if (compact) 7.dp + compactExtra * 0.11f else 20.dp))
            Box(Modifier.height(if (compact) 16.dp else 16.dp), contentAlignment = Alignment.Center) {
                BasicText(
                    date?.format(DateTimeFormatter.ofPattern("M/d")).orEmpty(),
                    style = Type.Caption.copy(color = if (state.focused) Color.White else if (weekend && !today) WeekendFg else palette.secondary, fontFamily = PingFang, fontWeight = FontWeight.W400),
                )
            }
            Spacer(Modifier.height(if (compact) 8.dp + compactExtra * 0.11f else 24.dp))
            Box(Modifier.height(if (compact) 44.dp + compactExtra * 0.2f else 44.dp), contentAlignment = Alignment.Center) {
                Image(
                    qwPainter(day.code, dark = true), null, Modifier.size(if (compact) 44.dp + compactExtra * 0.2f else 44.dp),
                    colorFilter = if (state.focused) ColorFilter.tint(Color.White) else null,
                )
            }
            Spacer(Modifier.height(if (compact) 7.dp + compactExtra * 0.11f else 20.dp))
            Box(Modifier.height(if (compact) 20.dp else 20.dp), contentAlignment = Alignment.Center) {
                BasicText(
                    day.text ?: stringResource(conditionRes(day.code)),
                    style = Type.Callout.copy(color = if (state.focused) Color.White else if (weekend && !today) WeekendFg else palette.text, fontFamily = PingFang, fontWeight = FontWeight.W400),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Spacer(Modifier.height(if (compact) 5.dp + compactExtra * 0.11f else 18.dp))
            Box(Modifier.height(if (compact) 20.dp else 20.dp), contentAlignment = Alignment.Center) {
                BasicText(
                    when {
                        day.low != null && day.high != null -> "${day.low}°~${day.high}°"
                        day.high != null -> "${day.high}°"
                        day.low != null -> "${day.low}°"
                        else -> ""
                    },
                    style = Type.Body.copy(color = if (state.focused) Color.White else if (weekend && !today) WeekendFg else palette.text, fontSize = 15.sp, fontFamily = PingFang, fontWeight = FontWeight.W400),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Spacer(Modifier.height(if (compact) 3.dp + compactExtra * 0.11f else 14.dp))
            Box(Modifier.height(if (compact) 16.dp else 16.dp), contentAlignment = Alignment.Center) {
                windLine?.let {
                    BasicText(
                        it,
                        style = Type.Caption.copy(color = if (state.focused) Color.White else if (weekend && !today) WeekendFg else palette.secondary, fontSize = 9.5.sp, fontFamily = PingFang, fontWeight = FontWeight.W400),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            Spacer(Modifier.height(if (compact) 2.dp + compactExtra * 0.11f else 8.dp))
            Box(Modifier.height(if (compact) 16.dp else 16.dp), contentAlignment = Alignment.Center) {
                if (day.precipMm != null && day.precipMm > 0) {
                    BasicText(
                        "💧${formatMmCompact(day.precipMm)}",
                        style = Type.Caption.copy(color = if (state.focused) Color.White else if (weekend && !today) WeekendFg else palette.secondary, fontFamily = PingFang, fontWeight = FontWeight.W400, lineHeight = 18.sp),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

@Composable
internal fun HourCard(
    hour: HourForecast,
    index: Int,
    palette: WpPalette,
    days: List<WeatherPageDay> = emptyList(),
    focusRequester: FocusRequester? = null,
    onFocused: (Int) -> Unit,
    modifier: Modifier = Modifier,
    compact: Boolean = false,
    focusable: Boolean = true,
    listState: LazyListState? = null,
    revealer: LazyRowRevealer? = null,
    revealVertically: (suspend () -> Unit)? = null,
    onClick: (() -> Unit)? = null,
    onKey: ((KeyEvent) -> Boolean)? = null,
    // Tighten (Shelf only, adaptive to the Dock plate — see
    // WeatherShelfTop): when the plate top leaves too little room
    // above it, the hourly cards give back vertical space. 0.dp
    // keeps the current 77.8dp card exactly; the page never passes
    // it. Padding, gaps and icon shrink together, with floors that
    // keep the card readable (3dp padding, 2dp gaps, 16dp icon).
    tighten: Dp = 0.dp,
) {
    val at = LocalDateTime.ofInstant(Instant.ofEpochMilli(hour.timeMs), ZoneId.systemDefault())
    // Compact vertical rhythm, tightened when the Shelf asks:
    // at tighten 12dp the card is 65.8dp (padding 6->3 each side,
    // gaps 4->2, icon 20->18). At 0dp every value is the current
    // one, so the 5/6-icon Dock layouts do not move by a pixel.
    val hourVPad = if (compact) (6.dp - tighten * 0.25f).coerceAtLeast(3.dp) else 10.dp
    val hourVGap = if (compact) (4.dp - tighten * (1f / 6f)).coerceAtLeast(2.dp) else 6.dp
    val hourIconSize = if (compact) (20.dp - tighten * (1f / 6f)).coerceAtLeast(16.dp) else 40.dp
    // Guarded reveal (2026-12-03 TV "twitch"): the old unconditional
    // bringIntoView() scrolled BOTH the vertical Column and the
    // horizontal LazyRow on every focus gain — even when the card was
    // already fully visible — so each day/hour hop re-scrolled and
    // visibly jerked. Now each axis only scrolls when the card is
    // actually out of view, and by the smallest amount that makes it
    // fully visible. At open hour 0 is visible on both axes, so this
    // is a no-op there and cannot fight the scrollTo(0) reset.
    // No scale-up on focus (focusedScale = 1f, like DayCard and
    // FocusCell): the 1.06f default grew the focused hour card 6%,
    // and at the first/last position its outer edge stuck past the
    // LazyRow viewport and was clipped.
    Pressable(onClick = onClick ?: { onFocused(index) }, modifier = modifier, focusedScale = 1f, focusRequester = focusRequester, enabled = focusable, onKey = onKey) { state ->
        LaunchedEffect(state.focused) {
            if (state.focused) {
                onFocused(index)
                if (revealer != null) revealer.reveal(index)
                else listState?.let { revealInLazyRow(it, index) }
                revealVertically?.invoke()
            }
        }
        Column(
            Modifier.width(if (compact) 84.dp else 96.dp)
                .clip(RoundedCornerShape(14.dp))
                .background(if (state.focused) palette.accent else palette.card)
                .padding(vertical = hourVPad),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            BasicText(
                at.format(DateTimeFormatter.ofPattern("HH:mm")),
                style = Type.Callout.copy(color = if (state.focused) Color.White else palette.secondary, fontFamily = PingFang, fontWeight = FontWeight.W500),
            )
            Spacer(Modifier.height(hourVGap))
            // The focused card is bright blue, so a blue cloud icon on it
            // is nearly invisible. Tint the icon white while focused;
            // the layout (time / icon / temp, 10dp padding top and
            // bottom) is identical for focused and unfocused cards.
            // Night twin: after sunset the hour shows the moon version
            // (e.g. 101 -> 101n); codes without a night drawing keep
            // the day drawing. Icons always use the dark-theme PNG
            // (dark-only page, user 2026-12-04).
            val night = isNightHour(hour.timeMs, days)
            val iconCode = if (night) nightCode(hour.code) else hour.code
            Image(
                qwPainter(iconCode, dark = true), null, Modifier.size(hourIconSize),
                colorFilter = if (state.focused) ColorFilter.tint(Color.White) else null,
            )
            Spacer(Modifier.height(hourVGap))
            BasicText(
                hour.tempC?.let { "$it°" } ?: "",
                style = Type.Body.copy(color = if (state.focused) Color.White else palette.text, fontFamily = PingFang, fontWeight = FontWeight.W400),
            )
        }
    }
}

// Scroll a LazyRow just enough to make item [index] fully visible, and
// nothing at all when it already is. The scroll is RELATIVE (animateScrollBy
// with the exact overflow in px), never an absolute re-target:
// the old animateScrollToItem(index, offset) re-aimed the item at an
// absolute position on every focus gain, and when the user pressed RIGHT
// rapidly the overlapping animations — each computed from a mid-flight
// layout — compounded and dragged the row past the focused card, so the
// card drifted left toward the middle and the row felt like a magnet
// pulling it back (2026-12-04 TV video: focus stayed on 12:00 while the
// row slid right by a whole card, 08:00 -> 09:00 leftmost). A relative
// scroll only moves the exact overflow (just enough to reveal the card's
// edge), and a second call recomputes from the current layout and finds
// ~0 overflow, so it can never overshoot or pull the card to the middle.
// Left-edge gap scrolls left by the cut-off amount, right-edge gap scrolls
// right by the overflow; an item that is not composed yet is brought in
// with animateScrollToItem (same minimal target as before) — never a bare
// scrollToItem(index), which would yank a right-side target all the way
// to the row's start edge. Only one scroll per focus gain, and once the
// row lands it stays (no second scroll racing it).
// Internal so the page's DayCard DOWN handler (WeatherPage.kt) can
// scroll the row before focusing a target that may be disposed.
// Serialised, cancellable reveal for one LazyRow, copying the

// LatestBringIntoView pattern (ui/wallpaper): a MutatorMutex makes
// read-then-scroll atomic, and a pending counter + stopScroll()
// cancels a stale in-flight scroll when a newer focus gain arrives,
// so only the latest reveal runs. Without this, rapid left/right
// presses let several focus gains each read the same not-yet-scrolled
// layout and each scroll once, stacking into a whole-card overshoot
// (the "magnet": the row slid a full card even when the new focus
// was already fully visible, 2026-12-04 TV video). One revealer per
// row, shared by all its cards, so the mutex actually serialises
// across cards. The page owns one (WeatherPage.kt); the Shelf keeps
// the direct revealInLazyRow call (untouched).
internal class LazyRowRevealer(private val listState: LazyListState) {
    private val requests = MutatorMutex()
    private var pendingRequests = 0
    suspend fun reveal(index: Int) {
        val replacing = pendingRequests > 0
        pendingRequests++
        try {
            requests.mutate {
                if (replacing) listState.stopScroll()
                revealInLazyRow(listState, index)
            }
        } finally {
            pendingRequests--
        }
    }
}

internal suspend fun revealInLazyRow(listState: LazyListState, index: Int) {
    val info = listState.layoutInfo
    val item = info.visibleItemsInfo.firstOrNull { it.index == index }
    if (item == null) {
        val visible = info.visibleItemsInfo
        if (visible.isEmpty()) {
            listState.animateScrollToItem(index)
            return
        }
        val start = info.viewportStartOffset
        val end = info.viewportEndOffset
        when {
            index < visible.first().index -> listState.animateScrollToItem(index, 0)
            index > visible.last().index ->
                listState.animateScrollToItem(index, (end - visible.first().size - start).coerceAtLeast(0))
            else -> listState.animateScrollToItem(index)
        }
        return
    }
    val start = info.viewportStartOffset
    val end = info.viewportEndOffset
    when {
        // Cut off at the left: scroll left by exactly the cut-off amount.
        item.offset < start -> listState.animateScrollBy((item.offset - start).toFloat())
        // Over the right edge: scroll right by exactly the overflow.
        item.offset + item.size > end ->
            listState.animateScrollBy((item.offset + item.size - end).toFloat())
        else -> { /* Already fully visible: no scroll at all. */ }
    }
}

@Composable
internal fun InfoChip(text: String, palette: WpPalette) {
    Box(
        Modifier.clip(RoundedCornerShape(18.dp)).background(palette.chip)
            .padding(horizontal = 16.dp, vertical = 10.dp),
    ) {
        BasicText(text, style = Type.Callout.copy(color = palette.text, fontFamily = PingFang, fontWeight = FontWeight.W500))
    }
}

// Warning pill colours for the Shelf hero — the same level
// colours as the page's WarningPill (user sketch 2026-12-03): the
// pill takes the warning's own level colour, read from the level
// word in the title. The page's versions are private to
// WeatherPage.kt, so the Shelf keeps its own identical copy (same
// values, same rule). Text colour by level (apple-design
// 2026-12-05): blue/red pills take white text, yellow/orange
// pills take dark text #1C1C1E — every combination is >= 4.5:1.
internal fun shelfWarningPillColors(title: String): Pair<Color, Color> = when {
    title.contains("黄色") -> Color(0xFFFFEB3B) to Color(0xFF1C1C1E)
    title.contains("橙色") -> Color(0xFFFF9800) to Color(0xFF1C1C1E)
    title.contains("蓝色") -> Color(0xFF1976D2) to Color.White
    title.contains("红色") -> Color(0xFFD32F2F) to Color.White
    else -> Color(0xFFFFEB3B) to Color(0xFF1C1C1E)
}

// Coloured warning pill for the Shelf hero (apple-design
// 2026-12-05): fixed 220x26dp, 13dp corner, text centred on one
// line. The text drops from 13sp to 12sp when it does not fit —
// never truncated (the old ellipsis is gone). If it still does
// not fit at 12sp it draws past the pill edge, clipped by the
// pill shape; that case is not handled here — report it instead
// of silently ellipsising. Unlike the page's pill (which wraps):
// the hero column is 220dp wide, and a wrapping pill would grow
// the column. The full title is on the weather page. Height is
// 32dp with a 16dp corner (user 2026-12-05: 26dp felt cramped,
// the text looked pressed).
@Composable
internal fun ShelfWarningPill(text: String, bg: Color, fg: Color) {
    var fontSize by remember(text) { mutableStateOf(13.sp) }
    Box(
        Modifier.width(220.dp).height(32.dp)
            .clip(RoundedCornerShape(16.dp)).background(bg),
        contentAlignment = Alignment.Center,
    ) {
        BasicText(
            text,
            style = Type.Callout.copy(color = fg, fontSize = fontSize, fontFamily = PingFang, fontWeight = FontWeight.W500),
            maxLines = 1,
            overflow = TextOverflow.Visible,
            onTextLayout = { result ->
                if (result.hasVisualOverflow && fontSize > 12.sp) fontSize = 12.sp
            },
        )
    }
}

// Shelf sun chip (apple-design 2026-12-05): the Shelf's own chip,
// NOT SunChip — SunChip is shared with the page (fixed beige /
// indigo fills) and must not change. Both chips are identical:
// white 10% fill, 12dp corner, 106dp wide, 24dp high, 13sp
// medium text, centred. The sunrise / sunset mark is an emoji,
// not a line icon (user 2026-12-05: "日落日出我不要那个图标，
// 就用emoji") — 🌅 for sunrise, 🌇 for sunset, the same as the
// chips showed before the redesign.
@Composable
internal fun ShelfSunChip(sunrise: Boolean, text: String) {
    Box(
        Modifier.width(106.dp).height(24.dp)
            .clip(RoundedCornerShape(12.dp))
            .background(Color.White.copy(alpha = 0.10f)),
        contentAlignment = Alignment.Center,
    ) {
        BasicText(
            (if (sunrise) "🌅 " else "🌇 ") + text,
            style = Type.Callout.copy(color = DarkPalette.text, fontSize = 13.sp, fontFamily = PingFang, fontWeight = FontWeight.W500),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

// One index row in the Shelf hero, 220dp wide (the hero content
// width): [16dp emoji] 8dp [62dp label] flexible gap [value,
// right-aligned on the 220dp edge]. Label and value are 15sp
// (was 14sp): 4 CJK chars at 15sp need exactly 60dp (PingFang
// advance is 1.000em, measured from the font file), so the label
// is 62dp — 2dp of rounding slack. The old fixed layout (label
// 58dp, value right after it) left the values ending ~50dp short
// of the content edge (TV photo IMG_1492); right-aligning them
// puts all four values on one vertical edge (layout.md:
// alignment makes content easier to scan).
// The icon is an emoji at 15sp, the same size as the label text
// (user 2026-12-06: emoji, not line icons — same direction as
// sunrise/sunset). Emoji are text glyphs, so the emoji's visual
// centre is the row centre, like the label ink centre (10.00dp
// in the 20dp row, rendered from the PingFang files at 15sp) —
// no centroid shifts needed. The four line icons and the r12
// centroid table are deleted with this change
// (WeatherHeroIcons.kt). The emoji colour is the same light
// grey the old icons used; colour emoji ignore it, a
// single-colour glyph takes it as a tint.
@Composable
private fun ShelfIndexRow(emoji: String, label: String, value: String, valueColor: Color) {
    Row(Modifier.width(220.dp), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.width(16.dp).height(20.dp), contentAlignment = Alignment.Center) {
            BasicText(
                emoji,
                style = Type.Callout.copy(color = ShelfHeroSecondary, fontSize = 15.sp, lineHeight = 20.sp, fontFamily = PingFang, fontWeight = FontWeight.W400),
                maxLines = 1,
            )
        }
        BasicText(
            label,
            style = Type.Callout.copy(color = ShelfHeroSecondary, fontSize = 15.sp, lineHeight = 20.sp, fontFamily = PingFang, fontWeight = FontWeight.W400),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(start = 8.dp).width(62.dp),
        )
        Spacer(Modifier.weight(1f))
        BasicText(
            value,
            style = Type.Callout.copy(color = valueColor, fontSize = 15.sp, lineHeight = 20.sp, fontFamily = PingFang, fontWeight = FontWeight.W500),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

// Night twin for a day code (161 high-res set): only codes with a real
// night drawing get an "n" twin; 104 (overcast) has no night file, so it
// uses 154 (same overcast drawing). 154 itself maps to 154n for
// completeness (day/night 154 images are pixel-identical).
internal fun nightCode(code: String): String = when (code) {
    "100" -> "100n"
    "101" -> "101n"
    "102" -> "102n"
    "103" -> "103n"
    "104" -> "154"
    "154" -> "154n"
    "300" -> "300n"
    "301" -> "301n"
    "405" -> "405n"
    "406" -> "406n"
    "407" -> "407n"
    else -> code
}

// Hero (current-condition) icon theme at night (user 2026-12-04: 06:04,
// before the 06:52 sunrise, the fog icon was bright). Codes with a real
// night drawing use the "n" twin and keep the dark-theme asset. Codes
// without one (fog, rain, snow, ...) have no night file, and their
// dark-theme asset is bright by design, so at night they use the
// light-theme asset instead — its drawing is the darker one. Daytime
// is unchanged. The page is dark-only, so the theme is always dark.
internal fun heroIconDark(code: String, day: Boolean): Boolean =
    if (!day && nightCode(code) == code) false else true

// True when the hour falls outside that day's sunrise-sunset (night).
// Finds the forecast day matching the hour's date; falls back to
// 06:00-18:00 when astro is missing.
internal fun isNightHour(timeMs: Long, days: List<WeatherPageDay>): Boolean {
    val at = LocalDateTime.ofInstant(Instant.ofEpochMilli(timeMs), ZoneId.systemDefault())
    val day = days.firstOrNull { it.date == at.toLocalDate().toString() } ?: days.getOrNull(0)
    val rise = parseHhmm(day?.sunrise)
    val set = parseHhmm(day?.sunset)
    if (rise != null && set != null) {
        val mins = at.hour * 60 + at.minute
        return mins < rise || mins >= set
    }
    val mins = at.hour * 60 + at.minute
    return mins < 6 * 60 || mins >= 18 * 60
}

// QWeather condition icon for a code
// (drawable-nodpi/qw_<code>_<light|dark>.png, the 424px set cropped to
// the drawing's alpha bbox, no transparent padding). A night twin code
// (ending in "n", e.g. "100n") falls back to the day code in the same
// theme when there is no night file (dark 405n does not exist) — never
// straight to the app icon. Anything else unknown falls back to the
// feature icon.
// Process-wide decoded-icon cache (user 2026-12-05 perf fix, cause 1):
// the same icon PNG used to be decoded once per call site — remember()
// is per composition — so three rainy day cards held three copies of the
// same bitmap and the Shelf carried ~10MB of duplicates. Decode once per
// resource id, reuse everywhere (Shelf + full page share this cache).
// 16MB cap, sized in KB; one 424px icon is ~700KB.
private val qwBitmapCache = object : LruCache<Int, ImageBitmap>(16 * 1024) {
    override fun sizeOf(key: Int, value: ImageBitmap): Int =
        value.width * value.height * 4 / 1024
}

// Background decode (user 2026-12-05): decoding a 424px PNG on the
// main thread stalls the frame that first shows the icon. Decode on
// Dispatchers.IO instead, and share one in-flight job per resource id
// so 18 cards showing the same icon do not decode it 18 times.
// applicationContext is used so the long-lived scope never holds an Activity.
private val qwDecodeScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
private val qwDecodeJobs = ConcurrentHashMap<Int, Deferred<ImageBitmap?>>()

private fun qwDecodeAsync(context: android.content.Context, res: Int): Deferred<ImageBitmap?> =
    qwDecodeJobs.computeIfAbsent(res) {
        qwDecodeScope.async {
            try {
                qwBitmapCache.get(res) ?: runCatching {
                    BitmapFactory.decodeResource(context.resources, res)?.asImageBitmap()
                }.getOrNull()?.also { qwBitmapCache.put(res, it) }
            } finally {
                qwDecodeJobs.remove(res)
            }
        }
    }

@Composable
internal fun qwPainter(code: String, dark: Boolean = false): Painter {
    val context = LocalContext.current
    val appContext = remember(context) { context.applicationContext }
    val theme = if (dark) "dark" else "light"
    val res = remember(code, dark) {
        val candidates = buildList {
            add("qw_${code}_$theme")
            if (code.endsWith("n")) add("qw_${code.dropLast(1)}_$theme")
        }
        candidates.firstNotNullOfOrNull { name ->
            context.resources.getIdentifier(name, "drawable", context.packageName)
                .takeIf { it != 0 }
        } ?: R.drawable.ic_weather
    }
    // High-quality sampling (user 2026-12-03, rough icons on TV):
    // painterResource builds a BitmapPainter with the default
    // FilterQuality.Low (bilinear), and a 424->88px downscale with plain
    // bilinear undersamples, so diagonal edges stair-step. Build the
    // painter ourselves with FilterQuality.High (bicubic) instead; the
    // downscale test (bilinear vs Lanczos at 88/104/80px) showed the
    // high-quality resample has a ~25-30% wider soft edge band.
    // BitmapFactory decodes the same nodpi PNG (424px cropped to bbox, no scaling).
    // Shared decode cache (cause 1): the same bitmap is reused by every
    // card that shows this icon, so it is decoded once per app lifetime
    // instead of once per call site. Cache hits return synchronously on
    // the main thread (a map lookup, no decode); only a miss awaits the
    // background job, and the card shows a transparent placeholder of
    // the same fixed size until the bitmap arrives, so layout never shifts.
    val bitmap by produceState<ImageBitmap?>(initialValue = qwBitmapCache.get(res), key1 = res) {
        if (value == null) {
            value = qwDecodeAsync(appContext, res).await()
        }
    }
    return remember(bitmap) {
        bitmap?.let { BitmapPainter(it, filterQuality = FilterQuality.High) }
            ?: ColorPainter(Color.Transparent)
    }
}

// Fallback condition text for a code, used only when QWeather sent no text.
internal fun conditionRes(code: String): Int = when (code.toIntOrNull()) {
    100, 150 -> R.string.weather_clear
    101, 151 -> R.string.weather_partly_cloudy
    102, 152 -> R.string.weather_less_cloudy
    103, 104, 153, 154 -> R.string.weather_cloudy
    300, 301, 350, 351 -> R.string.weather_shower
    302, 303, 304 -> R.string.weather_thunder_shower
    305, 306, 307, 308, 309, 399, 314 -> R.string.weather_light_rain
    315 -> R.string.weather_moderate_rain
    310, 311, 312, 316, 317, 318 -> R.string.weather_storm_rain
    313, 404, 405, 406 -> R.string.weather_sleet
    400, 407, 408, 456, 457, 499 -> R.string.weather_light_snow
    401, 409 -> R.string.weather_moderate_snow
    402, 410 -> R.string.weather_heavy_snow
    403 -> R.string.weather_storm_snow
    500, 501, 509, 510, 514, 515 -> R.string.weather_fog
    502, 511, 512, 513 -> R.string.weather_haze
    503, 504 -> R.string.weather_dust
    507, 508 -> R.string.weather_sand
    800, 801, 802, 803, 804, 805, 806, 807 -> R.string.weather_wind
    900 -> R.string.weather_clear
    else -> R.string.weather_cloudy
}

internal fun parseHhmm(value: String?): Int? {
    val parts = value?.split(":") ?: return null
    if (parts.size != 2) return null
    val h = parts[0].toIntOrNull() ?: return null
    val m = parts[1].toIntOrNull() ?: return null
    if (h !in 0..23 || m !in 0..59) return null
    return h * 60 + m
}

// Day/night test for the weather tile banner (HomeViewModel): day between
// today's sunrise and sunset, night otherwise. Falls back to QWeather's
// current isDay flag when today's astro is missing, and to 06:00-18:00
// by the clock when there is no data at all. (It used to drive the
// page/Shelf light/dark theme too; the light theme was deleted
// 2026-12-04 and the page is dark-only now.)
internal fun isDaylight(data: WeatherPageData?, now: LocalDateTime): Boolean {
    val today = data?.days?.getOrNull(0)
    val rise = parseHhmm(today?.sunrise)
    val set = parseHhmm(today?.sunset)
    if (rise != null && set != null) {
        val mins = now.hour * 60 + now.minute
        return mins >= rise && mins < set
    }
    if (data != null) return data.day
    val mins = now.hour * 60 + now.minute
    return mins >= 6 * 60 && mins < 18 * 60
}

// Compact millimetres for the narrow day cards ("1.2mm", "0mm").
internal fun formatMmCompact(v: Double): String {
    val rounded = (v * 10).roundToInt() / 10.0
    return if (rounded == rounded.toInt().toDouble()) "${rounded.toInt()}mm" else "${rounded}mm"
}

internal fun formatMm(v: Double): String {
    val rounded = (v * 10).roundToInt() / 10.0
    return if (rounded == rounded.toInt().toDouble()) "${rounded.toInt()} mm" else "$rounded mm"
}


internal fun formatMs(v: Double): String = "${v.roundToInt()}m/s"

internal fun formatKm(v: Double): String {
    val rounded = (v * 10).roundToInt() / 10.0
    return if (rounded == rounded.toInt().toDouble()) "${rounded.toInt()} km" else "$rounded km"
}

internal fun formatUg(v: Double): String = "${v.roundToInt()} μg/m³"

internal fun formatMg(v: Double): String {
    val rounded = (v * 100).roundToInt() / 100.0
    return "$rounded mg/m³"
}

// Shared AQI gradient (US EPA bands), the single definition used by both
// the page and the Shelf — no second copy of the colour values to drift.
// 0–500: green 0–50, yellow 51–100, orange 101–150, red 151–200,
// purple 201–300, maroon 301–500. The grade word itself always comes
// from the API, never derived from the number.
internal val AqiGradientBrush = Brush.horizontalGradient(
    0.0f to Color(0xFF00E400),
    0.1f to Color(0xFFFFFF00),
    0.2f to Color(0xFFFF7E00),
    0.3f to Color(0xFFFF0000),
    0.4f to Color(0xFF8F3F97),
    0.6f to Color(0xFF7E0023),
    1.0f to Color(0xFF7E0023),
)

// AQI level colour for text: the colour of the gradient bar where the
// marker lands (user 2026-12-04: the "116 轻度污染" text is coloured
// the same as the bar at the marker position). Same US EPA bands as
// AqiGradientBrush.
internal fun aqiLevelColor(aqiValue: Int): Color = when {
    aqiValue <= 50 -> Color(0xFF00E400)
    aqiValue <= 100 -> Color(0xFFFFFF00)
    aqiValue <= 150 -> Color(0xFFFF7E00)
    aqiValue <= 200 -> Color(0xFFFF0000)
    aqiValue <= 300 -> Color(0xFF8F3F97)
    else -> Color(0xFF7E0023)
}

// 0–500 gradient bar with a white marker dot at the value
// (position = aqiValue / 500). Display-only, not focusable.
@Composable
internal fun AqiGradientBar(aqiValue: Int, modifier: Modifier = Modifier) {
    val fraction = (aqiValue.toFloat() / 500f).coerceIn(0f, 1f)
    Box(modifier.fillMaxWidth().height(16.dp)) {
        Box(
            Modifier.fillMaxWidth().height(8.dp).align(Alignment.Center)
                .clip(RoundedCornerShape(4.dp)).background(AqiGradientBrush),
        )
        Row(
            Modifier.fillMaxWidth().height(16.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Spacer(Modifier.fillMaxWidth(fraction.coerceIn(0f, 0.96f)))
            Box(
                Modifier.size(14.dp)
                    .offset(x = (-7).dp)
                    .clip(CircleShape)
                    .background(Color.White)
                    .border(1.5.dp, Color.Black.copy(alpha = 0.25f), CircleShape),
            )
        }
    }
}

// Top Shelf weather preview (user decision 2026-12-03; hourly row
// removed user 2026-12-06): when the weather tile is focused, the area
// above the Dock shows the hero + the 7-day cards + the AQI bar. The
// hourly strip is gone — the full weather page still has its own hourly
// strip when you tap in. The below-fold sections (more data, air
// quality, life indices) are not here; they live on the page. Colours,
// copy, units and values are the page's own (shared components above):
// wind in m/s, wind direction as QWeather's official compass name,
// precipitation hidden at 0mm, the AQI line and gradient bar match the
// page. Dark-only (user 2026-12-04); no light theme any more.
// Focus (user 2026-12-06: the panel is out of the up/down chain):
// the Shelf is display-only, not focusable at all. UP from the
// weather tile goes straight to the status capsule (top right),
// DOWN from the capsule comes straight back to the tile — the
// panel is never a stop, and never draws its focus ring. ENTER
// on the tile itself opens the full page (HomeScreen: the tile's
// onClick sets Overlay.Weather), so the panel needs no click
// handler of its own. The day cards are display-only too, so
// there is no second focusable row to fall into — no dead corner
// where the hourly row used to be.
@Composable
internal fun WeatherShelf(
    // No data parameter: WeatherShelf reads Weather.pageData itself
    // (user 2026-12-06 narrow recomposition). HomeScreen never reads
    // pageData, so a refresh re-runs only this function, not the whole
    // desktop — HomeScreen only decides show/hide via hasPageData.
    // Y of the Dock plate top, from HomeScreen's metrics
    // (topRowY - PlatePadV). The Shelf fills down to 16dp above it.
    plateTop: Dp,
    modifier: Modifier = Modifier,
) {
    // Read as low as possible: this state read is scoped to
    // WeatherShelf, so only it recomposes when the data is replaced.
    // Null only before the first load; HomeScreen only calls this
    // when hasPageData is true, so this is a safety net, not a path.
    val data = Weather.pageData ?: return
    // Dark-only (user 2026-12-04): the light theme is deleted.
    val palette = DarkPalette
    // Adaptive fill (user 2026-12-06 desired mockup, measured
    // 2304x1296, 2.4px/dp): the packed layout ends at 304dp;
    // everything the plate leaves above that, minus an 8dp
    // bottom margin, is spread instead of sitting empty: 90%
    // grows the day cards (capped at 72dp, so a very tall gap
    // never makes the cards absurd), the other 10% becomes
    // breathing room between the cards and the AQI bar. At the
    // usual plate top (387dp) grow is 75dp, so the cards are
    // 267.5dp tall (top 72dp, bottom 339.5dp), midGap is 7.5dp
    // and the AQI bar centre lands at 363dp. The hero grows
    // with the cards (see WeatherShelfTop), so its pill bottom
    // stays on the AQI dot bottom. When the plate sits higher
    // (two Dock rows) there is no extra to spread — grow is 0
    // and the layout is exactly today's packed one, never
    // shrunk below it.
    val grow = (plateTop - 8.dp - 304.dp).coerceAtLeast(0.dp)
    val cardGrow = (grow * 0.9f).coerceAtMost(72.dp)
    val midGap = grow - cardGrow
    // No own background in Top Shelf mode (user decision 2026-12-04):
    // the shelf follows the focused app, and the app already brings
    // its own background (banner/backdrop), so the shelf stays
    // transparent and lets it show through. The Dock plate and tiles
    // are drawn above the middle content, so they stay visible.
    // Display-only (user 2026-12-06: the panel is out of the
    // up/down focus chain): a plain Box, not a Pressable — no
    // focusRequester, no focus ring, no click handler. Nothing
    // here can ever take focus, so there is no unreachable
    // focusable element left behind. The 18dp side inset stays
    // (the content starts at 30dp: 18dp here + 12dp inside),
    // aligned with the Dock plate edges.
    Box(
        modifier.fillMaxWidth().padding(start = 18.dp, end = 18.dp)
    ) {
        WeatherShelfTop(
            data = data,
            palette = palette,
            cardGrow = cardGrow,
            midGap = midGap,
        )
    }
}

// The page's top half at shelf sizes, minus the hourly row (user
// 2026-12-06): same content, same strings, same values — only the
// sizes shrink to fit the area above the Dock. Hero arrangement
// (user 2026-12-06 desired mockup, measured 2304x1296,
// 2.4px/dp; reference lines in r13/reference-lines.png):
// row 1 is the QWeather icon + the condition text, 34sp medium,
// top-aligned with the day cards (72dp); then a divider, then
// the city + temp row (20sp semibold) with the date (14sp
// secondary) on the right; then a divider, then the four index
// rows (emoji icons, 15sp); then the sun chips; then the
// warning pill, its bottom on the AQI dot's bottom. The two
// dividers, the four index rows, the chips row and the pill all
// share one width — 220dp, left edge 30dp, right edge 250dp
// (layout.md: alignment makes content easier to scan).
// The 7-day cards keep their top at 72.5dp (145px, user
// 2026-12-05 06:09) and are 267.5dp tall at the usual plate
// top (grow 75dp, cardGrow 67.5dp — DayCard's compactExtra
// spreads the extra inside the card, icon +20%, gaps +11%,
// padding +7%, so the slots still add up exactly). One Box holds
// the hero column on the left, the day-cards row pushed down 66dp
// on the right (6 + 66 + 200 = 272dp at grow 0), and the AQI row
// at its bottom — the Box is 266 + cardGrow + midGap + 32 tall,
// so it contains the warning pill. The hero column is 240dp wide;
// it starts 66dp into the Box (72dp from the Shelf top) and is
// taller than the old Box height — the pill sits in the AQI band's
// height, left of the bar, and overflow past a Box does NOT draw
// on this TV (the pill stayed missing while the chips inside the
// Box showed, 2026-12-06), so the Box must contain it.
// Layout (user 2026-12-06): the content fills from the hero
// down to 8dp above the plate top, and the bottom follows the
// plate (plateTop comes from HomeScreen's metrics, never
// hardcoded). The packed height is 304dp (6 top pad + 266 Box
// + 32 AQI row); the extra (plateTop - 8 - 304) is split by
// WeatherShelf into cardGrow (90%, capped at 72dp) and midGap
// (10%, breathing room between the cards and the AQI bar).
// The AQI bar spans the day cards' width (left = cards' left
// edge, 286dp), not the full width — the earlier full-width
// reading was the yellow pill at the same height contaminating
// the measurement. The area below the bar is transparent —
// the focused app's background shows through. Side margins
// are 30dp (18dp on the panel + 12dp here), aligned with the
// Dock plate edges (GridMargin 56dp minus PlatePadH 26dp,
// user 2026-12-04).
@Composable
private fun WeatherShelfTop(
    data: WeatherPageData,
    palette: WpPalette,
    cardGrow: Dp,
    midGap: Dp,
) {
    Column(
        Modifier.fillMaxWidth().padding(start = 12.dp, end = 12.dp, top = 6.dp),
    ) {
        // One Box holds hero, cards AND the AQI row: the warning
        // pill sits below the old Box bottom, and anything outside
        // a Box does not draw on this TV (the pill stayed missing
        // while the chips inside the Box showed, 2026-12-06) — so
        // the Box is tall enough to contain the pill, and the AQI
        // row is aligned to its bottom. All positions unchanged.
        Box(Modifier.fillMaxWidth().height(266.dp + cardGrow + midGap + 32.dp)) {
            // Hero column (user 2026-12-06, desired mockup
            // measured on the 2304x1296 TV frame, 2.4px per dp):
            // a fixed stack, not SpaceBetween — row 1 (icon +
            // condition, top-aligned with the day cards at
            // 72dp), divider, city + temp + date, divider,
            // four index rows, sun chips, warning pill. The
            // column starts 66dp into the Box (72dp from the
            // Shelf top) and ends with the pill bottom on the
            // AQI dot bottom, so its height is 66dp top inset +
            // 223dp + grow (grow = cardGrow + midGap). The 66dp
            // inset is part of the height: with height(heroHeight)
            // alone the content area is 66dp short and the bottom
            // groups (sun chips, warning pill) fall outside the
            // column and never draw (TV 2026-12-06). The fixed content is
            // 214dp; the rest is split over the group gaps and
            // the index-row gaps by gapScale, so the column
            // always fills exactly and the pill lands right
            // at any grow. Groups that are missing (no city,
            // no sun, no warning) just leave their slot empty;
            // nothing below depends on the column height.
            // The column is taller than the old Box (the pill sits
            // in the AQI band's height, left of the bar) — the Box
            // is now tall enough to contain it, because overflow
            // past a Box does NOT draw on this TV (2026-12-06).
            val heroHeight = 223.dp + cardGrow + midGap
            val gapScale = ((heroHeight - 214.dp) / 75.5.dp).coerceIn(0f, 1.5f)
            Column(
                Modifier.width(240.dp).height(66.dp + heroHeight).align(Alignment.TopStart).padding(top = 66.dp),
            ) {
                // Row 1 (user 2026-12-06 desired mockup,
                // measured 2304x1296, 2.4px/dp): the QWeather
                // icon (48dp wide, height follows its aspect)
                // and the condition text, 34sp medium — the
                // condition is now the big line, not the temp.
                // 34sp from the mockup: four chars, 82px pitch
                // (PingFang advance 1.000em) and 76px ink
                // (0.92em CJK bbox). Row height 48dp, both
                // top-aligned with the day cards' top (72dp):
                // the icon box and the text line box both start
                // at the row top, so their top edges sit on the
                // same line as the cards (user 2026-12-06:
                // top-aligned, not centred). The condition
                // takes the remaining width and ellipsises.
                val heroCode = if (data.day) data.code else nightCode(data.code)
                Row(Modifier.width(220.dp).height(48.dp)) {
                    Image(
                        qwPainter(heroCode, dark = heroIconDark(data.code, data.day)), null,
                        Modifier.width(48.dp).align(Alignment.Top),
                    )
                    BasicText(
                        data.text ?: stringResource(conditionRes(data.code)),
                        style = Type.Title.copy(color = palette.text, fontSize = 34.sp, lineHeight = 34.sp, fontFamily = PingFang, fontWeight = FontWeight.W500),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false).padding(start = 12.dp).align(Alignment.Top),
                    )
                }
                // Centred between row 1 and the index rows (user 2026-12-06):
                // this gap and the one below divider 2 are both 15.75 * gapScale,
                // so the city block sits in the middle; total unchanged.
                Spacer(Modifier.height(15.75.dp * gapScale))
                // Divider 1 (mockup: y=144dp, between the hero
                // row and the city row).
                Box(Modifier.width(220.dp).height(1.dp).background(Color.White.copy(alpha = 0.12f)))
                Spacer(Modifier.height(5.dp * gapScale))
                // City row (mockup: city + temp 20sp semibold,
                // date 14sp secondary on the right; the date is
                // today’s ISO date straight from the forecast,
                // "2026-12-06"). Row height 28dp. A blank city
                // just leaves temp + date.
                Row(Modifier.width(220.dp).height(28.dp), verticalAlignment = Alignment.CenterVertically) {
                    val cityDate = data.days.getOrNull(0)?.date?.takeIf { it.isNotBlank() }
                    data.city.takeIf { it.isNotBlank() }?.let { city ->
                        BasicText(
                            city,
                            style = Type.Title.copy(color = palette.text, fontSize = 20.sp, lineHeight = 28.sp, fontFamily = PingFang, fontWeight = FontWeight.W600),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false),
                        )
                        Spacer(Modifier.width(8.dp))
                    }
                    BasicText(
                        "${data.tempC}°",
                        style = Type.Clock.copy(color = palette.text, fontSize = 20.sp, lineHeight = 28.sp, fontFamily = PingFang, fontWeight = FontWeight.W600),
                        maxLines = 1,
                    )
                    if (cityDate != null) {
                        // Right-aligned to the 220dp edge (user 2026-12-06).
                        Spacer(Modifier.weight(1f))
                        BasicText(
                            cityDate,
                            style = Type.Callout.copy(color = palette.secondary, fontSize = 14.sp, lineHeight = 20.sp, fontFamily = PingFang, fontWeight = FontWeight.W400),
                            maxLines = 1,
                        )
                    }
                }
                Spacer(Modifier.height(3.dp * gapScale))
                // Divider 2 (mockup: y=180dp, between the city
                // row and the index rows).
                Box(Modifier.width(220.dp).height(1.dp).background(Color.White.copy(alpha = 0.12f)))
                Spacer(Modifier.height(15.75.dp * gapScale))
                // Index rows (user 2026-12-06: emoji, not line
                // icons — same direction as sunrise/sunset).
                // Each row is 20dp: a 16dp emoji at 15sp (the
                // same size as the label text, so the emoji's
                // visual centre is the row centre, like the
                // text ink centre) + 8dp + a 62dp label (15sp
                // regular, secondary) + a flexible gap + the
                // value right-aligned on the 220dp content edge
                // (15sp medium). The AQI row is the fourth row
                // (lungs emoji, value in the AQI level colour),
                // not a separate row. Index names come from the
                // API (index.name); a missing value hides its
                // row. The four line icons in
                // WeatherHeroIcons.kt are deleted with this
                // change; the r12 centroid shifts went with
                // them (emoji are text glyphs, no shifts).
                // Rows are 5dp apart at scale 1 (see gapScale).
                val dressing = data.indices.firstOrNull { it.type == "3" }
                val washing = data.indices.firstOrNull { it.type == "2" }
                Column(verticalArrangement = Arrangement.spacedBy(5.dp * gapScale)) {
                    data.feelsLike?.let {
                        ShelfIndexRow(
                            emoji = "👤",
                            label = stringResource(R.string.weather_feels_like_temp),
                            value = "$it°C",
                            valueColor = palette.text,
                        )
                    }
                    dressing?.let {
                        ShelfIndexRow(
                            emoji = "👔",
                            label = it.name,
                            value = it.category,
                            valueColor = palette.text,
                        )
                    }
                    washing?.let {
                        ShelfIndexRow(
                            emoji = "🚘",
                            label = it.name,
                            value = it.category,
                            valueColor = palette.text,
                        )
                    }
                    // Air quality, like the page: "空气质量 116 轻度污染".
                    // The category word comes straight from the API,
                    // never derived from the number. No AQI value
                    // means no row. PM2.5 is not shown here any more
                    // (the page keeps it in the below-fold air section,
                    // which the Shelf does not have — open the page to
                    // see it).
                    val shelfAqi = data.aqiValue?.toIntOrNull()
                    val shelfAqiCategory = data.aqiCategory
                    if (shelfAqi != null && shelfAqiCategory != null) {
                        ShelfIndexRow(
                            emoji = "🫁",
                            label = stringResource(R.string.weather_air_quality),
                            value = "$shelfAqi $shelfAqiCategory",
                            valueColor = aqiLevelColor(shelfAqi),
                        )
                    }
                }
                Spacer(Modifier.height(13.dp * gapScale))
                // Sunrise / sunset read straight from today's forecast;
                // they are not hidden inside the hourly strip any more.
                // The two chips fill the shared 220dp width (user
                // 2026-12-06: same left/right edges as the index
                // rows and the dividers): each chip is 106dp, the
                // 8dp between them is the SpaceBetween gap. A single
                // chip leaves the other side empty — it cannot fill
                // the width alone.
                val today = data.days.getOrNull(0)
                val rise = today?.sunrise?.takeIf { it.isNotBlank() }
                val set = today?.sunset?.takeIf { it.isNotBlank() }
                if (rise != null || set != null) {
                    Row(Modifier.width(220.dp), horizontalArrangement = Arrangement.SpaceBetween) {
                        if (rise != null) {
                            ShelfSunChip(true, "${stringResource(R.string.weather_sunrise)} $rise")
                        }
                        if (set != null) {
                            ShelfSunChip(false, "${stringResource(R.string.weather_sunset)} $set")
                        }
                    }
                }
                Spacer(Modifier.height(8.dp * gapScale))
                // Warning pill (user 2026-12-06 desired mockup,
                // measured 2304x1296: pill yellow y=810..883px,
                // bottom 368dp). It is the last group of the hero
                // column, 220dp wide like everything above it, and
                // its bottom lands on the AQI dot's bottom (dot
                // y=857..882px, bottom 367.5dp — aligned within
                // 1px; in the reference-lines file this is the
                // horizontal line at y=947). Without a warning the
                // pill is gone and the space below the chips stays
                // empty; nothing below depends on the column's
                // height.
                data.alertTitle?.let { alert ->
                    val (pillBg, pillFg) = shelfWarningPillColors(alert)
                    ShelfWarningPill(alert, pillBg, pillFg)
                }
            }
            Row(
                Modifier.fillMaxWidth().padding(start = 256.dp, top = 66.dp).height(200.dp + cardGrow),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                data.days.forEachIndexed { index, day ->
                    DayCard(
                        day = day,
                        today = index == 0,
                        palette = palette,
                        // Display-only (user 2026-12-04): the day cards
                        // are not focusable — focusing them is meaningless.
                        // The Shelf itself is display-only too (user
                        // 2026-12-06: out of the up/down chain); ENTER
                        // on the weather tile opens the page.
                        modifier = Modifier.weight(1f),
                        focusable = false,
                        compact = true,
                        compactExtra = cardGrow,
                    )
                }
            }
            // AQI gradient bar row (32dp) at the Box bottom: the bar spans
            // the day cards' width, not the full width (user 2026-12-06
            // desired mockup, measured 2304x1296: cards x=689..2230,
            // bar x~700..2219, 642dp — the earlier full-width reading
            // was the yellow pill at the same height contaminating
            // the measurement). The row starts 256dp in, the same
            // offset as the cards row, so the bar's left edge is the
            // cards' left edge (286dp) and its right edge is the
            // cards' right edge. The warning pill is NOT here — it is
            // the last group of the hero column, its bottom on the
            // bar dot's bottom. The bar is 16dp tall (8dp track +
            // 14dp dot) and vertically centred in the row. The row
            // keeps its height with or without an AQI value, so
            // nothing below it can move. The midGap breathing room
            // between the cards and the bar lives in the Box height
            // now (see the Box above), not in a Spacer any more.
            Row(Modifier.fillMaxWidth().padding(start = 256.dp).height(32.dp).align(Alignment.BottomStart), verticalAlignment = Alignment.CenterVertically) {
                data.aqiValue?.toIntOrNull()?.let { shelfTopAqi ->
                    AqiGradientBar(shelfTopAqi, Modifier.weight(1f))
                }
            }
        }
    }
}

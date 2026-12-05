package com.gathin.tvhome.ui.weather

import androidx.activity.compose.BackHandler
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.animateScrollBy
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.ui.geometry.Rect
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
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
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.type

import androidx.compose.ui.layout.LayoutCoordinates
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.node.ModifierNodeElement
import androidx.compose.ui.platform.InspectorInfo
import androidx.compose.ui.relocation.BringIntoViewModifierNode
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.gathin.tvhome.R
import com.gathin.tvhome.ui.components.Pressable
import com.gathin.tvhome.ui.home.rememberNow
import com.gathin.tvhome.ui.theme.Type
import com.gathin.tvhome.weather.LifeIndex
import com.gathin.tvhome.weather.Weather
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlin.math.roundToInt
import kotlinx.coroutines.launch


// Built-in Weather page: one screen, no menus, no popups. City and date
// top-left, big current conditions on the left, a 7-day calendar on the
// right, and an hourly strip above the dock. Cities are managed on the
// phone page only. Dark-only (user 2026-12-04 — the light theme is
// deleted); there is no manual theme switch.


@Composable
fun WeatherPage(visible: Boolean, dockAvoidDp: Dp, onDismiss: () -> Unit) {
    var focusedHour by remember { mutableStateOf(0) }
    // Whether the initial focus has landed for this open. The open
    // effect requests focus once, but the hour cards (and their
    // FocusRequesters) only exist after the async QWeather load fills
    // pageData — on a cold open that request runs while the list is
    // still empty and focus never lands, leaving D-pad dead. The
    // retry effect below re-requests when the hours arrive.
    var focusPlaced by remember { mutableStateOf(false) }
    // One FocusRequester per hour card. The day cards are display-only
    // (user 2026-12-04, focusing them is meaningless), so they have no
    // requesters and no focus. UP from an hour card and DOWN from a day
    // card are both plain geometric focus search — the custom targets
    // failed on TV (DOWN dropped every day to the hour below today; UP
    // jumped to the last day card), so no custom destination is set in
    // either direction. Geometric search is safe now that scrolling is
    // guarded (no unconditional bringIntoView, so no 2026-12-03 TV
    // "twitch"). Recreated only when the count changes, so the targets
    // stay stable across recompositions. Hour 0 doubles as the page's
    // entry point (firstHourRequester).
    val pageHourCount = Weather.pageData?.hours?.size ?: 0
    val hourRequesters = remember(pageHourCount) { List(pageHourCount) { FocusRequester() } }
    val retryRequester = remember { FocusRequester() }
    // Hoisted so the open effect below can pin it: a state remembered
    // inline in the Column would not be in scope there, and a hoisted
    // state survives across opens, so the reset is load-bearing.
    val scrollState = rememberScrollState()
    // Guarded reveal (2026-12-03 TV "twitch" + auto-scroll on open):
    // the hour LazyRow gets its own list state so a focused hour card
    // only scrolls when it is actually out of view (see revealInLazyRow
    // in WeatherShared.kt), and the two rows' tops are measured in
    // content coordinates (measured top + scroll value at measure time),
    // so the vertical check stays right whatever the scroll state is
    // when it runs. A fully visible card triggers no scroll at all.
    val pageHourListState = rememberLazyListState()
    // Serialised, cancellable reveal for the hourly row (see
    // LazyRowRevealer in WeatherShared.kt): rapid left/right presses
    // used to let several focus gains each read the same not-yet-
    // scrolled layout and each scroll once, stacking into a whole-
    // card overshoot (the "magnet"). One revealer per row, shared by
    // all hour cards, so the mutex actually serialises across cards.
    val pageHourRevealer = remember(pageHourListState) { LazyRowRevealer(pageHourListState) }

    var viewportHpx by remember { mutableStateOf(0f) }
    var dayRowTopPx by remember { mutableStateOf(-1f) }
    var dayRowHpx by remember { mutableStateOf(0f) }
    var hourRowTopPx by remember { mutableStateOf(-1f) }
    var hourRowHpx by remember { mutableStateOf(0f) }
    // Scroll up just enough to make the row at [contentTopPx] fully
    // visible, nothing at all when it already is. Only ever scrolls
    // UP: the hourly row sits near the top of a 540dp viewport, so
    // its bottom is always in view at scroll >= 0 and it never needs
    // a scroll-down. The old scroll-down branch fired on plain
    // left/right moves inside the row (2026-12-04 TV video: one
    // RIGHT press scrolled the whole page ~148dp down while the row
    // was fully visible) and dragged the page down. Dropping it makes
    // horizontal moves unable to move the page vertically at all,
    // whatever the (async) row measurement reads. A row above the
    // viewport still scrolls up to its top, so UP from a below-fold
    // cell back into the hourly row brings the row (and hero) back
    // into view. animateScrollTo clamps to the scroll range.
    val revealRow: suspend (Float, Float) -> Unit = { contentTopPx, rowHpx ->
        if (contentTopPx >= 0f && rowHpx > 0f && viewportHpx > 0f) {
            val visTop = contentTopPx - scrollState.value
            if (visTop < 0f) scrollState.animateScrollTo(contentTopPx.roundToInt().coerceAtLeast(0))
        }
    }

    // The hourly row swallows the framework's default focus
    // bring-into-view at the node level via suppressBringIntoView()
    // (copied from SlimmingScreen, defined at file scope below):
    // Pressable's .focusable() triggers bringIntoView on focus gain,
    // and the framework default scrolled both the row and the vertical
    // Column on plain left/right moves. The old
    // hourRowBringIntoViewResponder (deprecated BringIntoViewResponder
    // + calculateRectForParent returning whole-row bounds) did not
    // block it cleanly (2026-12-04 TV video: the row still slid and
    // the page still jumped), so it is replaced. Horizontal reveal
    // stays explicit (revealInLazyRow); vertical scrolling stays
    // explicit (revealRow / hourUpKey). FocusCell's own bringIntoView
    // (below-fold grids) is outside this row and unaffected.

    val pageScope = rememberCoroutineScope()
    // UP on an hour card scrolls the page back to the top when it has
    // been scrolled down (user 2026-12-04: after scrolling down, UP
    // did nothing and the page stayed down — the hour cards have no
    // focusable target above them, so UP changes no focus and nothing
    // brings the scroll back). Consumed only while scrolled; at the
    // top the key falls through and focus simply stays put.
    val hourUpKey: (KeyEvent) -> Boolean = { e ->
        if (e.type == KeyEventType.KeyDown && e.key == Key.DirectionUp && scrollState.value > 0) {
            pageScope.launch { scrollState.animateScrollTo(0) }
            true
        } else {
            false
        }
    }

    // Edge of the visible hourly row (user 2026-12-04 TV video):
    // the next hour card past the visible edge is not composed yet
    // (the LazyRow only composes in/near the viewport, no
    // beyondBounds), so the default geometric focus search finds no
    // node there and focus is simply lost — 13:00 RIGHT lost focus,
    // the next RIGHT landed on the first visible card (20:00),
    // skipping 14:00-19:00. The reveal only runs after a card gains
    // focus, so it can never pre-compose the target. Intercept the
    // key instead: when the next card is not composed yet, scroll it
    // in first (the shared revealer, serialised like the magnet
    // fix), let a frame settle, then focus it explicitly — the same
    // "scroll before focusing a target that may be disposed" pattern
    // the DayCard DOWN handler used to follow (now only a comment in
    // revealInLazyRow). When the next card is already composed, the
    // key falls through to the default focus search untouched.
    // pendingEdgeHour remembers the card a scroll is already flying
    // toward, so rapid presses past the edge chain off it instead of
    // re-targeting the still-focused card; onFocused clears it once
    // focus actually lands.
    var pendingEdgeHour by remember { mutableStateOf(-1) }
    val hourEdgeKey: (KeyEvent) -> Boolean = { e ->
        if (e.type != KeyEventType.KeyDown) {
            false
        } else {
            val dir = when (e.key) {
                Key.DirectionRight -> 1
                Key.DirectionLeft -> -1
                else -> 0
            }
            if (dir == 0) {
                false
            } else {
                val base = if (pendingEdgeHour in 0 until pageHourCount) pendingEdgeHour else focusedHour
                val next = base + dir
                if (next !in 0 until pageHourCount) {
                    false
                } else if (pageHourListState.layoutInfo.visibleItemsInfo.any { it.index == next }) {
                    false
                } else {
                    pendingEdgeHour = next
                    pageScope.launch {
                        // One card step, not the revealer: the revealer's
                        // uncomposed branch re-aims the target with
                        // animateScrollToItem, and the target landed as
                        // the row's first card (13:00 -> 14:00, the row
                        // jumped so 14:00 sat at the left edge, 2026-12-04
                        // TV video). A single step is the measured
                        // distance between two adjacent composed cards
                        // (card width + spacing), so the row only slides
                        // one card and the target lands at the edge it
                        // came from (right edge for RIGHT, left edge for
                        // LEFT), mirroring the correct leftward walk.
                        // A fixed step (not a layout-derived overflow)
                        // cannot compound on rapid presses: two presses
                        // are two steps, one card each. Falls back to
                        // the revealer if fewer than two cards are
                        // composed (never in practice: ~9 are visible).
                        val items = pageHourListState.layoutInfo.visibleItemsInfo
                        val step = if (items.size >= 2) {
                            (items[1].offset - items[0].offset).toFloat()
                        } else {
                            null
                        }
                        if (step != null && step > 0f) {
                            pageHourListState.animateScrollBy(dir * step)
                        } else {
                            pageHourRevealer.reveal(next)
                        }
                        withFrameNanos { }
                        runCatching { hourRequesters.getOrNull(next)?.requestFocus() }
                    }
                    true
                }
            }
        }
    }

    BackHandler(enabled = visible) { onDismiss() }
    LaunchedEffect(visible) {
        if (!visible) return@LaunchedEffect
        focusPlaced = false
        focusedHour = 0
        Weather.refreshPage()
        withFrameNanos { }
        if (hourRequesters.getOrNull(0) != null) {
            runCatching { hourRequesters.getOrNull(0)?.requestFocus() }
            focusPlaced = true
        }
        // The focus request above can leave the column scrolled: on the
        // TV the page opened ~188dp down (city row gone, top of "13°"
        // cut off). Pin the top back after focusing, both at once (in
        // case the scroll is applied synchronously with the focus) and
        // after a frame (in case it lands on the next frame). The pin
        // only sticks because the hour card's focus effect no longer
        // scrolls unconditionally (guarded reveal, below): hour 0 is
        // fully visible on both axes at open, so focusing it scrolls
        // nothing, and a later data refresh that swaps the hour-0 node
        // restores focus onto an equally visible card.
        scrollState.scrollTo(0)
        withFrameNanos { }
        scrollState.scrollTo(0)
    }
    // Retry the initial focus when the hour cards arrive (see
    // focusPlaced above). Only fires while focus has not landed, so
    // a later data refresh never yanks focus back to hour 0.
    LaunchedEffect(pageHourCount) {
        if (!visible || pageHourCount == 0 || focusPlaced) return@LaunchedEffect
        withFrameNanos { }
        if (hourRequesters.getOrNull(0) != null) {
            runCatching { hourRequesters.getOrNull(0)?.requestFocus() }
            focusPlaced = true
        }
    }
    LaunchedEffect(Weather.pageError) {
        if (!Weather.pageError || Weather.pageData != null) return@LaunchedEffect
        withFrameNanos { }
        runCatching { retryRequester.requestFocus() }
    }
    // The date/time line follows the system clock (user 2026-12-05 perf
    // fix, cause 2): rememberNow() ticks once a minute on TIME_TICK, so
    // the 30-second polling loop is gone. Minute precision is all the
    // date line needs.
    val now by rememberNow()
    if (!visible) return

    // Dark-only (user 2026-12-04): the light theme is deleted.
    val palette = DarkPalette
    val data = Weather.pageData
    val dateLine = weatherDateLine(now)

    Box(Modifier.fillMaxSize().background(palette.bg).onGloballyPositioned { viewportHpx = it.size.height.toFloat() }) {
        Column(
            Modifier.fillMaxSize()
                .verticalScroll(scrollState)
                // Horizontal page margin 8dp (user 2026-12-04):
                // a little side margin; top/bottom stay.
                .padding(start = 8.dp, end = 8.dp, top = 16.dp, bottom = dockAvoidDp),
        ) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    // City header (user sketch 2026-12-03, corrected
                    // reading): the city sits on the left, and on its
                    // right two rows are stacked — the temperature range
                    // on top, the date/time below it, left-aligned with
                    // each other. The right column is vertically centred
                    // on the city name (user 2026-12-04). Range shows low
                    // first ("滁州 -1°C ~ 15°C"); the hero no longer shows
                    // a range. Each row is hidden when its data is missing
                    // (e.g. before the first load).
                    val rangeToday = data?.days?.getOrNull(0)
                    val rangeLow = rangeToday?.low ?: data?.low
                    val rangeHigh = rangeToday?.high ?: data?.high
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        BasicText(
                            data?.city ?: Weather.currentCityName(),
                            style = Type.LargeTitle.copy(color = palette.text, fontSize = 40.sp, fontFamily = PingFang, fontWeight = FontWeight.W600),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false),
                        )
                        // Centred on the city name (user 2026-12-04):
                        // the right column (range + date, as one block)
                        // is vertically centred on "滁州" — the column's
                        // centre lines up with the city's centre. This
                        // replaces the baseline + manual offset approach
                        // (was offset 15dp); the city itself is untouched.
                        Column(Modifier.padding(start = 12.dp)) {
                            if (rangeLow != null && rangeHigh != null) {
                                BasicText(
                                    stringResource(R.string.weather_city_range, rangeLow, rangeHigh),
                                    style = Type.Title.copy(color = palette.text, fontSize = 20.sp, fontFamily = PingFang, fontWeight = FontWeight.W500),
                                    maxLines = 1,
                                )
                            }
                            BasicText(dateLine, style = Type.Callout.copy(color = palette.secondary, fontFamily = PingFang, fontWeight = FontWeight.W500))
                        }
                    }
                }
            }

            if (Weather.pageKeyMissing) {
                // No QWeather key: the prompt is the whole page.
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    BasicText(
                        stringResource(R.string.weather_no_key),
                        style = Type.Title.copy(color = palette.text, textAlign = TextAlign.Center, fontFamily = PingFang, fontWeight = FontWeight.W400),
                    )
                }
            } else if (data == null && Weather.pageLoading) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    BasicText(
                        stringResource(R.string.weather_loading),
                        style = Type.Title.copy(color = palette.secondary, textAlign = TextAlign.Center, fontFamily = PingFang, fontWeight = FontWeight.W400),
                    )
                }
            } else if (data == null) {
                // Load failed and nothing was kept: say so, and offer a retry.
                Column(
                    Modifier.fillMaxSize(),
                    horizontalAlignment = Alignment.CenterHorizontally,
                    verticalArrangement = Arrangement.Center,
                ) {
                    BasicText(
                        stringResource(R.string.weather_failed),
                        style = Type.Title.copy(color = palette.text, textAlign = TextAlign.Center, fontFamily = PingFang, fontWeight = FontWeight.W400),
                    )
                    Spacer(Modifier.height(24.dp))
                    PageButton(
                        label = stringResource(R.string.weather_retry),
                        palette = palette,
                        focusRequester = retryRequester,
                    ) { Weather.refreshPage(force = true) }
                }
            } else {
                Spacer(Modifier.height(8.dp))
                Row(
                    Modifier.fillMaxWidth().height(280.dp)
                        .onGloballyPositioned {
                            dayRowTopPx = it.positionInRoot().y + scrollState.value
                            dayRowHpx = it.size.height.toFloat()
                        },
                ) {
                    Column(Modifier.width(280.dp).height(280.dp)) {
                        // Top line, compressed to one row (user sketch
                        // 2026-12-03): condition icon + condition text +
                        // big temp. The range moved to the city line, so
                        // no high/low here any more. The condition text
                        // takes the remaining width and ellipsises; the
                        // temp keeps its own width.
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Image(qwPainter(if (data.day) data.code else nightCode(data.code), dark = heroIconDark(data.code, data.day)), null, Modifier.size(52.dp))
                            BasicText(
                                data.text ?: stringResource(conditionRes(data.code)),
                                style = Type.Title.copy(color = palette.text, fontSize = 26.sp, fontFamily = PingFang, fontWeight = FontWeight.W600),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                                modifier = Modifier.weight(1f, fill = false).padding(start = 12.dp),
                            )
                            BasicText(
                                "${data.tempC}°",
                                style = Type.Clock.copy(color = palette.text, fontSize = 64.sp, fontFamily = PingFang, fontWeight = FontWeight.W600),
                                modifier = Modifier.padding(start = 12.dp),
                            )
                        }
                        // Hero detail rows (user sketch 2026-12-03):
                        // feels-like + the two life indices, one row
                        // each. Index names come from the API
                        // (index.name); a missing value hides its row.
                        val dressing = data.indices.firstOrNull { it.type == "3" }
                        val washing = data.indices.firstOrNull { it.type == "2" }
                        Spacer(Modifier.height(4.dp))
                        Column(verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            data.feelsLike?.let {
                                BasicText(
                                    "👤 ${stringResource(R.string.weather_feels_like_temp)} $it°C",
                                    style = Type.Body.copy(color = palette.text, fontFamily = PingFang, fontWeight = FontWeight.W400),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            dressing?.let {
                                BasicText(
                                    "👔 ${it.name} ${it.category}",
                                    style = Type.Body.copy(color = palette.text, fontFamily = PingFang, fontWeight = FontWeight.W400),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            washing?.let {
                                BasicText(
                                    "🚗 ${it.name} ${it.category}",
                                    style = Type.Body.copy(color = palette.text, fontFamily = PingFang, fontWeight = FontWeight.W400),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                        // Air quality in the top-left hero area: one
                        // text line, "空气质量 116 轻度污染"
                        // (user 2026-12-04). The label stays the
                        // default text colour; the value + category
                        // word take the AQI level colour (the colour
                        // of the gradient bar where the marker lands —
                        // aqiLevelColor, same US EPA bands as
                        // AqiGradientBrush). The category word comes
                        // straight from the API, never derived from
                        // the number. The bar itself moved out of the
                        // hero to a full-width row below the top
                        // section, so it no longer counts against
                        // the 280dp hero budget. No AQI value means
                        // no row (same no-value handling as before).
                        val heroAqi = data.aqiValue?.toIntOrNull()
                        val heroAqiCategory = data.aqiCategory
                        if (heroAqi != null && heroAqiCategory != null) {
                            Spacer(Modifier.height(4.dp))
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                BasicText(
                                    "${stringResource(R.string.weather_air_quality)} ",
                                    style = Type.Body.copy(color = palette.text, fontFamily = PingFang, fontWeight = FontWeight.W400),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                BasicText(
                                    "$heroAqi $heroAqiCategory",
                                    style = Type.Body.copy(color = aqiLevelColor(heroAqi), fontFamily = PingFang, fontWeight = FontWeight.W400),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                        // Warning pill (user sketch 2026-12-03): the full
                        // warning title in a fully rounded pill, coloured
                        // by the warning level in the title. No warning
                        // means no pill at all.
                        data.alertTitle?.let { alert ->
                            val (pillBg, pillFg) = warningPillColors(alert)
                            Spacer(Modifier.height(4.dp))
                            WarningPill(alert, pillBg, pillFg)
                        }
                        // Sunrise / sunset read straight from today's forecast;
                        // they are not hidden inside the hourly strip any more.
                        // They sit at the bottom of the left column, below
                        // the warning pill (user sketch 2026-12-03).
                        val today = data.days.getOrNull(0)
                        val rise = today?.sunrise?.takeIf { it.isNotBlank() }
                        val set = today?.sunset?.takeIf { it.isNotBlank() }
                        // The left column must fit the 280dp hero row
                        // (user 2026-12-04: the day cards were stretched
                        // +20dp to fill the empty space below the first
                        // row, so the column grew with them).
                        // PingFang's line height is 1.4x (font metrics:
                        // ascent 1060, descent -340, upm 1000), so the
                        // parts are taller than the old Inter estimate:
                        // hero ~90 (64sp temp x 1.4) + detail rows ~67
                        // (3 x 14sp x 1.4 + 2 x 4dp gaps) + air ~20 (14sp
                        // text x 1.4; the bar moved below the top section)
                        // + pill ~30 (13sp x 1.4 + 12dp
                        // padding) + chips ~30 + spacers 12 (3 x 4dp)
                        // = 248dp. A weight spacer above the chips
                        // absorbs the ~32dp slack, so the chips' bottom
                        // lands exactly on the hero bottom (and the day
                        // cards' bottom) with a visible gap above them.
                        // The column height is explicit (280dp, not
                        // fillMaxHeight): measured on TV the chips sat
                        // ~11dp above the cards' bottom when the column
                        // wrapped its content and the weight spacer got
                        // 0dp, so the height must stay explicit.
                        // A two-line pill adds ~18dp and eats the gap;
                        // it still wraps (never truncated, user decision).
                        if (rise != null || set != null) {
                            Spacer(Modifier.weight(1f))
                            // 23dp down (user 2026-12-04, corrected):
                            // the chips' bottom lines up with the white
                            // dot's bottom on the AQI bar, not the bar's
                            // own bottom. The dot is 14dp, centred in
                            // the 16dp bar, so its bottom is 15dp below
                            // the bar's top (1dp above the bar's bottom);
                            // the bar sits 8dp below the top section, so
                            // the dot's bottom is 8 + 15 = 23dp lower.
                            // The bar starts at x = 296dp and the chips
                            // stay in the left 280dp, so they never overlap.
                            Row(Modifier.offset(y = 23.dp), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                if (rise != null) {
                                    SunChip(true, "🌅 ${stringResource(R.string.weather_sunrise)} $rise")
                                }
                                if (set != null) {
                                    SunChip(false, "🌇 ${stringResource(R.string.weather_sunset)} $set")
                                }
                            }
                        }
                    }
                    Row(
                        Modifier.weight(1f).padding(start = 16.dp),
                        horizontalArrangement = Arrangement.spacedBy(8.dp),
                    ) {
                        data.days.forEachIndexed { index, day ->
                            DayCard(
                                day = day,
                                today = index == 0,
                                palette = palette,
                                // Display-only (user 2026-12-04): the day
                                // cards are not focusable — focusing them
                                // is meaningless. UP from an hour card no
                                // longer lands here; the hourly row is the
                                // topmost focusable row, so UP from it
                                // stays put (geometric search, no custom
                                // wiring). The card's display (weekday,
                                // date, icon, condition, temp, wind,
                                // precipitation) is unchanged.
                                modifier = Modifier.weight(1f),
                                focusable = false,
                            )
                        }
                    }
                }
                Spacer(Modifier.height(8.dp))
                // AQI gradient bar below the top section (hero + day
                // cards) and above the hourly row (user 2026-12-04).
                // Same total width as the day-cards row and aligned
                // under it: a spacer the width of the hero column
                // (280dp) plus the day-cards row's 16dp start padding,
                // then the bar takes the rest (weight 1f). Left edge
                // lines up with the first day card, right edge with
                // the content edge. Moved out of the hero so the hero
                // is text only; it no longer counts against the 280dp
                // hero budget. Only drawn when an AQI value exists.
                data.aqiValue?.toIntOrNull()?.let { topAqi ->
                    Row(Modifier.fillMaxWidth()) {
                        Spacer(Modifier.width(280.dp + 16.dp))
                        AqiGradientBar(topAqi, Modifier.weight(1f))
                    }
                    Spacer(Modifier.height(8.dp))
                }
                LazyRow(
                    state = pageHourListState,
                    modifier = Modifier.fillMaxWidth()
                        .suppressBringIntoView()
                        .onGloballyPositioned {
                            hourRowTopPx = it.positionInRoot().y + scrollState.value
                            hourRowHpx = it.size.height.toFloat()
                        },
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    itemsIndexed(data.hours, key = { _, hour -> hour.timeMs }) { index, hour ->
                        HourCard(
                            hour = hour,
                            index = index,
                            palette = palette,
                            days = data.days,
                            focusRequester = hourRequesters.getOrNull(index),
                            onFocused = { focusedHour = it; pendingEdgeHour = -1 },
                            // Card-level suppress (same node as the row
                            // level, SlimmingScreen): the LazyRow's own
                            // internal bringIntoView node sits inside the
                            // row, below the row-level suppress, so the
                            // row-level one cannot block the row's own
                            // horizontal scroll on focus gain — that is
                            // why the vertical jump was fixed but the
                            // magnet was not. Swallowing the request here,
                            // on the card, stops it before it reaches the
                            // row at all; only the explicit revealer
                            // scrolls the row now.
                            modifier = Modifier.suppressBringIntoView(),
                            revealer = pageHourRevealer,
                            revealVertically = { revealRow(hourRowTopPx, hourRowHpx) },
                            onKey = { e -> hourEdgeKey(e) || hourUpKey(e) },
                        )
                    }
                }
                // The focused hour's detail, always in the same place.
                // Hoisted so the info-row wind chip reads the same hour.
                val focusedHourData = data.hours.getOrNull(focusedHour)
                Box(Modifier.fillMaxWidth().height(34.dp), contentAlignment = Alignment.CenterStart) {
                    val hour = focusedHourData
                    if (hour != null) {
                        val at = LocalDateTime.ofInstant(Instant.ofEpochMilli(hour.timeMs), ZoneId.systemDefault())
                        // Wind direction is QWeather's official compass name with
                        // the trailing 风 (windDirFull), no 🌬️ (user 2026-12-04),
                        // e.g. "东南偏东风 6m/s".
                        val windDir = hour.windDir?.takeIf { it.isNotEmpty() }?.let { "${windDirFull(it)} " } ?: ""
                        val wind = hour.windMs?.let { formatMs(it) } ?: "—"
                        val parts = mutableListOf(
                            at.format(DateTimeFormatter.ofPattern("HH:mm")),
                        )
                        // The hour's condition, QWeather's original text (user
                        // 2026-12-04: "07:00 · 多云 · 东南偏东风 6m/s ...");
                        // falls back to the local kind name when the API text
                        // is missing, like the hero and the day cards.
                        parts += hour.text?.takeIf { it.isNotBlank() } ?: stringResource(conditionRes(hour.code))
                        // Precipitation is omitted when the amount is 0mm
                        // (user decision 2026-12-03); missing data still
                        // shows a dash, and the probability stays.
                        val precipMm = hour.precipMm
                        if (precipMm == null) {
                            parts += "${stringResource(R.string.weather_precip)} —"
                        } else if (precipMm > 0) {
                            parts += "${stringResource(R.string.weather_precip)} ${formatMm(precipMm)}"
                        }
                        parts += "$windDir$wind"
                        hour.feelsLike?.let { parts += "${stringResource(R.string.weather_feels_like)}${it}°C" }
                        hour.pop?.let { parts += "${stringResource(R.string.weather_precip_prob)} ${(it * 100).roundToInt()}%" }
                        BasicText(
                            parts.joinToString(" · "),
                            style = Type.Callout.copy(color = palette.secondary, fontFamily = PingFang, fontWeight = FontWeight.W400),
                        )
                    }
                }
                Spacer(Modifier.height(8.dp))
                // Everything else QWeather returns, below the existing
                // content: the page scrolls, so the hero / 7-day / hourly
                // layout above is untouched. A section is only drawn when
                // it has at least one value; an empty API field simply
                // leaves its cell out instead of showing a dash.
                val today0 = data.days.getOrNull(0)
                val moreCells = buildList {
                    data.humidity?.let { add(DetailCell(R.string.weather_humidity, "${(it * 100).roundToInt()}%", fraction = it.toFloat().coerceIn(0f, 1f))) }
                    data.pressure?.let { add(DetailCell(R.string.weather_pressure, "${it.roundToInt()} hPa")) }
                    data.visibility?.let { add(DetailCell(R.string.weather_visibility, formatKm(it))) }
                    data.dewPoint?.let { add(DetailCell(R.string.weather_dew_point, "$it°")) }
                    data.cloudCover?.let { add(DetailCell(R.string.weather_cloud_cover, "${(it * 100).roundToInt()}%", fraction = it.toFloat().coerceIn(0f, 1f))) }
                    data.windGust?.let { add(DetailCell(R.string.weather_wind_gust, formatMs(it))) }
                    today0?.moonrise?.let { add(DetailCell(R.string.weather_moonrise, it)) }
                    today0?.moonset?.let { add(DetailCell(R.string.weather_moonset, it)) }
                    // Moon phase shows its image (qw_800-807) next to the
                    // text; unknown phases show text only, never a wrong
                    // image and never the app-icon fallback.
                    today0?.moonPhase?.let { phase ->
                        moonPhaseText(phase)?.let { add(DetailCell(R.string.weather_moon_phase, it, moonPhaseCode(phase))) }
                    }
                }
                if (moreCells.isNotEmpty()) {
                    Spacer(Modifier.height(16.dp))
                    SectionTitle(stringResource(R.string.weather_more_data), palette)
                    Spacer(Modifier.height(10.dp))
                    DetailGrid(moreCells, palette)
                }
                val airCells = buildList {
                    data.pm25?.let { add(DetailCell(R.string.weather_pm25, formatUg(it))) }
                    data.pm10?.let { add(DetailCell(R.string.weather_pm10, formatUg(it))) }
                    data.o3?.let { add(DetailCell(R.string.weather_o3, formatUg(it))) }
                    data.no2?.let { add(DetailCell(R.string.weather_no2, formatUg(it))) }
                    data.so2?.let { add(DetailCell(R.string.weather_so2, formatUg(it))) }
                    data.co?.let { add(DetailCell(R.string.weather_co, formatMg(it))) }
                }
                // The AQI header (big number + grade word + primary
                // pollutant + its own bar) is deleted (user 2026-12-04):
                // it duplicates the hero AQI text and the bar below the
                // day cards. Title + the six pollutant cards stay.
                if (airCells.isNotEmpty()) {
                    Spacer(Modifier.height(16.dp))
                    SectionTitle(stringResource(R.string.weather_air_quality), palette)
                    Spacer(Modifier.height(10.dp))
                    DetailGrid(airCells, palette)
                }
                if (data.indices.isNotEmpty()) {
                    Spacer(Modifier.height(16.dp))
                    SectionTitle(stringResource(R.string.weather_life_indices), palette)
                    Spacer(Modifier.height(10.dp))
                    IndexGrid(data.indices, palette)
                    Spacer(Modifier.height(24.dp))
                }
            }
        }
    }
}

@Composable
private fun PageButton(
    label: String,
    palette: WpPalette,
    focusRequester: FocusRequester? = null,
    onClick: () -> Unit,
) {
    Pressable(onClick = onClick, focusRequester = focusRequester) { state ->
        val bg by animateColorAsState(
            if (state.focused) palette.accent else palette.chip,
            tween(140),
            label = "wp-btn",
        )
        Box(
            Modifier.clip(RoundedCornerShape(20.dp)).background(bg)
                .padding(horizontal = 24.dp, vertical = 12.dp),
            contentAlignment = Alignment.Center,
        ) {
            BasicText(
                label,
                style = Type.Headline.copy(color = if (state.focused) Color.White else palette.text, fontFamily = PingFang, fontWeight = FontWeight.W500),
            )
        }
    }
}

@Composable
private fun SectionTitle(text: String, palette: WpPalette) {
    BasicText(text, style = Type.Title.copy(color = palette.text, fontSize = 22.sp, fontFamily = PingFang, fontWeight = FontWeight.W600))
}

// Swallows the framework's default focus bring-into-view at the node
// level, used only on the hourly LazyRow (copied verbatim from
// SlimmingScreen.suppressBringIntoView, same name and implementation):
// the node does nothing, so a focus gain never auto-scrolls the row or
// the page. Scrolling stays explicit (revealInLazyRow horizontally,
// revealRow / hourUpKey vertically).
private fun Modifier.suppressBringIntoView(): Modifier = this then SuppressBringIntoViewElement()

private data class SuppressBringIntoViewElement(val dummy: Unit = Unit) : ModifierNodeElement<SuppressBringIntoViewNode>() {
    override fun create() = SuppressBringIntoViewNode()
    override fun update(node: SuppressBringIntoViewNode) {}
    override fun InspectorInfo.inspectableProperties() { name = "suppressBringIntoView" }
}

private class SuppressBringIntoViewNode : Modifier.Node(), BringIntoViewModifierNode {
    override suspend fun bringIntoView(childCoordinates: LayoutCoordinates, boundsProvider: () -> Rect?) {
    }
}

// Warning pill colours (user sketch 2026-12-03): the pill takes the
// warning's own level colour, read from the level word in the title —
// QWeather stores only the title, no separate level field. Text by
// contrast: black on the light pills (yellow, orange), white on the
// dark ones (blue, red). A title with no level word defaults to yellow.
private fun warningPillColors(title: String): Pair<Color, Color> = when {
    title.contains("黄色") -> Color(0xFFFFEB3B) to Color.Black
    title.contains("橙色") -> Color(0xFFFF9800) to Color.Black
    title.contains("蓝色") -> Color(0xFF1976D2) to Color.White
    title.contains("红色") -> Color(0xFFD32F2F) to Color.White
    else -> Color(0xFFFFEB3B) to Color.Black
}

// Fully rounded warning pill: the whole title inside, never truncated
// (it wraps instead on a very long title). Same shape and padding as
// SunChip; only the colours differ.
@Composable
private fun WarningPill(text: String, bg: Color, fg: Color) {
    Box(
        Modifier.clip(RoundedCornerShape(18.dp)).background(bg)
            .padding(horizontal = 16.dp, vertical = 6.dp),
    ) {
        BasicText(text, style = Type.Callout.copy(color = fg, fontFamily = PingFang, fontWeight = FontWeight.W500))
    }
}

// A focusable info cell for the below-fold grids. Before this, the only
// focusables on the page were the 24 hour cards, so D-pad down from the
// hourly strip had no target and the page could never scroll (2026-12-03
// TV report). Focusing a cell scrolls it into view: a plain
// verticalScroll does not follow focus on its own. Focused look matches
// HourCard: accent background, white text. No scale-up: at 1.06 a wide
// grid cell would overlap its neighbour across the 10dp gap.
@Composable
private fun FocusCell(
    palette: WpPalette,
    modifier: Modifier = Modifier,
    label: String? = null,
    content: @Composable (Boolean) -> Unit,
) {
    val bringIntoViewRequester = remember { BringIntoViewRequester() }
    Pressable(onClick = {}, modifier = modifier, focusedScale = 1f, label = label) { state ->
        LaunchedEffect(state.focused) {
            if (state.focused) bringIntoViewRequester.bringIntoView()
        }
        Box(
            Modifier
                .fillMaxWidth()
                .bringIntoViewRequester(bringIntoViewRequester)
                .clip(RoundedCornerShape(14.dp))
                .background(if (state.focused) palette.accent else palette.card)
                .padding(horizontal = 16.dp, vertical = 12.dp),
        ) {
            content(state.focused)
        }
    }
}

// Two-column label/value grid for the "more data" and air sections
// (Apple Weather style, user 2026-12-04): small label on top, big number
// below, and a thin progress bar for 0–100% values (humidity, cloud
// cover). Cells come only from values the API actually returned, so the
// grid never shows a dash row. A lone cell in the last row keeps its half
// width with an empty spacer, so the columns stay aligned.
// A label/value cell for the "more data" and air grids. iconCode is a
// QWeather icon code (e.g. "804" for a full moon) drawn next to the value;
// null means text only. fraction is a 0..1 fill for the thin progress bar
// (only for 0–100% values: humidity, cloud cover); null means no bar.
private data class DetailCell(val labelRes: Int, val value: String, val iconCode: String? = null, val fraction: Float? = null)

@Composable
private fun DetailGrid(cells: List<DetailCell>, palette: WpPalette) {
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        cells.chunked(2).forEach { row ->
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                row.forEach { cell ->
                    FocusCell(
                        palette = palette,
                        modifier = Modifier.weight(1f),
                        label = "${stringResource(cell.labelRes)}: ${cell.value}",
                    ) { focused ->
                        // Apple Weather style: small label on top, big number
                        // below, and a thin progress bar for 0–100% values
                        // (humidity, cloud cover). Other cells have no
                        // natural full scale, so they get no bar rather
                        // than a misleading one.
                        Column {
                            BasicText(
                                stringResource(cell.labelRes),
                                style = Type.Caption.copy(color = if (focused) Color.White else palette.secondary, fontFamily = PingFang, fontWeight = FontWeight.W500),
                            )
                            Spacer(Modifier.height(4.dp))
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                cell.iconCode?.let {
                                    // Moon icons are dark on transparent, so
                                    // tint white while focused like HourCard.
                                    Image(
                                        qwPainter(it, dark = true), null, Modifier.size(20.dp),
                                        colorFilter = if (focused) ColorFilter.tint(Color.White) else null,
                                    )
                                    Spacer(Modifier.width(6.dp))
                                }
                                BasicText(
                                    cell.value,
                                    style = Type.Title.copy(color = if (focused) Color.White else palette.text, fontSize = 22.sp, fontFamily = PingFang, fontWeight = FontWeight.W600),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            cell.fraction?.let { frac ->
                                Spacer(Modifier.height(8.dp))
                                Box(
                                    Modifier.fillMaxWidth().height(4.dp)
                                        .clip(RoundedCornerShape(2.dp))
                                        .background(if (focused) Color.White.copy(alpha = 0.35f) else palette.chip),
                                    contentAlignment = Alignment.CenterStart,
                                ) {
                                    Box(
                                        Modifier.fillMaxWidth(frac).fillMaxHeight()
                                            .clip(RoundedCornerShape(2.dp))
                                            .background(if (focused) Color.White else palette.accent),
                                    )
                                }
                            }
                        }
                    }
                }
                if (row.size == 1) Spacer(Modifier.weight(1f))
            }
        }
    }
}

// Life indices from /v7/indices/1d: name + level + the API's own short
// text (name/category/text all come from the API in the request language).
// Indices that came back without a name or category are dropped upstream
// in applyPageResult, so every card here has something to show.
@Composable
private fun IndexGrid(indices: List<LifeIndex>, palette: WpPalette) {
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        indices.chunked(2).forEach { row ->
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                row.forEach { index ->
                    FocusCell(
                        palette = palette,
                        modifier = Modifier.weight(1f),
                        label = "${index.name}: ${index.category}",
                    ) { focused ->
                        // The Weather Channel style: the category word is
                        // the card's visual centre, in a rounded pill.
                        // The pill uses an accent tint, not a good/bad
                        // green/red — QWeather gives only a category word,
                        // no level score, so inventing a good/bad colour
                        // would be guessing. The API's short text stays
                        // below, capped at 2 lines.
                        Column {
                            BasicText(
                                index.name,
                                style = Type.Body.copy(color = if (focused) Color.White else palette.text, fontFamily = PingFang, fontWeight = FontWeight.W500),
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis,
                            )
                            Spacer(Modifier.height(8.dp))
                            Box(
                                Modifier.clip(RoundedCornerShape(12.dp))
                                    .background(if (focused) Color.White.copy(alpha = 0.25f) else palette.accent.copy(alpha = 0.15f))
                                    .padding(horizontal = 12.dp, vertical = 4.dp),
                            ) {
                                BasicText(
                                    index.category,
                                    style = Type.Callout.copy(color = if (focused) Color.White else palette.accent, fontFamily = PingFang, fontWeight = FontWeight.W600),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            if (!index.text.isNullOrBlank()) {
                                Spacer(Modifier.height(8.dp))
                                BasicText(
                                    index.text,
                                    style = Type.Caption.copy(color = if (focused) Color.White else palette.secondary, fontFamily = PingFang, fontWeight = FontWeight.W400),
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    }
                }
                if (row.size == 1) Spacer(Modifier.weight(1f))
            }
        }
    }
}

// Moon phase names from QWeather daily astro.moonPhase. Unknown values
// show nothing (the cell is simply left out).
@Composable
private fun moonPhaseText(phase: String): String? = when (phase) {
    "new-moon" -> stringResource(R.string.weather_moon_new)
    "waxing-crescent" -> stringResource(R.string.weather_moon_waxing_crescent)
    "first-quarter" -> stringResource(R.string.weather_moon_first_quarter)
    "waxing-gibbous" -> stringResource(R.string.weather_moon_waxing_gibbous)
    "full-moon" -> stringResource(R.string.weather_moon_full)
    "waning-gibbous" -> stringResource(R.string.weather_moon_waning_gibbous)
    "last-quarter" -> stringResource(R.string.weather_moon_last_quarter)
    "waning-crescent" -> stringResource(R.string.weather_moon_waning_crescent)
    else -> null
}

// Moon phase icon codes from the kept QWeather set (qw_800-807). The API
// returns the phase name only ("full-moon", ...), never an icon code, so
// the name is mapped here. Unknown values return null: the cell then shows
// text only.
private fun moonPhaseCode(phase: String): String? = when (phase) {
    "new-moon" -> "800"
    "waxing-crescent" -> "801"
    "first-quarter" -> "802"
    "waxing-gibbous" -> "803"
    "full-moon" -> "804"
    "waning-gibbous" -> "805"
    "last-quarter" -> "806"
    "waning-crescent" -> "807"
    else -> null
}

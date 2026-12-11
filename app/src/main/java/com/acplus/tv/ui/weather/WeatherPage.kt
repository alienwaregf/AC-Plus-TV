package com.acplus.tv.ui.weather

import androidx.activity.compose.BackHandler
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.gestures.animateScrollBy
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
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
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
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.input.key.KeyEvent
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.key
import androidx.compose.ui.input.key.type
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.acplus.tv.R
import com.acplus.tv.ui.components.Pressable
import com.acplus.tv.ui.components.suppressBringIntoView
import com.acplus.tv.ui.home.rememberNow
import com.acplus.tv.ui.theme.Type
import com.acplus.tv.weather.HourForecast
import com.acplus.tv.weather.LifeIndex
import com.acplus.tv.weather.Weather
import com.acplus.tv.weather.WeatherPageDay
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.TextStyle
import java.util.Locale
import kotlin.math.roundToInt
import kotlinx.coroutines.launch

// Full-screen Apple Weather-inspired TV page:
// - Subtle living-room atmospheric sky gradient driven by live condition & day/night
// - Bento card hierarchy with 1dp hairlines, generous 36dp safe horizontal margins
// - Cohesive dark surfaces (high contrast >= 14:1 for primary text, >= 6.5:1 for secondary)
// - Preserves all D-pad focus & guarded scroll logic (hourly strip + below-fold Bento grids)

private val CardSurface = Color(0xBD17191F)
private val CardSurfaceToday = Color(0xD91F2736)
private val CardHairline = Color(0x18FFFFFF)
private val CardHairlineToday = Color(0x4D0A84FF)
private val FocusFill = Color(0xFF0A84FF)
private val SecondaryLabel = Color(0xB8EBEBF5)
private val TertiaryLabel = Color(0x80EBEBF5)
private val WeekendTint = Color(0xFFFFD60A)

private fun weatherSkyGradient(code: String?, day: Boolean): Brush {
    val c = code?.toIntOrNull() ?: 100
    val colors = when {
        // Clear / Mostly clear
        c in 100..102 && day -> listOf(Color(0xFF0E2342), Color(0xFF091426), Color(0xFF050810))
        c in 100..102 -> listOf(Color(0xFF0A1024), Color(0xFF070B17), Color(0xFF04060B))
        // Thunderstorms
        c in 302..304 -> listOf(Color(0xFF14182B), Color(0xFF0B0E1A), Color(0xFF05060B))
        // Rain / Showers
        c in 300..399 -> listOf(Color(0xFF0E1D2F), Color(0xFF09121E), Color(0xFF05080D))
        // Snow / Sleet
        c in 400..499 -> listOf(Color(0xFF162230), Color(0xFF0C131C), Color(0xFF06090E))
        // Fog / Haze / Dust
        c in 500..515 -> listOf(Color(0xFF1A1E24), Color(0xFF101318), Color(0xFF07080B))
        // Cloudy / Overcast
        else -> listOf(Color(0xFF141B26), Color(0xFF0B1018), Color(0xFF06080C))
    }
    return Brush.verticalGradient(colors)
}

@Composable
fun WeatherPage(visible: Boolean, dockAvoidDp: Dp, onDismiss: () -> Unit) {
    var focusedHour by remember { mutableStateOf(0) }
    var focusPlaced by remember { mutableStateOf(false) }
    val pageHourCount = Weather.pageData?.hours?.size ?: 0
    val hourRequesters = remember(pageHourCount) { List(pageHourCount) { FocusRequester() } }
    val retryRequester = remember { FocusRequester() }
    val scrollState = rememberScrollState()
    val pageHourListState = rememberLazyListState()
    val pageHourRevealer = remember(pageHourListState) { LazyRowRevealer(pageHourListState) }

    var viewportHpx by remember { mutableStateOf(0f) }
    var hourRowTopPx by remember { mutableStateOf(-1f) }
    var hourRowHpx by remember { mutableStateOf(0f) }

    val revealRow: suspend (Float, Float) -> Unit = { contentTopPx, rowHpx ->
        if (contentTopPx >= 0f && rowHpx > 0f && viewportHpx > 0f) {
            val visTop = contentTopPx - scrollState.value
            if (visTop < 0f) scrollState.animateScrollTo(contentTopPx.roundToInt().coerceAtLeast(0))
        }
    }

    val pageScope = rememberCoroutineScope()
    val hourUpKey: (KeyEvent) -> Boolean = { e ->
        if (e.type == KeyEventType.KeyDown && e.key == Key.DirectionUp && scrollState.value > 0) {
            pageScope.launch { scrollState.animateScrollTo(0) }
            true
        } else {
            false
        }
    }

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
                        val items = pageHourListState.layoutInfo.visibleItemsInfo
                        val step = if (items.size >= 2) (items[1].offset - items[0].offset).toFloat() else null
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
        scrollState.scrollTo(0)
        withFrameNanos { }
        scrollState.scrollTo(0)
    }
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

    val now by rememberNow()
    if (!visible) return

    val palette = DarkPalette
    val data = Weather.pageData
    val dateLine = weatherDateLine(now)
    val skyBrush = remember(data?.code, data?.day) {
        weatherSkyGradient(data?.code, data?.day ?: true)
    }

    Box(
        Modifier
            .fillMaxSize()
            .background(skyBrush)
            .onGloballyPositioned { viewportHpx = it.size.height.toFloat() },
    ) {
        Column(
            Modifier
                .fillMaxSize()
                .verticalScroll(scrollState)
                .padding(start = 36.dp, end = 36.dp, top = 22.dp, bottom = dockAvoidDp.coerceAtLeast(28.dp)),
        ) {
            // Top bar: City + Today's temp range + Date on left; Weather alert pill on right
            Row(
                Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween,
            ) {
                val rangeToday = data?.days?.getOrNull(0)
                val rangeLow = rangeToday?.low ?: data?.low
                val rangeHigh = rangeToday?.high ?: data?.high
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.weight(1f),
                ) {
                    BasicText(
                        data?.city ?: Weather.currentCityName(),
                        style = Type.LargeTitle.copy(
                            color = palette.text,
                            fontSize = 30.sp,
                            fontFamily = PingFang,
                            fontWeight = FontWeight.W600,
                        ),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    if (rangeLow != null && rangeHigh != null) {
                        Spacer(Modifier.width(14.dp))
                        BasicText(
                            stringResource(R.string.weather_city_range, rangeLow, rangeHigh),
                            style = Type.Title.copy(
                                color = SecondaryLabel,
                                fontSize = 16.sp,
                                fontFamily = PingFang,
                                fontWeight = FontWeight.W500,
                            ),
                            maxLines = 1,
                        )
                    }
                    Spacer(Modifier.width(14.dp))
                    BasicText(
                        dateLine,
                        style = Type.Callout.copy(
                            color = TertiaryLabel,
                            fontSize = 13.sp,
                            fontFamily = PingFang,
                            fontWeight = FontWeight.W400,
                        ),
                        maxLines = 1,
                    )
                }
                data?.alertTitle?.let { alert ->
                    val (pillBg, pillFg) = warningPillColors(alert)
                    Spacer(Modifier.width(16.dp))
                    WarningPill(alert, pillBg, pillFg)
                }
            }

            if (Weather.pageKeyMissing) {
                Box(Modifier.fillMaxWidth().height(420.dp), contentAlignment = Alignment.Center) {
                    BasicText(
                        stringResource(R.string.weather_no_key),
                        style = Type.Title.copy(color = palette.text, textAlign = TextAlign.Center, fontFamily = PingFang, fontWeight = FontWeight.W400),
                    )
                }
            } else if (data == null && Weather.pageLoading) {
                Box(Modifier.fillMaxWidth().height(420.dp), contentAlignment = Alignment.Center) {
                    BasicText(
                        stringResource(R.string.weather_loading),
                        style = Type.Title.copy(color = SecondaryLabel, textAlign = TextAlign.Center, fontFamily = PingFang, fontWeight = FontWeight.W400),
                    )
                }
            } else if (data == null) {
                Column(
                    Modifier.fillMaxWidth().height(420.dp),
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
                Spacer(Modifier.height(14.dp))

                // Main above-the-fold Bento row:
                // Left: Hero card spanning the full height (7-day cards + AQI bar)
                // Right: 7-Day forecast cards stacked directly over the AQI bar of exact same width
                val topAqi = data.aqiValue?.toIntOrNull()
                val topBlockHeight = if (topAqi != null) 286.dp else 254.dp
                Row(
                    Modifier.fillMaxWidth().height(topBlockHeight),
                    horizontalArrangement = Arrangement.spacedBy(12.dp),
                ) {
                    // Left Hero Bento Card
                    Column(
                        Modifier
                            .width(256.dp)
                            .fillMaxHeight()
                            .clip(RoundedCornerShape(20.dp))
                            .background(CardSurface)
                            .border(1.dp, CardHairline, RoundedCornerShape(20.dp))
                            .padding(horizontal = 18.dp, vertical = 16.dp),
                    ) {
                        Row(
                            Modifier.fillMaxWidth(),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            BasicText(
                                "${data.tempC}°",
                                style = Type.Clock.copy(
                                    color = palette.text,
                                    fontSize = 54.sp,
                                    lineHeight = 56.sp,
                                    fontFamily = PingFang,
                                    fontWeight = FontWeight.W300,
                                ),
                                maxLines = 1,
                            )
                            Spacer(Modifier.width(12.dp))
                            Column(
                                Modifier.weight(1f),
                                horizontalAlignment = Alignment.Start,
                            ) {
                                Image(
                                    qwPainter(if (data.day) data.code else nightCode(data.code), dark = heroIconDark(data.code, data.day)),
                                    null,
                                    Modifier.size(34.dp),
                                )
                                Spacer(Modifier.height(2.dp))
                                BasicText(
                                    data.text ?: stringResource(conditionRes(data.code)),
                                    style = Type.Title.copy(
                                        color = palette.text,
                                        fontSize = 16.sp,
                                        fontFamily = PingFang,
                                        fontWeight = FontWeight.W600,
                                    ),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }

                        Spacer(Modifier.height(12.dp))
                        Box(Modifier.fillMaxWidth().height(1.dp).background(CardHairline))
                        Spacer(Modifier.height(12.dp))

                        val dressing = data.indices.firstOrNull { it.type == "3" }
                        val washing = data.indices.firstOrNull { it.type == "2" }
                        val heroAqiCategory = data.aqiCategory

                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            data.feelsLike?.let {
                                HeroMetricRow(
                                    emoji = "👤",
                                    label = stringResource(R.string.weather_feels_like_temp),
                                    value = "$it°C",
                                    valueColor = palette.text,
                                )
                            }
                            dressing?.let {
                                HeroMetricRow(
                                    emoji = "👔",
                                    label = it.name,
                                    value = it.category,
                                    valueColor = palette.text,
                                )
                            }
                            washing?.let {
                                HeroMetricRow(
                                    emoji = "🚘",
                                    label = it.name,
                                    value = it.category,
                                    valueColor = palette.text,
                                )
                            }
                            if (topAqi != null && heroAqiCategory != null) {
                                HeroMetricRow(
                                    emoji = "🫁",
                                    label = stringResource(R.string.weather_air_quality),
                                    value = "$topAqi $heroAqiCategory",
                                    valueColor = aqiLevelColor(topAqi),
                                )
                            }
                        }

                        val today = data.days.getOrNull(0)
                        val rise = today?.sunrise?.takeIf { it.isNotBlank() }
                        val set = today?.sunset?.takeIf { it.isNotBlank() }
                        if (rise != null || set != null) {
                            Spacer(Modifier.weight(1f))
                            Row(
                                Modifier.fillMaxWidth(),
                                horizontalArrangement = Arrangement.spacedBy(8.dp),
                            ) {
                                if (rise != null) {
                                    PageSunChip(
                                        sunrise = true,
                                        label = "🌅 ${stringResource(R.string.weather_sunrise)} $rise",
                                        modifier = Modifier.weight(1f),
                                    )
                                }
                                if (set != null) {
                                    PageSunChip(
                                        sunrise = false,
                                        label = "🌇 ${stringResource(R.string.weather_sunset)} $set",
                                        modifier = Modifier.weight(1f),
                                    )
                                }
                            }
                        }
                    }

                    // Right Column: 7-Day Forecast Cards + aligned AQI Gradient Bar
                    Column(Modifier.weight(1f).fillMaxHeight()) {
                        Row(
                            Modifier.fillMaxWidth().weight(1f),
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            val todayStr = LocalDate.now().toString()
                            data.days.forEach { day ->
                                PageDayCard(
                                    day = day,
                                    today = day.date == todayStr,
                                    palette = palette,
                                    modifier = Modifier.weight(1f),
                                )
                            }
                        }
                        if (topAqi != null) {
                            Spacer(Modifier.height(10.dp))
                            Row(
                                Modifier
                                    .fillMaxWidth()
                                    .clip(RoundedCornerShape(14.dp))
                                    .background(CardSurface)
                                    .border(1.dp, CardHairline, RoundedCornerShape(14.dp))
                                    .padding(horizontal = 14.dp, vertical = 8.dp),
                                verticalAlignment = Alignment.CenterVertically,
                            ) {
                                BasicText(
                                    stringResource(R.string.weather_air_quality),
                                    style = Type.Caption.copy(
                                        color = SecondaryLabel,
                                        fontSize = 12.sp,
                                        fontFamily = PingFang,
                                        fontWeight = FontWeight.W500,
                                    ),
                                )
                                Spacer(Modifier.width(8.dp))
                                BasicText(
                                    "$topAqi ${data.aqiCategory.orEmpty()}".trim(),
                                    style = Type.Callout.copy(
                                        color = aqiLevelColor(topAqi),
                                        fontSize = 12.5.sp,
                                        fontFamily = PingFang,
                                        fontWeight = FontWeight.W600,
                                    ),
                                )
                                Spacer(Modifier.width(12.dp))
                                AqiGradientBar(topAqi, Modifier.weight(1f))
                            }
                        }
                    }
                }

                Spacer(Modifier.height(12.dp))

                // Hourly forecast strip (topmost focusable row)
                LazyRow(
                    state = pageHourListState,
                    modifier = Modifier
                        .fillMaxWidth()
                        .suppressBringIntoView()
                        .onGloballyPositioned {
                            hourRowTopPx = it.positionInRoot().y + scrollState.value
                            hourRowHpx = it.size.height.toFloat()
                        },
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    itemsIndexed(data.hours, key = { _, hour -> hour.timeMs }) { index, hour ->
                        PageHourCard(
                            hour = hour,
                            index = index,
                            palette = palette,
                            days = data.days,
                            focusRequester = hourRequesters.getOrNull(index),
                            onFocused = { focusedHour = it; pendingEdgeHour = -1 },
                            modifier = Modifier.suppressBringIntoView(),
                            revealer = pageHourRevealer,
                            revealVertically = { revealRow(hourRowTopPx, hourRowHpx) },
                            onKey = { e -> hourEdgeKey(e) || hourUpKey(e) },
                        )
                    }
                }

                // Focused hour live detail pill
                val focusedHourData = data.hours.getOrNull(focusedHour)
                Spacer(Modifier.height(8.dp))
                Box(
                    Modifier
                        .fillMaxWidth()
                        .height(32.dp)
                        .padding(horizontal = 4.dp),
                    contentAlignment = Alignment.CenterStart,
                ) {
                    val hour = focusedHourData
                    if (hour != null) {
                        val at = LocalDateTime.ofInstant(Instant.ofEpochMilli(hour.timeMs), ZoneId.systemDefault())
                        val windDir = hour.windDir?.takeIf { it.isNotEmpty() }?.let { "${windDirFull(it)} " } ?: ""
                        val wind = hour.windMs?.let { formatMs(it) } ?: "—"
                        val parts = mutableListOf(
                            at.format(DateTimeFormatter.ofPattern("HH:mm")),
                        )
                        parts += hour.text?.takeIf { it.isNotBlank() } ?: stringResource(conditionRes(hour.code))
                        val precipMm = hour.precipMm
                        if (precipMm == null) {
                            parts += "${stringResource(R.string.weather_precip)} —"
                        } else if (precipMm > 0) {
                            parts += "${stringResource(R.string.weather_precip)} ${formatMm(precipMm)}"
                        }
                        parts += "$windDir$wind"
                        hour.feelsLike?.let { parts += "${stringResource(R.string.weather_feels_like)} ${it}°C" }
                        hour.pop?.let { parts += "${stringResource(R.string.weather_precip_prob)} ${(it * 100).roundToInt()}%" }
                        BasicText(
                            parts.joinToString("  ·  "),
                            style = Type.Callout.copy(
                                color = SecondaryLabel,
                                fontSize = 13.sp,
                                fontFamily = PingFang,
                                fontWeight = FontWeight.W400,
                            ),
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                }

                // Below-the-fold Bento grids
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
                    today0?.moonPhase?.let { phase ->
                        moonPhaseText(phase)?.let { add(DetailCell(R.string.weather_moon_phase, it, moonPhaseCode(phase))) }
                    }
                }
                if (moreCells.isNotEmpty()) {
                    Spacer(Modifier.height(18.dp))
                    SectionTitle(stringResource(R.string.weather_more_data))
                    Spacer(Modifier.height(10.dp))
                    DetailGrid(moreCells, palette, columns = 3)
                }

                val airCells = buildList {
                    data.pm25?.let { add(DetailCell(R.string.weather_pm25, formatUg(it))) }
                    data.pm10?.let { add(DetailCell(R.string.weather_pm10, formatUg(it))) }
                    data.o3?.let { add(DetailCell(R.string.weather_o3, formatUg(it))) }
                    data.no2?.let { add(DetailCell(R.string.weather_no2, formatUg(it))) }
                    data.so2?.let { add(DetailCell(R.string.weather_so2, formatUg(it))) }
                    data.co?.let { add(DetailCell(R.string.weather_co, formatMg(it))) }
                }
                if (airCells.isNotEmpty()) {
                    Spacer(Modifier.height(20.dp))
                    SectionTitle(stringResource(R.string.weather_air_quality))
                    Spacer(Modifier.height(10.dp))
                    DetailGrid(airCells, palette, columns = 3)
                }

                if (data.indices.isNotEmpty()) {
                    Spacer(Modifier.height(20.dp))
                    SectionTitle(stringResource(R.string.weather_life_indices))
                    Spacer(Modifier.height(10.dp))
                    IndexGrid(data.indices, palette, columns = 3)
                    Spacer(Modifier.height(24.dp))
                }
            }
        }
    }
}

@Composable
private fun HeroMetricRow(emoji: String, label: String, value: String, valueColor: Color) {
    Row(
        Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween,
    ) {
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.weight(1f, fill = false),
        ) {
            BasicText(
                emoji,
                style = Type.Callout.copy(fontSize = 13.sp, fontFamily = PingFang),
            )
            Spacer(Modifier.width(6.dp))
            BasicText(
                label,
                style = Type.Callout.copy(
                    color = SecondaryLabel,
                    fontSize = 13.sp,
                    fontFamily = PingFang,
                    fontWeight = FontWeight.W400,
                ),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
        Spacer(Modifier.width(8.dp))
        BasicText(
            value,
            style = Type.Callout.copy(
                color = valueColor,
                fontSize = 13.sp,
                fontFamily = PingFang,
                fontWeight = FontWeight.W600,
            ),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun PageSunChip(sunrise: Boolean, label: String, modifier: Modifier = Modifier) {
    val bg = if (sunrise) Color(0x2EFFD60A) else Color(0x385E5CE6)
    val border = if (sunrise) Color(0x4DFFD60A) else Color(0x525E5CE6)
    val fg = if (sunrise) Color(0xFFFFE58F) else Color(0xFFD6D4FF)
    Box(
        modifier
            .clip(RoundedCornerShape(12.dp))
            .background(bg)
            .border(1.dp, border, RoundedCornerShape(12.dp))
            .padding(horizontal = 8.dp, vertical = 6.dp),
        contentAlignment = Alignment.Center,
    ) {
        BasicText(
            label,
            style = Type.Caption.copy(
                color = fg,
                fontSize = 11.5.sp,
                fontFamily = PingFang,
                fontWeight = FontWeight.W500,
            ),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun PageDayCard(
    day: WeatherPageDay,
    today: Boolean,
    palette: WpPalette,
    modifier: Modifier = Modifier,
) {
    val locale = Locale.getDefault()
    val date = runCatching { LocalDate.parse(day.date) }.getOrNull()
    val weekend = date?.dayOfWeek == DayOfWeek.SATURDAY || date?.dayOfWeek == DayOfWeek.SUNDAY
    val windLine = buildList {
        day.windDir?.takeIf { it.isNotBlank() }?.let { add(windDirFull(it)) }
        day.windMs?.let { add(formatMs(it)) }
    }.joinToString(" ").takeIf { it.isNotBlank() }

    val shape = RoundedCornerShape(18.dp)
    val bg = if (today) CardSurfaceToday else CardSurface
    val borderColor = if (today) CardHairlineToday else CardHairline
    val dayTitleColor = when {
        today -> Color(0xFF409CFF)
        weekend -> WeekendTint
        else -> palette.text
    }

    Column(
        modifier
            .fillMaxHeight()
            .clip(shape)
            .background(bg)
            .border(1.dp, borderColor, shape)
            .padding(vertical = 14.dp, horizontal = 4.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.SpaceBetween,
    ) {
        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            BasicText(
                if (today) stringResource(R.string.weather_today)
                else date?.dayOfWeek?.getDisplayName(TextStyle.SHORT, locale).orEmpty(),
                style = Type.Callout.copy(
                    color = dayTitleColor,
                    fontSize = 13.5.sp,
                    fontFamily = PingFang,
                    fontWeight = if (today || weekend) FontWeight.W600 else FontWeight.W500,
                ),
                maxLines = 1,
            )
            Spacer(Modifier.height(2.dp))
            BasicText(
                date?.format(DateTimeFormatter.ofPattern("M/d")).orEmpty(),
                style = Type.Caption.copy(
                    color = TertiaryLabel,
                    fontSize = 11.sp,
                    fontFamily = PingFang,
                    fontWeight = FontWeight.W400,
                ),
                maxLines = 1,
            )
        }

        Image(
            qwPainter(day.code, dark = true),
            null,
            Modifier.size(40.dp),
        )

        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            BasicText(
                day.text ?: stringResource(conditionRes(day.code)),
                style = Type.Callout.copy(
                    color = palette.text,
                    fontSize = 12.5.sp,
                    fontFamily = PingFang,
                    fontWeight = FontWeight.W500,
                ),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            Spacer(Modifier.height(6.dp))
            BasicText(
                when {
                    day.low != null && day.high != null -> "${day.low}°~${day.high}°"
                    day.high != null -> "${day.high}°"
                    day.low != null -> "${day.low}°"
                    else -> ""
                },
                style = Type.Body.copy(
                    color = palette.text,
                    fontSize = 14.sp,
                    fontFamily = PingFang,
                    fontWeight = FontWeight.W600,
                ),
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }

        Column(horizontalAlignment = Alignment.CenterHorizontally) {
            Box(Modifier.height(14.dp), contentAlignment = Alignment.Center) {
                windLine?.let {
                    BasicText(
                        it,
                        style = Type.Caption.copy(
                            color = SecondaryLabel,
                            fontSize = 9.5.sp,
                            fontFamily = PingFang,
                            fontWeight = FontWeight.W400,
                        ),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            Spacer(Modifier.height(3.dp))
            Box(Modifier.height(15.dp), contentAlignment = Alignment.Center) {
                if (day.precipMm != null && day.precipMm > 0) {
                    BasicText(
                        "💧${formatMmCompact(day.precipMm)}",
                        style = Type.Caption.copy(
                            color = Color(0xFF64D2FF),
                            fontSize = 10.sp,
                            fontFamily = PingFang,
                            fontWeight = FontWeight.W500,
                        ),
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
    }
}

@Composable
private fun PageHourCard(
    hour: HourForecast,
    index: Int,
    palette: WpPalette,
    days: List<WeatherPageDay>,
    focusRequester: FocusRequester?,
    onFocused: (Int) -> Unit,
    modifier: Modifier = Modifier,
    revealer: LazyRowRevealer?,
    revealVertically: (suspend () -> Unit)?,
    onKey: ((KeyEvent) -> Boolean)?,
) {
    val at = LocalDateTime.ofInstant(Instant.ofEpochMilli(hour.timeMs), ZoneId.systemDefault())
    val shape = RoundedCornerShape(16.dp)
    Pressable(
        onClick = { onFocused(index) },
        modifier = modifier,
        focusedScale = 1f,
        focusRequester = focusRequester,
        onKey = onKey,
    ) { state ->
        LaunchedEffect(state.focused) {
            if (state.focused) {
                onFocused(index)
                revealer?.reveal(index)
                revealVertically?.invoke()
            }
        }
        val bg by animateColorAsState(
            if (state.focused) FocusFill else CardSurface,
            tween(130),
            label = "hour-bg",
        )
        val borderColor = if (state.focused) Color.White.copy(alpha = 0.5f) else CardHairline
        Column(
            Modifier
                .width(92.dp)
                .clip(shape)
                .background(bg)
                .border(1.dp, borderColor, shape)
                .padding(vertical = 10.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            BasicText(
                at.format(DateTimeFormatter.ofPattern("HH:mm")),
                style = Type.Callout.copy(
                    color = if (state.focused) Color.White else SecondaryLabel,
                    fontSize = 12.5.sp,
                    fontFamily = PingFang,
                    fontWeight = FontWeight.W500,
                ),
            )
            Spacer(Modifier.height(6.dp))
            val night = isNightHour(hour.timeMs, days)
            val iconCode = if (night) nightCode(hour.code) else hour.code
            Image(
                qwPainter(iconCode, dark = true),
                null,
                Modifier.size(36.dp),
                colorFilter = if (state.focused) ColorFilter.tint(Color.White) else null,
            )
            Spacer(Modifier.height(6.dp))
            BasicText(
                hour.tempC?.let { "$it°" } ?: "",
                style = Type.Body.copy(
                    color = if (state.focused) Color.White else palette.text,
                    fontSize = 15.sp,
                    fontFamily = PingFang,
                    fontWeight = FontWeight.W600,
                ),
            )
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
            if (state.focused) FocusFill else CardSurface,
            tween(140),
            label = "wp-btn",
        )
        val shape = RoundedCornerShape(999.dp)
        Box(
            Modifier
                .clip(shape)
                .background(bg)
                .border(1.dp, if (state.focused) Color.White.copy(alpha = 0.5f) else CardHairline, shape)
                .padding(horizontal = 26.dp, vertical = 12.dp),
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
private fun SectionTitle(text: String) {
    BasicText(
        text,
        style = Type.Title.copy(
            color = SecondaryLabel,
            fontSize = 14.sp,
            fontFamily = PingFang,
            fontWeight = FontWeight.W600,
        ),
        modifier = Modifier.padding(start = 4.dp),
    )
}

private fun warningPillColors(title: String): Pair<Color, Color> = when {
    title.contains("黄色") -> Color(0xFFFFD60A) to Color(0xFF1C1C1E)
    title.contains("橙色") -> Color(0xFFFF9F0A) to Color(0xFF1C1C1E)
    title.contains("蓝色") -> Color(0xFF0A84FF) to Color.White
    title.contains("红色") -> Color(0xFFFF453A) to Color.White
    else -> Color(0xFFFFD60A) to Color(0xFF1C1C1E)
}

@Composable
private fun WarningPill(text: String, bg: Color, fg: Color) {
    Box(
        Modifier
            .clip(RoundedCornerShape(999.dp))
            .background(bg)
            .padding(horizontal = 14.dp, vertical = 5.dp),
    ) {
        BasicText(
            text,
            style = Type.Caption.copy(color = fg, fontSize = 12.sp, fontFamily = PingFang, fontWeight = FontWeight.W600),
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}

@Composable
private fun FocusCell(
    modifier: Modifier = Modifier,
    label: String? = null,
    content: @Composable (Boolean) -> Unit,
) {
    val bringIntoViewRequester = remember { BringIntoViewRequester() }
    val shape = RoundedCornerShape(16.dp)
    Pressable(onClick = {}, modifier = modifier, focusedScale = 1f, label = label) { state ->
        LaunchedEffect(state.focused) {
            if (state.focused) bringIntoViewRequester.bringIntoView()
        }
        val bg by animateColorAsState(
            if (state.focused) FocusFill else CardSurface,
            tween(130),
            label = "cell-bg",
        )
        Box(
            Modifier
                .fillMaxWidth()
                .bringIntoViewRequester(bringIntoViewRequester)
                .clip(shape)
                .background(bg)
                .border(1.dp, if (state.focused) Color.White.copy(alpha = 0.5f) else CardHairline, shape)
                .padding(horizontal = 16.dp, vertical = 14.dp),
        ) {
            content(state.focused)
        }
    }
}

private data class DetailCell(
    val labelRes: Int,
    val value: String,
    val iconCode: String? = null,
    val fraction: Float? = null,
)

@Composable
private fun DetailGrid(cells: List<DetailCell>, palette: WpPalette, columns: Int = 3) {
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        cells.chunked(columns).forEach { row ->
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                row.forEach { cell ->
                    FocusCell(
                        modifier = Modifier.weight(1f),
                        label = "${stringResource(cell.labelRes)}: ${cell.value}",
                    ) { focused ->
                        Column {
                            BasicText(
                                stringResource(cell.labelRes),
                                style = Type.Caption.copy(
                                    color = if (focused) Color.White.copy(alpha = 0.85f) else SecondaryLabel,
                                    fontSize = 12.sp,
                                    fontFamily = PingFang,
                                    fontWeight = FontWeight.W500,
                                ),
                            )
                            Spacer(Modifier.height(6.dp))
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                cell.iconCode?.let {
                                    Image(
                                        qwPainter(it, dark = true),
                                        null,
                                        Modifier.size(20.dp),
                                        colorFilter = if (focused) ColorFilter.tint(Color.White) else null,
                                    )
                                    Spacer(Modifier.width(6.dp))
                                }
                                BasicText(
                                    cell.value,
                                    style = Type.Title.copy(
                                        color = if (focused) Color.White else palette.text,
                                        fontSize = 22.sp,
                                        fontFamily = PingFang,
                                        fontWeight = FontWeight.W600,
                                    ),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                            cell.fraction?.let { frac ->
                                Spacer(Modifier.height(10.dp))
                                Box(
                                    Modifier
                                        .fillMaxWidth()
                                        .height(4.dp)
                                        .clip(RoundedCornerShape(2.dp))
                                        .background(if (focused) Color.White.copy(alpha = 0.35f) else Color.White.copy(alpha = 0.14f)),
                                    contentAlignment = Alignment.CenterStart,
                                ) {
                                    Box(
                                        Modifier
                                            .fillMaxWidth(frac)
                                            .fillMaxHeight()
                                            .clip(RoundedCornerShape(2.dp))
                                            .background(if (focused) Color.White else Color(0xFF409CFF)),
                                    )
                                }
                            }
                        }
                    }
                }
                repeat(columns - row.size) { Spacer(Modifier.weight(1f)) }
            }
        }
    }
}

@Composable
private fun IndexGrid(indices: List<LifeIndex>, palette: WpPalette, columns: Int = 3) {
    Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
        indices.chunked(columns).forEach { row ->
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                row.forEach { index ->
                    FocusCell(
                        modifier = Modifier.weight(1f),
                        label = "${index.name}: ${index.category}",
                    ) { focused ->
                        Column {
                            Row(
                                Modifier.fillMaxWidth(),
                                verticalAlignment = Alignment.CenterVertically,
                                horizontalArrangement = Arrangement.SpaceBetween,
                            ) {
                                BasicText(
                                    index.name,
                                    style = Type.Callout.copy(
                                        color = if (focused) Color.White else palette.text,
                                        fontSize = 14.sp,
                                        fontFamily = PingFang,
                                        fontWeight = FontWeight.W600,
                                    ),
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis,
                                    modifier = Modifier.weight(1f, fill = false),
                                )
                                Spacer(Modifier.width(8.dp))
                                Box(
                                    Modifier
                                        .clip(RoundedCornerShape(999.dp))
                                        .background(if (focused) Color.White.copy(alpha = 0.24f) else FocusFill.copy(alpha = 0.20f))
                                        .padding(horizontal = 10.dp, vertical = 3.dp),
                                ) {
                                    BasicText(
                                        index.category,
                                        style = Type.Caption.copy(
                                            color = if (focused) Color.White else Color(0xFF64B5FF),
                                            fontSize = 11.5.sp,
                                            fontFamily = PingFang,
                                            fontWeight = FontWeight.W600,
                                        ),
                                        maxLines = 1,
                                        overflow = TextOverflow.Ellipsis,
                                    )
                                }
                            }
                            if (!index.text.isNullOrBlank()) {
                                Spacer(Modifier.height(8.dp))
                                BasicText(
                                    index.text,
                                    style = Type.Caption.copy(
                                        color = if (focused) Color.White.copy(alpha = 0.9f) else SecondaryLabel,
                                        fontSize = 12.sp,
                                        lineHeight = 17.sp,
                                        fontFamily = PingFang,
                                        fontWeight = FontWeight.W400,
                                    ),
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                    }
                }
                repeat(columns - row.size) { Spacer(Modifier.weight(1f)) }
            }
        }
    }
}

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

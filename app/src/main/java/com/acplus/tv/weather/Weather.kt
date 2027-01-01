package com.acplus.tv.weather

import android.content.Context
import android.content.SharedPreferences
import com.acplus.tv.R
import com.acplus.tv.CityLookup
import com.acplus.tv.QWeatherClient
import com.acplus.tv.settings.AerialSettings
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.edit
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.SocketTimeoutException
import java.net.URL
import java.net.URLEncoder
import javax.net.ssl.SSLException
import java.time.LocalDate
import java.util.Locale
import kotlin.math.roundToInt

enum class WeatherKind {
    Clear, PartlyCloudy, LessCloudy, Cloudy, Fog, Rain, Snow, Thunder, ThunderShower,
    LightRain, ModerateRain, HeavyRain, StormRain, Shower,
    LightSnow, ModerateSnow, HeavySnow, StormSnow,
    Haze, Dust, Sand, LightWind, Wind, Typhoon, Tornado, Hail, Sleet,
}

internal fun kindNameRes(kind: WeatherKind): Int = when (kind) {
    WeatherKind.Clear -> R.string.weather_clear
    WeatherKind.PartlyCloudy -> R.string.weather_partly_cloudy
    WeatherKind.LessCloudy -> R.string.weather_less_cloudy
    WeatherKind.Cloudy -> R.string.weather_cloudy
    WeatherKind.Fog -> R.string.weather_fog
    WeatherKind.Rain -> R.string.weather_rain
    WeatherKind.Snow -> R.string.weather_snow
    WeatherKind.Thunder -> R.string.weather_thunder
    WeatherKind.ThunderShower -> R.string.weather_thunder_shower
    WeatherKind.LightRain -> R.string.weather_light_rain
    WeatherKind.ModerateRain -> R.string.weather_moderate_rain
    WeatherKind.HeavyRain -> R.string.weather_heavy_rain
    WeatherKind.StormRain -> R.string.weather_storm_rain
    WeatherKind.Shower -> R.string.weather_shower
    WeatherKind.LightSnow -> R.string.weather_light_snow
    WeatherKind.ModerateSnow -> R.string.weather_moderate_snow
    WeatherKind.HeavySnow -> R.string.weather_heavy_snow
    WeatherKind.StormSnow -> R.string.weather_storm_snow
    WeatherKind.Haze -> R.string.weather_haze
    WeatherKind.Dust -> R.string.weather_dust
    WeatherKind.Sand -> R.string.weather_sand
    WeatherKind.LightWind -> R.string.weather_light_wind
    WeatherKind.Wind -> R.string.weather_wind
    WeatherKind.Typhoon -> R.string.weather_typhoon
    WeatherKind.Tornado -> R.string.weather_tornado
    WeatherKind.Hail -> R.string.weather_hail
    WeatherKind.Sleet -> R.string.weather_sleet
}

data class WeatherNow(val celsius: Int, val kind: WeatherKind, val day: Boolean, val high: Int? = null, val low: Int? = null, val aqi: String? = null, val forecast: List<DayForecast> = emptyList(), val conditionText: String? = null)

data class DayForecast(val day: Int, val dayText: String?, val high: Int?, val low: Int?)

// Weather page data (QWeather-only, separate from the home-screen state above).
data class HourForecast(val timeMs: Long, val tempC: Int?, val code: String, val precipMm: Double?, val windMs: Double?, val feelsLike: Int? = null, val pop: Double? = null, val windDir: String? = null, val text: String? = null)

data class WeatherPageDay(val date: String?, val code: String, val text: String?, val high: Int?, val low: Int?, val sunrise: String?, val sunset: String?, val precipMm: Double?, val windMs: Double?, val windDir: String?, val uvMax: Double? = null, val moonrise: String? = null, val moonset: String? = null, val moonPhase: String? = null, val nightText: String? = null, val precipProb: Double? = null)

// One life-index entry from /v7/indices/1d (name/category/text come from
// the API in the request language, so no local strings are needed).
data class LifeIndex(val type: String, val name: String, val category: String, val text: String?)

data class WeatherPageData(val city: String, val tempC: Int, val code: String, val text: String?, val day: Boolean, val high: Int?, val low: Int?, val alertTitle: String?, val days: List<WeatherPageDay>, val hours: List<HourForecast>, val feelsLike: Int? = null, val humidity: Double? = null, val pressure: Double? = null, val visibility: Double? = null, val dewPoint: Int? = null, val cloudCover: Double? = null, val uvIndex: Double? = null, val windDir: String? = null, val windMs: Double? = null, val windGust: Double? = null, val aqiValue: String? = null, val aqiCategory: String? = null, val pm25: Double? = null, val pm10: Double? = null, val o3: Double? = null, val no2: Double? = null, val so2: Double? = null, val co: Double? = null, val primaryPollutant: String? = null, val indices: List<LifeIndex> = emptyList())

object Weather {
    private const val TAG = "AerialWeather"
    private const val PREFS = "weather"
    private const val REFRESH_MS = 10 * 60 * 1000L
    private const val RETRY_MS = 3 * 60 * 1000L
    private const val RELOCATE_MS = 24 * 60 * 60 * 1000L
    private const val STALE_MS = 10 * 60 * 1000L
    private const val NONE = Int.MIN_VALUE

    var now by mutableStateOf<WeatherNow?>(null); private set

    var place by mutableStateOf<String?>(null); private set

    var alertTitle by mutableStateOf<String?>(null); private set

    var chosen by mutableStateOf(false); private set

    var pageData by mutableStateOf<WeatherPageData?>(null); private set

    // True once the first page load has delivered data, and stays true
    // afterwards (user 2026-12-06 narrow recomposition): HomeScreen reads
    // only this flag, never pageData itself, so a refresh that only
    // replaces the data object does not recompose HomeScreen — only
    // WeatherShelf, which reads pageData, re-runs. Never reset to false:
    // pageData is only ever assigned a non-null value, never cleared.
    var hasPageData by mutableStateOf(false); private set

    var pageLoading by mutableStateOf(false); private set

    var pageKeyMissing by mutableStateOf(false); private set

    // True when the last page refresh failed and there is no data to show.
    var pageError by mutableStateOf(false); private set

    private lateinit var prefs: SharedPreferences
    private lateinit var app: Context
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var started = false
    private var lastAttempt = 0L
    private var job: Job? = null

    /** Called when the TV's clock is adjusted from the network after boot (#2153). */
    fun clockSet() {
        if (!started) return
        if (now == null || System.currentTimeMillis() - prefs.getLong("fetched_at", 0) >= STALE_MS) {
            refreshIfStale()
        }
    }

    fun init(context: Context) {
        if (started) return
        started = true
        app = context.applicationContext
        prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        launcherPrefs = app.getSharedPreferences(LAUNCHER_PREFS, Context.MODE_PRIVATE)
        weatherSource = launcherPrefs.getString("weather_source", "openmeteo") ?: "openmeteo"
        place = prefs.getString("place", null)
        chosen = prefs.getBoolean("chosen", false)
        if (System.currentTimeMillis() - prefs.getLong("fetched_at", 0) < STALE_MS) {
            val kind = runCatching { WeatherKind.valueOf(prefs.getString("kind", null) ?: "") }.getOrNull()
            if (kind != null) {
                val forecastValid = prefs.getString("forecast_date", null) == LocalDate.now().toString()
                now = WeatherNow(
                    prefs.getInt("celsius", 0), kind, prefs.getBoolean("day", true),
                    high = prefs.getInt("high", NONE).takeIf { it != NONE },
                    low = prefs.getInt("low", NONE).takeIf { it != NONE },
                    aqi = prefs.getString("aqi", null).takeIf { isKeyedSource() },
                    forecast = if (isKeyedSource() && forecastValid) (1..3).mapNotNull { i ->
                        val dayText = prefs.getString("forecast_${i}_text", null)
                        val high = prefs.getInt("forecast_${i}_high", NONE).takeIf { it != NONE }
                        val low = prefs.getInt("forecast_${i}_low", NONE).takeIf { it != NONE }
                        if (dayText == null && high == null && low == null) null
                        else DayForecast(day = i, dayText = dayText, high = high, low = low)
                    } else emptyList(),
                    conditionText = prefs.getString("condition_text", null).takeIf { isKeyedSource() },
                )
                if (isKeyedSource()) alertTitle = prefs.getString("alert_title", null)
                lastAttempt = prefs.getLong("fetched_at", 0)
            }
        }
    }

    private var failed = false

    fun diagnostics(): String {
        if (!started) return "not started in this process"
        fun ago(at: Long) = if (at == 0L) "never" else "${(System.currentTimeMillis() - at) / 60_000} min ago"
        return "shown=${now != null} chosen=$chosen located=${!prefs.getFloat("lat", Float.NaN).isNaN()}; " +
            "read ${ago(prefs.getLong("fetched_at", 0))}; attempt ${ago(lastAttempt)}, result=${if (lastAttempt == 0L) "none" else if (failed) "failed" else "success"}, " +
            "inFlight=${job?.isActive == true}"
    }

    private const val LAUNCHER_PREFS = "launcher_settings"
    private lateinit var launcherPrefs: SharedPreferences
    var weatherSource by mutableStateOf("openmeteo"); private set
    private fun isKeyedSource() = weatherSource == "qweather"

    fun refreshOnResume() {
        if (!started) return
        val since = System.currentTimeMillis() - lastAttempt
        if (since < REFRESH_MS && !(failed && since >= RETRY_MS)) return
        refresh()
    }

    fun refreshClockTick() {
        if (!started) return
        // Throttle like refreshOnResume (user 2026-12-05 perf fix,
        // cause 3): the 10-minute tick fires on the :00/:10/:20...
        // boundaries, but never fetch when the last attempt is under
        // 10 minutes old — unless the last attempt failed, in which
        // case retry after RETRY_MS, same rule as refreshIfStale.
        val since = System.currentTimeMillis() - lastAttempt
        if (since < REFRESH_MS && !(failed && since >= RETRY_MS)) return
        refresh()
    }

    fun setSource(source: String) {
        val src = when (source) {
            "qweather" -> "qweather"
            else -> "openmeteo"
        }
        launcherPrefs.edit { putString("weather_source", src) }
        weatherSource = src
        lastAttempt = 0L
        refresh()
    }

    fun setQWeatherKey(key: String) {
        val k = key.trim()
        launcherPrefs.edit { if (k.isEmpty()) remove("weather_qweather_key") else putString("weather_qweather_key", k) }
        lastAttempt = 0L
        refresh()
    }

    fun setQWeatherHost(host: String) {
        val h = host.trim().lowercase().removePrefix("https://").removePrefix("http://").substringBefore("/").trim()
        launcherPrefs.edit { if (h.isEmpty()) remove("weather_qweather_host") else putString("weather_qweather_host", h) }
        lastAttempt = 0L
        refresh()
    }

    fun qweatherKeySet(): Boolean = ::launcherPrefs.isInitialized && launcherPrefs.getString("weather_qweather_key", "").orEmpty().isNotBlank()

    fun qweatherKeyMasked(): String {
        val k = if (::launcherPrefs.isInitialized) launcherPrefs.getString("weather_qweather_key", "").orEmpty() else ""
        return if (k.isEmpty()) "" else if (k.length <= 4) "••••" else "••••" + k.takeLast(4)
    }

    fun qweatherHost(): String = if (::launcherPrefs.isInitialized) launcherPrefs.getString("weather_qweather_host", "").orEmpty() else ""

    fun qweatherHostSet(): Boolean = qweatherHost().isNotBlank()

    private fun chosenCity(): String = if (::launcherPrefs.isInitialized) launcherPrefs.getString("weather_city", "").orEmpty() else ""

    private fun kindFromSkycon(skycon: String): WeatherKind = when (skycon) {
        "LIGHT_RAIN" -> WeatherKind.LightRain
        "MODERATE_RAIN" -> WeatherKind.ModerateRain
        "HEAVY_RAIN" -> WeatherKind.HeavyRain
        "STORM_RAIN" -> WeatherKind.StormRain
        "LIGHT_SNOW" -> WeatherKind.LightSnow
        "MODERATE_SNOW" -> WeatherKind.ModerateSnow
        "HEAVY_SNOW" -> WeatherKind.HeavySnow
        "STORM_SNOW" -> WeatherKind.StormSnow
        "LIGHT_HAZE", "MODERATE_HAZE", "HEAVY_HAZE" -> WeatherKind.Haze
        "DUST" -> WeatherKind.Dust
        "SAND" -> WeatherKind.Sand
        "WIND" -> WeatherKind.Wind
        "LIGHT_WIND" -> WeatherKind.LightWind
        "TYPHOON" -> WeatherKind.Typhoon
        "TORNADO" -> WeatherKind.Tornado
        "HAIL" -> WeatherKind.Hail
        "SLEET" -> WeatherKind.Sleet
        "SHOWER" -> WeatherKind.Shower
        "THUNDER_SHOWER" -> WeatherKind.ThunderShower
        "FOG" -> WeatherKind.Fog
        "CLOUDY" -> WeatherKind.Cloudy
        else -> when {
            skycon.startsWith("CLEAR") -> WeatherKind.Clear
            skycon.startsWith("LESS_CLOUDY") -> WeatherKind.LessCloudy
            skycon.startsWith("PARTLY_CLOUDY") -> WeatherKind.PartlyCloudy
            else -> WeatherKind.Cloudy
        }
    }

    // Single QWeather fetch path for the home screen and the weather page
    // (user decision 2026-12-03): one load, one throttle, one in-flight
    // guard. The same Result feeds both states, so home and page can never
    // disagree, and opening the page no longer fetches fresh every time.
    private var lastPageAttempt = 0L
    private var qweatherInFlight = false

    private fun qweatherRefresh() {
        lastAttempt = System.currentTimeMillis()
        lastPageAttempt = lastAttempt
        loadQWeatherShared()
    }

    // The only QWeatherClient.load call on the refresh path. Returns false
    // when a load is already in flight (the in-flight load delivers to
    // both states). The home state is only updated when QWeather is the
    // home source; the page always uses QWeather by decision.
    private fun loadQWeatherShared(): Boolean {
        if (qweatherInFlight) return false
        qweatherInFlight = true
        QWeatherClient.load(app) { result ->
            if (result == null) {
                qweatherInFlight = false
                failed = true
                pageLoading = false
                pageError = true
                return@load
            }
            // Capture the source on the main thread: the callback runs on
            // MAIN (see QWeatherClient.load), the build below does not.
            val isQWeather = weatherSource == "qweather"
            // Build off the main thread (user 2026-12-06 perf fix, cause
            // 3): constructing the whole WeatherPageData (7 days + 24
            // hours + 16 life indices) and the home WeatherNow used to
            // run on the main thread. Only the assignments below stay on
            // the main thread; the built values are identical.
            scope.launch(Dispatchers.Default) {
                val builtPage = buildPageData(result)
                val builtHome = if (isQWeather) buildHomeWeather(result) else null
                withContext(Dispatchers.Main) {
                    qweatherInFlight = false
                    if (builtHome != null) {
                        failed = false
                        // No-op refresh skip (user 2026-12-06 narrow
                        // recomposition): only assign a value that
                        // actually changed, so an unchanged refresh
                        // notifies no reader at all. lastAttempt is a
                        // plain var, not state, and is set below for
                        // both paths.
                        if (builtHome.now != now) now = builtHome.now
                        if (builtHome.alertTitle != alertTitle) alertTitle = builtHome.alertTitle
                        if (builtHome.place != place) place = builtHome.place
                        if (builtHome.chosen != chosen) chosen = builtHome.chosen
                    }
                    // A page load also counts as a home attempt: the
                    // shared fetch just ran, so the next 10-minute tick
                    // must not fire a redundant Open-Meteo fetch when
                    // the home source is Open-Meteo.
                    lastAttempt = System.currentTimeMillis()
                    // Same skip for the page data: WeatherPageData is a
                    // data class, so equality is by value. An unchanged
                    // refresh leaves pageData untouched and no reader
                    // recomposes; a changed one replaces it as before.
                    if (builtPage != pageData) {
                        pageData = builtPage
                    }
                    hasPageData = true
                    pageLoading = false
                    pageKeyMissing = false
                    pageError = false
                }
            }
        }
        return true
    }

    // Pure builder: no state is written here, so it can run on a background
    // thread (see loadQWeatherShared). Body unchanged from applyPageResult.
    private fun buildPageData(result: QWeatherClient.Result): WeatherPageData {
        return WeatherPageData(
            city = result.city,
            tempC = result.temperatureC.roundToInt(),
            code = result.nowCode,
            text = result.nowText.takeIf { it.isNotEmpty() },
            day = result.day,
            high = result.highC,
            low = result.lowC,
            alertTitle = result.alertTitle,
            days = (0..6).map { i ->
                WeatherPageDay(
                    date = result.dailyDate.getOrNull(i)?.takeIf { it.isNotBlank() },
                    code = result.dailyCode.getOrNull(i).orEmpty(),
                    text = result.dailyTextDay.getOrNull(i)?.takeIf { it.isNotBlank() },
                    high = result.dailyMaxC.getOrNull(i)?.takeIf { it != Int.MIN_VALUE },
                    low = result.dailyMinC.getOrNull(i)?.takeIf { it != Int.MIN_VALUE },
                    sunrise = result.sunrise.getOrNull(i)?.takeIf { it.isNotBlank() },
                    sunset = result.sunset.getOrNull(i)?.takeIf { it.isNotBlank() },
                    precipMm = result.dailyPrecipMm.getOrNull(i)?.takeIf { !it.isNaN() },
                    windMs = result.dailyWindMs.getOrNull(i)?.takeIf { !it.isNaN() },
                    windDir = result.dailyWindDir.getOrNull(i)?.takeIf { it.isNotBlank() },
                    uvMax = result.dailyUvMax.getOrNull(i)?.takeIf { !it.isNaN() },
                    moonrise = result.dailyMoonrise.getOrNull(i)?.takeIf { it.isNotBlank() },
                    moonset = result.dailyMoonset.getOrNull(i)?.takeIf { it.isNotBlank() },
                    moonPhase = result.dailyMoonPhase.getOrNull(i)?.takeIf { it.isNotBlank() },
                    nightText = result.dailyNightText.getOrNull(i)?.takeIf { it.isNotBlank() },
                    precipProb = result.dailyPrecipProb.getOrNull(i)?.takeIf { !it.isNaN() },
                )
            },
            hours = result.hourlyTimeMs.indices.mapNotNull { i ->
                val timeMs = result.hourlyTimeMs[i]
                if (timeMs < 0) null
                else HourForecast(
                    timeMs = timeMs,
                    tempC = result.hourlyTempC.getOrNull(i)?.takeIf { it != Int.MIN_VALUE },
                    code = result.hourlyCode.getOrNull(i).orEmpty(),
                    precipMm = result.hourlyPrecipMm.getOrNull(i)?.takeIf { !it.isNaN() },
                    windMs = result.hourlyWindMs.getOrNull(i)?.takeIf { !it.isNaN() },
                    feelsLike = result.hourlyFeelsLikeC.getOrNull(i)?.takeIf { it != Int.MIN_VALUE },
                    pop = result.hourlyPop.getOrNull(i)?.takeIf { !it.isNaN() },
                    windDir = result.hourlyWindDir.getOrNull(i)?.takeIf { it.isNotBlank() },
                    text = result.hourlyText.getOrNull(i)?.takeIf { it.isNotBlank() },
                )
            },
            feelsLike = result.feelsLikeC.takeIf { !it.isNaN() }?.roundToInt(),
            humidity = result.humidity.takeIf { !it.isNaN() },
            pressure = result.pressureHpa.takeIf { !it.isNaN() },
            visibility = result.visibilityKm.takeIf { !it.isNaN() },
            dewPoint = result.dewPointC.takeIf { !it.isNaN() }?.roundToInt(),
            cloudCover = result.cloudCover.takeIf { !it.isNaN() },
            uvIndex = result.uvIndexNow.takeIf { !it.isNaN() },
            windDir = result.windDirNow.takeIf { it.isNotEmpty() },
            windMs = result.windMsNow.takeIf { !it.isNaN() },
            windGust = result.windGustMs.takeIf { !it.isNaN() },
            aqiValue = result.aqiValue.takeIf { it.isNotEmpty() },
            aqiCategory = result.aqiCategory.takeIf { it.isNotEmpty() },
            pm25 = result.pm25.takeIf { !it.isNaN() },
            pm10 = result.pm10.takeIf { !it.isNaN() },
            o3 = result.o3.takeIf { !it.isNaN() },
            no2 = result.no2.takeIf { !it.isNaN() },
            so2 = result.so2.takeIf { !it.isNaN() },
            co = result.co.takeIf { !it.isNaN() },
            primaryPollutant = result.primaryPollutant.takeIf { it.isNotEmpty() },
            indices = result.indexNames.indices.mapNotNull { i ->
                val name = result.indexNames[i]
                val category = result.indexCategories.getOrNull(i).orEmpty()
                if (name.isBlank() || category.isBlank()) null else LifeIndex(
                    type = result.indexTypes.getOrNull(i).orEmpty(),
                    name = name,
                    category = category,
                    text = result.indexTexts.getOrNull(i)?.takeIf { it.isNotEmpty() },
                )
            },
        )
    }

    private fun forecastDays(result: QWeatherClient.Result): List<DayForecast> {
        return (1..3).mapNotNull { i ->
            val dayText = result.dailyTextDay.getOrNull(i)?.takeIf { it.isNotBlank() }
                ?: result.dailySkyconDay.getOrNull(i)?.takeIf { it.isNotEmpty() }?.let { app.getString(kindNameRes(kindFromSkycon(it))) }
            val high = result.dailyMaxC.getOrNull(i)?.takeIf { it != Int.MIN_VALUE }
            val low = result.dailyMinC.getOrNull(i)?.takeIf { it != Int.MIN_VALUE }
            if (dayText == null && high == null && low == null) null
            else DayForecast(day = i, dayText = dayText, high = high, low = low)
        }
    }

    // Built home-screen weather state, without the state writes (user
    // 2026-12-06 perf fix): the values are built on a background thread
    // and only assigned on the main thread, in loadQWeatherShared.
    private class BuiltHomeWeather(
        val now: WeatherNow,
        val alertTitle: String?,
        val place: String?,
        val chosen: Boolean,
    )

    // Pure builder: no state is written here, so it can run on a background
    // thread (see loadQWeatherShared). The prefs cache write is thread-safe
    // (edit {} applies asynchronously) and stays with the build, so the
    // main thread only does the assignments. Values unchanged from
    // applyQWeatherResult.
    private fun buildHomeWeather(result: QWeatherClient.Result): BuiltHomeWeather {
        val kind = kindFromSkycon(result.skycon)
        val forecast = forecastDays(result)
        val builtNow = WeatherNow(
            celsius = result.temperatureC.roundToInt(),
            kind = kind,
            day = result.day,
            high = result.highC,
            low = result.lowC,
            forecast = forecast,
            aqi = result.aqi,
            conditionText = result.nowText.takeIf { it.isNotEmpty() },
        )
        prefs.edit {
            putLong("fetched_at", System.currentTimeMillis())
            putString("forecast_date", LocalDate.now().toString())
            putInt("celsius", result.temperatureC.roundToInt())
            putString("kind", kind.name)
            putBoolean("day", result.day)
            putInt("high", result.highC ?: NONE)
            putInt("low", result.lowC ?: NONE)
            (1..3).forEach { i ->
                val row = forecast.firstOrNull { it.day == i }
                if (row == null) {
                    remove("forecast_${i}_text")
                    remove("forecast_${i}_high")
                    remove("forecast_${i}_low")
                } else {
                    if (row.dayText.isNullOrEmpty()) remove("forecast_${i}_text") else putString("forecast_${i}_text", row.dayText)
                    putInt("forecast_${i}_high", row.high ?: NONE)
                    putInt("forecast_${i}_low", row.low ?: NONE)
                }
            }
            putString("place", result.city)
            if (result.aqi.isNullOrEmpty()) remove("aqi") else putString("aqi", result.aqi)
            if (result.nowText.isEmpty()) remove("condition_text") else putString("condition_text", result.nowText)
            if (result.alertTitle.isNullOrEmpty()) remove("alert_title") else putString("alert_title", result.alertTitle)
        }
        return BuiltHomeWeather(
            now = builtNow,
            alertTitle = result.alertTitle,
            place = result.city,
            chosen = chosenCity().isNotEmpty() || prefs.getBoolean("chosen", false),
        )
    }

    // Weather page: QWeather-only data. The page and the home screen share
    // one fetch path (loadQWeatherShared): the page always uses QWeather
    // by decision, even when the home source is Open-Meteo — in that case
    // the shared load feeds the page only, and the home state is untouched.

    // The page shares the home weather's refresh rhythm (10-minute window,
    // same as REFRESH_MS): opening it shows the cached pageData at once
    // and only loads when the shared window has passed. With a QWeather
    // home source the two refreshes count as each other (qweatherRefresh
    // moves both lastAttempt and lastPageAttempt); with an Open-Meteo home
    // source only the page→home direction counts — a page load moves
    // lastAttempt (see loadQWeatherShared), while a home refresh never
    // moves lastPageAttempt. An empty cache always loads; retry and city
    // changes force a load.
    fun refreshPage(force: Boolean = false) {
        if (!started) return
        if (!qweatherKeySet() || !qweatherHostSet()) {
            pageKeyMissing = true
            pageLoading = false
            pageError = false
            return
        }
        if (!force && pageData != null && System.currentTimeMillis() - lastPageAttempt < REFRESH_MS) return
        pageLoading = true
        pageError = false
        lastPageAttempt = System.currentTimeMillis()
        if (!loadQWeatherShared()) pageLoading = false
    }

    fun currentCityName(): String = place ?: ""

    fun refreshIfStale(networkCameUp: Boolean = false) {
        if (!started) return
        val since = System.currentTimeMillis() - lastAttempt
        if (since >= REFRESH_MS || (failed && (networkCameUp || since >= RETRY_MS))) refresh()
    }

    private fun refresh() {
        job?.cancel()
        if (!AerialSettings.showWeather) return
        if (weatherSource == "qweather") { qweatherRefresh(); return }
        lastAttempt = System.currentTimeMillis()
        job = scope.launch {
            val reading = withContext(Dispatchers.IO) {
                runCatching { fetch() }.onFailure { Log.w(TAG, "weather unavailable", it) }.getOrNull()
            }
            prefs.getString("place", null)?.let { place = it }
            failed = reading == null
            if (reading != null) {
                Log.i(TAG, "weather read")
                now = reading
                alertTitle = null
                prefs.edit {
                    putLong("fetched_at", System.currentTimeMillis())
                    putInt("celsius", reading.celsius)
                    putString("kind", reading.kind.name)
                    putBoolean("day", reading.day)
                    putInt("high", reading.high ?: NONE)
                    putInt("low", reading.low ?: NONE)
                }
            }
        }
    }

    private fun fetch(): WeatherNow {
        var lat = prefs.getFloat("lat", Float.NaN)
        var lon = prefs.getFloat("lon", Float.NaN)
        val guessedLongAgo = System.currentTimeMillis() - prefs.getLong("located_at", 0) > RELOCATE_MS
        if (prefs.getBoolean("chosen", false) && !lat.isNaN() && !prefs.getBoolean("checked_against_cities", false)) {
            correctChosenPlace(lat, lon)?.let { lat = it.lat.toFloat(); lon = it.lon.toFloat() }
        }
        if (!prefs.getBoolean("chosen", false) && (lat.isNaN() || guessedLongAgo)) {
            val guess = locate()
            if (guess != null) {
                lat = guess.lat
                lon = guess.lon
                val city = guess.city
                val zh = city?.takeIf { guess.cn && Locale.getDefault().language == "zh" }
                    ?.let {
                        (Cities.near(app, it, lat.toDouble(), lon.toDouble(), km = 80.0, ascii = true)
                            ?: Cities.mainNear(app, lat.toDouble(), lon.toDouble(), km = 20.0))?.name
                    }
                prefs.edit {
                    putFloat("lat", lat); putFloat("lon", lon)
                    putString("place", zh ?: city)
                    putLong("located_at", System.currentTimeMillis())
                }
            }
        }
        if (lat.isNaN() || lon.isNaN()) throw IOException("no coordinates available")
        val json = JSONObject(get("https://api.open-meteo.com/v1/forecast?latitude=$lat&longitude=$lon&current=temperature_2m,weather_code,is_day&daily=temperature_2m_max,temperature_2m_min&forecast_days=1&timezone=auto"))
        val current = json.getJSONObject("current")
        val daily = json.optJSONObject("daily")
        fun today(key: String) = daily?.optJSONArray(key)?.optDouble(0)?.takeIf { !it.isNaN() }?.roundToInt()
        return WeatherNow(
            celsius = current.getDouble("temperature_2m").roundToInt(),
            kind = kindOf(current.getInt("weather_code")),
            day = current.optInt("is_day", 1) == 1,
            high = today("temperature_2m_max"),
            low = today("temperature_2m_min"),
        )
    }

    private class Guess(val lat: Float, val lon: Float, val city: String?, val cn: Boolean)

    /** Same IP location as the QWeather side: ip138, then ip.cn, matched against the city table. */
    private fun locate(): Guess? {
        val entry = CityLookup.ipLocatedCity(app) ?: return null
        val lat = entry[2].toFloatOrNull() ?: return null
        val lon = entry[3].toFloatOrNull() ?: return null
        return Guess(lat, lon, entry[1].ifBlank { null }, true)
    }

    private fun correctChosenPlace(lat: Float, lon: Float): Cities.City? {
        val name = prefs.getString("place", null)
        val city = name?.let { runCatching { Cities.find(app, it) }.getOrNull() }
            ?.takeIf { Cities.near(app, it.name, lat.toDouble(), lon.toDouble(), km = 30.0) == null }
        prefs.edit {
            putBoolean("checked_against_cities", true)
            if (city != null) {
                Log.i(TAG, "chosen place $name moved to the city of that name")
                putFloat("lat", city.lat.toFloat()); putFloat("lon", city.lon.toFloat())
            }
        }
        return city
    }

    suspend fun choose(name: String): Boolean {
        val hit = withContext(Dispatchers.IO) {
            runCatching { Cities.find(app, name) }.onFailure { Log.w(TAG, "could not read the city list", it) }.getOrNull()
                ?.let { Triple(it.lat, it.lon, it.name) }
                ?: runCatching {
                    val q = URLEncoder.encode(name.trim(), "UTF-8")
                    val results = JSONObject(get("https://geocoding-api.open-meteo.com/v1/search?name=$q&count=10&language=zh&format=json"))
                        .optJSONArray("results")
                    val all = (0 until (results?.length() ?: 0)).map { results!!.getJSONObject(it) }
                    fun seat(it: JSONObject) = it.optString("feature_code").let { c -> c.startsWith("PPLA") || c == "PPLC" }
                    val best = all.maxWithOrNull(compareBy<JSONObject>({ it.optLong("population") }, { seat(it) }, { -all.indexOf(it) }))
                    best?.let { Triple(it.getDouble("latitude"), it.getDouble("longitude"), it.optString("name").ifBlank { name.trim() }) }
                }.onFailure { Log.w(TAG, "could not look up $name", it) }.getOrNull()
        } ?: return false
        prefs.edit {
            putFloat("lat", hit.first.toFloat())
            putFloat("lon", hit.second.toFloat())
            putString("place", hit.third)
            putBoolean("chosen", true)
            putBoolean("checked_against_cities", true)
        }
        if (::launcherPrefs.isInitialized && CityLookup.isKnownCity(app, hit.third)) {
            launcherPrefs.edit { putString("weather_city", hit.third) }
        } else if (::launcherPrefs.isInitialized) {
            launcherPrefs.edit { remove("weather_city") }
        }
        chosen = true
        place = prefs.getString("place", null)
        refresh()
        return true
    }

    fun useNetworkLocation() {
        prefs.edit { putBoolean("chosen", false); remove("lat"); remove("lon"); remove("located_at"); remove("place") }
        if (::launcherPrefs.isInitialized) launcherPrefs.edit { remove("weather_city") }
        chosen = false
        place = null
        refresh()
    }

    /** WMO weather interpretation codes, as Open-Meteo reports them. */
    private fun kindOf(code: Int): WeatherKind = when (code) {
        0 -> WeatherKind.Clear
        1, 2 -> WeatherKind.PartlyCloudy
        3 -> WeatherKind.Cloudy
        45, 48 -> WeatherKind.Fog
        in 71..77, 85, 86 -> WeatherKind.Snow
        in 95..99 -> WeatherKind.Thunder
        else -> WeatherKind.Rain // drizzle, rain and showers: 51..67, 80..82
    }

    /**
     * Android before 7.1 does not trust the Let's Encrypt root these hosts use; they answer the
     * same over plain HTTP (allowed for them in network_security_config.xml). A handshake that
     * never answers goes the same way: MiTV-MFTR0 on 1.98 timed out in the TLS handshake to
     * open-meteo for hours, while a PC on the same network read it in a second (issue #1576, also
     * #1555 #1487 #1538).
     */
    private fun get(url: String): String = try {
        read(url)
    } catch (e: IOException) {
        if (e !is SSLException && e !is SocketTimeoutException) throw e
        read(url.replaceFirst("https://", "http://"))
    }

    private fun read(url: String): String {
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 8_000
        c.readTimeout = 10_000
        return try {
            val code = c.responseCode
            if (code !in 200..299) throw HttpStatus(code)
            c.inputStream.use { input ->
                val out = java.io.ByteArrayOutputStream()
                val buf = ByteArray(8 * 1024)
                var total = 0
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    total += n
                    if (total > MAX_WEATHER_BYTES) error("weather response too large")
                    out.write(buf, 0, n)
                }
                out.toByteArray().decodeToString()
            }
        } finally {
            c.disconnect()
        }
    }

    private const val MAX_WEATHER_BYTES = 1024 * 1024

    private class HttpStatus(code: Int) : java.io.IOException("HTTP $code")
}

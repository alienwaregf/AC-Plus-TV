package com.gathin.tvhome.weather

import android.content.Context
import android.content.SharedPreferences
import com.gathin.tvhome.R
import com.gathin.tvhome.CityLookup
import com.gathin.tvhome.QWeatherClient
import com.gathin.tvhome.settings.AerialSettings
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

    private lateinit var prefs: SharedPreferences
    private lateinit var app: Context
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var started = false
    private var lastAttempt = 0L
    private var job: Job? = null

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
        if (System.currentTimeMillis() - lastAttempt < REFRESH_MS) return
        refresh()
    }

    fun refreshClockTick() {
        if (!started) return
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

    private fun qweatherRefresh() {
        lastAttempt = System.currentTimeMillis()
        QWeatherClient.load(app) { result ->
            if (weatherSource != "qweather") return@load
            if (result == null) {
                failed = true
                return@load
            }
            applyQWeatherResult(result)
        }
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

    private fun applyQWeatherResult(result: QWeatherClient.Result) {
        failed = false
        val kind = kindFromSkycon(result.skycon)
        val forecast = forecastDays(result)
        now = WeatherNow(
            celsius = result.temperatureC.roundToInt(),
            kind = kind,
            day = result.day,
            high = result.highC,
            low = result.lowC,
            forecast = forecast,
            aqi = result.aqi,
            conditionText = result.nowText.takeIf { it.isNotEmpty() },
        )
        alertTitle = result.alertTitle
        place = result.city
        chosen = chosenCity().isNotEmpty() || prefs.getBoolean("chosen", false)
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
    }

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
            c.inputStream.use { it.readBytes().decodeToString() }
        } finally {
            c.disconnect()
        }
    }

    private class HttpStatus(code: Int) : java.io.IOException("HTTP $code")
}

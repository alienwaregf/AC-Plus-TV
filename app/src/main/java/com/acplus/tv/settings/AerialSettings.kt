package com.acplus.tv.settings

import android.content.Context
import android.content.SharedPreferences
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.edit
import android.os.SystemClock
import android.provider.Settings
import com.acplus.tv.guard.GuardSetup
import com.acplus.tv.system.DeviceClass
import com.acplus.tv.wallpaper.AerialQuality
import java.security.MessageDigest
import java.util.Locale

enum class RegionMode(val key: String) {
    Global("global"), China("china");

    companion object {
        fun of(key: String?) = entries.firstOrNull { it.key == key } ?: China
    }
}

enum class FocusStyle(val key: String) {
    Standard("standard"), HighContrast("high_contrast");

    companion object {
        fun of(key: String?) = entries.firstOrNull { it.key == key } ?: HighContrast
    }
}

enum class UiSounds(val key: String) {
    Tv("tv"), AcPlus("acplus"), Off("off");

    companion object {
        fun of(key: String?) = entries.firstOrNull { it.key == key }
    }
}

/**
 * How much of the interface's light and motion to draw. Full is the glass panels, a focused tile's
 * sheen, parallax and shadow, and the panel's highest refresh rate. Lite draws the panels in plain
 * dark glass (no offscreen layer per frame), a focused tile without sheen, parallax or shadow,
 * skips the photo screensaver's continuous Ken Burns motion, and stays at 60 Hz: for TVs whose GPU
 * cannot keep up (issues #232, #354). Auto is Lite on a low-end TV (DeviceClass) and Full elsewhere.
 */
enum class Effects(val key: String) {
    Auto("auto"), Full("full"), Lite("lite");

    companion object {
        fun of(key: String?) = entries.firstOrNull { it.key == key } ?: Auto
    }
}

enum class ClockHours(val key: String) {
    System("system"), Twelve("12"), TwentyFour("24");

    companion object {
        fun of(key: String?) = entries.firstOrNull { it.key == key } ?: System
    }
}

enum class TmdbLanguage(
    val tmdbTag: String,
    val captionLang: String,
) {
    ZhHans("zh-CN", "zh-Hans"),
    ZhHant("zh-TW", "zh-Hant"),
    En("en-US", "en"),
    Ja("ja-JP", "ja"),
    Ko("ko-KR", "ko"),
    Ar("ar-SA", "ar");

    companion object {
        fun fromSystem(locale: Locale = Locale.getDefault()): TmdbLanguage = when (locale.language.lowercase(Locale.ROOT)) {
            "zh" -> {
                val script = locale.script
                val country = locale.country.uppercase(Locale.ROOT)
                if (script.equals("Hant", ignoreCase = true) || country in setOf("TW", "HK", "MO")) ZhHant else ZhHans
            }
            "ja" -> Ja
            "ko" -> Ko
            "ar" -> Ar
            else -> En
        }
    }
}

object AerialSettings {
    private const val PREFS = "settings"
    @Volatile
    private var started = false
    private lateinit var app: Context

    private var chosenFocusStyle by mutableStateOf(FocusStyle.HighContrast)

    val focusStyle: FocusStyle get() = chosenFocusStyle

    var regionMode by mutableStateOf(RegionMode.China); private set

    val isChinaMode: Boolean get() = regionMode == RegionMode.China

    var tmdbApiProxy by mutableStateOf(""); private set

    var tmdbImageProxy by mutableStateOf(""); private set


    var pinnedSources by mutableStateOf<Set<String>>(emptySet()); private set

    var bootSource by mutableStateOf<String?>(null); private set

    var cecSwitch by mutableStateOf(false); private set

    var sourceSound by mutableStateOf(false); private set

    var wallpaperSound by mutableStateOf(false); private set

    var bootApp by mutableStateOf<String?>(null); private set

    const val oneRowHome: Boolean = true

    var homeLocked by mutableStateOf(false); private set

    private var chosenColumns by mutableIntStateOf(DEFAULT_HOME_COLUMNS)

    val homeColumns: Int get() = chosenColumns

    var previewApps by mutableIntStateOf(0)

    var peekNextRow by mutableStateOf(true); private set

    var uiSounds by mutableStateOf(UiSounds.Tv); private set

    var homePlate by mutableStateOf(true); private set

    var clockRight by mutableStateOf(false); private set

    var largeClock by mutableStateOf(false); private set

    var clockHours by mutableStateOf(ClockHours.System); private set

    var wallpaperAlwaysMoves by mutableStateOf(false); private set

    var showWeather by mutableStateOf(true); private set

    var screensaverClock by mutableStateOf(true); private set

    var trailerCaptions by mutableStateOf(true); private set

    private var chosenAllNames by mutableStateOf(false)

    val showAllNames: Boolean get() = chosenAllNames

    var backStartsScreensaver by mutableStateOf(true); private set

    var pinSet by mutableStateOf(false); private set

    var pinArrows by mutableStateOf(false); private set
    private var pinHash: String? = null
    private var unlockedUntil = 0L
    private const val UNLOCK_MS = 10 * 60 * 1000L

    var screensaverMinutes by mutableStateOf(DEFAULT_SCREENSAVER_MINUTES); private set

    const val NEVER = 0

    val screensaverChoices = listOf(2, 5, 10, 20, NEVER)

    var aerialQuality by mutableStateOf(AerialQuality.Auto); private set

    val tmdbLanguage: TmdbLanguage get() = TmdbLanguage.fromSystem()

    var effects by mutableStateOf(Effects.Auto); private set

    var lowEnd = false; private set

    val lite: Boolean get() = effects == Effects.Lite || (effects == Effects.Auto && lowEnd)
    private const val DEFAULT_SCREENSAVER_MINUTES = 5

    val HOME_COLUMNS = 4..6
    private const val DEFAULT_HOME_COLUMNS = 5

    @Synchronized
    fun init(context: Context) {
        if (started) return
        app = context.applicationContext
        val prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
        val str: (String) -> String? = { key -> runCatching { prefs.getString(key, null) }.getOrNull() }
        val bool: (String, Boolean) -> Boolean = { key, def -> runCatching { prefs.getBoolean(key, def) }.getOrDefault(def) }
        val int: (String, Int) -> Int = { key, def -> runCatching { prefs.getInt(key, def) }.getOrDefault(def) }
        val strSet: (String) -> Set<String>? = { key -> runCatching { prefs.getStringSet(key, null)?.toSet() }.getOrNull() }
        chosenFocusStyle = FocusStyle.of(str("focus_style"))
        regionMode = RegionMode.of(str("region_mode"))
        tmdbApiProxy = normalizeProxy(str("tmdb_api_proxy").orEmpty(), "/3")
        tmdbImageProxy = normalizeProxy(str("tmdb_image_proxy").orEmpty(), "/t/p")
        pinnedSources = strSet("pinned_sources") ?: emptySet()
        bootSource = str("boot_source")
        cecSwitch = bool("cec_switch", false)
        sourceSound = bool("source_sound", false)
        wallpaperSound = bool("wallpaper_sound", false)
        bootApp = str("boot_app")
        pinHash = str("pin_hash")
        pinSet = pinHash != null
        pinArrows = bool("pin_arrows", false)
        homeLocked = bool("home_locked", false)
        peekNextRow = bool("peek_next_row", true)
        chosenColumns = int("home_columns", DEFAULT_HOME_COLUMNS).takeIf { it in HOME_COLUMNS } ?: DEFAULT_HOME_COLUMNS
        clockRight = bool("clock_right", false)
        largeClock = bool("large_clock", false)
        clockHours = ClockHours.of(str("clock_hours"))
        homePlate = bool("home_plate", true)
        chosenAllNames = bool("show_all_names", false)
        wallpaperAlwaysMoves = bool("wallpaper_always_moves", false)
        showWeather = bool("show_weather", true)
        screensaverClock = bool("screensaver_clock", true)
        trailerCaptions = bool("trailer_captions", true)
        uiSounds = UiSounds.of(str("ui_sounds_kind")) ?: when {
            !bool("ui_sounds", true) -> UiSounds.Off
            Settings.System.getInt(app.contentResolver, Settings.System.SOUND_EFFECTS_ENABLED, 1) == 1 -> UiSounds.Tv
            else -> UiSounds.AcPlus
        }
        backStartsScreensaver = bool("back_starts_screensaver", true)
        screensaverMinutes = int("screensaver_minutes", DEFAULT_SCREENSAVER_MINUTES).takeIf { it in screensaverChoices } ?: DEFAULT_SCREENSAVER_MINUTES
        aerialQuality = AerialQuality.of(str("aerial_quality"))
        effects = Effects.of(str("effects"))
        lowEnd = DeviceClass.lowEnd(app)
        started = true
    }

    private fun save(block: SharedPreferences.Editor.() -> Unit) {
        app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().apply(block).apply()
    }

    fun chooseBootSource(id: String?) {
        bootSource = id
        bootApp = null
        save { putString("boot_source", id).remove("boot_app") }
    }

    fun chooseRegionMode(mode: RegionMode) {
        if (regionMode == mode) return
        regionMode = mode
        save { putString("region_mode", mode.key) }
    }

    fun chooseTmdbApiProxy(raw: String) {
        val clean = normalizeProxy(raw, "/3")
        if (tmdbApiProxy == clean) return
        tmdbApiProxy = clean
        save { putString("tmdb_api_proxy", clean) }
    }

    fun chooseTmdbImageProxy(raw: String) {
        val clean = normalizeProxy(raw, "/t/p")
        if (tmdbImageProxy == clean) return
        tmdbImageProxy = clean
        save { putString("tmdb_image_proxy", clean) }
    }

    private fun normalizeProxy(raw: String, stripSuffix: String): String {
        var s = raw.trim()
        if (s.isEmpty()) return ""
        if (!s.startsWith("http://", ignoreCase = true) && !s.startsWith("https://", ignoreCase = true)) {
            s = "https://$s"
        }
        s = s.trimEnd('/')
        if (s.endsWith(stripSuffix, ignoreCase = true)) {
            s = s.dropLast(stripSuffix.length).trimEnd('/')
        }
        return s
    }

    fun chooseCecSwitch(on: Boolean) {
        cecSwitch = on
        save { putBoolean("cec_switch", on) }
    }

    fun chooseSourceSound(on: Boolean) {
        sourceSound = on
        save { putBoolean("source_sound", on) }
    }

    fun chooseWallpaperSound(on: Boolean) {
        wallpaperSound = on
        save { putBoolean("wallpaper_sound", on) }
    }

    fun chooseBootApp(pkg: String?) {
        bootApp = pkg
        bootSource = null
        save { putString("boot_app", pkg).remove("boot_source") }
    }

    val hasBootTarget: Boolean get() = bootSource != null || bootApp != null

    val locked: Boolean get() = pinSet && SystemClock.elapsedRealtime() > unlockedUntil

    fun unlock(pin: String): Boolean {
        if (hash(pin) != pinHash) return false
        unlockedUntil = SystemClock.elapsedRealtime() + UNLOCK_MS
        return true
    }

    fun relock() { unlockedUntil = 0L }

    fun choosePin(pin: String?, arrows: Boolean = false) {
        pinHash = pin?.let(::hash)
        pinSet = pinHash != null
        pinArrows = pin != null && arrows
        unlockedUntil = 0L
        save { putString("pin_hash", pinHash); putBoolean("pin_arrows", pinArrows) }
    }

    private fun hash(pin: String): String =
        MessageDigest.getInstance("SHA-256").digest("aerial:$pin".toByteArray()).joinToString("") { "%02x".format(it) }

    fun chooseHomeLocked(on: Boolean) {
        homeLocked = on
        save { putBoolean("home_locked", on) }
    }

    fun chooseHomeColumns(columns: Int) {
        if (columns !in HOME_COLUMNS) return
        chosenColumns = columns
        save { putInt("home_columns", columns) }
    }

    fun choosePeekNextRow(on: Boolean) {
        peekNextRow = on
        save { putBoolean("peek_next_row", on) }
    }

    fun chooseUiSounds(kind: UiSounds) {
        uiSounds = kind
        save { putString("ui_sounds_kind", kind.key) }
    }

    fun chooseHomePlate(on: Boolean) {
        homePlate = on
        save { putBoolean("home_plate", on) }
    }

    fun chooseClockRight(on: Boolean) {
        clockRight = on
        save { putBoolean("clock_right", on) }
    }

    fun chooseLargeClock(on: Boolean) {
        largeClock = on
        save { putBoolean("large_clock", on) }
    }

    fun chooseClockHours(hours: ClockHours) {
        clockHours = hours
        save { putString("clock_hours", hours.key) }
    }

    fun chooseShowAllNames(on: Boolean) {
        chosenAllNames = on
        save { putBoolean("show_all_names", on) }
    }

    fun chooseWallpaperAlwaysMoves(on: Boolean) {
        wallpaperAlwaysMoves = on
        save { putBoolean("wallpaper_always_moves", on) }
    }

    fun chooseShowWeather(on: Boolean) {
        showWeather = on
        save { putBoolean("show_weather", on) }
    }

    fun chooseScreensaverClock(on: Boolean) {
        screensaverClock = on
        save { putBoolean("screensaver_clock", on) }
    }

    fun chooseTrailerCaptions(on: Boolean) {
        trailerCaptions = on
        save { putBoolean("trailer_captions", on) }
    }

    fun chooseBackStartsScreensaver(on: Boolean) {
        backStartsScreensaver = on
        save { putBoolean("back_starts_screensaver", on) }
    }

    fun chooseAerialQuality(quality: AerialQuality) {
        aerialQuality = quality
        save { putString("aerial_quality", quality.key) }
    }

    fun chooseScreensaverMinutes(minutes: Int) {
        if (minutes !in screensaverChoices) return
        screensaverMinutes = minutes
        save { putInt("screensaver_minutes", minutes) }
        if (::app.isInitialized) GuardSetup.setSystemScreensaverOff(app, minutes == NEVER)
    }

    fun setPinned(inputId: String, pinned: Boolean) {
        pinnedSources = if (pinned) pinnedSources + inputId else pinnedSources - inputId
        save { putStringSet("pinned_sources", pinnedSources) }
    }


    fun chooseEffects(choice: Effects) {
        effects = choice
        save { putString("effects", choice.key) }
    }

    fun chooseFocusStyle(style: FocusStyle) {
        chosenFocusStyle = style
        save { putString("focus_style", style.key) }
    }

}

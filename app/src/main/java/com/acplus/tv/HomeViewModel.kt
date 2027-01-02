package com.acplus.tv

import android.app.Application
import android.content.ComponentName
import android.content.res.Resources
import android.graphics.drawable.BitmapDrawable
import android.os.Build
import android.os.SystemClock
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.geometry.Rect
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.acplus.tv.apps.AppCatalog
import com.acplus.tv.apps.AppEntry
import com.acplus.tv.apps.AppNames
import com.acplus.tv.apps.LayoutOps
import com.acplus.tv.apps.CustomIcons
import com.acplus.tv.apps.IconLibrary
import com.acplus.tv.apps.SourceLooks
import com.acplus.tv.apps.SystemTile
import com.acplus.tv.apps.FOLDER_KEY_PREFIX
import com.acplus.tv.apps.SOURCE_KEY_PREFIX
import com.acplus.tv.apps.LayoutStore
import com.acplus.tv.apps.TileArt
import com.acplus.tv.apps.TopShelfContent
import com.acplus.tv.apps.TileArtFactory
import com.acplus.tv.apps.folderEntry
import com.acplus.tv.apps.sourceEntry
import com.acplus.tv.settings.AerialSettings
import com.acplus.tv.settings.Restricted
import com.acplus.tv.system.XgimiBoost
import com.acplus.tv.system.Brightness
import com.acplus.tv.system.DiagLog
import com.acplus.tv.system.HomeStatus
import com.acplus.tv.system.NetworkStatus
import com.acplus.tv.system.SourceKind
import com.acplus.tv.system.SystemProbe
import com.acplus.tv.system.TvSource
import com.acplus.tv.system.VolumeStatus
import com.acplus.tv.ui.home.PinMode
import com.acplus.tv.ui.home.ScreensaverSkips
import com.acplus.tv.ui.home.TileFaces
import com.acplus.tv.ui.theme.Glyph
import com.acplus.tv.ui.theme.canvasDensity
import com.acplus.tv.wallpaper.Wallpapers
import com.acplus.tv.weather.Weather
import com.acplus.tv.weather.WeatherPageData
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private const val POLL_QUIET_MS = 400L

sealed interface Overlay {
    data object None : Overlay
    data class ControlCenter(
        val page: CcPage = CcPage.Main,
        /** Return from Input settings to its row in the input list. */
        val focusInputSettings: Boolean = false,
        val focus: ControlCenterFocus = ControlCenterFocus.Default,
    ) : Overlay
    data class AppMenu(val key: String, val anchor: Rect, val inFolder: String? = null) : Overlay
    data class Folder(val id: String) : Overlay
    data object HiddenApps : Overlay
    data class Wallpaper(val focus: WallpaperFocus = WallpaperFocus.Default) : Overlay
    data object SupportAuthor : Overlay
    data object Weather : Overlay
    data object QuickStore : Overlay
    data object SmartHome : Overlay
    data object AppSwitcher : Overlay
    data object Kids : Overlay
    data class Pin(val mode: PinMode, val onDone: () -> Unit) : Overlay
}

enum class CcPage { Main, Inputs, InputSettings, Setup, Update }

enum class ControlCenterFocus { Default, Personalize, Support }

enum class WallpaperFocus { Default, HiddenApps }

private const val LEADING_TILES = 13

// Built-in Weather page tile: a first-class entry in the layout store, so it
// can be moved, hidden, and put in a folder like a real app, and the phone
// page sees it through AppCatalog.home. It has no real package, so the app
// menu hides the rows that need one (App Info, Open When TV Turns On).
const val WEATHER_TILE_KEY = "com.acplus.tv.weather"
const val STORE_TILE_KEY = "com.acplus.tv.store"
const val VOICE_TILE_KEY = "com.acplus.tv.voice"
const val SMART_HOME_TILE_KEY = "com.acplus.tv.smarthome"

private val BOOT_CATCH_UP_MS = listOf(60_000L, 180_000L)

class HomeViewModel(app: Application) : AndroidViewModel(app) {
    private val context get() = getApplication<Application>()
    private val store = LayoutStore(app)
    private var all: List<AppEntry> = emptyList()

    var apps by mutableStateOf<List<AppEntry>>(emptyList()); private set
    var hiddenApps by mutableStateOf<List<AppEntry>>(emptyList()); private set
    var kidsCandidates by mutableStateOf<List<AppEntry>>(emptyList()); private set

    var folderApps by mutableStateOf<Map<String, List<AppEntry>>>(emptyMap()); private set

    private val folderArt = HashMap<String, Pair<List<TileArt>, TileArt>>()
    var loaded by mutableStateOf(false); private set

    var overlay by mutableStateOf<Overlay>(Overlay.None)
    var movingKey by mutableStateOf<String?>(null); private set

    var network by mutableStateOf(NetworkStatus()); private set
    var volume by mutableStateOf(VolumeStatus()); private set
    var sources by mutableStateOf<List<TvSource>>(emptyList()); private set
    var homeStatus by mutableStateOf(HomeStatus.NotDefault); private set

    var brightness by mutableStateOf<Float?>(null); private set
    var brightnessBoost by mutableStateOf<Boolean?>(null); private set

    private var brightnessActedAt = 0L

    private val brightnessSteps = Channel<Int>(Channel.CONFLATED)
    private val panelBrightnessSteps = Channel<Int>(Channel.UNLIMITED)

    private val xgimiBrightness by lazy { SystemProbe.hasXgimiBrightness }

    var homeResetPending by mutableStateOf(false)

    var homePressedTick by mutableStateOf(0)

    var lastInputAt by mutableLongStateOf(0L)

    var resumed by mutableStateOf(false)

    var homeBounce by mutableStateOf(false)

    /**
     * The screen is off with Home still resumed: some firmwares go to standby without pausing the
     * activity. The wallpaper's film stops then, as it would in an app: a film without sound keeps
     * time by elapsedRealtime, which counts the sleep, and after a night in standby it woke 15.9 h
     * into a video of a few minutes and every frame was dropped as late (Hisense VIDAA_TV T963D4,
     * Android 11, issue #1789, the reporter's log).
     */
    var screenOff by mutableStateOf(false)

    val filmFront: Boolean get() = resumed || homeBounce

    var screensaverVisible by mutableStateOf(false)
    val screensaverSkips = ScreensaverSkips()

    private val layoutOps: LayoutOps = object : LayoutOps {
        override fun move(key: String, target: String) { store.move(key, target); arrange() }
        override fun moveInFolder(key: String, target: String) { store.moveInFolder(key, target); arrange() }
        override fun hide(key: String) = this@HomeViewModel.hide(key)
        override fun unhide(key: String) = this@HomeViewModel.unhide(key)
        override fun toFolder(key: String, id: String?) { putInFolder(key, id) }
        override fun outOfFolder(key: String) = takeOutOfFolder(key)
        override fun ungroup(id: String) = this@HomeViewModel.ungroup(id)
    }

    private var loadJob: Job? = null

    private val customIconsChanged: () -> Unit = {
        DiagLog.i("custom icons changed; reloading Home")
        reload()
    }

    init {
        AppCatalog.renameFolder = ::renameFolder
        AppCatalog.pinSource = ::pinSourceById
        AppCatalog.layout = layoutOps
        reload()
        viewModelScope.launch(Dispatchers.Default) {
            for (level in brightnessSteps) SystemProbe.setXgimiBrightnessLevel(level)
        }
        viewModelScope.launch(Dispatchers.Default) {
            for (dir in panelBrightnessSteps) {
                val updated = Brightness.adjust(context, dir)
                withContext(Dispatchers.Main) {
                    if (updated != null) brightness = updated
                }
            }
        }
        CustomIcons.onChange(customIconsChanged)
        viewModelScope.launch { snapshotFlow { IconLibrary.version }.drop(1).collect { reload() } }
        offerSetupOnce()
        viewModelScope.launch { snapshotFlow { SourceLooks.all }.drop(1).collect { if (loaded) arrange() } }
        viewModelScope.launch { snapshotFlow { AppNames.all }.drop(1).collect { if (loaded) arrange() } }
        viewModelScope.launch { snapshotFlow { AerialSettings.previewApps }.drop(1).collect { if (loaded) arrange() } }
        viewModelScope.launch {
            snapshotFlow { AerialSettings.homeColumns }.drop(1).collect {
                if (TileArtFactory.fitColumns()) reload() else if (loaded) prepareFaces()
            }
        }
        viewModelScope.launch {
            snapshotFlow { listOf(Restricted.active, Restricted.enabled, Restricted.allowed, overlay == Overlay.Kids, AerialSettings.pinSet) }.drop(1).collect {
                if (loaded) arrange()
            }
        }
        viewModelScope.launch {
            snapshotFlow { Restricted.blocked }.drop(1).collect { b ->
                if (b != null) notify(context.getString(R.string.kids_blocked, b.first), Glyph.Kids)
            }
        }
        viewModelScope.launch {
            snapshotFlow { Restricted.warning }.drop(1).collect { w ->
                if (w != null) notify(w.first, Glyph.Kids)
            }
        }
    }

    private fun offerSetupOnce() {
        val prefs = context.getSharedPreferences("settings", android.content.Context.MODE_PRIVATE)
        if (prefs.getBoolean("setup_offered", false)) return
        viewModelScope.launch {
            delay(4_000)
            val granted = context.checkCallingOrSelfPermission(android.Manifest.permission.WRITE_SECURE_SETTINGS) ==
                android.content.pm.PackageManager.PERMISSION_GRANTED
            val status = SystemProbe.homeStatus(context)
            if (status == HomeStatus.NotDefault && !granted && (overlay != Overlay.None || screensaverVisible)) return@launch
            prefs.edit().putBoolean("setup_offered", true).apply()
            if (status == HomeStatus.NotDefault && !granted) overlay = Overlay.ControlCenter(CcPage.Main)
        }
    }

    private var packagesSeen = 0

    fun reloadIfPackagesChanged() {
        if (!loaded) return
        if (Build.VERSION.SDK_INT >= 26 && context.packageManager.getChangedPackages(packagesSeen) == null) return
        reload()
    }

    fun reload() {
        TopShelfContent.clearAppCache()
        if (loaded) com.acplus.tv.apps.AppBackgrounds.refreshIndexIfNeeded(force = true)
        if (Build.VERSION.SDK_INT >= 26) {
            packagesSeen = context.packageManager.getChangedPackages(0)?.sequenceNumber ?: packagesSeen
        }
        loadJob?.cancel()
        loadJob = viewModelScope.launch {
            val ctx = context
            val started = SystemClock.uptimeMillis()
            val probing = async(Dispatchers.Default) { SystemProbe.sources(ctx) }
            val first: ((Set<String>) -> Set<String>)? = if (loaded) null else { installed -> store.leading(LEADING_TILES, installed) }
            all = withContext(Dispatchers.Default) { AppCatalog.load(ctx, first) }
            val (from, queried, done) = AppCatalog.lastTiming
            val now = SystemClock.uptimeMillis()
            DiagLog.i("${all.size} apps in ${now - started} ms (wait ${from - started}, queries ${queried - from}, " +
                "tiles ${done - queried}, main ${now - done})")
            sources = probing.await()
            arrange()
            prepareFaces()
            val wasLoaded = loaded
            if (!wasLoaded) {
                DiagLog.i("Home loaded: ${apps.size} tiles, ${sources.size} inputs, ${SystemClock.uptimeMillis() - started} ms")
                catchUpAfterBoot()
            }
            loaded = true
            val waiting = all.count { it.art.placeholder }
            if (waiting > 0) {
                val rest = SystemClock.uptimeMillis()
                all = withContext(Dispatchers.Default) { AppCatalog.load(ctx) }
                arrange()
                prepareFaces()
                DiagLog.i("$waiting more tiles in ${SystemClock.uptimeMillis() - rest} ms")
            }
            refreshIconLibrary()
        }
    }

    private fun refreshIconLibrary() {
        // The weather tile is synthetic (no installed package) but it can
        // borrow a library picture; refresh() only keeps the pictures of the
        // packages it is given, so without this the borrowed picture is
        // deleted on every reload and the pick falls back to the tile's own art.
        val installed = all.mapTo(HashSet()) { it.packageName }.also {
            it += WEATHER_TILE_KEY
            it += STORE_TILE_KEY
            it += VOICE_TILE_KEY
            it += SMART_HOME_TILE_KEY
        }
        viewModelScope.launch {
            if (IconLibrary.refresh(installed)) IconLibrary.changed()
        }
    }

    private suspend fun prepareFaces(entries: List<AppEntry>, focused: Boolean = false) {
        val dm = context.resources.displayMetrics
        withContext(Dispatchers.Default) {
            TileFaces.prepare(entries.map { it.art }.filterNot { it.placeholder }, dm.widthPixels, canvasDensity(dm), focused)
        }
    }

    private var facesJob: Job? = null

    private fun prepareFaces() {
        val shown = apps + folderApps.values.flatten()
        val row = apps.take(AerialSettings.homeColumns)
        facesJob?.cancel()
        facesJob = viewModelScope.launch {
            val started = SystemClock.uptimeMillis()
            prepareFaces(shown)
            DiagLog.i("tile faces in ${SystemClock.uptimeMillis() - started} ms")
            delay(1_000)
            prepareFaces(row, focused = true)
        }
    }

    private fun catchUpAfterBoot() {
        if (SystemClock.elapsedRealtime() >= BOOT_CATCH_UP_MS.last()) return
        viewModelScope.launch {
            for (at in BOOT_CATCH_UP_MS) {
                val wait = at - SystemClock.elapsedRealtime()
                if (wait <= 0) continue
                delay(wait)
                val again = withContext(Dispatchers.Default) { AppCatalog.load(context) }
                if (again.map { it.key }.toSet() == all.map { it.key }.toSet()) continue
                DiagLog.i("${again.size - all.size} more apps a while into the boot")
                all = again
                arrange()
            }
        }
    }

    private fun arrange() {
        val pinned = sources.filter { it.id in AerialSettings.pinnedSources }.map { sourceEntry(context, it) }
        AppCatalog.pinnedSources = pinned
        AppCatalog.sources = sources
        Wallpapers.setSources(
            sources.filter { (it.kind == SourceKind.Hdmi || it.kind == SourceKind.DisplayPort) && '/' in it.id }
                .map { it.id to (it.deviceName?.let { d -> "${it.label} · $d" } ?: it.label) },
        )
        val named = all.map { e -> AppNames.of(e.key)?.let { e.copy(label = it) } ?: e }
        // The weather tile goes through the layout store with the real apps:
        // a new key is appended at the end of the saved order, so existing
        // users find it last and drag it where they want; on a fresh install
        // it is sorted with the rest by Defaults.comparator.
        val weather = weatherTileEntry().let { e -> AppNames.of(e.key)?.let { e.copy(label = it) } ?: e }
        val storeTile = storeTileEntry().let { e -> AppNames.of(e.key)?.let { e.copy(label = it) } ?: e }
        val voiceTile = voiceTileEntry().let { e -> AppNames.of(e.key)?.let { e.copy(label = it) } ?: e }
        val smartHomeTile = smartHomeTileEntry().let { e -> AppNames.of(e.key)?.let { e.copy(label = it) } ?: e }
        val arrangement = store.arrange(named + pinned + weather + storeTile + voiceTile + smartHomeTile) { folder, inside ->
            val shown = inside.take(9).map { it.art }
            val art = folderArt[folder.id]?.takeIf { (made, _) -> made.size == shown.size && made.indices.all { made[it] === shown[it] } }?.second
                ?: TileArtFactory.forFolder(shown).also { folderArt[folder.id] = shown to it }
            folderEntry(folder, art)
        }
        val kids = Restricted.enabled || overlay == Overlay.Kids || AerialSettings.pinSet
        val candidates = if (!kids) emptyList() else buildList {
            for (e in arrangement.home) {
                val f = e.folder
                if (f != null) addAll(arrangement.folders[f.id].orEmpty()) else add(e)
            }
            addAll(arrangement.hidden)
        }
        kidsCandidates = candidates
        AppCatalog.kidsCandidates = candidates
        if (kids) noteKidsPackages()
        val home = when {
            Restricted.active -> Restricted.allowed.mapNotNull { key -> candidates.firstOrNull { it.key == key } }
            else -> AerialSettings.previewApps.takeIf { it > 0 }?.let { arrangement.home.take(it) } ?: arrangement.home
        }
        apps = home
        AppCatalog.home = arrangement.home
        AppCatalog.folderApps = arrangement.folders
        AppCatalog.hiddenApps = arrangement.hidden
        AppCatalog.folders = arrangement.home.filter { it.folder != null }
        folderApps = arrangement.folders
        hiddenApps = arrangement.hidden
    }

    private fun playerOf(source: TvSource): String? =
        source.intent.component?.packageName ?: source.intent.`package`

    private fun noteKidsPackages() {
        val allowed = kidsCandidates.filter { it.key in Restricted.allowed }
        val pkgs = allowed.mapNotNullTo(HashSet()) { it.source?.let(::playerOf) ?: it.packageName }
        Restricted.notePackages(pkgs, sources.mapNotNullTo(HashSet(), ::playerOf))
    }

    fun leaveKidsMode() {
        whenUnlocked {
            Restricted.suspend()
            overlay = Overlay.None
        }
    }

    fun setUpKidsMode() {
        if (!AerialSettings.pinSet) overlay = Overlay.Pin(PinMode.Create) { overlay = Overlay.Kids }
        else whenUnlocked { overlay = Overlay.Kids }
    }

    // The Weather page tile. Rebuilt when the tile size changes with the
    // column count, or when the owner's custom picture changes (see
    // weatherTileEntry); the entry itself lives in the layout store (see arrange).
    private var weatherTileCache: AppEntry? = null
    private var weatherTileW = 0
    // Stamp of the owner's custom weather picture and the borrowed library
    // picture the cached tile was built with (0 without either); a new
    // upload, a library pick, or a reset rebuilds the tile.
    private var weatherTileIconStamp = 0L


    private fun weatherTileEntry(): AppEntry {
        // The owner's custom picture wins over the banner, then a picture
        // borrowed from the icon library; both stamps are part of the cache
        // key, so an upload, a library pick, or a reset on the phone page
        // rebuilds the tile (CustomIcons/IconLibrary.changed() reload Home,
        // which re-runs arrange() and lands here). Same Bitmap -> banner
        // steps as a real app's tile in Apps.kt.
        val iconStamp = CustomIcons.stamp(WEATHER_TILE_KEY) + IconLibrary.stamp(WEATHER_TILE_KEY)
        if (weatherTileCache == null || weatherTileW != TileArtFactory.W || iconStamp != weatherTileIconStamp) {
            // Fixed banner: a single weather_banner, no day/night switch.
            // The tile art is cached, so the banner only changes when the
            // tile is rebuilt (app restart, the tile width changes).
            // Same priority as a real app's tile in Apps.kt: the owner's
            // upload first, then the library picture (only once picked on
            // the phone page — the banner is this tile's own art), then the
            // fixed banner.
            val custom = CustomIcons.load(WEATHER_TILE_KEY)
            val library = if (custom == null && IconLibrary.pick(WEATHER_TILE_KEY) == IconLibrary.Pick.Library) IconLibrary.load(WEATHER_TILE_KEY) else null
            val art = custom?.let {
                runCatching { TileArtFactory.fromBanner(BitmapDrawable(Resources.getSystem(), it)) }.getOrNull()
            }
                ?: library?.let {
                    runCatching { TileArtFactory.fromBanner(BitmapDrawable(Resources.getSystem(), it)) }.getOrNull()
                }
                ?: context.getDrawable(R.drawable.weather_banner)?.let { TileArtFactory.fromBanner(it) }
                ?: context.getDrawable(R.drawable.ic_weather)?.let { TileArtFactory.fromIcon(it) }
                ?: TileArtFactory.forSystem(SystemTile.Weather)
            weatherTileCache = AppEntry(
                packageName = WEATHER_TILE_KEY,
                label = context.getString(R.string.weather_title),
                component = ComponentName("weather", WEATHER_TILE_KEY),
                leanback = false,
                removable = false,
                art = art,
            )
            weatherTileW = TileArtFactory.W
            weatherTileIconStamp = iconStamp
        }
        return weatherTileCache!!
    }

    private var storeTileCache: AppEntry? = null
    private var storeTileW = 0
    private var storeTileIconStamp = 0L

    private fun storeTileEntry(): AppEntry {
        val iconStamp = CustomIcons.stamp(STORE_TILE_KEY) + IconLibrary.stamp(STORE_TILE_KEY)
        if (storeTileCache == null || storeTileW != TileArtFactory.W || iconStamp != storeTileIconStamp) {
            val custom = CustomIcons.load(STORE_TILE_KEY)
            val library = if (custom == null && IconLibrary.pick(STORE_TILE_KEY) == IconLibrary.Pick.Library) IconLibrary.load(STORE_TILE_KEY) else null
            val art = custom?.let {
                runCatching { TileArtFactory.fromBanner(BitmapDrawable(Resources.getSystem(), it)) }.getOrNull()
            }
                ?: library?.let {
                    runCatching { TileArtFactory.fromBanner(BitmapDrawable(Resources.getSystem(), it)) }.getOrNull()
                }
                ?: run {
                    val bmp = com.acplus.tv.store.QuickStore.buildStoreTileBanner(TileArtFactory.W, TileArtFactory.H)
                    TileArtFactory.fromBanner(BitmapDrawable(Resources.getSystem(), bmp))
                }
            storeTileCache = AppEntry(
                packageName = STORE_TILE_KEY,
                label = context.getString(R.string.store_title),
                component = ComponentName("store", STORE_TILE_KEY),
                leanback = false,
                removable = false,
                art = art,
            )
            storeTileW = TileArtFactory.W
            storeTileIconStamp = iconStamp
        }
        return storeTileCache!!
    }

    private var voiceTileCache: AppEntry? = null
    private var voiceTileW = 0
    private var voiceTileIconStamp = 0L

    private fun voiceTileEntry(): AppEntry {
        val iconStamp = CustomIcons.stamp(VOICE_TILE_KEY) + IconLibrary.stamp(VOICE_TILE_KEY)
        if (voiceTileCache == null || voiceTileW != TileArtFactory.W || iconStamp != voiceTileIconStamp) {
            val custom = CustomIcons.load(VOICE_TILE_KEY)
            val library = if (custom == null && IconLibrary.pick(VOICE_TILE_KEY) == IconLibrary.Pick.Library) IconLibrary.load(VOICE_TILE_KEY) else null
            val art = custom?.let {
                runCatching { TileArtFactory.fromBanner(BitmapDrawable(Resources.getSystem(), it)) }.getOrNull()
            }
                ?: library?.let {
                    runCatching { TileArtFactory.fromBanner(BitmapDrawable(Resources.getSystem(), it)) }.getOrNull()
                }
                ?: run {
                    val bmp = com.acplus.tv.voice.buildVoiceTileBanner(TileArtFactory.W, TileArtFactory.H)
                    TileArtFactory.fromBanner(BitmapDrawable(Resources.getSystem(), bmp))
                }
            voiceTileCache = AppEntry(
                packageName = VOICE_TILE_KEY,
                label = context.getString(R.string.cc_voice_assistant),
                component = ComponentName("voice", VOICE_TILE_KEY),
                leanback = false,
                removable = false,
                art = art,
            )
            voiceTileW = TileArtFactory.W
            voiceTileIconStamp = iconStamp
        }
        return voiceTileCache!!
    }

    private var smartHomeTileCache: AppEntry? = null
    private var smartHomeTileW = 0
    private var smartHomeTileIconStamp = 0L

    private fun smartHomeTileEntry(): AppEntry {
        val iconStamp = CustomIcons.stamp(SMART_HOME_TILE_KEY) + IconLibrary.stamp(SMART_HOME_TILE_KEY)
        if (smartHomeTileCache == null || smartHomeTileW != TileArtFactory.W || iconStamp != smartHomeTileIconStamp) {
            val custom = CustomIcons.load(SMART_HOME_TILE_KEY)
            val library = if (custom == null && IconLibrary.pick(SMART_HOME_TILE_KEY) == IconLibrary.Pick.Library) IconLibrary.load(SMART_HOME_TILE_KEY) else null
            val art = custom?.let {
                runCatching { TileArtFactory.fromBanner(BitmapDrawable(Resources.getSystem(), it)) }.getOrNull()
            }
                ?: library?.let {
                    runCatching { TileArtFactory.fromBanner(BitmapDrawable(Resources.getSystem(), it)) }.getOrNull()
                }
                ?: run {
                    val bmp = com.acplus.tv.smarthome.HomeAssistant.buildSmartHomeTileBanner(TileArtFactory.W, TileArtFactory.H)
                    TileArtFactory.fromBanner(BitmapDrawable(Resources.getSystem(), bmp))
                }
            smartHomeTileCache = AppEntry(
                packageName = SMART_HOME_TILE_KEY,
                label = "AC 家",
                component = ComponentName("smarthome", SMART_HOME_TILE_KEY),
                leanback = false,
                removable = false,
                art = art,
            )
            smartHomeTileW = TileArtFactory.W
            smartHomeTileIconStamp = iconStamp
        }
        return smartHomeTileCache!!
    }

    fun entry(key: String): AppEntry? = apps.firstOrNull { it.key == key } ?: folderApps.values.flatten().firstOrNull { it.key == key } ?: hiddenApps.firstOrNull { it.key == key }

    fun folders() = store.folders()

    fun putInFolder(key: String, id: String?): String {
        val names = context.resources.getStringArray(R.array.folder_names)
        val app = entry(key)
        val base = if (app != null && !app.removable && app.source == null) names[0] else context.getString(R.string.folder_default)
        val taken = store.folders().map { it.name }.toSet()
        val name = generateSequence(1) { it + 1 }.map { if (it == 1) base else "$base $it" }.first { it !in taken }
        val folder = store.putInFolder(key, id, name)
        arrange()
        return FOLDER_KEY_PREFIX + folder
    }

    fun takeOutOfFolder(key: String) {
        store.takeOutOfFolder(key)
        arrange()
    }

    fun renameFolder(id: String, name: String) {
        store.renameFolder(id, name)
        arrange()
    }

    fun ungroup(id: String) {
        store.ungroup(id)
        folderArt.remove(id)
        arrange()
    }

    fun resetIcon(key: String) {
        viewModelScope.launch {
            withContext(Dispatchers.IO) { CustomIcons.clear(key) }
            CustomIcons.changed()
        }
    }

    var notice by mutableStateOf<String?>(null); private set
    var noticeGlyph by mutableStateOf(Glyph.Power); private set
    private var noticeJob: Job? = null

    fun notify(text: String, glyph: Glyph = Glyph.Power) {
        notice = text
        noticeGlyph = glyph
        noticeJob?.cancel()
        noticeJob = viewModelScope.launch {
            delay(4000)
            notice = null
        }
    }

    fun refreshHomeStatus() {
        val ctx = context
        viewModelScope.launch {
            homeStatus = withContext(Dispatchers.Default) { SystemProbe.homeStatus(ctx) }
        }
    }

    fun bootTargetLabel(): String? {
        AerialSettings.bootApp?.let { pkg -> return entry(pkg)?.label ?: pkg }
        val id = AerialSettings.bootSource ?: return null
        return entry(SOURCE_KEY_PREFIX + id)?.label ?: sources.firstOrNull { it.id == id }?.label
    }

    fun chooseBootTarget(pkg: String? = null, sourceId: String? = null) {
        val before = bootTargetLabel()
        if (pkg != null) AerialSettings.chooseBootApp(pkg) else AerialSettings.chooseBootSource(sourceId)
        val after = bootTargetLabel()
        when {
            after == null -> before?.let { notify(context.getString(R.string.notice_boot_off, it)) }
            before != null && before != after -> notify(context.getString(R.string.notice_boot_switch, after, before))
            else -> notify(context.getString(R.string.notice_boot_on, after))
        }
    }

    private fun pinSourceById(id: String, pinned: Boolean) {
        sources.firstOrNull { it.id == id }?.let { setSourcePinned(it, pinned) }
    }

    fun setSourcePinned(source: TvSource, pinned: Boolean) {
        AerialSettings.setPinned(source.id, pinned)
        arrange()
        if (pinned) {
            val key = apps.firstOrNull { it.source?.id == source.id }?.key
            val first = apps.firstOrNull()?.key
            if (key != null && first != null && key != first) {
                store.move(key, first)
                arrange()
            }
        }
    }

    fun refreshSystem() {
        viewModelScope.launch {
            val ctx = context
            val s = withContext(Dispatchers.Default) { SystemProbe.sources(ctx) }
            homeStatus = withContext(Dispatchers.Default) { SystemProbe.homeStatus(ctx) }
            val level = withContext(Dispatchers.Default) { Brightness.level(ctx) }
            // The network and the volume read now, not before the reads above: a change they
            // announce while those reads ran set the newer state (refreshNetwork, refreshVolume),
            // and the older one read before them came in after it.
            // Sony BRAVIA VH21 (Android 12) unmutes music some time after waking, with no volume
            // change, and Control Center said muted for as long as Aerial stayed in front while
            // dumpsys said "Muted: false" (issue #1530, the reporter's 20 s log).
            // Xiaomi MiTV4-ANSM0 (Android 6) on a cable from power-on: its network callback came
            // two seconds after Home resumed, while the apps were still loading, and the status
            // pill showed offline until another app had been opened (issue #1889, the reporter's
            // log). With no picture_backlight there, the brightness read probes the panel over
            // binder, and the inputs go through Xiaomi's player: both can take that long at boot.
            network = SystemProbe.network(ctx)
            volume = SystemProbe.volume(ctx)
            fun shown(list: List<TvSource>) = list.map { listOf(it.id, it.label, it.deviceName, it.intent.toUri(0)) }
            if (shown(s) != shown(sources)) { sources = s; arrange() } else sources = s
            brightness = level
        }
    }

    /**
     * Inputs again, for the inputs page while it lists none. Skyworth skyT963 (1AA46_V58FP,
     * Android 9) fills its source list some 30 s after boot, after Aerial has loaded and while it
     * stays in front, so nothing re-probed it (PR #507, by Sakurasan, checked on that TV).
     */
    fun refreshSources(again: Boolean = false) {
        viewModelScope.launch {
            val ctx = context
            val s = withContext(Dispatchers.Default) { SystemProbe.sources(ctx) }
            if (s.isEmpty()) return@launch
            // [again]: the inputs page opening. The list is read at start and on package changes, so
            // a cable pulled since stayed "connected" (XGIMI RS20 Pro Max, issue #1483). Only what
            // the page shows is compared; Intent has no equality of its own.
            fun shown(l: List<TvSource>) = l.map { listOf(it.id, it.label, it.connected, it.deviceName, it.hidden) }
            if (sources.isEmpty() || again && shown(s) != shown(sources)) { sources = s; arrange() }
        }
    }

    fun refreshPanel() {
        volume = SystemProbe.volume(context)
        viewModelScope.launch {
            val ctx = context
            homeStatus = withContext(Dispatchers.Default) { SystemProbe.homeStatus(ctx) }
            brightness = withContext(Dispatchers.Default) { Brightness.level(ctx) }
        }
    }

    suspend fun discoverBrightnessBoost() {
        XgimiBoost.discover(context)
        refreshBrightness()
    }

    fun refreshBrightness() {
        viewModelScope.launch {
            if (SystemClock.elapsedRealtime() - brightnessActedAt < POLL_QUIET_MS) return@launch
            val (level, boost) = withContext(Dispatchers.Default) {
                Brightness.level(context) to XgimiBoost.enabled()
            }
            brightness = level
            brightnessBoost = boost
        }
    }

    fun refreshNetwork() { network = SystemProbe.network(context) }

    fun refreshVolume() { volume = SystemProbe.volume(context) }

    fun adjustVolume(direction: Int) {
        SystemProbe.adjustVolume(context, direction)
        volume = SystemProbe.volume(context)
    }

    fun adjustBrightness(direction: Int) {
        val current = brightness
        if (xgimiBrightness && current != null) {
            if (brightnessBoost == true && direction > 0) return
            val next = if (brightnessBoost == true) 1f else Brightness.xgimiStep(current, direction) ?: return
            if (brightnessBoost != null) brightnessBoost = false
            brightness = next
            brightnessActedAt = SystemClock.elapsedRealtime()
            brightnessSteps.trySend(Math.round(next * SystemProbe.xgimiBrightnessMax))
            return
        }
        brightnessActedAt = SystemClock.elapsedRealtime()
        panelBrightnessSteps.trySend(direction)
    }

    fun toggleMute() {
        SystemProbe.toggleMute(context)
        volume = SystemProbe.volume(context)
    }

    fun noteHomeLocked(): Boolean {
        if (!AerialSettings.homeLocked) return false
        notify(context.getString(R.string.home_locked_notice), Glyph.Shield)
        return true
    }

    fun whenUnlocked(action: () -> Unit) {
        if (!AerialSettings.locked) action()
        else overlay = Overlay.Pin(PinMode.Unlock) { overlay = Overlay.None; action() }
    }

    fun hide(key: String) {
        store.hide(key)
        arrange()
    }

    fun unhide(key: String) {
        store.unhide(key)
        arrange()
    }

    fun startMove(key: String) {
        overlay = Overlay.None
        movingKey = key
    }

    fun startMoveInFolder(key: String) {
        movingKey = key
    }

    fun moveInFolder(key: String, target: String) {
        store.moveInFolder(key, target)
        arrange()
    }

    fun moveBy(delta: Int) {
        val key = movingKey ?: return
        val from = apps.indexOfFirst { it.key == key }
        if (from < 0) return
        val to = (from + delta).coerceIn(0, apps.lastIndex)
        if (to == from) return
        store.move(key, apps[to].key)
        arrange()
    }

    fun endMove() { movingKey = null }

    fun openAppSwitcher() {
        screensaverVisible = false
        movingKey = null
        overlay = Overlay.AppSwitcher
    }

    fun onHomePressed(resetFocus: Boolean = true) {
        screensaverVisible = false
        AerialSettings.relock()
        overlay = Overlay.None
        movingKey = null
        homePressedTick++
        if (resetFocus) homeResetPending = true
    }

    override fun onCleared() {
        CustomIcons.removeOnChange(customIconsChanged)
        if (AppCatalog.renameFolder == ::renameFolder) AppCatalog.renameFolder = null
        if (AppCatalog.pinSource == ::pinSourceById) AppCatalog.pinSource = null
        if (AppCatalog.layout === layoutOps) AppCatalog.layout = null
    }
}


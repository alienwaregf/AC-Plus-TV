package com.acplus.tv.ui.home

import android.content.Intent
import android.content.res.Configuration
import android.os.Build
import android.os.SystemClock
import android.view.KeyEvent as NativeKeyEvent
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.animateIntOffsetAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.rememberSplineBasedDecay
import androidx.compose.foundation.background
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.Orientation
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.draggable
import androidx.compose.foundation.gestures.rememberDraggableState
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.size
import androidx.compose.ui.unit.sp
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.CompositingStrategy
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.layer.drawLayer
import androidx.compose.ui.graphics.rememberGraphicsLayer
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.onPreviewKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import com.acplus.tv.CcPage
import com.acplus.tv.ControlCenterFocus
import com.acplus.tv.apps.SourceLooks
import com.acplus.tv.HomeViewModel
import com.acplus.tv.Overlay
import com.acplus.tv.WallpaperFocus
import com.acplus.tv.SMART_HOME_TILE_KEY
import com.acplus.tv.STORE_TILE_KEY
import com.acplus.tv.VOICE_TILE_KEY
import com.acplus.tv.WEATHER_TILE_KEY
import com.acplus.tv.R
import com.acplus.tv.ui.weather.WeatherPage
import com.acplus.tv.ui.weather.WeatherShelf
import com.acplus.tv.weather.Weather
import com.acplus.tv.settings.AerialSettings
import androidx.compose.ui.draw.clip
import androidx.compose.ui.focus.focusRequester
import com.acplus.tv.apps.AppBackgrounds
import com.acplus.tv.guard.KidsWatch
import com.acplus.tv.settings.Restricted
import com.acplus.tv.music.MusicNowPlaying
import com.acplus.tv.music.MusicNowPlayingShelf
import com.acplus.tv.apps.AppEntry
import com.acplus.tv.apps.TopShelfContent
import com.acplus.tv.apps.YoutubeSubs
import com.acplus.tv.apps.ShelfHostView
import com.acplus.tv.apps.rememberShelfHost
import com.acplus.tv.ui.control.ControlCenter
import com.acplus.tv.ui.wallpaper.SheetCovers
import com.acplus.tv.ui.wallpaper.WallpaperSheet
import com.acplus.tv.wallpaper.AerialFormats
import com.acplus.tv.wallpaper.ScreensaverMode
import com.acplus.tv.wallpaper.Wallpapers
import com.acplus.tv.ui.components.liquidGlass
import com.acplus.tv.ui.theme.Glyph
import com.acplus.tv.ui.theme.LocalReducedMotion
import com.acplus.tv.ui.theme.Motion
import com.acplus.tv.ui.theme.Type
import com.acplus.tv.ui.components.diagLayer
import androidx.compose.runtime.snapshotFlow
import com.acplus.tv.system.DiagLog
import com.acplus.tv.system.LaunchFallback
import com.acplus.tv.system.Sounds
import com.acplus.tv.system.SystemProbe
import com.acplus.tv.tmdb.TmdbTrending
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.delay
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

private val PlateMarginBottom = 30.dp

private val ShelfRowGap = 30.dp

private val RowNameRoom = 50.dp

private val LargeClockTop = 80.dp

private val LargeClockHeight = 152.dp

private val LargeClockTopMin = 28.dp

private val PlateNameRoom = 28.dp

private object ControlCenterWarmed { var done = false }

private const val CC_WARM_AFTER_MS = 3_000L

private val GridMargin = 56.dp

private val RowAboveTop = 72.dp

internal fun gridGap(columns: Int): Dp = when (columns) {
    4 -> 34.dp
    6 -> 24.dp
    else -> 28.dp
}

internal fun restTileWidth(screenW: Dp, columns: Int): Dp = (screenW - GridMargin * 2 - gridGap(columns) * (columns - 1)) / columns

private class GridMetrics(screenW: Dp, screenH: Dp, val columns: Int, oneRow: Boolean, plateNames: Boolean, peek: Boolean, plate: Boolean, largeClock: Boolean, clockRight: Boolean) {
    val margin = GridMargin
    val gap = gridGap(columns)
    val tileW = restTileWidth(screenW, columns)
    val tileH = tileW * 9f / 16f
    val pitchX = tileW + gap
    val pitchY = tileH + 50.dp

    val firstGap = if (plateNames) PlateNameRoom else 0.dp

    val shelfSecond = if (plate && !plateNames) tileH + ShelfRowGap else pitchY

    private val twoRowFit = screenH - (if (plate) PlateMarginBottom + PlatePadV + firstGap else RowNameRoom) - shelfSecond - tileH

    val clockY = if (oneRow || !largeClock) LargeClockTop else
        (twoRowFit - (if (plate) PlatePadV else 0.dp) - LargeClockHeight)
            .coerceIn(if (clockRight) LargeClockTop else LargeClockTopMin, LargeClockTop)

    private val twoRowFloor = if (largeClock) clockY + LargeClockHeight + if (plate) PlatePadV else 0.dp else 0.dp

    val topRowY = when {
        !oneRow -> maxOf(twoRowFit, twoRowFloor)
        peek -> screenH - pitchY - 12.dp - firstGap
        plate -> screenH - tileH - (PlateMarginBottom + PlatePadV) - firstGap
        else -> screenH - tileH - 70.dp
    }

    val restY = maxOf(screenH * 0.37f, RowAboveTop + pitchY)
    val screenH = screenH

    val collapse = (topRowY - restY).coerceAtLeast(pitchY / 2)

    val shelfLift = if (oneRow) 0.dp else topRowY - twoRowFit

    val shelfRows = if (oneRow) 1 else 2

    fun slot(index: Int, onTop: Boolean): Pair<Dp, Dp> {
        val row = index / columns
        val y = when {
            row == 1 && onTop && shelfRows > 1 -> topRowY + shelfSecond
            else -> topRowY + pitchY * row + if (row > 0 && onTop) firstGap else 0.dp
        }
        return Pair(margin + pitchX * (index % columns), y)
    }

    fun scrollFor(row: Int, rows: Int): Dp {
        if (row <= 0) return 0.dp
        val wanted = topRowY + pitchY * row - restY
        val bottom = topRowY + pitchY * rows + 36.dp - screenH
        return minOf(wanted, maxOf(bottom, topRowY + pitchY - restY))
    }
}

private const val FILM_SAVER_WAIT_MS = 10_000L

internal const val CLOCK_BACK_MS = 1000

private const val HOME_SHOT_AFTER_MS = 450L

private const val HOME_SHOT_EVERY_MS = 30_000L

@Composable
fun HomeScreen(
    vm: HomeViewModel,
    onLaunch: (AppEntry, Rect?) -> Unit,
    onOpen: (Intent) -> Unit,
    onAppInfo: (String) -> Unit,
    onUninstall: (String) -> Unit,
    onStartScreensaver: () -> Unit,
) {
    val apps = vm.apps
    val overlay = vm.overlay
    val moving = vm.movingKey
    val reduced = LocalReducedMotion.current
    val density = LocalDensity.current
    val now by rememberNow()
    val scope = rememberCoroutineScope()

    val requesters = remember { HashMap<String, FocusRequester>() }
    fun requester(key: String) = requesters.getOrPut(key) { FocusRequester() }
    val pillRequester = remember { FocusRequester() }
    val heroRequester = remember { FocusRequester() }
    val appContext = LocalContext.current
    val firmwareInputPanel = remember {
        SystemProbe.tclInputPanel(appContext) != null || SystemProbe.coocaaInputPanel(appContext) ||
            SystemProbe.tianciInputPanel(appContext) || SystemProbe.tclSourceManagerPanel(appContext) ||
            SystemProbe.tclQuickPanel(appContext)
    }

    var focusedKey by remember { mutableStateOf<String?>(null) }
    var focusAfterOverlay by remember { mutableStateOf<String?>(null) }
    var indexAfterOverlay by remember { mutableStateOf(0) }
    var pillFocused by remember { mutableStateOf(false) }
    var lastFocusedIndex by remember { mutableStateOf(0) }
    var heroFocused by remember { mutableStateOf(false) }
    var heroDir by remember { mutableStateOf(0) }
    var heroTimerReset by remember { mutableStateOf(0) }
    var trailerPlaying by remember { mutableStateOf(false) }
    // Trailer playing reuses the live preview's cover, so the dock matches it exactly.
    val trailerCover by animateFloatAsState(if (trailerPlaying) 1f else 0f, tween(900, easing = Motion.EaseOut), label = "trailer-cover")
    val focusedIndex = apps.indexOfFirst { it.key == focusedKey }
    val columns = AerialSettings.homeColumns
    val focusedRow = if (pillFocused || focusedIndex < 0) 0 else focusedIndex / columns
    val inDockRow = focusedIndex in 0 until columns
    val isDockApp = !pillFocused && inDockRow
    var focusBg by remember { mutableStateOf<ImageBitmap?>(null) }
    var focusBgFrosted by remember { mutableStateOf<ImageBitmap?>(null) }
    var focusBgKey by remember { mutableStateOf<String?>(null) }
    val focusBgHit = remember(focusedKey, inDockRow, AppBackgrounds.version, Wallpapers.selectedId, focusBg, focusBgFrosted, focusBgKey, Weather.hasPageData, Weather.pageKeyMissing) {
        val key = focusedKey
        val suppressDefaultWeatherBg = key == WEATHER_TILE_KEY && Weather.hasPageData && !Weather.pageKeyMissing && !AppBackgrounds.hasCustomUrl(key)
        if (!inDockRow || key == null || Wallpapers.moves() || Wallpapers.isTrending() || Wallpapers.isSource() || suppressDefaultWeatherBg) null
        else AppBackgrounds.peekCached(key)?.let { (bmp, frost) -> Triple(bmp.asImageBitmap(), frost.asImageBitmap(), key) }
            ?: if (AppBackgrounds.has(key) && focusBg != null && focusBgFrosted != null) {
                Triple(focusBg!!, focusBgFrosted!!, focusBgKey ?: key)
            } else null
    }
    val focusBgShown = focusBgHit?.first
    val focusBgFrostedShown = focusBgHit?.second
    val focusBgShownKey = focusBgHit?.third
    LaunchedEffect(focusedKey, inDockRow, AppBackgrounds.version, Wallpapers.selectedId) {
        val key = focusedKey
        if (!inDockRow || key == null || Wallpapers.moves() || Wallpapers.isTrending() || Wallpapers.isSource()) {
            focusBg = null
            focusBgFrosted = null
            focusBgKey = null
            return@LaunchedEffect
        }
        val neighbors = buildList {
            if (focusedIndex - 1 in 0 until minOf(columns, apps.size)) add(apps[focusedIndex - 1].key)
            if (focusedIndex + 1 in 0 until minOf(columns, apps.size)) add(apps[focusedIndex + 1].key)
        }
        if (!AppBackgrounds.has(key)) {
            AppBackgrounds.ensureLoaded(key)
            focusBg = null
            focusBgFrosted = null
            focusBgKey = null
        } else {
            val cached = AppBackgrounds.peekCached(key)
            if (cached != null) {
                focusBg = cached.first.asImageBitmap()
                focusBgFrosted = cached.second.asImageBitmap()
                focusBgKey = key
            } else {
                val loaded = withContext(Dispatchers.IO) {
                    AppBackgrounds.loadCached(key, Wallpapers.screenW, Wallpapers.screenH)
                }
                if (focusedKey != key || !inDockRow || Wallpapers.moves() || Wallpapers.isTrending() || Wallpapers.isSource()) return@LaunchedEffect
                if (loaded != null) {
                    focusBg = loaded.first.asImageBitmap()
                    focusBgFrosted = loaded.second.asImageBitmap()
                    focusBgKey = key
                } else {
                    focusBg = null
                    focusBgFrosted = null
                    focusBgKey = null
                }
            }
        }
        if (neighbors.isNotEmpty()) {
            withContext(Dispatchers.IO) {
                AppBackgrounds.preloadNeighbors(key, neighbors, Wallpapers.screenW, Wallpapers.screenH)
            }
        }
    }
    val shelfHost = rememberShelfHost(
        onExitUp = { pillRequester.requestFocus() },
        onExitDown = { focusedKey?.let { requester(it).requestFocus() } },
    )
    val musicPlayPauseRequester = remember { FocusRequester() }
    val musicSeekRequester = remember { FocusRequester() }
    val folderCarouselRequester = remember { FocusRequester() }
    val smartHomeHeroRequester = remember { FocusRequester() }
    var shelfDataVersion by remember { mutableStateOf(0) }
    val shelfCardsData = remember(focusedKey, inDockRow, shelfDataVersion) {
        inDockRow && focusedKey?.let { TopShelfContent.cardsFor(it).isNotEmpty() } == true
    }
    val shelfPermLauncher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) scope.launch {
            withContext(Dispatchers.IO) { TopShelfContent.reloadAll(appContext) }
            shelfHost.shelf.content(TopShelfContent.allShows())
            shelfDataVersion++
        }
    }
    LaunchedEffect(vm.resumed, Wallpapers.selectedId) {
        if (vm.resumed && Wallpapers.isTrending()) TmdbTrending.refreshIfStale()
    }
    LaunchedEffect(vm.resumed, YoutubeSubs.version) {
        if (!vm.resumed) return@LaunchedEffect
        MusicNowPlaying.refreshSessions()
        shelfHost.shelf.refresh()
        withContext(Dispatchers.IO) {
            TopShelfContent.reloadAll(appContext)
            TopShelfContent.freshArt(appContext)
        }
        shelfHost.shelf.content(TopShelfContent.allShows())
        shelfDataVersion++
    }
    LaunchedEffect(apps.map { it.key }) { TopShelfContent.clearAppCache() }
    LaunchedEffect(focusedKey, inDockRow, focusBg, Wallpapers.selectedId, MusicNowPlaying.activePackages) {
        val key = focusedKey
        MusicNowPlaying.focusPackage(if (inDockRow) key else null)
        if (!inDockRow || key == null) {
            shelfHost.shelf.focus(null, focusedIndex)
            return@LaunchedEffect
        }
        if (YoutubeSubs.isYoutube(key)) {
            YoutubeSubs.refreshAsync(key)
        }
        if (Wallpapers.moves() || Wallpapers.isTrending() || Wallpapers.isSource() || MusicNowPlaying.isActiveFor(key) ||
            apps.getOrNull(focusedIndex)?.folder != null
        ) {
            shelfHost.shelf.focus(null, focusedIndex)
            return@LaunchedEffect
        }
        val cards = TopShelfContent.cardsFor(key)
        if (cards.isEmpty() && !TopShelfContent.hasListingsPermission(appContext) &&
            !TopShelfContent.listingsAsked(appContext)
        ) {
            TopShelfContent.markListingsAsked(appContext)
            shelfPermLauncher.launch("android.permission.READ_TV_LISTINGS")
        }
        val app = withContext(Dispatchers.IO) {
            if (cards.isEmpty() && (focusBg != null || AppBackgrounds.has(key))) null
            else shelfHost.shelfAppFor(appContext, key)
        }
        if (focusedKey != key || !inDockRow || Wallpapers.moves() || Wallpapers.isTrending() || Wallpapers.isSource()) return@LaunchedEffect
        shelfHost.shelf.focus(app, focusedIndex)
    }
    // The shelf preview reads the shared page cache; if it is empty (fresh
    // start, no refresh yet), load through the same shared path the page
    // uses — throttled to the same 10-minute window, so focusing the tile
    // can never add a fetch.
    LaunchedEffect(focusedKey, inDockRow) {
        if (inDockRow && focusedKey == WEATHER_TILE_KEY) Weather.refreshPage()
    }
    val kidsLock = if (Restricted.active) Restricted.lock else null
    val gridEnabled = overlay == Overlay.None && kidsLock == null

    val filmCover = remember { Animatable(0f) }
    val liveFilm = remember { LiveFilm() }
    DisposableEffect(liveFilm) {
        LiveFilm.onHome = liveFilm
        onDispose { if (LiveFilm.onHome === liveFilm) LiveFilm.onHome = null }
    }
    val homeVideo = remember { HomeVideo() }
    DisposableEffect(homeVideo) {
        HomeVideo.onHome = homeVideo
        onDispose { if (HomeVideo.onHome === homeVideo) HomeVideo.onHome = null }
    }
    val musicSaverActive = com.acplus.tv.music.MusicNowPlaying.activePackage != null &&
        com.acplus.tv.music.MusicNowPlaying.nowPlaying?.isPlaying == true
    var filmFailed by remember(vm.screensaverVisible) { mutableStateOf(false) }
    val filmSaverChosen = remember(vm.screensaverVisible, musicSaverActive) {
        vm.screensaverVisible && !musicSaverActive && saverCarriesWallpaper(appContext) &&
            (filmCover.value > 0.5f || focusedRow == 0 && overlay == Overlay.None && moving == null)
    }
    val filmSaver = filmSaverChosen && !filmFailed
    LaunchedEffect(filmSaverChosen) {
        if (!filmSaverChosen) return@LaunchedEffect
        val moved = withTimeoutOrNull(FILM_SAVER_WAIT_MS) { snapshotFlow { filmCover.value > 0.99f }.first { it } }
        if (moved == null) {
            DiagLog.i("wallpaper film did not move for the screensaver; its own films instead")
            filmFailed = true
        }
    }
    val filmStopped by animateFloatAsState(
        if (liveFilm.stopped) 1f else 0f,
        tween(if (liveFilm.stopped) 250 else 900, easing = Motion.EaseOut), label = "film-stopped",
    )
    val carrying = filmSaver
    var saverOpaque by remember { mutableStateOf(false) }
    LaunchedEffect(vm.screensaverVisible, carrying) {
        saverOpaque = when {
            !vm.screensaverVisible -> false
            carrying -> false
            else -> {
                delay(1_100)
                true
            }
        }
    }
    val toSaver = remember { Animatable(0f) }
    LaunchedEffect(carrying) {
        when {
            reduced -> toSaver.snapTo(if (carrying) 1f else 0f)
            carrying -> toSaver.animateTo(1f, tween(2000, easing = Motion.EaseInOut))
            else -> toSaver.animateTo(0f, tween(650, easing = Motion.EaseOut))
        }
    }
    val clockToSaver = remember { Animatable(0f) }
    LaunchedEffect(carrying) {
        when {
            reduced -> clockToSaver.snapTo(if (carrying) 1f else 0f)
            carrying -> clockToSaver.animateTo(1f, tween(2000, easing = Motion.EaseInOut))
            else -> clockToSaver.animateTo(0f, tween(CLOCK_BACK_MS, easing = Motion.EaseInOut))
        }
    }

    val scroll = remember { Animatable(0f) }
    var dragged by remember { mutableStateOf(false) }
    val movingNow by rememberUpdatedState(moving)

    fun focusApp(index: Int) {
        val app = apps.getOrNull(index.coerceIn(0, (apps.size - 1).coerceAtLeast(0))) ?: return
        runCatching { requester(app.key).requestFocus() }
    }

    LaunchedEffect(vm.loaded, overlay, vm.screensaverVisible, kidsLock) {
        if (!vm.loaded || overlay != Overlay.None || vm.screensaverVisible || kidsLock != null) return@LaunchedEffect
        withFrameNanos { }
        val wanted = focusAfterOverlay
        focusAfterOverlay = null
        if (wanted != null) { focusedKey = wanted; pillFocused = false }
        val index = apps.indexOfFirst { it.key == focusedKey }
        if (pillFocused && focusedKey != null) runCatching { pillRequester.requestFocus() }
        else focusApp(if (index >= 0) index else if (wanted != null) indexAfterOverlay else lastFocusedIndex)
    }
    LaunchedEffect(overlay, vm.folderApps) {
        val open = (overlay as? Overlay.Folder)?.id ?: (overlay as? Overlay.AppMenu)?.inFolder ?: return@LaunchedEffect
        if (vm.folderApps[open].isNullOrEmpty()) vm.overlay = Overlay.None
    }
    LaunchedEffect(apps) {
        if (focusedKey != null && apps.none { it.key == focusedKey } && overlay == Overlay.None) {
            withFrameNanos { }
            focusApp(lastFocusedIndex)
        }
        moving?.let { withFrameNanos { }; runCatching { requester(it).requestFocus() } }
    }
    LaunchedEffect(moving) {
        val key = moving ?: return@LaunchedEffect
        withFrameNanos { }
        runCatching { requester(key).requestFocus() }
    }
    val windowFocused = LocalWindowInfo.current.isWindowFocused
    LaunchedEffect(windowFocused, vm.homeResetPending, vm.loaded) {
        if (windowFocused && vm.homeResetPending && vm.loaded) {
            withFrameNanos { }
            dragged = false
            focusApp(0)
            vm.homeResetPending = false
        }
    }

    LaunchedEffect(vm.homePressedTick) {
        if (vm.homePressedTick == 0 || !heroFocused) return@LaunchedEffect
        withFrameNanos { }
        heroTimerReset++
        heroFocused = false
        focusApp(0)
        vm.homeResetPending = false
    }

    BackHandler(enabled = overlay == Overlay.None && moving == null) {
        if (heroFocused) {
            heroTimerReset++
            heroFocused = false
            focusApp(if (focusedIndex >= 0) focusedIndex else lastFocusedIndex)
        } else {
            val scrolled = dragged && scroll.value > 1f
            dragged = false
            if (focusedRow > 0 || scrolled) focusApp(focusedIndex.coerceAtLeast(0) % columns)
            else if (AerialSettings.backStartsScreensaver) onStartScreensaver()
        }
    }

    BoxWithConstraints(
        Modifier
            .fillMaxSize()
            .onPreviewKeyEvent { e ->
                if (e.nativeKeyEvent.keyCode != NativeKeyEvent.KEYCODE_BACK) dragged = false
                if (moving != null) {
                    val code = e.nativeKeyEvent.keyCode
                    if (e.type != KeyEventType.KeyDown) return@onPreviewKeyEvent code != NativeKeyEvent.KEYCODE_HOME
                    when (code) {
                        NativeKeyEvent.KEYCODE_DPAD_LEFT -> vm.moveBy(-1)
                        NativeKeyEvent.KEYCODE_DPAD_RIGHT -> vm.moveBy(1)
                        NativeKeyEvent.KEYCODE_DPAD_UP -> vm.moveBy(-columns)
                        NativeKeyEvent.KEYCODE_DPAD_DOWN -> vm.moveBy(columns)
                        NativeKeyEvent.KEYCODE_BACK, NativeKeyEvent.KEYCODE_DPAD_CENTER,
                        NativeKeyEvent.KEYCODE_ENTER, NativeKeyEvent.KEYCODE_NUMPAD_ENTER -> vm.endMove()
                        else -> return@onPreviewKeyEvent false
                    }
                    return@onPreviewKeyEvent true
                }
                if (e.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                when (e.nativeKeyEvent.keyCode) {
                    NativeKeyEvent.KEYCODE_MENU -> {
                        if (overlay == Overlay.None && !pillFocused && focusedIndex >= 0) return@onPreviewKeyEvent false
                        if (overlay is Overlay.Folder) return@onPreviewKeyEvent false
                        vm.overlay = if (overlay is Overlay.ControlCenter) Overlay.None else Overlay.ControlCenter()
                        true
                    }
                    NativeKeyEvent.KEYCODE_SETTINGS -> {
                        if (Restricted.active) return@onPreviewKeyEvent true
                        vm.whenUnlocked {
                            LaunchFallback.arm(SystemProbe.settingsFallbacks(appContext))
                            onOpen(SystemProbe.settingsIntent(appContext))
                        }
                        true
                    }
                    NativeKeyEvent.KEYCODE_TV_INPUT -> {
                        if (Restricted.active && !firmwareInputPanel) return@onPreviewKeyEvent true
                        if (firmwareInputPanel) return@onPreviewKeyEvent false
                        vm.overlay = Overlay.ControlCenter(CcPage.Inputs)
                        true
                    }
                    else -> false
                }
            },
    ) {
        val rows = (apps.size + columns - 1) / columns
        val oneRow = AerialSettings.oneRowHome || rows <= 1
        val inGrid = focusedRow >= if (oneRow) 1 else 2
        val plateNames = AerialSettings.showAllNames && AerialSettings.homePlate
        val peek = AerialSettings.peekNextRow
        val hasPlate = AerialSettings.homePlate
        val largeClock = AerialSettings.largeClock
        val clockRightNow = AerialSettings.clockRight
        val metrics = remember(maxWidth, maxHeight, columns, oneRow, plateNames, peek, hasPlate, largeClock, clockRightNow) {
            GridMetrics(maxWidth, maxHeight, columns, oneRow, plateNames, peek, hasPlate, largeClock, clockRightNow)
        }
        val collapsePx = with(density) { metrics.collapse.toPx() }

        val target = with(density) { metrics.scrollFor(if (inGrid) focusedRow - (metrics.shelfRows - 1) else 0, rows).toPx() }
        val lift by animateFloatAsState(
            with(density) { if (focusedRow > 0 && !inGrid) metrics.shelfLift.toPx() else 0f },
            if (reduced || (focusedRow > 0 && !inGrid)) snap() else spring(dampingRatio = 1f, stiffness = 280f), label = "shelf-lift",
        )
        val maxScroll = with(density) { metrics.scrollFor(rows - 1, rows).toPx() }.coerceAtLeast(0f)
        LaunchedEffect(maxScroll) { scroll.updateBounds(0f, maxScroll) }
        val pastShelf by remember(collapsePx) { derivedStateOf { scroll.value > collapsePx / 2 } }
        val decay = rememberSplineBasedDecay<Float>()
        LaunchedEffect(target, dragged) {
            if (dragged) return@LaunchedEffect
            if (reduced) scroll.snapTo(target)
            else scroll.animateTo(target, spring(dampingRatio = 1f, stiffness = 280f))
        }

        val openFolder = (overlay as? Overlay.Folder)?.id ?: (overlay as? Overlay.AppMenu)?.inFolder
        val hiddenOpen = overlay is Overlay.HiddenApps
        val ccOpen = overlay is Overlay.ControlCenter
        var sheetIn by remember { mutableStateOf(false) }
        var sheetWarm by remember { mutableStateOf(false) }
        val backdropFrost by animateFloatAsState(
            if (hiddenOpen) 1f else 0f,
            tween(320, easing = Motion.EaseOut), label = "backdrop-frost",
        )
        val backdropVeil by animateFloatAsState(
            if (ccOpen) 1f else 0f,
            tween(320, easing = Motion.EaseOut), label = "backdrop-veil",
        )
        val homeLayer = rememberGraphicsLayer()
        var homeShot by remember { mutableStateOf<ImageBitmap?>(null) }
        LaunchedEffect(ccOpen) {
            homeShot = null
            if (!ccOpen || Build.VERSION.SDK_INT < Build.VERSION_CODES.N) return@LaunchedEffect
            delay(HOME_SHOT_AFTER_MS)
            while (true) {
                homeShot = runCatching { homeLayer.toImageBitmap() }.getOrNull()
                delay(HOME_SHOT_EVERY_MS)
            }
        }

        val ambientApp = apps.getOrNull(focusedIndex) ?: apps.firstOrNull()

        val dragState = rememberDraggableState { delta ->
            dragged = true
            scope.launch(start = CoroutineStart.UNDISPATCHED) { scroll.snapTo(scroll.value - delta) }
        }
        val previewActive = vm.resumed && !vm.screensaverVisible && Wallpapers.sourceInput == null &&
            isDockApp && focusedIndex >= 0 && apps.getOrNull(focusedIndex)?.source != null
        LaunchedEffect(previewActive) {
            filmCover.snapTo(0f)
        }
        val filmMoves = vm.filmFront && !vm.screenOff && overlay == Overlay.None && !vm.screensaverVisible && !pastShelf &&
            !inGrid && moving == null
        val sourceInput = Wallpapers.sourceInput
            ?: if (previewActive) apps.getOrNull(focusedIndex)?.source?.id else null
        val filmStandsIn = overlay == Overlay.None || overlay is Overlay.ControlCenter || overlay is Overlay.Wallpaper || overlay is Overlay.SupportAuthor ||
            (overlay is Overlay.AppMenu && overlay.inFolder == null)
        when {
            !previewActive && (focusBg == null || shelfCardsData) && Wallpapers.selectedId == Wallpapers.LIVE -> LiveWallpaper(
                moving = filmMoves && focusedRow == 0,
                keep = vm.filmFront && (!vm.screensaverVisible || filmSaver),
                cover = filmCover,
                hold = filmSaver && vm.filmFront,
                standIn = filmStandsIn,
                panel = overlay != Overlay.None,
                otherFormatSaver = vm.screensaverVisible && !filmSaver && Wallpapers.screensaver == ScreensaverMode.Aerial &&
                    !AerialFormats.screensaverCarriesWallpaper(appContext),
                lastInputAt = { vm.lastInputAt },
                live = liveFilm,
            )
            !previewActive && (focusBg == null || shelfCardsData) && Wallpapers.isVideo() -> key(Wallpapers.selectedId) {
                VideoWallpaper(
                    moving = filmMoves && focusedRow == 0,
                    keep = vm.filmFront && (!vm.screensaverVisible || filmSaver),
                    hold = filmSaver && vm.filmFront,
                    home = homeVideo,
                    standIn = filmStandsIn,
                    lastInputAt = vm.lastInputAt,
                    cover = filmCover,
                    behindApp = !vm.filmFront,
                )
            }
            sourceInput != null -> SourceWallpaper(sourceInput, show = vm.resumed && !vm.screensaverVisible, cover = filmCover)
        }
        val shelfOverlayHidden = overlay != Overlay.None && overlay !is Overlay.ControlCenter && openFolder == null
        val shelfAway = shelfOverlayHidden || vm.screensaverVisible || moving != null || inGrid
        LaunchedEffect(shelfAway) { shelfHost.shelf.away(shelfAway) }
        val heroVisible = Wallpapers.selectedId == Wallpapers.TRENDING && TmdbTrending.hasContent &&
            overlay == Overlay.None && !Wallpapers.moves() && moving == null && !inGrid && !previewActive
        // Composition gate for the hero itself: same as heroVisible but
        // WITHOUT !inGrid, WITHOUT the overlay check, and WITHOUT
        // !previewActive. When the user goes to the 2nd/3rd app row,
        // inGrid turns true and heroVisible drops the HeroRow from the
        // tree, which destroys the WebView -- coming back then reloads
        // the trailer from scratch and every later title is slow too.
        // Same when an overlay (Control Center) opens, and same when a
        // dock signal source is focused and its live preview shows: the
        // video must pause in place, not disappear. Keeping it composed
        // lets the video stay paused and resume on return instead of
        // reloading. The hero fades out while in the grid / preview
        // (HeroRow alpha) so the frosted backdrop / live preview shows.
        val heroComposed = Wallpapers.selectedId == Wallpapers.TRENDING && TmdbTrending.hasContent &&
            !Wallpapers.moves() && moving == null
        LaunchedEffect(heroComposed) {
            if (!heroComposed && trailerPlaying) trailerPlaying = false
        }
        // Pause the trailer (never destroy it) whenever the hero is not
        // the thing in front: deep in the app grid, an overlay open, the
        // app itself in the background (user inside another app), or a
        // dock signal source focused with its live preview showing.
        // Closing the overlay / coming back to the desktop resumes it
        // in place, no re-focus needed.
        val trailerPaused = inGrid || overlay != Overlay.None || !vm.resumed || previewActive || vm.screensaverVisible
        val shelfHasCards = TopShelfContent.shelfEnabled(appContext) && shelfCardsData &&
            !Wallpapers.moves() && !Wallpapers.isTrending() && !Wallpapers.isSource() &&
            !shelfOverlayHidden && !vm.screensaverVisible && moving == null && !inGrid
        // Top Shelf weather preview: the weather tile has no Top Shelf cards,
        // so the area above the Dock would stay empty. Show the top half of
        // the weather page there instead (user decision 2026-12-03) — same
        // data, same components, no new fetch path. The shelf owns the area
        // only while the tile is focused; anything else focused (or an
        // overlay, the screensaver, a move, the grid, a moving wallpaper, a
        // trending wallpaper, Top Shelf off, no data) leaves the old
        // behaviour alone.
        // Narrow recomposition (user 2026-12-06): HomeScreen reads only
        // Weather.hasPageData, never pageData itself. The flag flips
        // false -> true once, on the first load, and stays true, so a
        // refresh that only replaces the data object does not recompose
        // HomeScreen at all — only WeatherShelf, which reads pageData
        // internally, re-runs. Visibility conditions are unchanged.
        val weatherShelfVisible = TopShelfContent.shelfEnabled(appContext) &&
            inDockRow && focusedKey == WEATHER_TILE_KEY &&
            !Wallpapers.moves() && !Wallpapers.isTrending() && !Wallpapers.isSource() &&
            !shelfOverlayHidden && !vm.screensaverVisible && moving == null && !inGrid &&
            Weather.hasPageData && !Weather.pageKeyMissing
        val musicStageActive = TopShelfContent.shelfEnabled(appContext) &&
            inDockRow && focusedKey != null && MusicNowPlaying.isActiveFor(focusedKey) &&
            !Wallpapers.moves() && !Wallpapers.isTrending() && !Wallpapers.isSource() &&
            !shelfOverlayHidden && moving == null && !inGrid
        val musicShelfVisible = musicStageActive && !vm.screensaverVisible
        val focusedFolderId = if (inDockRow) apps.getOrNull(focusedIndex)?.folder?.id else null
        val focusedFolderApps = remember(focusedFolderId, vm.folderApps) {
            focusedFolderId?.let { vm.folderApps[it] }.orEmpty()
        }
        val folderShelfVisible = TopShelfContent.shelfEnabled(appContext) &&
            focusedFolderId != null && focusedFolderApps.isNotEmpty() &&
            openFolder == null &&
            !Wallpapers.moves() && !Wallpapers.isTrending() && !Wallpapers.isSource() &&
            !shelfOverlayHidden && !vm.screensaverVisible && moving == null && !inGrid &&
            !musicShelfVisible
        val smartHomeShelfVisible = TopShelfContent.shelfEnabled(appContext) &&
            inDockRow && focusedKey == SMART_HOME_TILE_KEY &&
            !Wallpapers.moves() && !Wallpapers.isTrending() && !Wallpapers.isSource() &&
            !shelfOverlayHidden && !vm.screensaverVisible && moving == null && !inGrid &&
            !musicShelfVisible
        // Focus for the weather shelf (user 2026-12-06: the panel is
        // out of the up/down chain): the shelf is display-only, so
        // there is no panel requester and no onOpen callback — the
        // tile's UP goes straight to the status capsule, the
        // capsule's DOWN comes straight back to the tile, and ENTER
        // on the tile itself opens the full page (see the tile's
        // onClick below). Nothing here needs remembering.
        val shelfUp = shelfHasCards
        val dockSlide by animateFloatAsState(
            targetValue = if (heroFocused) with(density) { (metrics.screenH - metrics.topRowY + 30.dp).toPx() } else 0f,
            animationSpec = if (reduced) snap() else tween(durationMillis = if (heroFocused) 500 else 450, easing = Motion.Ease),
            label = "hero-dock-slide",
        )
        val dotsBottomInset = metrics.screenH - metrics.topRowY
        val dotsShift by animateDpAsState(
            targetValue = if (heroFocused) dotsBottomInset - 10.dp + HeroRestLift else 0.dp,
            animationSpec = if (reduced) snap() else tween(durationMillis = if (heroFocused) 500 else 450, easing = Motion.Ease),
            label = "hero-dots-shift",
        )
        // While a trailer is playing only the logo stays on screen, so the
        // Page dots show in full-screen hero mode (fading out while a trailer plays);
        // on the Dock, the Apple TV-style "向上进入全屏幕" chevron prompt takes that spot.
        val dotsAlpha by animateFloatAsState(
            targetValue = if (heroFocused && !trailerPlaying) 1f else 0f,
            animationSpec = if (reduced) snap() else tween(durationMillis = 400, easing = Motion.Ease),
            label = "hero-dots-alpha",
        )
        val showUpFullscreenHint = heroVisible &&
            !heroFocused &&
            !vm.screensaverVisible &&
            com.acplus.tv.tmdb.TmdbPosterWall.hasKey(appContext)
        val upHintAlpha by animateFloatAsState(
            targetValue = if (showUpFullscreenHint) 1f else 0f,
            animationSpec = if (reduced) snap() else tween(durationMillis = 320, easing = Motion.Ease),
            label = "hero-up-hint-alpha",
        )
        // Advance to the next hero slide. Shared by the 8s auto-advance and
        // by the trailer-ended callback, so a finished trailer moves on.
        val advance: () -> Unit = {
            val count = TmdbTrending.items.size
            if (count > 0) {
                heroDir = 1
                TmdbTrending.currentIndex = (TmdbTrending.currentIndex + 1) % count
            }
        }
        var trailerFallbackLoading by remember { mutableStateOf(false) }
        var trailerUserPaused by remember { mutableStateOf(false) }
        val slideStartedAt = remember(
            heroVisible,
            heroTimerReset,
            TmdbTrending.currentIndex,
            vm.resumed,
            vm.screensaverVisible,
            heroFocused,
            trailerUserPaused,
        ) { android.os.SystemClock.elapsedRealtime() }
        LaunchedEffect(
            heroVisible,
            heroTimerReset,
            TmdbTrending.currentIndex,
            vm.resumed,
            vm.screensaverVisible,
            trailerPlaying,
            trailerUserPaused,
            trailerFallbackLoading,
            heroFocused,
        ) {
            if (!heroVisible || !vm.resumed || vm.screensaverVisible) return@LaunchedEffect
            if (trailerPlaying || trailerUserPaused) return@LaunchedEffect
            if (trailerFallbackLoading) {
                delay(10_000)
                advance()
                return@LaunchedEffect
            }
            val elapsed = android.os.SystemClock.elapsedRealtime() - slideStartedAt
            val remaining = (8_000L - elapsed).coerceAtLeast(0L)
            if (remaining > 0L) delay(remaining)
            advance()
        }
        LaunchedEffect(TmdbTrending.currentIndex, heroVisible, vm.resumed, vm.screensaverVisible) {
            if (!heroVisible || !vm.resumed || vm.screensaverVisible) return@LaunchedEffect
            Wallpapers.refreshTrendingStill(TmdbTrending.currentIndex)
        }
        LaunchedEffect(TmdbTrending.items.size) {
            val count = TmdbTrending.items.size
            if (count > 0 && TmdbTrending.currentIndex >= count) {
                heroDir = 0
                TmdbTrending.currentIndex = 0
            }
        }
        Box(
            Modifier
                .fillMaxSize()
                .onPreviewKeyEvent { e ->
                    if (e.type != KeyEventType.KeyDown) return@onPreviewKeyEvent false
                    if (heroFocused && !heroVisible && overlay == Overlay.None) heroFocused = false
                    if (heroFocused) {
                        when (e.nativeKeyEvent.keyCode) {
                            NativeKeyEvent.KEYCODE_DPAD_UP -> {
                                heroTimerReset++
                                heroFocused = false
                                runCatching { pillRequester.requestFocus() }
                                return@onPreviewKeyEvent true
                            }
                            NativeKeyEvent.KEYCODE_DPAD_DOWN -> {
                                heroTimerReset++
                                heroFocused = false
                                focusApp(if (focusedIndex >= 0) focusedIndex else lastFocusedIndex)
                                return@onPreviewKeyEvent true
                            }
                            NativeKeyEvent.KEYCODE_DPAD_LEFT -> {
                                val count = TmdbTrending.items.size
                                if (count > 0) {
                                    heroDir = -1
                                    TmdbTrending.currentIndex = (TmdbTrending.currentIndex - 1 + count) % count
                                    if (count > 1) Sounds.step() else Sounds.limit()
                                }
                                heroTimerReset++
                                return@onPreviewKeyEvent true
                            }
                            NativeKeyEvent.KEYCODE_DPAD_RIGHT -> {
                                val count = TmdbTrending.items.size
                                if (count > 0) {
                                    heroDir = 1
                                    TmdbTrending.currentIndex = (TmdbTrending.currentIndex + 1) % count
                                    if (count > 1) Sounds.step() else Sounds.limit()
                                }
                                heroTimerReset++
                                return@onPreviewKeyEvent true
                            }
                            else -> return@onPreviewKeyEvent false
                        }
                    }
                    if (heroVisible && isDockApp && e.nativeKeyEvent.keyCode == NativeKeyEvent.KEYCODE_DPAD_UP) {
                        Sounds.focusMoved()
                        heroTimerReset++
                        heroFocused = true
                        return@onPreviewKeyEvent true
                    }
                    val focusedCard = shelfHost.shelf.view().findFocus()
                    when (e.nativeKeyEvent.keyCode) {
                        NativeKeyEvent.KEYCODE_DPAD_LEFT,
                        NativeKeyEvent.KEYCODE_DPAD_RIGHT -> {
                            if (focusedCard == null) return@onPreviewKeyEvent false
                            val dir = if (e.nativeKeyEvent.keyCode == NativeKeyEvent.KEYCODE_DPAD_LEFT)
                                android.view.View.FOCUS_LEFT else android.view.View.FOCUS_RIGHT
                            val parent = focusedCard.parent as? android.view.ViewGroup
                            val next = runCatching { parent?.focusSearch(focusedCard, dir) }.getOrNull()
                            if (next != null && next != focusedCard) {
                                runCatching { next.requestFocus() }
                            }
                            true
                        }
                        NativeKeyEvent.KEYCODE_DPAD_UP -> {
                            if (!shelfHasCards || overlay != Overlay.None) return@onPreviewKeyEvent false
                            if (focusedCard != null) false
                            else {
                                val entry = shelfHost.shelf.cardsEntry()
                                if (entry != null) {
                                    runCatching { entry.requestFocus() }
                                    true
                                } else false
                            }
                        }
                        else -> false
                    }
                }
                .draggable(
                    dragState,
                    Orientation.Vertical,
                    enabled = gridEnabled && rows > 1,
                    onDragStopped = { velocity ->
                        if (!reduced) scroll.animateDecay(-velocity, decay)
                    },
                )
                .pointerInput(Unit) { detectTapGestures { if (movingNow != null) vm.endMove() } }
                .graphicsLayer {
                    alpha = if (backdropFrost > 0.999f || homeShot != null || saverOpaque) 0f else 1f
                }
                .drawWithContent {
                    if (ccOpen && Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
                        homeLayer.record { this@drawWithContent.drawContent() }
                        drawLayer(homeLayer)
                    } else if (sheetIn) {
                        clipRect(bottom = size.height - SheetCovers.toPx()) { this@drawWithContent.drawContent() }
                    } else drawContent()
                },
        ) {
            val plate = if (apps.isEmpty() || !AerialSettings.homePlate) null else with(density) {
                val second = if (metrics.shelfRows > 1) metrics.shelfSecond else 0.dp
                Rect(
                    (metrics.margin - PlatePadH).toPx(),
                    (metrics.topRowY - PlatePadV).toPx(),
                    (metrics.margin + metrics.pitchX * (columns - 1) + metrics.tileW + PlatePadH).toPx(),
                    (metrics.topRowY + metrics.tileH + PlatePadV + metrics.firstGap + second).toPx(),
                )
            }
            LaunchedEffect(Wallpapers.selectedId) { filmCover.snapTo(0f) }
            val pictureClip = remember(Wallpapers.backdrop) { Wallpapers.livePictureSpot()?.first }
            val clip = if (Wallpapers.selectedId == Wallpapers.LIVE) liveFilm.film?.id ?: pictureClip else null
            LaunchedEffect(clip) { Wallpapers.showClipGlass(clip) }
            val clipGlass = Wallpapers.clipGlass?.takeIf { it.first == clip }?.second
            HomeBackground(
                backdrop = when {
                    musicStageActive -> MusicNowPlaying.frostedBackdrop
                    inDockRow && !shelfCardsData -> focusBgShown
                        ?: if (focusedKey?.let { AppBackgrounds.has(it) } == true) null
                        else (Wallpapers.backdrop ?: ambientApp?.art?.backdrop)
                    else -> Wallpapers.backdrop ?: ambientApp?.art?.backdrop
                },
                middle = if (Wallpapers.moves() || Wallpapers.isSource()) { {} } else { {
                    val shelfPlateTop = if (AerialSettings.homePlate) metrics.topRowY - PlatePadV else metrics.topRowY - 8.dp
                    LaunchedEffect(shelfPlateTop) { shelfHost.shelf.setPlateTop(shelfPlateTop.value) }
                    ShelfHostView(shelfHost, enabled = gridEnabled)
                    if (weatherShelfVisible) {
                        // WeatherShelf reads Weather.pageData itself (user
                        // 2026-12-06 narrow recomposition); HomeScreen
                        // never reads it, so a refresh re-runs only the
                        // Shelf, not the whole desktop.
                        WeatherShelf(
                            // Y of the Dock plate top: the Shelf
                            // fills down to 16dp above it (user
                            // 2026-12-06, TV photo: 94.5dp of dead
                            // space below the AQI bar).
                            plateTop = metrics.topRowY - PlatePadV,
                            // No own background in Top Shelf mode (user
                            // decision 2026-12-04): the shelf is
                            // transparent, the focused app's own
                            // background shows through. Display-only
                            // (user 2026-12-06): no onOpen, no focus
                            // wiring — the tile opens the page itself.
                        )
                    }
                    androidx.compose.animation.AnimatedVisibility(
                        visible = musicShelfVisible,
                        enter = androidx.compose.animation.fadeIn(tween(380)),
                        exit = androidx.compose.animation.fadeOut(tween(260)),
                    ) {
                        MusicNowPlayingShelf(
                            plateTop = metrics.topRowY - PlatePadV,
                            playPauseRequester = musicPlayPauseRequester,
                            seekRequester = musicSeekRequester,
                            onExitUp = { pillRequester.requestFocus() },
                            onExitDown = { focusedKey?.let { requester(it).requestFocus() } },
                            enabled = gridEnabled,
                        )
                    }
                    androidx.compose.animation.AnimatedVisibility(
                        visible = folderShelfVisible,
                        enter = androidx.compose.animation.fadeIn(tween(300)),
                        exit = androidx.compose.animation.fadeOut(tween(220)),
                    ) {
                        val activeFolderId = focusedFolderId
                        if (activeFolderId != null) {
                            FolderTopShelfCarousel(
                                folderId = activeFolderId,
                                apps = focusedFolderApps,
                                plateTop = metrics.topRowY - PlatePadV,
                                focusRequester = folderCarouselRequester,
                                enabled = gridEnabled,
                                autoPlay = vm.resumed && !vm.screensaverVisible && overlay == Overlay.None,
                                onExitUp = { runCatching { pillRequester.requestFocus() } },
                                onExitDown = { focusedKey?.let { runCatching { requester(it).requestFocus() } } },
                                onLaunchApp = { entry ->
                                    when (entry.key) {
                                        WEATHER_TILE_KEY -> vm.overlay = Overlay.Weather
                                        STORE_TILE_KEY -> vm.overlay = Overlay.QuickStore
                                        SMART_HOME_TILE_KEY -> vm.overlay = Overlay.SmartHome
                                        VOICE_TILE_KEY -> com.acplus.tv.voice.VoiceAssistant.toggleSession()
                                        else -> onLaunch(entry, null)
                                    }
                                },
                            )
                        }
                    }
                    androidx.compose.animation.AnimatedVisibility(
                        visible = smartHomeShelfVisible,
                        enter = androidx.compose.animation.fadeIn(tween(300)),
                        exit = androidx.compose.animation.fadeOut(tween(220)),
                    ) {
                        com.acplus.tv.smarthome.SmartHomeHeroStage(
                            plateTop = metrics.topRowY - PlatePadV,
                            focusRequester = smartHomeHeroRequester,
                            enabled = gridEnabled,
                            active = smartHomeShelfVisible && vm.resumed && !vm.screensaverVisible && overlay == Overlay.None,
                            onExitUp = { runCatching { pillRequester.requestFocus() } },
                            onExitDown = { focusedKey?.let { runCatching { requester(it).requestFocus() } } },
                            onOpenFullPanel = {
                                focusAfterOverlay = SMART_HOME_TILE_KEY
                                indexAfterOverlay = focusedIndex
                                vm.overlay = Overlay.SmartHome
                            },
                        )
                    }
                } },
                hero = {
                    if (heroComposed) {
                        HeroRow(
                            items = TmdbTrending.items,
                            index = TmdbTrending.currentIndex.coerceIn(0, (TmdbTrending.items.size - 1).coerceAtLeast(0)),
                            dir = heroDir,
                            focused = heroFocused,
                            focusRequester = heroRequester,
                            bottomInset = metrics.screenH - metrics.topRowY,
                            modifier = Modifier.fillMaxSize(),
                            inGrid = inGrid,
                            previewActive = previewActive,
                            paused = trailerPaused,
                            resumed = vm.resumed,
                            screensaverVisible = vm.screensaverVisible,
                            online = vm.network.kind != com.acplus.tv.system.NetKind.Offline,
                            onTrailerPlayingChanged = { playing ->
                                trailerPlaying = playing
                            },
                            onTrailerEnded = { advance() },
                            onTrailerFallbackLoadingChanged = { trailerFallbackLoading = it },
                            onTrailerUserPausedChanged = { trailerUserPaused = it },
                        )
                    } else if (Wallpapers.isTrending() && TmdbTrending.items.isEmpty() && !inGrid && !previewActive && !com.acplus.tv.tmdb.TmdbPosterWall.hasKey(appContext)) {
                        Box(
                            Modifier
                                .fillMaxSize()
                                .padding(bottom = metrics.screenH - metrics.topRowY),
                            contentAlignment = Alignment.Center,
                        ) {
                            BasicText(
                                text = stringResource(R.string.ss_tmdb_no_key),
                                style = Type.LargeTitle.copy(color = Color.White.copy(alpha = 0.85f)),
                            )
                        }
                    }
                },
                frosted = when {
                    musicStageActive && MusicNowPlaying.frostedBackdrop != null -> MusicNowPlaying.frostedBackdrop
                    inDockRow && !shelfCardsData -> focusBgFrostedShown ?: Wallpapers.frosted.takeIf { Wallpapers.backdrop != null }
                    else -> Wallpapers.frosted.takeIf { Wallpapers.backdrop != null }
                },
                plate = plate,
                scroll = { scroll.value },
                plateSlide = { dockSlide },
                collapse = collapsePx,
                cover = { maxOf(filmCover.value, trailerCover) },
                shadeMoving = sourceInput != null,
                filmStopped = { filmStopped },
                toSaver = { toSaver.value },
                filmGlass = (Wallpapers.filmFrost ?: Wallpapers.frosted).takeIf { !musicShelfVisible && Wallpapers.moves() && Wallpapers.backdrop != null },
                lift = { lift },
                wallpaper = when {
                    musicShelfVisible -> "music:${MusicNowPlaying.activePackage}"
                    inDockRow && focusBgShown != null && !shelfCardsData -> "appbg:${focusBgShownKey ?: focusedKey}"
                    else -> Wallpapers.selectedId
                },
                glassAwaitsStop = Wallpapers.selectedId == Wallpapers.LIVE && clipGlass == null,
                gridGlass = clipGlass,
            )

            if (heroVisible) {
                val dotIndex = TmdbTrending.currentIndex.coerceIn(0, (TmdbTrending.items.size - 1).coerceAtLeast(0))
                HeroDots(
                    TmdbTrending.items.size,
                    dotIndex,
                    Modifier.align(Alignment.BottomCenter).padding(bottom = dotsBottomInset + 12.dp + HeroRestLift).offset(y = dotsShift).graphicsLayer { alpha = dotsAlpha },
                )
                if (upHintAlpha > 0.01f) {
                    Column(
                        horizontalAlignment = Alignment.CenterHorizontally,
                        modifier = Modifier
                            .align(Alignment.BottomCenter)
                            .padding(bottom = dotsBottomInset + PlatePadV + 10.dp)
                            .graphicsLayer {
                                alpha = upHintAlpha
                                translationY = (-scroll.value + dockSlide * 0.35f)
                            },
                    ) {
                        val chevronBmp = remember(appContext) {
                            android.graphics.BitmapFactory.decodeResource(
                                appContext.resources,
                                R.drawable.ic_chevron_compact_up,
                            )?.let { src ->
                                val pad = 12
                                val out = android.graphics.Bitmap.createBitmap(
                                    src.width + pad * 2,
                                    src.height + pad * 2,
                                    android.graphics.Bitmap.Config.ARGB_8888,
                                )
                                val canvas = android.graphics.Canvas(out)
                                val blurPaint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
                                    maskFilter = android.graphics.BlurMaskFilter(6f, android.graphics.BlurMaskFilter.Blur.NORMAL)
                                }
                                val offset = IntArray(2)
                                val mask = runCatching { src.extractAlpha(blurPaint, offset) }.getOrNull()
                                if (mask != null) {
                                    val shadowPaint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
                                        color = android.graphics.Color.argb(145, 0, 0, 0)
                                    }
                                    canvas.drawBitmap(mask, pad + offset[0].toFloat(), pad + offset[1].toFloat() + 3f, shadowPaint)
                                    mask.recycle()
                                }
                                val fgPaint = android.graphics.Paint(android.graphics.Paint.FILTER_BITMAP_FLAG).apply {
                                    alpha = (0.64f * 255).roundToInt()
                                }
                                canvas.drawBitmap(src, pad.toFloat(), pad.toFloat(), fgPaint)
                                src.recycle()
                                out.asImageBitmap()
                            }
                        }
                        if (chevronBmp != null) {
                            androidx.compose.foundation.Image(
                                bitmap = chevronBmp,
                                contentDescription = null,
                                filterQuality = androidx.compose.ui.graphics.FilterQuality.High,
                                modifier = Modifier.size(width = 37.5.dp, height = 16.dp),
                            )
                        }
                        Spacer(Modifier.height(1.dp))
                        BasicText(
                            text = stringResource(R.string.hero_up_fullscreen),
                            style = Type.Caption.copy(
                                fontSize = 13.sp,
                                fontWeight = androidx.compose.ui.text.font.FontWeight.Normal,
                                color = Color.White.copy(alpha = 0.62f),
                                shadow = androidx.compose.ui.graphics.Shadow(
                                    color = Color.Black.copy(alpha = 0.55f),
                                    offset = androidx.compose.ui.geometry.Offset(0f, 1.5f),
                                    blurRadius = 6f,
                                ),
                            ),
                        )
                    }
                }
            }

            Box(
                Modifier
                    .fillMaxSize()
                    .offset { IntOffset(0, (-scroll.value + dockSlide).roundToInt()) },
            ) {
                val clockRight = AerialSettings.clockRight
                if (AerialSettings.largeClock && !shelfUp && !weatherShelfVisible && !musicShelfVisible && !folderShelfVisible && !heroVisible && !Wallpapers.isTrending() && !inGrid && !previewActive) {
                    ShelfClock(
                        now = now,
                        alignEnd = clockRight,
                        modifier = Modifier
                            .diagLayer("clock")
                            .align(if (clockRight) Alignment.TopEnd else Alignment.TopStart)
                            .padding(horizontal = metrics.margin)
                            .padding(top = metrics.clockY)
                            .graphicsLayer {
                                alpha = (1f - (scroll.value / collapsePx * 1.6f).coerceIn(0f, 1f))
                                compositingStrategy = CompositingStrategy.ModulateAlpha
                            },
                        toSaver = { clockToSaver.value },
                        saving = vm.screensaverVisible,
                        away = carrying,
                    )
                } else if (!clockRight && !shelfUp && !weatherShelfVisible && !musicShelfVisible && !folderShelfVisible && !heroVisible && !Wallpapers.isTrending() && Wallpapers.selectedId != Wallpapers.LIVE && !inGrid && !previewActive) {
                    CornerClock(
                        now = now,
                        modifier = Modifier
                            .diagLayer("clock")
                            .padding(start = metrics.margin, top = 28.dp)
                            .graphicsLayer {
                                alpha = (1f - (scroll.value / collapsePx * 1.6f).coerceIn(0f, 1f))
                                compositingStrategy = CompositingStrategy.ModulateAlpha
                            },
                        toSaver = { toSaver.value },
                        saving = vm.screensaverVisible,
                    )
                }

                val hiddenFrom = when {
                    !oneRow -> columns * 2
                    !peek -> columns
                    else -> Int.MAX_VALUE
                }
                apps.forEachIndexed { index, app ->
                    key(app.key) {
                        val (x, y) = metrics.slot(index, onTop = !inGrid)
                        val slotPx = with(density) { IntOffset(x.roundToPx(), y.roundToPx()) }
                        val slot = animateIntOffsetAsState(
                            slotPx,
                            spring(dampingRatio = 0.86f, stiffness = Spring.StiffnessMediumLow),
                            label = "slot",
                        )
                        val col = index % columns
                        val saverFade = remember(col) { { ((toSaver.value - 0.05f * col) / 0.6f).coerceIn(0f, 1f) } }
                        AppTile(
                            app = app,
                            width = metrics.tileW,
                            height = metrics.tileH,
                            focusRequester = requester(app.key),
                            // Up from the weather tile goes straight to
                            // the status capsule (user 2026-12-06: the
                            // shelf panel is out of the up/down chain);
                            // other tiles keep the default.
                            upRequester = when {
                                app.key == WEATHER_TILE_KEY && weatherShelfVisible -> pillRequester
                                musicShelfVisible && app.key == focusedKey -> musicPlayPauseRequester
                                folderShelfVisible && app.key == focusedKey -> folderCarouselRequester
                                smartHomeShelfVisible && app.key == focusedKey -> smartHomeHeroRequester
                                else -> null
                            },
                            enabled = gridEnabled,
                            moving = moving == app.key,
                            opacity = { 1f - saverFade() },
                            onFocused = {
                                focusedKey = app.key
                                lastFocusedIndex = index
                                pillFocused = false
                            },
                            onClick = { bounds ->
                                val mover = moving
                                if (mover == null) {
                                    // Built-in tiles open their own overlay, not an external app.
                                    if (app.key == WEATHER_TILE_KEY) vm.overlay = Overlay.Weather
                                    else if (app.key == STORE_TILE_KEY) {
                                        focusAfterOverlay = app.key
                                        indexAfterOverlay = index
                                        vm.overlay = Overlay.QuickStore
                                    }
                                    else if (app.key == SMART_HOME_TILE_KEY) {
                                        focusAfterOverlay = app.key
                                        indexAfterOverlay = index
                                        vm.overlay = Overlay.SmartHome
                                    }
                                    else if (app.key == VOICE_TILE_KEY) {
                                        com.acplus.tv.voice.VoiceAssistant.toggleSession()
                                    }
                                    else {
                                        val folder = app.folder
                                        if (folder == null) onLaunch(app, bounds)
                                        else {
                                            focusAfterOverlay = app.key
                                            indexAfterOverlay = index
                                            vm.overlay = Overlay.Folder(folder.id)
                                        }
                                    }
                                }
                                else if (mover == app.key) vm.endMove()
                                else {
                                    vm.moveBy(index - apps.indexOfFirst { it.key == mover })
                                    runCatching { requester(mover).requestFocus() }
                                }
                            },
                            onLongPress = { bounds ->
                                // The weather tile gets the same menu as a real app;
                                // the rows that need a real package are hidden in AppMenu.
                                if (moving == null && !vm.noteHomeLocked()) {
                                    focusAfterOverlay = app.key
                                    indexAfterOverlay = index
                                    vm.overlay = Overlay.AppMenu(app.key, bounds ?: Rect.Zero)
                                }
                            },
                            modifier = Modifier
                                .diagLayer("tiles")
                                .offset { slot.value }
                                .offset { IntOffset(0, -lift.roundToInt()) }
                                .offset { IntOffset(0, (saverFade() * 18.dp.toPx()).roundToInt()) }
                                .then(
                                    if (index >= hiddenFrom) Modifier.graphicsLayer {
                                        alpha = (scroll.value / collapsePx * 2.5f).coerceIn(0f, 1f)
                                        compositingStrategy = CompositingStrategy.ModulateAlpha
                                    } else Modifier,
                                ),
                            rowStart = index % columns == 0,
                            rowEnd = index % columns == columns - 1 || index == apps.lastIndex,
                            showName = plate == null || index >= columns * metrics.shelfRows || plateNames,
                            nameOnPlate = plate != null && index < columns * metrics.shelfRows,
                        )
                    }
                }
            }
        }

        homeShot?.let { shot -> Canvas(Modifier.fillMaxSize()) { drawImage(shot) } }
        PanelBackdrop(Wallpapers.frosted.takeIf { Wallpapers.backdrop != null }, { backdropFrost }, { backdropVeil })

        Row(
            Modifier
                .align(Alignment.TopEnd)
                .padding(top = 28.dp, end = metrics.margin - 14.dp)
                .graphicsLayer { alpha = if (overlay is Overlay.ControlCenter) 0f else 1f },
            verticalAlignment = Alignment.CenterVertically,
        ) {
            if (!AerialSettings.largeClock && AerialSettings.clockRight && !shelfUp && !weatherShelfVisible && !musicShelfVisible && !folderShelfVisible && !heroVisible && !Wallpapers.isTrending() && Wallpapers.selectedId != Wallpapers.LIVE && !inGrid && !previewActive) {
                CornerClock(
                    now = now,
                    modifier = Modifier
                        .diagLayer("clock")
                        .padding(end = 14.dp)
                        .graphicsLayer {
                            alpha = (1f - (scroll.value / collapsePx * 1.6f).coerceIn(0f, 1f))
                            compositingStrategy = CompositingStrategy.ModulateAlpha
                        },
                    toSaver = { toSaver.value },
                    saving = vm.screensaverVisible,
                )
            }
            StatusPill(
                now = now,
                network = vm.network,
                // aerial wallpaper (user 2026-12-06): the capsule also shows time + weather
                showTime = shelfHasCards || heroVisible || previewActive || weatherShelfVisible || musicShelfVisible || folderShelfVisible || smartHomeShelfVisible || (Wallpapers.selectedId == Wallpapers.LIVE && !AerialSettings.largeClock) || (if (dragged) pastShelf else inGrid),
                enabled = gridEnabled && moving == null,
                focusRequester = pillRequester,
                modifier = Modifier
                    .diagLayer("pill")
                    .focusProperties {
                        if (!gridEnabled) return@focusProperties
                        val key = focusedKey
                        if (musicShelfVisible) {
                            down = if (MusicNowPlaying.hasDuration) musicSeekRequester else musicPlayPauseRequester
                        } else if (folderShelfVisible) {
                            down = folderCarouselRequester
                        } else if (smartHomeShelfVisible) {
                            down = smartHomeHeroRequester
                        } else if (key != null && apps.indexOfFirst { it.key == key } in 0 until columns) {
                            down = requester(key)
                        }
                    }
                    .onPreviewKeyEvent { e ->
                        if (e.type == KeyEventType.KeyDown &&
                            e.nativeKeyEvent.keyCode == NativeKeyEvent.KEYCODE_DPAD_DOWN
                        ) {
                            // Weather shelf (user 2026-12-06): the panel
                            // is out of the chain, so DOWN from the
                            // capsule is NOT intercepted here — it falls
                            // through to the focusProperties above, whose
                            // down = requester(focusedKey) returns
                            // straight to the weather tile (focusedKey
                            // still names it: nothing clears it while
                            // the capsule is focused). Focus only, never
                            // launching anything.
                            if (heroVisible) {
                                heroTimerReset++
                                heroFocused = true
                                true
                            } else {
                                false
                            }
                        } else {
                            false
                        }
                    }
                    .graphicsLayer {
                        alpha = 1f - (toSaver.value * 2f).coerceIn(0f, 1f)
                        compositingStrategy = CompositingStrategy.ModulateAlpha
                    },
                onFocused = { gained ->
                    if (gained) {
                        if (heroFocused) heroTimerReset++
                        heroFocused = false
                        if (focusedKey == null) {
                            if (apps.isNotEmpty()) focusApp(0)
                        } else {
                            pillFocused = true
                        }
                    }
                },
                onClick = {
                    (shelfHost.shelf.view() as? android.view.ViewGroup)?.descendantFocusability =
                        android.view.ViewGroup.FOCUS_BLOCK_DESCENDANTS
                    pillFocused = true
                    vm.overlay = Overlay.ControlCenter()
                },
            )
        }

        LaunchedEffect(vm.resumed, vm.screensaverVisible, trailerPlaying, vm.overlay) {
            com.acplus.tv.voice.VoiceAssistant.setHomeIdleForHandsFree(
                vm.resumed && !vm.screensaverVisible && !trailerPlaying && vm.overlay == Overlay.None,
            )
        }
        com.acplus.tv.voice.VoiceOverlay(
            modifier = Modifier.align(Alignment.BottomCenter),
        )

        AnimatedVisibility(
            visible = moving != null,
            enter = fadeIn(tween(200, easing = Motion.EaseOut)) + slideInVertically(tween(260, easing = Motion.EaseOut)) { it / 2 },
            exit = fadeOut(tween(150, easing = Motion.EaseOut)) + slideOutVertically(tween(150, easing = Motion.EaseOut)) { it / 2 },
            modifier = Modifier.align(Alignment.BottomCenter).padding(bottom = 28.dp),
        ) {
            val touch = LocalConfiguration.current.touchscreen != Configuration.TOUCHSCREEN_NOTOUCH
            BasicText(
                stringResource(if (touch) R.string.move_hint_touch else R.string.move_hint),
                style = Type.Body,
                modifier = Modifier
                    .liquidGlass(20.dp)
                    .height(40.dp)
                    .padding(horizontal = 20.dp, vertical = 10.dp),
            )
        }

        // Once per process, while Home is idle: Control Center, then Personalize, drawn for a few
        // frames, nearly transparent, so that their first opening is not their first draw (see
        // ControlCenter, WallpaperSheet).
        var ccWarm by remember { mutableStateOf(false) }
        LaunchedEffect(vm.loaded) {
            if (!vm.loaded || ControlCenterWarmed.done) return@LaunchedEffect
            while (true) {
                delay(CC_WARM_AFTER_MS)
                val idle = SystemClock.uptimeMillis() - vm.lastInputAt > CC_WARM_AFTER_MS
                if (idle && vm.overlay == Overlay.None && !vm.screensaverVisible && vm.resumed) break
            }
            ControlCenterWarmed.done = true
            ccWarm = true
            repeat(3) { withFrameNanos { } }
            ccWarm = false
            withFrameNanos { }
            if (vm.overlay != Overlay.None) return@LaunchedEffect
            sheetWarm = true
            repeat(3) { withFrameNanos { } }
            sheetWarm = false
        }
        ControlCenter(
            visible = overlay is Overlay.ControlCenter,
            page = (overlay as? Overlay.ControlCenter)?.page ?: CcPage.Main,
            vm = vm,
            now = now,
            onOpen = { vm.overlay = Overlay.None; onOpen(it) },
            onClose = { vm.overlay = Overlay.None },
            warm = ccWarm,
            onShelf = !pastShelf,
            focusInputSettings = (overlay as? Overlay.ControlCenter)?.focusInputSettings == true,
            focus = (overlay as? Overlay.ControlCenter)?.focus ?: ControlCenterFocus.Default,
        )

        WeatherPage(
            visible = overlay is Overlay.Weather,
            // Opened full-screen page: it covers the Dock (user decision
            // 2026-12-03), so only a small bottom margin is needed. The
            // Top Shelf "Dock visible" rule is a separate path (HeroRow
            // bottomInset, line 810) and is untouched here.
            dockAvoidDp = 8.dp,
            onDismiss = { vm.overlay = Overlay.None },
        )

        FolderView(
            name = openFolder?.let { id -> apps.firstOrNull { it.folder?.id == id }?.label },
            apps = openFolder?.let { vm.folderApps[it] }.orEmpty(),
            visible = openFolder != null,
            enabled = overlay is Overlay.Folder,
            tileW = metrics.tileW,
            tileH = metrics.tileH,
            gap = metrics.gap,
            columns = columns,
            // A tap on the weather tile inside a folder opens the page, just
            // like a tap on the grid; launching it as an app would fail.
            onLaunch = { app, bounds ->
                if (app.key == WEATHER_TILE_KEY) vm.overlay = Overlay.Weather
                else if (app.key == STORE_TILE_KEY) vm.overlay = Overlay.QuickStore
                else if (app.key == SMART_HOME_TILE_KEY) vm.overlay = Overlay.SmartHome
                else if (app.key == VOICE_TILE_KEY) {
                    vm.overlay = Overlay.None
                    com.acplus.tv.voice.VoiceAssistant.toggleSession()
                }
                else onLaunch(app, bounds)
            },
            onLongPress = { app, bounds ->
                if (!vm.noteHomeLocked()) vm.overlay = Overlay.AppMenu(app.key, bounds ?: Rect.Zero, inFolder = openFolder)
            },
            movingKey = moving,
            onMove = { key, target -> vm.moveInFolder(key, target) },
            onEndMove = { vm.endMove() },
            onDismiss = { vm.overlay = Overlay.None },
        )

        val menu = overlay as? Overlay.AppMenu
        fun closeMenu() { vm.overlay = menu?.inFolder?.let { Overlay.Folder(it) } ?: Overlay.None }
        AppMenu(
            app = menu?.let { vm.entry(it.key) },
            anchor = menu?.anchor,
            inFolder = menu?.inFolder != null,
            folders = vm.folders(),
            onMove = { key ->
                val folderId = menu?.inFolder
                if (folderId == null) vm.startMove(key)
                else {
                    vm.startMoveInFolder(key)
                    vm.overlay = Overlay.Folder(folderId)
                }
            },
            onHide = { key ->
                closeMenu()
                vm.hide(key)
            },
            onInfo = { closeMenu(); onAppInfo(it) },
            onUninstall = { closeMenu(); onUninstall(it) },
            onUnpin = { key ->
                closeMenu()
                vm.entry(key)?.source?.let { vm.setSourcePinned(it, false) }
            },
            onResetIcon = { key ->
                closeMenu()
                vm.resetIcon(key)
            },
            onBootTarget = { key ->
                closeMenu()
                val entry = vm.entry(key)
                val source = entry?.source
                when {
                    source != null -> vm.chooseBootTarget(sourceId = source.id.takeIf { it != AerialSettings.bootSource })
                    entry != null -> vm.chooseBootTarget(pkg = key.takeIf { it != AerialSettings.bootApp })
                }
            },
            onSourceDevice = { id, device ->
                closeMenu()
                SourceLooks.chooseDevice(id, device)
            },
            onGrantInstall = { key ->
                closeMenu()
                val entry = vm.entry(key)
                val targetPkg = if (key == STORE_TILE_KEY) appContext.packageName else (entry?.packageName ?: key)
                val label = if (key == STORE_TILE_KEY) null else entry?.label
                vm.notify("正在通过本机 ADB 赋予安装权限…", Glyph.Shield)
                com.acplus.tv.LocalAdbGrants.grantInstallPermission(
                    context = appContext,
                    targetPkg = targetPkg,
                    label = label,
                    onWaiting = { vm.notify("请在电视弹窗中点击允许 ADB 调试", Glyph.Shield) },
                    onResult = { ok, msg -> vm.notify(msg, if (ok) Glyph.Check else Glyph.Shield) },
                )
            },
            onToFolder = { key, id ->
                val folderKey = vm.putInFolder(key, id)
                if (menu?.inFolder == null) focusAfterOverlay = folderKey
                closeMenu()
            },
            onOutOfFolder = { key ->
                vm.takeOutOfFolder(key)
                closeMenu()
            },
            onRenameFolder = { id, name ->
                vm.renameFolder(id, name)
                closeMenu()
            },
            onUngroup = { id ->
                vm.ungroup(id)
                closeMenu()
            },
            onDismiss = { closeMenu() },
        )

        HiddenAppsSheet(
            visible = overlay is Overlay.HiddenApps,
            apps = vm.hiddenApps,
            onUnhide = { key ->
                vm.unhide(key)
                if (vm.hiddenApps.isEmpty()) vm.overlay = Overlay.Wallpaper(WallpaperFocus.HiddenApps)
            },
            // Hidden apps are reached from Personalization, and Back returns there.
            onDismiss = { vm.overlay = Overlay.Wallpaper(WallpaperFocus.HiddenApps) },
        )

        WallpaperSheet(
            visible = overlay is Overlay.Wallpaper,
            focusTarget = (overlay as? Overlay.Wallpaper)?.focus ?: WallpaperFocus.Default,
            onSettled = { sheetIn = it },
            warm = sheetWarm,
            onDismiss = { vm.overlay = Overlay.ControlCenter(CcPage.Main, focus = ControlCenterFocus.Personalize) },
            hiddenCount = vm.hiddenApps.size,
            onHiddenApps = { vm.whenUnlocked { vm.overlay = Overlay.HiddenApps } },
            onHomeLock = { on ->
                if (on == AerialSettings.homeLocked) Unit
                else if (on) AerialSettings.chooseHomeLocked(true)
                else vm.whenUnlocked { AerialSettings.chooseHomeLocked(false); vm.overlay = Overlay.Wallpaper() }
            },
            onStartScreensaver = {
                vm.overlay = Overlay.None
                onStartScreensaver()
            },
            onKids = vm::setUpKidsMode,
            onPin = { on ->
                if (on) vm.overlay = Overlay.Pin(PinMode.Create) { vm.overlay = Overlay.Wallpaper() }
                else vm.whenUnlocked { AerialSettings.choosePin(null); Restricted.chooseEnabled(false); vm.overlay = Overlay.Wallpaper() }
            },
            homeStatus = vm.homeStatus,
            onUpdate = { vm.overlay = Overlay.ControlCenter(CcPage.Update) },
        )

        com.acplus.tv.ui.control.SupportAuthorDialog(
            visible = overlay is Overlay.SupportAuthor,
            onDismiss = { vm.overlay = Overlay.ControlCenter(CcPage.Main, focus = ControlCenterFocus.Support) },
        )

        QuickStoreDialog(
            visible = overlay is Overlay.QuickStore,
            onDismiss = { vm.overlay = Overlay.None },
        )

        com.acplus.tv.smarthome.SmartHomeDialog(
            visible = overlay is Overlay.SmartHome,
            onDismiss = { vm.overlay = Overlay.None },
        )

        com.acplus.tv.smarthome.SmartHomeQuickEditorOverlay(
            onDismissed = { runCatching { smartHomeHeroRequester.requestFocus() } },
        )

        androidx.compose.animation.AnimatedVisibility(
            visible = overlay is Overlay.AppSwitcher,
            enter = androidx.compose.animation.fadeIn(tween(220)),
            exit = androidx.compose.animation.fadeOut(tween(180)),
        ) {
            AppSwitcherOverlay(
                allEntries = remember(apps, vm.folderApps, vm.hiddenApps) {
                    apps + vm.folderApps.values.flatten() + vm.hiddenApps
                },
                onLaunch = { entry -> onLaunch(entry, null) },
                onLaunchPackage = { pkg ->
                    val pm = appContext.packageManager
                    val launchIntent = pm.getLeanbackLaunchIntentForPackage(pkg)
                        ?: pm.getLaunchIntentForPackage(pkg)
                    if (launchIntent != null) {
                        com.acplus.tv.apps.RecentAppsManager.recordLaunched(appContext, pkg)
                        onOpen(launchIntent.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK))
                    }
                },
                onDismiss = { vm.overlay = Overlay.None },
            )
        }

        KidsSetupSheet(
            visible = overlay is Overlay.Kids,
            candidates = vm.kidsCandidates,
            onStart = {
                if (!Restricted.enabled) Restricted.chooseEnabled(true)
                Restricted.start()
                vm.overlay = Overlay.None
                KidsWatch.poke()
            },
            onDismiss = { vm.overlay = Overlay.Wallpaper() },
        )

        KidsLockScreen(
            lock = kidsLock,
            pinOpen = overlay is Overlay.Pin,
            onParent = { onRight -> vm.whenUnlocked(onRight) },
            onLeave = { Restricted.suspend(); KidsWatch.poke() },
        )

        val pin = overlay as? Overlay.Pin
        PinPad(
            visible = pin != null,
            mode = pin?.mode,
            onDone = { pin?.onDone?.invoke() },
            onCancel = { vm.overlay = Overlay.None },
        )

        NoticeBanner(vm.notice, Modifier.align(Alignment.TopCenter).padding(top = 24.dp), vm.noticeGlyph)

        Screensaver(visible = vm.screensaverVisible, apps = apps, now = now, skips = vm.screensaverSkips, carry = when {
                filmSaver -> if (Wallpapers.isVideo()) SaverCarry.Video(homeVideo) else SaverCarry.Film(liveFilm)
                else -> null
            },
        )

        val surfaceNotice = remember(appContext) { com.acplus.tv.ui.theme.SurfaceMetrics.noticeIfModified(appContext) }
        if (surfaceNotice != null) {
            Box(
                modifier = Modifier
                    .align(Alignment.BottomStart)
                    .padding(start = 28.dp, bottom = 14.dp)
                    .background(Color.Black.copy(alpha = 0.56f), androidx.compose.foundation.shape.RoundedCornerShape(10.dp))
                    .padding(horizontal = 12.dp, vertical = 5.dp),
            ) {
                BasicText(
                    text = surfaceNotice,
                    style = Type.Caption.copy(color = Color.White.copy(alpha = 0.78f)),
                )
            }
        }
    }
}

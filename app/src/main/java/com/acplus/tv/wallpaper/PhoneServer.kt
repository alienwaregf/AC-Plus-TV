package com.acplus.tv.wallpaper

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.os.Build
import android.os.SystemClock
import android.util.Log
import androidx.core.content.getSystemService
import com.acplus.tv.apps.AppBackgrounds
import com.acplus.tv.apps.YoutubeSubs
import com.acplus.tv.apps.AppCatalog
import com.acplus.tv.apps.FOLDER_KEY_PREFIX
import com.acplus.tv.apps.AppEntry
import com.acplus.tv.apps.AppNames
import com.acplus.tv.apps.CustomIcons
import com.acplus.tv.apps.IconLibrary
import com.acplus.tv.apps.SourceDevice
import com.acplus.tv.apps.SourceLooks
import com.acplus.tv.apps.TileArtFactory
import com.acplus.tv.apps.SystemTile
import com.acplus.tv.apps.TileArt
import com.acplus.tv.settings.AerialSettings
import com.acplus.tv.settings.KidsLock
import com.acplus.tv.settings.KidsTime
import com.acplus.tv.settings.Restricted
import com.acplus.tv.settings.RestrictedKind
import com.acplus.tv.settings.RestrictedRules
import com.acplus.tv.guard.HomeGuardService
import com.acplus.tv.guard.KidsWatch
import com.acplus.tv.ratings.OmdbRatings
import com.acplus.tv.ratings.Ratings
import com.acplus.tv.ratings.TraktRatings
import com.acplus.tv.system.Diagnostics
import com.acplus.tv.system.currentNetwork
import com.acplus.tv.settings.FocusStyle
import com.acplus.tv.Config
import com.acplus.tv.R
import com.acplus.tv.SystemSlimmingActivity
import com.acplus.tv.SMART_HOME_TILE_KEY
import com.acplus.tv.STORE_TILE_KEY
import com.acplus.tv.VOICE_TILE_KEY
import com.acplus.tv.WEATHER_TILE_KEY
import com.acplus.tv.tmdb.TmdbTrending
import com.acplus.tv.weather.Weather
import androidx.core.graphics.createBitmap
import com.google.zxing.BarcodeFormat
import com.google.zxing.EncodeHintType
import com.google.zxing.qrcode.QRCodeWriter
import com.google.zxing.qrcode.decoder.ErrorCorrectionLevel
import fi.iki.elonen.NanoHTTPD
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.io.File
import java.net.Inet4Address
import java.security.SecureRandom

class PhoneServer private constructor(private val context: Context, private val token: String) : NanoHTTPD(PORT) {

    override fun serve(session: IHTTPSession): Response {
        val prefix = "/$token"
        val uri = session.uri
        if (!uri.startsWith(prefix)) return text(Response.Status.NOT_FOUND, "Not found")
        val path = uri.removePrefix(prefix).ifEmpty { "/" }
        return runCatching {
            if (session.method == Method.POST && badOrigin(session)) {
                return text(Response.Status.FORBIDDEN, "Forbidden")
            }
            if (session.method == Method.POST && path != "/api/kids/unlock" && path != "/api/power/off" && (Restricted.active || path.startsWith("/api/kids/")) &&
                path != "/api/kids/start" && !pinOk(session.headers["x-aerial-pin"])
            ) return json(state().put("saved", false).put("kidsLocked", true))
            when {
                path == "/" -> newFixedLengthResponse(Response.Status.OK, "text/html; charset=utf-8", page())
                session.method == Method.POST && path == "/api/kids/unlock" -> {
                    val ok = pinOk(form(session)["pin"])
                    json(state().put("saved", ok).put("pinRight", ok))
                }
                session.method == Method.POST && path == "/api/kids/allow" -> {
                    val minutes = form(session)["minutes"]?.toIntOrNull()
                    onMain { Restricted.allow(minutes?.takeIf { it > 0 }); KidsWatch.poke() }
                    json(state().put("saved", true))
                }
                session.method == Method.POST && path == "/api/kids/config" -> kidsConfig(form(session))
                session.method == Method.POST && path == "/api/kids/leave" -> {
                    onMain { Restricted.suspend(); KidsWatch.poke() }
                    json(state().put("saved", true))
                }
                session.method == Method.POST && path == "/api/kids/start" -> {
                    val can = Restricted.enabled && Restricted.allowed.isNotEmpty()
                    if (can) onMain { Restricted.start(); KidsWatch.poke() }
                    json(state().put("saved", can))
                }
                path == "/youtube.png" -> youtubeIcon()
                path == "/api/state" -> json(state())
                path == "/api/diagnostics" -> text(Response.Status.OK, Diagnostics.report(context))
                path.startsWith("/thumb/") -> thumb(path.removePrefix("/thumb/"))
                session.method == Method.POST && path == "/api/wallpaper" -> {
                    val id = form(session)["id"].orEmpty()
                    onMain { Wallpapers.select(id) }
                    json(state())
                }
                session.method == Method.POST && path == "/api/screensaver" -> {
                    val mode = form(session)["mode"]
                    onMain { Wallpapers.chooseScreensaver(ScreensaverMode.of(mode)) }
                    json(state())
                }
                session.method == Method.POST && path == "/api/setting" -> {
                    val f = form(session)
                    val on = f["on"] == "1"
                    val known = when (f["key"]) {
                        "wallpaperAlwaysMoves" -> { onMain { AerialSettings.chooseWallpaperAlwaysMoves(on) }; true }
                        "showWeather" -> { onMain { AerialSettings.chooseShowWeather(on) }; true }
                        "screensaverClock" -> { onMain { AerialSettings.chooseScreensaverClock(on) }; true }
                        "trailerCaptions" -> { onMain { AerialSettings.chooseTrailerCaptions(on) }; true }
                        else -> false
                    }
                    json(state().put("saved", known))
                }
                session.method == Method.POST && path == "/api/focus" -> {
                    val style = FocusStyle.of(form(session)["style"])
                    onMain { AerialSettings.chooseFocusStyle(style) }
                    json(state())
                }
                session.method == Method.POST && path == "/api/region" -> {
                    val mode = com.acplus.tv.settings.RegionMode.of(form(session)["mode"])
                    Log.i(TAG, "POST /api/region -> ${mode.key}")
                    onMain {
                        AerialSettings.chooseRegionMode(mode)
                        com.acplus.tv.store.QuickStore.refresh(context)
                        TmdbTrending.onRegionModeChanged(forceRefresh = false)
                        com.acplus.tv.tmdb.TmdbPosterWall.onRegionModeChanged()
                    }
                    json(state())
                }
                session.method == Method.POST && path == "/api/tmdb-proxy" -> {
                    val f = form(session)
                    onMain {
                        f["apiProxy"]?.let { AerialSettings.chooseTmdbApiProxy(it) }
                        f["imageProxy"]?.let { AerialSettings.chooseTmdbImageProxy(it) }
                        if (!AerialSettings.isChinaMode) {
                            TmdbTrending.onRegionModeChanged(forceRefresh = true)
                        }
                    }
                    json(state())
                }
                session.method == Method.POST && path == "/api/bili/qr" -> {
                    val qr = com.acplus.tv.settings.BilibiliLogin.createQrSync()
                    if (qr != null) {
                        json(JSONObject().put("ok", true).put("url", qr.url).put("key", qr.key))
                    } else {
                        json(JSONObject().put("ok", false))
                    }
                }
                session.method == Method.POST && path == "/api/bili/poll" -> {
                    val key = form(session)["key"].orEmpty().trim()
                    val status = if (key.isBlank()) {
                        com.acplus.tv.settings.BilibiliLogin.PollState.Error
                    } else {
                        com.acplus.tv.settings.BilibiliLogin.pollSync(key)
                    }
                    json(
                        JSONObject()
                            .put("state", status.name.lowercase())
                            .put("loggedIn", com.acplus.tv.settings.BilibiliLogin.loggedIn),
                    )
                }
                session.method == Method.POST && path == "/api/bili/logout" -> {
                    com.acplus.tv.settings.BilibiliLogin.logout()
                    json(state())
                }
                session.method == Method.POST && path == "/api/videos/send" -> video(session)
                session.method == Method.POST && path == "/api/videos/delete" -> {
                    val removed = ScreensaverVideos.delete(context, form(session)["id"].orEmpty())
                    if (removed) onMain { Wallpapers.videosChanged() }
                    json(state().put("removed", removed))
                }
                path.startsWith("/tile/") -> tile(path.removePrefix("/tile/"), own = session.parameters["art"]?.firstOrNull() == "own")
                path.startsWith("/library/") -> libraryPicture(path.removePrefix("/library/"), session.parameters["c"]?.firstOrNull())
                session.method == Method.POST && path == "/api/icon" -> icon(session)
                session.method == Method.POST && path == "/api/app/background" -> background(session)
                session.method == Method.POST && path == "/api/app/wide-background" -> wideBackground(session)
                session.method == Method.POST && path == "/api/app/subscriptions" -> subscriptions(session)
                session.method == Method.POST && path == "/api/app/ytmode" -> ytMode(session)
                session.method == Method.POST && path == "/api/app/keywords" -> keywords(session)
                session.method == Method.POST && path == "/api/app/name" -> {
                    val f = form(session)
                    val key = f["app"].orEmpty()
                    val source = AppCatalog.pinnedSources.firstOrNull { it.key == key }?.source
                    val saved = when {
                        source != null -> { onMain { SourceLooks.rename(source.id, f["name"]) }; true }
                        AppCatalog.loaded.any { it.key == key } -> { onMain { AppNames.rename(key, f["name"]) }; true }
                        else -> false
                    }
                    json(state().put("saved", saved))
                }
                session.method == Method.POST && path == "/api/layout" -> layout(form(session))
                session.method == Method.POST && path == "/api/source/device" -> {
                    val f = form(session)
                    val source = AppCatalog.pinnedSources.firstOrNull { it.key == f["app"] }?.source
                    if (source != null) onMain { SourceLooks.chooseDevice(source.id, SourceDevice.of(f["device"])) }
                    json(state().put("saved", source != null))
                }
                session.method == Method.POST && path == "/api/source/pin" -> {
                    val f = form(session)
                    val id = f["id"].orEmpty()
                    val pin = AppCatalog.pinSource
                    val known = AppCatalog.sources.any { it.id == id }
                    if (known && pin != null) onMain { pin(id, f["pinned"] == "1") }
                    json(state().put("saved", known && pin != null))
                }
                session.method == Method.POST && path == "/api/folder/name" -> {
                    val f = form(session)
                    val id = f["id"].orEmpty()
                    val name = f["name"].orEmpty().trim().take(FOLDER_NAME_MAX)
                    val rename = AppCatalog.renameFolder
                    val known = AppCatalog.folders.any { it.folder?.id == id }
                    if (known && name.isNotEmpty() && rename != null) onMain { rename(id, name) }
                    json(state().put("saved", known && name.isNotEmpty() && rename != null))
                }
                path == "/api/library/all" -> json(libraryCatalog())
                session.method == Method.POST && path == "/api/icon/pick" -> {
                    val f = form(session)
                    val pkg = f["app"].orEmpty()
                    val pick = when (f["pick"]) {
                        "library" -> IconLibrary.Pick.Library
                        "own" -> IconLibrary.Pick.Own
                        else -> null
                    }
                    val choice = f["choice"]?.takeIf { it.isNotEmpty() }
                    val from = f["from"]?.takeIf { it.isNotEmpty() && it != pkg }
                    val ok = iconTarget(pkg) && pick != null && when {
                        pick != IconLibrary.Pick.Library -> true
                        from != null -> choice != null && IconLibrary.catalog()[from].orEmpty().any { it.id == choice }
                        else -> IconLibrary.choices(pkg).any { choice == null || it.id == choice }
                    }
                    if (ok && from != null) {
                        val picture = IconLibrary.catalog()[from].orEmpty().first { it.id == choice }
                        if (!IconLibrary.fetch(picture)) return@runCatching json(state().put("saved", false))
                    }
                    if (ok) {
                        CustomIcons.clear(pkg)
                        IconLibrary.choose(pkg, pick, choice, from)
                        onMain { CustomIcons.changed(); IconLibrary.changed() }
                    }
                    json(state().put("saved", ok))
                }
                session.method == Method.POST && path == "/api/icon/reset" -> {
                    val pkg = form(session)["app"].orEmpty()
                    if (iconTarget(pkg)) { CustomIcons.clear(pkg); onMain { CustomIcons.changed() } }
                    json(state())
                }
                session.method == Method.POST && path == "/api/weather/city" -> {
                    val name = form(session)["name"].orEmpty()
                    val found = name.isNotBlank() && runBlocking(Dispatchers.Main) {
                        Weather.choose(name)
                    }
                    json(state().put("found", found))
                }
                session.method == Method.POST && path == "/api/weather/auto" -> {
                    onMain { Weather.useNetworkLocation() }
                    json(state())
                }
                session.method == Method.POST && path == "/api/weather/source" -> {
                    val source = form(session)["source"].orEmpty()
                    onMain { Weather.setSource(source) }
                    json(state())
                }
                session.method == Method.POST && path == "/api/weather/qweather-key" -> {
                    val key = form(session)["key"].orEmpty()
                    onMain { Weather.setQWeatherKey(key) }
                    json(state())
                }
                session.method == Method.POST && path == "/api/tmdb-key" -> {
                    val key = form(session)["key"].orEmpty()
                    onMain { TmdbTrending.setKey(key) }
                    json(state())
                }
                session.method == Method.POST && path == "/api/omdb-key" -> {
                    val key = form(session)["key"].orEmpty()
                    onMain { Ratings.setOmdbKey(key) }
                    json(state())
                }
                session.method == Method.POST && path == "/api/trakt-client-id" -> {
                    val id = form(session)["id"].orEmpty()
                    onMain { Ratings.setTraktClientId(id) }
                    json(state())
                }
                session.method == Method.POST && path == "/api/weather/qweather-host" -> {
                    val host = form(session)["host"].orEmpty()
                    onMain { Weather.setQWeatherHost(host) }
                    json(state())
                }
                session.method == Method.POST && path == "/api/slimming/refresh" -> {
                    SystemSlimmingActivity.refreshSlimmingCache(context.applicationContext)
                    json(state())
                }
                session.method == Method.POST && path == "/api/adb/pair" -> {
                    val f = form(session)
                    val port = f["port"]?.trim()?.toIntOrNull() ?: 0
                    val code = f["code"].orEmpty()
                    val (ok, msg) = com.acplus.tv.WirelessAdb.pair(context.applicationContext, port, code)
                    json(JSONObject().put("ok", ok).put("message", msg))
                }
                session.method == Method.POST && path == "/api/voice" -> {
                    val f = form(session)
                    onMain {
                        com.acplus.tv.voice.VoiceConfig.update(
                            provider = f["provider"]?.let { com.acplus.tv.voice.VoiceProvider.of(it) } ?: com.acplus.tv.voice.VoiceConfig.provider,
                            dashscopeKey = f["dashscopeKey"],
                            doubaoKey = f["doubaoKey"],
                            doubaoModel = f["doubaoModel"],
                            deepseekKey = f["dsKey"],
                            customBaseUrl = f["customBaseUrl"],
                            customKey = f["customKey"],
                            customModel = f["customModel"],
                            xfAppId = f["xfAppId"],
                            xfApiKey = f["xfApiKey"],
                            xfApiSecret = f["xfApiSecret"],
                            ttsVoice = f["ttsVoice"],
                            geminiKey = f["geminiKey"],
                            wakeWord = f["wakeWord"],
                        )
                        com.acplus.tv.voice.VoiceUsage.clearCachedBalance()
                        com.acplus.tv.voice.VoiceAssistant.resetStandbyProbe()
                    }
                    json(state())
                }
                session.method == Method.POST && path == "/api/voice/balance" -> {
                    val bal = com.acplus.tv.voice.VoiceUsage.fetchBalance()
                    json(
                        bal.toJson().apply {
                            put("usage", com.acplus.tv.voice.VoiceUsage.usageJson())
                        },
                    )
                }
                session.method == Method.POST && path == "/api/smarthome" -> {
                    val f = form(session)
                    val pinned = f["pinnedIds"]?.let { raw ->
                        raw.split(',').map { it.trim() }.filter { it.isNotEmpty() }
                    }
                    onMain {
                        com.acplus.tv.smarthome.HomeAssistant.update(
                            url = f["url"],
                            token = f["token"]?.takeIf { it.isNotBlank() },
                            cameraId = f["cameraId"],
                            pinnedIds = pinned,
                        )
                    }
                    json(state())
                }
                session.method == Method.POST && path == "/api/smarthome/test" -> {
                    val f = form(session)
                    val testUrl = f["url"]?.takeIf { it.isNotBlank() } ?: com.acplus.tv.smarthome.HomeAssistant.url
                    val testToken = f["token"]?.takeIf { it.isNotBlank() } ?: com.acplus.tv.smarthome.HomeAssistant.token
                    val (ok, msg) = com.acplus.tv.smarthome.HomeAssistant.testConnectionSync(testUrl, testToken)
                    if (ok) {
                        onMain {
                            com.acplus.tv.smarthome.HomeAssistant.update(url = testUrl, token = testToken)
                        }
                    }
                    json(JSONObject().put("ok", ok).put("message", msg))
                }
                else -> text(Response.Status.NOT_FOUND, "Not found")
            }
        }.getOrElse {
            Log.w(TAG, "request failed", it)
            text(Response.Status.INTERNAL_ERROR, "error")
        }
    }

    private fun page(): String = context.assets.open("web/index.html").bufferedReader().use { it.readText() }
        .replace("{{DEVICE}}", escapeHtml(Build.MODEL.replace("_", " ")))

    private fun youtubeIcon(): Response {
        val bytes = context.assets.open("web/youtube.png").use { it.readBytes() }
        return newFixedLengthResponse(Response.Status.OK, "image/png", ByteArrayInputStream(bytes), bytes.size.toLong())
    }

    private fun state(): JSONObject {
        val list = JSONArray()
        val selected = Wallpapers.selectedId
        Wallpapers.items.forEach { w ->
            list.put(JSONObject().put("id", w.id).put("kind", w.kind.name.lowercase()).put("title", w.title).put("caption", w.caption ?: ""))
        }
        return JSONObject()
            .put("kids", kidsState())
            .put("selected", selected)
            .put("screensaver", Wallpapers.screensaver.key)
            .put("videos", JSONArray().apply {
                ScreensaverVideos.all(context).forEach { put(JSONObject().put("id", it.id).put("name", it.name)) }
            })
            .put("videoRoom", ScreensaverVideos.room(context))
            .put("focusStyle", AerialSettings.focusStyle.key)
            .put("wallpaperAlwaysMoves", AerialSettings.wallpaperAlwaysMoves)
            .put("showWeather", AerialSettings.showWeather)
            .put("screensaverClock", AerialSettings.screensaverClock)
            .put("trailerCaptions", AerialSettings.trailerCaptions)
            .put("wallpapers", list)
            .put("apps", JSONArray().apply {
                val apps = AppCatalog.loaded.map { it to (AppNames.of(it.key) ?: it.label) }.sortedBy { it.second }
                AppCatalog.pinnedSources.forEach { a ->
                    val src = a.source ?: return@forEach
                    val look = SourceLooks.of(src.id)
                    val label = look?.let { it.name ?: it.device?.let { d -> context.getString(d.label) } } ?: src.label
                    put(JSONObject().put("key", a.key).put("label", label).put("default", src.label).put("custom", CustomIcons.has(a.key)).put("stamp", CustomIcons.stamp(a.key))
                        .put("source", true).put("port", src.label).put("name", look?.name ?: "").put("device", look?.device?.key ?: ""))
                }
                apps.forEach { (a, label) ->
                    val icon = when {
                        CustomIcons.has(a.key) -> "custom"
                        IconLibrary.has(a.key) && AppCatalog.usesLibrary(a.key) -> "library"
                        else -> "own"
                    }
                    put(JSONObject().put("key", a.key).put("label", label).put("default", a.label).put("name", AppNames.of(a.key) ?: "")
                        .put("custom", CustomIcons.has(a.key)).put("library", IconLibrary.has(a.key)).put("icon", icon)
                        .put("choices", libraryChoices(a.key, icon == "library"))
                        .put("stamp", CustomIcons.stamp(a.key) + IconLibrary.stamp(a.key) + icon.hashCode())
                        .put("backgroundUrl", AppBackgrounds.url(a.key))
                        .put("wideBackgroundUrl", AppBackgrounds.wideUrl(a.key))
                        .put("subscriptions", JSONArray(YoutubeSubs.subs(a.key)))
                        .put("subscriptionTitles", JSONObject(YoutubeSubs.titles(a.key)))
                        .put("ytMode", YoutubeSubs.mode(a.key))
                        .put("keywords", JSONArray(YoutubeSubs.keywords(a.key))))
                }
            })
            .put("layout", layoutState())
            .put("devices", JSONArray().apply { SourceDevice.entries.forEach { put(JSONObject().put("key", it.key).put("label", context.getString(it.label))) } })
            .put("inputs", JSONArray().apply {
                AppCatalog.sources.forEach { src ->
                    val look = SourceLooks.of(src.id)
                    put(JSONObject().put("id", src.id).put("port", src.label).put("device", src.deviceName ?: "")
                        .put("name", look?.let { it.name ?: it.device?.let { d -> context.getString(d.label) } } ?: "")
                        .put("pinned", src.id in AerialSettings.pinnedSources))
                }
            })
            .put("weather", JSONObject().apply {
                put("place", Weather.place ?: "")
                put("chosen", Weather.chosen)
                put("source", Weather.weatherSource)
                put("qweatherKeyMasked", Weather.qweatherKeyMasked())
                put("qweatherKeySet", Weather.qweatherKeySet())
                put("qweatherHost", Weather.qweatherHost())
                put("qweatherHostSet", Weather.qweatherHostSet())
                Weather.now?.let { put("celsius", it.celsius); put("kind", it.kind.name.lowercase()); it.aqi?.let { a -> put("aqi", a) } }
                // The weather tile is synthetic and not in state.apps, so its
                // icon state rides here for the phone page's edit sheet (see
                // tileSheet in index.html): library/choices/icon/custom/stamp
                // mirror the same fields a real app carries in state.apps.
                val wChoices = weatherIconChoices()
                put("library", wChoices.length() > 0)
                put("choices", wChoices)
                put("icon", when {
                    CustomIcons.has(WEATHER_TILE_KEY) -> "custom"
                    IconLibrary.has(WEATHER_TILE_KEY) && AppCatalog.usesLibrary(WEATHER_TILE_KEY) -> "library"
                    else -> "own"
                })
                put("custom", CustomIcons.has(WEATHER_TILE_KEY))
                put("stamp", CustomIcons.stamp(WEATHER_TILE_KEY) + IconLibrary.stamp(WEATHER_TILE_KEY))
                put("backgroundUrl", AppBackgrounds.url(WEATHER_TILE_KEY))
                put("wideBackgroundUrl", AppBackgrounds.wideUrl(WEATHER_TILE_KEY))
            })
            .put("storeBackgroundUrl", AppBackgrounds.url(STORE_TILE_KEY))
            .put("storeWideBackgroundUrl", AppBackgrounds.wideUrl(STORE_TILE_KEY))
            .put("builtinTiles", JSONObject().apply {
                for (k in listOf(WEATHER_TILE_KEY, STORE_TILE_KEY, VOICE_TILE_KEY, SMART_HOME_TILE_KEY)) {
                    put(k, JSONObject()
                        .put("backgroundUrl", AppBackgrounds.url(k))
                        .put("wideBackgroundUrl", AppBackgrounds.wideUrl(k)))
                }
            })
            .put("tmdb", JSONObject().apply {
                val tmdbKey = Config.prefs(context).getString(TmdbTrending.KEY_TMDB_KEY, "").orEmpty()
                put("keyMasked", if (tmdbKey.isEmpty()) "" else if (tmdbKey.length <= 4) "••••" else "••••" + tmdbKey.takeLast(4))
                put("keySet", tmdbKey.isNotBlank())
                put("apiProxy", AerialSettings.tmdbApiProxy)
                put("imageProxy", AerialSettings.tmdbImageProxy)
            })
            .put("ratings", JSONObject().apply {
                val prefs = Config.prefs(context)
                val omdbKey = prefs.getString(OmdbRatings.KEY_OMDB_KEY, "").orEmpty()
                put("omdbKeyMasked", if (omdbKey.isEmpty()) "" else if (omdbKey.length <= 4) "••••" else "••••" + omdbKey.takeLast(4))
                put("omdbKeySet", omdbKey.isNotBlank())
                val traktId = prefs.getString(TraktRatings.KEY_TRAKT_CLIENT_ID, "").orEmpty()
                put("traktClientIdMasked", if (traktId.isEmpty()) "" else if (traktId.length <= 4) "••••" else "••••" + traktId.takeLast(4))
                put("traktClientIdSet", traktId.isNotBlank())
            })
            .put("regionMode", AerialSettings.regionMode.key)
            .put("biliLoggedIn", com.acplus.tv.settings.BilibiliLogin.loggedIn)
            .put("voice", JSONObject().apply {
                fun mask(s: String) = if (s.isEmpty()) "" else if (s.length <= 4) "••••" else "••••" + s.takeLast(4)
                put("provider", com.acplus.tv.voice.VoiceConfig.provider.key)
                put("dashscopeKeySet", com.acplus.tv.voice.VoiceConfig.dashscopeKey.isNotBlank())
                put("dashscopeKeyMasked", mask(com.acplus.tv.voice.VoiceConfig.dashscopeKey))
                put("doubaoKeySet", com.acplus.tv.voice.VoiceConfig.doubaoKey.isNotBlank())
                put("doubaoKeyMasked", mask(com.acplus.tv.voice.VoiceConfig.doubaoKey))
                put("doubaoModel", com.acplus.tv.voice.VoiceConfig.doubaoModel)
                put("dsKeySet", com.acplus.tv.voice.VoiceConfig.deepseekKey.isNotBlank())
                put("dsKeyMasked", mask(com.acplus.tv.voice.VoiceConfig.deepseekKey))
                put("customBaseUrl", com.acplus.tv.voice.VoiceConfig.customBaseUrl)
                put("customKeySet", com.acplus.tv.voice.VoiceConfig.customKey.isNotBlank())
                put("customKeyMasked", mask(com.acplus.tv.voice.VoiceConfig.customKey))
                put("customModel", com.acplus.tv.voice.VoiceConfig.customModel)
                put("xfAppId", com.acplus.tv.voice.VoiceConfig.xfAppId)
                put("xfApiKeySet", com.acplus.tv.voice.VoiceConfig.xfApiKey.isNotBlank())
                put("xfApiKeyMasked", mask(com.acplus.tv.voice.VoiceConfig.xfApiKey))
                put("xfApiSecretSet", com.acplus.tv.voice.VoiceConfig.xfApiSecret.isNotBlank())
                put("xfApiSecretMasked", mask(com.acplus.tv.voice.VoiceConfig.xfApiSecret))
                put("ttsVoice", com.acplus.tv.voice.VoiceConfig.ttsVoice)
                put("geminiKeySet", com.acplus.tv.voice.VoiceConfig.geminiKey.isNotBlank())
                put("geminiKeyMasked", mask(com.acplus.tv.voice.VoiceConfig.geminiKey))
                put("wakeWord", com.acplus.tv.voice.VoiceConfig.wakeWord)
                put("usage", com.acplus.tv.voice.VoiceUsage.usageJson())
                com.acplus.tv.voice.VoiceUsage.lastBalance?.let { b ->
                    if (b.providerKey == com.acplus.tv.voice.VoiceConfig.provider.key) {
                        put("balance", b.toJson())
                    }
                }
            })
            .put("smarthome", JSONObject().apply {
                fun mask(s: String) = if (s.isEmpty()) "" else if (s.length <= 6) "••••" else "••••" + s.takeLast(6)
                val ha = com.acplus.tv.smarthome.HomeAssistant
                put("url", ha.url)
                put("tokenSet", ha.token.isNotBlank())
                put("tokenMasked", mask(ha.token))
                put("connected", ha.connected)
                put("lastError", ha.lastError)
                put("cameraId", ha.cameraId)
                put("pinnedIds", ha.pinnedIds.joinToString(","))
                put("cameras", JSONArray().apply {
                    ha.cameras.forEach { put(JSONObject().put("id", it.entityId).put("name", it.name)) }
                })
            })
            .put("slimming", JSONObject().apply {
                val slim = Config.prefs(context)
                put("label", slim.getString(SystemSlimmingActivity.KEY_LABEL, "") ?: "")
                put("date", slim.getString(SystemSlimmingActivity.KEY_DATE, "") ?: "")
                put("notes", slim.getString(SystemSlimmingActivity.KEY_NOTES, "") ?: "")
                put("daily", slim.getBoolean(SystemSlimmingActivity.KEY_SLIMMING_DAILY, true))
                put("list", slim.getString(SystemSlimmingActivity.KEY_LIST, "") ?: "")
            })
    }

    private fun layoutState(): JSONObject {
        fun tile(e: AppEntry) = JSONObject().put("key", e.key).put("label", e.label)
            .put("kind", when { e.folder != null -> "folder"; e.source != null -> "source"; else -> "app" })
            .put("stamp", if (e.folder != null || e.source != null) e.art.hashCode().toLong() else CustomIcons.stamp(e.key) + IconLibrary.stamp(e.key))
            .apply { e.folder?.let { put("id", it.id) }; e.source?.let { put("port", it.label) } }
        val folders = JSONObject()
        AppCatalog.folderApps.forEach { (id, apps) -> folders.put(id, JSONArray().apply { apps.forEach { put(tile(it)) } }) }
        val locked = AerialSettings.locked
        return JSONObject()
            .put("home", JSONArray().apply { AppCatalog.home.forEach { put(tile(it)) } })
            .put("folders", folders)
            .put("hidden", JSONArray().apply { if (!locked) AppCatalog.hiddenApps.forEach { put(tile(it)) } })
            .put("hiddenCount", AppCatalog.hiddenApps.size)
            .put("columns", AerialSettings.homeColumns)
            .put("locked", locked)
            .put("ready", AppCatalog.layout != null)
    }

    private fun layout(f: Map<String, String>): Response {
        val ops = AppCatalog.layout ?: return json(state().put("saved", false))
        val key = f["key"].orEmpty()
        val target = f["target"].orEmpty()
        val folder = f["folder"].orEmpty()
        val known = (AppCatalog.home + AppCatalog.folderApps.values.flatten() + AppCatalog.hiddenApps).map { it.key }.toSet()
        val step: (() -> Unit)? = when (f["op"]) {
            "move" -> if (key in known && target in known) ({ ops.move(key, target) }) else null
            "movein" -> if (key in known && target in known) ({ ops.moveInFolder(key, target) }) else null
            "hide" -> if (key in known) ({ ops.hide(key) }) else null
            "unhide" -> if (key in known && !AerialSettings.locked) ({ ops.unhide(key) }) else null
            "folder" -> if (key in known && !key.startsWith(FOLDER_KEY_PREFIX)) ({ ops.toFolder(key, folder.ifEmpty { null }) }) else null
            "unfolder" -> if (key in known) ({ ops.outOfFolder(key) }) else null
            "ungroup" -> if (folder in AppCatalog.folderApps) ({ ops.ungroup(folder) }) else null
            else -> null
        }
        if (step != null) onMain { step() }
        return json(state().put("saved", step != null))
    }

    private fun installed(pkg: String) =
        pkg.isNotEmpty() && (AppCatalog.loaded.any { it.key == pkg } || AppCatalog.pinnedSources.any { it.key == pkg })

    // The weather tile is synthetic: it lives only in AppCatalog.home, never
    // in loaded or pinnedSources, so installed() refuses it. The three icon
    // endpoints below accept it as well; every other endpoint keeps installed().
    private fun iconTarget(pkg: String) = installed(pkg) || pkg == WEATHER_TILE_KEY || pkg == STORE_TILE_KEY || pkg == VOICE_TILE_KEY || pkg == SMART_HOME_TILE_KEY

    private fun tile(pkg: String, own: Boolean = false): Response {
        val isSynthetic = pkg == WEATHER_TILE_KEY || pkg == STORE_TILE_KEY || pkg == VOICE_TILE_KEY || pkg == SMART_HOME_TILE_KEY
        val app = (AppCatalog.pinnedSources + AppCatalog.loaded + AppCatalog.folders + AppCatalog.home + AppCatalog.hiddenApps).firstOrNull { it.key == pkg }
        if (app == null && !isSynthetic) return text(Response.Status.NOT_FOUND, "")
        val isApp = isSynthetic || (app != null && app.source == null && app.folder == null)
        val library = isApp && !own && IconLibrary.has(pkg)
        val picked = when {
            own || !isApp -> null
            else -> CustomIcons.load(pkg) ?: if (library && AppCatalog.usesLibrary(pkg)) IconLibrary.load(pkg) else null
        }
        val bmp = picked ?: run {
            val art = when {
                pkg == WEATHER_TILE_KEY -> weatherOwnArt()
                pkg == STORE_TILE_KEY -> TileArtFactory.fromBanner(
                    android.graphics.drawable.BitmapDrawable(
                        android.content.res.Resources.getSystem(),
                        com.acplus.tv.store.QuickStore.buildStoreTileBanner(TileArtFactory.W, TileArtFactory.H),
                    )
                )
                pkg == VOICE_TILE_KEY -> TileArtFactory.fromBanner(
                    android.graphics.drawable.BitmapDrawable(
                        android.content.res.Resources.getSystem(),
                        com.acplus.tv.voice.buildVoiceTileBanner(TileArtFactory.W, TileArtFactory.H),
                    )
                )
                pkg == SMART_HOME_TILE_KEY -> TileArtFactory.fromBanner(
                    android.graphics.drawable.BitmapDrawable(
                        android.content.res.Resources.getSystem(),
                        com.acplus.tv.smarthome.HomeAssistant.buildSmartHomeTileBanner(TileArtFactory.W, TileArtFactory.H),
                    )
                )
                app != null && isApp && (own || library) -> AppCatalog.ownArt(context, app) ?: app.art
                else -> app!!.art
            }
            TileArtFactory.flatten(art)
        }
        val out = ByteArrayOutputStream()
        bmp.compress(Bitmap.CompressFormat.JPEG, 85, out)
        bmp.recycle()
        val bytes = out.toByteArray()
        return newFixedLengthResponse(Response.Status.OK, "image/jpeg", ByteArrayInputStream(bytes), bytes.size.toLong()).apply {
            addHeader("Cache-Control", "no-store")
        }
    }

    // The weather tile's own art: the fixed banner, read fresh (the own-art
    // part of HomeViewModel.weatherTileEntry()'s rule). Never null: the
    // banner drawable is in the app, with the icon and the system tile as
    // fallbacks.
    private fun weatherOwnArt(): TileArt {
        return context.getDrawable(R.drawable.weather_banner)?.let { TileArtFactory.fromBanner(it) }
            ?: context.getDrawable(R.drawable.ic_weather)?.let { TileArtFactory.fromIcon(it) }
            ?: TileArtFactory.forSystem(SystemTile.Weather)
    }

    private fun libraryChoices(pkg: String, inUse: Boolean) = JSONArray().apply {
        val on = IconLibrary.chosen(pkg)?.id
        val borrowed = IconLibrary.borrowed(pkg)
        IconLibrary.choices(pkg).forEach { c ->
            put(JSONObject().put("id", c.id).put("by", IconLibrary.credits.optJSONObject(c.by) ?: JSONObject())
                .put("on", inUse && borrowed == null && c.id == on))
        }
        borrowed?.let { (from, c) ->
            if (IconLibrary.file(pkg, c.id) == null) return@let
            put(JSONObject().put("id", c.id).put("from", from).put("by", IconLibrary.credits.optJSONObject(c.by) ?: JSONObject())
                .put("on", inUse && c.id == on))
        }
    }

    private fun weatherIconChoices(): JSONArray {
        // The weather tile is synthetic: it has no entry in the icon index, so
        // libraryChoices(weather) is always empty. The phone page's edit sheet
        // shows the pictures whose name says weather instead: every picture in
        // the index whose package name or zh/en/also name contains 天气 or
        // weather (case-insensitive, the same words the whole-library picker
        // searches). Thumbnails are the site's own URLs: these pictures are not
        // on this TV until one is picked (api/icon/pick fetches it first).
        // Two pictures can share one id (TCL and Xiaomi weather are the same
        // drawing, both le5inioo), so "on" also matches the source package.
        val borrowed = IconLibrary.borrowed(WEATHER_TILE_KEY)
        val inUse = IconLibrary.has(WEATHER_TILE_KEY) && AppCatalog.usesLibrary(WEATHER_TILE_KEY)
        val seen = HashSet<String>()
        fun row(pkg: String, c: IconLibrary.Choice) = JSONObject()
            .put("id", c.id).put("from", pkg)
            .put("by", IconLibrary.credits.optJSONObject(c.by) ?: JSONObject())
            .put("on", inUse && borrowed != null && borrowed.first == pkg && borrowed.second.id == c.id)
            .put("src", IconLibrary.PICTURES + c.path)
        return JSONArray().apply {
            IconLibrary.catalog().toSortedMap().forEach { (pkg, choices) ->
                val names = IconLibrary.names.optJSONObject(pkg)
                val hay = listOf(pkg, names?.optString("zh"), names?.optString("en"), names?.optString("also"))
                    .filter { !it.isNullOrEmpty() }.joinToString(" ").lowercase()
                if (!hay.contains("天气") && !hay.contains("weather")) return@forEach
                choices.forEach { c ->
                    seen += "$pkg/${c.id}"
                    put(row(pkg, c))
                }
            }
            // The picture in use may have come from the whole-library picker and
            // not match the name filter: always show it too, so the checked row
            // is visible (same as libraryChoices does for a borrowed picture).
            borrowed?.let { (from, c) ->
                if ("$from/${c.id}" !in seen) put(row(from, c))
            }
        }
    }

    private fun libraryCatalog(): JSONObject = JSONObject()
        .put("base", IconLibrary.PICTURES)
        .put("apps", JSONArray().apply {
            IconLibrary.catalog().toSortedMap().forEach { (pkg, choices) ->
                put(JSONObject().put("app", pkg).put("name", IconLibrary.names.optJSONObject(pkg)).put("choices", JSONArray().apply {
                    choices.forEach { put(JSONObject().put("id", it.id).put("p", it.path)) }
                }))
            }
        })

    private fun libraryPicture(pkg: String, choice: String?): Response {
        val f = IconLibrary.file(pkg, choice) ?: return text(Response.Status.NOT_FOUND, "")
        val type = if (f.name.endsWith(".png")) "image/png" else "image/jpeg"
        return newFixedLengthResponse(Response.Status.OK, type, f.inputStream(), f.length()).apply {
            addHeader("Cache-Control", "max-age=600")
        }
    }

    private fun icon(session: IHTTPSession): Response {
        if (tooLarge(session)) return text(Response.Status.BAD_REQUEST, "too large")
        val files = HashMap<String, String>()
        session.parseBody(files)
        val pkg = session.parameters["app"]?.firstOrNull().orEmpty()
        if (!iconTarget(pkg)) return text(Response.Status.BAD_REQUEST, "unknown app")
        val f = files.values.map(::File).filter { it.exists() && it.length() > 0 }.maxWithOrNull(compareBy({ it.length() }, { it.name }))
            ?: return text(Response.Status.BAD_REQUEST, "no picture")
        val saved = f.inputStream().use { CustomIcons.save(pkg, it, context.cacheDir) }
        if (saved) onMain { CustomIcons.changed() }
        return json(state().put("saved", saved))
    }

    private fun background(session: IHTTPSession): Response {
        val f = form(session)
        val pkg = f["app"].orEmpty()
        val url = f["url"].orEmpty().trim()
        if (!iconTarget(pkg)) return json(state().put("saved", false))
        val saved = AppBackgrounds.setUrl(context, pkg, url)
        if (saved) onMain { AppBackgrounds.changed() }
        return json(state().put("saved", saved))
    }

    private fun wideBackground(session: IHTTPSession): Response {
        val f = form(session)
        val pkg = f["app"].orEmpty()
        val url = f["url"].orEmpty().trim()
        if (!iconTarget(pkg)) return json(state().put("saved", false))
        val saved = AppBackgrounds.setWideUrl(context, pkg, url)
        if (saved) onMain { AppBackgrounds.changed() }
        return json(state().put("saved", saved))
    }

    private fun subscriptions(session: IHTTPSession): Response {
        val f = form(session)
        val pkg = f["app"].orEmpty()
        val subs = f["subs"].orEmpty()
        if (!installed(pkg) || !YoutubeSubs.isYoutube(pkg)) return json(state().put("saved", false))
        val saved = YoutubeSubs.setSubs(pkg, subs)
        if (saved) onMain { YoutubeSubs.changed() }
        return json(state().put("saved", saved))
    }

    private fun ytMode(session: IHTTPSession): Response {
        val f = form(session)
        val pkg = f["app"].orEmpty()
        val mode = f["mode"].orEmpty()
        if (!installed(pkg) || !YoutubeSubs.isYoutube(pkg)) return json(state().put("saved", false))
        val saved = YoutubeSubs.setMode(pkg, mode)
        if (saved) onMain { YoutubeSubs.changed() }
        return json(state().put("saved", saved))
    }

    private fun keywords(session: IHTTPSession): Response {
        val f = form(session)
        val pkg = f["app"].orEmpty()
        val words = f["keywords"].orEmpty()
        if (!installed(pkg) || !YoutubeSubs.isYoutube(pkg)) return json(state().put("saved", false))
        val saved = YoutubeSubs.setKeywords(pkg, words)
        if (saved) onMain { YoutubeSubs.changed() }
        return json(state().put("saved", saved))
    }

    private fun thumb(id: String): Response {
        val bmp = Wallpapers.thumbnail(java.net.URLDecoder.decode(id, "UTF-8")) ?: return text(Response.Status.NOT_FOUND, "")
        val out = ByteArrayOutputStream()
        bmp.compress(Bitmap.CompressFormat.JPEG, 82, out)
        val bytes = out.toByteArray()
        return newFixedLengthResponse(Response.Status.OK, "image/jpeg", ByteArrayInputStream(bytes), bytes.size.toLong()).apply {
            addHeader("Cache-Control", "max-age=600")
        }
    }

    private fun video(session: IHTTPSession): Response {
        val length = session.headers["content-length"]?.toLongOrNull() ?: 0L
        val name = session.parameters["name"]?.firstOrNull().orEmpty()
        val saved = ScreensaverVideos.receive(context, session.inputStream, length, name) != null
        if (saved) onMain { Wallpapers.videosChanged() }
        return json(state().put("saved", saved)).apply { if (!saved) closeConnection(true) }
    }

    private fun tooLarge(session: IHTTPSession, limit: Long = MAX_UPLOAD): Boolean =
        isBodyTooLarge(session.headers, limit)

    private fun badOrigin(session: IHTTPSession): Boolean {
        val origin = session.headers["origin"]?.takeIf { it.isNotBlank() } ?: return false
        val host = session.headers["host"]?.takeIf { it.isNotBlank() } ?: return true
        return !sameOriginHost(origin, host)
    }

    private fun form(session: IHTTPSession): Map<String, String> {
        if (tooLarge(session, MAX_FORM_BODY)) error("form body too large")
        session.parseBody(HashMap())
        return session.parameters.mapValues { it.value.firstOrNull().orEmpty() }
    }

    private fun <T> onMain(block: () -> T): T = runBlocking(Dispatchers.Main) {
        kotlinx.coroutines.withTimeout(MAIN_TIMEOUT_MS) { block() }
    }

    @Synchronized
    private fun pinOk(pin: String?): Boolean {
        val now = SystemClock.elapsedRealtime()
        if (pin.isNullOrEmpty() || now < pinRestUntil) return false
        if (AerialSettings.pinMatches(pin)) { pinMisses = 0; return true }
        if (++pinMisses >= 5) { pinMisses = 0; pinRestUntil = now + 60_000L }
        return false
    }
    private var pinMisses = 0
    private var pinRestUntil = 0L

    private fun kidsState(): JSONObject {
        val r = Restricted
        val now = System.currentTimeMillis()
        return JSONObject()
            .put("enabled", r.enabled)
            .put("active", r.active)
            .put("kind", r.kind.key)
            .put("pinSet", AerialSettings.pinSet)
            .put("pinArrows", AerialSettings.pinArrows)
            .put("usedMin", r.usage.usedMs / 60_000L)
            .put("limitMin", r.limitToday(now))
            .put("allowUntil", r.usage.allowUntil.takeIf { it > now } ?: 0L)
            .put("allowToday", r.usage.allowUntil > now && r.usage.allowUntil == KidsTime.endOfToday(now))
            .put("lock", when (r.lock) { is KidsLock.Break -> "break"; KidsLock.DayUsed -> "day"; KidsLock.Late -> "late"; null -> "" })
            .put("startMinute", r.rules.startMinute)
            .put("endMinute", r.rules.endMinute)
            .put("blockOthers", r.blockOthers)
            .put("guard", HomeGuardService.isRunning)
            .put("weekdayMinutes", r.rules.weekdayMinutes)
            .put("weekendMinutes", r.rules.weekendMinutes)
            .put("breakEvery", r.rules.breakEvery)
            .put("breakMinutes", r.rules.breakMinutes)
            .put("allowed", JSONArray(r.allowed))
            .put("candidates", JSONArray().apply {
                AppCatalog.kidsCandidates.forEach { e ->
                    put(JSONObject().put("key", e.key).put("label", e.label).put("source", e.source != null))
                }
            })
    }

    private fun kidsConfig(f: Map<String, String>): Response {
        fun int(key: String, default: Int) = f[key]?.trim()?.toIntOrNull() ?: default
        val current = Restricted.rules
        val rules = RestrictedRules(
            weekdayMinutes = int("weekday", current.weekdayMinutes),
            weekendMinutes = int("weekend", current.weekendMinutes),
            startMinute = int("start", current.startMinute),
            endMinute = int("end", current.endMinute),
            breakEvery = int("breakEvery", current.breakEvery),
            breakMinutes = int("breakMinutes", current.breakMinutes),
        )
        val known = AppCatalog.kidsCandidates.mapTo(HashSet()) { it.key }
        val allowed = f["allowed"]?.split('\n')?.map { it.trim() }?.filter { it in known }?.distinct() ?: Restricted.allowed
        val on = f["enabled"]?.let { it == "1" } ?: Restricted.enabled
        val kind = f["kind"]?.let { RestrictedKind.of(it) } ?: Restricted.kind
        if (!rules.valid || (on && allowed.isEmpty())) return json(state().put("saved", false))
        onMain {
            Restricted.chooseKind(kind)
            f["block"]?.let { Restricted.chooseBlockOthers(it == "1") }
            Restricted.chooseRules(rules)
            Restricted.chooseAllowed(allowed)
            if (on != Restricted.enabled) {
                Restricted.chooseEnabled(on)
                if (on) Restricted.start()
            }
            KidsWatch.poke()
        }
        return json(state().put("saved", true))
    }

    private fun json(o: JSONObject) = newFixedLengthResponse(Response.Status.OK, "application/json; charset=utf-8", o.toString())

    private fun text(status: Response.Status, msg: String) = newFixedLengthResponse(status, "text/plain; charset=utf-8", msg)

    companion object {
        val PORT = when {
            com.acplus.tv.BuildConfig.BETA -> 18799
            com.acplus.tv.BuildConfig.APPLICATION_ID.endsWith(".test") -> 8798
            else -> 8799
        }
        private const val TAG = "AerialPhone"
        private const val MAX_UPLOAD = 200L * 1024 * 1024
        private const val MAX_FORM_BODY = 64L * 1024
        private const val MAIN_TIMEOUT_MS = 15_000L
        private const val FOLDER_NAME_MAX = 24

        internal fun isBodyTooLarge(headers: Map<String, String>, limit: Long = MAX_UPLOAD): Boolean {
            val te = headers["transfer-encoding"].orEmpty()
            if (te.contains("chunked", ignoreCase = true)) return true
            val raw = headers["content-length"] ?: return false
            val len = raw.trim().toLongOrNull() ?: return true
            return len < 0L || len > limit
        }

        internal fun escapeHtml(text: String): String = buildString(text.length) {
            for (ch in text) when (ch) {
                '&' -> append("&amp;")
                '<' -> append("&lt;")
                '>' -> append("&gt;")
                '"' -> append("&quot;")
                '\'' -> append("&#39;")
                else -> append(ch)
            }
        }

        internal fun sameOriginHost(origin: String, host: String): Boolean = runCatching {
            val uri = java.net.URI(origin)
            val originHost = uri.host ?: return false
            val originPort = if (uri.port != -1) uri.port else if (uri.scheme == "https") 443 else 80
            val parts = host.split(':')
            val reqHost = parts[0]
            val reqPort = parts.getOrNull(1)?.toIntOrNull() ?: 80
            originHost.equals(reqHost, ignoreCase = true) && originPort == reqPort
        }.getOrDefault(false)

        @Volatile
        private var running: PhoneServer? = null

        @Synchronized
        fun stopServer() {
            running?.let { runCatching { it.stop() } }
            running = null
        }

        @Synchronized
        fun listen(context: Context): PhoneServer? {
            running?.let { if (it.isAlive) return it }
            return runCatching {
                PhoneServer(context.applicationContext, token(context)).also {
                    it.start(SOCKET_READ_TIMEOUT, true)
                    running = it
                }
            }.onFailure { Log.w(TAG, "could not listen", it) }.getOrNull()
        }

        @Synchronized
        fun start(context: Context): String? {
            val ip = lanAddress(context) ?: return null
            val server = listen(context) ?: return null
            return "http://$ip:$PORT/${server.token}/"
        }

        private fun token(context: Context): String {
            val prefs = context.getSharedPreferences("phone_page", Context.MODE_PRIVATE)
            prefs.getString("token", null)?.takeIf { it.length == 8 }?.let { return it }
            return newToken().also { prefs.edit().putString("token", it).apply() }
        }

        private fun newToken(): String {
            val alphabet = "abcdefghjkmnpqrstuvwxyz23456789"
            val rnd = SecureRandom()
            return (1..8).map { alphabet[rnd.nextInt(alphabet.length)] }.joinToString("")
        }

        fun lanAddress(context: Context): String? {
            val cm = context.getSystemService<ConnectivityManager>() ?: return null
            val current = cm.currentNetwork()
            val networks = runCatching { cm.allNetworks.toList() }.getOrDefault(emptyList())
            val lan = networks.filter { n ->
                val caps = runCatching { cm.getNetworkCapabilities(n) }.getOrNull() ?: return@filter false
                !caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) &&
                    (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) || caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET))
            }.sortedByDescending { it == current }
            return (lan + listOfNotNull(current)).firstNotNullOfOrNull { n ->
                runCatching { cm.getLinkProperties(n) }.getOrNull()?.linkAddresses?.map { it.address }
                    ?.firstOrNull { it is Inet4Address && !it.isLoopbackAddress && !it.isLinkLocalAddress && !isBenchmark(it) }
            }?.hostAddress
        }

        private fun isBenchmark(address: java.net.InetAddress): Boolean {
            val b = address.address
            return b.size == 4 && (b[0].toInt() and 0xff) == 198 && (b[1].toInt() and 0xfe) == 18
        }

        fun qr(text: String, scale: Int = 8): Bitmap {
            val matrix = QRCodeWriter().encode(
                text, BarcodeFormat.QR_CODE, 0, 0,
                mapOf(EncodeHintType.MARGIN to 0, EncodeHintType.ERROR_CORRECTION to ErrorCorrectionLevel.M),
            )
            val n = matrix.width
            val bmp = createBitmap(n * scale, n * scale)
            for (y in 0 until n) for (x in 0 until n) {
                if (matrix[x, y]) for (dy in 0 until scale) for (dx in 0 until scale) bmp.setPixel(x * scale + dx, y * scale + dy, Color.BLACK)
                else for (dy in 0 until scale) for (dx in 0 until scale) bmp.setPixel(x * scale + dx, y * scale + dy, Color.WHITE)
            }
            return bmp
        }
    }
}

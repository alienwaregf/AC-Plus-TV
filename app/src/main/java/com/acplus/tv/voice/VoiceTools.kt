package com.acplus.tv.voice

import android.content.Context
import android.content.Intent
import android.media.AudioManager
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import android.util.Log
import com.acplus.tv.LocalAdbGrants
import com.acplus.tv.SystemSlimmingActivity
import com.acplus.tv.settings.AerialSettings
import com.acplus.tv.system.Brightness
import com.acplus.tv.tmdb.TmdbTrending
import com.acplus.tv.wallpaper.ScreensaverMode
import com.acplus.tv.wallpaper.Wallpapers
import com.acplus.tv.weather.Weather
import org.json.JSONArray
import org.json.JSONObject

/**
 * High-privilege TV tool bridge shared by both domestic (SiliconFlow/OpenAI)
 * and international (Gemini Live) voice backends.
 */
object VoiceTools {
    private const val TAG = "VoiceTools"
    private val main = Handler(Looper.getMainLooper())

    interface HostBridge {
        fun listAppSummaries(): List<Pair<String, String>> // (label, packageName)
        fun launchAppByQuery(query: String): String?
        fun listInputSummaries(): List<Pair<String, String>> // (label, id)
        fun switchInputByQuery(query: String): String?
        fun openBuiltInPage(page: String): String
        fun startScreensaverNow()
    }

    @Volatile var host: HostBridge? = null

    private fun runMain(block: () -> Unit) {
        if (Looper.myLooper() == Looper.getMainLooper()) block() else main.post(block)
    }

    /** OpenAI / SiliconFlow JSON schema array for `tools`. */
    fun openAiToolsJson(): JSONArray {
        val arr = JSONArray()
        for (decl in toolSpecs()) {
            arr.put(
                JSONObject()
                    .put("type", "function")
                    .put("function", decl),
            )
        }
        return arr
    }

    /** Gemini Live `functionDeclarations` array. */
    fun geminiDeclarationsJson(): JSONArray {
        val arr = JSONArray()
        for (decl in toolSpecs()) arr.put(decl)
        return arr
    }

    private fun toolSpecs(): List<JSONObject> = listOf(
        fn(
            "list_apps",
            "List installed TV apps (name and package) so you can find the exact app to open.",
            JSONObject(),
        ),
        fn(
            "open_app",
            "Launch any installed TV app by its Chinese/English name, nickname (e.g. B站, 油管, 虎牙, 奈飞, AfuseKtV), or package name. Set continue_after=true ONLY when the user asked for a multi-step goal inside that app (e.g. '打开某软件并播放XX') so you receive the app's new screen and keep going.",
            JSONObject()
                .put("query", prop("string", "App name or package name"))
                .put("continue_after", prop("boolean", "Set true only if more steps are needed after this app opens")),
            listOf("query"),
        ),
        fn(
            "list_inputs",
            "List available HDMI / Live TV signal sources on this TV.",
            JSONObject(),
        ),
        fn(
            "switch_input",
            "Switch the TV to an HDMI or Live TV signal source (e.g. HDMI 1, HDMI 2, PS5, Apple TV).",
            JSONObject().put("query", prop("string", "Input name or number")),
            listOf("query"),
        ),
        fn(
            "set_volume",
            "Control TV volume: up, down, mute, unmute, or set to a specific percent (0-100).",
            JSONObject()
                .put("action", prop("string", "One of: up, down, mute, unmute, set"))
                .put("level", prop("integer", "Target volume percentage 0-100 when action=set")),
            listOf("action"),
        ),
        fn(
            "set_brightness",
            "Adjust TV screen backlight brightness up or down.",
            JSONObject()
                .put("direction", prop("string", "One of: up, down"))
                .put("steps", prop("integer", "Number of steps (1-5, default 2)")),
            listOf("direction"),
        ),
        fn(
            "set_wallpaper",
            "Switch AC+ desktop wallpaper mode (aerial=航拍, trending=资深影迷, focus_stage=焦点视界, videos=我的视频).",
            JSONObject().put("mode", prop("string", "One of: aerial, trending, focus_stage, videos")),
            listOf("mode"),
        ),
        fn(
            "set_screensaver",
            "Switch AC+ screensaver mode and optionally start it immediately.",
            JSONObject()
                .put("mode", prop("string", "One of: aerial, trending, poster_wall, videos"))
                .put("start_now", prop("boolean", "True to enter screensaver immediately")),
            listOf("mode"),
        ),
        fn(
            "control_trailer",
            "Control Cinephile trending movie/trailer carousel on the desktop.",
            JSONObject().put("action", prop("string", "One of: next, prev, captions_on, captions_off")),
            listOf("action"),
        ),
        fn(
            "get_weather",
            "Get current temperature, weather condition, and multi-day forecast for the local city or any specified city.",
            JSONObject().put("city", prop("string", "Optional city name (e.g. '武汉', '北京', 'Tokyo'). Omit for the TV's local city.")),
        ),
        fn(
            "open_page",
            "Open a built-in AC+ or Android TV page. Set continue_after=true ONLY when the user asked for a multi-step goal inside that page (e.g. '安装应用市场里最后一个软件', '去设置里连蓝牙') so you receive the page's new screen and keep going.",
            JSONObject()
                .put("page", prop("string", "One of: home, slimming, weather, store, control_center, settings, wifi, bluetooth"))
                .put("continue_after", prop("boolean", "Set true only if more steps are needed after this page opens")),
            listOf("page"),
        ),
        fn(
            "set_acplus_setting",
            "Toggle or update an AC+ launcher setting.",
            JSONObject()
                .put("key", prop("string", "One of: screensaver_clock, show_weather, trailer_captions, wallpaper_always_moves, home_columns"))
                .put("value", prop("string", "Boolean 'true'/'false' or integer '4'/'5'/'6'")),
            listOf("key", "value"),
        ),
        fn(
            "media_control",
            "Control media playback and seeking across ANY active video/music TV app. Supports play_pause, play, pause, next, previous, seek_by (relative seconds, positive=FF, negative=RW), seek_to (absolute timestamp in seconds).",
            JSONObject()
                .put("action", prop("string", "One of: play_pause, play, pause, next, previous, seek_by, seek_to"))
                .put("seconds", prop("integer", "Seconds for seek_by (e.g. 30 or -60) or seek_to (e.g. 930 for 15m30s)")),
            listOf("action"),
        ),
        fn(
            "screen_control",
            "Control the currently visible screen inside ANY foreground TV app. Use 'click_text' to click any visible title/button listed in [当前画面元素] (supports Chinese homophones!), 'click_nth' for the Nth visible card, 'dpad' with moves array (up/down/left/right/ok/back/home) for remote navigation, 'auto_scroll' with direction (right/left/down/up) to continuously browse until user says stop, 'stop_scroll' to stop auto browsing, 'input_text' for search boxes, or 'back'/'home'.",
            JSONObject()
                .put("action", prop("string", "One of: list, click_nth, click_text, dpad, auto_scroll, stop_scroll, input_text, back, home"))
                .put("index", prop("integer", "1-based item index for click_nth"))
                .put("text", prop("string", "Target text for click_text or text to type for input_text"))
                .put("direction", prop("string", "Direction for auto_scroll: right, left, down, up"))
                .put("interval_ms", prop("integer", "Optional interval in ms for auto_scroll (default 1500)"))
                .put("moves", JSONObject().put("type", "array").put("items", JSONObject().put("type", "string")).put("description", "Sequence of remote keys for dpad: up, down, left, right, ok, back, home"))
                .put("continue_after", prop("boolean", "Set true ONLY for intermediate steps of a multi-step user goal (e.g. clicking '设置' -> '关于' -> '更新', or opening a movie detail page before clicking '播放'). System will wait for the new screen and return updated UI items so you can continue autonomously. Omit or set false on the final step.")),
            listOf("action"),
        ),
        fn(
            "show_app_picker",
            "Display an Apple TV-style frosted app picker popup on screen when the user asks a general category intent (e.g. '我想看电影', '电视剧', '我想听歌') OR when global_search reports no system global search, and multiple matching apps are installed. Pick up to 6 truly relevant installed apps from [已装应用] (video apps for movies/shows, music apps for songs, live TV apps for channels).",
            JSONObject()
                .put("title", prop("string", "Short friendly Chinese title matching the user's request, e.g. '想用哪款看呢？' or '想用哪款听歌呢？'"))
                .put("packages", JSONObject().put("type", "array").put("items", JSONObject().put("type", "string")).put("description", "Up to 6 installed package names or app labels from [已装应用]"))
                .put("search_query", prop("string", "Optional movie/show/song title to search automatically after the user picks an app")),
            listOf("title", "packages"),
        ),
        fn(
            "global_search",
            "Directly search for a specific movie, show, video, or song via Android search Intent (one-step, fastest, zero extra steps!). Prefer this whenever the user asks to search/find/watch a specific title in a named app (pass app package or name) or in the current foreground app. NEVER call for general chat.",
            JSONObject()
                .put("query", prop("string", "Exact movie, show, video, or song title only"))
                .put("app", prop("string", "Optional target app name or packageName from [已装应用]; omit to search in current foreground app or system global search")),
            listOf("query"),
        ),
        fn(
            "see_screen",
            "GLOBAL VISION SCREEN RECOGNITION: Take a live screenshot of the TV (works across ANY foreground TV app) and use a Vision-Language Model to either click/navigate any visible item on screen OR inspect visual layout/loading state/icons. Set continue_after=true when you need to inspect the visual result and perform a follow-up action right after.",
            JSONObject()
                .put("query", prop("string", "What the user wants to click, find, translate, or ask about the current TV screen"))
                .put("continue_after", prop("boolean", "Set true if you need to inspect the visual result and immediately perform a follow-up action")),
            listOf("query"),
        ),
        fn(
            "save_memory",
            "LONG-TERM MEMORY: Permanently remember a user preference, habit, or app-specific interaction rule taught by the user. Saved memories persist across sessions and device reboots.",
            JSONObject().put("note", prop("string", "Concise rule/habit to remember permanently")),
            listOf("note"),
        ),
        fn(
            "forget_memory",
            "Delete previously saved long-term memories matching a keyword.",
            JSONObject().put("keyword", prop("string", "Keyword of the memory to remove")),
            listOf("keyword"),
        ),
        fn(
            "set_wake_word",
            "Set, rename, or clear the voice assistant's wake word / name when the user says things like '你以后就叫贾维斯', '把唤醒词改成小宝', or '取消唤醒词'. Pass empty string to clear.",
            JSONObject().put("wake_word", prop("string", "New wake word / assistant name, or empty string to clear")),
            listOf("wake_word"),
        ),
        fn(
            "smart_home",
            "Control or query smart home devices and scenes via Home Assistant (lights, AC/climate, curtains/covers, switches, fans, scenes like 观影模式, indoor temperature/humidity).",
            JSONObject()
                .put("action", prop("string", "One of: status, on, off, toggle, trigger, open, close, set_temp"))
                .put("target", prop("string", "Device or scene name/keyword (e.g. '客厅灯', '观影模式', '卧室空调'); omit for status"))
                .put("temperature", prop("integer", "Target Celsius temperature when action is set_temp")),
            listOf("action"),
        ),
        fn(
            "adb_shell",
            "HIGH-PRIVILEGE SYSTEM TOOL: Execute a local/wireless ADB shell command on this Android TV (e.g. 'pm uninstall <pkg>' to uninstall an app, 'pm grant <pkg> <perm>' or 'appops set <pkg> REQUEST_INSTALL_PACKAGES allow' for permissions, 'am force-stop <pkg>', 'pm disable-user <pkg>', 'input keyevent 26' for sleep/power, 'reboot'). Use whenever no higher-level tool covers the user's request.",
            JSONObject().put("command", prop("string", "Shell command to execute via local ADB")),
            listOf("command"),
        ),
    )

    private fun prop(type: String, desc: String) =
        JSONObject().put("type", type).put("description", desc)

    private fun fn(name: String, desc: String, props: JSONObject, required: List<String> = emptyList()): JSONObject =
        JSONObject()
            .put("name", name)
            .put("description", desc)
            .put(
                "parameters",
                JSONObject()
                    .put("type", "object")
                    .put("properties", props)
                    .apply { if (required.isNotEmpty()) put("required", JSONArray(required)) },
            )

    /** Execute a tool call synchronously on an IO/background thread and return a concise result string. */
    fun execute(context: Context, name: String, args: JSONObject): String {
        val app = context.applicationContext
        Log.i(TAG, "execute tool=$name args=$args")
        return runCatching {
            when (name) {
                "list_apps" -> {
                    val list = host?.listAppSummaries().orEmpty()
                    if (list.isEmpty()) "No apps loaded yet."
                    else list.take(60).joinToString("; ") { "${it.first}(${it.second})" }
                }
                "open_app" -> {
                    val q = args.optString("query").trim()
                    if (q.isEmpty()) return "Missing app query."
                    VoiceAssistant.dismissAppChoices()
                    val launched = host?.launchAppByQuery(q)
                    if (launched != null) "已打开 $launched"
                    else fallbackLaunchPackage(app, q)
                }
                "list_inputs" -> {
                    val list = host?.listInputSummaries().orEmpty()
                    if (list.isEmpty()) "未检测到可用信号源。"
                    else list.joinToString(", ") { it.first }
                }
                "switch_input" -> {
                    val q = args.optString("query").trim()
                    if (q.isEmpty()) return "请说明要切换的信号源。"
                    val switched = host?.switchInputByQuery(q)
                    if (switched != null) "已切换到 $switched" else "未找到匹配「$q」的信号源。"
                }
                "set_volume" -> handleVolume(app, args.optString("action"), args.optInt("level", -1))
                "set_brightness" -> handleBrightness(app, args.optString("direction"), args.optInt("steps", 2))
                "set_wallpaper" -> handleWallpaper(args.optString("mode"))
                "set_screensaver" -> handleScreensaver(args.optString("mode"), args.optBoolean("start_now", false))
                "control_trailer" -> handleTrailer(args.optString("action"))
                "get_weather" -> handleWeather(app, args.optString("city").trim())
                "open_page" -> handleOpenPage(app, args.optString("page"))
                "set_acplus_setting" -> handleSetting(args.optString("key"), args.optString("value"))
                "media_control" -> handleMedia(app, args.optString("action"), args.optInt("seconds", 30))
                "screen_control" -> handleScreenControl(app, args)
                "dpad", "back", "home", "click_text", "click_nth" -> {
                    val normalized = JSONObject(args.toString()).put("action", name)
                    handleScreenControl(app, normalized)
                }
                "show_app_picker" -> handleShowAppPicker(args)
                "global_search" -> handleGlobalSearch(app, args.optString("query"), args.optString("app"))
                "see_screen" -> VoiceVision.analyzeAndAct(app, args.optString("query"))
                "save_memory" -> VoiceMemory.save(args.optString("note"))
                "forget_memory" -> VoiceMemory.forget(args.optString("keyword"))
                "set_wake_word" -> {
                    val w = args.optString("wake_word").trim()
                    runMain {
                        VoiceConfig.update(wakeWord = w)
                        VoiceAssistant.refreshStandby()
                    }
                    if (w.isBlank()) "已关闭唤醒词监听，后续可按遥控器语音键唤醒我。" else "好的，以后我就是「$w」了，叫我名字就能唤醒我。"
                }
                "smart_home" -> handleSmartHome(
                    args.optString("action"),
                    args.optString("target"),
                    args.optInt("temperature", -1),
                )
                "adb_shell" -> handleAdbShell(app, args.optString("command"))
                else -> "未知工具: $name"
            }
        }.getOrElse { e ->
            Log.w(TAG, "tool $name failed", e)
            "执行失败：${e.message}"
        }
    }

    private fun fallbackLaunchPackage(app: Context, query: String): String {
        val pm = app.packageManager
        val direct = pm.getLeanbackLaunchIntentForPackage(query) ?: pm.getLaunchIntentForPackage(query)
        if (direct != null) {
            direct.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            runMain { runCatching { app.startActivity(direct) } }
            return "已打开 $query"
        }
        return "未在电视上找到「$query」应用。"
    }

    private fun handleVolume(app: Context, action: String, level: Int): String {
        val am = app.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val stream = AudioManager.STREAM_MUSIC
        val max = am.getStreamMaxVolume(stream).coerceAtLeast(1)
        when (action.lowercase()) {
            "up" -> {
                val cur = am.getStreamVolume(stream)
                val next = (cur + (max / 10).coerceAtLeast(1)).coerceAtMost(max)
                am.setStreamVolume(stream, next, AudioManager.FLAG_SHOW_UI)
                return "音量已调高至 ${next * 100 / max}%"
            }
            "down" -> {
                val cur = am.getStreamVolume(stream)
                val next = (cur - (max / 10).coerceAtLeast(1)).coerceAtLeast(0)
                am.setStreamVolume(stream, next, AudioManager.FLAG_SHOW_UI)
                return "音量已调低至 ${next * 100 / max}%"
            }
            "mute" -> {
                am.adjustStreamVolume(stream, AudioManager.ADJUST_MUTE, AudioManager.FLAG_SHOW_UI)
                return "已静音"
            }
            "unmute" -> {
                am.adjustStreamVolume(stream, AudioManager.ADJUST_UNMUTE, AudioManager.FLAG_SHOW_UI)
                return "已取消静音"
            }
            "set" -> {
                val pct = level.coerceIn(0, 100)
                val target = (pct * max + 50) / 100
                am.setStreamVolume(stream, target, AudioManager.FLAG_SHOW_UI)
                return "音量已设为 $pct%"
            }
            else -> return "不支持的音量操作: $action"
        }
    }

    private fun handleBrightness(app: Context, direction: String, steps: Int): String {
        val dir = if (direction.equals("down", ignoreCase = true)) -1 else 1
        var last: Float? = null
        repeat(steps.coerceIn(1, 5)) {
            Brightness.adjust(app, dir)?.let { last = it }
        }
        val pct = last?.let { "${Math.round(it * 100)}%" }
        return if (pct != null) "屏幕亮度已调整至 $pct" else "已尝试调整亮度（当前机型可能不支持第三方调节背光）"
    }

    private fun handleWallpaper(mode: String): String {
        val (id, label) = when (mode.lowercase()) {
            "aerial", "航拍" -> Wallpapers.LIVE to "航拍"
            "trending", "cinephile", "资深影迷" -> Wallpapers.TRENDING to "资深影迷"
            "focus_stage", "focusstage", "topshelf", "top_shelf", "auto", "焦点视界" -> Wallpapers.AUTO to "焦点视界"
            "videos", "我的视频" -> Wallpapers.VIDEOS to "我的视频"
            else -> return "未知壁纸模式: $mode"
        }
        runMain { Wallpapers.select(id) }
        return "壁纸已切换为$label"
    }

    private fun handleScreensaver(mode: String, startNow: Boolean): String {
        val (target, label) = when (mode.lowercase()) {
            "aerial", "航拍" -> ScreensaverMode.Aerial to "航拍"
            "trending", "cinephile", "资深影迷" -> ScreensaverMode.Trending to "资深影迷"
            "poster_wall", "posterwall", "海报墙" -> ScreensaverMode.PosterWall to "海报墙"
            "videos", "我的视频" -> ScreensaverMode.Videos to "我的视频"
            else -> null to mode
        }
        runMain {
            if (target != null) Wallpapers.chooseScreensaver(target)
            if (startNow) host?.startScreensaverNow()
        }
        return if (startNow) "已进入屏保" else "屏保已切换为$label"
    }

    private fun handleTrailer(action: String): String {
        val count = TmdbTrending.items.size
        when (action.lowercase()) {
            "next" -> {
                if (count > 0) runMain { TmdbTrending.currentIndex = (TmdbTrending.currentIndex + 1) % count }
                return "已切换到下一部影片"
            }
            "prev" -> {
                if (count > 0) runMain { TmdbTrending.currentIndex = (TmdbTrending.currentIndex - 1 + count) % count }
                return "已切换到上一部影片"
            }
            "captions_on" -> {
                runMain { AerialSettings.chooseTrailerCaptions(true) }
                return "已开启预告片字幕"
            }
            "captions_off" -> {
                runMain { AerialSettings.chooseTrailerCaptions(false) }
                return "已关闭预告片字幕"
            }
            else -> return "未知预告片操作: $action"
        }
    }

    private fun queryOpenMeteoCityWeather(city: String): String? {
        val enc = java.net.URLEncoder.encode(city, "UTF-8")
        fun getJson(urlStr: String): JSONObject? {
            val conn = (java.net.URL(urlStr).openConnection() as java.net.HttpURLConnection).apply {
                connectTimeout = 6_000
                readTimeout = 8_000
                setRequestProperty("User-Agent", "ACPlus-TV")
            }
            return try {
                if (conn.responseCode !in 200..299) return null
                JSONObject(conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() })
            } finally {
                conn.disconnect()
            }
        }
        val geo = getJson("https://geocoding-api.open-meteo.com/v1/search?name=$enc&count=1&language=zh&format=json")
            ?.optJSONArray("results")?.optJSONObject(0) ?: return null
        val lat = geo.optDouble("latitude", Double.NaN)
        val lon = geo.optDouble("longitude", Double.NaN)
        if (lat.isNaN() || lon.isNaN()) return null
        val name = geo.optString("name", city).ifBlank { city }
        val fc = getJson(
            "https://api.open-meteo.com/v1/forecast?latitude=$lat&longitude=$lon" +
                "&current=temperature_2m,relative_humidity_2m,weather_code" +
                "&daily=weather_code,temperature_2m_max,temperature_2m_min&timezone=auto&forecast_days=4",
        ) ?: return null

        fun wmoText(code: Int): String = when (code) {
            0 -> "晴"
            1, 2 -> "多云"
            3 -> "阴"
            45, 48 -> "雾"
            51, 53, 55, 56, 57 -> "毛毛雨"
            61, 63, 65, 66, 67, 80, 81, 82 -> "雨"
            71, 73, 75, 77, 85, 86 -> "雪"
            95, 96, 99 -> "雷阵雨"
            else -> "多云"
        }

        val sb = StringBuilder()
        val cur = fc.optJSONObject("current")
        if (cur != null) {
            val t = Math.round(cur.optDouble("temperature_2m", 0.0))
            val hum = Math.round(cur.optDouble("relative_humidity_2m", 0.0))
            val cond = wmoText(cur.optInt("weather_code", 0))
            sb.append("$name 当前 ${t}°C，$cond，湿度 ${hum}%。")
        }
        val daily = fc.optJSONObject("daily")
        val dates = daily?.optJSONArray("time")
        val codes = daily?.optJSONArray("weather_code")
        val highs = daily?.optJSONArray("temperature_2m_max")
        val lows = daily?.optJSONArray("temperature_2m_min")
        val labels = arrayOf("今天", "明天", "后天")
        if (dates != null && codes != null && highs != null && lows != null) {
            sb.append("\n未来预报：")
            for (i in 0 until minOf(dates.length(), 4)) {
                val label = labels.getOrNull(i) ?: dates.optString(i)
                val cond = wmoText(codes.optInt(i, 0))
                val lo = Math.round(lows.optDouble(i, 0.0))
                val hi = Math.round(highs.optDouble(i, 0.0))
                sb.append("$label $cond ${lo}°C~${hi}°C；")
            }
        }
        return sb.toString().takeIf { it.isNotBlank() }
    }

    @Volatile private var cachedChinaIp: Boolean? = null

    private fun isChinaIp(context: Context): Boolean {
        cachedChinaIp?.let { return it }
        val cn = runCatching { com.acplus.tv.CityLookup.ipLocatedCity(context) != null }.getOrDefault(false)
        cachedChinaIp = cn
        return cn
    }

    private fun handleWeather(context: Context, cityQuery: String = ""): String {
        if (cityQuery.isNotBlank()) {
            val china = isChinaIp(context)
            val remote = if (china) {
                runCatching { com.acplus.tv.QWeatherClient.queryCitySummary(context, cityQuery) }.getOrNull()
                    ?: runCatching { queryOpenMeteoCityWeather(cityQuery) }.getOrNull()
            } else {
                runCatching { queryOpenMeteoCityWeather(cityQuery) }.getOrNull()
            }
            if (!remote.isNullOrBlank()) return remote
        }
        // Trigger on-demand 7-day forecast load if QWeather page data isn't cached yet
        if (Weather.pageData == null) {
            runMain { runCatching { Weather.refreshPage(false) } }
            val deadline = System.currentTimeMillis() + 1800L
            while (Weather.pageData == null && System.currentTimeMillis() < deadline) {
                try { Thread.sleep(100) } catch (_: InterruptedException) { break }
            }
        }
        val page = Weather.pageData
        val cur = Weather.now
        if (page == null && cur == null) {
            return "暂未获取到天气数据，请先在手机网页设置城市或和风天气 Key。"
        }
        val sb = StringBuilder()
        val city = page?.city?.takeIf { it.isNotBlank() }
            ?: Weather.place?.takeIf { it.isNotBlank() }
            ?: "当前位置"
        val tempC = page?.tempC ?: cur?.celsius
        val cond = page?.text?.takeIf { it.isNotBlank() }
            ?: cur?.conditionText?.takeIf { it.isNotBlank() }
            ?: cur?.kind?.name.orEmpty()
        sb.append("$city 当前 ${tempC}°C，$cond")
        val hi = page?.high ?: cur?.high
        val lo = page?.low ?: cur?.low
        if (hi != null && lo != null) sb.append("，今日 ${lo}°C 到 ${hi}°C")
        page?.feelsLike?.let { sb.append("，体感 ${it}°C") }
        page?.humidity?.let { sb.append("，湿度 ${it.toInt()}%") }
        val aqiStr = page?.aqiCategory?.takeIf { it.isNotBlank() }
            ?.let { cat -> page.aqiValue?.takeIf { it.isNotBlank() }?.let { "$cat($it)" } ?: cat }
            ?: cur?.aqi?.takeIf { it.isNotBlank() }
        if (!aqiStr.isNullOrBlank()) sb.append("，空气质量 $aqiStr")
        val alert = page?.alertTitle?.takeIf { it.isNotBlank() } ?: Weather.alertTitle?.takeIf { it.isNotBlank() }
        if (!alert.isNullOrBlank()) sb.append("，气象预警：$alert")
        sb.append("。")

        val dayLabels = arrayOf("今天", "明天", "后天")
        if (page != null && page.days.isNotEmpty()) {
            sb.append("\n未来 7 天预报：")
            page.days.forEachIndexed { idx, d ->
                val label = dayLabels.getOrNull(idx) ?: (d.date ?: "第${idx + 1}天")
                val datePart = if (idx < dayLabels.size && !d.date.isNullOrBlank()) "(${d.date})" else ""
                val dayCond = d.text?.takeIf { it.isNotBlank() } ?: "—"
                val nightPart = d.nightText?.takeIf { it.isNotBlank() && it != dayCond }?.let { "转$it" }.orEmpty()
                val tempRange = if (d.low != null && d.high != null) "${d.low}~${d.high}°C" else ""
                val rainPart = d.precipProb?.takeIf { it >= 10.0 }?.let { " 降水概率${it.toInt()}%" }.orEmpty()
                sb.append("\n- $label$datePart：$dayCond$nightPart $tempRange$rainPart")
            }
        } else if (cur != null && cur.forecast.isNotEmpty()) {
            sb.append("\n未来预报：")
            cur.forecast.forEach { f ->
                val label = when (f.day) {
                    1 -> "明天"
                    2 -> "后天"
                    else -> "${f.day}天后"
                }
                val txt = f.dayText?.takeIf { it.isNotBlank() } ?: "—"
                val range = if (f.low != null && f.high != null) "${f.low}~${f.high}°C" else ""
                sb.append("\n- $label：$txt $range")
            }
        }
        return sb.toString()
    }

    private fun handleOpenPage(app: Context, page: String): String {
        return when (page.lowercase()) {
            "slimming" -> {
                val i = Intent(app, SystemSlimmingActivity::class.java).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                runMain { runCatching { app.startActivity(i) } }
                "已打开系统瘦身页面"
            }
            "settings" -> {
                val i = Intent(Settings.ACTION_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                runMain { runCatching { app.startActivity(i) } }
                "已打开系统设置"
            }
            "wifi" -> {
                val i = Intent(Settings.ACTION_WIFI_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                runMain { runCatching { app.startActivity(i) } }
                "已打开网络设置"
            }
            "bluetooth" -> {
                val i = Intent(Settings.ACTION_BLUETOOTH_SETTINGS).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                runMain { runCatching { app.startActivity(i) } }
                "已打开蓝牙设置"
            }
            "screensaver" -> {
                runMain { host?.startScreensaverNow() }
                "已启动屏保"
            }
            else -> host?.openBuiltInPage(page) ?: "已尝试打开 $page"
        }
    }

    private fun handleSetting(key: String, value: String): String {
        val b = value.equals("true", ignoreCase = true) || value == "1" || value == "开"
        runMain {
            when (key.lowercase()) {
                "screensaver_clock" -> AerialSettings.chooseScreensaverClock(b)
                "show_weather" -> AerialSettings.chooseShowWeather(b)
                "trailer_captions" -> AerialSettings.chooseTrailerCaptions(b)
                "wallpaper_always_moves" -> AerialSettings.chooseWallpaperAlwaysMoves(b)
                "home_columns" -> value.toIntOrNull()?.let { AerialSettings.chooseHomeColumns(it) }
            }
        }
        return "已更新设置 $key = $value"
    }

    private fun handleMedia(app: Context, action: String, seconds: Int): String =
        when (action.lowercase()) {
            "play_pause" -> VoiceMediaControl.playPause(app)
            "play" -> VoiceMediaControl.play(app)
            "pause", "stop" -> VoiceMediaControl.pause(app)
            "next" -> VoiceMediaControl.next(app)
            "previous", "prev" -> VoiceMediaControl.previous(app)
            "seek_by", "fast_forward" -> VoiceMediaControl.seekBySeconds(app, seconds)
            "rewind" -> VoiceMediaControl.seekBySeconds(app, -kotlin.math.abs(seconds))
            "seek_to" -> VoiceMediaControl.seekToSeconds(app, seconds)
            else -> "未知媒体控制指令: $action"
        }

    private fun handleScreenControl(app: Context, args: JSONObject): String {
        if (!VoiceAccessibilityService.isConnected) {
            if (LocalAdbGrants.ensureVoiceFullPermissions(app)) {
                runCatching { Thread.sleep(500) }
            }
        }
        val action = args.optString("action").lowercase()
        val index = args.optInt("index", 1)
        val text = args.optString("text")
        return when (action) {
            "list" -> {
                val items = VoiceAccessibilityService.collectScreenItems(preferContentCards = false)
                if (items.isEmpty()) "当前画面未读取到文字控件（自绘应用请使用 see_screen）。"
                else items.take(20).joinToString("; ") { "${it.index}.${it.label}" }
            }
            "click_nth" -> VoiceAccessibilityService.clickNthItem(index, preferCards = true)
            "click_text" -> VoiceAccessibilityService.clickByText(text)
            "dpad" -> {
                val arr = args.optJSONArray("moves")
                if (arr == null || arr.length() == 0) return "未提供方向键序列"
                val parsed = ArrayList<String>(arr.length().coerceAtMost(12))
                for (i in 0 until arr.length().coerceAtMost(12)) {
                    val m = arr.optString(i).trim().lowercase()
                    if (m.isNotEmpty()) parsed.add(m)
                }
                if (parsed.isEmpty()) return "无效的方向键序列"
                // Fast-path (<5ms per key): if all moves are back/home and AccessibilityService is connected,
                // execute directly without ~1.5s ADB socket overhead!
                if (VoiceAccessibilityService.isConnected && parsed.all { it == "back" || it == "home" }) {
                    val am = app.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
                    val wasPlaying = am?.isMusicActive == true
                    parsed.forEachIndexed { idx, m ->
                        if (idx > 0) Thread.sleep(650)
                        if (m == "back") VoiceAccessibilityService.globalBack()
                        else VoiceAccessibilityService.globalHome()
                    }
                    // Many TV video players consume the 1st Back to dismiss the on-screen HUD/progress bar,
                    // then the 2nd Back shows "press again to exit" — if audio is still playing after 2 backs,
                    // send one final Back to confirm exit.
                    if (wasPlaying && parsed == listOf("back", "back")) {
                        Thread.sleep(450)
                        if (am?.isMusicActive == true) {
                            VoiceAccessibilityService.globalBack()
                        }
                    }
                    return "已执行遥控操作"
                }
                val cmds = ArrayList<String>(parsed.size * 2)
                var prevCode = -1
                for (m in parsed) {
                    val code = when (m) {
                        "up" -> 19
                        "down" -> 20
                        "left" -> 21
                        "right" -> 22
                        "ok", "center", "enter", "select" -> 23
                        "back" -> 4
                        "home" -> 3
                        else -> -1
                    }
                    if (code > 0) {
                        if (cmds.isNotEmpty()) {
                            cmds.add(if (code == 4 && prevCode == 4) "sleep 0.65" else "sleep 0.14")
                        }
                        cmds.add("input keyevent $code")
                        prevCode = code
                    }
                }
                if (cmds.isEmpty()) return "无效的方向键序列"
                runCatching { LocalAdbGrants.runShellSync(app, cmds.joinToString(" && ")) }
                "已执行遥控操作"
            }
            "auto_scroll" -> {
                val dir = args.optString("direction").ifBlank {
                    args.optJSONArray("moves")?.optString(0).orEmpty()
                }.ifBlank { "right" }
                val interval = args.optLong("interval_ms", 1500L)
                VoiceAssistant.startAutoScroll(dir, interval)
            }
            "stop_scroll" -> {
                VoiceAssistant.stopAutoScroll()
                "已停止翻看"
            }
            "input_text" -> VoiceAccessibilityService.inputText(text)
            "back" -> {
                if (!VoiceAccessibilityService.globalBack()) runCatching { LocalAdbGrants.runShellSync(app, "input keyevent 4") }
                "已返回"
            }
            "home" -> {
                if (!VoiceAccessibilityService.globalHome()) runCatching { LocalAdbGrants.runShellSync(app, "input keyevent 3") }
                "已回到桌面"
            }
            else -> "未知屏幕操作: $action"
        }
    }

    private fun handleShowAppPicker(args: JSONObject): String {
        val title = args.optString("title", "想用哪款呢？").trim().ifEmpty { "想用哪款呢？" }
        val arr = args.optJSONArray("packages") ?: return "未提供应用列表"
        val all = host?.listAppSummaries().orEmpty()
        val chosen = ArrayList<AppChoice>(6)
        val seen = HashSet<String>()
        for (i in 0 until arr.length().coerceAtMost(6)) {
            val q = arr.optString(i).trim().lowercase()
            if (q.isEmpty()) continue
            val match = all.firstOrNull { it.second.lowercase() == q || it.first.lowercase() == q }
                ?: all.firstOrNull { it.first.lowercase().contains(q) || it.second.lowercase().contains(q) }
            if (match != null && seen.add(match.second)) {
                chosen.add(AppChoice(match.first, match.second))
            }
        }
        if (chosen.isEmpty()) return "电视上未找到匹配的应用。"
        if (chosen.size == 1) {
            host?.launchAppByQuery(chosen[0].packageName)
            return "已打开 ${chosen[0].label}"
        }
        val searchQuery = args.optString("search_query", "").trim()
        VoiceAssistant.presentAppChoices(title, chosen, searchQuery = searchQuery)
        return title
    }

    /**
     * Collects live TV state in <5ms locally to inject into every AI turn,
     * so the LLM has real eyes & situational awareness in 1 single round-trip!
     */
    fun buildLiveTvContext(context: Context): String {
        val allApps = host?.listAppSummaries().orEmpty()
        val activePkg = VoiceAccessibilityService.activePackage()
        val activeLabel = when {
            activePkg.isEmpty() || activePkg == context.packageName -> "AC+ 桌面 (${context.packageName}，应用市场/天气/系统瘦身等内置页面均属于此包名)"
            else -> allApps.firstOrNull { it.second == activePkg }?.first?.let { "$it ($activePkg)" } ?: activePkg
        }
        val items = if (activePkg.isNotEmpty()) {
            VoiceAccessibilityService.collectScreenItems(preferContentCards = false).take(26)
        } else {
            emptyList()
        }
        val screenDesc = when {
            items.isNotEmpty() -> items.joinToString(" | ") { "${it.index}.${it.label}" }
            activePkg.isEmpty() || activePkg == context.packageName -> "当前在 AC+ 桌面"
            else -> "自绘/画布应用（无文字控件，如需查看画面或点击某个视频/按钮请调用 see_screen）"
        }
        val am = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
        val playing = if (am?.isMusicActive == true) "正在播放媒体" else "未在播放"
        val picker = VoiceAssistant.currentAppChoices
        val pickerLine = if (picker.isNotEmpty()) {
            val qHint = VoiceAssistant.pendingSearchQuery.takeIf { it.isNotBlank() }?.let {
                "\n当前待搜索片名：$it（若用户选定了应用，请调用 open_app 打开对应包名并设 continue_after=true，打开后继续在应用内搜索并播放）"
            }.orEmpty()
            "\n当前弹窗候选项：" + picker.mapIndexed { idx, c -> "${idx + 1}.${c.label}(${c.packageName})" }.joinToString(" | ") + qHint
        } else ""
        val syntheticKeys = setOf("com.acplus.tv.store", "com.acplus.tv.weather", "com.acplus.tv.voice", "com.acplus.tv.smarthome")
        val appSummary = allApps.take(40).joinToString(", ") { (name, pkg) ->
            if (pkg in syntheticKeys) "$name(内置:${context.packageName})" else "$name($pkg)"
        }
        return "[当前电视状态]\n" +
            "前台应用：$activeLabel\n" +
            "播放状态：$playing\n" +
            "当前画面元素：$screenDesc$pickerLine\n" +
            "已装应用：$appSummary"
    }

    data class AppChoice(val label: String, val packageName: String)

    private fun resolveTargetPackage(app: Context, rawApp: String): String? {
        val hint = rawApp.trim()
        if (hint.isEmpty()) {
            val fg = VoiceAccessibilityService.activePackage().trim()
            return fg.takeIf { it.isNotEmpty() && it != app.packageName }
        }
        val all = host?.listAppSummaries().orEmpty()
        val low = hint.lowercase()
        all.firstOrNull { it.second.equals(hint, ignoreCase = true) }?.let { return it.second }
        all.firstOrNull { it.first.equals(hint, ignoreCase = true) }?.let { return it.second }
        all.firstOrNull { it.first.lowercase().contains(low) || it.second.lowercase().contains(low) }?.let { return it.second }
        return if (hint.contains('.')) hint else null
    }

    private enum class DirectSearchStatus { Verified, UnverifiedUi, Unsupported }

    private fun tryDirectAppSearch(app: Context, targetPkg: String, q: String): DirectSearchStatus {
        val pm = app.packageManager
        val encoded = android.net.Uri.encode(q)
        val candidates = listOf(
            // 1) Standard Android ACTION_SEARCH (MarcoMovie, CatTV, Kodi, Netflix, etc.)
            Pair(
                Intent(Intent.ACTION_SEARCH).apply {
                    setPackage(targetPkg)
                    putExtra(android.app.SearchManager.QUERY, q)
                    putExtra("query", q)
                    putExtra(Intent.EXTRA_TEXT, q)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                },
                false,
            ),
            // 2) Standard Android TV MEDIA_PLAY_FROM_SEARCH
            Pair(
                Intent(android.provider.MediaStore.INTENT_ACTION_MEDIA_PLAY_FROM_SEARCH).apply {
                    setPackage(targetPkg)
                    putExtra(android.app.SearchManager.QUERY, q)
                    putExtra("query", q)
                    putExtra(Intent.EXTRA_TEXT, q)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                },
                false,
            ),
            // 3) Standard App-Link ACTION_VIEW (dynamically verified via PackageManager: YouTube / SmartTube / TizenTube etc.)
            Pair(
                Intent(Intent.ACTION_VIEW, android.net.Uri.parse("https://www.youtube.com/results?search_query=$encoded")).apply {
                    setPackage(targetPkg)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                },
                true,
            ),
        )
        for ((intent, isDirectDeepLink) in candidates) {
            val resolved = runCatching { pm.resolveActivity(intent, 0) }.getOrNull()
            if (resolved?.activityInfo?.packageName == targetPkg) {
                runMain { runCatching { app.startActivity(intent) } }
                Log.i(TAG, "direct_app_search '$q' -> $targetPkg (${intent.action})")
                if (isDirectDeepLink) return DirectSearchStatus.Verified
                // Verify that the app actually navigated to search results rather than staying on its home screen
                Thread.sleep(1_100L)
                val items = VoiceAccessibilityService.collectScreenItems(preferContentCards = false).take(26)
                if (items.isEmpty()) return DirectSearchStatus.Verified // self-drawn canvas app
                val qKey = q.replace(" ", "").take(2).lowercase()
                val matched = qKey.isNotEmpty() && items.any { it.label.lowercase().contains(qKey) }
                return if (matched) DirectSearchStatus.Verified else DirectSearchStatus.UnverifiedUi
            }
        }
        return DirectSearchStatus.Unsupported
    }

    private fun handleGlobalSearch(app: Context, rawQuery: String, rawApp: String = ""): String {
        val q = rawQuery.trim()
        if (q.isEmpty()) return "请告诉我想搜什么"
        val targetPkg = resolveTargetPackage(app, rawApp)
        if (targetPkg != null) {
            val label = host?.listAppSummaries()?.firstOrNull { it.second == targetPkg }?.first ?: targetPkg
            when (tryDirectAppSearch(app, targetPkg, q)) {
                DirectSearchStatus.Verified -> return "已在 $label 中搜索「$q」"
                DirectSearchStatus.UnverifiedUi -> {
                    val items = VoiceAccessibilityService.collectScreenItems(preferContentCards = false).take(26)
                    val screenDesc = items.joinToString(" | ") { "${it.index}.${it.label}" }
                    return "已向 $label 发送搜索指令，但页面未进入搜索结果。当前画面元素：$screenDesc。请改用 screen_control 点击搜索按钮并输入「$q」"
                }
                DirectSearchStatus.Unsupported -> {
                    if (rawApp.isNotBlank()) {
                        return "该应用未开放直接搜索 Intent，请先用 open_app 打开后结合画面搜索「$q」"
                    }
                }
            }
        }

        val pm = app.packageManager
        val searchIntent = Intent(Intent.ACTION_SEARCH).apply {
            putExtra(android.app.SearchManager.QUERY, q)
            putExtra("query", q)
            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        val androidSearchPkgs = listOf(
            "com.google.android.katniss",
            "com.google.android.googlequicksearchbox",
            "com.android.tv.search",
        )
        val candidates = runCatching { pm.queryIntentActivities(searchIntent, 0) }.getOrDefault(emptyList())
        val picked = androidSearchPkgs.firstNotNullOfOrNull { p ->
            candidates.firstOrNull {
                it.activityInfo.packageName == p &&
                    !it.activityInfo.name.contains("AssistProxy", ignoreCase = true)
            }
        }
        if (picked != null) {
            val prevPkg = VoiceAccessibilityService.activePackage()
            searchIntent.setClassName(picked.activityInfo.packageName, picked.activityInfo.name)
            val started = runCatching {
                app.startActivity(searchIntent)
                true
            }.getOrDefault(false)
            if (started) {
                runCatching { Thread.sleep(380) }
                val nowPkg = VoiceAccessibilityService.activePackage()
                if (nowPkg == picked.activityInfo.packageName || (nowPkg.isNotEmpty() && nowPkg != prevPkg)) {
                    Log.i(TAG, "global_search '$q' -> ${picked.activityInfo.packageName}/${picked.activityInfo.name}")
                    return "正在全局搜索「$q」"
                }
                Log.w(TAG, "global_search '${picked.activityInfo.packageName}' did not open search UI (nowPkg=$nowPkg), falling back to app picker")
            }
        }
        // Native Android TV global search is unsupported or failed to open:
        // Let the LLM intelligently pick matching apps from [已装应用] (movies -> video apps, songs -> music apps, etc.)
        // instead of relying on any hardcoded app keyword list!
        return "当前电视不支持系统全局搜索。请根据用户要找的「$q」类型（电影/剧集/音乐/直播等），直接从 [已装应用] 中挑出最相关的软件：若永久记忆已指定默认软件就直接 open_app(continue_after=true)；否则立刻调用 show_app_picker(title='想用哪款找「$q」？', packages=[...], search_query='$q') 让用户选择。"
    }

    private fun handleSmartHome(action: String, target: String, temperature: Int): String {
        val ha = com.acplus.tv.smarthome.HomeAssistant
        if (!ha.isConfigured) return "尚未配置 Home Assistant，请在手机后台的「AC 家」中填写地址与令牌。"
        if (ha.entities.isEmpty()) {
            ha.fetchStatesSync().getOrNull()?.let { fresh ->
                runMain { ha.refreshAsync() }
                if (action == "status") {
                    val ctrl = fresh.filter { it.isControllable }.take(12).joinToString("、") { "${it.name}(${it.displayState})" }
                    return if (ctrl.isNotBlank()) "当前家居设备：$ctrl" else "暂未发现可控设备"
                }
            }
        }
        val act = action.trim().lowercase()
        if (act == "status" || target.isBlank()) {
            val summary = buildList {
                if (ha.ambientTemp.isNotBlank()) add("室内温度 ${ha.ambientTemp}")
                if (ha.ambientHumidity.isNotBlank()) add("湿度 ${ha.ambientHumidity}")
                add(if (ha.activeLightCount > 0) "${ha.activeLightCount} 盏灯开启" else "灯光全关")
            }.joinToString("，")
            val list = ha.controllableEntities.take(10).joinToString("、") { "${it.name}(${it.displayState})" }
            return "$summary。主要设备：$list"
        }
        val q = target.trim().lowercase()
        val domainHint = when {
            q.contains("灯") || q.contains("light") -> "light"
            q.contains("空调") || q.contains("温控") || q.contains("ac") || q.contains("climate") -> "climate"
            q.contains("扫地") || q.contains("吸尘") || q.contains("追觅") || q.contains("vacuum") -> "vacuum"
            q.contains("窗帘") || q.contains("cover") -> "cover"
            q.contains("风扇") || q.contains("fan") -> "fan"
            else -> null
        }
        val match = ha.controllableEntities.firstOrNull { it.name.equals(target.trim(), ignoreCase = true) || it.entityId.equals(target.trim(), ignoreCase = true) }
            ?: ha.controllableEntities.firstOrNull { it.name.lowercase().contains(q) || q.contains(it.name.lowercase()) }
            ?: domainHint?.let { dom -> ha.controllableEntities.firstOrNull { it.domain == dom } }
            ?: return "在 Home Assistant 里没找到「$target」"

        val (service, extra) = when (act) {
            "set_temp" -> if (match.domain == "climate" && temperature in 16..32) {
                "set_temperature" to mapOf<String, Any>("temperature" to temperature)
            } else {
                return "请指定 16~32 度的空调温度"
            }
            "open" -> (if (match.domain == "cover") "open_cover" else "turn_on") to null
            "close" -> (if (match.domain == "cover") "close_cover" else "turn_off") to null
            "on", "trigger" -> (if (match.domain == "cover") "open_cover" else "turn_on") to null
            "off" -> (if (match.domain == "cover") "close_cover" else "turn_off") to null
            else -> when (match.domain) {
                "scene", "script" -> "turn_on" to null
                "cover" -> (if (match.isActive) "close_cover" else "open_cover") to null
                "climate" -> (if (match.isActive) "turn_off" else "turn_on") to null
                else -> "toggle" to null
            }
        }
        val res = ha.callServiceSync(match.domain, service, match.entityId, extra)
        if (res.isSuccess) {
            runMain { ha.refreshAsync() }
            return when (act) {
                "set_temp" -> "已将${match.name}温度设为 ${temperature}°C"
                "on", "open" -> "已打开${match.name}"
                "off", "close" -> "已关闭${match.name}"
                "trigger" -> "已执行${match.name}"
                else -> "已切换${match.name}"
            }
        }
        return "控制${match.name}失败：${res.exceptionOrNull()?.message ?: "请检查网络"}"
    }

    private fun handleAdbShell(app: Context, rawCmd: String): String {
        var cmd = rawCmd.trim()
        if (cmd.isEmpty()) return "空命令"
        // Map synthetic built-in tile keys (store/weather/voice) to the real launcher packageName
        for (synthetic in listOf("com.acplus.tv.store", "com.acplus.tv.weather", "com.acplus.tv.voice")) {
            if (cmd.contains(synthetic)) {
                cmd = cmd.replace(synthetic, app.packageName)
            }
        }
        // Guard only against catastrophic wipe commands
        val lower = cmd.lowercase()
        if (lower.contains("rm -rf /") || lower.contains("mkfs") || lower.contains("dd if=") || lower.contains("format ")) {
            return "已拦截高危格式化/清盘指令。"
        }
        return try {
            val out = LocalAdbGrants.runShellSync(app, cmd).trim()
            if (out.isEmpty()) "已执行成功" else out.take(600)
        } catch (e: Exception) {
            "本机 ADB 未连接或未授权：${e.message}"
        }
    }
}

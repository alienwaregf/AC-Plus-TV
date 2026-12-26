package com.acplus.tv.apps

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import android.util.Xml
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject
import org.xmlpull.v1.XmlPullParser
import java.io.InputStream
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLDecoder
import java.net.URLEncoder
import java.text.SimpleDateFormat
import java.util.Calendar
import java.util.Locale
import java.util.TimeZone

data class YtVideo(
    val id: String,
    val title: String,
    val channel: String,
    val publishedAt: Long,
    val logo: String? = null,
    val handle: String = "",
    val cover: String = "",
    val isShort: Boolean = false,
)

object YoutubeSubs {
    val YOUTUBE_LAUNCH_PKGS = listOf(
        "com.google.android.youtube.tv",
        "com.amazon.firetv.youtube",
        "org.smarttube.stable",
        "org.smarttube.beta",
        "org.bolli.youtube",
        "io.gh.reisxd.tizentube.cobalt",
        "io.gh.reisxd.tizentube",
    )
    val YOUTUBE_PKGS = YOUTUBE_LAUNCH_PKGS.toSet()
    fun firstInstalledLaunchPkg(context: Context): String? {
        val pm = context.packageManager
        for (pkg in YOUTUBE_LAUNCH_PKGS) {
            if (runCatching { pm.getPackageInfo(pkg, 0) }.isSuccess) return pkg
        }
        return null
    }
    private const val TAG = "YoutubeSubs"
    private const val SHARED_KEY = "shared"
    private const val LAUNCHER_PREFS = "launcher_settings"
    private const val RETRY_MS = 3 * 60 * 1000L
    private const val MAX_CHANNELS = 30
    private const val MAX_ITEMS = 30
    private const val RSS_MAX = 15
    private const val MAX_KEYWORDS = 10
    private const val KW_MAX = 15

    var version by mutableIntStateOf(0)
        private set

    private lateinit var app: Context
    private lateinit var prefs: SharedPreferences
    private var started = false
    // Ordinary failures back off per package + mode (subs/keywords): one
    // package or mode failing must not block the others. Only 429
    // rate-limiting (blockedUntil) is shared by everyone.
    private val failedAt = HashMap<String, Long>()
    @Volatile
    private var blockedUntil = 0L
    private val lock = Any()
    private val videosByPkg = HashMap<String, List<YtVideo>>()
    private val kwVideosByPkg = HashMap<String, List<YtVideo>>()
    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private val diffMutex = Mutex()
    // One fetch mutex per package (N-03): the tick and the focus trigger
    // can both pass the TTL check for the same package; the second one
    // re-checks the TTL inside the lock and skips the duplicate round.
    // Subs and keywords modes are mutually exclusive per package, so one
    // mutex per package never blocks the other mode.
    private val fetchMutexes = mutableMapOf<String, Mutex>()

    private fun fetchMutex(pkg: String): Mutex = synchronized(lock) {
        fetchMutexes.getOrPut(pkg) { Mutex() }
    }

    fun init(context: Context) {
        if (started) return
        started = true
        app = context.applicationContext
        prefs = app.getSharedPreferences(LAUNCHER_PREFS, Context.MODE_PRIVATE)
        migratePerPkgToShared()
        val videos = readVideos(SHARED_KEY)
        if (videos.isNotEmpty()) {
            synchronized(lock) { videosByPkg[SHARED_KEY] = videos }
        }
        val kwVideos = readVideos(SHARED_KEY, "yt_kw_cards")
        if (kwVideos.isNotEmpty()) {
            synchronized(lock) { kwVideosByPkg[SHARED_KEY] = kwVideos }
        }
    }

    /** One-time migration: merge any legacy per-client YouTube settings/cache into the shared slot. */
    private fun migratePerPkgToShared() {
        val editor = prefs.edit()
        var dirty = false
        if (!prefs.contains("yt_subs_$SHARED_KEY")) {
            val mergedSubs = LinkedHashSet<String>()
            for (pkg in YOUTUBE_LAUNCH_PKGS) {
                prefs.getString("yt_subs_$pkg", "").orEmpty().split("\n")
                    .map { it.trim() }.filter { it.isNotEmpty() }.forEach { mergedSubs += it }
            }
            if (mergedSubs.isNotEmpty()) {
                editor.putString("yt_subs_$SHARED_KEY", mergedSubs.take(MAX_CHANNELS).joinToString("\n"))
                dirty = true
            }
        }
        if (!prefs.contains("yt_keywords_$SHARED_KEY")) {
            val mergedKw = LinkedHashSet<String>()
            for (pkg in YOUTUBE_LAUNCH_PKGS) {
                prefs.getString("yt_keywords_$pkg", "").orEmpty().split("\n")
                    .map { it.trim() }.filter { it.isNotEmpty() }.forEach { mergedKw += it }
            }
            if (mergedKw.isNotEmpty()) {
                editor.putString("yt_keywords_$SHARED_KEY", mergedKw.take(MAX_KEYWORDS).joinToString("\n"))
                dirty = true
            }
        }
        if (!prefs.contains("yt_mode_$SHARED_KEY")) {
            val existingMode = YOUTUBE_LAUNCH_PKGS.firstNotNullOfOrNull { pkg ->
                prefs.getString("yt_mode_$pkg", null)?.takeIf { it == "keywords" || it == "subs" }
            }
            if (existingMode != null) {
                editor.putString("yt_mode_$SHARED_KEY", existingMode)
                dirty = true
            }
        }
        if (!prefs.contains("yt_cards_$SHARED_KEY")) {
            val legacyPkg = YOUTUBE_LAUNCH_PKGS.firstOrNull { !prefs.getString("yt_cards_$it", "").isNullOrEmpty() }
            if (legacyPkg != null) {
                editor.putString("yt_cards_$SHARED_KEY", prefs.getString("yt_cards_$legacyPkg", ""))
                editor.putLong("yt_cards_at_$SHARED_KEY", prefs.getLong("yt_cards_at_$legacyPkg", 0L))
                dirty = true
            }
        }
        if (!prefs.contains("yt_kw_cards_$SHARED_KEY")) {
            val legacyPkg = YOUTUBE_LAUNCH_PKGS.firstOrNull { !prefs.getString("yt_kw_cards_$it", "").isNullOrEmpty() }
            if (legacyPkg != null) {
                editor.putString("yt_kw_cards_$SHARED_KEY", prefs.getString("yt_kw_cards_$legacyPkg", ""))
                editor.putLong("yt_kw_cards_at_$SHARED_KEY", prefs.getLong("yt_kw_cards_at_$legacyPkg", 0L))
                dirty = true
            }
        }
        if (dirty) editor.apply()
    }

    fun isYoutube(pkg: String): Boolean = pkg in YOUTUBE_PKGS

    fun changed() {
        version++
    }

    private fun sharedSubs(): List<String> =
        if (!::prefs.isInitialized) emptyList()
        else prefs.getString("yt_subs_$SHARED_KEY", "").orEmpty().split("\n").map { it.trim() }.filter { it.isNotEmpty() }

    fun subs(pkg: String): List<String> =
        if (isYoutube(pkg)) sharedSubs() else emptyList()

    fun mode(pkg: String): String {
        if (!::prefs.isInitialized || !isYoutube(pkg)) return "subs"
        return prefs.getString("yt_mode_$SHARED_KEY", "subs").orEmpty().takeIf { it == "keywords" } ?: "subs"
    }

    fun keywords(pkg: String): List<String> {
        if (!::prefs.isInitialized || !isYoutube(pkg)) return emptyList()
        return prefs.getString("yt_keywords_$SHARED_KEY", "").orEmpty().split("\n").map { it.trim() }.filter { it.isNotEmpty() }
    }

    fun setMode(pkg: String, mode: String): Boolean {
        if (!::prefs.isInitialized || !isYoutube(pkg)) return false
        val value = if (mode == "keywords") "keywords" else "subs"
        prefs.edit().putString("yt_mode_$SHARED_KEY", value).apply()
        ioScope.launch { refreshIfStale(pkg) }
        return true
    }

    fun setKeywords(pkg: String, raw: String): Boolean {
        if (!::prefs.isInitialized || !isYoutube(pkg)) return false
        val seen = LinkedHashSet<String>()
        for (line in raw.split("\n")) {
            val kw = line.trim()
            if (kw.isEmpty() || kw.any { it.isWhitespace() }) continue
            seen += kw
            if (seen.size >= MAX_KEYWORDS) break
        }
        val value = seen.joinToString("\n")
        prefs.edit().apply {
            if (value.isEmpty()) remove("yt_keywords_$SHARED_KEY") else putString("yt_keywords_$SHARED_KEY", value)
        }.apply()
        if (mode(pkg) == "keywords") ioScope.launch { refreshKeywords(pkg) }
        return true
    }

    fun titles(pkg: String): Map<String, String> {
        if (!::prefs.isInitialized || !isYoutube(pkg)) return emptyMap()
        val all = readHandleTitles()
        val out = LinkedHashMap<String, String>()
        for (handle in subs(pkg)) {
            val title = all[handle]
            if (!title.isNullOrBlank()) out[handle] = title
        }
        return out
    }

    fun setSubs(pkg: String, raw: String): Boolean {
        if (!::prefs.isInitialized || !isYoutube(pkg)) return false
        val seen = LinkedHashSet<String>()
        for (line in raw.split("\n")) {
            val canonical = normalizeHandle(line) ?: continue
            seen += canonical
            if (seen.size >= MAX_CHANNELS) break
        }
        val value = seen.joinToString("\n")
        prefs.edit().apply {
            if (value.isEmpty()) remove("yt_subs_$SHARED_KEY") else putString("yt_subs_$SHARED_KEY", value)
        }.apply()
        ioScope.launch { applySubsDiff(SHARED_KEY, seen.toList()) }
        return true
    }

    private fun extractChannelId(value: String): String? {
        val start = value.indexOf("/channel/")
        if (start < 0) return null
        val id = value.substring(start + 9).takeWhile { it in '0'..'9' || it in 'A'..'Z' || it in 'a'..'z' || it == '_' || it == '-' }
        if (id.length != 24 || !id.startsWith("UC")) return null
        return id
    }

    fun normalizeHandle(raw: String): String? {
        val s = raw.trim().substringBefore("?").substringBefore("#")
        if (s.isEmpty()) return null
        val channelId = extractChannelId(s)
        if (channelId != null) return "https://www.youtube.com/channel/$channelId"
        val at = s.indexOf("@")
        if (at < 0) {
            val handle = runCatching { URLDecoder.decode(s, "UTF-8") }.getOrNull() ?: return null
            if (handle.isEmpty() || handle.any { it.isWhitespace() || it == '/' || it.code < 0x20 }) return null
            return "https://www.youtube.com/@$handle"
        }
        var handle = s.substring(at + 1).substringBefore("/")
        if (handle.isEmpty()) return null
        handle = runCatching { URLDecoder.decode(handle, "UTF-8") }.getOrNull() ?: return null
        if (handle.any { it.isWhitespace() || it == '/' || it.code < 0x20 }) return null
        return "https://www.youtube.com/@$handle"
    }

    fun cards(pkg: String): List<ShelfCard> {
        if (!started || !isYoutube(pkg)) return emptyList()
        val videos = synchronized(lock) { if (mode(pkg) == "keywords") kwVideosByPkg[SHARED_KEY] ?: emptyList() else videosByPkg[SHARED_KEY] ?: emptyList() }
        return videos.map { v ->
            ShelfCard(
                pkg = pkg,
                title = v.title,
                imageUri = v.cover.ifBlank { "https://i.ytimg.com/vi/${v.id}/maxresdefault.jpg" },
                backdropUri = v.cover.ifBlank { "https://i.ytimg.com/vi/${v.id}/maxresdefault.jpg" },
                intentUri = "https://www.youtube.com/watch?v=${v.id}",
                source = ShelfSource.YOUTUBE_SUBS,
                logoUri = v.logo,
                isShort = v.isShort,
            )
        }
    }

    private fun fetchedAt(pkg: String, prefix: String = "yt_cards"): Long =
        if (::prefs.isInitialized) prefs.getLong("${prefix}_at_$pkg", 0L) else 0L

    fun refreshAsync(pkg: String) {
        ioScope.launch { refreshIfStale(pkg) }
    }

    suspend fun refreshIfStale(pkg: String) {
        if (!started) return
        if (!isYoutube(pkg)) return
        if (mode(pkg) == "keywords") {
            refreshKeywords(pkg)
            return
        }
        val handles = subs(pkg)
        if (handles.isEmpty()) return
        val key = SHARED_KEY
        val now = System.currentTimeMillis()
        val cached = synchronized(lock) { videosByPkg[key] ?: emptyList() }
        if (com.acplus.tv.system.RefreshSlots.isFresh(fetchedAt(key), now) && cached.isNotEmpty()) return
        if (blocked()) return
        if (failedRecently(key, "subs")) return
        fetchMutex(key).withLock {
            // Re-check inside the lock: another trigger may have just
            // refreshed while this one was waiting for the mutex.
            val at = System.currentTimeMillis()
            val fresh = synchronized(lock) { videosByPkg[key] ?: emptyList() }
            if (com.acplus.tv.system.RefreshSlots.isFresh(fetchedAt(key), at) && fresh.isNotEmpty()) return
            if (blocked()) return
            if (failedRecently(key, "subs")) return
            val perChannel = runCatching {
                fetchByRss(handles)
            }.getOrElse {
                if (it is kotlinx.coroutines.CancellationException) throw it
                markFailed(key, "subs")
                Log.w(TAG, "youtube subs fetch failed", it)
                return
            }
            val pooled = poolVideos(perChannel)
            if (pooled.isEmpty()) {
                markFailed(key, "subs")
                return
            }
            val checked = checkMaxres(pooled, perChannel)
            if (checked.isEmpty()) {
                markFailed(key, "subs")
                return
            }
            clearFailed(key, "subs")
            val videos = dropDuplicateShorts(applyChineseTitles(checked))
            diffMutex.withLock {
                if (subs(pkg) != handles) return
                saveVideos(key, videos)
            }
            changed()
        }
    }

    suspend fun refreshAllIfStale() {
        if (!started) return
        refreshIfStale(YOUTUBE_LAUNCH_PKGS.first())
    }

    suspend fun refreshKeywords(pkg: String) {
        if (!started) return
        if (!isYoutube(pkg)) return
        val words = keywords(pkg)
        if (words.isEmpty()) return
        val key = SHARED_KEY
        val now = System.currentTimeMillis()
        val cached = synchronized(lock) { kwVideosByPkg[key] ?: emptyList() }
        if (com.acplus.tv.system.RefreshSlots.isFresh(fetchedAt(key, "yt_kw_cards"), now) && cached.isNotEmpty()) return
        if (blocked()) return
        if (failedRecently(key, "keywords")) return
        fetchMutex(key).withLock {
            // Re-check inside the lock: another trigger may have just
            // refreshed while this one was waiting for the mutex.
            val at = System.currentTimeMillis()
            val fresh = synchronized(lock) { kwVideosByPkg[key] ?: emptyList() }
            if (com.acplus.tv.system.RefreshSlots.isFresh(fetchedAt(key, "yt_kw_cards"), at) && fresh.isNotEmpty()) return
            if (blocked()) return
            if (failedRecently(key, "keywords")) return
            val perKeyword = runCatching {
                fetchBySearch(words)
            }.getOrElse {
                if (it is kotlinx.coroutines.CancellationException) throw it
                markFailed(key, "keywords")
                Log.w(TAG, "youtube keyword fetch failed", it)
                return
            }
            val pooled = poolVideos(perKeyword)
            if (pooled.isEmpty()) {
                markFailed(key, "keywords")
                return
            }
            val checked = checkMaxres(pooled, perKeyword)
            if (checked.isEmpty()) {
                markFailed(key, "keywords")
                return
            }
            clearFailed(key, "keywords")
            // Dedupe before topping up, so the per-keyword count only counts
            // survivors; the top-up itself skips Shorts the final dedupe
            // would drop, so a keyword topped up to 3 stays at 3.
            val deduped = dropDuplicateShorts(checked)
            val toppedUp = ensureMinPerKeyword(deduped, perKeyword)
            if (toppedUp == null) {
                markFailed(key, "keywords")
                return
            }
            val final = dropDuplicateShorts(toppedUp)
            diffMutex.withLock {
                if (keywords(pkg) != words) return
                saveVideos(key, final, "yt_kw_cards")
            }
            changed()
        }
    }

    private suspend fun applySubsDiff(pkg: String, newHandles: List<String>) {
        if (!started) return
        if (blocked()) return
        // Work out which handles are new without holding diffMutex: the
        // fetch below takes up to ~45s (1.5s per channel) and must not
        // block the refresh paths' save sections.
        val cached = synchronized(lock) { videosByPkg[pkg] ?: readVideos(pkg) }
        if (newHandles.isEmpty()) {
            diffMutex.withLock {
                if (sharedSubs() != newHandles) return
                val fresh = synchronized(lock) { videosByPkg[pkg] ?: readVideos(pkg) }
                if (fresh.isEmpty()) return
                saveVideos(pkg, emptyList())
                changed()
            }
            return
        }
        val newSet = newHandles.toSet()
        val cachedHandles = cached.mapNotNull { it.handle.ifBlank { null } }.toSet()
        val removed = cachedHandles - newSet
        val added = newHandles.filter { it !in cachedHandles }
        if (removed.isEmpty() && added.isEmpty()) return
        val logosAtBefore = prefs.getLong("yt_logos_at_", 0L)
        val fetched: List<List<YtVideo>> = if (added.isEmpty()) {
            emptyList()
        } else {
            try {
                fetchMutex(pkg).withLock { fetchByRss(added) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Log.w(TAG, "youtube subs incremental fetch failed", e)
                markFailed(pkg, "subs")
                return
            }
        }
        if (added.isNotEmpty() && fetched.size < added.size) {
            prefs.edit().putLong("yt_logos_at_", logosAtBefore).apply()
            // A newly added channel failed to fetch: do not save, so the
            // cards timestamp is not stamped and refreshIfStale retries
            // after the 3-minute failure backoff instead of waiting out
            // the 30-minute TTL with no card for the new channel.
            markFailed(pkg, "subs")
            return
        }
        diffMutex.withLock {
            // The subscriptions may have changed again while the fetch
            // ran: drop this result instead of overwriting the newer one.
            if (sharedSubs() != newHandles) return
            val fresh = synchronized(lock) { videosByPkg[pkg] ?: readVideos(pkg) }
            val freshHandles = fresh.mapNotNull { it.handle.ifBlank { null } }.toSet()
            val kept = fresh.filter { it.handle.isBlank() || it.handle !in (freshHandles - newSet) }
            // Only merge fetched groups for handles still missing; a
            // concurrent refresh may already have fetched some of them.
            val stillMissing = added.filter { it !in freshHandles }.toSet()
            val fetchedKept = fetched.filter { group -> group.firstOrNull()?.handle in stillMissing }
            val perChannel = groupKeptByHandle(kept) + fetchedKept
            val pooled = poolVideos(perChannel)
            if (pooled.isEmpty()) {
                markFailed(pkg, "subs")
                return
            }
            val checked = checkMaxres(pooled, perChannel)
            if (checked.isEmpty()) {
                markFailed(pkg, "subs")
                return
            }
            clearFailed(pkg, "subs")
            saveVideos(pkg, dropDuplicateShorts(applyChineseTitles(checked)))
            changed()
        }
    }

    private fun groupKeptByHandle(kept: List<YtVideo>): List<List<YtVideo>> {
        val byHandle = LinkedHashMap<String, MutableList<YtVideo>>()
        val unknown = ArrayList<YtVideo>()
        for (video in kept) {
            if (video.handle.isBlank()) unknown += video else byHandle.getOrPut(video.handle) { ArrayList() } += video
        }
        val out = ArrayList<List<YtVideo>>(byHandle.values)
        if (unknown.isNotEmpty()) out += unknown
        return out
    }

    private fun saveVideos(pkg: String, videos: List<YtVideo>, prefix: String = "yt_cards") {
        val arr = JSONArray()
        for (video in videos) {
            arr.put(JSONObject().apply {
                put("id", video.id)
                put("title", video.title)
                put("channel", video.channel)
                put("published", video.publishedAt)
                put("logo", video.logo ?: "")
                put("handle", video.handle)
                put("cover", video.cover)
                put("short", video.isShort)
            })
        }
        prefs.edit().apply {
            putString("${prefix}_$pkg", arr.toString())
            putLong("${prefix}_at_$pkg", System.currentTimeMillis())
        }.apply()
        synchronized(lock) { if (prefix == "yt_cards") videosByPkg[pkg] = videos else kwVideosByPkg[pkg] = videos }
    }

    private fun readVideos(pkg: String, prefix: String = "yt_cards"): List<YtVideo> {
        if (!::prefs.isInitialized) return emptyList()
        val arr = runCatching { JSONArray(prefs.getString("${prefix}_$pkg", "") ?: "") }.getOrNull() ?: return emptyList()
        val out = ArrayList<YtVideo>()
        for (i in 0 until arr.length()) {
            if (out.size >= MAX_ITEMS) break
            val obj = arr.optJSONObject(i) ?: continue
            val id = obj.optString("id", "")
            if (id.isBlank()) continue
            out += YtVideo(id, obj.optString("title", ""), obj.optString("channel", ""), obj.optLong("published", 0L), obj.optString("logo", "").ifBlank { null }, obj.optString("handle", ""), obj.optString("cover", ""), obj.optBoolean("short", false))
        }
        return out
    }

    private fun blocked(): Boolean = System.currentTimeMillis() < blockedUntil

    private fun failedRecently(pkg: String, mode: String): Boolean {
        val at = synchronized(lock) { failedAt["$pkg|$mode"] } ?: return false
        return System.currentTimeMillis() - at < RETRY_MS
    }

    private fun markFailed(pkg: String, mode: String) {
        synchronized(lock) { failedAt["$pkg|$mode"] = System.currentTimeMillis() }
    }

    private fun clearFailed(pkg: String, mode: String) {
        synchronized(lock) { failedAt.remove("$pkg|$mode") }
    }

    private fun markBlocked(conn: HttpURLConnection) {
        val retryAfter = conn.getHeaderField("Retry-After")?.toLongOrNull()?.coerceIn(1, 60) ?: 10
        blockedUntil = System.currentTimeMillis() + retryAfter * 1000
        Log.w(TAG, "YouTube 429, backing off ${retryAfter}s")
    }

    private suspend fun fetchByRss(handles: List<String>): List<List<YtVideo>> {
        val out = ArrayList<List<YtVideo>>()
        val refreshLogos = logosDue(System.currentTimeMillis())
        var fetchedLogo = false
        for ((index, handle) in handles.withIndex()) {
            currentCoroutineContext().ensureActive()
            if (index > 0) delay(1500)
            val resolved = runCatching { resolveChannelIdByPage(handle, refreshLogos) }.getOrNull() ?: continue
            if (resolved.third) fetchedLogo = true
            val videos = runCatching { fetchRss(handle, resolved.first) }.getOrNull() ?: continue
            out += videos.map { it.copy(logo = resolved.second, handle = handle) }
        }
        if (refreshLogos && fetchedLogo) prefs.edit().putLong("yt_logos_at_", System.currentTimeMillis()).apply()
        return out
    }

    private suspend fun fetchBySearch(keywords: List<String>): List<List<YtVideo>> {
        val out = ArrayList<List<YtVideo>>()
        for ((index, kw) in keywords.withIndex()) {
            currentCoroutineContext().ensureActive()
            if (index > 0) delay(1500)
            val videos = runCatching { searchKeyword(kw) }.getOrNull() ?: continue
            out += videos
        }
        return out
    }

    private fun searchKeyword(kw: String): List<YtVideo>? {
        val q = URLEncoder.encode(kw, "UTF-8")
        val conn = HttpUtil.openGet("https://www.youtube.com/results?search_query=$q&sp=CAI%3D&hl=zh-CN")
        try {
            val code = conn.responseCode
            if (code == 429) {
                markBlocked(conn)
                return null
            }
            if (code !in 200..299) {
                Log.w(TAG, "YouTube search HTTP $code")
                return null
            }
            val page = conn.inputStream.use { HttpUtil.readCapped(it, 2 * 1024 * 1024).decodeToString() }
            return parseSearchResults(page, kw)
        } finally {
            conn.disconnect()
        }
    }

    private fun parseSearchResults(page: String, kw: String): List<YtVideo> {
        val out = ArrayList<YtVideo>()
        val seen = HashSet<String>()
        val blockPattern = Regex("\"videoRenderer\":\\{")
        val idPattern = Regex("\"videoId\":\"([A-Za-z0-9_-]{11})\"")
        val titlePattern = Regex("\"title\":\\{\"runs\":\\[\\{\"text\":\"((?:[^\"\\\\]|\\\\.)*)\"")
        val timePattern = Regex("\"publishedTimeText\":\\{\"simpleText\":\"([^\"]+)\"")
        val channelPattern = Regex("\"ownerText\":\\{\"runs\":\\[\\{\"text\":\"((?:[^\"\\\\]|\\\\.)*)\"")
        var from = 0
        while (from < page.length) {
            val block = blockPattern.find(page, from) ?: break
            from = block.range.last + 1
            val end = minOf(page.length, block.range.first + 6000)
            val seg = page.substring(block.range.first, end)
            val id = idPattern.find(seg)?.groupValues?.get(1) ?: continue
            if (!seen.add(id)) continue
            val title = titlePattern.find(seg)?.groupValues?.get(1)?.let { unescapeJson(it) }?.trim().orEmpty()
            if (title.isEmpty()) continue
            val timeRaw = timePattern.find(seg)?.groupValues?.get(1).orEmpty()
            val channel = channelPattern.find(seg)?.groupValues?.get(1)?.let { unescapeJson(it) }?.trim().orEmpty()
            out += YtVideo(id, title, channel, parseRelativeTime(timeRaw), null, "kw:$kw")
            if (out.size >= KW_MAX) break
        }
        return out
    }

    private fun parseRelativeTime(raw: String): Long {
        val s = raw.trim()
        if (s.isEmpty()) return 0L
        val zh = Regex("(\\d+)\\s*(年|个月|月|周|天|小时|分钟|秒)\\s*前").find(s)
        if (zh != null) {
            val n = zh.groupValues[1].toLongOrNull() ?: return 0L
            val unitMs = when (zh.groupValues[2]) {
                "秒" -> 1_000L
                "分钟" -> 60_000L
                "小时" -> 3_600_000L
                "天" -> 86_400_000L
                "周" -> 7 * 86_400_000L
                "月", "个月" -> 30 * 86_400_000L
                "年" -> 365 * 86_400_000L
                else -> return 0L
            }
            return System.currentTimeMillis() - n * unitMs
        }
        val en = Regex("(\\d+)\\s*(seconds?|minutes?|hours?|days?|weeks?|months?|years?|sec|secs|min|mins|mo|mos|y|w|d|h|m|s)\\s*ago", RegexOption.IGNORE_CASE).find(s) ?: return 0L
        val n = en.groupValues[1].toLongOrNull() ?: return 0L
        val unitMs = when (en.groupValues[2].lowercase()) {
            "s", "sec", "secs", "second", "seconds" -> 1_000L
            "m", "min", "mins", "minute", "minutes" -> 60_000L
            "h", "hour", "hours" -> 3_600_000L
            "d", "day", "days" -> 86_400_000L
            "w", "week", "weeks" -> 7 * 86_400_000L
            "mo", "mos", "month", "months" -> 30 * 86_400_000L
            "y", "year", "years" -> 365 * 86_400_000L
            else -> return 0L
        }
        return System.currentTimeMillis() - n * unitMs
    }

    private fun logosDue(now: Long): Boolean {
        if (!::prefs.isInitialized) return false
        val last = prefs.getLong("yt_logos_at_", 0L)
        val start = Calendar.getInstance().apply {
            set(Calendar.HOUR_OF_DAY, 0)
            set(Calendar.MINUTE, 0)
            set(Calendar.SECOND, 0)
            set(Calendar.MILLISECOND, 0)
        }.timeInMillis
        return last < start
    }

    private fun poolVideos(perChannel: List<List<YtVideo>>): List<YtVideo> {
        val selected = ArrayList<YtVideo>()
        val seen = HashSet<String>()
        for (list in perChannel) {
            val newest = list.maxByOrNull { it.publishedAt } ?: continue
            if (seen.add(newest.id)) selected += newest
        }
        val rest = perChannel.flatten().filter { it.id !in seen }.sortedByDescending { it.publishedAt }
        for (video in rest) {
            if (selected.size >= MAX_ITEMS) break
            if (seen.add(video.id)) selected += video
        }
        return selected.sortedByDescending { it.publishedAt }
    }

    // A Short is a teaser of the long video when the same author posts both
    // with the exact same title. Drop the Short, keep the long video.
    // Author key: the subscribed channel URL in subs mode (one URL per
    // channel, so a Short can never be dropped because of another channel's
    // video), the channel display name in keyword mode (handle there is only
    // "kw:...", the only author signal search results carry).
    private fun authorKey(video: YtVideo): String =
        if (video.handle.startsWith("https://www.youtube.com/")) video.handle else video.channel

    private fun dropDuplicateShorts(videos: List<YtVideo>): List<YtVideo> {
        val longTitles = HashSet<Pair<String, String>>()
        for (video in videos) {
            val author = authorKey(video)
            if (!video.isShort && author.isNotBlank() && video.title.isNotBlank()) {
                longTitles += author to video.title
            }
        }
        if (longTitles.isEmpty()) return videos
        val out = videos.filter { video ->
            val author = authorKey(video)
            !video.isShort || author.isBlank() || video.title.isBlank() ||
                (author to video.title) !in longTitles
        }
        val dropped = videos.size - out.size
        if (dropped > 0) Log.i(TAG, "youtube duplicate shorts dropped $dropped")
        return out
    }

    private suspend fun checkMaxres(pooled: List<YtVideo>, perChannel: List<List<YtVideo>>): List<YtVideo> {
        val pooledIds = pooled.map { it.id }.toSet()
        val rest = perChannel.flatten().filter { it.id !in pooledIds }.distinctBy { it.id }.sortedByDescending { it.publishedAt }
        val kept = ArrayList<YtVideo>()
        val tried = HashSet<String>()
        var shortCount = 0
        for (video in pooled + rest) {
            if (kept.size >= MAX_ITEMS) break
            if (!tried.add(video.id)) continue
            currentCoroutineContext().ensureActive()
            // Abort the whole round on rate-limiting instead of storing
            // wrong conclusions (a Short probed during a 429 looks long).
            if (blocked()) return emptyList()
            delay(1500)
            // Shorts are no longer filtered out; they are kept and shown
            // as narrow 9:16 cards instead of the row's 16:9 width.
            // Kept old cards are re-probed too, so a stale cover or a
            // Short/Long flag that changed upstream does not stick.
            val short = isShort(video.id) ?: return emptyList()
            if (short) shortCount++
            val cover = if (maxresOk(video.id) ?: return emptyList()) "https://i.ytimg.com/vi/${video.id}/maxresdefault.jpg" else "https://i.ytimg.com/vi/${video.id}/hqdefault.jpg"
            kept += video.copy(cover = cover, isShort = short)
        }
        Log.i(TAG, "youtube checkMaxres: kept ${kept.size}, shorts $shortCount")
        return kept.sortedByDescending { it.publishedAt }
    }

    private suspend fun ensureMinPerKeyword(checked: List<YtVideo>, perKeyword: List<List<YtVideo>>): List<YtVideo>? {
        val minPerKeyword = 3
        val result = checked.toMutableList()
        for (list in perKeyword) {
            if (list.isEmpty()) continue
            val kwHandle = list[0].handle
            var have = result.count { it.handle == kwHandle }
            if (have >= minPerKeyword) continue
            val candidates = list.sortedByDescending { it.publishedAt }.filter { c -> result.none { it.id == c.id } }
            for (candidate in candidates) {
                if (have >= minPerKeyword) break
                currentCoroutineContext().ensureActive()
                delay(1500)
                // A failed probe is unknown, not "not a Short": abort the
                // whole top-up (the caller marks the round failed and
                // does not save) instead of topping up on wrong data.
                val short = isShort(candidate.id) ?: return null
                // A Short that duplicates a long video already in the
                // result would be dropped by the final dedupe; skip it
                // so the top-up actually reaches 3 instead of dropping
                // back to 2.
                if (short) {
                    val author = authorKey(candidate)
                    if (author.isNotBlank() && candidate.title.isNotBlank() &&
                        result.any { !it.isShort && authorKey(it) == author && it.title == candidate.title }) continue
                }
                val cover = if (maxresOk(candidate.id) ?: return null) "https://i.ytimg.com/vi/${candidate.id}/maxresdefault.jpg" else "https://i.ytimg.com/vi/${candidate.id}/hqdefault.jpg"
                if (result.size >= MAX_ITEMS) {
                    val counts = result.groupingBy { it.handle }.eachCount()
                    val victim = result.filter { (counts[it.handle] ?: 0) > minPerKeyword }.minByOrNull { it.publishedAt } ?: break
                    result.remove(victim)
                }
                result += candidate.copy(cover = cover, isShort = short)
                have++
            }
        }
        return result.sortedByDescending { it.publishedAt }
    }

    private fun needsChineseTitle(title: String): Boolean {
        return title.none { it.code in 0x4E00..0x9FFF }
    }

    private fun applyChineseTitles(videos: List<YtVideo>): List<YtVideo> {
        val byHandle = videos.groupBy { it.handle }
        val translated = HashMap<String, String>()
        for ((handle, list) in byHandle) {
            if (handle.isBlank()) continue
            if (list.none { needsChineseTitle(it.title) }) continue
            translated += fetchChineseTitles(handle)
        }
        if (translated.isEmpty()) return videos
        return videos.map { video ->
            val zh = translated[video.id]
            if (zh != null && zh.isNotBlank() && needsChineseTitle(video.title)) video.copy(title = zh) else video
        }
    }

    private fun fetchChineseTitles(handle: String): Map<String, String> {
        return try {
            val channelId = extractChannelId(handle)
            val url = if (channelId != null) "https://www.youtube.com/channel/$channelId/videos?hl=zh-CN" else "https://www.youtube.com/@${handle.substringAfterLast("@")}/videos?hl=zh-CN"
            val conn = HttpUtil.openGet(url)
            try {
                val code = conn.responseCode
                if (code == 429) {
                    markBlocked(conn)
                    return emptyMap()
                }
                if (code !in 200..299) return emptyMap()
                val page = conn.inputStream.use { HttpUtil.readCapped(it, 2 * 1024 * 1024).decodeToString() }
                parseChineseTitles(page)
            } finally {
                conn.disconnect()
            }
        } catch (e: Exception) {
            Log.w(TAG, "youtube zh titles fetch failed", e)
            emptyMap()
        }
    }

    private fun parseChineseTitles(page: String): Map<String, String> {
        val out = HashMap<String, String>()
        val idPattern = Regex("\"contentId\":\"([A-Za-z0-9_-]{11})\"")
        val titlePattern = Regex("\"lockupMetadataViewModel\":\\{\"title\":\\{\"content\":\"((?:[^\"\\\\]|\\\\.)*)\"")
        // Titles sit before their video id in the page JSON (about 5k chars ahead),
        // so pair each id with the nearest title BEFORE it, not the next one after it.
        val titles = titlePattern.findAll(page).toList()
        var from = 0
        while (from < page.length) {
            val idMatch = idPattern.find(page, from) ?: break
            val id = idMatch.groupValues[1]
            from = idMatch.range.last + 1
            if (id in out) continue
            val start = maxOf(0, idMatch.range.first - 15000)
            val titleMatch = titles.lastOrNull { it.range.first in start until idMatch.range.first } ?: continue
            val title = unescapeJson(titleMatch.groupValues[1])
            if (title.isNotBlank()) out[id] = title
        }
        return out
    }

    private fun unescapeJson(s: String): String {
        val out = StringBuilder()
        var i = 0
        while (i < s.length) {
            val c = s[i]
            if (c == '\\' && i + 1 < s.length) {
                when (s[i + 1]) {
                    'n' -> { out.append('\n'); i += 2 }
                    't' -> { out.append('\t'); i += 2 }
                    'r' -> { out.append('\r'); i += 2 }
                    'b' -> { out.append('\b'); i += 2 }
                    'f' -> { out.append('\u000C'); i += 2 }
                    '"' -> { out.append('"'); i += 2 }
                    '\\' -> { out.append('\\'); i += 2 }
                    '/' -> { out.append('/'); i += 2 }
                    'u' -> {
                        if (i + 5 < s.length) {
                            val code = s.substring(i + 2, i + 6).toIntOrNull(16)
                            if (code != null) {
                                out.appendCodePoint(code)
                                i += 6
                            } else {
                                out.append(c)
                                i++
                            }
                        } else {
                            out.append(c)
                            i++
                        }
                    }
                    else -> { out.append(s[i + 1]); i += 2 }
                }
            } else {
                out.append(c)
                i++
            }
        }
        return out.toString()
    }

    private fun resolveChannelIdByPage(handle: String, refreshLogos: Boolean): Triple<String, String?, Boolean>? {
        val directId = extractChannelId(handle)
        if (directId != null) {
            val cachedLogo = readHandleLogos()[handle]?.ifBlank { null }
            if (!refreshLogos && cachedLogo != null) return Triple(directId, cachedLogo, false)
            val body = fetchHandlePage(handle) ?: return Triple(directId, cachedLogo, false)
            saveTitleFromBody(handle, body)
            val logo = findLogo(body)
            if (!logo.isNullOrBlank()) saveHandleLogo(handle, logo)
            if (directId != readHandleIds()[handle]) saveHandleId(handle, directId)
            markCheckedId(handle)
            return Triple(directId, logo ?: cachedLogo, !logo.isNullOrBlank())
        }
        val cachedId = readHandleIds()[handle]
        if (cachedId != null && readCheckedIds().contains(handle)) {
            val cachedLogo = readHandleLogos()[handle]?.ifBlank { null }
            if (!refreshLogos && cachedLogo != null) return Triple(cachedId, cachedLogo, false)
            val body = fetchHandlePage(handle) ?: return Triple(cachedId, cachedLogo, false)
            saveTitleFromBody(handle, body)
            val logo = findLogo(body)
            if (!logo.isNullOrBlank()) saveHandleLogo(handle, logo)
            return Triple(cachedId, logo ?: cachedLogo, !logo.isNullOrBlank())
        }
        val body = fetchHandlePage(handle) ?: return cachedId?.let { Triple(it, readHandleLogos()[handle]?.ifBlank { null }, false) }
        saveTitleFromBody(handle, body)
        val id = findChannelId(body)
        if (id != null) {
            if (id != cachedId) saveHandleId(handle, id)
            markCheckedId(handle)
        }
        val logo = findLogo(body)
        if (!logo.isNullOrBlank()) saveHandleLogo(handle, logo)
        val finalId = id ?: cachedId ?: return null
        return Triple(finalId, logo ?: readHandleLogos()[handle]?.ifBlank { null }, !logo.isNullOrBlank())
    }

    private fun fetchHandlePage(handle: String): String? {
        val channelId = extractChannelId(handle)
        val url = if (channelId != null) "https://www.youtube.com/channel/$channelId" else "https://www.youtube.com/@${handle.substringAfterLast("@")}"
        val conn = HttpUtil.openGet(url)
        try {
            val code = conn.responseCode
            if (code == 429) {
                markBlocked(conn)
                return null
            }
            if (code !in 200..299) {
                Log.w(TAG, "YouTube handle page HTTP $code")
                return null
            }
            return conn.inputStream.use { HttpUtil.readCapped(it, 2 * 1024 * 1024).decodeToString() }
        } finally {
            conn.disconnect()
        }
    }

    private fun findChannelId(body: String): String? {
        val patterns = listOf(
            Regex("<link rel=\"canonical\" href=\"https://www.youtube.com/channel/(UC[0-9A-Za-z_-]{22})\""),
            Regex("\"channelId\":\"(UC[0-9A-Za-z_-]{22})\""),
            Regex("\"externalId\":\"(UC[0-9A-Za-z_-]{22})\""),
        )
        for (pattern in patterns) {
            pattern.find(body)?.let { return it.groupValues[1] }
        }
        return null
    }

    private fun findLogo(body: String): String? {
        val tag = Regex("<meta[^>]*property=\"og:image\"[^>]*>").find(body)?.value ?: return null
        val url = Regex("content=\"([^\"]+)\"").find(tag)?.groupValues?.get(1)?.trim().orEmpty()
        if (url.isEmpty()) return null
        return Regex("=s\\d+").replaceFirst(url, "=s176")
    }

    private fun findTitle(body: String): String? {
        val raw = Regex("<title>(.*?)</title>", RegexOption.DOT_MATCHES_ALL).find(body)?.groupValues?.get(1)?.trim().orEmpty()
        if (raw.isEmpty()) return null
        val name = decodeEntities(raw).removeSuffix(" - YouTube").trim()
        return name.ifBlank { null }
    }

    private fun decodeEntities(s: String): String {
        var out = s.replace("&lt;", "<").replace("&gt;", ">").replace("&quot;", "\"").replace("&#39;", "'").replace("&apos;", "'").replace("&nbsp;", " ")
        out = Regex("&#(\\d+);").replace(out) { m -> m.groupValues[1].toIntOrNull()?.let { code -> if (code in 0..0x10FFFF) String(Character.toChars(code)) else null } ?: m.value }
        out = Regex("&#x([0-9a-fA-F]+);").replace(out) { m -> m.groupValues[1].toIntOrNull(16)?.let { code -> if (code in 0..0x10FFFF) String(Character.toChars(code)) else null } ?: m.value }
        return out.replace("&amp;", "&")
    }

    private fun saveTitleFromBody(handle: String, body: String) {
        val title = findTitle(body) ?: return
        saveHandleTitle(handle, title)
    }

    private fun fetchRss(handle: String, channelId: String): List<YtVideo>? {
        val url = "https://www.youtube.com/feeds/videos.xml?channel_id=$channelId"
        val conn = HttpUtil.openGet(url)
        try {
            val code = conn.responseCode
            if (code == 429) {
                markBlocked(conn)
                return null
            }
            if (code !in 200..299) {
                Log.w(TAG, "YouTube RSS HTTP $code")
                return null
            }
            val parsed = conn.inputStream.use { parseRss(it) }
            val feedTitle = parsed.second
            if (!feedTitle.isNullOrBlank()) saveHandleTitle(handle, feedTitle)
            val videos = parsed.first
            val out = ArrayList<YtVideo>()
            for (video in videos) {
                if (out.size >= RSS_MAX) break
                if (video.publishedAt <= 0L) continue
                out += video
            }
            return out
        } finally {
            conn.disconnect()
        }
    }

    private fun parseRss(stream: InputStream): Pair<List<YtVideo>, String?> {
        val parser = Xml.newPullParser()
        parser.setFeature(XmlPullParser.FEATURE_PROCESS_NAMESPACES, false)
        parser.setInput(stream, "UTF-8")
        val out = ArrayList<YtVideo>()
        var feedTitle = ""
        var feedAuthor = ""
        var inEntry = false
        var id = ""
        var title = ""
        var channel = ""
        var published = 0L
        var text = ""
        while (true) {
            val event = parser.next()
            if (event == XmlPullParser.END_DOCUMENT) break
            when (event) {
                XmlPullParser.START_TAG -> {
                    // A title split across several TEXT events must be
                    // accumulated, not overwritten per event: reset here so
                    // the text of the previous element cannot leak in.
                    text = ""
                    if (parser.name == "entry") {
                        inEntry = true
                        id = ""
                        title = ""
                        channel = ""
                        published = 0L
                    }
                }
                XmlPullParser.TEXT -> text += parser.text
                XmlPullParser.CDSECT -> text += parser.text
                XmlPullParser.END_TAG -> {
                    if (!inEntry) {
                        when (parser.name) {
                            "title" -> if (feedTitle.isEmpty()) feedTitle = text.trim()
                            "name" -> if (feedAuthor.isEmpty()) feedAuthor = text.trim()
                        }
                        continue
                    }
                    when (parser.name) {
                        "yt:videoId" -> id = text.trim()
                        "title" -> title = text.trim()
                        "name" -> channel = text.trim()
                        "published" -> published = parseTime(text.trim())
                        "entry" -> {
                            inEntry = false
                            if (id.isNotEmpty() && title.isNotEmpty()) out += YtVideo(id, title, channel, published)
                        }
                    }
                }
            }
        }
        return out to feedTitle.ifBlank { feedAuthor }.ifBlank { null }
    }

    private fun isShort(id: String): Boolean? {
        // Rate-limited (or already backing off): unknown, not "not a Short".
        // Callers abort/skip instead of storing the wrong answer.
        if (blocked()) return null
        return try {
            val conn = URL("https://www.youtube.com/shorts/$id").openConnection() as HttpURLConnection
            conn.requestMethod = "HEAD"
            conn.connectTimeout = 5_000
            conn.readTimeout = 5_000
            conn.instanceFollowRedirects = false
            conn.setRequestProperty("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0 Safari/537.36")
            try {
                val code = conn.responseCode
                if (code == 429) {
                    markBlocked(conn)
                    return null
                }
                val short = code == 200
                if (short) Log.d(TAG, "youtube isShort $id code=$code SHORT") else Log.d(TAG, "youtube isShort $id code=$code not short")
                short
            } finally {
                conn.disconnect()
            }
        } catch (t: Throwable) {
            Log.w(TAG, "youtube isShort $id failed", t)
            // A failed probe is unknown, not "not a Short": the caller
            // aborts/skips instead of storing the wrong answer.
            null
        }
    }

    private fun maxresOk(id: String): Boolean? {
        if (blocked()) return null
        return runCatching {
            val conn = URL("https://i.ytimg.com/vi/$id/maxresdefault.jpg").openConnection() as HttpURLConnection
            conn.requestMethod = "HEAD"
            conn.connectTimeout = 5_000
            conn.readTimeout = 5_000
            conn.instanceFollowRedirects = true
            try {
                val code = conn.responseCode
                if (code == 429) {
                    markBlocked(conn)
                    null
                } else {
                    code == 200
                }
            } finally {
                conn.disconnect()
            }
        }.getOrNull()
    }



    private fun parseTime(raw: String): Long {
        if (raw.isBlank()) return 0L
        val formats = listOf("yyyy-MM-dd'T'HH:mm:ss'Z'", "yyyy-MM-dd'T'HH:mm:ssXXX", "yyyy-MM-dd'T'HH:mm:ss.SSS'Z'", "yyyy-MM-dd'T'HH:mm:ss.SSSXXX")
        for (pattern in formats) {
            val parsed = runCatching {
                SimpleDateFormat(pattern, Locale.US).apply { timeZone = TimeZone.getTimeZone("UTC") }.parse(raw)
            }.getOrNull()
            if (parsed != null) return parsed.time
        }
        return 0L
    }

    private val prefsLock = Any()

    private fun readHandleIds(): MutableMap<String, String> {
        val map = LinkedHashMap<String, String>()
        if (!::prefs.isInitialized) return map
        val obj = runCatching { JSONObject(prefs.getString("yt_handle_ids", "") ?: "") }.getOrNull() ?: return map
        val keys = obj.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            map[k] = obj.optString(k, "")
        }
        return map
    }

    private fun saveHandleId(handle: String, channelId: String) {
        if (!::prefs.isInitialized) return
        synchronized(prefsLock) {
            val map = readHandleIds()
            map[handle] = channelId
            val obj = JSONObject()
            for ((k, v) in map) obj.put(k, v)
            prefs.edit().putString("yt_handle_ids", obj.toString()).apply()
        }
    }

    private fun readCheckedIds(): Set<String> {
        if (!::prefs.isInitialized) return emptySet()
        return prefs.getStringSet("yt_ids_checked", emptySet()) ?: emptySet()
    }

    private fun markCheckedId(handle: String) {
        if (!::prefs.isInitialized) return
        synchronized(prefsLock) {
            val set = HashSet(readCheckedIds())
            set += handle
            prefs.edit().putStringSet("yt_ids_checked", set).apply()
        }
    }

    private fun readHandleLogos(): MutableMap<String, String> {
        val map = LinkedHashMap<String, String>()
        if (!::prefs.isInitialized) return map
        val obj = runCatching { JSONObject(prefs.getString("yt_handle_logos", "") ?: "") }.getOrNull() ?: return map
        val keys = obj.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            map[k] = obj.optString(k, "")
        }
        return map
    }

    private fun saveHandleLogo(handle: String, logo: String) {
        if (!::prefs.isInitialized) return
        synchronized(prefsLock) {
            val map = readHandleLogos()
            map[handle] = logo
            val obj = JSONObject()
            for ((k, v) in map) obj.put(k, v)
            prefs.edit().putString("yt_handle_logos", obj.toString()).apply()
        }
    }

    private fun readHandleTitles(): MutableMap<String, String> {
        val map = LinkedHashMap<String, String>()
        if (!::prefs.isInitialized) return map
        val obj = runCatching { JSONObject(prefs.getString("yt_handle_titles", "") ?: "") }.getOrNull() ?: return map
        val keys = obj.keys()
        while (keys.hasNext()) {
            val k = keys.next()
            map[k] = obj.optString(k, "")
        }
        return map
    }

    private fun saveHandleTitle(handle: String, title: String) {
        if (!::prefs.isInitialized) return
        synchronized(prefsLock) {
            val map = readHandleTitles()
            map[handle] = title
            val obj = JSONObject()
            for ((k, v) in map) obj.put(k, v)
            prefs.edit().putString("yt_handle_titles", obj.toString()).apply()
        }
    }
}

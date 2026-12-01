package com.gathin.tvhome.tmdb

import android.content.Context
import android.content.SharedPreferences
import android.net.Uri
import android.util.Log
import android.widget.Toast
import androidx.annotation.OptIn
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.edit
import androidx.media3.common.C
import androidx.media3.common.util.UnstableApi
import androidx.media3.database.StandaloneDatabaseProvider
import androidx.media3.datasource.DataSpec
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.datasource.cache.Cache
import androidx.media3.datasource.cache.CacheDataSink
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.cache.CacheEvictor
import androidx.media3.datasource.cache.CacheSpan
import androidx.media3.datasource.cache.CacheWriter
import androidx.media3.datasource.cache.ContentMetadata
import androidx.media3.datasource.cache.SimpleCache
import com.gathin.tvhome.R
import com.gathin.tvhome.apps.ShelfCard
import com.gathin.tvhome.apps.ShelfSource
import com.gathin.tvhome.apps.TopShelfContent
import com.gathin.tvhome.apps.YoutubeSubs
import com.gathin.tvhome.ratings.OmdbRatings
import com.gathin.tvhome.ratings.Ratings
import com.gathin.tvhome.wallpaper.ScreensaverMode
import com.gathin.tvhome.wallpaper.Wallpapers
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.yield
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.IOException
import java.io.InterruptedIOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

data class TmdbItem(
    val id: Int,
    val mediaType: String,
    val title: String,
    val overview: String,
    val voteAverage: Double,
    val backdropUrl: String,
    val logoUrl: String = "",
    val year: String,
    val providerUrls: List<String> = emptyList(),
    val providersFetched: Boolean = false,
    val trailerKey: String = "",
    val trailerChecked: Boolean = false,
    val imdbId: String = "",
    val imdbRating: String = "",
    val rtPercent: Int = -1,
    val rtState: String = "",
    val rtAudiencePercent: Int = -1,
    val rtAudienceState: String = "",
    val omdbFetchedAt: Long = 0,
    val traktRating: Double = -1.0,
    val traktVotes: Int = 0,
    val traktFetchedAt: Long = 0,
)

object TmdbTrending {
    private const val TAG = "TmdbTrending"
    private const val LAUNCHER_PREFS = "launcher_settings"
    const val KEY_TMDB_KEY = "tmdb_key"
    private const val TTL_MS = 30 * 60_000L
    private const val RETRY_MS = 3 * 60 * 1000L
    private const val MAX_ITEMS = 20
    private const val IMAGE_BASE = "https://image.tmdb.org/t/p/original"
    private const val PROVIDER_BASE = "https://media.themoviedb.org/t/p/h60"
    private const val TRENDING_URL =
        "https://api.themoviedb.org/3/trending/all/day?language=zh-CN&page=1"

    var items by mutableStateOf<List<TmdbItem>>(emptyList())
        private set

    var currentIndex by mutableIntStateOf(0)

    val hasContent: Boolean get() = items.isNotEmpty()

    fun trendingGateOpen(): Boolean =
        Wallpapers.isTrending() || Wallpapers.screensaver == ScreensaverMode.Trending

    private lateinit var app: Context
    private lateinit var launcherPrefs: SharedPreferences
    // The trending list cache (items + last fetch time) lives in a JSON
    // file in the cache directory, not in SharedPreferences, so the system
    // "Clear cache" button deletes it and the list is re-fetched. The
    // TMDB API key is a setting, not a cache: it stays in
    // launcher_settings SharedPreferences and survives a cache clear, so
    // re-fetching still works after one. The trending images were already
    // in the cache directory (TrendingImages SimpleCache).
    private const val CACHE_FILE = "tmdb_trending.json"

    private fun trendingCacheFile(): java.io.File =
        java.io.File(app.cacheDir, CACHE_FILE)

    private fun readTrendingCache(): JSONObject? = runCatching {
        JSONObject(trendingCacheFile().readText(Charsets.UTF_8))
    }.getOrNull()

    private fun writeTrendingCache(fetchedAt: Long?, itemsJson: String?) {
        runCatching {
            val root = readTrendingCache() ?: JSONObject()
            if (fetchedAt != null) root.put("fetched_at", fetchedAt)
            if (itemsJson != null) root.put("items_json", itemsJson)
            val file = trendingCacheFile()
            file.parentFile?.mkdirs()
            val tmp = java.io.File(file.parentFile, CACHE_FILE + "." + System.nanoTime() + ".tmp")
            tmp.writeText(root.toString(), Charsets.UTF_8)
            if (!tmp.renameTo(file)) tmp.delete()
        }.onFailure { Log.w(TAG, "trending cache unwritable", it) }
    }

    private fun cachedFetchedAt(): Long =
        readTrendingCache()?.optLong("fetched_at", 0) ?: 0

    private fun cachedItemsJson(): String? =
        readTrendingCache()?.optString("items_json", null)?.takeIf { it.isNotEmpty() }
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var started = false
    private var lastAttempt = 0L
    private var failed = false
    @Volatile
    private var tmdbBlockedUntil = 0L

    fun tmdbBlockedRaw(): Boolean = System.currentTimeMillis() < tmdbBlockedUntil
    private var job: Job? = null
    private var ratingsFlushJob: Job? = null

    fun init(context: Context) {
        if (started) return
        started = true
        app = context.applicationContext
        TrendingImages.init(app)
        launcherPrefs = app.getSharedPreferences(LAUNCHER_PREFS, Context.MODE_PRIVATE)
        val cached = cachedItemsJson()
        if (!cached.isNullOrEmpty()) {
            items = parseItemsJson(cached)
        }
        if (keySet() && System.currentTimeMillis() - cachedFetchedAt() >= TTL_MS) {
            refresh()
        } else if (keySet() && items.any { it.logoUrl.isBlank() || !it.providersFetched || !it.trailerChecked }) {
            scope.launch {
                val original = items
                val updated = withContext(Dispatchers.IO) { backfillDetails(original) }
                if (updated !== original && items == original) {
                    items = updated
                    writeTrendingCache(null, itemsToJson(updated))
                }
                prefetch(items)
            }
        } else if (keySet() && items.isNotEmpty()) {
            prefetch(items)
        }
    }

    private var prefetchJob: Job? = null
    private fun prefetch(list: List<TmdbItem>) {
        if (list.isEmpty()) return
        if (!trendingGateOpen()) return
        prefetchJob?.cancel()
        TrendingImages.cancelPrefetch()
        prefetchJob = scope.launch {
            withContext(Dispatchers.IO) {
                TrendingImages.prune(list.flatMapTo(HashSet()) { item ->
                    buildList {
                        add(item.backdropUrl)
                        if (item.logoUrl.isNotBlank()) add(item.logoUrl)
                        addAll(item.providerUrls)
                    }
                })
                prefetchHeroImages(list)
            }
        }
    }

    fun refreshIfStale() {
        if (!started) return
        val now = System.currentTimeMillis()
        if (now - cachedFetchedAt() < TTL_MS) {
            refreshRatingsStale(allowOmdb = false)
            return
        }
        if (failed && now - lastAttempt < RETRY_MS) {
            refreshRatingsStale(allowOmdb = false)
            return
        }
        refresh()
    }

    private fun refreshRatingsStale(allowOmdb: Boolean) {
        if (!trendingGateOpen()) return
        val list = items
        if (list.isEmpty()) return
        scope.launch { Ratings.refreshAll(list, allowOmdb) }
    }

    fun refreshClockTick() {
        if (!started) return
        refresh(fromTick = true)
    }

    fun setKey(key: String) {
        if (!::launcherPrefs.isInitialized) return
        val k = key.trim()
        launcherPrefs.edit { if (k.isEmpty()) remove(KEY_TMDB_KEY) else putString(KEY_TMDB_KEY, k) }
        lastAttempt = 0L
        failed = false
        refresh()
    }

    fun keySet(): Boolean =
        ::launcherPrefs.isInitialized && launcherPrefs.getString(KEY_TMDB_KEY, "").orEmpty().isNotBlank()

    fun tmdbApiKey(): String =
        if (::launcherPrefs.isInitialized) launcherPrefs.getString(KEY_TMDB_KEY, "").orEmpty().trim() else ""

    fun updateItem(updated: TmdbItem) {
        if (!started) return
        scope.launch {
            val current = items
            val index = current.indexOfFirst { it.id == updated.id && it.mediaType == updated.mediaType }
            if (index < 0) return@launch
            val base = current[index]
            val merged = base.copy(
                imdbId = updated.imdbId,
                imdbRating = updated.imdbRating,
                rtPercent = updated.rtPercent,
                rtState = updated.rtState,
                rtAudiencePercent = updated.rtAudiencePercent,
                rtAudienceState = updated.rtAudienceState,
                omdbFetchedAt = updated.omdbFetchedAt,
                traktRating = updated.traktRating,
                traktVotes = updated.traktVotes,
                traktFetchedAt = updated.traktFetchedAt,
            )
            if (base == merged) return@launch
            val next = current.toMutableList()
            next[index] = merged
            items = next
            ratingsFlushJob?.cancel()
            ratingsFlushJob = scope.launch {
                delay(1000)
                writeTrendingCache(null, itemsToJson(items))
            }
        }
    }

    fun playCurrentTrailer(context: Context): Boolean {
        val list = items
        if (list.isEmpty()) return false
        val item = list[currentIndex.coerceIn(list.indices)]
        val key = item.trailerKey
        if (key.isBlank()) {
            Toast.makeText(context, context.getString(R.string.trailer_none), Toast.LENGTH_SHORT).show()
            return false
        }
        val launchPkg = YoutubeSubs.firstInstalledLaunchPkg(context)
        if (launchPkg == null) {
            Toast.makeText(context, context.getString(R.string.trailer_no_youtube), Toast.LENGTH_SHORT).show()
            return false
        }
        val card = ShelfCard(
            pkg = launchPkg,
            title = item.title,
            imageUri = null,
            backdropUri = null,
            intentUri = "https://www.youtube.com/watch?v=$key",
            source = ShelfSource.YOUTUBE_SUBS,
        )
        val intent = TopShelfContent.cardIntent(context, card, launchPkg)
        if (intent == null) {
            Toast.makeText(context, context.getString(R.string.trailer_no_youtube), Toast.LENGTH_SHORT).show()
            return false
        }
        return TopShelfContent.launchCard(context, intent)
    }

    private fun refresh(fromTick: Boolean = false) {
        if (!::launcherPrefs.isInitialized) return
        if (!trendingGateOpen()) return
        val key = launcherPrefs.getString(KEY_TMDB_KEY, "").orEmpty().trim()
        if (key.isEmpty()) return
        if (tmdbBlocked()) return
        lastAttempt = System.currentTimeMillis()
        job?.cancel()
        job = scope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching { fetchTrending(key) }.onFailure { if (it is CancellationException) throw it }
            }
            result.onFailure { e ->
                failed = true
                Log.w(TAG, "trending fetch failed", e)
            }
            result.onSuccess { fetched ->
                failed = false
                val old = items.associateBy { it.mediaType + ":" + it.id }
                val merged = fetched.map { n ->
                    val o = old[n.mediaType + ":" + n.id]
                    if (o == null) n else n.copy(
                        imdbId = o.imdbId,
                        imdbRating = o.imdbRating,
                        rtPercent = o.rtPercent,
                        rtState = o.rtState,
                        rtAudiencePercent = o.rtAudiencePercent,
                        rtAudienceState = o.rtAudienceState,
                        omdbFetchedAt = o.omdbFetchedAt,
                        traktRating = o.traktRating,
                        traktVotes = o.traktVotes,
                        traktFetchedAt = o.traktFetchedAt,
                        trailerKey = if (n.trailerChecked) n.trailerKey else o.trailerKey,
                        trailerChecked = n.trailerChecked || o.trailerChecked,
                    )
                }
                items = merged
                val withImdb = merged.count { it.imdbRating.isNotBlank() }
                val withRt = merged.count { it.rtPercent >= 0 }
                Log.i(TAG, "trending refresh done: ${merged.size} items, with IMDb $withImdb, with RT $withRt")
                writeTrendingCache(System.currentTimeMillis(), itemsToJson(merged))
                prefetch(merged)
                refreshRatingsStale(allowOmdb = fromTick)
            }
        }
    }

    private suspend fun fetchTrending(key: String): List<TmdbItem> {
        val isV4 = key.startsWith("eyJ")
        val url = if (isV4) TRENDING_URL else "$TRENDING_URL&api_key=${URLEncoder.encode(key, "UTF-8")}"
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 8_000
        c.readTimeout = 8_000
        c.setRequestProperty("Accept", "application/json")
        if (isV4) c.setRequestProperty("Authorization", "Bearer $key")
        try {
            val code = c.responseCode
            if (code !in 200..299) {
                if (code == 429) markTmdbBlocked(c)
                val retryAfter = c.getHeaderField("Retry-After")
                throw IOException(
                    "HTTP $code" + if (code == 429 && !retryAfter.isNullOrBlank()) " Retry-After=$retryAfter" else "",
                )
            }
            val body = c.inputStream.use { it.readBytes().decodeToString() }
            val filtered = parseTrending(JSONObject(body))
            if (filtered.isEmpty()) throw IOException("no usable trending items")
            var customBackdrop = 0
            var withLogo = 0
            val result = filtered.mapIndexed { index, item ->
                currentCoroutineContext().ensureActive()
                if (index > 0) delay(1000)
                val details = fetchDetails(key, item)
                if (details.backdrop.isNotBlank()) customBackdrop++
                if (details.logo.isNotBlank()) withLogo++
                item.copy(
                    logoUrl = details.logo.ifBlank { item.logoUrl },
                    backdropUrl = details.backdrop.ifBlank { item.backdropUrl },
                    providerUrls = details.providers ?: item.providerUrls,
                    providersFetched = details.providers != null || item.providersFetched,
                    trailerKey = details.trailerKey,
                    trailerChecked = details.fetched,
                )
            }
            Log.i(TAG, "trending fetch: ${result.size} items, custom backdrop $customBackdrop, with logo $withLogo")
            return result
        } finally {
            c.disconnect()
        }
    }

    private fun tmdbBlocked(): Boolean = tmdbBlockedRaw() || OmdbRatings.tmdbBlockedRaw()

    private fun markTmdbBlocked(c: HttpURLConnection) {
        markRateLimited(c.getHeaderField("Retry-After"))
    }

    /** Record a 429 from another TMDB caller (e.g. TmdbAfuseArt): same backoff. */
    fun markRateLimited(retryAfter: String?) {
        val seconds = retryAfter?.toLongOrNull()?.coerceIn(1, 60) ?: 10
        tmdbBlockedUntil = System.currentTimeMillis() + seconds * 1000
        Log.w(TAG, "TMDB 429, backing off ${seconds}s")
    }

    private data class ItemDetails(
        val logo: String = "",
        val backdrop: String = "",
        val providers: List<String>? = null,
        val trailerKey: String = "",
        val fetched: Boolean = false,
    )

    private fun fetchDetails(key: String, item: TmdbItem): ItemDetails {
        if (tmdbBlocked()) return ItemDetails()
        return runCatching {
            val isV4 = key.startsWith("eyJ")
            val base = if (item.mediaType == "tv") {
                "https://api.themoviedb.org/3/tv/${item.id}"
            } else {
                "https://api.themoviedb.org/3/movie/${item.id}"
            }
            val url = "$base?append_to_response=images,watch/providers,videos&include_image_language=zh-CN,zh-SG,zh-HK,zh-TW,en-US,ja-JP" +
                if (isV4) "" else "&api_key=${URLEncoder.encode(key, "UTF-8")}"
            val c = URL(url).openConnection() as HttpURLConnection
            c.connectTimeout = 5_000
            c.readTimeout = 5_000
            c.setRequestProperty("Accept", "application/json")
            if (isV4) c.setRequestProperty("Authorization", "Bearer $key")
            try {
                val code = c.responseCode
                if (code == 429) {
                    markTmdbBlocked(c)
                    return ItemDetails()
                }
                if (code !in 200..299) {
                    Log.w(TAG, "TMDB details HTTP $code")
                    return ItemDetails()
                }
                val body = c.inputStream.use { it.readBytes().decodeToString() }
                val root = JSONObject(body)
                val images = root.optJSONObject("images")
                ItemDetails(
                    logo = pickLogo(images?.optJSONArray("logos")) ?: "",
                    backdrop = pickBackdrop(images?.optJSONArray("backdrops")) ?: "",
                    providers = parseProviders(root.optJSONObject("watch/providers")),
                    trailerKey = pickTrailer(root.optJSONObject("videos")?.optJSONArray("results")) ?: "",
                    fetched = true,
                )
            } finally {
                c.disconnect()
            }
        }.onFailure { Log.w(TAG, "TMDB details failed", it) }.getOrDefault(ItemDetails())
    }

    private fun pickTrailer(videos: JSONArray?): String? {
        if (videos == null) return null
        val tiers = Array(3) { ArrayList<String>() }
        val zhTiers = Array(3) { ArrayList<String>() }
        for (i in 0 until videos.length()) {
            val obj = videos.optJSONObject(i) ?: continue
            if (obj.optString("site", "") != "YouTube") continue
            val key = obj.optString("key", "")
            if (key.isBlank()) continue
            val tier = when (obj.optString("type", "")) {
                "Trailer" -> if (obj.optBoolean("official", false)) 0 else 1
                "Teaser" -> 2
                else -> continue
            }
            tiers[tier].add(key)
            if (obj.optString("iso_639_1", "") == "zh") zhTiers[tier].add(key)
        }
        for (t in 0..2) zhTiers[t].firstOrNull()?.let { return it }
        for (t in 0..2) tiers[t].firstOrNull()?.let { return it }
        return null
    }

    private fun pickBackdrop(backdrops: JSONArray?): String? {
        if (backdrops == null) return null
        val allPaths = ArrayList<String>()
        val fourKPaths = ArrayList<String>()
        var noPath = 0
        var hasLang = 0
        var noSize = 0
        var tooSmall = 0
        var langSample = ""
        var sizeSample = ""
        for (i in 0 until backdrops.length()) {
            val obj = backdrops.optJSONObject(i) ?: continue
            val path = obj.optString("file_path", "")
            if (path.isBlank()) { noPath++; continue }
            val lang = obj.optString("iso_639_1", "")
            if (lang.isNotBlank() && !lang.equals("xx", ignoreCase = true) && !lang.equals("null", ignoreCase = true)) {
                hasLang++
                if (langSample.isEmpty()) langSample = lang
                continue
            }
            val w = obj.optInt("width", 0)
            val h = obj.optInt("height", 0)
            if (w <= 0 || h <= 0) { noSize++; continue }
            val area = w.toLong() * h.toLong()
            if (area < 2073600L) {
                tooSmall++
                if (sizeSample.isEmpty()) sizeSample = "${w}x$h"
                continue
            }
            allPaths.add(path)
            if (area >= 8294400L) fourKPaths.add(path)
        }
        if (allPaths.isEmpty()) {
            Log.d(TAG, "pickBackdrop: no qualified (total ${backdrops.length()}, noPath $noPath, hasLang $hasLang e.g. $langSample, noSize $noSize, tooSmall $tooSmall e.g. $sizeSample)")
            return null
        }
        val pool = if (fourKPaths.isNotEmpty()) fourKPaths else allPaths
        return IMAGE_BASE + pool.random()
    }

    private fun pickLogo(logos: JSONArray?): String? {
        if (logos == null) return null
        var bestPath: String? = null
        var bestRank = Int.MAX_VALUE
        for (i in 0 until logos.length()) {
            val obj = logos.optJSONObject(i) ?: continue
            val path = obj.optString("file_path", "")
            if (path.isBlank()) continue
            val lang = obj.optString("iso_639_1", "")
            val region = obj.optString("iso_3166_1", "")
            // Logo language preference, same chain as posters:
            // zh-CN -> zh-SG -> zh-HK -> zh-TW -> en-US -> ja-JP,
            // matched exactly. Any other language is skipped.
            val rank = when {
                lang == "zh" && region == "CN" -> 0
                lang == "zh" && region == "SG" -> 1
                lang == "zh" && region == "HK" -> 2
                lang == "zh" && region == "TW" -> 3
                lang == "en" && region == "US" -> 4
                lang == "ja" && region == "JP" -> 5
                else -> null
            } ?: continue
            if (rank < bestRank) {
                bestRank = rank
                bestPath = path
            }
        }
        return bestPath?.let { IMAGE_BASE + it }
    }

    private fun parseProviders(providersRoot: JSONObject?): List<String>? {
        val results = providersRoot?.optJSONObject("results") ?: return null
        val best = HashMap<Int, Triple<String, Int, Int>>()
        val countries = results.keys()
        while (countries.hasNext()) {
            val flatrate = results.optJSONObject(countries.next())?.optJSONArray("flatrate") ?: continue
            for (i in 0 until flatrate.length()) {
                val obj = flatrate.optJSONObject(i) ?: continue
                val id = obj.optInt("provider_id", 0)
                if (id == 0) continue
                val canonicalId = when (id) {
                    1796 -> 8
                    10, 119, 2100 -> 9
                    1899, 31 -> 384
                    2 -> 350
                    2303, 2616, 1770, 2304 -> 531
                    387 -> 386
                    else -> id
                }
                val path = obj.optString("logo_path", "")
                if (path.isBlank()) continue
                val priority = obj.optInt("display_priority", Int.MAX_VALUE)
                val prev = best[canonicalId]
                if (prev == null || priority < prev.second || (priority == prev.second && id < prev.third)) {
                    best[canonicalId] = Triple(PROVIDER_BASE + path, priority, id)
                }
            }
        }
        return best.entries
            .sortedWith(compareBy({ it.value.second }, { it.key }))
            .map { it.value.first }
    }

    private suspend fun backfillDetails(list: List<TmdbItem>): List<TmdbItem> {
        if (!trendingGateOpen()) return list
        val key = launcherPrefs.getString(KEY_TMDB_KEY, "").orEmpty().trim()
        if (key.isEmpty()) return list
        var changed = false
        val out = list.mapIndexed { index, item ->
            currentCoroutineContext().ensureActive()
            if (index > 0) delay(1000)
            var cur = item
            if (cur.logoUrl.isBlank() || !cur.providersFetched || !cur.trailerChecked) {
                val details = fetchDetails(key, cur)
                if (details.fetched) {
                    var next = cur
                    if (next.logoUrl.isBlank() && details.logo.isNotBlank()) next = next.copy(logoUrl = details.logo)
                    if (!next.providersFetched && details.providers != null) {
                        next = next.copy(providerUrls = details.providers, providersFetched = true)
                    }
                    if (!next.trailerChecked) next = next.copy(trailerKey = details.trailerKey, trailerChecked = true)
                    if (next != cur) {
                        changed = true
                        cur = next
                    }
                }
            }
            cur
        }
        return if (changed) out else list
    }

    private fun parseTrending(root: JSONObject): List<TmdbItem> {
        val results = root.optJSONArray("results") ?: return emptyList()
        val out = ArrayList<TmdbItem>()
        for (i in 0 until results.length()) {
            if (out.size >= MAX_ITEMS) break
            val obj = results.optJSONObject(i) ?: continue
            val id = obj.optInt("id", 0)
            if (id == 0) continue
            val mediaType = obj.optString("media_type", "")
            if (mediaType != "movie" && mediaType != "tv") continue
            val backdropPath = obj.optString("backdrop_path", "")
            if (backdropPath.isBlank()) continue
            val title = if (mediaType == "movie") {
                obj.optString("title", "").ifBlank { obj.optString("original_title", "") }
            } else {
                obj.optString("name", "").ifBlank { obj.optString("original_name", "") }
            }.trim()
            if (title.isBlank()) continue
            val date = if (mediaType == "movie") obj.optString("release_date", "") else obj.optString("first_air_date", "")
            val year = date.take(4).takeIf { it.length == 4 && it.all { ch -> ch.isDigit() } } ?: ""
            out += TmdbItem(
                id = id,
                mediaType = mediaType,
                title = title,
                overview = obj.optString("overview", "").trim(),
                voteAverage = obj.optDouble("vote_average", 0.0),
                backdropUrl = IMAGE_BASE + backdropPath,
                year = year,
            )
        }
        return out
    }

    private fun itemsToJson(list: List<TmdbItem>): String {
        val arr = JSONArray()
        for (item in list) {
            arr.put(
                JSONObject().apply {
                    put("id", item.id)
                    put("media_type", item.mediaType)
                    put("title", item.title)
                    put("overview", item.overview)
                    put("vote_average", item.voteAverage)
                    put("backdrop_url", item.backdropUrl)
                    put("logo_url", item.logoUrl)
                    put("provider_urls", JSONArray(item.providerUrls))
                    put("providers_fetched", item.providersFetched)
                    put("trailer_key", item.trailerKey)
                    put("trailer_checked", item.trailerChecked)
                    put("imdb_id", item.imdbId)
                    put("imdb_rating", item.imdbRating)
                    put("rt_percent", item.rtPercent)
                    put("rt_state", item.rtState)
                    put("rt_audience_percent", item.rtAudiencePercent)
                    put("rt_audience_state", item.rtAudienceState)
                    put("omdb_fetched_at", item.omdbFetchedAt)
                    put("trakt_rating", item.traktRating)
                    put("trakt_votes", item.traktVotes)
                    put("trakt_fetched_at", item.traktFetchedAt)
                    put("year", item.year)
                },
            )
        }
        return arr.toString()
    }

    private fun parseItemsJson(json: String): List<TmdbItem> {
        return runCatching {
            val arr = JSONArray(json)
            val out = ArrayList<TmdbItem>()
            for (i in 0 until arr.length()) {
                if (out.size >= MAX_ITEMS) break
                val obj = arr.optJSONObject(i) ?: continue
                out += TmdbItem(
                    id = obj.optInt("id", 0),
                    mediaType = obj.optString("media_type", ""),
                    title = obj.optString("title", ""),
                    overview = obj.optString("overview", ""),
                    voteAverage = obj.optDouble("vote_average", 0.0),
                    backdropUrl = obj.optString("backdrop_url", "").replace("/t/p/w1280/", "/t/p/original/"),
                    logoUrl = obj.optString("logo_url", "").replace("/t/p/w500/", "/t/p/original/"),
                    providerUrls = obj.optJSONArray("provider_urls")?.let { arr ->
                        (0 until arr.length()).mapNotNull { j ->
                            arr.optString(j, "").takeIf { it.isNotBlank() }
                        }
                    } ?: emptyList(),
                    providersFetched = obj.optBoolean("providers_fetched", false),
                    trailerKey = obj.optString("trailer_key", ""),
                    trailerChecked = obj.optBoolean("trailer_checked", false),
                    imdbId = obj.optString("imdb_id", ""),
                    imdbRating = obj.optString("imdb_rating", ""),
                    rtPercent = obj.optInt("rt_percent", -1),
                    rtState = obj.optString("rt_state", ""),
                    rtAudiencePercent = obj.optInt("rt_audience_percent", -1),
                    rtAudienceState = obj.optString("rt_audience_state", ""),
                    omdbFetchedAt = obj.optLong("omdb_fetched_at", 0),
                    traktRating = obj.optDouble("trakt_rating", -1.0),
                    traktVotes = obj.optInt("trakt_votes", 0),
                    traktFetchedAt = obj.optLong("trakt_fetched_at", 0),
                    year = obj.optString("year", ""),
                )
            }
            out
        }.onFailure { Log.w(TAG, "cached items unreadable", it) }.getOrDefault(emptyList())
    }
}

@OptIn(UnstableApi::class)
internal object TrendingImages {
    private const val TAG = "TrendingImages"
    private const val DIR_NAME = "trending"

    private const val CACHE_BYTES = 64L * 1024 * 1024

    private const val KEEP_MAX_BYTES = 3_000_000_000L

    @Volatile
    var keepBytes = CACHE_BYTES
        private set

    @Volatile
    private var cache: SimpleCache? = null

    @Volatile
    private var app: Context? = null

    private val evictor = TrendingEvictor { keepBytes }

    fun init(context: Context) {
        if (app != null) return
        app = context.applicationContext
    }

    private fun cache(): SimpleCache? {
        val ctx = app ?: return null
        return cache ?: synchronized(this) {
            cache ?: run {
                val dir = File(ctx.cacheDir, DIR_NAME)
                val kept = dir.walkTopDown().filter { it.isFile }.sumOf { it.length() }
                keepBytes = ((ctx.cacheDir.usableSpace + kept) / 4).coerceIn(CACHE_BYTES, KEEP_MAX_BYTES)
                SimpleCache(dir, evictor, StandaloneDatabaseProvider(ctx)).also { cache = it }
            }
        }
    }

    private fun http() = DefaultHttpDataSource.Factory()
        .setConnectTimeoutMs(5_000)
        .setReadTimeoutMs(8_000)

    fun isCached(url: String): Boolean {
        val cache = cache() ?: return false
        val length = ContentMetadata.getContentLength(cache.getContentMetadata(url))
        return length > 0 && cache.isCached(url, 0, length)
    }

    fun bytesFor(url: String): ByteArray? {
        val cache = cache() ?: return null
        return runCatching {
            val source = CacheDataSource.Factory()
                .setCache(cache)
                .setUpstreamDataSourceFactory(http())
                .setCacheWriteDataSinkFactory(CacheDataSink.Factory().setCache(cache))
                .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)
                .createDataSource()
            val spec = DataSpec.Builder().setUri(Uri.parse(url)).setKey(url).build()
            val out = ByteArrayOutputStream()
            val buf = ByteArray(64 * 1024)
            try {
                source.open(spec)
                while (true) {
                    val n = source.read(buf, 0, buf.size)
                    if (n == C.RESULT_END_OF_INPUT) break
                    if (n > 0) out.write(buf, 0, n)
                }
            } finally {
                source.close()
            }
            out.toByteArray()
        }.onFailure { Log.w(TAG, "trending image read failed: $url", it) }.getOrNull()
    }

    @Volatile
    private var activeWriter: CacheWriter? = null

    fun cancelPrefetch() {
        activeWriter?.cancel()
    }

    fun prefetch(url: String) {
        if (url.isBlank()) return
        val cache = cache() ?: return
        if (isCached(url)) return
        runCatching {
            val writer = CacheDataSource.Factory()
                .setCache(cache)
                .setUpstreamDataSourceFactory(http())
                .setCacheWriteDataSinkFactory(CacheDataSink.Factory().setCache(cache))
            val spec = DataSpec.Builder().setUri(Uri.parse(url)).setKey(url).build()
            val cacheWriter = CacheWriter(writer.createDataSource(), spec, null, null)
            activeWriter = cacheWriter
            try {
                cacheWriter.cache()
            } finally {
                if (activeWriter === cacheWriter) activeWriter = null
            }
        }.onFailure { if (it !is InterruptedIOException) Log.w(TAG, "could not prefetch $url", it) }
    }

    fun prune(keepUrls: Set<String>) {
        val cache = cache() ?: return
        runCatching {
            cache.keys.filter { it !in keepUrls }.forEach { cache.removeResource(it) }
        }.onFailure { Log.w(TAG, "trending prune failed", it) }
    }
}

@OptIn(UnstableApi::class)
private class TrendingEvictor(private val limit: () -> Long) : CacheEvictor {
    private val spans = java.util.TreeSet<CacheSpan> { a, b ->
        if (a.lastTouchTimestamp != b.lastTouchTimestamp) a.lastTouchTimestamp.compareTo(b.lastTouchTimestamp) else a.compareTo(b)
    }
    private var size = 0L

    override fun requiresCacheSpanTouches() = true
    override fun onCacheInitialized() = Unit

    override fun onStartFile(cache: Cache, key: String, position: Long, length: Long) {
        if (length != C.LENGTH_UNSET.toLong()) evict(cache, length)
    }

    override fun onSpanAdded(cache: Cache, span: CacheSpan) {
        spans.add(span)
        size += span.length
        evict(cache, 0)
    }

    override fun onSpanRemoved(cache: Cache, span: CacheSpan) {
        spans.remove(span)
        size -= span.length
    }

    override fun onSpanTouched(cache: Cache, oldSpan: CacheSpan, newSpan: CacheSpan) {
        onSpanRemoved(cache, oldSpan)
        onSpanAdded(cache, newSpan)
    }

    fun evict(cache: Cache, required: Long) {
        val max = limit()
        while (size + required > max && spans.isNotEmpty()) cache.removeSpan(spans.first())
    }
}

internal suspend fun prefetchHeroImages(items: List<TmdbItem>) {
    for (item in items) {
        TrendingImages.prefetch(item.backdropUrl)
        yield()
        if (item.logoUrl.isNotBlank()) TrendingImages.prefetch(item.logoUrl)
        yield()
        for (u in item.providerUrls) {
            TrendingImages.prefetch(u)
            yield()
        }
    }
}

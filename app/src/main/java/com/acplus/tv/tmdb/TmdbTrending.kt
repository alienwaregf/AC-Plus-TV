package com.acplus.tv.tmdb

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
import androidx.media3.datasource.cache.CacheDataSink
import androidx.media3.datasource.cache.CacheDataSource
import androidx.media3.datasource.cache.CacheWriter
import androidx.media3.datasource.cache.ContentMetadata
import androidx.media3.datasource.cache.SimpleCache
import com.acplus.tv.R
import com.acplus.tv.apps.ShelfCard
import com.acplus.tv.apps.ShelfSource
import com.acplus.tv.apps.TopShelfContent
import com.acplus.tv.apps.YoutubeSubs
import com.acplus.tv.ratings.OmdbRatings
import com.acplus.tv.ratings.Ratings
import com.acplus.tv.settings.AerialSettings
import com.acplus.tv.wallpaper.ScreensaverMode
import com.acplus.tv.wallpaper.SharedCacheEvictor
import com.acplus.tv.wallpaper.Wallpapers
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
    // Whether backdropUrl is the custom language-less still from the
    // details call (M8-02) rather than the trending list's own still:
    // backfillDetails must know which one it is, or it can never tell
    // a still-backfilled item from one that still needs backfilling.
    val customBackdrop: Boolean = false,
    val originalLanguage: String = "",
    val genres: String = "",
)

object TmdbTrending {
    private const val TAG = "TmdbTrending"
    private const val LAUNCHER_PREFS = "launcher_settings"
    const val KEY_TMDB_KEY = "tmdb_key"
    private const val TTL_MS = 30 * 60_000L
    private const val RETRY_MS = 3 * 60 * 1000L
    private const val MAX_ITEMS = 20
    private val IMAGE_BASE: String get() = TmdbUtil.imageBase("original")
    private val PROVIDER_BASE: String get() = TmdbUtil.providerBase()
    private fun trendingUrl(): String =
        "${TmdbUtil.apiBase()}/trending/all/day?language=${AerialSettings.tmdbLanguage.tmdbTag}&page=1"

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
    private const val DOUBAN_CACHE_FILE = "douban_trending.json"
    // Trailer pick rule version: 1 = first video in the best language x
    // type bucket; 2 = random video in that bucket (user, 2026-12-06);
    // 3 = include_video_language + zh-CN -> zh-HK -> zh-TW -> en-US priority.
    // Bumped when the pick rule changes: cached trailer keys picked
    // under an older rule are cleared on load and re-picked once.
    private const val TRAILER_PICK_VERSION = 3

    private fun currentCacheFileName(): String =
        if (AerialSettings.isChinaMode) DOUBAN_CACHE_FILE else CACHE_FILE

    private fun trendingCacheFile(): java.io.File =
        java.io.File(app.cacheDir, currentCacheFileName())

    // Guards the read-modify-write in writeTrendingCache: refresh(), the
    // ratings flush and the init backfill all write from their own
    // Main-dispatcher coroutine, so without this two writers can
    // interleave and the later one overwrites the earlier one's update.
    private val cacheLock = Any()
    @kotlin.OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private val cacheWriteDispatcher = Dispatchers.IO.limitedParallelism(1)

    private fun readTrendingCache(): JSONObject? = runCatching {
        JSONObject(trendingCacheFile().readText(Charsets.UTF_8))
    }.getOrNull()

    private fun writeTrendingCache(fetchedAt: Long?, itemsJson: String?) {
        scope.launch(cacheWriteDispatcher) {
            synchronized(cacheLock) {
                runCatching {
                    val root = readTrendingCache() ?: JSONObject()
                    if (fetchedAt != null) root.put("fetched_at", fetchedAt)
                    if (itemsJson != null) root.put("items_json", itemsJson)
                    root.put("trailer_pick_version", TRAILER_PICK_VERSION)
                    root.put("tmdb_lang", AerialSettings.tmdbLanguage.tmdbTag)
                    val file = trendingCacheFile()
                    file.parentFile?.mkdirs()
                    val tmp = java.io.File(file.parentFile, file.name + "." + System.nanoTime() + ".tmp")
                    tmp.writeText(root.toString(), Charsets.UTF_8)
                    if (!tmp.renameTo(file)) tmp.delete()
                }.onFailure { Log.w(TAG, "trending cache unwritable", it) }
            }
        }
    }

    private fun cachedFetchedAt(): Long =
        readTrendingCache()?.optLong("fetched_at", 0) ?: 0
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private var started = false
    private var loadedLang = ""
    private var lastAttempt = 0L
    private var failed = false
    @Volatile
    private var tmdbBlockedUntil = 0L

    fun tmdbBlockedRaw(): Boolean = System.currentTimeMillis() < tmdbBlockedUntil
    private var job: Job? = null
    private var ratingsFlushJob: Job? = null

    fun init(context: Context) {
        val wantLang = AerialSettings.tmdbLanguage.tmdbTag
        if (started) {
            if (loadedLang.isNotEmpty() && loadedLang != wantLang) {
                loadedLang = wantLang
                lastAttempt = 0L
                refresh(langChanged = true)
            }
            return
        }
        started = true
        loadedLang = wantLang
        app = context.applicationContext
        TrendingImages.init(app)
        launcherPrefs = app.getSharedPreferences(LAUNCHER_PREFS, Context.MODE_PRIVATE)
        val cachedRoot = readTrendingCache()
        val cached = cachedRoot?.optString("items_json", "")?.takeIf { it.isNotEmpty() }
        if (!cached.isNullOrEmpty()) {
            items = parseItemsJson(cached)
            // Trailer pick rule changed (see TRAILER_PICK_VERSION): clear
            // trailer keys picked under the old rule so every title is
            // re-picked once. Only when a TMDB key is set, or the cleared
            // keys could not be re-fetched. The cleared state is written
            // back with the new version, so this runs once.
            if (!AerialSettings.isChinaMode && keySet() && (cachedRoot?.optInt("trailer_pick_version", 0) ?: 0) < TRAILER_PICK_VERSION) {
                items = items.map { it.copy(trailerKey = "", trailerChecked = false) }
                writeTrendingCache(null, itemsToJson(items))
            }
        }
        val cachedLang = cachedRoot?.optString("tmdb_lang", "") ?: ""
        val fetchedAt = cachedRoot?.optLong("fetched_at", 0) ?: 0L
        val chinaMode = AerialSettings.isChinaMode
        val needsRefresh = if (chinaMode) {
            items.isEmpty() || !isCacheFresh(fetchedAt)
        } else {
            cachedLang != wantLang || !isCacheFresh(fetchedAt)
        }
        if (keySet() && needsRefresh) {
            refresh(langChanged = !chinaMode && cachedLang.isNotEmpty() && cachedLang != wantLang)
        } else if (!chinaMode && keySet() && items.any { it.logoUrl.isBlank() || !it.providersFetched || !it.trailerChecked }) {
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
                        addAll(item.providerUrls)
                    }
                })
                com.acplus.tv.ui.home.HeroPosters.pruneDisk(
                    list.mapTo(HashSet()) { it.backdropUrl },
                    Wallpapers.screenW,
                    Wallpapers.screenH,
                )
                com.acplus.tv.ui.home.TitleLogos.pruneDisk(
                    list.mapNotNullTo(HashSet()) { it.logoUrl.takeIf(String::isNotBlank) },
                )
                prefetchHeroImages(list)
            }
        }
    }

    private fun latestDoubanSlotMs(nowMs: Long = System.currentTimeMillis()): Long {
        val cal = java.util.Calendar.getInstance()
        cal.timeInMillis = nowMs
        cal.set(java.util.Calendar.HOUR_OF_DAY, (cal.get(java.util.Calendar.HOUR_OF_DAY) / 6) * 6)
        cal.set(java.util.Calendar.MINUTE, 0)
        cal.set(java.util.Calendar.SECOND, 0)
        cal.set(java.util.Calendar.MILLISECOND, 0)
        return cal.timeInMillis
    }

    private fun isCacheFresh(fetchedAt: Long, nowMs: Long = System.currentTimeMillis()): Boolean =
        if (AerialSettings.isChinaMode) {
            fetchedAt >= latestDoubanSlotMs(nowMs)
        } else {
            nowMs - fetchedAt < TTL_MS
        }

    fun refreshIfStale() {
        if (!started) return
        val wantLang = AerialSettings.tmdbLanguage.tmdbTag
        if (!AerialSettings.isChinaMode && loadedLang.isNotEmpty() && loadedLang != wantLang) {
            loadedLang = wantLang
            lastAttempt = 0L
            refresh(langChanged = true)
            return
        }
        val now = System.currentTimeMillis()
        if (items.isNotEmpty() && isCacheFresh(cachedFetchedAt(), now)) {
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
        if (AerialSettings.isChinaMode) return
        if (!trendingGateOpen()) return
        val list = items
        if (list.isEmpty()) return
        scope.launch { Ratings.refreshAll(list, allowOmdb) }
    }

    fun refreshClockTick() {
        if (!started) return
        if (AerialSettings.isChinaMode && items.isNotEmpty() && isCacheFresh(cachedFetchedAt())) return
        refresh(fromTick = true)
    }

    fun setKey(key: String) {
        if (!::launcherPrefs.isInitialized) return
        val k = key.trim()
        launcherPrefs.edit { if (k.isEmpty()) remove(KEY_TMDB_KEY) else putString(KEY_TMDB_KEY, k) }
        lastAttempt = 0L
        failed = false
        if (k.isEmpty()) {
            clearAllCache()
        } else {
            refresh()
        }
    }

    fun clearAllCache() {
        if (!started) return
        job?.cancel()
        prefetchJob?.cancel()
        ratingsFlushJob?.cancel()
        TrendingImages.cancelPrefetch()
        scope.launch {
            items = emptyList()
            currentIndex = 0
            com.acplus.tv.ui.home.HeroPosters.trimMemory()
            com.acplus.tv.ui.home.TitleLogos.trimMemory()
            com.acplus.tv.ui.home.ProviderLogos.trimMemory()
        }
        scope.launch(cacheWriteDispatcher) {
            synchronized(cacheLock) {
                runCatching { trendingCacheFile().delete() }
            }
            TrendingImages.prune(emptySet())
            com.acplus.tv.ui.home.HeroPosters.pruneDisk(emptySet(), Wallpapers.screenW, Wallpapers.screenH)
            TmdbPosterWall.clearCache(app)
        }
    }

    fun clearOmdbRatings() {
        if (!started) return
        scope.launch {
            val current = items
            if (current.isEmpty()) return@launch
            val cleared = current.map { it.copy(imdbRating = "", omdbFetchedAt = 0L) }
            if (cleared == current) return@launch
            items = cleared
            writeTrendingCache(null, itemsToJson(cleared))
        }
    }

    fun clearTraktRatings() {
        if (!started) return
        scope.launch {
            val current = items
            if (current.isEmpty()) return@launch
            val cleared = current.map {
                it.copy(
                    rtPercent = -1,
                    rtState = "",
                    rtAudiencePercent = -1,
                    rtAudienceState = "",
                    traktRating = -1.0,
                    traktVotes = 0,
                    traktFetchedAt = 0L,
                )
            }
            if (cleared == current) return@launch
            items = cleared
            writeTrendingCache(null, itemsToJson(cleared))
        }
    }

    fun keySet(): Boolean =
        AerialSettings.isChinaMode ||
            (::launcherPrefs.isInitialized && launcherPrefs.getString(KEY_TMDB_KEY, "").orEmpty().isNotBlank())

    fun onRegionModeChanged(forceRefresh: Boolean = false) {
        if (!started) return
        job?.cancel()
        job = null
        prefetchJob?.cancel()
        prefetchJob = null
        ratingsFlushJob?.cancel()
        ratingsFlushJob = null
        TrendingImages.cancelPrefetch()
        com.acplus.tv.ui.home.HeroPosters.trimMemory()
        com.acplus.tv.ui.home.TitleLogos.trimMemory()
        com.acplus.tv.ui.home.ProviderLogos.trimMemory()
        lastAttempt = 0L
        failed = false
        currentIndex = 0
        items = emptyList()
        if (forceRefresh) {
            runCatching { trendingCacheFile().delete() }
            if (keySet()) refresh()
            return
        }
        val cachedRoot = readTrendingCache()
        val cached = cachedRoot?.optString("items_json", "")?.takeIf { it.isNotEmpty() }
        items = if (!cached.isNullOrEmpty()) parseItemsJson(cached) else emptyList()
        val fetchedAt = cachedRoot?.optLong("fetched_at", 0) ?: 0L
        if (keySet() && (items.isEmpty() || !isCacheFresh(fetchedAt))) {
            refresh()
        }
    }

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

    fun playCurrentTrailer(context: Context, showToast: Boolean = true): Boolean {
        val list = items
        if (list.isEmpty()) return false
        val item = list[currentIndex.coerceIn(list.indices)]
        val key = item.trailerKey
        if (key.isBlank()) {
            if (showToast) Toast.makeText(context, context.getString(R.string.trailer_none), Toast.LENGTH_SHORT).show()
            return false
        }
        val launchPkg = YoutubeSubs.firstInstalledLaunchPkg(context)
        if (launchPkg == null) {
            if (showToast) Toast.makeText(context, context.getString(R.string.trailer_no_youtube), Toast.LENGTH_SHORT).show()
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
            if (showToast) Toast.makeText(context, context.getString(R.string.trailer_no_youtube), Toast.LENGTH_SHORT).show()
            return false
        }
        return TopShelfContent.launchCard(context, intent)
    }

    private fun refresh(fromTick: Boolean = false, langChanged: Boolean = false) {
        if (!::launcherPrefs.isInitialized) return
        if (!trendingGateOpen()) return
        val chinaMode = AerialSettings.isChinaMode
        val key = if (chinaMode) "" else launcherPrefs.getString(KEY_TMDB_KEY, "").orEmpty().trim()
        if (!chinaMode && key.isEmpty()) return
        if (!chinaMode && tmdbBlocked()) return
        lastAttempt = System.currentTimeMillis()
        job?.cancel()
        job = scope.launch {
            val result = withContext(Dispatchers.IO) {
                runCatching {
                    if (chinaMode) {
                        DoubanChinaSource.fetchHot20()
                    } else {
                        fetchTrending(key) { previewList ->
                            if (langChanged) {
                                scope.launch {
                                    val old = items.associateBy { it.mediaType + ":" + it.id }
                                    items = previewList.map { n ->
                                        val o = old[n.mediaType + ":" + n.id]
                                        if (o == null) n else n.copy(
                                            backdropUrl = o.backdropUrl,
                                            customBackdrop = o.customBackdrop,
                                            providerUrls = o.providerUrls,
                                            providersFetched = o.providersFetched,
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
                                            trailerKey = o.trailerKey,
                                            trailerChecked = o.trailerChecked,
                                        )
                                    }
                                }
                            }
                        }
                    }
                }.onFailure { if (it is CancellationException) throw it }
            }
            result.onFailure { e ->
                failed = true
                Log.w(TAG, "trending fetch failed", e)
            }
            result.onSuccess { fetched ->
                failed = false
                val merged = if (chinaMode) {
                    val freshKeys = fetched.mapTo(HashSet()) { it.mediaType + ":" + it.id }
                    val retainedOld = items.filter { (it.mediaType + ":" + it.id) !in freshKeys }
                    (fetched + retainedOld).take(MAX_ITEMS)
                } else {
                    val old = items.associateBy { it.mediaType + ":" + it.id }
                    fetched.map { n ->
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
                }
                items = merged
                val withImdb = merged.count { it.imdbRating.isNotBlank() }
                val withRt = merged.count { it.rtPercent >= 0 }
                Log.i(TAG, "trending refresh done: ${merged.size} items, with IMDb $withImdb, with RT $withRt")
                if (merged.isNotEmpty()) {
                    writeTrendingCache(System.currentTimeMillis(), itemsToJson(merged))
                    prefetch(merged)
                }
                refreshRatingsStale(allowOmdb = fromTick)
            }
        }
    }

    private suspend fun fetchTrending(
        key: String,
        onBaseListReady: (List<TmdbItem>) -> Unit = {},
    ): List<TmdbItem> {
        val isV4 = TmdbUtil.isV4Key(key)
        val base = trendingUrl()
        val url = if (isV4) base else "$base&api_key=${URLEncoder.encode(key, "UTF-8")}"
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
            onBaseListReady(filtered)
            var customBackdrop = 0
            var withLogo = 0
            val result = ArrayList<TmdbItem>()
            for ((index, item) in filtered.withIndex()) {
                currentCoroutineContext().ensureActive()
                if (index > 0) delay(1000)
                val details = fetchDetails(key, item)
                if (details.backdrop.isNotBlank()) customBackdrop++
                if (details.logo.isNotBlank()) withLogo++
                result += item.copy(
                    logoUrl = details.logo.ifBlank { item.logoUrl },
                    backdropUrl = details.backdrop.ifBlank { item.backdropUrl },
                    customBackdrop = details.backdrop.isNotBlank(),
                    providerUrls = details.providers ?: item.providerUrls,
                    providersFetched = details.providers != null || item.providersFetched,
                    trailerKey = details.trailerKey,
                    trailerChecked = details.fetched,
                    genres = details.genres.ifBlank { item.genres },
                )
                if (tmdbBlocked()) {
                    // 429 backoff: stop the per-item details loop instead
                    // of idling 1s per remaining item. Keep the rest of
                    // the list as-is; refresh() merges their details with
                    // the old values, so nothing is dropped.
                    for (j in index + 1 until filtered.size) result += filtered[j]
                    break
                }
            }
            Log.i(TAG, "trending fetch: ${result.size} items, custom backdrop $customBackdrop, with logo $withLogo")
            return result
        } finally {
            c.disconnect()
        }
    }

    internal fun tmdbBlocked(): Boolean = tmdbBlockedRaw() || OmdbRatings.tmdbBlockedRaw()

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
        val genres: String = "",
        val fetched: Boolean = false,
    )

    private fun includeVideoLanguages(originalLang: String): String {
        val tmdbLang = AerialSettings.tmdbLanguage
        val tag = tmdbLang.tmdbTag
        val baseLang = tag.substringBefore('-').lowercase()
        val list = LinkedHashSet<String>()
        list += tag
        if (baseLang == "zh") {
            list += "zh-CN"
            list += "zh-HK"
            list += "zh-TW"
            list += "zh"
        } else {
            list += baseLang
        }
        val orig = originalLang.trim().lowercase()
        if (orig.isNotBlank()) list += orig
        list += "en-US"
        list += "en"
        list += "null"
        return list.joinToString(",")
    }

    private fun fetchDetails(key: String, item: TmdbItem): ItemDetails {
        if (tmdbBlocked()) return ItemDetails()
        return runCatching {
            val isV4 = TmdbUtil.isV4Key(key)
            val base = if (item.mediaType == "tv") {
                "${TmdbUtil.apiBase()}/tv/${item.id}"
            } else {
                "${TmdbUtil.apiBase()}/movie/${item.id}"
            }
            val url = "$base?language=${AerialSettings.tmdbLanguage.tmdbTag}&append_to_response=images,watch/providers,videos&include_image_language=${TmdbUtil.includeImageLanguages()}&include_video_language=${includeVideoLanguages(item.originalLanguage)}" +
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
                val genres = root.optJSONArray("genres")?.let { arr ->
                    (0 until arr.length())
                        .mapNotNull { i -> arr.optJSONObject(i)?.optString("name", "")?.trim()?.takeIf { it.isNotEmpty() } }
                        .take(3)
                        .joinToString("/")
                }.orEmpty()
                ItemDetails(
                    logo = pickLogo(images?.optJSONArray("logos")) ?: "",
                    backdrop = pickBackdrop(images?.optJSONArray("backdrops")) ?: "",
                    providers = parseProviders(root.optJSONObject("watch/providers")),
                    trailerKey = pickTrailer(
                        root.optJSONObject("videos")?.optJSONArray("results"),
                        root.optString("original_language", ""),
                    ) ?: "",
                    genres = genres,
                    fetched = true,
                )
            } finally {
                c.disconnect()
            }
        }.onFailure { Log.w(TAG, "TMDB details failed", it) }.getOrDefault(ItemDetails())
    }

    // Trailer language preference: the film's original language first,
    // then Chinese, then English, then whatever TMDB lists first (user
    // 2026-12-05 17:49, final: audio original language, subtitles
    // Chinese; this overturns the 2026-11-25 S1 Chinese-first rule). Each
    // language is scanned across the type tiers (official Trailer, plain
    // Trailer, Teaser) before the next language, so language wins over type.
    // Within the first non-empty language x type bucket the pick is
    // random (user, 2026-12-06): same title, same rule, but a different
    // trailer can come up after a re-pick. The pick is cached per title
    // (trailerChecked) and re-rolled when the stored pick version is
    // older than TRAILER_PICK_VERSION.
    private fun pickTrailer(videos: JSONArray?, originalLang: String): String? {
        if (videos == null) return null
        val tmdbLang = AerialSettings.tmdbLanguage
        val sysLang = tmdbLang.tmdbTag.substringBefore('-').lowercase()
        val sysRegion = tmdbLang.tmdbTag.substringAfter('-', "").uppercase()

        val sysExactTiers = Array(3) { ArrayList<String>() }
        val sysOtherTiers = Array(3) { ArrayList<String>() }
        val zhCnTiers = Array(3) { ArrayList<String>() }
        val zhNonCnTiers = Array(3) { ArrayList<String>() }
        val origTiers = Array(3) { ArrayList<String>() }
        val enUsTiers = Array(3) { ArrayList<String>() }
        val enOtherTiers = Array(3) { ArrayList<String>() }
        val allTiers = Array(3) { ArrayList<String>() }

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
            allTiers[tier].add(key)
            val lang = obj.optString("iso_639_1", "").lowercase()
            val region = obj.optString("iso_3166_1", "").uppercase()
            if (lang == "zh") {
                if (region == "CN") zhCnTiers[tier].add(key) else zhNonCnTiers[tier].add(key)
            }
            if (lang == sysLang) {
                if (sysRegion.isNotEmpty() && region == sysRegion) {
                    sysExactTiers[tier].add(key)
                } else {
                    sysOtherTiers[tier].add(key)
                }
            }
            if (originalLang.isNotBlank() && lang.equals(originalLang, ignoreCase = true)) {
                origTiers[tier].add(key)
            }
            if (lang == "en") {
                if (region == "US") enUsTiers[tier].add(key) else enOtherTiers[tier].add(key)
            }
        }
        val order = when (tmdbLang) {
            com.acplus.tv.settings.TmdbLanguage.ZhHans ->
                listOf(zhCnTiers, zhNonCnTiers, origTiers, enUsTiers, enOtherTiers, allTiers)
            com.acplus.tv.settings.TmdbLanguage.ZhHant ->
                listOf(zhNonCnTiers, zhCnTiers, origTiers, enUsTiers, enOtherTiers, allTiers)
            else ->
                listOf(sysExactTiers, sysOtherTiers, origTiers, enUsTiers, enOtherTiers, allTiers)
        }
        for (bucket in order) {
            for (t in 0..2) bucket[t].randomOrNull()?.let { return it }
        }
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
            // Logo language preference: same chain as posters (TmdbUtil.posterRank).
            val rank = TmdbUtil.posterRank(lang, region) ?: continue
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
        if (AerialSettings.isChinaMode) return list
        if (!trendingGateOpen()) return list
        val key = launcherPrefs.getString(KEY_TMDB_KEY, "").orEmpty().trim()
        if (key.isEmpty()) return list
        var changed = false
        val out = list.mapIndexed { index, item ->
            currentCoroutineContext().ensureActive()
            if (index > 0) delay(1000)
            var cur = item
            if (cur.logoUrl.isBlank() || !cur.providersFetched || !cur.trailerChecked || !cur.customBackdrop) {
                val details = fetchDetails(key, cur)
                if (details.fetched) {
                    var next = cur
                    if (details.backdrop.isNotBlank()) next = next.copy(backdropUrl = details.backdrop, customBackdrop = true)
                    if (next.logoUrl.isBlank() && details.logo.isNotBlank()) next = next.copy(logoUrl = details.logo)
                    if (!next.providersFetched && details.providers != null) {
                        next = next.copy(providerUrls = details.providers, providersFetched = true)
                    }
                    if (!next.trailerChecked) next = next.copy(trailerKey = details.trailerKey, trailerChecked = true)
                    if (next.genres.isBlank() && details.genres.isNotBlank()) next = next.copy(genres = details.genres)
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
            val backdropPath = if (obj.isNull("backdrop_path")) "" else obj.optString("backdrop_path", "")
            if (backdropPath.isBlank()) continue
            val title = if (mediaType == "movie") {
                (if (obj.isNull("title")) "" else obj.optString("title", "")).ifBlank { if (obj.isNull("original_title")) "" else obj.optString("original_title", "") }
            } else {
                (if (obj.isNull("name")) "" else obj.optString("name", "")).ifBlank { if (obj.isNull("original_name")) "" else obj.optString("original_name", "") }
            }.trim()
            if (title.isBlank()) continue
            val dateKey = if (mediaType == "movie") "release_date" else "first_air_date"
            val date = if (obj.isNull(dateKey)) "" else obj.optString(dateKey, "")
            val year = date.take(4).takeIf { it.length == 4 && it.all { ch -> ch.isDigit() } } ?: ""
            out += TmdbItem(
                id = id,
                mediaType = mediaType,
                title = title,
                overview = (if (obj.isNull("overview")) "" else obj.optString("overview", "")).trim(),
                voteAverage = obj.optDouble("vote_average", 0.0),
                backdropUrl = IMAGE_BASE + backdropPath,
                year = year,
                originalLanguage = (if (obj.isNull("original_language")) "" else obj.optString("original_language", "")).trim(),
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
                    put("custom_backdrop", item.customBackdrop)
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
                    put("original_language", item.originalLanguage)
                    put("genres", item.genres)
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
                    customBackdrop = obj.optBoolean("custom_backdrop", false),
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
                    originalLanguage = obj.optString("original_language", ""),
                    genres = obj.optString("genres", ""),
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

    private val evictor = SharedCacheEvictor { keepBytes }

    fun init(context: Context) {
        if (app != null) return
        app = context.applicationContext
    }

    fun bakedDir(): File? = app?.let { File(it.cacheDir, "trending_baked") }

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

    private fun http(url: String = "") = DefaultHttpDataSource.Factory()
        .setConnectTimeoutMs(5_000)
        .setReadTimeoutMs(8_000)
        .apply {
            if (url.contains("doubanio.com")) {
                setDefaultRequestProperties(mapOf("Referer" to DoubanChinaSource.DOUBAN_REFERER))
            }
        }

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
                .setUpstreamDataSourceFactory(http(url))
                .setCacheWriteDataSinkFactory(CacheDataSink.Factory().setCache(cache))
                .setFlags(CacheDataSource.FLAG_IGNORE_CACHE_ON_ERROR)
                .createDataSource()
            val spec = DataSpec.Builder().setUri(Uri.parse(url)).setKey(url).build()
            val expected = ContentMetadata.getContentLength(cache.getContentMetadata(url))
            val initCap = if (expected in 1L..Int.MAX_VALUE.toLong()) expected.toInt() else 64 * 1024
            val out = object : ByteArrayOutputStream(initCap) {
                fun exactBytes(): ByteArray = if (count == buf.size) buf else toByteArray()
            }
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
            out.exactBytes()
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
                .setUpstreamDataSourceFactory(http(url))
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


internal suspend fun prefetchHeroImages(items: List<TmdbItem>) {
    val w = Wallpapers.screenW
    val h = Wallpapers.screenH
    for (item in items) {
        TrendingImages.prefetch(item.backdropUrl)
        yield()
        if (w > 0 && h > 0) {
            com.acplus.tv.ui.home.HeroPosters.bakeToDiskIfMissing(item.backdropUrl, w, h)
            yield()
        }
        if (item.logoUrl.isNotBlank()) {
            com.acplus.tv.ui.home.TitleLogos.bakeToDiskIfMissing(item.logoUrl)
        }
        yield()
        for (u in item.providerUrls) {
            TrendingImages.prefetch(u)
            yield()
        }
    }
}

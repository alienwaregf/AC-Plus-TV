package com.acplus.tv.tmdb

import android.content.Context
import android.util.Log
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.util.Collections

// TMDB poster + backdrop for AfuseKtV morph cards. AfuseKtV only ships a
// landscape image for its preview programs, so there is no real vertical
// poster; the poster and the still are both fetched from TMDB by title.
//
// Per title: 电影 2 次；剧集 2–3 次（一边缺失时补一次整部剧详情）。
// Cached by title so it is paid once per day: entries expire at local
// midnight (user, 2026-12-06; was 7 days, user 2026-12-01),
// so a poster added to TMDB later is re-picked instead of serving the
// first pick forever. A title that fails is tried at most twice per
// refresh cycle (first try + one retry, user 2026-12-01); empty results
// are never cached, so the per-cycle cap is what stops the retry storm.
// The search result's own poster/backdrop are the fallback when the
// details call provides nothing for a side (user, 2026-12-01): they are
// not a substitute for the details call, only the last resort. Each of
// the three request paths paces itself at about 1/sec (this file's
// prefetch loop, each title's search-then-details spacing, and the
// Trending refresh/backfill), but they run independently: there is no
// shared queue, so when all three are active at once the combined rate
// reaches about 3/sec. That is still far below TMDB's informal ~40/sec
// upper limit, so no shared queue is needed.
//
// Poster: prefer zh-CN, then zh-SG, zh-HK, zh-TW (the same ranking the
// Trending logo picker uses, via iso_639_1 + iso_3166_1), and pick one at
// random inside the best available tier. The card is small so w500 is
// plenty; no logo is fetched.
// Backdrop (the still): language-less only (iso_639_1 blank, "xx" or
// "null"), picked at random. w780 matches the focused 391dp card.
// Episode records ("ONE PIECE-S1:第1集") are split into series + season
// + episode: the poster is that season's poster and the still is that
// episode's still, because AfuseKtV's preview program carries no usable
// image for an episode (its backdrop path is empty, so the channel
// stores an empty poster_art_uri and the card stays blank). No cache
// bump for this: episode titles never resolved before, so no stale
// entry exists under these keys.
object TmdbAfuseArt {
    private const val TAG = "TmdbAfuseArt"
    // The title -> poster/backdrop map lives in a JSON file in the cache
    // directory (not SharedPreferences) so the system "Clear cache" button
    // deletes it and the posters are re-picked on the next refresh. The
    // TMDB API key is a setting, not a cache: it stays in
    // launcher_settings SharedPreferences and survives a cache clear, so
    // re-fetching still works after one.
    private const val CACHE_FILE = "tmdb_afuse_art.json"
    // Bump when the search/pick logic changes so titles fetched under the
    // old rules are re-fetched instead of serving a stale (wrong) poster.
    // v2: exact title match + media-type-specific search.
    // Cache version 3: include_image_language was restored (without it the
    // API returns English-only posters, so Chinese posters were never
    // offered to the picker); all cached art is invalidated.
    // Cache version 4: ambiguous titles (two or more works sharing one
    // exact title, e.g. 铁血战士 1987 vs 2018) no longer resolve to a
    // TMDB id at all, so any poster cached for them under the old
    // first-match rule must be dropped and re-fetched (as null).
    // Cache version 5: entries now carry a fetch time and expire after
    // 7 days (user, 2026-12-01), so a poster added to TMDB later is
    // re-picked. Entries saved under v4 have no fetch time and are
    // dropped on load.
    // Cache version 6: include_image_language now ends with ,null, so
    // the API returns language-less backdrops again (pickBackdrop only
    // accepts those). Every entry cached under v5 has backdrop=null and
    // must be dropped and re-fetched.
    private const val CACHE_VERSION = 6
    // How long a cached title -> art mapping is trusted: until local
    // midnight (user, 2026-12-06; was 7 days, user 2026-12-01). After
    // that the title is re-searched so a poster added to TMDB later is
    // picked up and the pick is re-rolled. The downloaded image files
    // have their own 0/6/12/18 freshness rule; this is the address
    // mapping, not the image.
    private val POSTER_BASE: String get() = TmdbUtil.imageBase("w500")
    private val BACKDROP_BASE: String get() = TmdbUtil.imageBase("w780")

    data class AfuseArt(val posterUrl: String?, val backdropUrl: String?, val at: Long = 0L)

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private lateinit var cacheFile: java.io.File
    private var started = false

    // title (normalized) -> art. In-memory copy of the persisted map.
    private val cache = HashMap<String, AfuseArt>()
    // Whether a cached entry is too old to trust: no fetch time (saved
    // under an older cache version) or fetched on an earlier day. The
    // cache expires at local midnight (user, 2026-12-06): whatever time
    // of day an entry was fetched, it is re-fetched once the day rolls
    // over, so posters and backdrops can change daily.
    private fun isExpired(art: AfuseArt): Boolean {
        if (art.at <= 0L) return true
        val tz = java.util.TimeZone.getDefault()
        val dayMs = 24L * 60 * 60 * 1000
        val now = System.currentTimeMillis()
        val fetchDay = (art.at + tz.getOffset(art.at)) / dayMs
        val today = (now + tz.getOffset(now)) / dayMs
        return fetchDay != today
    }
    // The cached art for a key, or null when there is none or it has
    // expired (expired entries are dropped so the next read re-fetches).
    private fun fresh(k: String): AfuseArt? {
        val art = cache[k] ?: return null
        if (!isExpired(art)) return art
        cache.remove(k)
        return null
    }
    // Titles with a fetch already in flight, so the same title is not
    // searched twice while the first request is still running.
    private val inFlight = HashSet<String>()
    // Attempts used this refresh cycle per title (user, 2026-12-01:
    // retry once, then wait for the next refresh). Cleared when a new
    // cycle starts (every 30 minutes). A fetch in flight counts once no matter how
    // many callers wait on it. Empty results are NOT cached, so this
    // in-memory per-cycle cap is the only thing stopping the retry
    // storm; it is not a cache and holds nothing past the cycle.
    private const val MAX_ATTEMPTS_PER_CYCLE = 2
    // The per-cycle cap resets on a time window, not when the row content
    // changes: switching back and forth between two rows used to hand
    // every failed title its attempts back on each switch.
    private const val CYCLE_WINDOW_MS = 30 * 60_000L
    private val attemptsThisCycle = HashMap<String, Int>()
    // When the per-cycle cap was last reset (epoch millis). A row re-set
    // with the same titles (user switched rows and came back) is not a
    // new cycle, so it must not reset the cap; only the time window does.
    private var lastCycleResetAt = 0L
    // Titles whose search found two or more works sharing one exact
    // title with no unique year match: genuinely ambiguous, so no art
    // is fetched and the card stays on AfuseKtV's own still. In-memory
    // only (empty results are not cached); cleared each refresh cycle
    // so the next cycle re-determines it.
    private val ambiguous: MutableSet<String> = Collections.synchronizedSet(mutableSetOf())
    fun isAmbiguous(title: String): Boolean = key(title) in ambiguous
    // Callbacks waiting on a title that is currently being fetched.
    private val waiters = HashMap<String, MutableList<(AfuseArt?) -> Unit>>()
    // The background row prefetch, cancelled when a new row is set.
    private var prefetchJob: Job? = null

    // Prefetch TMDB art for a whole row in the background, one title per
    // second, so every card eventually gets its poster/backdrop without
    // the user having to scroll to it. Titles already cached or already
    // being fetched are skipped. Each fetch still goes through artFor,
    // so the normal dedup and cache apply; a card that comes into view
    // while its art is in flight is picked up by ensureTmdbArt's waiter
    // and swaps in when the fetch completes.
    fun prefetch(titles: List<Quad<String, Int, String?, Int>>) {
        prefetchJob?.cancel()
        if (titles.isEmpty()) return
        // New refresh cycle on a time window, not on content change: the
        // same row re-set (user switched rows and came back) must not
        // hand every failed title its attempts back, or the 2-attempt
        // cap is reset on every row switch. Ambiguity is re-determined
        // with the same cycle.
        val now = System.currentTimeMillis()
        if (now - lastCycleResetAt > CYCLE_WINDOW_MS) {
            attemptsThisCycle.clear()
            ambiguous.clear()
            lastCycleResetAt = now
        }
        prefetchJob = scope.launch {
            for ((title, tmdbId, mediaType, releaseYear) in titles) {
                val k = key(title)
                if (k.isBlank()) continue
                if (fresh(k) != null || inFlight.contains(k)) continue
                if ((attemptsThisCycle[k] ?: 0) >= MAX_ATTEMPTS_PER_CYCLE) continue
                artFor(title, tmdbId, mediaType, releaseYear) {}
                delay(1000)
            }
        }
    }

    // Four-element tuple (Kotlin has no built-in Quad).
    data class Quad<A, B, C, D>(val first: A, val second: B, val third: C, val fourth: D)

    fun init(context: Context) {
        if (started) return
        started = true
        cacheFile = java.io.File(context.applicationContext.cacheDir, CACHE_FILE)
        // A pick-logic change invalidates art cached under the old rules.
        runCatching {
            val root = JSONObject(cacheFile.readText(Charsets.UTF_8))
            if (root.optInt("version", 0) != CACHE_VERSION) {
                cacheFile.delete()
                return
            }
            val arr = root.optJSONArray("art") ?: return@runCatching
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val title = obj.optString("title", "")
                if (title.isBlank()) continue
                val art = AfuseArt(
                    posterUrl = obj.optString("poster", "").takeIf { it.isNotBlank() },
                    backdropUrl = obj.optString("backdrop", "").takeIf { it.isNotBlank() },
                    at = obj.optLong("at", 0L),
                )
                if (isExpired(art)) continue
                cache[title] = art
            }
        }.onFailure { Log.w(TAG, "cached art unreadable", it) }
    }

    private fun key(title: String): String = title.trim()

    private val persistLock = Any()
    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private val persistDispatcher = Dispatchers.IO.limitedParallelism(1)

    private fun persist() {
        if (!started) return
        val arr = JSONArray()
        for ((title, art) in cache) {
            if (isExpired(art)) continue
            if (art.posterUrl == null && art.backdropUrl == null) continue
            arr.put(JSONObject().apply {
                put("title", title)
                put("poster", art.posterUrl ?: "")
                put("backdrop", art.backdropUrl ?: "")
                put("at", art.at)
            })
        }
        val payload = JSONObject().apply {
            put("version", CACHE_VERSION)
            put("art", arr)
        }.toString()
        scope.launch(persistDispatcher) {
            synchronized(persistLock) {
                runCatching {
                    cacheFile.parentFile?.mkdirs()
                    val tmp = java.io.File(cacheFile.parentFile, CACHE_FILE + "." + System.nanoTime() + ".tmp")
                    tmp.writeText(payload, Charsets.UTF_8)
                    if (!tmp.renameTo(cacheFile)) tmp.delete()
                }.onFailure { Log.w(TAG, "cached art unwritable", it) }
            }
        }
    }

    // Synchronous cache read (may be null when nothing was fetched yet,
    // or when the cached entry is from an earlier day).
    fun cached(title: String): AfuseArt? {
        if (TmdbTrending.tmdbApiKey().isBlank()) return null
        return fresh(key(title))
    }

    // Fetch the art for a title. Calls back on the main thread with the art
    // (null when the title could not be resolved). A cached title answers
    // immediately; otherwise the search + details run once, spaced 1/sec.
    // When the preview program already carries a TMDB id (tmdbId > 0) the
    // search is skipped and the details call goes straight to that id, so
    // it costs one API call instead of two. mediaType ("movie"/"tv", from
    // the channel URI) narrows the search to that type when known.
    fun artFor(title: String, tmdbId: Int = 0, mediaType: String? = null, releaseYear: Int = 0, onResult: (AfuseArt?) -> Unit) {
        val k = key(title)
        if (k.isBlank()) {
            onResult(null)
            return
        }
        // The key was cleared (user turned TMDB off): do not serve the
        // cached mapping either, or the cards keep showing TMDB art for
        // until the next midnight after the key is gone. The cache file itself is
        // kept, so re-entering the key restores the cached art.
        if (TmdbTrending.tmdbApiKey().isBlank()) {
            onResult(null)
            return
        }
        fresh(k)?.let {
            onResult(it)
            return
        }
        // No endless retry (user, 2026-12-01): a title that fails gets
        // one retry, then no more attempts until the next refresh. A 429
        // backoff does not consume an attempt, because no call was made.
        if (TmdbTrending.tmdbBlocked()) {
            onResult(null)
            return
        }
        if ((attemptsThisCycle[k] ?: 0) >= MAX_ATTEMPTS_PER_CYCLE) {
            onResult(null)
            return
        }
        Log.d(TAG, "artFor title=$k tmdbId=$tmdbId mediaType=$mediaType releaseYear=$releaseYear")
        waiters.getOrPut(k) { ArrayList() }.add(onResult)
        if (!inFlight.add(k)) return
        attemptsThisCycle[k] = (attemptsThisCycle[k] ?: 0) + 1
        scope.launch {
            val art = withContext(Dispatchers.IO) { fetchArt(k, tmdbId, mediaType, releaseYear) }
            Log.d(TAG, "artFor done title=$k tmdbId=$tmdbId poster=${art?.posterUrl} backdrop=${art?.backdropUrl}")
            if (art != null) {
                cache[k] = art.copy(at = System.currentTimeMillis())
                persist()
            }
            inFlight.remove(k)
            val pending = waiters.remove(k) ?: emptyList()
            for (cb in pending) cb(art)
        }
    }

    private suspend fun fetchArt(title: String, tmdbId: Int, mediaType: String?, releaseYear: Int): AfuseArt? {
        if (TmdbTrending.tmdbBlocked()) return null
        val apiKey = TmdbTrending.tmdbApiKey()
        if (apiKey.isBlank()) return null
        if (tmdbId > 0) {
            // The id is known: one details call, no search. Prefer mediaType
            // when known, otherwise try movie first, then TV.
            val first = if (mediaType == "tv") "tv" else "movie"
            val second = if (first == "tv") "movie" else "tv"
            val hit = fetchImages(apiKey, tmdbId, first)
            if (hit != null) return hit
            if (TmdbTrending.tmdbBlocked()) return null
            return fetchImages(apiKey, tmdbId, second)
        }
        // Episode record: "Series-S1:第1集". The full title never
        // matches a TMDB title, so resolve the series first and fetch
        // the season poster + the episode still instead.
        parseEpisodeTitle(title)?.let { (series, season, episode) ->
            val art = fetchEpisodeArt(apiKey, series, season, episode, releaseYear)
            if (art == null && isAmbiguous(series)) ambiguous.add(key(title))
            return art
        }
        // Hand-pinned id removed (2026-12-01): a manual title->id table
        // does not scale, and it misidentified 寄人皮下 as movie 97370
        // (Under the Skin / 皮囊之下） when it is really movie 1006947
        // (Suitable Flesh). Adult titles are found by search instead, via
        // include_adult=true below.
        val found = searchTitle(apiKey, title, mediaType, releaseYear) ?: return null
        // Space the details call a second after the search.
        delay(1000)
        if (TmdbTrending.tmdbBlocked()) return null
        val art = fetchImages(apiKey, found.id, found.type, found.originalLanguage)
        if (art != null && art.posterUrl != null && art.backdropUrl != null) return art
        // Fallback (user, 2026-12-01): the search result's own
        // poster/backdrop fill any side the details call could not
        // provide. Both missing still returns null so the card falls
        // back to AfuseKtV's own still.
        val fallbackPoster = found.posterPath?.let { POSTER_BASE + it }
        val fallbackBackdrop = found.backdropPath?.let { BACKDROP_BASE + it }
        if (art == null && fallbackPoster == null && fallbackBackdrop == null) return null
        return AfuseArt(
            posterUrl = art?.posterUrl ?: fallbackPoster,
            backdropUrl = art?.backdropUrl ?: fallbackBackdrop,
        )
    }

    // "ONE PIECE-S1:第1集" -> ("ONE PIECE", 1, 1). The suffix is how
    // AfuseKtV names a play record for one episode; the series name is
    // everything before "-S<season>:第<episode>集".
    private fun parseEpisodeTitle(title: String): Triple<String, Int, Int>? {
        val m = Regex("^(.*)-S(\\d{1,2})[:：]第(\\d{1,3})集$").find(title.trim()) ?: return null
        val series = m.groupValues[1].trim()
        val season = m.groupValues[2].toIntOrNull() ?: return null
        val episode = m.groupValues[3].toIntOrNull() ?: return null
        if (series.isBlank() || episode < 1) return null
        return Triple(series, season, episode)
    }

    // Season poster for the 2:3 card, episode still for the 16:9 card.
    // The series is searched TV-only: a same-named movie must not stand
    // in for the series (英雄 is both a movie and a TV show). One side
    // missing is filled from the series' own poster/backdrop so the card
    // is never half-blank; both missing falls back to the series art.
    private suspend fun fetchEpisodeArt(apiKey: String, series: String, season: Int, episode: Int, releaseYear: Int): AfuseArt? {
        val found = searchOneEndpoint(apiKey, series, "search/tv", "tv", releaseYear)
        if (found is Ambiguous || found is RateLimited) return null
        if (found == null) {
            Log.d(TAG, "no exact TMDB match for series=$series")
            return null
        }
        val hit = found as SearchHit
        val id = hit.id
        // Last-resort fallback (user, 2026-12-01): the series search
        // result's own poster/backdrop, used only when neither the
        // season/episode calls nor the series details provide that side.
        val seriesPosterFallback = hit.posterPath?.let { POSTER_BASE + it }
        val seriesBackdropFallback = hit.backdropPath?.let { BACKDROP_BASE + it }
        delay(1000)
        if (TmdbTrending.tmdbBlocked()) return null
        // One season-details call for both sides (user, 2026-12-01,
        // save requests): the season poster comes from its images list
        // (same language ranking, random inside the best tier) and the
        // still is that episode's single still_path. Only the still
        // loses its random pick; every other random pick is unchanged.
        val (seasonPoster, still) = fetchSeasonDetails(apiKey, id, season, episode, hit.originalLanguage)
        if (seasonPoster == null || still == null) {
            delay(1000)
            if (TmdbTrending.tmdbBlocked()) return null
            val seriesArt = fetchImages(apiKey, id, "tv", hit.originalLanguage)
            val poster = seasonPoster ?: seriesArt?.posterUrl ?: seriesPosterFallback
            val backdrop = still ?: seriesArt?.backdropUrl ?: seriesBackdropFallback
            if (poster == null && backdrop == null) return null
            return AfuseArt(posterUrl = poster, backdropUrl = backdrop)
        }
        return AfuseArt(posterUrl = seasonPoster, backdropUrl = still)
    }

    // Resolve a title to its TMDB id, media type, and the search
    // result's own poster/backdrop (the fallback when the details call
    // provides nothing). When the media type is
    // known (movie/tv from the channel URI) the matching /search endpoint
    // is tried first; if it yields no exact match at all, the other type
    // is tried too, because AfuseKtV sometimes files a work under the
    // other type (暴力本性 is a movie but a TV search returns nothing for
    // it; 艶母 is a TV show but a movie search only returns unrelated
    // adult films whose titles merely contain 艶）. Only an EXACT title
    // match counts: the first search hit is often a different work with a
    // similar name (刺猬 matched Sonic the Hedgehog, 王牌对王牌 matched
    // the wrong one), so a title with no exact match returns null instead
    // of a wrong poster. The card then falls back to AfuseKtV's own still,
    // which is at least the right title. When several works share the exact
    // title, the release year (from the preview program's release_date)
    // picks the one whose TMDB release/first-air year matches; with no
    // year, or no unique year match, it stays ambiguous and returns null.
    private fun searchTitle(apiKey: String, title: String, mediaType: String?, releaseYear: Int = 0): SearchHit? {
        // Endpoints to try, in order. A known type is tried first; the
        // other type is only a fallback when the first yields no exact
        // match at all. An ambiguous result stops the search (the title
        // is genuinely ambiguous; do not guess a different type).
        val endpoints = when (mediaType) {
            "movie" -> listOf("search/movie", "search/tv")
            "tv" -> listOf("search/tv", "search/movie")
            else -> listOf("search/multi")
        }
        for (endpoint in endpoints) {
            val found = searchOneEndpoint(apiKey, title, endpoint, mediaType, releaseYear)
            // searchOneEndpoint returns a Pair when resolved, the
            // Ambiguous marker when this endpoint's matches are genuinely
            // ambiguous (stop entirely, do not guess), the RateLimited
            // marker when TMDB answered 429 (stop entirely, do not spend
            // another call while rate limited), or null when this
            // endpoint had no exact match (try the next one).
            if (found is Ambiguous) return null
            if (found is RateLimited) return null
            if (found != null) return found as SearchHit
        }
        Log.d(TAG, "no exact TMDB match for title=$title")
        return null
    }

    // A resolved title: its TMDB id and type, plus the search result's
    // own poster/backdrop. Those are the fallback (user, 2026-12-01):
    // when the details call provides nothing for a side, the search
    // image fills it instead of leaving the card to AfuseKtV's still.
    // The search was requested with language=zh-CN, so the poster is
    // the Chinese one when TMDB has it.
    private data class SearchHit(
        val id: Int,
        val type: String,
        val year: Int,
        val posterPath: String?,
        val backdropPath: String?,
        val originalLanguage: String = "",
    )

    private object Ambiguous

    private object RateLimited

    private fun searchOneEndpoint(apiKey: String, title: String, endpoint: String, mediaType: String?, releaseYear: Int): Any? {
        return runCatching {
            val isV4 = TmdbUtil.isV4Key(apiKey)
            // include_adult=true: TMDB search excludes adult titles by
            // default, so titles like 艶母 (TV 74717 "Taboo Charming
            // Mother") would never be found without it. This is the
            // general fix; no per-title mapping table is needed.
            val url = "${TmdbUtil.apiBase()}/$endpoint?query=${URLEncoder.encode(title, "UTF-8")}&language=${com.acplus.tv.settings.AerialSettings.tmdbLanguage.tmdbTag}&page=1&include_adult=true" +
                if (isV4) "" else "&api_key=${URLEncoder.encode(apiKey, "UTF-8")}"
            val c = URL(url).openConnection() as HttpURLConnection
            c.connectTimeout = 8_000
            c.readTimeout = 8_000
            c.setRequestProperty("Accept", "application/json")
            if (isV4) c.setRequestProperty("Authorization", "Bearer $apiKey")
            try {
                val code = c.responseCode
                if (code == 429) {
                    TmdbTrending.markRateLimited(c.getHeaderField("Retry-After"))
                    return RateLimited
                }
                if (code !in 200..299) return null
                val body = c.inputStream.use { it.readBytes().decodeToString() }
                val results = JSONObject(body).optJSONArray("results") ?: return null
                val want = title.trim()
                // Collect every exact match, keeping its release year.
                // If more than one distinct work shares this exact title
                // (e.g. 铁血战士 is both the 1987 Predator and the 2018
                // The Predator), the title alone cannot tell them apart.
                // The release year disambiguates when it matches exactly
                // one of them; otherwise return null rather than risk a
                // wrong poster. The card falls back to AfuseKtV's own
                // still, which is at least the right title.
                val fixedType = if (endpoint == "search/movie") "movie" else if (endpoint == "search/tv") "tv" else null
                // Keyed by type + id: a movie and a TV show can share one
                // numeric id (search/multi returns both), and keying by id
                // alone would let the second swallow the first instead of
                // flagging the title ambiguous.
                val exact = LinkedHashMap<String, SearchHit>()
                for (i in 0 until results.length()) {
                    val obj = results.optJSONObject(i) ?: continue
                    val type = fixedType ?: obj.optString("media_type", "")
                    if (type != "movie" && type != "tv") continue
                    val id = obj.optInt("id", 0)
                    if (id == 0) continue
                    val name = if (type == "tv") obj.optString("name", "") else obj.optString("title", "")
                    val original = if (type == "tv") obj.optString("original_name", "") else obj.optString("original_title", "")
                    if (name.trim().equals(want, ignoreCase = true) || original.trim().equals(want, ignoreCase = true)) {
                        val date = if (type == "tv") obj.optString("first_air_date", "") else obj.optString("release_date", "")
                        val year = date.take(4).toIntOrNull() ?: 0
                        val posterPath = if (obj.isNull("poster_path")) null else obj.optString("poster_path", "").takeIf { it.isNotBlank() }
                        val backdropPath = if (obj.isNull("backdrop_path")) null else obj.optString("backdrop_path", "").takeIf { it.isNotBlank() }
                        val originalLanguage = if (obj.isNull("original_language")) "" else obj.optString("original_language", "").trim()
                        exact.putIfAbsent("$type:$id", SearchHit(id, type, year, posterPath, backdropPath, originalLanguage))
                    }
                }
                if (exact.size == 1) {
                    return exact.values.first()
                }
                if (exact.size > 1) {
                    if (releaseYear > 0) {
                        val yearMatch = exact.values.filter { it.year == releaseYear }
                        if (yearMatch.size == 1) {
                            val e = yearMatch.first()
                            Log.d(TAG, "year match TMDB title=$title year=$releaseYear id=${e.id}")
                            return e
                        }
                        Log.d(TAG, "ambiguous TMDB title=$title year=$releaseYear ids=${exact.keys} years=${exact.values.map { it.year }}")
                    } else {
                        Log.d(TAG, "ambiguous TMDB title=$title ids=${exact.keys}")
                    }
                    ambiguous.add(key(title))
                    return Ambiguous
                }
                // No exact match on this endpoint: the caller tries the
                // next one (the other media type) instead of guessing.
                null
            } finally {
                c.disconnect()
            }
        }.onFailure { Log.w(TAG, "TMDB search failed: $title", it) }.getOrNull()
    }

    // One details call with append_to_response=images; pick a poster by the
    // zh-CN -> zh-SG -> zh-HK -> zh-TW ranking (random inside the best tier)
    // and a language-less backdrop at random.
    private fun fetchImages(apiKey: String, id: Int, mediaType: String, originalLanguage: String = ""): AfuseArt? {
        return runCatching {
            val isV4 = TmdbUtil.isV4Key(apiKey)
            val base = if (mediaType == "tv") {
                "${TmdbUtil.apiBase()}/tv/$id"
            } else {
                "${TmdbUtil.apiBase()}/movie/$id"
            }
            val langFilter = if (originalLanguage.isNotBlank()) {
                "&include_image_language=${TmdbUtil.includeImageLanguages(originalLanguage)}"
            } else {
                ""
            }
            val url = "$base?append_to_response=images$langFilter" +
                if (isV4) "" else "&api_key=${URLEncoder.encode(apiKey, "UTF-8")}"
            val c = URL(url).openConnection() as HttpURLConnection
            c.connectTimeout = 8_000
            c.readTimeout = 8_000
            c.setRequestProperty("Accept", "application/json")
            if (isV4) c.setRequestProperty("Authorization", "Bearer $apiKey")
            try {
                val code = c.responseCode
                if (code == 429) {
                    TmdbTrending.markRateLimited(c.getHeaderField("Retry-After"))
                    return null
                }
                if (code !in 200..299) return null
                val body = c.inputStream.use { it.readBytes().decodeToString() }
                val root = JSONObject(body)
                val images = root.optJSONObject("images") ?: return null
                val origLang = root.optString("original_language", "").ifBlank { originalLanguage }
                val poster = pickPoster(images.optJSONArray("posters"), origLang)
                val backdrop = pickBackdrop(images.optJSONArray("backdrops"))
                // Both empty: treat as a miss so the caller can try the
                // other media type (movie -> tv) instead of caching an
                // empty result that blocks the fallback.
                if (poster == null && backdrop == null) return null
                AfuseArt(posterUrl = poster, backdropUrl = backdrop)
            } finally {
                c.disconnect()
            }
        }.onFailure { Log.w(TAG, "TMDB images failed: $id", it) }.getOrNull()
    }

    // One call for both episode sides (user, 2026-12-01: save requests):
    // /tv/{id}/season/{s}?append_to_response=images returns the season's
    // posters (same language ranking, random inside the best tier) and
    // the whole episode list, each episode carrying its single still.
    // The still is therefore TMDB's one still for that episode, not a
    // random pick among several; everything else still randomizes.
    // A failed call returns (null, null) and the caller falls back to
    // the series art.
    private fun fetchSeasonDetails(apiKey: String, seriesId: Int, season: Int, episode: Int, originalLanguage: String = ""): Pair<String?, String?> {
        return runCatching {
            val isV4 = TmdbUtil.isV4Key(apiKey)
            val url = "${TmdbUtil.apiBase()}/tv/$seriesId/season/$season?append_to_response=images&include_image_language=${TmdbUtil.includePosterLanguages(originalLanguage)}" +
                if (isV4) "" else "&api_key=${URLEncoder.encode(apiKey, "UTF-8")}"
            val c = URL(url).openConnection() as HttpURLConnection
            c.connectTimeout = 8_000
            c.readTimeout = 8_000
            c.setRequestProperty("Accept", "application/json")
            if (isV4) c.setRequestProperty("Authorization", "Bearer $apiKey")
            try {
                val code = c.responseCode
                if (code == 429) {
                    TmdbTrending.markRateLimited(c.getHeaderField("Retry-After"))
                    return null to null
                }
                if (code !in 200..299) return null to null
                val body = c.inputStream.use { it.readBytes().decodeToString() }
                val root = JSONObject(body)
                val poster = pickPoster(root.optJSONObject("images")?.optJSONArray("posters"), originalLanguage)
                var still: String? = null
                val episodes = root.optJSONArray("episodes")
                if (episodes != null) {
                    for (i in 0 until episodes.length()) {
                        val obj = episodes.optJSONObject(i) ?: continue
                        if (obj.optInt("episode_number", -1) != episode) continue
                        val path = if (obj.isNull("still_path")) "" else obj.optString("still_path", "")
                        if (path.isNotBlank()) still = BACKDROP_BASE + path
                        break
                    }
                }
                poster to still
            } finally {
                c.disconnect()
            }
        }.onFailure { Log.w(TAG, "TMDB season details failed: $seriesId S$season", it) }.getOrNull() ?: (null to null)
    }


    private fun pickPoster(posters: JSONArray?, originalLanguage: String = ""): String? {
        if (posters == null) return null
        var bestRank = Int.MAX_VALUE
        val pool = ArrayList<String>()
        for (i in 0 until posters.length()) {
            val obj = posters.optJSONObject(i) ?: continue
            val path = obj.optString("file_path", "")
            if (path.isBlank()) continue
            val rank = TmdbUtil.posterRank(obj.optString("iso_639_1", ""), obj.optString("iso_3166_1", ""), originalLanguage) ?: continue
            if (rank < bestRank) {
                bestRank = rank
                pool.clear()
                pool.add(path)
            } else if (rank == bestRank) {
                pool.add(path)
            }
        }
        if (pool.isEmpty()) return null
        return POSTER_BASE + pool.random()
    }

    private fun pickBackdrop(backdrops: JSONArray?): String? {
        if (backdrops == null) return null
        val pool = ArrayList<String>()
        for (i in 0 until backdrops.length()) {
            val obj = backdrops.optJSONObject(i) ?: continue
            val path = obj.optString("file_path", "")
            if (path.isBlank()) continue
            val lang = obj.optString("iso_639_1", "")
            if (lang.isNotBlank() && !lang.equals("xx", ignoreCase = true) && !lang.equals("null", ignoreCase = true)) continue
            // No size limit (user, 2026-12-01): any language-less
            // backdrop is eligible, whatever its resolution.
            pool.add(path)
        }
        if (pool.isEmpty()) return null
        return BACKDROP_BASE + pool.random()
    }
}

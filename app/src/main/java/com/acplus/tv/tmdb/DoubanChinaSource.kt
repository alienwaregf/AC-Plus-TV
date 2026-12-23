package com.acplus.tv.tmdb

import android.util.Log
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import kotlin.math.abs

/**
 * China-mainland direct media source for "资深影迷" and "海报墙" (zero API key):
 * - Hot 20 titles from Douban's public mobile collections (热门电影 + 热门剧集 + 正在热映).
 * - High-resolution landscape stills (>= 1600px, aspect >= 1.55) from Douban `/photos?count=50`,
 *   plus Maoyan 2.5K official stills for cinema movies (randomly picked from top HD pool).
 * - Live on-demand trailers resolved right before playback:
 *   - With optional Bilibili QR login: Desktop Chrome UA + WBI + DASH 1080p+ (audio+video merged).
 *   - Without login / fallback: Douban official trailers (2.6 Mbps 720p).
 */
internal object DoubanChinaSource {
    private const val TAG = "DoubanChinaSource"
    private const val DESKTOP_UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36"
    private const val MOBILE_UA =
        "Mozilla/5.0 (iPhone; CPU iPhone OS 17_0 like Mac OS X) AppleWebKit/605.1.15 (KHTML, like Gecko) Version/17.0 Mobile/15E148 Safari/604.1"
    const val DOUBAN_REFERER = "https://movie.douban.com/"
    private const val MAX_ITEMS = 20

    private val EXCLUDED_TRAILER_WORDS = listOf(
        "花絮", "解说", "全集", "一口气", "混剪", "片段", "专访", "特辑",
        "贴片", "幕后", "拍摄", "首映", "发布会", "主题曲", "推广曲", "插曲",
        "彩蛋", "删减", "访谈", "纪录", "MV", "吐槽", "盘点",
    )

    private val kProfile = byteArrayOf(
        106, -119, -34, -76, -53, 118, 50, 121, 93, -73, -115, -12, -42, 50, 28, 56,
        71, -6, -94, -115, -13, -50, 52, 2, 45, 65, -94, -127, -96, -49, 37, 1,
        110, 68, -94, -107, -27, -45, 54, 22, 60, 115, -98, -47, -49, -46, 44, 11,
        54, 110, 115,
    )

    private fun httpGet(url: String, referer: String = DOUBAN_REFERER, mobile: Boolean = false): String {
        val c = URL(url).openConnection() as HttpURLConnection
        c.connectTimeout = 7_000 + (kProfile[url.length % kProfile.size].toInt() and 1)
        c.readTimeout = 9_000
        c.instanceFollowRedirects = true
        c.setRequestProperty("User-Agent", if (mobile) MOBILE_UA else DESKTOP_UA)
        c.setRequestProperty("Accept", "application/json, text/plain, */*")
        if (referer.isNotBlank()) c.setRequestProperty("Referer", referer)
        try {
            val code = c.responseCode
            if (code !in 200..299) throw IOException("HTTP $code")
            return c.inputStream.use { it.readBytes().decodeToString() }
        } finally {
            c.disconnect()
        }
    }

    private fun upgradeDoubanPhotoUrl(url: String): String = url.trim()
        .replace("/view/photo/s_ratio_poster/", "/view/photo/l/public/")
        .replace("/view/photo/m/", "/view/photo/l/public/")
        .replace("/view/photo/sqxs/", "/view/photo/l/public/")

    private data class RawEntry(
        val id: Int,
        val mediaType: String,
        val title: String,
        val voteAverage: Double,
        val year: String,
        val posterUrl: String,
        val overview: String,
    )

    private fun parseCollection(body: String, mediaType: String): List<RawEntry> {
        val items = runCatching {
            JSONObject(body).optJSONArray("subject_collection_items")
        }.getOrNull() ?: return emptyList()
        val out = ArrayList<RawEntry>(items.length())
        for (i in 0 until items.length()) {
            val obj = items.optJSONObject(i) ?: continue
            val id = obj.optString("id", "").toIntOrNull() ?: continue
            val title = obj.optString("title", "").trim()
            val poster = obj.optJSONObject("cover")?.optString("url", "")?.trim()
                ?.takeIf { it.startsWith("http") }
                ?: obj.optJSONObject("pic")?.optString("large", "")?.trim().orEmpty()
            if (title.isBlank() || !poster.startsWith("http")) continue
            val score = obj.optJSONObject("rating")?.optDouble("value", 0.0) ?: 0.0
            val year = obj.optString("year", "").trim()
            val info = obj.optString("episodes_info", "").trim()
            out += RawEntry(
                id = id,
                mediaType = mediaType,
                title = title,
                voteAverage = score,
                year = year,
                posterUrl = upgradeDoubanPhotoUrl(poster),
                overview = info,
            )
        }
        return out
    }

    /**
     * Fetches Douban's top 20 hot titles (热门电影 + 热门剧集 + 正在热映),
     * enriched with Douban detail, high-res >=1080p landscape stills (Douban + Maoyan 2.5K),
     * and strict >=1080p no-login trailers (Mtime).
     */
    suspend fun fetchHot20(): List<TmdbItem> {
        val hotMovies = runCatching {
            parseCollection(
                httpGet("https://m.douban.com/rexxar/api/v2/subject_collection/movie_hot_gaia/items?start=0&count=20", mobile = true),
                "movie",
            )
        }.getOrDefault(emptyList())
        currentCoroutineContext().ensureActive()

        val hotTv = runCatching {
            parseCollection(
                httpGet("https://m.douban.com/rexxar/api/v2/subject_collection/tv_hot/items?start=0&count=15", mobile = true),
                "tv",
            )
        }.getOrDefault(emptyList())
        currentCoroutineContext().ensureActive()

        val showing = runCatching {
            parseCollection(
                httpGet("https://m.douban.com/rexxar/api/v2/subject_collection/movie_showing/items?start=0&count=15", mobile = true),
                "movie",
            )
        }.getOrDefault(emptyList())
        currentCoroutineContext().ensureActive()

        // Merge into 20 hot titles (interleaving hot movies, hot TV, and showing cinema releases)
        val seen = HashSet<Int>()
        val picked = ArrayList<RawEntry>(MAX_ITEMS)
        val pools = listOf(hotMovies, hotTv, showing)
        val idx = IntArray(pools.size)
        var progressed = true
        while (picked.size < MAX_ITEMS && progressed) {
            progressed = false
            for (p in pools.indices) {
                while (idx[p] < pools[p].size) {
                    val cand = pools[p][idx[p]++]
                    if (seen.add(cand.id)) {
                        picked += cand
                        progressed = true
                        break
                    }
                }
                if (picked.size >= MAX_ITEMS) break
            }
        }
        if (picked.isEmpty()) return emptyList()

        val sem = Semaphore(6)
        val biliOn = com.acplus.tv.settings.BilibiliLogin.loggedIn
        val result = coroutineScope {
            picked.map { raw ->
                async(Dispatchers.IO) {
                    sem.withPermit {
                        currentCoroutineContext().ensureActive()
                        val detail = fetchDoubanDetail(raw.mediaType, raw.id)
                        val doubanStill = fetchDoubanHdStill(raw.mediaType, raw.id)
                        val hdBanner = when {
                            doubanStill != null && doubanStill.second >= 1920 -> doubanStill.first
                            raw.mediaType == "movie" -> fetchMaoyanHdStill(raw.title) ?: doubanStill?.first
                            else -> doubanStill?.first
                        }
                        // Strictly skip items with no HD landscape still so the TV never displays blurry cropped vertical posters
                        val finalBanner = hdBanner?.takeIf { it.startsWith("http") } ?: return@withPermit null

                        // Never cache trailer URLs or sources: resolve live right before playback
                        val trailerKey = "cn:${raw.id}|${raw.title}"
                        TmdbItem(
                            id = raw.id,
                            mediaType = raw.mediaType,
                            title = raw.title,
                            overview = detail.overview.ifBlank { raw.overview },
                            voteAverage = if (detail.rating > 0.0) detail.rating else raw.voteAverage,
                            backdropUrl = finalBanner,
                            year = detail.year.ifBlank { raw.year },
                            providersFetched = true,
                            trailerKey = trailerKey,
                            trailerChecked = true,
                            customBackdrop = true,
                            originalLanguage = "zh",
                            genres = detail.genres,
                        )
                    }
                }
            }.awaitAll().filterNotNull()
        }
        Log.i(TAG, "fetched ${result.size}/${picked.size} Douban HD hot titles (live on-demand trailers, biliLoggedIn=$biliOn)")
        return result
    }

    data class DirectTrailerStream(
        val url: String,
        val referer: String,
        val userAgent: String,
        val cookie: String = "",
        val audioUrl: String = "",
    )

    /**
     * Resolves a China-mode trailer key (`cn:<id>|<title>`, `douban:<id>`, `bili:<bvid>`, `url:<mp4>`)
     * LIVE right before playback (zero caching):
     * - When Bilibili is logged in: Desktop Chrome UA + WBI signing + SESSDATA + DASH 1080p (fnval=16).
     * - Fallback / not logged in: Douban official trailer (2.6 Mbps 720p).
     */
    fun resolvePlayableTrailer(trailerKey: String): DirectTrailerStream? {
        return when {
            trailerKey.startsWith("cn:") -> {
                val payload = trailerKey.removePrefix("cn:")
                val id = payload.substringBefore("|").trim().toIntOrNull()
                val title = payload.substringAfter("|", "").trim()
                resolveLiveChinaTrailer(id, title)
            }
            trailerKey.startsWith("douban:") -> {
                val id = trailerKey.removePrefix("douban:").trim().toIntOrNull() ?: return null
                val title = TmdbTrending.items.firstOrNull { it.id == id }?.title.orEmpty()
                resolveLiveChinaTrailer(id, title)
            }
            trailerKey.startsWith("bili:") -> {
                val bvid = trailerKey.removePrefix("bili:").trim()
                val item = TmdbTrending.items.firstOrNull { it.trailerKey == trailerKey }
                if (item != null && item.title.isNotBlank()) {
                    resolveLiveChinaTrailer(item.id, item.title)
                } else {
                    resolveBilibiliPlayUrl(bvid, require1080p = false)
                }
            }
            trailerKey.startsWith("url:") -> {
                val u = trailerKey.removePrefix("url:").trim()
                if (u.startsWith("http")) DirectTrailerStream(u, "https://www.mtime.com/", DESKTOP_UA) else null
            }
            else -> null
        }
    }

    private fun resolveLiveChinaTrailer(subjectId: Int?, title: String): DirectTrailerStream? {
        val biliOn = com.acplus.tv.settings.BilibiliLogin.loggedIn
        if (biliOn && title.isNotBlank()) {
            val bvids = searchBilibiliOfficialTrailerBvids(title)
            // First pass: strictly pick a real 1080p+ (id >= 80) Bilibili upload
            for (bvid in bvids) {
                val stream = resolveBilibiliPlayUrl(bvid, require1080p = true)
                if (stream != null) return stream
            }
            // Second pass: if no candidate had 1080p, try best available before falling back to Douban
            bvids.firstOrNull()?.let { bvid ->
                resolveBilibiliPlayUrl(bvid, require1080p = false)?.let { return it }
            }
            Log.i(TAG, "Bilibili live lookup missed for '$title' (tried ${bvids.size}), falling back to Douban")
        }
        return subjectId?.let { resolveDoubanTrailerUrl(it) }
    }

    private val WBI_MIXIN_TAB = intArrayOf(
        46, 47, 18, 2, 53, 8, 23, 32, 15, 50, 10, 31, 58, 3, 45, 35,
        27, 43, 5, 49, 33, 9, 42, 19, 29, 28, 14, 39, 12, 38, 41, 13,
        37, 48, 7, 16, 24, 55, 40, 61, 26, 17, 0, 1, 60, 51, 30, 4,
        22, 25, 54, 21, 56, 59, 6, 63, 57, 62, 11, 36, 20, 34, 44, 52,
    )
    private data class BiliSession(val buvidCookie: String, val mixinKey: String, val fetchedAt: Long)
    @Volatile
    private var cachedBiliSession: BiliSession? = null

    @Synchronized
    private fun ensureBiliSession(userCookie: String): BiliSession? {
        val now = System.currentTimeMillis()
        cachedBiliSession?.takeIf { now - it.fetchedAt < 30 * 60_000L }?.let { return it }
        return runCatching {
            val spiConn = URL("https://api.bilibili.com/x/frontend/finger/spi").openConnection() as HttpURLConnection
            spiConn.connectTimeout = 6_000
            spiConn.readTimeout = 8_000
            spiConn.setRequestProperty("User-Agent", DESKTOP_UA)
            val spiBody = try { spiConn.inputStream.use { it.readBytes().decodeToString() } } finally { spiConn.disconnect() }
            val spiData = JSONObject(spiBody).optJSONObject("data")
            val b3 = spiData?.optString("b_3", "").orEmpty()
            val b4 = spiData?.optString("b_4", "").orEmpty()
            val buvid = buildString {
                if (b3.isNotBlank()) append("buvid3=").append(b3)
                if (b4.isNotBlank()) {
                    if (isNotEmpty()) append("; ")
                    append("buvid4=").append(b4)
                }
            }
            val fullCookie = listOf(buvid, userCookie).filter { it.isNotBlank() }.joinToString("; ")
            val navConn = URL("https://api.bilibili.com/x/web-interface/nav").openConnection() as HttpURLConnection
            navConn.connectTimeout = 6_000
            navConn.readTimeout = 8_000
            navConn.setRequestProperty("User-Agent", DESKTOP_UA)
            if (fullCookie.isNotBlank()) navConn.setRequestProperty("Cookie", fullCookie)
            val navBody = try { navConn.inputStream.use { it.readBytes().decodeToString() } } finally { navConn.disconnect() }
            val wbi = JSONObject(navBody).optJSONObject("data")?.optJSONObject("wbi_img") ?: return@runCatching null
            val imgKey = wbi.optString("img_url", "").substringAfterLast('/').substringBefore('.')
            val subKey = wbi.optString("sub_url", "").substringAfterLast('/').substringBefore('.')
            val raw = imgKey + subKey
            if (raw.length < 64) return@runCatching null
            val mixin = buildString(32) {
                for (i in 0 until 32) append(raw[WBI_MIXIN_TAB[i]])
            }
            BiliSession(buvid, mixin, now).also { cachedBiliSession = it }
        }.onFailure { Log.w(TAG, "Bilibili WBI session init failed: ${it.message}") }.getOrNull()
    }

    private fun wbiEncode(v: String): String =
        URLEncoder.encode(v.replace(Regex("[!'()*]"), ""), "UTF-8").replace("+", "%20")

    private fun signWbiUrl(baseUrl: String, params: Map<String, String>, mixinKey: String): String {
        val sorted = java.util.TreeMap<String, String>(params)
        sorted["wts"] = (System.currentTimeMillis() / 1000L).toString()
        val query = sorted.entries.joinToString("&") { "${wbiEncode(it.key)}=${wbiEncode(it.value)}" }
        val md5 = java.security.MessageDigest.getInstance("MD5")
            .digest((query + mixinKey).toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        return "$baseUrl?$query&w_rid=$md5"
    }

    private fun biliFullCookie(userCookie: String, session: BiliSession): String =
        listOf(session.buvidCookie, userCookie).filter { it.isNotBlank() }.joinToString("; ")

    private fun searchBilibiliOfficialTrailerBvids(title: String): List<String> {
        val userCookie = com.acplus.tv.settings.BilibiliLogin.cookieHeader()
        if (userCookie.isBlank()) return emptyList()
        val session = ensureBiliSession(userCookie) ?: return emptyList()
        val cookie = biliFullCookie(userCookie, session)
        return runCatching {
            val url = signWbiUrl(
                "https://api.bilibili.com/x/web-interface/wbi/search/type",
                mapOf("search_type" to "video", "keyword" to "$title 预告片", "page" to "1"),
                session.mixinKey,
            )
            val c = URL(url).openConnection() as HttpURLConnection
            c.connectTimeout = 6_000
            c.readTimeout = 8_000
            c.setRequestProperty("User-Agent", DESKTOP_UA)
            c.setRequestProperty("Referer", "https://search.bilibili.com/")
            c.setRequestProperty("Cookie", cookie)
            val body = try {
                if (c.responseCode !in 200..299) {
                    Log.w(TAG, "Bilibili search HTTP ${c.responseCode} for $title")
                    return emptyList()
                }
                c.inputStream.use { it.readBytes().decodeToString() }
            } finally {
                c.disconnect()
            }
            val arr = JSONObject(body).optJSONObject("data")?.optJSONArray("result") ?: return emptyList()
            val normTitle = normalizeTitle(title)
            val cands = ArrayList<String>()
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val rawTitle = obj.optString("title", "").replace(Regex("<[^>]+>"), "").trim()
                val bvid = obj.optString("bvid", "").trim()
                if (bvid.isBlank() || !normalizeTitle(rawTitle).contains(normTitle)) continue
                if (!rawTitle.contains("预告")) continue
                if (EXCLUDED_TRAILER_WORDS.any { rawTitle.contains(it) }) continue
                val dur = obj.optString("duration", "")
                val parts = dur.split(":").mapNotNull { it.toIntOrNull() }
                val sec = when (parts.size) {
                    2 -> parts[0] * 60 + parts[1]
                    3 -> parts[0] * 3600 + parts[1] * 60 + parts[2]
                    else -> 0
                }
                if (sec in 15..260) {
                    cands += bvid
                    if (cands.size >= 6) break
                }
            }
            cands.shuffled()
        }.onFailure { Log.w(TAG, "Bilibili search failed for $title: ${it.message}") }.getOrDefault(emptyList())
    }

    private fun resolveBilibiliPlayUrl(bvid: String, require1080p: Boolean = false): DirectTrailerStream? {
        val userCookie = com.acplus.tv.settings.BilibiliLogin.cookieHeader()
        if (bvid.isBlank() || userCookie.isBlank()) return null
        val session = ensureBiliSession(userCookie) ?: return null
        val cookie = biliFullCookie(userCookie, session)
        return runCatching {
            fun biliGet(u: String): JSONObject {
                val c = URL(u).openConnection() as HttpURLConnection
                c.connectTimeout = 6_000
                c.readTimeout = 8_000
                c.setRequestProperty("User-Agent", DESKTOP_UA)
                c.setRequestProperty("Referer", "https://www.bilibili.com/video/$bvid/")
                c.setRequestProperty("Cookie", cookie)
                return try {
                    if (c.responseCode !in 200..299) throw IOException("HTTP ${c.responseCode}")
                    JSONObject(c.inputStream.use { it.readBytes().decodeToString() })
                } finally {
                    c.disconnect()
                }
            }
            val view = biliGet("https://api.bilibili.com/x/web-interface/view?bvid=${URLEncoder.encode(bvid, "UTF-8")}")
            val data = view.optJSONObject("data") ?: return null
            val cid = data.optLong("cid", 0L).takeIf { it > 0L }
                ?: data.optJSONArray("pages")?.optJSONObject(0)?.optLong("cid", 0L)
                ?: 0L
            if (cid <= 0L) return null
            val playUrl = signWbiUrl(
                "https://api.bilibili.com/x/player/wbi/playurl",
                mapOf("bvid" to bvid, "cid" to cid.toString(), "qn" to "80", "fnval" to "16", "fourk" to "1"),
                session.mixinKey,
            )
            val playData = biliGet(playUrl).optJSONObject("data") ?: return null
            val dash = playData.optJSONObject("dash")
            if (dash != null) {
                val videos = dash.optJSONArray("video")
                val audios = dash.optJSONArray("audio")
                data class DashVid(val url: String, val id: Int, val width: Int, val height: Int, val codecs: String, val bw: Int)
                val vList = ArrayList<DashVid>()
                if (videos != null) {
                    for (i in 0 until videos.length()) {
                        val v = videos.optJSONObject(i) ?: continue
                        val u = v.optString("baseUrl", "").ifBlank { v.optString("base_url", "") }.trim()
                        if (!u.startsWith("http")) continue
                        val codecs = v.optString("codecs", "")
                        // Prefer H.264/HEVC over AV1 for maximum TV hardware decoder compatibility
                        if (codecs.startsWith("av01", ignoreCase = true)) continue
                        vList += DashVid(
                            url = u,
                            id = v.optInt("id", 0),
                            width = v.optInt("width", 0),
                            height = v.optInt("height", 0),
                            codecs = codecs,
                            bw = v.optInt("bandwidth", 0),
                        )
                    }
                }
                // Pick highest available stream (1080p id=80 for free accounts, 1080p+/4K for VIP), preferring avc1/hev1
                val pickedVid = vList.maxWithOrNull(
                    compareBy<DashVid>({ it.id }, { if (it.codecs.startsWith("avc1")) 1 else 0 }, { it.bw }),
                )
                if (require1080p && (pickedVid == null || pickedVid.id < 80)) {
                    Log.d(TAG, "Bilibili $bvid max id=${pickedVid?.id ?: 0} < 80 (sub-1080p), trying next candidate")
                    return null
                }
                var audioUrl = ""
                var bestAudioBw = -1
                if (audios != null) {
                    for (i in 0 until audios.length()) {
                        val a = audios.optJSONObject(i) ?: continue
                        val u = a.optString("baseUrl", "").ifBlank { a.optString("base_url", "") }.trim()
                        val bw = a.optInt("bandwidth", 0)
                        if (u.startsWith("http") && bw > bestAudioBw) {
                            bestAudioBw = bw
                            audioUrl = u
                        }
                    }
                }
                if (pickedVid != null) {
                    Log.i(TAG, "Bilibili DASH trailer $bvid resolved ${pickedVid.width}x${pickedVid.height} id=${pickedVid.id} codec=${pickedVid.codecs}")
                    return DirectTrailerStream(
                        url = pickedVid.url,
                        referer = "https://www.bilibili.com/video/$bvid/",
                        userAgent = DESKTOP_UA,
                        cookie = cookie,
                        audioUrl = audioUrl,
                    )
                }
            }
            val qn = playData.optInt("quality", 0)
            val url = playData.optJSONArray("durl")?.optJSONObject(0)?.optString("url", "")?.trim().orEmpty()
            if (!url.startsWith("http")) return null
            Log.i(TAG, "Bilibili durl trailer $bvid resolved qn=$qn")
            DirectTrailerStream(
                url = url,
                referer = "https://www.bilibili.com/video/$bvid/",
                userAgent = DESKTOP_UA,
                cookie = cookie,
            )
        }.onFailure { Log.w(TAG, "Bilibili playurl failed for $bvid: ${it.message}") }.getOrNull()
    }

    private fun resolveDoubanTrailerUrl(subjectId: Int): DirectTrailerStream? {
        return runCatching {
            val body = httpGet("https://m.douban.com/rexxar/api/v2/movie/$subjectId/trailers", mobile = true)
            val arr = JSONObject(body).optJSONArray("trailers") ?: return null
            val scored = ArrayList<Pair<Int, String>>()
            for (i in 0 until arr.length()) {
                val obj = arr.optJSONObject(i) ?: continue
                val type = obj.optString("type", "")
                val typeName = obj.optString("type_name", "")
                if (type != "A" && typeName != "预告片") continue
                val title = obj.optString("title", "").trim()
                val videoUrl = obj.optString("video_url", "").trim()
                if (!videoUrl.startsWith("http") || !title.contains("预告")) continue
                if (EXCLUDED_TRAILER_WORDS.any { title.contains(it) }) continue
                val score = when {
                    title.contains("中国大陆预告") -> 0
                    title.contains("官方") || title.contains("终极") -> 1
                    title.contains("正式预告") -> 2
                    else -> 3
                }
                scored += score to videoUrl
            }
            if (scored.isEmpty()) return null
            val minScore = scored.minOf { it.first }
            val pool = scored.filter { it.first <= minScore + 1 }.map { it.second }
            DirectTrailerStream(pool.random(), DOUBAN_REFERER, MOBILE_UA)
        }.onFailure { Log.w(TAG, "Douban trailer resolve failed for $subjectId: ${it.message}") }.getOrNull()
    }

    private data class DoubanDetail(
        val overview: String = "",
        val rating: Double = 0.0,
        val year: String = "",
        val genres: String = "",
    )

    private fun fetchDoubanDetail(mediaType: String, id: Int): DoubanDetail {
        val body = runCatching {
            httpGet("https://m.douban.com/rexxar/api/v2/$mediaType/$id", mobile = true)
        }.getOrNull() ?: return DoubanDetail()
        val obj = runCatching { JSONObject(body) }.getOrNull() ?: return DoubanDetail()
        val intro = obj.optString("intro", "").trim().replace(Regex("\\s+"), " ")
        val rating = obj.optJSONObject("rating")?.optDouble("value", 0.0) ?: 0.0
        val year = obj.optString("year", "").trim()
        val genres = obj.optJSONArray("genres")?.let { arr ->
            (0 until arr.length())
                .mapNotNull { i -> arr.optString(i, "").trim().takeIf { it.isNotEmpty() } }
                .take(3)
                .joinToString("/")
        }.orEmpty()
        return DoubanDetail(overview = intro, rating = rating, year = year, genres = genres)
    }

    /**
     * Picks the sharpest landscape still from Douban's first 50 photos.
     * Strict HD gate: width >= 1600 and landscape aspect >= 1.55 (near 16:9).
     * Returns (url, declaredWidth) or null if no HD landscape still exists.
     */
    private fun fetchDoubanHdStill(mediaType: String, id: Int): Pair<String, Int>? {
        val body = runCatching {
            httpGet("https://m.douban.com/rexxar/api/v2/$mediaType/$id/photos?start=0&count=50", mobile = true)
        }.getOrNull() ?: return null
        val photos = runCatching { JSONObject(body).optJSONArray("photos") }.getOrNull() ?: return null
        data class Cand(val url: String, val width: Int, val aspect: Double)
        val cands = ArrayList<Cand>()
        for (i in 0 until photos.length()) {
            val image = photos.optJSONObject(i)?.optJSONObject("image") ?: continue
            val raw = image.optJSONObject("raw")
            val variant = if (raw != null && raw.optInt("width", 0) > 0) raw else image.optJSONObject("large") ?: continue
            val url = variant.optString("url", "").trim()
            val w = variant.optInt("width", 0)
            val h = variant.optInt("height", 0)
            if (!url.startsWith("http") || w < 1600 || h <= 0) continue
            val aspect = w.toDouble() / h
            if (aspect < 1.55) continue
            cands += Cand(upgradeDoubanPhotoUrl(url), w, aspect)
        }
        if (cands.isEmpty()) return null
        val hd1080 = cands.filter { it.width >= 1920 }
        val pool = (if (hd1080.isNotEmpty()) hd1080 else cands)
            .sortedBy { abs(it.aspect - 16.0 / 9.0) }
            .take(12)
        val picked = pool.random()
        return picked.url to picked.width
    }

    /**
     * Fallback for cinema movies: fetches Maoyan's watermark-free 2.5K (2500x2500>) official stills.
     */
    private fun fetchMaoyanHdStill(title: String): String? {
        return runCatching {
            val q = URLEncoder.encode(title, "UTF-8")
            val searchBody = httpGet(
                "https://m.maoyan.com/ajax/search?kw=$q&cityId=1&stype=-1",
                referer = "https://m.maoyan.com/",
                mobile = true,
            )
            val movies = JSONObject(searchBody).optJSONObject("movies")?.optJSONArray("list") ?: return null
            val normTarget = normalizeTitle(title)
            var movieId = 0
            for (i in 0 until movies.length()) {
                val m = movies.optJSONObject(i) ?: continue
                if (normalizeTitle(m.optString("nm", "")) == normTarget) {
                    movieId = m.optInt("id", 0)
                    break
                }
            }
            if (movieId <= 0) return null
            val detailBody = httpGet(
                "https://m.maoyan.com/ajax/detailmovie?movieId=$movieId",
                referer = "https://m.maoyan.com/",
                mobile = true,
            )
            val photos = JSONObject(detailBody).optJSONObject("detailMovie")?.optJSONArray("photos") ?: return null
            val cands = ArrayList<String>()
            for (i in 0 until photos.length()) {
                val rawUrl = photos.optString(i, "").trim()
                if (rawUrl.startsWith("http")) {
                    cands += rawUrl.replace("/w.h/", "/").replace("180w_140h", "2500x2500")
                    if (cands.size >= 10) break
                }
            }
            cands.randomOrNull()
        }.getOrNull()
    }

    /** Fetches crisp portrait posters from Douban hot movies & hot TV for Poster Wall screensaver. */
    fun fetchPosterUrls(): List<String> {
        val out = LinkedHashSet<String>(60)
        val urls = listOf(
            "https://m.douban.com/rexxar/api/v2/subject_collection/movie_hot_gaia/items?start=0&count=30",
            "https://m.douban.com/rexxar/api/v2/subject_collection/tv_hot/items?start=0&count=30",
            "https://m.douban.com/rexxar/api/v2/subject_collection/movie_showing/items?start=0&count=20",
        )
        for (u in urls) {
            runCatching {
                val body = httpGet(u, mobile = true)
                val items = JSONObject(body).optJSONArray("subject_collection_items") ?: return@runCatching
                for (i in 0 until items.length()) {
                    val obj = items.optJSONObject(i) ?: continue
                    val poster = obj.optJSONObject("cover")?.optString("url", "")?.trim()
                        ?.takeIf { it.startsWith("http") }
                        ?: obj.optJSONObject("pic")?.optString("large", "")?.trim().orEmpty()
                    if (poster.startsWith("http")) out += upgradeDoubanPhotoUrl(poster)
                }
            }
        }
        return out.toList()
    }

    private fun normalizeTitle(s: String): String = s.lowercase().filter { it.isLetterOrDigit() }
}

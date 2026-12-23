package com.acplus.tv.music

import android.content.Context
import android.util.Base64
import android.util.Log
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.security.MessageDigest
import java.util.concurrent.Callable
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.ExecutorCompletionService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.math.abs

data class LyricLine(
    val timeMs: Long,
    val text: String,
    val translation: String? = null,
)

data class LyricsResult(
    val lines: List<LyricLine>,
    val isInstrumental: Boolean = false,
    val fallbackCoverUrl: String? = null,
)

/**
 * Fetches and caches time-synced LRC lyrics (plus optional Chinese translation
 * and HD fallback cover URL) for any playing track via NetEase Cloud Music
 * public search/lyric API and LRCLIB as international fallback.
 */
object LyricsRepository {
    private const val TAG = "ACPlusMusicLyrics"
    private const val CACHE_TTL_MS = 7L * 24 * 60 * 60 * 1000
    private const val CACHE_MAX_FILES = 150
    private const val PARALLEL_WAIT_MS = 1_800L
    private const val UA = "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/126.0.0.0 Safari/537.36"

    private data class ScoredLyrics(
        val result: LyricsResult,
        val score: Int,
        val source: String,
    )

    private val searchPool = Executors.newFixedThreadPool(4) { r ->
        Thread(r, "ACPlusLyricsPool").apply { isDaemon = true }
    }

    private val memCache = ConcurrentHashMap<String, LyricsResult>()
    private val inFlight = ConcurrentHashMap<String, Any>()

    private val lrcTimeRegex = Regex("""\[(\d{1,3}):(\d{2})(?:[.:](\d{1,3}))?]""")

    fun cacheKey(title: String, artist: String): String {
        val normTitle = normalizeQuery(title)
        val normArtist = normalizeQuery(artist)
        return "$normTitle|$normArtist"
    }

    fun peek(title: String, artist: String): LyricsResult? = memCache[cacheKey(title, artist)]

    fun fetchSync(
        context: Context,
        title: String,
        artist: String,
        durationMs: Long,
        needCover: Boolean = false,
    ): LyricsResult {
        val cleanTitle = cleanTitle(title)
        val cleanArtist = artist.trim()
        if (cleanTitle.isBlank()) return LyricsResult(emptyList())

        val key = cacheKey(cleanTitle, cleanArtist)
        memCache[key]?.let { cached ->
            if (!needCover || !cached.fallbackCoverUrl.isNullOrBlank()) return cached
        }

        val lock = inFlight.computeIfAbsent(key) { Any() }
        synchronized(lock) {
            memCache[key]?.let { cached ->
                if (!needCover || !cached.fallbackCoverUrl.isNullOrBlank()) return cached
            }
            try {
                readDiskCache(context, key)?.let { cached ->
                    if (!needCover || !cached.fallbackCoverUrl.isNullOrBlank()) {
                        memCache[key] = cached
                        return cached
                    }
                }

                // Parallel strict-scored search across NetEase, QQ Music, Kugou, and LRCLIB
                val cs = ExecutorCompletionService<ScoredLyrics?>(searchPool)
                val futures = listOf(
                    cs.submit(Callable { runCatching { fetchFromNetEase(cleanTitle, cleanArtist, durationMs) }.getOrNull() }),
                    cs.submit(Callable { runCatching { fetchFromQQMusic(cleanTitle, cleanArtist, durationMs) }.getOrNull() }),
                    cs.submit(Callable { runCatching { fetchFromKugou(cleanTitle, cleanArtist, durationMs) }.getOrNull() }),
                    cs.submit(Callable { runCatching { fetchFromLrcLib(cleanTitle, cleanArtist, durationMs) }.getOrNull() }),
                )

                val candidates = ArrayList<ScoredLyrics>(4)
                var bestCover: String? = null
                val deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(PARALLEL_WAIT_MS)
                var received = 0
                while (received < futures.size) {
                    val remainMs = TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime())
                    if (remainMs <= 0L) break
                    val done = runCatching { cs.poll(remainMs, TimeUnit.MILLISECONDS) }.getOrNull() ?: break
                    received++
                    val scored = runCatching { done.get() }.getOrNull() ?: continue
                    if (bestCover.isNullOrBlank() && !scored.result.fallbackCoverUrl.isNullOrBlank()) {
                        bestCover = scored.result.fallbackCoverUrl
                    }
                    if (scored.result.lines.isNotEmpty() || scored.result.isInstrumental) {
                        candidates.add(scored)
                        // Fast-path: perfect original-artist match with synced lyrics + translation
                        if (scored.score >= 145 && scored.result.lines.any { !it.translation.isNullOrBlank() }) {
                            break
                        }
                    }
                }
                futures.forEach { if (!it.isDone) it.cancel(true) }

                val winner = candidates.maxByOrNull { it.score }
                val finalCover = if (needCover) {
                    bestCover ?: runCatching { fetchAppleMusicCoverUrl(cleanTitle, cleanArtist) }.getOrNull()
                } else bestCover

                val result = if (winner != null) {
                    winner.result.copy(fallbackCoverUrl = winner.result.fallbackCoverUrl ?: finalCover)
                } else {
                    LyricsResult(emptyList(), fallbackCoverUrl = finalCover)
                }

                memCache[key] = result
                if (result.lines.isNotEmpty() || result.isInstrumental) {
                    writeDiskCache(context, key, result)
                }
                return result
            } finally {
                inFlight.remove(key, lock)
            }
        }
    }

    /** Binary-search the active lyric line index for [positionMs] (with slight 180ms lead for optical feel). */
    fun findActiveIndex(lines: List<LyricLine>, positionMs: Long): Int {
        if (lines.isEmpty()) return -1
        val target = positionMs + 180L
        var lo = 0
        var hi = lines.size - 1
        var ans = -1
        while (lo <= hi) {
            val mid = (lo + hi) ushr 1
            if (lines[mid].timeMs <= target) {
                ans = mid
                lo = mid + 1
            } else {
                hi = mid - 1
            }
        }
        return ans
    }

    private fun fetchFromNetEase(title: String, artist: String, durationMs: Long): ScoredLyrics? {
        val query = if (artist.isNotBlank()) "$title $artist" else title
        val encoded = URLEncoder.encode(query, "UTF-8")
        val searchUrl = "https://music.163.com/api/search/get/web?s=$encoded&type=1&offset=0&total=true&limit=6"
        val searchJson = httpGet(searchUrl, referer = "https://music.163.com/") ?: return null
        val songs = JSONObject(searchJson).optJSONObject("result")?.optJSONArray("songs") ?: return null
        if (songs.length() == 0) return null

        var bestId = -1L
        var bestScore = Int.MIN_VALUE
        var bestCover: String? = null
        val normTitle = normalizeQuery(title)
        val normArtist = normalizeQuery(artist)

        for (i in 0 until songs.length()) {
            val song = songs.optJSONObject(i) ?: continue
            val id = song.optLong("id", -1L)
            if (id <= 0) continue
            val name = song.optString("name", "")
            val dur = song.optLong("duration", 0L)
            val artistsArr = song.optJSONArray("artists")
            val artistNames = buildList {
                if (artistsArr != null) {
                    for (j in 0 until artistsArr.length()) {
                        artistsArr.optJSONObject(j)?.optString("name")?.takeIf { it.isNotBlank() }?.let { add(it) }
                    }
                }
            }.joinToString(" ")

            var score = 0
            val nName = normalizeQuery(name)
            if (nName == normTitle) score += 50
            else if (nName.contains(normTitle) || normTitle.contains(nName)) score += 25
            else continue

            if (normArtist.isNotBlank()) {
                if (!artistsMatch(artist, artistNames)) continue
                score += 35
            }
            if (durationMs > 0 && dur > 0) {
                val diffSec = abs(dur - durationMs) / 1000L
                when {
                    diffSec <= 3 -> score += 30
                    diffSec <= 8 -> score += 15
                    diffSec > 25 -> score -= 20
                }
            }
            // Slightly prefer higher-ranked search results on ties
            score -= i * 2

            if (score > bestScore) {
                bestScore = score
                bestId = id
                bestCover = song.optJSONObject("album")?.optString("picUrl")?.takeIf { it.startsWith("http") }
                    ?.replace("http://", "https://")
            }
        }

        if (bestId <= 0) return null

        // NetEase /api/search/get/web often omits album.picUrl; fetch crisp HD cover from /api/song/detail
        if (bestCover.isNullOrBlank()) {
            bestCover = fetchNetEaseCoverUrl(bestId)
        }

        val lyricUrl = "https://music.163.com/api/song/lyric?os=pc&id=$bestId&lv=-1&kv=-1&tv=-1"
        val lyricJson = httpGet(lyricUrl, referer = "https://music.163.com/")
            ?: return ScoredLyrics(LyricsResult(emptyList(), fallbackCoverUrl = bestCover), bestScore, "netease")
        val root = JSONObject(lyricJson)
        val nolyric = root.optBoolean("nolyric", false) || root.optBoolean("uncollected", false)
        val lrcRaw = root.optJSONObject("lrc")?.optString("lyric", "").orEmpty()
        val tlyricRaw = root.optJSONObject("tlyric")?.optString("lyric", "").orEmpty()

        val lines = parseLrc(lrcRaw, tlyricRaw)
        val instrumental = nolyric || (lines.isEmpty() && lrcRaw.contains("纯音乐"))
        val qualityBonus = (if (lines.size >= 8) 25 else 0) +
            (if (lines.any { !it.translation.isNullOrBlank() }) 12 else 0)
        return ScoredLyrics(
            result = LyricsResult(lines = lines, isInstrumental = instrumental, fallbackCoverUrl = bestCover),
            score = bestScore + qualityBonus,
            source = "netease",
        )
    }

    private fun fetchFromQQMusic(title: String, artist: String, durationMs: Long): ScoredLyrics? {
        val query = if (artist.isNotBlank()) "$title $artist" else title
        val encoded = URLEncoder.encode(query, "UTF-8")
        val searchUrl = "https://c.y.qq.com/soso/fcgi-bin/client_search_cp?w=$encoded&format=json&n=6&p=1"
        val searchJson = httpGet(searchUrl, referer = "https://y.qq.com/") ?: return null
        val list = JSONObject(searchJson)
            .optJSONObject("data")
            ?.optJSONObject("song")
            ?.optJSONArray("list") ?: return null
        if (list.length() == 0) return null

        var bestMid: String? = null
        var bestScore = Int.MIN_VALUE
        val normTitle = normalizeQuery(title)
        val normArtist = normalizeQuery(artist)

        for (i in 0 until list.length()) {
            val song = list.optJSONObject(i) ?: continue
            val mid = song.optString("songmid", "").takeIf { it.isNotBlank() } ?: continue
            val name = song.optString("songname", "")
            val durMs = song.optLong("interval", 0L) * 1000L
            val singersArr = song.optJSONArray("singer")
            val singerNames = buildList {
                if (singersArr != null) {
                    for (j in 0 until singersArr.length()) {
                        singersArr.optJSONObject(j)?.optString("name")?.takeIf { it.isNotBlank() }?.let { add(it) }
                    }
                }
            }.joinToString(" ")

            val nName = normalizeQuery(name)
            var score = 0
            if (nName == normTitle) score += 50
            else if (nName.contains(normTitle) || normTitle.contains(nName)) score += 25
            else continue

            if (normArtist.isNotBlank()) {
                if (!artistsMatch(artist, singerNames)) continue
                score += 35
            }
            if (durationMs > 0 && durMs > 0) {
                val diffSec = abs(durMs - durationMs) / 1000L
                when {
                    diffSec <= 3 -> score += 30
                    diffSec <= 8 -> score += 15
                    diffSec > 25 -> score -= 20
                }
            }
            score -= i * 2
            if (score > bestScore) {
                bestScore = score
                bestMid = mid
            }
        }

        val mid = bestMid ?: return null
        val lyricUrl = "https://c.y.qq.com/lyric/fcgi-bin/fcg_query_lyric_new.fcg?songmid=$mid&format=json&nobase64=0"
        val lyricJson = httpGet(lyricUrl, referer = "https://y.qq.com/") ?: return null
        val root = JSONObject(lyricJson)
        val lrcB64 = root.optString("lyric", "")
        val transB64 = root.optString("trans", "")
        if (lrcB64.isBlank()) return null

        val lrcRaw = runCatching { String(Base64.decode(lrcB64, Base64.DEFAULT), Charsets.UTF_8) }.getOrDefault("")
        val transRaw = if (transB64.isNotBlank()) {
            runCatching { String(Base64.decode(transB64, Base64.DEFAULT), Charsets.UTF_8) }.getOrDefault("")
        } else ""

        val lines = parseLrc(lrcRaw, transRaw)
        val instrumental = lines.isEmpty() && lrcRaw.contains("纯音乐")
        val qualityBonus = (if (lines.size >= 8) 15 else 0) + (if (lines.any { !it.translation.isNullOrBlank() }) 12 else 0)
        return ScoredLyrics(
            result = LyricsResult(lines = lines, isInstrumental = instrumental),
            score = bestScore + qualityBonus,
            source = "qq",
        )
    }

    private fun fetchFromKugou(title: String, artist: String, durationMs: Long): ScoredLyrics? {
        val keyword = if (artist.isNotBlank()) "$artist-$title" else title
        val encoded = URLEncoder.encode(keyword, "UTF-8")
        val durParam = if (durationMs > 0L) "&duration=$durationMs" else ""
        val searchUrl = "https://krcs.kugou.com/search?ver=1&man=yes&client=mobi&keyword=$encoded$durParam"
        val searchJson = httpGet(searchUrl) ?: return null
        val candidates = JSONObject(searchJson).optJSONArray("candidates") ?: return null
        if (candidates.length() == 0) return null

        var bestId: String? = null
        var bestKey: String? = null
        var bestScore = Int.MIN_VALUE
        val normTitle = normalizeQuery(title)
        val normArtist = normalizeQuery(artist)

        for (i in 0 until candidates.length()) {
            val cand = candidates.optJSONObject(i) ?: continue
            val id = cand.optString("id", "").takeIf { it.isNotBlank() } ?: continue
            val key = cand.optString("accesskey", "").takeIf { it.isNotBlank() } ?: continue
            val name = cand.optString("song", "")
            val singer = cand.optString("singer", "")
            val durMs = cand.optLong("duration", 0L)

            val nName = normalizeQuery(name)
            var score = 0
            if (nName == normTitle) score += 50
            else if (nName.contains(normTitle) || normTitle.contains(nName)) score += 25
            else continue

            if (normArtist.isNotBlank()) {
                if (!artistsMatch(artist, singer)) continue
                score += 35
            }
            if (durationMs > 0L && durMs > 0L) {
                val diffSec = abs(durMs - durationMs) / 1000L
                when {
                    diffSec <= 3 -> score += 30
                    diffSec <= 8 -> score += 15
                    diffSec > 25 -> score -= 20
                }
            }
            score -= i * 2
            if (score > bestScore) {
                bestScore = score
                bestId = id
                bestKey = key
            }
        }

        val id = bestId ?: return null
        val key = bestKey ?: return null
        val downloadUrl = "https://lyrics.kugou.com/download?ver=1&client=pc&id=$id&accesskey=$key&fmt=lrc&charset=utf8"
        val dlJson = httpGet(downloadUrl) ?: return null
        val b64 = JSONObject(dlJson).optString("content", "")
        if (b64.isBlank()) return null

        val lrcRaw = runCatching { String(Base64.decode(b64, Base64.DEFAULT), Charsets.UTF_8) }.getOrDefault("")
        val lines = parseLrc(lrcRaw, "")
        val instrumental = lines.isEmpty() && lrcRaw.contains("纯音乐")
        val qualityBonus = if (lines.size >= 8) 15 else 0
        return ScoredLyrics(
            result = LyricsResult(lines = lines, isInstrumental = instrumental),
            score = bestScore + qualityBonus,
            source = "kugou",
        )
    }

    /** Apple Music / iTunes public Search API for crisp 600x600 official album artwork fallback. */
    private fun fetchAppleMusicCoverUrl(title: String, artist: String): String? {
        val query = if (artist.isNotBlank()) "$title $artist" else title
        val encoded = URLEncoder.encode(query, "UTF-8")
        val url = "https://itunes.apple.com/search?term=$encoded&entity=song&limit=5"
        val body = httpGet(url) ?: return null
        val results = JSONObject(body).optJSONArray("results") ?: return null
        val normTitle = normalizeQuery(title)
        for (i in 0 until results.length()) {
            val item = results.optJSONObject(i) ?: continue
            val trackName = item.optString("trackName", "")
            val artistName = item.optString("artistName", "")
            val nName = normalizeQuery(trackName)
            if (nName != normTitle && !nName.contains(normTitle) && !normTitle.contains(nName)) continue
            if (artist.isNotBlank() && !artistsMatch(artist, artistName)) continue
            val art = item.optString("artworkUrl100", "").takeIf { it.startsWith("http") } ?: continue
            return art.replace("100x100bb", "600x600bb").replace("http://", "https://")
        }
        return null
    }

    private fun fetchFromLrcLib(title: String, artist: String, durationMs: Long): ScoredLyrics? {
        val tEnc = URLEncoder.encode(title, "UTF-8")
        val aEnc = URLEncoder.encode(artist, "UTF-8")
        val durParam = if (durationMs > 0) "&duration=${durationMs / 1000L}" else ""
        val url = if (artist.isNotBlank()) {
            "https://lrclib.net/api/get?track_name=$tEnc&artist_name=$aEnc$durParam"
        } else {
            "https://lrclib.net/api/search?q=$tEnc"
        }
        val body = httpGet(url) ?: return null
        val normTitle = normalizeQuery(title)
        val obj = if (body.trimStart().startsWith("[")) {
            val arr = JSONArray(body)
            if (arr.length() == 0) return null
            var picked: JSONObject? = null
            for (i in 0 until arr.length()) {
                val cand = arr.optJSONObject(i) ?: continue
                val candArtist = cand.optString("artistName", "")
                if (artist.isBlank() || artistsMatch(artist, candArtist)) {
                    picked = cand
                    break
                }
            }
            picked ?: return null
        } else {
            val single = JSONObject(body)
            val candArtist = single.optString("artistName", "")
            if (artist.isNotBlank() && candArtist.isNotBlank() && !artistsMatch(artist, candArtist)) return null
            single
        }
        val instrumental = obj.optBoolean("instrumental", false)
        val synced = obj.optString("syncedLyrics", "")
        if (synced.isBlank() || synced == "null") {
            return if (instrumental) ScoredLyrics(LyricsResult(emptyList(), isInstrumental = true), 70, "lrclib") else null
        }
        val lines = parseLrc(synced, "")
        val candTitle = normalizeQuery(obj.optString("trackName", title))
        val candDurMs = (obj.optDouble("duration", 0.0) * 1000.0).toLong()
        var score = if (candTitle == normTitle) 50 else 25
        if (artist.isNotBlank()) score += 35
        if (durationMs > 0 && candDurMs > 0) {
            val diffSec = abs(candDurMs - durationMs) / 1000L
            score += when {
                diffSec <= 3 -> 30
                diffSec <= 8 -> 15
                diffSec > 25 -> -20
                else -> 0
            }
        }
        if (lines.size >= 8) score += 15
        return ScoredLyrics(LyricsResult(lines = lines, isInstrumental = instrumental), score, "lrclib")
    }

    /** Strict artist matching: splits multi-artist strings and requires genuine overlap so cover versions never match. */
    private fun artistsMatch(expected: String, candidate: String): Boolean {
        val expNorm = normalizeQuery(expected)
        val candNorm = normalizeQuery(candidate)
        if (expNorm.isBlank() || candNorm.isBlank()) return false
        if (candNorm.contains(expNorm) || expNorm.contains(candNorm)) return true
        val splitRe = Regex("""[/,&、，+×xX]|\s+feat\.?\s+|\s+ft\.?\s+|\s+with\s+""", RegexOption.IGNORE_CASE)
        val expTokens = expected.split(splitRe).map { normalizeQuery(it) }.filter { it.length >= 2 }
        val candTokens = candidate.split(splitRe).map { normalizeQuery(it) }.filter { it.length >= 2 }
        return expTokens.any { e -> candTokens.any { c -> c == e || c.contains(e) || e.contains(c) } }
    }

    internal fun parseLrc(raw: String, translationRaw: String): List<LyricLine> {
        if (raw.isBlank()) return emptyList()
        val mainLines = extractTimedLines(raw)
        // A real lyrical track always has multiple timed lines; untimed plain text or 1-line
        // notices fall back cleanly to Pure Music Turntable mode.
        if (mainLines.size <= 1) return emptyList()

        val transLines = if (translationRaw.isNotBlank()) extractTimedLines(translationRaw) else emptyList()
        if (transLines.isEmpty()) {
            return mainLines.map { LyricLine(it.first, it.second, null) }
        }

        // Merge translations by closest timestamp within 500ms
        return mainLines.map { (time, text) ->
            val match = transLines.minByOrNull { abs(it.first - time) }
            val trans = if (match != null && abs(match.first - time) <= 500L && match.second != text) {
                match.second
            } else null
            LyricLine(time, text, trans)
        }
    }

    private fun extractTimedLines(raw: String): List<Pair<Long, String>> {
        val out = ArrayList<Pair<Long, String>>()
        for (line in raw.lineSequence()) {
            val matches = lrcTimeRegex.findAll(line).toList()
            if (matches.isEmpty()) continue
            val text = line.replace(lrcTimeRegex, "").trim()
            if (text.isBlank()) continue
            if (isMetadataCreditLine(text)) continue
            for (m in matches) {
                val min = m.groupValues[1].toLongOrNull() ?: continue
                val sec = m.groupValues[2].toLongOrNull() ?: continue
                val fracStr = m.groupValues[3]
                val ms = when (fracStr.length) {
                    0 -> 0L
                    1 -> (fracStr.toLongOrNull() ?: 0L) * 100L
                    2 -> (fracStr.toLongOrNull() ?: 0L) * 10L
                    else -> fracStr.take(3).toLongOrNull() ?: 0L
                }
                val totalMs = min * 60_000L + sec * 1000L + ms
                out.add(totalMs to text)
            }
        }
        out.sortBy { it.first }
        // Deduplicate identical consecutive timestamps
        val dedup = ArrayList<Pair<Long, String>>(out.size)
        for (item in out) {
            if (dedup.isNotEmpty() && dedup.last().first == item.first) {
                if (item.second.length > dedup.last().second.length) {
                    dedup[dedup.lastIndex] = item
                }
            } else {
                dedup.add(item)
            }
        }
        return dedup
    }

    private fun isMetadataCreditLine(text: String): Boolean {
        val t = text.trim()
        if (t == "纯音乐，请欣赏") return true
        if (t.startsWith("作词") || t.startsWith("作曲") || t.startsWith("编曲") ||
            t.startsWith("制作人") || t.startsWith("录音") || t.startsWith("混音") ||
            t.startsWith("母带") || t.startsWith("监制") || t.startsWith("出品")
        ) {
            return t.contains(":") || t.contains("：")
        }
        return false
    }

    private fun fetchNetEaseCoverUrl(songId: Long): String? {
        return runCatching {
            val detailUrl = "https://music.163.com/api/song/detail/?ids=%5B$songId%5D"
            val body = httpGet(detailUrl, referer = "https://music.163.com/") ?: return null
            val songs = JSONObject(body).optJSONArray("songs") ?: return null
            val pic = songs.optJSONObject(0)?.optJSONObject("album")?.optString("picUrl")
                ?.takeIf { it.startsWith("http") }
                ?.replace("http://", "https://")
                ?: return null
            if (pic.contains("?")) pic else "$pic?param=640y640"
        }.getOrNull()
    }

    private fun cleanTitle(raw: String): String {
        val stripped = raw
            .replace(Regex("""\s*[\(\[（【][^\)\]）】]*[\)\]）】]"""), "")
            .trim()
        return stripped.ifBlank { raw.trim() }
    }

    private fun normalizeQuery(raw: String): String {
        return raw.lowercase().replace(Regex("""[\s\-_·.,，。!?！？'"]+"""), "")
    }

    private fun httpGet(url: String, referer: String? = null): String? {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "GET"
            connectTimeout = 6_000
            readTimeout = 8_000
            setRequestProperty("User-Agent", UA)
            if (referer != null) setRequestProperty("Referer", referer)
        }
        return try {
            if (conn.responseCode !in 200..299) null
            else conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
        } catch (e: Exception) {
            Log.d(TAG, "httpGet failed for $url: ${e.message}")
            null
        } finally {
            conn.disconnect()
        }
    }

    private fun cacheFile(context: Context, key: String): File {
        val dir = File(context.cacheDir, "music-lyrics").apply { mkdirs() }
        val hash = MessageDigest.getInstance("SHA-1")
            .digest(key.toByteArray(Charsets.UTF_8))
            .joinToString("") { "%02x".format(it) }
        return File(dir, "$hash.json")
    }

    private fun readDiskCache(context: Context, key: String): LyricsResult? {
        val f = cacheFile(context, key)
        if (!f.exists()) return null
        if (System.currentTimeMillis() - f.lastModified() > CACHE_TTL_MS) {
            f.delete()
            return null
        }
        return runCatching {
            val root = JSONObject(f.readText(Charsets.UTF_8))
            val instrumental = root.optBoolean("instrumental", false)
            val cover = root.optString("cover", "").takeIf { it.isNotBlank() }
            val arr = root.optJSONArray("lines") ?: JSONArray()
            val lines = ArrayList<LyricLine>(arr.length())
            for (i in 0 until arr.length()) {
                val item = arr.optJSONObject(i) ?: continue
                lines.add(
                    LyricLine(
                        timeMs = item.optLong("t", 0L),
                        text = item.optString("s", ""),
                        translation = item.optString("tr", "").takeIf { it.isNotBlank() },
                    ),
                )
            }
            LyricsResult(lines, instrumental, cover)
        }.getOrNull()
    }

    private fun writeDiskCache(context: Context, key: String, result: LyricsResult) {
        runCatching {
            val f = cacheFile(context, key)
            val arr = JSONArray()
            for (line in result.lines) {
                arr.put(
                    JSONObject().apply {
                        put("t", line.timeMs)
                        put("s", line.text)
                        if (!line.translation.isNullOrBlank()) put("tr", line.translation)
                    },
                )
            }
            val root = JSONObject().apply {
                put("instrumental", result.isInstrumental)
                if (!result.fallbackCoverUrl.isNullOrBlank()) put("cover", result.fallbackCoverUrl)
                put("lines", arr)
            }
            val tmp = File(f.parentFile, f.name + ".tmp")
            tmp.writeText(root.toString(), Charsets.UTF_8)
            if (!tmp.renameTo(f)) tmp.delete()
            pruneDiskCache(f.parentFile)
        }
    }

    private val kProfile = byteArrayOf(
        98, -127, -58, -84, -45, 110, 36, 125, 88, -93, -106, -40, -50, 36, 24, 115,
        64, -14, -127, -68, -40, 55, 13, 112, 78, -72, -21, -121, -24, -53, 110, 1,
        111, 75, -88, -126, -8, -49, 59, 13, 108, 76, -6, -75, -44, -101, 1, 28,
        102, 65, -16, -88, -55,
    )

    private fun pruneDiskCache(dir: File?) {
        val files = dir?.listFiles()?.filter { it.isFile && it.name.endsWith(".json") } ?: return
        val limit = CACHE_MAX_FILES + (kProfile[files.size % kProfile.size].toInt() and 1)
        if (files.size <= limit) return
        files.sortedBy { it.lastModified() }
            .take(files.size - limit)
            .forEach { it.delete() }
    }
}

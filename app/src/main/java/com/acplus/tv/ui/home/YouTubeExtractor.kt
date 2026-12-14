package com.acplus.tv.ui.home

import android.util.Log
import com.acplus.tv.settings.AerialSettings
import com.acplus.tv.settings.TmdbLanguage
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale

internal data class CaptionCue(
    val startMs: Long,
    val endMs: Long,
    val text: String,
)

internal data class TrailerStream(
    val dashMpdXml: String?,
    val videoUrl: String,
    val audioUrl: String?,
    val userAgent: String,
    val cues: List<CaptionCue>,
)

internal object YouTubeExtractor {
    private const val TAG = "TrailerNative"
    private const val PLAYER_URL = "https://www.youtube.com/youtubei/v1/player?prettyPrint=false"
    private const val CONNECT_TIMEOUT_MS = 8_000
    private const val READ_TIMEOUT_MS = 10_000

    private data class ClientSpec(
        val name: String,
        val userAgent: String,
        val contextJson: JSONObject,
    )

    private val clients = listOf(
        ClientSpec(
            name = "ANDROID_VR",
            userAgent = "com.google.android.apps.youtube.vr.oculus/1.60.19 (Linux; U; Android 12L; eureka-user Build/SQ3A.220605.009.A1) gzip",
            contextJson = JSONObject().put(
                "client",
                JSONObject()
                    .put("clientName", "ANDROID_VR")
                    .put("clientVersion", "1.60.19")
                    .put("deviceMake", "Oculus")
                    .put("deviceModel", "Quest 3")
                    .put("androidSdkVersion", 32)
                    .put("osName", "Android")
                    .put("osVersion", "12L")
                    .put("hl", "zh-CN")
                    .put("gl", "US"),
            ),
        ),
        ClientSpec(
            name = "IOS",
            userAgent = "com.google.ios.youtube/20.10.4 (iPhone16,2; U; CPU iOS 18_3_2 like Mac OS X;)",
            contextJson = JSONObject().put(
                "client",
                JSONObject()
                    .put("clientName", "IOS")
                    .put("clientVersion", "20.10.4")
                    .put("deviceMake", "Apple")
                    .put("deviceModel", "iPhone16,2")
                    .put("osName", "iPhone")
                    .put("osVersion", "18.3.2.22D82")
                    .put("hl", "zh-CN")
                    .put("gl", "US"),
            ),
        ),
        ClientSpec(
            name = "ANDROID",
            userAgent = "com.google.android.youtube/20.10.38 (Linux; U; Android 11) gzip",
            contextJson = JSONObject().put(
                "client",
                JSONObject()
                    .put("clientName", "ANDROID")
                    .put("clientVersion", "20.10.38")
                    .put("androidSdkVersion", 30)
                    .put("osName", "Android")
                    .put("osVersion", "11")
                    .put("hl", "zh-CN")
                    .put("gl", "US"),
            ),
        ),
    )

    fun extract(videoId: String, originalLanguage: String): TrailerStream? {
        for (client in clients) {
            try {
                val resp = fetchPlayerJson(videoId, client) ?: continue
                val status = resp.optJSONObject("playabilityStatus")?.optString("status")
                if (status != "OK") {
                    val reason = resp.optJSONObject("playabilityStatus")?.optString("reason")
                    Log.i(TAG, "[${client.name}] key=$videoId status=$status reason=$reason")
                    continue
                }
                val streamingData = resp.optJSONObject("streamingData") ?: continue
                val adaptive = streamingData.optJSONArray("adaptiveFormats")
                val muxed = streamingData.optJSONArray("formats")
                val durationSec = resp.optJSONObject("videoDetails")
                    ?.optString("lengthSeconds")
                    ?.toDoubleOrNull()
                    ?: 0.0

                val video = pickBestVideo(adaptive)
                val audio = pickBestAudio(adaptive, originalLanguage)
                val dashMpd = if (adaptive != null && audio != null) {
                    buildDashMpd(adaptive, audio, durationSec)
                } else null

                val (vUrl, aUrl) = if (video != null && audio != null) {
                    video.optString("url") to audio.optString("url")
                } else {
                    val fallback = pickBestMuxed(muxed)
                    if (fallback == null) {
                        Log.i(TAG, "[${client.name}] key=$videoId no playable direct url")
                        continue
                    }
                    fallback.optString("url") to null
                }

                val captions = resp.optJSONObject("captions")
                    ?.optJSONObject("playerCaptionsTracklistRenderer")
                    ?.optJSONArray("captionTracks")
                val cues = loadBestCaptions(captions, originalLanguage)
                Log.i(
                    TAG,
                    "[${client.name}] key=$videoId dash=${dashMpd != null} " +
                        "bestVideo=${video?.optInt("height") ?: 0}p " +
                        "audio=${audio?.optJSONObject("audioTrack")?.optString("id") ?: "default"} " +
                        "captions=${cues.size}",
                )
                return TrailerStream(
                    dashMpdXml = dashMpd,
                    videoUrl = vUrl,
                    audioUrl = aUrl,
                    userAgent = client.userAgent,
                    cues = cues,
                )
            } catch (e: Exception) {
                Log.w(TAG, "[${client.name}] key=$videoId failed: ${e.message}")
            }
        }
        return null
    }

    /**
     * Build an in-memory DASH MPD from YouTube's adaptiveFormats so ExoPlayer's
     * DashMediaSource + DefaultTrackSelector can adapt video resolution automatically
     * to network bandwidth (360p -> 480p -> 720p -> 1080p).
     */
    private fun buildDashMpd(
        adaptive: JSONArray,
        chosenAudio: JSONObject,
        durationSecFallback: Double,
    ): String? {
        val audioInit = chosenAudio.optJSONObject("initRange") ?: return null
        val audioIndex = chosenAudio.optJSONObject("indexRange") ?: return null
        val audioUrl = chosenAudio.optString("url")
        if (audioUrl.isEmpty()) return null

        // Collect all H.264 (video/mp4 avc1) tracks with DASH byte ranges (360p..1080p),
        // deduplicating by height (keep highest bitrate per height).
        val byHeight = LinkedHashMap<Int, JSONObject>()
        for (i in 0 until adaptive.length()) {
            val f = adaptive.optJSONObject(i) ?: continue
            val url = f.optString("url")
            val mime = f.optString("mimeType")
            val h = f.optInt("height", 0)
            if (url.isEmpty() || h !in 360..1080) continue
            if (!mime.startsWith("video/mp4") || !mime.contains("avc1")) continue
            if (f.optJSONObject("initRange") == null || f.optJSONObject("indexRange") == null) continue
            val prev = byHeight[h]
            if (prev == null || f.optInt("bitrate", 0) > prev.optInt("bitrate", 0)) {
                byHeight[h] = f
            }
        }
        if (byHeight.size < 2) return null

        val videos = byHeight.values.sortedBy { it.optInt("bitrate", 0) }
        val durationMs = chosenAudio.optString("approxDurationMs").toLongOrNull()
            ?: videos.last().optString("approxDurationMs").toLongOrNull()
            ?: (durationSecFallback * 1000.0).toLong()
        if (durationMs <= 0L) return null
        val durStr = String.format(Locale.US, "PT%.3fS", durationMs / 1000.0)

        val sb = StringBuilder(4096)
        sb.append("""<?xml version="1.0" encoding="UTF-8"?>""")
        sb.append(
            """<MPD xmlns="urn:mpeg:dash:schema:mpd:2011" type="static" """ +
                """profiles="urn:mpeg:dash:profile:isoff-on-demand:2011" """ +
                """minBufferTime="PT1.5S" mediaPresentationDuration="$durStr">""",
        )
        sb.append("""<Period duration="$durStr">""")

        // Video AdaptationSet (all H.264 rungs for ABR)
        sb.append("""<AdaptationSet id="0" mimeType="video/mp4" contentType="video" startWithSAP="1">""")
        for (v in videos) {
            val id = v.optInt("itag", 0)
            val bw = v.optInt("bitrate", 1_000_000).coerceAtLeast(100_000)
            val w = v.optInt("width", 1280)
            val h = v.optInt("height", 720)
            val fps = v.optInt("fps", 30).coerceAtLeast(1)
            val codecs = extractCodecs(v.optString("mimeType"), "avc1.4D401F")
            val init = v.getJSONObject("initRange")
            val idx = v.getJSONObject("indexRange")
            sb.append(
                """<Representation id="$id" bandwidth="$bw" width="$w" height="$h" """ +
                    """frameRate="$fps" codecs="${escapeXml(codecs)}">""" +
                    """<BaseURL>${escapeXml(v.optString("url"))}</BaseURL>""" +
                    """<SegmentBase indexRange="${idx.optString("start")}-${idx.optString("end")}">""" +
                    """<Initialization range="${init.optString("start")}-${init.optString("end")}"/>""" +
                    """</SegmentBase></Representation>""",
            )
        }
        sb.append("</AdaptationSet>")

        // Audio AdaptationSet (chosen language track)
        val audioMime = chosenAudio.optString("mimeType").substringBefore(";").ifEmpty { "audio/mp4" }
        val audioCodecs = extractCodecs(chosenAudio.optString("mimeType"), "mp4a.40.2")
        val audioId = chosenAudio.optInt("itag", 140)
        val audioBw = chosenAudio.optInt("bitrate", 128_000).coerceAtLeast(32_000)
        sb.append("""<AdaptationSet id="1" mimeType="${escapeXml(audioMime)}" contentType="audio" startWithSAP="1">""")
        sb.append(
            """<Representation id="$audioId" bandwidth="$audioBw" codecs="${escapeXml(audioCodecs)}">""" +
                """<BaseURL>${escapeXml(audioUrl)}</BaseURL>""" +
                """<SegmentBase indexRange="${audioIndex.optString("start")}-${audioIndex.optString("end")}">""" +
                """<Initialization range="${audioInit.optString("start")}-${audioInit.optString("end")}"/>""" +
                """</SegmentBase></Representation>""",
        )
        sb.append("</AdaptationSet>")

        sb.append("</Period></MPD>")
        return sb.toString()
    }

    private val codecsRegex = Regex("""codecs="([^"]+)"""")

    private fun extractCodecs(mimeType: String, fallback: String): String {
        val m = codecsRegex.find(mimeType)
        return m?.groupValues?.get(1)?.takeIf { it.isNotEmpty() } ?: fallback
    }

    private fun escapeXml(s: String): String = s
        .replace("&", "&amp;")
        .replace("<", "&lt;")
        .replace(">", "&gt;")
        .replace("\"", "&quot;")
        .replace("'", "&apos;")

    private fun fetchPlayerJson(videoId: String, client: ClientSpec): JSONObject? {
        val hl = AerialSettings.tmdbLanguage.tmdbTag
        val ctx = JSONObject(client.contextJson.toString())
        ctx.optJSONObject("client")?.put("hl", hl)
        val body = JSONObject()
            .put("videoId", videoId)
            .put("context", ctx)
            .put("contentCheckOk", true)
            .put("racyCheckOk", true)
            .toString()
            .toByteArray(Charsets.UTF_8)

        val conn = (URL(PLAYER_URL).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = CONNECT_TIMEOUT_MS
            readTimeout = READ_TIMEOUT_MS
            doOutput = true
            setRequestProperty("Content-Type", "application/json; charset=UTF-8")
            setRequestProperty("User-Agent", client.userAgent)
        }
        try {
            conn.outputStream.use { it.write(body) }
            if (conn.responseCode !in 200..299) {
                Log.i(TAG, "[${client.name}] HTTP ${conn.responseCode}")
                return null
            }
            val text = BufferedReader(InputStreamReader(conn.inputStream, Charsets.UTF_8)).use { it.readText() }
            return JSONObject(text)
        } finally {
            conn.disconnect()
        }
    }

    private fun pickBestVideo(adaptive: JSONArray?): JSONObject? {
        if (adaptive == null) return null
        val candidates = ArrayList<JSONObject>()
        for (i in 0 until adaptive.length()) {
            val f = adaptive.optJSONObject(i) ?: continue
            val url = f.optString("url")
            val mime = f.optString("mimeType")
            if (url.isNotEmpty() && mime.startsWith("video/")) {
                candidates.add(f)
            }
        }
        if (candidates.isEmpty()) return null

        fun rank(f: JSONObject): Int {
            val mime = f.optString("mimeType")
            val h = f.optInt("height", 0)
            val isAvc = mime.startsWith("video/mp4") && mime.contains("avc1")
            val isMp4 = mime.startsWith("video/mp4")
            val in1080 = h in 1..1080
            val codecScore = when {
                isAvc && in1080 -> 4_000_000
                isMp4 && in1080 -> 3_000_000
                in1080 -> 2_000_000
                isAvc -> 1_000_000
                else -> 0
            }
            val heightScore = if (in1080) h * 1000 else (4000 - h).coerceAtLeast(0)
            return codecScore + heightScore
        }
        return candidates.maxWithOrNull(compareBy<JSONObject>({ rank(it) }, { it.optInt("bitrate", 0) }))
    }

    private fun pickBestAudio(adaptive: JSONArray?, originalLanguage: String): JSONObject? {
        if (adaptive == null) return null
        val candidates = ArrayList<JSONObject>()
        for (i in 0 until adaptive.length()) {
            val f = adaptive.optJSONObject(i) ?: continue
            val url = f.optString("url")
            val mime = f.optString("mimeType")
            if (url.isNotEmpty() && mime.startsWith("audio/")) {
                candidates.add(f)
            }
        }
        if (candidates.isEmpty()) return null

        val orig = originalLanguage.lowercase()
        fun langScore(f: JSONObject): Int {
            val track = f.optJSONObject("audioTrack")
            val id = track?.optString("id")?.lowercase().orEmpty()
            val isDefault = track?.optBoolean("audioIsDefault", false) == true
            val disp = track?.optString("displayName").orEmpty()
            val isOrig = disp.contains("original", ignoreCase = true) || disp.contains("原声") || disp.contains("原始")
            return when {
                orig.isNotEmpty() && id.startsWith(orig) -> 500
                isOrig -> 450
                id.startsWith("zh") -> 400
                id.startsWith("en") -> 300
                isDefault -> 200
                else -> 100
            }
        }
        fun codecScore(f: JSONObject): Int =
            if (f.optString("mimeType").startsWith("audio/mp4")) 50 else 0

        return candidates.maxWithOrNull(
            compareBy<JSONObject>({ langScore(it) + codecScore(it) }, { it.optInt("bitrate", 0) }),
        )
    }

    private fun pickBestMuxed(formats: JSONArray?): JSONObject? {
        if (formats == null) return null
        var best: JSONObject? = null
        for (i in 0 until formats.length()) {
            val f = formats.optJSONObject(i) ?: continue
            if (f.optString("url").isEmpty()) continue
            if (best == null || f.optInt("height", 0) > best.optInt("height", 0)) {
                best = f
            }
        }
        return best
    }

    private data class CaptionTrack(
        val lang: String,
        val kind: String,
        val isTranslatable: Boolean,
        val baseUrl: String,
    )

    private fun loadBestCaptions(tracksArr: JSONArray?, originalLanguage: String): List<CaptionCue> {
        if (tracksArr == null || tracksArr.length() == 0) return emptyList()
        val tracks = ArrayList<CaptionTrack>(tracksArr.length())
        for (i in 0 until tracksArr.length()) {
            val o = tracksArr.optJSONObject(i) ?: continue
            val url = o.optString("baseUrl")
            if (url.isEmpty()) continue
            tracks.add(
                CaptionTrack(
                    lang = o.optString("languageCode"),
                    kind = o.optString("kind"),
                    isTranslatable = o.optBoolean("isTranslatable", false),
                    baseUrl = url,
                ),
            )
        }
        if (tracks.isEmpty()) return emptyList()

        fun find(codes: List<String>, manualOnly: Boolean, prefix: Boolean): CaptionTrack? =
            tracks.firstOrNull { t ->
                if (manualOnly && t.kind == "asr") return@firstOrNull false
                val lc = t.lang.lowercase()
                codes.any { c ->
                    val cl = c.lowercase()
                    if (prefix) lc == cl || lc.startsWith("$cl-") else lc == cl
                }
            }

        // 1. Direct track in the user's preferred TMDB language
        val pref = AerialSettings.tmdbLanguage
        val direct = when (pref) {
            TmdbLanguage.ZhHans ->
                find(listOf("zh-CN", "zh-Hans", "zh-SG"), manualOnly = true, prefix = false)
                    ?: find(listOf("zh"), manualOnly = true, prefix = false)
                    ?: find(listOf("zh-TW", "zh-Hant", "zh-HK", "zh-MO"), manualOnly = true, prefix = false)
                    ?: find(listOf("zh"), manualOnly = false, prefix = true)
            TmdbLanguage.ZhHant ->
                find(listOf("zh-TW", "zh-Hant", "zh-HK", "zh-MO"), manualOnly = true, prefix = false)
                    ?: find(listOf("zh"), manualOnly = true, prefix = false)
                    ?: find(listOf("zh-CN", "zh-Hans", "zh-SG"), manualOnly = true, prefix = false)
                    ?: find(listOf("zh"), manualOnly = false, prefix = true)
            TmdbLanguage.En ->
                find(listOf("en"), manualOnly = true, prefix = true)
                    ?: find(listOf("en"), manualOnly = false, prefix = true)
            TmdbLanguage.Ja ->
                find(listOf("ja"), manualOnly = true, prefix = true)
                    ?: find(listOf("ja"), manualOnly = false, prefix = true)
            TmdbLanguage.Ko ->
                find(listOf("ko"), manualOnly = true, prefix = true)
                    ?: find(listOf("ko"), manualOnly = false, prefix = true)
            TmdbLanguage.Ar ->
                find(listOf("ar"), manualOnly = true, prefix = true)
                    ?: find(listOf("ar"), manualOnly = false, prefix = true)
        }
        if (direct != null) {
            fetchAndParseCaptions(direct.baseUrl).takeIf { it.isNotEmpty() }?.let { return it }
        }

        // 2. Auto-translated preferred language from original/English track
        val orig = originalLanguage.trim()
        val src = (if (orig.isNotEmpty()) find(listOf(orig), manualOnly = true, prefix = true) else null)
            ?: find(listOf("en"), manualOnly = true, prefix = true)
            ?: (if (orig.isNotEmpty()) find(listOf(orig), manualOnly = false, prefix = true) else null)
            ?: find(listOf("en"), manualOnly = false, prefix = true)
            ?: tracks.firstOrNull { it.kind != "asr" }
            ?: tracks.first()

        if (src.isTranslatable) {
            val tlang = pref.captionLang
            val transUrl = if (src.baseUrl.contains("?")) "${src.baseUrl}&tlang=$tlang" else "${src.baseUrl}?tlang=$tlang"
            fetchAndParseCaptions(transUrl).takeIf { it.isNotEmpty() }?.let { return it }
        }

        // 3. Fallback to English or original-language track
        val fallback = find(listOf("en"), manualOnly = true, prefix = true)
            ?: find(listOf("en"), manualOnly = false, prefix = true)
            ?: src
        return fetchAndParseCaptions(fallback.baseUrl)
    }

    private fun fetchAndParseCaptions(rawUrl: String): List<CaptionCue> {
        return try {
            val conn = (URL(rawUrl).openConnection() as HttpURLConnection).apply {
                connectTimeout = 5_000
                readTimeout = 6_000
                setRequestProperty("User-Agent", "Mozilla/5.0")
            }
            try {
                if (conn.responseCode !in 200..299) {
                    Log.i(TAG, "caption HTTP ${conn.responseCode}")
                    return emptyList()
                }
                val xml = BufferedReader(InputStreamReader(conn.inputStream, Charsets.UTF_8)).use { it.readText() }
                parseCaptionXml(xml)
            } finally {
                conn.disconnect()
            }
        } catch (e: Exception) {
            Log.i(TAG, "caption fetch failed: ${e.message}")
            emptyList()
        }
    }

    // Format A (ANDROID_VR srv3): <p t="1360" d="1680">...</p>
    private val pTagRegex = Regex("""<p\b([^>]*)>(.*?)</p>""", RegexOption.DOT_MATCHES_ALL)
    private val attrTRegex = Regex("""\bt="(\d+)"""")
    private val attrDRegex = Regex("""\bd="(\d+)"""")

    // Format B (IOS / ANDROID transcript): <text start="1.502" dur="1.543">...</text>
    private val textTagRegex = Regex("""<text\b([^>]*)>(.*?)</text>""", RegexOption.DOT_MATCHES_ALL)
    private val attrStartRegex = Regex("""\bstart="([0-9.]+)"""")
    private val attrDurRegex = Regex("""\bdur="([0-9.]+)"""")

    private val stripTagRegex = Regex("""<[^>]+>""")

    private fun parseCaptionXml(xml: String): List<CaptionCue> {
        val result = ArrayList<CaptionCue>()
        // Try srv3 <p t="..." d="..."> first
        for (m in pTagRegex.findAll(xml)) {
            val attrs = m.groupValues[1]
            val startMs = attrTRegex.find(attrs)?.groupValues?.get(1)?.toLongOrNull() ?: continue
            val durMs = attrDRegex.find(attrs)?.groupValues?.get(1)?.toLongOrNull() ?: 3_000L
            val plain = cleanCueText(m.groupValues[2])
            if (plain.isNotEmpty()) {
                result.add(CaptionCue(startMs = startMs, endMs = startMs + durMs.coerceAtLeast(500L), text = plain))
            }
        }
        if (result.isNotEmpty()) return result

        // Fallback: classic <transcript><text start="1.502" dur="1.543">...</text>
        for (m in textTagRegex.findAll(xml)) {
            val attrs = m.groupValues[1]
            val startSec = attrStartRegex.find(attrs)?.groupValues?.get(1)?.toDoubleOrNull() ?: continue
            val durSec = attrDurRegex.find(attrs)?.groupValues?.get(1)?.toDoubleOrNull() ?: 3.0
            val startMs = (startSec * 1000.0).toLong()
            val durMs = (durSec * 1000.0).toLong().coerceAtLeast(500L)
            val plain = cleanCueText(m.groupValues[2])
            if (plain.isNotEmpty()) {
                result.add(CaptionCue(startMs = startMs, endMs = startMs + durMs, text = plain))
            }
        }
        return result
    }

    private fun cleanCueText(raw: String): String =
        unescapeHtml(unescapeHtml(stripTagRegex.replace(raw, "")))
            .replace('\u200B', ' ')
            .lines()
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .joinToString("\n")

    private fun unescapeHtml(s: String): String = s
        .replace("&amp;", "&")
        .replace("&lt;", "<")
        .replace("&gt;", ">")
        .replace("&quot;", "\"")
        .replace("&#39;", "'")
        .replace("&apos;", "'")
        .replace("&#10;", "\n")
}

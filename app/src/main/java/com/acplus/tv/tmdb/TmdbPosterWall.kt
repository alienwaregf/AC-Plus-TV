package com.acplus.tv.tmdb

import android.content.Context
import android.graphics.BitmapFactory
import android.util.Log
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import com.acplus.tv.settings.AerialSettings
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

/**
 * Permanent disk-backed pool of up to 100 2:3 TMDB movie/TV posters
 * for the "Poster Wall" screensaver.
 *
 * - No time-based expiration: capped strictly at 100 posters on disk (~4–6 MB).
 * - Never holds Bitmaps in memory; callers decode only the 10 currently visible tiles.
 * - Works completely offline once populated.
 */
object TmdbPosterWall {
    private const val TAG = "TmdbPosterWall"
    private const val LAUNCHER_PREFS = "launcher_settings"
    private const val DIR_NAME = "poster_wall"
    private const val INDEX_FILE = "posters.json"
    private const val DOUBAN_INDEX_FILE = "posters_douban.json"
    private const val MAX_POSTERS = 100
    private val POSTER_BASE: String get() = TmdbUtil.imageBase("w500")

    private fun currentIndexFile(): String =
        if (AerialSettings.isChinaMode) DOUBAN_INDEX_FILE else INDEX_FILE

    fun onRegionModeChanged() {
        // Cache indices are separated per region mode; next PosterWall load reads the active index.
    }

    private fun endpoints(lang: String) = (1..5).map { page ->
        "${TmdbUtil.apiBase()}/trending/all/week?language=$lang&page=$page"
    }

    private fun posterDir(context: Context): File {
        val app = context.applicationContext
        // Clean up legacy filesDir/poster_wall from earlier beta so Clear Cache wipes everything.
        runCatching {
            val legacy = File(app.filesDir, DIR_NAME)
            if (legacy.exists()) legacy.deleteRecursively()
        }
        val sub = if (AerialSettings.isChinaMode) "china" else "global"
        return File(File(app.cacheDir, DIR_NAME), sub).apply { mkdirs() }
    }

    fun clearCache(context: Context) {
        val app = context.applicationContext
        runCatching { File(app.cacheDir, DIR_NAME).deleteRecursively() }
        runCatching { File(app.filesDir, DIR_NAME).deleteRecursively() }
    }

    private fun fileNameFor(url: String): String =
        url.substringAfterLast('/').ifBlank { url.hashCode().toString() }

    fun hasKey(context: Context): Boolean = AerialSettings.isChinaMode || apiKey(context).isNotBlank()

    private fun apiKey(context: Context): String =
        context.applicationContext
            .getSharedPreferences(LAUNCHER_PREFS, Context.MODE_PRIVATE)
            .getString(TmdbTrending.KEY_TMDB_KEY, "")
            .orEmpty()
            .trim()

    /** Returns cached posters, prioritizing ones already downloaded to disk for seamless offline playback. */
    suspend fun loadCachedUrls(context: Context): List<String> = withContext(Dispatchers.IO) {
        val dir = posterDir(context)
        val cached = readIndex(File(dir, currentIndexFile()))?.urls.orEmpty().take(MAX_POSTERS)
        if (cached.isEmpty()) return@withContext emptyList()
        val (onDisk, missing) = cached.partition { url ->
            val f = File(dir, fileNameFor(url))
            f.exists() && f.length() > 0L
        }
        onDisk + missing
    }

    /**
     * Refreshes the 100-poster index from TMDB when online, merging new posters
     * up to the 100-poster cap (never expiring old ones offline).
     */
    suspend fun syncPosterUrls(context: Context): List<String> = withContext(Dispatchers.IO) {
        val app = context.applicationContext
        val dir = posterDir(app)
        val indexFile = File(dir, currentIndexFile())
        val lang = AerialSettings.tmdbLanguage.tmdbTag
        val cached = readIndex(indexFile)
        if (cached != null && cached.lang == lang && cached.urls.isNotEmpty() &&
            com.acplus.tv.system.RefreshSlots.isFresh(cached.fetchedAt)
        ) {
            return@withContext cached.urls.take(MAX_POSTERS)
        }

        val fresh = if (AerialSettings.isChinaMode) {
            DoubanChinaSource.fetchPosterUrls()
        } else {
            val key = apiKey(app)
            if (key.isBlank()) {
                return@withContext cached?.urls.orEmpty().take(MAX_POSTERS)
            }
            fetchFromTmdb(key, lang)
        }
        if (fresh.isEmpty()) {
            return@withContext cached?.urls.orEmpty().take(MAX_POSTERS)
        }

        val merged = LinkedHashSet<String>(MAX_POSTERS)
        for (u in fresh) {
            if (merged.size >= MAX_POSTERS) break
            merged.add(u)
        }
        // Keep existing cached posters (same language) to fill up to 100 if TMDB returned fewer.
        if (cached != null && cached.lang == lang) {
            for (u in cached.urls) {
                if (merged.size >= MAX_POSTERS) break
                merged.add(u)
            }
        }
        val finalList = merged.toList()
        writeIndex(indexFile, lang, finalList)
        pruneDiskFiles(dir, finalList)
        finalList
    }

    /**
     * Quietly downloads any missing JPEGs in [urls] straight to disk without decoding
     * them into RAM, so all 100 posters remain available even when offline later.
     */
    suspend fun prefetchToDisk(context: Context, urls: List<String>) = withContext(Dispatchers.IO) {
        val dir = posterDir(context)
        for (url in urls.take(MAX_POSTERS)) {
            currentCoroutineContext().ensureActive()
            val file = File(dir, fileNameFor(url))
            if (file.exists() && file.length() > 0L) continue
            val bytes = downloadBytes(url) ?: continue
            runCatching {
                val tmp = File(dir, "${file.name}.${System.nanoTime()}.tmp")
                tmp.writeBytes(bytes)
                if (!tmp.renameTo(file)) tmp.delete()
            }
        }
    }

    /** Loads a single poster bitmap from disk (downloading to disk first if missing). */
    suspend fun loadBitmap(context: Context, url: String): ImageBitmap? = withContext(Dispatchers.IO) {
        val dir = posterDir(context)
        val file = File(dir, fileNameFor(url))

        if (!file.exists() || file.length() == 0L) {
            val bytes = downloadBytes(url) ?: return@withContext null
            runCatching {
                val tmp = File(dir, "${file.name}.${System.nanoTime()}.tmp")
                tmp.writeBytes(bytes)
                if (!tmp.renameTo(file)) tmp.delete()
            }
        }

        decodePoster(file)
    }

    private fun decodePoster(file: File): ImageBitmap? = runCatching {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(file.absolutePath, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null

        var sample = 1
        while (bounds.outWidth / (sample * 2) >= 360 && bounds.outHeight / (sample * 2) >= 540) {
            sample *= 2
        }
        val opts = BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = android.graphics.Bitmap.Config.RGB_565
        }
        BitmapFactory.decodeFile(file.absolutePath, opts)?.asImageBitmap()
    }.getOrNull()

    private fun fetchFromTmdb(key: String, lang: String): List<String> {
        val isV4 = TmdbUtil.isV4Key(key)
        val seen = LinkedHashSet<String>()
        for (base in endpoints(lang)) {
            if (seen.size >= MAX_POSTERS) break
            val url = if (isV4) base else "$base&api_key=${java.net.URLEncoder.encode(key, "UTF-8")}"
            val body = httpGet(url, bearerToken = if (isV4) key else null) ?: continue
            runCatching {
                val arr = JSONObject(body).optJSONArray("results") ?: return@runCatching
                for (i in 0 until arr.length()) {
                    if (seen.size >= MAX_POSTERS) break
                    val path = arr.optJSONObject(i)?.optString("poster_path").orEmpty()
                    if (path.startsWith("/") && path.length > 4) {
                        seen.add(POSTER_BASE + path)
                    }
                }
            }
        }
        Log.i(TAG, "fetched ${seen.size} posters from TMDB ($lang)")
        return seen.toList()
    }

    private fun httpGet(url: String, bearerToken: String? = null): String? = runCatching {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 8_000
            readTimeout = 10_000
            requestMethod = "GET"
            setRequestProperty("Accept", "application/json")
            if (bearerToken != null) setRequestProperty("Authorization", "Bearer $bearerToken")
        }
        try {
            if (conn.responseCode !in 200..299) return null
            conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
        } finally {
            conn.disconnect()
        }
    }.getOrNull()

    private fun downloadBytes(url: String): ByteArray? = runCatching {
        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 8_000
            readTimeout = 12_000
            requestMethod = "GET"
            if (url.contains("doubanio.com")) {
                setRequestProperty("Referer", DoubanChinaSource.DOUBAN_REFERER)
                setRequestProperty("User-Agent", "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36")
            }
        }
        try {
            if (conn.responseCode !in 200..299) return null
            conn.inputStream.use { it.readBytes() }
        } finally {
            conn.disconnect()
        }
    }.getOrNull()

    private fun pruneDiskFiles(dir: File, activeUrls: List<String>) {
        val keep = activeUrls.mapTo(HashSet()) { fileNameFor(it) }
        keep.add(INDEX_FILE)
        keep.add(DOUBAN_INDEX_FILE)
        dir.listFiles()?.forEach { f ->
            if (f.isFile && !f.name.endsWith(".tmp") && f.name !in keep) {
                f.delete()
            }
        }
    }

    private data class CachedIndex(val lang: String, val urls: List<String>, val fetchedAt: Long)

    private fun readIndex(file: File): CachedIndex? = runCatching {
        if (!file.exists()) return null
        val root = JSONObject(file.readText(Charsets.UTF_8))
        val lang = root.optString("lang", "")
        val fetchedAt = root.optLong("fetched_at", 0L)
        val arr = root.optJSONArray("urls") ?: return null
        val urls = ArrayList<String>(arr.length())
        for (i in 0 until arr.length()) {
            val u = arr.optString(i)
            if (u.isNotBlank()) urls.add(u)
        }
        CachedIndex(lang, urls, fetchedAt)
    }.getOrNull()

    private fun writeIndex(file: File, lang: String, urls: List<String>) {
        runCatching {
            val root = JSONObject().apply {
                put("lang", lang)
                put("fetched_at", System.currentTimeMillis())
                put("urls", JSONArray(urls))
            }
            val tmp = File(file.parentFile, "$INDEX_FILE.${System.nanoTime()}.tmp")
            tmp.writeText(root.toString(), Charsets.UTF_8)
            if (!tmp.renameTo(file)) tmp.delete()
        }.onFailure { Log.w(TAG, "poster index write failed", it) }
    }
}

package com.gathin.tvhome.apps

import android.content.Context
import android.content.SharedPreferences
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.edit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONObject

data class BiliVideo(
    val bvid: String,
    val aid: Long,
    val title: String,
    val up: String,
    val publishedAt: Long,
    val cover: String,
    val logo: String?,
)

object BilibiliSubs {
    val BILI_PKGS = setOf("com.xiaodianshi.tv.yst", "com.tutu.myblbl")
    private const val TAG = "BilibiliSubs"
    private const val RETRY_MS = 3 * 60 * 1000L
    private const val TTL_MS = 10 * 60_000L
    private const val MAX_ITEMS = 30
    private const val POPULAR_URL = "https://api.bilibili.com/x/web-interface/popular?ps=30"
    private const val MAX_PAGES = 5
    private const val LAUNCHER_PREFS = "launcher_settings"
    private const val KEY_CARDS = "bili_cards"
    private const val KEY_CARDS_AT = "bili_cards_at"

    var version by mutableIntStateOf(0)
        private set

    private lateinit var app: Context
    private lateinit var prefs: SharedPreferences
    private var started = false
    private var lastAttempt = 0L
    private var failed = false
    private val lock = Any()
    private val fetchMutex = Mutex()
    private val ioScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
    private var videos: List<BiliVideo> = emptyList()

    fun init(context: Context) {
        if (started) return
        started = true
        app = context.applicationContext
        prefs = app.getSharedPreferences(LAUNCHER_PREFS, Context.MODE_PRIVATE)
        val cached = readVideos()
        if (cached.isNotEmpty()) {
            synchronized(lock) { videos = cached }
        }
    }

    private fun saveVideos(list: List<BiliVideo>) {
        if (!::prefs.isInitialized) return
        val arr = JSONArray()
        for (video in list) {
            arr.put(JSONObject().apply {
                put("bvid", video.bvid)
                put("aid", video.aid)
                put("title", video.title)
                put("up", video.up)
                put("published", video.publishedAt)
                put("cover", video.cover)
                put("logo", video.logo ?: "")
            })
        }
        prefs.edit {
            putString(KEY_CARDS, arr.toString())
            putLong(KEY_CARDS_AT, System.currentTimeMillis())
        }
    }

    private fun fetchedAt(): Long =
        if (::prefs.isInitialized) prefs.getLong(KEY_CARDS_AT, 0L) else 0L

    private fun readVideos(): List<BiliVideo> {
        if (!::prefs.isInitialized) return emptyList()
        val arr = runCatching { JSONArray(prefs.getString(KEY_CARDS, "") ?: "") }.getOrNull() ?: return emptyList()
        val out = ArrayList<BiliVideo>()
        for (i in 0 until arr.length()) {
            if (out.size >= MAX_ITEMS) break
            val obj = arr.optJSONObject(i) ?: continue
            val bvid = obj.optString("bvid", "")
            if (bvid.isBlank()) continue
            out += BiliVideo(bvid, obj.optLong("aid", 0L), obj.optString("title", ""), obj.optString("up", ""), obj.optLong("published", 0L), obj.optString("cover", ""), obj.optString("logo", "").ifBlank { null })
        }
        return out
    }

    fun isBilibili(pkg: String): Boolean = pkg in BILI_PKGS

    private fun isAnyInstalled(): Boolean {
        if (!::app.isInitialized) return false
        val pm = app.packageManager
        return BILI_PKGS.any { pkg -> runCatching { pm.getPackageInfo(pkg, 0) }.isSuccess }
    }

    fun changed() {
        version++
    }

    fun cards(pkg: String): List<ShelfCard> {
        if (!started || !isBilibili(pkg)) return emptyList()
        val list = synchronized(lock) { videos }
        return list.map { v ->
            ShelfCard(
                pkg = pkg,
                title = v.title,
                imageUri = v.cover,
                backdropUri = v.cover,
                intentUri = "https://www.bilibili.com/video/${v.bvid}",
                source = ShelfSource.BILIBILI_POPULAR,
                logoUri = v.logo,
            )
        }
    }

    fun refreshAsync(pkg: String) {
        ioScope.launch { refresh(pkg) }
    }

    suspend fun refresh(pkg: String) {
        if (!started || !isBilibili(pkg)) return
        if (!isAnyInstalled()) return
        val now = System.currentTimeMillis()
        val cached = synchronized(lock) { videos }
        if (cached.isNotEmpty() && now - fetchedAt() < TTL_MS) return
        if (failed && now - lastAttempt < RETRY_MS) return
        fetchMutex.withLock {
            val at = System.currentTimeMillis()
            if (failed && at - lastAttempt < RETRY_MS) return
            // Re-check the TTL inside the lock: another trigger may have
            // just refreshed while this one was waiting for the mutex.
            val fresh = synchronized(lock) { videos }
            if (fresh.isNotEmpty() && at - fetchedAt() < TTL_MS) return
            fetch()
        }
    }

    suspend fun refreshAll() {
        if (!started) return
        refresh(BILI_PKGS.first())
    }

    private suspend fun fetch() {
        lastAttempt = System.currentTimeMillis()
        val fetched = try {
            fetchPopular()
        } catch (e: CancellationException) {
            throw e
        } catch (t: Throwable) {
            failed = true
            Log.w(TAG, "bilibili popular fetch failed", t)
            return
        }
        if (fetched.isEmpty()) {
            failed = true
            return
        }
        failed = false
        synchronized(lock) { videos = fetched }
        saveVideos(fetched)
        changed()
    }

    private suspend fun fetchPopular(): List<BiliVideo> {
        val out = ArrayList<BiliVideo>()
        val seen = HashSet<Long>()
        var page = 1
        while (out.size < MAX_ITEMS && page <= MAX_PAGES) {
            currentCoroutineContext().ensureActive()
            val conn = HttpUtil.openGet("$POPULAR_URL&pn=$page")
            try {
                val code = conn.responseCode
                if (code !in 200..299) {
                    Log.w(TAG, "Bilibili popular HTTP $code")
                    break
                }
                val body = conn.inputStream.use { HttpUtil.readCapped(it, 1024 * 1024).decodeToString() }
                currentCoroutineContext().ensureActive()
                val list = parsePopular(body)
                for (video in list) {
                    if (seen.add(video.aid)) {
                        out += video
                        if (out.size >= MAX_ITEMS) break
                    }
                }
            } finally {
                conn.disconnect()
            }
            page++
        }
        return out.take(MAX_ITEMS)
    }

    private fun parsePopular(body: String): List<BiliVideo> {
        val root = runCatching { JSONObject(body) }.getOrNull() ?: return emptyList()
        if (root.optInt("code", -1) != 0) return emptyList()
        val list = root.optJSONObject("data")?.optJSONArray("list") ?: return emptyList()
        val out = ArrayList<BiliVideo>()
        for (i in 0 until list.length()) {
            val obj = list.optJSONObject(i) ?: continue
            val bvid = obj.optString("bvid", "")
            val title = obj.optString("title", "")
            if (bvid.isBlank() || title.isBlank()) continue
            val pic = obj.optString("pic", "").let {
                if (it.startsWith("http://")) "https://" + it.substring(7) else it
            }
            if (pic.isBlank()) continue
            val owner = obj.optJSONObject("owner")
            val face = owner?.optString("face", "")?.ifBlank { null }
            out += BiliVideo(
                bvid,
                obj.optLong("aid", 0L),
                title,
                owner?.optString("name", "") ?: "",
                obj.optLong("pubdate", 0L) * 1000L,
                pic,
                face,
            )
        }
        return out
    }


}

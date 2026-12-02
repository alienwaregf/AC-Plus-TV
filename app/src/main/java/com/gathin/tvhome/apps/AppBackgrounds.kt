package com.gathin.tvhome.apps

import android.content.Context
import android.content.SharedPreferences
import android.graphics.Bitmap
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import com.gathin.tvhome.wallpaper.Images
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

object AppBackgrounds {
    private const val MAX_W = 3840
    private const val MAX_H = 2160
    private const val MAX_BYTES = 16L * 1024 * 1024

    var version by mutableIntStateOf(0); private set

    private lateinit var dir: File

    private lateinit var prefs: SharedPreferences

    fun init(context: Context) {
        if (::dir.isInitialized) return
        dir = File(context.filesDir, "app-backgrounds").apply { mkdirs() }
        prefs = context.getSharedPreferences("launcher_settings", Context.MODE_PRIVATE)
    }

    private fun fileFor(pkg: String) = File(dir, "$pkg.jpg")

    fun url(pkg: String): String = if (::prefs.isInitialized) prefs.getString("app_bg_url_$pkg", "") ?: "" else ""

    fun has(pkg: String): Boolean = ::dir.isInitialized && fileFor(pkg).exists()

    fun stamp(pkg: String): Long = if (::dir.isInitialized) fileFor(pkg).lastModified() else 0L

    private fun load(pkg: String, w: Int, h: Int): Bitmap? = if (has(pkg)) Images.decodeCover(fileFor(pkg), w, h) else null

    private data class Cached(val stamp: Long, val bitmap: Bitmap, val frosted: Bitmap)

    private val cache = LinkedHashMap<String, Cached>(16, 0.75f, true)

    private const val CACHE_MAX = 4

    fun loadCached(pkg: String, w: Int, h: Int): Pair<Bitmap, Bitmap>? {
        val stamp = stamp(pkg)
        synchronized(cache) {
            val hit = cache[pkg]
            if (hit != null && hit.stamp == stamp) return hit.bitmap to hit.frosted
        }
        val bmp = load(pkg, w, h) ?: return null
        val frosted = Images.frost(bmp)
        val fresh = stamp(pkg)
        synchronized(cache) {
            val hit = cache[pkg]
            if (hit != null && hit.stamp == fresh) {
                bmp.recycle()
                frosted.recycle()
                return hit.bitmap to hit.frosted
            }
            if (fresh != stamp) {
                bmp.recycle()
                frosted.recycle()
                return null
            }
            cache[pkg] = Cached(stamp, bmp, frosted)
            while (cache.size > CACHE_MAX) {
                recycleCached(cache.remove(cache.entries.first().key))
            }
            return bmp to frosted
        }
    }

    fun peekCached(pkg: String): Pair<Bitmap, Bitmap>? {
        synchronized(cache) {
            val hit = cache[pkg] ?: return null
            if (hit.stamp != stamp(pkg)) return null
            return hit.bitmap to hit.frosted
        }
    }

    fun dropCached(pkg: String) {
        synchronized(cache) {
            recycleCached(cache.remove(pkg))
        }
    }

    private fun recycleCached(cached: Cached?) {
        if (cached == null) return
        cached.bitmap.recycle()
        cached.frosted.recycle()
    }

    fun setUrl(context: Context, pkg: String, url: String): Boolean {
        if (!::dir.isInitialized) return false
        if (url.isBlank()) {
            clear(pkg)
            return true
        }
        val u = runCatching { URL(url) }.getOrNull() ?: return false
        if (u.protocol != "http" && u.protocol != "https") return false
        // User-entered http address: try https first, fall back to the address as entered.
        val candidates = if (u.protocol == "http") listOf("https://" + url.substring(7), url) else listOf(url)
        var tmp: File? = null
        return try {
            val tmpFile = File.createTempFile("appbg", ".bin", context.cacheDir)
            tmp = tmpFile
            var downloaded = false
            for (candidate in candidates) {
                val ok = runCatching {
                    val c = URL(candidate).openConnection() as HttpURLConnection
                    c.connectTimeout = 10_000
                    c.readTimeout = 30_000
                    try {
                        if (c.responseCode !in 200..299) return@runCatching false
                        tmpFile.outputStream().use { out ->
                            val buf = ByteArray(8192)
                            var total = 0L
                            while (true) {
                                val n = c.inputStream.read(buf)
                                if (n < 0) break
                                total += n
                                if (total > MAX_BYTES) return@runCatching false
                                out.write(buf, 0, n)
                            }
                        }
                        true
                    } finally {
                        c.disconnect()
                    }
                }.getOrDefault(false)
                if (ok) {
                    downloaded = true
                    break
                }
            }
            if (!downloaded) return false
            val bmp = Images.decodeCover(tmpFile, MAX_W, MAX_H) ?: return false
            try {
                val outTmp = File.createTempFile("appbg-out", ".jpg", dir)
                try {
                    outTmp.outputStream().use { bmp.compress(Bitmap.CompressFormat.JPEG, 90, it) }
                    if (!outTmp.renameTo(fileFor(pkg))) return false
                } finally {
                    outTmp.delete()
                }
            } finally {
                bmp.recycle()
            }
            prefs.edit().putString("app_bg_url_$pkg", url).apply()
            dropCached(pkg)
            true
        } catch (_: Exception) {
            false
        } finally {
            tmp?.delete()
        }
    }

    fun clear(pkg: String) {
        if (!::dir.isInitialized) return
        fileFor(pkg).delete()
        dropCached(pkg)
        if (::prefs.isInitialized) prefs.edit().remove("app_bg_url_$pkg").apply()
    }

    fun changed() {
        version++
    }
}

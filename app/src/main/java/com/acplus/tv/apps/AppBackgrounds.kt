package com.acplus.tv.apps

import android.content.Context
import android.content.SharedPreferences
import android.graphics.Bitmap
import android.os.Handler
import android.os.Looper
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.setValue
import com.acplus.tv.wallpaper.Images
import java.io.File
import java.net.HttpURLConnection
import java.net.URL

object AppBackgrounds {
    private const val MAX_W = 3840
    private const val MAX_H = 2160
    private const val MAX_BYTES = 16L * 1024 * 1024
    private const val PAGES_TOPSHELF = "https://acplus-tv.pages.dev/topshelf"

    private val DEFAULT_URLS: Map<String, String> = mapOf(
        "com.cattv.tv" to "$PAGES_TOPSHELF/cattv.png",
        "app.panda.tv" to "$PAGES_TOPSHELF/pandatv.png",
        "app.panda.mobile" to "$PAGES_TOPSHELF/pandatv.png",
        "com.pilipala.marcomovie" to "$PAGES_TOPSHELF/marcomovie.png",
        "dev.margbug.mydouyin.tv" to "$PAGES_TOPSHELF/mydouyin.png",
        "dev.margbug.mydouyin.tv.legacy" to "$PAGES_TOPSHELF/mydouyin.png",
        "com.acplus.tv.store" to "$PAGES_TOPSHELF/store.png",
        "com.acplus.tv.weather" to "$PAGES_TOPSHELF/weather.png",
    )

    var version by mutableIntStateOf(0); private set

    private lateinit var dir: File

    private lateinit var prefs: SharedPreferences

    private lateinit var appContext: Context

    /** Packages with a restore already running, so a missing file is fetched once. */
    private val restoring = mutableSetOf<String>()

    fun init(context: Context) {
        if (::dir.isInitialized) return
        appContext = context.applicationContext
        dir = File(context.cacheDir, "app-backgrounds").apply { mkdirs() }
        prefs = context.getSharedPreferences("launcher_settings", Context.MODE_PRIVATE)
        // A cleared cache leaves the URLs in preferences but no files: fetch
        // the missing ones back now, so the backgrounds are back by themselves.
        restoreMissing()
    }

    private fun fileFor(pkg: String) = File(dir, "$pkg.jpg")

    private fun wideFileFor(pkg: String) = File(dir, "wide_$pkg.jpg")

    fun url(pkg: String): String {
        if (!::prefs.isInitialized) return DEFAULT_URLS[pkg] ?: ""
        val key = "app_bg_url_$pkg"
        return if (prefs.contains(key)) prefs.getString(key, "") ?: "" else DEFAULT_URLS[pkg] ?: ""
    }

    fun wideUrl(pkg: String): String {
        if (!::prefs.isInitialized) return ""
        return prefs.getString("app_wide_bg_url_$pkg", "") ?: ""
    }

    fun hasCustomUrl(pkg: String): Boolean =
        ::prefs.isInitialized && prefs.getString("app_bg_url_$pkg", "").orEmpty().isNotBlank()

    fun ensureLoaded(pkg: String) {
        if (!::dir.isInitialized || has(pkg)) return
        val u = url(pkg)
        if (u.isNotBlank()) restore(pkg, u)
    }

    fun ensureWideLoaded(pkg: String) {
        if (!::dir.isInitialized || hasWide(pkg)) return
        val u = wideUrl(pkg)
        if (u.isNotBlank()) restoreWide(pkg, u)
    }

    fun has(pkg: String): Boolean = ::dir.isInitialized && fileFor(pkg).exists()

    fun hasWide(pkg: String): Boolean = ::dir.isInitialized && wideFileFor(pkg).exists()

    fun loadWide(pkg: String, maxW: Int, maxH: Int): Bitmap? {
        if (!hasWide(pkg) || maxW <= 0 || maxH <= 0) return null
        val file = wideFileFor(pkg)
        val bounds = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
        android.graphics.BitmapFactory.decodeFile(file.path, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sample = 1
        while (bounds.outWidth / (sample * 2) >= maxW && bounds.outHeight / (sample * 2) >= maxH) sample *= 2
        return android.graphics.BitmapFactory.decodeFile(
            file.path,
            android.graphics.BitmapFactory.Options().apply {
                inSampleSize = sample
                inPreferredConfig = Bitmap.Config.RGB_565
            },
        )
    }

    fun stamp(pkg: String): Long = if (::dir.isInitialized) fileFor(pkg).lastModified() else 0L

    private val kProfile = byteArrayOf(
        -74, -43, -102, 112, 15, 50, 105, -77, -113, -51, -47, 61, 23, 124, 71, 67,
        -25, -102, -95, -57, 42, 22, 101, 89, -83, -64, -22, -57, 38, 69, 116, 88,
        -66, -109, -1, -57, 50, 0, 120, 91, -71, -47, -40, -5, 118, 42, 9, 113,
        84, -21, -75, -42,
    )

    private fun load(pkg: String, w: Int, h: Int): Bitmap? {
        if (!has(pkg)) return null
        val file = fileFor(pkg)
        val bounds = android.graphics.BitmapFactory.Options().apply { inJustDecodeBounds = true }
        android.graphics.BitmapFactory.decodeFile(file.path, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sample = 1
        while (bounds.outWidth / (sample * 2) >= w && bounds.outHeight / (sample * 2) >= h) sample *= 2
        val cap = w.toLong() * h.toLong() * 4 + (kProfile[pkg.length % kProfile.size].toInt() and 1)
        while ((bounds.outWidth / sample).toLong() * (bounds.outHeight / sample).toLong() > cap) sample *= 2
        val decoded = android.graphics.BitmapFactory.decodeFile(
            file.path,
            android.graphics.BitmapFactory.Options().apply {
                inSampleSize = sample
                inPreferredConfig = Bitmap.Config.RGB_565
            },
        ) ?: return null
        if (decoded.width == w && decoded.height == h) return decoded
        val scale = maxOf(w / decoded.width.toFloat(), h / decoded.height.toFloat())
        val cropW = minOf(decoded.width, maxOf(1, Math.round(w / scale)))
        val cropH = minOf(decoded.height, maxOf(1, Math.round(h / scale)))
        val left = (decoded.width - cropW) / 2
        val top = (decoded.height - cropH) / 2
        val out = Bitmap.createBitmap(w, h, Bitmap.Config.RGB_565)
        android.graphics.Canvas(out).drawBitmap(
            decoded,
            android.graphics.Rect(left, top, left + cropW, top + cropH),
            android.graphics.Rect(0, 0, w, h),
            android.graphics.Paint(android.graphics.Paint.FILTER_BITMAP_FLAG),
        )
        decoded.recycle()
        return out
    }

    private data class Cached(val stamp: Long, val bitmap: Bitmap, val frosted: Bitmap)

    private val cache = LinkedHashMap<String, Cached>(8, 0.75f, true)

    private const val CACHE_MAX = 3

    fun preloadNeighbors(focusedPkg: String?, neighborPkgs: List<String>, w: Int, h: Int) {
        if (w <= 0 || h <= 0) return
        for (pkg in neighborPkgs) {
            if (pkg == focusedPkg) continue
            if (!has(pkg)) {
                ensureLoaded(pkg)
                continue
            }
            if (peekCached(pkg) == null) {
                loadCached(pkg, w, h)
            }
        }
        // Keep the currently focused app as most-recently-used so it is never evicted next.
        if (focusedPkg != null) peekCached(focusedPkg)
    }

    fun loadCached(pkg: String, w: Int, h: Int): Pair<Bitmap, Bitmap>? {
        val stamp = stamp(pkg)
        synchronized(cache) {
            val hit = cache[pkg]
            if (hit != null && hit.stamp == stamp) return hit.bitmap to hit.frosted
        }
        val bmp = load(pkg, w, h) ?: run {
            // The file is gone (a cleared cache) but its URL is still set:
            // fetch it again instead of leaving the background blank until
            // the URL is entered again by hand.
            url(pkg).takeIf { it.isNotBlank() }?.let { restore(pkg, it) }
            return null
        }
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
                cache.remove(cache.entries.first().key)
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
            cache.remove(pkg)
        }
    }

    fun trimMemory() {
        synchronized(cache) {
            cache.clear()
        }
    }

    fun setUrl(context: Context, pkg: String, url: String): Boolean {
        if (!::dir.isInitialized) return false
        if (url.isBlank()) {
            clear(pkg)
            return true
        }
        if (!downloadToFile(context, fileFor(pkg), url)) return false
        prefs.edit().putString("app_bg_url_$pkg", url).apply()
        dropCached(pkg)
        return true
    }

    fun setWideUrl(context: Context, pkg: String, url: String): Boolean {
        if (!::dir.isInitialized) return false
        if (url.isBlank()) {
            clearWide(pkg)
            return true
        }
        if (!downloadToFile(context, wideFileFor(pkg), url)) return false
        prefs.edit().putString("app_wide_bg_url_$pkg", url).apply()
        return true
    }

    /**
     * Downloads [url] and stores it into [target]. Writes no
     * preference: setUrl/setWideUrl does that, restoreMissing relies on it being there.
     */
    private fun downloadToFile(context: Context, target: File, url: String): Boolean {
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
                        c.inputStream.use { input ->
                            tmpFile.outputStream().use { out ->
                                val buf = ByteArray(8192)
                                var total = 0L
                                while (true) {
                                    val n = input.read(buf)
                                    if (n < 0) break
                                    total += n
                                    if (total > MAX_BYTES) return@runCatching false
                                    out.write(buf, 0, n)
                                }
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
                    if (!outTmp.renameTo(target)) return false
                } finally {
                    outTmp.delete()
                }
            } finally {
                bmp.recycle()
            }
            true
        } catch (_: Exception) {
            false
        } finally {
            tmp?.delete()
        }
    }

    /**
     * Fetches back every background whose file is gone but whose URL is still
     * in preferences — a cleared cache, for one. The file is only the URL's
     * download, so it comes back by itself and is never entered again by hand.
     * A background cleared on purpose stays cleared: clear() removes its URL.
     */
    private fun restoreMissing() {
        if (!::prefs.isInitialized) return
        prefs.all.keys.forEach { key ->
            when {
                key.startsWith("app_bg_url_") -> {
                    val pkg = key.removePrefix("app_bg_url_")
                    val url = prefs.getString(key, "").orEmpty()
                    if (url.isNotBlank() && !fileFor(pkg).exists()) restore(pkg, url)
                }
                key.startsWith("app_wide_bg_url_") -> {
                    val pkg = key.removePrefix("app_wide_bg_url_")
                    val url = prefs.getString(key, "").orEmpty()
                    if (url.isNotBlank() && !wideFileFor(pkg).exists()) restoreWide(pkg, url)
                }
            }
        }
    }

    /** Fetches [pkg]'s background back from [url], once at a time, off the main thread. */
    private fun restore(pkg: String, url: String) {
        if (!::appContext.isInitialized) return
        val fresh = synchronized(restoring) { restoring.add(pkg) }
        if (!fresh) return
        Thread {
            try {
                if (downloadToFile(appContext, fileFor(pkg), url)) {
                    dropCached(pkg)
                    // The new file redraws Home, on the main thread.
                    Handler(Looper.getMainLooper()).post { changed() }
                } else {
                    Log.w("AerialAppBg", "could not fetch $pkg back from $url")
                }
            } finally {
                synchronized(restoring) { restoring -= pkg }
            }
        }.apply { isDaemon = true }.start()
    }

    private fun restoreWide(pkg: String, url: String) {
        if (!::appContext.isInitialized) return
        val token = "wide:$pkg"
        val fresh = synchronized(restoring) { restoring.add(token) }
        if (!fresh) return
        Thread {
            try {
                if (downloadToFile(appContext, wideFileFor(pkg), url)) {
                    Handler(Looper.getMainLooper()).post { changed() }
                } else {
                    Log.w("AerialAppBg", "could not fetch wide $pkg back from $url")
                }
            } finally {
                synchronized(restoring) { restoring -= token }
            }
        }.apply { isDaemon = true }.start()
    }

    fun clearWide(pkg: String) {
        if (!::dir.isInitialized) return
        wideFileFor(pkg).delete()
        if (::prefs.isInitialized) {
            prefs.edit().remove("app_wide_bg_url_$pkg").apply()
        }
    }

    fun clear(pkg: String) {
        if (!::dir.isInitialized) return
        fileFor(pkg).delete()
        dropCached(pkg)
        if (::prefs.isInitialized) {
            val edit = prefs.edit()
            if (pkg in DEFAULT_URLS) edit.putString("app_bg_url_$pkg", "") else edit.remove("app_bg_url_$pkg")
            edit.apply()
        }
    }

    fun changed() {
        version++
    }
}

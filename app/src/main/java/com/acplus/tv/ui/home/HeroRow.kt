package com.acplus.tv.ui.home

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.BlurMaskFilter
import android.graphics.Canvas
import android.graphics.Paint
import android.graphics.Rect
import android.util.LruCache
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.foundation.focusable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.focus.FocusRequester
import androidx.compose.ui.focus.focusRequester
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.key.KeyEventType
import androidx.compose.ui.input.key.onKeyEvent
import androidx.compose.ui.input.key.type
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.acplus.tv.tmdb.TrendingImages
import com.acplus.tv.system.Sounds
import com.acplus.tv.tmdb.TmdbItem
import com.acplus.tv.ui.components.isSelect
import com.acplus.tv.ui.theme.LocalReducedMotion
import com.acplus.tv.ui.theme.Motion
import com.acplus.tv.wallpaper.Images
import kotlin.math.roundToInt
import kotlinx.coroutines.delay

internal object HeroPosters {
    // 14 MB holds ~3 full-screen 1080p RGB_565 stills + frosts in RAM; the rest
    // load in ~20ms from disk-baked finished stills (trending_baked/).
    private const val MAX_BYTES = 14 * 1024 * 1024

    data class Entry(val still: Bitmap, val frost: Bitmap)

    private val cache = object : LruCache<String, Entry>(MAX_BYTES) {
        override fun sizeOf(key: String, value: Entry): Int = value.still.byteCount + value.frost.byteCount
    }
    private val inFlight = java.util.concurrent.ConcurrentHashMap<String, Any>()

    fun peek(url: String, w: Int, h: Int): Bitmap? = synchronized(cache) { cache.get("${w}x${h}:$url")?.still }

    fun peekEntry(url: String, w: Int, h: Int): Entry? = synchronized(cache) { cache.get("${w}x${h}:$url") }

    fun trimMemory() {
        synchronized(cache) { cache.evictAll() }
    }

    private fun diskStem(key: String): String {
        val md = java.security.MessageDigest.getInstance("SHA-1")
        return md.digest(key.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
    }

    private fun readBaked(key: String, w: Int, h: Int): Entry? {
        val dir = TrendingImages.bakedDir() ?: return null
        val stem = diskStem(key)
        val stillFile = java.io.File(dir, "$stem.jpg")
        val frostFile = java.io.File(dir, "$stem.frost.png")
        if (!stillFile.exists() || !frostFile.exists()) return null
        val still = BitmapFactory.decodeFile(
            stillFile.path,
            BitmapFactory.Options().apply { inPreferredConfig = Bitmap.Config.RGB_565 },
        ) ?: return null
        if (still.width != w || still.height != h) {
            still.recycle()
            return null
        }
        val frost = BitmapFactory.decodeFile(frostFile.path) ?: run {
            still.recycle()
            return null
        }
        return Entry(still, frost)
    }

    private fun writeBaked(key: String, still: Bitmap, frost: Bitmap) {
        val dir = TrendingImages.bakedDir() ?: return
        runCatching {
            dir.mkdirs()
            val stem = diskStem(key)
            val stillTmp = java.io.File(dir, "$stem.jpg.tmp")
            val frostTmp = java.io.File(dir, "$stem.frost.png.tmp")
            stillTmp.outputStream().use { still.compress(Bitmap.CompressFormat.JPEG, 92, it) }
            frostTmp.outputStream().use { frost.compress(Bitmap.CompressFormat.PNG, 100, it) }
            val stillFile = java.io.File(dir, "$stem.jpg")
            val frostFile = java.io.File(dir, "$stem.frost.png")
            if (!stillTmp.renameTo(stillFile)) stillTmp.delete()
            if (!frostTmp.renameTo(frostFile)) frostTmp.delete()
        }
    }

    fun bakeToDiskIfMissing(url: String, w: Int, h: Int) {
        val dir = TrendingImages.bakedDir() ?: return
        val key = "${w}x${h}:$url"
        val stem = diskStem(key)
        if (java.io.File(dir, "$stem.jpg").exists() && java.io.File(dir, "$stem.frost.png").exists()) return
        val lockObj = inFlight.computeIfAbsent(key) { Any() }
        synchronized(lockObj) {
            if (java.io.File(dir, "$stem.jpg").exists() && java.io.File(dir, "$stem.frost.png").exists()) return
            try {
                val still = downloadCover(url, w, h) ?: return
                val frost = Images.frost(still)
                writeBaked(key, still, frost)
                still.recycle()
                frost.recycle()
            } finally {
                inFlight.remove(key, lockObj)
            }
        }
    }

    fun pruneDisk(keepUrls: Set<String>, w: Int, h: Int) {
        val dir = TrendingImages.bakedDir() ?: return
        if (!dir.exists()) return
        val keepStems = keepUrls.mapTo(HashSet()) { diskStem("${w}x${h}:$it") }
        runCatching {
            dir.listFiles()?.forEach { f ->
                if (!f.isFile) return@forEach
                val stem = f.name.substringBefore('.')
                if (stem !in keepStems) f.delete()
            }
        }
    }

    fun load(url: String, w: Int, h: Int): Bitmap? {
        val key = "${w}x${h}:$url"
        synchronized(cache) { cache.get(key)?.let { return it.still } }
        val lockObj = inFlight.computeIfAbsent(key) { Any() }
        synchronized(lockObj) {
            synchronized(cache) { cache.get(key)?.let { return it.still } }
            try {
                val entry = readBaked(key, w, h) ?: run {
                    val still = downloadCover(url, w, h) ?: return null
                    val frost = Images.frost(still)
                    writeBaked(key, still, frost)
                    Entry(still, frost)
                }
                synchronized(cache) {
                    cache.get(key)?.let { entry.still.recycle(); entry.frost.recycle(); return it.still }
                    cache.put(key, entry)
                }
                return entry.still
            } finally {
                inFlight.remove(key, lockObj)
            }
        }
    }

    private fun downloadCover(url: String, w: Int, h: Int): Bitmap? {
        val bytes = TrendingImages.bytesFor(url) ?: return null
        return decodeCover(bytes, w, h)
    }

    private fun decodeCover(bytes: ByteArray, w: Int, h: Int): Bitmap? {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        var sample = 1
        while (true) {
            val doubled = sample * 2
            if (bounds.outWidth / doubled < w || bounds.outHeight / doubled < h) break
            sample = doubled
        }
        while ((bounds.outWidth / sample).toLong() * (bounds.outHeight / sample).toLong() > w.toLong() * h.toLong() * 4) {
            sample *= 2
        }
        val decoded = BitmapFactory.decodeByteArray(
            bytes, 0, bytes.size,
            BitmapFactory.Options().apply {
                inSampleSize = sample
                inPreferredConfig = Bitmap.Config.RGB_565
            },
        ) ?: return null
        val scale = maxOf(w / decoded.width.toFloat(), h / decoded.height.toFloat())
        val cropW = minOf(decoded.width, maxOf(1, (w / scale).roundToInt()))
        val cropH = minOf(decoded.height, maxOf(1, (h / scale).roundToInt()))
        val left = (decoded.width - cropW) / 2
        val top = (decoded.height - cropH) / 2
        val out = Bitmap.createBitmap(w, h, Bitmap.Config.RGB_565)
        Canvas(out).drawBitmap(
            decoded,
            Rect(left, top, left + cropW, top + cropH),
            Rect(0, 0, w, h),
            Paint(Paint.FILTER_BITMAP_FLAG),
        )
        if (out !== decoded) decoded.recycle()
        return out
    }
}

private fun downloadBitmap(url: String, maxWidthPx: Int = Int.MAX_VALUE): Bitmap? {
    val bytes = TrendingImages.bytesFor(url) ?: return null
    var sample = 1
    if (maxWidthPx < Int.MAX_VALUE) {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
        if (bounds.outWidth <= 0 || bounds.outHeight <= 0) return null
        while (bounds.outWidth / sample > maxWidthPx || bounds.outHeight / sample > maxWidthPx) sample *= 2
    }
    return BitmapFactory.decodeByteArray(
        bytes, 0, bytes.size,
        BitmapFactory.Options().apply {
            inSampleSize = sample
            inPreferredConfig = Bitmap.Config.ARGB_8888
        },
    )
}

internal object TitleLogos {
    private const val MAX_BYTES = 6 * 1024 * 1024
    private const val MAX_W = 1000
    private const val MAX_H = 420

    private val cache = object : LruCache<String, Bitmap>(MAX_BYTES) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount
    }
    private val inFlight = java.util.concurrent.ConcurrentHashMap<String, Any>()

    fun peek(url: String): Bitmap? = synchronized(cache) { cache.get(url) }

    private fun logosDir(): java.io.File? =
        TrendingImages.bakedDir()?.let { java.io.File(it, "logos") }

    private fun diskStem(url: String): String {
        val md = java.security.MessageDigest.getInstance("SHA-1")
        return md.digest(url.toByteArray(Charsets.UTF_8)).joinToString("") { "%02x".format(it) }
    }

    private fun readBaked(url: String): Bitmap? {
        val dir = logosDir() ?: return null
        val file = java.io.File(dir, "${diskStem(url)}.png")
        if (!file.exists()) return null
        return BitmapFactory.decodeFile(
            file.path,
            BitmapFactory.Options().apply { inPreferredConfig = Bitmap.Config.ARGB_8888 },
        )
    }

    private fun writeBaked(url: String, bmp: Bitmap) {
        val dir = logosDir() ?: return
        val stem = diskStem(url)
        val tmp = java.io.File(dir, "$stem.png.${System.nanoTime()}.tmp")
        runCatching {
            dir.mkdirs()
            tmp.outputStream().use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
            val dst = java.io.File(dir, "$stem.png")
            if (!tmp.renameTo(dst)) tmp.delete()
        }.onFailure { tmp.delete() }
    }

    fun bakeToDiskIfMissing(url: String) {
        val dir = logosDir() ?: return
        val dst = java.io.File(dir, "${diskStem(url)}.png")
        if (dst.exists()) return
        val lockObj = inFlight.computeIfAbsent(url) { Any() }
        synchronized(lockObj) {
            if (dst.exists()) return
            try {
                val decoded = downloadBitmap(url) ?: return
                val raw = smoothDownscale(decoded, MAX_W, MAX_H)
                val bmp = addDropShadow(raw, radiusFraction = 0.045f, minRadius = 6f, maxRadius = 28f, alpha = 205)
                writeBaked(url, bmp)
                bmp.recycle()
            } finally {
                inFlight.remove(url, lockObj)
            }
        }
    }

    fun pruneDisk(keepUrls: Set<String>) {
        val dir = logosDir() ?: return
        if (!dir.exists()) return
        val keepStems = keepUrls.mapTo(HashSet()) { diskStem(it) }
        runCatching {
            dir.listFiles()?.forEach { f ->
                if (!f.isFile || f.name.endsWith(".tmp")) return@forEach
                val stem = f.name.substringBefore('.')
                if (stem !in keepStems) f.delete()
            }
        }
    }

    fun load(url: String): Bitmap? {
        synchronized(cache) { cache.get(url)?.let { return it } }
        val lockObj = inFlight.computeIfAbsent(url) { Any() }
        synchronized(lockObj) {
            synchronized(cache) { cache.get(url)?.let { return it } }
            try {
                val bmp = readBaked(url) ?: run {
                    val decoded = downloadBitmap(url) ?: return null
                    val raw = smoothDownscale(decoded, MAX_W, MAX_H)
                    val finished = addDropShadow(raw, radiusFraction = 0.045f, minRadius = 6f, maxRadius = 28f, alpha = 205)
                    writeBaked(url, finished)
                    finished
                }
                synchronized(cache) {
                    cache.get(url)?.let { bmp.recycle(); return it }
                    cache.put(url, bmp)
                }
                return bmp
            } finally {
                inFlight.remove(url, lockObj)
            }
        }
    }

    fun trimMemory() {
        synchronized(cache) { cache.evictAll() }
    }
}

/**
 * Progressive mipmap-style downscale: halves iteratively whenever >2x larger than
 * the target box, then performs the final filtered scale, preventing bilinear aliasing
 * on thin-stroke logos while keeping huge TMDB original PNGs comfortably under 6 MB.
 */
private fun smoothDownscale(src: Bitmap, maxW: Int, maxH: Int): Bitmap {
    if (src.width <= maxW && src.height <= maxH) return src
    val scale = minOf(maxW.toFloat() / src.width, maxH.toFloat() / src.height)
    val targetW = (src.width * scale).roundToInt().coerceAtLeast(1)
    val targetH = (src.height * scale).roundToInt().coerceAtLeast(1)
    val paint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG)
    var cur = src
    while (cur.width / 2 >= targetW && cur.height / 2 >= targetH) {
        val nextW = (cur.width / 2).coerceAtLeast(targetW)
        val nextH = (cur.height / 2).coerceAtLeast(targetH)
        val next = Bitmap.createBitmap(nextW, nextH, Bitmap.Config.ARGB_8888)
        Canvas(next).drawBitmap(cur, null, Rect(0, 0, nextW, nextH), paint)
        cur.recycle()
        cur = next
    }
    if (cur.width == targetW && cur.height == targetH) return cur
    val out = Bitmap.createBitmap(targetW, targetH, Bitmap.Config.ARGB_8888)
    Canvas(out).drawBitmap(cur, null, Rect(0, 0, targetW, targetH), paint)
    cur.recycle()
    return out
}

internal object ProviderLogos {
    private const val MAX_BYTES = 2 * 1024 * 1024

    private val cache = object : LruCache<String, Bitmap>(MAX_BYTES) {
        override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount
    }

    fun load(url: String): Bitmap? {
        synchronized(cache) { cache.get(url)?.let { return it } }
        val raw = downloadBitmap(url, 256) ?: return null
        val bmp = addDropShadow(raw, radiusFraction = 0.06f, minRadius = 3f, maxRadius = 10f, alpha = 175)
        synchronized(cache) {
            cache.get(url)?.let { bmp.recycle(); return it }
            cache.put(url, bmp)
        }
        return bmp
    }

    fun trimMemory() {
        synchronized(cache) { cache.evictAll() }
    }
}

private fun addDropShadow(
    src: Bitmap,
    radiusFraction: Float,
    minRadius: Float,
    maxRadius: Float,
    alpha: Int,
): Bitmap {
    val radius = (src.height * radiusFraction).coerceIn(minRadius, maxRadius)
    val dy = (radius * 0.35f).coerceAtLeast(2f)
    val pad = (radius * 1.4f + dy).roundToInt()
    val blurPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        maskFilter = BlurMaskFilter(radius, BlurMaskFilter.Blur.NORMAL)
    }
    val offset = IntArray(2)
    val mask = try {
        src.extractAlpha(blurPaint, offset)
    } catch (_: Throwable) {
        return src
    }
    val out = try {
        Bitmap.createBitmap(src.width + pad * 2, src.height + pad * 2, Bitmap.Config.ARGB_8888)
    } catch (_: Throwable) {
        mask.recycle()
        return src
    }
    val c = Canvas(out)
    val shadowPaint = Paint(Paint.ANTI_ALIAS_FLAG or Paint.FILTER_BITMAP_FLAG).apply {
        color = android.graphics.Color.argb(alpha, 0, 0, 0)
    }
    c.drawBitmap(mask, pad + offset[0].toFloat(), pad + offset[1].toFloat() + dy, shadowPaint)
    c.drawBitmap(src, pad.toFloat(), pad.toFloat(), Paint(Paint.FILTER_BITMAP_FLAG))
    mask.recycle()
    src.recycle()
    return out
}


val HeroRestLift = 44.dp

@Composable
fun HeroRow(
    items: List<TmdbItem>,
    index: Int,
    dir: Int,
    focused: Boolean,
    focusRequester: FocusRequester,
    bottomInset: Dp,
    modifier: Modifier = Modifier,
    // True once the user is in the app grid (2nd row and below): the hero
    // has scrolled away, so the trailer pauses there. On the 1st app row
    // (dock) it stays false and the trailer keeps playing, only muted.
    inGrid: Boolean = false,
    // True while a dock signal source is focused and its live preview is
    // showing: the hero fades out so the preview shows through, and the
    // trailer pauses in place (via `paused`). The WebView stays composed,
    // so coming back up resumes instead of reloading.
    previewActive: Boolean = false,
    // True whenever the trailer must pause in place without being
    // destroyed: in the grid, an overlay (Control Center) open, or the
    // app in the background (user inside another app). Closing the
    // overlay / returning to the desktop resumes it, no re-focus needed.
    paused: Boolean = false,
    // True while the app is on the desktop (resumed). The trailer WebView
    // only follows a new slide while resumed. Off the desktop (another
    // app, or a signal source) the WebView stays as it is, paused in
    // place, and never tries to load a video in the background. Returning
    // to the desktop lets it catch up to the current slide.
    resumed: Boolean = true,
    // True while the screensaver is showing. The trailer WebView only
    // follows a new slide while the screensaver is off. During the
    // screensaver the slide may still advance (8s timer), but the WebView
    // is left alone -- paused in place -- so it never tries to load a
    // video behind the screensaver. Dismissing the screensaver lets it
    // catch up to the current slide; if the slide did not change, the
    // paused video simply resumes in place.
    screensaverVisible: Boolean = false,
    online: Boolean = true,
    onTrailerPlayingChanged: (Boolean) -> Unit = {},
    onTrailerEnded: () -> Unit = {},
    onTrailerFallbackLoadingChanged: (Boolean) -> Unit = {},
    onTrailerUserPausedChanged: (Boolean) -> Unit = {},
) {
    if (items.isEmpty()) return
    val item = items[index.coerceIn(items.indices)]
    val safeIndex = index.coerceIn(items.indices)

    LaunchedEffect(focused) {
        if (focused) runCatching { focusRequester.requestFocus() }
    }

    val reduced = LocalReducedMotion.current
    val density = LocalDensity.current
    val infoSlidePx = with(density) { 28.dp.toPx() }
    val slide = rememberTrendingSlideState(item, safeIndex, infoSlidePx)

    LaunchedEffect(item) {
        slide.sync(item, safeIndex)
    }
    val displayedItem = slide.displayedItem


    LaunchedEffect(index, item.backdropUrl) {
        slide.advance(items, index, dir)
    }
    // Trailer autoplay: the WebView is created once the user has sat on
    // one slide for two full seconds, so rapid left/right presses never
    // create a WebView at all. Until then the still stays on screen (the
    // held trailer, if any, is paused and hidden). Once the video has
    // actually started, TrailerPlayer fades in on PLAYING.
    var showTrailer by remember { mutableStateOf(false) }
    var trailerPlaying by remember { mutableStateOf(false) }
    // The key the WebView is actually showing. It only follows the current
    // slide while the app is on the desktop (resumed), the screensaver is
    // off, and the trailer is not paused (not in the grid, no overlay, no
    // dock signal-source preview). Otherwise the slide may change (8s timer),
    // but the WebView is left alone -- paused in place -- so it never tries
    // to load a video in the background. Returning lets it catch up to the
    // current slide; if the slide did not change, the paused video simply
    // resumes in place.
    var activeTrailerKey by remember { mutableStateOf("") }
    var activeTrailerLang by remember { mutableStateOf("") }
    var userPaused by remember(activeTrailerKey) { mutableStateOf(false) }
    LaunchedEffect(activeTrailerKey) { onTrailerUserPausedChanged(false) }
    LaunchedEffect(focused) {
        if (!focused && userPaused) {
            userPaused = false
            onTrailerUserPausedChanged(false)
        }
    }
    // True while waiting out the 2s settle after a slide change. The held
    // trailer stays composed, paused and hidden, until the user has sat
    // on one slide for two full seconds: every slide change restarts this
    // effect and the delay with it, so rapid presses never reach a new
    // attempt, however long they go on. The held trailer is only swapped
    // out the moment a settled slide actually tries to play -- never on
    // a timer alone -- so pressing back to the held slide resumes it in
    // place instead of reloading it.
    var settling by remember { mutableStateOf(false) }
    LaunchedEffect(displayedItem.mediaType, displayedItem.id, displayedItem.trailerKey, resumed, screensaverVisible, paused, online) {
        if (!online) {
            showTrailer = false
            activeTrailerKey = ""
            activeTrailerLang = ""
            settling = false
            return@LaunchedEffect
        }
        if (!resumed || screensaverVisible || paused) return@LaunchedEffect
        // Back on the slide whose trailer is still held: stop waiting and
        // resume it in place -- no reload, no new attempt.
        if (activeTrailerKey == displayedItem.trailerKey && showTrailer) {
            settling = false
            return@LaunchedEffect
        }
        if (displayedItem.trailerKey.isBlank()) {
            // No trailer on this slide: hold the current one, paused and
            // hidden, until the user settles here, and only then drop it.
            // A quick press onward (or back) inside the two seconds leaves
            // the held trailer untouched.
            if (activeTrailerKey.isBlank()) return@LaunchedEffect
            settling = true
            delay(2000)
            activeTrailerKey = ""
            activeTrailerLang = ""
            showTrailer = false
            settling = false
            if (trailerPlaying) {
                trailerPlaying = false
                onTrailerPlayingChanged(false)
            }
            return@LaunchedEffect
        }
        settling = true
        delay(2000)
        // Reaching here means the user has sat on this slide for two full
        // seconds: the effect (and this delay) restarts on every slide
        // change, so no new attempt has happened until now.
        showTrailer = false
        if (trailerPlaying) {
            trailerPlaying = false
            onTrailerPlayingChanged(false)
        }
        activeTrailerKey = displayedItem.trailerKey
        activeTrailerLang = displayedItem.originalLanguage
        showTrailer = true
        settling = false
    }
    // While the trailer is actually playing, only the logo stays: it shrinks
    // toward the bottom-left corner and everything else (ratings, synopsis,
    // hint) fades and folds away. When the trailer ends it all comes back.
    val logoScale by animateFloatAsState(
        targetValue = if (trailerPlaying) 0.5f else 1f,
        animationSpec = if (reduced) snap() else tween(durationMillis = 450, easing = Motion.Ease),
        label = "hero-logo-scale",
    )
    val infoShift by animateDpAsState(
        targetValue = if (focused) bottomInset - 4.dp + HeroRestLift else 0.dp,
        animationSpec = if (reduced) snap() else tween(durationMillis = if (focused) 500 else 450, easing = Motion.Ease),
        label = "hero-info-shift",
    )
    val overviewAlpha by animateFloatAsState(
        targetValue = if (focused) 0.85f else 0f,
        animationSpec = if (reduced) snap() else tween(
            durationMillis = if (focused) 400 else 160,
            delayMillis = if (focused) 120 else 0,
            easing = Motion.Ease,
        ),
        label = "hero-overview-alpha",
    )

    // While the user is deep in the app grid, the hero fades out so the
    // frosted backdrop behind it shows (the original frosted-glass look
    // in the grid). Same while a dock signal source preview is showing,
    // so the live preview shows through. The WebView stays composed
    // underneath, paused, so coming back up resumes the video instead
    // of reloading it.
    val heroAlpha by animateFloatAsState(
        targetValue = if (inGrid || previewActive) 0f else 1f,
        animationSpec = tween(durationMillis = 300),
        label = "hero-alpha",
    )
    Box(
        modifier.fillMaxWidth().clipToBounds().focusRequester(focusRequester).focusable()
            .onKeyEvent { e ->
                if (!e.isSelect()) return@onKeyEvent false
                if (e.type == KeyEventType.KeyDown && e.nativeKeyEvent.repeatCount == 0) {
                    Sounds.select()
                    if (showTrailer && activeTrailerKey.isNotBlank()) {
                        userPaused = !userPaused
                        onTrailerUserPausedChanged(userPaused)
                    }
                }
                true
            }
            .graphicsLayer { alpha = heroAlpha }
    ) {
        TrendingSlideImages(slide)
        if (online && showTrailer && activeTrailerKey.isNotBlank()) {
            key(activeTrailerKey, com.acplus.tv.settings.AerialSettings.tmdbLanguage) {
                TrailerPlayer(
                    trailerKey = activeTrailerKey,
                    originalLanguage = activeTrailerLang,
                    // While settling, the held trailer stays composed but
                    // hidden, so the new slide's still shows through; it
                    // is paused in place (see `paused` below) and resumes
                    // if the user presses back to this slide.
                    modifier = Modifier.fillMaxSize()
                        .graphicsLayer { alpha = if (settling) 0f else 1f },
                    // Focused hero plays with sound; 1st app row (dock)
                    // keeps playing, muted; grid / overlay / background pauses.
                    muted = !focused,
                    paused = paused || settling || userPaused,
                    backgrounded = !resumed || screensaverVisible,
                    onPlayingChanged = { playing ->
                        trailerPlaying = playing
                        onTrailerPlayingChanged(playing)
                    },
                    onEnded = {
                        trailerPlaying = false
                        onTrailerPlayingChanged(false)
                        onTrailerEnded()
                    },
                    onFallbackLoadingChanged = onTrailerFallbackLoadingChanged,
                )
            }
        }
        Column(
            Modifier.align(Alignment.BottomStart)
                .padding(start = 45.dp, end = 160.dp, bottom = bottomInset + 28.dp + HeroRestLift)
                .offset(y = infoShift)
                .graphicsLayer {
                    translationX = slide.infoX.value
                    alpha = slide.infoAlpha.value
                },
        ) {
            HeroInfo(
                item = displayedItem,
                logoScale = logoScale,
                infoVisible = !trailerPlaying,
                overviewAlpha = overviewAlpha,
                overviewVisible = focused || overviewAlpha > 0f,
            )
        }
    }
}

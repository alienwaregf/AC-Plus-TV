package com.acplus.tv.apps

import android.animation.Animator
import android.animation.AnimatorListenerAdapter
import android.animation.ValueAnimator
import android.content.Context
import android.graphics.Bitmap
import android.graphics.Color
import android.graphics.Outline
import android.graphics.Typeface
import android.graphics.drawable.BitmapDrawable
import android.graphics.drawable.GradientDrawable
import android.text.TextUtils
import android.util.TypedValue
import android.view.Gravity
import android.view.KeyEvent
import android.view.View
import android.view.ViewOutlineProvider
import android.widget.FrameLayout
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import com.acplus.tv.R
import com.acplus.tv.system.Sounds
import com.acplus.tv.tmdb.TmdbAfuseArt
import com.acplus.tv.tmdb.TmdbTrending
import java.util.concurrent.Executors
import kotlin.math.ceil

class ShelfCards(context: Context, private val actions: Actions) : FrameLayout(context) {

    interface Actions {
        fun open(show: ShelfCard, view: View): Boolean
    }

    companion object {
        private const val CARD_FOCUS = 1.09f

        const val POSTERS = 3

        val LAYOUT_NAMES = arrayOf("Large", "Medium", "Compact", "Posters")
        const val LAYOUT_PREF = "shelf_card_layout"


        private val posterExecutor = Executors.newFixedThreadPool(maxOf(2, minOf(4, Runtime.getRuntime().availableProcessors())))

        private const val POSTER_RETRY_MS = 10 * 60 * 1000L

        // AfuseKtV morph: an unfocused card is a 9:16 poster, the focused card
        // widens to a 16:9 still. Only AfuseKtV rows morph; every other app
        // keeps the uniform layout above. The poster and the still come from
        // the two image fields the system preview channel already provides
        // (poster art and thumbnail); when one is missing the other is used.
        private val MORPH_PKGS = setOf("com.attempt.afusektv", "com.cattv.tv")
        private const val MORPH_POSTER_W = 147f // 2:3 at 220dp tall (real poster ratio)
        private const val MORPH_POSTER_H = 220f
        private const val MORPH_FOCUS_W = 391f // Large width, 16:9 at 220dp tall
        private const val MORPH_GAP = 24f
        private const val MORPH_ROW_Y = 205f
        private const val MORPH_MS = 260L
        private const val ADAPTIVE_HEADING_TOP = 40f
        private const val ADAPTIVE_HEADING_H = 16f
        private const val ADAPTIVE_V_PAD = 48f

        private fun layout(context: Context): Int {
            val name = context.getSharedPreferences("topshelf", Context.MODE_PRIVATE)
                .getString(LAYOUT_PREF, "Large")
            val index = LAYOUT_NAMES.indexOf(name)
            return if (index >= 0) index else 0
        }
    }

    private val asked = HashSet<ImageView>()
    private val posterFailedAt = HashMap<String, Long>()
    private val warmed = HashSet<String>()
    private var at = 0
    // Which morph card is wide right now (-1 = none, all posters). This
    // is the morph visual state only; `at` above is the last focused card
    // and entry() reads it, exactly like a non-morph row: `at` is set when
    // a card gains focus and is never cleared when focus leaves the row,
    // so coming back up lands on the same card again.
    private var morphAt = -1
    // Epoch bumped by set(): a pending 60ms lost-focus check that
    // captured an older epoch is stale and must not shrink the new row.
    private var focusEpoch = 0
    private val cards = ArrayList<View>()
    private val glide: Follow
    private val heading: TextView
    private var layout = 0
    private var scroll = 0f
    // Dock plate top in dp passed from HomeScreen; when > 0, cards scale
    // proportionally to fill the vertical band between the top status bar
    // and the Dock across 4 / 5 / 6 column layouts.
    private var plateTopDp = 0f

    // AfuseKtV morph state. morphWidths holds each card's live width in dp and
    // animates toward morphTargets whenever focus moves; both are poster width
    // except the focused card, which is the wide still width.
    private var morphRow = false
    private var morphWidths = FloatArray(0)
    private var morphTargets = FloatArray(0)
    private var morphAnim: ValueAnimator? = null
    // Morph cards whose TMDB title is ambiguous (two or more works share
    // one exact title, no unique year): no poster is fetched, so the card
    // stays a 16:9 still with AfuseKtV's own image and title instead of
    // morphing. Indices into the current row; rebuilt when the row is set.
    private val morphStatic = HashSet<Int>()

    // A morph card is wide when it is focused or when it is static (its
    // TMDB title is ambiguous, so it never narrows to a poster).
    private fun isWideCard(index: Int): Boolean = index == morphAt || index in morphStatic

    var shift = 0f

    private var shows: List<ShelfCard> = emptyList()

    val slideKey = Any()

    private val strip: FrameLayout

    var onExitUp: (() -> Unit)? = null
    var onExitDown: (() -> Unit)? = null

    init {
        setClipChildren(false)
        TmdbAfuseArt.init(context)
        heading = TextView(context).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_PX, Dimens.spPx(context, 11f))
            typeface = Typeface.DEFAULT
            setTextColor(Color.argb(180, 255, 255, 255))
            setSingleLine(true)
            includeFontPadding = false
        }
        addView(heading, LayoutParams(LayoutParams.WRAP_CONTENT, LayoutParams.WRAP_CONTENT))
        strip = FrameLayout(context).apply {
            setClipChildren(false)
        }
        addView(strip, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        glide = Motion.follow(Motion.ROW_GLIDE, this) {
            scroll = it
            place()
        }
        visibility = View.INVISIBLE
    }

    override fun hasOverlappingRendering(): Boolean = false

    private fun headingBottomDp(): Float {
        val hDp = if (heading.height > 0) heading.height / Dimens.density(context) else ADAPTIVE_HEADING_H
        return ADAPTIVE_HEADING_TOP + hDp
    }

    private fun availH(): Float = (plateTopDp - headingBottomDp() - ADAPTIVE_V_PAD * 2f).coerceIn(150f, 275f)

    private fun adaptiveScale(): Float = if (plateTopDp > 0f) (availH() / 220f).coerceIn(0.85f, 1.32f) else 1f

    private fun morphPosterH(): Float = if (plateTopDp > 0f) availH() else MORPH_POSTER_H
    private fun morphPosterW(): Float = if (plateTopDp > 0f) morphPosterH() * 2f / 3f else MORPH_POSTER_W
    private fun morphFocusW(): Float = if (plateTopDp > 0f) morphPosterH() * 16f / 9f else MORPH_FOCUS_W
    private fun morphGap(): Float = if (plateTopDp > 0f) (morphPosterH() * 0.105f).coerceIn(18f, 28f) else MORPH_GAP

    private fun cardW(): Float = if (plateTopDp > 0f) {
        if (layout == 0) cardH() * 16f / 9f else Dimens.SHELF_LAYOUTS[layout][0] * adaptiveScale()
    } else Dimens.SHELF_LAYOUTS[layout][0]

    private fun cardH(): Float = if (plateTopDp > 0f) {
        if (layout == 0) availH() else Dimens.SHELF_LAYOUTS[layout][1] * adaptiveScale()
    } else Dimens.SHELF_LAYOUTS[layout][1]

    // YouTube Shorts are 9:16, so a Shorts card is as tall as the row and
    // 9/16 as wide. Regular cards keep cardW().
    private fun shortW(): Float = cardH() * 9f / 16f

    private fun cardGap(): Float = if (plateTopDp > 0f) {
        if (layout == 0) (cardH() * 0.105f).coerceIn(18f, 28f) else Dimens.SHELF_LAYOUTS[layout][2] * adaptiveScale()
    } else Dimens.SHELF_LAYOUTS[layout][2]

    private fun rowY(): Float = Dimens.SHELF_LAYOUTS[layout][3]

    fun setPlateTop(dp: Float) {
        if (dp <= 0f || kotlin.math.abs(dp - plateTopDp) < 0.5f) return
        plateTopDp = dp
        if (cards.isEmpty()) return
        if (morphRow) {
            morphAnim?.cancel()
            morphAnim = null
            for (i in morphWidths.indices) {
                val target = if (isWideCard(i)) morphFocusW() else morphPosterW()
                morphWidths[i] = target
                morphTargets[i] = target
            }
        }
        for (i in cards.indices) {
            val lp = cards[i].layoutParams ?: continue
            val newW = px(wAt(i))
            val newH = px(hAt(i))
            if (lp.width != newW || lp.height != newH) {
                lp.width = newW
                lp.height = newH
                cards[i].layoutParams = lp
            }
        }
        requestLayout()
        place()
    }

    private fun isMorphList(list: List<ShelfCard>): Boolean =
        TmdbTrending.tmdbApiKey().isNotBlank() && list.firstOrNull()?.pkg in MORPH_PKGS

    // Live width of card i in dp (animated during a morph, settled otherwise).
    private fun wAt(i: Int): Float {
        if (!morphRow) {
            if (i in shows.indices && shows[i].isShort) return shortW()
            return cardW()
        }
        if (i in morphWidths.indices) return morphWidths[i]
        return morphPosterW()
    }

    // Width card i will settle at (used for scroll targets and row centering).
    private fun wSettled(i: Int): Float {
        if (!morphRow) {
            if (i in shows.indices && shows[i].isShort) return shortW()
            return cardW()
        }
        if (i in morphTargets.indices) return morphTargets[i]
        return morphPosterW()
    }

    private fun hAt(i: Int): Float {
        if (!morphRow) return cardH()
        return morphPosterH()
    }

    private fun gapVal(): Float = if (morphRow) morphGap() else cardGap()

    private fun rowYVal(): Float {
        if (plateTopDp > 0f) {
            return (headingBottomDp() + plateTopDp) / 2f
        }
        return if (morphRow) MORPH_ROW_Y else rowY()
    }

    private fun totalSettled(): Float {
        if (cards.isEmpty()) return 0f
        var total = 0f
        for (i in cards.indices) total += px(wSettled(i))
        total += px(gapVal()) * (cards.size - 1)
        return total
    }

    // Distance from the row start to card i's left edge in the settled
    // layout (without the left inset; follow() targets a scroll amount).
    private fun xPosSettled(i: Int): Float {
        var x = 0f
        for (j in 0 until i) x += px(wSettled(j)) + px(gapVal())
        return x
    }

    // Which image a card shows. AfuseKtV morph rows use the poster while
    // unfocused and the still while focused; every other row keeps the
    // existing rule (Posters layout prefers the backdrop, else the image).
    // The morph images come from TMDB when available (poster by the
    // zh-CN -> zh-SG -> zh-HK -> zh-TW ranking, still language-less, both
    // random); until the TMDB art is fetched they fall back to the two
    // image fields the system preview channel already provides.
    private fun pictureFor(show: ShelfCard, focused: Boolean): String? {
        if (!morphRow) return picture(show)
        val art = TmdbAfuseArt.cached(show.pkg, show.title)
        if (art != null) {
            val tmdb = if (focused) art.backdropUrl else art.posterUrl
            if (tmdb != null) return tmdb
        }
        return if (focused) (show.imageUri ?: show.backdropUri) else (show.backdropUri ?: show.imageUri)
    }

    private fun ensureTmdbArt(index: Int) {
        if (!morphRow) return
        if (index < 0 || index >= shows.size) return
        val show = shows[index]
        if (TmdbAfuseArt.cached(show.pkg, show.title) != null) return
        TmdbAfuseArt.artFor(show.pkg, show.title, show.tmdbId, show.mediaType, show.releaseYear) { art ->
            if (!morphRow) return@artFor
            val atIndex = shows.indexOfFirst { it.title == show.title }
            if (atIndex < 0 || atIndex >= cards.size) return@artFor
            if (art == null && TmdbAfuseArt.isAmbiguous(show.title)) {
                markStaticCard(atIndex)
            } else {
                refreshTmdbCard(atIndex)
            }
        }
    }

    // Swap one morph card to its TMDB image now that the art is cached,
    // but only when the card is not already showing that image.
    private fun refreshTmdbCard(index: Int) {
        if (!morphRow) return
        if (index < 0 || index >= cards.size) return
        val card = cards[index] as FrameLayout
        val imageView = card.getChildAt(0) as ImageView
        val target = pictureFor(shows[index], isWideCard(index)) ?: return
        if (imageView.tag == target) return
        reloadCardImage(index)
    }

    // The TMDB title turned out ambiguous, so no poster is ever fetched
    // for this card: pin it wide (16:9) with AfuseKtV's own still and
    // title instead of morphing. Snaps when nothing is animating; an
    // in-flight morph carries it to the wide target instead.
    private fun markStaticCard(index: Int) {
        if (!morphRow) return
        if (index < 0 || index >= cards.size) return
        if (!morphStatic.add(index)) return
        morphTargets[index] = morphFocusW()
        if (morphAnim == null) {
            morphWidths[index] = morphFocusW()
            applyMorphWidths()
            place()
        }
        setMorphTitle(index, true)
        reloadCardImage(index)
    }

    // A morph card shows its title only while focused (when it is a still);
    // the unfocused poster carries its own title art, so the text and the
    // scrim behind it are hidden. A static card (ambiguous TMDB title)
    // always shows its title, because it is always a still.
    private fun setMorphTitle(index: Int, show: Boolean) {
        if (!morphRow) return
        if (index < 0 || index >= cards.size) return
        val card = cards[index] as FrameLayout
        val visibility = if (show) View.VISIBLE else View.GONE
        card.getChildAt(1).visibility = visibility
        card.getChildAt(2).visibility = visibility
    }

    // Set every card's LayoutParams width to its live width.
    private fun applyMorphWidths() {
        if (!morphRow) return
        for (i in cards.indices) {
            val card = cards[i]
            val w = px(wAt(i))
            val lp = card.layoutParams
            if (lp.width != w) {
                lp.width = w
                card.layoutParams = lp
            }
        }
    }

    // Retarget the morph so card `focusedIndex` is wide and the rest are
    // posters (-1 means none is focused, all posters). Retargeting from the
    // live widths keeps fast focus moves smooth instead of snapping.
    private fun retargetMorph(focusedIndex: Int) {
        if (!morphRow) return
        // Snapshot the live widths before cancelling: cancel() runs the
        // old animator's onAnimationEnd synchronously, which snaps
        // morphWidths to the old targets (and applies them). Nulling
        // morphAnim first makes that stale onAnimationEnd return early
        // (it only acts when animation === morphAnim), so the new
        // animation starts from the widths the cards actually show.
        val start = morphWidths.copyOf()
        val oldAnim = morphAnim
        morphAnim = null
        oldAnim?.cancel()
        for (j in morphTargets.indices) {
            morphTargets[j] = if (j == focusedIndex || j in morphStatic) morphFocusW() else morphPosterW()
        }
        morphAnim = ValueAnimator.ofFloat(0f, 1f).apply {
            duration = MORPH_MS
            addUpdateListener {
                val t = it.animatedValue as Float
                for (j in morphWidths.indices) {
                    morphWidths[j] = start[j] + (morphTargets[j] - start[j]) * t
                }
                applyMorphWidths()
                place()
            }
            addListener(object : AnimatorListenerAdapter() {
                override fun onAnimationEnd(animation: Animator) {
                    if (animation !== morphAnim) return
                    morphWidths = morphTargets.copyOf()
                    morphAnim = null
                    applyMorphWidths()
                    place()
                }
            })
            start()
        }
    }

    private fun px(dp: Float): Int = Dimens.px(context, dp)

    private fun picture(show: ShelfCard): String? =
        if (layout == POSTERS && show.backdropUri != null) show.backdropUri else show.imageUri

    fun layoutChanged(): Boolean = layout != ShelfCards.layout(context) || morphRow != isMorphList(shows)

    fun contentChanged(list: List<ShelfCard>): Boolean {
        if (shows.size != list.size) return true
        for (i in shows.indices) {
            val a = shows[i]
            val b = list[i]
            if (a.pkg != b.pkg || a.intentUri != b.intentUri || a.title != b.title || a.imageUri != b.imageUri || a.backdropUri != b.backdropUri || a.logoUri != b.logoUri || a.tmdbId != b.tmdbId || a.mediaType != b.mediaType || a.releaseYear != b.releaseYear || a.isShort != b.isShort) return true
        }
        return false
    }

    fun entry(): View? {
        if (cards.isEmpty()) return null
        return cards[minOf(maxOf(at, 0), cards.size - 1)]
    }

    fun stopAnimations() {
        glide.cancel()
        morphAnim?.cancel()
        morphAnim = null
    }

    fun prefetch(list: List<ShelfCard>?) {
        if (list == null) return
        val lay = ShelfCards.layout(context)
        val dim = Dimens.SHELF_LAYOUTS[lay]
        val scale = adaptiveScale()
        val layH = if (plateTopDp > 0f && lay == 0) availH() else dim[1] * scale
        val layW = if (plateTopDp > 0f && lay == 0) layH * 16f / 9f else dim[0] * scale
        val layShortW = layH * 9f / 16f
        val morph = isMorphList(list)
        val h = px(if (morph) morphPosterH() else layH)
        for (i in 0 until minOf(3, list.size)) {
            // AfuseKtV rows start as posters; the still loads when one is focused.
            val uri = (if (morph) (list[i].backdropUri ?: list[i].imageUri) else picture(list[i])) ?: continue
            val w = px(if (morph) morphPosterW() else if (list[i].isShort) layShortW else layW)
            posterExecutor.execute {
                TopShelfContent.loadPoster(context, uri, w, h)
            }
        }
    }

    // Load one image into an ImageView (shared by want() and reloadCardImage()).
    private fun loadInto(imageView: ImageView, uri: String, w: Int, h: Int) {
        if (System.currentTimeMillis() - (posterFailedAt[uri] ?: 0L) < POSTER_RETRY_MS) return
        if (!asked.add(imageView)) return
        imageView.tag = uri
        posterExecutor.execute {
            val bitmap = TopShelfContent.loadPoster(context, uri, w, h)
            imageView.post {
                if (bitmap == null) {
                    posterFailedAt[uri] = System.currentTimeMillis()
                    asked.remove(imageView)
                    // Clear the tag so the next want() pass retries this
                    // card once the backoff expires. Without this, the tag
                    // stays as the failed uri and the all-cards loop in
                    // want() sees tag == uri and skips the card forever,
                    // leaving it empty even after a transient failure.
                    if (imageView.tag == uri) imageView.tag = null
                } else if (imageView.tag == uri) {
                    posterFailedAt -= uri
                    imageView.setImageBitmap(bitmap)
                }
            }
        }
    }

    // Reload one card's image for its current focus state (used when focus
    // moves, since a morph card swaps poster and still).
    private fun reloadCardImage(index: Int) {
        if (!morphRow) return
        if (index < 0 || index >= cards.size) return
        val card = cards[index] as FrameLayout
        val imageView = card.getChildAt(0) as ImageView
        asked.remove(imageView)
        val focused = isWideCard(index)
        val uri = pictureFor(shows[index], focused) ?: return
        val w = px(if (focused) morphFocusW() else morphPosterW())
        val h = px(morphPosterH())
        loadInto(imageView, uri, w, h)
    }

    private fun want(i: Int) {
        // The load window is counted in cards, so the step must be the
        // narrowest card in the row: a Shorts card is a third of a
        // regular card's width, and counting with the regular width
        // leaves visible Shorts cards past the window unloaded.
        val stepPx = px(
            if (morphRow) morphPosterW() + morphGap()
            else if (shows.any { it.isShort }) shortW() + cardGap()
            else cardW() + cardGap()
        )
        val iCeil = if (width > 0) ceil((width - left()) / stepPx.toFloat()).toInt() else 3
        val winStart = maxOf(0, i - 1)
        val winEnd = minOf(cards.size, i + iCeil + 1)
        // Morph rows load every card's image, not just the ones near the
        // focus: a card whose image was never loaded shows as empty space
        // when it scrolls into view (e.g. after pressing down on a later
        // focus). The tag check also swaps a card to its TMDB art once
        // the background prefetch has cached it.
        if (morphRow) {
            for (index in cards.indices) {
                val card = cards[index] as FrameLayout
                val imageView = card.getChildAt(0) as ImageView
                val uri = pictureFor(shows[index], isWideCard(index))
                if (uri != null && imageView.tag != uri) reloadCardImage(index)
            }
        }
        for (index in winStart until winEnd) {
            val card = cards[index] as FrameLayout
            val imageView = card.getChildAt(0) as ImageView
            val focused = morphRow && isWideCard(index)
            val uri = pictureFor(shows[index], focused)
            val w = px(if (morphRow) (if (focused) morphFocusW() else morphPosterW()) else wAt(index))
            val h = px(if (morphRow) morphPosterH() else cardH())
            // Non-morph rows still load only near the focus; morph rows
            // are covered by the all-cards loop above.
            if (!morphRow && uri != null) loadInto(imageView, uri, w, h)
            // Morph rows fetch their TMDB poster/backdrop by title; the card
            // swaps from its AfuseKtV fallback once the art arrives.
            if (morphRow) ensureTmdbArt(index)
            // Warm the cache for the other focus state so a focus change is
            // instant instead of showing a stretched poster while it loads.
            if (morphRow) {
                val otherUri = pictureFor(shows[index], !focused)
                val otherW = px(if (!focused) morphFocusW() else morphPosterW())
                val warmKey = "$otherUri|$otherW|$h"
                if (otherUri != null && otherUri != uri && warmed.add(warmKey)) {
                    posterExecutor.execute {
                        TopShelfContent.loadPoster(context, otherUri, otherW, h)
                    }
                }
            }
            val logoView = (card.getChildAt(2) as LinearLayout).getChildAt(0) as ImageView
            val logoUri = shows[index].logoUri
            if (logoUri != null && logoView.tag != logoUri && System.currentTimeMillis() - (posterFailedAt[logoUri] ?: 0L) >= POSTER_RETRY_MS) {
                logoView.tag = logoUri
                posterExecutor.execute {
                    val size = px(24f)
                    val bitmap = TopShelfContent.loadPoster(context, logoUri, size, size)
                    logoView.post {
                        if (bitmap == null) {
                            posterFailedAt[logoUri] = System.currentTimeMillis()
                            logoView.tag = null
                        } else if (logoView.tag == logoUri) {
                            posterFailedAt -= logoUri
                            logoView.setImageBitmap(bitmap)
                            logoView.visibility = View.VISIBLE
                        }
                    }
                }
            }
        }
    }

    fun set(label: String, list: List<ShelfCard>) {
        focusEpoch++
        val focused = findFocus()
        val oldIndex = if (focused == null || !cards.contains(focused)) -1 else at
        // Same URI can sit on two cards; keep every old bitmap so none leaks unrecycled.
        val oldPosters = HashMap<String, MutableList<Bitmap>>()
        val oldLogos = HashMap<String, MutableList<Bitmap>>()
        val reused = HashSet<Bitmap>()
        for (view in cards) {
            val card = view as FrameLayout
            val imageView = card.getChildAt(0) as ImageView
            val uri = imageView.tag as? String
            val bitmap = (imageView.drawable as? BitmapDrawable)?.bitmap
            if (uri != null && bitmap != null && !bitmap.isRecycled) {
                oldPosters.getOrPut(uri) { ArrayList() }.add(bitmap)
            }
            val logoView = (card.getChildAt(2) as LinearLayout).getChildAt(0) as ImageView
            val logoUri = logoView.tag as? String
            val logoBitmap = (logoView.drawable as? BitmapDrawable)?.bitmap
            if (logoUri != null && logoBitmap != null && !logoBitmap.isRecycled) {
                oldLogos.getOrPut(logoUri) { ArrayList() }.add(logoBitmap)
            }
        }
        for (view in cards) {
            val imageView = (view as FrameLayout).getChildAt(0) as ImageView
            imageView.setImageBitmap(null)
            imageView.tag = null
            strip.removeView(view)
        }
        cards.clear()
        asked.clear()
        shows = list
        // Prune the failure/warm bookkeeping to this row's cards: both
        // maps only grow otherwise (a failed URI is dropped only if it
        // later succeeds, warmed entries never), and the row is rebuilt
        // every refresh. Entries for cards no longer shown are dropped;
        // a still-visible card keeps its backoff / warm mark.
        val keepUris = HashSet<String>()
        for (c in list) {
            c.imageUri?.let { keepUris.add(it) }
            c.backdropUri?.let { keepUris.add(it) }
            c.logoUri?.let { keepUris.add(it) }
            TmdbAfuseArt.cached(c.pkg, c.title)?.posterUrl?.let { keepUris.add(it) }
            TmdbAfuseArt.cached(c.pkg, c.title)?.backdropUrl?.let { keepUris.add(it) }
        }
        posterFailedAt.keys.retainAll(keepUris)
        warmed.retainAll { it.substringBefore("|") in keepUris }
        morphRow = isMorphList(list)
        // Refresh the whole morph row's TMDB art in the background on every
        // Top Shelf entry while cached posters display immediately.
        val rowPkg = list.firstOrNull()?.pkg
        if (morphRow && !rowPkg.isNullOrBlank()) {
            TmdbAfuseArt.prefetch(rowPkg, list.map { TmdbAfuseArt.Quad(it.title, it.tmdbId, it.mediaType, it.releaseYear) }) { title, art ->
                if (!morphRow) return@prefetch
                val atIndex = shows.indexOfFirst { it.title == title }
                if (atIndex < 0 || atIndex >= cards.size) return@prefetch
                if (art == null && TmdbAfuseArt.isAmbiguous(title)) {
                    markStaticCard(atIndex)
                } else if (art != null) {
                    refreshTmdbCard(atIndex)
                }
            }
        }
        // Null morphAnim first, like retargetMorph: cancel() runs the old
        // animator's onAnimationEnd synchronously, which must see a null
        // morphAnim and return early instead of applying stale widths.
        val oldAnim = morphAnim
        morphAnim = null
        oldAnim?.cancel()
        morphStatic.clear()
        morphWidths = FloatArray(list.size)
        morphTargets = FloatArray(list.size)
        at = 0
        heading.text = label
        layout = ShelfCards.layout(context)
        val corner = px(15f).toFloat()
        val titleSp = when (layout) {
            0 -> 16f
            1 -> 14f
            2 -> 12f
            else -> 11f
        }
        // In a morph row the restored focus starts wide without animating.
        // With no restored focus, morphAt is -1 (nothing focused yet) so
        // the first focus move still morphs instead of being skipped.
        // `at` keeps the non-morph rule here (0, restored by requestFocus
        // at the end of set() when focus was in the row), so entry()
        // behaves the same as on a non-morph row.
        val initialFocus = if (morphRow && oldIndex >= 0) minOf(oldIndex, list.size - 1) else -1
        morphAt = initialFocus
        for (j in list.indices) {
            morphWidths[j] = if (j == morphAt) morphFocusW() else morphPosterW()
            morphTargets[j] = morphWidths[j]
        }
        for (i in list.indices) {
            val show = list[i]
            val imageView = ImageView(context).apply {
                scaleType = ImageView.ScaleType.CENTER_CROP
            }
            val posterUri = pictureFor(show, morphRow && isWideCard(i))
            val w = px(wAt(i))
            val h = px(hAt(i))
            val reusedPoster = if (posterUri != null) oldPosters[posterUri]?.firstOrNull() else null
            if (reusedPoster != null && reusedPoster.width == w && reusedPoster.height == h) {
                reused += reusedPoster
                imageView.setImageBitmap(reusedPoster)
                imageView.tag = posterUri
                asked.add(imageView)
            }
            val logoView = ImageView(context).apply {
                scaleType = ImageView.ScaleType.CENTER_CROP
                outlineProvider = object : ViewOutlineProvider() {
                    override fun getOutline(view: View, outline: Outline) {
                        outline.setOval(0, 0, view.width, view.height)
                    }
                }
                clipToOutline = true
                visibility = View.GONE
            }
            val reusedLogo = if (show.logoUri != null) oldLogos[show.logoUri]?.firstOrNull() else null
            if (reusedLogo != null) {
                reused += reusedLogo
                logoView.setImageBitmap(reusedLogo)
                logoView.tag = show.logoUri
                logoView.visibility = View.VISIBLE
            }
            val titleView = TextView(context).apply {
                text = show.title
                setTextSize(TypedValue.COMPLEX_UNIT_PX, Dimens.spPx(context, titleSp))
                typeface = Typeface.DEFAULT_BOLD
                setTextColor(Color.WHITE)
                setSingleLine(true)
                ellipsize = TextUtils.TruncateAt.END
            }
            val titleRow = LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                addView(logoView, LinearLayout.LayoutParams(px(24f), px(24f)).apply {
                    rightMargin = px(8f)
                })
                addView(titleView, LinearLayout.LayoutParams(0, LinearLayout.LayoutParams.WRAP_CONTENT, 1f))
            }
            val scrim = View(context).apply {
                background = GradientDrawable(GradientDrawable.Orientation.TOP_BOTTOM, intArrayOf(Color.TRANSPARENT, Color.argb(170, 0, 0, 0)))
            }
            val card = FrameLayout(context).apply {
                background = GradientDrawable().apply {
                    cornerRadius = corner
                    setColor(Color.argb(40, 255, 255, 255))
                }
                outlineProvider = object : ViewOutlineProvider() {
                    override fun getOutline(view: View, outline: Outline) {
                        outline.setRoundRect(0, 0, view.width, view.height, corner)
                    }
                }
                clipToOutline = true
                isFocusable = true
                contentDescription = show.title
                addView(imageView, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
                addView(scrim, LayoutParams(LayoutParams.MATCH_PARENT, px(72f)).apply {
                    gravity = Gravity.BOTTOM
                })
                addView(titleRow, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT).apply {
                    gravity = Gravity.BOTTOM or Gravity.START
                    leftMargin = px(14f)
                    rightMargin = px(14f)
                    bottomMargin = px(10f)
                })
                setOnFocusChangeListener { view, focused ->
                    if (focused) {
                        val oldMorph = morphAt
                        Sounds.focusMoved()
                        at = i
                        morphAt = i
                        view.bringToFront()
                        if (morphRow) {
                            // The width morph is the focus cue for a poster
                            // card; the focused card also zooms like a
                            // non-morph card, so a morphed 16:9 still ends
                            // up the same size as a focused native card.
                            // The newly focused card shows its title (it is a
                            // still); the card that lost focus goes back to a
                            // bare poster.
                            if (oldMorph != i) {
                                if (oldMorph !in morphStatic) setMorphTitle(oldMorph, false)
                                setMorphTitle(i, true)
                                retargetMorph(i)
                                reloadCardImage(oldMorph)
                                reloadCardImage(i)
                            }
                            // Zoom the focused card: a poster card widens
                            // and zooms together, a static card (already
                            // wide) only zooms. The unfocused 2:3 poster
                            // itself never zooms.
                            Motion.progress(
                                Motion.TILE_FOCUS, view, view.scaleX, CARD_FOCUS,
                                { v ->
                                    view.scaleX = v
                                    view.scaleY = v
                                },
                                null,
                            )
                        } else {
                            Motion.progress(
                                Motion.TILE_FOCUS, view, view.scaleX, CARD_FOCUS,
                                { v ->
                                    view.scaleX = v
                                    view.scaleY = v
                                },
                                null,
                            )
                        }
                        follow(i)
                        want(i)
                    } else {
                        if (morphRow) {
                            // The focused card was zoomed; shrink it back
                            // now that focus left it (poster and static
                            // cards alike).
                            Motion.progress(
                                Motion.TILE_FOCUS, view, view.scaleX, 1.0f,
                                { v ->
                                    view.scaleX = v
                                    view.scaleY = v
                                },
                                null,
                            )
                            // If focus left the whole row, shrink the last
                            // focused card back to a poster. The delay lets a
                            // move to another card in this row land first.
                            // Only shrink if no other card in this row has
                            // taken focus since (morphAt still points at the
                            // card that lost focus); otherwise a focus move
                            // inside the row would be cancelled by a stale
                            // check. `at` is left alone here (same as a
                            // non-morph row) so entry() still returns the
                            // card focus left from.
                            val lostMorph = morphAt
                            val epoch = focusEpoch
                            view.postDelayed({
                                if (epoch == focusEpoch && morphRow && morphAt == lostMorph && findFocus() !in cards) {
                                    val lastMorph = morphAt
                                    morphAt = -1
                                    if (lastMorph !in morphStatic) setMorphTitle(lastMorph, false)
                                    retargetMorph(-1)
                                    // Re-clamp the scroll to the shrunken
                                    // row: the wide card made the row longer
                                    // and scroll was set for that layout, so
                                    // without this the row keeps the old
                                    // scroll and leaves an empty block behind
                                    // the last card. follow() runs on every
                                    // focus gain, but nothing calls it when
                                    // focus leaves the row.
                                    follow(lastMorph)
                                    reloadCardImage(lastMorph)
                                    // Reload every morph card's image now
                                    // that the row has shrunk: cards sliding
                                    // into view from the right may never have
                                    // had their image loaded (or it failed),
                                    // and want() is otherwise only called on
                                    // set() and focus-gained, never here.
                                    want(lastMorph)
                                }
                            }, 60)
                        } else {
                            Motion.progress(
                                Motion.TILE_FOCUS, view, view.scaleX, 1.0f,
                                { v ->
                                    view.scaleX = v
                                    view.scaleY = v
                                },
                                null,
                            )
                        }
                    }
                }
                setOnClickListener { view ->
                    Sounds.select()
                    if (!actions.open(show, view)) {
                        Toast.makeText(context, context.getString(R.string.launch_failed, show.title), Toast.LENGTH_SHORT).show()
                    }
                }
            }
            strip.addView(card, LayoutParams(w, h))
            cards.add(card)
            // A morph card starts with its title hidden unless it is the
            // restored focus (showing a still); the poster shows no title.
            if (morphRow) setMorphTitle(i, isWideCard(i))
        }
        for (bitmap in oldPosters.values.flatten() + oldLogos.values.flatten()) {
            if (bitmap !in reused && !bitmap.isRecycled) bitmap.recycle()
        }
        want(0)
        glide.cancel()
        scroll = 0f
        requestLayout()
        if (oldIndex < 0 || cards.isEmpty()) return
        cards[minOf(oldIndex, cards.size - 1)].requestFocus()
    }

    private fun follow(i: Int) {
        // Scroll so the focused card is visible, using the settled layout so
        // the target does not drift while a morph is still animating.
        val target = minOf(
            xPosSettled(i),
            maxOf(0f, totalSettled() - (width - left() * 2f)),
        )
        glide.to(target, scroll)
    }

    private fun left(): Float {
        val inset = px(45f).toFloat()
        if (cards.isEmpty()) return inset
        val total = totalSettled()
        return if (total <= width - inset * 2f) (width - total) / 2f else inset
    }

    private fun place() {
        val x0 = left() - scroll + shift
        val cardTop = px(rowYVal() - hAt(0) / 2f)
        val cardY = if (plateTopDp > 0f) cardTop.toFloat() else (cardTop + px(12f)).toFloat()
        var x = x0
        for (i in cards.indices) {
            cards[i].translationX = x
            cards[i].translationY = cardY
            x += px(wAt(i)) + px(gapVal())
        }
        heading.translationX = left() + shift
        heading.translationY = if (plateTopDp > 0f) {
            px(ADAPTIVE_HEADING_TOP).toFloat()
        } else {
            (cardTop - heading.height - px(8f)).toFloat()
        }
    }

    fun slide(f: Float) {
        shift = f
        place()
    }

    override fun onLayout(changed: Boolean, left: Int, top: Int, right: Int, bottom: Int) {
        super.onLayout(changed, left, top, right, bottom)
        place()
    }

    override fun focusSearch(focused: View, direction: Int): View? {
        val index = cards.indexOf(focused)
        if (index < 0) return super.focusSearch(focused, direction)
        return when (direction) {
            View.FOCUS_LEFT -> if (index > 0) cards[index - 1] else focused
            View.FOCUS_RIGHT -> if (index + 1 < cards.size) cards[index + 1] else focused
            View.FOCUS_UP, View.FOCUS_DOWN -> focused
            else -> super.focusSearch(focused, direction)
        }
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
        if (event.action == KeyEvent.ACTION_DOWN) {
            val focused = findFocus()
            if (focused != null && cards.contains(focused)) {
                val idx = cards.indexOf(focused)
                when (event.keyCode) {
                    KeyEvent.KEYCODE_DPAD_UP -> {
                        onExitUp?.invoke()
                        return true
                    }
                    KeyEvent.KEYCODE_DPAD_DOWN -> {
                        onExitDown?.invoke()
                        return true
                    }
                    KeyEvent.KEYCODE_DPAD_LEFT -> if (idx == 0 && event.repeatCount == 0) {
                        Sounds.limit()
                    }
                    KeyEvent.KEYCODE_DPAD_RIGHT -> if (idx == cards.lastIndex && event.repeatCount == 0) {
                        Sounds.limit()
                    }
                }
            }
        }
        return super.dispatchKeyEvent(event)
    }
}

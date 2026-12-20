package com.acplus.tv.ui.home

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ColorFilter
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.res.painterResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.acplus.tv.R
import com.acplus.tv.ratings.Ratings
import com.acplus.tv.tmdb.TmdbItem
import com.acplus.tv.ui.theme.Motion
import com.acplus.tv.ui.theme.Palette
import com.acplus.tv.ui.theme.Type
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

private val HeroTitleShadow = Shadow(
    color = Color.Black.copy(alpha = 0.88f),
    offset = Offset(0f, 3f),
    blurRadius = 12f,
)

private val HeroTextShadow = Shadow(
    color = Color.Black.copy(alpha = 0.90f),
    offset = Offset(0f, 2f),
    blurRadius = 8f,
)

private fun formatRating(voteAverage: Double): String =
    String.format(Locale.US, "%.1f", voteAverage)

@Composable
private fun HeroRatingIcon(res: Int) {
    val painter = painterResource(res)
    val ratio = painter.intrinsicSize.let { if (it.height > 0f) it.width / it.height else 1f }
    Box {
        Image(
            painter = painter,
            contentDescription = null,
            contentScale = ContentScale.Fit,
            colorFilter = ColorFilter.tint(Color.Black.copy(alpha = 0.55f)),
            modifier = Modifier.offset(y = 1.5.dp).height(18.dp).aspectRatio(ratio),
        )
        Image(
            painter = painter,
            contentDescription = null,
            contentScale = ContentScale.Fit,
            modifier = Modifier.height(18.dp).aspectRatio(ratio),
        )
    }
}

/**
 * The info block under a Trending hero still: title logo (or title text),
 * provider logos, movie/TV badge, year, the four rating groups, synopsis,
 * and optionally page dots. Shared by the desktop hero (HeroRow) and the
 * trending screensaver (TrendingSaver), which used to carry two copies
 * of this whole block.
 *
 * The two callers differ in three places, kept as parameters:
 * - [logoScale]: the desktop hero shrinks the logo toward the bottom-left
 *   while the trailer plays; the screensaver always uses 1f.
 * - [infoVisible] / [overviewAlpha] / [overviewVisible]: the desktop hero
 *   folds the info away while the trailer plays and fades the synopsis
 *   with focus; the screensaver always shows everything.
 * - [showTrailerHint] / [dotsTotal] / [dotsIndex]: screensaver only --
 *   the "press OK to play the trailer" hint under the synopsis, and the
 *   page dots. The desktop hero shows neither.
 */
@Composable
fun HeroInfo(
    item: TmdbItem,
    modifier: Modifier = Modifier,
    logoScale: Float = 1f,
    infoVisible: Boolean = true,
    overviewAlpha: Float = 1f,
    overviewVisible: Boolean = true,
    showTrailerHint: Boolean = false,
    dotsTotal: Int = 0,
    dotsIndex: Int = 0,
) {
    var titleLogo by remember(item.logoUrl) {
        mutableStateOf(
            item.logoUrl.takeIf { it.isNotBlank() }?.let { TitleLogos.peek(it)?.asImageBitmap() },
        )
    }
    LaunchedEffect(item.logoUrl) {
        if (item.logoUrl.isBlank() || titleLogo != null) return@LaunchedEffect
        val bmp = withContext(Dispatchers.IO) { TitleLogos.load(item.logoUrl) }
        if (bmp != null) titleLogo = bmp.asImageBitmap()
    }

    var providerLogos by remember(item.providerUrls) { mutableStateOf<List<ImageBitmap>>(emptyList()) }
    LaunchedEffect(item.providerUrls) {
        val urls = item.providerUrls
        if (urls.isEmpty()) return@LaunchedEffect
        val bmps = withContext(Dispatchers.IO) {
            urls.mapNotNull { ProviderLogos.load(it)?.asImageBitmap() }
        }
        providerLogos = bmps
    }

    Column(modifier) {
        // The logo alone survives playback: it shrinks toward its own
        // bottom-left corner while the rest of the info folds away.
        Box(
            Modifier.graphicsLayer(
                scaleX = logoScale,
                scaleY = logoScale,
                transformOrigin = TransformOrigin(0f, 1f),
            ),
        ) {
            val logo = titleLogo
            if (logo != null) {
                Image(
                    bitmap = logo,
                    contentDescription = null,
                    contentScale = ContentScale.Fit,
                    alignment = Alignment.CenterStart,
                    modifier = Modifier.sizeIn(maxWidth = 390.dp, maxHeight = 135.dp),
                )
            } else {
                BasicText(
                    item.title,
                    style = Type.LargeTitle.copy(shadow = HeroTitleShadow),
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        // Everything except the logo goes away while the trailer plays.
        AnimatedVisibility(
            visible = infoVisible,
            enter = fadeIn(tween(400, easing = Motion.Ease)) + expandVertically(tween(400, easing = Motion.Ease), clip = false),
            exit = fadeOut(tween(250, easing = Motion.Ease)) + shrinkVertically(tween(400, easing = Motion.Ease), clip = false),
        ) {
            Column {
                Spacer(Modifier.height(8.dp))
                Row(verticalAlignment = Alignment.CenterVertically) {
                    val providers = providerLogos
                    if (providers.isNotEmpty()) {
                        Row(
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(6.dp),
                        ) {
                            val shown = providers.take(9)
                            for (bmp in shown) {
                                val ratio = if (bmp.height > 0) bmp.width.toFloat() / bmp.height.toFloat() else 1f
                                Image(
                                    bitmap = bmp,
                                    contentDescription = null,
                                    contentScale = ContentScale.Fit,
                                    modifier = Modifier.height(18.dp).aspectRatio(ratio),
                                )
                            }
                            if (providers.size > shown.size) {
                                BasicText("+${providers.size - shown.size}", style = Type.Callout.copy(shadow = HeroTextShadow))
                            }
                        }
                        Spacer(Modifier.width(8.dp))
                    }
                    val metaStyle = Type.Callout.copy(color = Palette.Label, shadow = HeroTextShadow)
                    Box(
                        Modifier
                            .clip(RoundedCornerShape(6.dp))
                            .background(Color.Black.copy(alpha = 0.36f))
                            .padding(horizontal = 8.dp, vertical = 3.dp),
                    ) {
                        BasicText(
                            stringResource(if (item.mediaType == "movie") R.string.hero_movie else R.string.hero_tv),
                            style = Type.Caption.copy(color = Palette.Label, shadow = HeroTextShadow),
                        )
                    }
                    if (item.genres.isNotEmpty()) {
                        Spacer(Modifier.width(8.dp))
                        BasicText("·", style = metaStyle)
                        Spacer(Modifier.width(8.dp))
                        BasicText(item.genres, style = metaStyle)
                    }
                    Spacer(Modifier.width(8.dp))
                    BasicText("·", style = metaStyle)
                    Spacer(Modifier.width(8.dp))
                    if (item.year.isNotEmpty()) {
                        BasicText(item.year, style = metaStyle)
                        Spacer(Modifier.width(8.dp))
                        BasicText("·", style = metaStyle)
                        Spacer(Modifier.width(8.dp))
                    }
                    if (com.acplus.tv.settings.AerialSettings.isChinaMode) {
                        if (item.voteAverage > 0.0) {
                            HeroRatingIcon(R.drawable.ic_rating_douban)
                            Spacer(Modifier.width(4.dp))
                            BasicText(formatRating(item.voteAverage), style = metaStyle)
                        }
                    } else {
                        HeroRatingIcon(R.drawable.ic_rating_tmdb)
                        Spacer(Modifier.width(4.dp))
                        BasicText(formatRating(item.voteAverage), style = metaStyle)
                    }
                    val imdb = item.imdbRating
                    if (imdb.isNotBlank()) {
                        Spacer(Modifier.width(8.dp))
                        BasicText("·", style = metaStyle)
                        Spacer(Modifier.width(8.dp))
                        HeroRatingIcon(R.drawable.ic_rating_imdb)
                        Spacer(Modifier.width(4.dp))
                        BasicText(imdb, style = metaStyle)
                    }
                    if (item.rtPercent >= 0) {
                        Spacer(Modifier.width(8.dp))
                        BasicText("·", style = metaStyle)
                        Spacer(Modifier.width(8.dp))
                        HeroRatingIcon(Ratings.rtCriticIcon(item.rtState, item.rtPercent))
                        Spacer(Modifier.width(4.dp))
                        BasicText(item.rtPercent.toString() + "%", style = metaStyle)
                    }
                    if (item.rtAudiencePercent >= 0) {
                        Spacer(Modifier.width(8.dp))
                        BasicText("·", style = metaStyle)
                        Spacer(Modifier.width(8.dp))
                        HeroRatingIcon(Ratings.rtAudienceIcon(item.rtAudienceState, item.rtAudiencePercent))
                        Spacer(Modifier.width(4.dp))
                        BasicText(item.rtAudiencePercent.toString() + "%", style = metaStyle)
                    }
                    if (item.traktRating >= 0.0) {
                        Spacer(Modifier.width(8.dp))
                        BasicText("·", style = metaStyle)
                        Spacer(Modifier.width(8.dp))
                        HeroRatingIcon(R.drawable.ic_rating_trakt)
                        Spacer(Modifier.width(4.dp))
                        BasicText(formatRating(item.traktRating), style = metaStyle)
                    }
                }
                if (item.overview.isNotEmpty() && overviewVisible) {
                    Spacer(Modifier.height(6.dp))
                    BasicText(
                        item.overview,
                        style = Type.Body.copy(
                            color = Palette.Label.copy(alpha = 0.92f * overviewAlpha),
                            shadow = Shadow(
                                color = Color.Black.copy(alpha = 0.90f * overviewAlpha),
                                offset = Offset(0f, 2f),
                                blurRadius = 8f,
                            ),
                        ),
                    )
                }
                // The hint lives outside the synopsis block: an item with an
                // empty synopsis still shows it, or the screensaver gives no
                // hint that OK plays the trailer.
                if (showTrailerHint) {
                    Spacer(Modifier.height(6.dp))
                    BasicText(
                        stringResource(R.string.trailer_hint),
                        style = Type.Callout.copy(color = Palette.Label, shadow = HeroTextShadow),
                    )
                }
            }
        }
        if (dotsTotal > 0) {
            Spacer(Modifier.height(12.dp))
            HeroDots(dotsTotal, dotsIndex)
        }
    }
}

/**
 * The page dots under a Trending hero still: one dot per slide, the current
 * one full white, the rest dimmed. Shared by the desktop hero (HomeScreen)
 * and the trending screensaver (HeroInfo), which used to carry two copies.
 */
@Composable
internal fun HeroDots(total: Int, index: Int, modifier: Modifier = Modifier) {
    Row(modifier, verticalAlignment = Alignment.CenterVertically) {
        for (i in 0 until total) {
            key(i) {
                if (i > 0) Spacer(Modifier.width(5.dp))
                val dotAlpha by animateFloatAsState(
                    targetValue = if (i == index) 1f else 0.35f,
                    animationSpec = tween(250),
                    label = "hero-dot-alpha",
                )
                Box(
                    Modifier.size(5.dp)
                        .clip(CircleShape)
                        .background(Color.White.copy(alpha = dotAlpha)),
                )
            }
        }
    }
}

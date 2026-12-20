package com.acplus.tv.ui.home

import android.graphics.Matrix
import android.net.Uri
import android.util.Log
import android.view.TextureView
import android.view.ViewGroup
import androidx.annotation.OptIn
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.text.BasicText
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Shadow
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.media3.common.MediaItem
import androidx.media3.common.PlaybackException
import androidx.media3.common.Player
import androidx.media3.common.VideoSize
import androidx.media3.common.util.UnstableApi
import androidx.media3.datasource.DefaultHttpDataSource
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.exoplayer.dash.DashMediaSource
import androidx.media3.exoplayer.dash.manifest.DashManifestParser
import androidx.media3.exoplayer.source.MergingMediaSource
import androidx.media3.exoplayer.source.ProgressiveMediaSource
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

private const val NATIVE_TAG = "TrailerNative"

@OptIn(UnstableApi::class)
@Composable
internal fun NativeTrailerPlayer(
    trailerKey: String,
    originalLanguage: String = "",
    modifier: Modifier = Modifier,
    muted: Boolean = true,
    paused: Boolean = false,
    backgrounded: Boolean = false,
    onPlayingChanged: (Boolean) -> Unit = {},
    onEnded: () -> Unit = {},
    onFailed: () -> Unit = {},
) {
    val context = LocalContext.current
    var stream by remember { mutableStateOf<TrailerStream?>(null) }
    var playing by remember { mutableStateOf(false) }
    var hasPlayed by remember { mutableStateOf(false) }
    var activeSubtitle by remember { mutableStateOf("") }
    var videoW by remember { mutableIntStateOf(0) }
    var videoH by remember { mutableIntStateOf(0) }

    val latestPlayingChanged = rememberUpdatedState(onPlayingChanged)
    val latestEnded = rememberUpdatedState(onEnded)
    val latestFailed = rememberUpdatedState(onFailed)
    val latestPlaying = rememberUpdatedState(playing)

    val playerAlpha by animateFloatAsState(
        targetValue = if (hasPlayed) 1f else 0.001f,
        animationSpec = tween(durationMillis = 900),
        label = "trailer-native-alpha",
    )

    val exoPlayer = remember(context) {
        ExoPlayer.Builder(context).build().apply {
            repeatMode = Player.REPEAT_MODE_OFF
        }
    }
    var textureView by remember { mutableStateOf<TextureView?>(null) }

    fun applyCenterCrop(tv: TextureView, vw: Int, vh: Int) {
        if (vw <= 0 || vh <= 0 || tv.width <= 0 || tv.height <= 0) return
        val viewRatio = tv.width.toFloat() / tv.height.toFloat()
        val videoRatio = vw.toFloat() / vh.toFloat()
        val sx: Float
        val sy: Float
        if (videoRatio > viewRatio) {
            sx = videoRatio / viewRatio
            sy = 1f
        } else {
            sx = 1f
            sy = viewRatio / videoRatio
        }
        val matrix = Matrix().apply {
            setScale(sx, sy, tv.width / 2f, tv.height / 2f)
        }
        tv.setTransform(matrix)
    }

    // Extract YouTube direct streams off the main thread (or resolve direct China-mode MP4 streams).
    LaunchedEffect(trailerKey, originalLanguage) {
        if (trailerKey.startsWith("cn:") || trailerKey.startsWith("url:") || trailerKey.startsWith("bili:") || trailerKey.startsWith("douban:")) {
            val direct = withContext(Dispatchers.IO) {
                com.acplus.tv.tmdb.DoubanChinaSource.resolvePlayableTrailer(trailerKey)
            }
            if (direct == null) {
                Log.w(NATIVE_TAG, "china trailer resolve failed key=$trailerKey")
                latestFailed.value()
                return@LaunchedEffect
            }
            Log.d(NATIVE_TAG, "china direct stream key=$trailerKey")
            val headers = HashMap<String, String>()
            if (direct.referer.isNotBlank()) headers["Referer"] = direct.referer
            if (direct.cookie.isNotBlank()) headers["Cookie"] = direct.cookie
            val dsFactory = DefaultHttpDataSource.Factory()
                .setUserAgent(direct.userAgent)
                .setDefaultRequestProperties(headers)
                .setAllowCrossProtocolRedirects(true)
                .setConnectTimeoutMs(8_000)
                .setReadTimeoutMs(10_000)
            val progFactory = ProgressiveMediaSource.Factory(dsFactory)
            val videoSource = progFactory.createMediaSource(MediaItem.fromUri(Uri.parse(direct.url)))
            val mediaSource = if (direct.audioUrl.isNotBlank()) {
                val audioSource = progFactory.createMediaSource(MediaItem.fromUri(Uri.parse(direct.audioUrl)))
                MergingMediaSource(videoSource, audioSource)
            } else {
                videoSource
            }
            exoPlayer.setMediaSource(mediaSource)
            exoPlayer.volume = if (muted) 0f else 1f
            exoPlayer.playWhenReady = !paused && !backgrounded
            exoPlayer.prepare()
            return@LaunchedEffect
        }
        Log.d(NATIVE_TAG, "extract start key=$trailerKey origLang=$originalLanguage")
        val extracted = withContext(Dispatchers.IO) {
            YouTubeExtractor.extract(trailerKey, originalLanguage)
        }
        if (extracted == null) {
            Log.w(NATIVE_TAG, "extract failed key=$trailerKey")
            latestFailed.value()
            return@LaunchedEffect
        }
        stream = extracted
        val dsFactory = DefaultHttpDataSource.Factory()
            .setUserAgent(extracted.userAgent)
            .setAllowCrossProtocolRedirects(true)
            .setConnectTimeoutMs(8_000)
            .setReadTimeoutMs(10_000)
        val mediaSource = extracted.dashMpdXml?.let { mpd ->
            runCatching {
                val manifest = DashManifestParser().parse(Uri.EMPTY, mpd.byteInputStream(Charsets.UTF_8))
                DashMediaSource.Factory(dsFactory).createMediaSource(manifest)
            }.onFailure {
                Log.w(NATIVE_TAG, "DASH MPD parse failed, falling back to direct: ${it.message}")
            }.getOrNull()
        } ?: run {
            val progFactory = ProgressiveMediaSource.Factory(dsFactory)
            val videoSource = progFactory.createMediaSource(MediaItem.fromUri(Uri.parse(extracted.videoUrl)))
            if (extracted.audioUrl != null) {
                val audioSource = progFactory.createMediaSource(MediaItem.fromUri(Uri.parse(extracted.audioUrl)))
                MergingMediaSource(videoSource, audioSource)
            } else {
                videoSource
            }
        }
        exoPlayer.setMediaSource(mediaSource)
        exoPlayer.volume = if (muted) 0f else 1f
        exoPlayer.playWhenReady = !paused && !backgrounded
        exoPlayer.prepare()
    }

    // Sync mute / pause / background state.
    LaunchedEffect(muted, paused, backgrounded, hasPlayed) {
        exoPlayer.volume = if (muted) 0f else 1f
        exoPlayer.playWhenReady = when {
            backgrounded -> false
            paused -> !hasPlayed // let initial load start muted, pause once started
            else -> true
        }
    }

    // Poll current position to display matching caption cue.
    val captionsOn = com.acplus.tv.settings.AerialSettings.trailerCaptions
    LaunchedEffect(stream, playing, paused, backgrounded, captionsOn) {
        val cues = stream?.cues.orEmpty()
        if (!captionsOn || cues.isEmpty() || !playing || paused || backgrounded) {
            if (!playing || !captionsOn) activeSubtitle = ""
            return@LaunchedEffect
        }
        while (true) {
            val pos = exoPlayer.currentPosition
            val line = cues.firstOrNull { pos in it.startMs..it.endMs }?.text.orEmpty()
            if (line != activeSubtitle) activeSubtitle = line
            delay(150)
        }
    }

    DisposableEffect(exoPlayer) {
        val listener = object : Player.Listener {
            override fun onRenderedFirstFrame() {
                Log.d(NATIVE_TAG, "first frame key=$trailerKey")
                hasPlayed = true
                if (!playing) {
                    playing = true
                    latestPlayingChanged.value(true)
                }
            }

            override fun onIsPlayingChanged(isPlaying: Boolean) {
                if (isPlaying && !playing) {
                    playing = true
                    latestPlayingChanged.value(true)
                } else if (!isPlaying && playing && exoPlayer.playbackState != Player.STATE_BUFFERING) {
                    playing = false
                    latestPlayingChanged.value(false)
                }
            }

            override fun onPlaybackStateChanged(playbackState: Int) {
                if (playbackState == Player.STATE_ENDED) {
                    Log.d(NATIVE_TAG, "ended key=$trailerKey")
                    playing = false
                    activeSubtitle = ""
                    latestPlayingChanged.value(false)
                    latestEnded.value()
                }
            }

            override fun onVideoSizeChanged(size: VideoSize) {
                videoW = size.width
                videoH = size.height
                Log.i(NATIVE_TAG, "videoSize key=$trailerKey ${videoW}x${videoH}")
                textureView?.let { applyCenterCrop(it, videoW, videoH) }
            }

            override fun onPlayerError(error: PlaybackException) {
                Log.w(NATIVE_TAG, "player error key=$trailerKey: ${error.errorCodeName} ${error.message}")
                playing = false
                latestPlayingChanged.value(false)
                latestFailed.value()
            }
        }
        exoPlayer.addListener(listener)
        onDispose {
            Log.d(NATIVE_TAG, "dispose key=$trailerKey playing=${latestPlaying.value}")
            exoPlayer.removeListener(listener)
            textureView?.let { exoPlayer.clearVideoTextureView(it) }
            textureView = null
            exoPlayer.release()
            if (latestPlaying.value) {
                playing = false
                latestPlayingChanged.value(false)
            }
        }
    }

    Box(
        modifier = modifier
            .fillMaxSize()
            .graphicsLayer { alpha = playerAlpha },
    ) {
        AndroidView(
            factory = { ctx ->
                TextureView(ctx).apply {
                    layoutParams = ViewGroup.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT,
                    )
                    isOpaque = false
                    addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
                        applyCenterCrop(this@apply, videoW, videoH)
                    }
                    textureView = this
                    exoPlayer.setVideoTextureView(this)
                }
            },
            modifier = Modifier.fillMaxSize(),
        )
        if (com.acplus.tv.settings.AerialSettings.trailerCaptions && activeSubtitle.isNotEmpty() && hasPlayed) {
            BasicText(
                text = activeSubtitle,
                style = TextStyle(
                    color = Color.White,
                    fontSize = 18.sp,
                    fontWeight = FontWeight.Medium,
                    textAlign = TextAlign.Center,
                    shadow = Shadow(
                        color = Color(0xE6000000),
                        offset = Offset(0f, 2f),
                        blurRadius = 6f,
                    ),
                ),
                modifier = Modifier
                    .align(Alignment.BottomCenter)
                    .padding(start = 80.dp, end = 80.dp, bottom = 156.dp),
            )
        }
    }
}

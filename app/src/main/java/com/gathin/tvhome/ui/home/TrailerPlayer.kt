package com.gathin.tvhome.ui.home

import android.annotation.SuppressLint
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.ViewGroup
import android.webkit.ConsoleMessage
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebView
import android.webkit.WebViewClient
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.viewinterop.AndroidView

// Plays a YouTube trailer inline in the hero, muted, via the IFrame API.
// The WebView stays invisible until the player reports PLAYING, so a failed
// load never flashes black over the still image.
// Diagnostics: every stage logs to logcat under tag "TrailerPlayer" so a
// no-show can be told apart (API script not loading / player error /
// autoplay blocked) instead of guessed at.
private const val TAG = "TrailerPlayer"

private class TrailerBridge(
    private val onPlayingAction: () -> Unit,
    private val onPausedAction: () -> Unit,
    private val onEndedAction: () -> Unit,
    private val onErrorAction: (Int) -> Unit,
    private val onReadyAction: () -> Unit,
) {
    private val mainHandler = Handler(Looper.getMainLooper())

    @JavascriptInterface
    fun onPlaying() {
        Log.d(TAG, "JS: PLAYING")
        mainHandler.post { onPlayingAction() }
    }

    @JavascriptInterface
    fun onPaused() {
        Log.d(TAG, "JS: PAUSED")
        mainHandler.post { onPausedAction() }
    }

    @JavascriptInterface
    fun onEnded() {
        Log.d(TAG, "JS: ENDED")
        mainHandler.post { onEndedAction() }
    }

    @JavascriptInterface
    fun onReady() {
        Log.d(TAG, "JS: onReady (calling playVideo)")
        mainHandler.post { onReadyAction() }
    }

    @JavascriptInterface
    fun onError(code: Int) {
        Log.d(TAG, "JS: onError code=$code")
        mainHandler.post { onErrorAction(code) }
    }
}

private class WebViewHolder(var view: WebView? = null)

private fun trailerHtml(key: String, muted: Boolean): String {
    val safeKey = key.filter { it.isLetterOrDigit() || it == '-' || it == '_' }
    val muteVar = if (muted) 1 else 0
    return """
        <!DOCTYPE html><html><head><meta charset="utf-8"><style>
        html,body{margin:0;padding:0;background:#000;width:100%;height:100%;overflow:hidden}
        #p{position:absolute;left:0;top:0;width:100%;height:100%}
        </style></head><body><div id="p"></div>
        <script src="https://www.youtube.com/iframe_api"></script>
        <script>
        var player;
        var captionPicked = false;
        // Caption priority (user, 2026-12-07): official Simplified Chinese,
        // official Traditional Chinese, the default-language track
        // auto-translated to Simplified Chinese, then English. "Official"
        // is a track uploaded by the channel, not an auto-generated ('asr')
        // one. The default language is the video's spoken language: the
        // auto-generated track's language, since it is transcribed from
        // the audio. Pick once, when playback starts (or when the captions
        // module finishes loading, whichever is later); the tracklist is
        // empty until then, and there is no polling. cc_lang_pref alone
        // takes only one language, so it can never walk this chain. The
        // auto-translate request uses the undocumented setOption form with
        // a translationLanguage; the player ignores it if unsupported, so
        // it can never break playback, but whether translated captions
        // actually appear must be verified on the TV.
        function pickCaptionTrack() {
          if (captionPicked) return;
          try {
            var tracks = player.getOption('captions', 'tracklist');
            if (!tracks || !tracks.length) return;
            var t = findTrack(tracks, ['zh-CN', 'zh-Hans', 'zh-SG', 'zh'], true)
              || findTrack(tracks, ['zh-TW', 'zh-Hant', 'zh-HK', 'zh-MO'], true);
            if (t) {
              player.setOption('captions', 'track', {languageCode: t.languageCode});
              captionPicked = true;
              return;
            }
            var src = defaultTrack(tracks);
            if (src) {
              var opt = {languageCode: src.languageCode, translationLanguage: {languageCode: 'zh-Hans', languageName: 'Chinese (Simplified)'}};
              if (src.kind) { opt.kind = src.kind; }
              player.setOption('captions', 'track', opt);
              captionPicked = true;
              return;
            }
            t = findTrack(tracks, ['en'], true) || findTrack(tracks, ['en'], false);
            if (t) {
              player.setOption('captions', 'track', {languageCode: t.languageCode});
              captionPicked = true;
              return;
            }
          } catch (e) {}
        }
        // First track whose language matches one of langs (exact, or the
        // wanted code as the prefix before a '-': 'en-US' is English).
        // manualOnly skips auto-generated ('asr') tracks.
        function findTrack(tracks, langs, manualOnly) {
          for (var i = 0; i < langs.length; i++) {
            for (var j = 0; j < tracks.length; j++) {
              if (manualOnly && tracks[j].kind === 'asr') continue;
              if (matchLang(tracks[j].languageCode, langs[i])) return tracks[j];
            }
          }
          return null;
        }
        // The track in the video's own spoken language, for translation:
        // the manual captions in that language, else the auto-generated
        // track itself. Returns null when the original language cannot be
        // told (several manual tracks, no auto-generated one): the caller
        // then falls through to English instead of translating the wrong
        // language.
        function defaultTrack(tracks) {
          var asr = null;
          var manual = [];
          for (var j = 0; j < tracks.length; j++) {
            if (tracks[j].kind === 'asr') { if (!asr) asr = tracks[j]; }
            else manual.push(tracks[j]);
          }
          if (asr) {
            for (var j = 0; j < manual.length; j++) {
              if (matchLang(manual[j].languageCode, asr.languageCode)) return manual[j];
            }
            return asr;
          }
          return manual.length === 1 ? manual[0] : null;
        }
        // A track reported as e.g. 'en-US' is the same language as 'en':
        // match the wanted code exactly, or as the prefix before a '-'.
        function matchLang(code, want) {
          return !!code && (code === want || code.indexOf(want + '-') === 0);
        }
        function onYouTubeIframeAPIReady() {
          player = new YT.Player('p', {
            videoId: '$safeKey',
            playerVars: {autoplay:1, mute:$muteVar, controls:0, disablekb:1, fs:0, iv_load_policy:3, modestbranding:1, playsinline:1, rel:0, cc_load_policy:1, cc_lang_pref:'zh-CN', hl:'zh-CN'},
            events: {
              onReady: function(e){ TrailerBridge.onReady(); e.target.playVideo(); player.loadModule('captions'); },
              onApiChange: function(e){ pickCaptionTrack(); },
              onStateChange: function(e){
                if(e.data === YT.PlayerState.PLAYING){ TrailerBridge.onPlaying(); pickCaptionTrack(); }
                else if(e.data === YT.PlayerState.PAUSED){ TrailerBridge.onPaused(); }
                else if(e.data === YT.PlayerState.ENDED){ TrailerBridge.onEnded(); }
              },
              onError: function(e){ TrailerBridge.onError(e.data); }
            }
          });
        }
        </script></body></html>
    """.trimIndent()
}

@SuppressLint("SetJavaScriptEnabled")
@Composable
internal fun TrailerPlayer(
    trailerKey: String,
    modifier: Modifier = Modifier,
    muted: Boolean = true,
    // Paused when the user is deep in the app grid (2nd row and below):
    // the hero has scrolled away, so the video stops in place and resumes
    // on return. On the 1st app row (dock) the hero is still visible, so
    // the video keeps playing, only muted -- it is NOT paused there.
    paused: Boolean = false,
    onPlayingChanged: (Boolean) -> Unit = {},
    onEnded: () -> Unit = {},
) {
    // The WebView stays invisible until the video has actually started
    // (hasPlayed), then fades in over 900ms. Before PLAYING the still
    // underneath stays on screen, so a failed load never flashes black
    // over it. Keep `playing` for logging.
    var playing by remember { mutableStateOf(false) }
    // Latches on the first PLAYING: the still stays on screen until the
    // video has actually started, then the video fades in over it. Unlike
    // `playing`, this never goes back to false on pause, so a paused video
    // stays visible instead of dropping back to the still.
    var hasPlayed by remember { mutableStateOf(false) }
    val webViewAlpha by animateFloatAsState(
        targetValue = if (hasPlayed) 1f else 0f,
        animationSpec = tween(durationMillis = 900),
        label = "trailer-webview-alpha",
    )
    val holder = remember { WebViewHolder() }
    // The factory below runs once; keep the callbacks fresh so a parent
    // recomposition never leaves the bridge calling a stale lambda.
    val latestPlayingChanged = rememberUpdatedState(onPlayingChanged)
    val latestEnded = rememberUpdatedState(onEnded)
    val latestMuted = rememberUpdatedState(muted)
    // The dispose log below runs once and would otherwise read the `playing`
    // value captured at first composition (always false).
    val latestPlaying = rememberUpdatedState(playing)
    // The player is only mute-toggleable once its JS object exists. Focus
    // changes before that are covered by the playerVars mute above; later
    // ones go through evaluateJavascript below.
    var playerReady by remember { mutableStateOf(false) }
    // Focus state drives sound and playback. Runs on every focus change
    // (and once when the player becomes ready) so both always match where
    // the focus is right now.
    // - Hero focused: play with sound (unMute + play).
    // - 1st app row (dock): keep playing, only muted (mute + play).
    // - 2nd row and below (paused): stop in place (pause) and resume on
    //   return instead of reloading. A paused video is silent on its own,
    //   so no separate mute() is needed on the pause side.
    // Only pause once the video has actually started (hasPlayed). Pausing
    // during load stops it ever reaching PLAYING: the player sits at
    // onReady, never plays, and every rebuild starts the slow load over.
    // While still loading in the grid, mute() keeps it silent until it
    // starts and this effect pauses it.
    LaunchedEffect(muted, paused, playerReady, hasPlayed) {
        if (!playerReady) return@LaunchedEffect
        val js = when {
            paused -> if (hasPlayed) "player.pauseVideo();" else "player.mute();"
            muted -> "player.mute(); player.playVideo();"
            else -> "player.unMute(); player.playVideo();"
        }
        holder.view?.evaluateJavascript(js, null)
    }
    DisposableEffect(Unit) {
        onDispose {
            Log.d(TAG, "dispose key=$trailerKey playing=${latestPlaying.value}")
            holder.view?.stopLoading()
            holder.view?.destroy()
            holder.view = null
        }
    }
    // The still underneath stays visible until the video has actually
    // started (hasPlayed): the WebView loads invisibly behind it, then
    // fades in the moment PLAYING fires, so there is no black flash and
    // no fixed 1s / 3.5s guess for how long loading takes.
    Box(
        modifier = modifier.fillMaxSize()
            .graphicsLayer { alpha = webViewAlpha },
    ) {
        AndroidView(
            factory = { context ->
                Log.d(TAG, "create WebView key=$trailerKey")
                WebView(context).apply {
                    layoutParams = ViewGroup.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT,
                        ViewGroup.LayoutParams.MATCH_PARENT,
                    )
                    setBackgroundColor(android.graphics.Color.BLACK)
                    isFocusable = false
                    isFocusableInTouchMode = false
                    settings.javaScriptEnabled = true
                    settings.domStorageEnabled = true
                    settings.mediaPlaybackRequiresUserGesture = false
                    webChromeClient = object : WebChromeClient() {
                        override fun onConsoleMessage(msg: ConsoleMessage): Boolean {
                            Log.d(
                                TAG,
                                "console [${msg.messageLevel()}] ${msg.message()} " +
                                    "(${msg.sourceId()}:${msg.lineNumber()})",
                            )
                            return true
                        }
                    }
                    webViewClient = object : WebViewClient() {
                        override fun onPageFinished(view: WebView, url: String) {
                            Log.d(TAG, "onPageFinished url=$url")
                        }

                        @Deprecated("Deprecated in Java")
                        override fun onReceivedError(
                            view: WebView,
                            errorCode: Int,
                            description: String,
                            failingUrl: String,
                        ) {
                            Log.d(
                                TAG,
                                "onReceivedError url=$failingUrl " +
                                    "code=$errorCode desc=$description",
                            )
                        }
                    }
                    addJavascriptInterface(
                        TrailerBridge(
                            onPlayingAction = {
                                // Debounce: the player re-fires PLAYING on
                                // every buffer refill; only the false->true
                                // edge matters (and it keeps the logcat usable).
                                Log.d(TAG, "bridge onPlaying playing=$playing")
                                hasPlayed = true
                                if (!playing) {
                                    playing = true
                                    latestPlayingChanged.value(true)
                                }
                            },
                            onPausedAction = {
                                if (playing) {
                                    playing = false
                                    latestPlayingChanged.value(false)
                                }
                            },
                            onEndedAction = {
                                if (playing) {
                                    playing = false
                                    latestPlayingChanged.value(false)
                                }
                                // Ignore ENDED if the video never actually
                                // played (e.g. it errored with 150 before
                                // starting). A failed embed must not advance
                                // the slide, or every trailer errors in turn
                                // and the slide spins through the whole list.
                                if (hasPlayed) {
                                    latestEnded.value()
                                }
                            },
                            onErrorAction = { code ->
                                Log.d(TAG, "bridge onError code=$code")
                                // An error mid-play must clear `playing` like
                                // pause/end do, or the hero rotation stalls
                                // and the dock stays in its trailer state.
                                if (playing) {
                                    playing = false
                                    latestPlayingChanged.value(false)
                                }
                            },
                            onReadyAction = {
                                playerReady = true
                            },
                        ),
                        "TrailerBridge",
                    )
                    holder.view = this
                    // Base URL is the app's own identity, NOT youtube.com:
                    // loadDataWithBaseURL("https://www.youtube.com") makes the
                    // page claim to be YouTube itself, and YouTube rejects the
                    // embed with error 152. The Referer then identifies this
                    // app as the embedder, which YouTube accepts.
                    loadDataWithBaseURL(
                        "https://com.gathin.slimtv/",
                        trailerHtml(trailerKey, latestMuted.value),
                        "text/html",
                        "UTF-8",
                        null,
                    )
                }
            },
            modifier = Modifier.fillMaxSize(),
            onRelease = { it.stopLoading() },
        )
    }
}

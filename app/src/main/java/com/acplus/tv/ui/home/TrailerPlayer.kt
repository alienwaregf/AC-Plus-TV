package com.acplus.tv.ui.home

import android.annotation.SuppressLint
import android.content.Context
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.util.Log
import android.view.ViewGroup
import android.webkit.ConsoleMessage
import android.webkit.CookieManager
import android.webkit.JavascriptInterface
import android.webkit.WebChromeClient
import android.webkit.WebSettings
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
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.viewinterop.AndroidView
import com.acplus.tv.settings.AerialSettings
import com.acplus.tv.settings.TmdbLanguage
import kotlinx.coroutines.delay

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
    @Volatile private var disposed = false

    fun dispose() {
        disposed = true
        mainHandler.removeCallbacksAndMessages(null)
    }

    @JavascriptInterface
    fun onPlaying() {
        Log.d(TAG, "JS: PLAYING")
        mainHandler.post { if (!disposed) onPlayingAction() }
    }

    @JavascriptInterface
    fun onPaused() {
        Log.d(TAG, "JS: PAUSED")
        mainHandler.post { if (!disposed) onPausedAction() }
    }

    @JavascriptInterface
    fun onEnded() {
        Log.d(TAG, "JS: ENDED")
        mainHandler.post { if (!disposed) onEndedAction() }
    }

    @JavascriptInterface
    fun onReady() {
        Log.d(TAG, "JS: onReady (calling playVideo)")
        mainHandler.post { if (!disposed) onReadyAction() }
    }

    @JavascriptInterface
    fun onError(code: Int) {
        Log.d(TAG, "JS: onError code=$code")
        mainHandler.post { if (!disposed) onErrorAction(code) }
    }
}

private class WebViewHolder(var view: WebView? = null)

private data class CaptionLangSpec(
    val prefPrimary: String,
    val prefSecondary: String,
    val prefExact: String,
    val transCodes: String,
    val fallbackTransCode: String,
    val fallbackTransName: String,
)

private fun trailerHtml(
    key: String,
    originalLanguage: String,
    muted: Boolean,
    captionLang: TmdbLanguage,
    captionsEnabled: Boolean,
): String {
    val safeKey = key.filter { it.isLetterOrDigit() || it == '-' || it == '_' }
    val safeOrigLang = originalLanguage.filter { it.isLetterOrDigit() || it == '-' || it == '_' }
    val wantUnmute = if (!muted) "true" else "false"
    val wantCaptions = if (captionsEnabled) "true" else "false"
    val ccPolicy = if (captionsEnabled) 1 else 0
    val (prefPrimary, prefSecondary, prefExact, transCodes, fallbackTransCode, fallbackTransName) = when (captionLang) {
        TmdbLanguage.ZhHans -> CaptionLangSpec(
            "['zh-CN', 'zh-Hans', 'zh-SG']",
            "['zh-TW', 'zh-Hant', 'zh-HK', 'zh-MO']",
            "['zh']",
            "['zh-Hans', 'zh-CN']",
            "zh-Hans",
            "Chinese (Simplified)",
        )
        TmdbLanguage.ZhHant -> CaptionLangSpec(
            "['zh-TW', 'zh-Hant', 'zh-HK', 'zh-MO']",
            "['zh-CN', 'zh-Hans', 'zh-SG']",
            "['zh']",
            "['zh-Hant', 'zh-TW']",
            "zh-Hant",
            "Chinese (Traditional)",
        )
        TmdbLanguage.En -> CaptionLangSpec(
            "['en', 'en-US', 'en-GB']",
            "['en']",
            "['en']",
            "['en']",
            "en",
            "English",
        )
        TmdbLanguage.Ja -> CaptionLangSpec(
            "['ja', 'ja-JP']",
            "['ja']",
            "['ja']",
            "['ja']",
            "ja",
            "Japanese",
        )
        TmdbLanguage.Ko -> CaptionLangSpec(
            "['ko', 'ko-KR']",
            "['ko']",
            "['ko']",
            "['ko']",
            "ko",
            "Korean",
        )
        TmdbLanguage.Ar -> CaptionLangSpec(
            "['ar', 'ar-SA']",
            "['ar']",
            "['ar']",
            "['ar']",
            "ar",
            "Arabic",
        )
    }
    val hlTag = captionLang.tmdbTag
    return """
        <!DOCTYPE html><html><head><meta charset="utf-8"><meta name="referrer" content="origin"><style>
        html,body{margin:0;padding:0;background:#000;width:100%;height:100%;overflow:hidden}
        #p{position:absolute;left:0;top:0;width:100%;height:100%}
        </style></head><body><div id="p"></div>
        <script src="https://www.youtube.com/iframe_api" onerror="TrailerBridge.onError(-1)"></script>
        <script>
        var player;
        var ORIG_LANG = '$safeOrigLang';
        var wantCaptions = $wantCaptions;
        var captionPicked = false;
        var captionRetryScheduled = false;
        function pickTargetTranslationLang(mod) {
          var want = $transCodes;
          try {
            var langs = player.getOption(mod, 'translationLanguages');
            if (langs && langs.length) {
              for (var w = 0; w < want.length; w++) {
                for (var i = 0; i < langs.length; i++) {
                  if (langs[i].languageCode === want[w]) return langs[i];
                }
              }
            }
          } catch (e) {}
          return {languageCode: '$fallbackTransCode', languageName: '$fallbackTransName'};
        }
        function buildTrackOpt(track, translationLang) {
          var opt = {languageCode: track.languageCode};
          if (track.kind) { opt.kind = track.kind; }
          if (track.vss_id) { opt.vss_id = track.vss_id; }
          if (translationLang) { opt.translationLanguage = translationLang; }
          return opt;
        }
        function pickCaptionTrack(force) {
          if (captionPicked && !force) return true;
          try {
            var mod = 'captions';
            var tracks = player.getOption('captions', 'tracklist');
            if (!tracks || !tracks.length) {
              mod = 'cc';
              tracks = player.getOption('cc', 'tracklist');
            }
            if (!tracks || !tracks.length) return false;
            var t = findTrack(tracks, $prefPrimary, true, false)
              || findTrack(tracks, $prefExact, true, true)
              || findTrack(tracks, $prefSecondary, true, false)
              || findTrack(tracks, $prefExact, false, false);
            if (t) {
              player.setOption(mod, 'track', buildTrackOpt(t, null));
              captionPicked = true;
              return true;
            }
            var src = defaultTrack(tracks, ORIG_LANG);
            if (src && src.is_translateable !== false) {
              var targetLang = pickTargetTranslationLang(mod);
              player.setOption(mod, 'track', buildTrackOpt(src, targetLang));
              var cur = player.getOption(mod, 'track');
              if (cur && cur.is_servable !== false) {
                captionPicked = true;
                return true;
              }
            }
            t = findTrack(tracks, ['en'], true, false) || findTrack(tracks, ['en'], false, false) || src;
            if (t) {
              player.setOption(mod, 'track', buildTrackOpt(t, null));
              captionPicked = true;
              return true;
            }
          } catch (e) {}
          return false;
        }
        function scheduleCaptionRetries() {
          if (captionPicked || captionRetryScheduled) return;
          captionRetryScheduled = true;
          try { player.loadModule('captions'); } catch (e) {}
          setTimeout(function(){ if (wantCaptions && !captionPicked) pickCaptionTrack(false); }, 1500);
          setTimeout(function(){ if (wantCaptions && !captionPicked) pickCaptionTrack(false); }, 3500);
        }
        function disableCaptions() {
          try { player.setOption('captions', 'track', {}); } catch (e) {}
          try { player.setOption('cc', 'track', {}); } catch (e) {}
          try { player.unloadModule('captions'); } catch (e) {}
          try { player.unloadModule('cc'); } catch (e) {}
        }
        function findTrack(tracks, langs, manualOnly, exactOnly) {
          for (var i = 0; i < langs.length; i++) {
            for (var j = 0; j < tracks.length; j++) {
              if (manualOnly && tracks[j].kind === 'asr') continue;
              var code = tracks[j].languageCode;
              var hit = exactOnly ? (code === langs[i]) : matchLang(code, langs[i]);
              if (hit) return tracks[j];
            }
          }
          return null;
        }
        function defaultTrack(tracks, origLang) {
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
          if (origLang) {
            for (var j = 0; j < manual.length; j++) {
              if (matchLang(manual[j].languageCode, origLang)) return manual[j];
            }
          }
          return manual.length === 1 ? manual[0] : null;
        }
        function matchLang(code, want) {
          return !!code && (code === want || code.indexOf(want + '-') === 0);
        }
        function onYouTubeIframeAPIReady() {
          player = new YT.Player('p', {
            videoId: '$safeKey',
            playerVars: {autoplay:1, mute:1, enablejsapi:1, controls:0, disablekb:1, fs:0, iv_load_policy:3, modestbranding:1, playsinline:1, rel:0, cc_load_policy:$ccPolicy, cc_lang_pref:'$hlTag', hl:'$hlTag', origin:'https://com.acplus.tv'},
            events: {
              onReady: function(e){
                TrailerBridge.onReady();
                e.target.playVideo();
                if ($wantUnmute) { try { e.target.unMute(); } catch (err) {} }
                if (wantCaptions) {
                  player.loadModule('captions');
                  pickCaptionTrack(false);
                } else {
                  disableCaptions();
                }
              },
              onApiChange: function(){ if (wantCaptions) { pickCaptionTrack(false); } else { disableCaptions(); } },
              onStateChange: function(e){
                if(e.data === YT.PlayerState.PLAYING){
                  TrailerBridge.onPlaying();
                  if (wantCaptions) {
                    if (!pickCaptionTrack(true)) scheduleCaptionRetries();
                  } else {
                    disableCaptions();
                    setTimeout(function(){ if (!wantCaptions) disableCaptions(); }, 800);
                    setTimeout(function(){ if (!wantCaptions) disableCaptions(); }, 2000);
                  }
                }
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

private const val WEBVIEW_FALLBACK_TIMEOUT_MS = 5_500L
private const val MIN_WEBVIEW_MAJOR = 70
private const val MODERN_WEBVIEW_MAJOR = 85
private const val BROKEN_STALL_THRESHOLD = 3
@Volatile private var cachedWebViewMajor: Int = -1
@Volatile private var webViewEverPlayed: Boolean = false
@Volatile private var webViewBroken: Boolean = false
@Volatile private var consecutiveWebViewStalls: Int = 0

internal fun resetWebViewFallbackState() {
    cachedWebViewMajor = -1
    webViewBroken = false
    consecutiveWebViewStalls = 0
}

private fun webViewMajorVersion(context: Context): Int {
    val cached = cachedWebViewMajor
    if (cached >= 0) return cached
    val versionName = runCatching {
        if (Build.VERSION.SDK_INT >= 26) {
            WebView.getCurrentWebViewPackage()?.versionName
        } else {
            val pm = context.packageManager
            listOf(
                "com.google.android.webview",
                "com.android.webview",
                "com.android.chrome",
            ).firstNotNullOfOrNull { pkg ->
                runCatching { pm.getPackageInfo(pkg, 0).versionName }.getOrNull()
            }
        }
    }.getOrNull()
    val major = versionName?.substringBefore('.')?.toIntOrNull() ?: 0
    cachedWebViewMajor = major
    Log.d(TAG, "detected WebView version=$versionName (major=$major)")
    return major
}

@Composable
internal fun TrailerPlayer(
    trailerKey: String,
    originalLanguage: String = "",
    modifier: Modifier = Modifier,
    muted: Boolean = true,
    paused: Boolean = false,
    backgrounded: Boolean = false,
    onPlayingChanged: (Boolean) -> Unit = {},
    onEnded: () -> Unit = {},
    onFallbackLoadingChanged: (Boolean) -> Unit = {},
) {
    val context = LocalContext.current
    val latestFallbackLoading = rememberUpdatedState(onFallbackLoadingChanged)
    val major = remember(trailerKey) { webViewMajorVersion(context) }
    val canTripBroken = major == 0 || major in MIN_WEBVIEW_MAJOR until MODERN_WEBVIEW_MAJOR
    var useNative by remember(trailerKey) {
        val isDirectChina = trailerKey.startsWith("cn:") || trailerKey.startsWith("url:") || trailerKey.startsWith("bili:") || trailerKey.startsWith("douban:")
        val skipWebView = isDirectChina || (major in 1 until MIN_WEBVIEW_MAJOR) || (canTripBroken && webViewBroken)
        if (skipWebView) {
            Log.i(TAG, "direct native ExoPlayer (direct=$isDirectChina, major=$major, broken=$webViewBroken) key=$trailerKey")
        }
        mutableStateOf(skipWebView)
    }
    var fallbackFromTimeout by remember(trailerKey) { mutableStateOf(false) }
    DisposableEffect(trailerKey) {
        onDispose { latestFallbackLoading.value(false) }
    }
    if (useNative) {
        NativeTrailerPlayer(
            trailerKey = trailerKey,
            originalLanguage = originalLanguage,
            modifier = modifier,
            muted = muted,
            paused = paused,
            backgrounded = backgrounded,
            onPlayingChanged = { playing ->
                if (playing) {
                    latestFallbackLoading.value(false)
                    if (fallbackFromTimeout && canTripBroken && !webViewEverPlayed) {
                        fallbackFromTimeout = false
                        consecutiveWebViewStalls++
                        if (consecutiveWebViewStalls >= BROKEN_STALL_THRESHOLD) {
                            webViewBroken = true
                            Log.i(TAG, "WebView marked broken after $consecutiveWebViewStalls confirmed stalls (major=$major)")
                        }
                    }
                }
                onPlayingChanged(playing)
            },
            onEnded = onEnded,
            onFailed = {
                fallbackFromTimeout = false
                latestFallbackLoading.value(false)
            },
        )
    } else {
        WebViewTrailerPlayer(
            trailerKey = trailerKey,
            originalLanguage = originalLanguage,
            modifier = modifier,
            muted = muted,
            paused = paused,
            backgrounded = backgrounded,
            canTripBroken = canTripBroken,
            onPlayingChanged = onPlayingChanged,
            onEnded = onEnded,
            onFallbackToNative = { timedOut ->
                if (!useNative) {
                    Log.i(TAG, "fallback to native ExoPlayer (timedOut=$timedOut) key=$trailerKey")
                    fallbackFromTimeout = timedOut
                    latestFallbackLoading.value(true)
                    useNative = true
                }
            },
        )
    }
}

@SuppressLint("SetJavaScriptEnabled")
@Composable
internal fun WebViewTrailerPlayer(
    trailerKey: String,
    originalLanguage: String = "",
    modifier: Modifier = Modifier,
    muted: Boolean = true,
    paused: Boolean = false,
    backgrounded: Boolean = false,
    canTripBroken: Boolean = false,
    onPlayingChanged: (Boolean) -> Unit = {},
    onEnded: () -> Unit = {},
    onFallbackToNative: (timedOut: Boolean) -> Unit = {},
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
        targetValue = if (hasPlayed) 1f else 0.001f,
        animationSpec = tween(durationMillis = 900),
        label = "trailer-webview-alpha",
    )
    val holder = remember { WebViewHolder() }
    // The factory below runs once; keep the callbacks fresh so a parent
    // recomposition never leaves the bridge calling a stale lambda.
    val latestPlayingChanged = rememberUpdatedState(onPlayingChanged)
    val latestEnded = rememberUpdatedState(onEnded)
    val latestFallback = rememberUpdatedState(onFallbackToNative)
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
    val captionsOn = AerialSettings.trailerCaptions
    LaunchedEffect(captionsOn, playerReady) {
        if (!playerReady) return@LaunchedEffect
        val js = if (captionsOn) {
            "wantCaptions=true; try { player.loadModule('captions'); captionPicked=false; captionRetryScheduled=false; if(!pickCaptionTrack(true)) scheduleCaptionRetries(); } catch(e) {}"
        } else {
            "wantCaptions=false; disableCaptions(); setTimeout(function(){ if(!wantCaptions) disableCaptions(); }, 400);"
        }
        holder.view?.evaluateJavascript(js, null)
    }
    LaunchedEffect(backgrounded) {
        val v = holder.view ?: return@LaunchedEffect
        if (backgrounded) v.onPause() else v.onResume()
    }
    val fellBack = remember { BooleanArray(1) }
    val disposed = remember { BooleanArray(1) }
    fun triggerFallback(reason: String, timedOut: Boolean = false, markBroken: Boolean = false) {
        if (disposed[0] || fellBack[0] || hasPlayed) return
        fellBack[0] = true
        if (markBroken && canTripBroken && !webViewEverPlayed) {
            webViewBroken = true
        }
        Log.i(TAG, "WebView fallback ($reason, broken=$webViewBroken) key=$trailerKey")
        latestFallback.value(timedOut)
    }
    // If WebView fails to start playback within 5.5s while visible and unpaused,
    // fall back to native ExoPlayer before the 8s hero auto-advance fires.
    LaunchedEffect(hasPlayed, paused, backgrounded) {
        if (hasPlayed || paused || backgrounded) return@LaunchedEffect
        delay(WEBVIEW_FALLBACK_TIMEOUT_MS)
        if (!hasPlayed) {
            triggerFallback("timeout ${WEBVIEW_FALLBACK_TIMEOUT_MS}ms", timedOut = true)
        }
    }
    val bridgeHolder = remember { arrayOfNulls<TrailerBridge>(1) }
    DisposableEffect(Unit) {
        onDispose {
            disposed[0] = true
            Log.d(TAG, "dispose key=$trailerKey playing=${latestPlaying.value}")
            bridgeHolder[0]?.dispose()
            bridgeHolder[0] = null
            if (latestPlaying.value) {
                playing = false
                latestPlayingChanged.value(false)
            }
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
                    settings.javaScriptCanOpenWindowsAutomatically = true
                    settings.mediaPlaybackRequiresUserGesture = false
                    settings.mixedContentMode = WebSettings.MIXED_CONTENT_COMPATIBILITY_MODE
                    runCatching {
                        CookieManager.getInstance().setAcceptCookie(true)
                        CookieManager.getInstance().setAcceptThirdPartyCookies(this, true)
                    }
                    webChromeClient = object : WebChromeClient() {
                        override fun onConsoleMessage(msg: ConsoleMessage): Boolean {
                            Log.d(
                                TAG,
                                "console [${msg.messageLevel()}] ${msg.message()} " +
                                    "(${msg.sourceId()}:${msg.lineNumber()})",
                            )
                            if (msg.messageLevel() == ConsoleMessage.MessageLevel.ERROR &&
                                msg.message()?.contains("SyntaxError", ignoreCase = true) == true &&
                                !hasPlayed
                            ) {
                                post { triggerFallback("JS SyntaxError", markBroken = true) }
                            }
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
                            if (!hasPlayed && !playerReady) {
                                post { triggerFallback("onReceivedError code=$errorCode") }
                            }
                        }
                    }
                    val bridge = TrailerBridge(
                        onPlayingAction = {
                            // Debounce: the player re-fires PLAYING on
                            // every buffer refill; only the false->true
                            // edge matters (and it keeps the logcat usable).
                            Log.d(TAG, "bridge onPlaying playing=$playing")
                            hasPlayed = true
                            webViewEverPlayed = true
                            consecutiveWebViewStalls = 0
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
                            if (!hasPlayed) {
                                triggerFallback("YT error $code")
                            }
                        },
                        onReadyAction = {
                            playerReady = true
                        },
                    )
                    bridgeHolder[0] = bridge
                    addJavascriptInterface(bridge, "TrailerBridge")
                    holder.view = this
                    // Base URL is the app's own identity, NOT youtube.com:
                    // loadDataWithBaseURL("https://www.youtube.com") makes the
                    // page claim to be YouTube itself, and YouTube rejects the
                    // embed with error 152. The Referer then identifies this
                    // app as the embedder, which YouTube accepts.
                    loadDataWithBaseURL(
                        "https://com.acplus.tv/",
                        trailerHtml(trailerKey, originalLanguage, latestMuted.value, AerialSettings.tmdbLanguage, AerialSettings.trailerCaptions),
                        "text/html",
                        "UTF-8",
                        null,
                    )
                }
            },
            modifier = Modifier.fillMaxSize(),
            onRelease = {
                it.stopLoading()
                it.destroy()
            },
        )
    }
}

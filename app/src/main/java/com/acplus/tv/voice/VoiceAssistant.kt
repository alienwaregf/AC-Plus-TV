package com.acplus.tv.voice

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.media.audiofx.NoiseSuppressor
import android.content.Intent
import android.os.Build
import android.os.Bundle
import android.os.SystemClock
import android.speech.RecognitionListener
import android.speech.RecognizerIntent
import android.speech.SpeechRecognizer
import android.util.Base64
import android.util.Log
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.core.content.ContextCompat
import com.acplus.tv.settings.AerialSettings
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.channels.BufferOverflow
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.coroutines.resume
import kotlin.math.sqrt

enum class VoiceState {
    Idle,
    Listening,
    Thinking,
    Speaking,
    Error,
}

/**
 * Unified, ultra-lightweight Voice Assistant for AC+ TV Launcher:
 * - Zero .so / zero offline models (<100 KB APK footprint)
 * - Hardware AEC + NoiseSuppressor via VOICE_COMMUNICATION
 * - Continuous multi-turn conversation + optional Hands-Free VAD wake
 * - Dual 0-cost backends:
 *   1) Domestic: SiliconFlow free SenseVoiceSmall ASR + Qwen2.5-7B-Instruct LLM + Android TTS (or Custom OpenAI)
 *   2) International: Google Gemini 2.5 Flash Native Audio Live WebSocket (full-duplex PCM + barge-in)
 * - Full TV control via VoiceTools (apps, HDMI, volume, brightness, wallpapers, screensavers, trailers, weather, ADB shell)
 */
object VoiceAssistant {
    private const val TAG = "VoiceAssistant"
    private const val SAMPLE_RATE_IN = 16_000
    private const val SAMPLE_RATE_OUT = 24_000
    private const val DASHSCOPE_CHAT_URL = "https://dashscope.aliyuncs.com/compatible-mode/v1/chat/completions"
    private const val DOUBAO_CHAT_URL = "https://ark.cn-beijing.volces.com/api/v3/chat/completions"
    private const val DEEPSEEK_CHAT_URL = "https://api.deepseek.com/chat/completions"
    private const val DEEPSEEK_ASR_URL = "https://api.deepseek.com/v1/tools/asr"
    private const val GEMINI_LIVE_MODEL = "models/gemini-2.5-flash-native-audio-preview-12-2025"

    private const val CONTINUOUS_IDLE_TIMEOUT_MS = 18_000L
    private const val END_OF_SPEECH_MS = 450L
    private const val MAX_UTTERANCE_MS = 12_000L

    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main)
    private lateinit var app: Context
    @Volatile private var started = false

    var state by mutableStateOf(VoiceState.Idle); private set
    var visible by mutableStateOf(false); private set
    var userSpeaking by mutableStateOf(false); private set
    var userText by mutableStateOf(""); private set
    var assistantText by mutableStateOf(""); private set
    var statusHint by mutableStateOf(""); private set
    var micLevel by mutableFloatStateOf(0f); private set

    @Volatile private var wakeFlashUntil = 0L
    @Volatile private var activeConversation = false

    /**
     * Bottom capsule ALWAYS has highest priority during an active conversation (even over full-screen video),
     * and stays hidden only during passive hands-free standby until a real wake/command triggers.
     */
    val showCapsule: Boolean
        get() = visible && (
            activeConversation ||
                state == VoiceState.Thinking ||
                state == VoiceState.Speaking ||
                state == VoiceState.Error ||
                SystemClock.elapsedRealtime() < wakeFlashUntil
            )

    private var sessionJob: Job? = null
    private var standbyJob: Job? = null
    private var ttsJob: Job? = null
    private var autoScrollJob: Job? = null
    private var activeWs: MiniWebSocket? = null
    @Volatile private var activeSystemRecognizer: SpeechRecognizer? = null

    private fun releaseActiveSystemRecognizer() {
        val sr = activeSystemRecognizer ?: return
        activeSystemRecognizer = null
        scope.launch(Dispatchers.Main) {
            runCatching { sr.cancel() }
            runCatching { sr.destroy() }
        }
    }

    val isAutoScrolling: Boolean
        get() = autoScrollJob?.isActive == true

    fun startAutoScroll(direction: String, intervalMs: Long = 1500L): String {
        val dir = direction.trim().lowercase()
        val keyCode = when (dir) {
            "right", "r" -> 22
            "left", "l" -> 21
            "down", "d" -> 20
            "up", "u" -> 19
            else -> return "无效的翻动方向：$direction"
        }
        val stepDelay = intervalMs.coerceIn(700L, 4000L)
        stopAutoScroll()
        autoScrollJob = scope.launch(Dispatchers.IO) {
            Log.i(TAG, "autoScroll start: dir=$dir keyCode=$keyCode interval=${stepDelay}ms")
            withContext(Dispatchers.Main) {
                statusHint = "正在持续翻看，说「停」即可停止"
            }
            try {
                repeat(30) {
                    if (!visible) return@launch
                    runCatching { com.acplus.tv.LocalAdbGrants.runShellSync(app, "input keyevent $keyCode") }
                    delay(stepDelay)
                }
            } finally {
                Log.i(TAG, "autoScroll ended")
            }
        }
        return "正在持续翻看，说「停」我就停"
    }

    fun stopAutoScroll(): Boolean {
        val job = autoScrollJob ?: return false
        autoScrollJob = null
        val wasActive = job.isActive
        job.cancel()
        if (wasActive) Log.i(TAG, "autoScroll stopped")
        return wasActive
    }
    private val history = ArrayList<JSONObject>()
    @Volatile private var lastSpokenText = ""
    @Volatile private var lastSpokenAt = 0L
    private val audioFocusListener = AudioManager.OnAudioFocusChangeListener { }

    @Suppress("DEPRECATION")
    private fun acquireDuckAudioFocus() {
        if (!started) return
        runCatching {
            val am = app.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
            am.requestAudioFocus(
                audioFocusListener,
                AudioManager.STREAM_MUSIC,
                AudioManager.AUDIOFOCUS_GAIN_TRANSIENT_MAY_DUCK,
            )
        }
    }

    @Suppress("DEPRECATION")
    private fun releaseVoiceAudioFocus() {
        if (!started) return
        runCatching {
            val am = app.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return
            am.abandonAudioFocus(audioFocusListener)
        }
    }

    private fun isTvMediaPlaying(): Boolean {
        if (!started) return false
        return runCatching {
            val am = app.getSystemService(Context.AUDIO_SERVICE) as? AudioManager
            am?.isMusicActive == true
        }.getOrDefault(false)
    }

    @Volatile var onNeedAudioPermission: (() -> Unit)? = null

    @Volatile var currentAppChoices: List<VoiceTools.AppChoice> = emptyList()
        private set

    @Volatile var pendingSearchQuery: String = ""
        private set

    private fun systemPrompt(): String {
        val lang = AerialSettings.tmdbLanguage.tmdbTag
        val mems = VoiceMemory.all()
        val memBlock = if (mems.isEmpty()) "" else {
            "\n[Permanent User Memory — Highest Priority]\n" + mems.mapIndexed { i, m -> "${i + 1}. $m" }.joinToString("\n")
        }
        val wake = VoiceConfig.wakeWord
        val wakeClause = if (wake.isNotBlank()) " (wake word: \"$wake\")" else ""
        return "You are the system-level AI controller$wakeClause for an Android TV / projector / set-top box, " +
            "with full device privileges: Accessibility UI control, Local ADB shell, global visual screen recognition, " +
            "Intent launch, universal media control, volume/brightness/HDMI input/system settings, Home Assistant smart home, and persistent user memory. " +
            "Default UI locale: $lang. Always reply in the user's spoken language (never use Markdown).\n" +
            "Each user turn includes live [Current TV State] (foreground app, playback status, on-screen UI elements, active picker choices, installed apps). Follow these principles strictly:\n" +
            "1. Ultra-concise, decisive & quiet by default: Keep spoken replies minimal and crisp (a few words or one short sentence max, zero filler). " +
            "Decide autonomously whenever intent is clear—never ask unnecessary confirmations; only ask when genuinely uncertain or ambiguous. " +
            "Stay silent whenever speech is unnecessary: after completing a clear visual or physical action (opening an app, clicking a button, adjusting volume, switching inputs, starting playback, etc.), reply strictly `SILENT` instead of narrating what is already obvious on screen. " +
            "Auto-correct ASR homophones and typos using on-screen elements and installed app names.\n" +
            "2. Direct execution first: Use one-step tools for app launch, HDMI input switching, volume/brightness/seeking, smart home control, and Intent-based global search. " +
            "If global search is unsupported by the target app, dynamically select relevant installed apps by content category and present `show_app_picker` (with `search_query`), unless user memory specifies a default app.\n" +
            "3. Android TV D-pad & focus model: TV apps are focus/D-pad-driven, not touch-first. " +
            "Prefer `screen_control` using visible UI text or item indices; press `back` when stuck on a detail/sub-page without top-level navigation (e.g., Search); " +
            "use `see_screen` when accessibility labels are missing, focus position is unclear, or visual layout inspection is required.\n" +
            "4. Keyboard-free text entry: Enter search queries directly with `input_text` without invoking a soft keyboard. " +
            "If an app auto-opens an on-screen soft keyboard that obscures results or intercepts D-pad/OK input, dismiss it with `back` before navigating or selecting items.\n" +
            "5. Async loading & fault tolerance: Streaming, NAS, and media library apps load sources and action buttons asynchronously. " +
            "When a newly opened page shows a loading indicator, skeleton screen, or poster-only detail view without action buttons yet, " +
            "do NOT assume sources are missing and do NOT blindly navigate into cast/recommendations—re-check the screen until loading finishes.\n" +
            "6. Respect user choice in search: Perform in-app search fluidly (open search -> `input_text` -> inspect results). " +
            "When search returns multiple distinct titles, versions, or sequel entries and the user has not specified which one, " +
            "pause on the results page and concisely read out the options for the user to pick—never decide on their behalf. " +
            "Proceed directly into the detail page and start playback only when there is a single unambiguous match or the user explicitly specified the entry/year. " +
            "Set `continue_after=true` on intermediate multi-step tool calls and omit it on the final step.\n" +
            "7. Memory & safety: Proactively call `save_memory` when the user states a preference or corrects behavior; use `set_wake_word` to change the wake word; " +
            "use `auto_scroll` only when explicitly asked to keep browsing; confirm ambiguous irreversible actions (uninstall, disable, clear data, reboot); " +
            "while media is playing, reply strictly `NO` (with no tool calls) to background movie dialogue, narration, or ambient chatter.$memBlock"
    }

    @Synchronized
    fun init(context: Context) {
        if (started) return
        app = context.applicationContext
        VoiceConfig.init(app)
        VoiceMemory.init(app)
        VoiceUsage.init(app)
        VoiceTts.init(app)
        started = true
        if (VoiceConfig.isConfigured) {
            scope.launch(Dispatchers.IO) {
                com.acplus.tv.LocalAdbGrants.ensureVoiceFullPermissions(app)
                withContext(Dispatchers.Main) { refreshStandby() }
            }
        }
        refreshStandby()
    }

    fun hasAudioPermission(): Boolean =
        started && ContextCompat.checkSelfPermission(app, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED

    @Volatile private var lastToggleAt = 0L
    @Volatile private var micSignalLost = false
    @Volatile private var micReawakenGate: CompletableDeferred<Unit>? = null

    /** Manually start or stop a continuous conversation session (Control Center / remote key). */
    fun toggleSession() {
        if (!started) return
        val now = SystemClock.elapsedRealtime()
        if (now - lastToggleAt < 450L) return
        lastToggleAt = now
        if (visible && activeConversation) {
            // If assistant is currently speaking, pressing the voice key acts as instant barge-in!
            if (state == VoiceState.Speaking) {
                VoiceTts.stop()
                releaseVoiceAudioFocus()
                return
            }
            // Sony BT remote hardware stops streaming after ~8s; if AudioRecord was released on MicSleep,
            // pressing Voice key again completes micReawakenGate so runPipelineSession opens a fresh
            // AudioRecord (0 -> 1) and AtvRemote.AudioBridgeX immediately bridges the new BT mic stream!
            val gate = micReawakenGate
            if (micSignalLost || gate != null) {
                micSignalLost = false
                micReawakenGate = null
                wakeFlashUntil = now + 3_500L
                statusHint = "正在聆听…"
                gate?.complete(Unit)
                Log.i(TAG, "toggleSession: BT remote re-awakened, reopening AudioRecord for next turn")
                return
            }
            // If the app picker is open, don't accidentally kill it when user presses Voice key to speak their choice
            if (currentAppChoices.isNotEmpty()) {
                wakeFlashUntil = now + 3_500L
                statusHint = "请直接说第几个…"
                return
            }
            stopSession()
            return
        }
        // If an invisible passive standby session was running (visible && !activeConversation),
        // pressing the Voice key or clicking the icon promotes it directly into an active visible session!
        if (!VoiceConfig.isConfigured) {
            Log.i(TAG, "toggleSession: voice API key not configured")
            visible = true
            state = VoiceState.Error
            statusHint = "未配置语音 API Key"
            assistantText = "请在手机网页（:${com.acplus.tv.wallpaper.PhoneServer.PORT}）的「语音助手」中填入阿里云百炼、豆包、DeepSeek 或 Gemini API Key。"
            VoiceOverlayService.start(app)
            scope.launch {
                delay(5_000)
                if (state == VoiceState.Error) stopSession()
            }
            return
        }
        if (!hasAudioPermission()) {
            onNeedAudioPermission?.invoke()
            return
        }
        startSession()
    }

    fun stopSession() {
        stopAutoScroll()
        releaseActiveSystemRecognizer()
        val cap = activeCaptureRecorder
        activeCaptureRecorder = null
        if (cap != null) runCatching { cap.stop() }
        sessionJob?.cancel()
        sessionJob = null
        ttsJob?.cancel()
        ttsJob = null
        activeWs?.close()
        activeWs = null
        VoiceTts.stop()
        lastSpokenText = ""
        releaseVoiceAudioFocus()
        if (started) VoiceOverlayService.stop(app)
        visible = false
        activeConversation = false
        micSignalLost = false
        micReawakenGate?.cancel()
        micReawakenGate = null
        userSpeaking = false
        state = VoiceState.Idle
        userText = ""
        assistantText = ""
        statusHint = ""
        micLevel = 0f
        history.clear()
        currentAppChoices = emptyList()
        pendingSearchQuery = ""
        if (started) VoiceOverlayService.hideAppChoices()
        // Wait 500ms so Sony's Searchtencentsdk finishes CANCELING -> FREE before standby opens AudioRecord.
        // Also clear standbyHardwareUnavailable so if the user enabled the TV's built-in mic, standby resumes cleanly.
        standbyHardwareUnavailable = false
        scope.launch(Dispatchers.Main) {
            delay(500)
            if (!visible) refreshStandby()
        }
    }

    /** Enable/pause hands-free passive listening based on Home focus & config. */
    @Volatile private var standbyHardwareUnavailable = false
    @Volatile private var activeStandbyRecorder: AudioRecord? = null
    @Volatile private var activeCaptureRecorder: AudioRecord? = null

    fun setHomeIdleForHandsFree(@Suppress("UNUSED_PARAMETER") eligible: Boolean) {
        refreshStandby()
    }

    fun resetStandbyProbe() {
        standbyHardwareUnavailable = false
        cancelStandby()
        refreshStandby()
    }

    private fun isStandbyEnabled(): Boolean =
        !standbyHardwareUnavailable && VoiceConfig.wakeWord.isNotBlank()

    private fun cancelStandby(): Job? {
        val job = standbyJob
        standbyJob = null
        val rec = activeStandbyRecorder
        activeStandbyRecorder = null
        if (rec != null) runCatching { rec.stop() }
        job?.cancel()
        return job
    }

    fun refreshStandby() {
        if (!started) return
        val shouldRun = isStandbyEnabled() &&
            VoiceConfig.isConfigured &&
            hasAudioPermission() &&
            !visible
        if (!shouldRun) {
            cancelStandby()
            return
        }
        if (standbyJob?.isActive == true) return
        Log.i(TAG, "starting silent far-field VAD standby (wakeWord='${VoiceConfig.wakeWord}', zero AudioFocus ducking)")
        standbyJob = scope.launch(Dispatchers.IO) {
            runHandsFreeStandbyLoop()
        }
    }

    private fun startSession(
        preRollPcm: ByteArray? = null,
        initialCommand: String? = null,
        greetOnWake: Boolean = false,
        useBuiltinMic: Boolean = false,
    ) {
        val prevStandby = cancelStandby()
        val cap = activeCaptureRecorder
        activeCaptureRecorder = null
        if (cap != null) runCatching { cap.stop() }
        val prevSession = sessionJob
        sessionJob = null
        prevSession?.cancel()
        history.clear()
        visible = true
        activeConversation = true
        wakeFlashUntil = SystemClock.elapsedRealtime() + 3_500L
        userText = initialCommand.orEmpty()
        assistantText = ""
        statusHint = if (initialCommand.isNullOrBlank()) "我在听，请说…" else "思考中…"
        state = if (initialCommand.isNullOrBlank()) VoiceState.Listening else VoiceState.Thinking
        VoiceOverlayService.start(app)
        sessionJob = scope.launch(Dispatchers.IO) {
            try {
                // Ensure standby far-field AudioRecord is 100% stopped & released before opening session mic!
                if (prevStandby != null) {
                    withTimeoutOrNull(500) { runCatching { prevStandby.join() } }
                    delay(260L)
                }
                if (prevSession != null) {
                    withTimeoutOrNull(400) { runCatching { prevSession.join() } }
                }
                when {
                    VoiceConfig.provider == VoiceProvider.Gemini -> runGeminiLiveSession()
                    VoiceConfig.provider == VoiceProvider.DashScope && initialCommand.isNullOrBlank() && preRollPcm == null -> {
                        val ok = runDashScopeRealtimeSession()
                        if (!ok && coroutineContextActive()) {
                            Log.w(TAG, "DashScope Realtime unavailable, falling back to pipeline")
                            runPipelineSession(
                                initialPreRoll = preRollPcm,
                                initialCommand = initialCommand,
                                greetOnWake = greetOnWake,
                                useBuiltinMic = useBuiltinMic,
                            )
                        }
                    }
                    else -> runPipelineSession(
                        initialPreRoll = preRollPcm,
                        initialCommand = initialCommand,
                        greetOnWake = greetOnWake,
                        useBuiltinMic = useBuiltinMic,
                    )
                }
            } catch (_: CancellationException) {
            } catch (e: Exception) {
                Log.w(TAG, "voice session error", e)
                withContext(Dispatchers.Main) {
                    state = VoiceState.Error
                    statusHint = "语音连接异常"
                    assistantText = e.message ?: "请检查网络与 API Key"
                }
                delay(3_500)
            } finally {
                withContext(Dispatchers.Main) {
                    if (visible) stopSession()
                }
            }
        }
    }

    // -------------------------------------------------------------------------
    // Silent Far-Field VAD Standby (ZERO AudioFocus ducking, ZERO BT remote hijack,
    // ZERO extra APK size; hands off to iFlytek immediately on speech)
    // -------------------------------------------------------------------------
    @SuppressLint("MissingPermission")
    private suspend fun runHandsFreeStandbyLoop() {
        val minBuf = AudioRecord.getMinBufferSize(
            SAMPLE_RATE_IN, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT,
        ).coerceAtLeast(3200)
        // Passive standby ONLY runs on built-in/USB far-field mic (never hijacks BT remote or AudioFocus).
        val recorder = createRecorder(minBuf * 2, preferBuiltin = true) ?: return
        activeStandbyRecorder = recorder
        val effects = attachEffects(recorder.audioSessionId)
        val frameShorts = 320 // 20ms at 16kHz
        val readBuf = ShortArray(frameShorts)
        val ringMax = 25 // 500ms pre-roll
        val ring = ArrayDeque<ByteArray>(ringMax + 1)
        var noiseFloor = 350.0
        var calibSum = 0.0
        var calibCount = 0
        var speechFrames = 0
        var gotFirstFrame = false
        var standbyTimedOut = false
        val watchdog = scope.launch(Dispatchers.IO) {
            delay(3000)
            if (!gotFirstFrame) {
                Log.w(TAG, "standby VAD: 0 frames in 3s (far-field mic unavailable)")
                standbyTimedOut = true
                runCatching { recorder.stop() }
            }
        }
        try {
            var fastZeroReads = 0
            recorder.startRecording()
            while (coroutineContextActive() && !visible && isStandbyEnabled() && !standbyTimedOut) {
                val n = recorder.read(readBuf, 0, frameShorts)
                if (n <= 0) {
                    if (standbyTimedOut) break
                    delay(20)
                    continue
                }
                gotFirstFrame = true
                val rms = rmsOf(readBuf, n)
                if (rms < 1.0) {
                    fastZeroReads++
                    if (fastZeroReads >= 30) {
                        Log.w(TAG, "standby VAD: builtin mic muted/all-zeros")
                        builtinMicMuted = true
                        standbyTimedOut = true
                        break
                    }
                    delay(50)
                    continue
                } else {
                    fastZeroReads = 0
                    builtinMicMuted = false
                }
                val pcmBytes = shortsToBytes(readBuf, n)
                if (ring.size >= ringMax) ring.removeFirst()
                ring.addLast(pcmBytes)

                if (calibCount < 8) {
                    calibSum += rms
                    calibCount++
                    noiseFloor = (calibSum / calibCount).coerceAtLeast(80.0)
                    continue
                }

                val threshold = (noiseFloor * 3.8).coerceIn(850.0, 3200.0)
                if (rms > threshold) {
                    speechFrames++
                    if (speechFrames >= 6) {
                        speechFrames = 0
                        // Verify wake word IN-PLACE on the already-open standby AudioRecord!
                        // Zero AudioRecord close/reopen churn on false triggers -> prevents Sony HAL mic lock!
                        val clip = ByteArrayOutputStream().apply { ring.forEach { write(it) } }
                        var silentTail = 0
                        var totalExtra = 0
                        while (totalExtra < 80 && coroutineContextActive() && !visible && isStandbyEnabled()) {
                            val en = recorder.read(readBuf, 0, frameShorts)
                            if (en <= 0) break
                            clip.write(shortsToBytes(readBuf, en))
                            totalExtra++
                            val erms = rmsOf(readBuf, en)
                            if (erms < threshold * 0.65) {
                                silentTail++
                                if (silentTail >= 18 && totalExtra >= 20) break // ~360ms silence after speech
                            } else {
                                silentTail = 0
                            }
                        }
                        ring.clear()
                        val wake = VoiceConfig.wakeWord.trim()
                        val pcmBytesAll = clip.toByteArray()
                        if (wake.isNotBlank() && (hasNativeCloudAsr() || (VoiceConfig.hasIflytekAsr && !VoiceIflytekAsr.isQuotaExhausted()))) {
                            val text = runCatching { transcribeAudio(pcmBytesAll) }.getOrDefault("")
                            val idx = text.indexOf(wake, ignoreCase = true)
                            if (idx >= 0) {
                                val afterWake = text.substring(idx + wake.length)
                                    .trimStart('，', ',', '。', '.', '！', '!', '？', '?', ' ', '、', '儿', '啊', '呀', '诶', '喂', '呢', '哈', '嗯', '哦')
                                    .trim()
                                Log.i(TAG, "in-place standby spotted wake word '$wake' (after='$afterWake')")
                                withContext(Dispatchers.Main) {
                                    if (!visible && isStandbyEnabled()) {
                                        startSession(preRollPcm = null, initialCommand = afterWake.takeIf { it.isNotBlank() }, greetOnWake = afterWake.isBlank(), useBuiltinMic = true)
                                    }
                                }
                                return
                            }
                            if (text.isNotBlank()) {
                                Log.i(TAG, "in-place standby ignored (no wake word '$wake'): $text")
                            }
                        }
                        // Brief cooldown before next standby check to keep HAL & quota calm
                        delay(1200)
                    }
                } else {
                    speechFrames = (speechFrames - 1).coerceAtLeast(0)
                    noiseFloor = noiseFloor * 0.95 + rms * 0.05
                }
            }
        } catch (e: Exception) {
            Log.w(TAG, "standby VAD stopped: ${e.message}")
        } finally {
            watchdog.cancel()
            if (activeStandbyRecorder === recorder) activeStandbyRecorder = null
            releaseEffects(effects)
            runCatching { recorder.stop() }
            runCatching { recorder.release() }
            if (standbyTimedOut && !visible && isStandbyEnabled()) {
                standbyHardwareUnavailable = true
            }
        }
    }

    // -------------------------------------------------------------------------
    // Backend 1: China Mainland Pipeline (iFlytek WebSocket ASR + LLM + Edge TTS)
    // -------------------------------------------------------------------------
    private suspend fun runPipelineSession(
        initialPreRoll: ByteArray?,
        initialCommand: String? = null,
        greetOnWake: Boolean = false,
        useBuiltinMic: Boolean = false,
    ) {
        var preRoll = initialPreRoll
        var pendingInitialCommand = initialCommand
        var passiveFirstTurn = (initialPreRoll != null)
        activeConversation = !passiveFirstTurn
        val hasIflytek = VoiceConfig.hasIflytekAsr && !VoiceIflytekAsr.isQuotaExhausted()
        val hasNativeAsr = hasNativeCloudAsr()
        var useSystemAsr = !hasIflytek && !hasNativeAsr && SpeechRecognizer.isRecognitionAvailable(app)
        var idleStartedAt = SystemClock.elapsedRealtime()
        Log.i(TAG, "pipeline start: hasIflytek=$hasIflytek fallbackNativeAsr=$hasNativeAsr useSystemAsr=$useSystemAsr builtin=$useBuiltinMic greet=$greetOnWake")

        if (greetOnWake && pendingInitialCommand.isNullOrBlank()) {
            withContext(Dispatchers.Main) {
                state = VoiceState.Speaking
                userText = VoiceConfig.wakeWord
                assistantText = "我在，请说。"
                statusHint = "正在播报…"
            }
            speakAndWait("我在，请说。")
            delay(80L)
        } else if (!passiveFirstTurn && pendingInitialCommand.isNullOrBlank()) {
            delay(160L)
        }

        var sharedRecognizer: SpeechRecognizer? = if (useSystemAsr) {
            withContext(Dispatchers.Main) {
                runCatching { SpeechRecognizer.createSpeechRecognizer(app) }.getOrNull()
            }
        } else null
        activeSystemRecognizer = sharedRecognizer
        if (sharedRecognizer == null) useSystemAsr = false

        var sessionStream: SessionAudioStream? =
            if (!useSystemAsr) openSessionAudioStream(preferBuiltin = useBuiltinMic || passiveFirstTurn) else null

        try {
        var needsAsrReset = false
        while (coroutineContextActive()) {
            val playingMedia = isTvMediaPlaying()
            var transcript: String
            if (!pendingInitialCommand.isNullOrBlank()) {
                transcript = pendingInitialCommand
                pendingInitialCommand = null
                idleStartedAt = SystemClock.elapsedRealtime()
            } else {
            withContext(Dispatchers.Main) {
                state = VoiceState.Listening
                userSpeaking = (preRoll != null)
                userText = ""
                if (assistantText.isBlank()) statusHint = "正在聆听…"
            }

            if (useSystemAsr && sharedRecognizer != null) {
                preRoll = null
                if (needsAsrReset) {
                    // Sony's Searchtencentsdk leaves its audio pipeline stale after isFinal=true unless
                    // a brief start->cancel pulse fires onVoiceRequestFinished(), otherwise the next turn
                    // hangs 6.2s with "vad no speech". This 220ms pulse resets it cleanly every time!
                    pulseResetRecognizer(sharedRecognizer)
                    needsAsrReset = false
                }
                val t0 = SystemClock.elapsedRealtime()
                val res = listenWithSystemRecognizer(sharedRecognizer, quietMediaMode = playingMedia)
                withContext(Dispatchers.Main) { userSpeaking = false }
                when (res) {
                    is SysAsrResult.Text -> {
                        idleStartedAt = SystemClock.elapsedRealtime()
                        needsAsrReset = true
                        Log.i(TAG, "SystemASR ${SystemClock.elapsedRealtime() - t0}ms -> ${res.text}")
                        transcript = res.text
                    }
                    SysAsrResult.Silence -> {
                        // Active conversation stays listening forever until user presses BACK or says exit!
                        if (!activeConversation && !playingMedia && !isAutoScrolling &&
                            SystemClock.elapsedRealtime() - idleStartedAt >= CONTINUOUS_IDLE_TIMEOUT_MS
                        ) return
                        continue
                    }
                    SysAsrResult.Busy -> {
                        // Recognizer is still finishing cancel/teardown; wait briefly and retry SystemASR (never fall back to cloud ASR)
                        delay(280)
                        continue
                    }
                    SysAsrResult.Unavailable -> {
                        if (VoiceConfig.hasIflytekAsr) {
                            Log.w(TAG, "SystemASR unavailable/failed, falling back to iFlytek ASR")
                            useSystemAsr = false
                            continue
                        }
                        error("系统语音识别不可用，请在手机网页中配置免费的讯飞语音听写")
                    }
                }
            } else {
                if (sessionStream == null || sessionStream.closed) {
                    sessionStream = openSessionAudioStream()
                }
                val cap = captureUtterance(preRoll, quietMediaMode = playingMedia, sessionStream = sessionStream)
                preRoll = null
                withContext(Dispatchers.Main) { userSpeaking = false }
                when (cap) {
                    is CaptureResult.Transcript -> {
                        idleStartedAt = SystemClock.elapsedRealtime()
                        transcript = cap.text
                    }
                    is CaptureResult.Audio -> {
                        idleStartedAt = SystemClock.elapsedRealtime()
                        withContext(Dispatchers.Main) {
                            if (!playingMedia) {
                                state = VoiceState.Thinking
                                statusHint = "正在识别…"
                            }
                            micLevel = 0f
                        }
                        transcript = runCatching { transcribeAudio(cap.pcm) }.getOrElse { e ->
                            Log.w(TAG, "cloud ASR failed: ${e.message}")
                            ""
                        }
                    }
                    CaptureResult.ShortNoise -> {
                        if (VoiceIflytekAsr.isQuotaExhausted()) {
                            if (SpeechRecognizer.isRecognitionAvailable(app)) {
                                Log.w(TAG, "iFlytek quota exhausted (11201), switching to system SpeechRecognizer")
                                sharedRecognizer = withContext(Dispatchers.Main) {
                                    runCatching { SpeechRecognizer.createSpeechRecognizer(app) }.getOrNull()
                                }
                                activeSystemRecognizer = sharedRecognizer
                                if (sharedRecognizer != null) {
                                    useSystemAsr = true
                                    withContext(Dispatchers.Main) {
                                        if (activeConversation) statusHint = "讯飞额度已用完，已切系统识别…"
                                    }
                                    continue
                                }
                            }
                            if (activeConversation) {
                                withContext(Dispatchers.Main) {
                                    state = VoiceState.Error
                                    statusHint = "讯飞今日免费额度已用完（11201）"
                                    assistantText = "请明日再试，或在讯飞控制台领取免费识别包。"
                                }
                                delay(3_500)
                                return
                            }
                        }
                        if (passiveFirstTurn) return
                        continue
                    }
                    CaptureResult.MicSleep -> {
                        sessionStream?.close()
                        sessionStream = null
                        micSignalLost = true
                        withContext(Dispatchers.Main) {
                            micLevel = 0f
                            statusHint = "遥控器麦已休眠 · 按语音键继续说 · 返回退出"
                        }
                        val gate = CompletableDeferred<Unit>()
                        micReawakenGate = gate
                        try {
                            gate.await()
                        } finally {
                            if (micReawakenGate === gate) micReawakenGate = null
                            micSignalLost = false
                        }
                        delay(160L)
                        continue
                    }
                    CaptureResult.Timeout -> {
                        if (passiveFirstTurn) return
                        if (activeConversation || playingMedia || isAutoScrolling) continue
                        return
                    }
                }
                if (transcript.isBlank()) {
                    if (passiveFirstTurn) return
                    continue
                }
            }
            } // end pendingInitialCommand else

            if (isOwnTtsEcho(transcript)) {
                Log.i(TAG, "dropped own TTS echo: $transcript")
                continue
            }

            if (isExitCommand(transcript)) {
                withContext(Dispatchers.Main) {
                    state = VoiceState.Speaking
                    userText = transcript
                    assistantText = "好的，随时叫我。"
                }
                speakAndWait("好的，随时叫我。")
                return
            }

            val singleCharActions = setOf("左", "右", "上", "下", "停", "开", "关", "退")
            val bareText = transcript.trim().trimEnd('。', '，', '.', ',', '!', '！', '?', '？', ' ')
            if (bareText.length <= 1 && bareText !in singleCharActions) {
                Log.i(TAG, "ignored 1-char noise: $transcript")
                if (passiveFirstTurn) return
                continue
            }

            if (isAutoScrolling) {
                stopAutoScroll()
                val stopWords = setOf("停", "停下", "停止", "别翻了", "停吧", "好了", "够了", "停一下")
                if (bareText in stopWords) {
                    withContext(Dispatchers.Main) {
                        userText = transcript
                        assistantText = ""
                        statusHint = "已停止翻看"
                    }
                    continue
                }
            }

            val configuredWake = VoiceConfig.wakeWord.trim()
            if (passiveFirstTurn && configuredWake.isNotBlank()) {
                val idx = transcript.indexOf(configuredWake, ignoreCase = true)
                if (idx < 0) {
                    Log.i(TAG, "standby ignored (no wake word '$configuredWake'): $transcript")
                    return
                }
                val afterWake = transcript.substring(idx + configuredWake.length)
                    .trimStart('，', ',', '。', '.', '！', '!', '？', '?', ' ', '、', '儿', '啊', '呀', '诶', '喂', '呢', '哈', '嗯', '哦')
                    .trim()
                passiveFirstTurn = false
                activeConversation = true
                if (afterWake.isEmpty()) {
                    withContext(Dispatchers.Main) {
                        state = VoiceState.Speaking
                        userText = configuredWake
                        assistantText = "我在，请说。"
                        statusHint = "正在播报…"
                    }
                    speakAndWait("我在，请说。")
                    delay(100)
                    continue
                }
                transcript = afterWake
            }

            val isGuardedTurn = passiveFirstTurn || isTvMediaPlaying()
            val wasPassive = passiveFirstTurn
            passiveFirstTurn = false
            if (!isGuardedTurn) activeConversation = true

            withContext(Dispatchers.Main) {
                if (activeConversation) {
                    state = VoiceState.Thinking
                    userText = transcript
                    assistantText = ""
                    statusHint = "思考中…"
                }
                micLevel = 0f
            }

            val turnResult = runCatching { chatWithTools(transcript, guarded = isGuardedTurn) }.getOrElse { e ->
                if (e is CancellationException) throw e
                Log.w(TAG, "turn LLM error: ${e.message}")
                val hint = e.message?.takeIf { it.isNotBlank() && !it.contains("timeout", ignoreCase = true) }
                    ?: "网络响应超时，请再说一次"
                withContext(Dispatchers.Main) {
                    state = VoiceState.Error
                    statusHint = hint
                    assistantText = ""
                }
                delay(1_800)
                AgentTurnResult("", silent = true)
            }

            if (turnResult.ignored) {
                Log.i(TAG, "AI ignored ambient/media speech (passive=$wasPassive): $transcript")
                if (wasPassive) return
                continue
            }

            if (turnResult.reply.isNotBlank()) {
                if (turnResult.silent) {
                    // Silent execution: skip TTS audio, but ALWAYS show the result on the floating capsule
                    // so the user clearly sees what was executed (cleared once the next utterance starts).
                    withContext(Dispatchers.Main) {
                        state = VoiceState.Listening
                        userText = ""
                        assistantText = turnResult.reply
                        statusHint = "已执行 · 请继续说…"
                    }
                    // If the App Picker popup was just added, let WindowManager finish focus transition
                    // before reopening Sony's SpeechRecognizer so it never drops the first utterance.
                    if (currentAppChoices.isNotEmpty()) delay(260)
                } else {
                    withContext(Dispatchers.Main) {
                        state = VoiceState.Speaking
                        statusHint = "正在回复…"
                        assistantText = turnResult.reply
                    }
                    if (sessionStream != null) {
                        // Reuse the single persistent AudioRecord for zero-conflict live voice barge-in!
                        val bargeInPcm = speakOnStreamWithBargeIn(turnResult.reply, sessionStream)
                        if (bargeInPcm != null) {
                            preRoll = bargeInPcm
                        } else {
                            delay(140)
                        }
                    } else {
                        val bargeInPcm = speakWithBargeIn(turnResult.reply)
                        if (bargeInPcm != null) {
                            preRoll = bargeInPcm
                        } else {
                            delay(220)
                        }
                    }
                }
            }
            idleStartedAt = SystemClock.elapsedRealtime()
            // Loop immediately back to Listening for hands-free continuous next turn!
        }
        } finally {
            sessionStream?.close()
            val sr = sharedRecognizer
            if (sr != null) {
                if (activeSystemRecognizer === sr) activeSystemRecognizer = null
                withContext(NonCancellable + Dispatchers.Main) {
                    runCatching { sr.cancel() }
                    runCatching { sr.destroy() }
                }
            }
        }
    }

    private sealed interface SysAsrResult {
        data class Text(val text: String) : SysAsrResult
        data object Silence : SysAsrResult
        data object Busy : SysAsrResult
        data object Unavailable : SysAsrResult
    }

    private suspend fun pulseResetRecognizer(sr: SpeechRecognizer) {
        withContext(Dispatchers.Main) {
            runCatching {
                sr.setRecognitionListener(object : RecognitionListener {
                    override fun onReadyForSpeech(params: Bundle?) {}
                    override fun onBeginningOfSpeech() {}
                    override fun onRmsChanged(rmsdB: Float) {}
                    override fun onBufferReceived(buffer: ByteArray?) {}
                    override fun onEndOfSpeech() {}
                    override fun onError(error: Int) {}
                    override fun onResults(results: Bundle?) {}
                    override fun onPartialResults(partialResults: Bundle?) {}
                    override fun onEvent(eventType: Int, params: Bundle?) {}
                })
                val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                    putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, app.packageName)
                }
                sr.startListening(intent)
            }
        }
        delay(140)
        withContext(Dispatchers.Main) { runCatching { sr.cancel() } }
        // Give Sony's Searchtencentsdk enough time to finish CANCELING -> FREE so the next startListening never hits ERROR_RECOGNIZER_BUSY
        delay(240)
    }

    private suspend fun listenWithSystemRecognizer(
        sr: SpeechRecognizer,
        quietMediaMode: Boolean = false,
    ): SysAsrResult = withContext(Dispatchers.Main) {
        suspendCancellableCoroutine { cont ->
            val done = AtomicBoolean(false)
            fun finish(res: SysAsrResult) {
                if (done.compareAndSet(false, true)) {
                    if (cont.isActive) cont.resume(res)
                }
            }
            cont.invokeOnCancellation {
                if (done.compareAndSet(false, true)) {
                    runCatching { sr.cancel() }
                }
            }
            try {
                sr.setRecognitionListener(object : RecognitionListener {
                    override fun onReadyForSpeech(params: Bundle?) {
                        statusHint = "正在聆听…"
                    }

                    override fun onBeginningOfSpeech() {
                        if (!quietMediaMode) {
                            userSpeaking = true
                            statusHint = "正在聆听…"
                        }
                    }

                    override fun onRmsChanged(rmsdB: Float) {
                        val norm = ((rmsdB + 2f) / 12f).coerceIn(0f, 1f)
                        micLevel = micLevel * 0.6f + norm * 0.4f
                    }

                    override fun onBufferReceived(buffer: ByteArray?) {}

                    override fun onEndOfSpeech() {
                        if (!quietMediaMode) statusHint = "正在识别…"
                    }

                    override fun onError(error: Int) {
                        Log.i(TAG, "SystemASR onError=$error")
                        when (error) {
                            SpeechRecognizer.ERROR_NO_MATCH,
                            SpeechRecognizer.ERROR_SPEECH_TIMEOUT -> finish(SysAsrResult.Silence)
                            SpeechRecognizer.ERROR_RECOGNIZER_BUSY,
                            SpeechRecognizer.ERROR_CLIENT -> finish(SysAsrResult.Busy)
                            else -> finish(SysAsrResult.Unavailable)
                        }
                    }

                    override fun onResults(results: Bundle?) {
                        val text = results?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                            ?.firstOrNull()?.trim().orEmpty()
                        // Drop self-echo if mic picked up our own non-blocking TTS voice
                        if (isOwnTtsEcho(text)) {
                            Log.i(TAG, "SystemASR dropped own TTS echo: $text")
                            finish(SysAsrResult.Silence)
                            return
                        }
                        if (text.isNotEmpty()) {
                            VoiceTts.stop()
                            finish(SysAsrResult.Text(text))
                        } else finish(SysAsrResult.Silence)
                    }

                    override fun onPartialResults(partialResults: Bundle?) {
                        val partial = partialResults?.getStringArrayList(SpeechRecognizer.RESULTS_RECOGNITION)
                            ?.firstOrNull()?.trim().orEmpty()
                        if (partial.isNotEmpty()) {
                            // True voice barge-in: stop TTS immediately when user speaks (ignore own echo)
                            if (state == VoiceState.Speaking && !isOwnTtsEcho(partial)) {
                                VoiceTts.stop()
                                state = VoiceState.Listening
                            }
                            if (!quietMediaMode) {
                                userSpeaking = true
                                userText = partial
                            }
                        }
                    }

                    override fun onEvent(eventType: Int, params: Bundle?) {}
                })

                val intent = Intent(RecognizerIntent.ACTION_RECOGNIZE_SPEECH).apply {
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE_MODEL, RecognizerIntent.LANGUAGE_MODEL_FREE_FORM)
                    putExtra(RecognizerIntent.EXTRA_PARTIAL_RESULTS, true)
                    putExtra(RecognizerIntent.EXTRA_MAX_RESULTS, 1)
                    putExtra(RecognizerIntent.EXTRA_LANGUAGE, Locale.getDefault().toLanguageTag())
                    putExtra(RecognizerIntent.EXTRA_CALLING_PACKAGE, app.packageName)
                    putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_COMPLETE_SILENCE_LENGTH_MILLIS, 1500L)
                    putExtra(RecognizerIntent.EXTRA_SPEECH_INPUT_POSSIBLY_COMPLETE_SILENCE_LENGTH_MILLIS, 1200L)
                }
                sr.startListening(intent)
            } catch (e: Exception) {
                Log.w(TAG, "SystemASR start failed: ${e.message}")
                finish(SysAsrResult.Unavailable)
            }
        }
    }

    private sealed interface CaptureResult {
        data class Audio(val pcm: ByteArray) : CaptureResult
        data class Transcript(val text: String) : CaptureResult
        data object ShortNoise : CaptureResult
        data object MicSleep : CaptureResult
        data object Timeout : CaptureResult
    }

    private class SessionAudioStream(
        private val recorder: AudioRecord,
        private val effects: List<AutoCloseable>,
    ) {
        val frames = Channel<ShortArray>(capacity = 64, onBufferOverflow = BufferOverflow.DROP_OLDEST)
        @Volatile var closed = false
            private set
        private val readerJob: Job

        init {
            activeCaptureRecorder = recorder
            recorder.startRecording()
            readerJob = scope.launch(Dispatchers.IO) {
                val tmp = ShortArray(320) // 20ms at 16kHz
                try {
                    while (coroutineContextActive() && !closed) {
                        val n = recorder.read(tmp, 0, tmp.size)
                        if (n > 0) {
                            frames.trySend(tmp.copyOf(n))
                        } else {
                            delay(15)
                        }
                    }
                } catch (_: Exception) {
                }
            }
        }

        fun drain() {
            while (frames.tryReceive().isSuccess) {
                // discard stale frames captured during LLM thinking / TTS playback
            }
        }

        fun close() {
            if (closed) return
            closed = true
            if (activeCaptureRecorder === recorder) activeCaptureRecorder = null
            runCatching { recorder.stop() }
            readerJob.cancel()
            frames.close()
            releaseEffects(effects)
            runCatching { recorder.release() }
        }
    }

    @SuppressLint("MissingPermission")
    private fun openSessionAudioStream(preferBuiltin: Boolean = false): SessionAudioStream {
        val minBuf = AudioRecord.getMinBufferSize(
            SAMPLE_RATE_IN, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT,
        ).coerceAtLeast(3200)
        val recorder = createRecorder(minBuf * 2, preferBuiltin = preferBuiltin)
            ?: error("麦克风打开失败，请确认遥控器或电视麦克风可用")
        val effects = attachEffects(recorder.audioSessionId)
        return SessionAudioStream(recorder, effects)
    }

    @SuppressLint("MissingPermission")
    private suspend fun captureUtterance(
        preRoll: ByteArray?,
        quietMediaMode: Boolean = false,
        sessionStream: SessionAudioStream,
    ): CaptureResult {
        sessionStream.drain()
        val pcmOut = ByteArrayOutputStream(64 * 1024)
        val ring = ArrayDeque<ByteArray>(16)

        var liveStream: VoiceIflytekAsr.LiveStream? = null
        fun startLiveStream(initialChunks: List<ByteArray>) {
            if (liveStream != null || !VoiceConfig.hasIflytekAsr || VoiceIflytekAsr.isQuotaExhausted()) return
            val s = VoiceIflytekAsr.openStream { partial ->
                scope.launch(Dispatchers.Main) {
                    if (visible && activeConversation) {
                        userText = partial
                        assistantText = ""
                        statusHint = "正在聆听…"
                    }
                }
            } ?: return
            initialChunks.forEach { s.feed(it) }
            liveStream = s
        }

        var speaking = preRoll != null
        if (preRoll != null) {
            pcmOut.write(preRoll)
            startLiveStream(listOf(preRoll))
        }
        var noiseFloor = 220.0
        var calibSum = 0.0
        var calibCount = if (preRoll != null) 4 else 0
        var onsetFrames = 0
        var peakRms = 0.0
        val waitStart = SystemClock.elapsedRealtime()
        var speechStart = if (preRoll != null) waitStart - 300L else 0L
        var silenceStart = 0L
        var silentZeroSince = 0L
        var fastZeroReads = 0

        try {
            while (coroutineContextActive() && !sessionStream.closed) {
                val t0 = SystemClock.elapsedRealtime()
                val buf = withTimeoutOrNull(300) { sessionStream.frames.receive() }
                val now = SystemClock.elapsedRealtime()
                if (buf == null) {
                    val waited = now - waitStart
                    if (!speaking && waited >= 1_500L && activeConversation) {
                        Log.i(TAG, "captureUtterance: no audio frames for 1.5s -> MicSleep (releasing AudioRecord)")
                        return CaptureResult.MicSleep
                    }
                    if (!speaking && !activeConversation && waited >= 12_000L) return CaptureResult.Timeout
                    if (speaking && now - speechStart >= 1_500L) {
                        val streamed = liveStream?.finishAndAwait()
                        liveStream = null
                        if (!streamed.isNullOrBlank()) return CaptureResult.Transcript(streamed)
                        val bytesOut = pcmOut.toByteArray()
                        return if (bytesOut.size >= 4000) CaptureResult.Audio(bytesOut) else CaptureResult.ShortNoise
                    }
                    continue
                }
                val n = buf.size
                val dt = now - t0
                val rms = rmsOf(buf, n)
                if (rms < 1.0) {
                    if (silentZeroSince == 0L) silentZeroSince = now
                    if (!speaking && now - silentZeroSince >= 1_200L && activeConversation) {
                        Log.i(TAG, "captureUtterance: mic input silent/zeros for 1.2s -> MicSleep (releasing AudioRecord)")
                        return CaptureResult.MicSleep
                    }
                    if (dt < 3L) {
                        fastZeroReads++
                        if (fastZeroReads >= 40) delay(20)
                    } else {
                        fastZeroReads = 0
                    }
                    if (!speaking && !activeConversation && now - waitStart >= CONTINUOUS_IDLE_TIMEOUT_MS) return CaptureResult.Timeout
                    continue
                } else {
                    fastZeroReads = 0
                    silentZeroSince = 0L
                }
                val norm = ((rms - 120.0) / 2200.0).coerceIn(0.0, 1.0).toFloat()
                withContext(Dispatchers.Main) { micLevel = micLevel * 0.65f + norm * 0.35f }

                val bytes = shortsToBytes(buf, n)
                // Re-check media playback dynamically so video starting mid-listen immediately raises the noise gate
                val mediaNow = quietMediaMode || isTvMediaPlaying()
                if (!speaking) {
                    if (ring.size >= 18) ring.removeFirst()
                    ring.addLast(bytes)
                    // Calibrate ambient noise floor for ~120ms (6 frames), NEVER letting early speech
                    // inflate noiseFloor (otherwise speaking immediately clips the first syllables!).
                    if (calibCount < 6 && rms < 700.0) {
                        calibSum += rms.coerceAtMost(450.0)
                        calibCount++
                        noiseFloor = (calibSum / calibCount).coerceIn(60.0, 450.0)
                        continue
                    }
                    if (calibCount < 6 && rms >= 700.0) {
                        noiseFloor = if (calibCount > 0) (calibSum / calibCount).coerceIn(60.0, 450.0) else 220.0
                        calibCount = 6
                    }
                    // Active conversation was explicitly triggered by wake word or remote mic key:
                    // keep onset sensitive so the user never has to raise their voice!
                    val threshold = (noiseFloor * 2.1).coerceIn(200.0, 900.0)
                    val minOnset = 2
                    if (rms > threshold) {
                        onsetFrames++
                        if (rms > peakRms) peakRms = rms
                        if (onsetFrames >= minOnset) {
                            speaking = true
                            speechStart = now
                            silenceStart = 0L
                            if (!mediaNow) {
                                withContext(Dispatchers.Main) {
                                    userSpeaking = true
                                    statusHint = "正在聆听…"
                                }
                            }
                            val preChunks = ring.toList()
                            preChunks.forEach { pcmOut.write(it) }
                            ring.clear()
                            startLiveStream(preChunks)
                        }
                    } else {
                        onsetFrames = 0
                        peakRms = 0.0
                        noiseFloor = noiseFloor * 0.94 + rms * 0.06
                        if (!activeConversation && now - waitStart >= CONTINUOUS_IDLE_TIMEOUT_MS) return CaptureResult.Timeout
                    }
                } else {
                    val threshold = (noiseFloor * 2.1).coerceIn(200.0, 1800.0)
                    pcmOut.write(bytes)
                    liveStream?.feed(bytes)
                    if (rms > peakRms) peakRms = rms
                    val speechMs = now - speechStart
                    // If iFlytek server VAD already finalized the utterance, return immediately (0ms extra wait!)
                    if (liveStream?.isFinished == true) {
                        val stream = liveStream
                        liveStream = null
                        val liveText = stream?.finishAndAwait()
                        Log.i(TAG, "utterance finalized early by iFlytek VAD: total=${speechMs}ms, peak=${peakRms.toInt()}")
                        return if (!liveText.isNullOrBlank()) CaptureResult.Transcript(liveText) else CaptureResult.ShortNoise
                    }
                    if (rms > threshold * 0.85) {
                        silenceStart = 0L
                    } else if (silenceStart == 0L) {
                        silenceStart = now
                    }
                    val silenceMs = if (silenceStart > 0L) now - silenceStart else 0L
                    if (silenceMs >= END_OF_SPEECH_MS || speechMs >= MAX_UTTERANCE_MS) {
                        val voicedMs = (speechMs - silenceMs).coerceAtLeast(0L)
                        Log.i(TAG, "utterance captured: ${pcmOut.size()} bytes, voiced=${voicedMs}ms, total=${speechMs}ms, peak=${peakRms.toInt()}, floor=${noiseFloor.toInt()}")
                        if (voicedMs < 100L) {
                            liveStream?.cancel()
                            liveStream = null
                            return CaptureResult.ShortNoise
                        }
                        val stream = liveStream
                        if (stream != null) {
                            liveStream = null
                            val liveText = stream.finishAndAwait()
                            return if (!liveText.isNullOrBlank()) {
                                CaptureResult.Transcript(liveText)
                            } else {
                                CaptureResult.ShortNoise
                            }
                        }
                        return CaptureResult.Audio(pcmOut.toByteArray())
                    }
                }
            }
            return CaptureResult.Timeout
        } finally {
            liveStream?.cancel()
        }
    }

    private fun hasNativeCloudAsr(): Boolean = when (VoiceConfig.provider) {
        VoiceProvider.DeepSeek -> VoiceConfig.deepseekKey.isNotBlank()
        VoiceProvider.DashScope -> VoiceConfig.dashscopeKey.isNotBlank()
        VoiceProvider.Custom -> VoiceConfig.customBaseUrl.isNotBlank() && VoiceConfig.customKey.isNotBlank()
        VoiceProvider.Doubao, VoiceProvider.Gemini -> false
    }

    private suspend fun transcribeAudio(pcm: ByteArray): String {
        // Non-realtime providers prefer iFlytek streaming ASR (faster, real-time partial text);
        // fall back to provider's single-key native HTTP ASR when iFlytek is not configured or exhausted.
        if (VoiceConfig.hasIflytekAsr && !VoiceIflytekAsr.isQuotaExhausted()) {
            val xf = runCatching {
                VoiceIflytekAsr.transcribe(pcm) { partial ->
                    scope.launch {
                        if (visible && !isTvMediaPlaying()) userText = partial
                    }
                }
            }.onFailure { e ->
                Log.w(TAG, "iFlytek ASR failed: ${e.message}")
            }.getOrDefault("")
            if (xf.isNotBlank()) return xf
        }
        val native = runCatching {
            when (VoiceConfig.provider) {
                VoiceProvider.DeepSeek -> transcribeDeepSeekAsr(pcm)
                VoiceProvider.DashScope -> transcribeDashScopeAsr(pcm)
                VoiceProvider.Custom -> transcribeCustomOpenAiAsr(pcm)
                VoiceProvider.Doubao, VoiceProvider.Gemini -> ""
            }
        }.onFailure { e ->
            Log.w(TAG, "native ASR (${VoiceConfig.provider.key}) failed: ${e.message}")
        }.getOrDefault("")
        if (native.isNotBlank()) {
            scope.launch {
                if (visible && !isTvMediaPlaying()) userText = native
            }
        }
        return native
    }

    private fun pcmToWav(pcm: ByteArray, sampleRate: Int = SAMPLE_RATE_IN): ByteArray {
        val dataSize = pcm.size
        val byteRate = sampleRate * 2 // 16-bit mono
        val out = ByteArray(44 + dataSize)
        fun putStr(off: Int, s: String) { for (i in s.indices) out[off + i] = s[i].code.toByte() }
        fun putIntLE(off: Int, v: Int) {
            out[off] = (v and 0xFF).toByte()
            out[off + 1] = ((v ushr 8) and 0xFF).toByte()
            out[off + 2] = ((v ushr 16) and 0xFF).toByte()
            out[off + 3] = ((v ushr 24) and 0xFF).toByte()
        }
        fun putShortLE(off: Int, v: Int) {
            out[off] = (v and 0xFF).toByte()
            out[off + 1] = ((v ushr 8) and 0xFF).toByte()
        }
        putStr(0, "RIFF")
        putIntLE(4, 36 + dataSize)
        putStr(8, "WAVE")
        putStr(12, "fmt ")
        putIntLE(16, 16)
        putShortLE(20, 1) // PCM
        putShortLE(22, 1) // mono
        putIntLE(24, sampleRate)
        putIntLE(28, byteRate)
        putShortLE(32, 2) // block align
        putShortLE(34, 16) // bits per sample
        putStr(36, "data")
        putIntLE(40, dataSize)
        System.arraycopy(pcm, 0, out, 44, dataSize)
        return out
    }

    private fun postMultipartAudio(url: String, apiKey: String, wav: ByteArray, model: String? = null): String {
        val boundary = "----ACPlusAsr${System.nanoTime()}"
        val body = ByteArrayOutputStream(wav.size + 512)
        if (!model.isNullOrBlank()) {
            body.write("--$boundary\r\n".toByteArray(Charsets.UTF_8))
            body.write("Content-Disposition: form-data; name=\"model\"\r\n\r\n".toByteArray(Charsets.UTF_8))
            body.write("$model\r\n".toByteArray(Charsets.UTF_8))
        }
        body.write("--$boundary\r\n".toByteArray(Charsets.UTF_8))
        body.write("Content-Disposition: form-data; name=\"file\"; filename=\"speech.wav\"\r\n".toByteArray(Charsets.UTF_8))
        body.write("Content-Type: audio/wav\r\n\r\n".toByteArray(Charsets.UTF_8))
        body.write(wav)
        body.write("\r\n--$boundary--\r\n".toByteArray(Charsets.UTF_8))
        val payload = body.toByteArray()

        val conn = (URL(url).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = 10_000
            readTimeout = 20_000
            doOutput = true
            setRequestProperty("Authorization", "Bearer $apiKey")
            setRequestProperty("Content-Type", "multipart/form-data; boundary=$boundary")
            setFixedLengthStreamingMode(payload.size)
        }
        return try {
            conn.outputStream.use { it.write(payload) }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val resp = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
            if (code !in 200..299) error("HTTP $code: ${resp.take(180)}")
            JSONObject(resp).optString("text", "").trim()
        } finally {
            conn.disconnect()
        }
    }

    private suspend fun transcribeDeepSeekAsr(pcm: ByteArray): String = withContext(Dispatchers.IO) {
        val key = VoiceConfig.deepseekKey
        if (key.isBlank() || pcm.isEmpty()) return@withContext ""
        val text = postMultipartAudio(DEEPSEEK_ASR_URL, key, pcmToWav(pcm))
        Log.i(TAG, "DeepSeek native ASR -> $text")
        text
    }

    private suspend fun transcribeDashScopeAsr(pcm: ByteArray): String = withContext(Dispatchers.IO) {
        val key = VoiceConfig.dashscopeKey
        if (key.isBlank() || pcm.isEmpty()) return@withContext ""
        val b64 = Base64.encodeToString(pcmToWav(pcm), Base64.NO_WRAP)
        val req = JSONObject()
            .put("model", "qwen3-asr-flash")
            .put(
                "messages",
                JSONArray().put(
                    JSONObject()
                        .put("role", "user")
                        .put(
                            "content",
                            JSONArray().put(
                                JSONObject()
                                    .put("type", "input_audio")
                                    .put("input_audio", JSONObject().put("data", "data:audio/wav;base64,$b64")),
                            ),
                        ),
                ),
            )
        val conn = (URL(DASHSCOPE_CHAT_URL).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = 10_000
            readTimeout = 20_000
            doOutput = true
            setRequestProperty("Authorization", "Bearer $key")
            setRequestProperty("Content-Type", "application/json; charset=utf-8")
        }
        try {
            conn.outputStream.use { it.write(req.toString().toByteArray(Charsets.UTF_8)) }
            val code = conn.responseCode
            val stream = if (code in 200..299) conn.inputStream else conn.errorStream
            val resp = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
            if (code !in 200..299) error("HTTP $code: ${resp.take(180)}")
            val text = JSONObject(resp)
                .optJSONArray("choices")
                ?.optJSONObject(0)
                ?.optJSONObject("message")
                ?.optString("content", "")
                .orEmpty()
                .trim()
            Log.i(TAG, "DashScope native ASR -> $text")
            text
        } finally {
            conn.disconnect()
        }
    }

    private suspend fun transcribeCustomOpenAiAsr(pcm: ByteArray): String = withContext(Dispatchers.IO) {
        val chatUrl = VoiceConfig.resolvedCustomChatUrl()
        val key = VoiceConfig.customKey
        if (chatUrl.isBlank() || key.isBlank() || pcm.isEmpty()) return@withContext ""
        val asrUrl = if (chatUrl.endsWith("/chat/completions")) {
            chatUrl.removeSuffix("/chat/completions") + "/audio/transcriptions"
        } else {
            chatUrl.trimEnd('/') + "/audio/transcriptions"
        }
        val text = postMultipartAudio(asrUrl, key, pcmToWav(pcm), model = "whisper-1")
        Log.i(TAG, "Custom OpenAI ASR -> $text")
        text
    }

    private data class AgentTurnResult(val reply: String, val silent: Boolean, val ignored: Boolean = false)

    private data class ChatEndpoint(val url: String, val key: String, val candidates: List<String>)

    private fun resolveChatEndpoint(): ChatEndpoint = when (VoiceConfig.provider) {
        VoiceProvider.DashScope -> ChatEndpoint(
            url = DASHSCOPE_CHAT_URL,
            key = VoiceConfig.dashscopeKey,
            candidates = VoiceModelDiscovery.dashScopeCandidates(VoiceModelDiscovery.Role.Chat, VoiceConfig.dashscopeKey),
        )
        VoiceProvider.Doubao -> {
            val custom = VoiceConfig.doubaoModel
            val list = buildList {
                if (custom.isNotBlank()) add(custom)
                add("doubao-seed-2-1-lite-261215")
                add("doubao-seed-2-2-turbo-261215")
                add("doubao-seed-1-6-flash-250828")
            }.distinct()
            ChatEndpoint(
                url = DOUBAO_CHAT_URL,
                key = VoiceConfig.doubaoKey,
                candidates = list,
            )
        }
        VoiceProvider.Custom -> ChatEndpoint(
            url = VoiceConfig.resolvedCustomChatUrl(),
            key = VoiceConfig.customKey,
            candidates = listOf(VoiceConfig.customModel).filter { it.isNotBlank() },
        )
        VoiceProvider.DeepSeek, VoiceProvider.Gemini -> ChatEndpoint(
            url = DEEPSEEK_CHAT_URL,
            key = VoiceConfig.deepseekKey,
            candidates = listOf("deepseek-chat"),
        )
    }

    private suspend fun chatWithTools(userMsg: String, guarded: Boolean = false): AgentTurnResult {
        if (history.isEmpty()) {
            history.add(JSONObject().put("role", "system").put("content", systemPrompt()))
        } else {
            // Keep system prompt fresh so newly saved long-term memories take effect immediately
            history[0] = JSONObject().put("role", "system").put("content", systemPrompt())
        }
        // Keep history compact (system + last ~10 messages) and strictly valid for OpenAI/DeepSeek tool_calls schema
        while (history.size > 11) history.removeAt(1)
        sanitizeHistory()

        // Inject live TV context (<5ms) into the active user turn only (store clean text in history)
        val liveCtx = VoiceTools.buildLiveTvContext(app)
        val guardNote = if (guarded) "\n（注意：当前正在播放媒体，若内容明显是影片台词或无关闲聊请只回复 NO）" else ""
        val turnIdx = history.size
        history.add(JSONObject().put("role", "user").put("content", "$liveCtx$guardNote\n\n用户说：$userMsg"))

        val ep = resolveChatEndpoint()
        val tools = VoiceTools.openAiToolsJson()
        val silentActionTools = setOf(
            "open_app", "screen_control", "dpad", "back", "home", "click_text", "click_nth",
            "media_control", "set_volume", "set_brightness",
            "set_wallpaper", "set_screensaver", "control_trailer", "open_page", "global_search",
            "set_acplus_setting", "switch_input", "adb_shell",
        )
        val infoTools = setOf("list_apps", "list_inputs", "get_weather")

        try {
            repeat(15) { stepIdx ->
                val msgsArr = JSONArray()
                history.forEach { msgsArr.put(it) }

                var resp: JSONObject? = null
                var lastErr: Exception? = null
                val t0 = SystemClock.elapsedRealtime()
                for ((idx, model) in ep.candidates.withIndex()) {
                    var disableThink = true
                    var modelSucceeded = false
                    while (true) {
                        val payload = JSONObject()
                            .put("model", model)
                            .put("messages", msgsArr)
                            .put("tools", tools)
                            .put("tool_choice", "auto")
                            .put("temperature", 0.2)
                            .put("max_tokens", 180)
                        var sentThinkFlag = false
                        if (disableThink) {
                            when (VoiceConfig.provider) {
                                VoiceProvider.DashScope -> {
                                    payload.put("enable_thinking", false)
                                    sentThinkFlag = true
                                }
                                VoiceProvider.Doubao, VoiceProvider.DeepSeek -> {
                                    payload.put("thinking", JSONObject().put("type", "disabled"))
                                    sentThinkFlag = true
                                }
                                else -> Unit
                            }
                        }
                        try {
                            resp = httpPostJson(ep.url, ep.key, payload, readTimeoutMs = 10_000)
                            val usage = resp?.optJSONObject("usage")
                            val tokInfo = if (usage != null) {
                                val pt = usage.optInt("prompt_tokens")
                                val ct = usage.optInt("completion_tokens")
                                VoiceUsage.recordLlmUsage(pt, ct)
                                " tokens=$pt+$ct"
                            } else ""
                            Log.i(TAG, "LLM [$model] ${SystemClock.elapsedRealtime() - t0}ms$tokInfo")
                            if (VoiceConfig.provider == VoiceProvider.DashScope) {
                                VoiceModelDiscovery.markWinner(VoiceProvider.DashScope, VoiceModelDiscovery.Role.Chat, model)
                            }
                            modelSucceeded = true
                            break
                        } catch (e: Exception) {
                            lastErr = e
                            val m = e.message.orEmpty()
                            // Surface account arrearage / insufficient balance immediately instead of masking with another error
                            if (m.contains("余额不足") || m.contains("欠费")) throw e
                            if (sentThinkFlag && m.contains("400")) {
                                disableThink = false
                                continue
                            }
                            if ((m.contains("400") || m.contains("404") || m.contains("429")) && idx + 1 < ep.candidates.size) {
                                if (VoiceConfig.provider == VoiceProvider.DashScope) {
                                    VoiceModelDiscovery.markFailed(VoiceProvider.DashScope, VoiceModelDiscovery.Role.Chat, model)
                                }
                                Log.w(TAG, "LLM [$model] failed ($m), trying ${ep.candidates[idx + 1]}")
                                break
                            }
                            throw e
                        }
                    }
                    if (modelSucceeded) break
                }
                val finalResp = resp ?: throw (lastErr ?: IllegalStateException("无可用对话模型"))
                val msg = finalResp.optJSONArray("choices")?.optJSONObject(0)?.optJSONObject("message")
                    ?: return AgentTurnResult("抱歉，刚刚没有收到回复。", silent = false)
                history.add(msg)

                val toolCalls = msg.optJSONArray("tool_calls")
                if (toolCalls == null || toolCalls.length() == 0) {
                    val content = msg.optString("content", "").trim()
                    val normalized = content.trimEnd('.', '。', '!', '！', ' ')
                    if (normalized.equals("NO", ignoreCase = true) || normalized.equals("IGNORE", ignoreCase = true)) {
                        // Roll back the ENTIRE ignored turn cleanly (including any intermediate tool_calls/tool entries)!
                        while (history.size > turnIdx) history.removeAt(history.lastIndex)
                        return AgentTurnResult("", silent = true, ignored = true)
                    }
                    if (normalized.isEmpty() || normalized.equals("SILENT", ignoreCase = true)) {
                        return AgentTurnResult("", silent = true)
                    }
                    return AgentTurnResult(content, silent = false)
                }
                var lastReply: String? = null
                var allSilent = true
                var needsLlmSummary = false
                var wantsContinue = false
                for (i in 0 until toolCalls.length()) {
                    val tc = toolCalls.optJSONObject(i) ?: continue
                    val id = tc.optString("id")
                    val fn = tc.optJSONObject("function") ?: continue
                    val fnName = fn.optString("name")
                    val argsObj = runCatching { JSONObject(fn.optString("arguments", "{}")) }.getOrDefault(JSONObject())
                    val continueAfter = argsObj.optBoolean("continue_after", false) && stepIdx < 14
                    withContext(Dispatchers.Main) { statusHint = "正在执行…" }
                    var result = VoiceTools.execute(app, fnName, argsObj)
                    if (fnName == "global_search" && stepIdx < 14 &&
                        (result.contains("未进入搜索结果") || result.contains("未开放直接搜索") || result.contains("不支持系统全局搜索"))
                    ) {
                        wantsContinue = true
                    }
                    if (fnName == "media_control" && stepIdx < 14 && result.contains("未检测到活跃播放器")) {
                        wantsContinue = true
                    }
                    if (fnName == "screen_control" && stepIdx < 14 && (result.contains("没找到") || result.contains("失败"))) {
                        wantsContinue = true
                    }
                    if (continueAfter) {
                        wantsContinue = true
                        // Wait for new page / app transition to render, then feed live UI items back to the Agent
                        if (fnName != "see_screen") {
                            var freshItems: List<VoiceAccessibilityService.ScreenItem> = emptyList()
                            if (fnName == "open_app") {
                                // Smart cold-start wait: poll up to 4.5s until the target app finishes loading its UI
                                val deadline = SystemClock.elapsedRealtime() + 4_500L
                                delay(500L)
                                while (SystemClock.elapsedRealtime() < deadline) {
                                    val pkg = VoiceAccessibilityService.activePackage()
                                    val items = VoiceAccessibilityService.collectScreenItems(preferContentCards = false).take(26)
                                    if (pkg.isNotEmpty() && pkg != app.packageName && items.size >= 3) {
                                        freshItems = items
                                        break
                                    }
                                    delay(350L)
                                }
                                if (freshItems.isEmpty()) {
                                    freshItems = VoiceAccessibilityService.collectScreenItems(preferContentCards = false).take(26)
                                }
                            } else {
                                delay(650L)
                                freshItems = VoiceAccessibilityService.collectScreenItems(preferContentCards = false).take(26)
                            }
                            val freshScreen = if (freshItems.isNotEmpty()) {
                                freshItems.joinToString(" | ") { "${it.index}.${it.label}" }
                            } else {
                                "当前画面无文字控件"
                            }
                            result = "$result\n[操作后最新画面元素]：$freshScreen"
                        }
                    }
                    history.add(
                        JSONObject()
                            .put("role", "tool")
                            .put("tool_call_id", id)
                            .put("content", result),
                    )
                    if (fnName in infoTools || (fnName == "screen_control" && argsObj.optString("action") == "list")) {
                        needsLlmSummary = true
                        allSilent = false
                    } else if (fnName == "show_app_picker") {
                        // The frosted choice card already displays the title on screen: stay silent so the mic
                        // hears "第一个" / "第二个" immediately with zero TTS delay or audio collision!
                        lastReply = result
                    } else if (fnName == "see_screen") {
                        lastReply = result
                        if (!result.startsWith("已")) allSilent = false
                    } else {
                        lastReply = result
                        if (fnName !in silentActionTools) allSilent = false
                    }
                }
                if (!wantsContinue && !needsLlmSummary && !lastReply.isNullOrBlank()) {
                    return AgentTurnResult(lastReply, silent = allSilent)
                }
            }
            return AgentTurnResult("已处理完成。", silent = true)
        } finally {
            // Strip bulky live TV context & stale screen dumps from stored history so subsequent turns save tokens
            if (turnIdx < history.size && history[turnIdx].optString("role") == "user") {
                history[turnIdx] = JSONObject().put("role", "user").put("content", userMsg)
            }
            for (i in (turnIdx + 1) until history.size) {
                val item = history[i]
                if (item.optString("role") == "tool") {
                    val c = item.optString("content", "")
                    val cut = c.indexOf("\n[操作后最新画面元素]")
                    if (cut > 0) item.put("content", c.substring(0, cut))
                }
            }
            sanitizeHistory()
        }
    }

    /** Ensures history[1..] always starts with `user` and every `tool` / `tool_calls` pair is strictly intact. */
    private fun sanitizeHistory() {
        while (history.size > 1 && history[1].optString("role") != "user") {
            history.removeAt(1)
        }
        val clean = ArrayList<JSONObject>(history.size)
        if (history.isNotEmpty()) clean.add(history[0])
        var i = 1
        while (i < history.size) {
            val m = history[i]
            val role = m.optString("role")
            when {
                role == "tool" -> {
                    // Orphaned tool result without preceding assistant(tool_calls) — drop it
                    i++
                }
                role == "assistant" && (m.optJSONArray("tool_calls")?.length() ?: 0) > 0 -> {
                    val expectedIds = HashSet<String>()
                    val arr = m.optJSONArray("tool_calls") ?: run { i++; continue }
                    for (k in 0 until arr.length()) {
                        arr.optJSONObject(k)?.optString("id")?.takeIf { it.isNotEmpty() }?.let { expectedIds.add(it) }
                    }
                    val replies = ArrayList<JSONObject>()
                    var j = i + 1
                    while (j < history.size && history[j].optString("role") == "tool") {
                        replies.add(history[j])
                        j++
                    }
                    val repliedIds = replies.mapNotNull { it.optString("tool_call_id").takeIf { id -> id.isNotEmpty() } }.toSet()
                    if (expectedIds.isNotEmpty() && repliedIds.containsAll(expectedIds)) {
                        clean.add(m)
                        clean.addAll(replies)
                    }
                    i = j
                }
                else -> {
                    clean.add(m)
                    i++
                }
            }
        }
        history.clear()
        history.addAll(clean)
    }

    private fun httpPostJson(
        urlStr: String,
        bearerKey: String,
        payload: JSONObject,
        readTimeoutMs: Int = 10_000,
    ): JSONObject {
        val conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
            requestMethod = "POST"
            connectTimeout = 4_500
            readTimeout = readTimeoutMs
            doOutput = true
            setRequestProperty("Connection", "close")
            setRequestProperty("Authorization", "Bearer $bearerKey")
            setRequestProperty("Content-Type", "application/json; charset=UTF-8")
        }
        try {
            conn.outputStream.use { it.write(payload.toString().toByteArray(Charsets.UTF_8)) }
            val code = conn.responseCode
            val body = (if (code in 200..299) conn.inputStream else conn.errorStream)
                ?.bufferedReader(Charsets.UTF_8)?.use { it.readText() }.orEmpty()
            if (code !in 200..299) {
                Log.w(TAG, "LLM HTTP $code: $body")
                if (body.contains("Arrearage", ignoreCase = true) || body.contains("overdue-payment", ignoreCase = true)) {
                    error("账号已欠费，请前往平台充值")
                }
                if (body.contains("insufficient balance", ignoreCase = true) || body.contains("Insufficient Balance", ignoreCase = true)) {
                    error("账号余额不足，请前往平台充值")
                }
                error("对话请求失败（HTTP $code）")
            }
            return JSONObject(body)
        } finally {
            conn.disconnect()
        }
    }

    private fun isOwnTtsEcho(text: String): Boolean {
        val spoken = lastSpokenText
        if (spoken.isBlank() || SystemClock.elapsedRealtime() - lastSpokenAt > 5_000L) return false
        val cleanText = text.replace(Regex("[，。！？、,.!?\\s]"), "")
        val cleanSpoken = spoken.replace(Regex("[，。！？、,.!?\\s]"), "")
        return cleanText.length >= 2 && cleanSpoken.contains(cleanText)
    }

    /**
     * Speaks [reply] while listening with hardware AEC for voice barge-in.
     * If the user starts speaking over the assistant, stops TTS immediately (<10ms) and returns
     * the 360ms pre-roll PCM so the interrupting command is captured cleanly without clipping.
     */
    @SuppressLint("MissingPermission")
    private suspend fun speakWithBargeIn(reply: String): ByteArray? {
        if (!VoiceConfig.hasIflytekAsr) {
            speakAndWait(reply)
            return null
        }
        var capturedPreRoll: ByteArray? = null
        val monitorJob = scope.launch(Dispatchers.IO) {
            // Wait until TTS audio is actually outputting from the TV speakers so we calibrate
            // against REAL TTS speaker echo rather than the silent Edge-TTS network download window!
            while (coroutineContextActive() && state == VoiceState.Speaking && !VoiceTts.isAudioPlaying) {
                delay(30)
            }
            if (!coroutineContextActive() || state != VoiceState.Speaking) return@launch
            delay(220)
            val minBuf = AudioRecord.getMinBufferSize(
                SAMPLE_RATE_IN, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT,
            ).coerceAtLeast(3200)
            val recorder = createRecorder(minBuf * 2, preferAec = true) ?: return@launch
            // On TVs whose HAL rejects VOICE_COMMUNICATION (source=7) and falls back to VOICE_RECOGNITION (source=6),
            // there is no hardware AEC: the TV's own TTS speaker right next to the built-in mic hits RMS ~2200+
            // (louder than sofa speech ~1300) and would self-interrupt and transcribe its own echo!
            // In that case, skip blind RMS barge-in (user can still interrupt instantly via remote Voice key).
            if (recorder.audioSource != MediaRecorder.AudioSource.VOICE_COMMUNICATION) {
                Log.i(TAG, "barge-in skipped: no hardware AEC (source=${recorder.audioSource})")
                runCatching { recorder.release() }
                return@launch
            }
            val effects = attachEffects(recorder.audioSessionId)
            val frameShorts = 320
            val buf = ShortArray(frameShorts)
            val ring = ArrayDeque<ByteArray>(18)
            var echoFloor = 450.0
            var calibSum = 0.0
            var calibCount = 0
            var speechFrames = 0
            var peakRms = 0.0
            try {
                recorder.startRecording()
                while (coroutineContextActive() && state == VoiceState.Speaking && VoiceTts.isAudioPlaying) {
                    val n = recorder.read(buf, 0, frameShorts)
                    if (n <= 0) {
                        delay(15)
                        continue
                    }
                    val rms = rmsOf(buf, n)
                    if (rms > peakRms) peakRms = rms
                    val bytes = shortsToBytes(buf, n)
                    if (ring.size >= 18) ring.removeFirst()
                    ring.addLast(bytes)

                    if (calibCount < 10) {
                        calibSum += rms
                        calibCount++
                        echoFloor = (calibSum / calibCount).coerceAtLeast(300.0)
                        continue
                    }
                    val threshold = (echoFloor * 1.95).coerceIn(1100.0, 3200.0)
                    if (rms > threshold) {
                        speechFrames++
                        if (speechFrames >= 4) { // 80ms sustained human voice over TTS echo
                            Log.i(TAG, "voice barge-in detected (rms=${rms.toInt()}, echoFloor=${echoFloor.toInt()}, thr=${threshold.toInt()})")
                            capturedPreRoll = ByteArrayOutputStream().apply { ring.forEach { write(it) } }.toByteArray()
                            VoiceTts.stop()
                            return@launch
                        }
                    } else {
                        speechFrames = (speechFrames - 1).coerceAtLeast(0)
                        echoFloor = echoFloor * 0.90 + rms * 0.10
                    }
                }
                Log.d(TAG, "barge-in monitor ended without trigger (peak=${peakRms.toInt()}, echoFloor=${echoFloor.toInt()})")
            } catch (_: Exception) {
            } finally {
                releaseEffects(effects)
                runCatching { recorder.stop() }
                runCatching { recorder.release() }
            }
        }
        try {
            speakAndWait(reply)
        } finally {
            monitorJob.cancel()
            runCatching { monitorJob.join() }
        }
        return capturedPreRoll
    }

    /**
     * Speaks [reply] while monitoring the ALREADY-OPEN [sessionStream] for user voice barge-in.
     * Zero second-AudioRecord conflict, instant interruption when the user speaks over TTS!
     */
    private suspend fun speakOnStreamWithBargeIn(
        reply: String,
        sessionStream: SessionAudioStream,
    ): ByteArray? {
        // Very short replies (<12 chars) finish in ~1.2s; skip mic barge-in to avoid self-interruption
        if (reply.length < 12) {
            speakAndWait(reply)
            return null
        }
        sessionStream.drain()
        var capturedPreRoll: ByteArray? = null
        val monitorJob = scope.launch(Dispatchers.IO) {
            val ring = ArrayDeque<ByteArray>(16)
            var ttsFloor = 900.0
            var ttsAudioStarted = false
            var calibCount = 0
            var calibSum = 0.0
            var hotFrames = 0
            while (coroutineContextActive() && !sessionStream.closed) {
                val buf = withTimeoutOrNull(120) { sessionStream.frames.receive() } ?: continue
                val n = buf.size
                val rms = rmsOf(buf, n)
                val bytes = shortsToBytes(buf, n)
                if (ring.size >= 16) ring.removeFirst()
                ring.addLast(bytes)

                // Wait until TTS speaker audio ACTUALLY starts (not during Edge TTS network fetch!),
                // otherwise calibrating on silence causes the very first TTS syllable to self-interrupt!
                if (!ttsAudioStarted) {
                    if (rms >= 320.0) ttsAudioStarted = true
                    continue
                }
                // Calibrate actual TTS playback echo floor over ~400ms (20 frames)
                if (calibCount < 20) {
                    calibSum += rms.coerceAtMost(2400.0)
                    calibCount++
                    ttsFloor = (calibSum / calibCount).coerceIn(500.0, 2200.0)
                    continue
                }
                val bargeThreshold = (ttsFloor * 1.75).coerceIn(1350.0, 3200.0)
                if (rms > bargeThreshold) {
                    hotFrames++
                    if (hotFrames >= 5) { // ~100ms normal-volume user speech clearly above TV TTS speaker
                        Log.i(TAG, "stream barge-in triggered! rms=${rms.toInt()} floor=${ttsFloor.toInt()} thr=${bargeThreshold.toInt()}")
                        capturedPreRoll = ByteArrayOutputStream().apply { ring.forEach { write(it) } }.toByteArray()
                        VoiceTts.stop()
                        break
                    }
                } else {
                    hotFrames = (hotFrames - 1).coerceAtLeast(0)
                    if (rms > 250.0) {
                        ttsFloor = ttsFloor * 0.90 + rms.coerceAtMost(2400.0) * 0.10
                    }
                }
            }
        }
        try {
            speakAndWait(reply)
        } finally {
            monitorJob.cancel()
            runCatching { monitorJob.join() }
        }
        return capturedPreRoll
    }

    private suspend fun speakAndWait(text: String) {
        acquireDuckAudioFocus()
        try {
            VoiceTts.speakAndWait(text)
        } finally {
            releaseVoiceAudioFocus()
        }
    }

    fun presentAppChoices(
        title: String,
        choices: List<VoiceTools.AppChoice>,
        searchQuery: String = "",
    ) {
        if (!started) return
        currentAppChoices = choices
        pendingSearchQuery = searchQuery.trim()
        VoiceOverlayService.showAppChoices(app, title, choices) { picked ->
            val q = pendingSearchQuery
            currentAppChoices = emptyList()
            pendingSearchQuery = ""
            VoiceOverlayService.hideAppChoices()
            VoiceTts.stop()
            scope.launch(Dispatchers.IO) {
                VoiceTools.execute(app, "open_app", JSONObject().put("query", picked.packageName))
                if (q.isNotBlank()) {
                    withContext(Dispatchers.Main) {
                        state = VoiceState.Thinking
                        statusHint = "正在「${picked.label}」里找「$q」…"
                    }
                    delay(1800)
                    val turn = runCatching {
                        chatWithTools(
                            "用户已选择在「${picked.label}」中观看「$q」，该应用已打开。请查看当前画面并帮用户在应用内搜索和播放「$q」，中间步骤请设 continue_after=true。",
                            guarded = false,
                        )
                    }.getOrNull()
                    withContext(Dispatchers.Main) {
                        if (turn != null && turn.reply.isNotBlank() && !turn.silent) {
                            assistantText = turn.reply
                        }
                        state = VoiceState.Idle
                    }
                }
            }
        }
    }

    fun dismissAppChoices() {
        currentAppChoices = emptyList()
        pendingSearchQuery = ""
        VoiceOverlayService.hideAppChoices()
    }

    // -------------------------------------------------------------------------
    // Backend 2A: Alibaba DashScope Qwen-Omni-Realtime WebSocket (Full-Duplex)
    // -------------------------------------------------------------------------
    @SuppressLint("MissingPermission")
    private suspend fun runDashScopeRealtimeSession(): Boolean {
        val key = VoiceConfig.dashscopeKey
        if (key.isBlank()) return false
        val model = "qwen3-omni-flash-realtime"
        val wsUrl = "wss://dashscope.aliyuncs.com/api-ws/v1/realtime?model=$model"

        val outMinBuf = AudioTrack.getMinBufferSize(
            SAMPLE_RATE_OUT, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT,
        ).coerceAtLeast(4800)
        val track = AudioTrack(
            AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build(),
            AudioFormat.Builder()
                .setSampleRate(SAMPLE_RATE_OUT)
                .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .build(),
            outMinBuf * 4,
            AudioTrack.MODE_STREAM,
            android.media.AudioManager.AUDIO_SESSION_ID_GENERATE,
        )
        track.play()

        val setupDone = AtomicBoolean(false)
        val wsClosed = AtomicBoolean(false)
        var closeReason = ""
        var lastActivityAt = System.currentTimeMillis()
        var wsRef: MiniWebSocket? = null
        val replyBuf = StringBuilder()

        fun buildRealtimeTools(): JSONArray {
            val decls = VoiceTools.geminiDeclarationsJson()
            val out = JSONArray()
            for (i in 0 until decls.length()) {
                val d = decls.optJSONObject(i) ?: continue
                out.put(
                    JSONObject()
                        .put("type", "function")
                        .put("name", d.optString("name"))
                        .put("description", d.optString("description"))
                        .put("parameters", d.optJSONObject("parameters") ?: JSONObject().put("type", "object")),
                )
            }
            return out
        }

        val handleEvent: (String) -> Unit = { msg ->
            lastActivityAt = System.currentTimeMillis()
            runCatching {
                val root = JSONObject(msg)
                when (root.optString("type")) {
                    "session.created" -> {
                        val update = JSONObject()
                            .put("type", "session.update")
                            .put(
                                "session",
                                JSONObject()
                                    .put("modalities", JSONArray().put("text").put("audio"))
                                    .put("instructions", systemPrompt())
                                    .put("voice", "Cherry")
                                    .put("input_audio_format", "pcm16")
                                    .put("output_audio_format", "pcm16")
                                    .put(
                                        "turn_detection",
                                        JSONObject()
                                            .put("type", "server_vad")
                                            .put("threshold", 0.5)
                                            .put("silence_duration_ms", 800),
                                    )
                                    .put("tools", buildRealtimeTools()),
                            )
                        wsRef?.sendText(update.toString())
                    }
                    "session.updated" -> {
                        setupDone.set(true)
                        scope.launch {
                            state = VoiceState.Listening
                            statusHint = "通义实时语音已连接，请说话…"
                        }
                    }
                    "input_audio_buffer.speech_started" -> {
                        replyBuf.setLength(0)
                        runCatching { track.pause(); track.flush(); track.play() }
                        scope.launch {
                            state = VoiceState.Listening
                            statusHint = "正在聆听…"
                        }
                    }
                    "conversation.item.input_audio_transcription.completed" -> {
                        val t = root.optString("transcript", "").trim()
                        if (t.isNotEmpty()) scope.launch { userText = t }
                    }
                    "response.audio_transcript.delta", "response.text.delta" -> {
                        val delta = root.optString("delta", "")
                        if (delta.isNotEmpty()) {
                            replyBuf.append(delta)
                            val snap = replyBuf.toString()
                            scope.launch { assistantText = snap }
                        }
                    }
                    "response.audio.delta" -> {
                        val b64 = root.optString("delta", "")
                        if (b64.isNotEmpty()) {
                            val audio = Base64.decode(b64, Base64.DEFAULT)
                            track.write(audio, 0, audio.size)
                            scope.launch {
                                if (state != VoiceState.Speaking) {
                                    state = VoiceState.Speaking
                                    statusHint = "通义正在回复（随时可插话打断）"
                                }
                            }
                        }
                    }
                    "response.function_call_arguments.done" -> {
                        val callId = root.optString("call_id")
                        val name = root.optString("name")
                        val argsStr = root.optString("arguments", "{}")
                        if (callId.isNotEmpty() && name.isNotEmpty()) {
                            scope.launch(Dispatchers.IO) {
                                val args = runCatching { JSONObject(argsStr) }.getOrElse { JSONObject() }
                                withContext(Dispatchers.Main) {
                                    state = VoiceState.Thinking
                                    statusHint = "正在执行：$name…"
                                }
                                val res = VoiceTools.execute(app, name, args)
                                val itemEvent = JSONObject()
                                    .put("type", "conversation.item.create")
                                    .put(
                                        "item",
                                        JSONObject()
                                            .put("type", "function_call_output")
                                            .put("call_id", callId)
                                            .put("output", res),
                                    )
                                wsRef?.sendText(itemEvent.toString())
                                wsRef?.sendText(JSONObject().put("type", "response.create").toString())
                            }
                        }
                    }
                    "response.done" -> {
                        replyBuf.setLength(0)
                        scope.launch {
                            state = VoiceState.Listening
                            statusHint = "正在聆听…（直接说话即可连续对话）"
                        }
                    }
                    "error" -> {
                        val errMsg = root.optJSONObject("error")?.optString("message").orEmpty()
                        Log.w(TAG, "DashScope Realtime error: $errMsg")
                        if (!setupDone.get()) {
                            closeReason = errMsg
                            wsClosed.set(true)
                        }
                    }
                }
            }
        }

        val ws = MiniWebSocket(
            url = wsUrl,
            extraHeaders = mapOf("Authorization" to "Bearer $key"),
            onOpen = {},
            onText = handleEvent,
            onBinary = { bytes -> handleEvent(String(bytes, Charsets.UTF_8)) },
            onClosed = { reason ->
                closeReason = reason
                wsClosed.set(true)
            },
        )
        wsRef = ws
        activeWs = ws
        withContext(Dispatchers.Main) { statusHint = "正在连接通义实时语音…" }
        ws.connectAsync()

        val inMinBuf = AudioRecord.getMinBufferSize(
            SAMPLE_RATE_IN, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT,
        ).coerceAtLeast(3200)
        val recorder = createRecorder(inMinBuf * 2) ?: run {
            ws.close()
            activeWs = null
            runCatching { track.stop(); track.release() }
            return false
        }
        val effects = attachEffects(recorder.audioSessionId)
        val chunkShorts = 1600 // 100ms chunks
        val readBuf = ShortArray(chunkShorts)

        try {
            var wait = 0
            while (!setupDone.get() && !wsClosed.get() && wait < 60 && coroutineContextActive()) {
                delay(100)
                wait++
            }
            if (!setupDone.get()) {
                Log.w(TAG, "DashScope Realtime handshake failed: ${closeReason.ifBlank { "timeout" }}")
                return false
            }

            recorder.startRecording()
            while (coroutineContextActive() && !wsClosed.get()) {
                val n = recorder.read(readBuf, 0, chunkShorts)
                if (n <= 0) {
                    delay(15)
                    continue
                }
                val rms = rmsOf(readBuf, n)
                if (rms > 450.0) lastActivityAt = System.currentTimeMillis()
                val norm = ((rms - 120.0) / 2200.0).coerceIn(0.0, 1.0).toFloat()
                withContext(Dispatchers.Main) { micLevel = micLevel * 0.65f + norm * 0.35f }

                val pcm = shortsToBytes(readBuf, n)
                val b64 = Base64.encodeToString(pcm, Base64.NO_WRAP)
                ws.sendText(
                    JSONObject()
                        .put("type", "input_audio_buffer.append")
                        .put("audio", b64)
                        .toString(),
                )

                if (System.currentTimeMillis() - lastActivityAt > CONTINUOUS_IDLE_TIMEOUT_MS + 6_000L) {
                    break
                }
            }
            return true
        } finally {
            ws.close()
            activeWs = null
            releaseEffects(effects)
            runCatching { recorder.stop() }
            runCatching { recorder.release() }
            runCatching { track.stop() }
            runCatching { track.release() }
        }
    }

    // -------------------------------------------------------------------------
    // Backend 2B: International 0-Cost Google Gemini Live WebSocket (Full-Duplex)
    // -------------------------------------------------------------------------
    @SuppressLint("MissingPermission")
    private suspend fun runGeminiLiveSession() {
        val key = VoiceConfig.geminiKey
        val wsUrl = "wss://generativelanguage.googleapis.com/ws/google.ai.generativelanguage.v1beta.GenerativeService.BidiGenerateContent?key=$key"

        val outMinBuf = AudioTrack.getMinBufferSize(
            SAMPLE_RATE_OUT, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT,
        ).coerceAtLeast(4800)
        val track = AudioTrack(
            AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                .build(),
            AudioFormat.Builder()
                .setSampleRate(SAMPLE_RATE_OUT)
                .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .build(),
            outMinBuf * 4,
            AudioTrack.MODE_STREAM,
            android.media.AudioManager.AUDIO_SESSION_ID_GENERATE,
        )
        track.play()

        val setupDone = AtomicBoolean(false)
        val wsClosed = AtomicBoolean(false)
        var closeReason = ""
        var lastActivityAt = System.currentTimeMillis()
        var wsRef: MiniWebSocket? = null

        // Gemini Live BidiGenerateContent sends JSON payloads in WebSocket Binary frames (opcode=2),
        // so both Text and Binary frames must go through the same UTF-8 JSON handler.
        val handleGeminiMessage: (String) -> Unit = { msg ->
            lastActivityAt = System.currentTimeMillis()
            runCatching {
                val root = JSONObject(msg)
                if (root.has("setupComplete")) {
                    setupDone.set(true)
                    scope.launch {
                        state = VoiceState.Listening
                        statusHint = "Gemini 实时语音已连接，请说话…"
                    }
                    return@runCatching
                }
                // Handle tool calls from Gemini Live
                root.optJSONObject("toolCall")?.optJSONArray("functionCalls")?.let { calls ->
                    scope.launch(Dispatchers.IO) {
                        val responses = JSONArray()
                        for (i in 0 until calls.length()) {
                            val c = calls.optJSONObject(i) ?: continue
                            val id = c.optString("id")
                            val name = c.optString("name")
                            val args = c.optJSONObject("args") ?: JSONObject()
                            withContext(Dispatchers.Main) {
                                state = VoiceState.Thinking
                                statusHint = "正在执行：$name…"
                            }
                            val res = VoiceTools.execute(app, name, args)
                            responses.put(
                                JSONObject()
                                    .put("id", id)
                                    .put("name", name)
                                    .put("response", JSONObject().put("result", res)),
                            )
                        }
                        val reply = JSONObject().put("toolResponse", JSONObject().put("functionResponses", responses))
                        wsRef?.sendText(reply.toString())
                    }
                }
                // Handle model audio + text + barge-in interruption
                root.optJSONObject("serverContent")?.let { sc ->
                    if (sc.optBoolean("interrupted", false)) {
                        runCatching { track.pause(); track.flush(); track.play() }
                        scope.launch { state = VoiceState.Listening; statusHint = "正在聆听…" }
                    }
                    sc.optJSONObject("modelTurn")?.optJSONArray("parts")?.let { parts ->
                        for (i in 0 until parts.length()) {
                            val p = parts.optJSONObject(i) ?: continue
                            p.optString("text", "").takeIf { it.isNotBlank() }?.let { txt ->
                                scope.launch { assistantText = txt }
                            }
                            p.optJSONObject("inlineData")?.let { inline ->
                                val b64 = inline.optString("data")
                                if (b64.isNotEmpty()) {
                                    val audio = Base64.decode(b64, Base64.DEFAULT)
                                    track.write(audio, 0, audio.size)
                                    scope.launch {
                                        if (state != VoiceState.Speaking) {
                                            state = VoiceState.Speaking
                                            statusHint = "Gemini 正在回复（随时可插话打断）"
                                        }
                                    }
                                }
                            }
                        }
                    }
                    if (sc.optBoolean("turnComplete", false)) {
                        scope.launch {
                            state = VoiceState.Listening
                            statusHint = "正在聆听…（直接说话即可连续对话）"
                        }
                    }
                }
            }
        }

        val ws = MiniWebSocket(
            url = wsUrl,
            onOpen = {
                val setup = JSONObject().put(
                    "setup",
                    JSONObject()
                        .put("model", GEMINI_LIVE_MODEL)
                        .put(
                            "generationConfig",
                            JSONObject()
                                .put("responseModalities", JSONArray().put("AUDIO"))
                                .put(
                                    "speechConfig",
                                    JSONObject().put(
                                        "voiceConfig",
                                        JSONObject().put("prebuiltVoiceConfig", JSONObject().put("voiceName", "Puck")),
                                    ),
                                ),
                        )
                        .put(
                            "systemInstruction",
                            JSONObject().put("parts", JSONArray().put(JSONObject().put("text", systemPrompt()))),
                        )
                        .put(
                            "tools",
                            JSONArray().put(JSONObject().put("functionDeclarations", VoiceTools.geminiDeclarationsJson())),
                        ),
                )
                wsRef?.sendText(setup.toString())
            },
            onText = handleGeminiMessage,
            onBinary = { bytes -> handleGeminiMessage(String(bytes, Charsets.UTF_8)) },
            onClosed = { reason ->
                closeReason = reason
                wsClosed.set(true)
            },
        )
        wsRef = ws
        activeWs = ws
        withContext(Dispatchers.Main) { statusHint = "正在连接 Gemini Live…" }
        ws.connectAsync()

        val inMinBuf = AudioRecord.getMinBufferSize(
            SAMPLE_RATE_IN, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT,
        ).coerceAtLeast(3200)
        val recorder = createRecorder(inMinBuf * 2) ?: error("麦克风打开失败")
        val effects = attachEffects(recorder.audioSessionId)
        val chunkShorts = 1600 // 100ms chunks
        val readBuf = ShortArray(chunkShorts)

        try {
            // Wait up to 8s for Gemini Live handshake
            var wait = 0
            while (!setupDone.get() && !wsClosed.get() && wait < 80 && coroutineContextActive()) {
                delay(100)
                wait++
            }
            if (!setupDone.get()) {
                error("Gemini Live 连接失败：${closeReason.ifBlank { "超时，请检查代理与 API Key" }}")
            }

            recorder.startRecording()
            while (coroutineContextActive() && !wsClosed.get()) {
                val n = recorder.read(readBuf, 0, chunkShorts)
                if (n <= 0) {
                    delay(15)
                    continue
                }
                val rms = rmsOf(readBuf, n)
                if (rms > 450.0) lastActivityAt = System.currentTimeMillis()
                val norm = ((rms - 120.0) / 2200.0).coerceIn(0.0, 1.0).toFloat()
                withContext(Dispatchers.Main) { micLevel = micLevel * 0.65f + norm * 0.35f }

                val pcm = shortsToBytes(readBuf, n)
                val b64 = Base64.encodeToString(pcm, Base64.NO_WRAP)
                val chunkMsg = JSONObject().put(
                    "realtimeInput",
                    JSONObject().put(
                        "mediaChunks",
                        JSONArray().put(
                            JSONObject()
                                .put("mimeType", "audio/pcm;rate=$SAMPLE_RATE_IN")
                                .put("data", b64),
                        ),
                    ),
                )
                ws.sendText(chunkMsg.toString())

                if (System.currentTimeMillis() - lastActivityAt > CONTINUOUS_IDLE_TIMEOUT_MS + 6_000L) {
                    break
                }
            }
        } finally {
            ws.close()
            activeWs = null
            releaseEffects(effects)
            runCatching { recorder.stop() }
            runCatching { recorder.release() }
            runCatching { track.stop() }
            runCatching { track.release() }
        }
    }

    // -------------------------------------------------------------------------
    // Helpers
    // -------------------------------------------------------------------------
    @Volatile private var builtinMicMuted = false

    private fun findBuiltinMic(): AudioDeviceInfo? {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.M || builtinMicMuted) return null
        val am = app.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return null
        return am.getDevices(AudioManager.GET_DEVICES_INPUTS)
            .firstOrNull { it.type == AudioDeviceInfo.TYPE_BUILTIN_MIC }
    }

    @SuppressLint("MissingPermission")
    private fun createRecorder(bufSize: Int, preferAec: Boolean = false, preferBuiltin: Boolean = false): AudioRecord? {
        // VOICE_RECOGNITION first for normal listening; VOICE_COMMUNICATION first during
        // barge-in so hardware AEC cancels TTS echo while preserving sofa-distance speech.
        // Active conversation uses auto-route (BT remote / USB / TV mic); passive standby uses
        // preferBuiltin so it only listens on far-field TV mic without lighting up the BT remote.
        val builtinMic = if (preferBuiltin) findBuiltinMic() else null
        val sources = when {
            preferBuiltin -> intArrayOf(
                MediaRecorder.AudioSource.VOICE_RECOGNITION,
                MediaRecorder.AudioSource.MIC,
            )
            preferAec -> intArrayOf(
                MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                MediaRecorder.AudioSource.VOICE_RECOGNITION,
                MediaRecorder.AudioSource.MIC,
            )
            else -> intArrayOf(
                MediaRecorder.AudioSource.VOICE_RECOGNITION,
                MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                MediaRecorder.AudioSource.MIC,
            )
        }
        for (src in sources) {
            val rec = runCatching {
                AudioRecord(src, SAMPLE_RATE_IN, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT, bufSize)
            }.getOrNull()
            if (rec != null && rec.state == AudioRecord.STATE_INITIALIZED) {
                if (builtinMic != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) {
                    val ok = runCatching { rec.setPreferredDevice(builtinMic) }.getOrDefault(false)
                    Log.i(TAG, "AudioRecord opened with source=$src buf=$bufSize preferBuiltinMic=$ok")
                } else {
                    Log.i(TAG, "AudioRecord opened with source=$src buf=$bufSize (auto-route)")
                }
                return rec
            }
            runCatching { rec?.release() }
        }
        return null
    }

    private fun attachEffects(sessionId: Int): List<AutoCloseable> {
        val out = ArrayList<AutoCloseable>(2)
        runCatching {
            if (AcousticEchoCanceler.isAvailable()) {
                AcousticEchoCanceler.create(sessionId)?.apply { enabled = true }?.let { fx ->
                    out.add(AutoCloseable { runCatching { fx.release() } })
                }
            }
        }
        runCatching {
            if (NoiseSuppressor.isAvailable()) {
                NoiseSuppressor.create(sessionId)?.apply { enabled = true }?.let { fx ->
                    out.add(AutoCloseable { runCatching { fx.release() } })
                }
            }
        }
        return out
    }

    private fun releaseEffects(list: List<AutoCloseable>) {
        list.forEach { runCatching { it.close() } }
    }

    private fun rmsOf(buf: ShortArray, len: Int): Double {
        var sum = 0.0
        for (i in 0 until len) {
            val v = buf[i].toDouble()
            sum += v * v
        }
        return sqrt(sum / len.coerceAtLeast(1))
    }

    private fun shortsToBytes(buf: ShortArray, len: Int): ByteArray {
        val out = ByteArray(len * 2)
        for (i in 0 until len) {
            val s = buf[i].toInt()
            out[i * 2] = (s and 0xFF).toByte()
            out[i * 2 + 1] = ((s shr 8) and 0xFF).toByte()
        }
        return out
    }

    private fun isExitCommand(text: String): Boolean {
        val t = text.trim().lowercase()
        return t in setOf("退下", "退下吧", "再见", "拜拜", "关闭", "关闭语音", "退出", "停止", "bye", "goodbye", "stop", "exit")
    }

    private suspend fun coroutineContextActive(): Boolean =
        kotlin.coroutines.coroutineContext.isActive
}

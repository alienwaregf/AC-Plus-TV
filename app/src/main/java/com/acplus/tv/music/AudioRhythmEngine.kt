package com.acplus.tv.music

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.audiofx.Visualizer
import android.os.SystemClock
import android.util.Log
import androidx.core.content.ContextCompat
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.pow
import kotlin.math.sin

/**
 * Hybrid audio rhythm engine for MusicNowPlayingShelf:
 * - Tier 1: Real-time FFT from android.media.audiofx.Visualizer(0) when RECORD_AUDIO is granted
 *   and the TV audio HAL exposes PCM output mix.
 * - Tier 2: Seamless organic musical harmonic synthesis fallback when Visualizer is unavailable
 *   or muted by HDMI eARC/passthrough, smoothly settling to calm stillness when paused.
 */
class AudioRhythmEngine(
    private val bandCount: Int = 16,
) {
    companion object {
        private const val TAG = "ACPlusAudioRhythm"
    }

    private var visualizer: Visualizer? = null
    private val rawBands = FloatArray(bandCount)
    private val smoothedBands = FloatArray(bandCount)

    @Volatile
    private var lastNonZeroFftMs = 0L
    @Volatile
    private var hasRealFftSignal = false

    // Logarithmic FFT bin boundaries for 16 musical bands (from sub-bass to crisp treble)
    private val binEdges = intArrayOf(
        1, 2, 3, 4, 5, 7, 9, 12, 16, 22, 30, 42, 58, 80, 112, 156, 220
    )

    fun start(context: Context) {
        if (visualizer != null) return
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) {
            return
        }
        runCatching {
            val v = Visualizer(0).apply {
                val range = Visualizer.getCaptureSizeRange()
                captureSize = minOf(512, range[1]).coerceAtLeast(range[0])
                setDataCaptureListener(
                    object : Visualizer.OnDataCaptureListener {
                        override fun onWaveFormDataCapture(v: Visualizer?, waveform: ByteArray?, samplingRate: Int) {}
                        override fun onFftDataCapture(v: Visualizer?, fft: ByteArray?, samplingRate: Int) {
                            if (fft != null && fft.size >= 32) {
                                processFft(fft)
                            }
                        }
                    },
                    Visualizer.getMaxCaptureRate() / 2,
                    false,
                    true,
                )
                enabled = true
            }
            visualizer = v
            Log.d(TAG, "Real-time Visualizer(0) started (captureSize=${v.captureSize})")
        }.onFailure {
            Log.d(TAG, "Visualizer(0) unavailable (${it.message}); using organic rhythm synthesis")
            stop()
        }
    }

    fun stop() {
        val v = visualizer ?: return
        visualizer = null
        hasRealFftSignal = false
        runCatching { v.enabled = false }
        runCatching { v.release() }
    }

    private fun processFft(fft: ByteArray) {
        val maxBin = fft.size / 2
        var maxEnergy = 0f
        for (b in 0 until bandCount) {
            val lo = binEdges[b].coerceIn(1, maxBin - 1)
            val hi = binEdges[b + 1].coerceIn(lo + 1, maxBin)
            var sum = 0f
            var count = 0
            for (k in lo until hi) {
                val re = fft[2 * k].toFloat()
                val im = fft[2 * k + 1].toFloat()
                val mag = hypot(re, im)
                sum += mag
                count++
            }
            val avg = if (count > 0) sum / count else 0f
            // Logarithmic perceptual scaling (Apple-style balanced visual energy, not spiky)
            val normalized = (ln(1f + avg * 0.45f) / 3.4f).coerceIn(0f, 1f)
            // Slight treble lift so high hats / vocals dance alongside bass
            val tilt = 0.85f + (b.toFloat() / bandCount) * 0.35f
            val v = (normalized * tilt).coerceIn(0f, 1f)
            rawBands[b] = v
            if (v > maxEnergy) maxEnergy = v
        }
        if (maxEnergy > 0.03f) {
            lastNonZeroFftMs = SystemClock.elapsedRealtime()
            hasRealFftSignal = true
        }
    }

    /**
     * Advances smoothed [outBands] (size [bandCount]) and returns current [bassEnergy] in 0f..1f.
     * Call once per animation frame (~30–60fps).
     */
    fun sample(isPlaying: Boolean, timeSec: Float, outBands: FloatArray): Float {
        val now = SystemClock.elapsedRealtime()
        val useRealFft = hasRealFftSignal && (now - lastNonZeroFftMs < 1_600L)

        for (i in 0 until bandCount) {
            val target = when {
                !isPlaying -> 0.06f
                useRealFft -> rawBands[i].coerceIn(0.08f, 1f)
                else -> organicBand(i, timeSec)
            }
            val cur = smoothedBands[i]
            // Fast musical attack, silky exponential release
            val rate = if (target > cur) 0.38f else 0.13f
            val next = cur + (target - cur) * rate
            smoothedBands[i] = next
            if (i < outBands.size) outBands[i] = next
        }

        // Sub-bass + bass average (first 4 bands) drives ambient aura breathing
        var bass = 0f
        val bassCount = minOf(4, bandCount)
        for (i in 0 until bassCount) bass += smoothedBands[i]
        return (bass / bassCount).coerceIn(0f, 1f)
    }

    /**
     * Multi-harmonic organic musical synthesis for TVs where Visualizer(0) is silenced
     * by HDMI eARC passthrough. Uses prime-ratio frequencies and a gentle center-weighted
     * acoustic bell curve so it breathes like real music rather than a robotic sine wave.
     */
    private fun organicBand(index: Int, t: Float): Float {
        val x = index.toFloat() / (bandCount - 1).coerceAtLeast(1)
        // Warm bell curve slightly favoring low-mids & vocals
        val envelope = 0.45f + 0.55f * sin(x * PI.toFloat()).pow(0.75f)
        val beat = 0.5f + 0.5f * sin(t * 2.15f + sin(t * 0.47f) * 1.4f)
        val w1 = 0.5f + 0.5f * sin(t * (2.8f + index * 0.37f) + index * 0.9f)
        val w2 = 0.5f + 0.5f * sin(t * (4.3f - index * 0.19f) + index * 1.7f)
        val w3 = 0.5f + 0.5f * sin(t * 1.31f + index * 0.55f)
        val accent = abs(sin(t * 1.07f + index * 0.23f)).pow(2.2f)
        val raw = (w1 * 0.42f + w2 * 0.28f + w3 * 0.15f + accent * 0.35f) * (0.55f + 0.45f * beat)
        return (0.12f + raw * envelope * 0.85f).coerceIn(0.10f, 0.96f)
    }
}

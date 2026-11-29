package com.skycatslab.angelika

import java.util.ArrayDeque

/**
 * Adaptive OUTPUT-MIX level observer. Each voice session starts from zero.
 *
 * We classify short *time windows*, rather than individual samples, because
 * low/high samples within one quiet window belong to the same noise floor.
 * The quiet marker is an upper envelope of qualified QUIET windows, not the
 * 90th percentile of the lower half of all samples.
 *
 * IMPORTANT: Android Visualizer(0) measures the playback mix. Amplitude alone
 * cannot prove that a given sound comes from ChatGPT. If the two window
 * populations do not separate reliably, automatic timeout stays disabled.
 */
internal class SessionOutputSilence {
    data class Snapshot(
        val ready: Boolean,
        val silencePeak: Float,
        val speechLevel: Float,
        val speechPeak: Float,
        val threshold: Float,
        val silentForMs: Long?,
        val sampleCount: Int
    )

    private data class Window(val median: Float, val upper: Float, val peak: Float)

    private val pending = ArrayList<Float>(8)
    private val windows = ArrayDeque<Window>()
    private var sampleCount = 0
    private var lastFitMs = 0L
    private var ready = false
    private var silencePeak = 0f
    private var speechLevel = 0f
    private var speechPeak = 0f
    private var threshold = Float.NaN
    private var lastSpeechMs = 0L
    private var speechStreak = 0

    fun reset() {
        pending.clear()
        windows.clear()
        sampleCount = 0
        lastFitMs = 0L
        ready = false
        silencePeak = 0f
        speechLevel = 0f
        speechPeak = 0f
        threshold = Float.NaN
        lastSpeechMs = 0L
        speechStreak = 0
    }

    fun update(now: Long, level: Float): Snapshot {
        val amplitude = level.coerceIn(0f, 1f)
        sampleCount++
        pending.add(amplitude)
        if (pending.size == 8) { // 2-second windows at 250 ms / sample
            val sorted = pending.sorted()
            windows.addLast(Window(
                median = (sorted[3] + sorted[4]) * 0.5f,
                upper = sorted[6], // ~upper envelope, ignores one isolated spike
                peak = sorted[7]
            ))
            pending.clear()
            while (windows.size > 60) windows.removeFirst() // last 2 minutes
        }
        if (windows.size >= 6 && (lastFitMs == 0L || now - lastFitMs >= 2000L)) {
            lastFitMs = now
            refit(now)
        }
        if (ready) {
            if (amplitude >= threshold) speechStreak++ else speechStreak = 0
            if (speechStreak >= 2) {
                lastSpeechMs = now
                // A stronger measured signal grows the scale without losing
                // the previously learned noise ceiling for this session.
                if (amplitude > speechPeak) {
                    speechPeak = amplitude
                    threshold = midpointOrInvalid(silencePeak, speechPeak)
                    if (!threshold.isFinite()) ready = false
                }
            }
        }
        return Snapshot(
            ready = ready,
            silencePeak = silencePeak,
            speechLevel = speechLevel,
            speechPeak = speechPeak,
            threshold = threshold,
            silentForMs = if (ready && lastSpeechMs > 0L) (now - lastSpeechMs).coerceAtLeast(0L) else null,
            sampleCount = sampleCount
        )
    }

    private fun refit(now: Long) {
        val sequence = windows.toList()
        val sorted = sequence.map { it.median }.sorted()
        var low = sorted[sorted.size / 5]
        var high = sorted[sorted.size * 4 / 5]
        if (high - low < MIN_CLUSTER_DISTANCE) {
            // Never allow an old ready flag to silently authorize a timeout
            // after the two distributions have become indistinguishable.
            ready = false
            lastSpeechMs = 0L
            return
        }
        repeat(8) {
            val split = (low + high) * 0.5f
            val lowValues = sorted.filter { it < split }
            val highValues = sorted.filter { it >= split }
            if (lowValues.size < MIN_WINDOWS || highValues.size < MIN_WINDOWS) {
                ready = false
                lastSpeechMs = 0L
                return
            }
            low = lowValues.average().toFloat()
            high = highValues.average().toFloat()
        }
        val split = (low + high) * 0.5f
        val quiet = sequence.filter { it.median < split }
        val speaking = sequence.filter { it.median >= split }
        if (quiet.size < MIN_WINDOWS || speaking.size < MIN_WINDOWS ||
            high - low < MIN_CLUSTER_DISTANCE) {
            ready = false
            lastSpeechMs = 0L
            return
        }

        // A quiet window contains BOTH low and high noise-floor fluctuations.
        // Its upper samples must be included, otherwise the marker ends up
        // halfway through the moving quiet signal.
        val quietCeiling = quiet.map { it.upper }.sorted().last()
        val speechMedians = speaking.map { it.median }.sorted()
        val speechTypical = speechMedians[speechMedians.size / 2]
        val speechCandidate = speaking.maxOf { it.peak }
        val newSpeechPeak = maxOf(speechCandidate, speechPeak)
        val candidateThreshold = midpointOrInvalid(quietCeiling, newSpeechPeak)
        // Require both clearly separated sustained windows and a safe gap
        // above observed quiet peaks; otherwise keep the watchdog disabled.
        if (!candidateThreshold.isFinite() ||
            speechTypical - quietCeiling < MIN_GAP_TO_SPEECH) {
            ready = false
            lastSpeechMs = 0L
            return
        }
        silencePeak = quietCeiling
        speechLevel = speechTypical
        speechPeak = newSpeechPeak
        threshold = candidateThreshold
        if (!ready) {
            lastSpeechMs = now // no counting during (re)calibration
            speechStreak = 0
        }
        ready = true
    }

    private fun midpointOrInvalid(floor: Float, peak: Float): Float =
        if (peak - floor >= MIN_GAP_TO_PEAK) (floor + peak) * 0.5f else Float.NaN

    private companion object {
        const val MIN_WINDOWS = 3
        const val MIN_CLUSTER_DISTANCE = 0.12f
        const val MIN_GAP_TO_SPEECH = 0.06f
        const val MIN_GAP_TO_PEAK = 0.12f
    }
}

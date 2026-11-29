package com.skycatslab.angelika

import kotlin.math.max
import kotlin.math.sqrt

/**
 * Best-effort acoustic INTER-WORD PAUSE detector, not a linguistic forced aligner.
 * It can also find silence inside a word or fail to find a gap between words.
 * Work with exactly 20 ms PCM16 mono frames (24 kHz = 960 bytes).
 */
internal class AcousticBoundaryDetector {
    enum class Result { CONTINUE, ACOUSTIC_GAP, SAFETY_STOP }

    private var peakRms = 0.0
    private var sawVoice = false
    private var elapsedMs = 0
    private var quietMs = 0

    fun inspect(buffer: ByteArray, start: Int, count: Int): Result {
        if (count < 2) return Result.CONTINUE
        var sum = 0.0
        var pos = start
        val end = minOf(start + count, buffer.size)
        var frames = 0
        while (pos + 1 < end) {
            val value = ((buffer[pos].toInt() and 0xff) or
                (buffer[pos + 1].toInt() shl 8)).toShort().toDouble()
            sum += value * value
            frames++
            pos += 2
        }
        if (frames == 0) return Result.CONTINUE
        val rms = sqrt(sum / frames)
        val durationMs = max(1, frames * 1000 / 24000)
        elapsedMs += durationMs
        peakRms = max(peakRms * 0.997, rms)
        val threshold = max(380.0, peakRms * 0.15)
        if (rms > threshold) {
            sawVoice = true
            quietMs = 0
        } else if (sawVoice) {
            quietMs += durationMs
        }
        // A quiet gap suggests a possible word/phrase boundary, not a guarantee.
        if (sawVoice && quietMs >= 60 && elapsedMs >= 60) return Result.ACOUSTIC_GAP
        // A maximum wait is a SAFETY fallback, not our normal stop condition.
        if (elapsedMs >= 1500) return Result.SAFETY_STOP
        return Result.CONTINUE
    }
}

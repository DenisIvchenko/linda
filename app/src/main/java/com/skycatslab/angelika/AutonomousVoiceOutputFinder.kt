package com.skycatslab.angelika

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.MediaRecorder
import android.media.audiofx.Visualizer
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.core.content.ContextCompat
import java.util.Locale
import kotlin.math.sqrt

/**
 * Experimental, entirely on-device Voice output session discovery.
 *
 * Android anonymizes OTHER applications' playback session IDs. In contrast,
 * AudioRecordingConfiguration.getClientAudioSessionId() can expose a nearby
 * recording session ID. AudioFlinger assigns session identifiers with a stride
 * of 8. During verified ChatGPT Voice, probe a SMALL bounded neighborhood
 * of the active VOICE_COMMUNICATION recording session and accept only a
 * candidate whose Visualizer produces nonzero WAVEFORM data.
 *
 * A match is an *audible candidate*, NOT proof of package ownership: Android's
 * public APIs do not expose the playback UID. No PCM is stored or transmitted.
 * The scanner only runs during a verified Voice session and uses one short-
 * lived Visualizer at a time. All probing is on a background thread.
 */
internal class AutonomousVoiceOutputFinder(
    private val context: Context,
    private val onFound: (Int) -> Unit
) {
    private val main = Handler(Looper.getMainLooper())
    @Volatile private var cancelled = false
    @Volatile private var worker: Thread? = null

    fun start() {
        if (worker != null) return
        cancelled = false
        worker = Thread({ scanLoop() }, "LindaVoiceOutputScanner").apply {
            isDaemon = true
            start()
        }
    }

    fun stop() {
        cancelled = true
        worker?.interrupt()
        worker = null
    }

    private fun log(message: String) = MonitorLog.add(context, message)

    private data class ProbeResult(val rms: Double, val nonZeroSamples: Int, val error: String? = null)

    private fun scanLoop() {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) !=
            PackageManager.PERMISSION_GRANTED) {
            log("OUTPUT_SCAN_DISABLED reason=record_audio_permission")
            return
        }
        val manager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val firstScan = SystemClock.elapsedRealtime()
        var lastContextLog = 0L
        var round = 0
        var fallbackAnchor = -1
        var fallbackAnchorMs = 0L
        var totalAttempts = 0
        log("OUTPUT_SCAN_STARTED method=recording_session_neighbor_no_adb maxCandidates=32")
        try {
            while (!cancelled) {
                val now = SystemClock.elapsedRealtime()
                // Do not scan unrelated audio when ChatGPT isn't actively using
                // the voice-communication playback usage.
                val voicePlayback = manager.activePlaybackConfigurations.count {
                    it.audioAttributes.usage == AudioAttributes.USAGE_VOICE_COMMUNICATION
                }
                val recording = manager.activeRecordingConfigurations
                val voiceMics = recording.filter {
                    it.clientAudioSource == MediaRecorder.AudioSource.VOICE_COMMUNICATION &&
                        it.clientAudioSessionId > 0
                }.map { it.clientAudioSessionId }.distinct()
                val recordingIds = recording.map { it.clientAudioSessionId }.toSet()
                val commRoute = if (android.os.Build.VERSION.SDK_INT >= 31) {
                    manager.communicationDevice?.type?.toString() ?: "none"
                } else "below31"

                if (now - lastContextLog >= 5000L || lastContextLog == 0L) {
                    log("OUTPUT_SCAN_CONTEXT round=$round voicePlayers=$voicePlayback " +
                        "voiceMicIds=${voiceMics.joinToString(",")} commDevice=$commRoute " +
                        "elapsedMs=${now - firstScan}")
                    lastContextLog = now
                }
                if (voicePlayback <= 0) {
                    Thread.sleep(300)
                    continue
                }

                // First scan the closest sessions to ChatGPT's mic. On the
                // tested Pixel 7, ChatGPT OUT was micSession +/- 8, in both
                // observed configurations. +/- 12 steps is a cautious cap,
                // not an assumption that the sessions must be adjacent.
                val candidates = LinkedHashSet<Int>()
                val source: String
                if (voiceMics.isNotEmpty()) {
                    source = "voice_mic"
                    val maxSteps = if (now - firstScan < 8000L) 6 else 12
                    for (step in 1..maxSteps) {
                        for (micId in voiceMics.take(2)) {
                            val backward = micId - step * 8
                            val forward = micId + step * 8
                            if (backward > 0) candidates.add(backward)
                            if (forward > 0) candidates.add(forward)
                        }
                    }
                } else {
                    // Fallback: a freshly allocated, system-wide session ID
                    // gives us a *near-current* anchor, not ChatGPT's actual ID.
                    // Scan bounded older session IDs, never assume a fixed one.
                    source = "generated_anchor"
                    if (fallbackAnchor <= 0 || now - fallbackAnchorMs >= 8000L) {
                        fallbackAnchor = manager.generateAudioSessionId()
                        fallbackAnchorMs = now
                        log("OUTPUT_SCAN_GENERATED_ANCHOR id=$fallbackAnchor")
                    }
                    if (fallbackAnchor > 0) {
                        for (step in 1..32) {
                            val id = fallbackAnchor - step * 8
                            if (id > 0) candidates.add(id)
                        }
                    }
                }
                candidates.removeAll(recordingIds)
                // Restrict each sweep to a strict budget: do not scan every
                // session number and do not accumulate Visualizer effects.
                var attempted = 0
                var successfulProbes = 0
                var errors = 0
                for (id in candidates.take(32)) {
                    if (cancelled) return
                    attempted++
                    totalAttempts++
                    val probe = probeSession(id)
                    if (probe.error != null) {
                        errors++
                        continue
                    }
                    successfulProbes++
                    if (probe.rms >= 0.025 && probe.nonZeroSamples >= 12) {
                        log("OUTPUT_SCAN_FOUND session=$id anchor=${voiceMics.joinToString(",")} " +
                            "source=$source rms=${String.format(Locale.US, "%.5f", probe.rms)} " +
                            "non128=${probe.nonZeroSamples} attempts=$totalAttempts " +
                            "identity=signal_candidate_not_package_verified")
                        main.post {
                            if (!cancelled) onFound(id)
                        }
                        return
                    }
                }
                round++
                log("OUTPUT_SCAN_SWEEP round=$round source=$source attempts=$attempted " +
                    "readable=$successfulProbes errors=$errors " +
                    "elapsedMs=${SystemClock.elapsedRealtime() - firstScan}")
                Thread.sleep(1100L)
            }
        } catch (_: InterruptedException) {
            // Normal cancellation when the user finishes voice conversation.
        } catch (e: Exception) {
            log("OUTPUT_SCAN_FAILED type=${e.javaClass.simpleName} " +
                "message=${e.message?.take(100)}")
        } finally {
            if (!cancelled) log("OUTPUT_SCAN_FINISHED rounds=$round attempts=$totalAttempts")
        }
    }

    private fun probeSession(sessionId: Int): ProbeResult {
        var visualizer: Visualizer? = null
        return try {
            val instance = Visualizer(sessionId)
            visualizer = instance
            val size = Visualizer.getCaptureSizeRange()[0]
            instance.captureSize = size
            instance.enabled = true
            val samples = ByteArray(size)
            var largestRms = 0.0
            var largestNonZero = 0
            // Allow the effect engine to receive at least a few audio buffers.
            // The synchronous waveform API needs no UI/main-thread callback.
            repeat(2) {
                if (cancelled) return ProbeResult(0.0, 0, "cancelled")
                Thread.sleep(65L)
                val status = instance.getWaveForm(samples)
                if (status == Visualizer.SUCCESS) {
                    var sumSq = 0.0
                    var nonZero = 0
                    for (value in samples) {
                        val centered = (value.toInt() and 0xff) - 128
                        if (centered != 0) nonZero++
                        sumSq += centered.toDouble() * centered.toDouble()
                    }
                    val rms = sqrt(sumSq / samples.size) / 128.0
                    if (rms > largestRms) {
                        largestRms = rms
                        largestNonZero = nonZero
                    }
                    // An unmistakable positive result ends the probe early.
                    if (rms >= 0.08 && nonZero >= 20) return ProbeResult(rms, nonZero)
                } else {
                    return ProbeResult(0.0, 0, "waveform_status_$status")
                }
            }
            ProbeResult(largestRms, largestNonZero)
        } catch (_: InterruptedException) {
            ProbeResult(0.0, 0, "cancelled")
        } catch (e: Exception) {
            ProbeResult(0.0, 0, e.javaClass.simpleName)
        } finally {
            try { visualizer?.enabled = false } catch (_: Exception) { }
            try { visualizer?.release() } catch (_: Exception) { }
        }
    }
}

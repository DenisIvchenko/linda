package com.skycatslab.angelika

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.audiofx.Visualizer
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.core.content.ContextCompat
import kotlin.math.log10
import kotlin.math.sqrt

/**
 * Non-recording visualization of Android's output mix (audio session ID 0).
 * Values reflect all eligible playback, not necessarily ChatGPT, and never measure the mic.
 * Logs only start/failure. Never logs amplitude samples or any speech content.
 */
class PlaybackOutputLevel(
    private val context: Context,
    private val allowUiProbes: Boolean = true,
    private val onNoRedTimeout: (() -> Unit)? = null,
    private val onGlobalOutputVerified: (() -> Unit)? = null
) {
    enum class State { IDLE, ACTIVE, UNAVAILABLE }
    // Original 0..100% level: used by the session timeout.
    val level = mutableFloatStateOf(0f)
    // The agreed Pixel 7 presentation scale is VISUAL ONLY. 75% raw and below
    // displays as 0%; 98% raw and above displays as 100%. Speech detection
    // uses the original percent scale and a peak learned during THIS session.
    val displayLevel = mutableFloatStateOf(0f)
    private fun toDisplayLevel(raw: Float) = ((raw - 0.75f) / 0.23f).coerceIn(0f, 1f)
    val state = mutableStateOf(State.IDLE)
    private val main = Handler(Looper.getMainLooper())
    private var visualizer: Visualizer? = null

    // Diagnostic only. The session ID is discovered afresh by the ADB helper,
    // NEVER persisted or assumed to be constant. 0 is the unchanged fallback.
    private var diagnosticSessionId = 0
    private var lastDiagnosticLevelLogMs = 0L
    // Route discovery is separate from speech classification. Visualizer(0)
    // is accepted only if it actually outputs non-silent waveform samples.
    private var validSignalCallbacks = 0
    private var outputSignalVerified = false
    fun isGlobalOutputVerified(): Boolean =
        active && diagnosticSessionId == 0 && outputSignalVerified

    /** Attach to the externally identified active OUT session while Voice is alive. */
    fun setDiagnosticAudioSession(id: Int) {
        val target = id.coerceAtLeast(0)
        if (diagnosticSessionId == target) {
            // A simultaneous probe may have left the Visualizer unavailable.
            // Once that probe has finished, retry even if its session ID has
            // not changed. This is only a retry, never an extra effect instance.
            if (target > 0 && !active && state.value == State.UNAVAILABLE) {
                MonitorLog.add(context, "OUTPUT_AUTO_SESSION_RETRY session=$target reason=previous_meter_unavailable")
                start()
            }
            return
        }
        val previous = diagnosticSessionId
        val running = active
        if (running) stop()
        diagnosticSessionId = target
        lastDiagnosticLevelLogMs = 0L
        // New playback source: do not carry a false peak or an expired clock
        // from the previous (typically silent) session-0 Visualizer.
        resetSpeechWatchdog()
        MonitorLog.add(context,
            "OUTPUT_AUTO_SESSION_SWITCH previous=$previous target=$target running=$running")
        if (running) start()
    }
    private var lastLevel = 0f
    private var generation = 0
    private var active = false

    // Diagnostic markers only. Audio stays on-device; no continuous level logging.
    // Thresholds exactly match the 12-segment meter in MainActivity.kt.
    private enum class Band { ZERO, GREEN, YELLOW, RED }
    private val yellowAt = 8.5f / 12f
    private val redAt = 10.5f / 12f
    private val zeroBelow = 0.5f / 12f
    private var candidateBand = Band.ZERO
    private var candidateSinceMs = 0L
    private var stableBand = Band.ZERO
    private var lastRedMs = 0L
    private var zeroLogged = false
    private var noRedLogged = false
    private var lastRedLogMs = 0L
    private var lastBandLogMs = 0L
    private var lastSpeechBandLogMs = 0L
    private var wasInSpeechBand = false
    private var hadBackgroundVoice = false
    // MainActivity can be recreated when we briefly display ChatGPT for a probe.
    // Keep these session markers across Visualizer instances in the SAME process.
    companion object {
        private var sessionRedSeen = false
        private var sessionLastRedMs = 0L
        private var sessionZeroProbeDone = false
        private var sessionTimeoutDone = false
        private var sessionSpeechSeen = false
        private var sessionLastSpeechMs = 0L
        private var sessionMaxLevel = 0f

        // Called once when a NEW ChatGPT Voice session is positively identified.
        // The existing static counters otherwise survive meter recreation and
        // could carry a 60-second timeout into the next conversation.
        fun resetForNewVoiceSession() {
            sessionRedSeen = false
            sessionLastRedMs = 0L
            sessionZeroProbeDone = false
            sessionTimeoutDone = false
            sessionSpeechSeen = false
            sessionLastSpeechMs = 0L
            sessionMaxLevel = 0f
        }
    }

    private fun resetSpeechWatchdog() {
        sessionSpeechSeen = false
        sessionLastSpeechMs = 0L
        sessionMaxLevel = 0f
        sessionTimeoutDone = false
        noRedLogged = false
        wasInSpeechBand = false
        MonitorLog.add(context, "OUTPUT_SPEECH_WATCHDOG_RESET reason=source_changed")
    }

    /** Reopen ChatGPT only to inspect its actual Voice UI; no mic takeover here. */
    private fun inspectVoice(reason: String, timeout: Boolean) {
        // On the foreground Accessibility overlay the ChatGPT window is
        // already visible. Avoid the clock-only recovery routine, which would
        // reopen ChatGPT and cover the active conversation. The sound sampling
        // and level math below remain entirely unchanged.
        if (!allowUiProbes) {
            // The foreground-overlay flow must NOT relaunch ChatGPT. Send only
            // the 60s timeout to the Accessibility service, where Voice UI is
            // verified before the existing End-button automation is used.
            if (timeout) onNoRedTimeout?.invoke()
            return
        }
        if (!ChatGptBridge.verifiedBackgroundSession(context)) return
        if (!ChatGptBridge.requestProbe(context, if (timeout) "NO_RED_TIMEOUT" else "RED_THEN_ZERO")) {
            MonitorLog.add(context, "OUTPUT_PROBE_SKIPPED reason=$reason pending_or_unverified=true")
            return
        }
        ChatGptUiMonitor.coverForProbe(context)
        try {
            val intent = context.packageManager.getLaunchIntentForPackage(ChatGptUiMonitor.TARGET)
            if (intent == null) {
                ChatGptBridge.clearProbe(context)
                ChatGptUiMonitor.clearProbeCover()
                MonitorLog.add(context, "OUTPUT_PROBE_LAUNCH_UNAVAILABLE reason=$reason")
                return
            }
            intent.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK or
                android.content.Intent.FLAG_ACTIVITY_SINGLE_TOP)
            MonitorLog.add(context, "OUTPUT_PROBE_REQUEST reason=$reason timeout=$timeout")
            context.startActivity(intent)
        } catch (e: Exception) {
            ChatGptBridge.clearProbe(context)
            ChatGptUiMonitor.clearProbeCover()
            MonitorLog.add(context, "OUTPUT_PROBE_LAUNCH_FAILED reason=$reason error=${e.javaClass.simpleName}")
        }
    }
    private val ticker = object : Runnable {
        override fun run() {
            if (!active) return
            sampleMarkers()
            main.postDelayed(this, 250L)
        }
    }

    private fun sampleMarkers() {
        val now = SystemClock.elapsedRealtime()
        val inBackgroundVoice = ChatGptBridge.backgroundSessionActive(context)
        if (!inBackgroundVoice) {
            hadBackgroundVoice = false
            candidateBand = Band.ZERO
            stableBand = Band.ZERO
            candidateSinceMs = now
            lastRedMs = now
            zeroLogged = false
            noRedLogged = false
            sessionRedSeen = false
            sessionLastRedMs = 0L
            sessionZeroProbeDone = false
            sessionTimeoutDone = false
            sessionSpeechSeen = false
            sessionLastSpeechMs = 0L
            sessionMaxLevel = 0f
            wasInSpeechBand = false
            return
        }
        if (!hadBackgroundVoice) {
            hadBackgroundVoice = true
            candidateSinceMs = now
            lastRedMs = now
            zeroLogged = false
            noRedLogged = false
            if (sessionLastRedMs == 0L) sessionLastRedMs = now
            lastRedMs = sessionLastRedMs
            MonitorLog.add(context, "OUTPUT_LEVEL_SESSION_OBSERVED diagnosticOnly=true")
        }
        val v = level.floatValue
        val band = when {
            v < zeroBelow -> Band.ZERO
            v >= redAt -> Band.RED
            v >= yellowAt -> Band.YELLOW
            else -> Band.GREEN
        }
        if (band != candidateBand) {
            candidateBand = band
            candidateSinceMs = now
        }
        // A short RED excursion counts as audible output; ignore tiny visual fluctuations.
        if (band == Band.RED && now - candidateSinceMs >= 150L) {
            lastRedMs = now
            sessionRedSeen = true
            sessionLastRedMs = now
            noRedLogged = false
            if (now - lastRedLogMs >= 5000L) {
                MonitorLog.add(context, "OUTPUT_LEVEL_RED_SEEN levelPercent=${(v * 100).toInt()} diagnosticOnly=true")
                lastRedLogMs = now
            }
        }
        if (band != stableBand && now - candidateSinceMs >= 800L) {
            stableBand = band
            if (now - lastBandLogMs >= 3000L || band == Band.ZERO) {
                MonitorLog.add(context, "OUTPUT_LEVEL_BAND band=$band levelPercent=${(v * 100).toInt()} diagnosticOnly=true")
                lastBandLogMs = now
            }
        }
        if (band == Band.ZERO && now - candidateSinceMs >= 2000L) {
            if (!zeroLogged) {
                MonitorLog.add(context, "OUTPUT_LEVEL_ZERO_STABLE durationMs=${now - candidateSinceMs} diagnosticOnly=true")
                zeroLogged = true
                // Zero is meaningful only after actual RED output in this session.
                if (sessionRedSeen && !sessionZeroProbeDone) {
                    sessionZeroProbeDone = true
                    MonitorLog.add(context, "OUTPUT_RED_THEN_ZERO_CANDIDATE durationMs=${now - candidateSinceMs}")
                    inspectVoice("RED_THEN_ZERO", timeout = false)
                }
            }
        } else if (band != Band.ZERO) {
            zeroLogged = false
        }
        // Spoken output occupies the top 10% of the maximum *raw percentage*
        // observed during this Voice session. The screen's display calibration
        // is deliberately NOT used for the 60-second voice watchdog.
        // Do not start or advance the clock until a real waveform source has
        // been verified. In particular, Visualizer(0) returning all zeroes
        // must NEVER start a 60-second countdown.
        if (!outputSignalVerified) return
        if (v > sessionMaxLevel) {
            sessionMaxLevel = v
            MonitorLog.add(context, "OUTPUT_SPEECH_MAX percent=${(v * 100).toInt()} " +
                "thresholdPercent=${(v * 90).toInt()} source=$diagnosticSessionId")
        }
        val voiceThreshold = sessionMaxLevel * 0.90f
        val speechNow = v > 0f && sessionMaxLevel > 0f && v >= voiceThreshold
        if (speechNow) {
            // Every qualifying interval resets the same existing 60s timer.
            sessionLastSpeechMs = now
            if (!sessionSpeechSeen) {
                sessionSpeechSeen = true
                MonitorLog.add(context, "OUTPUT_SPEECH_WATCHDOG_ARMED " +
                    "levelPercent=${(v * 100).toInt()} " +
                    "peakPercent=${(sessionMaxLevel * 100).toInt()} " +
                    "thresholdPercent=${(voiceThreshold * 100).toInt()} " +
                    "source=$diagnosticSessionId")
            }
            if (!wasInSpeechBand && now - lastSpeechBandLogMs >= 1500L) {
                MonitorLog.add(context, "OUTPUT_SPEECH_BAND_ENTER " +
                    "levelPercent=${(v * 100).toInt()} " +
                    "peakPercent=${(sessionMaxLevel * 100).toInt()} source=$diagnosticSessionId")
                lastSpeechBandLogMs = now
            }
        } else if (wasInSpeechBand) {
            MonitorLog.add(context, "OUTPUT_SPEECH_BAND_EXIT " +
                "levelPercent=${(v * 100).toInt()} " +
                "thresholdPercent=${(voiceThreshold * 100).toInt()} source=$diagnosticSessionId")
        }
        wasInSpeechBand = speechNow
        if (!sessionSpeechSeen || sessionLastSpeechMs == 0L) return
        val speechAge = now - sessionLastSpeechMs
        if (!noRedLogged && speechAge >= 60_000L) {
            noRedLogged = true
            if (!sessionTimeoutDone) {
                sessionTimeoutDone = true
                MonitorLog.add(context, "OUTPUT_SPEECH_TIMEOUT_60S " +
                    "silentMs=$speechAge action=verify_chatgpt_ui " +
                    "peakPercent=${(sessionMaxLevel * 100).toInt()}")
                inspectVoice("NO_SPEECH_60S", timeout = true)
            }
        }
    }

    /** Remaining time until the existing 60-second speech-inactivity check.
     * Returns null until nonzero output and the speech band are confirmed.
     * This is diagnostic UI only; it does not schedule or end the session.
     */
    fun remainingNoRedTimeoutMs(): Long? {
        if (!active || !hadBackgroundVoice || !sessionSpeechSeen ||
            sessionLastSpeechMs <= 0L || !outputSignalVerified) return null
        if (sessionTimeoutDone) return 0L
        return (60_000L - (SystemClock.elapsedRealtime() - sessionLastSpeechMs)).coerceAtLeast(0L)
    }

    fun start() {
        if (active) return
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) !=
            PackageManager.PERMISSION_GRANTED) {
            state.value = State.UNAVAILABLE
            MonitorLog.add(context, "OUTPUT_METER_UNAVAILABLE reason=record_audio_permission")
            return
        }
        active = true
        validSignalCallbacks = 0
        outputSignalVerified = false
        generation++
        val current = generation
        try {
            val chosenSession = diagnosticSessionId
            MonitorLog.add(context, "OUTPUT_AUTO_VISUALIZER_OPEN session=$chosenSession")
            val v = Visualizer(chosenSession)
            visualizer = v
            // An effect for this session can already be enabled by another
            // Visualizer client. Android forbids setCaptureSize in state 2.
            // This fallback is diagnostic-only; no competing ADB scanner is
            // allowed during the autonomous test.
            if (v.enabled) {
                MonitorLog.add(context, "OUTPUT_METER_EFFECT_ALREADY_ENABLED session=$chosenSession resetting_for_configuration=true")
                v.enabled = false
            }
            val sizes = Visualizer.getCaptureSizeRange()
            v.captureSize = sizes[0]
            val maxRate = Visualizer.getMaxCaptureRate() // milliHertz
            val rate = minOf(maxRate, 20_000).coerceAtLeast(1_000)
            val result = v.setDataCaptureListener(object : Visualizer.OnDataCaptureListener {
                override fun onWaveFormDataCapture(effect: Visualizer?, waveform: ByteArray?, samplingRate: Int) {
                    if (waveform == null || waveform.isEmpty()) return
                    var energy = 0.0
                    var nonSilentSamples = 0
                    for (sample in waveform) {
                        val centered = (sample.toInt() and 0xff) - 128
                        if (centered != 0) nonSilentSamples++
                        energy += centered.toDouble() * centered
                    }
                    val rms = sqrt(energy / waveform.size) / 128.0
                    // 0 dBFS is full scale. -48 dBFS -> 0, -6 dBFS -> 1.
                    val db = 20.0 * log10(rms.coerceAtLeast(1.0e-6))
                    val linear = ((db + 48.0) / 42.0).coerceIn(0.0, 1.0).toFloat()
                    main.post {
                        if (!active || current != generation) return@post
                        // Two meaningful frames are enough to establish that
                        // the current session is a usable playback source.
                        // The same thresholds are used by the existing on-device scanner.
                        if (rms >= 0.025 && nonSilentSamples >= 12) {
                            validSignalCallbacks++
                            if (!outputSignalVerified && validSignalCallbacks >= 2) {
                                outputSignalVerified = true
                                MonitorLog.add(context,
                                    "OUTPUT_SOURCE_VERIFIED session=$diagnosticSessionId " +
                                    "rms=${"%.5f".format(java.util.Locale.US, rms)}")
                                if (diagnosticSessionId == 0) onGlobalOutputVerified?.invoke()
                            }
                        }
                        // Quick attack / slower release for visible meter movement.
                        lastLevel = if (linear > lastLevel) linear else lastLevel * 0.72f + linear * 0.28f
                        level.floatValue = lastLevel
                        displayLevel.floatValue = toDisplayLevel(lastLevel)
                        if (diagnosticSessionId > 0) {
                            val now = SystemClock.elapsedRealtime()
                            if (now - lastDiagnosticLevelLogMs >= 1000L) {
                                lastDiagnosticLevelLogMs = now
                                MonitorLog.add(context,
                                    "OUTPUT_AUTO_LEVEL session=$diagnosticSessionId " +
                                    "rms=${"%.5f".format(java.util.Locale.US, rms)} " +
                                    "levelPercent=${(lastLevel * 100).toInt()} " +
                                    "displayPercent=${(displayLevel.floatValue * 100).toInt()}")
                            }
                        }
                    }
                }
                override fun onFftDataCapture(effect: Visualizer?, fft: ByteArray?, samplingRate: Int) = Unit
            }, rate, true, false)
            if (result != Visualizer.SUCCESS) error("listener status=$result")
            v.enabled = true
            state.value = State.ACTIVE
            candidateSinceMs = SystemClock.elapsedRealtime()
            lastRedMs = candidateSinceMs
            main.removeCallbacks(ticker)
            main.post(ticker)
            MonitorLog.add(context,
                "OUTPUT_METER_STARTED session=$diagnosticSessionId captureRateMilliHz=$rate")
            MonitorLog.add(context, "OUTPUT_PERCENT_SCALE rawSilenceCeiling=75 " +
                "rawSpeechMaximum=98 displayOnly=true speechBand=top10percent_of_session_peak")
        } catch (e: Exception) {
            try { visualizer?.enabled = false } catch (_: Exception) {}
            try { visualizer?.release() } catch (_: Exception) {}
            visualizer = null
            active = false
            state.value = State.UNAVAILABLE
            level.floatValue = 0f
            displayLevel.floatValue = 0f
            outputSignalVerified = false
            MonitorLog.add(context,
                "OUTPUT_METER_UNAVAILABLE session=$diagnosticSessionId " +
                "reason=${e.javaClass.simpleName} message=${e.message?.take(120)}")
        }
    }

    fun stop() {
        if (!active && visualizer == null) return
        generation++
        active = false
        main.removeCallbacks(ticker)
        try { visualizer?.enabled = false } catch (_: Exception) {}
        try { visualizer?.release() } catch (_: Exception) {}
        visualizer = null
        lastLevel = 0f
        level.floatValue = 0f
        displayLevel.floatValue = 0f
        outputSignalVerified = false
        validSignalCallbacks = 0
        state.value = State.IDLE
    }
}

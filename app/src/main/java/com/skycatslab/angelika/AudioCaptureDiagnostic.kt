package com.skycatslab.angelika

import android.content.Context
import android.media.AudioManager
import android.media.AudioRecordingConfiguration
import android.os.Build
import android.os.Handler
import android.os.SystemClock

/**
 * Passive audio-capture diagnostics for Android 9+.
 * No microphone is opened here. A callback observes only the recording
 * configurations that Android allows this process to see. Other applications'
 * identities/details may be anonymised or omitted by Android.
 * This must NOT be used as definitive proof that a ChatGPT session has ended.
 */
internal class AudioCaptureDiagnostic(private val context: Context, private val handler: Handler) {
    private val manager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private var registered = false
    private var lastSignature: String? = null
    private var lastHeartbeatMs = 0L
    private var zeroSinceMs = 0L
    private var sawBackgroundCapture = false
    private var candidateReported = false
    private var lastProbeAtMs = 0L
    private val reprobeCooldownMs = 20_000L
    // Keep this conservative: this is only a trigger for a UI inspection.
    private val zeroProbeThresholdMs = 5_000L
    private val heartbeat = object : Runnable {
        override fun run() {
            if (!registered) return

            // Poll while voice is running in the background, without opening a recorder.
            if (ChatGptBridge.backgroundSessionActive(context)) {
                snapshot("POLL", onlyIfChanged = true)
                monitorBackgroundZero()
            } else {
                zeroSinceMs = 0L
                sawBackgroundCapture = false
                candidateReported = false
                lastProbeAtMs = 0L
            }

            val now = SystemClock.elapsedRealtime()
            if (now - lastHeartbeatMs >= 30_000L) {
                lastHeartbeatMs = now
                snapshot("HEARTBEAT", onlyIfChanged = false)
            }

            handler.postDelayed(this, if (ChatGptBridge.backgroundSessionActive(context)) 1_000L else 3_000L)
        }
    }

    private val callback = object : AudioManager.AudioRecordingCallback() {
        override fun onRecordingConfigChanged(configs: MutableList<AudioRecordingConfiguration>) {
            // Callback is about system recorder configurations, NOT speech/VAD.
            handler.post {
                if (registered) {
                    snapshot("CALLBACK", onlyIfChanged = false)
                    // Start/stop the zero interval promptly instead of waiting for
                    // the next periodic heartbeat. No speech or audio is captured.
                    if (ChatGptBridge.backgroundSessionActive(context)) monitorBackgroundZero()
                }
            }
        }
    }

    fun start() {
        if (registered) return
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.N) {
            MonitorLog.add(context, "AUDIO_DIAG_UNAVAILABLE sdk=${Build.VERSION.SDK_INT}")
            return
        }
        try {
            manager.registerAudioRecordingCallback(callback, handler)
            registered = true
            MonitorLog.add(context, "AUDIO_DIAG_REGISTERED sdk=${Build.VERSION.SDK_INT}")
            snapshot("INITIAL", onlyIfChanged = false)
            handler.postDelayed(heartbeat, 3_000L)
        } catch (e: Exception) {
            MonitorLog.add(context, "AUDIO_DIAG_REGISTER_FAILED ${e.javaClass.simpleName}: ${e.message}")
        }
    }

    fun snapshot(reason: String, onlyIfChanged: Boolean = false) {
        if (!registered) return
        try {
            val configs = manager.activeRecordingConfigurations
            val entries = configs.map { config ->
                // On Android 9 other processes' records may have anonymised metadata.
                // Do not interpret session ID or source as a reliable package identifier.
                "source=${config.clientAudioSource} session=${config.clientAudioSessionId}"
            }.sorted()
            val signature = "count=${configs.size} entries=${entries.joinToString(";")}" 
            if (!onlyIfChanged || signature != lastSignature) {
                MonitorLog.add(
                    context,
                    "AUDIO_REC_$reason $signature backgroundVoiceFlag=${ChatGptBridge.backgroundSessionActive(context)} " +
                        "NOTE=recording_activity_not_voice_session_status"
                )
                lastSignature = signature
            }
        } catch (e: Exception) {
            MonitorLog.add(context, "AUDIO_REC_QUERY_FAILED reason=$reason ${e.javaClass.simpleName}: ${e.message}")
        }
    }

    private fun monitorBackgroundZero() {
        // Important: zero recording configurations does NOT prove that
        // the ChatGPT voice session has ended on Android 9.
        try {
            val count = manager.activeRecordingConfigurations.size
            val now = SystemClock.elapsedRealtime()
            if (count > 0) {
                sawBackgroundCapture = true
                zeroSinceMs = 0L
                candidateReported = false
                lastProbeAtMs = 0L
            } else if (sawBackgroundCapture) {
                if (zeroSinceMs == 0L) zeroSinceMs = now
                val elapsed = now - zeroSinceMs
                if (elapsed >= zeroProbeThresholdMs &&
                    (!candidateReported || now - lastProbeAtMs >= reprobeCooldownMs)) {
                    candidateReported = true
                    lastProbeAtMs = now
                    MonitorLog.add(context, "BACKGROUND_AUDIO_ZERO_STABLE thresholdMs=$zeroProbeThresholdMs elapsedMs=$elapsed " +
                        "candidateOnly=true backgroundVoiceFlag=" +
                        ChatGptBridge.backgroundSessionActive(context) +
                        " NOTE=NO_AUTOMATIC_VOSK_RESTART_without_session_confirmation")
                    // A UI probe is permitted after a stable zero interval. If Voice
                    // is still active, retry no more often than every 20 seconds.
                    // Probing does not click End; restart requires UI confirmation.
                    if (ChatGptBridge.requestProbe(context)) {
                        if (ChatGptUiMonitor.probeVisibleVoiceUi(context)) {
                            MonitorLog.add(context, "VOICE_PROBE_FOREGROUND_NO_RELAUNCH")
                            return
                        }
                        try {
                            val launch = context.packageManager.getLaunchIntentForPackage("com.openai.chatgpt")
                            if (launch != null) {
                                launch.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK or
                                    android.content.Intent.FLAG_ACTIVITY_SINGLE_TOP)
                                MonitorLog.add(context, "VOICE_PROBE_OPENING_CHATGPT")
                                ChatGptUiMonitor.coverForProbe(context)
                                context.startActivity(launch)
                            } else {
                                ChatGptBridge.clearProbe(context)
                                MonitorLog.add(context, "VOICE_PROBE_FAILED_NO_LAUNCH_INTENT")
                            }
                        } catch (e: Exception) {
                            ChatGptBridge.clearProbe(context)
                            MonitorLog.add(context, "VOICE_PROBE_OPEN_FAILED ${e.javaClass.simpleName}: ${e.message}")
                        }
                    } else {
                        MonitorLog.add(context, "VOICE_PROBE_SKIPPED background_not_verified_or_pending")
                    }
                }
            }
        } catch (e: Exception) {
            MonitorLog.add(context, "BACKGROUND_AUDIO_ZERO_CHECK_FAILED ${e.javaClass.simpleName}")
        }
    }

    fun stop() {
        if (!registered) return
        registered = false
        handler.removeCallbacks(heartbeat)
        runCatching { manager.unregisterAudioRecordingCallback(callback) }
        MonitorLog.add(context, "AUDIO_DIAG_UNREGISTERED")
    }
}

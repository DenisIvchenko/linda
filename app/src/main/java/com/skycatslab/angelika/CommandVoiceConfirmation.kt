package com.skycatslab.angelika

import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioDeviceInfo
import android.media.AudioTrack
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Base64
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.sqrt

/**
 * One-shot spoken acknowledgement, using the same Realtime model/voice as our
 * existing RealtimeSpeechClient. Does NOT open AudioRecord or ChatGPT UI.
 *
 * Only the fixed ChatGPT handoff greeting is cached in process RAM after a
 * complete successful audio response; other spoken replies are never cached.
 * onFinished(true) occurs only after the device playback head consumed them.
 * Errors/cancellation never count as successful playback.
 */
internal class CommandVoiceConfirmation(
    private val context: Context,
    private val apiKey: String,
    private val phrase: String,
    private val onFinished: (success: Boolean, reason: String) -> Unit,
    private val onPlaybackStarted: (() -> Unit)? = null,
    // Diagnostic only: report the session ID of THIS playback track. Never pass PCM.
    private val onAudioTrackReady: ((Int) -> Unit)? = null,
    // During official ChatGPT launch do not touch the global communication
    // mode or speakerphone: another application is taking over the audio path.
    private val forChatGptHandoff: Boolean = false
) {
    companion object {
        private const val MODEL = "gpt-realtime-2.1-mini"
        private const val VOICE = "marin"
        private const val SAMPLE_RATE = 24_000
        private const val GREETING = "Слушаю!"
        private const val MAX_CACHED_GREETING_BYTES = SAMPLE_RATE * 2 * 15 // 15 sec PCM16 mono
        @Volatile private var greetingPcm: ByteArray? = null
        private const val IDLE_TIMEOUT_MS = 60_000L
        private val poolLock = Any()
        private val sharedClient = OkHttpClient.Builder()
            .connectTimeout(12, TimeUnit.SECONDS)
            .readTimeout(0, TimeUnit.MILLISECONDS)
            .pingInterval(20, TimeUnit.SECONDS)
            .build()
        private var idleChannel: SpeechChannel? = null
        private val idleHandler = Handler(Looper.getMainLooper())
        private val idleGeneration = AtomicLong(0L)

        private fun acquireChannel(owner: CommandVoiceConfirmation): SpeechChannel {
            synchronized(poolLock) {
                val old = idleChannel
                if (old != null && old.ready && old.socket != null && old.apiKey == owner.apiKey && old.owner == null) {
                    idleChannel = null
                    idleGeneration.incrementAndGet()
                    old.owner = owner
                    MonitorLog.add(owner.context, "COMMAND_TTS_WS_REUSED idleMs=${SystemClock.elapsedRealtime() - old.releasedAtMs}")
                    return old
                }
                // A stale/nonready channel cannot be reused.
                if (old != null && old.owner == null && (!old.ready || old.apiKey != owner.apiKey)) {
                    idleChannel = null
                    idleGeneration.incrementAndGet()
                    old.socket?.close(1000, "pool_replace")
                }
                return SpeechChannel(owner.context.applicationContext, owner.apiKey).also { it.owner = owner }
            }
        }

        private fun releaseChannel(channel: SpeechChannel, owner: CommandVoiceConfirmation) {
            synchronized(poolLock) {
                if (channel.owner !== owner) return
                channel.owner = null
                if (!channel.ready || channel.socket == null) {
                    channel.socket?.cancel()
                    return
                }
                // Retain only one idle connection; older idle sockets are retired.
                idleChannel?.let { if (it !== channel) it.socket?.close(1000, "pool_replaced") }
                idleChannel = channel
                channel.releasedAtMs = SystemClock.elapsedRealtime()
                val stamp = idleGeneration.incrementAndGet()
                idleHandler.postDelayed({
                    synchronized(poolLock) {
                        if (idleChannel === channel && channel.owner == null && idleGeneration.get() == stamp) {
                            idleChannel = null
                            channel.ready = false
                            MonitorLog.add(channel.appContext, "COMMAND_TTS_WS_IDLE_TIMEOUT idleMs=$IDLE_TIMEOUT_MS")
                            channel.socket?.close(1000, "tts_idle_timeout")
                        }
                    }
                }, IDLE_TIMEOUT_MS)
            }
        }

        private fun retireChannel(channel: SpeechChannel?, owner: CommandVoiceConfirmation) {
            if (channel == null) return
            synchronized(poolLock) {
                // A previous voice instance must never cancel a channel already
                // acquired by the next phrase.
                if (channel.owner !== owner) return
                if (idleChannel === channel) {
                    idleChannel = null
                    idleGeneration.incrementAndGet()
                }
                channel.owner = null
                channel.ready = false
                channel.socket?.cancel()
            }
        }

        private class SpeechChannel(val appContext: Context, val apiKey: String) : WebSocketListener() {
            @Volatile var owner: CommandVoiceConfirmation? = null
            @Volatile var socket: WebSocket? = null
            @Volatile var ready = false
            @Volatile var releasedAtMs = 0L
            fun open() {
                val req = Request.Builder()
                    .url("wss://api.openai.com/v1/realtime?model=$MODEL")
                    .header("Authorization", "Bearer $apiKey")
                    .build()
                socket = sharedClient.newWebSocket(req, this)
            }
            override fun onOpen(webSocket: WebSocket, response: Response) {
                val target = owner ?: return
                if (target.cancelled.get()) return
                MonitorLog.add(appContext, "COMMAND_TTS_WS_OPEN elapsedMs=${SystemClock.elapsedRealtime() - target.connectionStartedAtMs}")
                val session = JSONObject()
                    .put("type", "realtime")
                    .put("model", MODEL)
                    .put("output_modalities", JSONArray().put("audio"))
                    .put("instructions", "Ты голос домашнего помощника. Говори по-русски естественно, мягко и без добавочных слов.")
                    .put("audio", JSONObject().put("output", JSONObject()
                        .put("format", JSONObject().put("type", "audio/pcm").put("rate", SAMPLE_RATE))
                        .put("voice", VOICE)))
                if (!webSocket.send(JSONObject().put("type", "session.update").put("session", session).toString())) {
                    target.fail("session_send_failed")
                } else {
                    target.sessionUpdateSentAtMs = SystemClock.elapsedRealtime()
                    MonitorLog.add(appContext, "COMMAND_TTS_SESSION_UPDATE_SENT elapsedMs=${target.sessionUpdateSentAtMs - target.connectionStartedAtMs}")
                }
            }
            override fun onMessage(webSocket: WebSocket, text: String) {
                val event = try { JSONObject(text) } catch (_: Exception) { owner?.fail("invalid_json"); return }
                if (event.optString("type") == "session.updated") {
                    ready = true
                    val target = owner ?: return
                    val at = SystemClock.elapsedRealtime()
                    MonitorLog.add(appContext, "COMMAND_TTS_SESSION_UPDATED elapsedMs=${at - target.connectionStartedAtMs} sinceUpdateSentMs=${if (target.sessionUpdateSentAtMs > 0) at - target.sessionUpdateSentAtMs else -1}")
                    target.sendSpeechRequest(webSocket)
                } else owner?.handleSpeechEvent(event)
            }
            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                val target = owner
                ready = false
                synchronized(poolLock) {
                    if (idleChannel === this) { idleChannel = null; idleGeneration.incrementAndGet() }
                }
                MonitorLog.add(appContext, "COMMAND_TTS_WS_FAILURE cause=${t.javaClass.simpleName} active=${target != null}")
                if (target != null && !target.serverFinished.get() && !target.cancelled.get()) target.fail("socket_${t.javaClass.simpleName}")
            }
            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                ready = false
                synchronized(poolLock) {
                    if (idleChannel === this) { idleChannel = null; idleGeneration.incrementAndGet() }
                }
                val target = owner
                if (target != null && !target.serverFinished.get() && !target.cancelled.get()) target.fail("socket_closed_$code")
            }
        }
    }

    private val main = Handler(Looper.getMainLooper())
    private val cancelled = AtomicBoolean(false)
    private val finished = AtomicBoolean(false)
    private val serverFinished = AtomicBoolean(false)
    private val serverFailed = AtomicBoolean(false)
    private val chunks = LinkedBlockingQueue<ByteArray>(192)
    @Volatile private var errorReason = ""
    @Volatile private var receivedAudio = false
    @Volatile private var channel: SpeechChannel? = null
    @Volatile private var playbackThread: Thread? = null
    @Volatile private var playbackTrack: AudioTrack? = null
    private val responseSent = AtomicBoolean(false)
    private val playbackStartedSent = AtomicBoolean(false)
    // Diagnostics: monotonic timestamps; never print keys, request headers or PCM data.
    private val connectionStartedAtMs = SystemClock.elapsedRealtime()
    @Volatile private var sessionUpdateSentAtMs = 0L
    @Volatile private var responseCreateSentAtMs = 0L
    private val firstAudioDeltaLogged = AtomicBoolean(false)
    @Volatile private var firstAudioDeltaAtMs = 0L
    private val firstPcmWriteLogged = AtomicBoolean(false)
    private val cacheThisGreeting = forChatGptHandoff && phrase == GREETING
    private val pendingGreetingPcm = if (cacheThisGreeting) ByteArrayOutputStream() else null
    private var greetingTooLong = false

    fun start() {
        // Only process lifetime. A new application process starts with an empty cache.
        // Start the same AudioTrack playback path without opening a WebSocket.
        if (cacheThisGreeting) {
            val pcm = greetingPcm
            if (pcm != null) {
                MonitorLog.add(context, "CHATGPT_GREETING_CACHE_HIT bytes=${pcm.size} disk=false")
                receivedAudio = true
                serverFinished.set(true)
                check(chunks.offer(pcm)) { "cached_greeting_queue_full" }
                playbackThread = Thread({ playbackLoop() }, "CassandraCachedGreeting").apply { start() }
                return
            }
            MonitorLog.add(context, "CHATGPT_GREETING_CACHE_MISS will_generate=true disk=false")
        }
        if (apiKey.isBlank() || phrase.isBlank()) {
            deliver(false, "no_api_key_or_phrase")
            return
        }
        playbackThread = Thread({ playbackLoop() }, "CassandraCommandVoice").apply { start() }
        MonitorLog.add(context, "COMMAND_TTS_WS_CONNECT_BEGIN elapsedMs=${SystemClock.elapsedRealtime() - connectionStartedAtMs}")
        val acquired = acquireChannel(this)
        channel = acquired
        if (acquired.ready) {
            // Same configured session and voice, but an independent response with empty input.
            sendSpeechRequest(acquired.socket ?: run { fail("reused_socket_missing"); return })
        } else {
            MonitorLog.add(context, "COMMAND_TTS_WS_RECONNECT reason=new_connection")
            acquired.open()
        }
    }

    private fun sendSpeechRequest(webSocket: WebSocket) {
        if (cancelled.get() || finished.get() || !responseSent.compareAndSet(false, true)) return
        val out = JSONObject().put("type", "response.create")
            .put("response", JSONObject()
                .put("input", JSONArray())
                .put("conversation", "none") // no accumulated prior TTS replies
                .put("output_modalities", JSONArray().put("audio"))
                .put("instructions", "Скажи точно по-русски: «$phrase». " +
                    "Без приветствий, пояснений и добавочных слов."))
        if (!webSocket.send(out.toString())) fail("response_send_failed")
        else {
            responseCreateSentAtMs = SystemClock.elapsedRealtime()
            MonitorLog.add(context, "COMMAND_TTS_RESPONSE_CREATE_SENT elapsedMs=${responseCreateSentAtMs - connectionStartedAtMs}")
        }
    }

    private fun handleSpeechEvent(event: JSONObject) {
        if (cancelled.get() || finished.get()) return
        try {
            when (event.optString("type")) {
                "response.output_audio.delta" -> {
                    val pcm = Base64.decode(event.getString("delta"), Base64.DEFAULT)
                    if (pcm.isNotEmpty()) {
                        if (firstAudioDeltaLogged.compareAndSet(false, true)) {
                            val nowMs = SystemClock.elapsedRealtime()
                            firstAudioDeltaAtMs = nowMs
                            MonitorLog.add(context, "COMMAND_TTS_FIRST_AUDIO_DELTA elapsedMs=${nowMs - connectionStartedAtMs} " +
                                "sinceResponseSentMs=${if (responseCreateSentAtMs > 0) nowMs - responseCreateSentAtMs else -1} bytes=${pcm.size}")
                        }
                        receivedAudio = true
                        if (cacheThisGreeting && !greetingTooLong) {
                            val target = pendingGreetingPcm!!
                            if (target.size() + pcm.size <= MAX_CACHED_GREETING_BYTES) target.write(pcm)
                            else { greetingTooLong = true; target.reset() }
                        }
                        if (!chunks.offer(pcm)) fail("playback_queue_overflow")
                    }
                }
                "response.done" -> {
                    val status = event.optJSONObject("response")?.optString("status")
                    if (status != "completed") fail("response_status_${status ?: "missing"}")
                    else {
                        if (cacheThisGreeting && !cancelled.get() && !serverFailed.get() &&
                            !greetingTooLong && pendingGreetingPcm!!.size() > 0) {
                            val completePcm = pendingGreetingPcm.toByteArray()
                            if (greetingPcm == null) {
                                greetingPcm = completePcm
                                MonitorLog.add(context, "CHATGPT_GREETING_CACHE_STORED bytes=${completePcm.size} disk=false")
                            }
                        }
                        serverFinished.set(true)
                    }
                }
                "error" -> {
                    val err = event.optJSONObject("error")
                    val code = err?.optString("code")?.ifBlank { "api_error" } ?: "api_error"
                    fail(code.take(90))
                }
            }
        } catch (error: Exception) { fail("event_${error.javaClass.simpleName}") }
    }

    // Match the audio route we already use in RealtimeSpeechClient on the Galaxy S8.
    // A plugged-in 3.5 mm AUX amplifier must take precedence over speakerphone.
    private fun wiredOutput(manager: AudioManager): AudioDeviceInfo? =
        manager.getDevices(AudioManager.GET_DEVICES_OUTPUTS).firstOrNull {
            it.isSink && (it.type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES ||
                it.type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
                it.type == AudioDeviceInfo.TYPE_LINE_ANALOG)
        }

    private fun outputName(device: AudioDeviceInfo?): String = when (device?.type) {
        AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> "BUILTIN_SPEAKER"
        AudioDeviceInfo.TYPE_BUILTIN_EARPIECE -> "BUILTIN_EARPIECE"
        AudioDeviceInfo.TYPE_WIRED_HEADPHONES -> "WIRED_HEADPHONES"
        AudioDeviceInfo.TYPE_WIRED_HEADSET -> "WIRED_HEADSET"
        AudioDeviceInfo.TYPE_LINE_ANALOG -> "LINE_ANALOG"
        AudioDeviceInfo.TYPE_BLUETOOTH_A2DP -> "BLUETOOTH_A2DP"
        AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> "BLUETOOTH_SCO"
        AudioDeviceInfo.TYPE_USB_DEVICE -> "USB_DEVICE"
        AudioDeviceInfo.TYPE_USB_HEADSET -> "USB_HEADSET"
        null -> "UNKNOWN"
        else -> "TYPE_${device.type}"
    }

    private fun streamVolume(manager: AudioManager, stream: Int): String = runCatching {
        "${manager.getStreamVolume(stream)}/${manager.getStreamMaxVolume(stream)}"
    }.getOrDefault("unknown")

    private fun logAudioState(label: String, manager: AudioManager, track: AudioTrack? = null) {
        val route = if (track != null) outputName(track.routedDevice) else "not_started"
        MonitorLog.add(context,
            "COMMAND_TTS_AUDIO_$label mode=${manager.mode} " +
                "speakerphone=${manager.isSpeakerphoneOn} " +
                "musicVolume=${streamVolume(manager, AudioManager.STREAM_MUSIC)} " +
                "callVolume=${streamVolume(manager, AudioManager.STREAM_VOICE_CALL)} " +
                "route=$route preferred=${outputName(track?.preferredDevice)}")
    }

    private fun playbackLoop() {
        var track: AudioTrack? = null
        var framesWritten = 0L
        var manager: AudioManager? = null
        var previousMode = AudioManager.MODE_NORMAL
        var previousSpeakerphone = false
        var audioStateSaved = false
        var routeLogged = false
        var pcmSamples = 0L
        var pcmEnergy = 0.0
        var pcmPeak = 0
        var pcmLevelLogged = false
        var playbackCompleted = false
        try {
            // The previous short-confirmation implementation used USAGE_MEDIA and
            // left audio routing entirely to the system. This differs from our
            // previously working Realtime speech playback on the same Galaxy S8.
            val am = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            manager = am
            previousMode = am.mode
            previousSpeakerphone = am.isSpeakerphoneOn
            audioStateSaved = !forChatGptHandoff
            logAudioState("BEFORE", am)
            if (!forChatGptHandoff) {
                am.mode = AudioManager.MODE_IN_COMMUNICATION
            }
            val wired = wiredOutput(am)
            if (!forChatGptHandoff) {
                am.isSpeakerphoneOn = wired == null
            }
            val targetOutput = wired ?: am.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
                .firstOrNull { it.isSink && it.type == AudioDeviceInfo.TYPE_BUILTIN_SPEAKER }
            val buffer = AudioTrack.getMinBufferSize(
                SAMPLE_RATE, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
            require(buffer > 0) { "audio_track_min_buffer" }
            track = AudioTrack.Builder()
                .setAudioAttributes(AudioAttributes.Builder()
                    .setUsage(if (forChatGptHandoff) AudioAttributes.USAGE_MEDIA
                        else AudioAttributes.USAGE_VOICE_COMMUNICATION)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build())
                .setAudioFormat(AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(SAMPLE_RATE)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build())
                .setBufferSizeInBytes(maxOf(buffer * 2, 8192))
                .setTransferMode(AudioTrack.MODE_STREAM)
                .build()
            require(track.state == AudioTrack.STATE_INITIALIZED) { "audio_track_init" }
            playbackTrack = track
            // AudioTrack has a real Android audio session ID only after initialization.
            // Deliver asynchronously to the service's diagnostic probe on the main
            // thread; no work is added to the PCM write path.
            if (onAudioTrackReady != null) {
                val sessionId = track.audioSessionId
                main.post {
                    if (!cancelled.get() && !finished.get()) {
                        runCatching { onAudioTrackReady?.invoke(sessionId) }
                            .onFailure { error ->
                                MonitorLog.add(context, "OUTPUT_DUAL_CALLBACK_ERROR type=${error.javaClass.simpleName}")
                            }
                    }
                }
            }
            val accepted = if (targetOutput != null) track.setPreferredDevice(targetOutput) else false
            track.setVolume(1f)
            MonitorLog.add(context, "COMMAND_TTS_AUDIO_TARGET device=${outputName(targetOutput)} " +
                "accepted=$accepted usage=${if (forChatGptHandoff) "MEDIA" else "VOICE_COMMUNICATION"} " +
                "localVolume=1.0 wired=${wired != null} handoff=$forChatGptHandoff")
            track.play()
            logAudioState("PLAY_START", am, track)
            while (!cancelled.get() && !serverFailed.get()) {
                val data = chunks.poll(120L, TimeUnit.MILLISECONDS)
                if (data != null) {
                    if (!pcmLevelLogged) {
                        // Inspect signal level, never record PCM or log speech.
                        var i = 0
                        while (i + 1 < data.size && pcmSamples < 12_000L) {
                            val sample = ((data[i + 1].toInt() shl 8) or
                                (data[i].toInt() and 0xff)).toShort().toInt()
                            pcmEnergy += sample.toDouble() * sample.toDouble()
                            pcmPeak = maxOf(pcmPeak, abs(sample))
                            pcmSamples++
                            i += 2
                        }
                        if (pcmSamples >= 12_000L) {
                            val rms = sqrt(pcmEnergy / pcmSamples) / 32768.0
                            val peak = pcmPeak.toDouble() / 32768.0
                            val rmsDb = 20.0 * log10(rms.coerceAtLeast(1e-8))
                            val peakDb = 20.0 * log10(peak.coerceAtLeast(1e-8))
                            MonitorLog.add(context,
                                "COMMAND_TTS_AUDIO_PCM rmsDbfs=${rmsDb.toInt()} " +
                                    "peakDbfs=${peakDb.toInt()} samples=$pcmSamples")
                            pcmLevelLogged = true
                        }
                    }
                    var offset = 0
                    while (offset < data.size && !cancelled.get() && !serverFailed.get()) {
                        val written = track.write(
                            data, offset, data.size - offset, AudioTrack.WRITE_BLOCKING)
                        require(written > 0) { "audio_track_write_$written" }
                        offset += written
                        framesWritten += written / 2L // PCM16, mono
                        if (framesWritten > 0L && firstPcmWriteLogged.compareAndSet(false, true)) {
                            val nowMs = SystemClock.elapsedRealtime()
                            MonitorLog.add(context, "COMMAND_TTS_FIRST_PCM_WRITE elapsedMs=${nowMs - connectionStartedAtMs} " +
                                "sinceFirstDeltaMs=${if (firstAudioDeltaAtMs > 0) nowMs - firstAudioDeltaAtMs else -1} bytes=$written")
                        }
                        if (framesWritten > 0L && playbackStartedSent.compareAndSet(false, true)) {
                            main.post {
                                if (!cancelled.get() && !finished.get()) {
                                    onPlaybackStarted?.invoke()
                                }
                            }
                        }
                    }
                    if (!routeLogged && framesWritten > 0L) {
                        routeLogged = true
                        logAudioState("FIRST_PCM", am, track)
                    }
                }
                if (serverFinished.get() && chunks.isEmpty()) break
            }
            if (cancelled.get() || serverFailed.get()) return
            require(serverFinished.get() && receivedAudio && framesWritten > 0L) { "no_audio" }

            // Receiving the last PCM chunk is NOT the same as hearing it.
            // Wait for AudioTrack's playback head, never a guessed speech duration.
            val deadline = SystemClock.elapsedRealtime() + 15_000L
            while (!cancelled.get() && !serverFailed.get() &&
                (track.playbackHeadPosition.toLong() and 0xffffffffL) < framesWritten &&
                SystemClock.elapsedRealtime() < deadline) {
                Thread.sleep(25L)
            }
            if (!cancelled.get() && !serverFailed.get()) {
                val played = track.playbackHeadPosition.toLong() and 0xffffffffL
                logAudioState("PLAY_END", am, track)
                if (played >= framesWritten) playbackCompleted = true
                else fail("playback_drain_timeout")
            }
        } catch (e: InterruptedException) {
            Thread.currentThread().interrupt()
            if (!cancelled.get()) fail("playback_interrupted")
        } catch (e: Exception) {
            if (!cancelled.get()) fail("playback_${e.javaClass.simpleName}")
        } finally {
            playbackTrack = null
            try { track?.pause() } catch (_: Exception) {}
            try { track?.flush() } catch (_: Exception) {}
            try { track?.release() } catch (_: Exception) {}
            // Restore the route BEFORE notifying the service of completion.
            // Otherwise the service may release Vosk and restore MODE_NORMAL,
            // only for this TTS thread to put MODE_IN_COMMUNICATION back later.
            // On cancellation during handoff, Vosk itself restores the mode;
            // avoid writing the saved local mode back after that release.
            if (audioStateSaved) {
                manager?.let { am ->
                    if (cancelled.get() && previousMode == AudioManager.MODE_IN_COMMUNICATION) {
                        MonitorLog.add(context,
                            "COMMAND_TTS_AUDIO_RESTORE_SKIPPED cancelled=true " +
                                "previousMode=$previousMode currentMode=${am.mode}")
                    } else {
                        runCatching { am.isSpeakerphoneOn = previousSpeakerphone }
                        runCatching { am.mode = previousMode }
                        logAudioState("RESTORED", am)
                    }
                }
            }
            if (!cancelled.get()) {
                when {
                    playbackCompleted -> deliver(true, "playback_finished")
                    serverFailed.get() -> deliver(false, errorReason.ifBlank { "unknown_error" })
                }
            }
        }
    }

    private fun fail(reason: String) {
        errorReason = reason
        serverFailed.set(true)
        serverFinished.set(true)
        retireChannel(channel, this)
    }

    private fun deliver(success: Boolean, reason: String) {
        if (!cancelled.get() && finished.compareAndSet(false, true)) {
            if (success) channel?.let { releaseChannel(it, this) }
            else retireChannel(channel, this)
            main.post { if (!cancelled.get()) onFinished(success, reason) }
        }
    }

    fun close() {
        cancelled.set(true)
        serverFinished.set(true)
        chunks.clear()
        retireChannel(channel, this)
        playbackThread?.interrupt()
        try { playbackTrack?.pause() } catch (_: Exception) {}
        // playbackThread releases its own AudioTrack in finally.
    }
}

package com.skycatslab.angelika

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Base64
import android.util.Log
import androidx.core.content.ContextCompat
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONArray
import org.json.JSONObject
import java.util.concurrent.ArrayBlockingQueue
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.concurrent.thread
import kotlin.math.log10
import kotlin.math.sqrt

/**
 * Experimental GPT-Live PCM/WebSocket client, isolated from the previous Realtime stack.
 *
 * The API key is read by the caller from the EXISTING DeveloperApiKey.kt;
 * it is never logged, embedded into this file, or added to ZIP patches.
 * Primary logs: tag AngelikaLiveVoice. Audio is never logged.
 */
internal class LiveVoiceClient(
    private val context: Context,
    private val apiKey: String,
    private val useAstra: Boolean,
    private val onStatus: (String) -> Unit,
    // Called once, AFTER mic and speaker resources have been released.
    private val onAudioReleased: (() -> Unit)? = null
) {
    companion object {
        const val TAG = "AngelikaLiveVoice"
        private const val URL = "wss://api.openai.com/v1/live/sessions"
        private const val MAX_SESSION_MS = 90_000L
        private const val IDLE_TIMEOUT_MS = 30_000L
        private const val IDLE_CHECK_MS = 1_000L
        // Wait for the user to finish the goodbye command ("пока что" must NOT close).
        private const val GOODBYE_SETTLE_MS = 1_500L
        // GPT-Live WebSocket sends no audio-done event. Require quiet AND local playback drain.
        private const val GOODBYE_PCM_QUIET_MS = 1_200L
        private const val GOODBYE_MIN_POST_CONFIRM_MS = 700L
        private const val GOODBYE_TEXT_QUIET_MS = 450L
        private const val GOODBYE_PCM_THRESHOLD_DBFS = -42.0
        private const val GOODBYE_DRAIN_POLL_MS = 200L
        private const val GOODBYE_MAX_WAIT_MS = 10_000L // hard safety cap: paid session
        private const val GOODBYE_MAX_TRACK_PENDING_MS = 120L
        private const val STARTUP_TIMEOUT_MS = 20_000L
        private const val CLOSE_TIMEOUT_MS = 15_000L
        private const val MIC_CHUNK_MS = 50
        private val client = OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(0, TimeUnit.MILLISECONDS)
            .build()
    }

    private val assistantName = AssistantClockSettingsStore.load(context).name
    private val main = Handler(Looper.getMainLooper())
    private val startedAt = SystemClock.elapsedRealtime()
    private val closed = AtomicBoolean(false)
    private val audioCleanedUp = AtomicBoolean(false)
    private val closing = AtomicBoolean(false)
    private val runningAudio = AtomicBoolean(false)
    private val audioQueue = ArrayBlockingQueue<ByteArray>(70)
    private val audioLock = Any()

    @Volatile private var ws: WebSocket? = null
    @Volatile private var recorder: AudioRecord? = null
    @Volatile private var speaker: AudioTrack? = null
    @Volatile private var echoCanceler: AcousticEchoCanceler? = null
    @Volatile private var sampleRate = 24000
    @Volatile private var recordThread: Thread? = null
    @Volatile private var playThread: Thread? = null

    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private var previousAudioMode = AudioManager.MODE_NORMAL
    private var previousSpeakerphone = false
    private var microphoneFrames = 0L
    private var speakerFrames = 0L
    private var inputBytes = 0L
    private var outputBytes = 0L
    // Diagnostics only: bytes actually submitted to AudioTrack (not necessarily heard).
    @Volatile private var writtenSpeakerBytes = 0L
    @Volatile private var lastOutputPacketAt = 0L
    private var lastUserTextAt = 0L
    private var lastOverlapObservationAt = 0L
    private var delegatedCount = 0
    private var searchCount = 0
    @Volatile private var lastDialogueAt = SystemClock.elapsedRealtime()
    // Server events for an active research task are not silence. Do not
    // auto-close the paid session while backend research is still running.
    private val pendingDelegations = ConcurrentHashMap.newKeySet<String>()
    @Volatile private var recentUserTranscript = ""
    private var lastUserFragmentAt = 0L // Used on the WebSocket callback thread
    private var lastIdleReportAt = 0L
    private val farewellScheduled = AtomicBoolean(false)
    private val farewellWaitingForAudio = AtomicBoolean(false)
    @Volatile private var farewellCandidateAt = 0L
    @Volatile private var farewellConfirmedAt = 0L
    @Volatile private var lastAssistantTranscriptAt = 0L
    @Volatile private var lastAudibleOutputAt = 0L
    @Volatile private var lastAudibleEndFrame = -1L
    @Volatile private var lastPcmDbfs = -120.0
    private var lastFarewellDebugAt = 0L
    // Once the command is confirmed, stop sending room audio while Live finishes goodbye.
    @Volatile private var suppressMicUpload = false
    // Explicit wake phrase prevents treating "пока что..." as a shutdown command.
    private val farewellPattern = Regex(
        "(?:^|[.!?])\\s*(?:${Regex.escape(assistantName)}[\\s,;:!]*)?" +
            "(?:пока|до\\s+свидания|заверши\\s+(?:наш\\s+)?разговор)\\s*[.!?]*$",
        RegexOption.IGNORE_CASE
    )
    private data class BackendTrace(
        val text: StringBuilder = StringBuilder(),
        val urls: LinkedHashSet<String> = LinkedHashSet(),
        var textCapped: Boolean = false,
        var searchCalls: Int = 0
    )
    // Live can run a new delegation while an earlier one is still completing.
    // Keep each task separate instead of overwriting its search sources.
    private val backendTraces = LinkedHashMap<String, BackendTrace>()
    private var lastActivityLog = SystemClock.elapsedRealtime()
    @Volatile private var lastVoiceUsage: Double? = null

    private val startupTimeout = Runnable {
        if (!runningAudio.get() && !closing.get() && !closed.get()) {
            warn("STARTUP TIMEOUT; session.started not received within 20s")
            stop()
        }
    }
    private val sessionLimit = Runnable {
        if (!closing.get()) {
            log("MAX DURATION 90s reached; closing paid session")
            stop()
        }
    }
    private val idleWatchdog = object : Runnable {
        override fun run() {
            if (!runningAudio.get() || closing.get() || closed.get()) return
            val now = SystemClock.elapsedRealtime()
            val idleMs = now - lastDialogueAt
            val pending = pendingDelegations.size
            if (pending == 0 && idleMs >= IDLE_TIMEOUT_MS) {
                log("AUTO IDLE CLOSE; no user/assistant speech for ${idleMs}ms; pendingDelegations=0")
                stop()
                return
            }
            if (now - lastIdleReportAt >= 10_000L) {
                lastIdleReportAt = now
                log("IDLE WATCH idleMs=$idleMs pendingDelegations=$pending thresholdMs=$IDLE_TIMEOUT_MS")
            }
            main.postDelayed(this, IDLE_CHECK_MS)
        }
    }
    private val checkFarewell = Runnable {
        farewellScheduled.set(false)
        if (!closing.get() && !closed.get() && !farewellWaitingForAudio.get() &&
            farewellPattern.containsMatchIn(recentUserTranscript.trim())) {
            farewellConfirmedAt = SystemClock.elapsedRealtime()
            farewellWaitingForAudio.set(true)
            suppressMicUpload = true
            log("VOICE CLOSE confirmed; waiting for assistant goodbye and playback drain; " +
                "hardDeadlineMs=$GOODBYE_MAX_WAIT_MS")
            // This does not stop local AudioTrack or the paid session. It stops the model
            // hearing more room audio and our client from uploading subsequent mic frames.
            val muted = ws?.send(JSONObject().put("type", "session.input_audio.mute").toString()) == true
            log("FAREWELL INPUT MUTE sent=$muted; local mic upload suppressed")
            status("$assistantName прощается…")
            main.post(farewellDrainWatchdog)
        }
    }
    /**
     * PCM16-LE amplitude analysis in 20 ms windows.
     * Continuous silent packets do not extend farewell speech.
     *
     * Frames are indexed in the same output stream used by AudioTrack.
     */
    private fun inspectOutputPcm(pcm: ByteArray, receivedAt: Long) {
        val totalSamples = pcm.size / 2
        if (totalSamples <= 0) return

        val frameSamples = maxOf(1, sampleRate / 50)
        var start = 0
        var lastAudibleEnd = -1
        var highestDbfs = -120.0

        while (start < totalSamples) {
            val end = minOf(start + frameSamples, totalSamples)
            var sumSquares = 0.0
            var i = start

            while (i < end) {
                val offset = i * 2
                val lo = pcm[offset].toInt() and 0xff
                val hi = pcm[offset + 1].toInt() shl 8
                val sample = (lo or hi).toShort().toDouble() / 32768.0

                sumSquares += sample * sample
                i++
            }

            val rms = sqrt(sumSquares / (end - start))
            val dbfs = if (rms > 0.0) {
                20.0 * log10(rms)
            } else {
                -120.0
            }

            highestDbfs = maxOf(highestDbfs, dbfs)

            if (dbfs >= GOODBYE_PCM_THRESHOLD_DBFS) {
                lastAudibleEnd = end
            }

            start = end
        }

        lastPcmDbfs = highestDbfs

        if (lastAudibleEnd > 0) {
            lastAudibleOutputAt = receivedAt
            lastAudibleEndFrame =
                outputBytes / 2L + lastAudibleEnd.toLong()
        }
    }

    private val farewellDrainWatchdog = object : Runnable {
        override fun run() {
            if (!farewellWaitingForAudio.get() ||
                closing.get() || closed.get()) return

            val now = SystemClock.elapsedRealtime()
            val elapsedMs = now - farewellConfirmedAt

            val replied = farewellCandidateAt > 0L &&
                lastAssistantTranscriptAt >= farewellCandidateAt - 800L

            val audibleReply = farewellCandidateAt > 0L &&
                lastAudibleEndFrame >= 0L &&
                lastAudibleOutputAt >= farewellCandidateAt - 800L

            val audibleQuietMs = if (lastAudibleOutputAt > 0L) {
                now - lastAudibleOutputAt
            } else {
                0L
            }

            val textQuietMs = if (lastAssistantTranscriptAt > 0L) {
                now - lastAssistantTranscriptAt
            } else {
                0L
            }

            val track = speaker
            val framesPlayed = try {
                track?.playbackHeadPosition
                    ?.toLong()?.and(0xffffffffL) ?: 0L
            } catch (_: Exception) {
                0L
            }

            val writtenFrames = writtenSpeakerBytes / 2L
            val pendingFrames =
                (writtenFrames - framesPlayed).coerceAtLeast(0L)

            val trackPendingMs =
                pendingFrames * 1000L / sampleRate

            val queueBytes =
                audioQueue.sumOf { it.size.toLong() }

            val queueMs =
                queueBytes * 1000L / (sampleRate * 2L)

            // The last audible frame must actually reach the speaker.
            val audibleTailPlayed = track != null &&
                lastAudibleEndFrame >= 0L &&
                framesPlayed >= lastAudibleEndFrame +
                    sampleRate * 600L / 1000L

            val pcmQuiet =
                audibleQuietMs >= GOODBYE_PCM_QUIET_MS

            val textQuiet =
                textQuietMs >= GOODBYE_TEXT_QUIET_MS

            // The stream may continue sending silent audio.
            // Do not require audioQueue.isEmpty().
            val localBufferSafe =
                trackPendingMs <= GOODBYE_MAX_TRACK_PENDING_MS

            if (now - lastFarewellDebugAt >= 1000L) {
                lastFarewellDebugAt = now

                log(
                    "FAREWELL PCM WATCH " +
                    "levelDbfs=${lastPcmDbfs.toInt()} " +
                    "audibleQuietMs=$audibleQuietMs " +
                    "textQuietMs=$textQuietMs " +
                    "trackPendingMs=$trackPendingMs " +
                    "queueMs=$queueMs " +
                    "tailPlayed=$audibleTailPlayed " +
                    "reply=$replied audible=$audibleReply"
                )
            }

            val finished =
                elapsedMs >= GOODBYE_MIN_POST_CONFIRM_MS &&
                replied &&
                audibleReply &&
                pcmQuiet &&
                textQuiet &&
                audibleTailPlayed &&
                localBufferSafe

            if (finished || elapsedMs >= GOODBYE_MAX_WAIT_MS) {
                if (finished) {
                    log(
                        "FAREWELL PCM DRAINED; " +
                        "quietMs=$audibleQuietMs " +
                        "trackPendingMs=$trackPendingMs " +
                        "queueMs=$queueMs"
                    )
                } else {
                    warn(
                        "FAREWELL WAIT TIMEOUT; " +
                        "levelDbfs=${lastPcmDbfs.toInt()} " +
                        "quietMs=$audibleQuietMs " +
                        "trackPendingMs=$trackPendingMs " +
                        "queueMs=$queueMs"
                    )
                }

                farewellWaitingForAudio.set(false)
                stop()
            } else {
                main.postDelayed(
                    this,
                    GOODBYE_DRAIN_POLL_MS
                )
            }
        }
    }

    private val closeTimeout = Runnable {
        if (!closed.get()) {
            warn("CLOSE TIMEOUT; session.closed not received; final billed usage unknown")
            closeTransportAndAudio()
            status("Завершение не подтверждено API. Подробности в Logcat")
        }
    }

    private fun elapsed() = SystemClock.elapsedRealtime() - startedAt
    private fun log(message: String) = Log.i(TAG, "+${elapsed()}ms $message")
    private fun warn(message: String) = Log.w(TAG, "+${elapsed()}ms $message")
    private fun fail(message: String, error: Throwable? = null) {
        if (error == null) Log.e(TAG, "+${elapsed()}ms $message")
        else Log.e(TAG, "+${elapsed()}ms $message", error)
        status("Ошибка Live: $message")
    }
    private fun status(message: String) = main.post { onStatus(message) }

    @SuppressLint("MissingPermission")
    fun start() {
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO)
            != PackageManager.PERMISSION_GRANTED) {
            fail("Нет разрешения RECORD_AUDIO")
            closeTransportAndAudio()
            return
        }
        if (apiKey.isBlank()) {
            fail("API-ключ не настроен")
            closeTransportAndAudio()
            return
        }
        if (!initializeAudio()) {
            closeTransportAndAudio()
            return
        }
        log("DIAGNOSTICS v0.1.9; perDelegation=true; idleCloseMs=$IDLE_TIMEOUT_MS; " +
            "goodbyeDrain=true; maxFarewellWaitMs=$GOODBYE_MAX_WAIT_MS; pendingResearchGuard=true")
        log("START transport=WebSocket audio=PCM16 mono ${sampleRate}Hz fullDuplex=true; delegation=${if (useAstra) "responses/gpt-6-astra+web_search" else "client (disabled)"}")
        status("GPT-Live: подключаюсь…")
        main.postDelayed(startupTimeout, STARTUP_TIMEOUT_MS)
        val request = Request.Builder()
            .url(URL)
            .header("Authorization", "Bearer $apiKey")
            .build()
        try {
            ws = client.newWebSocket(request, object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    log("WS OPEN HTTP=${response.code} requestId=${response.header("x-request-id") ?: "not provided"}")
                    if (closing.get()) { webSocket.cancel(); return }
                    val event = JSONObject()
                        .put("type", "session.start")
                        .put("event_id", "start_${SystemClock.elapsedRealtime()}")
                        .put("session", buildSessionConfig())
                    log("SEND session.start model=gpt-live-1 rate=$sampleRate voice=marin backend=${if (useAstra) "gpt-6-astra" else "none"}")
                    if (!webSocket.send(event.toString())) {
                        fail("Не удалось отправить session.start")
                        closeTransportAndAudio()
                    }
                }

                override fun onMessage(webSocket: WebSocket, text: String) {
                    val event = try { JSONObject(text) } catch (e: Exception) {
                        warn("Invalid server JSON (${text.length} chars): ${e.javaClass.simpleName}")
                        return
                    }
                    when (val type = event.optString("type")) {
                        "session.started" -> {
                            main.removeCallbacks(startupTimeout)
                            val session = event.optJSONObject("session")
                            val delegated = session?.optJSONObject("delegation")
                            log("SESSION STARTED id=${session?.optString("id")} model=${session?.optString("model")} delegation=${delegated?.optString("type")}" +
                                " backendConfigured=${delegated?.optJSONObject("responses")?.optString("model", "not-reported") ?: "not-reported"}")
                            if (!closing.get()) {
                                runningAudio.set(true)
                                startAudio()
                                status("GPT-Live подключён — говори и перебивай")
                                lastDialogueAt = SystemClock.elapsedRealtime()
                                main.postDelayed(sessionLimit, MAX_SESSION_MS)
                                main.postDelayed(idleWatchdog, IDLE_CHECK_MS)
                                log("AUTO IDLE armed: ${IDLE_TIMEOUT_MS}ms from last actual speech; pending research blocks timeout")
                            }
                        }
                        "session.output_audio.delta" -> {
                            if (!runningAudio.get()) return
                            val bytes = try { Base64.decode(event.optString("delta"), Base64.DEFAULT) }
                                catch (e: Exception) { warn("Output audio decode failed"); return }
                            if (bytes.isNotEmpty()) {
                                val now = SystemClock.elapsedRealtime()
                                if (now - lastOutputPacketAt > 1200) {
                                    log("OUTPUT AUDIO BURST START; receivedBytes=$outputBytes; audioQueueChunks=${audioQueue.size}")
                                }
                                lastOutputPacketAt = now
                                inspectOutputPcm(bytes, now)
                                enqueueAudio(bytes)
                            }
                        }
                        "session.input_transcript.delta" -> {
                            val delta = event.optString("delta")
                            if (delta.isNotBlank()) {
                                val now = SystemClock.elapsedRealtime()
                                if (now - lastUserTextAt > 1800) {
                                    log("USER TRANSCRIPT BURST START startMs=${event.opt("start_ms") ?: "n/a"} endMs=${event.opt("end_ms") ?: "n/a"}")
                                }
                                lastUserTextAt = now
                                lastDialogueAt = now
                                // Transcript deltas are partial fragments. Wait for a short
                                // quiet gap before accepting a farewell, so "пока что..."
                                // is not interpreted as an immediate shutdown.
                                if (now - lastUserFragmentAt > 4_000L) recentUserTranscript = ""
                                lastUserFragmentAt = now
                                recentUserTranscript = (recentUserTranscript + delta).takeLast(240)
                                if (!farewellWaitingForAudio.get()) {
                                    main.removeCallbacks(checkFarewell)
                                    farewellScheduled.set(false)
                                    if (farewellPattern.containsMatchIn(recentUserTranscript.trim())) {
                                        farewellCandidateAt = now
                                        farewellScheduled.set(true)
                                        main.postDelayed(checkFarewell, GOODBYE_SETTLE_MS)
                                        log("VOICE CLOSE candidate recognized; waiting ${GOODBYE_SETTLE_MS}ms for continuation")
                                    }
                                }
                                log("USER: ${delta.take(250)}")
                                // Transcript events lag behind microphone audio. This is an
                                // observation of audio buffering, NOT proof of exact barge-in time.
                                if (now - lastOverlapObservationAt > 1500) {
                                    logPlaybackSnapshot("USER_TRANSCRIPT_AUDIO_SNAPSHOT")
                                    lastOverlapObservationAt = now
                                }
                            }
                        }
                        "session.output_transcript.delta" -> {
                            val delta = event.optString("delta")
                            if (delta.isNotBlank()) {
                                if (!closing.get() && !closed.get()) {
                                    lastAssistantTranscriptAt = SystemClock.elapsedRealtime()
                                    lastDialogueAt = lastAssistantTranscriptAt
                                    log("ASSISTANT: ${delta.take(250)}")
                                } else {
                                    log("ASSISTANT_TRANSCRIPT_AFTER_STOP ignoredForUI chars=${delta.length}")
                                }
                            }
                        }
                        "session.delegation.created" -> {
                            val target = event.optJSONObject("delegation")?.optString("target")
                                ?: event.optString("target")
                            val id = event.optJSONObject("delegation")?.optString("id") ?: event.optString("delegation_id")
                            delegatedCount++
                            if (!id.isNullOrBlank()) {
                                backendTraces.getOrPut(id) { BackendTrace() }
                                pendingDelegations.add(id)
                            }
                            lastDialogueAt = SystemClock.elapsedRealtime()
                            log("DELEGATION created target=$target id=$id count=$delegatedCount offsetMs=${event.opt("offset_ms") ?: "n/a"}")
                            if (!closing.get() && !closed.get()) {
                                status("Astra: обрабатывает запрос…")
                            }
                        }
                        "response.event" -> {
                            val nested = event.optJSONObject("event")
                            val nestedType = nested?.optString("type") ?: "missing"
                            val delegationId = event.optString("delegation_id", "not-reported")
                            val trace = backendTraces.getOrPut(delegationId) { BackendTrace() }
                            if (nested == null) {
                                warn("BACKEND nested event missing; delegation=$delegationId")
                            } else {
                                when (nestedType) {
                                    "response.created", "response.in_progress" -> {
                                        val responseObj = nested.optJSONObject("response")
                                        log("BACKEND $nestedType delegation=$delegationId id=${responseObj?.optString("id", "n/a")} model=${responseObj?.optString("model", "not-reported")}")
                                    }
                                    "response.output_text.delta" -> {
                                        appendBackendText(trace, nested.optString("delta", ""))
                                    }
                                    "response.output_text.annotation.added" -> {
                                        captureAnnotation(trace, nested.optJSONObject("annotation"), "annotation.added")
                                    }
                                    "response.output_item.added", "response.output_item.done" -> {
                                        val item = nested.optJSONObject("item")
                                        val itemType = item?.optString("type", "not-reported") ?: "missing"
                                        log("BACKEND $nestedType delegation=$delegationId itemType=$itemType itemId=${item?.optString("id", "n/a")}")
                                        if (item != null) readBackendItem(trace, item, nestedType)
                                    }
                                    "response.web_search_call.in_progress", "response.web_search_call.searching",
                                    "response.web_search_call.completed", "response.web_search_call.failed" -> {
                                        if (nestedType.endsWith("in_progress")) {
                                            searchCount++
                                            trace.searchCalls++
                                        }
                                        log("BACKEND $nestedType delegation=$delegationId searchCalls=${trace.searchCalls}")
                                        nested.optJSONObject("action")?.let { readSearchAction(trace, it, "search-event") }
                                    }
                                    "response.completed", "response.failed", "response.incomplete" -> {
                                        val responseObj = nested.optJSONObject("response")
                                        val model = responseObj?.optString("model", "not-reported") ?: "not-reported"
                                        val usage = responseObj?.optJSONObject("usage")
                                        log("BACKEND $nestedType delegation=$delegationId model=$model status=${responseObj?.optString("status", "not-reported")} usage=${usage ?: "not-reported"}")
                                        // Live forwards response lifecycle snapshots without the
                                        // output array; search details must be collected earlier.
                                        logBackendSummary(trace, delegationId)
                                        pendingDelegations.remove(delegationId)
                                        lastDialogueAt = SystemClock.elapsedRealtime()
                                        log("RESEARCH STATE pendingDelegations=${pendingDelegations.size} after $nestedType")
                                        if (nestedType == "response.completed") {
                                            if (!closing.get() && !closed.get()) {
                                                status("Astra ответила — продолжаем разговор")
                                            } else {
                                                log("BACKEND completed after stop requested; UI status update suppressed")
                                            }
                                        } else {
                                            warn("BACKEND NOT COMPLETED: $nestedType; details=${responseObj?.optJSONObject("error") ?: "not provided"}")
                                        }
                                    }
                                    else -> {
                                        if (nestedType.contains("web_search") || nestedType.contains("error") ||
                                            nestedType.contains("failed") || nestedType.contains("annotation") ||
                                            nestedType.contains("tool")) {
                                            log("BACKEND $nestedType delegation=$delegationId")
                                        }
                                    }
                                }
                            }
                        }
                        "session.usage.updated" -> {
                            val seconds = event.optJSONObject("usage")?.optDouble("seconds", Double.NaN)
                            if (seconds != null && !seconds.isNaN()) {
                                lastVoiceUsage = seconds
                                log("VOICE USAGE cumulativeSeconds=$seconds")
                            }
                        }
                        "session.closed" -> {
                            closed.set(true)
                            val reason = event.optString("reason")
                            val usage = event.optJSONObject("usage")
                            val seconds = usage?.optDouble("seconds", Double.NaN)
                            if (seconds != null && !seconds.isNaN()) lastVoiceUsage = seconds
                            log("SESSION CLOSED reason=$reason usage=${usage ?: "not provided"} micFrames=$microphoneFrames speakerFrames=$speakerFrames inBytes=$inputBytes outBytes=$outputBytes delegations=$delegatedCount searchesStarted=$searchCount sourcesFromEvents=${backendTraces.values.sumOf { it.urls.size }}")
                            // The AudioTrack was already paused/flushed in stop(). At this
                            // point playbackHeadPosition can reset to zero, producing a bogus
                            // estimate of 60+ seconds pending. Log the final state instead.
                            log("FINAL_AUDIO_SNAPSHOT skipped: playback was flushed on STOP; pending duration no longer measurable")
                            status("Live закрыт; ${if (lastVoiceUsage == null) "расход не подтверждён" else "usage ${lastVoiceUsage} c"}")
                            closeTransportAndAudio()
                        }
                        "error" -> {
                            val problem = event.optJSONObject("error")
                            val code = problem?.optString("code") ?: "unknown"
                            val message = problem?.optString("message") ?: "unknown"
                            fail("API error $code: $message")
                            if (code == "responses_validation_failed") {
                                warn("Responses config may be unsupported. Try Live-only mode; do not assume Astra is working")
                                status("Astra: ошибка конфигурации ($code); закрываю сессию")
                                stop()
                            }
                        }
                        else -> if (type != "session.output_audio.delta") {
                            log("EVENT $type")
                        }
                    }
                }

                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                    log("WS CLOSING code=$code reason=${reason.take(120)}")
                    webSocket.close(code, "ack")
                }
                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                    log("WS CLOSED code=$code finalized=${closed.get()}")
                    if (!closed.get()) warn("Transport closed before session.closed; final usage unknown")
                    closeTransportAndAudio()
                }
                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    if (closed.get()) {
                        log("Transport ended after session.closed: ${t.javaClass.simpleName}")
                    } else {
                        val http = response?.code?.toString() ?: "none"
                        val requestId = response?.header("x-request-id") ?: "none"
                        fail("WebSocket failure http=$http requestId=$requestId: ${t.javaClass.simpleName}: ${t.message}")
                    }
                    closeTransportAndAudio()
                }
            })
        } catch (e: Exception) {
            fail("Connect exception", e)
            closeTransportAndAudio()
        }
    }

    /** Logs AudioTrack pipeline state; neither exact speaker sound nor speech onset can be guaranteed. */
    private fun logPlaybackSnapshot(reason: String) {
        val track = speaker
        val framesPlayed = try { track?.playbackHeadPosition?.toLong()?.and(0xffffffffL) ?: 0L }
            catch (_: Exception) { 0L }
        val framesWritten = writtenSpeakerBytes / 2L
        val audioInTrackMs = ((framesWritten - framesPlayed).coerceAtLeast(0L) * 1000L) / sampleRate
        var audioInQueueBytes = 0L
        for (chunk in audioQueue) audioInQueueBytes += chunk.size.toLong()
        val audioInQueueMs = (audioInQueueBytes * 1000L) / (sampleRate * 2L)
        val lastPacketAgoMs = if (lastOutputPacketAt == 0L) "never"
            else "${SystemClock.elapsedRealtime() - lastOutputPacketAt}"
        log("$reason trackPendingMs=$audioInTrackMs queueMs=$audioInQueueMs " +
            "queueChunks=${audioQueue.size} trackFramesPlayed=$framesPlayed trackFramesWritten=$framesWritten " +
            "lastOutputPacketAgoMs=$lastPacketAgoMs (transcript-arrival-time, NOT speech-onset)")
    }

    private fun appendBackendText(trace: BackendTrace, delta: String) {
        if (delta.isEmpty() || trace.textCapped) return
        val space = 12_000 - trace.text.length
        if (space <= 0) { trace.textCapped = true; return }
        trace.text.append(delta.take(space))
        if (delta.length > space) trace.textCapped = true
    }

    private fun recordSource(trace: BackendTrace, url: String, origin: String) {
        val normalized = url.trim()
        if (!normalized.startsWith("https://", ignoreCase = true) &&
            !normalized.startsWith("http://", ignoreCase = true)) return
        if (trace.urls.add(normalized)) {
            // These are only URLs actually present in API events. Their presence
            // does not prove a live seller price or that the page was accessible.
            log("SOURCE_FROM_EVENT origin=$origin url=${normalized.take(1200)}")
        }
    }

    private fun captureAnnotation(trace: BackendTrace, annotation: JSONObject?, origin: String) {
        if (annotation == null) return
        val kind = annotation.optString("type", "unknown")
        if (kind == "url_citation" || annotation.has("url")) {
            val url = annotation.optString("url")
            log("CITATION origin=$origin type=$kind title=${annotation.optString("title").take(160)} url=${url.take(1200)}")
            recordSource(trace, url, "citation")
        }
    }

    private fun readSearchAction(trace: BackendTrace, action: JSONObject, origin: String) {
        val type = action.optString("type", "not-reported")
        val query = action.optString("query")
        if (query.isNotEmpty()) log("SEARCH_ACTION origin=$origin type=$type query=${query.take(350)}")
        val queries = action.optJSONArray("queries")
        if (queries != null) for (i in 0 until minOf(queries.length(), 20)) {
            log("SEARCH_QUERY origin=$origin q=${queries.optString(i).take(350)}")
        }
        if (type == "open_page" || type == "find_in_page") {
            val url = action.optString("url")
            if (url.isNotEmpty()) log("SEARCH_PAGE origin=$origin type=$type url=${url.take(1200)}")
            recordSource(trace, url, "page")
        }
        val sources = action.optJSONArray("sources")
        if (sources != null) for (i in 0 until minOf(sources.length(), 60)) {
            recordSource(trace, sources.optJSONObject(i)?.optString("url") ?: "", "web_search.action.sources")
        }
    }

    private fun readBackendItem(trace: BackendTrace, item: JSONObject, origin: String) {
        when (item.optString("type")) {
            "web_search_call" -> item.optJSONObject("action")?.let { readSearchAction(trace, it, origin) }
            "message" -> {
                val content = item.optJSONArray("content") ?: return
                for (i in 0 until minOf(content.length(), 20)) {
                    val part = content.optJSONObject(i) ?: continue
                    val text = part.optString("text", "")
                    // Delta stream may be unavailable. Use full item as fallback.
                    if (trace.text.isEmpty() && text.isNotBlank()) appendBackendText(trace, text)
                    val annotations = part.optJSONArray("annotations")
                    if (annotations != null) {
                        for (j in 0 until minOf(annotations.length(), 50)) {
                            captureAnnotation(trace, annotations.optJSONObject(j), "message.content.annotations")
                        }
                    }
                }
            }
        }
    }

    private fun logBackendSummary(trace: BackendTrace, delegationId: String) {
        val text = trace.text.toString().replace("\r", " ").replace("\n", " ")
        if (text.isNotEmpty()) {
            val excerpt = text.take(3500)
            val parts = excerpt.chunked(800)
            log("BACKEND_TEXT_SUMMARY delegation=$delegationId chars=${trace.text.length} capped=${trace.textCapped} shownChars=${excerpt.length}")
            for ((index, part) in parts.withIndex()) {
                log("BACKEND_TEXT_PART delegation=$delegationId part=${index + 1}/${parts.size} text=$part")
            }
        } else {
            log("BACKEND_TEXT delegation=$delegationId not-forwarded-or-empty")
        }
        log("SEARCH_SOURCES_SUMMARY delegation=$delegationId capturedUrls=${trace.urls.size} searchCalls=${trace.searchCalls} " +
            "(0 may mean sources not forwarded by Live, NOT that no search ran)")
    }

    private fun buildSessionConfig(): JSONObject {
        val session = JSONObject()
            .put("model", "gpt-live-1")
            .put("instructions", "Ты $assistantName — домашняя голосовая собеседница. Говори по-русски, естественно и кратко. Пользователь может перебивать тебя в любой момент. На фразу «$assistantName, пока» ответь кратко: «Пока!», без продолжения и без дополнительных вопросов. Для фактов, вычислений, объяснений и актуальных сведений активно обращайся к интеллектуальному помощнику. Не выдумывай цены или результаты поиска. Если точных данных нет, так и скажи.")
            .put("audio", JSONObject()
                .put("format", JSONObject().put("type", "audio/pcm").put("rate", sampleRate))
                .put("output", JSONObject().put("voice", "marin")))
        if (useAstra) {
            val backend = JSONObject()
                .put("model", "gpt-6-astra")
                .put("instructions", "Отвечай на русском. Для актуальных фактов, цен товаров и локальных предложений обязательно применяй web_search. Уточняй реальные источники, не придумывай цены и ссылки. Для поиска в Бишкеке учитывай Кыргызстан и цены в сомах. Для других вопросов отвечай содержательно и точно, отмечай неопределённость.")
                .put("tools", JSONArray().put(JSONObject().put("type", "web_search")))
                .put("tool_choice", "auto")
            session.put("delegation", JSONObject()
                .put("type", "responses")
                .put("responses", backend))
        } else {
            session.put("delegation", JSONObject().put("type", "client"))
        }
        return session
    }

    @SuppressLint("MissingPermission")
    private fun initializeAudio(): Boolean {
        previousAudioMode = audioManager.mode
        @Suppress("DEPRECATION")
        fun getOldSpeaker(): Boolean = audioManager.isSpeakerphoneOn
        previousSpeakerphone = getOldSpeaker()
        try {
            audioManager.mode = AudioManager.MODE_IN_COMMUNICATION
            @Suppress("DEPRECATION")
            audioManager.isSpeakerphoneOn = true
            // Test 24 kHz first (best quality). If unsupported on S8, choose the
            // documented 16 kHz Live PCM format. Do not silently mislabel samples.
            for (rate in intArrayOf(24000, 16000)) {
                val inputMin = AudioRecord.getMinBufferSize(rate,
                    AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT)
                val outputMin = AudioTrack.getMinBufferSize(rate,
                    AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT)
                if (inputMin <= 0 || outputMin <= 0) continue
                val record = AudioRecord(MediaRecorder.AudioSource.VOICE_COMMUNICATION, rate,
                    AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT,
                    maxOf(inputMin * 2, rate * 2 / 5))
                if (record.state != AudioRecord.STATE_INITIALIZED) {
                    record.release()
                    continue
                }
                val playback = AudioTrack.Builder()
                    .setAudioAttributes(AudioAttributes.Builder()
                        .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                        .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                        .build())
                    .setAudioFormat(AudioFormat.Builder()
                        .setSampleRate(rate)
                        .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                        .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                        .build())
                    .setBufferSizeInBytes(maxOf(outputMin * 2, rate * 2 / 5))
                    .setTransferMode(AudioTrack.MODE_STREAM)
                    .build()
                if (playback.state != AudioTrack.STATE_INITIALIZED) {
                    playback.release()
                    record.release()
                    continue
                }
                sampleRate = rate
                recorder = record
                speaker = playback
                echoCanceler = try {
                    if (AcousticEchoCanceler.isAvailable()) {
                        AcousticEchoCanceler.create(record.audioSessionId)?.also { it.enabled = true }
                    } else null
                } catch (t: Exception) {
                    warn("AEC init failed: ${t.javaClass.simpleName}")
                    null
                }
                log("AUDIO INIT rate=$rate inputMin=$inputMin outputMin=$outputMin AEC=${echoCanceler?.enabled == true}")
                return true
            }
            fail("24k и 16k PCM аудио недоступны на устройстве")
            restoreAudioMode()
            return false
        } catch (e: Exception) {
            fail("Audio init: ${e.javaClass.simpleName}: ${e.message}")
            releaseAudioResources()
            return false
        }
    }

    private fun startAudio() {
        val record = recorder ?: return
        val track = speaker ?: return
        try {
            track.play()
            record.startRecording()
            if (record.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                fail("AudioRecord is not recording")
                stop()
                return
            }
            val chunkSize = sampleRate * 2 * MIC_CHUNK_MS / 1000
            recordThread = thread(name = "AngelikaLive-Microphone", isDaemon = true) {
                val buffer = ByteArray(chunkSize)
                while (runningAudio.get() && !closing.get()) {
                    val count = try { record.read(buffer, 0, buffer.size, AudioRecord.READ_BLOCKING) }
                        catch (_: Exception) { break }
                    if (count < 0) {
                        warn("AudioRecord.read returned $count; terminating session")
                        main.post { stop() }
                        break
                    }
                    if (count == 0 || suppressMicUpload) continue
                    val evenCount = count - (count % 2)
                    if (evenCount <= 0) continue
                    val pcm = if (evenCount == buffer.size) buffer else buffer.copyOf(evenCount)
                    val event = JSONObject()
                        .put("type", "session.input_audio.append")
                        .put("audio", Base64.encodeToString(pcm, Base64.NO_WRAP))
                    val socket = ws ?: break
                    if (socket.queueSize() > 350_000L) {
                        warn("WS queue >350KB; network backpressure; closing instead of accumulating stale audio")
                        main.post { stop() }
                        break
                    }
                    if (!socket.send(event.toString())) {
                        warn("Mic WebSocket.send failed; terminating session")
                        main.post { stop() }
                        break
                    }
                    microphoneFrames++
                    inputBytes += evenCount
                    val now = SystemClock.elapsedRealtime()
                    if (now - lastActivityLog > 5000) {
                        lastActivityLog = now
                        log("AUDIO STATS micFrames=$microphoneFrames speakerFrames=$speakerFrames outputBytes=$outputBytes wsQueue=${socket.queueSize()} playbackChunks=${audioQueue.size}")
                    }
                }
                log("MIC THREAD EXIT")
            }
            playThread = thread(name = "AngelikaLive-Speaker", isDaemon = true) {
                while (runningAudio.get() || audioQueue.isNotEmpty()) {
                    val chunk = try { audioQueue.poll(150, TimeUnit.MILLISECONDS) } catch (_: InterruptedException) { break }
                    if (chunk == null) continue
                    var offset = 0
                    while (offset < chunk.size && runningAudio.get()) {
                        val written = try { track.write(chunk, offset, chunk.size - offset,
                            AudioTrack.WRITE_BLOCKING) } catch (_: Exception) { -1 }
                        if (written <= 0) { warn("AudioTrack.write returned $written"); break }
                        offset += written
                        writtenSpeakerBytes += written.toLong()
                    }
                }
                log("SPEAKER THREAD EXIT")
            }
            log("AUDIO START input+output continuous")
        } catch (e: Exception) {
            fail("Audio start failed: ${e.message}", e)
            stop()
        }
    }

    private fun enqueueAudio(data: ByteArray) {
        if (!runningAudio.get()) return
        // Bounded queue avoids speech playing seconds after a user interruption.
        synchronized(audioLock) {
            if (!audioQueue.offer(data)) {
                warn("PLAYBACK QUEUE FULL; dropping oldest audio chunk")
                audioQueue.poll()
                audioQueue.offer(data)
            }
        }
        speakerFrames++
        outputBytes += data.size
    }

    fun stop() {
        if (!closing.compareAndSet(false, true)) return
        main.removeCallbacks(sessionLimit)
        main.removeCallbacks(startupTimeout)
        main.removeCallbacks(idleWatchdog)
        main.removeCallbacks(checkFarewell)
        main.removeCallbacks(farewellDrainWatchdog)
        farewellWaitingForAudio.set(false)
        log("STOP requested; sending session.close; latestVoiceUsage=${lastVoiceUsage ?: "unknown"}")
        // Capture queued audio BEFORE pause/flush; the playback head position
        // becomes unsuitable for estimating pending samples after a flush.
        logPlaybackSnapshot("BEFORE_STOP_AUDIO_SNAPSHOT")
        stopLocalAudio()
        val socket = ws
        if (socket == null || !socket.send("{\"type\":\"session.close\"}")) {
            warn("No open socket for session.close; final usage may be unknown")
            closeTransportAndAudio()
            status("Live остановлен; финальная статистика неизвестна")
        } else {
            main.postDelayed(closeTimeout, CLOSE_TIMEOUT_MS)
            status("GPT-Live: закрываю сессию…")
        }
    }

    private fun stopLocalAudio() {
        runningAudio.set(false)
        audioQueue.clear()
        try { recorder?.stop() } catch (_: Exception) { }
        try { speaker?.pause() } catch (_: Exception) { }
        try { speaker?.flush() } catch (_: Exception) { }
        recordThread?.interrupt()
        playThread?.interrupt()
    }

    private fun closeTransportAndAudio() {
        if (!audioCleanedUp.compareAndSet(false, true)) return
        if (!closed.get()) closed.set(true)
        main.removeCallbacks(sessionLimit)
        main.removeCallbacks(startupTimeout)
        main.removeCallbacks(idleWatchdog)
        main.removeCallbacks(checkFarewell)
        main.removeCallbacks(farewellDrainWatchdog)
        farewellWaitingForAudio.set(false)
        main.removeCallbacks(closeTimeout)
        stopLocalAudio()
        ws?.close(1000, "done")
        releaseAudioResources()
        log("LIVE AUDIO RELEASED; wake recognizer may resume")
        main.post { onAudioReleased?.invoke() }
    }

    private fun releaseAudioResources() {
        try { echoCanceler?.release() } catch (_: Exception) { }
        echoCanceler = null
        try { recorder?.release() } catch (_: Exception) { }
        recorder = null
        try { speaker?.release() } catch (_: Exception) { }
        speaker = null
        restoreAudioMode()
    }

    private fun restoreAudioMode() {
        try { audioManager.mode = previousAudioMode } catch (_: Exception) { }
        @Suppress("DEPRECATION")
        try { audioManager.isSpeakerphoneOn = previousSpeakerphone } catch (_: Exception) { }
    }

    fun destroy() {
        if (!closing.get()) stop()
        // Never keep a paid session alive because an Activity was destroyed.
        // We can no longer rely on that Activity to receive the final stats.
        main.removeCallbacks(sessionLimit)
        main.removeCallbacks(idleWatchdog)
        main.removeCallbacks(checkFarewell)
        main.removeCallbacks(farewellDrainWatchdog)
        farewellWaitingForAudio.set(false)
        main.postDelayed({
            if (!closed.get()) {
                warn("Activity destroyed, cleanup deadline reached")
                closeTransportAndAudio()
            }
        }, CLOSE_TIMEOUT_MS)
    }
}

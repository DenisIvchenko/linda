package com.skycatslab.angelika

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.audiofx.AcousticEchoCanceler
import android.media.AudioFormat
import android.media.AudioDeviceInfo
import android.media.AudioDeviceCallback
import android.media.AudioRouting
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import android.os.Process
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Base64
import androidx.core.content.ContextCompat
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import java.util.ArrayDeque
import java.util.HashMap
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong

/**
 * Experimental direct Realtime WebSocket, no proxy or backend.
 * Audio: raw PCM16 mono, 24,000 Hz in both directions.
 * The same microphone can be shared with local Vosk, retaining wake-word audio.
 * WARNING: for a personal device only; the persistent API key is presented to OpenAI
 * directly from the phone over TLS. Don't publish or distribute this build with a key.
 */
class RealtimeSpeechClient(
    private val context: Context,
    private val apiKey: String,
    private val listener: Listener,
    private val sharedMic: WakeAudioCapture? = null
) {
    interface Listener {
        fun onReady()
        fun onStatus(status: String)
        fun onDiagnostic(message: String, warning: Boolean = false)
        fun onUserSpeechStart(key: String, possiblyEcho: Boolean)
        fun onDiscardedUserTurn(key: String)
        fun onUserText(key: String, text: String)
        fun onUserPartialText(key: String, text: String)
        fun onAssistantStart(key: String)
        fun onAssistantText(key: String, text: String, isFinal: Boolean)
        fun onSearchSource(title: String, url: String)
        fun onStopped(reason: String)
    }

    companion object {
        private const val MODEL = "gpt-realtime-2.1-mini"
        private const val SAMPLE_RATE = 24000
        private const val MAX_QUEUE_BYTES = 1_048_576L
        private const val PCM_FRAME_BYTES = 960 // 20ms at 24 kHz PCM16 mono
    }

    private val client = OkHttpClient.Builder()
        .connectTimeout(20, TimeUnit.SECONDS)
        .readTimeout(0, TimeUnit.MILLISECONDS)
        .pingInterval(20, TimeUnit.SECONDS)
        .build()
    private val active = AtomicBoolean(true)
    private val connected = AtomicBoolean(false)
    private data class AudioChunk(val responseId: String, val data: ByteArray)
    private val playbackQueue = LinkedBlockingQueue<AudioChunk>(150)
    private var maxObservedQueueDepth = 0
    private var queueBackpressureEvents = 0
    private val playbackGuard = Any()

    // Version 18: stop-and-wait generation of EXPLICITLY long requests.
    // Only the thread holding this lock may advance the segment index.
    private val segmentLock = Any()
    private var segmentPlan: SegmentedSpeechPlan? = null
    private var segmentRequested = false
    private var segmentCreatedForResponseId = ""
    private var segmentPlaybackCompletePending = false
    private var segmentFinalText = ""
    private var segmentHadAudio = false
    // AudioTrack's playback head may reset after pause()/flush().
    @Volatile private var playbackHeadBase = 0L
    // Client-managed barge-in: VAD does NOT cancel the server response.
    private val boundaryArmed = AtomicBoolean(false)
    @Volatile private var boundaryResponseId = ""
    @Volatile private var boundaryArmedAtMs = 0L
    @Volatile private var boundaryDetector = AcousticBoundaryDetector()
    // Early human-like barge-in: stable server VAD -> pause assistant at its
    // next acoustic gap -> accept/reject after ASR. A rejection resumes the
    // exact paused audio queue, without skipping or replaying words.
    private val earlyHandler = Handler(Looper.getMainLooper())
    private val earlyGapArmed = AtomicBoolean(false)
    private val earlyPlaybackHeld = AtomicBoolean(false)
    @Volatile private var earlyCandidateKey = ""
    @Volatile private var earlyResponseId = ""
    @Volatile private var earlyDetector = AcousticBoundaryDetector()
    // Do not pause on VAD alone: loudspeaker echo also fires server VAD.
    private val earlyMinimumVADMs = 350L
    @Volatile private var earlyPendingKey = ""
    private var rejectedEchoEvents = 0
    private var lastEchoSummaryAtMs = 0L
    private var lastNonEchoRejectionAtMs = 0L
    private val earlyTranscriptWatchdogMs = 6500L
    private val userTurnCommitted = AtomicBoolean(false)
    private val responseCreateRequested = AtomicBoolean(false)
    private val cancelNextResponse = AtomicBoolean(false)
    private val searchInProgress = AtomicBoolean(false)
    private val processedFunctionCalls = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    private var totalFramesWritten = 0L
    private val transcriptByResponse = HashMap<String, StringBuilder>()
    private val pendingUserTurns = ArrayDeque<String>()
    private val userKeysByItem = HashMap<String, String>()
    private val userPartialText = HashMap<String, StringBuilder>()
    private val vadStartedAt = HashMap<String, Long>()
    private val vadDurationMs = HashMap<String, Long>()
    @Volatile private var liveVadKey = ""
    private val assistantName: String = AssistantClockSettingsStore.load(context).name
    private val speechInputGuard = SpeechInputGuard(assistantName)
    // True only when VAD began during assistant generation / playback / cooldown.
    private val vadPossiblyEcho = HashMap<String, Boolean>()
    private val stoppedSearchResponses = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    private var userSequence = 0
    private var responseSequence = 0
    private var currentResponseId = ""
    // First wake-to-Realtime turn is manually committed when the same local
    // Vosk recognizer detects its end. Server VAD is enabled for later turns.
    private val initialTurnPending = AtomicBoolean(sharedMic != null)
    private val initialTurnCommitRequested = AtomicBoolean(false)
    private val initialManualDurationMs = AtomicLong(0L)
    private val initialManualDurations = HashMap<String, Long>() // WebSocket thread only
    private val micGuard = AtomicBoolean(false)
    private val responseGenerating = AtomicBoolean(false)
    private val scheduledPlaybackUntilMs = AtomicLong(0L)
    private val outputCooldownUntilMs = AtomicLong(0L)
    private val playbackWriting = AtomicBoolean(false)
    // This connection owns the playback buffer (WebSocket, unlike WebRTC).
    // Only the WebSocket event callback modifies suppressedResponseIds.
    private val suppressedResponseIds = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
    @Volatile private var currentAudioResponseId = ""
    private var currentAudioItemId = ""
    private var currentAudioContentIndex = 0
    @Volatile private var responsePlaybackHeadStart: Long = -1L
    private var audioManager: AudioManager? = null
    private var previousAudioMode = AudioManager.MODE_NORMAL
    private var previousSpeakerphoneOn = false
    private var audioDeviceCallback: AudioDeviceCallback? = null
    private var audioRoutingListener: AudioRouting.OnRoutingChangedListener? = null
    private val audioRouteLock = Any()
    private val silenceFrame = ByteArray(2400) // 50ms of digital silence at 24kHz, PCM16 mono.
    private val postSpeechGuardMs = 1350L

    /** For the 60-second idle timer: do not end an active response or search. */
    fun hasPendingSpeechOrSearch(): Boolean = initialTurnPending.get() || !connected.get() || playbackOrResponseActive() ||
        searchInProgress.get() || boundaryArmed.get() || responseCreateRequested.get() ||
        liveVadKey.isNotEmpty()

    /** Safe fallback: true blocks microphone while replying. false allows barge-in. */
    fun setMicGuardEnabled(enabled: Boolean) {
        micGuard.set(enabled)
        if (enabled) {
            boundaryArmed.set(false)
            boundaryResponseId = ""
        }
        listener.onDiagnostic(
            if (enabled) "Полудуплекс: прерывание голосом выключено"
            else "Полнодуплекс: микрофон открыт, прерывания включены"
        )
    }

    /** Response generation + queued or still-audible speaker output + cooldown.
     * Not equivalent to response.done: that event can precede actual speaker playback.
     */
    private fun playbackOrResponseActive(): Boolean {
        val now = SystemClock.elapsedRealtime()
        return responseGenerating.get() || playbackWriting.get() ||
            playbackQueue.isNotEmpty() ||
            scheduledPlaybackUntilMs.get() + postSpeechGuardMs > now ||
            outputCooldownUntilMs.get() > now
    }

    private fun extendCooldown() {
        val until = maxOf(SystemClock.elapsedRealtime(), scheduledPlaybackUntilMs.get()) +
            postSpeechGuardMs
        outputCooldownUntilMs.updateAndGet { maxOf(it, until) }
    }
    @Volatile private var socket: WebSocket? = null
    @Volatile private var audioRecord: AudioRecord? = null
    @Volatile private var audioTrack: AudioTrack? = null
    @Volatile private var echoCanceler: AcousticEchoCanceler? = null

    init {
        connect()
    }

    private fun standardVadConfiguration(): JSONObject = JSONObject()
        .put("type", "server_vad")
        .put("threshold", 0.70)
        .put("prefix_padding_ms", 400)
        .put("silence_duration_ms", 650)
        .put("create_response", false)
        .put("interrupt_response", false)

    private fun connect() {
        val request = Request.Builder()
            .url("wss://api.openai.com/v1/realtime?model=$MODEL")
            .addHeader("Authorization", "Bearer $apiKey")
            .build()
        socket = client.newWebSocket(request, object : WebSocketListener() {
            override fun onOpen(webSocket: WebSocket, response: Response) {
                if (!active.get()) return
                listener.onStatus("Соединение установлено · настраиваю звук")
                val session = JSONObject()
                    .put("type", "realtime")
                    .put("model", MODEL)
                    .put("output_modalities", org.json.JSONArray().put("audio"))
                    .put("instructions",
                        "Ты $assistantName, домашний голосовой ассистент. Говори по-русски, " +
                        "естественно, коротко и по делу. Отвечай строго на заданный вопрос. " +
                        "Обычно достаточно одного-двух коротких предложений. Если ответ " +
                        "можно дать одним словом, дай одно слово. Не добавляй непрошенных " +
                        "подробностей и не предлагай новые темы или услуги. Не заканчивай " +
                        "ответ фразами «если хочешь, расскажу подробнее», «обращайся» " +
                        "и подобными. Если тебя явно просят объяснить подробно, " +
                        "отвечай развёрнуто. После ответа замолчи. Если собеседник " +
                        "просит остановиться, не произноси прощальные реплики. " +
                        "Не придумывай факты. Если не знаешь точно, так и скажи. " +
                        "Для цен, погоды, новостей и другой актуальной информации " +
                        "вызывай search_web, не выдумывай результаты. Выводи ссылки " +
                        "на экран, но не зачитывай адреса сайтов. Собеседником может " +
                        "быть ребёнок.")
                    .put("tools", org.json.JSONArray().put(JSONObject()
                        .put("type", "function")
                        .put("name", "search_web")
                        .put("description", "Find current, verifiable information online using OpenAI web search; use for prices, news, current events or live facts")
                        .put("parameters", JSONObject()
                            .put("type", "object")
                            .put("properties", JSONObject().put("query", JSONObject()
                                .put("type", "string")
                                .put("description", "Specific Russian search query with country/city if relevant")))
                            .put("required", org.json.JSONArray().put("query"))
                            .put("additionalProperties", false))))
                    .put("tool_choice", "auto")
                    .put("audio", JSONObject()
                        .put("input", JSONObject()
                            .put("format", JSONObject()
                                .put("type", "audio/pcm").put("rate", SAMPLE_RATE))
                            .put("transcription", JSONObject()
                                .put("model", "gpt-transcribe")
                                .put("language", "ru"))
                            // Documented Realtime noise filter runs before server VAD.
                            // Galaxy S8 is used as a room/far-field microphone.
                            .put("noise_reduction", JSONObject().put("type", "far_field"))
                            .put("turn_detection", if (sharedMic != null) JSONObject.NULL
                                else standardVadConfiguration()))
                        .put("output", JSONObject()
                            .put("format", JSONObject()
                                .put("type", "audio/pcm").put("rate", SAMPLE_RATE))
                            .put("voice", "marin")))
                webSocket.send(JSONObject().put("type", "session.update")
                    .put("session", session).toString())
            }

            override fun onMessage(webSocket: WebSocket, text: String) {
                if (!active.get()) return
                try {
                    val event = JSONObject(text)
                    when (event.optString("type")) {
                        "session.updated" -> {
                            listener.onDiagnostic(if (initialTurnPending.get())
                                "Realtime: первый вопрос будет завершён локальным Vosk; " +
                                "после подтверждения включится VAD=0.70"
                                else "Realtime: серверный VAD=0.70, far_field")
                            if (connected.compareAndSet(false, true)) startAudio()
                        }
                        "input_audio_buffer.speech_started" -> {
                            // Candidate only. Do not cancel, arm the boundary detector,
                            // or create a response on raw VAD: a chair squeak can trigger it.
                            val key = "user-${++userSequence}"
                            pendingUserTurns.addLast(key)
                            liveVadKey = key
                            vadStartedAt[key] = SystemClock.elapsedRealtime()
                            val duringOutput = playbackOrResponseActive()
                            vadPossiblyEcho[key] = duringOutput
                            listener.onUserSpeechStart(key, duringOutput)
                            if (!duringOutput) listener.onDiagnostic(
                                "VAD: звук обнаружен · сохраняю начало · жду текст")
                            // VAD alone is *never* permission to pause the assistant.
                            // We wait for streaming ASR to recognize a plausible
                            // user prefix distinct from the assistant's own words.

                        }
                        "input_audio_buffer.speech_stopped" -> {
                            val key = liveVadKey
                            if (key.isNotBlank()) {
                                val startedAt = vadStartedAt.remove(key)
                                if (startedAt != null) {
                                    vadDurationMs[key] = SystemClock.elapsedRealtime() - startedAt
                                }
                            }
                            liveVadKey = ""
                            if (earlyPendingKey == key) earlyPendingKey = ""
                            // Do not fill the UI log with repetitive echo VAD events.
                            if (!vadPossiblyEcho.getOrDefault(key, false)) {
                                listener.onDiagnostic("VAD: звук закончился · ожидаю расшифровку")
                            }
                        }
                        "input_audio_buffer.committed" -> {
                            val itemId = event.optString("item_id")
                            if (itemId.isNotBlank()) {
                                val key = if (pendingUserTurns.isEmpty())
                                    "user-${++userSequence}" else pendingUserTurns.removeFirst()
                                userKeysByItem[itemId] = key
                                if (initialTurnCommitRequested.compareAndSet(true, false)) {
                                    initialManualDurations[key] =
                                        maxOf(initialManualDurationMs.get(), 900L)
                                    initialTurnPending.set(false)
                                    listener.onDiagnostic(
                                        "Первый вопрос: сервер подтвердил фиксацию аудио ($itemId); " +
                                        "ожидаю расшифровку")
                                    // Subsequent turns use the existing echo/interrupt
                                    // guards with server VAD as before.
                                    webSocket.send(JSONObject().put("type", "session.update")
                                        .put("session", JSONObject().put("type", "realtime")
                                            .put("audio", JSONObject().put("input", JSONObject()
                                                .put("turn_detection", standardVadConfiguration()))))
                                        .toString())
                                }
                            }
                        }
                        "conversation.item.input_audio_transcription.delta" -> {
                            val itemId = event.optString("item_id")
                            val key = userKeysByItem[itemId]
                            val full = userPartialText.getOrPut(itemId) { StringBuilder() }
                                .append(event.optString("delta")).toString()
                            if (key != null) {
                                val isDuringOutput = vadPossiblyEcho[key] == true
                                if (!isDuringOutput || speechInputGuard.isPlausibleInterruptPrefix(
                                        full, SystemClock.elapsedRealtime())) {
                                    listener.onUserPartialText(key, full)
                                }
                                if (isDuringOutput) maybeArmEarlyFromPartial(key, full)
                            }
                        }
                        "conversation.item.input_audio_transcription.completed" -> {
                            val itemId = event.optString("item_id")
                            val key = userKeysByItem.remove(itemId)
                                ?: if (pendingUserTurns.isNotEmpty()) pendingUserTurns.removeFirst()
                                else "user-${++userSequence}"
                            val transcription = event.optString("transcript").trim()
                            val durationMs = vadDurationMs.remove(key)
                                ?: initialManualDurations.remove(key) ?: 0L
                            userPartialText.remove(itemId)
                            val stop = StopCommandDetector.isStopCommand(transcription, assistantName)
                            val duringOutput = vadPossiblyEcho.remove(key) ?: false
                            val verdict = speechInputGuard.classify(
                                transcription, durationMs, duringOutput, stop,
                                SystemClock.elapsedRealtime()
                            )
                            if (verdict != SpeechInputGuard.Verdict.ACCEPT) {
                                // Do not treat chair noise or playback echo as an
                                // interruption. Resume precisely where the
                                // provisional acoustic pause was taken.
                                releaseEarlyInterruption(key, true)
                                // A discarded VAD/ASR candidate is NOT a dialogue
                                // utterance. Remove its placeholder and any partial
                                // transcript; never display "echo ignored" as user text.
                                listener.onDiscardedUserTurn(key)
                                val now = SystemClock.elapsedRealtime()
                                if (verdict == SpeechInputGuard.Verdict.ECHO) {
                                    rejectedEchoEvents++
                                    if (now - lastEchoSummaryAtMs >= 20_000L) {
                                        listener.onDiagnostic("Фильтр эха: отброшено " +
                                            "$rejectedEchoEvents ложных срабатываний за период")
                                        rejectedEchoEvents = 0
                                        lastEchoSummaryAtMs = now
                                    }
                                } else if (now - lastNonEchoRejectionAtMs >= 15_000L) {
                                    listener.onDiagnostic("Шум не принят как запрос: $verdict")
                                    lastNonEchoRejectionAtMs = now
                                }
                                if (itemId.isNotBlank()) webSocket.send(JSONObject()
                                    .put("type", "conversation.item.delete")
                                    .put("item_id", itemId).toString())
                            } else {
                                listener.onUserText(key, transcription)
                                listener.onDiagnostic("Речь подтверждена (${durationMs} мс): " +
                                    transcription.take(140))
                                // STOP is a local control command, not a response.create.
                                // A new user turn supersedes all remaining parts of the old
                                // long answer, including during the gap between two parts.
                                synchronized(segmentLock) {
                                    segmentPlan = if (stop) null
                                        else SegmentedSpeechPlan.fromUserRequest(transcription, assistantName)
                                    segmentPlaybackCompletePending = false
                                    segmentRequested = false
                                    segmentCreatedForResponseId = ""
                                    segmentHadAudio = false
                                    segmentFinalText = ""
                                }
                                if (stop) {
                                    // An explicit STOP must never start a replacement reply,
                                    // not even if the user goes silent afterward.
                                    userTurnCommitted.set(false)
                                    if (responseCreateRequested.get()) cancelNextResponse.set(true)
                                    stoppedSearchResponses.add("stop")
                                    listener.onDiagnostic(
                                        "Локальная команда СТОП: ответ отменяется, " +
                                        "новый ответ не создавать. Распознано: ${transcription.take(100)}")
                                    if (itemId.isNotBlank()) webSocket.send(JSONObject()
                                        .put("type", "conversation.item.delete")
                                        .put("item_id", itemId).toString())
                                } else {
                                    stoppedSearchResponses.remove("stop")
                                    userTurnCommitted.set(true)
                                }
                                // A probable human voice may already have PAUSED the
                                // speaker while transcription continued. Validation
                                // turns that provisional pause into permanent cancel.
                                val alreadyHeld = earlyCandidateKey == key &&
                                    earlyPlaybackHeld.get()
                                if (alreadyHeld) {
                                    earlyGapArmed.set(false)
                                    val earlyId = earlyResponseId
                                    if (responseGenerating.get()) {
                                        webSocket.send(JSONObject()
                                            .put("type", "response.cancel").toString())
                                    }
                                    if (earlyId.isNotBlank() &&
                                        currentAudioResponseId == earlyId) {
                                        interruptLocalPlayback(webSocket, earlyId)
                                    } else {
                                        // The old response changed before ASR. Never
                                        // leave the shared AudioTrack paused forever.
                                        runCatching { audioTrack?.play() }
                                    }
                                    releaseEarlyInterruption(key, false)
                                    listener.onDiagnostic(
                                        "Раннее перебивание ПОДТВЕРЖДЕНО: старый звук " +
                                            "окончательно отменён")
                                } else {
                                    releaseEarlyInterruption(key, false)
                                }
                                // Confirmed but not early-paused: use the former
                                // acoustic-boundary algorithm as a fallback.
                                if (!alreadyHeld && playbackOrResponseActive() &&
                                    !micGuard.get()) {
                                    val responseId = currentAudioResponseId
                                    if (responseId.isNotBlank() &&
                                        responseId !in suppressedResponseIds) {
                                        boundaryResponseId = responseId
                                        boundaryDetector = AcousticBoundaryDetector()
                                        boundaryArmedAtMs = SystemClock.elapsedRealtime()
                                        boundaryArmed.set(true)
                                        listener.onDiagnostic(
                                            "Перебивание подтверждено: ищу акустическую паузу, максимум 1500 мс")
                                    } else if (responseGenerating.get()) {
                                        // No audible PCM yet; cancel generation immediately.
                                        webSocket.send(JSONObject().put("type", "response.cancel").toString())
                                        if (currentResponseId.isNotBlank()) {
                                            suppressedResponseIds.add(currentResponseId)
                                        }
                                        listener.onDiagnostic("Перебивание до начала звука")
                                    }
                                }
                                maybeRequestAnswer(webSocket)
                            }
                        }
                        "conversation.item.input_audio_transcription.failed" -> {
                            val itemId = event.optString("item_id")
                            val key = userKeysByItem.remove(itemId)
                                ?: if (pendingUserTurns.isNotEmpty()) pendingUserTurns.removeFirst()
                                else "user-${++userSequence}"
                            userPartialText.remove(itemId)
                            vadDurationMs.remove(key)
                            vadPossiblyEcho.remove(key)
                            releaseEarlyInterruption(key, true)
                            listener.onDiscardedUserTurn(key)
                            // Failed ASR must not create a visible dialogue turn.
                            if (itemId.isNotBlank()) webSocket.send(JSONObject()
                                .put("type", "conversation.item.delete")
                                .put("item_id", itemId).toString())
                        }
                        "response.created" -> {
                            responseCreateRequested.set(false)
                            responseGenerating.set(true)
                            val responseId = event.optJSONObject("response")?.optString("id")
                                .orEmpty().ifBlank { "response-${++responseSequence}" }
                            currentResponseId = responseId
                            currentAudioResponseId = ""
                            currentAudioItemId = ""
                            transcriptByResponse[responseId] = StringBuilder()
                            synchronized(segmentLock) {
                                if (segmentRequested && segmentPlan != null) {
                                    segmentCreatedForResponseId = responseId
                                    segmentHadAudio = false
                                    segmentFinalText = ""
                                }
                            }
                            if (cancelNextResponse.getAndSet(false)) {
                                suppressedResponseIds.add(responseId)
                                webSocket.send(JSONObject().put("type", "response.cancel").toString())
                                listener.onDiagnostic("Опоздавший ответ отменён по команде СТОП")
                            }
                            if (responseId !in suppressedResponseIds) listener.onAssistantStart(responseId)
                            if (responseId !in suppressedResponseIds) {
                                listener.onStatus("$assistantName отвечает…")
                                listener.onDiagnostic("Realtime: формирование ответа")
                            }
                        }
                        "response.output_audio.delta" -> {
                            val id = event.optString("response_id")
                            if (id !in suppressedResponseIds) {
                                val encoded = event.optString("delta")
                                if (encoded.isNotEmpty()) {
                                    if (currentAudioResponseId != id) {
                                        currentAudioResponseId = id
                                        responsePlaybackHeadStart = -1L
                                    }
                                    currentAudioItemId = event.optString("item_id")
                                    currentAudioContentIndex = event.optInt("content_index", 0)
                                    val bytes = Base64.decode(encoded, Base64.DEFAULT)
                                    synchronized(segmentLock) {
                                        if (id == segmentCreatedForResponseId) segmentHadAudio = true
                                    }
                                    val now = SystemClock.elapsedRealtime()
                                    val end = maxOf(now, scheduledPlaybackUntilMs.get()) +
                                        bytes.size / 48L // PCM16 mono at 24kHz = 48 bytes/ms
                                    scheduledPlaybackUntilMs.set(end)
                                    val chunk = AudioChunk(id, bytes)
                                    // Never discard an old, not-yet-played chunk just to fit
                                    // newer speech. Backpressure pauses this socket reader
                                    // until the audio thread frees capacity. See enqueueAudio.
                                    enqueueAudio(chunk)
                                }
                            }
                        }
                        "response.output_audio.done" -> {
                            if (event.optString("response_id") !in suppressedResponseIds) {
                                extendCooldown()
                                listener.onDiagnostic("Realtime: звук ответа получен")
                            }
                        }
                        "response.output_audio_transcript.delta" -> {
                            val id = event.optString("response_id").ifBlank { currentResponseId }
                            val builder = transcriptByResponse.getOrPut(id) { StringBuilder() }
                            builder.append(event.optString("delta"))
                            speechInputGuard.noteAssistant(id, builder.toString(),
                                SystemClock.elapsedRealtime())
                            // The transcript of a segmented answer is deliberately
                            // withheld until the matching audio part reaches the speaker.
                            val isSegment = synchronized(segmentLock) {
                                id == segmentCreatedForResponseId && segmentPlan != null
                            }
                            if (!isSegment) listener.onAssistantText(id, builder.toString(), false)
                        }
                        "response.output_audio_transcript.done" -> {
                            val id = event.optString("response_id").ifBlank { currentResponseId }
                            val finalText = event.optString("transcript")
                            if (finalText.isNotBlank()) {
                                transcriptByResponse[id] = StringBuilder(finalText)
                                speechInputGuard.noteAssistant(id, finalText,
                                    SystemClock.elapsedRealtime())
                                val isSegment = synchronized(segmentLock) {
                                    if (id == segmentCreatedForResponseId && segmentPlan != null) {
                                        segmentFinalText = finalText
                                        true
                                    } else false
                                }
                                if (!isSegment) listener.onAssistantText(id, finalText, true)
                            }
                        }
                        "response.done" -> {
                            val response = event.optJSONObject("response")
                            val id = response?.optString("id").orEmpty().ifBlank { currentResponseId }
                            val status = response?.optString("status").orEmpty()
                            responseGenerating.set(false)
                            responseCreateRequested.set(false)
                            if (id !in suppressedResponseIds) extendCooldown()
                            val transcript = transcriptByResponse.remove(id)?.toString().orEmpty()
                            val segmented = synchronized(segmentLock) {
                                if (id == segmentCreatedForResponseId && segmentPlan != null &&
                                    id !in suppressedResponseIds && status == "completed") {
                                    if (segmentFinalText.isBlank()) segmentFinalText = transcript
                                    segmentPlaybackCompletePending = true
                                    true
                                } else if (id == segmentCreatedForResponseId) {
                                    segmentPlan = null
                                    segmentPlaybackCompletePending = false
                                    segmentRequested = false
                                    segmentCreatedForResponseId = ""
                                    false
                                } else false
                            }
                            if (!segmented && id !in suppressedResponseIds && transcript.isNotBlank()) {
                                listener.onAssistantText(id, transcript, true)
                            }
                            listener.onDiagnostic("Realtime: ответ $status; аудиоочередь пик " +
                                "$maxObservedQueueDepth/150, ожиданий $queueBackpressureEvents")
                            // A tool invocation is a special non-audio response item.
                            // Execute it ONCE after response.done, using the complete arguments.
                            val items = response?.optJSONArray("output") ?: org.json.JSONArray()
                            for (i in 0 until items.length()) {
                                val item = items.optJSONObject(i) ?: continue
                                if (id !in suppressedResponseIds &&
                                    item.optString("type") == "function_call" &&
                                    item.optString("name") == "search_web") {
                                    val callId = item.optString("call_id")
                                    if (callId.isNotBlank() && processedFunctionCalls.add(callId)) {
                                        val args = runCatching {
                                            JSONObject(item.optString("arguments"))
                                        }.getOrElse { JSONObject() }
                                        startSearch(webSocket, callId, args.optString("query"))
                                    }
                                }
                            }
                            maybeRequestAnswer(webSocket)
                        }
                        "conversation.item.truncated" -> {
                            listener.onDiagnostic("Realtime: неуслышанный хвост ответа исключён из истории")
                        }
                        "error" -> {
                            val details = event.optJSONObject("error")
                            val msg = details?.optString("message")?.take(240)
                                ?: "Ошибка Realtime API"
                            // A late response.cancel or truncate can produce a recoverable
                            // error event; do not destroy an otherwise healthy conversation.
                            listener.onDiagnostic("Realtime API: $msg", true)
                        }
                    }
                } catch (error: Exception) {
                    finish("Ошибка обработки данных: ${error.message}")
                }
            }

            override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                // Do not include headers or API key in diagnostic messages.
                val status = response?.code?.let { "HTTP $it" }
                finish("Сбой подключения: ${status ?: t.javaClass.simpleName}")
            }

            override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                finish("Соединение закрыто ($code)")
            }
        })
    }

    /** Start answer only once the committed user turn can be handled. */
    private fun maybeRequestAnswer(ws: WebSocket) {
        if (!active.get() || !connected.get() || !userTurnCommitted.get() ||
            searchInProgress.get() || responseGenerating.get() ||
            responseCreateRequested.get() || boundaryArmed.get() ||
            earlyGapArmed.get() || earlyPlaybackHeld.get() ||
            playbackQueue.isNotEmpty() || playbackWriting.get() ||
            SystemClock.elapsedRealtime() < scheduledPlaybackUntilMs.get()) return
        if (userTurnCommitted.compareAndSet(true, false)) {
            val plan = synchronized(segmentLock) { segmentPlan }
            if (plan != null) {
                requestNextSegment(ws)
            } else if (responseCreateRequested.compareAndSet(false, true)) {
                listener.onDiagnostic("Realtime: создаю обычный ответ")
                if (!ws.send(JSONObject().put("type", "response.create").toString())) {
                    responseCreateRequested.set(false)
                    listener.onDiagnostic("Не удалось запросить ответ", true)
                }
            }
        }
    }

    /** Called at most once per segment, only when no generation is in progress. */
    private fun requestNextSegment(ws: WebSocket) {
        synchronized(segmentLock) {
            val plan = segmentPlan ?: return
            if (segmentRequested || !active.get() || !connected.get() ||
                responseGenerating.get() || responseCreateRequested.get() ||
                boundaryArmed.get() || earlyGapArmed.get() ||
                earlyPlaybackHeld.get()) return
            if (!responseCreateRequested.compareAndSet(false, true)) return
            segmentRequested = true
            segmentPlaybackCompletePending = false
            segmentCreatedForResponseId = ""
            segmentHadAudio = false
            segmentFinalText = ""
            val note = "${plan.label()}: часть ${plan.partNumber()}/${plan.totalParts()}"
            listener.onStatus(note)
            listener.onDiagnostic("Порционная генерация → $note")
            val msg = JSONObject().put("type", "response.create")
                .put("response", JSONObject().put("instructions", plan.instructions()))
                .toString()
            if (!ws.send(msg)) {
                responseCreateRequested.set(false)
                segmentRequested = false
                segmentPlan = null
                listener.onDiagnostic("Не удалось запросить следующую часть", true)
            }
        }
    }

    /** Do not request new PCM until the last response is COMPLETED and
     * AudioTrack has actually PLAYED its last submitted sample.
     */
    private fun maybeAdvanceSegment(ws: WebSocket, track: AudioTrack) {
        synchronized(segmentLock) {
            val plan = segmentPlan ?: return
            if (!segmentPlaybackCompletePending || !segmentRequested ||
                responseGenerating.get() || playbackWriting.get() ||
                playbackQueue.isNotEmpty() || boundaryArmed.get() ||
                earlyGapArmed.get() || earlyPlaybackHeld.get()) return
            val head = track.playbackHeadPosition.toLong() and 0xffffffffL
            val played = (head - playbackHeadBase) and 0xffffffffL
            val remaining = totalFramesWritten - played
            // 10ms tolerance for platform-specific playback head granularity.
            if (remaining > 240L) return
            segmentPlaybackCompletePending = false
            val responseId = segmentCreatedForResponseId
            val transcript = segmentFinalText
            val hadAudio = segmentHadAudio
            segmentRequested = false
            segmentCreatedForResponseId = ""
            segmentFinalText = ""
            if (responseId.isNotBlank() && transcript.isNotBlank()) {
                listener.onAssistantText(responseId, transcript, true)
            }
            if (!hadAudio) {
                segmentPlan = null
                listener.onDiagnostic("Порция без аудио: останавливаю серию", true)
                return
            }
            if (plan.advance()) {
                listener.onDiagnostic("Аудио проиграно полностью; разрешаю следующую часть")
                requestNextSegment(ws)
            } else {
                segmentPlan = null
                listener.onDiagnostic("Все ${plan.totalParts()} частей проиграны")
            }
        }
    }

    private fun startSearch(ws: WebSocket, callId: String, query: String) {
        if (!searchInProgress.compareAndSet(false, true)) {
            sendToolOutput(ws, callId, "Поиск уже выполняется. Повтори запрос позднее.")
            return
        }
        listener.onStatus("Ищу информацию в интернете…")
        listener.onDiagnostic("Web Search: ${query.take(140)}")
        Thread({
            val output = try {
                val result = WebSearchClient(apiKey).search(query)
                if (active.get()) {
                    listener.onDiagnostic("Web Search: ответ получен, источников: ${result.sources.size}")
                    result.sources.forEach { listener.onSearchSource(it.title, it.url) }
                }
                result.toolOutput()
            } catch (e: Exception) {
                val reason = e.message.orEmpty().take(180)
                if (active.get()) listener.onDiagnostic("Web Search: $reason", true)
                JSONObject().put("error", "Не удалось надёжно выполнить интернет-поиск: $reason").toString()
            }
            if (active.get()) {
                sendToolOutput(ws, callId, output)
                searchInProgress.set(false)
                // An explicit STOP also cancels any speech planned after an ongoing search.
                if ("stop" in stoppedSearchResponses) {
                    listener.onDiagnostic("Поиск завершился, но озвучивание отменено командой СТОП")
                } else {
                    // Tool responses are not user audio turns, so create directly.
                    responseCreateRequested.set(true)
                    if (!ws.send(JSONObject().put("type", "response.create").toString())) {
                        responseCreateRequested.set(false)
                    }
                }
            } else {
                searchInProgress.set(false)
            }
        }, "CassandraWebSearch").start()
    }

    private fun sendToolOutput(ws: WebSocket, callId: String, output: String) {
        ws.send(JSONObject().put("type", "conversation.item.create")
            .put("item", JSONObject().put("type", "function_call_output")
                .put("call_id", callId).put("output", output)).toString())
    }

    /** Pause-based, *not word-aligned*, barge-in. The server keeps generating
     * until this point, but text/PCM have no per-word timestamp correspondence.
     */
    private fun endAtAcousticBoundary(track: AudioTrack, responseId: String,
                                      decision: AcousticBoundaryDetector.Result) {
        if (!boundaryArmed.compareAndSet(true, false) || boundaryResponseId != responseId) return
        boundaryResponseId = ""
        val targetFrames = totalFramesWritten
        // Wait for the exact submitted PCM boundary to reach the hardware playback
        // cursor, rather than fading based on an arbitrary number of milliseconds.
        val deadline = SystemClock.elapsedRealtime() + 800L // hardware drain guard
        while (active.get() && SystemClock.elapsedRealtime() < deadline) {
            val head = track.playbackHeadPosition.toLong() and 0xffffffffL
            if (((head - playbackHeadBase) and 0xffffffffL) >= targetFrames) break
            Thread.sleep(10)
        }
        val ws = socket ?: return
        if (responseGenerating.get()) {
            ws.send(JSONObject().put("type", "response.cancel").toString())
        }
        if (decision == AcousticBoundaryDetector.Result.SAFETY_STOP) {
            // Safety fallback only: fade the currently playing track briefly.
            // A genuine acoustic gap is stopped immediately without fading.
            for (step in 5 downTo 0) {
                runCatching { track.setVolume(step / 5f) }
                Thread.sleep(12)
            }
        }
        interruptLocalPlayback(ws, responseId)
        runCatching { track.setVolume(1f) }
        listener.onDiagnostic(if (decision == AcousticBoundaryDetector.Result.ACOUSTIC_GAP)
            "Перебивание: акустическая пауза найдена (не гарантирует границу слова)"
            else "Перебивание: защитная остановка, пауза не найдена", 
            decision == AcousticBoundaryDetector.Result.SAFETY_STOP)
        maybeRequestAnswer(ws)
    }

    /**
     * For WebSocket audio the Android device, not OpenAI, owns playback.
     * The server cancels in-progress response on VAD if interrupt_response=true;
     * we must also stop local AudioTrack and truncate unplayed assistant audio.
     *
     * Playback head position is used for approximate heard duration; it is
     * much better than measuring generated or queued bytes, but may still
     * differ from actual audible sound due to device / wired output latency.
     */
    private fun interruptLocalPlayback(ws: WebSocket, responseId: String) {
        // Don't flush or truncate a NEW reply if an old stop callback arrived late.
        if (currentAudioResponseId != responseId) return
        val itemId = currentAudioItemId
        if (responseId.isBlank() || responseId in suppressedResponseIds) return
        suppressedResponseIds.add(responseId)
        var playedMs = 0L
        synchronized(playbackGuard) {
            val track = audioTrack
            if (track != null && responsePlaybackHeadStart >= 0L) {
                val nowFrames = track.playbackHeadPosition.toLong() and 0xffffffffL
                playedMs = ((nowFrames - responsePlaybackHeadStart) and 0xffffffffL) *
                    1000L / SAMPLE_RATE
            }
            playbackQueue.clear()
            track?.let {
                runCatching { it.pause() }
                runCatching { it.flush() }
                runCatching { it.play() }
            }
            scheduledPlaybackUntilMs.set(0L)
            outputCooldownUntilMs.set(0L)
            totalFramesWritten = 0L
            playbackHeadBase = (track?.playbackHeadPosition ?: 0).toLong() and 0xffffffffL
        }
        listener.onDiagnostic("Локальный звук остановлен: прерывание (~${playedMs} мс услышано)")
        if (itemId.isNotBlank()) {
            ws.send(JSONObject()
                .put("type", "conversation.item.truncate")
                .put("item_id", itemId)
                .put("content_index", currentAudioContentIndex)
                .put("audio_end_ms", playedMs.coerceAtLeast(0L))
                .toString())
        } else {
            listener.onDiagnostic("ID аудиофрагмента ещё неизвестен: усечение не отправлено", true)
        }
    }

    private fun routeName(device: AudioDeviceInfo?): String = when (device?.type) {
        AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> "основной динамик"
        AudioDeviceInfo.TYPE_BUILTIN_EARPIECE -> "разговорный динамик"
        AudioDeviceInfo.TYPE_WIRED_HEADPHONES -> "проводные наушники / колонки 3,5 мм"
        AudioDeviceInfo.TYPE_WIRED_HEADSET -> "проводная гарнитура 3,5 мм"
        AudioDeviceInfo.TYPE_LINE_ANALOG -> "аналоговый линейный выход"
        AudioDeviceInfo.TYPE_BUILTIN_MIC -> "встроенный микрофон"
        AudioDeviceInfo.TYPE_BLUETOOTH_A2DP -> "Bluetooth A2DP"
        AudioDeviceInfo.TYPE_BLUETOOTH_SCO -> "Bluetooth SCO"
        else -> if (device == null) "маршрут ещё не определён" else "другое аудиоустройство (тип=${device.type})"
    }

    private fun preferredWiredOutput(manager: AudioManager): AudioDeviceInfo? =
        manager.getDevices(AudioManager.GET_DEVICES_OUTPUTS).firstOrNull {
            it.isSink && (it.type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES ||
                it.type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
                it.type == AudioDeviceInfo.TYPE_LINE_ANALOG)
        }

    /**
     * Samsung Galaxy S8 / Android 9: speakerphone takes precedence over the
     * usual headset output. Use the built-in loudspeaker ONLY without a wired
     * audio output, and request the wired output explicitly when connected.
     * Actual routing is reported separately by AudioTrack routing callback.
     */
    private fun updateOutputRoute(reason: String) {
        synchronized(audioRouteLock) {
            if (!active.get()) return
            val manager = audioManager ?: return
            val track = audioTrack ?: return
            val wired = preferredWiredOutput(manager)
            val oldPreferredId = track.preferredDevice?.id
            val wasSpeaker = manager.isSpeakerphoneOn
            if (wired != null) {
                // Speakerphone mode can prevent Android from selecting the jack.
                if (wasSpeaker) manager.isSpeakerphoneOn = false
                if (oldPreferredId != wired.id) {
                    val accepted = track.setPreferredDevice(wired)
                    listener.onDiagnostic(
                        "Проводной выход запрошен: ${routeName(wired)}; " +
                            "запрос=${if (accepted) "принят" else "отклонён"}", !accepted
                    )
                }
            } else {
                if (track.preferredDevice != null) track.setPreferredDevice(null)
                if (!manager.isSpeakerphoneOn) manager.isSpeakerphoneOn = true
            }
            val newMode = if (wired != null) "проводной 3,5 мм" else "основной динамик телефона"
            if (wasSpeaker != manager.isSpeakerphoneOn ||
                (wired != null && oldPreferredId != wired.id) ||
                (wired == null && oldPreferredId != null) || reason == "запуск") {
                listener.onDiagnostic("Аудиовыход ($reason): $newMode; " +
                    "громкая связь=${if (manager.isSpeakerphoneOn) "ВКЛ" else "ВЫКЛ"}")
            }
        }
    }

    private fun startAudio() {
        if (!active.get()) return
        if (ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            finish("Нет разрешения на микрофон")
            return
        }
        try {
            // Use Android's voice-call audio path for hardware/software AEC.
            // USAGE_MEDIA was preventing the platform from associating playback
            // with the communication stream on some devices.
            val manager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
            audioManager = manager
            previousAudioMode = manager.mode
            previousSpeakerphoneOn = manager.isSpeakerphoneOn
            manager.mode = AudioManager.MODE_IN_COMMUNICATION
            listener.onDiagnostic(
                "Аудиорежим: " +
                    (if (manager.mode == AudioManager.MODE_IN_COMMUNICATION)
                        "MODE_IN_COMMUNICATION" else "${manager.mode} (проверь!)")
            )
            // When woken by Vosk, reuse its uninterrupted AudioRecord. The
            // Realtime client must NEVER open a competing microphone stream.
            val sharedSessionId = sharedMic?.audioSessionId ?: 0
            if (sharedMic != null) {
                require(sharedMic.active && sharedSessionId != 0) {
                    "Непрерывный захват микрофона недоступен"
                }
                // Prefer AEC that was attached BEFORE startRecording(). If a
                // device refused early creation, retry after enabling the call mode.
                if (!sharedMic.aecEnabled && AcousticEchoCanceler.isAvailable()) {
                    echoCanceler = AcousticEchoCanceler.create(sharedSessionId)?.apply {
                        enabled = true
                    }
                }
                listener.onDiagnostic(
                    "Общий микрофон Vosk/Realtime, AEC=" +
                        (if (sharedMic.aecEnabled) "включён с начала записи"
                         else if (echoCanceler?.enabled == true) "включён при подключении"
                         else "не активен")
                )
            } else {
                // Fallback for stand-alone / manual testing of Realtime.
                val minRecord = AudioRecord.getMinBufferSize(
                    SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
                )
                require(minRecord > 0) { "Не поддерживается запись PCM 24 кГц" }
                val recorder = AudioRecord(
                    MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                    SAMPLE_RATE,
                    AudioFormat.CHANNEL_IN_MONO,
                    AudioFormat.ENCODING_PCM_16BIT,
                    maxOf(minRecord * 2, 8192)
                )
                require(recorder.state == AudioRecord.STATE_INITIALIZED) {
                    recorder.release()
                    "Не удалось открыть микрофон"
                }
                audioRecord = recorder
                val aecAvailable = AcousticEchoCanceler.isAvailable()
                if (aecAvailable) {
                    echoCanceler = AcousticEchoCanceler.create(recorder.audioSessionId)?.apply {
                        enabled = true
                    }
                }
                listener.onDiagnostic(
                    "AEC: устройство=${if (aecAvailable) "поддерживает" else "не поддерживает"}; " +
                        "обработка=${if (echoCanceler?.enabled == true) "включена" else "не активна"}"
                )
            }
            val minPlayback = AudioTrack.getMinBufferSize(
                SAMPLE_RATE, AudioFormat.CHANNEL_OUT_MONO, AudioFormat.ENCODING_PCM_16BIT
            )
            require(minPlayback > 0) { "Не поддерживается воспроизведение PCM 24 кГц" }
            val track = AudioTrack(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
                    .build(),
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(SAMPLE_RATE)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_MONO)
                    .build(),
                maxOf(minPlayback * 2, 8192),
                AudioTrack.MODE_STREAM,
                AudioManager.AUDIO_SESSION_ID_GENERATE
            )
            require(track.state == AudioTrack.STATE_INITIALIZED) {
                track.release()
                "Не удалось открыть динамик"
            }
            audioTrack = track
            // Select the wired jack when present, otherwise the main loudspeaker.
            // Do this before playback starts; avoid needless route resets.
            updateOutputRoute("запуск")
            val routingListener = AudioRouting.OnRoutingChangedListener { routing ->
                if (active.get()) {
                    val actual = (routing as? AudioTrack)?.routedDevice
                    listener.onDiagnostic("Фактический аудиовыход: ${routeName(actual)}")
                }
            }
            audioRoutingListener = routingListener
            track.addOnRoutingChangedListener(routingListener, Handler(Looper.getMainLooper()))
            track.play()
            playbackHeadBase = track.playbackHeadPosition.toLong() and 0xffffffffL
            totalFramesWritten = 0L
            val localRecorder = audioRecord
            if (sharedMic == null) {
                val recorder = requireNotNull(localRecorder)
                recorder.startRecording()
                if (recorder.recordingState != AudioRecord.RECORDSTATE_RECORDING) {
                    throw IllegalStateException("Микрофон не начал запись")
                }
                Thread({ captureLoop(recorder) }, "CassandraRealtimeMic").start()
            } else {
                // Attach ONLY after session.updated and output routing/AEC setup.
                // WakeAudioCapture flushes the cached wake phrase and the entire
                // question first, then forwards subsequent frames in strict order.
                sharedMic.attachRealtime(
                    consumer = { pcm16k -> sendSharedMicrophoneAudio(pcm16k) },
                    onBufferedAudioSent = { fragments ->
                        if (active.get()) {
                            listener.onStatus("Буфер (${fragments} фрагм.) отправлен · " +
                                "ожидаю окончание фразы")
                            listener.onDiagnostic(
                                "Handoff: ${fragments} PCM-фрагментов поставлены в WebSocket; " +
                                "ожидаю окончание первой фразы по Vosk (не серверный VAD)"
                            )
                        }
                    },
                    onInitialUtteranceEnd = { durationMs ->
                        if (active.get() && initialTurnPending.get() &&
                            initialTurnCommitRequested.compareAndSet(false, true)) {
                            initialManualDurationMs.set(maxOf(durationMs, 900L))
                            val ws = socket
                            val ok = ws?.send(JSONObject()
                                .put("type", "input_audio_buffer.commit").toString()) ?: false
                            if (ok) {
                                listener.onStatus("Первый вопрос передан на распознавание")
                                listener.onDiagnostic(
                                    "Vosk зафиксировал конец первой реплики; " +
                                    "отправлена команда commit, жду подтверждение OpenAI")
                                Handler(Looper.getMainLooper()).postDelayed({
                                    if (active.get() && initialTurnCommitRequested.get()) {
                                        finish("Сервер не подтвердил обработку первого вопроса " +
                                            "за 8 секунд после commit")
                                    }
                                }, 8_000L)
                            } else finish("Не удалось передать команду обработки первого вопроса")
                        }
                    }
                )
            }
            Thread({ playLoop(track) }, "CassandraRealtimeSpeaker").start()
            listener.onDiagnostic("Режим вывода: VOICE_COMMUNICATION (не MUSIC)")
            listener.onDiagnostic("Фактический аудиовыход: ${routeName(track.routedDevice)}")
            listener.onDiagnostic("Фактический аудиовход: " +
                (audioRecord?.let { routeName(it.routedDevice) } ?: "общий микрофон Vosk"))
            // React to hot-plugging of 3.5-mm audio after the session starts.
            val deviceCallback = object : AudioDeviceCallback() {
                override fun onAudioDevicesAdded(addedDevices: Array<out AudioDeviceInfo>) {
                    if (active.get()) updateOutputRoute("подключение устройства")
                }
                override fun onAudioDevicesRemoved(removedDevices: Array<out AudioDeviceInfo>) {
                    if (active.get()) updateOutputRoute("отключение устройства")
                }
            }
            audioDeviceCallback = deviceCallback
            manager.registerAudioDeviceCallback(deviceCallback, Handler(Looper.getMainLooper()))
            // Close the race if the plug was inserted between initial selection
            // and installing the device callback.
            updateOutputRoute("проверка подключения")
            listener.onReady()
        } catch (error: Exception) {
            finish("Ошибка аудиоустройства: ${error.message}")
        }
    }

    /** Preserve every received PCM fragment in playback order.
     * The WebSocket reader is intentionally backpressured when the audio device
     * cannot keep up. A prolonged stall terminates the session with a visible
     * error instead of silently losing part of a spoken sentence.
     */
    private fun enqueueAudio(chunk: AudioChunk): Boolean {
        val started = SystemClock.elapsedRealtime()
        var wasFull = false
        while (active.get() && chunk.responseId !in suppressedResponseIds) {
            val enqueued = try {
                playbackQueue.offer(chunk, 100L, TimeUnit.MILLISECONDS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                finish("Прерван поток получения звука")
                return false
            }
            if (enqueued) {
                maxObservedQueueDepth = maxOf(maxObservedQueueDepth, playbackQueue.size)
                if (wasFull) {
                    listener.onDiagnostic(
                        "Аудиобуфер: место освободилось, задержка ${SystemClock.elapsedRealtime() - started} мс"
                    )
                }
                return true
            }
            if (!wasFull) {
                wasFull = true
                queueBackpressureEvents++
                listener.onDiagnostic(
                    "Аудиобуфер 150/150: ожидаю воспроизведения; старые фрагменты не удаляю",
                    true
                )
            }
            if (earlyPlaybackHeld.get() &&
                SystemClock.elapsedRealtime() - started >= 1900L) {
                // Realtime has no documented pause/resume generation command.
                // Prefer an audible (diagnosed) fallback to destroying the
                // WebSocket session while a provisional ASR is still pending.
                val key = earlyCandidateKey
                releaseEarlyInterruption(key, true)
                listener.onDiagnostic("Аудиоочередь: вынуждено снята пробная пауза " +
                    "ради сохранения звука; ожидаю полный ASR", true)
            }
            if (SystemClock.elapsedRealtime() - started >= 5000L) {
                // Fail visibly instead of corrupting a sentence. This is a
                // protective timeout, not a deliberate audio drop strategy.
                finish("Аудиовывод не успевает: очередь заполнена более 5 секунд")
                return false
            }
        }
        return false
    }

    /** Send 16 kHz PCM from the SINGLE microphone after resampling to 24 kHz.
     * Waiting briefly for the socket queue prevents silently dropping speech
     * in a burst after a slow API connection. A failed send ends the session.
     */
    private fun sendSharedMicrophoneAudio(pcm16k: ByteArray) {
        if (!active.get() || !connected.get()) return
        val ws = socket ?: return
        val pcm24k = Pcm16Resampler.from16kTo24k(pcm16k)
        val silent = micGuard.get() && playbackOrResponseActive()
        if (silent) pcm24k.fill(0)
        val started = SystemClock.elapsedRealtime()
        while (active.get() && ws.queueSize() > MAX_QUEUE_BYTES) {
            if (SystemClock.elapsedRealtime() - started > 10_000L) {
                finish("Сеть не успевает принимать микрофон: очередь WebSocket переполнена")
                return
            }
            Thread.sleep(15)
        }
        if (!active.get()) return
        val sent = ws.send(JSONObject()
            .put("type", "input_audio_buffer.append")
            .put("audio", Base64.encodeToString(pcm24k, Base64.NO_WRAP))
            .toString())
        if (!sent && active.get()) finish("Не удалось отправить запись микрофона")
    }

    private fun captureLoop(recorder: AudioRecord) {
        Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
        val buffer = ByteArray(2400) // 50 ms, PCM16 mono at 24 kHz.
        var wasGuarded = false
        try {
            while (active.get() && connected.get()) {
                val read = recorder.read(buffer, 0, buffer.size)
                if (read > 0) {
                    // Half-duplex: we keep recording, but send SILENCE to the API while
                    // assistant is generating and its PCM output is audible/pending.
                    // Silence also lets the server-side VAD exit any accidental speech state.
                    val silent = micGuard.get() && playbackOrResponseActive()
                    if (!silent && wasGuarded) {
                        listener.onStatus("Слушаю следующий вопрос…")
                        listener.onDiagnostic("Микрофон снова принимает речь")
                    }
                    wasGuarded = silent
                    val ws = socket ?: break
                    if (ws.queueSize() <= MAX_QUEUE_BYTES) {
                        val data = if (silent) {
                            // Exactly match the amount of mic samples read.
                            Base64.encodeToString(silenceFrame, 0, read, Base64.NO_WRAP)
                        } else {
                            Base64.encodeToString(buffer, 0, read, Base64.NO_WRAP)
                        }
                        ws.send(JSONObject().put("type", "input_audio_buffer.append")
                            .put("audio", data).toString())
                    }
                } else if (read < 0) {
                    throw IllegalStateException("AudioRecord error $read")
                }
            }
        } catch (error: Exception) {
            if (active.get()) finish("Микрофон: ${error.message}")
        } finally {
            runCatching { recorder.stop() }
            runCatching { recorder.release() }
            if (audioRecord === recorder) audioRecord = null
        }
    }

    /**
     * The raw VAD is not enough to pause audio; that would pause the speaker
     * on its own echo. Wait for streaming ASR to identify a plausible prefix.
     * This is a heuristic: if ASR only delivers a final result, normal
     * confirmed-transcript barge-in remains as the fallback.
     */
    private fun maybeArmEarlyFromPartial(key: String, partial: String) {
        if (!active.get() || micGuard.get() || liveVadKey != key ||
            vadPossiblyEcho[key] != true || earlyPendingKey.isNotEmpty() ||
            earlyCandidateKey.isNotEmpty() || earlyPlaybackHeld.get() ||
            boundaryArmed.get() ||
            !speechInputGuard.isPlausibleInterruptPrefix(
                partial, SystemClock.elapsedRealtime())) return
        earlyPendingKey = key
        val ageMs = SystemClock.elapsedRealtime() - (vadStartedAt[key] ?: 0L)
        earlyHandler.postDelayed({
            if (earlyPendingKey == key) earlyPendingKey = ""
            if (active.get() && !micGuard.get() && liveVadKey == key &&
                !boundaryArmed.get() && earlyCandidateKey.isEmpty() &&
                !earlyPlaybackHeld.get() && currentAudioResponseId.isNotBlank() &&
                (playbackWriting.get() || playbackQueue.isNotEmpty() ||
                    (SystemClock.elapsedRealtime() < scheduledPlaybackUntilMs.get() &&
                        responseGenerating.get()))) {
                earlyCandidateKey = key
                earlyResponseId = currentAudioResponseId
                earlyDetector = AcousticBoundaryDetector()
                earlyGapArmed.set(true)
                listener.onDiagnostic("Раннее перебивание: подтверждён " +
                    "речевой фрагмент; ищу паузу в ответе")
                earlyHandler.postDelayed({
                    if (active.get() && earlyCandidateKey == key) {
                        releaseEarlyInterruption(key, true)
                        listener.onDiagnostic("Раннее перебивание: " +
                            "нет полного ASR, ответ продолжен", true)
                    }
                }, earlyTranscriptWatchdogMs)
            }
        }, (earlyMinimumVADMs - ageMs).coerceAtLeast(0L))
    }

    /** Dispose of the provisional pause for this ASR item. If rejected,
     * replay only the not-yet-heard PCM, preserving the queued response.
     * For confirmed speech, interruptLocalPlayback has flushed it already.
     */
    private fun releaseEarlyInterruption(key: String, resume: Boolean) {
        // Serialize with the playback writer: otherwise a late ASR result
        // may resume the track *before* the writer calls pause(), leaving
        // it stuck in a paused state indefinitely.
        var resumed = false
        synchronized(playbackGuard) {
            if (key != earlyCandidateKey) return
            earlyGapArmed.set(false)
            earlyCandidateKey = ""
            earlyResponseId = ""
            val wasHeld = earlyPlaybackHeld.getAndSet(false)
            if (wasHeld && resume) {
                runCatching { audioTrack?.play() }
                resumed = true
            }
        }
        if (resumed) {
            listener.onDiagnostic("Раннее перебивание отклонено: звук продолжен с паузы")
        }
    }

    private fun playLoop(track: AudioTrack) {
        Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
        // A chunk may be only partly submitted when a tentative interruption
        // pauses the track. Keep the exact chunk + byte offset until resumed.
        // Never discard its unplayed tail or block a network callback on this.
        var pending: AudioChunk? = null
        var offset = 0
        try {
            while (active.get()) {
                if (earlyPlaybackHeld.get()) {
                    // CRITICAL: do not own playbackGuard while paused. The
                    // WebSocket ASR callback needs that lock to flush or resume.
                    Thread.sleep(12)
                    continue
                }
                if (pending == null) {
                    pending = playbackQueue.poll(80, TimeUnit.MILLISECONDS)
                    offset = 0
                    if (pending == null) {
                        socket?.let { maybeAdvanceSegment(it, track) }
                        val armedId = boundaryResponseId
                        if (boundaryArmed.get() && armedId.isNotBlank() &&
                            (SystemClock.elapsedRealtime() - boundaryArmedAtMs >= 1700L ||
                                (!responseGenerating.get() &&
                                    SystemClock.elapsedRealtime() >= scheduledPlaybackUntilMs.get()))) {
                            synchronized(playbackGuard) {
                                endAtAcousticBoundary(track, armedId,
                                    AcousticBoundaryDetector.Result.SAFETY_STOP)
                            }
                        }
                        socket?.let { maybeRequestAnswer(it) }
                        continue
                    }
                    playbackWriting.set(true)
                }
                val chunk = pending ?: continue
                var complete = false
                var shouldRetry = false
                synchronized(playbackGuard) {
                    if (!active.get() || chunk.responseId in suppressedResponseIds) {
                        complete = true
                    } else if (!earlyPlaybackHeld.get()) {
                        if (responsePlaybackHeadStart < 0L) {
                            responsePlaybackHeadStart =
                                track.playbackHeadPosition.toLong() and 0xffffffffL
                        }
                        val count = minOf(PCM_FRAME_BYTES, chunk.data.size - offset)
                        if (count <= 0) {
                            complete = true
                        } else {
                            // NON_BLOCKING prevents a stopped/paused AudioTrack
                            // from holding playbackGuard indefinitely.
                            val written = track.write(chunk.data, offset, count,
                                AudioTrack.WRITE_NON_BLOCKING)
                            when {
                                written < 0 -> error("AudioTrack.write вернул $written")
                                written == 0 -> shouldRetry = true
                                else -> {
                                    val decision = if (boundaryArmed.get() &&
                                        boundaryResponseId == chunk.responseId)
                                        boundaryDetector.inspect(chunk.data, offset, written)
                                    else AcousticBoundaryDetector.Result.CONTINUE
                                    val earlyDecision = if (earlyGapArmed.get() &&
                                        earlyResponseId == chunk.responseId)
                                        earlyDetector.inspect(chunk.data, offset, written)
                                    else AcousticBoundaryDetector.Result.CONTINUE
                                    totalFramesWritten += written / 2
                                    offset += written
                                    if (decision != AcousticBoundaryDetector.Result.CONTINUE) {
                                        endAtAcousticBoundary(track, chunk.responseId, decision)
                                        complete = true
                                    } else if (earlyDecision != AcousticBoundaryDetector.Result.CONTINUE &&
                                        earlyGapArmed.compareAndSet(true, false)) {
                                        // Reach the acoustic gap in actual playback,
                                        // not just in the downloaded PCM queue.
                                        val target = totalFramesWritten
                                        val deadline = SystemClock.elapsedRealtime() + 800L
                                        while (active.get() && SystemClock.elapsedRealtime() < deadline) {
                                            val head = track.playbackHeadPosition.toLong() and 0xffffffffL
                                            if (((head - playbackHeadBase) and 0xffffffffL) >= target) break
                                            Thread.sleep(10)
                                        }
                                        earlyPlaybackHeld.set(true)
                                        track.pause()
                                        listener.onDiagnostic(if (earlyDecision ==
                                            AcousticBoundaryDetector.Result.ACOUSTIC_GAP)
                                            "Пробное перебивание: звук на паузе; ожидаю расшифровку"
                                            else "Пробное перебивание: 1500 мс до паузы; ожидаю расшифровку")
                                    }
                                    if (offset >= chunk.data.size) complete = true
                                }
                            }
                        }
                    }
                }
                if (complete) {
                    pending = null
                    offset = 0
                    playbackWriting.set(false)
                    if (chunk.responseId !in suppressedResponseIds) extendCooldown()
                    socket?.let {
                        maybeAdvanceSegment(it, track)
                        maybeRequestAnswer(it)
                    }
                } else if (shouldRetry) {
                    Thread.sleep(5)
                }
            }
        } catch (error: Exception) {
            if (active.get()) finish("Динамик: ${error.message}")
        } finally {
            playbackWriting.set(false)
            runCatching { track.pause() }
            runCatching { track.flush() }
            runCatching { track.release() }
            if (audioTrack === track) audioTrack = null
        }
    }

    fun close() {
        finish("Разговор завершён")
    }

    private fun finish(reason: String) {
        if (!active.compareAndSet(true, false)) return
        connected.set(false)
        responseGenerating.set(false)
        scheduledPlaybackUntilMs.set(0L)
        playbackQueue.clear()
        boundaryArmed.set(false)
        boundaryResponseId = ""
        earlyGapArmed.set(false)
        earlyPlaybackHeld.set(false)
        earlyCandidateKey = ""
        earlyResponseId = ""
        earlyPendingKey = ""
        earlyHandler.removeCallbacksAndMessages(null)
        userTurnCommitted.set(false)
        synchronized(segmentLock) {
            segmentPlan = null
            segmentRequested = false
            segmentPlaybackCompletePending = false
        }
        runCatching { socket?.close(1000, "done") }
        runCatching { audioRecord?.stop() }
        runCatching { echoCanceler?.release() }
        echoCanceler = null
        runCatching {
            audioDeviceCallback?.let { audioManager?.unregisterAudioDeviceCallback(it) }
        }
        audioDeviceCallback = null
        runCatching {
            audioRoutingListener?.let { audioTrack?.removeOnRoutingChangedListener(it) }
        }
        audioRoutingListener = null
        runCatching { audioTrack?.pause() }
        runCatching { audioTrack?.flush() }
        runCatching { audioTrack?.setPreferredDevice(null) }
        runCatching { audioManager?.isSpeakerphoneOn = previousSpeakerphoneOn }
        runCatching { audioManager?.mode = previousAudioMode }
        audioManager = null
        sharedMic?.resumeWake()
        client.dispatcher.executorService.shutdown()
        client.connectionPool.evictAll()
        listener.onStopped(reason)
    }
}

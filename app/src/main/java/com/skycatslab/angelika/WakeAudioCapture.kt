package com.skycatslab.angelika

import android.content.Context
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.MediaRecorder
import android.media.audiofx.AcousticEchoCanceler
import android.os.Handler
import android.os.Looper
import android.os.Process
import org.json.JSONObject
import org.vosk.Model
import org.vosk.Recognizer
import java.util.ArrayDeque
import java.util.Locale
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import kotlin.math.log10
import kotlin.math.sqrt

/**
 * Owns the ONE microphone for the full lifetime of the assistant.
 *
 * - While idle, audio is processed locally by Vosk and a short PCM pre-roll
 *   is kept in RAM (never written to storage).
 * - On wake word, decoding pauses, but the SAME AudioRecord keeps capturing
 *   the whole question while Realtime connects.
 * - After the Realtime session is ready, cached PCM is replayed in order and
 *   all new samples go through the same queue to the Realtime connection.
 * - Returning to idle resets Vosk without reopening the microphone.
 *
 * Audio source is 16 kHz PCM16 mono. RealtimeSpeechClient resamples to 24 kHz.
 */
class WakeAudioCapture(
    private val context: Context,
    private val model: Model,
    private val onRecognizedPhrase: (String) -> Unit,
    private val onPartial: (String) -> Unit,
    private val onCaptureError: (String) -> Unit,
    private val onDiagnostic: (String) -> Unit,
    private val onInputLevel: (Float) -> Unit = {}
) {
    companion object {
        const val SAMPLE_RATE = 16_000
        private const val CHUNK_BYTES = 3_200                 // 100 ms
        private const val PRE_ROLL_CHUNKS = 60               // 6 seconds
        private const val MAX_HANDOFF_CHUNKS = 360           // 36 seconds including pre-roll
        private const val SEND_QUEUE_CAPACITY = 450         // 45 seconds
        private const val FIRST_TURN_END_TIMEOUT_MS = 9_000L
    }

    private enum class Mode { WAKE, BUFFER, STREAM }
    private val lock = Any()
    private val running = AtomicBoolean(false)
    private val sendQueue = LinkedBlockingQueue<ByteArray>(SEND_QUEUE_CAPACITY)
    private val shortHistory = ArrayDeque<ByteArray>()
    private val wakeBacklog = ArrayDeque<ByteArray>()
    private val main = Handler(Looper.getMainLooper())
    private var mode = Mode.WAKE
    private var streamConsumer: ((ByteArray) -> Unit)? = null
    private var recordingThread: Thread? = null
    private var streamingThread: Thread? = null
    private var recognizer: Recognizer? = null // owned by recordingThread
    @Volatile private var needsNewRecognizer = true
    @Volatile private var streamGeneration = 0L
    private var lastPartial = ""
    private var wakeTurnAwaitingEnd = false
    private var wakeTurnStartedAtMs = 0L
    private var wakeTurnDurationMs = 0L
    private var wakeTurnHasEndMarker = false
    private val endOfInitialTurnMarker = ByteArray(0)
    private var bufferedOverrun = false
    private var lostRealtimeFrames = 0
    @Volatile private var recorder: AudioRecord? = null
    // AEC must be attached to the actual shared AudioRecord session before
    // recording starts; creating a second effect later is not a substitute.
    private var echoCanceler: AcousticEchoCanceler? = null
    val aecEnabled: Boolean get() = echoCanceler?.enabled == true

    // Only the local Vosk session owns this audio mode. It is restored BEFORE
    // the microphone is handed to the separate ChatGPT application.
    private var localAudioManager: AudioManager? = null
    private var localPreviousMode = AudioManager.MODE_NORMAL
    private var localPreviousSpeakerphone = false
    private var localAudioModeOwned = false

    private fun enterLocalDuplexMode() {
        val manager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
        val beforeMode = manager.mode
        val beforeSpeaker = manager.isSpeakerphoneOn
        if (beforeMode != AudioManager.MODE_NORMAL) {
            // Never override a phone call or another app already controlling
            // communication audio. The local recognizer can still start.
            MonitorLog.add(context, "LOCAL_DUPLEX_MODE_SKIPPED mode=$beforeMode " +
                "speakerphone=$beforeSpeaker reason=external_audio_mode")
            return
        }
        try {
            manager.mode = AudioManager.MODE_IN_COMMUNICATION
            if (manager.mode != AudioManager.MODE_IN_COMMUNICATION) {
                MonitorLog.add(context, "LOCAL_DUPLEX_MODE_FAILED observedMode=${manager.mode}")
                return
            }
            // Record ownership as soon as mode changes. If routing fails,
            // stop() must still restore the original audio mode.
            localAudioManager = manager
            localPreviousMode = beforeMode
            localPreviousSpeakerphone = beforeSpeaker
            localAudioModeOwned = true
            val wired = manager.getDevices(AudioManager.GET_DEVICES_OUTPUTS).any { device ->
                device.isSink && (device.type == AudioDeviceInfo.TYPE_WIRED_HEADSET ||
                    device.type == AudioDeviceInfo.TYPE_WIRED_HEADPHONES ||
                    device.type == AudioDeviceInfo.TYPE_LINE_ANALOG)
            }
            // Preserve 3.5 mm AUX routing when present, otherwise use the
            // built-in loudspeaker (not the phone earpiece).
            manager.isSpeakerphoneOn = !wired
            MonitorLog.add(context, "LOCAL_DUPLEX_MODE_ENTER " +
                "previousMode=$beforeMode currentMode=${manager.mode} " +
                "previousSpeakerphone=$beforeSpeaker speakerphone=${manager.isSpeakerphoneOn} " +
                "wired=$wired")
        } catch (error: Exception) {
            MonitorLog.add(context, "LOCAL_DUPLEX_MODE_ERROR " +
                "type=${error.javaClass.simpleName} observedMode=${manager.mode}")
            // Audio processing may still work without the requested mode.
            // A successful partial switch is restored on close.
        }
    }

    private fun leaveLocalDuplexMode() {
        if (!localAudioModeOwned) return
        val manager = localAudioManager ?: return
        localAudioModeOwned = false
        localAudioManager = null
        val observedMode = runCatching { manager.mode }.getOrDefault(-1)
        if (observedMode == AudioManager.MODE_IN_COMMUNICATION) {
            runCatching { manager.isSpeakerphoneOn = localPreviousSpeakerphone }
            runCatching { manager.mode = localPreviousMode }
            MonitorLog.add(context, "LOCAL_DUPLEX_MODE_EXIT " +
                "restoredMode=${manager.mode} " +
                "speakerphone=${manager.isSpeakerphoneOn}")
        } else {
            // A different audio owner changed the mode while we were active.
            // Do not overwrite its choice during ChatGPT handoff.
            MonitorLog.add(context, "LOCAL_DUPLEX_MODE_EXIT_SKIPPED " +
                "observedMode=$observedMode reason=mode_changed_externally")
        }
    }

    val audioSessionId: Int get() = recorder?.audioSessionId ?: 0
    val active: Boolean get() = running.get()
    private var lastDisplayLevel = 0f

    fun start() {
        if (!running.compareAndSet(false, true)) return
        try {
            // Must precede AudioRecord creation and AEC session attachment.
            // Unlike a transient change made only when TTS starts, this keeps
            // the platform echo reference active during the whole local mode.
            enterLocalDuplexMode()
            val minBuffer = AudioRecord.getMinBufferSize(
                SAMPLE_RATE, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_16BIT
            )
            require(minBuffer > 0) { "Запись PCM16/16 кГц не поддерживается" }
            val rec = AudioRecord(
                MediaRecorder.AudioSource.VOICE_COMMUNICATION,
                SAMPLE_RATE,
                AudioFormat.CHANNEL_IN_MONO,
                AudioFormat.ENCODING_PCM_16BIT,
                maxOf(minBuffer * 2, 8192)
            )
            if (rec.state != AudioRecord.STATE_INITIALIZED) {
                rec.release()
                error("Не удалось открыть микрофон")
            }
            recorder = rec
            if (AcousticEchoCanceler.isAvailable()) {
                echoCanceler = AcousticEchoCanceler.create(rec.audioSessionId)?.apply {
                    enabled = true
                }
            }
            MonitorLog.add(context, "LOCAL_DUPLEX_AEC_SETUP " +
                "session=${rec.audioSessionId} available=${AcousticEchoCanceler.isAvailable()} " +
                "enabled=$aecEnabled hasControl=${echoCanceler?.hasControl() == true} " +
                "mode=${(context.getSystemService(Context.AUDIO_SERVICE) as AudioManager).mode}")
            onDiagnostic("AEC общего микрофона до начала записи: " +
                (if (aecEnabled) "включён" else "недоступен"))
            rec.startRecording()
            MonitorLog.add(context, "LOCAL_DUPLEX_RECORD_STARTED " +
                "session=${rec.audioSessionId} inputRouteType=${rec.routedDevice?.type ?: -1} " +
                "aecEnabled=$aecEnabled hasControl=${echoCanceler?.hasControl() == true}")
            check(rec.recordingState == AudioRecord.RECORDSTATE_RECORDING) {
                "Запись с микрофона не запустилась"
            }
            recordingThread = Thread({ readLoop(rec) }, "CassandraSingleMic").apply { start() }
        } catch (e: Exception) {
            running.set(false)
            runCatching { echoCanceler?.release() }
            echoCanceler = null
            runCatching { recorder?.release() }
            recorder = null
            leaveLocalDuplexMode()
            throw e
        }
    }

    /** Called immediately after Vosk detects the word. Audio never stops. */
    fun beginHandoff(wakeFinal: Boolean = false) {
        synchronized(lock) {
            if (mode != Mode.WAKE) return
            mode = Mode.BUFFER
            // Copy pre-roll from before the wake-word detection. It includes
            // «Cassandra» itself and the start of the question.
            wakeBacklog.clear()
            shortHistory.forEach { wakeBacklog.addLast(it) }
            wakeTurnAwaitingEnd = true
            wakeTurnStartedAtMs = android.os.SystemClock.elapsedRealtime()
            wakeTurnDurationMs = 0L
            wakeTurnHasEndMarker = false
            if (wakeFinal) markWakeUtteranceEndLocked()
            bufferedOverrun = false
        }
    }

    // This marker is queued AFTER the last audio frame of the first utterance.
    // Realtime will commit that initial audio item explicitly instead of
    // depending on server VAD to discover the wake-to-dialogue handoff.
    private fun markWakeUtteranceEndLocked() {
        if (!wakeTurnAwaitingEnd || wakeTurnHasEndMarker) return
        wakeTurnAwaitingEnd = false
        wakeTurnHasEndMarker = true
        when (mode) {
            Mode.BUFFER -> wakeBacklog.addLast(endOfInitialTurnMarker)
            Mode.STREAM -> if (!sendQueue.offer(endOfInitialTurnMarker)) {
                main.post { onCaptureError("Нет места для маркера окончания первого вопроса") }
            }
            Mode.WAKE -> Unit
        }
    }

    /**
     * Realtime is configured. Send all pre-recorded chunks before any live
     * chunks. No second AudioRecord is opened and no audio gap is introduced.
     */
    fun attachRealtime(
        consumer: (ByteArray) -> Unit,
        onBufferedAudioSent: (Int) -> Unit = {},
        onInitialUtteranceEnd: (Long) -> Unit = {}
    ) {
        var cachedChunks = 0
        var cachedBytes = 0L
        synchronized(lock) {
            check(running.get()) { "Mic capture is no longer active" }
            if (mode == Mode.WAKE) {
                // The user entered dialogue via the button, with no wake word.
                wakeBacklog.clear()
            }
            sendQueue.clear()
            cachedChunks = wakeBacklog.count { it.isNotEmpty() }
            cachedBytes = wakeBacklog.sumOf { it.size.toLong() }
            wakeBacklog.forEach { chunk ->
                if (!sendQueue.offer(chunk)) lostRealtimeFrames++
            }
            wakeBacklog.clear()
            streamConsumer = consumer
            mode = Mode.STREAM
            streamGeneration++
        }
        val generation = streamGeneration
        streamingThread = Thread({
            streamLoop(generation, cachedChunks, onBufferedAudioSent, onInitialUtteranceEnd)
        },
            "CassandraMicUploader").apply { start() }
        main.post {
            val audioDurationMs = cachedBytes * 1000 / (SAMPLE_RATE * 2)
            onDiagnostic("Непрерывный микрофон: накоплено ${cachedChunks} PCM-фрагментов, " +
                "${audioDurationMs} мс звука (включая пробуждение и вопрос)")
            if (bufferedOverrun) onDiagnostic("ВНИМАНИЕ: слишком долгое подключение, начало буфера сокращено")
        }
    }

    /** Stop forwarding to OpenAI; start local wake-word recognition again. */
    fun resumeWake() {
        synchronized(lock) {
            streamConsumer = null
            mode = Mode.WAKE
            streamGeneration++
            sendQueue.clear()
            wakeBacklog.clear()
            shortHistory.clear()
            lostRealtimeFrames = 0
            wakeTurnAwaitingEnd = false
            wakeTurnHasEndMarker = false
            wakeTurnDurationMs = 0L
            bufferedOverrun = false
            needsNewRecognizer = true
            lastPartial = ""
        }
    }

    fun stop() {
        if (!running.compareAndSet(true, false)) return
        synchronized(lock) { streamConsumer = null; streamGeneration++; sendQueue.clear() }
        runCatching { recorder?.stop() }
        recordingThread?.join(1000L)
        streamingThread?.join(500L)
        recordingThread = null
        streamingThread = null
        runCatching { echoCanceler?.release() }
        echoCanceler = null
        runCatching { recorder?.release() }
        recorder = null
        leaveLocalDuplexMode() // Before ChatGPT Voice is launched.
        main.post { onInputLevel(0f) }
    }

    // Command dispatch uses Vosk's completed utterances, never transient partials.
    // This prevents a partial name-only hypothesis from launching ChatGPT before
    // a following "выключи микрофон" has been recognized.

    private fun readLoop(rec: AudioRecord) {
        Process.setThreadPriority(Process.THREAD_PRIORITY_AUDIO)
        val readBuffer = ByteArray(CHUNK_BYTES)
        var reads = 0L
        try {
            while (running.get()) {
                val read = rec.read(readBuffer, 0, readBuffer.size)
                if (read <= 0) {
                    if (read < 0 && running.get()) error("AudioRecord.read вернул $read")
                    continue
                }
                // Only complete 16-bit samples, never an odd number of bytes.
                val data = readBuffer.copyOf(read and -2)
                var energy = 0.0
                var sampleCount = 0
                var i = 0
                while (i + 1 < data.size) {
                    val sample = ((data[i + 1].toInt() shl 8) or (data[i].toInt() and 0xff)).toShort().toInt()
                    energy += sample.toDouble() * sample
                    sampleCount++
                    i += 2
                }
                if (sampleCount > 0) {
                    val rms = sqrt(energy / sampleCount) / 32768.0
                    // Display sensitivity only. Do NOT modify PCM delivered to Vosk.
                    // Same RMS/dBFS mapping as OUT, but the mic meter needs
                    // its own display-only gain: x80 (was x5). The original
                    // captured PCM passed to Vosk is never amplified.
                    val displayRms = rms * 80.0
                    val db = 20.0 * log10(displayRms.coerceAtLeast(1.0e-6))
                    val linear = ((db + 48.0) / 42.0).coerceIn(0.0, 1.0).toFloat()
                    lastDisplayLevel = if (linear > lastDisplayLevel) linear else lastDisplayLevel * 0.72f + linear * 0.28f
                    val display = lastDisplayLevel
                    main.post { onInputLevel(display) }
                }
                val currentMode: Mode
                synchronized(lock) {
                    currentMode = mode
                    when (mode) {
                        Mode.WAKE -> {
                            shortHistory.addLast(data)
                            while (shortHistory.size > PRE_ROLL_CHUNKS) shortHistory.removeFirst()
                        }
                        Mode.BUFFER -> {
                            wakeBacklog.addLast(data)
                            while (wakeBacklog.size > MAX_HANDOFF_CHUNKS) {
                                wakeBacklog.removeFirst()
                                bufferedOverrun = true
                            }
                        }
                        Mode.STREAM -> if (!sendQueue.offer(data)) {
                            lostRealtimeFrames++
                            if (lostRealtimeFrames == 1) {
                                main.post { onCaptureError(
                                    "Слишком медленная отправка аудио: переполнена очередь микрофона"
                                ) }
                            }
                        }
                    }
                }
                if (currentMode != Mode.WAKE) {
                    val shouldDecode = synchronized(lock) { wakeTurnAwaitingEnd }
                    if (shouldDecode) {
                        val completed = recognizer?.acceptWaveForm(data, data.size) == true
                        val waitedMs = android.os.SystemClock.elapsedRealtime() - wakeTurnStartedAtMs
                        synchronized(lock) {
                            if (wakeTurnAwaitingEnd) {
                                wakeTurnDurationMs += data.size * 1000L / (SAMPLE_RATE * 2)
                                if (completed || waitedMs >= FIRST_TURN_END_TIMEOUT_MS) {
                                    markWakeUtteranceEndLocked()
                                    if (!completed) main.post { onDiagnostic(
                                        "Vosk: за 9 секунд нет окончания первой реплики; " +
                                        "фиксирую накопленный вопрос по защитному тайм-ауту") }
                                }
                            }
                        }
                    }
                }
                if (currentMode == Mode.WAKE) {
                    if (needsNewRecognizer) {
                        recognizer?.close()
                        recognizer = Recognizer(model, SAMPLE_RATE.toFloat())
                        needsNewRecognizer = false
                    }
                    val vosk = recognizer ?: continue
                    val finalized = vosk.acceptWaveForm(data, data.size)
                    reads++
                    val json = if (finalized) vosk.result else vosk.partialResult
                    val rawHypothesis = runCatching {
                        JSONObject(json).optString(if (finalized) "text" else "partial", "")
                    }.getOrDefault("").trim()
                    if (rawHypothesis != lastPartial && (finalized || reads % 2L == 0L)) {
                        lastPartial = rawHypothesis
                        val epoch = streamGeneration
                        main.post {
                            val valid = synchronized(lock) {
                                mode == Mode.WAKE && streamGeneration == epoch
                            }
                            if (valid) onPartial(rawHypothesis)
                        }
                    }
                    if (finalized && rawHypothesis.isNotBlank()) {
                        val epoch = streamGeneration
                        main.post {
                            val valid = synchronized(lock) {
                                mode == Mode.WAKE && streamGeneration == epoch
                            }
                            if (valid) onRecognizedPhrase(rawHypothesis)
                        }
                    }
                }
            }
        } catch (e: Exception) {
            if (running.get()) main.post { onCaptureError(e.message ?: "Ошибка микрофона") }
        } finally {
            runCatching { recognizer?.close() }
            recognizer = null
        }
    }

    private fun streamLoop(
        generation: Long,
        cachedFrames: Int,
        onBufferedAudioSent: (Int) -> Unit,
        onInitialUtteranceEnd: (Long) -> Unit
    ) {
        var cachedLeft = cachedFrames
        if (cachedLeft == 0) main.post { onBufferedAudioSent(0) }
        while (running.get() && streamGeneration == generation) {
            val chunk = try { sendQueue.poll(150L, TimeUnit.MILLISECONDS) }
            catch (_: InterruptedException) { Thread.currentThread().interrupt(); break }
            if (chunk == null) {
                synchronized(lock) { if (mode != Mode.STREAM || streamGeneration != generation) return }
                continue
            }
            val callback = synchronized(lock) {
                if (mode == Mode.STREAM && streamGeneration == generation) streamConsumer else null
            } ?: return
            if (chunk === endOfInitialTurnMarker) {
                onInitialUtteranceEnd(wakeTurnDurationMs)
                continue
            }
            callback(chunk)
            if (cachedLeft > 0) {
                cachedLeft--
                if (cachedLeft == 0) {
                    main.post {
                        if (running.get() && streamGeneration == generation) {
                            onBufferedAudioSent(cachedFrames)
                        }
                    }
                }
            }
        }
    }
}

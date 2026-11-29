package com.skycatslab.angelika

import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

enum class DialogueKind { SYSTEM, USER, ASSISTANT, WARNING, SOURCE }

data class DialogueLine(
    val id: String,
    val kind: DialogueKind,
    val timestamp: String,
    val text: String,
    val final: Boolean = true,
    val url: String? = null
)

/** Process-local UI state. Only mutate via the service/main thread. */
object CassandraState {
    val status = mutableStateOf("Ожидание запуска службы…")
    val lastResult = mutableStateOf("—")
    val partialResult = mutableStateOf("—")
    // Raw Vosk output: a hypothesis, NOT proof that a human said the word.
    val wakeVoskHypothesis = mutableStateOf("—")
    val wakeTriggeredPhrase = mutableStateOf("—")
    val wakeTriggerSource = mutableStateOf("—")
    val foundCount = mutableIntStateOf(0)
    val isListening = mutableStateOf(false)
    // UI-only: an accepted command is being processed; Vosk stays active.
    val isProcessingCommand = mutableStateOf(false)
    val micInputLevel = mutableFloatStateOf(0f)
    val isModelReady = mutableStateOf(false)
    val serviceActive = mutableStateOf(false)
    val lastWakeTimeMillis = mutableLongStateOf(0L)
    // Monotonic timestamp from the existing Vosk recognizer. Silence and PCM
    // microphone amplitude do not refresh it; only nonempty recognized text.
    val lastRecognizedTextElapsedMs = mutableLongStateOf(0L)
    val isTalking = mutableStateOf(false)
    val voiceStatus = mutableStateOf("Готов к первому разговору")
    val assistantText = mutableStateOf("")
    // Single timer's countdown. -1 = no timer; 0 = expired, notification pending.
    val timerRemainingSeconds = mutableLongStateOf(-1L)
    // All event types (timer, reminder, future alarms/notes) wake the active dashboard.
    val lastAlertEventElapsedMs = mutableLongStateOf(0L)
    val lastAlertEventName = mutableStateOf("")

    // Alarm schedule and currently ringing alarm, observed by both screens.
    val alarmRevision = mutableIntStateOf(0)
    val alarmNextText = mutableStateOf("")
    val alarmRinging = mutableStateOf(false)
    val alarmRingingText = mutableStateOf("")

    // Monotonic stopwatch, independent from the countdown timer.
    val stopwatchAccumulatedMs = mutableLongStateOf(0L)
    val stopwatchStartedElapsedMs = mutableLongStateOf(-1L)

    fun stopwatchElapsedMs(now: Long = android.os.SystemClock.elapsedRealtime()): Long =
        stopwatchAccumulatedMs.longValue +
            (if (stopwatchStartedElapsedMs.longValue >= 0L)
                (now - stopwatchStartedElapsedMs.longValue).coerceAtLeast(0L) else 0L)

    fun startStopwatch() {
        if (stopwatchStartedElapsedMs.longValue < 0L)
            stopwatchStartedElapsedMs.longValue = android.os.SystemClock.elapsedRealtime()
    }

    fun pauseStopwatch() {
        if (stopwatchStartedElapsedMs.longValue >= 0L) {
            stopwatchAccumulatedMs.longValue = stopwatchElapsedMs()
            stopwatchStartedElapsedMs.longValue = -1L
        }
    }

    fun resetStopwatch() {
        stopwatchAccumulatedMs.longValue = 0L
        stopwatchStartedElapsedMs.longValue = -1L
    }

    val noteRevision = mutableIntStateOf(0)
    val reminderRevision = mutableIntStateOf(0)
    val reminderVisibleId = mutableLongStateOf(-1L)
    val reminderVisibleText = mutableStateOf("")
    val reminderVisibleDeadlineMs = mutableLongStateOf(0L)
    val showConversationLog = mutableStateOf(false)
    val micGuardEnabled = mutableStateOf(false)
    val dialogue = mutableStateListOf<DialogueLine>()
    private var syntheticId = 0

    private fun stamp() = SimpleDateFormat("HH:mm:ss", Locale.ROOT).format(Date())

    fun newConversation(wakeName: String) {
        dialogue.clear()
        syntheticId = 0
        log("Пробуждение по слову «${wakeName}» · начало сеанса")
    }

    fun log(message: String, warning: Boolean = false) {
        appendLine(
            DialogueLine("s${++syntheticId}",
                if (warning) DialogueKind.WARNING else DialogueKind.SYSTEM,
                stamp(), message)
        )
    }

    fun source(title: String, url: String) {
        appendLine(DialogueLine("s${++syntheticId}", DialogueKind.SOURCE, stamp(),
            title.ifBlank { url }, true, url))
    }

    fun userSpeechStarted(key: String, echoSuspected: Boolean) {
        appendLine(
            DialogueLine(key, DialogueKind.USER, stamp(),
                if (echoSuspected) "Речь во время ответа (возможно, эхо динамика)…"
                else "Речь обнаружена, ожидаю расшифровку…", false)
        )
    }

    /** Remove a rejected ASR candidate, including any partial text. */
    fun discardUserCandidate(key: String) {
        val index = dialogue.indexOfFirst { it.id == key && it.kind == DialogueKind.USER }
        if (index >= 0) dialogue.removeAt(index)
    }

    fun userTranscriptionPartial(key: String, text: String) {
        updateOrAdd(key, DialogueKind.USER, text.ifBlank { "Распознаю…" }, false)
    }

    fun userTranscription(key: String, text: String) {
        updateOrAdd(key, DialogueKind.USER, text.ifBlank { "[Пустая расшифровка]" }, true)
    }

    fun assistantStarted(key: String) {
        appendLine(DialogueLine(key, DialogueKind.ASSISTANT, stamp(), "Генерирует ответ…", false))
    }

    fun assistantUpdated(key: String, text: String, isFinal: Boolean = false) {
        updateOrAdd(key, DialogueKind.ASSISTANT,
            text.ifBlank { if (isFinal) "[Ответ без транскрипта]" else "Генерирует ответ…" },
            isFinal)
    }

    private fun updateOrAdd(key: String, kind: DialogueKind, text: String, isFinal: Boolean) {
        val index = dialogue.indexOfFirst { it.id == key }
        if (index >= 0) {
            dialogue[index] = dialogue[index].copy(text = text, final = isFinal)
        } else {
            appendLine(DialogueLine(key, kind, stamp(), text, isFinal))
        }
    }

    private fun appendLine(line: DialogueLine) {
        dialogue.add(line)
        if (dialogue.size > 120) dialogue.removeAt(0)
    }
}

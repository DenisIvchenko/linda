package com.skycatslab.angelika

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.media.AudioManager
import android.media.AudioAttributes
import android.media.MediaPlayer
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import android.media.ToneGenerator
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.os.Build
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import android.os.SystemClock
import android.os.PowerManager
import androidx.core.content.ContextCompat
import org.vosk.Model
import org.vosk.android.StorageService
import kotlin.random.Random

/**
 * Foreground microphone service. Vosk wake word is entirely local; a matched
 * wake word can start a direct OpenAI Realtime audio conversation over TLS.
 * No intermediary application server and no boot receiver.
 */
class CassandraListeningService : Service() {

    companion object {
        const val ACTION_START = "com.skycatslab.angelika.START_LISTENING"
        const val ACTION_RELOAD_ASSISTANT_NAME = "com.skycatslab.angelika.RELOAD_ASSISTANT_NAME"
        const val ACTION_SYNC_DEVICE_PROFILES = "com.skycatslab.angelika.SYNC_DEVICE_PROFILES"
        const val ACTION_STOP_ALL = "com.skycatslab.angelika.STOP_ALL"
        const val ACTION_PAUSE = "com.skycatslab.angelika.PAUSE_LISTENING"
        const val ACTION_TALK = "com.skycatslab.angelika.START_REALTIME"
        const val ACTION_END_TALK = "com.skycatslab.angelika.END_REALTIME"
        const val ACTION_CHATGPT_FOREGROUND = "com.skycatslab.angelika.CHATGPT_FOREGROUND"
        const val ACTION_CHATGPT_LEFT = "com.skycatslab.angelika.CHATGPT_LEFT"
        const val ACTION_CONFIRM_VOICE_ENDED = "com.skycatslab.angelika.CONFIRM_VOICE_ENDED"
        const val ACTION_TOGGLE_MIC_GUARD = "com.skycatslab.angelika.TOGGLE_MIC_GUARD"
        const val ACTION_DISMISS_REMINDER = "com.skycatslab.angelika.DISMISS_REMINDER"
        const val ACTION_DELETE_REMINDER = "com.skycatslab.angelika.DELETE_REMINDER"
        const val ACTION_DELETE_ALARM = "com.skycatslab.angelika.DELETE_ALARM"
        const val ACTION_STOP_RINGING_ALARM = "com.skycatslab.angelika.STOP_RINGING_ALARM"
        const val EXTRA_ALARM_ID = "alarm_id"
        const val ACTION_DELETE_NOTE = "com.skycatslab.angelika.DELETE_NOTE"
        const val EXTRA_NOTE_ID = "note_id"
        const val ACTION_CANCEL_TIMER_UI = "com.skycatslab.angelika.CANCEL_TIMER_UI"
        const val EXTRA_REMINDER_ID = "reminder_id"

        // Russian-language full-vocabulary wake recognizer; not forced to guess
        // between a single keyword and [unk].
        private const val MODEL_ASSET_FOLDER = "model-ru"
        private const val NOTIFICATION_CHANNEL = "cassandra_microphone"
        private const val NOTIFICATION_ID = 101
    }

    private val mainHandler = Handler(Looper.getMainLooper())
    private lateinit var audioCaptureDiagnostic: AudioCaptureDiagnostic
    private var model: Model? = null
    private var wakeCapture: WakeAudioCapture? = null
    private var wakeLock: PowerManager.WakeLock? = null
    private var modelLoading = false
    private var listening = false
    private var paused = false
    private var chatGptOwnsMicrophone = false
    private var destroyed = false
    private var realtimeClient: RealtimeSpeechClient? = null
    private var conversationStarting = false
    private var lastConversationEvent = 0L
    private var commandConfirmationPending = false
    // A CLARIFY answer belongs to the preceding command, not to a new wake phrase.
    // This state is independent from commandConfirmationPending (TTS playback).
    private var clarificationOriginalPhrase: String? = null
    // Count spoken clarification questions across a single command, not across
    // individual Vosk fragments. First question + at most one follow-up.
    private var clarificationQuestionCount = 0
    private val clarificationMaxQuestions = 2
    private var clarificationLastFragmentAtMs = 0L
    private val clarificationContinuationMs = 15_000L // experimental, rolling window
    // CLARIFY fragments use the same speculative API strategy as ordinary commands:
    // preview each revision immediately, commit only after a short quiet window.
    // The spoken question must finish normally even if the user starts answering.
    private var clarificationDeferredPending = false
    private val clarificationDeferredQuietMs = 1_200L
    private var clarificationQuietDeadlineMs = 0L
    private val clarificationDeferredFlush = Runnable { flushDeferredClarification() }

    private fun scheduleDeferredClarification(waitMs: Long = clarificationDeferredQuietMs) {
        if (!clarificationDeferredPending) return
        val delayMs = waitMs.coerceAtLeast(0L)
        clarificationQuietDeadlineMs = SystemClock.elapsedRealtime() + delayMs
        mainHandler.removeCallbacks(clarificationDeferredFlush)
        mainHandler.postDelayed(clarificationDeferredFlush, delayMs)
        MonitorLog.add(this, "COMMAND_CLARIFICATION_QUIET_WAIT waitMs=$delayMs")
    }

    private fun flushDeferredClarification() {
        if (!clarificationDeferredPending || destroyed || paused || chatGptOwnsMicrophone) return
        // Speech replies never interrupt the TTS clarification question.
        if (commandConfirmationPending) return
        val phrase = clarificationOriginalPhrase ?: return
        clarificationDeferredPending = false
        clarificationQuietDeadlineMs = 0L
        mainHandler.removeCallbacks(clarificationDeferredFlush)
        MonitorLog.add(this, "COMMAND_CLARIFICATION_DEFERRED_DISPATCH text=\"${diagnosticSpeechText(phrase)}\"")
        if (speculativePhrase == phrase) {
            val ready = speculativeOutcome
            if (ready != null) {
                speculativePhrase = null
                speculativeOutcome = null
                speculativeSealedPhrase = null
                MonitorLog.add(this, "INTENT_SPECULATIVE_COMMIT source=clarification_cached")
                deliverIntentOutcome(ready, phrase, 0L)
                return
            }
            if (intentPending) {
                speculativeSealedPhrase = phrase
                MonitorLog.add(this, "INTENT_SPECULATIVE_SEALED awaiting_result=true scope=clarification")
                return
            }
        }
        // Failed/unavailable preview: a single final attempt after quiet window.
        discardSpeculativeIntent()
        submitIntentToApi(phrase)
    }

    private fun clearClarification(reason: String) {
        if (clarificationOriginalPhrase != null) {
            MonitorLog.add(this, "COMMAND_CLARIFICATION_CLOSED reason=$reason")
        }
        clarificationOriginalPhrase = null
        clarificationQuestionCount = 0
        clarificationLastFragmentAtMs = 0L
        clarificationDeferredPending = false
        clarificationQuietDeadlineMs = 0L
        mainHandler.removeCallbacks(clarificationDeferredFlush)
    }

    /** These are explicit cancellation utterances, accepted without the wake name
     * ONLY while a clarification is active. Do not interpret a correction such as
     * "нет, это заметка" as cancellation.
     */
    private fun isClarificationCancellation(fragment: String): Boolean {
        val normalized = fragment.lowercase(java.util.Locale.ROOT).replace('ё', 'е')
            .replace(Regex("[^\\p{L}\\p{N}]+"), " ").trim()
            .replace(Regex("\\s+"), " ")
        if (normalized.isEmpty()) return false
        val words = normalized.split(' ')

        // Check an answer on its own BEFORE appending it to the original
        // command. Vosk may return "нет стоп хватит" instead of just "стоп".
        // Don't interpret descriptions like "добавь заметку про стоп кран"
        // or corrections like "нет это заметка" as an abort.
        val strongCancelWords = setOf(
            "стоп", "хватит", "отмена", "отмени", "отменить",
            "отменяй", "отбой", "забудь", "прекрати"
        )
        val commandWords = setOf(
            "добавь", "создай", "запиши", "напомни", "поставь",
            "расскажи", "покажи", "найди", "удали"
        )
        if (words.size <= 8 && words.any { it in strongCancelWords } &&
            words.none { it in commandWords } &&
            !normalized.contains("про стоп") && !normalized.contains("слово стоп")
        ) return true

        // Less distinctive phrases must match as complete cancellation replies.
        return normalized in setOf(
            "не надо", "нет не надо", "не нужно", "нет не нужно",
            "ничего", "ничего не надо", "ничего не нужно",
            "все", "все не надо", "все не нужно",
            "все ничего не нужно", "все ничего не надо",
            "оставь", "оставь это", "не продолжай",
            "прекрати спрашивать"
        )
    }

    private fun abandonClarification(reason: String, spokenReply: String? = null) {
        // Bump the generation and cancel the network call before clearing the
        // dialogue. Late asynchronous answers are ignored by submitIntentToApi.
        discardSpeculativeIntent()
        if (intentPending) cancelIntentRequest()
        resetSpeechAssembly()
        lastIntentText = ""
        clearClarification(reason)
        if (commandConfirmationPending) cancelCommandConfirmation()
        CassandraState.isProcessingCommand.value = false
        CassandraState.status.value = "${AssistantClockSettingsStore.load(this).name} слушает команды"
        updateNotification(CassandraState.status.value)
        CassandraState.wakeVoskHypothesis.value = ""
        CassandraState.partialResult.value = ""
        CassandraState.lastResult.value = ""
        MonitorLog.add(this, "COMMAND_CLARIFICATION_CANCELLED reason=$reason")
        if (spokenReply != null) speakIntentMessage(spokenReply)
        else wakeCapture?.resumeWake()
    }

    /** A finalized fragment overrides any obsolete CLARIFY voice reply.
     * Each continuation restarts the rolling time window. A fresh wake-name
     * command is always treated as a new command instead.
     */
    private fun acceptClarificationFragment(fragment: String): Boolean {
        val original = clarificationOriginalPhrase ?: return false
        val now = SystemClock.elapsedRealtime()
        // A fresh CLARIFY reply must be checked for cancellation BEFORE
        // wake-name routing or appending it to the previous request.
        if (isClarificationCancellation(fragment)) {
            abandonClarification("explicit_cancel")
            return true
        }
        val name = AssistantClockSettingsStore.load(this).name
        if (AssistantVoiceCommandParser.containsSavedName(fragment, name)) {
            MonitorLog.add(this, "COMMAND_CLARIFICATION_REPLACED text=\"${diagnosticSpeechText(fragment)}\"")
            // The next command must start without the old clarification or API call.
            discardSpeculativeIntent()
            if (intentPending) cancelIntentRequest()
            clearClarification("new_wake_command")
            if (commandConfirmationPending) cancelCommandConfirmation()
            return false
        }
        if (now - clarificationLastFragmentAtMs > clarificationContinuationMs) {
            clearClarification("expired")
            return false
        }
        val combined = "$original ${fragment.trim()}".trim()
        clarificationOriginalPhrase = combined
        clarificationLastFragmentAtMs = now
        MonitorLog.add(this, "COMMAND_CLARIFICATION_FRAGMENT text=\"${diagnosticSpeechText(fragment)}\" " +
            "combined=\"${diagnosticSpeechText(combined)}\"")
        // Revision replaces any older speculative request/result. Never let a late
        // response execute an outdated action or replace the collected phrase.
        discardSpeculativeIntent()
        clarificationDeferredPending = true
        speculativePhrase = combined
        MonitorLog.add(this, "COMMAND_CLARIFICATION_SPECULATIVE_REVISION text=\"${diagnosticSpeechText(combined)}\"")
        submitIntentToApi(combined, speculative = true, allowDuringClarificationTts = true)
        if (!intentPending && speculativeOutcome == null) speculativePhrase = null
        // This window runs *in parallel* with the API call, not before it.
        scheduleDeferredClarification()
        return true
    }
    private var commandVoice: CommandVoiceConfirmation? = null
    private var chatGptLaunchInProgress = false
    // One in-flight meaning request at a time. The network never owns AudioRecord.
    private var intentClassifier: AssistantIntentClassifier? = null
    private var intentPending = false
    private var intentGeneration = 0L
    private var lastIntentText = ""
    private var lastIntentStartedMs = 0L
    private var intentTimeout: Runnable? = null
    private var weatherClient: AssistantWeatherClient? = null
    private var weatherPending = false
    private var weatherGeneration = 0L
    // Timer belongs to this foreground service (not to either clock screen).
    // elapsedRealtime avoids changes to phone wall-clock/time-zone settings.
    private var timerDeadlineElapsedMs = 0L
    private var timerOriginalSeconds = 0L
    private var timerGeneration = 0L
    private var timerAlarmText: String? = null
    private var timerAlarmDeferralLogged = false
    private var timerDeferralLastReason = ""
    private var timerDeferralLastLogElapsedMs = 0L
    private var timerStartTone: ToneGenerator? = null
    private var timerStartToneRelease: Runnable? = null

    private fun signalDashboardAlert(event: String) {
        CassandraState.lastAlertEventName.value = event
        CassandraState.lastAlertEventElapsedMs.longValue = SystemClock.elapsedRealtime()
        MonitorLog.add(this, "DASHBOARD_ALERT_EVENT event=$event elapsedMs=${CassandraState.lastAlertEventElapsedMs.longValue}")
    }

    private fun playTimerStartBeep() {
        timerStartToneRelease?.let(mainHandler::removeCallbacks)
        timerStartToneRelease = null
        runCatching { timerStartTone?.release() }
        timerStartTone = runCatching { ToneGenerator(AudioManager.STREAM_MUSIC, 90) }
            .onFailure { MonitorLog.add(this, "TIMER_START_BEEP_FAILED reason=${it.javaClass.simpleName}") }
            .getOrNull()
        runCatching { timerStartTone?.startTone(ToneGenerator.TONE_PROP_BEEP, 155) }
            .onFailure { MonitorLog.add(this, "TIMER_START_BEEP_FAILED reason=${it.javaClass.simpleName}") }
        MonitorLog.add(this, "TIMER_START_BEEP")
        val release = Runnable {
            runCatching { timerStartTone?.release() }
            timerStartTone = null
            timerStartToneRelease = null
        }
        timerStartToneRelease = release
        mainHandler.postDelayed(release, 250L)
    }

    private var timerTone: ToneGenerator? = null
    private var timerAlarmBeeping = false
    private val timerToneTasks = mutableListOf<Runnable>()
    private val timerTicker = object : Runnable {
        override fun run() {
            if (destroyed || timerDeadlineElapsedMs <= 0L) return
            val milliseconds = (timerDeadlineElapsedMs - SystemClock.elapsedRealtime()).coerceAtLeast(0)
            val remaining = (milliseconds + 999L) / 1000L
            if (remaining == 0L) {
                onSingleTimerExpired()
                return
            }
            CassandraState.timerRemainingSeconds.longValue = remaining
            mainHandler.postDelayed(this, minOf(milliseconds, 250L).coerceAtLeast(1L))
        }
    }
    private val timerAlarmSpeaker = object : Runnable {
        override fun run() {
            val speech = timerAlarmText ?: return
            if (destroyed) return
            // The official ChatGPT app owns its audio session. Never speak on top
            // of it or steal its microphone. Keep the alert pending until return.
            val blocking = buildList {
                if (chatGptOwnsMicrophone) add("chatGptOwnsMicrophone")
                if (paused) add("paused")
                if (!listening) add("notListening")
                if (commandConfirmationPending) add("commandConfirmationPending")
                if (intentPending) add("intentPending")
                if (weatherPending) add("weatherPending")
            }
            if (blocking.isNotEmpty()) {
                val reason = blocking.joinToString(",")
                val elapsed = SystemClock.elapsedRealtime()
                if (!timerAlarmDeferralLogged || reason != timerDeferralLastReason ||
                    elapsed - timerDeferralLastLogElapsedMs >= 5_000L) {
                    timerAlarmDeferralLogged = true
                    timerDeferralLastReason = reason
                    timerDeferralLastLogElapsedMs = elapsed
                    MonitorLog.add(this@CassandraListeningService,
                        "TIMER_EXPIRED_SPEECH_DEFERRED blockers=$reason" +
                        " listening=$listening paused=$paused chatGptOwnsMicrophone=$chatGptOwnsMicrophone" +
                        " confirmation=$commandConfirmationPending intent=$intentPending weather=$weatherPending")
                }
                mainHandler.postDelayed(this, 500L)
                return
            }
            if (timerAlarmDeferralLogged) MonitorLog.add(this@CassandraListeningService,
                "TIMER_EXPIRED_SPEECH_UNBLOCKED afterMs=${SystemClock.elapsedRealtime() - timerDeferralLastLogElapsedMs}")
            timerAlarmDeferralLogged = false
            timerDeferralLastReason = ""
            MonitorLog.add(this@CassandraListeningService, "TIMER_EXPIRED_SPEECH_REQUEST text=$speech")
            timerAlarmText = null
            speakCommandConfirmation(speech, interruptible = true) { played, reason ->
                if (!commandConfirmationPending || destroyed) return@speakCommandConfirmation
                MonitorLog.add(this@CassandraListeningService,
                    "TIMER_EXPIRED_SPEECH_FINISHED played=$played reason=$reason")
                cancelCommandConfirmation()
                CassandraState.timerRemainingSeconds.longValue = -1L
                wakeCapture?.resumeWake()
            }
        }
    }

    private val alarms = mutableListOf<AssistantAlarmStore.Alarm>()
    private var ringingAlarmId: Long = -1L
    private var alarmStartedElapsed = 0L
    private var alarmMelody: MediaPlayer? = null
    private var alarmFallbackTone: ToneGenerator? = null
    private val audioManager by lazy { getSystemService(Context.AUDIO_SERVICE) as AudioManager }
    private var oldAlarmStreamVolume: Int? = null
    private val alarmScheduler = object : Runnable {
        override fun run() {
            if (destroyed) return
            val now = System.currentTimeMillis()
            if (ringingAlarmId < 0) {
                val due = alarms.mapNotNull { a -> a.nextMs(now - 10_000L)?.let { a to it } }
                    .filter { it.second <= now }.minByOrNull { it.second }?.first
                if (due != null) fireAlarm(due)
            }
            refreshNextAlarm()
            mainHandler.postDelayed(this, 500L)
        }
    }
    // C5-E5-G5 chime encoded as a small PCM WAV file in app-private cache.
    // MediaPlayer is used instead of AudioTrack.MODE_STATIC: some Android 9 devices
    // throw IllegalStateException when the static track is initialized or written.
    private fun makeAlarmMelody(): MediaPlayer? = runCatching {
        val rate = 24_000
        val noteMs = 150
        val gapMs = 65
        val frequencies = doubleArrayOf(523.25, 659.25, 783.99)
        val countPerNote = rate * noteMs / 1000
        val stride = rate * (noteMs + gapMs) / 1000
        val samples = ShortArray(stride * frequencies.size)
        for ((index, frequency) in frequencies.withIndex()) {
            for (i in 0 until countPerNote) {
                val envelope = minOf(1.0, i / 220.0, (countPerNote - i - 1) / 350.0)
                    .coerceAtLeast(0.0)
                val wave = kotlin.math.sin(2.0 * Math.PI * frequency * i / rate)
                samples[index * stride + i] = (wave * envelope * 12_000.0).toInt().toShort()
            }
        }
        val dataSize = samples.size * 2
        val wav = ByteBuffer.allocate(44 + dataSize).order(ByteOrder.LITTLE_ENDIAN)
        wav.put("RIFF".toByteArray(Charsets.US_ASCII))
        wav.putInt(36 + dataSize)
        wav.put("WAVEfmt ".toByteArray(Charsets.US_ASCII))
        wav.putInt(16)       // PCM fmt size
        wav.putShort(1)     // PCM
        wav.putShort(1)     // mono
        wav.putInt(rate)
        wav.putInt(rate * 2)
        wav.putShort(2)     // block align
        wav.putShort(16)    // bits per sample
        wav.put("data".toByteArray(Charsets.US_ASCII))
        wav.putInt(dataSize)
        for (sample in samples) wav.putShort(sample)
        val file = File(cacheDir, "cassandra_alarm_chime_v1.wav")
        file.outputStream().use { it.write(wav.array()) }
        MediaPlayer().apply {
            setAudioAttributes(AudioAttributes.Builder()
                .setUsage(AudioAttributes.USAGE_ALARM)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build())
            setDataSource(file.absolutePath)
            isLooping = true
            prepare()
            setVolume(0.10f, 0.10f)
            start()
        }
    }.onFailure {
        MonitorLog.add(this, "ALARM_MELODY_ERROR reason=${it.javaClass.simpleName} message=${it.message}")
    }.getOrNull()

    // Three one-minute rings separated by one-minute silent intervals.
    // Each audible minute ramps independently from 10% to the daytime level.
    private var alarmCyclePhase = -1
    private val ringTicker = object : Runnable {
        override fun run() {
            if (ringingAlarmId < 0 || destroyed) return
            val age = (SystemClock.elapsedRealtime() - alarmStartedElapsed).coerceAtLeast(0L)
            val phase = (age / 60_000L).toInt()
            if (phase >= 5) {
                stopRingingAlarm("completed_three_rings")
                return
            }
            val audible = phase % 2 == 0  // Phases 0, 2, 4 are audible.
            if (phase != alarmCyclePhase) {
                alarmCyclePhase = phase
                if (audible) {
                    val ring = phase / 2 + 1
                    MonitorLog.add(this@CassandraListeningService,
                        "ALARM_RING_STARTED id=$ringingAlarmId ring=$ring/3")
                    alarmMelody?.let { player ->
                        runCatching {
                            player.setVolume(0.10f, 0.10f)
                            if (!player.isPlaying) { player.seekTo(0); player.start() }
                        }.onFailure {
                            MonitorLog.add(this@CassandraListeningService,
                                "ALARM_PLAY_FAILED reason=${it.javaClass.simpleName} message=${it.message}")
                        }
                    }
                    if (ring > 1) signalDashboardAlert("ALARM_REPEAT")
                } else {
                    MonitorLog.add(this@CassandraListeningService,
                        "ALARM_SILENCE_STARTED id=$ringingAlarmId afterRing=${(phase + 1) / 2}/3")
                    runCatching { alarmMelody?.pause() }
                    runCatching { alarmFallbackTone?.stopTone() }
                }
            }
            if (audible) {
                val minuteAge = age % 60_000L
                val fraction = (0.10f + 0.90f * (minuteAge / 60_000f)).coerceIn(0.10f, 1f)
                val dayPercent = (AssistantClockSettingsStore.load(this@CassandraListeningService)
                    .dayVolumePercent ?: 100).coerceIn(0, 100)
                val maxStream = audioManager.getStreamMaxVolume(AudioManager.STREAM_ALARM)
                val targetStream = (maxStream * dayPercent / 100f).toInt().coerceIn(0, maxStream)
                runCatching {
                    if (audioManager.getStreamVolume(AudioManager.STREAM_ALARM) != targetStream)
                        audioManager.setStreamVolume(AudioManager.STREAM_ALARM, targetStream, 0)
                }
                alarmMelody?.let { player ->
                    runCatching { player.setVolume(fraction, fraction) }
                        .onFailure { MonitorLog.add(this@CassandraListeningService,
                            "ALARM_PLAY_FAILED reason=${it.javaClass.simpleName} message=${it.message}") }
                }
                if (alarmMelody == null) {
                    runCatching { alarmFallbackTone?.startTone(ToneGenerator.TONE_PROP_BEEP, 180) }
                }
            }
            mainHandler.postDelayed(this, 250L)
        }
    }

    private fun refreshNextAlarm() {
        val now = System.currentTimeMillis()
        val closest = alarms.mapNotNull { a -> a.nextMs(now)?.let { a to it } }
            .minByOrNull { it.second }
        val text = closest?.let { (alarm, nextMs) ->
            val day = java.time.Instant.ofEpochMilli(nextMs)
                .atZone(java.time.ZoneId.systemDefault()).toLocalDate()
            val today = java.time.LocalDate.now()
            val whenText = when (day) {
                today -> "сегодня"
                today.plusDays(1) -> "завтра"
                else -> day.format(java.time.format.DateTimeFormatter.ofPattern("dd.MM"))
            }
            "Будильник %s %02d:%02d".format(
                java.util.Locale.ROOT, whenText, alarm.hour, alarm.minute)
        }.orEmpty()
        CassandraState.alarmNextText.value = text
    }

    private fun addAlarm(hour: Int?, minute: Int?, date: String?, weekdays: List<Int>, repeat: String) {
        if (hour == null || hour !in 0..23 || minute == null || minute !in 0..59 ||
            repeat !in setOf("none", "daily", "weekly")) {
            speakIntentMessage("Уточни, пожалуйста, дату и время будильника"); return
        }
        val mask = when (repeat) {
            "daily" -> 127
            "weekly" -> weekdays.fold(0) { m, day -> if (day in 1..7) m or (1 shl (day-1)) else m }
            else -> 0
        }
        if ((repeat == "none" && date == null) || (repeat == "weekly" && mask == 0)) {
            speakIntentMessage("Уточни, пожалуйста, дни будильника"); return
        }
        val id = (alarms.maxOfOrNull { it.id } ?: 0L).coerceAtLeast(System.currentTimeMillis()) + 1L
        val item = AssistantAlarmStore.Alarm(id, hour, minute, if (repeat == "none") date else null, mask)
        val next = item.nextMs()
        if (next == null) { speakIntentMessage("Это время уже прошло. Назови будущую дату"); return }
        alarms.add(item)
        if (!AssistantAlarmStore.save(this, alarms)) {
            alarms.remove(item); speakIntentMessage("Не удалось сохранить будильник"); return
        }
        CassandraState.alarmRevision.intValue++
        refreshNextAlarm()
        MonitorLog.add(this, "ALARM_CREATED id=$id schedule=${item.label()} nextMs=$next")
        speakIntentMessage("Поставила будильник: ${item.label()}")
    }

    private fun deleteAlarm(id: Long) {
        if (id < 0) return
        if (ringingAlarmId == id) stopRingingAlarm("deleted")
        if (alarms.removeAll { it.id == id }) {
            AssistantAlarmStore.save(this, alarms)
            CassandraState.alarmRevision.intValue++
            refreshNextAlarm()
            MonitorLog.add(this, "ALARM_DELETED id=$id")
        }
    }

    private fun fireAlarm(item: AssistantAlarmStore.Alarm) {
        val today = java.time.LocalDate.now().toString()
        val index = alarms.indexOfFirst { it.id == item.id }
        if (index < 0) return
        if (item.recurring) alarms[index] = item.copy(lastFiredDate = today)
        else alarms.removeAt(index)
        if (!AssistantAlarmStore.save(this, alarms)) {
            MonitorLog.add(this, "ALARM_PERSIST_FAILED id=${item.id}")
        }
        CassandraState.alarmRevision.intValue++
        ringingAlarmId = item.id
        alarmStartedElapsed = SystemClock.elapsedRealtime()
        alarmCyclePhase = -1
        oldAlarmStreamVolume = runCatching { audioManager.getStreamVolume(AudioManager.STREAM_ALARM) }.getOrNull()
        runCatching { alarmMelody?.release() }
        runCatching { alarmFallbackTone?.release() }
        alarmFallbackTone = null
        alarmMelody = makeAlarmMelody()
        if (alarmMelody == null) {
            alarmFallbackTone = runCatching { ToneGenerator(AudioManager.STREAM_ALARM, 80) }.getOrNull()
            MonitorLog.add(this, "ALARM_SOUND_FALLBACK active=${alarmFallbackTone != null}")
        } else MonitorLog.add(this, "ALARM_MELODY_STARTED player=MediaPlayer")
        CassandraState.alarmRinging.value = true
        CassandraState.alarmRingingText.value = "БУДИЛЬНИК %02d:%02d".format(java.util.Locale.ROOT, item.hour, item.minute)
        signalDashboardAlert("ALARM_FIRED")
        MonitorLog.add(this, "ALARM_FIRED id=${item.id} at=${item.hour}:${item.minute}")
        refreshNextAlarm()
        mainHandler.post(ringTicker)
    }

    private fun stopRingingAlarm(reason: String) {
        if (ringingAlarmId < 0L) return
        MonitorLog.add(this, "ALARM_STOPPED id=$ringingAlarmId reason=$reason")
        ringingAlarmId = -1L
        alarmCyclePhase = -1
        mainHandler.removeCallbacks(ringTicker)
        runCatching { alarmMelody?.stop(); alarmMelody?.release() }
        alarmMelody = null
        runCatching { alarmFallbackTone?.stopTone(); alarmFallbackTone?.release() }
        alarmFallbackTone = null
        oldAlarmStreamVolume?.let { old ->
            runCatching { audioManager.setStreamVolume(AudioManager.STREAM_ALARM, old, 0) }
        }
        oldAlarmStreamVolume = null
        CassandraState.alarmRinging.value = false
        CassandraState.alarmRingingText.value = ""
    }

    // Presence detection is heuristic: an arbitrary Vosk FINAL is not proof that
    // the intended person heard a reminder. This feature is intentionally experimental.
    private val reminderFollowUps = mutableListOf<ReminderPresenceStore.Pending>()
    private val reminderAcknowledgementWindowMs = 15_000L
    private val reminderConversationQuietMs = 60_000L
    private var reminderLastAddressedCommandAtMs = 0L
    private var reminderFollowUpSpeakingId = -1L

    private fun saveReminderFollowUps() {
        if (!ReminderPresenceStore.save(this, reminderFollowUps)) {
            MonitorLog.add(this, "REMINDER_PRESENCE_SAVE_FAILED")
        }
    }

    private fun registerReminderFirstPlayback(id: Long, text: String) {
        if (reminderFollowUps.any { it.id == id }) return
        reminderFollowUps.add(ReminderPresenceStore.Pending(
            id, text, ReminderPresenceStore.WAITING_FOR_FIRST_PLAYBACK))
        saveReminderFollowUps()
        MonitorLog.add(this, "REMINDER_PRESENCE_FIRST_PLAYBACK id=$id")
    }

    private fun onReminderFirstSpeechFinished(id: Long, played: Boolean, reason: String) {
        val index = reminderFollowUps.indexOfFirst { it.id == id }
        if (index < 0) return
        val state = if (played) ReminderPresenceStore.WAITING_FOR_ACK
            else ReminderPresenceStore.WAITING_FOR_PRESENCE
        reminderFollowUps[index] = reminderFollowUps[index].copy(
            state = state, lastSpokenAtMs = System.currentTimeMillis())
        saveReminderFollowUps()
        MonitorLog.add(this, "REMINDER_PRESENCE_${if (played) "ACK_WINDOW" else "WAIT_PRESENCE"}" +
            " id=$id played=$played reason=$reason" +
            if (played) " windowMs=$reminderAcknowledgementWindowMs" else "")
    }

    private fun closeReminderPresence(id: Long, reason: String) {
        if (reminderFollowUps.removeAll { it.id == id }) {
            saveReminderFollowUps()
            MonitorLog.add(this, "REMINDER_PRESENCE_CLOSED id=$id reason=$reason")
        }
    }

    // Presence ACK or a fully spoken repeat completes the reminder itself,
    // not only its follow-up notification. UI and spoken lists use this store.
    private fun completeReminderAfterPresence(id: Long, reason: String) {
        closeReminderPresence(id, reason)
        if (reminders.removeAll { it.id == id && it.firedMs > 0L }) {
            if (!AssistantReminderStore.save(this, reminders)) {
                MonitorLog.add(this, "REMINDER_COMPLETED_SAVE_FAILED id=$id reason=$reason")
            }
            CassandraState.reminderRevision.intValue++
            refreshReminderScreen()
            MonitorLog.add(this, "REMINDER_COMPLETED id=$id reason=$reason")
        }
    }

    /** Called for every Vosk FINAL, before the wake-name command filter. */
    private fun observeReminderPresenceSpeech(phrase: String) {
        if (!Regex("[\\p{L}]+").containsMatchIn(phrase)) return
        val now = System.currentTimeMillis()
        val name = AssistantClockSettingsStore.load(this).name
        val addressed = AssistantVoiceCommandParser.containsSavedName(phrase, name)
        if (addressed) {
            reminderLastAddressedCommandAtMs = now
            MonitorLog.add(this, "REMINDER_PRESENCE_ADDRESS_WAIT quietMs=$reminderConversationQuietMs")
        }
        if (reminderFollowUps.isEmpty()) return
        var changed = false
        val acknowledgedIds = mutableListOf<Long>()
        val iterator = reminderFollowUps.listIterator()
        while (iterator.hasNext()) {
            val pending = iterator.next()
            if (pending.state != ReminderPresenceStore.WAITING_FOR_ACK) continue
            val age = now - pending.lastSpokenAtMs
            if (age in 0L..reminderAcknowledgementWindowMs) {
                iterator.remove()
                changed = true
                acknowledgedIds.add(pending.id)
                MonitorLog.add(this, "REMINDER_PRESENCE_ACK id=${pending.id} ageMs=$age" +
                    " addressed=$addressed")
            } else if (age > reminderAcknowledgementWindowMs) {
                iterator.set(pending.copy(state = ReminderPresenceStore.WAITING_FOR_PRESENCE))
                changed = true
                MonitorLog.add(this, "REMINDER_PRESENCE_WAIT id=${pending.id} reason=ack_expired")
            }
        }
        if (changed) saveReminderFollowUps()
        // Iterate first, mutate the main reminder list only after the iterator
        // is finished. This also removes acknowledged items from spoken lists.
        acknowledgedIds.forEach { completeReminderAfterPresence(it, "acknowledged") }
        if (!addressed) maybeRepeatReminderForPresence(now)
    }

    private fun maybeRepeatReminderForPresence(now: Long) {
        if (reminderFollowUpSpeakingId != -1L || destroyed || paused || !listening ||
            chatGptOwnsMicrophone || CassandraState.isTalking.value || conversationStarting ||
            commandConfirmationPending || reminderBeepBusy || timerAlarmBeeping ||
            timerAlarmText != null || intentPending || weatherPending ||
            speechBuffer != null || clarificationOriginalPhrase != null) return
        if (reminderLastAddressedCommandAtMs > 0L &&
            now - reminderLastAddressedCommandAtMs < reminderConversationQuietMs) {
            MonitorLog.add(this, "REMINDER_PRESENCE_DEFER quietRemainingMs=" +
                (reminderConversationQuietMs - (now - reminderLastAddressedCommandAtMs)))
            return
        }
        val pending = reminderFollowUps.firstOrNull {
            it.state == ReminderPresenceStore.WAITING_FOR_PRESENCE
        } ?: return
        reminderFollowUpSpeakingId = pending.id
        MonitorLog.add(this, "REMINDER_PRESENCE_REPEAT_START id=${pending.id}")
        speakCommandConfirmation("Напоминаю ещё раз: ${pending.text}", interruptible = false,
            protectedReminder = true) { played, reason ->
            if (destroyed || reminderFollowUpSpeakingId != pending.id) return@speakCommandConfirmation
            MonitorLog.add(this, "REMINDER_PRESENCE_REPEAT_DONE id=${pending.id}" +
                " played=$played reason=$reason")
            cancelCommandConfirmation()
            reminderFollowUpSpeakingId = -1L
            if (played) completeReminderAfterPresence(pending.id, "second_playback")
            wakeCapture?.resumeWake()
            // One detected presence event replays all already-missed reminders
            // sequentially, rather than requiring another spoken word for each.
            if (played) maybeRepeatReminderForPresence(System.currentTimeMillis())
        }
        // If a TTS gate unexpectedly refused playback, don't leave a fake busy flag.
        if (!commandConfirmationPending) reminderFollowUpSpeakingId = -1L
    }

    private fun expireReminderAckWindows() {
        val now = System.currentTimeMillis()
        var changed = false
        for (i in reminderFollowUps.indices) {
            val pending = reminderFollowUps[i]
            if (pending.state == ReminderPresenceStore.WAITING_FOR_ACK &&
                now - pending.lastSpokenAtMs > reminderAcknowledgementWindowMs) {
                reminderFollowUps[i] = pending.copy(
                    state = ReminderPresenceStore.WAITING_FOR_PRESENCE)
                MonitorLog.add(this, "REMINDER_PRESENCE_WAIT id=${pending.id} reason=ack_expired")
                changed = true
            }
        }
        if (changed) saveReminderFollowUps()
    }

    private val reminders = mutableListOf<AssistantReminderStore.Reminder>()
    private var noteAnswerCall: okhttp3.Call? = null
    private var reminderBeep: ToneGenerator? = null
    private var reminderBeepBusy = false
    private val reminderBeepTasks = mutableListOf<Runnable>()
    private val reminderScheduler = object : Runnable {
        override fun run() {
            if (destroyed) return
            val now = System.currentTimeMillis()
            var changed = false
            for (i in reminders.indices) {
                val r = reminders[i]
                if (r.firedMs == 0L && r.deadlineMs <= now) {
                    reminders[i] = r.copy(firedMs = now)
                    changed = true
                    MonitorLog.add(this@CassandraListeningService, "REMINDER_DUE id=${r.id}")
                    signalDashboardAlert("REMINDER_DUE")
                }
            }
            if (reminders.removeAll { it.firedMs > 0L && now - it.firedMs >= AssistantReminderStore.VISIBLE_MS }) {
                changed = true
            }
            if (changed) {
                AssistantReminderStore.save(this@CassandraListeningService, reminders)
                CassandraState.reminderRevision.intValue++
            }
            expireReminderAckWindows()
            refreshReminderScreen()
            announceNextReminder()
            mainHandler.postDelayed(this, 500L)
        }
    }

    private fun refreshReminderScreen() {
        val first = reminders.filter { it.firedMs > 0L }.minByOrNull { it.firedMs }
        CassandraState.reminderVisibleId.longValue = first?.id ?: -1L
        CassandraState.reminderVisibleText.value = first?.text.orEmpty()
        CassandraState.reminderVisibleDeadlineMs.longValue = first?.deadlineMs ?: 0L
    }

    private fun dismissReminder(id: Long) {
        if (id < 0L) return
        closeReminderPresence(id, "dismissed_from_ui")
        if (reminders.removeAll { it.id == id && it.firedMs > 0L }) {
            AssistantReminderStore.save(this, reminders)
            CassandraState.reminderRevision.intValue++
            MonitorLog.add(this, "REMINDER_DISMISSED id=$id")
            refreshReminderScreen()
        }
    }

    private fun deleteReminder(id: Long) {
        if (id < 0L) return
        closeReminderPresence(id, "deleted")
        if (!reminders.removeAll { it.id == id }) return
        AssistantReminderStore.save(this, reminders)
        CassandraState.reminderRevision.intValue++
        MonitorLog.add(this, "REMINDER_DELETED id=$id")
        refreshReminderScreen()
    }

    private fun createReminder(at: String?, event: String?) {
        val local = runCatching { java.time.LocalDateTime.parse(at) }.getOrNull()
        val text = event?.trim().orEmpty()
        val deadline = runCatching { local?.atZone(java.time.ZoneId.systemDefault())?.toInstant()?.toEpochMilli() }.getOrNull()
        val now = System.currentTimeMillis()
        if (deadline == null || deadline <= now || text.isBlank() || text.length > 300) {
            speakIntentMessage("Не удалось установить напоминание. Уточни будущую дату, время и текст")
            return
        }
        val id = (reminders.maxOfOrNull { it.id } ?: 0L).coerceAtLeast(now) + 1L
        val item = AssistantReminderStore.Reminder(id, deadline, text)
        reminders.add(item)
        if (!AssistantReminderStore.save(this, reminders)) {
            reminders.remove(item)
            speakIntentMessage("Не удалось сохранить напоминание")
            return
        }
        CassandraState.reminderRevision.intValue++
        MonitorLog.add(this, "REMINDER_CREATED id=$id at=$at text=$text")
        speakIntentMessage("Добавила напоминание на " +
            java.text.SimpleDateFormat("d MMMM, HH:mm", java.util.Locale("ru", "RU"))
                .format(java.util.Date(deadline)) + ": $text")
    }

    private fun announceNextReminder() {
        if (reminderBeepBusy || timerAlarmBeeping || timerAlarmText != null ||
            commandConfirmationPending || chatGptOwnsMicrophone ||
            paused || !listening || intentPending || weatherPending || CassandraState.isTalking.value) return
        val pending = reminders.filter { it.firedMs > 0L && !it.announced }.minByOrNull { it.firedMs } ?: return
        reminderBeepBusy = true
        val id = pending.id
        reminderBeep = runCatching { ToneGenerator(AudioManager.STREAM_MUSIC, 90) }.getOrNull()
        repeat(3) { n ->
            val job = Runnable {
                if (reminderBeepBusy) reminderBeep?.startTone(ToneGenerator.TONE_PROP_BEEP, 155)
            }
            reminderBeepTasks += job
            mainHandler.postDelayed(job, n * 330L)
        }
        val finish = Runnable {
            reminderBeep?.release()
            reminderBeep = null
            reminderBeepBusy = false
            val current = reminders.indexOfFirst { it.id == id }
            if (current < 0 || destroyed) return@Runnable
            reminders[current] = reminders[current].copy(announced = true)
            AssistantReminderStore.save(this, reminders)
            registerReminderFirstPlayback(id, pending.text)
            // Reminder announcements must finish even if Vosk hears speech.
            speakCommandConfirmation("Напоминаю: ${pending.text}", interruptible = false,
                protectedReminder = true) { played, reason ->
                if (!commandConfirmationPending || destroyed) return@speakCommandConfirmation
                MonitorLog.add(this, "REMINDER_SPOKEN id=$id played=$played reason=$reason")
                cancelCommandConfirmation()
                wakeCapture?.resumeWake()
                onReminderFirstSpeechFinished(id, played, reason)
            }
        }
        reminderBeepTasks += finish
        mainHandler.postDelayed(finish, 1150L)
    }

    private fun stopReminderScheduler() {
        mainHandler.removeCallbacks(reminderScheduler)
        reminderBeepTasks.forEach(mainHandler::removeCallbacks)
        reminderBeepTasks.clear()
        reminderBeep?.release()
        reminderBeep = null
        reminderBeepBusy = false
    }

    private var confirmationCompletion: ((Boolean, String) -> Unit)? = null
    private var catalogBargeDetector: CatalogSpeechBargeIn? = null
    private var catalogBargeArmed = false
    private var catalogBargeIgnoreFinal = false
    private var catalogBargeInterruptedAtMs = 0L
    private var catalogBargeInterruptText = ""
    // Barge-in acknowledgement is always fresh API speech. Never allow Vosk
    // to barge into this acknowledgement itself (speaker echo would loop).
    private val bargeAcknowledgments = listOf(
        "Окей", "Окей, слушаю", "Да, слушаю", "Слушаю"
    )
    // Diagnostic only: Vosk partials can be inspected without changing interruption rules.
    private var catalogPartialLastLogMs = 0L
    private var catalogPartialLastText = ""
    private var catalogPartialLastStopWord = false
    private var catalogPartialSeenCount = 0L
    private var catalogPlaybackStartedMs = 0L
    private val catalogDiagnosticTokenPattern = Regex("[\\p{L}\\p{N}]+")
    private val catalogDiagnosticStops = setOf(
        "стоп", "хватит", "замолчи", "остановись", "прекрати", "стой", "подожди", "погоди"
    )
    private val deviceLevels by lazy { AssistantDeviceLevels(this) }
    private var lastDeviceProfileDay: Boolean? = null
    private val deviceProfileTimer = object : Runnable {
        override fun run() {
            if (destroyed) return
            runCatching {
                val day = deviceLevels.isDayNow()
                if (lastDeviceProfileDay != day) {
                    lastDeviceProfileDay = day
                    deviceLevels.applySavedProfile(day)
                }
            }.onFailure {
                MonitorLog.add(this@CassandraListeningService,
                    "DEVICE_PROFILE_TIMER_ERROR ${it.javaClass.simpleName}: ${it.message}")
            }
            mainHandler.postDelayed(this, 30_000L)
        }
    }
    // Assemble Vosk finals around the spoken assistant name. Unaddressed speech
    // is held only as a short pre-roll; it is never sent to a meaning API.
    private data class SpeechFragment(val text: String, val atMs: Long)
    private val speechPreRoll = ArrayDeque<SpeechFragment>()
    private val speechPreRollMs = 2_500L
    private val speechAfterFinalMs = 1_200L
    private val speechAfterPartialMs = 2_500L
    private val speechBareNameWaitMs = 6_000L
    private val speechMaxAssemblyMs = 22_000L
    private var speechBuffer: StringBuilder? = null
    private var speechStartedMs = 0L
    private var speechLastFinalMs = 0L
    // A versioned, speculative meaning request runs while we await additional Vosk finals.
    // Its outcome is NEVER allowed to execute a command before the assembled text is sealed.
    private var speculativePhrase: String? = null
    private var speculativeOutcome: AssistantIntentClassifier.Outcome? = null
    private var speculativeSealedPhrase: String? = null
    private val speechDispatch = Runnable { flushAssembledSpeech("quiet_window") }

    private fun resetSpeechAssembly() {
        mainHandler.removeCallbacks(speechDispatch)
        if (speculativePhrase != null && intentPending) cancelIntentRequest()
        speculativePhrase = null
        speculativeOutcome = null
        speculativeSealedPhrase = null
        speechBuffer = null
        speechPreRoll.clear()
        speechStartedMs = 0L
        speechLastFinalMs = 0L
    }

    private fun flushAssembledSpeech(reason: String) {
        mainHandler.removeCallbacks(speechDispatch)
        val result = speechBuffer?.toString()?.trim().orEmpty()
        speechBuffer = null
        speechStartedMs = 0L
        speechLastFinalMs = 0L
        speechPreRoll.clear()
        if (result.isBlank() || destroyed || paused || !listening ||
            chatGptOwnsMicrophone || commandConfirmationPending) return
        MonitorLog.add(this, "COMMAND_ASSEMBLY_DISPATCH reason=$reason text=\"${diagnosticSpeechText(result)}\"")
        val savedName = AssistantClockSettingsStore.load(this).name
        if (!AssistantVoiceCommandParser.isAllowedAddressedSpeech(result, savedName)) {
            discardSpeculativeIntent()
            MonitorLog.add(this, "COMMAND_FILTER_REJECTED stage=flush text=\"${diagnosticSpeechText(result)}\"")
            return
        }
        if (speculativePhrase == result) {
            val ready = speculativeOutcome
            if (ready != null) {
                // The API finished before the local end-of-command decision.
                speculativePhrase = null
                speculativeOutcome = null
                speculativeSealedPhrase = null
                MonitorLog.add(this, "INTENT_SPECULATIVE_COMMIT source=cached")
                deliverIntentOutcome(ready, result, 0L)
                return
            }
            if (intentPending) {
                speculativeSealedPhrase = result
                MonitorLog.add(this, "INTENT_SPECULATIVE_SEALED awaiting_result=true")
                return
            }
        }
        discardSpeculativeIntent()
        dispatchCompleteSpeechCommand(result)
    }

    private fun discardSpeculativeIntent() {
        if (speculativePhrase != null && intentPending) cancelIntentRequest()
        speculativePhrase = null
        speculativeOutcome = null
        speculativeSealedPhrase = null
    }

    /** No semantic completeness guesses in the Vosk assembler. A new finalized
     * fragment revises the current API preview; only the sealed version may act.
     * Commands already implemented locally keep their fast, non-network path.
     */
    private fun shouldPreviewMeaning(text: String, name: String): Boolean {
        if (AssistantVoiceCommandParser.isBareName(text, name) ||
            AssistantVoiceCommandParser.isDirectChatGptGreeting(text, name)) return false
        // These commands are dispatched synchronously on the local route.
        // Avoid an expensive preview that would be cancelled at dispatch.
        val tokens = normalizedWords(text)
        if (tokens.any { it.startsWith("секундомер") }) return false
        if (tokens.any { it.startsWith("заметк") || it.startsWith("заметок") ||
                it.startsWith("напоминан") || it.startsWith("будильник") } &&
            tokens.any { it in setOf("список", "перечисли", "какие", "какой", "покажи", "удали", "удалить") }) return false
        if (pendingVoiceDeletion != null) return false
        return true
    }

    private fun previewCurrentSpeech(name: String) {
        val current = speechBuffer?.toString()?.trim().orEmpty()
        if (current.isEmpty() || !AssistantVoiceCommandParser.hasSupportedCommandMarker(current, name) ||
            !shouldPreviewMeaning(current, name)) {
            discardSpeculativeIntent()
            return
        }
        if (current == speculativePhrase) return
        discardSpeculativeIntent()
        speculativePhrase = current
        MonitorLog.add(this, "INTENT_SPECULATIVE_REVISION text=\"${diagnosticSpeechText(current)}\"")
        submitIntentToApi(current, speculative = true)
        if (!intentPending) speculativePhrase = null
    }

    private fun scheduleSpeechFlush(delayMs: Long) {
        mainHandler.removeCallbacks(speechDispatch)
        val remaining = (speechMaxAssemblyMs -
            (SystemClock.elapsedRealtime() - speechStartedMs)).coerceAtLeast(0L)
        mainHandler.postDelayed(speechDispatch, minOf(delayMs, remaining))
    }

    private fun recordSpeechFragment(phrase: String, name: String) {
        val now = SystemClock.elapsedRealtime()
        while (speechPreRoll.isNotEmpty() &&
            now - speechPreRoll.first().atMs > speechPreRollMs) speechPreRoll.removeFirst()
        val hasName = AssistantVoiceCommandParser.containsSavedName(phrase, name)
        val active = speechBuffer
        if (active != null && hasName) {
            flushAssembledSpeech("next_wake_name")
        }
        if (speechBuffer == null && !hasName && pendingNameOnly == null) {
            // Limit old unrelated conversation: at most two short nearby finals.
            speechPreRoll.addLast(SpeechFragment(phrase, now))
            while (speechPreRoll.size > 2) speechPreRoll.removeFirst()
            MonitorLog.add(this, "COMMAND_ASSEMBLY_UNADDRESSED savedName=\"$name\" text=\"${diagnosticSpeechText(phrase)}\"")
            return
        }
        if (speechBuffer == null) {
            val pendingName = pendingNameOnly
            if (pendingName != null) cancelPendingNameCommand()
            // Do not prepend unrelated YouTube or room speech to an addressed command.
            val prior = ""
            speechBuffer = StringBuilder()
            if (prior.isNotBlank()) speechBuffer?.append(prior)?.append(' ')
            if (pendingName != null) speechBuffer?.append(pendingName)?.append(' ')
            speechStartedMs = now
            speechPreRoll.clear()
            MonitorLog.add(this, "COMMAND_ASSEMBLY_STARTED preroll=${prior.isNotBlank()}" +
                " nameOnly=${pendingName != null}")
        }
        speechBuffer?.append(phrase)?.append(' ')
        speechLastFinalMs = now
        MonitorLog.add(this, "COMMAND_ASSEMBLY_FRAGMENT text=\"${diagnosticSpeechText(phrase)}\"" +
            " elapsedMs=${now - speechStartedMs}")
        // The exact wake greeting is an explicit exception: launch ChatGPT immediately,
        // with no quiet-window wait or intent API call. It also works when Vosk
        // delivers the name and the greeting as separate final fragments.
        val immediateGreeting = speechBuffer?.toString()?.trim().orEmpty()
        if (!AssistantVoiceCommandParser.isBareName(immediateGreeting, name) &&
            AssistantVoiceCommandParser.isDirectChatGptGreeting(immediateGreeting, name)) {
            resetSpeechAssembly()
            cancelPendingNameCommand()
            MonitorLog.add(this, "VOICE_COMMAND_CHATGPT_HELLO_IMMEDIATE text=\"${diagnosticSpeechText(immediateGreeting)}\"")
            performRecognizedCommand(AssistantVoiceCommandParser.Action.OPEN_CHATGPT, immediateGreeting)
            return
        }
        // Every command follows the same acoustic pause rule, irrespective of
        // words or missing parameters. The API decides whether to CLARIFY.
        val assembledText = speechBuffer?.toString()?.trim().orEmpty()
        val waitMs = if (AssistantVoiceCommandParser.isBareName(assembledText, name)) {
            speechBareNameWaitMs
        } else {
            speechAfterFinalMs
        }
        MonitorLog.add(this, "COMMAND_ASSEMBLY_UNIVERSAL_WAIT waitMs=$waitMs " +
            "text=\"${diagnosticSpeechText(assembledText)}\"")
        scheduleSpeechFlush(waitMs)
        previewCurrentSpeech(name)
    }

    private var pendingAlarmPrefix: String? = null
    private val alarmContinuationDelayMs = 4_000L
    private val pendingAlarmTimeout = Runnable {
        val prefix = pendingAlarmPrefix ?: return@Runnable
        pendingAlarmPrefix = null
        MonitorLog.add(this, "ALARM_COMMAND_CONTINUATION_TIMEOUT text=\"${diagnosticSpeechText(prefix)}\"")
        submitIntentToApi(prefix)
    }
    private fun cancelPendingAlarmPrefix() {
        mainHandler.removeCallbacks(pendingAlarmTimeout)
        pendingAlarmPrefix = null
    }
    private fun needsAlarmContinuation(phrase: String): Boolean {
        val text = phrase.lowercase(java.util.Locale.ROOT).replace('ё', 'е').trim()
        if (!text.contains("будильник") || !text.contains("постав")) return false
        // Wait only if the ASR final ended before any meaningful date/time specification.
        val tail = text.substringAfter("будильник").trim().trimEnd('.', ',', '?')
        return tail.isEmpty() || tail == "на" || tail == "на сегодня" ||
            tail == "сегодня на" || tail == "на завтра" || tail == "завтра на"
    }
    private var pendingNameOnly: String? = null
    private val bareNameDelayMs = 1_500L
    private val abandonPendingName = Runnable {
        pendingNameOnly = null
        MonitorLog.add(this, "VOICE_COMMAND_NAME_CONTINUATION_NOT_FINALIZED")
    }
    private val bareNameLaunch = Runnable {
        if (pendingNameOnly != null) {
            pendingNameOnly = null
            MonitorLog.add(this, "VOICE_COMMAND_BARE_NAME_IGNORED reason=experiment_requires_hello")
        }
    }

    private fun cancelPendingNameCommand() {
        mainHandler.removeCallbacks(bareNameLaunch)
        mainHandler.removeCallbacks(abandonPendingName)
        pendingNameOnly = null
    }
    private val idleTimeoutMs = 10_000L
    private val idleCheck = object : Runnable {
        override fun run() {
            if (destroyed || !CassandraState.isTalking.value) return
            // Responses API searches and queued Realtime audio are active speech,
            // not silence. Start the 10-second clock only when playback ends.
            if (realtimeClient?.hasPendingSpeechOrSearch() == true || conversationStarting) {
                lastConversationEvent = SystemClock.elapsedRealtime()
            }
            if (SystemClock.elapsedRealtime() - lastConversationEvent >= idleTimeoutMs) {
                CassandraState.showConversationLog.value = false
                endConversation("10 секунд без общения — возвращаю часы", true)
            } else {
                mainHandler.postDelayed(this, 1_000L)
            }
        }
    }

    override fun onBind(intent: Intent?): IBinder? = null

    override fun onCreate() {
        super.onCreate()
        CassandraState.serviceActive.value = true
        audioCaptureDiagnostic = AudioCaptureDiagnostic(this, mainHandler)
        audioCaptureDiagnostic.start()
        createNotificationChannel()
        try {
            // Required promptly after startForegroundService() on API 26+.
            startForeground(NOTIFICATION_ID, buildNotification("Запускается…"))
        } catch (error: Exception) {
            CassandraState.status.value = "Не удалось запустить службу: ${error.message}"
            stopSelf()
            return
        }
        alarms.clear()
        alarms.addAll(AssistantAlarmStore.load(this))
        CassandraState.alarmRevision.intValue++
        refreshNextAlarm()
        mainHandler.post(alarmScheduler)
        reminderFollowUps.clear()
        reminderFollowUps.addAll(ReminderPresenceStore.load(this))
        // A stopped service cannot guarantee a completed first narration.
        // On restart, replay is still possible at the next presence cue.
        for (i in reminderFollowUps.indices) {
            val pending = reminderFollowUps[i]
            if (pending.state == ReminderPresenceStore.WAITING_FOR_FIRST_PLAYBACK) {
                reminderFollowUps[i] = pending.copy(
                    state = ReminderPresenceStore.WAITING_FOR_PRESENCE)
            }
        }
        saveReminderFollowUps()
        MonitorLog.add(this, "REMINDER_PRESENCE_RESTORED count=${reminderFollowUps.size}")
        reminders.clear()
        reminders.addAll(AssistantReminderStore.load(this))
        CassandraState.reminderRevision.intValue++
        refreshReminderScreen()
        mainHandler.post(reminderScheduler)
        mainHandler.post(deviceProfileTimer)
        wakeLock = runCatching {
            (getSystemService(Context.POWER_SERVICE) as PowerManager).newWakeLock(
                PowerManager.PARTIAL_WAKE_LOCK, "Angelika:CassandraListening"
            )
        }.getOrNull()
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        if (intent?.action == ACTION_STOP_ALL) {
            stopEverything()
            return START_NOT_STICKY
        }
        // Ignore delayed/misordered start requests after explicit user exit.
        if (ExitControl.isStopped(this)) {
            stopEverything()
            return START_NOT_STICKY
        }
        when (intent?.action) {
            ACTION_DELETE_ALARM -> deleteAlarm(intent.getLongExtra(EXTRA_ALARM_ID, -1L))
            ACTION_STOP_RINGING_ALARM -> stopRingingAlarm("screen_button")
            ACTION_DISMISS_REMINDER -> dismissReminder(intent?.getLongExtra(EXTRA_REMINDER_ID, -1L) ?: -1L)
            ACTION_DELETE_REMINDER -> deleteReminder(intent?.getLongExtra(EXTRA_REMINDER_ID, -1L) ?: -1L)
            ACTION_DELETE_NOTE -> {
                val id = intent?.getLongExtra(EXTRA_NOTE_ID, -1L) ?: -1L
                if (id > 0L) {
                    val all = AssistantNoteStore.load(this).toMutableList()
                    if (all.removeAll { it.id == id } && AssistantNoteStore.save(this, all)) {
                        CassandraState.noteRevision.intValue++
                        MonitorLog.add(this, "NOTE_DELETED id=$id")
                    }
                }
            }
            ACTION_CANCEL_TIMER_UI -> {
                if (timerDeadlineElapsedMs > 0L || timerAlarmText != null ||
                    CassandraState.timerRemainingSeconds.longValue >= 0L) {
                    clearSingleTimer()
                    MonitorLog.add(this, "TIMER_CANCELLED_FROM_CLOCK")
                }
            }
            ACTION_PAUSE -> pauseListening()
            ACTION_RELOAD_ASSISTANT_NAME -> reloadAssistantName()
            ACTION_SYNC_DEVICE_PROFILES -> {
                lastDeviceProfileDay = null
                mainHandler.removeCallbacks(deviceProfileTimer)
                mainHandler.post(deviceProfileTimer)
            }
            ACTION_CHATGPT_FOREGROUND -> handoffToChatGpt()
            ACTION_CHATGPT_LEFT -> returnFromChatGpt()
            ACTION_CONFIRM_VOICE_ENDED -> confirmVoiceEnded()
            ACTION_TALK -> startConversation(activatedByVosk = false)
            ACTION_END_TALK -> endConversation("Разговор завершён", true)
            ACTION_TOGGLE_MIC_GUARD -> {
                val newMode = !CassandraState.micGuardEnabled.value
                CassandraState.micGuardEnabled.value = newMode
                realtimeClient?.setMicGuardEnabled(newMode)
                CassandraState.log(if (newMode)
                    "Эхо-защита ВКЛ: микрофон заглушается при ответе, перебивание недоступно"
                    else "Эхо-защита ВЫКЛ: микрофон открыт, перебивание доступно")
            }
            ACTION_START, null -> requestListening()
        }
        // Intentional: we do not silently re-create a microphone service
        // after the OS kills the whole process. Reopen the app to restart it.
        return START_NOT_STICKY
    }

    private fun stopEverything() {
        destroyed = true
        paused = true
        chatGptOwnsMicrophone = false
        mainHandler.removeCallbacks(idleCheck)
        mainHandler.removeCallbacks(deviceProfileTimer)
        clearSingleTimer()
        stopReminderScheduler()
        mainHandler.removeCallbacks(alarmScheduler)
        stopRingingAlarm("service_stopped")
        cancelPendingNameCommand()
        resetSpeechAssembly()
        clearClarification("microphone_or_service_stopped")
        cancelPendingAlarmPrefix()
        cancelIntentRequest()
        cancelWeatherRequest()
        cancelCommandConfirmation()
        conversationStarting = false
        CassandraState.isTalking.value = false
        val client = realtimeClient
        realtimeClient = null
        runCatching { client?.close() }
        releaseRecognizer() // WakeAudioCapture.stop() releases AudioRecord.
        audioCaptureDiagnostic.snapshot("USER_EXIT_AFTER_RELEASE")
        audioCaptureDiagnostic.stop()
        runCatching { model?.close() }
        model = null
        modelLoading = false
        CassandraState.isModelReady.value = false
        CassandraState.serviceActive.value = false
        CassandraState.status.value = "Полностью остановлено"
        releaseCpuWakeLock()
        ChatGptBridge.clearVoiceRequest(this)
        ChatGptBridge.setBackgroundSession(this, false)
        MonitorLog.add(this, "USER_EXIT_MIC_RELEASED_SERVICE_STOPPED")
        @Suppress("DEPRECATION")
        stopForeground(true)
        stopSelf()
    }

    /** Release the actual AudioRecord, not merely the Vosk recognizer. */
    private fun handoffToChatGpt() {
        if (chatGptOwnsMicrophone) return
        reminderLastAddressedCommandAtMs = System.currentTimeMillis()
        chatGptOwnsMicrophone = true
        cancelIntentRequest()
        cancelWeatherRequest()
        cancelCommandConfirmation()
        if (CassandraState.isTalking.value || conversationStarting) {
            endConversation("ChatGPT открыт — освобождаю микрофон", false)
        }
        releaseRecognizer()
        CassandraState.status.value = "ChatGPT: микрофон освобождён"
        updateNotification("ChatGPT использует микрофон")
        MonitorLog.add(this, "MIC_RELEASED_FOR_CHATGPT")
        audioCaptureDiagnostic.snapshot("CHATGPT_HANDOFF")
    }

    /** Only after ChatGPT leaves the foreground; not when its Voice screen closes. */
    private fun returnFromChatGpt() {
        if (!chatGptOwnsMicrophone) return
        reminderLastAddressedCommandAtMs = System.currentTimeMillis()
        chatGptOwnsMicrophone = false
        MonitorLog.add(this, "CHATGPT_LEFT_FOREGROUND")
        if (!paused && !destroyed) requestListening()
        else updateNotification("На паузе")
    }

    /** Explicit user confirmation: never infer the end from a single audio zero. */
    private fun confirmVoiceEnded() {
        ChatGptBridge.confirmEndedByUser(this)
        chatGptOwnsMicrophone = false
        paused = false
        val resumeStartedAt = SystemClock.elapsedRealtime()
        MonitorLog.add(this, "VOSK_RESUME_AFTER_CONFIRMED_END begin")
        requestListening()
        MonitorLog.add(this, "VOSK_RESUME_REQUEST_RETURNED durationMs=${SystemClock.elapsedRealtime() - resumeStartedAt}")
    }

    private fun requestListening() {
        if (!AccessibilityGate.isEnabled(this)) {
            releaseRecognizer()
            CassandraState.status.value = "Включите Accessibility для ChatGPT"
            updateNotification("Требуется служба Accessibility")
            MonitorLog.add(this, "WAKE_BLOCKED_ACCESSIBILITY_OFF")
            return
        }
        if (chatGptOwnsMicrophone) return
        if (ChatGptBridge.backgroundSessionActive(this)) {
            CassandraState.status.value = "Фоновый ChatGPT: ожидаю подтверждение завершения"
            MonitorLog.add(this, "VOSK_BLOCKED_BACKGROUND_SESSION")
            return
        }
        if (destroyed || commandConfirmationPending || intentPending) return
        if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) !=
            PackageManager.PERMISSION_GRANTED
        ) {
            CassandraState.status.value = "Нет разрешения на микрофон"
            updateNotification("Микрофон не разрешён")
            return
        }
        paused = false
        if (CassandraState.isTalking.value || conversationStarting) return
        if (listening) return
        if (model != null) {
            startRecognizer()
        } else {
            loadModelIfNeeded()
        }
    }

    private fun loadModelIfNeeded() {
        if (destroyed || modelLoading || model != null) return
        modelLoading = true
        CassandraState.status.value = "Загружаю локальную модель Vosk…"
        updateNotification("Загрузка модели Vosk")

        StorageService.unpack(
            applicationContext,
            MODEL_ASSET_FOLDER,
            "vosk-model",
            { loadedModel ->
                mainHandler.post {
                    modelLoading = false
                    if (destroyed) {
                        loadedModel.close()
                        return@post
                    }
                    model = loadedModel
                    CassandraState.isModelReady.value = true
                    if (!paused && !chatGptOwnsMicrophone) startRecognizer() else {
                        CassandraState.status.value = "Прослушивание приостановлено"
                        updateNotification("На паузе")
                    }
                }
            },
            { error ->
                mainHandler.post {
                    modelLoading = false
                    if (!destroyed) {
                        CassandraState.status.value = "Ошибка модели: ${error.message}"
                        updateNotification("Ошибка загрузки модели")
                    }
                }
            }
        )
    }

    private fun startRecognizer() {
        if (!AccessibilityGate.isEnabled(this)) {
            releaseRecognizer()
            CassandraState.status.value = "Accessibility выключена — Vosk остановлен"
            MonitorLog.add(this, "WAKE_BLOCKED_ACCESSIBILITY_OFF")
            return
        }
        val readyModel = model ?: return
        if (destroyed || paused || chatGptOwnsMicrophone || listening || conversationStarting ||
            commandConfirmationPending || intentPending || CassandraState.isTalking.value) return
        try {
            val capture = wakeCapture?.takeIf { it.active } ?: WakeAudioCapture(
                context = this,
                model = readyModel,
                onRecognizedPhrase = { phrase ->
                    handleRecognizedPhrase(phrase)
                },
                onPartial = { partial ->
                    if (listening && commandConfirmationPending && catalogBargeArmed &&
                        clarificationOriginalPhrase == null) {
                        logCatalogPartialForDiagnostics(partial)
                        // During local interruptible API speech, any nonblank
                        // Vosk partial interrupts, including single words.
                        // As requested, no lexical filter; echo may trigger it.
                        if (partial.isNotBlank()) {
                            MonitorLog.add(this, "SKILL_NARRATION_ANY_WORD_PARTIAL text=\"" +
                                diagnosticSpeechText(partial) + "\" action=interrupt")
                            interruptCatalogNarration("vosk_partial_any_word", partial)
                        }
                    } else if (listening && clarificationOriginalPhrase != null) {
                        // Do not treat a CLARIFY reply as a narration barge-in on
                        // any provisional Vosk word. Wait for a final fragment.
                        CassandraState.partialResult.value = partial.ifBlank { "—" }
                        if (partial.isNotBlank() && clarificationDeferredPending &&
                            !commandConfirmationPending) {
                            // A following word has started but is not FINAL yet.
                            scheduleDeferredClarification(clarificationDeferredQuietMs)
                        }
                    } else if (listening && !commandConfirmationPending) {
                        CassandraState.partialResult.value = partial.ifBlank { "—" }
                        CassandraState.wakeVoskHypothesis.value = partial.ifBlank { "—" }
                        if (partial.isNotBlank()) {
                            CassandraState.lastRecognizedTextElapsedMs.longValue =
                                SystemClock.elapsedRealtime()
                            // A second utterance has begun. Do NOT launch ChatGPT
                            // from the bare name while Vosk is still decoding it.
                            if (speechBuffer != null) {
                                val elapsed = SystemClock.elapsedRealtime() - speechStartedMs
                                if (elapsed < speechMaxAssemblyMs) {
                                    // Any nonblank partial is evidence of ongoing speech,
                                    // independently of the words already recognized.
                                    scheduleSpeechFlush(speechAfterPartialMs)
                                }
                            }
                            if (pendingAlarmPrefix != null) {
                                mainHandler.removeCallbacks(pendingAlarmTimeout)
                                mainHandler.postDelayed(pendingAlarmTimeout, 8_000L)
                            }
                            if (pendingNameOnly != null) {
                                mainHandler.removeCallbacks(bareNameLaunch)
                                mainHandler.removeCallbacks(abandonPendingName)
                                mainHandler.postDelayed(abandonPendingName, 8_000L)
                            }
                        }
                    }
                },
                onCaptureError = { error ->
                    if (!destroyed) {
                        releaseRecognizer()
                        CassandraState.status.value = "Ошибка микрофона/Vosk: $error"
                        updateNotification("Ошибка микрофона")
                    }
                },
                onDiagnostic = { message -> CassandraState.log(message) },
                onInputLevel = { level -> CassandraState.micInputLevel.floatValue = level }
            ).also { it.start(); wakeCapture = it }
            // This is a NEW wake-listening session. Never display a trigger
            // left over from the conversation that has just ended.
            CassandraState.wakeVoskHypothesis.value = "—"
            CassandraState.partialResult.value = "—"
            capture.resumeWake()
            listening = true
            acquireCpuWakeLock()
            CassandraState.isListening.value = true
            CassandraState.status.value = "Слушаю · Vosk RU (полный словарь)"
            CassandraState.partialResult.value = "—"
            updateNotification("Слушаю слово «${AssistantClockSettingsStore.load(this).name}»")
        } catch (error: Exception) {
            releaseRecognizer()
            CassandraState.status.value = "Ошибка Vosk: ${error.message}"
            updateNotification("Ошибка распознавания")
        }
    }

    /** Only re-create Vosk's local capture to apply a changed wake name.
     * Never restart a microphone owned by ChatGPT Voice or a paused service.
     */
    private fun reloadAssistantName() {
        if (destroyed || paused || chatGptOwnsMicrophone ||
            CassandraState.isTalking.value || conversationStarting || commandConfirmationPending) return
        releaseRecognizer()
        requestListening()
        MonitorLog.add(this, "WAKE_NAME_RELOADED")
    }

    private fun pauseListening() {
        CassandraState.isProcessingCommand.value = false
        cancelPendingNameCommand()
        resetSpeechAssembly()
        clearClarification("microphone_or_service_stopped")
        cancelPendingAlarmPrefix()
        cancelIntentRequest()
        cancelWeatherRequest()
        cancelCommandConfirmation()
        paused = true
        if (CassandraState.isTalking.value) endConversation("Остановлено", false)
        releaseRecognizer()
        CassandraState.partialResult.value = "—"
        CassandraState.wakeVoskHypothesis.value = "—"
        CassandraState.micInputLevel.floatValue = 0f
        CassandraState.status.value = "Прослушивание остановлено (служба на паузе)"
        updateNotification("На паузе")
    }

    private fun releaseRecognizer() {
        cancelPendingNameCommand()
        resetSpeechAssembly()
        clearClarification("microphone_or_service_stopped")
        cancelPendingAlarmPrefix()
        cancelIntentRequest()
        cancelWeatherRequest()
        listening = false
        CassandraState.isListening.value = false
        wakeCapture?.stop()
        wakeCapture = null
        CassandraState.micInputLevel.floatValue = 0f
        releaseCpuWakeLock()
    }

    // Log Vosk text verbatim (apart from control characters/length limits),
    // without ever changing the phrase passed to the command parser.
    private fun diagnosticSpeechText(text: String): String =
        text.replace('\n', ' ').replace('\r', ' ').replace('\t', ' ')
            .replace('"', '\'').take(260)

    /** Diagnostic only. Capture evolving Vosk hypotheses during speaker playback.
     * Throttled to at most one ordinary sample per 800ms; a newly spotted
     * stop token is logged immediately. This method never affects detection.
     */
    private fun logCatalogPartialForDiagnostics(partial: String) {
        if (partial.isBlank()) return
        catalogPartialSeenCount++
        val normalized = partial.lowercase(java.util.Locale.ROOT).replace('ё', 'е')
        val tokens = catalogDiagnosticTokenPattern.findAll(normalized).map { it.value }.toList()
        val stopWord = tokens.any { it in catalogDiagnosticStops }
        val explicitlyAddressedStop = catalogBargeDetector?.isExplicitPartialStop(partial) == true
        val now = SystemClock.elapsedRealtime()
        if (partial != catalogPartialLastText &&
            (now - catalogPartialLastLogMs >= 800L || (stopWord && !catalogPartialLastStopWord))) {
            val sinceAudioMs = (now - catalogPlaybackStartedMs).coerceAtLeast(0L)
            MonitorLog.add(this, "SKILL_NARRATION_VOSK_PARTIAL elapsedMs=$sinceAudioMs" +
                " seen=$catalogPartialSeenCount stopWord=$stopWord" +
                " explicitNameStop=$explicitlyAddressedStop text=\"" +
                diagnosticSpeechText(partial) + "\"")
            catalogPartialLastLogMs = now
            catalogPartialLastText = partial
        }
        catalogPartialLastStopWord = stopWord
    }

    /** Dispatch commands ONLY after a finalized Vosk phrase.
     * Every command must include the user-configured assistant name.
     * A standalone name waits briefly so a following separate Vosk utterance
     * ("выключи микрофон") can be combined with it.
     */
    private fun handleRecognizedPhrase(phrase: String) {
        if (ringingAlarmId >= 0L && Regex("[\\p{L}]+").containsMatchIn(phrase)) {
            // Alarm is the sole exception: ANY recognized word, no wake phrase.
            resetSpeechAssembly()
            stopRingingAlarm("recognized_word")
            return
        }
        if (destroyed || paused || chatGptOwnsMicrophone || !listening ||
            CassandraState.isTalking.value || phrase.isBlank()) return
        MonitorLog.add(this, "VOICE_COMMAND_FINAL text=\"" + diagnosticSpeechText(phrase) +
            "\" confirmationPending=$commandConfirmationPending catalogArmed=$catalogBargeArmed")
        // Keep the screen's Vosk recognition line current even when a CLARIFY
        // continuation returns early, without changing the text sent to the API.
        if (!commandConfirmationPending || clarificationOriginalPhrase != null) {
            CassandraState.wakeVoskHypothesis.value = phrase
            CassandraState.partialResult.value = phrase
            CassandraState.lastResult.value = phrase
            CassandraState.lastRecognizedTextElapsedMs.longValue = SystemClock.elapsedRealtime()
        }
        // Do not allow our own TTS to acknowledge itself. While the initial
        // reminder is speaking the barge-in path retains its existing behavior.
        if (!commandConfirmationPending) observeReminderPresenceSpeech(phrase)
        // CLARIFY is a conversational continuation, not a yes/no confirmation.
        // Intercept it BEFORE the generic TTS gate drops recognized speech.
        if (acceptClarificationFragment(phrase)) return
        if (commandConfirmationPending) {
            if (catalogBargeArmed) {
                // Backup path if the recognizer emits a final result without
                // a partial. No semantic/echo filter for catalog interruption.
                MonitorLog.add(this, "SKILL_NARRATION_ANY_WORD_FINAL text=\"" +
                    diagnosticSpeechText(phrase) + "\" action=interrupt")
                interruptCatalogNarration("vosk_final_any_word", phrase)
            } else {
                MonitorLog.add(this, "VOICE_COMMAND_FINAL_IGNORED reason=confirmation_pending")
            }
            return
        }
        // The final fragment that interrupted local speech may still contain
        // speaker echo. Drop it, then recognize the user's next utterance normally.
        if (catalogBargeIgnoreFinal) {
            catalogBargeIgnoreFinal = false
            val ageMs = SystemClock.elapsedRealtime() - catalogBargeInterruptedAtMs
            val stem = catalogBargeInterruptText.trim().lowercase(java.util.Locale.ROOT)
            val finalText = phrase.trim().lowercase(java.util.Locale.ROOT)
            if (ageMs in 0L..3_000L && stem.isNotBlank() &&
                (finalText.contains(stem) || stem.contains(finalText))) {
                MonitorLog.add(this, "SKILL_NARRATION_INTERRUPT_FINAL_SKIPPED ageMs=$ageMs" +
                    " reason=duplicate_of_partial text=\"${diagnosticSpeechText(phrase)}\"")
                return
            }
        }
        val name = AssistantClockSettingsStore.load(this).name
        if (pendingVoiceDeletion != null && handleDeleteConfirmation(phrase, name)) {
            resetSpeechAssembly()
            return
        }
        // A bare wake name enters the assembler but will be ignored after its
        // quiet window. Only the explicit name + привет greeting opens ChatGPT.
        recordSpeechFragment(phrase, name)
    }

    private fun dispatchCompleteSpeechCommand(phrase: String) {
        if (destroyed || paused || !listening || chatGptOwnsMicrophone ||
            commandConfirmationPending || intentPending) return
        val name = AssistantClockSettingsStore.load(this).name
        val alarmPrefix = pendingAlarmPrefix
        if (alarmPrefix != null) cancelPendingAlarmPrefix()
        // If the next Vosk final carries its own wake name, it is a new command.
        val joinedAlarm = if (alarmPrefix != null &&
            !AssistantVoiceCommandParser.containsSavedName(phrase, name)) {
            MonitorLog.add(this, "ALARM_COMMAND_CONTINUATION_MERGED prefix=\"${diagnosticSpeechText(alarmPrefix)}\" next=\"${diagnosticSpeechText(phrase)}\"")
            "$alarmPrefix $phrase"
        } else phrase
        val previousName = pendingNameOnly
        if (previousName != null) cancelPendingNameCommand()
        val completePhrase = if (previousName != null) "$previousName $joinedAlarm" else joinedAlarm
        if (!AssistantVoiceCommandParser.isAllowedAddressedSpeech(completePhrase, name)) {
            MonitorLog.add(this, "COMMAND_FILTER_REJECTED stage=dispatch text=\"" +
                diagnosticSpeechText(completePhrase) + "\"")
            return
        }
        // The bare wake name does not launch ChatGPT during ASR experiments.
        // Only an explicit exact greeting can do so without the intent API.
        if (AssistantVoiceCommandParser.isBareName(completePhrase, name)) {
            MonitorLog.add(this, "VOICE_COMMAND_BARE_NAME_IGNORED reason=experiment_requires_hello")
        } else if (needsAlarmContinuation(completePhrase)) {
            pendingAlarmPrefix = completePhrase
            mainHandler.postDelayed(pendingAlarmTimeout, alarmContinuationDelayMs)
            MonitorLog.add(this, "ALARM_COMMAND_CONTINUATION_PENDING text=\"${diagnosticSpeechText(completePhrase)}\"")
        } else if (handleListVoiceCommand(completePhrase, name)) {
            // List enumeration and deletion use stable IDs; no API needed.
        } else if (handleStopwatchVoiceCommand(completePhrase, name)) {
            // Stopwatch runs locally, without a paid API call.
        } else if (AssistantVoiceCommandParser.isDirectChatGptGreeting(completePhrase, name)) {
            MonitorLog.add(this, "VOICE_COMMAND_CHATGPT_DIRECT_MATCH text=\"" +
                diagnosticSpeechText(completePhrase) + "\"")
            performRecognizedCommand(AssistantVoiceCommandParser.Action.OPEN_CHATGPT, completePhrase)
        } else {
            submitIntentToApi(completePhrase)
        }
    }

    // Positions refer to the LAST spoken list. Deletion never renumbers that snapshot.
    private enum class SpokenListKind { NOTES, ALARMS, REMINDERS }
    private data class SpokenListSnapshot(val kind: SpokenListKind, val ids: List<Long>)
    private data class PendingVoiceDeletion(
        val kind: SpokenListKind, val id: Long, val description: String,
        val number: Int?, val requestedAt: Long
    )
    private var lastSpokenList: SpokenListSnapshot? = null
    private var pendingVoiceDeletion: PendingVoiceDeletion? = null

    private fun normalizedWords(text: String): List<String> =
        Regex("[\\p{L}\\d]+")
            .findAll(text.lowercase(java.util.Locale("ru", "RU")).replace('ё', 'е'))
            .map { it.value }.toList()

    private fun spokenKind(tokens: List<String>): SpokenListKind? = when {
        tokens.any { it.startsWith("будильник") } -> SpokenListKind.ALARMS
        tokens.any { it.startsWith("напоминан") || it.startsWith("напоминал") } -> SpokenListKind.REMINDERS
        tokens.any { it.startsWith("заметк") || it.startsWith("заметок") || it.startsWith("заметку") } -> SpokenListKind.NOTES
        else -> null
    }

    private fun heading(kind: SpokenListKind) = when (kind) {
        SpokenListKind.NOTES -> "Заметка"
        SpokenListKind.ALARMS -> "Будильник"
        SpokenListKind.REMINDERS -> "Напоминание"
    }
    private fun genitive(kind: SpokenListKind) = when (kind) {
        SpokenListKind.NOTES -> "заметок"
        SpokenListKind.ALARMS -> "будильников"
        SpokenListKind.REMINDERS -> "напоминаний"
    }
    private fun ordinal(tokens: List<String>): Int? {
        val words = mapOf(
            "один" to 1, "одну" to 1, "первый" to 1, "первую" to 1, "первое" to 1,
            "два" to 2, "две" to 2, "второй" to 2, "вторую" to 2, "второе" to 2,
            "три" to 3, "третий" to 3, "третью" to 3, "третье" to 3,
            "четыре" to 4, "четвертый" to 4, "четвертую" to 4,
            "пять" to 5, "пятый" to 5, "пятую" to 5,
            "шесть" to 6, "шестой" to 6, "семь" to 7, "седьмой" to 7,
            "восемь" to 8, "восьмой" to 8, "девять" to 9, "девятый" to 9,
            "десять" to 10, "десятый" to 10, "одиннадцать" to 11,
            "двенадцать" to 12, "тринадцать" to 13, "четырнадцать" to 14,
            "пятнадцать" to 15, "шестнадцать" to 16, "семнадцать" to 17,
            "восемнадцать" to 18, "девятнадцать" to 19, "двадцать" to 20
        )
        return tokens.mapNotNull { it.toIntOrNull() ?: words[it] }.firstOrNull { it in 1..10000 }
    }

    private fun listEntries(kind: SpokenListKind): List<Pair<Long, String>> {
        val now = System.currentTimeMillis()
        val format = java.text.SimpleDateFormat("d MMMM, HH:mm", java.util.Locale("ru", "RU"))
        return when (kind) {
            SpokenListKind.NOTES -> AssistantNoteStore.load(this)
                .sortedWith(compareByDescending<AssistantNoteStore.Note> { it.createdMs }.thenByDescending { it.id })
                .map { it.id to it.text }
            SpokenListKind.ALARMS -> alarms.mapNotNull { a ->
                a.nextMs(now)?.let { at -> Triple(a.id, at, a.label()) }
            }.sortedWith(compareBy<Triple<Long, Long, String>> { it.second }.thenBy { it.first })
                .map { (id, at, label) -> id to "${format.format(java.util.Date(at))}, $label" }
            SpokenListKind.REMINDERS -> reminders
                .sortedWith(compareBy<AssistantReminderStore.Reminder> {
                    if (it.deadlineMs >= now) 0 else 1
                }.thenBy { if (it.deadlineMs >= now) it.deadlineMs else -it.deadlineMs }
                    .thenBy { it.id })
                .map { it.id to "${format.format(java.util.Date(it.deadlineMs))}, ${it.text}" }
        }
    }

    private fun currentDescription(kind: SpokenListKind, id: Long): String? =
        when (kind) {
            SpokenListKind.NOTES -> AssistantNoteStore.load(this).firstOrNull { it.id == id }?.text
            SpokenListKind.ALARMS -> alarms.firstOrNull { it.id == id }?.label()
            SpokenListKind.REMINDERS -> reminders.firstOrNull { it.id == id }
                ?.let { "${java.text.SimpleDateFormat("d MMMM, HH:mm", java.util.Locale("ru", "RU")).format(java.util.Date(it.deadlineMs))}, ${it.text}" }
        }

    private fun askToDelete(kind: SpokenListKind, id: Long, number: Int?) {
        val description = currentDescription(kind, id)
        if (description == null) {
            speakIntentMessage("Этой записи уже нет. Ничего не удалено")
            return
        }
        pendingVoiceDeletion = PendingVoiceDeletion(kind, id, description, number, SystemClock.elapsedRealtime())
        MonitorLog.add(this, "LIST_DELETE_CONFIRM_REQUEST kind=$kind id=$id number=$number")
        val label = "${heading(kind)}${number?.let { " $it" } ?: ""}"
        speakIntentMessage("Удалить: $label, $description? Подтверди: да или отмена")
    }

    /** Confirmation never requires the wake name; only an outstanding deletion can enter here. */
    private fun handleDeleteConfirmation(phrase: String, savedName: String): Boolean {
        val pending = pendingVoiceDeletion ?: return false
        if (SystemClock.elapsedRealtime() - pending.requestedAt > 60_000L) {
            pendingVoiceDeletion = null
            MonitorLog.add(this, "LIST_DELETE_CONFIRM_EXPIRED")
            return false
        }
        val words = normalizedWords(phrase).filterNot {
            it in normalizedWords(savedName)
        }
        // A new fully specified command is NOT assent to an older deletion.
        if (AssistantVoiceCommandParser.containsSavedName(phrase, savedName) &&
            spokenKind(words) != null &&
            words.any { it in setOf("удали", "удалить", "удаляй") }) {
            pendingVoiceDeletion = null
            MonitorLog.add(this, "LIST_DELETE_CONFIRM_CANCELLED reason=new_specified_command")
            return false
        }
        val cancel = words.any { it in setOf("нет", "не", "отмена", "отмени", "отменить", "оставь", "отбой") }
        val accept = words.any { it in setOf("да", "ага", "угу", "подтверждаю", "подтвердить", "удаляй", "удали", "удалить", "согласен", "согласна", "верно", "конечно", "хорошо") }
        if (!cancel && !accept) {
            // A new addressed command cancels a stale confirmation, and goes through normal routing.
            if (AssistantVoiceCommandParser.containsSavedName(phrase, savedName)) {
                pendingVoiceDeletion = null
                MonitorLog.add(this, "LIST_DELETE_CONFIRM_CANCELLED reason=new_command")
                return false
            }
            speakIntentMessage("Подтверди удаление словом да или скажи отмена")
            return true
        }
        pendingVoiceDeletion = null
        if (cancel) {
            MonitorLog.add(this, "LIST_DELETE_CONFIRM_CANCELLED kind=${pending.kind} id=${pending.id}")
            speakIntentMessage("Отменила удаление")
            return true
        }
        // Resolve by stable ID again: a no-longer-existing item cannot delete a replacement.
        val current = currentDescription(pending.kind, pending.id)
        if (current == null) {
            speakIntentMessage("Запись уже отсутствует, ничего не удалено")
            return true
        }
        val deleted = when (pending.kind) {
            SpokenListKind.ALARMS -> {
                deleteAlarm(pending.id)
                alarms.none { it.id == pending.id }
            }
            SpokenListKind.REMINDERS -> {
                deleteReminder(pending.id)
                reminders.none { it.id == pending.id }
            }
            SpokenListKind.NOTES -> {
                val items = AssistantNoteStore.load(this).toMutableList()
                if (items.removeAll { it.id == pending.id } && AssistantNoteStore.save(this, items)) {
                    CassandraState.noteRevision.intValue++
                    true
                } else false
            }
        }
        MonitorLog.add(this, "LIST_DELETE_CONFIRMED kind=${pending.kind} id=${pending.id} deleted=$deleted")
        speakIntentMessage(if (deleted) "Удалила: ${heading(pending.kind)}${pending.number?.let { " $it" } ?: ""}, $current" else "Не удалось удалить запись")
        return true
    }

    /** Sequential TTS: do not truncate long numbered lists at 650 characters. */
    private fun speakNumberedListChunks(chunks: List<String>, index: Int = 0) {
        if (index >= chunks.size || destroyed || paused) return
        // Keep the actual text visible for diagnosing any repeats by the TTS model.
        MonitorLog.add(this, "LIST_SPEECH_CHUNK part=${index + 1}/${chunks.size} text=${chunks[index]}")
        speakCommandConfirmation(chunks[index], interruptible = true) { played, reason ->
            if (!commandConfirmationPending || destroyed) return@speakCommandConfirmation
            MonitorLog.add(this, "LIST_SPEECH_CHUNK_DONE part=${index + 1}/${chunks.size} played=$played reason=$reason")
            cancelCommandConfirmation()
            if (played && index + 1 < chunks.size) {
                mainHandler.post { speakNumberedListChunks(chunks, index + 1) }
            } else wakeCapture?.resumeWake()
        }
    }

    /** Recognize spoken hour and minute only after "на" (e.g. "на шестнадцать тридцать"). */
    private fun spokenHourMinute(tokens: List<String>): Pair<Int, Int>? {
        val start = tokens.indexOfLast { it == "на" }
        if (start < 0 || start + 2 >= tokens.size) return null
        val words = mapOf(
            "ноль" to 0, "один" to 1, "одна" to 1, "два" to 2, "две" to 2,
            "три" to 3, "четыре" to 4, "пять" to 5, "шесть" to 6,
            "семь" to 7, "восемь" to 8, "девять" to 9, "десять" to 10,
            "одиннадцать" to 11, "двенадцать" to 12, "тринадцать" to 13,
            "четырнадцать" to 14, "пятнадцать" to 15, "шестнадцать" to 16,
            "семнадцать" to 17, "восемнадцать" to 18, "девятнадцать" to 19,
            "двадцать" to 20, "тридцать" to 30, "сорок" to 40, "пятьдесят" to 50
        )
        val after = tokens.drop(start + 1).filterNot { it in setOf("час", "часа", "часов", "минут", "минута", "минуты", "ровно", "ноль") }
        val h = after.getOrNull(0)?.let { it.toIntOrNull() ?: words[it] } ?: return null
        var m = after.getOrNull(1)?.let { it.toIntOrNull() ?: words[it] } ?: return null
        // "сорок пять" -> 45. Do not infer when the phrase is ambiguous.
        if (m in setOf(20, 30, 40, 50) && after.size > 2) {
            val ones = after[2].toIntOrNull() ?: words[after[2]]
            if (ones != null && ones in 1..9) m += ones
        }
        return if (h in 0..23 && m in 0..59) h to m else null
    }

    private fun handleListVoiceCommand(phrase: String, savedName: String): Boolean {
        if (!AssistantVoiceCommandParser.containsSavedName(phrase, savedName)) return false
        val tokens = normalizedWords(phrase)
        val deletionRequested = tokens.any { it in setOf("удали", "удалить", "удаляй", "убери", "убрать", "сотри", "стереть", "отмени", "отменить") }
        val kind = spokenKind(tokens) ?: if (deletionRequested &&
            (tokens.any { it.startsWith("номер") } || ordinal(tokens) != null)) lastSpokenList?.kind else null
        if (kind == null) return false
        if (deletionRequested) {
            val snapshot = lastSpokenList
            // Times have priority over list numbers, e.g. 14:30 is NOT "item 14".
            val raw = phrase.lowercase(java.util.Locale("ru", "RU")).replace('ё', 'е')
            val time = Regex("""\b([01]?\d|2[0-3])[:.]([0-5]\d)\b""").find(raw)
            val spokenTime = if (kind != SpokenListKind.NOTES && time == null)
                spokenHourMinute(tokens) else null
            val numberTokens = if (time != null || spokenTime != null) emptyList() else {
                val marker = tokens.indexOfFirst { it.startsWith("номер") }
                if (marker >= 0) tokens.drop(marker + 1)
                else {
                    val kindAt = tokens.indexOfFirst { spokenKind(listOf(it)) == kind }
                    if (kindAt >= 0) tokens.drop(kindAt + 1) else tokens
                }
            }
            val number = ordinal(numberTokens)
            if (number != null) {
                if (snapshot == null || snapshot.kind != kind) {
                    speakIntentMessage("Сначала попроси перечислить ${genitive(kind)}, чтобы я запомнила номера")
                } else {
                    val id = snapshot.ids.getOrNull(number - 1)
                    if (id == null) speakIntentMessage("В последнем списке нет номера $number")
                    else askToDelete(kind, id, number)
                }
                return true
            }
            if (kind != SpokenListKind.NOTES && (time != null || spokenTime != null)) {
                val h = time?.groupValues?.get(1)?.toInt() ?: spokenTime!!.first
                val m = time?.groupValues?.get(2)?.toInt() ?: spokenTime!!.second
                val dayToday = tokens.contains("сегодня")
                val candidates: List<Long> = if (kind == SpokenListKind.ALARMS) {
                    alarms.filter { a -> a.hour == h && a.minute == m &&
                        (!dayToday || a.nextMs()?.let { at ->
                            java.time.Instant.ofEpochMilli(at).atZone(java.time.ZoneId.systemDefault())
                                .toLocalDate() == java.time.LocalDate.now()
                        } == true) }.map { it.id }
                } else {
                    reminders.filter { reminder ->
                        val dt = java.time.Instant.ofEpochMilli(reminder.deadlineMs)
                            .atZone(java.time.ZoneId.systemDefault())
                        dt.hour == h && dt.minute == m && (!dayToday || dt.toLocalDate() == java.time.LocalDate.now())
                    }.map { it.id }
                }
                when (candidates.size) {
                    0 -> speakIntentMessage("Запись на указанное время не найдена")
                    1 -> askToDelete(kind, candidates.single(), null)
                    else -> speakIntentMessage("На это время найдено ${candidates.size} записей. Попроси перечислить ${genitive(kind)} и назови номер")
                }
                return true
            }
            // Exact text match first. No deletion when multiple items share a description.
            val ignore = setOf("удали", "удалить", "удаляй", "убери", "убрать", "сотри", "стереть", "отмени", "отменить", "мне", "пожалуйста", "мой", "мою", "этот", "эту", "с", "про", "о", "под", "названием", "текстом", "которая", "который", "на", "в", "из")
            val ignoredName = normalizedWords(savedName).toSet()
            val wanted = tokens.filterNot { it in ignore || it in ignoredName || spokenKind(listOf(it)) != null }
            if (wanted.isNotEmpty()) {
                val matches = listEntries(kind).filter { (_, description) ->
                    val textWords = normalizedWords(description)
                    wanted.all { word -> textWords.any { w -> w == word || (word.length >= 4 && w.startsWith(word)) } }
                }
                when (matches.size) {
                    1 -> askToDelete(kind, matches.single().first, null)
                    0 -> speakIntentMessage("Не нашла запись с таким названием. Попроси перечислить ${genitive(kind)} и укажи номер")
                    else -> speakIntentMessage("Нашла несколько похожих записей. Попроси перечислить ${genitive(kind)} и укажи номер")
                }
                return true
            }
            speakIntentMessage("Укажи номер из последнего списка или название записи")
            return true
        }
        val listRequest = tokens.any { it in setOf("какие", "какой", "расскажи", "перечисли", "перечислить", "назови", "покажи", "список", "есть", "имеются", "наши", "что", "там", "все", "всех") }
        if (!listRequest) return false
        speakList(kind)
        return true
    }

    /** Shared local presentation for direct voice shortcuts and API LIST_* actions. */
    private fun speakList(kind: SpokenListKind) {
        val entries = listEntries(kind)
        lastSpokenList = SpokenListSnapshot(kind, entries.map { it.first })
        MonitorLog.add(this, "LIST_SPOKEN kind=$kind count=${entries.size} ids=${entries.map { it.first }}")
        if (entries.isEmpty()) {
            speakIntentMessage("В списке ${genitive(kind)} ничего нет")
        } else {
            val numbered = entries.mapIndexed { index, (_, description) ->
                "${heading(kind)} ${index + 1}: $description"
            }
            // One item per TTS response (and separate responses for very long items).
            // Avoid sending a whole list to the generative voice model in one request:
            // this also makes repetitions attributable to a particular item in Logcat.
            val chunks = mutableListOf<String>()
            numbered.forEachIndexed { index, line ->
                val prefix = if (index == 0) "Всего ${entries.size}. " else ""
                val pieces = if (line.length <= 500) listOf(line) else line.chunked(500)
                pieces.forEachIndexed { pieceIndex, piece ->
                    val leading = if (pieceIndex == 0) prefix else ""
                    chunks.add("$leading$piece.")
                }
            }
            speakNumberedListChunks(chunks)

        }
    }

    /** Deliberately limited to imperative stopwatch phrases containing the saved name.
     * Word order does not matter: "секундомер стоп" and "стоп секундомер" are equivalent.
     */
    private fun handleStopwatchVoiceCommand(phrase: String, savedName: String): Boolean {
        if (!AssistantVoiceCommandParser.containsSavedName(phrase, savedName)) return false
        val tokens = Regex("[\\p{L}]+").findAll(phrase.lowercase(java.util.Locale.ROOT).replace('ё', 'е'))
            .map { it.value }.toSet()
        if ("секундомер" !in tokens && "секундомера" !in tokens) return false
        val cmd = when {
            tokens.any { it in setOf("сбрось", "сбросить", "обнули", "обнулить", "очисти") } -> "reset"
            tokens.any { it in setOf(
                "останови", "остановить", "остановись", "остановится", "остановитесь",
                "стоп", "пауза", "приостанови", "приостановить", "приостановись",
                "выключи", "выключить", "выключай", "прекрати", "прекратить"
            ) } -> "pause"
            tokens.any { it in setOf("запусти", "запустить", "включи", "включить", "начни", "начать", "старт", "продолжи", "продолжить") } -> "start"
            else -> return false
        }
        when (cmd) {
            "start" -> CassandraState.startStopwatch()
            "pause" -> CassandraState.pauseStopwatch()
            "reset" -> CassandraState.resetStopwatch()
        }
        MonitorLog.add(this, "STOPWATCH_VOICE_ACTION action=$cmd elapsedMs=${CassandraState.stopwatchElapsedMs()}")
        speakIntentMessage(when (cmd) {
            "start" -> "Секундомер запущен"
            "pause" -> "Секундомер остановлен"
            else -> "Секундомер сброшен"
        })
        return true
    }

    private fun cancelWeatherRequest() {
        weatherGeneration++
        weatherPending = false
        weatherClient?.cancel()
        weatherClient = null
    }

    private fun cancelIntentRequest() {
        intentTimeout?.let(mainHandler::removeCallbacks)
        intentTimeout = null
        intentGeneration++
        intentPending = false
        intentClassifier?.cancel()
        intentClassifier = null
    }

    private fun submitIntentToApi(
        phrase: String, speculative: Boolean = false,
        allowDuringClarificationTts: Boolean = false,
        validationIssue: String? = null
    ) {
        if (destroyed || paused || chatGptOwnsMicrophone || !listening ||
            (commandConfirmationPending && !allowDuringClarificationTts) ||
            intentPending || weatherPending) return
        val savedName = AssistantClockSettingsStore.load(this).name
        if (!AssistantVoiceCommandParser.hasSupportedCommandMarker(phrase, savedName)) {
            MonitorLog.add(this, "COMMAND_FILTER_REJECTED stage=api text=\"${diagnosticSpeechText(phrase)}\"")
            return
        }
        val name = savedName
        val now = SystemClock.elapsedRealtime()
        // Protect against duplicate Vosk final events for the same sound.
        val normalized = phrase.trim().lowercase(java.util.Locale.ROOT).replace('ё', 'е')
        if (validationIssue == null && normalized == lastIntentText && now - lastIntentStartedMs < 2_500L) {
            MonitorLog.add(this, "INTENT_DUPLICATE_SKIPPED ageMs=${now - lastIntentStartedMs}")
            return
        }
        lastIntentText = normalized
        lastIntentStartedMs = now
        val apiKey = if (DeveloperApiKey.configured()) DeveloperApiKey.VALUE.trim() else ""
        if (apiKey.isBlank()) {
            MonitorLog.add(this, "INTENT_API_FAILED reason=api_key_missing")
            CassandraState.isProcessingCommand.value = false
            CassandraState.status.value = "Не указан ключ OpenAI API"
            updateNotification(CassandraState.status.value)
            return
        }
        intentPending = true
        CassandraState.isProcessingCommand.value = true
        val generation = ++intentGeneration
        val started = SystemClock.elapsedRealtime()
        val classifier = AssistantIntentClassifier(apiKey)
        intentClassifier = classifier
        val watchdog = Runnable {
            if (intentPending && intentGeneration == generation && intentClassifier === classifier) {
                cancelIntentRequest()
                MonitorLog.add(this, "INTENT_API_FAILED reason=watchdog_timeout durationMs=${SystemClock.elapsedRealtime() - started}")
                CassandraState.isProcessingCommand.value = false
                CassandraState.status.value = "Ответ OpenAI не получен, команда не выполнена"
                updateNotification(CassandraState.status.value)
            }
        }
        intentTimeout = watchdog
        mainHandler.postDelayed(watchdog, 28_000L)
        CassandraState.status.value = "Распознаю смысл команды…"
        updateNotification(CassandraState.status.value)
        if (validationIssue != null) {
            MonitorLog.add(this, "INTENT_VALIDATION_CLARIFY_REQUEST reason=$validationIssue " +
                "text=\"${diagnosticSpeechText(phrase)}\"")
        }
        MonitorLog.add(this, "INTENT_API_REQUEST model=${AssistantIntentClassifier.MODEL} text=\"" +
            diagnosticSpeechText(phrase) + "\" name=\"${diagnosticSpeechText(name)}\"")
        try {
            classifier.classify(phrase, name, { outcome ->
                mainHandler.post {
                    if (generation != intentGeneration || !intentPending ||
                        intentClassifier !== classifier || destroyed) return@post
                    intentPending = false
                    intentClassifier = null
                    intentTimeout?.let(mainHandler::removeCallbacks)
                    intentTimeout = null
                    val elapsed = SystemClock.elapsedRealtime() - started
                    if (paused || chatGptOwnsMicrophone || !listening) return@post
                    if (speculative) {
                        if (speculativePhrase != phrase) return@post
                        if (speculativeSealedPhrase == phrase) {
                            MonitorLog.add(this, "INTENT_SPECULATIVE_COMMIT source=late_api")
                            speculativePhrase = null
                            speculativeOutcome = null
                            speculativeSealedPhrase = null
                            deliverIntentOutcome(outcome, phrase, elapsed, validationIssue)
                        } else {
                            speculativeOutcome = outcome
                            MonitorLog.add(this, "INTENT_SPECULATIVE_READY waiting_for_more_speech=true" +
                                " durationMs=$elapsed")
                        }
                    } else {
                        deliverIntentOutcome(outcome, phrase, elapsed, validationIssue)
                    }
                }
            }, validationIssue = validationIssue)
        } catch (error: Exception) {
            if (intentGeneration == generation) cancelIntentRequest()
            CassandraState.isProcessingCommand.value = false
            MonitorLog.add(this, "INTENT_API_FAILED reason=start_${error.javaClass.simpleName}")
        }
    }

    private fun deliverIntentOutcome(
        outcome: AssistantIntentClassifier.Outcome, phrase: String, elapsed: Long,
        validationIssue: String? = null
    ) {
        if (destroyed || paused || chatGptOwnsMicrophone || !listening) return
        when (outcome) {
            is AssistantIntentClassifier.Outcome.Failure -> {
                MonitorLog.add(this, "INTENT_API_FAILED reason=${outcome.category} durationMs=$elapsed")
                // These categories mean the model selected an action without
                // acceptable mandatory parameters. Reuse the API to obtain a
                // CLARIFY question; no hard-coded question or guessed value.
                val needsClarification = outcome.category in setOf(
                    "invalid_timer_duration", "missing_percent", "invalid_reminder",
                    "invalid_alarm", "invalid_note", "invalid_skill_id",
                    "invalid_weather_place", "invalid_weather_time"
                )
                if (needsClarification && validationIssue == null) {
                    // Keep the original, possibly partially recognized phrase
                    // so the next user's answer can extend it normally.
                    clarificationOriginalPhrase = phrase
                    clarificationLastFragmentAtMs = SystemClock.elapsedRealtime()
                    MonitorLog.add(this, "INTENT_VALIDATION_CLARIFY_PENDING reason=${outcome.category}")
                    submitIntentToApi(phrase, validationIssue = outcome.category)
                } else if (validationIssue != null) {
                    // The validation fallback is also a clarification question.
                    if (clarificationQuestionCount >= clarificationMaxQuestions) {
                        MonitorLog.add(this, "COMMAND_CLARIFICATION_LIMIT_REACHED " +
                            "questions=$clarificationQuestionCount max=$clarificationMaxQuestions")
                        abandonClarification("question_limit", "Не получилось уточнить. Команда отменена.")
                        return
                    }
                    clarificationQuestionCount++
                    clarificationOriginalPhrase = phrase
                    clarificationLastFragmentAtMs = SystemClock.elapsedRealtime()
                    MonitorLog.add(this, "INTENT_VALIDATION_CLARIFY_FALLBACK reason=${outcome.category}")
                    speakIntentMessage("Уточни, пожалуйста, недостающие данные в команде")
                } else {
                    CassandraState.isProcessingCommand.value = false
                    CassandraState.status.value = "Не удалось распознать команду через OpenAI"
                    updateNotification(CassandraState.status.value)
                }
            }
            is AssistantIntentClassifier.Outcome.Success -> {
                val result = outcome.result
                if (validationIssue != null) {
                    MonitorLog.add(this, "INTENT_VALIDATION_CLARIFY_RESULT action=${result.special ?: result.action}")
                }
                MonitorLog.add(this, "INTENT_API_RESULT action=${result.special ?: result.action} " +
                    "percent=${result.percent ?: "none"} timerSeconds=${result.timerDurationSeconds ?: "none"} " +
                    "skill=${result.skillId ?: "none"} " +
                    "place=\"${diagnosticSpeechText(result.place.orEmpty())}\" " +
                    "day=${result.weatherDay ?: "none"} hour=${result.weatherHour ?: "none"} " +
                    "minute=${result.weatherMinute ?: "none"} rain=${result.weatherRainFocus} " +
                    "reply=\"${diagnosticSpeechText(result.reply)}\" durationMs=$elapsed")
                val memoryQuestion = isNoteRecallQuestion(phrase)
                val routedAction = if (memoryQuestion &&
                    (result.action == null || result.action == AssistantVoiceCommandParser.Action.SET_REMINDER)) {
                    MonitorLog.add(this, "NOTE_QUERY_ROUTING_OVERRIDE original=${result.special ?: result.action}")
                    AssistantVoiceCommandParser.Action.QUERY_NOTE
                } else result.action
                if (result.special == "CLARIFY") {
                    if (clarificationQuestionCount >= clarificationMaxQuestions) {
                        MonitorLog.add(this, "COMMAND_CLARIFICATION_LIMIT_REACHED " +
                            "questions=$clarificationQuestionCount max=$clarificationMaxQuestions")
                        abandonClarification("question_limit", "Не получилось уточнить. Команда отменена.")
                        return
                    }
                    clarificationQuestionCount++
                    clarificationOriginalPhrase = phrase
                    clarificationLastFragmentAtMs = SystemClock.elapsedRealtime()
                    MonitorLog.add(this, "COMMAND_CLARIFICATION_PENDING " +
                        "text=\"${diagnosticSpeechText(phrase)}\" " +
                        "windowMs=$clarificationContinuationMs")
                } else {
                    clearClarification("api_result_${result.special ?: routedAction}")
                }
                // Never let a classifier error redirect a stopwatch command
                // into a completely different timer action. Recognized stopwatch
                // synonyms are handled locally above; other forms need clarification.
                if (normalizedWords(phrase).any { it.startsWith("секундомер") } &&
                    routedAction == AssistantVoiceCommandParser.Action.CANCEL_TIMER) {
                    MonitorLog.add(this, "INTENT_STOPWATCH_TIMER_MISMATCH_BLOCKED text=\"${diagnosticSpeechText(phrase)}\"")
                    speakIntentMessage("Не расслышала действие для секундомера. Повтори, пожалуйста.")
                    return
                }
                // During the ASR experiment the ONLY ChatGPT handoff is the
                // exact local wake greeting (handled in recordSpeechFragment).
                // An API classification can never start a ChatGPT voice session.
                if (routedAction == AssistantVoiceCommandParser.Action.OPEN_CHATGPT) {
                    MonitorLog.add(this, "INTENT_CHATGPT_AMBIGUOUS_BLOCKED text=\"${diagnosticSpeechText(phrase)}\"")
                    speakIntentMessage("Не расслышала команду. Повтори, пожалуйста.")
                } else if (routedAction == null) {
                    speakIntentMessage(result.reply)
                } else {
                    performRecognizedCommand(routedAction, phrase,
                        result.percent, result.skillId, result.reply, result.place,
                        result.weatherDay, result.weatherHour, result.weatherMinute,
                        result.weatherRainFocus, result.timerDurationSeconds,
                        result.reminderAt, result.reminderText, result.noteText,
                        result.alarmHour, result.alarmMinute, result.alarmDate,
                        result.alarmWeekdays, result.alarmRepeat)
                }
            }
        }
    }

    /** Narrow guard for explicit questions about things previously remembered.
     * Deliberately avoids time specifications so scheduled reminders stay separate.
     */
    private fun isNoteRecallQuestion(phrase: String): Boolean {
        val s = phrase.lowercase(java.util.Locale.ROOT).replace('ё', 'е')
        if (Regex("""\b(через|сегодня|завтра|послезавтра|таймер|минуту|минуты|минут|часа|часов)\b""").containsMatchIn(s)) return false
        if (Regex("""\b\d{1,2}[:.]\d{2}\b""").containsMatchIn(s)) return false
        return (s.contains("напомни") || s.contains("вспомни") ||
            s.contains("что я просил запомнить") || s.contains("что ты запомнила")) &&
            Regex("""\b(что|какой|какие|какого|какая|когда|где|сколько|кто|чей)\b""").containsMatchIn(s)
    }

    /** Only the model composes a generic reply; device facts are inserted locally. */
    private fun speakIntentMessage(text: String) {
        val reply = text.trim().take(650)
        if (reply.isBlank()) {
            CassandraState.isProcessingCommand.value = false
            return
        }
        speakCommandConfirmation(reply, interruptible = true) { played, reason ->
            if (!commandConfirmationPending || destroyed) return@speakCommandConfirmation
            MonitorLog.add(this, "INTENT_MESSAGE_DONE played=$played reason=$reason")
            val deferredClarification = clarificationDeferredPending
            cancelCommandConfirmation()
            if (deferredClarification) {
                // Do not reset Vosk while the user may still be finishing an
                // answer that started during the spoken clarification question.
                MonitorLog.add(this, "COMMAND_CLARIFICATION_TTS_FINISHED " +
                    "queued=true played=$played")
                // The quiet window may have expired while the question was playing.
                val remainingMs = (clarificationQuietDeadlineMs -
                    SystemClock.elapsedRealtime()).coerceAtLeast(0L)
                scheduleDeferredClarification(remainingMs)
            } else {
                wakeCapture?.resumeWake()
            }
        }
    }

    private fun modelReplyForTarget(template: String?, kind: AssistantDeviceLevels.Kind,
                                    target: Int): String {
        val fallback = "Устанавливаю ${if (kind == AssistantDeviceLevels.Kind.VOLUME) "громкость" else "яркость"} на $target процентов"
        val t = template?.trim().orEmpty()
        if (!t.contains("{{target}}")) {
            MonitorLog.add(this, "INTENT_REPLY_FALLBACK reason=target_placeholder_missing")
            return fallback
        }
        return t.replace("{{target}}", target.toString()).take(240)
    }

    private fun modelReplyForInformation(template: String?, answer: String): String {
        val t = template?.trim().orEmpty()
        if (!t.contains("{{answer}}")) {
            MonitorLog.add(this, "INTENT_REPLY_FALLBACK reason=answer_placeholder_missing")
            return answer
        }
        return t.replace("{{answer}}", answer).take(750)
    }

    private fun performRecognizedCommand(
        action: AssistantVoiceCommandParser.Action, phrase: String,
        requestedPercent: Int? = null, skillId: String? = null, aiReply: String? = null,
        weatherPlace: String? = null,
        weatherDay: String? = null, weatherHour: Int? = null,
        weatherMinute: Int? = null, weatherRainFocus: Boolean = false,
        timerDurationSeconds: Long? = null,
        reminderAt: String? = null, reminderText: String? = null, noteText: String? = null,
        alarmHour: Int? = null, alarmMinute: Int? = null, alarmDate: String? = null,
        alarmWeekdays: List<Int> = emptyList(), alarmRepeat: String = "none"
    ) {
        if (destroyed || paused || chatGptOwnsMicrophone || !listening ||
            commandConfirmationPending) return
        CassandraState.foundCount.intValue += 1
        CassandraState.lastResult.value = phrase
        CassandraState.wakeTriggeredPhrase.value = phrase
        CassandraState.wakeTriggerSource.value = "VOSK_FINAL_COMMAND"
        CassandraState.wakeVoskHypothesis.value = phrase
        CassandraState.lastWakeTimeMillis.longValue = System.currentTimeMillis()
        CassandraState.lastRecognizedTextElapsedMs.longValue = SystemClock.elapsedRealtime()
        CassandraState.partialResult.value = phrase
        when (action) {
            AssistantVoiceCommandParser.Action.OPEN_CHATGPT -> {
                MonitorLog.add(this, "VOICE_COMMAND_CHATGPT route=short_greeting_before_voice_click")
                if (!AccessibilityGate.isEnabled(this)) {
                    speakIntentMessage("Для разговора с ChatGPT включи службу специальных возможностей")
                } else if (packageManager.getLaunchIntentForPackage(ChatGptUiMonitor.TARGET) == null) {
                    speakIntentMessage("Приложение ChatGPT не найдено")
                } else {
                    // Release Vosk, begin "Слушаю!", and open ChatGPT immediately.
                    // Only the AUTOMATIC CLICK on ChatGPT's Voice button waits
                    // for our AudioTrack playback to finish, never the Activity.
                    releaseRecognizer()
                    chatGptLaunchInProgress = true
                    ChatGptUiMonitor.holdVoiceAutostartForGreeting(this)
                    MonitorLog.add(this, "CHATGPT_GREETING_REQUESTED text=Слушаю! concurrent_launch=true")
                    speakCommandConfirmation("Слушаю!", forChatGptHandoff = true) { played, reason ->
                        if (!commandConfirmationPending || destroyed) return@speakCommandConfirmation
                        MonitorLog.add(this, "CHATGPT_GREETING_FINISHED played=$played reason=$reason")
                        cancelCommandConfirmation()
                        // Unblock Voice even on synthesis/playback failure. Never
                        // let a network error leave ChatGPT waiting indefinitely.
                        ChatGptUiMonitor.finishGreetingBeforeVoice(this, played, reason)
                        if (!chatGptOwnsMicrophone && !chatGptLaunchInProgress && !paused) {
                            requestListening()
                        }
                    }
                    // The Activity opens in parallel with the short greeting.
                    // Accessibility waits for finishGreetingBeforeVoice() to click.
                    MonitorLog.add(this, "CHATGPT_LAUNCH_PARALLEL_WITH_GREETING")
                    try {
                        launchChatGptVoice()
                    } finally {
                        chatGptLaunchInProgress = false
                        if (!chatGptOwnsMicrophone && !commandConfirmationPending && !paused) {
                            ChatGptUiMonitor.cancelGreetingGate()
                            requestListening()
                        }
                    }
                }
            }
            AssistantVoiceCommandParser.Action.DISABLE_MIC -> {
                MonitorLog.add(this, "VOICE_COMMAND_MIC_OFF_CONFIRMATION_REQUESTED")
                speakThenDisableMicrophone(aiReply)
            }
            AssistantVoiceCommandParser.Action.VOLUME_UP,
            AssistantVoiceCommandParser.Action.VOLUME_DOWN,
            AssistantVoiceCommandParser.Action.VOLUME_SET,
            AssistantVoiceCommandParser.Action.BRIGHTNESS_UP,
            AssistantVoiceCommandParser.Action.BRIGHTNESS_DOWN,
            AssistantVoiceCommandParser.Action.BRIGHTNESS_SET -> {
                val change = deviceLevels.plan(action, requestedPercent)
                if (change != null) speakThenApplyDeviceLevel(change, aiReply)
                else speakIntentMessage("Уточни, пожалуйста, нужное значение")
            }
            AssistantVoiceCommandParser.Action.QUERY_TIME,
            AssistantVoiceCommandParser.Action.QUERY_VOLUME,
            AssistantVoiceCommandParser.Action.QUERY_BRIGHTNESS,
            AssistantVoiceCommandParser.Action.QUERY_BATTERY -> speakInformationAnswer(action, aiReply)
            AssistantVoiceCommandParser.Action.WEATHER_LOCAL,
            AssistantVoiceCommandParser.Action.WEATHER_PLACE,
            AssistantVoiceCommandParser.Action.WEATHER_HOUR_LOCAL,
            AssistantVoiceCommandParser.Action.WEATHER_HOUR_PLACE,
            AssistantVoiceCommandParser.Action.WEATHER_DAY_LOCAL,
            AssistantVoiceCommandParser.Action.WEATHER_DAY_PLACE -> requestWeather(action, weatherPlace, aiReply,
                weatherDay, weatherHour, weatherMinute, weatherRainFocus)
            AssistantVoiceCommandParser.Action.SET_TIMER -> {
                if (timerDurationSeconds == null || timerDurationSeconds !in 1..AssistantTimerDuration.MAX_SECONDS) {
                    speakIntentMessage("Уточни, пожалуйста, на сколько установить таймер")
                } else {
                    setSingleTimer(timerDurationSeconds)
                }
            }
            AssistantVoiceCommandParser.Action.SET_ALARM -> {
                addAlarm(alarmHour, alarmMinute, alarmDate, alarmWeekdays, alarmRepeat)
            }
            AssistantVoiceCommandParser.Action.SAVE_NOTE -> {
                val value = noteText?.trim().orEmpty()
                if (value.isBlank() || value.length > 1000) {
                    speakIntentMessage("Уточни, пожалуйста, что запомнить")
                } else {
                    val items = AssistantNoteStore.load(this).toMutableList()
                    val now = System.currentTimeMillis()
                    val id = (items.maxOfOrNull { it.id } ?: 0L).coerceAtLeast(now) + 1L
                    items += AssistantNoteStore.Note(id, now, value)
                    if (AssistantNoteStore.save(this, items)) {
                        CassandraState.noteRevision.intValue++
                        MonitorLog.add(this, "NOTE_CREATED id=$id chars=${value.length}")
                        speakIntentMessage("Добавила заметку: $value")
                    } else speakIntentMessage("Не удалось сохранить заметку")
                }
            }
            AssistantVoiceCommandParser.Action.LIST_NOTES -> {
                MonitorLog.add(this, "INTENT_LIST_ROUTED kind=NOTES")
                speakList(SpokenListKind.NOTES)
            }
            AssistantVoiceCommandParser.Action.LIST_REMINDERS -> {
                MonitorLog.add(this, "INTENT_LIST_ROUTED kind=REMINDERS")
                speakList(SpokenListKind.REMINDERS)
            }
            AssistantVoiceCommandParser.Action.LIST_ALARMS -> {
                MonitorLog.add(this, "INTENT_LIST_ROUTED kind=ALARMS")
                speakList(SpokenListKind.ALARMS)
            }
            AssistantVoiceCommandParser.Action.QUERY_NOTE -> {
                val notes = AssistantNoteStore.load(this)
                MonitorLog.add(this, "NOTE_QUERY_REQUEST notes=${notes.size} question=\"${diagnosticSpeechText(phrase)}\"")
                if (notes.isEmpty()) {
                    speakIntentMessage("У меня пока нет сохранённых заметок")
                } else {
                    noteAnswerCall?.cancel()
                    val key = DeveloperApiKey.VALUE.trim()
                    noteAnswerCall = AssistantNoteAnswer.ask(key, phrase, notes) { found ->
                        mainHandler.post {
                            MonitorLog.add(this, "NOTE_QUERY_RESULT found=${found != null} answerChars=${found?.length ?: 0}")
                            if (!destroyed && !paused && !chatGptOwnsMicrophone) {
                                speakIntentMessage(if (found == null) "Я не нашла точного ответа в заметках" else found)
                            }
                        }
                    }
                }
            }
            AssistantVoiceCommandParser.Action.SET_REMINDER -> {
                createReminder(reminderAt, reminderText)
            }
            AssistantVoiceCommandParser.Action.CANCEL_TIMER -> {
                val active = timerDeadlineElapsedMs > 0L || timerAlarmText != null ||
                    CassandraState.timerRemainingSeconds.longValue == 0L
                MonitorLog.add(this, "TIMER_CANCEL_REQUESTED hadTimer=$active")
                clearSingleTimer()
                speakIntentMessage(if (active) "Таймер остановлен" else "Сейчас нет установленного таймера")
            }
            AssistantVoiceCommandParser.Action.SKILL_LIST,
            AssistantVoiceCommandParser.Action.SKILL_HELP -> speakSkillInformation(action, skillId, aiReply)
            AssistantVoiceCommandParser.Action.NONE -> Unit
        }
    }

    private fun setSingleTimer(seconds: Long) {
        clearSingleTimer()
        timerOriginalSeconds = seconds
        timerDeadlineElapsedMs = SystemClock.elapsedRealtime() + seconds * 1000L
        CassandraState.timerRemainingSeconds.longValue = seconds
        MonitorLog.add(this, "TIMER_STARTED seconds=$seconds deadlineElapsedMs=$timerDeadlineElapsedMs")
        playTimerStartBeep()
        acquireCpuWakeLock() // Protect countdown on a phone whose screen goes off.
        mainHandler.post(timerTicker)
        val reply = "Установила таймер на ${AssistantTimerDuration.spoken(seconds)}"
        // Timer starts IMMEDIATELY; the API voice confirmation cannot delay it.
        speakIntentMessage(reply)
    }

    private fun onSingleTimerExpired() {
        if (timerDeadlineElapsedMs == 0L || destroyed) return
        val original = timerOriginalSeconds
        timerDeadlineElapsedMs = 0L
        timerOriginalSeconds = 0L
        CassandraState.timerRemainingSeconds.longValue = 0L
        timerAlarmText = "Таймер на ${AssistantTimerDuration.spoken(original)} сработал"
        timerAlarmDeferralLogged = false
        val generation = ++timerGeneration
        MonitorLog.add(this, "TIMER_EXPIRED durationSeconds=$original generation=$generation")
        signalDashboardAlert("TIMER_EXPIRED")
        // Three distinct beeps on the existing media stream; no recording or
        // global audio-mode change. Then speak through the existing marin TTS.
        timerAlarmBeeping = true
        acquireCpuWakeLock() // The three short tones must complete even if screen sleeps.
        timerTone = runCatching { ToneGenerator(AudioManager.STREAM_MUSIC, 90) }
            .onFailure { MonitorLog.add(this, "TIMER_BEEP_INIT_FAILED reason=${it.javaClass.simpleName}") }
            .getOrNull()
        repeat(3) { index ->
            val task = Runnable {
                if (timerGeneration == generation) {
                    runCatching { timerTone?.startTone(ToneGenerator.TONE_PROP_BEEP, 155) }
                    MonitorLog.add(this, "TIMER_BEEP sequence=${index + 1}/3")
                }
            }
            timerToneTasks += task
            mainHandler.postDelayed(task, index * 330L)
        }
        val release = Runnable {
            if (timerGeneration == generation) {
                runCatching { timerTone?.release() }
                timerTone = null
                timerAlarmBeeping = false
                if (!listening && !CassandraState.isTalking.value && !conversationStarting) {
                    releaseCpuWakeLock()
                }
            }
        }
        timerToneTasks += release
        mainHandler.postDelayed(release, 1050L)
        mainHandler.removeCallbacks(timerAlarmSpeaker)
        mainHandler.postDelayed(timerAlarmSpeaker, 1150L)
    }

    private fun clearSingleTimer() {
        timerGeneration++
        timerStartToneRelease?.let(mainHandler::removeCallbacks)
        timerStartToneRelease = null
        runCatching { timerStartTone?.release() }
        timerStartTone = null
        mainHandler.removeCallbacks(timerTicker)
        mainHandler.removeCallbacks(timerAlarmSpeaker)
        timerToneTasks.forEach(mainHandler::removeCallbacks)
        timerToneTasks.clear()
        runCatching { timerTone?.release() }
        timerTone = null
        timerAlarmBeeping = false
        timerAlarmText = null
        timerAlarmDeferralLogged = false
        timerDeadlineElapsedMs = 0L
        timerOriginalSeconds = 0L
        CassandraState.timerRemainingSeconds.longValue = -1L
        if (!listening && !CassandraState.isTalking.value && !conversationStarting) releaseCpuWakeLock()
    }

    /** Local weather is the configured city; a named city comes from the classifier.
     * Temperature/weather are NEVER authored by the model or guessed offline.
     * This request is cancelled when the microphone is handed to ChatGPT.
     */
    private fun requestWeather(action: AssistantVoiceCommandParser.Action,
                               namedPlace: String?, aiReply: String?,
                               weatherDay: String?, weatherHour: Int?,
                               weatherMinute: Int?, weatherRainFocus: Boolean) {
        if (weatherPending || destroyed || paused || chatGptOwnsMicrophone) return
        val isHomeCity = action in setOf(
            AssistantVoiceCommandParser.Action.WEATHER_LOCAL,
            AssistantVoiceCommandParser.Action.WEATHER_HOUR_LOCAL,
            AssistantVoiceCommandParser.Action.WEATHER_DAY_LOCAL)
        val place = if (isHomeCity)
            AssistantClockSettingsStore.load(this).homeWeatherCity else namedPlace.orEmpty()
        val mode = when (action) {
            AssistantVoiceCommandParser.Action.WEATHER_HOUR_LOCAL,
            AssistantVoiceCommandParser.Action.WEATHER_HOUR_PLACE -> AssistantWeatherClient.Mode.HOUR
            AssistantVoiceCommandParser.Action.WEATHER_DAY_LOCAL,
            AssistantVoiceCommandParser.Action.WEATHER_DAY_PLACE -> AssistantWeatherClient.Mode.DAY
            else -> AssistantWeatherClient.Mode.CURRENT
        }
        val spec = AssistantWeatherClient.Query(mode, weatherDay, weatherHour,
            weatherMinute, weatherRainFocus)
        if (place.isBlank()) {
            speakIntentMessage("Назови, пожалуйста, город, для которого нужна погода")
            return
        }
        weatherPending = true
        val generation = ++weatherGeneration
        val client = AssistantWeatherClient()
        weatherClient = client
        CassandraState.status.value = "Запрашиваю погоду: $place"
        updateNotification(CassandraState.status.value)
        MonitorLog.add(this, "WEATHER_REQUEST action=$action city=\"${diagnosticSpeechText(place)}\" " +
            "day=${weatherDay ?: "now"} hour=${weatherHour ?: "none"} minute=${weatherMinute ?: "none"} rain=$weatherRainFocus")
        client.fetch(place, spec) { outcome ->
            mainHandler.post {
                if (generation != weatherGeneration || !weatherPending ||
                    weatherClient !== client || destroyed) return@post
                weatherPending = false
                weatherClient = null
                if (paused || chatGptOwnsMicrophone || !listening) return@post
                val spoken = when (outcome) {
                    is AssistantWeatherClient.Result.Success -> {
                        MonitorLog.add(this, "WEATHER_RESULT city=\"${diagnosticSpeechText(outcome.city)}\" source=OpenMeteo")
                        // Never let model-generated template add unverified weather facts.
                        // The spoken response is built only from Open-Meteo data.
                        outcome.spoken
                    }
                    is AssistantWeatherClient.Result.Failure -> {
                        MonitorLog.add(this, "WEATHER_FAILED reason=${outcome.reason}")
                        outcome.message
                    }
                }
                speakIntentMessage(spoken)
            }
        }
    }

    /** No cached audio. The microphone stays active until playback has actually
     * finished, but incoming Vosk hypotheses are ignored to prevent speaker echo
     * from issuing another command. Failed synthesis also fails closed: mic OFF.
     */
    private fun speakThenDisableMicrophone(aiReply: String? = null) {
        speakCommandConfirmation(aiReply?.trim()?.take(160)?.ifBlank { null }
            ?: "Выключаю микрофон") { played, reason ->
            finishMicDisableConfirmation(played, reason)
        }
    }

    private fun speakThenApplyDeviceLevel(change: AssistantDeviceLevels.Change,
                                          aiReply: String? = null) {
        val label = if (change.kind == AssistantDeviceLevels.Kind.VOLUME) "громкость" else "яркость"
        // Do not claim a brightness change if the OS forbids it.
        if (change.kind == AssistantDeviceLevels.Kind.BRIGHTNESS && !deviceLevels.canSetBrightness()) {
            MonitorLog.add(this, "DEVICE_LEVEL_BRIGHTNESS_PERMISSION_REQUIRED " +
                "target=${change.percent}")
            speakCommandConfirmation(
                "Чтобы изменить яркость, разреши изменение системных настроек. " +
                    "Сейчас открою нужный экран",
                interruptible = true
            ) { _, _ ->
                if (!commandConfirmationPending || destroyed) return@speakCommandConfirmation
                finishSettingConfirmation(null, false, "write_settings_missing")
                val requested = MainActivity.requestBrightnessPermissionForVoice(change)
                MonitorLog.add(this, "DEVICE_LEVEL_BRIGHTNESS_PERMISSION_LAUNCH requested=$requested " +
                    "target=${change.percent}")
                if (!requested) {
                    CassandraState.status.value = "Открой LindaAI и разреши изменение яркости в настройках"
                    updateNotification(CassandraState.status.value)
                }
            }
            return
        }
        MonitorLog.add(this, "DEVICE_LEVEL_COMMAND kind=${change.kind} target=${change.percent} " +
            "period=${if (change.isDay) "day" else "night"}")
        speakCommandConfirmation(if (aiReply == null) "Устанавливаю $label на ${change.percent} процентов"
            else modelReplyForTarget(aiReply, change.kind, change.percent),
            interruptible = true) { played, reason ->
            finishSettingConfirmation(change, played, reason)
        }
    }

    private fun finishSettingConfirmation(
        change: AssistantDeviceLevels.Change?, played: Boolean, reason: String
    ) {
        if (!commandConfirmationPending || destroyed) return
        val ttsEvent = if (played) "COMMAND_TTS_PLAYBACK_FINISHED result=success" else
            "COMMAND_TTS_FAILED reason=$reason"
        MonitorLog.add(this, ttsEvent)
        cancelCommandConfirmation()
        val result = if (change != null) deviceLevels.apply(change) else false
        if (change != null && result) {
            CassandraState.status.value = "${if (change.kind == AssistantDeviceLevels.Kind.VOLUME) "Громкость" else "Яркость"}: ${change.percent}%"
            MonitorLog.add(this, "DEVICE_LEVEL_COMMAND_DONE kind=${change.kind} " +
                "percent=${change.percent} played=$played applied=true")
        } else {
            CassandraState.status.value = if (change == null) "Нужно разрешение на яркость" else
                "Не удалось изменить ${if (change.kind == AssistantDeviceLevels.Kind.VOLUME) "громкость" else "яркость"}"
            MonitorLog.add(this, "DEVICE_LEVEL_COMMAND_DONE kind=${change?.kind} " +
                "percent=${change?.percent} played=$played applied=false reason=$reason")
        }
        updateNotification(CassandraState.status.value)
    }

    /** Device questions are answered locally; only the voice comes from OpenAI.
     * Never cache speech and never open the ChatGPT application for a question.
     */
    private fun speakInformationAnswer(action: AssistantVoiceCommandParser.Action,
                                       aiReply: String? = null) {
        val answer = AssistantInformationAnswers.answer(this, action)
            ?: "Не удалось получить эти данные с телефона"
        MonitorLog.add(this, "DEVICE_INFO_QUERY action=$action found=${!answer.startsWith("Не удалось")}")
        speakCommandConfirmation(if (aiReply == null) answer else modelReplyForInformation(aiReply, answer),
            interruptible = true) { played, reason ->
            if (!commandConfirmationPending || destroyed) return@speakCommandConfirmation
            MonitorLog.add(this, if (played) "COMMAND_TTS_PLAYBACK_FINISHED result=success" else
                "COMMAND_TTS_FAILED reason=$reason")
            cancelCommandConfirmation()
            CassandraState.status.value = if (played) "Ответ произнесён" else "Не удалось озвучить ответ"
            updateNotification(CassandraState.status.value)
            MonitorLog.add(this, "DEVICE_INFO_QUERY_DONE action=$action played=$played reason=$reason")
        }
    }

    /** Catalog help uses the same voice/API as short confirmations, without cache.
     * Like other local replies, it can be interrupted without reopening AudioRecord.
     */
    private fun speakSkillInformation(
        action: AssistantVoiceCommandParser.Action, skillId: String?, aiReply: String? = null
    ) {
        val name = AssistantClockSettingsStore.load(this).name
        val reply = when (action) {
            AssistantVoiceCommandParser.Action.SKILL_LIST -> AssistantSkillCatalog.listReply(name)
            AssistantVoiceCommandParser.Action.SKILL_HELP ->
                skillId?.let { AssistantSkillCatalog.helpReply(it, name) } ?:
                    "Не могу определить, о какой функции ты спрашиваешь. " +
                    "Назови одну функцию, например громкость, яркость или микрофон."
            else -> null
        } ?: return
        MonitorLog.add(this, "SKILL_NARRATION_REQUESTED action=$action skill=${skillId ?: "all"} " +
            "length=${reply.length} cache=false")
        speakCommandConfirmation(if (aiReply == null) reply else modelReplyForInformation(aiReply, reply),
            interruptible = true) { played, reason ->
            if (!commandConfirmationPending || destroyed) return@speakCommandConfirmation
            MonitorLog.add(this, "SKILL_NARRATION_DONE played=$played reason=$reason")
            cancelCommandConfirmation()
            // Clear the recognition of our own final spoken words; same AudioRecord.
            wakeCapture?.resumeWake()
            CassandraState.status.value = if (played) "Список возможностей озвучен" else
                "Не удалось озвучить справку"
            updateNotification(CassandraState.status.value)
        }
    }

    private fun interruptCatalogNarration(source: String, heardText: String) {
        if (!commandConfirmationPending || !catalogBargeArmed ||
            catalogBargeDetector == null || destroyed) return
        MonitorLog.add(this, "SKILL_NARRATION_INTERRUPTED source=$source text=\"" +
            diagnosticSpeechText(heardText) + "\"")
        MonitorLog.add(this, "LOCAL_SPEECH_INTERRUPTED source=$source")
        // Deliver an explicit interrupted result to the old completion before
        // starting feedback. For device settings, this preserves the requested
        // operation even when its spoken confirmation was cut short.
        val oldCompletion = confirmationCompletion
        if (oldCompletion != null) oldCompletion(false, "interrupted_by_user")
        if (commandConfirmationPending) cancelCommandConfirmation()
        catalogBargeIgnoreFinal = source.startsWith("vosk_partial")
        catalogBargeInterruptedAtMs = SystemClock.elapsedRealtime()
        catalogBargeInterruptText = heardText
        speakBargeAcknowledgement()
    }

    /** One randomly selected acknowledgement after a user has interrupted
     * local speech. The acknowledgement is NOT itself interruptible: Vosk
     * keeps its existing microphone but ignores echo until playback finishes.
     * The official ChatGPT Voice application is entirely outside this path.
     */
    private fun speakBargeAcknowledgement() {
        if (destroyed || paused || !listening || chatGptOwnsMicrophone) return
        val phrase = bargeAcknowledgments[Random.nextInt(bargeAcknowledgments.size)]
        MonitorLog.add(this, "LOCAL_BARGE_ACK_REQUESTED variant=\"$phrase\" cache=false")
        speakCommandConfirmation(phrase, interruptible = false) { played, reason ->
            if (!commandConfirmationPending || destroyed) return@speakCommandConfirmation
            MonitorLog.add(this, "LOCAL_BARGE_ACK_FINISHED played=$played reason=$reason")
            cancelCommandConfirmation()
            // Drop Vosk's accumulated copy of the acknowledgement and any
            // leftover partial from the interrupted original speech.
            wakeCapture?.resumeWake()
            catalogBargeIgnoreFinal = false
            CassandraState.status.value = if (played) "Слушаю" else "Слушаю · без голосового ответа"
            updateNotification(CassandraState.status.value)
        }
    }

    /** Always request fresh speech; no local recording or cached answer. */
    private fun speakCommandConfirmation(
        phrase: String,
        interruptible: Boolean = false,
        forChatGptHandoff: Boolean = false,
        protectedReminder: Boolean = false,
        afterPlayback: (Boolean, String) -> Unit
    ) {
        if (commandConfirmationPending || destroyed || paused) {
            CassandraState.isProcessingCommand.value = false
            return
        }
        commandConfirmationPending = true
        val recognizedBeforeReply = CassandraState.wakeVoskHypothesis.value
        val recognizedAtReplyMs = CassandraState.lastRecognizedTextElapsedMs.longValue
        confirmationCompletion = { played, reason ->
            // Preserve a newer recognized utterance while retiring the completed one.
            if (CassandraState.lastRecognizedTextElapsedMs.longValue <= recognizedAtReplyMs &&
                CassandraState.wakeVoskHypothesis.value == recognizedBeforeReply) {
                CassandraState.wakeVoskHypothesis.value = "—"
                CassandraState.partialResult.value = "—"
            }
            CassandraState.isProcessingCommand.value = false
            afterPlayback(played, reason)
        }
        cancelPendingNameCommand()
        if (interruptible) {
            // Clear the Vosk decoder from the previous finalized command; do
            // not restart or release AudioRecord, which keeps AEC attached.
            wakeCapture?.resumeWake()
            catalogBargeDetector = CatalogSpeechBargeIn(
                narration = phrase,
                assistantName = AssistantClockSettingsStore.load(this).name
            )
            catalogBargeArmed = false
            catalogBargeIgnoreFinal = false
            catalogPartialLastLogMs = 0L
            catalogPartialLastText = ""
            catalogPartialLastStopWord = false
            catalogPartialSeenCount = 0L
            catalogPlaybackStartedMs = 0L
        }
        CassandraState.status.value = "Подтверждаю команду голосом…"
        updateNotification("Голосовое подтверждение…")
        val key = if (DeveloperApiKey.configured()) DeveloperApiKey.VALUE.trim() else ""
        if (key.isBlank()) {
            afterPlayback(false, "api_key_not_configured")
            return
        }
        // The interrupted socket/AudioTrack can post callbacks after a NEW
        // acknowledgement has already started. Verify instance identity so
        // late callbacks cannot finish the wrong speech request.
        lateinit var voice: CommandVoiceConfirmation
        voice = CommandVoiceConfirmation(
            context = this,
            apiKey = key,
            phrase = phrase,
            onFinished = { played, reason ->
                if (commandVoice === voice && commandConfirmationPending && !destroyed) {
                    confirmationCompletion?.invoke(played, reason)
                }
            },
            forChatGptHandoff = forChatGptHandoff,
            onPlaybackStarted = {
                if (commandVoice === voice && commandConfirmationPending && !destroyed) {
                    CassandraState.isProcessingCommand.value = false
                    if (interruptible && catalogBargeDetector != null) {
                        catalogBargeArmed = true
                        catalogPlaybackStartedMs = SystemClock.elapsedRealtime()
                        MonitorLog.add(this, "SKILL_NARRATION_BARGE_ARMED" +
                            " aecEnabled=${wakeCapture?.aecEnabled}" +
                            " inputSession=${wakeCapture?.audioSessionId}")
                    }
                }
            }
        )
        commandVoice = voice
        MonitorLog.add(this, "COMMAND_TTS_START model=gpt-realtime-2.1-mini voice=marin " +
            "cache=process_only_if_chatgpt_greeting handoff=$forChatGptHandoff")
        mainHandler.postDelayed(confirmationWatchdog,
            when {
                interruptible || protectedReminder -> 90_000L
                forChatGptHandoff -> 11_000L
                else -> 30_000L
            })
        try {
            voice.start()
        } catch (error: Exception) {
            confirmationCompletion?.invoke(false, "voice_start_${error.javaClass.simpleName}")
        }
    }

    private val confirmationWatchdog = Runnable {
        if (commandConfirmationPending && !destroyed) {
            confirmationCompletion?.invoke(false, "confirmation_timeout")
        }
    }

    private fun cancelCommandConfirmation() {
        mainHandler.removeCallbacks(confirmationWatchdog)
        commandConfirmationPending = false
        confirmationCompletion = null
        catalogBargeArmed = false
        catalogBargeDetector = null
        commandVoice?.close()
        commandVoice = null
    }

    private fun finishMicDisableConfirmation(played: Boolean, reason: String) {
        if (!commandConfirmationPending || destroyed) return
        MonitorLog.add(this, if (played) {
            "COMMAND_TTS_PLAYBACK_FINISHED result=success"
        } else {
            "COMMAND_TTS_FAILED reason=$reason"
        })
        cancelCommandConfirmation()
        pauseListening() // AudioRecord released; mic can be enabled again only manually.
        if (!played) {
            CassandraState.status.value = "Микрофон выключен · подтверждение не озвучено"
            updateNotification("Микрофон выключен")
        }
        MonitorLog.add(this, "VOICE_COMMAND_MIC_OFF_FINALIZED played=$played")
    }

    private fun launchChatGptVoice() {
        if (!AccessibilityGate.isEnabled(this)) {
            releaseRecognizer()
            CassandraState.status.value = "Accessibility выключена — ChatGPT не запускаю"
            MonitorLog.add(this, "CHATGPT_LAUNCH_BLOCKED_ACCESSIBILITY_OFF")
            return
        }
        if (destroyed || paused || chatGptOwnsMicrophone) return
        // Close AudioRecord before giving another app microphone access.
        releaseRecognizer()
        chatGptOwnsMicrophone = true
        val launchIntent = packageManager.getLaunchIntentForPackage(ChatGptUiMonitor.TARGET)
        if (launchIntent == null) {
            chatGptOwnsMicrophone = false
            CassandraState.status.value = "Приложение ChatGPT не найдено"
            MonitorLog.add(this, "CHATGPT_LAUNCH_FAILED package_not_found")
            requestListening()
            return
        }
        ChatGptBridge.setBackgroundSession(this, false)
        ChatGptBridge.requestVoiceLaunch(this)
        // Show black Accessibility overlay BEFORE ChatGPT is launched so its
        // normal and loading screens are hidden too. Removed when clock returns.
        ChatGptUiMonitor.coverForLaunch(this)
        MonitorLog.add(this, "WAKE_HANDOFF_MIC_RELEASED")
        audioCaptureDiagnostic.snapshot("WAKE_HANDOFF")
        CassandraState.status.value = "Открываю ChatGPT Voice…"
        try {
            launchIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            startActivity(launchIntent)
        } catch (e: Exception) {
            ChatGptBridge.clearVoiceRequest(this)
            ChatGptUiMonitor.clearProbeCover()
            chatGptOwnsMicrophone = false
            MonitorLog.add(this, "CHATGPT_LAUNCH_FAILED ${e.javaClass.simpleName}: ${e.message}")
            requestListening()
        }
    }

    private fun acquireCpuWakeLock() {
        runCatching {
            wakeLock?.let { if (!it.isHeld) it.acquire() }
        }
    }

    private fun releaseCpuWakeLock() {
        if (!destroyed && (timerDeadlineElapsedMs > 0L || timerAlarmBeeping)) return
        runCatching {
            wakeLock?.let { if (it.isHeld) it.release() }
        }
    }

    private fun startConversation(activatedByVosk: Boolean) {
        if (destroyed || conversationStarting || CassandraState.isTalking.value) return
        if (!DeveloperApiKey.configured()) {
            CassandraState.voiceStatus.value = "API-ключ не указан в DeveloperApiKey.kt"
            return
        }
        val key = DeveloperApiKey.VALUE.trim()
        if (!activatedByVosk) {
            CassandraState.wakeTriggeredPhrase.value = "ручной запуск"
            CassandraState.wakeTriggerSource.value = "ACTION_TALK"
        }
        paused = false
        conversationStarting = true
        // Keep the ONLY AudioRecord alive through WebSocket connection.
        // Vosk pauses recognition, while WakeAudioCapture saves every sample.
        wakeCapture?.beginHandoff()
        listening = false
        CassandraState.isListening.value = false
        acquireCpuWakeLock()
        CassandraState.isTalking.value = true
        // Test full-duplex + Android AEC by default; a UI button restores
        // the previously tested half-duplex fallback at any moment.
        CassandraState.micGuardEnabled.value = false
        CassandraState.assistantText.value = ""
        CassandraState.newConversation(AssistantClockSettingsStore.load(this).name)
        CassandraState.log(
            if (activatedByVosk)
                "Vosk активировал диалог: «${CassandraState.wakeTriggeredPhrase.value}» " +
                    "(${CassandraState.wakeTriggerSource.value}); это гипотеза модели."
            else "Диалог запущен вручную (ACTION_TALK), без слова активации Vosk"
        )
        CassandraState.log("Микрофон непрерывен: сохраняю фразу после ключевого слова до подключения Realtime")
        CassandraState.log("Полнодуплекс: поиск акустической паузы; Web Search доступен через search_web")
        CassandraState.voiceStatus.value = "Vosk: «${CassandraState.wakeTriggeredPhrase.value}» · " +
            "записываю вопрос, подключаю OpenAI…"
        CassandraState.status.value = "Голосовой диалог"
        updateNotification("Голосовой диалог · подключение")
        lastConversationEvent = SystemClock.elapsedRealtime()
        mainHandler.removeCallbacks(idleCheck)
        mainHandler.postDelayed(idleCheck, 1_000L)

        // Connection setup is asynchronous, but microphone sampling continues.
        mainHandler.post {
            if (destroyed || !conversationStarting || !CassandraState.isTalking.value) return@post
            try {
                val client = RealtimeSpeechClient(this, key, object : RealtimeSpeechClient.Listener {
                    override fun onReady() {
                        mainHandler.post {
                            if (CassandraState.isTalking.value) {
                                lastConversationEvent = SystemClock.elapsedRealtime()
                                CassandraState.voiceStatus.value = "OpenAI подключён · отправляю запись"
                                CassandraState.log("Соединение готово; передача накопленного звука " +
                                    "ещё не означает, что модель его распознала")
                                updateNotification("Голосовой диалог · слушаю")
                            }
                        }
                    }

                    override fun onStatus(status: String) {
                        mainHandler.post {
                            if (CassandraState.isTalking.value) {
                                // Status/debug events are NOT human interaction.
                                CassandraState.voiceStatus.value = status
                            }
                        }
                    }

                    override fun onDiagnostic(message: String, warning: Boolean) {
                        mainHandler.post {
                            if (CassandraState.isTalking.value) {
                                // Do not keep an idle session open because of diagnostics.
                                CassandraState.log(message, warning)
                            }
                        }
                    }

                    override fun onUserSpeechStart(key: String, possiblyEcho: Boolean) {
                        mainHandler.post {
                            if (CassandraState.isTalking.value) {
                                // Candidate VAD alone is not confirmed interaction.
                                if (!possiblyEcho) CassandraState.userSpeechStarted(key, false)
                            }
                        }
                    }

                    override fun onDiscardedUserTurn(key: String) {
                        mainHandler.post {
                            if (CassandraState.isTalking.value)
                                CassandraState.discardUserCandidate(key)
                        }
                    }

                    override fun onUserText(key: String, text: String) {
                        mainHandler.post {
                            if (CassandraState.isTalking.value) {
                                if (text.isNotBlank() && !text.startsWith("[")) {
                                    lastConversationEvent = SystemClock.elapsedRealtime()
                                }
                                CassandraState.userTranscription(key, text)
                            }
                        }
                    }

                    override fun onUserPartialText(key: String, text: String) {
                        mainHandler.post {
                            if (CassandraState.isTalking.value) {
                                CassandraState.userTranscriptionPartial(key, text)
                            }
                        }
                    }

                    override fun onAssistantStart(key: String) {
                        mainHandler.post {
                            if (CassandraState.isTalking.value) {
                                lastConversationEvent = SystemClock.elapsedRealtime()
                                CassandraState.assistantStarted(key)
                            }
                        }
                    }

                    override fun onAssistantText(key: String, text: String, isFinal: Boolean) {
                        mainHandler.post {
                            if (CassandraState.isTalking.value) {
                                lastConversationEvent = SystemClock.elapsedRealtime()
                                CassandraState.assistantText.value = text
                                CassandraState.assistantUpdated(key, text, isFinal)
                            }
                        }
                    }

                    override fun onSearchSource(title: String, url: String) {
                        mainHandler.post {
                            if (CassandraState.isTalking.value) {
                                CassandraState.source(title, url)
                            }
                        }
                    }

                    override fun onStopped(reason: String) {
                        mainHandler.post {
                            if (CassandraState.isTalking.value) endConversation(reason, true)
                        }
                    }
                }, wakeCapture)
                client.setMicGuardEnabled(CassandraState.micGuardEnabled.value)
                realtimeClient = client
            } catch (error: Exception) {
                endConversation("Ошибка подключения: ${error.message}", true)
            }
            conversationStarting = false
        }
    }

    private fun endConversation(reason: String, resumeWakeWord: Boolean) {
        mainHandler.removeCallbacks(idleCheck)
        conversationStarting = false
        CassandraState.isTalking.value = false
        val toClose = realtimeClient
        realtimeClient = null
        toClose?.close()
        // If connection setup failed before a Realtime audio session started,
        // still restore the local wake-word recognizer on the shared recorder.
        wakeCapture?.resumeWake()
        CassandraState.wakeVoskHypothesis.value = "—"
        CassandraState.partialResult.value = "—"
        CassandraState.voiceStatus.value = reason
        CassandraState.status.value = reason
        CassandraState.log(reason)
        if (resumeWakeWord && !destroyed && !paused && !chatGptOwnsMicrophone) {
            // Same recorder can resume recognition immediately; no 800-ms
            // microphone handoff gap or need to reopen AudioRecord.
            listening = false
            CassandraState.isListening.value = false
            startRecognizer()
        } else {
            updateNotification("Остановлено")
            releaseCpuWakeLock()
        }
    }

    private fun createNotificationChannel() {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val channel = NotificationChannel(
                NOTIFICATION_CHANNEL, "Голосовой ассистент — микрофон", NotificationManager.IMPORTANCE_LOW
            )
            channel.description = "Фоновое распознавание ключевого слова Vosk"
            manager.createNotificationChannel(channel)
        }
    }

    private fun buildNotification(text: String): Notification {
        val openApp = Intent(this, MainActivity::class.java)
        val pendingIntent = PendingIntent.getActivity(
            this, 0, openApp, PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE
        )
        val builder = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Notification.Builder(this, NOTIFICATION_CHANNEL)
        } else {
            @Suppress("DEPRECATION")
            Notification.Builder(this)
        }
        return builder
            .setContentTitle(AssistantClockSettingsStore.load(this).name)
            .setContentText(text)
            .setSmallIcon(android.R.drawable.ic_btn_speak_now)
            .setContentIntent(pendingIntent)
            .setOngoing(true)
            .build()
    }

    private fun updateNotification(text: String) {
        val manager = getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        manager.notify(NOTIFICATION_ID, buildNotification(text))
    }

    override fun onDestroy() {
        CassandraState.isProcessingCommand.value = false
        clearSingleTimer()
        stopReminderScheduler()
        mainHandler.removeCallbacks(alarmScheduler)
        stopRingingAlarm("service_destroy")
        resetSpeechAssembly()
        clearClarification("microphone_or_service_stopped")
        cancelPendingAlarmPrefix()
        cancelIntentRequest()
        cancelWeatherRequest()
        mainHandler.removeCallbacks(deviceProfileTimer)
        destroyed = true
        paused = true
        mainHandler.removeCallbacks(idleCheck)
        cancelCommandConfirmation()
        if (CassandraState.isTalking.value) endConversation("Служба остановлена", false)
        releaseRecognizer()
        audioCaptureDiagnostic.snapshot("SERVICE_DESTROY")
        audioCaptureDiagnostic.stop()
        runCatching { model?.close() }
        model = null
        releaseCpuWakeLock()
        wakeLock = null
        CassandraState.isModelReady.value = false
        CassandraState.serviceActive.value = false
        CassandraState.status.value = "Служба остановлена"
        super.onDestroy()
    }
}

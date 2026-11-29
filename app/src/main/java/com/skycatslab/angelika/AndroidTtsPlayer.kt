package com.skycatslab.angelika

import android.content.Context
import android.media.AudioAttributes
import android.os.Handler
import android.os.Looper
import android.speech.tts.TextToSpeech
import android.speech.tts.UtteranceProgressListener
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong

/**
 * On-device Android TTS. No extra cloud service is used by this class; the actual
 * installed TTS engine may itself require network access for some voices.
 *
 * onRangeStart is *optional*: Android invokes it only when the selected TTS
 * engine supplies timing. When the next range starts, the previous range has
 * completed; that is our best word-boundary interruption point.
 */
class AndroidTtsPlayer(
    context: Context,
    private val listener: Listener
) {
    interface Listener {
        fun onInitialized(available: Boolean, details: String)
        fun onPlaybackStarted()
        fun onRange(range: String, count: Int)
        fun onPlaybackFinished(interrupted: Boolean, reason: String)
    }

    private val main = Handler(Looper.getMainLooper())
    private val lock = Any()
    private val serial = AtomicLong(0L)
    private var currentId: String? = null
    private var currentText = ""
    private var rangeCount = 0
    private var lastRange = ""
    private var pendingBoundaryStop = false
    @Volatile private var prepared = false
    @Volatile private var alive = true

    private lateinit var tts: TextToSpeech

    init {
        tts = TextToSpeech(context.applicationContext) { status ->
        if (!alive) return@TextToSpeech
        if (status != TextToSpeech.SUCCESS) {
            listener.onInitialized(false, "Android TTS: ошибка инициализации ($status)")
            return@TextToSpeech
        }
        val languageResult = tts.setLanguage(Locale("ru", "RU"))
        if (languageResult == TextToSpeech.LANG_MISSING_DATA ||
            languageResult == TextToSpeech.LANG_NOT_SUPPORTED) {
            listener.onInitialized(false, "Android TTS: русский голос отсутствует. Установи русский голос в настройках синтеза речи.")
            return@TextToSpeech
        }
        tts.setSpeechRate(0.95f)
        tts.setAudioAttributes(AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_VOICE_COMMUNICATION)
            .setContentType(AudioAttributes.CONTENT_TYPE_SPEECH)
            .build())
        prepared = true
        listener.onInitialized(true, "Android TTS: русский голос готов (${tts.defaultEngine})")
        }
        tts.setOnUtteranceProgressListener(object : UtteranceProgressListener() {
            override fun onStart(utteranceId: String) {
                if (isCurrent(utteranceId)) listener.onPlaybackStarted()
            }

            override fun onDone(utteranceId: String) {
                finish(utteranceId, false, "Озвучивание завершено")
            }

            @Deprecated("Handled by the two-argument onError")
            override fun onError(utteranceId: String) {
                finish(utteranceId, true, "Ошибка Android TTS")
            }

            override fun onError(utteranceId: String, errorCode: Int) {
                finish(utteranceId, true, "Android TTS: код ошибки $errorCode")
            }

            override fun onStop(utteranceId: String, interrupted: Boolean) {
                finish(utteranceId, interrupted, "Android TTS остановлен")
            }

            override fun onRangeStart(utteranceId: String, start: Int, end: Int, frame: Int) {
                var count = 0
                var word = ""
                var previousRange = ""
                var shouldStop = false
                synchronized(lock) {
                    if (alive && utteranceId == currentId) {
                        previousRange = lastRange
                        rangeCount++
                        count = rangeCount
                        if (start >= 0 && end <= currentText.length && end > start) {
                            word = currentText.substring(start, end)
                        }
                        lastRange = word
                        if (pendingBoundaryStop) {
                            // We're at the start of a new range. The previous
                            // range has finished: stop *before* this next range.
                            shouldStop = true
                            pendingBoundaryStop = false
                        }
                    }
                }
                if (count != 0) listener.onRange(word, count)
                if (shouldStop) stopNow("Прерывание после «$previousRange» (граница TTS)")
            }
        })
    }

    val isSpeaking: Boolean get() = synchronized(lock) { currentId != null }
    val hasWordTimings: Boolean get() = synchronized(lock) { rangeCount > 0 }
    val isReady: Boolean get() = prepared

    fun speak(text: String): Boolean {
        if (!prepared || !alive) return false
        val cleaned = text.trim()
        if (cleaned.isBlank()) return false
        val id = "cassandra-${serial.incrementAndGet()}"
        synchronized(lock) {
            currentId = id
            currentText = cleaned
            rangeCount = 0
            lastRange = ""
            pendingBoundaryStop = false
        }
        val result = tts.speak(cleaned, TextToSpeech.QUEUE_FLUSH, null, id)
        if (result != TextToSpeech.SUCCESS) {
            finish(id, true, "Не удалось запустить Android TTS ($result)")
            return false
        }
        return true
    }

    /** Request word-aligned stop. A timeout is only a safety fallback if the
     * installed engine doesn't provide any onRangeStart callback (or gets stuck).
     */
    fun stopAtNextRange() {
        val id = synchronized(lock) {
            if (currentId == null || pendingBoundaryStop) return
            pendingBoundaryStop = true
            currentId
        } ?: return
        main.postDelayed({
            val isWaiting: Boolean
            val hadRange: Boolean
            synchronized(lock) {
                isWaiting = alive && currentId == id && pendingBoundaryStop
                hadRange = rangeCount > 0
            }
            // Engines with word ranges may take longer than 2 seconds to say a
            // long word: do not cut it merely due to that elapsed time.
            if (isWaiting && !hadRange) {
                stopNow("TTS не сообщил границы слов: вынужденная остановка")
            }
        }, 2500L)
        main.postDelayed({
            val isWaiting = synchronized(lock) {
                alive && currentId == id && pendingBoundaryStop
            }
            if (isWaiting) stopNow("TTS не дошёл до следующей границы: аварийная остановка")
        }, 10_000L)
    }

    fun stopNow(reason: String) {
        synchronized(lock) {
            val oldId = currentId ?: return
            currentId = null
            currentText = ""
            pendingBoundaryStop = false
        }
        tts.stop()
        listener.onPlaybackFinished(true, reason)
    }

    private fun isCurrent(id: String): Boolean = synchronized(lock) {
        alive && currentId == id
    }

    private fun finish(id: String, interrupted: Boolean, reason: String) {
        val emit = synchronized(lock) {
            if (!alive || currentId != id) false
            else {
                currentId = null
                currentText = ""
                pendingBoundaryStop = false
                true
            }
        }
        if (emit) listener.onPlaybackFinished(interrupted, reason)
    }

    fun shutdown() {
        synchronized(lock) {
            alive = false
            currentId = null
            pendingBoundaryStop = false
        }
        tts.stop()
        tts.shutdown()
    }
}

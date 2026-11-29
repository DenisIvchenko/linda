package com.skycatslab.angelika

import java.util.ArrayDeque
import java.util.Locale

/**
 * A conservative SECOND gate after OpenAI server VAD and ASR. It does not
 * claim to identify a human voice from PCM. It prevents our own recent reply
 * being treated as a fresh user turn and rejects isolated ASR hallucinations
 * while the speaker is active.
 *
 * All calls happen on the WebSocket event thread.
 */
internal class SpeechInputGuard(private val savedName: String) {
    private val wakeWords: List<String> = savedName.lowercase(Locale.ROOT)
        .replace('ё', 'е')
        .replace(Regex("[^\\p{L}\\p{N}]+"), " ")
        .trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
    private fun onlyWakeName(words: List<String>): Boolean =
        wakeWords.isNotEmpty() && words == wakeWords
    private data class AssistantPhrase(val id: String, var text: String, var updatedMs: Long)
    private val replies = ArrayDeque<AssistantPhrase>()

    enum class Verdict {
        ACCEPT, TOO_SHORT, EMPTY, WAKE_ONLY, ONE_WORD_DURING_OUTPUT,
        ACK_DURING_OUTPUT, ECHO
    }

    /** Keep the latest streaming transcript and a few recently spoken replies. */
    fun noteAssistant(responseId: String, text: String, nowMs: Long) {
        if (responseId.isBlank() || text.isBlank()) return
        val found = replies.firstOrNull { it.id == responseId }
        if (found == null) {
            replies.addLast(AssistantPhrase(responseId, text.takeLast(3200), nowMs))
        } else {
            found.text = text.takeLast(3200)
            found.updatedMs = nowMs
        }
        while (replies.size > 5) replies.removeFirst()
        discardOld(nowMs)
    }

    fun classify(text: String, durationMs: Long, duringOutput: Boolean,
                 stopCommand: Boolean, nowMs: Long): Verdict {
        val tokens = tokenize(text)
        if (tokens.isEmpty()) return Verdict.EMPTY
        if (stopCommand) return Verdict.ACCEPT // do not lose STOP to VAD timing races
        // Duration includes server VAD silence padding, so it is deliberately
        // only a minimal sanity check, not a voice/noise classifier.
        if (durationMs < 350L) return Verdict.TOO_SHORT
        if (onlyWakeName(tokens)) return Verdict.WAKE_ONLY
        if (duringOutput) {
            if (looksLikeEcho(tokens, nowMs)) return Verdict.ECHO
            // Short acknowledgements like "Да, всё просто" heard DURING our
            // own speech are not new questions. They can otherwise start an
            // infinite echo-response loop even after ASR paraphrasing.
            if (tokens.size <= 6 && tokens.first() in ACK_START &&
                tokens.none { it in REQUEST_WORDS }) return Verdict.ACK_DURING_OUTPUT
            // One-word ASR during loudspeaker playback is very often a fragment
            // of that same playback or a sound hallucinated as a word.
            val informative = tokens.count { it.length >= 3 && it !in FILLERS }
            if (informative < 2) return Verdict.ONE_WORD_DURING_OUTPUT
        }
        return if (tokens.any { it.length >= 3 || it.all(Char::isDigit) })
            Verdict.ACCEPT else Verdict.TOO_SHORT
    }

    /** A conservative gate for early interruption while our speaker is live.
     * A single sound or bare VAD event is insufficient. Compare preliminary
     * ASR to our own recent transcript before pausing playback.
     */
    fun isPlausibleInterruptPrefix(text: String, nowMs: Long): Boolean {
        val words = tokenize(text)
        if (words.isEmpty()) return false
        if (StopCommandDetector.isStopCommand(text, savedName)) return true
        if (onlyWakeName(words)) return false
        if (looksLikeEcho(words, nowMs)) return false
        if (words.size <= 6 && words.first() in ACK_START &&
            words.none { it in REQUEST_WORDS }) return false
        val informative = words.count { it.length >= 3 && it !in FILLERS }
        return informative >= 2
    }

    private fun looksLikeEcho(heard: List<String>, nowMs: Long): Boolean {
        discardOld(nowMs)
        val user = heard.filterNot { it in FILLERS }
        if (user.isEmpty()) return false
        for (reply in replies) {
            val spoken = tokenize(reply.text).filterNot { it in FILLERS }
            if (spoken.isEmpty()) continue
            val overlap = lcs(user, spoken)
            if (user.size <= 2) {
                if (overlap == user.size) return true
            } else if (overlap >= 2 && overlap.toDouble() / user.size >= 0.65) {
                return true
            }
        }
        return false
    }

    private fun discardOld(nowMs: Long) {
        while (replies.isNotEmpty() && nowMs - replies.first.updatedMs > 20_000L) {
            replies.removeFirst()
        }
    }

    private fun lcs(a: List<String>, b: List<String>): Int {
        // Two-row LCS: tolerant of missing ASR words, yet requires ordered overlap.
        val previous = IntArray(b.size + 1)
        val current = IntArray(b.size + 1)
        for (left in a) {
            current.fill(0)
            for (i in b.indices) {
                current[i + 1] = if (similarWord(left, b[i])) previous[i] + 1
                    else maxOf(current[i], previous[i + 1])
            }
            current.copyInto(previous)
        }
        return previous[b.size]
    }

    private fun similarWord(a: String, b: String): Boolean =
        a == b || (a.length >= 5 && b.length >= 5 && a.take(5) == b.take(5))

    private fun tokenize(raw: String): List<String> = raw.lowercase(Locale.ROOT)
        .replace('ё', 'е')
        .replace(Regex("[^\\p{L}\\p{N}]+"), " ")
        .trim()
        .split(Regex("\\s+"))
        .filter(String::isNotEmpty)
        .map { NUMBER_WORDS[it] ?: it }

    companion object {
        private val FILLERS = setOf("а", "и", "в", "с", "но", "это", "да", "ну", "вот", "же", "то", "не", "я", "ты")
        private val ACK_START = setOf("да", "ну", "ага", "угу", "верно", "правильно", "понятно", "точно")
        private val REQUEST_WORDS = setOf("что", "почему", "когда", "где", "как", "кто", "сколько", "зачем",
            "какой", "какая", "какие", "можно", "расскажи", "объясни", "скажи", "посчитай", "подскажи",
            "подожди", "погоди", "помоги", "проверь")
        private val NUMBER_WORDS = mapOf(
            "0" to "ноль", "1" to "один", "2" to "два", "3" to "три",
            "4" to "четыре", "5" to "пять", "6" to "шесть", "7" to "семь",
            "8" to "восемь", "9" to "девять", "10" to "десять", "11" to "одиннадцать",
            "12" to "двенадцать", "13" to "тринадцать", "14" to "четырнадцать",
            "15" to "пятнадцать", "16" to "шестнадцать", "17" to "семнадцать",
            "18" to "восемнадцать", "19" to "девятнадцать", "20" to "двадцать",
            "30" to "тридцать", "40" to "сорок", "50" to "пятьдесят",
            "60" to "шестьдесят", "70" to "семьдесят", "80" to "восемьдесят",
            "90" to "девяносто", "100" to "сто"
        )
    }
}

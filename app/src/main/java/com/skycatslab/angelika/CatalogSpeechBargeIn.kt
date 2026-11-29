package com.skycatslab.angelika

import java.util.Locale

/**
 * Conservative barge-in detection during a long spoken skill description.
 *
 * The same physical microphone hears the assistant's own loudspeaker. Vosk
 * partials are especially unstable and can contain words that were never
 * spoken. Therefore a partial is NOT enough to interrupt merely because it
 * contains a word absent from the expected text.
 *
 * Normal speech is checked on Vosk FINAL results. A clearly addressed
 * 'assistant name + stop' command may interrupt on a partial, allowing a
 * quick emergency stop. Without a separate near-end speech detector / proven
 * echo cancellation this remains heuristic, not speaker identification.
 */
internal class CatalogSpeechBargeIn(
    narration: String,
    assistantName: String
) {
    private val tokenPattern = Regex("[\\p{L}\\p{N}]+")
    private val narrationWords = words(narration).toSet()
    private val assistantWords = words(assistantName)
    private val stopWords = setOf("стоп", "хватит", "замолчи", "остановись", "прекрати", "стой", "подожди", "погоди")

    private fun words(phrase: String): List<String> =
        tokenPattern.findAll(phrase.lowercase(Locale.ROOT).replace('ё', 'е'))
            .map { it.value }
            .toList()

    private fun addressedToAssistant(utterance: List<String>): Boolean {
        if (assistantWords.isEmpty() || utterance.size < assistantWords.size) return false
        return utterance.windowed(assistantWords.size).any { it == assistantWords }
    }

    /**
     * Partial Vosk text can interrupt only for an unambiguous explicit
     * 'name + stop' expression. Bare 'stop' is accepted as a FINAL instead.
     */
    fun isExplicitPartialStop(hypothesis: String): Boolean {
        val utterance = words(hypothesis)
        return addressedToAssistant(utterance) && utterance.any { it in stopWords }
    }

    /** Diagnostic description of the very same rules used for a Vosk FINAL.
     * This is intentionally observational: no thresholds were changed.
     */
    data class FinalAssessment(
        val interrupt: Boolean,
        val reason: String,
        val wordCount: Int,
        val novelWordCount: Int,
        val noveltyPercent: Int,
        val addressed: Boolean,
        val explicitStop: Boolean
    )

    fun assessFinal(hypothesis: String): FinalAssessment {
        val utterance = words(hypothesis)
        if (utterance.isEmpty()) {
            return FinalAssessment(false, "empty", 0, 0, 0, false, false)
        }
        val explicitStop = utterance.any { it in stopWords }
        val addressed = addressedToAssistant(utterance)
        val novel = utterance.filter { it !in narrationWords && it !in assistantWords }.distinct()
        val noveltyPercent = (100f * novel.size / utterance.size).toInt()
        val reason = when {
            explicitStop -> "explicit_stop"
            addressed && novel.isNotEmpty() -> "addressed_novel_words"
            utterance.size >= 3 && novel.size >= 2 &&
                novel.size.toFloat() / utterance.size >= 0.60f -> "novel_final"
            else -> "probable_echo_or_short"
        }
        return FinalAssessment(
            interrupt = reason != "probable_echo_or_short",
            reason = reason,
            wordCount = utterance.size,
            novelWordCount = novel.size,
            noveltyPercent = noveltyPercent,
            addressed = addressed,
            explicitStop = explicitStop
        )
    }

    // Preserve the original public entry point and its exact decision logic.
    fun isFinalInterruption(hypothesis: String): Boolean = assessFinal(hypothesis).interrupt
}

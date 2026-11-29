package com.skycatslab.angelika

import java.util.Locale

/** Match the saved wake name at the beginning of a recognized phrase.
 * Recognition itself still depends on the installed Russian Vosk vocabulary.
 */
object RussianWakePhraseDetector {
    fun isWakeAddress(phrase: String, wakeWord: String): Boolean {
        val tokenPattern = Regex("[^\\p{L}]+")
        val words = phrase.lowercase(Locale.ROOT).split(tokenPattern).filter { it.isNotBlank() }
        val wakeWords = wakeWord.lowercase(Locale.ROOT).split(tokenPattern).filter { it.isNotBlank() }
        if (words.isEmpty() || wakeWords.isEmpty()) return false
        fun matches(start: Int): Boolean =
            words.size >= start + wakeWords.size &&
                words.subList(start, start + wakeWords.size) == wakeWords
        return matches(0) ||
            (words[0] in setOf("эй", "слушай", "привет") && matches(1))
    }
}

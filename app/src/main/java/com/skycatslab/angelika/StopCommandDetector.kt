package com.skycatslab.angelika

/**
 * Matches local user requests to STOP the current answer without asking the LLM.
 * This is intentionally an anchored command parser, NOT a substring search:
 * "Расскажи про слово стоп" must not end the assistant's response.
 */
internal object StopCommandDetector {
    private val leadingFillers = setOf("ну", "так", "слушай")
    private val afterNameFillers = setOf("пожалуйста", "ну", "все", "давай", "так")
    private val stopVerbs = setOf(
        "стоп", "стой", "хватит", "замолчи", "остановись",
        "останови", "прекрати", "перестань", "молчи"
    )
    private val negatedStopVerbs = setOf("говори", "продолжай", "рассказывай")

    fun isStopCommand(rawText: String, savedName: String): Boolean {
        val words = rawText.lowercase(java.util.Locale.ROOT)
            .replace('ё', 'е')
            .replace(Regex("[^\\p{L}\\p{N}]+"), " ")
            .trim()
            .split(Regex("\\s+"))
            .filter { it.isNotEmpty() }
        if (words.isEmpty()) return false
        val nameWords = savedName.lowercase(java.util.Locale.ROOT)
            .replace('ё', 'е')
            .replace(Regex("[^\\p{L}\\p{N}]+"), " ")
            .trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
        var index = 0

        // e.g. "Ну, Кассандра, стоп" or "Кассандра, стоп".
        while (index < words.size && index < 2 && words[index] in leadingFillers) index++
        if (nameWords.isNotEmpty() && words.drop(index).take(nameWords.size) == nameWords) {
            index += nameWords.size
        }
        val afterNameStart = index
        while (index < words.size && index - afterNameStart < 3 &&
            words[index] in afterNameFillers) index++

        val firstCommand = words.getOrNull(index) ?: return false
        if (firstCommand in stopVerbs) return true
        if (firstCommand == "не" && words.getOrNull(index + 1) in negatedStopVerbs) {
            return true
        }
        return false
    }
}

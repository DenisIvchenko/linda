package com.skycatslab.angelika

import java.util.Locale

/**
 * Stop-and-wait voice generation for explicit long-form requests.
 * One response.create = one small speech segment. The next call may be sent
 * only after the corresponding PCM has finished playing on AudioTrack.
 *
 * This is intentionally a heuristic dispatcher, not a transcript/audio aligner:
 * Realtime does not guarantee word timings or perfect compliance with prompts.
 */
internal class SegmentedSpeechPlan private constructor(
    private val kind: Kind,
    private val first: Int,
    private val last: Int,
    private val narrativeParts: Int,
    private val prompt: String,
    private val assistantName: String
) {
    enum class Kind { COUNTING, EXTENDED_EXPLANATION }

    private var partIndex = 0
    private val countPerPart = 8

    fun partNumber(): Int = partIndex + 1
    fun totalParts(): Int = when (kind) {
        Kind.COUNTING -> (last - first + countPerPart) / countPerPart
        Kind.EXTENDED_EXPLANATION -> narrativeParts
    }

    fun label(): String = when (kind) {
        Kind.COUNTING -> "Счёт"
        Kind.EXTENDED_EXPLANATION -> "Рассказ"
    }

    fun instructions(): String = when (kind) {
        Kind.COUNTING -> {
            val from = first + partIndex * countPerPart
            val to = minOf(last, from + countPerPart - 1)
            "Ты — $assistantName. Произнеси ПО-РУССКИ ТОЛЬКО натуральные числа " +
                "от $from до $to включительно, по одному, без предисловий, " +
                "комментариев и заключений. Ничего вне этого диапазона не говори. " +
                "Это часть ${partNumber()} из ${totalParts()} большого счёта."
        }
        Kind.EXTENDED_EXPLANATION -> {
            val stage = partNumber()
            val instruction = if (stage == 1) {
                "Начни с главной мысли, без вступления."
            } else {
                "Продолжи изложение с того места, где остановилась в предыдущей части; " +
                    "не повторяй уже произнесённое."
            }
            "Ты — $assistantName, говори естественно по-русски. Пользователь попросил " +
                "развёрнутый ответ на тему: «${prompt.take(250)}». " +
                "Сейчас часть $stage из $narrativeParts. $instruction " +
                "В этой части произнеси только ОДНУ короткую законченную мысль " +
                "(не более 12 слов), не обрывай слово или предложение. " +
                "Не говори номера частей, не предлагай помощь. " +
                (if (stage == narrativeParts) "Это последняя часть, закончи мысль." else "Тему пока не заверши целиком.")
        }
    }

    /** Returns true only if another, previously unrequested segment exists. */
    fun advance(): Boolean {
        if (partIndex + 1 >= totalParts()) return false
        partIndex++
        return true
    }

    companion object {
        private val numberWords = mapOf(
            "ноль" to 0, "один" to 1, "одна" to 1, "единица" to 1, "единицы" to 1,
            "одного" to 1, "двух" to 2, "два" to 2, "две" to 2,
            "трёх" to 3, "трех" to 3, "три" to 3, "четырёх" to 4, "четырех" to 4,
            "четыре" to 4, "пяти" to 5, "пять" to 5,
            "десяти" to 10, "десять" to 10, "двадцати" to 20, "двадцать" to 20,
            "тридцати" to 30, "тридцать" to 30,
            "пятидесяти" to 50, "пятьдесят" to 50,
            "ста" to 100, "сто" to 100, "сотни" to 100,
            "двухсот" to 200, "двести" to 200
        )

        fun fromUserRequest(raw: String, assistantName: String): SegmentedSpeechPlan? {
            val clean = raw.lowercase(Locale.ROOT)
                .replace('ё', 'е')
                .replace(Regex("[^\\p{L}\\p{N} ]"), " ")
                .replace(Regex("\\s+"), " ")
                .trim()
            val countVerb = Regex("(?:^| )(считай|посчитай|сосчитай|отсчитай|считать|перечисли|произнеси|назови)(?: |$)")
            if (countVerb.containsMatchIn(clean) &&
                !clean.contains("сколько") && !clean.contains("процент")) {
                val range = Regex("(?:^| )от ([\\p{L}\\d]+) до ([\\p{L}\\d]+)(?: |$)").find(clean)
                val from = if (range != null) parseNumber(range.groupValues[1]) else 1
                val end = if (range != null) parseNumber(range.groupValues[2]) else {
                    val to = Regex("(?:^| )до ([\\p{L}\\d]+)(?: |$)").find(clean)
                    to?.groupValues?.getOrNull(1)?.let(::parseNumber)
                }
                if (from != null && end != null && from in 0..200 && end in 1..200 &&
                    end >= from && end - from >= 10) {
                    return SegmentedSpeechPlan(Kind.COUNTING, from, end, 0, raw, assistantName)
                }
            }
            // Only explicit requests for an extended answer are segmented.
            // Normal short dialogue and web search retain the existing pathway.
            val longForm = listOf("подробно", "развернуто", "подробный", "длинный рассказ",
                "долго рассказывай", "расскажи историю", "расскажи подробно")
            val needsCurrentData = listOf("в интернете", "погода", "цены", "новости", "сегодня",
                "завтра", "сейчас стоит", "ищи", "найди")
            if (longForm.any { clean.contains(it) } && needsCurrentData.none { clean.contains(it) }) {
                return SegmentedSpeechPlan(Kind.EXTENDED_EXPLANATION, 0, 0, 5, raw, assistantName)
            }
            return null
        }

        private fun parseNumber(s: String): Int? = s.toIntOrNull() ?: numberWords[s]
    }
}

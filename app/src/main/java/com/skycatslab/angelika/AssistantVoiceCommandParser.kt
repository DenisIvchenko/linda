package com.skycatslab.angelika

import java.util.Locale

/** No guesses: only explicitly listed commands that contain the saved wake name. */
internal object AssistantVoiceCommandParser {
    enum class Action {
        NONE, OPEN_CHATGPT, DISABLE_MIC,
        VOLUME_UP, VOLUME_DOWN, VOLUME_SET,
        BRIGHTNESS_UP, BRIGHTNESS_DOWN, BRIGHTNESS_SET,
        QUERY_TIME, QUERY_VOLUME, QUERY_BRIGHTNESS, QUERY_BATTERY,
        WEATHER_LOCAL, WEATHER_PLACE,
        WEATHER_HOUR_LOCAL, WEATHER_HOUR_PLACE, WEATHER_DAY_LOCAL, WEATHER_DAY_PLACE,
        SKILL_LIST, SKILL_HELP, SET_TIMER, CANCEL_TIMER, SET_REMINDER, SET_ALARM, SAVE_NOTE, QUERY_NOTE, LIST_NOTES, LIST_REMINDERS, LIST_ALARMS
    }

    data class Command(
        val action: Action,
        val requestedPercent: Int? = null,
        val skillId: String? = null
    )

    private val wordPattern = Regex("[\\p{L}\\p{N}]+")
    private val greetings = setOf(
        "привет", "салют", "hello", "хелло", "хэлло", "хелоу", "хэллоу", "хеллоу",
        "bonjour", "бонжур", "бонжюр"
    )
    private val micVerbs = setOf("выключи", "выключить", "убей", "отключи", "отключить", "выруби")
    private val setVerbs = setOf("установи", "установить", "поставь", "сделай", "задай", "выставь")
    private val volumeWords = setOf("громкость", "громкости", "громкостью", "звук", "звука")
    private val brightnessWords = setOf("яркость", "яркости", "подсветку", "подсветки", "подсветка", "экран", "экрана")
    private val increaseWords = setOf("увеличь", "увеличить", "повысь", "повыше", "прибавь")
    private val decreaseWords = setOf("уменьши", "уменьшь", "уменьшить", "снизь", "убавь", "понизь")
    private val questionWords = setOf(
        "какая", "какой", "каково", "каков", "который", "сколько", "уровень", "текущая",
        "текущий", "сейчас", "осталось", "подскажи", "скажи", "назови", "покажи"
    )
    private val timeWords = setOf("время", "времени", "час", "часа", "часов")
    private val batteryWords = setOf(
        "заряд", "заряда", "заряжен", "заряжена", "батарея", "батареи",
        "аккумулятор", "аккумулятора"
    )

    private fun words(input: String): List<String> =
        wordPattern.findAll(input.lowercase(Locale.ROOT).replace('ё', 'е'))
            .map { it.value }.toList()

    private fun nameOffset(phrase: List<String>, name: List<String>): Int {
        if (name.isEmpty() || phrase.size < name.size) return -1
        return (0..phrase.size - name.size).firstOrNull { offset ->
            phrase.subList(offset, offset + name.size) == name
        } ?: -1
    }

    // Only the user-configured wake name is valid. There is no legacy alias.
    private fun acceptedNames(savedName: String): List<List<String>> =
        listOf(words(savedName)).filter { it.isNotEmpty() }

    /** Match a whole wake-name token sequence, never an arbitrary substring. */
    fun containsSavedName(phrase: String, savedName: String): Boolean {
        val actual = words(phrase)
        return acceptedNames(savedName).any { nameOffset(actual, it) >= 0 }
    }

    /**
     * Cheap, offline gate before any intent API request or local command dispatch.
     * A standalone name is NOT a command. Only the exact name + "привет"
     * opens the conversational mode; all other greetings are ignored.
     *
     * Match whole Vosk tokens and listed Russian inflection stems, never arbitrary
     * substrings of the entire phrase. The final intent is still determined downstream.
     */
    fun hasSupportedCommandMarker(phrase: String, savedName: String): Boolean {
        val utterance = words(phrase)
        val match = acceptedNames(savedName)
            .map { name -> name to nameOffset(utterance, name) }
            .firstOrNull { (_, offset) -> offset >= 0 } ?: return false
        val tail = utterance.take(match.second) + utterance.drop(match.second + match.first.size)
        if (tail.isEmpty()) return false
        // "Линда, привет" is handled separately without API; no other greeting
        // ("салют", "поговорим") is a command to launch ChatGPT.
        if (isDirectChatGptGreeting(phrase, savedName)) return false
        val tokens = tail.toSet()
        fun stem(vararg roots: String): Boolean = tail.any { word -> roots.any { word.startsWith(it) } }
        fun exact(vararg variants: String): Boolean = variants.any { it in tokens }

        // Functional nouns and their inflections. Includes the existing skills,
        // information queries, and local stopwatch/list actions.
        if (stem("таймер", "секундомер", "заметк", "заметочк", "заметок", "напоминан", "напоминал",
                "будильник", "микрофон", "громкост", "яркост", "подсветк", "настройк", "батаре",
                "аккумулятор", "заряд", "погод", "температур", "дожд", "осадк", "времен", "час",
                "списк", "команд", "функци", "возможност", "навык", "секунд", "отсчет")) return true
        if (exact("звук", "звука", "звуком", "экран", "экрана", "экране", "громче", "погромче",
                "тише", "потише", "ярче", "поярче", "тусклее", "тускло", "разбуди",
                "напомни", "напомнить", "запиши", "записать", "запомни", "сохрани", "засеки",
                "который", "умеешь", "умеет", "научи")) return true
        // Commands such as "Линда, сделай потише" or "Линда, сделай ярче".
        // A generic verb ("включи", "поставь", "сделай") by itself is NOT a marker.
        if (stem("прибав", "убав", "потиш", "погромч", "поярч", "потемн")) return true
        // Help requests are allowed only when asking about an implemented capability.
        if (exact("что", "как", "какие", "расскажи", "покажи", "объясни", "обьясни") &&
            (stem("уме", "навык", "функци", "возможност", "команд") ||
                exact("можешь", "умеешь"))) return true
        return false
    }

    /** A single entry point for deciding if speech may be routed. */
    fun isAllowedAddressedSpeech(phrase: String, savedName: String): Boolean =
        isDirectChatGptGreeting(phrase, savedName) || hasSupportedCommandMarker(phrase, savedName)

    fun isBareName(phrase: String, savedName: String): Boolean {
        val actual = words(phrase)
        return acceptedNames(savedName).any { actual == it }
    }

    /** Only the exact greeting opens ChatGPT. A bare name is NOT a greeting. */
    fun isDirectChatGptGreeting(phrase: String, savedName: String): Boolean {
        val actual = words(phrase)
        return acceptedNames(savedName).any { name ->
            actual == name + "привет"
        }
    }

    private val units = mapOf(
        "ноль" to 0, "один" to 1, "одна" to 1, "два" to 2, "две" to 2,
        "три" to 3, "четыре" to 4, "пять" to 5, "шесть" to 6,
        "семь" to 7, "восемь" to 8, "девять" to 9
    )
    private val teens = mapOf(
        "десять" to 10, "одиннадцать" to 11, "двенадцать" to 12,
        "тринадцать" to 13, "четырнадцать" to 14, "пятнадцать" to 15,
        "шестнадцать" to 16, "семнадцать" to 17, "восемнадцать" to 18,
        "девятнадцать" to 19
    )
    private val tens = mapOf(
        "двадцать" to 20, "тридцать" to 30, "сорок" to 40,
        "пятьдесят" to 50, "шестьдесят" to 60, "семьдесят" to 70,
        "восемьдесят" to 80, "девяносто" to 90
    )

    /** Vosk may return either 68 or 'шестьдесят восемь'. */
    private fun statedPercent(tokens: List<String>): Int? {
        val candidates = mutableListOf<Int>()
        for (i in tokens.indices) {
            val token = tokens[i]
            val number = token.toIntOrNull()
            when {
                number != null -> candidates += number
                token == "сто" -> candidates += 100
                token in teens -> candidates += teens.getValue(token)
                token in tens -> candidates += tens.getValue(token) + (tokens.getOrNull(i + 1)?.let { units[it] } ?: 0)
                token in units && (i == 0 || tokens[i - 1] !in tens) -> candidates += units.getValue(token)
            }
        }
        // Ambiguous multiple numbers: do not silently select one.
        return candidates.singleOrNull()?.takeIf { it in 0..100 }
    }

    fun parse(phrase: String, savedName: String): Action = parseCommand(phrase, savedName).action

    fun parseCommand(phrase: String, savedName: String): Command {
        val utterance = words(phrase)
        val match = acceptedNames(savedName)
            .map { name -> name to nameOffset(utterance, name) }
            .firstOrNull { (_, offset) -> offset >= 0 }
            ?: return Command(Action.NONE)
        val name = match.first
        val offset = match.second

        val tail = utterance.take(offset) + utterance.drop(offset + name.size)
        val set = tail.toSet()
        // Help must be parsed BEFORE executable device commands. For example,
        // "Кассандра, как выключить микрофон?" asks for instructions;
        // it must never switch off the microphone.
        val asksHow = set.any { it in setOf("как", "каким", "научи", "объясни", "обьясни", "инструкция", "инструкцию") } ||
            ("расскажи" in set && ("про" in set || "о" in set || "об" in set)) ||
            ("какие" in set && ("команды" in set || "фразы" in set)) ||
            ("подскажи" in set && "как" in set)
        val asksCapabilities = set.any { it in setOf(
            "умеешь", "умееш", "можешь", "умеет", "способна", "возможности",
            "навыки", "скиллы", "способности", "функции", "функционал",
            "возможностях", "возможностей", "возможность", "умею", "умеете"
        ) } || (set.any { it in setOf("команды", "фразы", "навыки") } &&
            set.any { it in setOf("какие", "перечисли", "назови", "список", "все", "расскажи") })
        val requestedSkill = if (asksHow || asksCapabilities)
            AssistantSkillCatalog.resolveTopic(tail) else null
        if (asksCapabilities && requestedSkill == null && !set.contains("как")) {
            return Command(Action.SKILL_LIST)
        }
        if (asksHow || asksCapabilities) {
            // Help questions must NEVER fall through to executable commands.
            return Command(Action.SKILL_HELP, skillId = requestedSkill)
        }
        if ("микрофон" in set && set.any { it in micVerbs }) return Command(Action.DISABLE_MIC)

        val volumeTarget = set.any { it in volumeWords } ||
            set.any { it in setOf("громче", "погромче", "тише", "потише") }
        val brightnessTarget = set.any { it in brightnessWords } ||
            set.any { it in setOf("ярче", "поярче", "тусклее", "тускло") }
        val batteryTarget = set.any { it in batteryWords }
        val timeTarget = set.any { it in timeWords }
        // No guessed answer when the utterance mentions several unrelated parameters.
        if (listOf(volumeTarget, brightnessTarget, batteryTarget, timeTarget).count { it } > 1) {
            return Command(Action.NONE)
        }
        val explicitlySet = set.any { it in setVerbs }
        val hasQuestion = set.any { it in questionWords }
        if (hasQuestion && !explicitlySet && statedPercent(tail) == null) {
            when {
                batteryTarget -> return Command(Action.QUERY_BATTERY)
                timeTarget -> return Command(Action.QUERY_TIME)
                volumeTarget -> return Command(Action.QUERY_VOLUME)
                brightnessTarget -> return Command(Action.QUERY_BRIGHTNESS)
            }
        }
        if (volumeTarget || brightnessTarget) {
            val numeric = statedPercent(tail)
            val up = set.any { it in increaseWords } ||
                (volumeTarget && set.any { it in setOf("громче", "погромче") }) ||
                (brightnessTarget && set.any { it in setOf("ярче", "поярче") })
            val down = set.any { it in decreaseWords } ||
                (volumeTarget && set.any { it in setOf("тише", "потише") }) ||
                (brightnessTarget && set.any { it in setOf("тусклее", "тускло") })
            // An ambiguous hybrid such as "сделай громче на 68" is not a
            // supported absolute command and must not be misinterpreted.
            if (numeric != null && (up || down)) return Command(Action.NONE)
            if (numeric != null && explicitlySet) return Command(
                if (volumeTarget) Action.VOLUME_SET else Action.BRIGHTNESS_SET, numeric)
            if (set.any { it in setVerbs } && tail.any { it.any(Char::isDigit) } && numeric == null) {
                return Command(Action.NONE)
            }
            if (up == down) return Command(Action.NONE)
            return Command(if (volumeTarget) {
                if (up) Action.VOLUME_UP else Action.VOLUME_DOWN
            } else {
                if (up) Action.BRIGHTNESS_UP else Action.BRIGHTNESS_DOWN
            })
        }

        if (tail.isEmpty() || set.any { it in greetings } ||
            ("бон" in set && "жур" in set)) return Command(Action.OPEN_CHATGPT)
        return Command(Action.NONE)
    }
}

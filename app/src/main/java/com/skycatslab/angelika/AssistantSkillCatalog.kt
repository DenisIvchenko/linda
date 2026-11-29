package com.skycatslab.angelika

import java.util.Locale

/**
 * Single source of truth for spoken help. Only capabilities present in the
 * current AngelikaChatGPT project belong here; planned features do not.
 *
 * Add a Skill when a new command is actually implemented. No audio cache:
 * replies are assembled at request time and spoken by CommandVoiceConfirmation.
 */
internal object AssistantSkillCatalog {
    data class Skill(
        val id: String,
        val title: String,
        val description: String,
        val brief: String,
        val topics: Set<String>,
        val examples: List<String>
    )

    val skills: List<Skill> = listOf(
        Skill(
            id = "conversation",
            title = "Разговор с ChatGPT",
            description = "Я могу открыть голосовой разговор с ChatGPT. " +
                "После окончания разговора снова слушаю локальные команды.",
            brief = "разговаривать через ChatGPT",
            topics = setOf("чат", "чатгпт", "chatgpt", "джипити", "общение", "разговор", "поговорить", "общаться"),
            examples = listOf("{name}, привет", "{name}, салют", "{name}, hello")
        ),
        Skill(
            id = "microphone",
            title = "Отключение микрофона",
            description = "Могу выключить локальное распознавание Vosk. " +
                "После этого включить микрофон можно только вручную на экране.",
            brief = "выключать микрофон",
            topics = setOf("микрофон", "микрофона", "микрофоном", "воск", "vosk"),
            examples = listOf("{name}, выключи микрофон", "Выключить микрофон, {name}")
        ),
        Skill(
            id = "volume",
            title = "Громкость",
            description = "Управляю громкостью телефона: громче, тише или точно в процентах. " +
                "Помню отдельные дневные и ночные значения и могу назвать текущую громкость.",
            brief = "регулировать громкость и сообщать её значение",
            topics = setOf("громкость", "громкости", "громкостью", "громче", "погромче", "тише", "потише", "звук", "звука"),
            examples = listOf("{name}, громче", "{name}, установи громкость 68 процентов", "{name}, какая громкость")
        ),
        Skill(
            id = "brightness",
            title = "Яркость",
            description = "Управляю яркостью дисплея: ярче, тусклее или точно в процентах. " +
                "Могу назвать текущую яркость. Дневные и ночные значения хранятся отдельно.",
            brief = "регулировать яркость экрана и сообщать её значение",
            topics = setOf("яркость", "яркости", "ярче", "поярче", "тусклее", "тускло", "подсветку", "подсветки", "подсветка"),
            examples = listOf("{name}, ярче", "{name}, уменьши яркость", "{name}, установи яркость 40")
        ),
        Skill(
            id = "time",
            title = "Текущее время",
            description = "Могу сказать точное текущее время по часам телефона.",
            brief = "называть текущее время",
            topics = setOf("время", "времени", "час", "часа", "часов", "который"),
            examples = listOf("{name}, сколько времени", "Который час, {name}")
        ),
        Skill(
            id = "battery",
            title = "Заряд аккумулятора",
            description = "Могу сказать, сколько процентов заряда осталось в аккумуляторе телефона.",
            brief = "сообщать заряд аккумулятора",
            topics = setOf("заряд", "заряда", "заряжен", "батарея", "батареи", "аккумулятор", "аккумулятора"),
            examples = listOf("{name}, сколько заряда", "{name}, какой заряд аккумулятора")
        ),
        Skill(
            id = "weather_local",
            title = "Погода в домашнем городе",
            description = "Могу назвать погоду сейчас, прогноз на конкретный час и общий прогноз " +
                "на сегодня, завтра или указанную дату в домашнем городе из настроек. " +
                "Могу проверить ожидаемые осадки по данным Open-Meteo.",
            brief = "сообщать погоду в домашнем городе",
            topics = setOf("погода", "погоде", "погоду", "температура", "температуру", "заокном"),
            examples = listOf("{name}, какая погода", "{name}, какая погода завтра", "{name}, какая погода будет в пять вечера", "{name}, будет ли сегодня дождь")
        ),
        Skill(
            id = "weather_place",
            title = "Погода в другом городе",
            description = "Могу назвать погоду сейчас, прогноз на конкретный час или на весь день " +
                "в названном городе. Если место неоднозначно, попрошу уточнить.",
            brief = "сообщать погоду в других городах",
            topics = setOf("город", "городе", "место", "месте", "страна", "стране", "алматы"),
            examples = listOf("{name}, какая погода в Алматы", "{name}, погода в Москве завтра", "{name}, какая погода в Алматы завтра в семь вечера")
        ),
        Skill(
            id = "timer",
            title = "Таймер",
            description = "Устанавливаю один таймер обратного отсчёта на указанную длительность " +
                "до семи дней. Отсчёт показываю на плитке часов. Когда время истекает, " +
                "подаю три звуковых сигнала и сообщаю исходную длительность. " +
                "Следующий таймер заменяет предыдущий. Могу остановить или удалить его голосом.",
            brief = "устанавливать и отменять один таймер",
            topics = setOf("таймер", "таймера", "таймеры", "отсчёт", "отсчет", "засеки"),
            examples = listOf("{name}, установи таймер на 9 минут 43 секунды",
                "{name}, засеки полторы минуты", "{name}, останови таймер",
                "{name}, удали таймер")
        ),
        Skill(
            id = "clock",
            title = "Плавающие часы",
            description = "После тридцати секунд без распознанных слов отображаю на тёмном экране " +
                "плавающие часы с датой. Коснись экрана, чтобы вернуться к кнопкам.",
            brief = "показывать плавающие часы с датой",
            topics = setOf("часы", "часики", "плавающие", "заставка", "заставку", "экраном"),
            examples = emptyList()
        ),
        Skill(
            id = "settings",
            title = "Настройки помощника",
            description = "На активном экране открой плитку «Настройки». " +
                "Там можно поменять моё имя и время начала дневного и ночного режима, " +
                "а также их громкость и яркость. Закрой настройки крестиком, чтобы сохранить.",
            brief = "работать с дневными и ночными настройками и менять моё имя через экран настроек",
            topics = setOf("настройки", "настройках", "имя", "имени", "название", "ночной", "дневной", "режим", "режимы"),
            examples = emptyList()
        )
    )

    private val byId: Map<String, Skill> = skills.associateBy { it.id }

    fun resolveTopic(words: List<String>): String? {
        val normalized = words.map { it.lowercase(Locale.ROOT).replace('ё', 'е') }.toSet()
        val matches = skills.filter { skill -> skill.topics.any { it in normalized } }
        return matches.singleOrNull()?.id // ambiguous: ask the user to specify a function
    }

    fun listReply(assistantName: String): String =
        "Я умею: ${skills.joinToString(separator = "; ") { it.brief }}. " +
            "Чтобы узнать, как пользоваться любой функцией, спроси, например: " +
            "«$assistantName, как изменить громкость?»"

    fun helpReply(skillId: String, assistantName: String): String? {
        val skill = byId[skillId] ?: return null
        val examples = skill.examples.map { it.replace("{name}", assistantName) }
        return buildString {
            append(skill.description)
            if (examples.isNotEmpty()) {
                append(" Скажи, например: ")
                append(examples.joinToString(separator = "; или: ") { "«$it»" })
                append(".")
            }
        }
    }
}

package com.skycatslab.angelika

import okhttp3.Call
import okhttp3.Callback
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.time.ZonedDateTime
import java.time.format.DateTimeFormatter
import java.util.concurrent.TimeUnit

/**
 * Meaning-only classification of an already recognized Vosk phrase.
 * NEVER executes actions. The caller verifies the configured name locally,
 * validates this result, reads Android device values, and performs commands.
 * Independent of the official ChatGPT Voice application's audio path.
 */
internal class AssistantIntentClassifier(private val apiKey: String) {
    companion object {
        const val MODEL = "gpt-6-luna"
        private val JSON = "application/json; charset=utf-8".toMediaType()
        private val http = OkHttpClient.Builder()
            .connectTimeout(8, TimeUnit.SECONDS)
            .readTimeout(18, TimeUnit.SECONDS)
            .callTimeout(23, TimeUnit.SECONDS)
            .build()

        private val ACTIONS = listOf(
            "OPEN_CHATGPT", "DISABLE_MIC", "VOLUME_UP", "VOLUME_DOWN", "VOLUME_SET",
            "BRIGHTNESS_UP", "BRIGHTNESS_DOWN", "BRIGHTNESS_SET", "QUERY_TIME",
            "QUERY_VOLUME", "QUERY_BRIGHTNESS", "QUERY_BATTERY",
            "WEATHER_LOCAL", "WEATHER_PLACE",
            "WEATHER_HOUR_LOCAL", "WEATHER_HOUR_PLACE", "WEATHER_DAY_LOCAL", "WEATHER_DAY_PLACE", "SKILL_LIST",
            "SKILL_HELP", "SET_TIMER", "CANCEL_TIMER", "SET_REMINDER", "SET_ALARM", "SAVE_NOTE", "QUERY_NOTE", "LIST_NOTES", "LIST_REMINDERS", "LIST_ALARMS", "CLARIFY", "UNKNOWN"
        )

        private fun responseSchema(): JSONObject {
            val props = JSONObject()
                .put("action", JSONObject().put("type", "string")
                    .put("enum", JSONArray(ACTIONS)))
                .put("percent", JSONObject().put("type", JSONArray().put("integer").put("null")))
                .put("skill_id", JSONObject().put("type", JSONArray().put("string").put("null")))
                .put("place", JSONObject().put("type", JSONArray().put("string").put("null")))
                .put("weather_day", JSONObject().put("type", JSONArray().put("string").put("null")))
                .put("weather_hour", JSONObject().put("type", JSONArray().put("integer").put("null")))
                .put("weather_minute", JSONObject().put("type", JSONArray().put("integer").put("null")))
                .put("weather_focus", JSONObject().put("type", "string")
                    .put("enum", JSONArray().put("general").put("rain")))
                .put("timer_hours", JSONObject().put("type", JSONArray().put("integer").put("null")))
                .put("timer_minutes", JSONObject().put("type", JSONArray().put("integer").put("null")))
                .put("timer_seconds", JSONObject().put("type", JSONArray().put("integer").put("null")))
                .put("reminder_at", JSONObject().put("type", JSONArray().put("string").put("null")))
                .put("reminder_text", JSONObject().put("type", JSONArray().put("string").put("null")))
                .put("note_text", JSONObject().put("type", JSONArray().put("string").put("null")))
                .put("alarm_hour", JSONObject().put("type", JSONArray().put("integer").put("null")))
                .put("alarm_minute", JSONObject().put("type", JSONArray().put("integer").put("null")))
                .put("alarm_date", JSONObject().put("type", JSONArray().put("string").put("null")))
                .put("alarm_weekdays", JSONObject().put("type", "array")
                    .put("items", JSONObject().put("type", "integer")))
                .put("alarm_repeat", JSONObject().put("type", "string")
                    .put("enum", JSONArray().put("none").put("daily").put("weekly")))
                .put("reply", JSONObject().put("type", "string"))
            return JSONObject()
                .put("type", "object")
                .put("properties", props)
                .put("required", JSONArray().put("action").put("percent").put("skill_id")
                    .put("place").put("weather_day").put("weather_hour")
                    .put("weather_minute").put("weather_focus")
                    .put("timer_hours").put("timer_minutes").put("timer_seconds")
                    .put("reminder_at").put("reminder_text").put("note_text")
                    .put("alarm_hour").put("alarm_minute").put("alarm_date")
                    .put("alarm_weekdays").put("alarm_repeat").put("reply"))
                .put("additionalProperties", false)
        }

        /** Built from the same catalog used to answer 'what can you do?' */
        private fun instructions(name: String): String = buildString {
            append("Ты только классификатор намерений локального Android-помощника по имени «")
            append(name)
            append("». Вход — уже распознанный Vosk русский текст, возможны ошибки ASR. ")
            append("Верни строго одну команду из JSON schema и короткую русскую фразу reply, ")
            append("которую помощник произнесёт перед действием либо при ответе на вопрос. ")
            append("Никаких других действий. Рассматривай всю фразу целиком; ")
            append("Во время уточнения пользователь может исправить первоначальное намерение: " +
                "'нет, это заметка, а не напоминание' означает SAVE_NOTE, если содержание заметки известно; " +
                "не продолжай запрашивать время для отменённого напоминания. " +
                "При явном исправлении приоритет у последней корректировки пользователя, " +
                "но не придумывай отсутствующее содержание заметки или время. ")
            append("'привет, сколько времени' означает QUERY_TIME, а не OPEN_CHATGPT. ")
            append("OPEN_CHATGPT запрещён в этом классификаторе. Единственный способ открыть " +
                "голосовой ChatGPT — точная фраза 'имя помощника, привет', " +
                "которая обрабатывается локально, без вызова API. " +
                "Для прочих приветствий, просьб поговорить и одиночного имени верни UNKNOWN. ")
            append("DISABLE_MIC: непосредственный приказ выключить локальный микрофон. ")
            append("Вопрос 'как выключить микрофон' — SKILL_HELP, НИКОГДА не DISABLE_MIC. ")
            append("VOLUME_UP/DOWN и BRIGHTNESS_UP/DOWN — относительное изменение на следующую пятёрку, percent=null. ")
            append("VOLUME_SET/BRIGHTNESS_SET — явное точное значение 0..100 в percent, иначе CLARIFY. ")
            append("QUERY_TIME/VOLUME/BRIGHTNESS/BATTERY — вопросы о состоянии телефона, percent=null. ")
            append("Для погоды есть ровно 6 видов команд. WEATHER_LOCAL и WEATHER_PLACE — погода СЕЙЧАС. ")
            append("WEATHER_HOUR_LOCAL и WEATHER_HOUR_PLACE — прогноз на ТОЧНО НАЗВАННЫЙ час. ")
            append("WEATHER_DAY_LOCAL и WEATHER_DAY_PLACE — прогноз на ВЕСЬ день, если точного часа НЕТ. ")
            append("Суффикс PLACE выбирай ТОЛЬКО если назван населённый пункт; извлеки его в place ")
            append("в именительном падеже, со страной/областью при наличии. Иначе LOCAL и place=null. ")
            append("Примеры: 'какая погода' — WEATHER_LOCAL; 'какая погода в Алматы' — WEATHER_PLACE; ")
            append("'какая погода будет в 5 вечера' — WEATHER_HOUR_LOCAL, weather_hour=17; ")
            append("'что завтра в семь вечера в Москве' — WEATHER_HOUR_PLACE, weather_hour=19; ")
            append("'погода завтра' — WEATHER_DAY_LOCAL; 'будет ли сегодня дождь' — WEATHER_DAY_LOCAL, weather_focus=rain; ")
            append("'погода в Бишкеке послезавтра' — WEATHER_DAY_PLACE. ")
            append("Если спрашивают прогноз, будущее или осадки ЗА день, НЕ выбирай погоду СЕЙЧАС. ")
            append("Для прогнозов в weather_day укажи 'today', 'tomorrow', 'day_after_tomorrow', ")
            append("'offset:N' (через N дней), 'weekday:mon'...'weekday:sun' (ближайший названный день недели) ")
            append("или конкретную дату 'YYYY-MM-DD'. Для прогноза на сегодня без даты — 'today'. ")
            append("Время и дату вычисляет Kotlin в МЕСТНОМ ЧАСОВОМ ПОЯСЕ города. ")
            append("Для почасового прогноза weather_hour обязателен 0..23, weather_minute 0..59 (иначе 0). ")
            append("Если 'завтра вечером', но без конкретного часа — дневной прогноз, не угадывай час. ")
            append("Если время неоднозначно, например в семь без уточнения утра или вечера, верни CLARIFY. ")
            append("Для дневного прогноза weather_hour/weather_minute=null. Для текущей погоды ")
            append("weather_day/weather_hour/weather_minute=null. Для остальных действий тоже null. ")
            append("weather_focus='rain' только при вопросах про дождь/осадки, иначе 'general'. ")
            append("Текущая дата и время устройства: ")
            append(ZonedDateTime.now().format(DateTimeFormatter.ISO_OFFSET_DATE_TIME))
            append("; для явно названной даты без года укажи календарную дату, но если год неясен, CLARIFY. ")
            append("Если город или конкретное время не удаётся извлечь надёжно — CLARIFY. ")
            append("Не выдумывай погоду, температуру или географические названия. ")
            append("Для ВСЕХ погодных действий reply обязано включать {{answer}}; ")
            append("фактический ответ Kotlin запросит непосредственно у Open-Meteo. ")
            append("SET_TIMER — установить один таймер обратного отсчёта на длительность, " +
                "например «поставь таймер на 9 минут 43 секунды», «засеки полторы минуты», " +
                "«отсчитай 2 часа» или «напомни через 15 минут» без указанного события. " +
                "Для SET_TIMER верни timer_hours, timer_minutes, timer_seconds целыми числами: " +
                "0 часов, 9 минут, 43 секунды -> 0,9,43; полторы минуты -> 0,1,30. " +
                "Не превращай их в абсолютное время суток и не угадывай отсутствующую длительность. " +
                "Если время или смысл неоднозначен, CLARIFY. Длительность должна быть больше нуля " +
                "и не более 7 дней. Новый таймер заменяет предыдущий. " +
                "Для SET_TIMER reply должен быть «Установила таймер на {{duration}}», " +
                "но текст озвучивания окончательно строит Kotlin после проверки длительности. " +
                "CANCEL_TIMER — остановить, отменить, удалить, сбросить текущий таймер. " +
                "Для CANCEL_TIMER reply должен быть «Останавливаю таймер»; фактическое состояние проверит Kotlin. " +
                "Для всех других действий timer_hours/timer_minutes/timer_seconds=null. " )
            append("ВАЖНЫЙ ПРИОРИТЕТ: 'напомни мне, ЧТО нужно купить', 'напомни, какие шнурки', " +
                "'напомни, какой код я записал', 'что я просил запомнить' — всегда QUERY_NOTE, " +
                "это ВОПРОС о существующих заметках, а не SET_REMINDER и не CLARIFY. " +
                "В QUERY_NOTE не требуется дата или время. " +
                "SET_REMINDER возможен только когда пользователь просит СОЗДАТЬ новое уведомление " +
                "на время или после интервала: например 'напомни сегодня в 15:00 купить хлеб' " +
                "или 'напомни через час проверить воду'. Сам глагол 'напомни' НЕ означает " +
                "SET_REMINDER. Вопрос 'что нужно купить?' при наличии сохранённых заметок " +
                "обязательно QUERY_NOTE. ")
            append("SET_REMINDER — напомни/добавь напоминание с конкретным событием и временем, " +
                "включая 'напомни через 15 минут проверить воду'. Разрешено много независимых напоминаний. " +
                "Верни reminder_text — только содержание события (без обращения, даты и времени), " +
                "reminder_at — ТОЧНОЕ местное время устройства ISO-8601 вида YYYY-MM-DDTHH:mm:ss " +
                "(без UTC-offset), рассчитанное по текущим дате и времени устройства выше. " +
                "Для 'сегодня в 12:01' используй сегодняшнюю дату, даже если время уже прошло: " +
                "Kotlin отклонит прошедшее время, не переносить молча на завтра. " +
                "Если неясны день, час, минута или событие, CLARIFY: никогда не угадывай. " +
                "Для SET_REMINDER reply='Добавила напоминание'; остальные timer_* = null. " +
                "Для любых других действий reminder_at и reminder_text = null. " )
            append("SET_ALARM — только установка БУДИЛЬНИКА по местному времени телефона. " +
                "alarm_hour=0..23, alarm_minute=0..59. " +
                "Если названа дата или 'завтра' — разовый: alarm_repeat='none', alarm_date=YYYY-MM-DD, alarm_weekdays=[]. " +
                "Если названо только время 'поставь будильник на 7:30' — ежедневно: " +
                "alarm_repeat='daily', alarm_date=null, alarm_weekdays=[]. " +
                "Если сказано 'по будням', 'с понедельника по пятницу', отдельные дни недели — " +
                "alarm_repeat='weekly', alarm_date=null, alarm_weekdays=[1,2,3,4,5] (ISO дни: пн=1, вс=7). " +
                "Другие указанные дни недели в alarm_weekdays, без домысливания. " +
                "'Завтра' привязывай к текущей местной дате из контекста; " +
                "'в 7:30 утра'=07:30, 'в 7:30 вечера'=19:30. " +
                "При неоднозначном времени суток (например, 'на семь') — CLARIFY. " +
                "Разовый будильник с временем в прошлом отклонит Kotlin. " +
                "Для остальных действий alarm_hour/minute/date=null, alarm_weekdays=[], alarm_repeat='none'. " +
                "Для SET_ALARM reply='Поставила будильник'. " )
            append("LIST_NOTES, LIST_REMINDERS, LIST_ALARMS — перечислить ВСЕ записи соответствующего списка: " +
                "'что у нас в заметках', 'какие заметки есть', 'расскажи про наши заметки', " +
                "'покажи список напоминаний', 'что у нас с напоминаниями', " +
                "'перечисли будильники', 'какие будильники установлены'. " +
                "Это перечисление записей, а НЕ поиск отдельного факта и НЕ создание новой записи. " +
                "Для LIST_* не придумывай содержимое, количество или названия: " +
                "Kotlin самостоятельно прочитает соответствующее хранилище и произнесёт список. " +
                "Если пользователь спрашивает конкретный факт ИЗ заметок, например " +
                "'какие витамины я хотел купить', используй QUERY_NOTE, НЕ LIST_NOTES. " +
                "Для LIST_* все параметры null/пустые, reply='{{answer}}'. " )
            append("SAVE_NOTE — запомни, сохрани, добавь заметку: положи дословный смысл " +
                "в note_text без команды и имени помощника. Не создавай напоминание без указанного времени. " +
                "QUERY_NOTE — пользователь просит вспомнить ранее сохранённый факт: " +
                "какие шнурки, какой код активации, что я просил запомнить. " +
                "Для QUERY_NOTE note_text=null: фактический ответ формируется отдельным поиском по " +
                "реально сохранённым заметкам, никогда не выдумывай. " +
                "Для всех остальных действий note_text=null. Для SAVE_NOTE reply='Добавила заметку'. " )
            append("SKILL_LIST — список умений, SKILL_HELP — как пользоваться конкретным умением. ")
            append("Для SKILL_HELP используй skill_id из каталога; если тема неясна — CLARIFY. ")
            append("Если просьба неоднозначна — CLARIFY, если действие ещё не реализовано (")
            append("умный дом, музыка и прочие) — UNKNOWN. ")
            append("Все поля обязательны; percent, skill_id и place должны быть null, если не нужны. ")
            append("В reply для VOLUME/BRIGHTNESS_SET/UP/DOWN ОБЯЗАТЕЛЬНО вставляй ")
            append("{{target}} вместо числа: «Устанавливаю громкость на {{target}} процентов». ")
            append("Не вычисляй цель самостоятельно. Для QUERY_* и SKILL_LIST/HELP вставляй {{answer}} ")
            append("вместо фактов, например «{{answer}}»; значения берутся только из Android/каталога. ")
            append("Для OPEN_CHATGPT кратко: «Открываю голосовой разговор с ChatGPT». ")
            append("Для DISABLE_MIC кратко: «Выключаю микрофон». ")
            append("Для CLARIFY и UNKNOWN reply должен быть одним коротким уточнением ")
            append("или сообщением о неподдерживаемой возможности, без обещания выполнить действие. ")
            append("Никогда не вставляй в reply выдуманные данные телефона. ")
            append("Каталог реально существующих умений:\n")
            for (skill in AssistantSkillCatalog.skills) {
                append("- ").append(skill.id).append(": ").append(skill.description)
                if (skill.examples.isNotEmpty()) {
                    append(" Примеры: ").append(skill.examples.joinToString("; ") {
                        it.replace("{name}", name)
                    })
                }
                append('\n')
            }
        }
    }

    data class Result(
        val action: AssistantVoiceCommandParser.Action?,
        val percent: Int?,
        val skillId: String?,
        val place: String?,
        val weatherDay: String?,
        val weatherHour: Int?,
        val weatherMinute: Int?,
        val weatherRainFocus: Boolean,
        val timerDurationSeconds: Long?,
        val reminderAt: String?,
        val reminderText: String?,
        val noteText: String?,
        val alarmHour: Int?,
        val alarmMinute: Int?,
        val alarmDate: String?,
        val alarmWeekdays: List<Int>,
        val alarmRepeat: String,
        val reply: String,
        val special: String? = null
    )

    sealed class Outcome {
        data class Success(val result: Result) : Outcome()
        data class Failure(val category: String) : Outcome()
    }

    private var call: Call? = null

    fun cancel() {
        call?.cancel()
        call = null
    }

    /** Async: callback arrives on OkHttp thread, not Android main thread. */
    fun classify(
        phrase: String, name: String, callback: (Outcome) -> Unit,
        validationIssue: String? = null
    ) {
        // A rejected model result must never turn into an executable action.
        // Ask the same API for a user-facing CLARIFY question, with the actual
        // validation failure supplied as context, rather than guessing a value.
        val additionalInstructions = if (validationIssue == null) "" else
            "\nПРЕДЫДУЩИЙ результат для этой команды отклонён проверкой Kotlin: " +
            validationIssue + ". Обязательно верни action=CLARIFY и один короткий " +
            "вопрос пользователю в reply о недостающих или неоднозначных данных. " +
            "Не выполняй команду, не угадывай значение. Все поля, кроме " +
            "action и reply, оставь нейтральными/null согласно схеме."
        val body = JSONObject()
            .put("model", MODEL)
            .put("store", false)
            .put("reasoning", JSONObject().put("effort", "none"))
            .put("instructions", instructions(name) + additionalInstructions)
            .put("input", phrase.take(600))
            .put("max_output_tokens", 320)
            .put("text", JSONObject().put("format", JSONObject()
                .put("type", "json_schema")
                .put("name", "assistant_intent")
                .put("strict", true)
                .put("schema", responseSchema())))
        val request = Request.Builder()
            .url("https://api.openai.com/v1/responses")
            .header("Authorization", "Bearer $apiKey")
            .post(body.toString().toRequestBody(JSON))
            .build()
        val startedCall = http.newCall(request)
        call = startedCall
        startedCall.enqueue(object : Callback {
            override fun onFailure(call: Call, e: IOException) {
                callback(Outcome.Failure(if (call.isCanceled()) "cancelled" else "network_${e.javaClass.simpleName}"))
            }

            override fun onResponse(call: Call, response: Response) {
                try {
                    response.use {
                    val raw = it.body?.string().orEmpty()
                    if (!it.isSuccessful) {
                        callback(Outcome.Failure("http_${it.code}"))
                        return
                    }
                    try {
                        val root = JSONObject(raw)
                        if (root.optString("status") != "completed") {
                            callback(Outcome.Failure("response_${root.optString("status", "unknown")}"))
                            return
                        }
                        val outputs = root.optJSONArray("output") ?: JSONArray()
                        var jsonText: String? = null
                        var refusal = false
                        for (i in 0 until outputs.length()) {
                            val item = outputs.optJSONObject(i) ?: continue
                            if (item.optString("type") != "message") continue
                            val content = item.optJSONArray("content") ?: JSONArray()
                            for (j in 0 until content.length()) {
                                val part = content.optJSONObject(j) ?: continue
                                if (part.optString("type") == "refusal") refusal = true
                                if (part.optString("type") == "output_text") jsonText = part.optString("text")
                            }
                        }
                        if (refusal) {
                            callback(Outcome.Failure("refusal"))
                            return
                        }
                        val obj = JSONObject(jsonText ?: throw IOException("missing_output_text"))
                        val actionName = obj.getString("action")
                        if (validationIssue != null && actionName != "CLARIFY") {
                            callback(Outcome.Failure("clarification_not_returned"))
                            return
                        }
                        val action = when (actionName) {
                            "CLARIFY", "UNKNOWN" -> null
                            else -> AssistantVoiceCommandParser.Action.valueOf(actionName)
                        }
                        val pct = if (obj.isNull("percent")) null else obj.getInt("percent")
                        val id = if (obj.isNull("skill_id")) null else obj.getString("skill_id")
                        val place = if (obj.isNull("place")) null else obj.getString("place").trim()
                        val weatherDay = if (obj.isNull("weather_day")) null else obj.getString("weather_day").trim()
                        val weatherHour = if (obj.isNull("weather_hour")) null else obj.getInt("weather_hour")
                        val weatherMinute = if (obj.isNull("weather_minute")) null else obj.getInt("weather_minute")
                        val weatherFocus = obj.getString("weather_focus")
                        val tHours = if (obj.isNull("timer_hours")) null else obj.getInt("timer_hours")
                        val tMinutes = if (obj.isNull("timer_minutes")) null else obj.getInt("timer_minutes")
                        val tSeconds = if (obj.isNull("timer_seconds")) null else obj.getInt("timer_seconds")
                        val timerDuration = if (action == AssistantVoiceCommandParser.Action.SET_TIMER)
                            AssistantTimerDuration.fromParts(tHours, tMinutes, tSeconds) else null
                        val reminderAt = if (obj.isNull("reminder_at")) null else obj.getString("reminder_at").trim()
                        val reminderText = if (obj.isNull("reminder_text")) null else obj.getString("reminder_text").trim()
                        val noteText = if (obj.isNull("note_text")) null else obj.getString("note_text").trim()
                        val alarmHour = if (obj.isNull("alarm_hour")) null else obj.getInt("alarm_hour")
                        val alarmMinute = if (obj.isNull("alarm_minute")) null else obj.getInt("alarm_minute")
                        val alarmDate = if (obj.isNull("alarm_date")) null else obj.getString("alarm_date")
                        val alarmRepeat = obj.getString("alarm_repeat")
                        val alarmArr = obj.getJSONArray("alarm_weekdays")
                        val alarmWeekdays = (0 until alarmArr.length()).map { alarmArr.getInt(it) }
                        val alarmAction = action == AssistantVoiceCommandParser.Action.SET_ALARM
                        if (alarmAction) {
                            if (alarmHour == null || alarmHour !in 0..23 || alarmMinute == null || alarmMinute !in 0..59 ||
                                alarmRepeat !in setOf("none", "daily", "weekly") ||
                                alarmWeekdays.any { it !in 1..7 } || alarmWeekdays.size != alarmWeekdays.distinct().size ||
                                (alarmRepeat == "none" && (alarmDate == null || alarmWeekdays.isNotEmpty() ||
                                    runCatching { java.time.LocalDate.parse(alarmDate) }.isFailure)) ||
                                (alarmRepeat == "weekly" && (alarmDate != null || alarmWeekdays.isEmpty())) ||
                                (alarmRepeat == "daily" && (alarmDate != null || alarmWeekdays.isNotEmpty()))) {
                                callback(Outcome.Failure("invalid_alarm")); return
                            }
                        } else if (alarmHour != null || alarmMinute != null || alarmDate != null ||
                            alarmWeekdays.isNotEmpty() || alarmRepeat != "none") {
                            callback(Outcome.Failure("unexpected_alarm")); return
                        }
                        val saveNote = action == AssistantVoiceCommandParser.Action.SAVE_NOTE
                        if ((saveNote && (noteText.isNullOrBlank() || noteText.length > 1000 ||
                                noteText.any { it.isISOControl() })) || (!saveNote && noteText != null)) {
                            callback(Outcome.Failure("invalid_note"))
                            return
                        }
                        val reminderAction = action == AssistantVoiceCommandParser.Action.SET_REMINDER
                        if ((reminderAction && (reminderAt.isNullOrBlank() || reminderText.isNullOrBlank() ||
                                reminderText.length > 300 || reminderText.any { it.isISOControl() } ||
                                runCatching { java.time.LocalDateTime.parse(reminderAt ?: "") }.isFailure)) ||
                            (!reminderAction && (reminderAt != null || reminderText != null))) {
                            callback(Outcome.Failure("invalid_reminder"))
                            return
                        }
                        val reply = obj.getString("reply").trim().take(350)
                        if (reply.isBlank() || (pct != null && pct !in 0..100)) {
                            callback(Outcome.Failure("invalid_result"))
                            return
                        }
                        if (action in listOf(
                                AssistantVoiceCommandParser.Action.VOLUME_SET,
                                AssistantVoiceCommandParser.Action.BRIGHTNESS_SET
                            ) && pct == null) {
                            callback(Outcome.Failure("missing_percent"))
                            return
                        }
                        if (action == AssistantVoiceCommandParser.Action.SKILL_HELP &&
                            (id == null || AssistantSkillCatalog.skills.none { skill -> skill.id == id })) {
                            callback(Outcome.Failure("invalid_skill_id"))
                            return
                        }
                        // Reject parameters attached to an unrelated action.
                        if (pct != null && action != AssistantVoiceCommandParser.Action.VOLUME_SET &&
                            action != AssistantVoiceCommandParser.Action.BRIGHTNESS_SET) {
                            callback(Outcome.Failure("unexpected_percent"))
                            return
                        }
                        val currentWeather = action in setOf(
                            AssistantVoiceCommandParser.Action.WEATHER_LOCAL,
                            AssistantVoiceCommandParser.Action.WEATHER_PLACE)
                        val hourWeather = action in setOf(
                            AssistantVoiceCommandParser.Action.WEATHER_HOUR_LOCAL,
                            AssistantVoiceCommandParser.Action.WEATHER_HOUR_PLACE)
                        val dayWeather = action in setOf(
                            AssistantVoiceCommandParser.Action.WEATHER_DAY_LOCAL,
                            AssistantVoiceCommandParser.Action.WEATHER_DAY_PLACE)
                        val namedWeather = action in setOf(
                            AssistantVoiceCommandParser.Action.WEATHER_PLACE,
                            AssistantVoiceCommandParser.Action.WEATHER_HOUR_PLACE,
                            AssistantVoiceCommandParser.Action.WEATHER_DAY_PLACE)
                        if (namedWeather && (place.isNullOrBlank() || place.length > 100 ||
                                !place.any { ch -> ch.isLetter() } || place.any { ch -> ch.isISOControl() })) {
                            callback(Outcome.Failure("invalid_weather_place"))
                            return
                        }
                        if (place != null && !namedWeather) {
                            callback(Outcome.Failure("unexpected_place"))
                            return
                        }
                        if (weatherFocus !in setOf("general", "rain") ||
                            (!currentWeather && !hourWeather && !dayWeather && weatherFocus != "general")) {
                            callback(Outcome.Failure("invalid_weather_focus"))
                            return
                        }
                        if ((hourWeather || dayWeather) && !AssistantWeatherDate.isValidReference(weatherDay) ||
                            (!hourWeather && !dayWeather && weatherDay != null) ||
                            (hourWeather && (weatherHour !in 0..23 || weatherMinute !in 0..59)) ||
                            (!hourWeather && (weatherHour != null || weatherMinute != null))) {
                            callback(Outcome.Failure("invalid_weather_time"))
                            return
                        }
                        if (id != null && action != AssistantVoiceCommandParser.Action.SKILL_HELP) {
                            callback(Outcome.Failure("unexpected_skill_id"))
                            return
                        }
                        if ((action == AssistantVoiceCommandParser.Action.SET_TIMER && timerDuration == null) ||
                            (action != AssistantVoiceCommandParser.Action.SET_TIMER &&
                                (tHours != null || tMinutes != null || tSeconds != null))) {
                            callback(Outcome.Failure("invalid_timer_duration"))
                            return
                        }
                        callback(Outcome.Success(Result(action, pct, id, place,
                            weatherDay, weatherHour, weatherMinute, weatherFocus == "rain",
                            timerDuration, reminderAt, reminderText, noteText,
                            alarmHour, alarmMinute, alarmDate, alarmWeekdays, alarmRepeat, reply,
                            if (action == null) actionName else null)))
                    } catch (error: Exception) {
                        callback(Outcome.Failure("parse_${error.javaClass.simpleName}"))
                    }
                    }
                } catch (error: IOException) {
                    callback(Outcome.Failure("body_${error.javaClass.simpleName}"))
                }
            }
        })
    }
}

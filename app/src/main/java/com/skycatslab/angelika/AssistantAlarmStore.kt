package com.skycatslab.angelika

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject
import java.time.DayOfWeek
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.LocalTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Locale

/** Persisted local alarms. All wall-clock calculations use the device's current zone. */
internal object AssistantAlarmStore {
    private const val PREFS = "cassandra_alarm_schedule_v1"
    private const val KEY = "alarms_json"
    private const val MAX_ITEMS = 10_000 // bounded to prevent unbounded preference growth

    data class Alarm(
        val id: Long,
        val hour: Int,
        val minute: Int,
        val date: String?, // ISO local date for one-shot; null for repeating
        val weekdaysMask: Int, // ISO: Monday=bit0 ... Sunday=bit6; 127 daily
        val lastFiredDate: String = ""
    ) {
        val recurring: Boolean get() = date == null
        fun nextMs(now: Long = System.currentTimeMillis()): Long? {
            val zone = ZoneId.systemDefault()
            val nowLocal = Instant.ofEpochMilli(now).atZone(zone)
            val day0 = nowLocal.toLocalDate()
            for (step in 0..8) {
                val day = if (date != null) {
                    if (step != 0) return null
                    runCatching { LocalDate.parse(date) }.getOrNull() ?: return null
                } else day0.plusDays(step.toLong())
                if (date == null && (weekdaysMask and (1 shl (day.dayOfWeek.value - 1))) == 0) continue
                if (lastFiredDate == day.toString()) continue
                val moment = LocalDateTime.of(day, LocalTime.of(hour, minute))
                // In a daylight-saving gap, reject rather than silently schedule at a wrong time.
                val offsets = zone.rules.getValidOffsets(moment)
                if (offsets.isEmpty()) continue
                val millis = moment.atOffset(offsets[0]).toInstant().toEpochMilli()
                if (millis > now) return millis
            }
            return null
        }
        fun label(): String = if (date != null) {
            "${date} · %02d:%02d · разовый".format(Locale.ROOT, hour, minute)
        } else {
            val names = arrayOf("пн", "вт", "ср", "чт", "пт", "сб", "вс")
            val days = if (weekdaysMask == 127) "каждый день" else
                names.filterIndexed { i, _ -> weekdaysMask and (1 shl i) != 0 }.joinToString(", ")
            "%02d:%02d · %s".format(Locale.ROOT, hour, minute, days)
        }
    }

    fun load(context: Context): List<Alarm> = try {
        val raw = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY, "[]") ?: "[]"
        val arr = JSONArray(raw)
        buildList {
            for (i in 0 until minOf(arr.length(), MAX_ITEMS)) {
                val o = arr.optJSONObject(i) ?: continue
                val h = o.optInt("hour", -1); val m = o.optInt("minute", -1)
                val mask = o.optInt("weekdaysMask", 0)
                val day = o.optString("date").ifBlank { null }
                if (h !in 0..23 || m !in 0..59 || (day == null && mask !in 1..127) ||
                    (day != null && runCatching { LocalDate.parse(day) }.isFailure)) continue
                add(Alarm(o.getLong("id"), h, m, day, mask, o.optString("lastFiredDate")))
            }
        }
    } catch (_: Exception) { emptyList() }

    fun save(context: Context, items: List<Alarm>): Boolean = try {
        require(items.size <= MAX_ITEMS)
        val array = JSONArray()
        for (a in items) array.put(JSONObject().put("id", a.id).put("hour", a.hour)
            .put("minute", a.minute).put("date", a.date ?: "")
            .put("weekdaysMask", a.weekdaysMask).put("lastFiredDate", a.lastFiredDate))
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().putString(KEY, array.toString()).commit()
    } catch (_: Exception) { false }
}

package com.skycatslab.angelika

import java.time.DayOfWeek
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeParseException
import java.time.temporal.TemporalAdjusters
import java.time.temporal.ChronoUnit

/** Resolve relative weather dates in the LOCATION timezone, never the phone timezone. */
internal object AssistantWeatherDate {
    private val days = mapOf("mon" to DayOfWeek.MONDAY, "tue" to DayOfWeek.TUESDAY,
        "wed" to DayOfWeek.WEDNESDAY, "thu" to DayOfWeek.THURSDAY,
        "fri" to DayOfWeek.FRIDAY, "sat" to DayOfWeek.SATURDAY,
        "sun" to DayOfWeek.SUNDAY)

    fun isValidReference(ref: String?): Boolean {
        if (ref == null) return false
        return ref in setOf("today", "tomorrow", "day_after_tomorrow") ||
            ref.removePrefix("offset:").let { ref.startsWith("offset:") && it.toIntOrNull() in 0..15 } ||
            ref.startsWith("weekday:") && ref.removePrefix("weekday:") in days ||
            try { LocalDate.parse(ref); true } catch (_: DateTimeParseException) { false }
    }

    fun resolve(ref: String, zone: ZoneId, nowInstantMs: Long = System.currentTimeMillis()): LocalDate? {
        if (!isValidReference(ref)) return null
        val today = java.time.Instant.ofEpochMilli(nowInstantMs).atZone(zone).toLocalDate()
        val date = when {
            ref == "today" -> today
            ref == "tomorrow" -> today.plusDays(1)
            ref == "day_after_tomorrow" -> today.plusDays(2)
            ref.startsWith("offset:") -> today.plusDays(ref.removePrefix("offset:").toLong())
            ref.startsWith("weekday:") -> today.with(TemporalAdjusters.nextOrSame(days.getValue(ref.removePrefix("weekday:"))))
            else -> LocalDate.parse(ref)
        }
        return if (ChronoUnit.DAYS.between(today, date) in 0..15) date else null
    }
}

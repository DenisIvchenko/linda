package com.skycatslab.angelika

import java.util.Locale

/** One countdown timer. Only Kotlin converts validated parts to seconds. */
internal object AssistantTimerDuration {
    const val MAX_SECONDS = 7L * 24 * 60 * 60

    fun fromParts(hours: Int?, minutes: Int?, seconds: Int?): Long? {
        if (hours == null && minutes == null && seconds == null) return null
        val h = hours ?: 0
        val m = minutes ?: 0
        val s = seconds ?: 0
        if (h !in 0..168 || m !in 0..10080 || s !in 0..604800) return null
        val result = h.toLong() * 3600L + m.toLong() * 60L + s.toLong()
        return result.takeIf { it in 1..MAX_SECONDS }
    }

    private fun word(number: Long, singular: String, few: String, many: String): String {
        val lastTwo = number % 100
        val suffix = when {
            lastTwo in 11..14 -> many
            number % 10 == 1L -> singular
            number % 10 in 2..4 -> few
            else -> many
        }
        return "$number $suffix"
    }

    fun spoken(seconds: Long): String {
        val hours = seconds / 3600
        val minutes = (seconds % 3600) / 60
        val secs = seconds % 60
        return buildList {
            if (hours > 0) add(word(hours, "час", "часа", "часов"))
            if (minutes > 0) add(word(minutes, "минуту", "минуты", "минут"))
            if (secs > 0 || (hours == 0L && minutes == 0L)) {
                add(word(secs, "секунду", "секунды", "секунд"))
            }
        }.joinToString(" ")
    }

    /** At most 7 days, display stable monospaced H:MM:SS or MM:SS. */
    fun countdown(secondsRemaining: Long): String {
        val s = secondsRemaining.coerceAtLeast(0)
        val hours = s / 3600
        val minutes = (s % 3600) / 60
        val secs = s % 60
        return if (hours > 0) String.format(Locale.ROOT, "%d:%02d:%02d", hours, minutes, secs)
        else String.format(Locale.ROOT, "%02d:%02d", minutes, secs)
    }
}

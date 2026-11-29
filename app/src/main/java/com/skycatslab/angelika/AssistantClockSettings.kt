package com.skycatslab.angelika

import android.content.Context

/** Persisted screen and wake-name settings; no developer key or network access. */
internal data class AssistantClockSettings(
    val name: String = "Линда",
    val dayStartMinutes: Int = 8 * 60,
    val nightStartMinutes: Int = 22 * 60,
    val dayBrightnessPercent: Int = 50,
    val nightBrightnessPercent: Int = 20,
    val dayVolumePercent: Int? = 90,
    val nightVolumePercent: Int? = 20,
    // Preserve each Android stream's starting point on relative commands.
    val dayMediaVolumePercent: Int? = 90,
    val nightMediaVolumePercent: Int? = 20,
    val homeWeatherCity: String = "Бишкек"
) {
    fun isDayAt(hour: Int, minute: Int): Boolean {
        val now = hour * 60 + minute
        return if (dayStartMinutes < nightStartMinutes) {
            now >= dayStartMinutes && now < nightStartMinutes
        } else if (dayStartMinutes > nightStartMinutes) {
            now >= dayStartMinutes || now < nightStartMinutes
        } else {
            true // same times are treated as day for the whole day
        }
    }
}

internal object AssistantClockSettingsStore {
    private const val PREF_FILE = "angelika_clock_settings"
    private const val KEY_NAME = "assistant_name"
    private const val KEY_DAY = "day_start_minutes"
    private const val KEY_NIGHT = "night_start_minutes"
    private const val KEY_DAY_BRIGHTNESS = "day_clock_brightness_percent"
    private const val KEY_NIGHT_BRIGHTNESS = "night_clock_brightness_percent"
    private const val KEY_DAY_VOLUME = "day_output_volume_percent"
    private const val KEY_NIGHT_VOLUME = "night_output_volume_percent"
    private const val KEY_DAY_MEDIA = "day_media_volume_percent"
    private const val KEY_NIGHT_MEDIA = "night_media_volume_percent"
    private const val KEY_WEATHER_CITY = "weather_home_city"

    fun load(context: Context): AssistantClockSettings {
        val prefs = context.getSharedPreferences(PREF_FILE, Context.MODE_PRIVATE)
        // Keep every user-saved value. A missing key takes the new default.
        val dayVolume = if (prefs.contains(KEY_DAY_VOLUME)) prefs.getInt(KEY_DAY_VOLUME, 90).coerceIn(0, 100) else 90
        val nightVolume = if (prefs.contains(KEY_NIGHT_VOLUME)) prefs.getInt(KEY_NIGHT_VOLUME, 20).coerceIn(0, 100) else 20
        val storedName = prefs.getString(KEY_NAME, "Линда")?.trim()?.takeIf { it.isNotBlank() } ?: "Линда"
        val assistantName = if (storedName.equals("Кассандра", ignoreCase = true)) "Линда" else storedName
        if (storedName != assistantName) {
            prefs.edit().putString(KEY_NAME, assistantName).apply()
        }
        return AssistantClockSettings(
            name = assistantName,
            dayStartMinutes = prefs.getInt(KEY_DAY, 480).coerceIn(0, 1439),
            nightStartMinutes = prefs.getInt(KEY_NIGHT, 1320).coerceIn(0, 1439),
            dayBrightnessPercent = prefs.getInt(KEY_DAY_BRIGHTNESS, 50).coerceIn(0, 100),
            nightBrightnessPercent = prefs.getInt(KEY_NIGHT_BRIGHTNESS, 20).coerceIn(0, 100),
            dayVolumePercent = dayVolume,
            nightVolumePercent = nightVolume,
            dayMediaVolumePercent = if (prefs.contains(KEY_DAY_MEDIA)) prefs.getInt(KEY_DAY_MEDIA, dayVolume).coerceIn(0, 100) else dayVolume,
            nightMediaVolumePercent = if (prefs.contains(KEY_NIGHT_MEDIA)) prefs.getInt(KEY_NIGHT_MEDIA, nightVolume).coerceIn(0, 100) else nightVolume,
            homeWeatherCity = prefs.getString(KEY_WEATHER_CITY, "Бишкек")?.trim()?.takeIf { it.isNotBlank() } ?: "Бишкек"
        )
    }

    fun save(context: Context, value: AssistantClockSettings): Boolean {
        val editor = context.getSharedPreferences(PREF_FILE, Context.MODE_PRIVATE).edit()
            .putString(KEY_NAME, value.name.trim().replace(Regex("\\s+"), " "))
            .putInt(KEY_DAY, value.dayStartMinutes.coerceIn(0, 1439))
            .putInt(KEY_NIGHT, value.nightStartMinutes.coerceIn(0, 1439))
            .putInt(KEY_DAY_BRIGHTNESS, value.dayBrightnessPercent.coerceIn(0, 100))
            .putInt(KEY_NIGHT_BRIGHTNESS, value.nightBrightnessPercent.coerceIn(0, 100))
            .putString(KEY_WEATHER_CITY, value.homeWeatherCity.trim().take(100))
        if (value.dayVolumePercent == null) editor.remove(KEY_DAY_VOLUME)
        else editor.putInt(KEY_DAY_VOLUME, value.dayVolumePercent.coerceIn(0, 100))
        if (value.nightVolumePercent == null) editor.remove(KEY_NIGHT_VOLUME)
        else editor.putInt(KEY_NIGHT_VOLUME, value.nightVolumePercent.coerceIn(0, 100))
        if (value.dayMediaVolumePercent == null) editor.remove(KEY_DAY_MEDIA)
        else editor.putInt(KEY_DAY_MEDIA, value.dayMediaVolumePercent.coerceIn(0, 100))
        if (value.nightMediaVolumePercent == null) editor.remove(KEY_NIGHT_MEDIA)
        else editor.putInt(KEY_NIGHT_MEDIA, value.nightMediaVolumePercent.coerceIn(0, 100))
        return editor.commit()
    }
}

package com.skycatslab.angelika

import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.media.AudioManager
import android.os.BatteryManager
import android.provider.Settings
import java.util.Calendar
import kotlin.math.roundToInt

/**
 * Read-only replies for commands addressed to the assistant by its saved name.
 * Local device data only; ChatGPT API is used by the service solely for speech.
 */
internal object AssistantInformationAnswers {

    fun answer(context: Context, action: AssistantVoiceCommandParser.Action): String? =
        try {
            when (action) {
                AssistantVoiceCommandParser.Action.QUERY_TIME -> currentTime()
                AssistantVoiceCommandParser.Action.QUERY_VOLUME -> currentVolume(context)
                AssistantVoiceCommandParser.Action.QUERY_BRIGHTNESS -> currentBrightness(context)
                AssistantVoiceCommandParser.Action.QUERY_BATTERY -> currentBattery(context)
                else -> null
            }
        } catch (error: Exception) {
            MonitorLog.add(context, "DEVICE_INFO_QUERY_ERROR action=$action " +
                "error=${error.javaClass.simpleName} message=${error.message}")
            null
        }

    private fun currentTime(): String {
        val now = Calendar.getInstance()
        val hours = now.get(Calendar.HOUR_OF_DAY)
        val minutes = now.get(Calendar.MINUTE)
        return if (minutes == 0) {
            "Сейчас $hours ${russianPlural(hours, "час", "часа", "часов")} ровно"
        } else {
            "Сейчас $hours ${russianPlural(hours, "час", "часа", "часов")} " +
                "$minutes ${russianPlural(minutes, "минута", "минуты", "минут")}" 
        }
    }

    private fun currentVolume(context: Context): String? {
        val audio = context.getSystemService(Context.AUDIO_SERVICE) as? AudioManager ?: return null
        val settings = AssistantClockSettingsStore.load(context)
        val day = AssistantDeviceLevels(context).isDayNow(settings)
        val savedSpeech = if (day) settings.dayVolumePercent else settings.nightVolumePercent
        val savedMedia = if (day) settings.dayMediaVolumePercent else settings.nightMediaVolumePercent
        val speech = streamPercent(audio, AudioManager.STREAM_VOICE_CALL, savedSpeech) ?: return null
        val media = streamPercent(audio, AudioManager.STREAM_MUSIC, savedMedia) ?: return null
        MonitorLog.add(context, "DEVICE_INFO_VOLUME speechPercent=$speech mediaPercent=$media")
        return if (speech == media) {
            "Громкость телефона установлена на $speech процентов"
        } else {
            "Громкость голосовых ответов $speech процентов. " +
                "Громкость мультимедиа $media процентов"
        }
    }

    private fun streamPercent(audio: AudioManager, stream: Int, savedPercent: Int?): Int? {
        val maximum = audio.getStreamMaxVolume(stream)
        if (maximum <= 0) return null
        val index = audio.getStreamVolume(stream)
        val actualPercent = (index * 100f / maximum).roundToInt().coerceIn(0, 100)
        if (savedPercent == null) return actualPercent
        // Preserve an explicit 68% if its hardware index still matches what
        // our setter selected. Otherwise a hardware volume-key change wins.
        val minIndex = audio.getStreamMinVolume(stream)
        val expectedIndex = (savedPercent * maximum / 100f).roundToInt().coerceIn(minIndex, maximum)
        return if (index == expectedIndex) savedPercent else actualPercent
    }

    private fun currentBrightness(context: Context): String? {
        val resolver = context.contentResolver
        val mode = Settings.System.getInt(resolver,
            Settings.System.SCREEN_BRIGHTNESS_MODE, Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL)
        if (mode != Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL) {
            // Android may dynamically adjust effective light level in auto mode.
            return "Сейчас включена автоматическая регулировка яркости экрана"
        }
        val raw = Settings.System.getInt(resolver, Settings.System.SCREEN_BRIGHTNESS, -1)
        if (raw !in 0..255) return null
        val settings = AssistantClockSettingsStore.load(context)
        val day = AssistantDeviceLevels(context).isDayNow(settings)
        val saved = (if (day) settings.dayBrightnessPercent else settings.nightBrightnessPercent)
            .coerceIn(0, 100)
        val expected = (saved * 255f / 100f).roundToInt().coerceIn(1, 255)
        val percent = if (raw == expected) saved else (raw * 100f / 255f).roundToInt().coerceIn(0, 100)
        MonitorLog.add(context, "DEVICE_INFO_BRIGHTNESS raw=$raw percent=$percent auto=false")
        return "Яркость экрана установлена на $percent процентов"
    }

    private fun currentBattery(context: Context): String? {
        // BATTERY_CHANGED is a sticky intent; no ongoing receiver or wake lock needed.
        val battery = context.registerReceiver(null, IntentFilter(Intent.ACTION_BATTERY_CHANGED))
            ?: return null
        val level = battery.getIntExtra(BatteryManager.EXTRA_LEVEL, -1)
        val scale = battery.getIntExtra(BatteryManager.EXTRA_SCALE, -1)
        if (level < 0 || scale <= 0 || level > scale) return null
        val percent = (level * 100f / scale).roundToInt().coerceIn(0, 100)
        MonitorLog.add(context, "DEVICE_INFO_BATTERY level=$level scale=$scale percent=$percent")
        return "Заряд аккумулятора $percent процентов"
    }

    private fun russianPlural(number: Int, one: String, few: String, many: String): String {
        val remainder100 = number % 100
        if (remainder100 in 11..14) return many
        return when (number % 10) {
            1 -> one
            2, 3, 4 -> few
            else -> many
        }
    }
}

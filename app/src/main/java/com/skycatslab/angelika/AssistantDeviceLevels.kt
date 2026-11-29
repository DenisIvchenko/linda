package com.skycatslab.angelika

import android.content.Context
import android.media.AudioManager
import android.provider.Settings
import java.util.Calendar
import kotlin.math.roundToInt

/**
 * Logical levels are 0..100. Android volume indices are usually much coarser;
 * store the exact requested logical percent, and log the actual stream index.
 * Voice confirmations are played BEFORE executing a setting change.
 */
internal class AssistantDeviceLevels(private val context: Context) {
    enum class Kind { VOLUME, BRIGHTNESS }
    data class Change(
        val kind: Kind, val percent: Int, val isDay: Boolean,
        val mediaPercent: Int? = null
    )

    private val audio: AudioManager
        get() = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager

    fun isDayNow(settings: AssistantClockSettings = AssistantClockSettingsStore.load(context)): Boolean {
        val calendar = Calendar.getInstance()
        return settings.isDayAt(calendar.get(Calendar.HOUR_OF_DAY), calendar.get(Calendar.MINUTE))
    }

    private fun currentSpeechVolumePercent(): Int {
        val manager = audio
        val max = manager.getStreamMaxVolume(AudioManager.STREAM_VOICE_CALL)
        return if (max > 0) (manager.getStreamVolume(AudioManager.STREAM_VOICE_CALL) * 100f / max)
            .roundToInt().coerceIn(0, 100) else 0
    }

    private fun currentMediaVolumePercent(): Int {
        val manager = audio
        val max = manager.getStreamMaxVolume(AudioManager.STREAM_MUSIC)
        return if (max > 0) (manager.getStreamVolume(AudioManager.STREAM_MUSIC) * 100f / max)
            .roundToInt().coerceIn(0, 100) else 0
    }

    fun plan(action: AssistantVoiceCommandParser.Action, explicit: Int?): Change? {
        val settings = AssistantClockSettingsStore.load(context)
        val day = isDayNow(settings)
        val volume = when (action) {
            AssistantVoiceCommandParser.Action.VOLUME_UP,
            AssistantVoiceCommandParser.Action.VOLUME_DOWN,
            AssistantVoiceCommandParser.Action.VOLUME_SET -> true
            else -> false
        }
        val kind = when (action) {
            AssistantVoiceCommandParser.Action.VOLUME_UP,
            AssistantVoiceCommandParser.Action.VOLUME_DOWN,
            AssistantVoiceCommandParser.Action.VOLUME_SET -> Kind.VOLUME
            AssistantVoiceCommandParser.Action.BRIGHTNESS_UP,
            AssistantVoiceCommandParser.Action.BRIGHTNESS_DOWN,
            AssistantVoiceCommandParser.Action.BRIGHTNESS_SET -> Kind.BRIGHTNESS
            else -> return null
        }
        val current = if (volume) {
            (if (day) settings.dayVolumePercent else settings.nightVolumePercent) ?: currentSpeechVolumePercent()
        } else {
            if (day) settings.dayBrightnessPercent else settings.nightBrightnessPercent
        }
        val target = when (action) {
            AssistantVoiceCommandParser.Action.VOLUME_UP,
            AssistantVoiceCommandParser.Action.BRIGHTNESS_UP -> nextHigherMultipleOfFive(current)
            AssistantVoiceCommandParser.Action.VOLUME_DOWN,
            AssistantVoiceCommandParser.Action.BRIGHTNESS_DOWN -> nextLowerMultipleOfFive(current)
            else -> explicit?.coerceIn(0, 100) ?: return null
        }
        val mediaTarget = if (kind == Kind.VOLUME) {
            val mediaCurrent = (if (day) settings.dayMediaVolumePercent else settings.nightMediaVolumePercent)
                ?: currentMediaVolumePercent()
            when (action) {
                AssistantVoiceCommandParser.Action.VOLUME_UP -> nextHigherMultipleOfFive(mediaCurrent)
                AssistantVoiceCommandParser.Action.VOLUME_DOWN -> nextLowerMultipleOfFive(mediaCurrent)
                else -> target // An explicit percentage aligns both streams.
            }
        } else null
        return Change(kind, target, day, mediaTarget)
    }

    fun canSetBrightness(): Boolean = Settings.System.canWrite(context)

    fun apply(change: Change): Boolean {
        val settings = AssistantClockSettingsStore.load(context)
        val success = if (change.kind == Kind.VOLUME) {
            applyAudioVolume(change.percent, change.mediaPercent ?: change.percent)
        } else {
            applyScreenBrightness(change.percent)
        }
        if (!success) return false
        val revised = when (change.kind) {
            Kind.VOLUME -> if (change.isDay) settings.copy(
                dayVolumePercent = change.percent, dayMediaVolumePercent = change.mediaPercent
            ) else settings.copy(
                nightVolumePercent = change.percent, nightMediaVolumePercent = change.mediaPercent
            )
            Kind.BRIGHTNESS -> if (change.isDay) settings.copy(dayBrightnessPercent = change.percent)
                else settings.copy(nightBrightnessPercent = change.percent)
        }
        val saved = AssistantClockSettingsStore.save(context, revised)
        MonitorLog.add(context, "DEVICE_LEVEL_SAVED kind=${change.kind} " +
            "period=${if (change.isDay) "day" else "night"} requested=${change.percent} saved=$saved")
        return saved
    }

    private fun applyAudioVolume(percent: Int, mediaPercent: Int): Boolean = try {
        val manager = audio
        // Voice ChatGPT implementations may use different Android stream types.
        // Change both music and voice-call, without changing speaker routing.
        val streamTypes = intArrayOf(AudioManager.STREAM_MUSIC, AudioManager.STREAM_VOICE_CALL)
        var allApplied = true
        for (stream in streamTypes) {
            val desiredPercent = if (stream == AudioManager.STREAM_MUSIC) mediaPercent else percent
            val max = manager.getStreamMaxVolume(stream)
            val min = manager.getStreamMinVolume(stream) // API 28: Galaxy S8 Android 9
            val targetIndex = (desiredPercent * max / 100f).roundToInt().coerceIn(min, max)
            try {
                manager.setStreamVolume(stream, targetIndex, 0)
                val actual = manager.getStreamVolume(stream)
                val matches = actual == targetIndex
                allApplied = allApplied && matches
                MonitorLog.add(context, "DEVICE_VOLUME_APPLIED stream=$stream requested=$desiredPercent " +
                    "index=$actual/$max targetIndex=$targetIndex minIndex=$min matches=$matches")
            } catch (e: Exception) {
                allApplied = false
                MonitorLog.add(context, "DEVICE_VOLUME_FAILED stream=$stream " +
                    "error=${e.javaClass.simpleName} message=${e.message}")
            }
        }
        allApplied
    } catch (e: Exception) {
        MonitorLog.add(context, "DEVICE_VOLUME_FAILED ${e.javaClass.simpleName}: ${e.message}")
        false
    }

    private fun applyScreenBrightness(percent: Int): Boolean {
        if (!canSetBrightness()) {
            MonitorLog.add(context, "DEVICE_BRIGHTNESS_NO_WRITE_SETTINGS requested=$percent")
            return false
        }
        return try {
            val resolver = context.contentResolver
            val originalMode = Settings.System.getInt(resolver,
                Settings.System.SCREEN_BRIGHTNESS_MODE, Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL)
            val target = (percent * 255 / 100f).roundToInt().coerceIn(1, 255)
            val manual = Settings.System.putInt(resolver,
                Settings.System.SCREEN_BRIGHTNESS_MODE, Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL)
            val applied = manual && Settings.System.putInt(resolver,
                Settings.System.SCREEN_BRIGHTNESS, target)
            if (!applied) Settings.System.putInt(resolver,
                Settings.System.SCREEN_BRIGHTNESS_MODE, originalMode)
            val observed = Settings.System.getInt(resolver, Settings.System.SCREEN_BRIGHTNESS, -1)
            MonitorLog.add(context, "DEVICE_BRIGHTNESS_APPLIED requested=$percent " +
                "rawTarget=$target rawObserved=$observed originalMode=$originalMode applied=$applied")
            applied && observed == target
        } catch (e: Exception) {
            MonitorLog.add(context, "DEVICE_BRIGHTNESS_FAILED ${e.javaClass.simpleName}: ${e.message}")
            false
        }
    }

    /** Trigger on service startup and whenever day/night period changes.
     * No volume profile means: preserve current hardware setting, not guess a default.
     */
    fun applySavedProfile(day: Boolean) {
        val settings = AssistantClockSettingsStore.load(context)
        val volume = if (day) settings.dayVolumePercent else settings.nightVolumePercent
        if (volume != null) {
            val mediaVolume = (if (day) settings.dayMediaVolumePercent else settings.nightMediaVolumePercent)
                ?: volume
            applyAudioVolume(volume, mediaVolume)
        }
        val brightness = if (day) settings.dayBrightnessPercent else settings.nightBrightnessPercent
        if (canSetBrightness()) applyScreenBrightness(brightness)
        else MonitorLog.add(context, "DEVICE_BRIGHTNESS_PROFILE_SKIPPED_NO_PERMISSION")
        MonitorLog.add(context, "DEVICE_PROFILE_APPLIED period=${if (day) "day" else "night"} " +
            "volume=${volume ?: "unconfigured"} brightness=$brightness")
    }

    companion object {
        /** 68 -> 70; 70 -> 75; 99 -> 100; 100 -> 100. */
        fun nextHigherMultipleOfFive(current: Int): Int =
            (((current.coerceIn(0, 100) / 5) + 1) * 5).coerceAtMost(100)
        /** 68 -> 65; 70 -> 65; 0 -> 0. */
        fun nextLowerMultipleOfFive(current: Int): Int =
            (((current.coerceIn(0, 100) - 1).coerceAtLeast(0) / 5) * 5).coerceAtLeast(0)
    }
}

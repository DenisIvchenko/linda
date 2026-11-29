package com.skycatslab.angelika

import android.content.Context
import android.provider.Settings

/** Diagnostic probe only: temporarily halve system brightness, and restore on clock resume. */
object BrightnessProbeDimmer {
    private const val PREF = "angelika_probe_brightness"
    private const val KEY_ACTIVE = "active"
    private const val KEY_LEVEL = "original_level"
    private const val KEY_MODE = "original_mode"

    fun canDim(context: Context): Boolean = Settings.System.canWrite(context)

    @Synchronized
    fun dim(context: Context, reason: String) {
        if (!canDim(context)) {
            MonitorLog.add(context, "BRIGHTNESS_DIM_SKIPPED_NO_PERMISSION reason=$reason")
            return
        }
        val preferences = context.getSharedPreferences(PREF, Context.MODE_PRIVATE)
        if (preferences.getBoolean(KEY_ACTIVE, false)) {
            MonitorLog.add(context, "BRIGHTNESS_ALREADY_DIMMED reason=$reason")
            return
        }
        try {
            val resolver = context.contentResolver
            val originalLevel = Settings.System.getInt(resolver, Settings.System.SCREEN_BRIGHTNESS)
            val originalMode = Settings.System.getInt(resolver, Settings.System.SCREEN_BRIGHTNESS_MODE)
            // Persist FIRST so a restarted application can restore the previous value.
            if (!preferences.edit().putInt(KEY_LEVEL, originalLevel).putInt(KEY_MODE, originalMode)
                    .putBoolean(KEY_ACTIVE, true).commit()) {
                MonitorLog.add(context, "BRIGHTNESS_SAVE_FAILED reason=$reason")
                return
            }
            val halfLevel = (originalLevel / 2).coerceIn(1, 255)
            val manualSet = Settings.System.putInt(resolver, Settings.System.SCREEN_BRIGHTNESS_MODE,
                Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL)
            val levelSet = Settings.System.putInt(resolver, Settings.System.SCREEN_BRIGHTNESS, halfLevel)
            MonitorLog.add(context, "BRIGHTNESS_DIM_APPLIED old=$originalLevel new=$halfLevel " +
                "oldMode=$originalMode modeSet=$manualSet levelSet=$levelSet reason=$reason")
            if (!manualSet || !levelSet) restore(context, "DIM_WRITE_FAILED")
        } catch (e: Exception) {
            MonitorLog.add(context, "BRIGHTNESS_DIM_FAILED ${e.javaClass.simpleName}: ${e.message}")
            restore(context, "DIM_EXCEPTION")
        }
    }

    @Synchronized
    fun restore(context: Context, reason: String) {
        val preferences = context.getSharedPreferences(PREF, Context.MODE_PRIVATE)
        if (!preferences.getBoolean(KEY_ACTIVE, false)) return
        if (!canDim(context)) {
            MonitorLog.add(context, "BRIGHTNESS_RESTORE_NO_PERMISSION reason=$reason")
            return
        }
        try {
            val originalLevel = preferences.getInt(KEY_LEVEL, 128)
            val originalMode = preferences.getInt(KEY_MODE, Settings.System.SCREEN_BRIGHTNESS_MODE_MANUAL)
            val resolver = context.contentResolver
            val levelRestored = Settings.System.putInt(resolver, Settings.System.SCREEN_BRIGHTNESS,
                originalLevel)
            val modeRestored = Settings.System.putInt(resolver, Settings.System.SCREEN_BRIGHTNESS_MODE,
                originalMode)
            MonitorLog.add(context, "BRIGHTNESS_RESTORE result=${levelRestored && modeRestored} " +
                "level=$originalLevel mode=$originalMode reason=$reason")
            if (levelRestored && modeRestored) preferences.edit().clear().commit()
        } catch (e: Exception) {
            MonitorLog.add(context, "BRIGHTNESS_RESTORE_FAILED ${e.javaClass.simpleName}: ${e.message}")
        }
    }
}

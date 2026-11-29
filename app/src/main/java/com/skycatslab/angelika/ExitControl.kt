package com.skycatslab.angelika

import android.content.Context

/** Prevent the still-authorized Accessibility service from restarting automation after Exit. */
internal object ExitControl {
    private const val PREFS = "angelika_chatgpt_exit"
    private const val KEY_STOPPED = "user_stopped"

    fun isStopped(context: Context): Boolean =
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getBoolean(KEY_STOPPED, false)

    fun setStopped(context: Context, stopped: Boolean) {
        context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putBoolean(KEY_STOPPED, stopped).commit()
    }
}

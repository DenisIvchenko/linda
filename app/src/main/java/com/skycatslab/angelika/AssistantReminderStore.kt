package com.skycatslab.angelika

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/** Persistent reminders; deadlines and acknowledgment visibility use wall-clock millis. */
internal object AssistantReminderStore {
    data class Reminder(val id: Long, val deadlineMs: Long, val text: String,
                        val firedMs: Long = 0L, val announced: Boolean = false)
    private const val PREFS = "cassandra_reminders"
    private const val KEY = "items"
    const val VISIBLE_MS = 30 * 60 * 1000L

    fun load(context: Context): MutableList<Reminder> {
        val raw = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY, "[]") ?: "[]"
        return runCatching {
            val array = JSONArray(raw)
            MutableList(array.length()) { index ->
                val item = array.getJSONObject(index)
                Reminder(item.getLong("id"), item.getLong("deadline"),
                    item.getString("text"), item.optLong("fired", 0L),
                    item.optBoolean("announced", false))
            }
        }.getOrElse { mutableListOf() }
    }

    fun save(context: Context, items: List<Reminder>): Boolean {
        val array = JSONArray()
        items.forEach { item -> array.put(JSONObject()
            .put("id", item.id).put("deadline", item.deadlineMs)
            .put("text", item.text).put("fired", item.firedMs)
            .put("announced", item.announced)) }
        return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString(KEY, array.toString()).commit()
    }
}

package com.skycatslab.angelika

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/** Follow-ups have their own persistence: visible reminder cards expire after 30 minutes. */
internal object ReminderPresenceStore {
    const val WAITING_FOR_FIRST_PLAYBACK = 0
    const val WAITING_FOR_ACK = 1
    const val WAITING_FOR_PRESENCE = 2

    data class Pending(val id: Long, val text: String, val state: Int,
                       val lastSpokenAtMs: Long = 0L)

    private const val PREFS = "cassandra_reminder_presence"
    private const val KEY = "pending_followups_v1"

    fun load(context: Context): MutableList<Pending> {
        val json = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .getString(KEY, "[]") ?: "[]"
        return runCatching {
            val array = JSONArray(json)
            MutableList(array.length()) { i ->
                val obj = array.getJSONObject(i)
                Pending(obj.getLong("id"), obj.getString("text"),
                    obj.getInt("state"), obj.optLong("lastSpokenAtMs", 0L))
            }
        }.getOrElse { mutableListOf() }
    }

    fun save(context: Context, pending: List<Pending>): Boolean {
        val array = JSONArray()
        pending.forEach {
            array.put(JSONObject().put("id", it.id).put("text", it.text)
                .put("state", it.state).put("lastSpokenAtMs", it.lastSpokenAtMs))
        }
        return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            .edit().putString(KEY, array.toString()).commit()
    }
}

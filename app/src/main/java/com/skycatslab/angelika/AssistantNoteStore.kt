package com.skycatslab.angelika

import android.content.Context
import android.util.AtomicFile
import org.json.JSONArray
import org.json.JSONObject
import java.io.File

/** Private on-disk JSON; not affected by an APK update with unchanged applicationId. */
internal object AssistantNoteStore {
    data class Note(val id: Long, val createdMs: Long, val text: String)
    private fun file(ctx: Context) = AtomicFile(File(ctx.filesDir, "cassandra_notes_v1.json"))

    fun load(ctx: Context): List<Note> = runCatching {
        val json = JSONObject(file(ctx).openRead().bufferedReader(Charsets.UTF_8).use { it.readText() })
        if (json.getInt("version") != 1) return@runCatching emptyList()
        val data = json.getJSONArray("notes")
        List(data.length()) { i ->
            val item = data.getJSONObject(i)
            Note(item.getLong("id"), item.getLong("createdMs"), item.getString("text"))
        }
    }.getOrElse { emptyList() }

    fun save(ctx: Context, notes: List<Note>): Boolean = runCatching {
        val json = JSONObject().put("version", 1).put("notes", JSONArray().also { arr ->
            notes.forEach { item -> arr.put(JSONObject().put("id", item.id)
                .put("createdMs", item.createdMs).put("text", item.text)) }
        })
        val atomic = file(ctx)
        val stream = atomic.startWrite()
        try {
            stream.write(json.toString().toByteArray(Charsets.UTF_8))
            atomic.finishWrite(stream)
        } catch (error: Exception) {
            atomic.failWrite(stream)
            throw error
        }
        true
    }.getOrDefault(false)
}

package com.skycatslab.angelika

import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import org.json.JSONArray
import org.json.JSONObject
import java.io.IOException
import java.util.LinkedHashMap
import java.util.concurrent.TimeUnit

/**
 * Direct Android -> OpenAI Responses API call. No proxy, Google scraping, or backend.
 * The existing local DeveloperApiKey.kt is supplied by the user's project and
 * must NEVER be added to generated ZIP archives.
 */
internal class WebSearchClient(private val apiKey: String) {
    data class Source(val title: String, val url: String)
    data class Result(val answer: String, val sources: List<Source>) {
        fun toolOutput(): String {
            val urls = JSONArray()
            for (s in sources) {
                urls.put(JSONObject().put("title", s.title).put("url", s.url))
            }
            return JSONObject().put("answer", answer).put("sources", urls).toString()
        }
    }

    private val http = OkHttpClient.Builder()
        .connectTimeout(15, TimeUnit.SECONDS)
        .readTimeout(65, TimeUnit.SECONDS)
        .callTimeout(80, TimeUnit.SECONDS)
        .build()

    @Throws(IOException::class)
    fun search(query: String): Result {
        val normalized = query.trim().take(600)
        require(normalized.isNotBlank()) { "Не указан поисковый запрос" }
        val input = "Найди в интернете и ответь по-русски. Запрос: $normalized. " +
            "Не придумывай данные, цены, даты или адреса. Если сведения не удалось " +
            "проверить, так и скажи. Для актуальных цен называй валюту, регион и " +
            "источник. Ответ для голосового ассистента: не более 120 слов."
        val body = JSONObject()
            .put("model", "gpt-5.4-mini")
            .put("reasoning", JSONObject().put("effort", "low"))
            .put("input", input)
            .put("tools", JSONArray().put(JSONObject()
                .put("type", "web_search")
                .put("search_context_size", "medium")))
            .put("tool_choice", "required")
            .put("max_output_tokens", 1400)
            .put("include", JSONArray().put("web_search_call.action.sources"))

        val request = Request.Builder()
            .url("https://api.openai.com/v1/responses")
            .header("Authorization", "Bearer $apiKey")
            .header("Content-Type", "application/json")
            .post(body.toString().toRequestBody("application/json; charset=utf-8".toMediaType()))
            .build()

        http.newCall(request).execute().use { response ->
            val text = response.body?.string().orEmpty()
            if (!response.isSuccessful) {
                val safeMessage = runCatching {
                    JSONObject(text).optJSONObject("error")?.optString("message")
                }.getOrNull().orEmpty().take(170)
                throw IOException("Responses API HTTP ${response.code}" +
                    if (safeMessage.isBlank()) "" else ": $safeMessage")
            }
            val root = JSONObject(text)
            val error = root.optJSONObject("error")
            if (error != null) throw IOException(error.optString("message", "Ошибка поиска"))
            val sources = LinkedHashMap<String, Source>()
            val resultText = StringBuilder()
            val outputs = root.optJSONArray("output") ?: JSONArray()
            for (i in 0 until outputs.length()) {
                val item = outputs.optJSONObject(i) ?: continue
                if (item.optString("type") == "message") {
                    val content = item.optJSONArray("content") ?: JSONArray()
                    for (j in 0 until content.length()) {
                        val part = content.optJSONObject(j) ?: continue
                        if (part.optString("type") == "output_text") {
                            val segment = part.optString("text")
                            if (segment.isNotBlank()) resultText.append(segment).append('\n')
                            val annotations = part.optJSONArray("annotations") ?: JSONArray()
                            for (k in 0 until annotations.length()) {
                                val annotation = annotations.optJSONObject(k) ?: continue
                                if (annotation.optString("type") != "url_citation") continue
                                val citation = annotation.optJSONObject("url_citation") ?: annotation
                                addSource(sources, citation.optString("title"), citation.optString("url"))
                            }
                        }
                    }
                } else if (item.optString("type") == "web_search_call") {
                    val action = item.optJSONObject("action")
                    val urls = action?.optJSONArray("sources") ?: JSONArray()
                    for (j in 0 until urls.length()) {
                        val source = urls.optJSONObject(j) ?: continue
                        addSource(sources, source.optString("title"), source.optString("url"))
                    }
                }
            }
            val answer = resultText.toString()
                .replace(Regex("\\uE200cite\\uE202.*?\\uE201"), "")
                .replace(Regex("[\\uE000-\\uF8FF]"), "") // citation glyphs
                .trim()
            if (answer.isBlank()) throw IOException(
                "Поиск завершился без текстового ответа (${root.optString("status")})"
            )
            return Result(answer.take(3200), sources.values.take(8))
        }
    }

    private fun addSource(out: MutableMap<String, Source>, title: String, url: String) {
        if (!url.startsWith("https://") && !url.startsWith("http://")) return
        if (url.length > 1200 || out.size >= 8) return
        out.putIfAbsent(url, Source(title.ifBlank { url }.take(100), url))
    }
}

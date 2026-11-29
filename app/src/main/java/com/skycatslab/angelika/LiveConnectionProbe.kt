package com.skycatslab.angelika

import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import android.util.Log
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import okhttp3.WebSocket
import okhttp3.WebSocketListener
import org.json.JSONObject
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean

/**
 * One-shot GPT-Live connection diagnostics. Trigger manually with "Тест Live".
 * No audio is sent; this DOES create a potentially billable Live session.
 * All diagnostic output is in Android Logcat under the single tag below.
 * Intentionally never logs the API key, the Authorization header, or a Request.
 */
internal class LiveConnectionProbe(
    private val apiKey: String,
    private val onStatus: (message: String, finished: Boolean) -> Unit
) {
    companion object {
        const val LOG_TAG = "AngelikaLiveProbe"
        private const val URL = "wss://api.openai.com/v1/live/sessions"
        private const val TIMEOUT_MS = 20_000L

        private val httpClient = OkHttpClient.Builder()
            .connectTimeout(10, TimeUnit.SECONDS)
            .readTimeout(0, TimeUnit.MILLISECONDS)
            .build()
    }

    private val handler = Handler(Looper.getMainLooper())
    private val finished = AtomicBoolean(false)
    private val closeRequested = AtomicBoolean(false)
    private val sessionClosedReceived = AtomicBoolean(false)
    private val startedAt = SystemClock.elapsedRealtime()
    private val probeId = startedAt.toString()

    @Volatile private var socket: WebSocket? = null

    private fun elapsed(): Long = SystemClock.elapsedRealtime() - startedAt

    private fun info(message: String) {
        Log.i(LOG_TAG, "[$probeId +${elapsed()}ms] $message")
    }

    private fun warning(message: String) {
        Log.w(LOG_TAG, "[$probeId +${elapsed()}ms] $message")
    }

    private fun error(message: String, throwable: Throwable? = null) {
        if (throwable == null) Log.e(LOG_TAG, "[$probeId +${elapsed()}ms] $message")
        else Log.e(LOG_TAG, "[$probeId +${elapsed()}ms] $message", throwable)
    }

    // Log a short server event payload for diagnosis, but never echo the credential.
    // This probe does not transmit audio or user prompts.
    private fun serverPayload(text: String): String {
        val masked = text
            .replace(Regex("(?i)Bearer\\s+[^\\s\\\"]+"), "Bearer [REDACTED]")
            .replace(Regex("sk-[A-Za-z0-9_-]+"), "[REDACTED-KEY]")
        return if (masked.length > 4_000) masked.take(4_000) + "... [truncated: ${masked.length} chars]"
        else masked
    }

    private val timeout = Runnable {
        if (finished.compareAndSet(false, true)) {
            warning("TIMEOUT after ${TIMEOUT_MS}ms; received session.closed=false; final usage unconfirmed")
            socket?.cancel()
            status("GPT-Live: тайм-аут; см. Logcat $LOG_TAG", true)
        }
    }

    fun start() {
        info("PROBE BEGIN; device=Android; model=gpt-live-1; transport=WebSocket; audio=OFF; delegation=OFF")
        if (apiKey.isBlank()) {
            finishWithError("API key empty; no connection attempted")
            return
        }
        // Do not print key length, prefix, hash, or header values.
        info("AUTH present; key content deliberately not logged")
        info("CONNECT url=$URL; connectTimeout=10s; probeTimeout=${TIMEOUT_MS / 1000}s")
        status("GPT-Live: подключение (подробности в Logcat)", false)
        handler.postDelayed(timeout, TIMEOUT_MS)

        val request = Request.Builder()
            .url(URL)
            .header("Authorization", "Bearer $apiKey")
            .build()

        try {
            socket = httpClient.newWebSocket(request, object : WebSocketListener() {
                override fun onOpen(webSocket: WebSocket, response: Response) {
                    info("WEBSOCKET OPEN; HTTP=${response.code}; requestId=${response.header("x-request-id") ?: "not provided"}")
                    if (finished.get()) {
                        warning("WebSocket opened after timeout/cancel; cancelling")
                        webSocket.cancel()
                        return
                    }
                    val start = JSONObject()
                        .put("type", "session.start")
                        .put("session", JSONObject().put("model", "gpt-live-1"))
                        .toString()
                    info("SEND session.start; model=gpt-live-1; no audio, no delegation")
                    if (!webSocket.send(start)) {
                        finishWithError("WebSocket.send(session.start) returned false")
                        webSocket.cancel()
                    }
                }

                override fun onMessage(webSocket: WebSocket, text: String) {
                    if (finished.get()) {
                        warning("Late server event ignored after probe finished")
                        return
                    }
                    val event = try {
                        JSONObject(text)
                    } catch (t: Exception) {
                        error("RECV invalid JSON, ${text.length} chars: ${serverPayload(text)}", t)
                        return
                    }
                    val type = event.optString("type", "<missing>")
                    info("RECV event=$type; event_id=${event.optString("event_id", "<none>")}")
                    Log.d(LOG_TAG, "[$probeId +${elapsed()}ms] SERVER JSON: ${serverPayload(text)}")

                    when (type) {
                        "session.started" -> {
                            val session = event.optJSONObject("session")
                            info("SESSION STARTED; id=${session?.optString("id") ?: "<missing>"}; model=${session?.optString("model") ?: "<missing>"}")
                            status("GPT-Live: session.started; закрываю...", false)
                            if (closeRequested.compareAndSet(false, true)) {
                                info("SEND session.close (immediately, to minimize billed seconds)")
                                if (!webSocket.send("{\"type\":\"session.close\"}")) {
                                    finishWithError("WebSocket.send(session.close) returned false")
                                    webSocket.cancel()
                                }
                            }
                        }
                        "session.usage.updated" -> {
                            info("USAGE UPDATE (cumulative): ${event.optJSONObject("usage")?.toString() ?: "<no usage object>"}")
                        }
                        "session.closed" -> {
                            // A terminal Live event is authoritative even if the peer does
                            // not complete the WebSocket close handshake cleanly.
                            sessionClosedReceived.set(true)
                            val reason = event.optString("reason", "<missing>")
                            val usage = event.optJSONObject("usage")
                            val seconds = usage?.optDouble("seconds", Double.NaN)
                            val secondsText = if (seconds != null && !seconds.isNaN()) seconds.toString() else "not provided"
                            info("SESSION CLOSED; reason=$reason; billedSeconds=$secondsText; usage=${usage?.toString() ?: "<missing>"}")
                            if (!closeRequested.get()) warning("session.closed occurred without our close request")
                            if (reason != "close_requested") warning("Unexpected closure reason: $reason")
                            if (finished.compareAndSet(false, true)) {
                                handler.removeCallbacks(timeout)
                                info("PROBE SUCCESS: final session.closed received; transport closing")
                                status("GPT-Live: session.closed ($reason); usage=$secondsText c", true)
                            }
                            webSocket.close(1000, "probe complete")
                        }
                        "error" -> {
                            val details = event.optJSONObject("error")
                            val code = details?.optString("code") ?: "<no code>"
                            val message = details?.optString("message") ?: "<no message>"
                            finishWithError("API ERROR; code=$code; message=$message; payload=${serverPayload(text)}")
                            webSocket.cancel()
                        }
                        else -> info("OTHER EVENT $type (full payload in DEBUG record above)")
                    }
                }

                override fun onClosing(webSocket: WebSocket, code: Int, reason: String) {
                    info("WEBSOCKET CLOSING; code=$code; reason=$reason")
                    webSocket.close(code, "ack")
                }

                override fun onClosed(webSocket: WebSocket, code: Int, reason: String) {
                    info("WEBSOCKET CLOSED; code=$code; reason=$reason")
                    if (!finished.get()) finishWithError("Socket closed before session.closed; final usage unconfirmed")
                }

                override fun onFailure(webSocket: WebSocket, t: Throwable, response: Response?) {
                    if (sessionClosedReceived.get()) {
                        // A server-side stream EOF after session.closed is transport cleanup,
                        // not a failed Live session. Do not log it as an application error.
                        info("WEBSOCKET TRANSPORT ENDED after confirmed session.closed; " +
                            "exception=${t.javaClass.simpleName}; session result remains SUCCESS")
                        return
                    }
                    val http = response?.code?.toString() ?: "no HTTP response"
                    val requestId = response?.header("x-request-id") ?: "not provided"
                    val responseText = try { response?.body?.string()?.take(2_000) } catch (_: Exception) { null }
                    error("WEBSOCKET FAILURE; http=$http; requestId=$requestId; body=${responseText?.let(::serverPayload) ?: "<none>"}", t)
                    finishWithError("WebSocket failure; http=$http; ${t.javaClass.simpleName}: ${t.message.orEmpty()}")
                }
            })
        } catch (t: Exception) {
            error("CONNECT THREW EXCEPTION", t)
            finishWithError("Connect exception: ${t.javaClass.simpleName}: ${t.message.orEmpty()}")
        }
    }

    fun cancel() {
        if (finished.compareAndSet(false, true)) {
            warning("PROBE CANCELLED by activity; final usage unconfirmed unless session.closed appeared")
        }
        handler.removeCallbacks(timeout)
        socket?.cancel()
    }

    private fun status(message: String, isDone: Boolean) {
        handler.post { onStatus(message, isDone) }
    }

    private fun finishWithError(message: String) {
        if (finished.compareAndSet(false, true)) {
            handler.removeCallbacks(timeout)
            error("PROBE FAILED: $message")
            status("GPT-Live: ошибка; см. Logcat $LOG_TAG", true)
        }
    }
}

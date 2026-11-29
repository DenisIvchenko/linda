package com.skycatslab.angelika

import android.Manifest
import android.content.pm.PackageManager
import android.graphics.Color
import android.os.Bundle
import android.content.Intent
import java.util.concurrent.atomic.AtomicBoolean
import android.util.Log
import android.view.Gravity
import android.view.ViewGroup
import android.widget.Button
import android.widget.CheckBox
import android.widget.LinearLayout
import android.widget.TextView
import androidx.activity.ComponentActivity
import androidx.core.content.ContextCompat

/** Manual test screen. Open from clock; old Vosk service must be paused first. */
class LiveVoiceTestActivity : ComponentActivity() {
    companion object {
        const val EXTRA_AUTO_START = "com.skycatslab.angelika.LIVE_AUTO_START"
    }
    private val wakeRestored = AtomicBoolean(false)
    private var client: LiveVoiceClient? = null
    private lateinit var status: TextView
    private lateinit var start: Button
    private lateinit var stop: Button
    private lateinit var enableAstra: CheckBox

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        Log.i(LiveVoiceClient.TAG, "LOGCAT READY v0.1.4; screen=LiveVoiceTestActivity; package=$packageName; pid=${android.os.Process.myPid()}")
        window.addFlags(android.view.WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        val density = resources.displayMetrics.density
        fun dp(x: Int) = (x * density + .5f).toInt()
        val root = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER
            setPadding(dp(32), dp(22), dp(32), dp(22))
            setBackgroundColor(Color.rgb(12, 19, 30))
        }
        fun addText(text: String, size: Float, color: Int): TextView = TextView(this).apply {
            this.text = text
            textSize = size
            setTextColor(color)
            gravity = Gravity.CENTER
            setPadding(0, dp(8), 0, dp(8))
            root.addView(this, LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT))
        }
        addText("Angelika Live · аудиотест", 26f, Color.WHITE)
        addText("Samsung Galaxy S8 · WebSocket · непрерывный разговор\nПодробная диагностика — Logcat: AngelikaLiveVoice", 14f, Color.LTGRAY)
        enableAstra = CheckBox(this).apply {
            text = "Astra + web_search (автоделегирование)"
            setTextColor(Color.WHITE)
            isChecked = true
            root.addView(this)
        }
        status = addText("Готова к тесту. Максимум 90 секунд на один разговор.", 16f, Color.CYAN)
        start = Button(this).apply { text = "Начать разговор"; root.addView(this) }
        stop = Button(this).apply { text = "Завершить и получить usage"; isEnabled = false; root.addView(this) }
        val back = Button(this).apply { text = "К часам"; root.addView(this) }
        setContentView(root)

        start.setOnClickListener {
            Log.i(LiveVoiceClient.TAG, "UI START clicked; astra=${enableAstra.isChecked}; micPermission=${ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED}")
            if (ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO)
                != PackageManager.PERMISSION_GRANTED) {
                Log.w(LiveVoiceClient.TAG, "UI START blocked: RECORD_AUDIO permission denied")
                status.text = "Не выдано разрешение RECORD_AUDIO"
                if (intent.getBooleanExtra(EXTRA_AUTO_START, false)) {
                    restoreWakeOnce()
                    finish()
                }
                return@setOnClickListener
            }
            if (!DeveloperApiKey.configured()) {
                Log.w(LiveVoiceClient.TAG, "UI START blocked: API key not configured (key content not logged)")
                status.text = "В DeveloperApiKey.kt нет API-ключа"
                if (intent.getBooleanExtra(EXTRA_AUTO_START, false)) {
                    restoreWakeOnce()
                    finish()
                }
                return@setOnClickListener
            }
            if (client != null) return@setOnClickListener
            start.isEnabled = false
            enableAstra.isEnabled = false
            stop.isEnabled = true
            val current = LiveVoiceClient(
                applicationContext,
                DeveloperApiKey.VALUE.trim(),
                enableAstra.isChecked,
                onStatus = { text ->
                    Log.i(LiveVoiceClient.TAG, "UI STATUS: $text")
                    status.text = text
                    if (text.startsWith("Live закрыт") || text.startsWith("Ошибка Live") || text.contains("статистика неизвестна")) {
                        stop.isEnabled = false
                    }
                },
                onAudioReleased = {
                    Log.i(LiveVoiceClient.TAG, "UI LIVE audio released -> rearm Vosk and return to clock")
                    restoreWakeOnce()
                    if (!isFinishing) finish()
                }
            )
            client = current
            current.start()
        }
        stop.setOnClickListener {
            Log.i(LiveVoiceClient.TAG, "UI STOP clicked")
            client?.stop()
            stop.isEnabled = false
        }
        back.setOnClickListener {
            Log.i(LiveVoiceClient.TAG, "UI BACK to clock clicked")
            client?.stop()
            if (client == null) restoreWakeOnce()
            finish()
        }
        if (intent.getBooleanExtra(EXTRA_AUTO_START, false) && savedInstanceState == null) {
            Log.i(LiveVoiceClient.TAG, "UI AUTO START requested by Vosk")
            start.post {
                if (!isFinishing && !isDestroyed) start.performClick()
            }
        }
    }

    /** Restart the paused foreground recognizer only once per Live screen. */
    private fun restoreWakeOnce() {
        if (!wakeRestored.compareAndSet(false, true)) return
        Log.i(LiveVoiceClient.TAG, "VOSK REARM after Live microphone release")
        val action = Intent(this, CassandraListeningService::class.java)
            .setAction(CassandraListeningService.ACTION_START)
        try {
            ContextCompat.startForegroundService(this, action)
        } catch (error: Exception) {
            Log.e(LiveVoiceClient.TAG, "VOSK REARM failed", error)
        }
    }

    override fun onStop() {
        Log.i(LiveVoiceClient.TAG, "UI onStop; requesting session stop if active")
        // No background paid session during this first experimental phase.
        client?.stop()
        if (client == null) restoreWakeOnce()
        super.onStop()
    }

    override fun onDestroy() {
        Log.i(LiveVoiceClient.TAG, "UI onDestroy; cleaning up Live client")
        client?.destroy()
        super.onDestroy()
    }
}

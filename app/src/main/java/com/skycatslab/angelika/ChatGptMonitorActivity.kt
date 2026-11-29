package com.skycatslab.angelika

import android.app.Activity
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.os.Bundle
import android.provider.Settings
import android.graphics.Color
import android.view.ViewGroup
import android.widget.Button
import android.widget.LinearLayout
import android.widget.ScrollView
import android.widget.TextView

/** Simple Android-native diagnostics screen; usable on Galaxy S8 / Android 9. */
class ChatGptMonitorActivity : Activity() {
    private lateinit var logView: TextView
    private lateinit var statusView: TextView

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val outer = LinearLayout(this).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(18, 12, 18, 12)
            setBackgroundColor(Color.rgb(9, 16, 24))
        }
        fun button(label: String, action: () -> Unit) {
            outer.addView(Button(this).apply { text = label; setOnClickListener { action() } })
        }
        statusView = TextView(this).apply { setTextColor(Color.WHITE); textSize = 15f }
        outer.addView(statusView)
        button("Открыть настройки Accessibility") {
            startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
        }
        button("Включить / выключить сбор событий") {
            MonitorLog.setEnabled(this, !MonitorLog.enabled(this)); refresh()
        }
        val help = TextView(this).apply {
            setTextColor(Color.rgb(180, 220, 190))
            textSize = 13f
            text = "При открытии ChatGPT Vosk освобождает микрофон. " +
                "После выхода из ChatGPT ожидание ключевого слова возобновится. " +
                "Закрытие только голосового экрана пока не считается выходом из ChatGPT."
        }
        outer.addView(help)
        button("Открыть ChatGPT") {
            packageManager.getLaunchIntentForPackage(ChatGptUiMonitor.TARGET)?.let { startActivity(it) }
                ?: run { statusView.text = "ChatGPT не найден" }
        }
        button("Обновить журнал") { refresh() }
        button("Скопировать журнал") {
            val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
            clipboard.setPrimaryClip(ClipData.newPlainText("ChatGPT UI trace", MonitorLog.read(this)))
        }
        button("Поделиться журналом") {
            val intent = Intent(Intent.ACTION_SEND).apply {
                type = "text/plain"
                putExtra(Intent.EXTRA_SUBJECT, "Cassandra ChatGPT UI trace")
                putExtra(Intent.EXTRA_TEXT, MonitorLog.read(this@ChatGptMonitorActivity))
            }
            startActivity(Intent.createChooser(intent, "Отправить журнал"))
        }
        button("Очистить журнал") { MonitorLog.clear(this); refresh() }
        logView = TextView(this).apply {
            setTextColor(Color.rgb(191, 224, 238))
            textSize = 11f
            setTextIsSelectable(true)
        }
        val scroll = ScrollView(this).apply { addView(logView) }
        outer.addView(scroll, LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f))
        setContentView(outer)
        refresh()
    }

    override fun onResume() { super.onResume(); refresh() }

    private fun refresh() {
        statusView.text = "ChatGPT UI Monitor: " +
            if (MonitorLog.enabled(this)) "СБОР ВКЛЮЧЁН" else "СБОР ВЫКЛЮЧЕН"
        logView.text = MonitorLog.read(this)
    }
}

package com.skycatslab.angelika

import android.Manifest
import android.content.Intent
import android.net.Uri
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.widget.Toast
import android.content.pm.PackageManager
import android.os.Bundle
import android.os.SystemClock
import android.app.TimePickerDialog
import android.provider.Settings
import android.view.WindowManager
import androidx.activity.ComponentActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.setContent
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.background
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.layout.defaultMinSize
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.TextButton
import androidx.compose.material3.Text
import androidx.compose.material3.OutlinedTextField
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.ui.text.input.KeyboardType
import androidx.compose.runtime.Composable
import androidx.compose.ui.platform.LocalContext
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import kotlin.math.cos
import kotlin.math.sin
import kotlin.math.PI
import androidx.compose.ui.unit.sp
import androidx.core.content.ContextCompat
import com.skycatslab.angelika.ui.theme.AngelikaTheme
import kotlinx.coroutines.delay
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Clock in idle mode, scrolling transcript and events during a Realtime conversation. */
class MainActivity : ComponentActivity() {
    private var accessibilityEnabled by mutableStateOf(false)
    private var brightnessPermissionGranted by mutableStateOf(false)
    // Voice command is applied only after the user grants WRITE_SETTINGS and returns.
    private var pendingVoiceBrightnessChange: AssistantDeviceLevels.Change? = null
    private var clockResumed = false
    private var settingsOpenedAutomatically = false
    private var resumeListeningAfterAccessibility = false
    private var recoveryProbeAttempted = false

    companion object {
        // Only the Clock Activity can finish itself. Do not remove a whole task:
        // that could unintentionally close the ChatGPT Activity on some devices.
        private var clockRef: java.lang.ref.WeakReference<MainActivity>? = null
        @Volatile private var failedVoiceLaunchActiveUntil = 0L

        /** Open the same OS permission page as the Settings tile, from the visible
         * clock Activity. Starting an Activity directly from a background Service
         * is restricted on modern Android versions.
         */
        internal fun requestBrightnessPermissionForVoice(change: AssistantDeviceLevels.Change): Boolean {
            val clock = clockRef?.get() ?: return false
            if (!clock.clockResumed || clock.isFinishing || clock.isDestroyed) return false
            clock.runOnUiThread {
                if (!clock.clockResumed || clock.isFinishing || clock.isDestroyed) {
                    MonitorLog.add(clock, "BRIGHTNESS_VOICE_PERMISSION_UI_SKIPPED reason=clock_not_resumed")
                    return@runOnUiThread
                }
                if (Settings.System.canWrite(clock)) {
                    // Permission may have been granted after the Service checked it.
                    val applied = AssistantDeviceLevels(clock).apply(change)
                    MonitorLog.add(clock, "BRIGHTNESS_VOICE_PERMISSION_ALREADY_GRANTED applied=$applied")
                    CassandraState.status.value = if (applied) "Яркость: ${change.percent}%" else
                        "Не удалось изменить яркость"
                    return@runOnUiThread
                }
                clock.pendingVoiceBrightnessChange = change
                val launched = clock.requestBrightnessPermission()
                if (!launched) clock.pendingVoiceBrightnessChange = null
                MonitorLog.add(clock, "BRIGHTNESS_VOICE_PERMISSION_SETTINGS_REQUESTED " +
                    "launched=$launched target=${change.percent}")
            }
            return true
        }

        fun showActiveAfterFailedVoiceLaunch() {
            failedVoiceLaunchActiveUntil = SystemClock.elapsedRealtime() + 30_000L
        }

        fun finishClockForNativeChatGpt() {
            val clock = clockRef?.get() ?: return
            if (!clock.isFinishing && !clock.isDestroyed) {
                clock.finish()
                MonitorLog.add(clock, "VOICE_NATIVE_HANDOFF_CLOCK_FINISHED")
            }
        }
    }

    override fun onDestroy() {
        if (clockRef?.get() === this) clockRef = null
        super.onDestroy()
    }

    override fun onResume() {
        super.onResume()
        clockResumed = true
        brightnessPermissionGranted = BrightnessProbeDimmer.canDim(this)
        BrightnessProbeDimmer.restore(this, "CLOCK_RESUMED")
        val pendingBrightness = pendingVoiceBrightnessChange
        if (pendingBrightness != null) {
            pendingVoiceBrightnessChange = null // Never replay automatically a second time.
            if (brightnessPermissionGranted) {
                val applied = AssistantDeviceLevels(this).apply(pendingBrightness)
                CassandraState.status.value = if (applied) "Яркость: ${pendingBrightness.percent}%" else
                    "Не удалось изменить яркость"
                MonitorLog.add(this, "BRIGHTNESS_VOICE_PERMISSION_RETURN granted=true " +
                    "applied=$applied target=${pendingBrightness.percent}")
            } else {
                CassandraState.status.value = "Нужно разрешение на изменение яркости"
                MonitorLog.add(this, "BRIGHTNESS_VOICE_PERMISSION_RETURN granted=false " +
                    "target=${pendingBrightness.percent}")
            }
        }
        if (brightnessPermissionGranted && CassandraState.serviceActive.value) {
            sendServiceAction(CassandraListeningService.ACTION_SYNC_DEVICE_PROFILES)
        }
        accessibilityEnabled = AccessibilityGate.isEnabled(this)
        MonitorLog.add(this, "MAIN_ACTIVITY_RESUMED backgroundVoice=${ChatGptBridge.backgroundSessionActive(this)} " +
            "serviceActive=${CassandraState.serviceActive.value} accessibility=$accessibilityEnabled")
        // In the one-button Voice overlay flow, hide the overlay only once
        // these clock screens have resumed. Restart Vosk after the UI handoff.
        window.decorView.post { ChatGptUiMonitor.clockResumedAfterVoice(this) }
        if (!accessibilityEnabled) {
            resumeListeningAfterAccessibility = true
            if (CassandraState.serviceActive.value) {
                sendServiceAction(CassandraListeningService.ACTION_PAUSE)
            }
            CassandraState.status.value = "Accessibility выключена — включите службу"
        } else if (hasMicrophonePermission() && !CassandraState.serviceActive.value &&
            ChatGptBridge.recoveryRequired(this) && !recoveryProbeAttempted) {
            beginStaleVoiceRecovery("activity_resume")
        } else if (hasMicrophonePermission() && !CassandraState.serviceActive.value &&
            !ChatGptBridge.backgroundSessionActive(this)) {
            sendServiceAction(CassandraListeningService.ACTION_START)
        } else if (resumeListeningAfterAccessibility && hasMicrophonePermission() &&
            !ChatGptBridge.backgroundSessionActive(this) && !CassandraState.isTalking.value) {
            resumeListeningAfterAccessibility = false
            sendServiceAction(CassandraListeningService.ACTION_START)
        }
    }

    override fun onPause() {
        clockResumed = false
        super.onPause()
    }

    /**
     * An Accessibility grant made by ADB does not resume this Activity.
     * A stale ChatGPT background-session flag must be verified against the real
     * ChatGPT UI before local Vosk can safely take the microphone again.
     */
    private fun beginStaleVoiceRecovery(source: String) {
        if (recoveryProbeAttempted || !hasMicrophonePermission() ||
            CassandraState.serviceActive.value || !AccessibilityGate.isEnabled(this) ||
            !ChatGptBridge.recoveryRequired(this)) return

        recoveryProbeAttempted = true
        if (!ChatGptBridge.requestRecoveryProbe(this)) {
            MonitorLog.add(this, "STALE_VOICE_RECOVERY_PROBE_NOT_REQUESTED source=$source")
            CassandraState.status.value = "Проверьте прошлый разговор ChatGPT"
            return
        }
        MonitorLog.add(this, "STALE_VOICE_RECOVERY_PROBE_REQUESTED source=$source")
        val launch = packageManager.getLaunchIntentForPackage(ChatGptUiMonitor.TARGET)
        if (launch == null) {
            ChatGptBridge.clearProbe(this)
            CassandraState.status.value = "ChatGPT недоступен — проверьте разговор вручную"
            MonitorLog.add(this, "STALE_VOICE_RECOVERY_CHATGPT_NOT_FOUND")
            return
        }
        CassandraState.status.value = "Проверяю прошлый разговор ChatGPT…"
        BrightnessProbeDimmer.dim(this, "STARTUP_RECOVERY_PROBE")
        try {
            startActivity(launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        } catch (e: Exception) {
            ChatGptBridge.clearProbe(this)
            BrightnessProbeDimmer.restore(this, "STARTUP_PROBE_LAUNCH_FAILED")
            MonitorLog.add(this, "STALE_VOICE_RECOVERY_LAUNCH_FAILED ${e.javaClass.simpleName}")
            CassandraState.status.value = "Не удалось проверить ChatGPT"
        }
    }

    private fun requestBrightnessPermission(): Boolean {
        return try {
            startActivity(Intent(Settings.ACTION_MANAGE_WRITE_SETTINGS).apply {
                data = Uri.parse("package:$packageName")
            })
            true
        } catch (e: Exception) {
            MonitorLog.add(this, "BRIGHTNESS_PERMISSION_SETTINGS_FAILED ${e.javaClass.simpleName}")
            Toast.makeText(this, "Не удалось открыть настройки яркости", Toast.LENGTH_LONG).show()
            false
        }
    }

    private fun openAccessibilitySettings() {
        startActivity(Intent(Settings.ACTION_ACCESSIBILITY_SETTINGS))
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        clockRef = java.lang.ref.WeakReference(this)
        // A deliberate user launch re-enables the ChatGPT automation.
        ExitControl.setStopped(this, false)
        window.addFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON)
        @Suppress("DEPRECATION")
        window.setFlags(
            WindowManager.LayoutParams.FLAG_FULLSCREEN,
            WindowManager.LayoutParams.FLAG_FULLSCREEN
        )
        window.navigationBarColor = android.graphics.Color.BLACK

        accessibilityEnabled = AccessibilityGate.isEnabled(this)
        if (!accessibilityEnabled) {
            // Keep the clock accessible. Settings open only on the user's tap,
            // so Android cannot trap the user in repeated settings navigation.
            CassandraState.status.value = "Accessibility выключена — включите службу"
        }
        if (accessibilityEnabled && hasMicrophonePermission() && !CassandraState.serviceActive.value &&
            !ChatGptBridge.backgroundSessionActive(this)) {
            sendServiceAction(CassandraListeningService.ACTION_START)
        }

        setContent {
            var microphoneAllowed by remember { mutableStateOf(hasMicrophonePermission()) }
            var showSettings by remember { mutableStateOf(false) }
            var showAccessibilityExplanation by remember { mutableStateOf(!accessibilityEnabled) }
            var assistantSettings by remember { mutableStateOf(AssistantClockSettingsStore.load(this)) }
            LaunchedEffect(showSettings) {
                while (true) {
                    if (!showSettings) assistantSettings = AssistantClockSettingsStore.load(this@MainActivity)
                    delay(3_000L)
                }
            }
            // ADB can enable Accessibility while this Activity stays in the foreground.
            // onResume() is not called in that case, so refresh the Compose state here.
            LaunchedEffect(Unit) {
                while (true) {
                    delay(1_500L)
                    val micAllowedNow = hasMicrophonePermission()
                    if (micAllowedNow != microphoneAllowed) {
                        microphoneAllowed = micAllowedNow
                        MonitorLog.add(this@MainActivity,
                            "MICROPHONE_PERMISSION_UI_CHANGED allowed=$micAllowedNow source=poll")
                    }
                    val enabledNow = AccessibilityGate.isEnabled(this@MainActivity)
                    if (enabledNow != accessibilityEnabled) {
                        accessibilityEnabled = enabledNow
                        MonitorLog.add(this@MainActivity,
                            "ACCESSIBILITY_UI_STATE_CHANGED enabled=$enabledNow source=poll")
                        if (enabledNow) {
                            resumeListeningAfterAccessibility = false
                            if (hasMicrophonePermission() && !CassandraState.serviceActive.value) {
                                if (ChatGptBridge.recoveryRequired(this@MainActivity)) {
                                    // ADB granted Accessibility while this Activity remained on screen.
                                    // The persisted background flag may belong to the previous process;
                                    // verify the real ChatGPT UI before restarting the microphone.
                                    beginStaleVoiceRecovery("accessibility_poll")
                                } else if (!ChatGptBridge.backgroundSessionActive(this@MainActivity)) {
                                    sendServiceAction(CassandraListeningService.ACTION_START)
                                }
                            }
                        } else {
                            resumeListeningAfterAccessibility = true
                            if (CassandraState.serviceActive.value) {
                                sendServiceAction(CassandraListeningService.ACTION_PAUSE)
                            }
                            CassandraState.status.value = "Accessibility выключена — включите службу"
                        }
                    }
                }
            }
            // Elapsed realtime: unaffected by date/time setting changes on the phone.
            val activityCreatedAt = remember { SystemClock.elapsedRealtime() }
            var manualWakeAt by remember { mutableLongStateOf(activityCreatedAt) }
            var nowElapsed by remember { mutableLongStateOf(SystemClock.elapsedRealtime()) }
            LaunchedEffect(Unit) {
                while (true) {
                    nowElapsed = SystemClock.elapsedRealtime()
                    delay(500L)
                }
            }
            val permissionLauncher = rememberLauncherForActivityResult(
                ActivityResultContracts.RequestPermission()
            ) { granted ->
                microphoneAllowed = granted
                if (granted && accessibilityEnabled) sendServiceAction(CassandraListeningService.ACTION_START)
                else CassandraState.status.value = "Нужно разрешение на микрофон"
            }

            var clockMillis by remember { mutableLongStateOf(System.currentTimeMillis()) }
            LaunchedEffect(Unit) {
                while (true) {
                    clockMillis = System.currentTimeMillis()
                    delay(60_000L - (clockMillis % 60_000L))
                }
            }

            val alertEventMs = CassandraState.lastAlertEventElapsedMs.longValue
            val alertEventName = CassandraState.lastAlertEventName.value
            LaunchedEffect(alertEventMs) {
                if (alertEventMs > 0L) MonitorLog.add(this@MainActivity,
                    "DASHBOARD_ALERT_RECEIVED event=$alertEventName elapsedMs=$alertEventMs")
            }
            val recognizedTextMs = CassandraState.lastRecognizedTextElapsedMs.longValue
            AngelikaTheme(darkTheme = true, dynamicColor = false) {
                if (CassandraState.isTalking.value || CassandraState.showConversationLog.value) {
                    ConversationDebugScreen(
                        active = CassandraState.isTalking.value,
                        assistantName = assistantSettings.name,
                        onToggleGuard = {
                            sendServiceAction(CassandraListeningService.ACTION_TOGGLE_MIC_GUARD)
                        },
                        onFinish = {
                            sendServiceAction(CassandraListeningService.ACTION_END_TALK)
                        },
                        onClose = { CassandraState.showConversationLog.value = false },
                        onCopy = { copyLogToClipboard() },
                        onShare = { shareLog() }
                    )
                } else if (showSettings) {
                    AssistantSettingsScreen(
                        current = assistantSettings,
                        canWriteBrightness = brightnessPermissionGranted,
                        onDeleteAlarm = { id ->
                            sendServiceAction(CassandraListeningService.ACTION_DELETE_ALARM,
                                CassandraListeningService.EXTRA_ALARM_ID to id)
                        },
                        onDeleteNote = { id ->
                            sendServiceAction(CassandraListeningService.ACTION_DELETE_NOTE,
                                CassandraListeningService.EXTRA_NOTE_ID to id)
                        },
                        onDeleteReminder = { id ->
                            sendServiceAction(CassandraListeningService.ACTION_DELETE_REMINDER,
                                CassandraListeningService.EXTRA_REMINDER_ID to id)
                        },
                        onRequestBrightnessPermission = { requestBrightnessPermission() },
                        onOpenChatGpt = { openChatGptFromSettings() },
                        onClose = { updated ->
                            // X is the single commit point for every editable setting.
                            if (AssistantClockSettingsStore.save(this, updated)) {
                                val nameChanged = updated.name != assistantSettings.name
                                assistantSettings = updated
                                showSettings = false
                                if (CassandraState.serviceActive.value) {
                                    sendServiceAction(CassandraListeningService.ACTION_SYNC_DEVICE_PROFILES)
                                }
                                if (nameChanged && CassandraState.serviceActive.value) {
                                    sendServiceAction(CassandraListeningService.ACTION_RELOAD_ASSISTANT_NAME)
                                }
                            } else {
                                Toast.makeText(this, "Не удалось сохранить настройки", Toast.LENGTH_LONG).show()
                            }
                        }
                    )
                } else {
                    // With or without Vosk listening, keep the OLED rest screen free
                    // from stationary controls. A touch returns to the full dashboard.
                    // Until permissions are granted, leave the active UI accessible.
                    val idleScreen = !CassandraState.alarmRinging.value &&
                        CassandraState.reminderVisibleId.longValue < 0L &&
                        accessibilityEnabled && microphoneAllowed &&
                        nowElapsed >= failedVoiceLaunchActiveUntil &&
                        nowElapsed - maxOf(recognizedTextMs, manualWakeAt, alertEventMs) >= 30_000L
                    LaunchedEffect(idleScreen) {
                        MonitorLog.add(this@MainActivity,
                            "DASHBOARD_SCREEN mode=${if (idleScreen) "CLOCK" else "ACTIVE"}" +
                                " alert=$alertEventName alertAgeMs=${if (alertEventMs > 0L) SystemClock.elapsedRealtime() - alertEventMs else -1L}")
                    }
                    if (idleScreen) {
                        FloatingIdleClockScreen(
                            clockMillis = clockMillis,
                            onShowActive = { manualWakeAt = SystemClock.elapsedRealtime() }
                        )
                    } else ClockScreen(
                        clockMillis = clockMillis,
                        assistantName = assistantSettings.name,
                        microphoneAllowed = microphoneAllowed,
                        onRequestMic = { permissionLauncher.launch(Manifest.permission.RECORD_AUDIO) },
                        onExit = { exitCompletely() },
                        onCancelTimer = { sendServiceAction(CassandraListeningService.ACTION_CANCEL_TIMER_UI) },
                        onStopAlarm = { sendServiceAction(CassandraListeningService.ACTION_STOP_RINGING_ALARM) },
                        onDismissReminder = { id ->
                            sendServiceAction(CassandraListeningService.ACTION_DISMISS_REMINDER,
                                CassandraListeningService.EXTRA_REMINDER_ID to id)
                        },
                        onDisableMic = { sendServiceAction(CassandraListeningService.ACTION_PAUSE) },
                        onEnableMic = {
                            if (ChatGptBridge.backgroundSessionActive(this)) {
                                ChatGptBridge.confirmEndedByUser(this)
                                sendServiceAction(CassandraListeningService.ACTION_CONFIRM_VOICE_ENDED)
                            } else if (accessibilityEnabled) {
                                sendServiceAction(CassandraListeningService.ACTION_START)
                            } else {
                                showAccessibilityExplanation = true
                            }
                        },
                        accessibilityEnabled = accessibilityEnabled,
                        onOpenAccessibility = { showAccessibilityExplanation = true },
                        onOpenSettings = { showSettings = true }
                    )
                }
                if (showAccessibilityExplanation && !accessibilityEnabled) {
                    AlertDialog(
                        onDismissRequest = { showAccessibilityExplanation = false },
                        title = { Text("Разрешение для управления ChatGPT") },
                        text = {
                            Text(
                                "Линда использует службу специальных возможностей, чтобы " +
                                    "находить кнопки в приложении ChatGPT и запускать или " +
                                    "завершать голосовой разговор. Android предоставит службе " +
                                    "доступ к содержимому интерфейса ChatGPT.\n\n" +
                                    "Нажмите «Открыть настройки», выберите " +
                                    "«LindaAI» и включите основной " +
                                    "переключатель. Подтвердите разрешение Android.\n\n" +
                                    "Пункт «Быстрый запуск» включать не нужно."
                            )
                        },
                        confirmButton = {
                            TextButton(onClick = {
                                showAccessibilityExplanation = false
                                openAccessibilitySettings()
                            }) { Text("Открыть настройки") }
                        },
                        dismissButton = {
                            TextButton(onClick = { showAccessibilityExplanation = false }) {
                                Text("Позже")
                            }
                        }
                    )
                }
            }
        }
    }

    private fun openChatGptFromSettings() {
        val launch = packageManager.getLaunchIntentForPackage(ChatGptUiMonitor.TARGET)
        if (launch == null) {
            Toast.makeText(this, "Приложение ChatGPT не найдено", Toast.LENGTH_LONG).show()
            return
        }
        try {
            startActivity(launch)
            MonitorLog.add(this, "SETTINGS_OPEN_NATIVE_CHATGPT")
        } catch (error: Exception) {
            MonitorLog.add(this, "SETTINGS_OPEN_NATIVE_CHATGPT_FAILED ${error.javaClass.simpleName}")
            Toast.makeText(this, "Не удалось открыть ChatGPT", Toast.LENGTH_LONG).show()
        }
    }

    private fun requestChatGptVoiceEnd() {
        if (!AccessibilityGate.isEnabled(this)) {
            CassandraState.status.value = "Включите Accessibility для завершения ChatGPT"
            openAccessibilitySettings()
            return
        }
        ChatGptBridge.requestEnd(this)
        CassandraState.status.value = "Закрываю голосовой режим ChatGPT…"
        val launch = packageManager.getLaunchIntentForPackage(ChatGptUiMonitor.TARGET)
        if (launch == null) {
            MonitorLog.add(this, "VOICE_END_FAILED_CHATGPT_NOT_INSTALLED")
            CassandraState.status.value = "Не найдено приложение ChatGPT"
            ChatGptBridge.clearEndRequest(this)
        } else {
            MonitorLog.add(this, "VOICE_END_OPENING_CHATGPT")
            startActivity(launch.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
        }
    }

    private fun exitCompletely() {
        // Stop future Accessibility actions before the microphone service is stopped.
        ExitControl.setStopped(this, true)
        if (CassandraState.serviceActive.value) {
            sendServiceAction(CassandraListeningService.ACTION_STOP_ALL)
        }
        // The foreground service will close AudioRecord, Vosk and any Live client.
        // This closes OUR task, not the separate ChatGPT application.
        finishAndRemoveTask()
    }

    private fun dialogueText(): String = CassandraState.dialogue.joinToString("\n") {
        val who = when (it.kind) {
            DialogueKind.SYSTEM -> "СОБЫТИЕ"
            DialogueKind.USER -> "ВЫ"
            DialogueKind.ASSISTANT -> AssistantClockSettingsStore.load(this).name.uppercase(Locale.getDefault())
            DialogueKind.WARNING -> "ВНИМАНИЕ"
            DialogueKind.SOURCE -> "ИСТОЧНИК"
        }
        "${it.timestamp} [$who] ${it.text}${it.url?.let { link -> " — $link" } ?: ""}"
    }

    private fun copyLogToClipboard() {
        val clipboard = getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText("Cassandra dialogue", dialogueText()))
        Toast.makeText(this, "Журнал скопирован", Toast.LENGTH_SHORT).show()
    }

    private fun shareLog() {
        val text = dialogueText()
        if (text.isBlank()) {
            Toast.makeText(this, "Пока нет записей журнала", Toast.LENGTH_SHORT).show()
            return
        }
        // Native Android share sheet; user can choose Gmail, a messenger, etc.
        // Nothing leaves the device before the user selects an app and sends it.
        val send = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_SUBJECT, "Журнал ${AssistantClockSettingsStore.load(this@MainActivity).name}")
            putExtra(Intent.EXTRA_TEXT, text)
        }
        try {
            startActivity(Intent.createChooser(send, "Поделиться журналом"))
        } catch (_: Exception) {
            Toast.makeText(this, "Не найдено приложение для отправки", Toast.LENGTH_LONG).show()
        }
    }

    private fun hasMicrophonePermission(): Boolean =
        ContextCompat.checkSelfPermission(this, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED

    private fun sendServiceAction(action: String, extra: Pair<String, Long>? = null) {
        if (action == CassandraListeningService.ACTION_START && !AccessibilityGate.isEnabled(this)) {
            CassandraState.status.value = "Accessibility выключена — Vosk не запущен"
            return
        }
        val intent = Intent(this, CassandraListeningService::class.java).setAction(action)
        if (extra != null) intent.putExtra(extra.first, extra.second)
        try {
            if (action == CassandraListeningService.ACTION_START) {
                ContextCompat.startForegroundService(this, intent)
            } else {
                startService(intent)
            }
        } catch (error: Exception) {
            CassandraState.status.value = "Ошибка службы: ${error.message}"
        }
    }
}

@Composable
private fun ConversationDebugScreen(
    active: Boolean,
    assistantName: String,
    onToggleGuard: () -> Unit,
    onFinish: () -> Unit,
    onClose: () -> Unit,
    onCopy: () -> Unit,
    onShare: () -> Unit
) {
    // Compact diagnostics: no clocks, no large cards and no automatic jumping
    // while a streaming response grows character by character.
    val allLines = CassandraState.dialogue
    val localContext = LocalContext.current
    var showEvents by remember { mutableStateOf(false) }
    var followTail by remember { mutableStateOf(true) }
    val displayLines = if (showEvents) allLines.toList()
        else allLines.filter { it.kind != DialogueKind.SYSTEM }
    val listState = rememberLazyListState()
    LaunchedEffect(displayLines.size, followTail, showEvents) {
        if (followTail && displayLines.isNotEmpty()) {
            listState.scrollToItem(displayLines.lastIndex)
        }
    }

    // High-contrast neutral buttons; the old Material theme had lavender text
    // which was unreadable against gray backgrounds on the S8.
    val buttonColors = ButtonDefaults.buttonColors(
        containerColor = Color(0xFF223A50),
        contentColor = Color.White,
        disabledContainerColor = Color(0xFF1B2530),
        disabledContentColor = Color(0xFF95A6B7)
    )
    Column(
        modifier = Modifier.fillMaxSize()
            .background(Color(0xFF070C12))
            .padding(start = 9.dp, end = 9.dp, top = 4.dp, bottom = 4.dp)
    ) {
        Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Box(Modifier.size(6.dp).background(
                if (active) Color(0xFF63D997) else Color.Gray, CircleShape))
            Spacer(Modifier.width(6.dp))
            Text("${assistantName.uppercase(Locale.getDefault())} · ДИАЛОГ", color = Color(0xFFE4EDF7),
                fontSize = 12.sp, fontWeight = FontWeight.Bold)
            Spacer(Modifier.width(8.dp))
            Text(
                if (active) CassandraState.voiceStatus.value else "Разговор завершён",
                modifier = Modifier.weight(1f), color = Color(0xFFB7C7D8),
                fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis
            )
            Text(
                if (CassandraState.micGuardEnabled.value) "ЭХО: ЗАЩИТА"
                else "МИКРОФОН: ОТКРЫТ",
                color = if (CassandraState.micGuardEnabled.value)
                    Color(0xFFEFD08B) else Color(0xFF85DBAA),
                fontSize = 10.sp, fontWeight = FontWeight.Bold
            )
        }
        Text(
            "АКТИВАЦИЯ: «${CassandraState.wakeTriggeredPhrase.value}» " +
                "(${CassandraState.wakeTriggerSource.value})",
            color = Color(0xFF79D5F4), fontSize = 11.sp,
            maxLines = 3, overflow = TextOverflow.Ellipsis
        )
        Spacer(Modifier.height(3.dp))
        LazyColumn(
            state = listState,
            modifier = Modifier.weight(1f).fillMaxWidth(),
            verticalArrangement = Arrangement.spacedBy(2.dp)
        ) {
            items(displayLines, key = { it.id }) { entry ->
                val color = when (entry.kind) {
                    DialogueKind.USER -> Color(0xFF9CE7B8)
                    DialogueKind.ASSISTANT -> Color(0xFFE2EBF7)
                    DialogueKind.WARNING -> Color(0xFFFFBA87)
                    DialogueKind.SYSTEM -> Color(0xFF91A5BB)
                    DialogueKind.SOURCE -> Color(0xFF76BDFC)
                }
                val label = when (entry.kind) {
                    DialogueKind.USER -> "ВЫ"
                    DialogueKind.ASSISTANT -> "КАСС."
                    DialogueKind.WARNING -> "ОШИБКА"
                    DialogueKind.SYSTEM -> "СИСТ."
                    DialogueKind.SOURCE -> "ССЫЛКА"
                }
                Row(modifier = Modifier.fillMaxWidth(), verticalAlignment = Alignment.Top) {
                    Text(entry.timestamp, modifier = Modifier.width(58.dp),
                        color = Color(0xFF8799AD), fontSize = 10.sp,
                        lineHeight = 13.sp, fontFamily = FontFamily.Monospace)
                    Text(label, modifier = Modifier.width(55.dp),
                        color = color, fontSize = 10.sp,
                        lineHeight = 13.sp, fontWeight = FontWeight.Bold)
                    Text(
                        text = entry.text,
                        modifier = Modifier.weight(1f).then(
                            if (entry.kind == DialogueKind.SOURCE && entry.url != null)
                                Modifier.clickable {
                                    runCatching { localContext.startActivity(
                                        Intent(Intent.ACTION_VIEW, Uri.parse(entry.url))
                                    ) }
                                }
                            else Modifier
                        ),
                        color = color,
                        fontSize = 12.sp,
                        lineHeight = 14.sp
                    )
                }
            }
        }
        Spacer(Modifier.height(3.dp))
        Row(modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(5.dp)) {
            @Composable
            fun SmallButton(title: String, onClick: () -> Unit) {
                Button(
                    onClick = onClick,
                    colors = buttonColors,
                    modifier = Modifier.height(32.dp),
                    shape = androidx.compose.foundation.shape.RoundedCornerShape(5.dp),
                    contentPadding = PaddingValues(horizontal = 9.dp, vertical = 0.dp)
                ) {
                    Text(title, fontSize = 11.sp, maxLines = 1, color = Color.White)
                }
            }
            SmallButton(if (showEvents) "Скрыть события" else "События") {
                showEvents = !showEvents
            }
            SmallButton(if (followTail) "Пауза ленты" else "Вниз") {
                followTail = !followTail
            }
            SmallButton("Копировать", onCopy)
            SmallButton("Отправить", onShare)
            if (active) {
                SmallButton(
                    if (CassandraState.micGuardEnabled.value) "Разрешить прерывать" else "Эхо-защита",
                    onToggleGuard
                )
            }
            Spacer(Modifier.weight(1f))
            if (active) {
                SmallButton("Завершить", onFinish)
            } else {
                SmallButton("К часам", onClose)
            }
        }
    }
}

/** Palette and tile geometry match ChatGptUiMonitor's working flat overlay. */
private object ClockTiles {
    val Back = Color(0xFF060C14)
    val Header = Color(0xFF152737)       // colorHeader = rgb(21, 39, 55)
    val Clock = Color(0xFF0F4C6D)        // colorClock = rgb(15, 76, 109)
    // Distinct, restrained backgrounds for the eight dashboard tiles.
    val Timer = Color(0xFF14585D)       // deep teal
    val Stopwatch = Color(0xFF343F75)   // indigo
    val Alarms = Color(0xFF513760)      // muted violet
    val Notes = Color(0xFF594527)       // bronze
    val Reminders = Color(0xFF235443)   // forest green
    val Meter = Color(0xFF112A3B)        // colorMeter = rgb(17, 42, 59)
    val Status = Color(0xFF2D234C)       // colorSession = rgb(45, 35, 76)
    val Mic = Color(0xFF194E37)          // active microphone background
    val Settings = Color(0xFF334B64)     // slate blue
    val Alert = Color(0xFF941D2E)        // colorEnd = rgb(148, 29, 46)
    val Muted = Color(0xFF622D38)      // inactive microphone background
    val Text = Color.White
    val Hint = Color(0xFFBBD9ED)
    val Active = Color(0xFF43E7A0)
}

@Composable
private fun FlatTile(
    modifier: Modifier = Modifier,
    color: Color,
    onClick: (() -> Unit)? = null,
    content: @Composable BoxScope.() -> Unit
) {
    Box(
        modifier = modifier
            .background(color)
            .then(if (onClick != null) Modifier.clickable(onClick = onClick) else Modifier),
        content = content
    )
}

/** Each tile shares exactly the same large numeric font and footer hierarchy. */
@Composable
private fun DashboardStatusTile(
    symbol: String,
    heading: String,
    primary: String,
    detail: String,
    modifier: Modifier,
    color: Color,
    onClick: (() -> Unit)? = null,
    extra: String? = null,
    onClose: (() -> Unit)? = null,
    primaryColor: Color = Color.White,
    unitLabels: Pair<String, String>? = null
) {
    FlatTile(modifier = modifier, color = color, onClick = onClick) {
        BoxWithConstraints(Modifier.fillMaxSize()) {
            val numericSize = minOf(46f, (maxWidth.value - 8f) / 3.35f).coerceAtLeast(22f)
            Row(Modifier.align(Alignment.TopStart).padding(start = 8.dp, top = 9.dp),
                verticalAlignment = Alignment.CenterVertically) {
                Text(symbol, color = ClockTiles.Hint, fontSize = 14.sp, maxLines = 1)
                Spacer(Modifier.width(5.dp))
                Text(heading, color = ClockTiles.Hint, fontSize = 11.sp,
                    maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis)
            }
            Text(primary, color = primaryColor, fontFamily = FontFamily.Monospace,
                fontWeight = FontWeight.Light, fontSize = numericSize.sp,
                maxLines = 1, softWrap = false,
                modifier = Modifier.align(Alignment.Center).padding(horizontal = 2.dp))
            if (unitLabels != null) {
                Row(Modifier.align(Alignment.BottomCenter).fillMaxWidth(0.85f)
                    .padding(bottom = 9.dp), horizontalArrangement = Arrangement.SpaceEvenly) {
                    Text(unitLabels.first, color = ClockTiles.Hint, fontSize = 11.sp,
                        textAlign = TextAlign.Center, modifier = Modifier.weight(1f))
                    Text(unitLabels.second, color = ClockTiles.Hint, fontSize = 11.sp,
                        textAlign = TextAlign.Center, modifier = Modifier.weight(1f))
                }
            } else {
                Text(extra ?: detail, color = ClockTiles.Hint, fontSize = 12.sp,
                    maxLines = 1, softWrap = false, overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.align(Alignment.BottomCenter)
                        .padding(horizontal = 5.dp, vertical = 9.dp))
            }
            if (onClose != null) {
                // Independent close target: the main tile remains clickable.
                Box(Modifier.align(Alignment.TopEnd).padding(top = 4.dp, end = 4.dp)
                    .size(25.dp).background(Color(0xFFCF2939), CircleShape)
                    .clickable(onClick = onClose), contentAlignment = Alignment.Center) {
                    Text("×", color = Color.White, fontSize = 21.sp,
                        fontWeight = FontWeight.Bold, lineHeight = 22.sp)
                }
            }
        }
    }
}

@Composable
private fun ClockScreen(
    clockMillis: Long,
    assistantName: String,
    microphoneAllowed: Boolean,
    onRequestMic: () -> Unit,
    onDisableMic: () -> Unit,
    onEnableMic: () -> Unit,
    onExit: () -> Unit,
    onDismissReminder: (Long) -> Unit,
    onCancelTimer: () -> Unit,
    onStopAlarm: () -> Unit,
    accessibilityEnabled: Boolean,
    onOpenAccessibility: () -> Unit,
    onOpenSettings: () -> Unit
) {
    val time = remember(clockMillis / 60000L) {
        SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(clockMillis))
    }
    var showClockColon by remember { mutableStateOf(true) }
    LaunchedEffect(Unit) {
        while (true) {
            showClockColon = !showClockColon
            delay(500L)
        }
    }
    val blinkingTime = if (showClockColon) time else time.replace(':', ' ')
    val date = remember(clockMillis / 60000L) {
        SimpleDateFormat("EEEE, d MMMM", Locale("ru", "RU"))
            .format(Date(clockMillis)).replaceFirstChar { it.uppercaseChar() }
    }
    val isListening = CassandraState.isListening.value
    val isProcessing = isListening && CassandraState.isProcessingCommand.value
    // On the active screen the microphone and settings tiles are always visible.
    val recognized = CassandraState.wakeVoskHypothesis.value.ifBlank { "—" }
    // Label describes the actual state, not the action performed by tapping.
    val micTitle = if (isListening) "Включён" else "Выключен"
    val permissionsMissing = !accessibilityEnabled || !microphoneAllowed
    var permissionBlinkOn by remember { mutableStateOf(true) }
    LaunchedEffect(permissionsMissing) {
        permissionBlinkOn = true
        while (permissionsMissing) {
            delay(650L)
            permissionBlinkOn = !permissionBlinkOn
        }
    }

    val gap = 3.dp  // Identical to the working overlay grid.
    Column(
        modifier = Modifier.fillMaxSize().background(ClockTiles.Back).padding(gap),
        verticalArrangement = Arrangement.spacedBy(gap)
    ) {
        // Full-width header: the status dot replaces the old purple Vosk tile.
        Row(
            modifier = Modifier.fillMaxWidth().height(58.dp),
            horizontalArrangement = Arrangement.spacedBy(gap)
        ) {
            FlatTile(
                modifier = Modifier.weight(1f).fillMaxHeight(),
                color = ClockTiles.Header
            ) {
                Row(
                    modifier = Modifier.fillMaxSize().padding(horizontal = 16.dp),
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    Text(
                        assistantName.uppercase(Locale.getDefault()), color = ClockTiles.Text,
                        fontSize = 27.sp, fontWeight = FontWeight.Bold,
                        maxLines = 1, softWrap = false,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f)
                    )
                    Spacer(Modifier.width(9.dp))
                    val statusLabel = when {
                        !accessibilityEnabled -> "● Нужен доступ"
                        !microphoneAllowed -> "● Нет микрофона"
                        isProcessing -> "● ${assistantName} думает"
                        isListening -> "● ${assistantName} слушает команды"
                        else -> "● Пауза"
                    }
                    Text(
                        statusLabel,
                        color = when {
                            !accessibilityEnabled || !microphoneAllowed -> Color(0xFFFFC37E)
                            isProcessing -> Color(0xFFEAB308)
                            isListening -> ClockTiles.Active
                            else -> Color(0xFFB7C7D8)
                        },
                        fontSize = 15.sp, maxLines = 1, softWrap = false
                    )
                }
            }
            FlatTile(
                modifier = Modifier.width(58.dp).fillMaxHeight(),
                color = ClockTiles.Header, onClick = onExit
            ) {
                Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    Text("×", color = Color.White, fontSize = 34.sp)
                }
            }
        }

        // Eight equally sized status tiles; the mic level strip is retained.
        Row(
            modifier = Modifier.fillMaxWidth().weight(1f),
            horizontalArrangement = Arrangement.spacedBy(gap)
        ) {
            FlatTile(modifier = Modifier.width(46.dp).fillMaxHeight(), color = ClockTiles.Meter) {
                MicInputMeter(Modifier.fillMaxSize())
            }
            val context = LocalContext.current
            val alarmRevision = CassandraState.alarmRevision.intValue
            val reminderRevision = CassandraState.reminderRevision.intValue
            val noteRevision = CassandraState.noteRevision.intValue
            val alarms = remember(alarmRevision, clockMillis / 60000L) {
                AssistantAlarmStore.load(context)
            }
            val reminders = remember(reminderRevision, clockMillis / 60000L) {
                AssistantReminderStore.load(context)
            }
            val noteCount = remember(noteRevision) { AssistantNoteStore.load(context).size }
            val nearestAlarm = remember(alarms, clockMillis / 60000L) {
                alarms.mapNotNull { a -> a.nextMs(clockMillis)?.let { a to it } }
                    .minByOrNull { it.second }
            }
            val nearestReminder = reminders.filter { it.deadlineMs >= clockMillis }
                .minByOrNull { it.deadlineMs }
            val alarmTime = nearestAlarm?.second?.let {
                SimpleDateFormat("HH:mm", Locale.ROOT).format(Date(it))
            } ?: "--:--"
            val reminderTime = nearestReminder?.deadlineMs?.let {
                SimpleDateFormat("HH:mm", Locale.ROOT).format(Date(it))
            } ?: "--:--"
            var stopwatchTick by remember { mutableLongStateOf(SystemClock.elapsedRealtime()) }
            LaunchedEffect(CassandraState.stopwatchStartedElapsedMs.longValue) {
                while (CassandraState.stopwatchStartedElapsedMs.longValue >= 0L) {
                    stopwatchTick = SystemClock.elapsedRealtime()
                    delay(100L)
                }
            }
            val stopwatchRunning = CassandraState.stopwatchStartedElapsedMs.longValue >= 0L
            val stopwatchMs = CassandraState.stopwatchElapsedMs(stopwatchTick)
            val stopwatchHasValue = stopwatchRunning || stopwatchMs > 0L
            val stopwatchHoursMode = stopwatchMs >= 60L * 60L * 1000L
            val stopwatchString = when {
                !stopwatchHasValue -> "--:--"
                stopwatchHoursMode -> "%02d:%02d".format(Locale.ROOT,
                    stopwatchMs / 3600000L, stopwatchMs / 60000L % 60L)
                else -> "%02d:%02d".format(Locale.ROOT,
                    stopwatchMs / 60000L, stopwatchMs / 1000L % 60L)
            }
            val stopwatchLabels = if (!stopwatchHasValue) null else if (stopwatchHoursMode)
                "часы" to "минуты" else "минуты" to "секунды"
            val timerRemaining = CassandraState.timerRemainingSeconds.longValue
            val timerText = if (timerRemaining >= 0L)
                AssistantTimerDuration.countdown(timerRemaining) else "--:--"
            val nextAlarmText = if (CassandraState.alarmRinging.value)
                "Звонит · нажми для остановки"
            else if (nearestAlarm != null) "Следующий: $alarmTime" else "Следующий: —"
            val nextReminderText = if (nearestReminder != null)
                "Следующее: $reminderTime" else "Следующее: —"
            Column(modifier = Modifier.weight(1f).fillMaxHeight(),
                verticalArrangement = Arrangement.spacedBy(gap)) {
                Row(Modifier.weight(1f), horizontalArrangement = Arrangement.spacedBy(gap)) {
                    DashboardStatusTile("◷", "ЧАСЫ", blinkingTime, date,
                        Modifier.weight(1f).fillMaxHeight(), ClockTiles.Clock)
                    DashboardStatusTile("⌛", "ТАЙМЕР", timerText,
                        if (timerRemaining >= 0L) "Идёт отсчёт" else "Не запущен",
                        Modifier.weight(1f).fillMaxHeight(), ClockTiles.Timer,
                        onClose = if (timerRemaining >= 0L) onCancelTimer else null)
                    DashboardStatusTile("⏱", "СЕКУНДОМЕР", stopwatchString,
                        "Остановлен", Modifier.weight(1f).fillMaxHeight(), ClockTiles.Stopwatch,
                        onClick = {
                            if (stopwatchRunning) CassandraState.pauseStopwatch()
                            else CassandraState.startStopwatch()
                        },
                        onClose = if (stopwatchHasValue) ({ CassandraState.resetStopwatch() }) else null,
                        unitLabels = stopwatchLabels)
                    DashboardStatusTile("🎙", "МИКРОФОН", if (!microphoneAllowed) "!" else if (isListening) "●" else "⊗",
                        if (!microphoneAllowed) "Разрешить доступ" else micTitle.replace('\n', ' '),
                        Modifier.weight(1f).fillMaxHeight(),
                        if (!microphoneAllowed) {
                            if (permissionBlinkOn) ClockTiles.Alert else Color(0xFF5E1425)
                        } else if (isListening) ClockTiles.Mic else ClockTiles.Muted,
                        primaryColor = when {
                            isProcessing -> Color(0xFFEAB308)
                            isListening -> Color(0xFF54E8A6)
                            else -> Color(0xFFFF5260)
                        },
                        onClick = {
                            when {
                                !microphoneAllowed -> onRequestMic()
                                !accessibilityEnabled -> onOpenAccessibility()
                                isListening -> onDisableMic()
                                else -> onEnableMic()
                            }
                        })
                }
                Row(Modifier.weight(1f), horizontalArrangement = Arrangement.spacedBy(gap)) {
                    DashboardStatusTile("▤", "ЗАМЕТКИ", "$noteCount", "Сохранено",
                        Modifier.weight(1f).fillMaxHeight(), ClockTiles.Notes, onClick = onOpenSettings)
                    DashboardStatusTile("♧", "НАПОМИНАНИЯ", "${reminders.size}",
                        nextReminderText,
                        Modifier.weight(1f).fillMaxHeight(), ClockTiles.Reminders,
                        onClick = onOpenSettings)
                    DashboardStatusTile("⏰", "БУДИЛЬНИКИ", "${alarms.size}", nextAlarmText,
                        Modifier.weight(1f).fillMaxHeight(), ClockTiles.Alarms,
                        onClick = if (CassandraState.alarmRinging.value) onStopAlarm else onOpenSettings,
                        extra = if (CassandraState.alarmRinging.value) "Остановить" else null)
                    DashboardStatusTile("⚙", "НАСТРОЙКИ", if (accessibilityEnabled) "⚙" else "!",
                        if (accessibilityEnabled) "Открыть" else "Разрешить доступ",
                        Modifier.weight(1f).fillMaxHeight(),
                        if (accessibilityEnabled) ClockTiles.Settings
                        else if (permissionBlinkOn) ClockTiles.Alert else Color(0xFF5E1425),
                        onClick = if (accessibilityEnabled) onOpenSettings else onOpenAccessibility)
                }
            }
        }
        FlatTile(
            modifier = Modifier.fillMaxWidth().height(45.dp),
            color = ClockTiles.Header
        ) {
            Row(
                modifier = Modifier.fillMaxSize().padding(horizontal = 15.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("Распознано:", color = Color.White, fontSize = 18.sp)
                Spacer(Modifier.width(8.dp))
                Text(
                    recognized, color = Color(0xFF79D5F4),
                    fontSize = 19.sp, maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
    }
}

/** OLED rest screen: ONLY the clock and date move. Tap anywhere to restore controls. */
@Composable
private fun FloatingIdleClockScreen(
    clockMillis: Long,
    onShowActive: () -> Unit
) {
    val time = remember(clockMillis / 60000L) {
        SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(clockMillis))
    }
    val date = remember(clockMillis / 60000L) {
        SimpleDateFormat("EEEE, d MMMM", Locale("ru", "RU"))
            .format(Date(clockMillis)).replaceFirstChar { it.uppercaseChar() }
    }
    // Brightness is controlled globally through Settings.System.SCREEN_BRIGHTNESS.
    // Do not dim the clock text a second time with per-pixel alpha.
    val clockTextColor = Color.White
    val orbit = rememberInfiniteTransition(label = "idle_clock_orbit")
    val phase by orbit.animateFloat(
        initialValue = 0f,
        targetValue = (2.0 * PI).toFloat(),
        animationSpec = infiniteRepeatable(
            animation = tween(durationMillis = 180_000, easing = LinearEasing),
            repeatMode = RepeatMode.Restart
        ),
        label = "ellipse"
    )
    BoxWithConstraints(
        Modifier.fillMaxSize().background(Color.Black).clickable(onClick = onShowActive)
    ) {
        // Reserve a REAL 10% safe border on all four sides, including the
        // moving block's full text bounds (not merely its centre point).
        val safeX = maxWidth * 0.10f
        val safeY = maxHeight * 0.10f
        val safeWidth = maxWidth - safeX * 2f
        val safeHeight = maxHeight - safeY * 2f
        // Roughly 30% larger lettering than the 16 Nov baseline, but leave
        // room for both axes of the orbit within the unchanged 10% safe border.
        val clockWidth = (maxWidth * 0.78f).coerceAtMost(676.dp).coerceAtMost(safeWidth)
        val clockHeight = (maxHeight * 0.72f).coerceAtMost(312.dp).coerceAtMost(safeHeight)
        val centreX = (maxWidth - clockWidth) / 2f
        val centreY = (maxHeight - clockHeight) / 2f
        val radiusX = (centreX - safeX).coerceAtLeast(0.dp)
        val radiusY = (centreY - safeY).coerceAtLeast(0.dp)
        val x = centreX + radiusX * cos(phase)
        val y = centreY + radiusY * sin(phase)
        val scale = LocalDensity.current.fontScale
        val timeSize = minOf(
            247f,
            (clockWidth.value - 12f) / (3.0f * scale),
            (clockHeight.value - 35f) / (1.10f * scale)
        ).coerceAtLeast(24f)
        Column(
            modifier = Modifier.offset(x = x, y = y)
                .width(clockWidth).height(clockHeight),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.Center
        ) {
            Text(
                time,
                color = clockTextColor,
                fontFamily = FontFamily.Monospace,
                fontSize = timeSize.sp,
                lineHeight = (timeSize * 1.04f).sp,
                fontWeight = FontWeight.Light,
                maxLines = 1,
                softWrap = false
            )
            Text(
                date,
                color = clockTextColor,
                fontSize = 31.sp,
                maxLines = 1,
                softWrap = false,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

private fun formatClockMinutes(value: Int): String =
    "%02d:%02d".format(Locale.ROOT, value / 60, value % 60)

private data class SettingsDeleteRequest(
    val kind: String,
    val id: Long,
    val description: String
)

@Composable
private fun AssistantSettingsScreen(
    current: AssistantClockSettings,
    canWriteBrightness: Boolean,
    onDeleteReminder: (Long) -> Unit,
    onDeleteAlarm: (Long) -> Unit,
    onDeleteNote: (Long) -> Unit,
    onRequestBrightnessPermission: () -> Unit,
    onOpenChatGpt: () -> Unit,
    onClose: (AssistantClockSettings) -> Unit
) {
    var pendingDeletion by remember { mutableStateOf<SettingsDeleteRequest?>(null) }
    pendingDeletion?.let { request ->
        AlertDialog(
            onDismissRequest = { pendingDeletion = null },
            title = { Text("Подтвердить удаление") },
            text = {
                val itemName = when (request.kind) {
                    "Будильник" -> "будильник"
                    "Заметка" -> "заметку"
                    "Напоминание" -> "напоминание"
                    else -> "элемент"
                }
                Text("Удалить $itemName?\n\n${request.description}")
            },
            confirmButton = {
                TextButton(onClick = {
                    pendingDeletion = null
                    when (request.kind) {
                        "Будильник" -> onDeleteAlarm(request.id)
                        "Заметка" -> onDeleteNote(request.id)
                        "Напоминание" -> onDeleteReminder(request.id)
                    }
                }) { Text("Удалить", color = Color(0xFFD32F2F)) }
            },
            dismissButton = {
                TextButton(onClick = { pendingDeletion = null }) { Text("Отмена") }
            }
        )
    }
    val context = LocalContext.current
    val alarmRevision = CassandraState.alarmRevision.intValue
    val alarmItems = remember(alarmRevision) {
        AssistantAlarmStore.load(context).sortedWith(compareBy({ it.nextMs() ?: Long.MAX_VALUE }, { it.id }))
    }
    val noteRevision = CassandraState.noteRevision.intValue
    val noteItems = remember(noteRevision) { AssistantNoteStore.load(context).sortedByDescending { it.createdMs } }
    val reminderRevision = CassandraState.reminderRevision.intValue
    val reminderItems = remember(reminderRevision) {
        AssistantReminderStore.load(context).sortedBy { it.deadlineMs }
    }
    var name by remember(current) { mutableStateOf(current.name) }
    var dayStart by remember(current) { mutableStateOf(current.dayStartMinutes) }
    var nightStart by remember(current) { mutableStateOf(current.nightStartMinutes) }
    var dayBrightness by remember(current) { mutableStateOf(current.dayBrightnessPercent.toString()) }
    var nightBrightness by remember(current) { mutableStateOf(current.nightBrightnessPercent.toString()) }
    var dayVolume by remember(current) { mutableStateOf(current.dayVolumePercent?.toString() ?: "") }
    var nightVolume by remember(current) { mutableStateOf(current.nightVolumePercent?.toString() ?: "") }
    val dayVolumePercent = dayVolume.toIntOrNull()
    val nightVolumePercent = nightVolume.toIntOrNull()
    val dayVolumeValid = dayVolume.isBlank() || (dayVolumePercent != null && dayVolumePercent in 0..100)
    val nightVolumeValid = nightVolume.isBlank() || (nightVolumePercent != null && nightVolumePercent in 0..100)
    val dayPercent = dayBrightness.toIntOrNull()
    val nightPercent = nightBrightness.toIntOrNull()
    val nameValid = name.trim().any { it.isLetter() }
    val timeValid = dayStart != nightStart
    val dayValid = dayPercent != null && dayPercent in 0..100
    val nightValid = nightPercent != null && nightPercent in 0..100
    val valid = nameValid && timeValid && dayValid && nightValid && dayVolumeValid && nightVolumeValid

    Column(
        modifier = Modifier.fillMaxSize().background(ClockTiles.Back).padding(3.dp),
        verticalArrangement = Arrangement.spacedBy(3.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth().height(54.dp),
            horizontalArrangement = Arrangement.spacedBy(3.dp)
        ) {
            FlatTile(Modifier.weight(1f).fillMaxHeight(), ClockTiles.Header) {
                Box(Modifier.fillMaxSize().padding(start = 16.dp), Alignment.CenterStart) {
                    Text("НАСТРОЙКИ", color = Color.White, fontSize = 25.sp, fontWeight = FontWeight.Bold)
                }
            }
            FlatTile(
                Modifier.width(60.dp).fillMaxHeight(), ClockTiles.Header,
                onClick = {
                    if (valid) {
                        onClose(
                            AssistantClockSettings(
                                name = name.trim().replace(Regex("\\s+"), " "),
                                dayStartMinutes = dayStart,
                                nightStartMinutes = nightStart,
                                dayBrightnessPercent = dayPercent!!,
                                nightBrightnessPercent = nightPercent!!,
                                dayVolumePercent = dayVolumePercent,
                                nightVolumePercent = nightVolumePercent,
                                dayMediaVolumePercent = if (dayVolumePercent == current.dayVolumePercent)
                                    current.dayMediaVolumePercent else dayVolumePercent,
                                nightMediaVolumePercent = if (nightVolumePercent == current.nightVolumePercent)
                                    current.nightMediaVolumePercent else nightVolumePercent
                            )
                        )
                    } else {
                        android.widget.Toast.makeText(
                            context,
                            "Проверьте имя, время дня/ночи, громкость и яркость (0–100%)",
                            android.widget.Toast.LENGTH_LONG
                        ).show()
                    }
                }
            ) {
                Box(Modifier.fillMaxSize(), Alignment.Center) {
                    Text("×", color = Color.White, fontSize = 34.sp)
                }
            }
        }
        Column(
            modifier = Modifier.fillMaxWidth().weight(1f)
                .verticalScroll(rememberScrollState())
                .background(ClockTiles.Meter).padding(14.dp),
            verticalArrangement = Arrangement.spacedBy(10.dp)
        ) {
            FlatTile(
                modifier = Modifier.fillMaxWidth().height(58.dp),
                color = ClockTiles.Settings,
                onClick = onOpenChatGpt
            ) {
                Box(Modifier.fillMaxSize().padding(horizontal = 15.dp),
                    contentAlignment = Alignment.CenterStart) {
                    Text("↗  Открыть ChatGPT", color = Color.White,
                        fontSize = 19.sp, fontWeight = FontWeight.Medium)
                }
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text("Имя", color = Color.White, fontSize = 18.sp)
                OutlinedTextField(
                    value = name,
                    onValueChange = { name = it.take(32) },
                    modifier = Modifier.weight(1f),
                    singleLine = true,
                    label = { Text("Имя помощника / слово активации") },
                    isError = !nameValid,
                    textStyle = androidx.compose.ui.text.TextStyle(
                        color = Color.White, fontSize = 18.sp
                    )
                )
            }
            Text(
                "Имя сохраняется и используется как обращение для Vosk. " +
                    "Для распознавания нового имени оно должно присутствовать в словаре модели.",
                color = ClockTiles.Hint, fontSize = 12.sp
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(6.dp)
            ) {
                FlatTile(
                    modifier = Modifier.weight(1f).height(65.dp),
                    color = ClockTiles.Clock,
                    onClick = {
                        TimePickerDialog(context, { _, h, m -> dayStart = h * 60 + m },
                            dayStart / 60, dayStart % 60, true).show()
                    }
                ) {
                    Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.Center,
                        horizontalAlignment = Alignment.CenterHorizontally) {
                        Text("Начало дня", color = ClockTiles.Hint, fontSize = 15.sp)
                        Text(formatClockMinutes(dayStart), color = Color.White, fontSize = 24.sp)
                    }
                }
                FlatTile(
                    modifier = Modifier.weight(1f).height(65.dp),
                    color = ClockTiles.Status,
                    onClick = {
                        TimePickerDialog(context, { _, h, m -> nightStart = h * 60 + m },
                            nightStart / 60, nightStart % 60, true).show()
                    }
                ) {
                    Column(Modifier.fillMaxSize(), verticalArrangement = Arrangement.Center,
                        horizontalAlignment = Alignment.CenterHorizontally) {
                        Text("Начало ночи", color = ClockTiles.Hint, fontSize = 15.sp)
                        Text(formatClockMinutes(nightStart), color = Color.White, fontSize = 24.sp)
                    }
                }
            }
            if (!timeValid) Text(
                "Начало дня и ночи должно различаться",
                color = Color(0xFFFFB4A6), fontSize = 12.sp
            )
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                OutlinedTextField(
                    value = dayBrightness,
                    onValueChange = { value ->
                        if (value.length <= 3 && value.all { it.isDigit() }) dayBrightness = value
                    },
                    modifier = Modifier.weight(1f),
                    singleLine = true,
                    label = { Text("Яркость днём, %") },
                    isError = !dayValid,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    textStyle = androidx.compose.ui.text.TextStyle(color = Color.White, fontSize = 18.sp)
                )
                OutlinedTextField(
                    value = nightBrightness,
                    onValueChange = { value ->
                        if (value.length <= 3 && value.all { it.isDigit() }) nightBrightness = value
                    },
                    modifier = Modifier.weight(1f),
                    singleLine = true,
                    label = { Text("Яркость ночью, %") },
                    isError = !nightValid,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    textStyle = androidx.compose.ui.text.TextStyle(color = Color.White, fontSize = 18.sp)
                )
            }
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(12.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                OutlinedTextField(
                    value = dayVolume,
                    onValueChange = { value ->
                        if (value.length <= 3 && value.all { it.isDigit() }) dayVolume = value
                    },
                    modifier = Modifier.weight(1f), singleLine = true,
                    label = { Text("Громкость днём, %") },
                    placeholder = { Text("Не задана") },
                    isError = !dayVolumeValid,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    textStyle = androidx.compose.ui.text.TextStyle(color = Color.White, fontSize = 18.sp)
                )
                OutlinedTextField(
                    value = nightVolume,
                    onValueChange = { value ->
                        if (value.length <= 3 && value.all { it.isDigit() }) nightVolume = value
                    },
                    modifier = Modifier.weight(1f), singleLine = true,
                    label = { Text("Громкость ночью, %") },
                    placeholder = { Text("Не задана") },
                    isError = !nightVolumeValid,
                    keyboardOptions = KeyboardOptions(keyboardType = KeyboardType.Number),
                    textStyle = androidx.compose.ui.text.TextStyle(color = Color.White, fontSize = 18.sp)
                )
            }
            if (!canWriteBrightness) {
                FlatTile(
                    modifier = Modifier.fillMaxWidth().height(56.dp),
                    color = ClockTiles.Status,
                    onClick = onRequestBrightnessPermission
                ) {
                    Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                        Text("Разрешить изменение яркости экрана", color = Color.White, fontSize = 17.sp)
                    }
                }
            }
            Text(
                "Яркость (днём/ночью) теперь управляет и подсветкой телефона, " +
                    "и яркостью часов на чёрном экране. Для изменения подсветки требуется " +
                    "системное разрешение. Пустая громкость — не менять уровень, пока " +
                    "его не зададут. Все поля сохраняются по крестику ×.",
                color = ClockTiles.Hint, fontSize = 12.sp
            )
            Text("БУДИЛЬНИКИ", color = Color.White,
                fontSize = 19.sp, fontWeight = FontWeight.Bold,
                modifier = Modifier.padding(top = 12.dp))
            if (alarmItems.isEmpty()) {
                Text("Нет будильников", color = ClockTiles.Hint, fontSize = 17.sp)
            } else {
                alarmItems.forEach { alarm ->
                    Row(modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        Text(alarm.label(), modifier = Modifier.weight(1f),
                            color = Color.White, fontSize = 17.sp)
                        RedDeleteCircle(onClick = {
                            pendingDeletion = SettingsDeleteRequest("Будильник", alarm.id, alarm.label())
                        })
                    }
                }
            }
            Text("ЗАМЕТКИ", color = Color.White,
                fontSize = 19.sp, fontWeight = FontWeight.Bold,
                modifier = Modifier.padding(top = 12.dp))
            if (noteItems.isEmpty()) {
                Text("Нет заметок", color = ClockTiles.Hint, fontSize = 17.sp)
            } else {
                noteItems.forEach { note ->
                    Row(modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        Text(note.text, modifier = Modifier.weight(1f),
                            color = Color.White, fontSize = 17.sp)
                        RedDeleteCircle(onClick = {
                            pendingDeletion = SettingsDeleteRequest("Заметка", note.id, note.text)
                        })
                    }
                }
            }
            Text("НАПОМИНАНИЯ", color = Color.White,
                fontSize = 19.sp, fontWeight = FontWeight.Bold,
                modifier = Modifier.padding(top = 12.dp))
            if (reminderItems.isEmpty()) {
                Text("Нет напоминаний", color = ClockTiles.Hint, fontSize = 17.sp)
            } else {
                reminderItems.forEach { reminder ->
                    Row(
                        modifier = Modifier.fillMaxWidth().padding(vertical = 4.dp),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            val formattedAt = remember(reminder.deadlineMs) {
                                SimpleDateFormat("d MMMM, HH:mm", Locale("ru", "RU"))
                                    .format(Date(reminder.deadlineMs))
                            }
                            Text(formattedAt, color = ClockTiles.Hint, fontSize = 14.sp)
                            Text(reminder.text, color = Color.White,
                                fontSize = 17.sp, lineHeight = 21.sp)
                        }
                        RedDeleteCircle(onClick = {
                            pendingDeletion = SettingsDeleteRequest("Напоминание", reminder.id, reminder.text)
                        })
                    }
                }
            }
        }
    }
}

@Composable
private fun RedDeleteCircle(modifier: Modifier = Modifier, onClick: () -> Unit) {
    Box(
        modifier = modifier.size(34.dp).background(Color(0xFFD32F2F), CircleShape)
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center
    ) {
        Text("×", color = Color.White, fontSize = 26.sp,
            lineHeight = 28.sp, fontWeight = FontWeight.Bold)
    }
}

/** Exactly the same geometry, segment thresholds and colors as the OUT overlay. */
@Composable
private fun MicInputMeter(modifier: Modifier = Modifier) {
    val level = CassandraState.micInputLevel.floatValue
    val listening = CassandraState.isListening.value
    Column(
        modifier = modifier,
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.Center
    ) {
        Text("MIC", color = Color(0xFF879AAD), fontSize = 9.sp)
        Spacer(Modifier.height(5.dp))
        for (segment in 11 downTo 0) {
            val active = listening && level >= (segment + 0.5f) / 12f
            val tint = when {
                !active -> Color(0xFF263542)
                segment >= 10 -> Color(0xFFF26768)
                segment >= 8 -> Color(0xFFF4C76D)
                else -> Color(0xFF64D8A0)
            }
            Box(
                Modifier.width(15.dp).height(6.dp)
                    .background(tint, RoundedCornerShape(2.dp))
            )
            Spacer(Modifier.height(3.dp))
        }
        Text("dB", color = Color(0xFF879AAD), fontSize = 9.sp)
    }
}

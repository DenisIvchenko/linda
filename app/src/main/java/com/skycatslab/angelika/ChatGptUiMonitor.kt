package com.skycatslab.angelika

import android.accessibilityservice.AccessibilityService
import android.content.Context
import android.content.BroadcastReceiver
import android.content.IntentFilter
import android.content.pm.ApplicationInfo
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.AudioPlaybackConfiguration
import android.os.Build
import android.app.NotificationManager
import android.widget.Button
import android.graphics.Typeface
import android.text.SpannableStringBuilder
import android.text.Spanned
import android.text.style.AbsoluteSizeSpan
import android.os.SystemClock
import android.content.Intent
import android.graphics.Rect
import android.graphics.Color
import android.graphics.PixelFormat
import android.view.Gravity
import android.view.View
import android.view.MotionEvent
import android.view.ViewTreeObserver
import android.view.WindowManager
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.util.TypedValue
import android.graphics.drawable.GradientDrawable
import android.util.Log
import android.view.accessibility.AccessibilityEvent
import android.view.accessibility.AccessibilityNodeInfo
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Diagnostic only. Never clicks, transcribes audio, or launches ChatGPT. */
class ChatGptUiMonitor : AccessibilityService() {
    private var lastSnapshot = ""
    private var lastCapture = 0L
    @Volatile private var chatGptForeground = false
    @Volatile private var voiceObserved = false
    private var lastAutoClick = 0L
    private var greetingWaitLogged = false
    private var lastEndClick = 0L
    private var explicitEndClicked = false
    private var autoEndPending = false
    private var probeScheduled = false
    private var coverView: View? = null
    private val coverTimeout = Runnable { removeProbeCover("safety_timeout") }

    private fun showProbeCover(reason: String = "probe") {
        // A native ChatGPT handoff must never resurrect the old Please wait screen.
        if (ExitControl.isStopped(this) || coverView != null) return
        try {
            // Separate overlay opacity from text opacity: the background is
            // almost black, but the status label stays fully readable.
            val view = FrameLayout(this).apply {
                setBackgroundColor(Color.argb(242, 0, 0, 0))
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
                addView(TextView(this@ChatGptUiMonitor).apply {
                    text = "Please wait…"
                    setTextColor(Color.WHITE)
                    textSize = 22f
                    gravity = Gravity.CENTER
                    includeFontPadding = true
                }, FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT
                ))
            }
            val params = WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                    WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT
            ).apply { gravity = Gravity.TOP or Gravity.START }
            (getSystemService(Context.WINDOW_SERVICE) as WindowManager).addView(view, params)
            coverView = view
            mainHandler.removeCallbacks(coverTimeout)
            mainHandler.postDelayed(coverTimeout, 20_000L)
            MonitorLog.add(this, "VOICE_PROBE_COVER_SHOW alpha=0.95 reason=$reason")
        } catch (e: Exception) {
            MonitorLog.add(this, "VOICE_PROBE_COVER_FAILED reason=${e.javaClass.simpleName}")
        }
    }

    private fun removeProbeCover(reason: String) {
        mainHandler.removeCallbacks(coverTimeout)
        val view = coverView ?: return
        coverView = null
        runCatching {
            (getSystemService(Context.WINDOW_SERVICE) as WindowManager).removeViewImmediate(view)
        }
        MonitorLog.add(this, "VOICE_PROBE_COVER_HIDE reason=$reason")
    }
    // The header and OUT meter remain visible throughout startup.
    // Only the five right-side tiles change to the waiting tile until Voice is confirmed.
    private var voiceEndOverlay: View? = null
    // The two alternative children share ONLY the content region to the right of OUT.
    private var waitingTile: View? = null
    private var activeTilePanel: View? = null
    private var voiceEndButton: android.widget.Button? = null
    private var endButtonPending = false
    private var manualInactiveVerificationPending = false
    private var waitingForClockResume = false
    private var endTapAt = 0L
    private var overlayTouchDownAt = 0L
    private var overlayDrawLogged = false

    // The very same Visualizer(0) / dBFS / smoothing calculations as the
    // working clock meter. Only the *renderer* is a regular Android View,
    // because this panel belongs to AccessibilityService, not MainActivity.
    private var overlayOutputLevel: PlaybackOutputLevel? = null
    private var overlayOutputMeter: OverlayOutputMeter? = null

    // Autonomous no-ADB experiment: scan bounded sessions neighboring the
    // publicly visible active VOICE_COMMUNICATION recording session.
    private var autonomousOutputFinder: AutonomousVoiceOutputFinder? = null
    private val globalOutputCheck = Runnable {
        val source = overlayOutputLevel ?: return@Runnable
        if (!voiceObserved || voiceEndOverlay == null ||
            !ChatGptBridge.backgroundSessionActive(this)) return@Runnable
        if (source.isGlobalOutputVerified()) {
            MonitorLog.add(this, "OUTPUT_ZERO_PRIORITY result=usable scanner=skipped")
        } else {
            MonitorLog.add(this, "OUTPUT_ZERO_PRIORITY result=no_signal scanner=starting")
            startAutonomousOutputFinder()
        }
    }

    private fun startGlobalOutputCheck() {
        mainHandler.removeCallbacks(globalOutputCheck)
        // Give Visualizer(0) time to see actual playback, not merely a valid
        // (but permanently silent) effect. Do not start the 60s timer here.
        mainHandler.postDelayed(globalOutputCheck, 2500L)
        MonitorLog.add(this, "OUTPUT_ZERO_PRIORITY checking_session=0 waitMs=2500")
    }

    private fun startAutonomousOutputFinder() {
        if (autonomousOutputFinder != null || overlayOutputLevel == null) return
        if (overlayOutputLevel?.isGlobalOutputVerified() == true) {
            MonitorLog.add(this, "OUTPUT_SCAN_SKIPPED reason=global_session0_has_signal")
            return
        }
        // On-device lookup is part of the runtime flow; it does not require
        // Android Studio, adb, a Debug build, or fixed session IDs.
        val finder = AutonomousVoiceOutputFinder(applicationContext) { sessionId ->
            if (voiceObserved && voiceEndOverlay != null &&
                overlayOutputLevel?.isGlobalOutputVerified() != true &&
                ChatGptBridge.backgroundSessionActive(this@ChatGptUiMonitor)) {
                MonitorLog.add(this@ChatGptUiMonitor,
                    "OUTPUT_SCAN_ATTACH session=$sessionId target=overlay_out")
                overlayOutputLevel?.setDiagnosticAudioSession(sessionId)
            } else {
                MonitorLog.add(this@ChatGptUiMonitor,
                    "OUTPUT_SCAN_ATTACH_IGNORED session=$sessionId reason=voice_inactive")
            }
        }
        autonomousOutputFinder = finder
        finder.start()
    }

    private fun stopAutonomousOutputFinder() {
        autonomousOutputFinder?.stop()
        autonomousOutputFinder = null
    }

    // Keep the legacy debug broadcast action for observability only.
    // It must NEVER override the autonomous source selection, even before
    // the scanner has started its first sweep.
    private val diagAction = "com.skycatslab.lindaai.DIAG_AUDIO_SESSION"
    private var diagReceiverRegistered = false
    private var playbackCallbackRegistered = false
    private var lastRoutingLog: String? = null
    private val diagSessionReceiver = object : BroadcastReceiver() {
        override fun onReceive(context: Context?, intent: Intent?) {
            if (intent?.action != diagAction) return
            MonitorLog.add(this@ChatGptUiMonitor,
                "OUTPUT_AUTO_ADB_IGNORED reason=autonomous_only")
        }
    }
    private val playbackDiagnosticCallback = object : AudioManager.AudioPlaybackCallback() {
        override fun onPlaybackConfigChanged(configs: MutableList<AudioPlaybackConfiguration>) {
            if (voiceObserved) logPlaybackRouting("callback")
        }
    }

    private fun registerAudioSessionDiagnostics() {
        if ((applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) == 0) {
            MonitorLog.add(this, "OUTPUT_AUTO_DISABLED reason=release_build")
            return
        }
        if (!diagReceiverRegistered) {
            try {
                val filter = IntentFilter(diagAction)
                if (Build.VERSION.SDK_INT >= 33) {
                    registerReceiver(diagSessionReceiver, filter, Context.RECEIVER_EXPORTED)
                } else {
                    @Suppress("DEPRECATION")
                    registerReceiver(diagSessionReceiver, filter)
                }
                diagReceiverRegistered = true
                MonitorLog.add(this, "OUTPUT_AUTO_RECEIVER_READY action=$diagAction")
            } catch (error: Exception) {
                MonitorLog.add(this,
                    "OUTPUT_AUTO_RECEIVER_FAILED type=${error.javaClass.simpleName}")
            }
        }
        if (!playbackCallbackRegistered) {
            try {
                (getSystemService(Context.AUDIO_SERVICE) as AudioManager)
                    .registerAudioPlaybackCallback(playbackDiagnosticCallback, mainHandler)
                playbackCallbackRegistered = true
            } catch (error: Exception) {
                MonitorLog.add(this,
                    "OUTPUT_AUTO_PLAYBACK_CALLBACK_FAILED type=${error.javaClass.simpleName}")
            }
        }
    }

    private fun logPlaybackRouting(reason: String) {
        if ((applicationInfo.flags and ApplicationInfo.FLAG_DEBUGGABLE) == 0) return
        runCatching {
            val manager = getSystemService(Context.AUDIO_SERVICE) as AudioManager
            val usages = manager.activePlaybackConfigurations.map {
                "usage=${it.audioAttributes.usage}:content=${it.audioAttributes.contentType}"
            }
            val communication = if (Build.VERSION.SDK_INT >= 31) {
                manager.communicationDevice?.type?.toString() ?: "none"
            } else "api_below_31"
            val outputDevices = manager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
                .joinToString(",") { it.type.toString() }
            val summary = "mode=${manager.mode} commType=$communication " +
                "availableOutputTypes=$outputDevices playbackCount=${usages.size} " +
                "usages=${usages.joinToString("|")}"
            if (summary != lastRoutingLog) {
                lastRoutingLog = summary
                MonitorLog.add(this, "OUTPUT_AUTO_ROUTING reason=$reason $summary " +
                    "note=public_api_does_not_expose_foreign_session_id")
            }
        }.onFailure { error ->
            MonitorLog.add(this,
                "OUTPUT_AUTO_ROUTING_FAILED reason=$reason " +
                "type=${error.javaClass.simpleName}")
        }
    }

    private fun unregisterAudioSessionDiagnostics() {
        if (diagReceiverRegistered) {
            runCatching { unregisterReceiver(diagSessionReceiver) }
            diagReceiverRegistered = false
        }
        if (playbackCallbackRegistered) {
            runCatching {
                (getSystemService(Context.AUDIO_SERVICE) as AudioManager)
                    .unregisterAudioPlaybackCallback(playbackDiagnosticCallback)
            }
            playbackCallbackRegistered = false
        }
    }

    // Flat Metro-style tiles. The clock and timer are UI-only: Voice/session
    // control still belongs to the existing Accessibility state machine.
    private val tileGapDp = 3
    private fun dp(value: Int): Int = (value * resources.displayMetrics.density + .5f).toInt()
    private fun flatTile(color: Int): GradientDrawable = GradientDrawable().apply {
        shape = GradientDrawable.RECTANGLE
        setColor(color)
        cornerRadius = 0f
    }
    private val colorHeader = Color.rgb(21, 39, 55)
    private val colorClock = Color.rgb(15, 76, 109)
    private val colorSession = Color.rgb(45, 35, 76)
    private val colorMeter = Color.rgb(17, 42, 59)
    private val colorMicOn = Color.rgb(32, 78, 111)
    private val colorMicOff = Color.rgb(104, 72, 35)
    private val colorEnd = Color.rgb(148, 29, 46)
    private val colorNative = Color.rgb(27, 82, 110)
    private val colorStatusWaiting = Color.rgb(255, 205, 64) // Yellow: connecting / finishing
    private val colorStatusMicOff = Color.rgb(255, 90, 90)   // Red: microphone disabled
    private val colorStatusActive = Color.rgb(67, 231, 160) // Green: ChatGPT conversation active
    private var overlayClock: TextView? = null
    private var overlaySession: TextView? = null
    private var overlayStatus: TextView? = null
    private var overlayMicButton: Button? = null
    // End-tile countdown uses the existing PlaybackOutputLevel speech-inactivity watchdog.
    // No second timer or independent timeout is created.
    private fun endTileLabel(): CharSequence {
        // The title and the cross are always visible. Show the ENTIRE
        // automatic-end hint only during the final 30 seconds, not before.
        val label = SpannableStringBuilder("Завершить\nразговор\n✕")
        val crossIndex = label.length - 1
        label.setSpan(AbsoluteSizeSpan(27, true), crossIndex, label.length,
            Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
        val remainingMs = overlayOutputLevel?.remainingNoRedTimeoutMs()
        if (remainingMs != null && remainingMs < 30_000L) {
            val seconds = (remainingMs + 999L) / 1000L
            label.append("\nДо авто\nзавершения\n${seconds} сек")
        }
        return label
    }
    private fun updateEndTileCountdown() {
        val button = voiceEndButton ?: return
        if (!endButtonPending) button.text = endTileLabel()
    }
    private var knownMicMuted: Boolean? = null
    private var micChangePending = false
    private var micChangeDesired = false
    private var micChangeAt = 0L

    private val overlayClockUpdater = object : Runnable {
        override fun run() {
            val clock = overlayClock ?: return
            val now = System.currentTimeMillis()
            clock.text = SimpleDateFormat("HH:mm", Locale.getDefault()).format(Date(now))
            // Voice overlay remains stationary. OLED drift is only for the idle clock.
            clock.translationX = 0f
            clock.translationY = 0f
            mainHandler.postDelayed(this, 60_000L - now % 60_000L)
        }
    }
    private val overlaySessionUpdater = object : Runnable {
        override fun run() {
            val textView = overlaySession ?: return
            val durationSec = if (voiceObserved && activeVoiceSince > 0L)
                ((SystemClock.elapsedRealtime() - activeVoiceSince) / 1000L).coerceAtLeast(0L)
                else 0L
            val hours = durationSec / 3600L
            val minutes = (durationSec / 60L) % 60L
            val seconds = durationSec % 60L
            textView.text = String.format(Locale.US, "%02d:%02d:%02d", hours, minutes, seconds)
            updateEndTileCountdown()
            mainHandler.postDelayed(this, 1000L)
        }
    }
    private fun startOverlayClock() {
        mainHandler.removeCallbacks(overlayClockUpdater)
        mainHandler.removeCallbacks(overlaySessionUpdater)
        overlayClockUpdater.run()
        overlaySessionUpdater.run()
    }
    private fun stopOverlayClock() {
        mainHandler.removeCallbacks(overlayClockUpdater)
        mainHandler.removeCallbacks(overlaySessionUpdater)
        overlayClock = null
        overlaySession = null
        overlayStatus = null
    }

    private fun revealVoiceTiles() {
        // The existing Accessibility detector, not a timer or arbitrary text,
        // is authoritative for the transition to the configured assistant dialogue status.
        if (!voiceObserved || !confirmedInCurrentLaunch || voiceEndOverlay == null) return
        val waiting = waitingTile ?: return
        val tiles = activeTilePanel ?: return
        if (waiting.visibility != View.GONE) {
            waiting.visibility = View.GONE
            tiles.visibility = View.VISIBLE
            MonitorLog.add(this, "VOICE_OVERLAY_WAIT_FINISHED active_ui_confirmed=true")
        }
    }

    private fun refreshMicTile() {
        val button = overlayMicButton ?: return
        button.isEnabled = voiceObserved && !endButtonPending && !micChangePending
        button.text = when {
            !voiceObserved -> "🎙\nМикрофон\nожидание"
            micChangePending -> "🎙\nПереключаю…"
            knownMicMuted == true -> "🎙\nВключить\nмикрофон"
            knownMicMuted == false -> "🎙\nВыключить\nмикрофон"
            else -> "🎙\nМикрофон\nпроверка"
        }
        button.background = flatTile(if (knownMicMuted == true) colorMicOff else colorMicOn)
        overlayStatus?.apply {
            text = when {
                !voiceObserved -> "● Идёт подключение"
                endButtonPending -> "● Завершение"
                knownMicMuted == true -> "● Микрофон выключен"
                else -> "● ${AssistantClockSettingsStore.load(this@ChatGptUiMonitor).name} ведет диалог"
            }
            setTextColor(when {
                !voiceObserved || endButtonPending -> colorStatusWaiting
                knownMicMuted == true -> colorStatusMicOff
                else -> colorStatusActive
            })
        }
    }

    /** For our own overlay buttons; preserves the immediate UP->performClick fix. */
    private fun directTouchClick(): View.OnTouchListener {
        var pressed = false
        return View.OnTouchListener { view, event ->
            when (event.actionMasked) {
                MotionEvent.ACTION_DOWN -> { pressed = view.isEnabled; view.isPressed = pressed; true }
                MotionEvent.ACTION_MOVE -> {
                    view.isPressed = pressed && event.x >= 0f && event.x < view.width &&
                        event.y >= 0f && event.y < view.height
                    true
                }
                MotionEvent.ACTION_UP -> {
                    val click = pressed && view.isPressed && view.isEnabled
                    view.isPressed = false; pressed = false
                    if (click) view.performClick()
                    true
                }
                MotionEvent.ACTION_CANCEL -> { pressed = false; view.isPressed = false; true }
                else -> true
            }
        }
    }

    private fun makeTileButton(textLabel: String, color: Int): Button = Button(this).apply {
        text = textLabel
        textSize = 17f
        setTextColor(Color.WHITE)
        gravity = Gravity.CENTER
        setAllCaps(false)
        includeFontPadding = false
        setPadding(dp(3), dp(3), dp(3), dp(3))
        background = flatTile(color)
        setOnTouchListener(directTouchClick())
    }

    private fun requestMicToggle() {
        if (!voiceObserved || endButtonPending || micChangePending) return
        // Keep the UI honest: the state will only change when the real ChatGPT
        // button with its current Russian contentDescription is observed.
        val root = timedAccessibility("mic.rootInActiveWindow") { rootInActiveWindow }
        if (root?.packageName?.toString() != TARGET) {
            MonitorLog.add(this, "VOICE_MIC_CLICK failure=no_chatgpt_root")
            return
        }
        val controls = controlsIn(root, forceDiscovery = false)
        val target = controls.mic
        val observedMuted = controls.muted
        if (target == null || observedMuted == null) {
            knownMicMuted = null
            refreshMicTile()
            MonitorLog.add(this, "VOICE_MIC_CLICK failure=control_not_found cached_lookup=true")
            return
        }
        var clickable = target
        repeat(4) { if (clickable?.isClickable == false) clickable = clickable?.parent }
        micChangeDesired = !observedMuted
        micChangePending = true
        micChangeAt = SystemClock.elapsedRealtime()
        knownMicMuted = observedMuted
        refreshMicTile()
        val clicked = clickable?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true
        MonitorLog.add(this, "VOICE_MIC_CLICK success=$clicked requestedMuted=$micChangeDesired")
        if (!clicked) {
            micChangePending = false
            refreshMicTile()
            return
        }
        // Read back the real UI, not just the ACTION_CLICK return value.
        mainHandler.postDelayed({ if (voiceObserved && micChangePending) detectVoiceState() }, 350L)
        mainHandler.postDelayed({ if (voiceObserved && micChangePending) detectVoiceState() }, 1800L)
        mainHandler.postDelayed({
            if (micChangePending && SystemClock.elapsedRealtime() - micChangeAt >= 2900L) {
                micChangePending = false
                MonitorLog.add(this, "VOICE_MIC_CONFIRM_TIMEOUT")
                refreshMicTile()
            }
        }, 3100L)
    }

    /**
     * Explicit handoff to the normal ChatGPT app (e.g. to edit its settings).
     * This is NOT an End Voice request and must never navigate to our clock.
     * Cassandra stops its own background work; ChatGPT remains untouched.
     * A later manual app launch enables Cassandra again via MainActivity.onCreate().
     */
    private fun openNativeChatGpt() {
        if (!voiceObserved || endButtonPending || ExitControl.isStopped(this)) return
        MonitorLog.add(this, "VOICE_NATIVE_HANDOFF_START keep_chatgpt_foreground=true")

        // Set the exit gate FIRST. Delayed Accessibility callbacks (including
        // automatic voice-end detection) must not reopen MainActivity.
        ExitControl.setStopped(this, true)
        cancelClockReturn("native_chatgpt_handoff")
        returnToClockRequested = false
        waitingForClockResume = false
        leavingVoice = false
        autoEndPending = false
        explicitEndClicked = false
        micChangePending = false
        probeScheduled = false
        ChatGptBridge.clearProbe(this)
        ChatGptBridge.clearEndRequest(this)
        ChatGptBridge.clearVoiceRequest(this)
        // Clear OUR bookkeeping, not the actual ChatGPT Voice session.
        ChatGptBridge.setBackgroundSession(this, false)
        removeProbeCover("native_chatgpt_handoff")
        removeVoiceEndOverlay("native_chatgpt_handoff")
        voiceObserved = false
        confirmedInCurrentLaunch = false
        activeVoiceSince = 0L
        knownMicMuted = null

        // The Vosk service is already paused while ChatGPT owns the mic.
        // Stop it completely; do not restart recognition while the user is
        // editing ChatGPT settings or continuing to talk directly to ChatGPT.
        if (CassandraState.serviceActive.value) {
            try {
                startService(Intent(this, CassandraListeningService::class.java).setAction(
                    CassandraListeningService.ACTION_STOP_ALL))
                MonitorLog.add(this, "VOICE_NATIVE_HANDOFF_VOSK_STOP_REQUESTED")
            } catch (e: Exception) {
                MonitorLog.add(this, "VOICE_NATIVE_HANDOFF_VOSK_STOP_ERROR ${e.javaClass.simpleName}")
                // Safety fallback when the command cannot be delivered.
                stopService(Intent(this, CassandraListeningService::class.java))
            }
        }

        // Finish ONLY our MainActivity. Finishing an entire Android task could
        // close ChatGPT as well on devices where both Activities share a task.
        // MainActivity.finish() cannot affect the separate ChatGPT Activity.
        MainActivity.finishClockForNativeChatGpt()
        MonitorLog.add(this, "VOICE_NATIVE_HANDOFF_COMPLETE auto_return=false")
    }

    // Clean up notifications left by an older version of the native-view feature.
    private fun hideRestoreNotification() {
        (getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager).cancel(22111)
    }

    /** Reuse the existing 60s speech-inactivity check without bringing ChatGPT forward. */
    private fun requestOverlayNoRedTimeout() {
        if (ExitControl.isStopped(this) || !chatGptForeground || !voiceObserved ||
            !confirmedInCurrentLaunch || ChatGptBridge.endRequested(this) ||
            waitingForClockResume) {
            MonitorLog.add(this, "VOICE_TIMEOUT_OVERLAY_SKIPPED state_not_active")
            return
        }
        if (!ChatGptBridge.requestProbe(this, "NO_RED_TIMEOUT")) {
            MonitorLog.add(this, "VOICE_TIMEOUT_OVERLAY_SKIPPED probe_pending_or_unverified")
            return
        }
        MonitorLog.add(this, "VOICE_TIMEOUT_OVERLAY_PROBE_REQUESTED")
        // detectVoiceState() already performs two UI checks and invokes the
        // existing verified End-button path only when Voice is still active.
        mainHandler.post {
            if (!ExitControl.isStopped(this) && chatGptForeground &&
                ChatGptBridge.probeRequested(this)) detectVoiceState()
        }
    }

    private val overlayMeterUpdater = object : Runnable {
        override fun run() {
            val source = overlayOutputLevel ?: return
            val panel = overlayOutputMeter ?: return
            panel.update(source.displayLevel.floatValue, source.state.value)
            mainHandler.postDelayed(this, 50L)
        }
    }

    private fun startOverlayOutputMeter() {
        if (voiceEndOverlay == null || overlayOutputMeter == null) return
        // Reuse the same audio sampling instance if the user temporarily hid
        // the panel to see the native ChatGPT UI. Its 60s clock must continue.
        val existing = overlayOutputLevel
        if (existing != null) {
            mainHandler.removeCallbacks(overlayMeterUpdater)
            mainHandler.post(overlayMeterUpdater)
            MonitorLog.add(this, "OVERLAY_OUTPUT_METER_REBOUND state=${existing.state.value}")
            if (existing.isGlobalOutputVerified()) {
                mainHandler.removeCallbacks(globalOutputCheck)
            } else if (autonomousOutputFinder == null) {
                startGlobalOutputCheck()
            }
            return
        }
        // Measurement and levels remain from the original PlaybackOutputLevel.
        val source = PlaybackOutputLevel(
            applicationContext,
            allowUiProbes = false,
            onNoRedTimeout = { requestOverlayNoRedTimeout() },
            onGlobalOutputVerified = {
                mainHandler.removeCallbacks(globalOutputCheck)
                stopAutonomousOutputFinder()
                MonitorLog.add(this, "OUTPUT_ZERO_PRIORITY result=verified source=0")
            }
        )
        overlayOutputLevel = source
        source.start()
        mainHandler.removeCallbacks(overlayMeterUpdater)
        mainHandler.post(overlayMeterUpdater)
        MonitorLog.add(this, "OVERLAY_OUTPUT_METER_STARTED source=PlaybackOutputLevel state=${source.state.value}")
        startGlobalOutputCheck()
    }

    private fun stopOverlayOutputMeter() {
        mainHandler.removeCallbacks(globalOutputCheck)
        stopAutonomousOutputFinder()
        mainHandler.removeCallbacks(overlayMeterUpdater)
        val source = overlayOutputLevel
        overlayOutputLevel = null
        source?.stop()
        overlayOutputMeter?.update(0f, PlaybackOutputLevel.State.IDLE)
    }

    // The same 12-segment palette and dp/sp sizes as
    // MainActivity.PlaybackOutputMeter. No duplicate audio analysis.
    private class OverlayOutputMeter(context: Context) : LinearLayout(context) {
        private val density = resources.displayMetrics.density
        private fun dp(value: Int) = (value * density + 0.5f).toInt()
        private val segmentBackgrounds = Array(12) {
            GradientDrawable().apply {
                setColor(Color.rgb(38, 53, 66)) // inactive #263542
                cornerRadius = dp(2).toFloat()
            }
        }
        private val segmentColors = IntArray(12) { Color.rgb(38, 53, 66) }
        private val stateLabel = TextView(context).apply {
            setTextSize(TypedValue.COMPLEX_UNIT_SP, 9f)
            setTextColor(Color.rgb(135, 154, 173)) // #879AAD
            gravity = Gravity.CENTER
            text = "dB"
        }

        init {
            orientation = VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            isClickable = false
            importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO

            addView(TextView(context).apply {
                text = "OUT"
                setTextSize(TypedValue.COMPLEX_UNIT_SP, 9f)
                setTextColor(Color.rgb(135, 154, 173))
                gravity = Gravity.CENTER
            }, LinearLayout.LayoutParams(dp(24), LinearLayout.LayoutParams.WRAP_CONTENT))
            addView(View(context), LinearLayout.LayoutParams(1, dp(5)))
            // High/RED segments at top, low/GREEN segments at bottom.
            for (segment in 11 downTo 0) {
                addView(View(context).apply {
                    background = segmentBackgrounds[segment]
                }, LinearLayout.LayoutParams(dp(15), dp(6)))
                addView(View(context), LinearLayout.LayoutParams(1, dp(3)))
            }
            addView(stateLabel, LinearLayout.LayoutParams(dp(24), LinearLayout.LayoutParams.WRAP_CONTENT))
        }

        fun update(level: Float, state: PlaybackOutputLevel.State) {
            for (segment in 11 downTo 0) {
                val active = state == PlaybackOutputLevel.State.ACTIVE &&
                    level >= (segment + 0.5f) / 12f
                val tint = when {
                    !active -> Color.rgb(38, 53, 66)  // #263542
                    segment >= 10 -> Color.rgb(242, 103, 104) // #F26768
                    segment >= 8 -> Color.rgb(244, 199, 109)  // #F4C76D
                    else -> Color.rgb(100, 216, 160)          // #64D8A0
                }
                if (segmentColors[segment] != tint) {
                    segmentColors[segment] = tint
                    segmentBackgrounds[segment].setColor(tint)
                }
            }
            val label = if (state == PlaybackOutputLevel.State.UNAVAILABLE) "—" else "dB"
            if (stateLabel.text.toString() != label) stateLabel.text = label
        }
    }

    // When Voice is already confirmed, ChatGPT can emit a continuous stream of
    // TYPE_WINDOW_CONTENT_CHANGED events. The previous implementation scanned up
    // to 350 Accessibility nodes on EACH event on the main/UI thread.
    // Continue to recognize ChatGPT ending on its own, but no more than once
    // every 5 seconds during an otherwise stable active conversation.
    private var lastTransitionVoiceScanAt = 0L
    private var transitionScanScheduled = false
    private val transitionScanDelayMs = 320L
    private val delayedTransitionScan = Runnable {
        transitionScanScheduled = false
        if (!ExitControl.isStopped(this) && chatGptForeground) {
            lastTransitionVoiceScanAt = SystemClock.elapsedRealtime()
            detectVoiceState()
        }
    }
    private var lastStableVoiceScanAt = 0L
    private var stableVoiceEventsSkipped = 0
    private val stableVoiceScanIntervalMs = 5_000L

    private fun isStableVoiceWithoutPendingCommand(): Boolean =
        voiceObserved && confirmedInCurrentLaunch &&
            !ChatGptBridge.voiceLaunchRequested(this) &&
            !ChatGptBridge.endRequested(this) &&
            !ChatGptBridge.probeRequested(this)

    private fun shouldDetectVoiceState(eventType: Int): Boolean {
        if (!isStableVoiceWithoutPendingCommand()) {
            // Startup/exit events can flood the Galaxy S8 main thread while
            // ChatGPT is rebuilding its Compose tree. Inspect immediately, but
            // coalesce subsequent events and guarantee one deferred inspection.
            lastStableVoiceScanAt = 0L
            stableVoiceEventsSkipped = 0
            val now = SystemClock.elapsedRealtime()
            val elapsed = now - lastTransitionVoiceScanAt
            if (elapsed >= transitionScanDelayMs) {
                mainHandler.removeCallbacks(delayedTransitionScan)
                transitionScanScheduled = false
                lastTransitionVoiceScanAt = now
                return true
            }
            if (!transitionScanScheduled) {
                transitionScanScheduled = true
                mainHandler.postDelayed(delayedTransitionScan, transitionScanDelayMs - elapsed)
            }
            return false
        }
        val now = SystemClock.elapsedRealtime()
        // A window-state transition is important even if the last check was recent.
        val check = eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED ||
            ((eventType == AccessibilityEvent.TYPE_WINDOW_CONTENT_CHANGED ||
                eventType == AccessibilityEvent.TYPE_WINDOWS_CHANGED) &&
                now - lastStableVoiceScanAt >= stableVoiceScanIntervalMs)
        if (check) {
            if (stableVoiceEventsSkipped > 0) {
                MonitorLog.add(this, "A11Y_SCAN_THROTTLED skipped=$stableVoiceEventsSkipped " +
                    "intervalMs=$stableVoiceScanIntervalMs")
            }
            stableVoiceEventsSkipped = 0
            lastStableVoiceScanAt = now
        } else {
            stableVoiceEventsSkipped++
        }
        return check
    }


    // Duration probes do not alter state. Log only slow synchronous work on the UI thread.
    // The 80 ms threshold catches expensive Accessibility IPC/tree scans without flooding logcat.
    private inline fun <T> timedAccessibility(phase: String, action: () -> T): T {
        val started = SystemClock.uptimeMillis()
        try {
            return action()
        } finally {
            val duration = SystemClock.uptimeMillis() - started
            if (duration >= 80L) {
                MonitorLog.add(this, "A11Y_SLOW phase=$phase durationMs=$duration " +
                    "thread=${Thread.currentThread().name}")
            }
        }
    }

    // Diagnostic: MotionEvent.eventTime uses uptimeMillis, elapsedRealtime uses another clock.
    // Keep both clocks separate; the event dispatch age is uptime - eventTime.
    private fun traceOverlayTouch(message: String) {
        MonitorLog.add(this, "OVERLAY_TOUCH_DIAG $message " +
            "uptimeMs=${SystemClock.uptimeMillis()} elapsedMs=${SystemClock.elapsedRealtime()} " +
            "thread=${Thread.currentThread().name}")
    }

    private fun showVoiceEndOverlay() {
        if (voiceEndOverlay != null || ExitControl.isStopped(this)) return
        try {
            val button = android.widget.Button(this).apply {
                text = endTileLabel()
                textSize = 17f // Same size as the microphone tile.
                setAllCaps(false)
                gravity = Gravity.CENTER
                includeFontPadding = false
                setPadding(dp(3), dp(3), dp(3), dp(3))
                setTextColor(Color.WHITE)
                background = flatTile(colorEnd)
                setOnTouchListener { view, event ->
                    // Consume the touch sequence and call performClick synchronously on UP.
                    // With the default Button dispatch we observed a 17.2 s gap from UP to
                    // onClick despite prompt delivery of both MotionEvents. Keep the same
                    // OnClickListener (also used for accessibility/programmatic clicks).
                    when (event.actionMasked) {
                        MotionEvent.ACTION_DOWN -> {
                            overlayTouchDownAt = SystemClock.uptimeMillis()
                            traceOverlayTouch("DOWN eventAgeMs=${SystemClock.uptimeMillis() - event.eventTime} " +
                                "pending=$endButtonPending enabled=$isEnabled")
                            isPressed = !endButtonPending && isEnabled
                            true
                        }
                        MotionEvent.ACTION_MOVE -> {
                            isPressed = !endButtonPending && isEnabled &&
                                event.x >= 0f && event.x < width &&
                                event.y >= 0f && event.y < height
                            true
                        }
                        MotionEvent.ACTION_UP -> {
                            val shouldClick = isPressed && !endButtonPending && isEnabled
                            isPressed = false
                            traceOverlayTouch("UP sinceDownMs=${SystemClock.uptimeMillis() - overlayTouchDownAt} " +
                                "eventAgeMs=${SystemClock.uptimeMillis() - event.eventTime} " +
                                "directClick=$shouldClick")
                            if (shouldClick) {
                                traceOverlayTouch("UP_DIRECT_PERFORM_CLICK")
                                view.performClick()
                            }
                            true
                        }
                        MotionEvent.ACTION_CANCEL -> {
                            isPressed = false
                            traceOverlayTouch("CANCEL")
                            true
                        }
                        else -> true
                    }
                }
                setOnClickListener {
                    traceOverlayTouch("CLICK_ENTER sinceDownMs=${SystemClock.uptimeMillis() - overlayTouchDownAt} " +
                        "pending=$endButtonPending")
                    if (endButtonPending) return@setOnClickListener
                    endButtonPending = true
                    endTapAt = SystemClock.elapsedRealtime()
                    overlayDrawLogged = false
                    isEnabled = false
                    refreshMicTile()
                    background = flatTile(Color.DKGRAY)
                    text = "⌛\nЗавершаю…"
                    traceOverlayTouch("STATE_CHANGED sinceClickMs=${SystemClock.elapsedRealtime() - endTapAt} " +
                        "enabled=$isEnabled bg=DKGRAY text=$text")
                    // The next pre-draw proves the button had a chance to render.
                    val observer = viewTreeObserver
                    val listener = object : ViewTreeObserver.OnPreDrawListener {
                        override fun onPreDraw(): Boolean {
                            if (!overlayDrawLogged) {
                                overlayDrawLogged = true
                                traceOverlayTouch("BUTTON_PREDRAW sinceClickMs=${SystemClock.elapsedRealtime() - endTapAt}")
                                if (viewTreeObserver.isAlive) viewTreeObserver.removeOnPreDrawListener(this)
                            }
                            return true
                        }
                    }
                    if (observer.isAlive) observer.addOnPreDrawListener(listener)
                    postOnAnimation {
                        traceOverlayTouch("NEXT_FRAME_CALLBACK sinceClickMs=${SystemClock.elapsedRealtime() - endTapAt}")
                    }
                    post {
                        traceOverlayTouch("MAIN_QUEUE_CALLBACK sinceClickMs=${SystemClock.elapsedRealtime() - endTapAt}")
                    }
                    MonitorLog.add(this@ChatGptUiMonitor, "VOICE_OVERLAY_END_PRESSED elapsedMs=$endTapAt overlay_kept=true")
                    // Keep the SAME overlay visible while the existing ChatGPT
                    // Accessibility click and confirmation are in progress.
                    ChatGptBridge.clearProbe(this@ChatGptUiMonitor)
                    probeScheduled = false
                    manualInactiveVerificationPending = false
                    ChatGptBridge.requestEnd(this@ChatGptUiMonitor)
                    MonitorLog.add(this@ChatGptUiMonitor, "END_REQUEST_POSTED sinceTapMs=${SystemClock.elapsedRealtime() - endTapAt}")
                    val currentTap = endTapAt
                    // Never leave the red End button grey forever if ChatGPT's
                    // Accessibility tree is temporarily absent or ambiguous.
                    mainHandler.postDelayed({
                        if (endButtonPending && endTapAt == currentTap &&
                            !waitingForClockResume && voiceEndOverlay != null) {
                            restoreEndButtonForRetry("unverified_after_8s")
                        }
                    }, 8_000L)
                    mainHandler.post { detectVoiceState() }
                }
            }
            val landscape = resources.displayMetrics.widthPixels >= resources.displayMetrics.heightPixels
            val gap = dp(tileGapDp)
            val panel = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                setBackgroundColor(Color.rgb(6, 12, 20))
                setPadding(gap, gap, gap, gap)
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO_HIDE_DESCENDANTS
            }
            val header = FrameLayout(this).apply { background = flatTile(colorHeader) }
            val brand = TextView(this).apply {
                text = AssistantClockSettingsStore.load(this@ChatGptUiMonitor).name.uppercase(Locale.getDefault())
                setTextColor(Color.WHITE)
                textSize = if (landscape) 27f else 22f
                setTypeface(Typeface.DEFAULT, Typeface.BOLD)
                gravity = Gravity.CENTER_VERTICAL
            }
            header.addView(brand, FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
                Gravity.START or Gravity.CENTER_VERTICAL
            ).apply { leftMargin = dp(16) })
            val status = TextView(this).apply {
                textSize = if (landscape) 15f else 11f
                setTextColor(colorStatusWaiting)
                gravity = Gravity.CENTER_VERTICAL or Gravity.END
                text = "● Идёт подключение"
                maxLines = 1
            }
            header.addView(status, FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT,
                FrameLayout.LayoutParams.MATCH_PARENT,
                Gravity.END or Gravity.CENTER_VERTICAL
            ).apply { rightMargin = dp(13) })
            overlayStatus = status
            panel.addView(header, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, dp(if (landscape) 58 else 60)
            ).apply { bottomMargin = gap })

            val meter = OverlayOutputMeter(this)
            val meterTile = FrameLayout(this).apply { background = flatTile(colorMeter) }
            meterTile.addView(meter, FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.CENTER
            ))
            // Three-tile voice panel: large fixed clock with elapsed time on the left,
            // microphone and End controls in a vertical column on the right.
            val clockTile = FrameLayout(this).apply { background = flatTile(colorClock) }
            val clockLabel = TextView(this).apply {
                text = "ВРЕМЯ"
                textSize = 12f
                setTextColor(Color.rgb(187, 217, 237))
            }
            clockTile.addView(clockLabel, FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.WRAP_CONTENT, FrameLayout.LayoutParams.WRAP_CONTENT,
                Gravity.TOP or Gravity.START
            ).apply { topMargin = dp(11); leftMargin = dp(14) })
            val clockAndDuration = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
                gravity = Gravity.CENTER
                setPadding(0, dp(25), 0, dp(12))
            }
            val clock = object : TextView(this) {
                override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
                    super.onSizeChanged(w, h, oldw, oldh)
                    if (w <= 0 || h <= 0) return
                    // Text area itself occupies 80% of the clock tile.
                    // Fit the widest HH:mm (monospace) to that actual area,
                    // rather than relying on an arbitrary sp size/autosize cap.
                    val sample = "88:88"
                    val probeSizePx = 100f
                    val original = paint.textSize
                    paint.textSize = probeSizePx
                    val sampleWidth = paint.measureText(sample)
                    val metrics = paint.fontMetrics
                    val sampleHeight = metrics.descent - metrics.ascent
                    paint.textSize = original
                    if (sampleWidth > 0f && sampleHeight > 0f) {
                        val byWidth = probeSizePx * w.toFloat() * 0.99f / sampleWidth
                        val byHeight = probeSizePx * h.toFloat() * 0.86f / sampleHeight
                        setTextSize(TypedValue.COMPLEX_UNIT_PX, minOf(byWidth, byHeight))
                    }
                }
            }.apply {
                setTextColor(Color.WHITE)
                typeface = Typeface.MONOSPACE
                gravity = Gravity.CENTER
                includeFontPadding = false
                maxLines = 1
                isClickable = false
                importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
            }
            // Reserve ten percent of the clock tile at each side.
            // The time itself receives the central 80%, independently of the
            // narrower action buttons and of changes in screen orientation.
            val clockWidthRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
            }
            clockWidthRow.addView(View(this), LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.MATCH_PARENT, 1f))
            clockWidthRow.addView(clock, LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.MATCH_PARENT, 8f))
            clockWidthRow.addView(View(this), LinearLayout.LayoutParams(0,
                LinearLayout.LayoutParams.MATCH_PARENT, 1f))
            clockAndDuration.addView(clockWidthRow, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f
            ))
            val session = TextView(this).apply {
                text = "00:00:00"
                textSize = if (landscape) 28f else 23f
                setAutoSizeTextTypeUniformWithConfiguration(16, 32, 1, TypedValue.COMPLEX_UNIT_SP)
                setTextColor(Color.rgb(212, 231, 245))
                typeface = Typeface.MONOSPACE
                gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
                includeFontPadding = false
                maxLines = 1
            }
            val sessionLabel = TextView(this).apply {
                text = "Время разговора"
                textSize = if (landscape) 18f else 15f
                setTextColor(Color.rgb(212, 231, 245))
                gravity = Gravity.CENTER
                includeFontPadding = false
                maxLines = 1
                setAutoSizeTextTypeUniformWithConfiguration(11, 18, 1,
                    TypedValue.COMPLEX_UNIT_SP)
            }
            clockAndDuration.addView(sessionLabel, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(if (landscape) 27 else 22)
            ))
            clockAndDuration.addView(session, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT,
                dp(if (landscape) 44 else 38)
            ))
            clockTile.addView(clockAndDuration, FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT, FrameLayout.LayoutParams.MATCH_PARENT
            ))
            val micButton = makeTileButton("🎙\nМикрофон\nожидание", colorMicOn).apply {
                setOnClickListener { requestMicToggle() }
            }
            // Preserve the common header and OUT meter during connection. Replace
            // ONLY the five tiles to the right of OUT with a single dark waiting tile.
            val contentRow = LinearLayout(this).apply {
                orientation = LinearLayout.HORIZONTAL
            }
            contentRow.addView(meterTile, LinearLayout.LayoutParams(
                dp(if (landscape) 88 else 72),
                LinearLayout.LayoutParams.MATCH_PARENT
            ).apply { rightMargin = gap })

            val right = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
            }
            val actions = LinearLayout(this).apply {
                orientation = LinearLayout.VERTICAL
            }
            actions.addView(micButton, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f
            ).apply { bottomMargin = gap })
            actions.addView(button, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f
            ))
            right.orientation = LinearLayout.HORIZONTAL
            right.addView(clockTile, LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.MATCH_PARENT,
                if (landscape) 2.65f else 2.15f
            ).apply { rightMargin = gap })
            right.addView(actions, LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.MATCH_PARENT, 0.85f
            ))
            val wait = FrameLayout(this).apply {
                background = flatTile(colorHeader)
                addView(TextView(this@ChatGptUiMonitor).apply {
                    text = "Please wait"
                    textSize = if (landscape) 34f else 29f
                    setTextColor(Color.WHITE)
                    setTypeface(Typeface.DEFAULT, Typeface.NORMAL)
                    gravity = Gravity.CENTER
                    includeFontPadding = false
                }, FrameLayout.LayoutParams(
                    FrameLayout.LayoutParams.MATCH_PARENT,
                    FrameLayout.LayoutParams.MATCH_PARENT
                ))
            }
            val rightRegion = FrameLayout(this)
            rightRegion.addView(right, FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            ))
            rightRegion.addView(wait, FrameLayout.LayoutParams(
                FrameLayout.LayoutParams.MATCH_PARENT,
                FrameLayout.LayoutParams.MATCH_PARENT
            ))
            right.visibility = if (voiceObserved && confirmedInCurrentLaunch) View.VISIBLE else View.GONE
            wait.visibility = if (voiceObserved && confirmedInCurrentLaunch) View.GONE else View.VISIBLE
            contentRow.addView(rightRegion, LinearLayout.LayoutParams(
                0, LinearLayout.LayoutParams.MATCH_PARENT, 1f
            ))
            panel.addView(contentRow, LinearLayout.LayoutParams(
                LinearLayout.LayoutParams.MATCH_PARENT, 0, 1f
            ))
            val params = WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.TYPE_ACCESSIBILITY_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT
            ).apply { gravity = Gravity.TOP or Gravity.START }
            (getSystemService(Context.WINDOW_SERVICE) as WindowManager).addView(panel, params)
            voiceEndOverlay = panel
            waitingTile = wait
            activeTilePanel = right
            voiceEndButton = button
            updateEndTileCountdown()
            overlayMicButton = micButton
            overlayOutputMeter = meter
            overlayClock = clock
            overlaySession = session
            startOverlayClock()
            endButtonPending = false
            waitingForClockResume = false
            refreshMicTile()
            if (voiceObserved) startOverlayOutputMeter()
            startUiWatchdog()
            MonitorLog.add(this, "VOICE_END_OVERLAY_SHOWN phase=pre_chatgpt_launch_or_active tiles=clock_mic_end")
        } catch (e: Exception) {
            MonitorLog.add(this, "VOICE_END_OVERLAY_FAILED ${e.javaClass.simpleName}: ${e.message}")
        }
    }

    private fun removeVoiceEndOverlay(reason: String) {
        hideRestoreNotification()
        val overlay = voiceEndOverlay
        if (overlay == null) {
            stopOverlayOutputMeter()
            return
        }
        stopUiWatchdog()
        stopOverlayClock()
        stopOverlayOutputMeter()
        overlayOutputMeter = null
        overlayMicButton = null
        waitingTile = null
        activeTilePanel = null
        voiceEndOverlay = null
        voiceEndButton = null
        endButtonPending = false
        manualInactiveVerificationPending = false
        runCatching { (getSystemService(Context.WINDOW_SERVICE) as WindowManager).removeViewImmediate(overlay) }
        MonitorLog.add(this, "VOICE_END_OVERLAY_HIDDEN reason=$reason")
    }

    private val mainHandler = android.os.Handler(android.os.Looper.getMainLooper())
    // A watchdog on a SEPARATE thread can sample the main thread even when
    // Accessibility callbacks or view traversal have stopped its message queue.
    private val uiWatchdogThread = android.os.HandlerThread("AngelikaUiWatchdog").apply { start() }
    private val uiWatchdogHandler = android.os.Handler(uiWatchdogThread.looper)
    private val uiWatchdogGeneration = java.util.concurrent.atomic.AtomicInteger(0)

    private fun startUiWatchdog() {
        val generation = uiWatchdogGeneration.incrementAndGet()
        val awaitingMainSince = java.util.concurrent.atomic.AtomicLong(0L)
        val tick = object : Runnable {
            var lastStackSampleAt = 0L
            override fun run() {
                if (uiWatchdogGeneration.get() != generation) return
                val now = SystemClock.uptimeMillis()
                val pendingSince = awaitingMainSince.get()
                if (pendingSince == 0L) {
                    awaitingMainSince.set(now)
                    mainHandler.post {
                        val sentAt = awaitingMainSince.getAndSet(0L)
                        if (sentAt != 0L && uiWatchdogGeneration.get() == generation) {
                            val delay = SystemClock.uptimeMillis() - sentAt
                            if (delay >= 250L) {
                                MonitorLog.add(this@ChatGptUiMonitor,
                                    "UI_WATCHDOG_MAIN_ACK delayMs=$delay")
                            }
                        }
                    }
                } else if (now - pendingSince >= 800L && now - lastStackSampleAt >= 2000L) {
                    lastStackSampleAt = now
                    val stack = runCatching {
                        android.os.Looper.getMainLooper().thread.stackTrace
                            .take(16).joinToString(" | ") { it.toString() }
                    }.getOrElse { "stack_unavailable_${it.javaClass.simpleName}" }
                    MonitorLog.add(this@ChatGptUiMonitor,
                        "UI_WATCHDOG_BLOCKED delayMs=${now - pendingSince} mainStack=$stack")
                }
                uiWatchdogHandler.postDelayed(this, 500L)
            }
        }
        uiWatchdogHandler.post(tick)
    }

    private fun stopUiWatchdog() {
        uiWatchdogGeneration.incrementAndGet()
    }
    // The return timer must not depend on Accessibility callbacks or verbose logging
    // running on the main/UI thread.
    private val returnThread = android.os.HandlerThread("AngelikaClockReturn").apply { start() }
    private val returnHandler = android.os.Handler(returnThread.looper)
    private var leavingVoice = false
    // A voice UI must be observed in THIS launch before its disappearance counts as an ending.
    @Volatile private var confirmedInCurrentLaunch = false
    // Bounded microphone handoff: if Voice never confirms, return to our dashboard.
    private val voiceLaunchTimeoutGeneration = java.util.concurrent.atomic.AtomicInteger(0)
    private val voiceLaunchTimeoutMs = 12_000L

    private fun startVoiceLaunchTimeout() {
        val generation = voiceLaunchTimeoutGeneration.incrementAndGet()
        val startedAt = SystemClock.elapsedRealtime()
        MonitorLog.add(this, "VOICE_LAUNCH_TIMEOUT_ARMED timeoutMs=$voiceLaunchTimeoutMs generation=$generation")
        returnHandler.postDelayed({
            if (generation != voiceLaunchTimeoutGeneration.get() ||
                ExitControl.isStopped(this) || confirmedInCurrentLaunch ||
                ChatGptBridge.backgroundSessionActive(this)) return@postDelayed
            MonitorLog.add(this, "VOICE_LAUNCH_TIMEOUT elapsedMs=${SystemClock.elapsedRealtime() - startedAt} " +
                "chatGptForeground=$chatGptForeground voiceObserved=$voiceObserved")
            // Disable the pending command before switching Activities, so a late
            // Accessibility event cannot press Voice during recovery.
            ChatGptBridge.clearVoiceRequest(this)
            ChatGptBridge.setBackgroundSession(this, false)
            voiceLaunchTimeoutGeneration.incrementAndGet()
            mainHandler.post {
                if (ExitControl.isStopped(this) || confirmedInCurrentLaunch ||
                    ChatGptBridge.backgroundSessionActive(this)) return@post
                cancelGreetingGate()
                waitingForClockResume = true
                endTapAt = SystemClock.elapsedRealtime()
                voiceObserved = false
                knownMicMuted = null
                MainActivity.showActiveAfterFailedVoiceLaunch()
                try {
                    startActivity(Intent(this, MainActivity::class.java).apply {
                        addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or
                            Intent.FLAG_ACTIVITY_SINGLE_TOP)
                    })
                    MonitorLog.add(this, "VOICE_LAUNCH_TIMEOUT_RETURN_DISPATCHED")
                    // onResume normally restarts Vosk. If Activity navigation is
                    // ignored, the fallback below still frees the mic and overlay.
                    mainHandler.postDelayed({
                        if (waitingForClockResume) {
                            waitingForClockResume = false
                            removeVoiceEndOverlay("voice_launch_timeout_fallback")
                            removeProbeCover("voice_launch_timeout_fallback")
                            sendMicCommand(CassandraListeningService.ACTION_CONFIRM_VOICE_ENDED)
                            MonitorLog.add(this, "VOICE_LAUNCH_TIMEOUT_RESUME_FALLBACK")
                        }
                    }, 2200L)
                } catch (e: Exception) {
                    waitingForClockResume = false
                    removeVoiceEndOverlay("voice_launch_timeout_navigation_failed")
                    removeProbeCover("voice_launch_timeout_navigation_failed")
                    sendMicCommand(CassandraListeningService.ACTION_CONFIRM_VOICE_ENDED)
                    MonitorLog.add(this, "VOICE_LAUNCH_TIMEOUT_RETURN_FAILED ${e.javaClass.simpleName}")
                }
            }
        }, voiceLaunchTimeoutMs)
    }
    @Volatile private var clockReturnScheduled = false
    private var clockReturnAttempts = 0
    private var activeVoiceSince = 0L
    @Volatile private var returnToClockRequested = false
    private val sessionGeneration = java.util.concurrent.atomic.AtomicInteger(0)
    private var returnRunnable: Runnable? = null

    private fun cancelClockReturn(reason: String) {
        returnRunnable?.let { returnHandler.removeCallbacks(it) }
        returnRunnable = null
        if (clockReturnScheduled) MonitorLog.add(this, "CLOCK_RETURN_CANCEL reason=$reason")
        clockReturnScheduled = false
        clockReturnAttempts = 0
        sessionGeneration.incrementAndGet()
    }

    private fun scheduleClockReturn() {
        if (clockReturnScheduled || returnToClockRequested ||
            ChatGptBridge.backgroundSessionActive(this)) return
        clockReturnScheduled = true
        val generation = sessionGeneration.incrementAndGet()
        val scheduledAt = SystemClock.elapsedRealtime()
        MonitorLog.add(this, "CLOCK_RETURN_SCHEDULED delayMs=1200 generation=$generation")
        val task = Runnable {
            if (generation != sessionGeneration.get()) return@Runnable
            val lateMs = SystemClock.elapsedRealtime() - scheduledAt - 1200L
            MonitorLog.add(this, "CLOCK_RETURN_TIMER_FIRED latenessMs=$lateMs generation=$generation")
            // Voice was already positively confirmed by Accessibility. Do not traverse
            // its animated tree again: that check caused unreliable silent cancellations.
            if (ExitControl.isStopped(this) || !chatGptForeground || !voiceObserved ||
                ChatGptBridge.backgroundSessionActive(this)) {
                MonitorLog.add(this, "CLOCK_RETURN_CANCEL condition_changed generation=$generation")
                clockReturnScheduled = false
                return@Runnable
            }
            ChatGptBridge.setBackgroundSession(this, true)
            returnToClockRequested = true
            try {
                MonitorLog.add(this, "VOICE_FOREGROUND_RETAINED_FOR_OVERLAY")
                mainHandler.post {
                    if (!ExitControl.isStopped(this) && ChatGptBridge.backgroundSessionActive(this)) {
                        removeProbeCover("voice_overlay_ready")
                        showVoiceEndOverlay()
                    }
                }
            } catch (e: Exception) {
                ChatGptBridge.setBackgroundSession(this, false)
                returnToClockRequested = false
                MonitorLog.add(this, "CLOCK_RETURN_ACTIVITY_FAILED ${e.javaClass.simpleName}: ${e.message}")
            }
            clockReturnScheduled = false
        }
        returnRunnable = task
        returnHandler.postDelayed(task, 1200L)
    }

    override fun onServiceConnected() {
        super.onServiceConnected()
        instance = this
        MonitorLog.add(this, "ACCESSIBILITY_CONNECTED")
        registerAudioSessionDiagnostics()
        hideRestoreNotification() // Clear a stale panel notification after service restart.
        if (ExitControl.isStopped(this)) return
        // A persisted background flag is NOT evidence that this process has
        // observed an active ChatGPT voice UI. Treat it as an unverified handoff.
        voiceObserved = false
        confirmedInCurrentLaunch = false
        if (ChatGptBridge.recoveryRequired(this)) {
            MonitorLog.add(this, "VOICE_STATE_UNVERIFIED_AFTER_RESTART")
        }
        if (rootInActiveWindow?.packageName?.toString() == TARGET) {
            chatGptForeground = true
            MonitorLog.add(this, "CHATGPT_ALREADY_FOREGROUND")
            sendMicCommand(CassandraListeningService.ACTION_CHATGPT_FOREGROUND)
        }
    }

    override fun onAccessibilityEvent(event: AccessibilityEvent?) {
        timedAccessibility("onAccessibilityEvent type=${event?.eventType ?: -1}") {
        event ?: return
        if (ExitControl.isStopped(this)) return
        val packageName = event.packageName?.toString() ?: return
        // Window-state events for other packages are needed to know when
        // ChatGPT has genuinely left the foreground. Ignore keyboard/SystemUI.
        if (event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED) {
            if (packageName == TARGET && !chatGptForeground) {
                chatGptForeground = true
                if (ChatGptBridge.voiceLaunchRequested(this)) {
                    // Fallback for launches not initiated by our microphone service.
                    showVoiceEndOverlay()
                    voiceObserved = false
                    confirmedInCurrentLaunch = false
                    leavingVoice = false
                    activeVoiceSince = 0L
                    knownMicMuted = null
                    micChangePending = false
                    cancelClockReturn("new_voice_launch")
                    MonitorLog.add(this, "VOICE_NEW_LAUNCH_RESET")
                }
                MonitorLog.add(this, "CHATGPT_FOREGROUND")
                sendMicCommand(CassandraListeningService.ACTION_CHATGPT_FOREGROUND)
            } else if (packageName != TARGET && chatGptForeground &&
                packageName != "com.android.systemui" &&
                packageName != "android" &&
                packageName != applicationContext.packageName &&
                !packageName.contains("inputmethod") &&
                !packageName.contains("keyboard") &&
                packageName != "com.samsung.android.honeyboard" &&
                !packageName.contains("permissioncontroller") &&
                !packageName.contains("packageinstaller")) {
                chatGptForeground = false
                removeVoiceEndOverlay("chatgpt_background")
                removeProbeCover("chatgpt_background")
                leavingVoice = false
                cancelClockReturn("chatgpt_left_foreground")
                returnToClockRequested = false
                ChatGptBridge.clearVoiceRequest(this)
                MonitorLog.add(this, "CHATGPT_BACKGROUND newPackage=$packageName")
                if (ChatGptBridge.backgroundSessionActive(this)) {
                    // The ChatGPT voice connection stays alive in the background.
                    // Never restart our AudioRecord while it owns the microphone.
                    MonitorLog.add(this, "BACKGROUND_VOICE_MIC_STILL_RELEASED")
                } else {
                    voiceObserved = false
                    sendMicCommand(CassandraListeningService.ACTION_CHATGPT_LEFT)
                }
            }
        }
        if (packageName != TARGET) return
        // Detect launch/end/probe states immediately. During a confirmed,
        // command-free Voice session avoid re-reading the ChatGPT node tree on
        // every animated content-change event.
        if (shouldDetectVoiceState(event.eventType)) detectVoiceState()
        // Structural debug snapshots are independent of the removed text probes.
        // Avoid expensive extra scans during a confirmed, stable Voice session.
        if (isStableVoiceWithoutPendingCommand() ||
            ChatGptBridge.voiceLaunchRequested(this) ||
            ChatGptBridge.endRequested(this) ||
            ChatGptBridge.probeRequested(this)) return
        if (!MonitorLog.enabled(this)) return
        val type = AccessibilityEvent.eventTypeToString(event.eventType)
        val now = SystemClock.elapsedRealtime()
        val significant = event.eventType == AccessibilityEvent.TYPE_WINDOW_STATE_CHANGED ||
            event.eventType == AccessibilityEvent.TYPE_WINDOWS_CHANGED ||
            event.eventType == AccessibilityEvent.TYPE_VIEW_CLICKED
        if (!significant && now - lastCapture < 1500L) return
        lastCapture = now
        val header = "EVENT $type class=${event.className ?: "?"} change=${event.contentChangeTypes}"
        val root = timedAccessibility("event.verbose.rootInActiveWindow") { rootInActiveWindow }
        // Do not collect message text or transcription. This is a structural UI trace.
        val snapshot = if (root == null) "ROOT_UNAVAILABLE" else timedAccessibility("event.verbose.snapshot") { buildString {
            val pending = ArrayDeque<Pair<AccessibilityNodeInfo, Int>>()
            pending.add(root to 0)
            var count = 0
            var actionable = 0
            while (pending.isNotEmpty() && count < 180) {
                val (node, depth) = pending.removeFirst()
                count++
                val id = node.viewIdResourceName?.take(100) ?: ""
                val description = node.contentDescription?.toString()?.take(100) ?: ""
                if (node.isClickable || node.isCheckable || description.isNotBlank() || id.isNotBlank()) {
                    actionable++
                    val rect = Rect()
                    node.getBoundsInScreen(rect)
                    append("\n").append(" ".repeat(depth.coerceAtMost(12)))
                    append(node.className?.toString()?.substringAfterLast('.') ?: "?")
                    if (id.isNotBlank()) append(" id=").append(id)
                    if (description.isNotBlank()) append(" desc=").append(description.replace('\n', ' '))
                    append(" bounds=").append(rect.toShortString())
                    if (node.isClickable) append(" clickable")
                    if (node.isEnabled) append(" enabled")
                    if (node.isSelected) append(" selected")
                    if (node.isChecked) append(" checked")
                }
                for (i in 0 until node.childCount.coerceAtMost(60)) {
                    node.getChild(i)?.let { pending.add(it to depth + 1) }
                }
            }
            append("\nNODES_SCAN=").append(count).append(" ACTIONABLE=").append(actionable)
            if (pending.isNotEmpty()) append(" TREE_TRUNCATED")
        } }
        if (significant || snapshot != lastSnapshot) {
            MonitorLog.add(this, "$header\n$snapshot")
            lastSnapshot = snapshot
        }
        } // timedAccessibility: onAccessibilityEvent
    }

    // Runtime-only control addresses: no files or SharedPreferences. The static
    // map is empty after Android kills/restarts the application process.
    // We never retain AccessibilityNodeInfo objects: they go stale when the
    // separate ChatGPT process rebuilds its UI.
    private data class ControlAddress(val viewId: String?, val childIndices: IntArray)
    private data class VoiceControls(
        val start: AccessibilityNodeInfo? = null,
        val end: AccessibilityNodeInfo? = null,
        val mic: AccessibilityNodeInfo? = null,
        val muted: Boolean? = null
    )
    private var lastControlDiscoveryAt = 0L
    private var missingControlObservations = 0
    private var loggedRuntimeCacheHit = false

    private fun controlKind(description: String?): String? = when (description?.trim()) {
        "Начать голосовой разговор" -> "start"
        "Завершить" -> "end"
        "Выключить микрофон", "Включить микрофон" -> "mic"
        else -> null
    }

    private fun followChildPath(root: AccessibilityNodeInfo, indices: IntArray): AccessibilityNodeInfo? {
        var node: AccessibilityNodeInfo? = root
        for (index in indices) {
            val parent = node ?: return null
            if (index < 0 || index >= parent.childCount) return null
            node = parent.getChild(index) ?: return null
        }
        return node
    }

    private fun cachedControl(root: AccessibilityNodeInfo, kind: String): AccessibilityNodeInfo? {
        val address = runtimeControlAddresses[kind] ?: return null
        val direct = followChildPath(root, address.childIndices)
        if (direct != null && controlKind(direct.contentDescription?.toString()) == kind) {
            return direct
        }
        // A resource view ID, when exposed, survives UI tree rearrangements.
        // This is a narrow platform query, not a recursive walk in our app.
        if (!address.viewId.isNullOrEmpty()) {
            val matches = runCatching { root.findAccessibilityNodeInfosByViewId(address.viewId) }
                .getOrNull()
            val result = matches?.firstOrNull {
                controlKind(it.contentDescription?.toString()) == kind
            }
            if (result != null) return result
        }
        return null
    }

    /**
     * Prefer the one-time discovered addresses. A cold run discovers available
     * controls once for each ChatGPT UI state (normal screen / Voice screen).
     * If a later ChatGPT update invalidates the addresses, do a bounded and
     * throttled recovery scan rather than clicking a different element.
     */
    private fun controlsIn(root: AccessibilityNodeInfo, forceDiscovery: Boolean = false): VoiceControls {
        if (root.packageName?.toString() != TARGET) return VoiceControls()
        val start = cachedControl(root, "start")
        val end = cachedControl(root, "end")
        val mic = cachedControl(root, "mic")
        if (start != null || (end != null && mic != null)) {
            missingControlObservations = 0
            if (!loggedRuntimeCacheHit) {
                loggedRuntimeCacheHit = true
                MonitorLog.add(this, "A11Y_CONTROL_CACHE_HIT process_only=true " +
                    "start=${start != null} end=${end != null} mic=${mic != null}")
            }
            return VoiceControls(start, end, mic, when (mic?.contentDescription?.toString()?.trim()) {
                "Включить микрофон" -> true
                "Выключить микрофон" -> false
                else -> null
            })
        }
        // Do not run full scans on every animated Accessibility event.
        // On stable known UI mappings, wait for repeated evidence before a
        // recovery scan; during a cold launch learn the new state promptly.
        missingControlObservations++
        val allKnown = runtimeControlAddresses.keys.containsAll(listOf("start", "end", "mic"))
        if (!forceDiscovery && allKnown && missingControlObservations < 5) return VoiceControls()
        val now = SystemClock.elapsedRealtime()
        if (!forceDiscovery && now - lastControlDiscoveryAt < 700L) return VoiceControls()
        lastControlDiscoveryAt = now
        loggedRuntimeCacheHit = false
        val queue = ArrayDeque<Pair<AccessibilityNodeInfo, IntArray>>()
        queue.add(root to intArrayOf())
        var scanned = 0
        var foundStart: AccessibilityNodeInfo? = null
        var foundEnd: AccessibilityNodeInfo? = null
        var foundMic: AccessibilityNodeInfo? = null
        var foundMuted: Boolean? = null
        val scanStart = SystemClock.uptimeMillis()
        while (queue.isNotEmpty() && scanned++ < 350) {
            val (node, path) = queue.removeFirst()
            val desc = node.contentDescription?.toString()?.trim()
            val kind = controlKind(desc)
            if (kind != null) {
                val newAddress = ControlAddress(node.viewIdResourceName, path)
                val oldAddress = runtimeControlAddresses[kind]
                runtimeControlAddresses[kind] = newAddress
                if (oldAddress == null || !oldAddress.childIndices.contentEquals(path) ||
                    oldAddress.viewId != newAddress.viewId) {
                    MonitorLog.add(this, "A11Y_CONTROL_DISCOVERED kind=$kind " +
                        "viewId=${newAddress.viewId ?: "none"} depth=${path.size} " +
                        "process_only=true")
                }
                when (kind) {
                    "start" -> foundStart = node
                    "end" -> foundEnd = node
                    "mic" -> {
                        foundMic = node
                        foundMuted = desc == "Включить микрофон"
                    }
                }
            }
            // No need to traverse further if all three labels are present.
            if (foundStart != null && foundEnd != null && foundMic != null) break
            for (i in 0 until node.childCount.coerceAtMost(60)) {
                node.getChild(i)?.let { queue.add(it to (path + i)) }
            }
        }
        MonitorLog.add(this, "A11Y_CONTROL_DISCOVERY nodes=$scanned " +
            "durationMs=${SystemClock.uptimeMillis() - scanStart} " +
            "foundStart=${foundStart != null} foundEnd=${foundEnd != null} " +
            "foundMic=${foundMic != null}")
        if (foundStart != null || (foundEnd != null && foundMic != null)) {
            missingControlObservations = 0
        }
        return VoiceControls(foundStart, foundEnd, foundMic, foundMuted)
    }

    private data class ProbeUi(val rootIsChatGpt: Boolean, val end: Boolean,
                               val mic: Boolean, val start: Boolean) {
        val result: String get() = when {
            rootIsChatGpt && end && mic -> "ACTIVE"
            rootIsChatGpt && start && !end && !mic -> "INACTIVE_UI"
            else -> "UNKNOWN"
        }
    }

    private fun scanProbeUi(): ProbeUi {
        val root = rootInActiveWindow
        if (root?.packageName?.toString() != TARGET) return ProbeUi(false, false, false, false)
        val controls = controlsIn(root)
        return ProbeUi(true, controls.end != null, controls.mic != null, controls.start != null)
    }

    /**
     * Enter the existing clock-resume flow ONLY after positive UI evidence that
     * Voice is no longer present. Never use recording count or silence alone.
     */
    private fun finishVerifiedVoiceSession(source: String) {
        if (waitingForClockResume || ExitControl.isStopped(this)) return
        ChatGptBridge.clearProbe(this)
        ChatGptBridge.clearEndRequest(this)
        manualInactiveVerificationPending = false
        probeScheduled = false
        explicitEndClicked = false
        autoEndPending = false
        cancelClockReturn("verified_voice_end")
        voiceObserved = false
        confirmedInCurrentLaunch = false
        activeVoiceSince = 0L
        leavingVoice = false
        knownMicMuted = null
        micChangePending = false
        ChatGptBridge.confirmEnded(this, source)
        waitingForClockResume = true
        if (!endButtonPending) endTapAt = SystemClock.elapsedRealtime()
        MonitorLog.add(this, "VOICE_EXIT_VERIFIED source=$source returnToClock=true")
        try {
            startActivity(Intent(this, MainActivity::class.java).apply {
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or
                    Intent.FLAG_ACTIVITY_SINGLE_TOP)
            })
            MonitorLog.add(this, "CLOCK_RETURN_START_DISPATCHED source=$source")
        } catch (e: Exception) {
            waitingForClockResume = false
            MonitorLog.add(this, "CLOCK_RETURN_START_FAILED source=$source " +
                "error=${e.javaClass.simpleName}")
            removeVoiceEndOverlay("clock_navigation_failed")
            sendMicCommand(CassandraListeningService.ACTION_CONFIRM_VOICE_ENDED)
        }
    }

    private fun restoreEndButtonForRetry(reason: String) {
        if (!endButtonPending || waitingForClockResume) return
        endButtonPending = false
        manualInactiveVerificationPending = false
        explicitEndClicked = false
        autoEndPending = false
        ChatGptBridge.clearEndRequest(this)
        voiceEndButton?.apply {
            isEnabled = true
            background = flatTile(colorEnd)
            text = endTileLabel()
        }
        refreshMicTile()
        MonitorLog.add(this, "VOICE_END_RETRY_READY reason=$reason")
    }

    /** Inactive UI must be observed twice, independently, before resuming Vosk. */
    private fun verifyAlreadyEndedAfterManualClick() {
        if (manualInactiveVerificationPending || waitingForClockResume) return
        manualInactiveVerificationPending = true
        MonitorLog.add(this, "VOICE_END_NO_END_BUTTON verifying_inactive_ui_twice=true")
        mainHandler.postDelayed({
            if (!ChatGptBridge.endRequested(this) || !endButtonPending ||
                waitingForClockResume || ExitControl.isStopped(this)) {
                manualInactiveVerificationPending = false
                return@postDelayed
            }
            val first = scanProbeUi()
            mainHandler.postDelayed({
                manualInactiveVerificationPending = false
                if (!ChatGptBridge.endRequested(this) || !endButtonPending ||
                    waitingForClockResume || ExitControl.isStopped(this)) return@postDelayed
                val second = scanProbeUi()
                MonitorLog.add(this, "VOICE_END_INACTIVE_CHECK first=${first.result} " +
                    "second=${second.result} end=${second.end} mic=${second.mic} start=${second.start}")
                if (first.result == "INACTIVE_UI" && second.result == "INACTIVE_UI") {
                    finishVerifiedVoiceSession("USER_BUTTON_ALREADY_ENDED")
                }
                // Otherwise leave the request running. A bounded watchdog in the
                // button handler will re-enable it if nothing can be verified.
            }, 650L)
        }, 300L)
    }

    /** UI-only state transitions, with no access to message contents or audio. */
    private fun detectVoiceState() {
        // While the greeting is audible, do not perform costly Accessibility
        // IPC scans at all: we are not allowed to click Voice yet. This keeps
        // the main thread free for the TTS completion callback.
        if (voiceAutostartHeldForGreeting && !confirmedInCurrentLaunch &&
            ChatGptBridge.voiceLaunchRequested(this) && !ChatGptBridge.endRequested(this)) {
            if (!greetingWaitLogged) {
                greetingWaitLogged = true
                MonitorLog.add(this, "VOICE_AUTOSTART_WAIT_GREETING")
            }
            return
        }
        timedAccessibility("detectVoiceState") {
        val root = timedAccessibility("detect.rootInActiveWindow") { rootInActiveWindow } ?: return
        if (root.packageName?.toString() != TARGET) return
        val controls = controlsIn(root)
        val launchNode = controls.start
        val endNode = controls.end
        val hasEnd = endNode != null
        val hasMute = controls.mic != null
        val detectedMicMuted = controls.muted
        val voiceNow = hasEnd && hasMute
        if (voiceNow && detectedMicMuted != null) {
            if (micChangePending) {
                if (detectedMicMuted == micChangeDesired) {
                    micChangePending = false
                    knownMicMuted = detectedMicMuted
                    MonitorLog.add(this, "VOICE_MIC_CONFIRMED muted=$knownMicMuted")
                    refreshMicTile()
                }
            } else if (knownMicMuted != detectedMicMuted) {
                knownMicMuted = detectedMicMuted
                refreshMicTile()
                MonitorLog.add(this, "VOICE_MIC_STATE muted=$knownMicMuted")
            }
        }
        // UI probe after sustained lack of observable recording. It never clicks
        // End; Vosk resumes only after TWO INACTIVE_UI observations.
        if (ChatGptBridge.probeRequested(this)) {
            if (!probeScheduled) {
                probeScheduled = true
                MonitorLog.add(this, "VOICE_PROBE_FOREGROUND_OBSERVED")
                mainHandler.postDelayed({
                    probeScheduled = false
                    if (!ChatGptBridge.probeRequested(this) || ExitControl.isStopped(this)) return@postDelayed
                    val first = scanProbeUi()
                    MonitorLog.add(this, "VOICE_PROBE_FIRST result=${first.result} " +
                        "end=${first.end} mic=${first.mic} start=${first.start}")
                    // A single momentary ordinary-chat tree during a voice UI
                    // transition must not restart our microphone. Recheck it.
                    mainHandler.postDelayed({
                        if (!ChatGptBridge.probeRequested(this) || ExitControl.isStopped(this))
                            return@postDelayed
                        val second = scanProbeUi()
                        val recovery = ChatGptBridge.recoveryProbeRequested(this)
                        val probeReason = ChatGptBridge.probeReason(this)
                        val autoTimeout = probeReason == "NO_RED_TIMEOUT"
                        val result = if (first.result == "INACTIVE_UI" &&
                            second.result == "INACTIVE_UI") "INACTIVE_UI"
                            else if (second.result == "ACTIVE") "ACTIVE" else "UNKNOWN"
                        val rootIsChatGpt = second.rootIsChatGpt
                        MonitorLog.add(this, "VOICE_PROBE_RESULT result=$result " +
                            "first=${first.result} second=${second.result} " +
                            "rootChatGpt=$rootIsChatGpt end=${second.end} " +
                            "mic=${second.mic} start=${second.start} recovery=$recovery")
                        ChatGptBridge.clearProbe(this)
                        removeProbeCover("probe_result_$result")
                        // IMPORTANT: an AUDIO_ZERO probe must NOT navigate to
                        // our clock while ChatGPT Voice is still ACTIVE or UNKNOWN.
                        if (autoTimeout && result == "ACTIVE" &&
                            ChatGptBridge.verifiedBackgroundSession(this)) {
                            MonitorLog.add(this, "VOICE_TIMEOUT_ACTIVE_UI_REQUEST_END")
                            autoEndPending = true
                            ChatGptBridge.requestEnd(this)
                            mainHandler.postDelayed({
                                if (!ExitControl.isStopped(this) && ChatGptBridge.endRequested(this))
                                    detectVoiceState()
                            }, 150L)
                            return@postDelayed
                        }
                        if (result == "INACTIVE_UI" &&
                            !ChatGptBridge.voiceLaunchRequested(this) &&
                            ChatGptBridge.backgroundSessionActive(this)) {
                            MonitorLog.add(this, if (recovery)
                                "STALE_VOICE_RECOVERY_INACTIVE_UI_CLEAR"
                                else "VOICE_PROBE_INACTIVE_UI_CLEAR")
                            finishVerifiedVoiceSession(if (recovery)
                                "STALE_VOICE_RECOVERY_INACTIVE_UI" else "VOICE_PROBE_INACTIVE_UI")
                            return@postDelayed
                        }
                        if (recovery) {
                            MonitorLog.add(this, "STALE_VOICE_RECOVERY_BLOCKED result=$result")
                        } else {
                            MonitorLog.add(this, "VOICE_PROBE_NO_RESUME result=$result")
                        }
                        // Keep ChatGPT and its overlay visible on ACTIVE/UNKNOWN.
                        // We must neither restart Vosk nor leave a stale black cover.
                    }, 450L)
                }, 700L)
            }
            return
        }
        // Explicit user request only: bring ChatGPT to foreground and click its
        // own End button. Never infer session end from lack of microphone activity.
        if (ChatGptBridge.endRequested(this)) {
            if (voiceNow) {
                val now = SystemClock.elapsedRealtime()
                if (now - lastEndClick > 2000L) {
                    lastEndClick = now
                    var target = endNode
                    repeat(4) { if (target?.isClickable == false) target = target?.parent }
                    val clicked = target?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true
                    explicitEndClicked = explicitEndClicked || clicked
                    MonitorLog.add(this, "VOICE_END_CLICK success=$clicked")
                    if (clicked) {
                        // ChatGPT may replace its Voice screen without emitting
                        // another Accessibility event. Check explicitly after click.
                        mainHandler.postDelayed({
                            if (ChatGptBridge.endRequested(this) && !waitingForClockResume &&
                                !ExitControl.isStopped(this)) detectVoiceState()
                        }, 650L)
                    }
                }
            } else if (launchNode != null && explicitEndClicked) {
                MonitorLog.add(this, "VOICE_END_UI_CONFIRMED clicked=true " +
                    "sinceTapMs=${SystemClock.elapsedRealtime() - endTapAt}")
                finishVerifiedVoiceSession(if (autoEndPending) "AUTO_TIMEOUT" else "USER_BUTTON")
            } else if (launchNode != null) {
                // ChatGPT may have ended on its own BEFORE our End request.
                // Require two independently observed normal-ChatGPT UI scans;
                // no phantom End click or mic handoff on a transient tree.
                verifyAlreadyEndedAfterManualClick()
            }
            // An explicit end request takes precedence over all autostart and
            // automatic voice-state transitions.
            return
        }
        if (voiceNow) {
            if (!voiceObserved) {
                PlaybackOutputLevel.resetForNewVoiceSession()
                MonitorLog.add(this, "VOICE_ACTIVE_CONFIRMED")
            }
            voiceObserved = true
            confirmedInCurrentLaunch = true
            voiceLaunchTimeoutGeneration.incrementAndGet()
            leavingVoice = false
            ChatGptBridge.clearVoiceRequest(this)
            // Voice stays in the foreground, beneath the overlay already shown
            // BEFORE ChatGPT launch. No clock-return timer or second overlay.
            if (activeVoiceSince == 0L) activeVoiceSince = SystemClock.elapsedRealtime()
            refreshMicTile()
            revealVoiceTiles()
            if (!ChatGptBridge.backgroundSessionActive(this)) {
                ChatGptBridge.setBackgroundSession(this, true)
                MonitorLog.add(this, "VOICE_FOREGROUND_RETAINED_FOR_OVERLAY")
            }
            // Check public playback/routing information after verified Voice start.
            if (overlayOutputLevel == null) logPlaybackRouting("voice_confirmed")
            // Start the reused output-mix capture only after ChatGPT Voice is
            // confirmed active, never during the Vosk microphone handoff.
            startOverlayOutputMeter()
            return
        }
        // Do not interpret a transient start button during initial Voice startup
        // as the end of a completed voice session.
        if (confirmedInCurrentLaunch && voiceObserved && launchNode != null && !leavingVoice &&
            !ChatGptBridge.voiceLaunchRequested(this) &&
            SystemClock.elapsedRealtime() - activeVoiceSince >= 1500L) {
            // Wait for a second stable scan; a single transient tree is not enough.
            leavingVoice = true
            mainHandler.postDelayed({
                if (ExitControl.isStopped(this) || !chatGptForeground || !leavingVoice) return@postDelayed
                val freshRoot = rootInActiveWindow ?: return@postDelayed
                if (freshRoot.packageName?.toString() != TARGET) return@postDelayed
                val freshControls = controlsIn(freshRoot)
                if (confirmedInCurrentLaunch &&
                    !ChatGptBridge.voiceLaunchRequested(this) &&
                    freshControls.start != null && freshControls.end == null &&
                    freshControls.mic == null) {
                    cancelClockReturn("voice_finished")
                    voiceObserved = false
                    confirmedInCurrentLaunch = false
                    activeVoiceSince = 0L
                    leavingVoice = false
                    returnToClockRequested = false
                    knownMicMuted = null
                    micChangePending = false
                    ChatGptBridge.confirmEnded(this, "CHATGPT_UI_FINISHED")
                    // On an automatic end the service still owns the microphone
                    // handoff. Keep the panel until the clock has resumed and
                    // use the SAME Vosk restart path as the manual End button.
                    waitingForClockResume = true
                    endTapAt = SystemClock.elapsedRealtime()
                    MonitorLog.add(this, "VOICE_FINISHED_RETURNING_HOME resumeVoskOnClock=true")
                    try {
                        startActivity(Intent(this, MainActivity::class.java).apply {
                            addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
                        })
                    } catch (e: Exception) {
                        waitingForClockResume = false
                        removeVoiceEndOverlay("voice_finished_navigation_failed")
                        MonitorLog.add(this, "VOICE_FINISHED_CLOCK_RETURN_FAILED ${e.javaClass.simpleName}")
                        sendMicCommand(CassandraListeningService.ACTION_CONFIRM_VOICE_ENDED)
                    }
                } else leavingVoice = false
            }, 800L)
        }
        if (!confirmedInCurrentLaunch && launchNode != null && ChatGptBridge.voiceLaunchRequested(this)) {
            // ChatGPT Activity may already be foreground. Start Voice ONLY after
            // our cached/fresh greeting has fully drained from AudioTrack.
            // Opening ChatGPT itself is never delayed by the greeting.
            if (voiceAutostartHeldForGreeting) {
                if (!greetingWaitLogged) {
                    greetingWaitLogged = true
                    MonitorLog.add(this, "VOICE_AUTOSTART_WAIT_GREETING")
                }
                return
            }
            greetingWaitLogged = false
            val now = SystemClock.elapsedRealtime()
            if (now - lastAutoClick < 1500L) return
            lastAutoClick = now
            var button = launchNode
            // Some content-description nodes are non-clickable children.
            for (i in 0..3) {
                if (button == null || button.isClickable) break
                button = button.parent
            }
            val succeeded = button?.performAction(AccessibilityNodeInfo.ACTION_CLICK) == true
            MonitorLog.add(this, "VOICE_AUTOSTART_CLICK success=$succeeded")
            // A failed click may be transient. Keep the request alive for another
            // fresh Accessibility scan; the launch watchdog bounds the wait.
        }
        } // timedAccessibility: detectVoiceState
    }

    private fun isVoiceUiVisible(root: AccessibilityNodeInfo): Boolean {
        val controls = controlsIn(root)
        return controls.end != null && controls.mic != null
    }

    private fun sendMicCommand(action: String) {
        // The foreground microphone service is already running in our app.
        // Do not create it just because ChatGPT was opened independently.
        if (!CassandraState.serviceActive.value) return
        try {
            startService(Intent(this, CassandraListeningService::class.java).setAction(action))
        } catch (e: Exception) {
            MonitorLog.add(this, "MIC_HANDOFF_FAILED ${e.javaClass.simpleName}: ${e.message}")
        }
    }

    override fun onInterrupt() { MonitorLog.add(this, "ACCESSIBILITY_INTERRUPTED") }

    override fun onDestroy() {
        unregisterAudioSessionDiagnostics()
        voiceLaunchTimeoutGeneration.incrementAndGet()
        removeVoiceEndOverlay("service_destroyed")
        cancelClockReturn("service_destroyed")
        removeProbeCover("service_destroyed")
        if (instance === this) instance = null
        mainHandler.removeCallbacksAndMessages(null)
        transitionScanScheduled = false
        probeScheduled = false
        stopUiWatchdog()
        uiWatchdogThread.quitSafely()
        returnThread.quitSafely()
        super.onDestroy()
    }

    companion object {
        const val TARGET = "com.openai.chatgpt"
        // Static lifetime is this app process only (never persisted).
        private val runtimeControlAddresses = mutableMapOf<String, ControlAddress>()
        @Volatile private var instance: ChatGptUiMonitor? = null
        // RAM-only gate for the short greeting: it is NOT an ID, node or setting.
        // We keep opening ChatGPT in parallel, but don't press Voice until
        // the audio drain callback arrives (or greeting synthesis fails).
        @Volatile private var voiceAutostartHeldForGreeting = false

        fun holdVoiceAutostartForGreeting(context: Context) {
            voiceAutostartHeldForGreeting = true
            instance?.greetingWaitLogged = false
            MonitorLog.add(context, "VOICE_AUTOSTART_GREETING_GATE_CLOSED")
        }

        fun finishGreetingBeforeVoice(context: Context, played: Boolean, reason: String) {
            if (!voiceAutostartHeldForGreeting) return
            voiceAutostartHeldForGreeting = false
            MonitorLog.add(context,
                "VOICE_AUTOSTART_GREETING_GATE_OPEN played=$played reason=$reason")
            val service = instance ?: return
            // Clicking must not depend on another Accessibility content-change
            // event: ChatGPT may already be sitting on its normal home screen.
            service.mainHandler.post {
                if (!ExitControl.isStopped(service) &&
                    ChatGptBridge.voiceLaunchRequested(service)) {
                    MonitorLog.add(service, "VOICE_AUTOSTART_GREETING_RELEASE_SCAN")
                    service.detectVoiceState()
                }
            }
        }

        fun cancelGreetingGate() {
            voiceAutostartHeldForGreeting = false
        }

        /** Called by the existing clock Activity after it has resumed. */
        fun clockResumedAfterVoice(context: Context) {
            val service = instance ?: return
            if (!service.waitingForClockResume) return
            service.waitingForClockResume = false
            MonitorLog.add(context, "CLOCK_RETURN_RESUMED sinceTapMs=${SystemClock.elapsedRealtime() - service.endTapAt}")
            service.removeVoiceEndOverlay("clock_resumed")
            service.removeProbeCover("clock_resumed")
            // Allow the clock to draw before the Vosk recognizer is restarted.
            service.mainHandler.postDelayed({
                MonitorLog.add(context, "VOSK_RESUME_COMMAND_DISPATCH sinceTapMs=${SystemClock.elapsedRealtime() - service.endTapAt}")
                service.sendMicCommand(CassandraListeningService.ACTION_CONFIRM_VOICE_ENDED)
            }, 350L)
        }
        fun coverForLaunch(context: Context) {
            val service = instance
            if (service == null) {
                MonitorLog.add(context, "VOICE_LAUNCH_COVER_UNAVAILABLE accessibility_not_connected")
                return
            }
            service.startVoiceLaunchTimeout()
            if (android.os.Looper.myLooper() == android.os.Looper.getMainLooper()) {
                service.showVoiceEndOverlay()
            } else {
                service.mainHandler.post { service.showVoiceEndOverlay() }
            }
        }
        /**
         * Voice is already foreground underneath our own accessibility overlay:
         * don't relaunch ChatGPT or cover it with another black screen.
         * A direct scan is necessary because launching an already-foreground
         * Activity does not guarantee a fresh Accessibility event.
         */
        fun probeVisibleVoiceUi(context: Context): Boolean {
            val service = instance ?: return false
            if (!service.chatGptForeground || service.voiceEndOverlay == null ||
                ExitControl.isStopped(context)) return false
            service.mainHandler.postDelayed({
                if (!ExitControl.isStopped(service) && service.chatGptForeground &&
                    ChatGptBridge.probeRequested(service)) {
                    MonitorLog.add(service, "VOICE_PROBE_FORCED_FOREGROUND_SCAN")
                    service.detectVoiceState()
                }
            }, 350L)
            return true
        }
        fun coverForProbe(context: Context) {
            val service = instance
            if (service == null) {
                MonitorLog.add(context, "VOICE_PROBE_COVER_UNAVAILABLE accessibility_not_connected")
                return
            }
            service.mainHandler.post { service.showProbeCover() }
        }
        fun clearProbeCover() {
            val service = instance ?: return
            service.mainHandler.post { service.removeProbeCover("probe_launch_failed") }
        }
    }
}

/** Local, private bounded log. Enable only while collecting a test trace. */
object MonitorLog {
    private const val PREF = "chatgpt_ui_monitor"
    private const val KEY = "capture_enabled"
    private const val MAX_BYTES = 512_000L
    private val lock = Any()
    private val ioThread = android.os.HandlerThread("AngelikaMonitorLogIO").apply { start() }
    private val ioHandler = android.os.Handler(ioThread.looper)

    fun enabled(context: Context): Boolean = context.getSharedPreferences(PREF, Context.MODE_PRIVATE)
        .getBoolean(KEY, false)

    fun setEnabled(context: Context, enabled: Boolean) {
        context.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit().putBoolean(KEY, enabled).apply()
        add(context, if (enabled) "CAPTURE_STARTED" else "CAPTURE_STOPPED")
    }

    private fun file(context: Context) = File(context.filesDir, "chatgpt_ui_trace.txt")

    fun read(context: Context): String = synchronized(lock) {
        file(context).takeIf { it.exists() }?.readText() ?: "Журнал пока пуст."
    }

    fun clear(context: Context) = synchronized(lock) { file(context).delete(); Unit }

    fun add(context: Context, message: String) {
        // Logcat immediately; persist asynchronously so storage cannot stall
        // accessibility state transitions or the UI thread.
        message.chunked(900).forEachIndexed { i, chunk ->
            Log.d("CassandraChatGptUI", "part=${i + 1} $chunk")
        }
        val appContext = context.applicationContext
        val stamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US).format(Date())
        ioHandler.post {
            synchronized(lock) {
                try {
                    val f = file(appContext)
                    if (f.exists() && f.length() > MAX_BYTES) {
                        val tail = f.readText().takeLast(250_000)
                        f.writeText("[earlier log truncated]\n$tail\n")
                    }
                    f.appendText("[$stamp] $message\n")
                } catch (e: Exception) {
                    Log.w("CassandraChatGptUI", "Could not write trace", e)
                }
            }
        }
    }

}

/** Persistent request survives process recreation during the app switch. */
object ChatGptBridge {
    private const val PREF = "chatgpt_bridge"
    private const val KEY_PENDING = "pending_voice_launch"
    private const val KEY_TIME = "pending_at"
    private const val KEY_BACKGROUND = "background_voice_active"
    private const val KEY_OWNER = "background_owner_process"
    // A process-specific token distinguishes a previous process's guess from
    // state actually established by this running process.
    private val processToken: String = java.util.UUID.randomUUID().toString()
    fun recoveryRequired(context: Context): Boolean {
        val p = context.getSharedPreferences(PREF, Context.MODE_PRIVATE)
        return p.getBoolean(KEY_BACKGROUND, false) &&
            p.getString(KEY_OWNER, "") != processToken
    }
    private const val KEY_PROBE_REQUESTED = "probe_requested_at"
    private const val KEY_RECOVERY_PROBE = "recovery_probe"
    private const val KEY_PROBE_REASON = "probe_reason"
    fun requestRecoveryProbe(context: Context): Boolean {
        if (!recoveryRequired(context)) return false
        val p = context.getSharedPreferences(PREF, Context.MODE_PRIVATE)
        if (p.getLong(KEY_PROBE_REQUESTED, 0L) != 0L) return false
        return p.edit().putLong(KEY_PROBE_REQUESTED, System.currentTimeMillis())
            .putBoolean(KEY_RECOVERY_PROBE, true).commit()
    }
    fun recoveryProbeRequested(context: Context): Boolean =
        context.getSharedPreferences(PREF, Context.MODE_PRIVATE).getBoolean(KEY_RECOVERY_PROBE, false)
    fun requestProbe(context: Context, reason: String = "AUDIO_ZERO"): Boolean {
        val p = context.getSharedPreferences(PREF, Context.MODE_PRIVATE)
        if (!verifiedBackgroundSession(context) || p.getLong(KEY_PROBE_REQUESTED, 0L) != 0L) return false
        return p.edit().putLong(KEY_PROBE_REQUESTED, System.currentTimeMillis())
            .putString(KEY_PROBE_REASON, reason).commit()
    }
    fun probeReason(context: Context): String =
        context.getSharedPreferences(PREF, Context.MODE_PRIVATE).getString(KEY_PROBE_REASON, "") ?: ""
    fun probeRequested(context: Context): Boolean {
        val p = context.getSharedPreferences(PREF, Context.MODE_PRIVATE)
        val at = p.getLong(KEY_PROBE_REQUESTED, 0L)
        if (at == 0L) return false
        if (System.currentTimeMillis() - at !in 0L..15000L) {
            clearProbe(context)
            MonitorLog.add(context, "VOICE_PROBE_EXPIRED_NO_UI")
            return false
        }
        return true
    }
    fun clearProbe(context: Context) {
        context.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit().remove(KEY_PROBE_REQUESTED).remove(KEY_RECOVERY_PROBE)
            .remove(KEY_PROBE_REASON).apply()
    }
    private const val KEY_END_REQUESTED = "end_voice_requested_at"
    fun requestEnd(context: Context) {
        context.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit()
            .putLong(KEY_END_REQUESTED, System.currentTimeMillis()).commit()
        clearVoiceRequest(context)
        MonitorLog.add(context, "VOICE_END_REQUESTED")
    }
    fun endRequested(context: Context): Boolean {
        val p = context.getSharedPreferences(PREF, Context.MODE_PRIVATE)
        val at = p.getLong(KEY_END_REQUESTED, 0L)
        if (at == 0L) return false
        val age = System.currentTimeMillis() - at
        if (age !in 0..30000L) {
            clearEndRequest(context)
            MonitorLog.add(context, "VOICE_END_REQUEST_EXPIRED")
            return false
        }
        return true
    }
    fun clearEndRequest(context: Context) {
        context.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit().remove(KEY_END_REQUESTED).apply()
    }
    fun verifiedBackgroundSession(context: Context): Boolean =
        backgroundSessionActive(context) && !recoveryRequired(context)
    fun confirmEnded(context: Context, source: String) {
        // The service also receives ACTION_CONFIRM_VOICE_ENDED; only the FIRST
        // completion in this session produces a log record.
        val wasActive = backgroundSessionActive(context)
        clearEndRequest(context)
        setBackgroundSession(context, false)
        clearVoiceRequest(context)
        if (wasActive) MonitorLog.add(context, "VOICE_END_CONFIRMED source=$source")
    }
    fun confirmEndedByUser(context: Context) = confirmEnded(context, "USER_BUTTON")
    fun backgroundSessionActive(context: Context): Boolean =
        context.getSharedPreferences(PREF, Context.MODE_PRIVATE).getBoolean(KEY_BACKGROUND, false)
    fun setBackgroundSession(context: Context, active: Boolean) {
        context.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit()
            .putBoolean(KEY_BACKGROUND, active)
            .putString(KEY_OWNER, if (active) processToken else "").commit()
    }
    fun requestVoiceLaunch(context: Context) {
        context.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit()
            .putBoolean(KEY_PENDING, true)
            .putLong(KEY_TIME, System.currentTimeMillis()).apply()
    }
    fun voiceLaunchRequested(context: Context): Boolean {
        val pref = context.getSharedPreferences(PREF, Context.MODE_PRIVATE)
        return pref.getBoolean(KEY_PENDING, false) &&
            System.currentTimeMillis() - pref.getLong(KEY_TIME, 0L) in 0..15000L
    }
    fun clearVoiceRequest(context: Context) {
        context.getSharedPreferences(PREF, Context.MODE_PRIVATE).edit()
            .remove(KEY_PENDING).remove(KEY_TIME).apply()
    }
}

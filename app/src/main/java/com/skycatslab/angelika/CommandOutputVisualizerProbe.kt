package com.skycatslab.angelika

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioManager
import android.media.audiofx.Visualizer
import android.os.Handler
import android.os.Looper
import android.os.SystemClock
import androidx.core.content.ContextCompat
import java.util.Locale
import kotlin.math.abs
import kotlin.math.sqrt

/**
 * Temporary diagnosis: two independent Visualizers during the SAME speech.
 * GLOBAL uses output mix session 0. TRACK uses the real audioSessionId of
 * LindaAI's own AudioTrack, obtained after track initialization.
 *
 * Logs only amplitudes/counters, never PCM. Does not touch audio modes,
 * routing, speech engine, overlay, or microphone. All failures are isolated.
 */
internal class CommandOutputVisualizerProbe(private val context: Context) {
    private val main = Handler(Looper.getMainLooper())
    private val audioManager = context.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private val startedMs = SystemClock.elapsedRealtime()
    private val mutex = Any()
    @Volatile private var running = false
    @Volatile private var speaking = false
    private var speechStartMs = 0L
    private val global = Channel("GLOBAL", 0)
    private var track: Channel? = null

    private class Counters {
        var callbacks = 0
        var nonSilent = 0
        var non128 = 0L
        var peakDelta = 0
        var rmsMax = 0.0
    }

    private inner class Channel(val label: String, val id: Int) {
        var effect: Visualizer? = null
        var error: String? = null
        val before = Counters()
        val during = Counters()

        fun start() {
            var created: Visualizer? = null
            try {
                created = Visualizer(id)
                val sizes = Visualizer.getCaptureSizeRange()
                created.captureSize = sizes[0]
                val rate = minOf(Visualizer.getMaxCaptureRate(), 20_000).coerceAtLeast(1_000)
                val measurementResult = created.setMeasurementMode(Visualizer.MEASUREMENT_MODE_PEAK_RMS)
                val attached = created
                val status = created.setDataCaptureListener(object : Visualizer.OnDataCaptureListener {
                    override fun onWaveFormDataCapture(
                        visualizer: Visualizer?, waveform: ByteArray?, samplingRate: Int
                    ) {
                        if (!running || effect !== attached || (waveform == null || waveform.isEmpty())) return
                        var sumSquares = 0.0
                        var count = 0
                        var biggest = 0
                        for (sample in waveform) {
                            val delta = (sample.toInt() and 0xff) - 128
                            sumSquares += delta.toDouble() * delta.toDouble()
                            if (delta != 0) count++
                            biggest = maxOf(biggest, abs(delta))
                        }
                        val rms = sqrt(sumSquares / waveform.size) / 128.0
                        synchronized(mutex) {
                            val counters = if (speaking) during else before
                            counters.callbacks++
                            if (count > 0) counters.nonSilent++
                            counters.non128 += count
                            counters.peakDelta = maxOf(counters.peakDelta, biggest)
                            counters.rmsMax = maxOf(counters.rmsMax, rms)
                        }
                    }
                    override fun onFftDataCapture(
                        visualizer: Visualizer?, fft: ByteArray?, samplingRate: Int
                    ) = Unit
                }, rate, true, false)
                if (status != Visualizer.SUCCESS) error("setDataCaptureListener_$status")
                effect = created
                created.enabled = true
                MonitorLog.add(context,
                    "OUTPUT_DUAL_STARTED side=$label session=$id captureSize=${created.captureSize}" +
                        " rateMilliHz=$rate measurementResult=$measurementResult enabled=${created.enabled}")
            } catch (e: Exception) {
                error = e.javaClass.simpleName + (e.message?.let { ":${it.take(70)}" } ?: "")
                MonitorLog.add(context, "OUTPUT_DUAL_UNAVAILABLE side=$label session=$id reason=$error")
                effect = null
                try { created?.enabled = false } catch (_: Exception) {}
                try { created?.release() } catch (_: Exception) {}
            }
        }

        private fun describeCounters(counters: Counters): String =
            "callbacks=${counters.callbacks},nonSilent=${counters.nonSilent}," +
                "non128=${counters.non128},peakDelta=${counters.peakDelta}," +
                "rmsMax=${String.format(Locale.US, "%.5f", counters.rmsMax)}"

        fun describe(): String = synchronized(mutex) {
            "id=$id,ready=${effect != null},error=${error ?: "none"}," +
                "before={${describeCounters(before)}},during={${describeCounters(during)}}"
        }

        fun direct(): String {
            val current = effect ?: return "unavailable"
            return try {
                val bytes = ByteArray(current.captureSize)
                val status = current.getWaveForm(bytes)
                val non128 = if (status == Visualizer.SUCCESS) bytes.count { (it.toInt() and 0xff) != 128 } else -1
                val reading = Visualizer.MeasurementPeakRms()
                val measured = current.getMeasurementPeakRms(reading)
                "waveStatus=$status,waveNon128=$non128,measurementStatus=$measured," +
                    "rmsMilliBel=${reading.mRms},peakMilliBel=${reading.mPeak}"
            } catch (e: Exception) {
                "error=${e.javaClass.simpleName}"
            }
        }

        fun close() {
            val v = effect
            effect = null
            try { v?.enabled = false } catch (_: Exception) {}
            try { v?.release() } catch (_: Exception) {}
        }
    }

    private val reporter = object : Runnable {
        override fun run() {
            if (!running) return
            report("interval")
            main.postDelayed(this, 1000L)
        }
    }

    private fun report(phase: String) {
        if (!running) return
        val trackChannel = track
        MonitorLog.add(context,
            "OUTPUT_DUAL_SAMPLE phase=$phase elapsedMs=${SystemClock.elapsedRealtime() - startedMs}" +
                " speechMs=${if (speechStartMs == 0L) -1 else SystemClock.elapsedRealtime() - speechStartMs}" +
                " mode=${audioManager.mode} GLOBAL=[${global.describe()}]" +
                " TRACK=[${trackChannel?.describe() ?: "not_attached"}]")
        // Independent API reads complement callbacks, and are also non-PCM logs.
        if (phase == "final" || (phase == "interval" && speaking)) {
            MonitorLog.add(context, "OUTPUT_DUAL_DIRECT phase=$phase" +
                " GLOBAL=[${global.direct()}] TRACK=[${trackChannel?.direct() ?: "not_attached"}]")
        }
    }

    /** Start GLOBAL capture before LindaAI begins the voice response. */
    fun start() {
        if (running) return
        val granted = ContextCompat.checkSelfPermission(context, Manifest.permission.RECORD_AUDIO) ==
            PackageManager.PERMISSION_GRANTED
        if (!granted) {
            MonitorLog.add(context, "OUTPUT_DUAL_UNAVAILABLE side=GLOBAL session=0 reason=RECORD_AUDIO_denied")
            return
        }
        running = true
        global.start()
        MonitorLog.add(context, "OUTPUT_DUAL_PROBE_STARTED globalReady=${global.effect != null} mode=${audioManager.mode}")
        main.postDelayed(reporter, 1000L)
    }

    /** Called on main thread with the real ID of the AudioTrack currently playing. */
    fun attachTrack(audioSessionId: Int) {
        if (!running) return
        if (track != null) return
        if (audioSessionId <= 0) {
            MonitorLog.add(context, "OUTPUT_DUAL_UNAVAILABLE side=TRACK session=$audioSessionId reason=invalid_session")
            return
        }
        MonitorLog.add(context, "OUTPUT_DUAL_TRACK_ID session=$audioSessionId mode=${audioManager.mode}")
        track = Channel("TRACK", audioSessionId).also { it.start() }
    }

    /** Called when the first nonempty PCM has been submitted to AudioTrack. */
    fun playbackStarted() {
        if (!running || speaking) return
        report("before_speech")
        synchronized(mutex) {
            speaking = true
            speechStartMs = SystemClock.elapsedRealtime()
        }
        MonitorLog.add(context, "OUTPUT_DUAL_SPEECH_STARTED trackSession=${track?.id ?: -1}")
    }

    fun finish(reason: String) {
        if (!running) return
        report("final")
        MonitorLog.add(context, "OUTPUT_DUAL_RESULT reason=$reason" +
            " GLOBAL=[${global.describe()}] TRACK=[${track?.describe() ?: "not_attached"}]")
        running = false
        main.removeCallbacks(reporter)
        global.close()
        track?.close()
        track = null
        MonitorLog.add(context, "OUTPUT_DUAL_FINISHED reason=$reason")
    }
}

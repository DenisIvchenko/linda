package com.skycatslab.angelika

/** Deterministic PCM16-LE mono 16 kHz -> 24 kHz conversion (3/2 ratio).
 * The realtime capture feeds evenly sized 100-ms input chunks so chunk
 * boundaries stay on the exact same sample grid. No container/WAV headers.
 */
internal object Pcm16Resampler {
    fun from16kTo24k(input: ByteArray): ByteArray {
        val samples = input.size / 2
        if (samples == 0) return ByteArray(0)
        val outputSamples = samples * 3 / 2
        val out = ByteArray(outputSamples * 2)
        fun sample(index: Int): Int {
            val i = index.coerceIn(0, samples - 1) * 2
            return ((input[i].toInt() and 0xff) or (input[i + 1].toInt() shl 8)).toShort().toInt()
        }
        for (i in 0 until outputSamples) {
            val base = (i * 2) / 3
            val rem = (i * 2) % 3
            val left = sample(base)
            val right = sample(base + 1)
            val interpolated = ((left * (3 - rem) + right * rem) / 3).coerceIn(-32768, 32767)
            out[i * 2] = (interpolated and 0xff).toByte()
            out[i * 2 + 1] = ((interpolated shr 8) and 0xff).toByte()
        }
        return out
    }
}

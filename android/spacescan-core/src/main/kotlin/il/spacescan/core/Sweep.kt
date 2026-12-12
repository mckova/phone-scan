package il.spacescan.core

import kotlin.math.PI
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.sin

/** Exponential sine sweep, identical to pipeline/spacescan/acoustic.py Sweep.signal(). */
object SweepSignal {
    fun generate(f0: Double = 100.0, f1: Double = 16000.0, duration: Double = 2.5, sampleRate: Int = 48000): FloatArray {
        val n = (duration * sampleRate).toInt()
        val r = ln(f1 / f0)
        val fade = (0.01 * sampleRate).toInt()
        return FloatArray(n) { i ->
            val t = i.toDouble() / sampleRate
            var x = sin(2 * PI * f0 * duration / r * (exp(t * r / duration) - 1))
            if (i < fade) x *= i.toDouble() / (fade - 1)
            if (i >= n - fade) x *= (n - 1 - i).toDouble() / (fade - 1)
            x.toFloat()
        }
    }

    /** Mono 16-bit PCM WAV, as stored in the bundle. */
    fun wav(samples: ShortArray, sampleRate: Int): ByteArray {
        val b = java.nio.ByteBuffer.allocate(44 + samples.size * 2).order(java.nio.ByteOrder.LITTLE_ENDIAN)
        b.put("RIFF".toByteArray()).putInt(36 + samples.size * 2).put("WAVE".toByteArray())
        b.put("fmt ".toByteArray()).putInt(16).putShort(1).putShort(1).putInt(sampleRate).putInt(sampleRate * 2)
            .putShort(2).putShort(16)
        b.put("data".toByteArray()).putInt(samples.size * 2)
        for (s in samples) b.putShort(s)
        return b.array()
    }
}

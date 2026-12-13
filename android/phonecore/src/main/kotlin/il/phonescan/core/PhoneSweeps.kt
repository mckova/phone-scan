package il.phonescan.core

import il.spacescan.core.AcousticEvent
import il.spacescan.core.AudioChunkRecord
import il.spacescan.core.AudioStreamWriter
import il.spacescan.core.SweepSignal
import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.roundToInt

/**
 * The add-on's sweep schedule (device spec v6 / CADABRA acoustic module), played on the PHONE speaker
 * and recorded by the PHONE mics while the user keeps walking:
 * exponential sweep 150 Hz - 15 kHz, 0.5 s, then 1.5 s of silence, every 2 s; 10 s of room noise first.
 *
 * Same signal formula as pipeline/spacescan/acoustic.py Sweep.signal() (via the shared SweepSignal),
 * so the cloud deconvolves phone recordings exactly like add-on recordings.
 */
object DeviceSchedule {
    /** Phone signal band: near-inaudible 18-20 kHz chirp (May, 2026-12-12), not the add-on's audible 150 Hz-15 kHz
     *  sweep. Same timing as the add-on. High band only: no room reverberation below 18 kHz is measured. */
    const val F0 = 18_000.0
    const val F1 = 20_000.0
    const val SWEEP_S = 0.5
    const val PERIOD_S = 2.0
    const val AMBIENT_S = 10.0
    const val SAMPLE_RATE = 48_000
    /** Each cut recording starts this long before the sweep's presentation time, to absorb timestamp error.
     *  Kept short: the cloud looks for the direct sound in the first 10 ms of each response (acceptance A3),
     *  as on the add-on, where the speaker is 5 cm from the mics. */
    const val PRE_ROLL_S = 0.005
}

/** One period of the train (sweep + silence), mono float, for a looping static AudioTrack / AVAudioPlayerNode. */
fun sweepPeriod(sampleRate: Int = DeviceSchedule.SAMPLE_RATE, level: Float = 0.7f): FloatArray {
    val sweep = SweepSignal.generate(DeviceSchedule.F0, DeviceSchedule.F1, DeviceSchedule.SWEEP_S, sampleRate)
    val out = FloatArray((DeviceSchedule.PERIOD_S * sampleRate).roundToInt())
    for (i in sweep.indices) out[i] = sweep[i] * level
    return out
}

/** Phone float PCM (interleaved, -1..1) -> the add-on's int24 chunk record, so the shared AudioStreamWriter
 *  stores phone audio in the same WAV layout as the add-on's array audio. */
fun floatToInt24Chunk(deviceNs: Long, sampleRate: Int, channels: Int, firstSample: Long, pcm: FloatArray, n: Int = pcm.size): AudioChunkRecord {
    require(n % channels == 0)
    val b = ByteArray(n * 3)
    for (i in 0 until n) {
        val v = (pcm[i].coerceIn(-1f, 1f) * 8_388_607f).roundToInt()
        b[3 * i] = v.toByte(); b[3 * i + 1] = (v shr 8).toByte(); b[3 * i + 2] = (v shr 16).toByte()
    }
    return AudioChunkRecord(deviceNs, sampleRate, channels, 2, firstSample, b)
}

/**
 * After the scan: cuts one raw recording per sweep out of the continuous phone recording (all channels,
 * int24, untouched) and describes it for acoustic.json. The cloud deconvolves it (kind = raw, as the
 * v0 phone path) and finds the direct sound itself, so output latency only needs to be inside the pre-roll.
 *
 * [sweepStarts] = scan-clock seconds at which each sweep left the speaker (AudioTrack.getTimestamp /
 * AVAudioPlayerNode host time, converted to the scan clock).
 */
class SweepCutter(private val segments: List<AudioStreamWriter.Segment>, private val dir: File) {
    data class Cut(val event: AcousticEvent, val name: String, val wav: ByteArray)

    fun cut(sweepStarts: List<Double>, speakerMicM: Double, temperatureC: Double = 22.0): List<Cut> {
        val out = mutableListOf<Cut>()
        val len = DeviceSchedule.PERIOD_S
        for ((k, ts) in sweepStarts.withIndex()) {
            val t0 = ts - DeviceSchedule.PRE_ROLL_S
            val seg = segments.firstOrNull { s -> t0 >= s.tStart && t0 + len <= s.tStart + s.frames.toDouble() / s.sampleRate }
                ?: continue // the sweep fell on a recording gap: skip it rather than splice
            require(seg.sampleFormat == 2) { "phone audio is stored as int24" }
            val first = ((t0 - seg.tStart) * seg.sampleRate).roundToInt().toLong()
            val frames = (len * seg.sampleRate).roundToInt()
            val frameBytes = 3 * seg.channels
            val pcm = ByteArray(frames * frameBytes)
            RandomAccessFile(File(dir, seg.file.substringAfterLast('/')), "r").use { f ->
                f.seek(44 + first * frameBytes); f.readFully(pcm)
            }
            val name = "media/sweeps/sweep_%04d.wav".format(k + 1)
            val ev = AcousticEvent("sw${k + 1}", t = ts + DeviceSchedule.SWEEP_S / 2, audio = name,
                f0 = DeviceSchedule.F0, f1 = DeviceSchedule.F1, duration = DeviceSchedule.SWEEP_S,
                sampleRate = seg.sampleRate, gap = DeviceSchedule.PERIOD_S - DeviceSchedule.SWEEP_S - DeviceSchedule.PRE_ROLL_S,
                temperatureC = temperatureC, speakerMicM = speakerMicM, source = "phone",
                rawPeakDbfs = peakDbfs(pcm, seg.channels))
            out += Cut(ev, name, wav24(pcm, seg.channels, seg.sampleRate))
        }
        return out
    }

    companion object {
        fun wav24(pcm: ByteArray, channels: Int, sampleRate: Int): ByteArray {
            val h = ByteBuffer.allocate(44 + pcm.size).order(ByteOrder.LITTLE_ENDIAN)
            h.put("RIFF".toByteArray()).putInt(36 + pcm.size).put("WAVE".toByteArray())
            h.put("fmt ".toByteArray()).putInt(16).putShort(1).putShort(channels.toShort()).putInt(sampleRate)
                .putInt(sampleRate * 3 * channels).putShort((3 * channels).toShort()).putShort(24)
            h.put("data".toByteArray()).putInt(pcm.size).put(pcm)
            return h.array()
        }

        fun peakDbfs(pcm: ByteArray, channels: Int): List<Double> {
            val peak = IntArray(channels)
            var i = 0
            while (i + 2 < pcm.size) {
                val v = (pcm[i].toInt() and 0xff) or ((pcm[i + 1].toInt() and 0xff) shl 8) or (pcm[i + 2].toInt() shl 16)
                val c = (i / 3) % channels
                if (kotlin.math.abs(v) > peak[c]) peak[c] = kotlin.math.abs(v)
                i += 3
            }
            return peak.map { if (it == 0) -300.0 else Math.round(200 * kotlin.math.log10(it / 8_388_607.0)) / 10.0 }
        }
    }
}

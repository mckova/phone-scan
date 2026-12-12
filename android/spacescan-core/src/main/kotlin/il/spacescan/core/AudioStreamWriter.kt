package il.spacescan.core

import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Writes the add-on's continuous multichannel audio to WAV segments exactly as it arrives
 * (all channels, original sample format, no resampling or mixdown). One segment per
 * [segmentSeconds]; a new segment also starts after a gap, so every file is gap-free and its
 * start time on the scan clock is exact. The bundle lists the segments in audio_streams.json.
 */
class AudioStreamWriter(private val dir: File, private val segmentSeconds: Int = 60, private val streamId: Int = 0) {
    data class Segment(val file: String, val tStart: Double, val sampleRate: Int, val channels: Int,
                       val sampleFormat: Int, var frames: Long = 0, val streamId: Int = 0)

    val segments = mutableListOf<Segment>()
    var droppedFrames = 0L; private set
    private var raf: RandomAccessFile? = null
    private var cur: Segment? = null
    private var nextSample = -1L

    /** [tStart] = scan-clock seconds of the chunk's first sample. */
    @Synchronized fun add(tStart: Double, r: AudioChunkRecord) {
        require(r.streamId == streamId) { "stream ${r.streamId} given to the writer of stream $streamId" }
        val c = cur
        val gap = nextSample >= 0 && r.firstSample != nextSample
        if (gap && r.firstSample > nextSample) droppedFrames += r.firstSample - nextSample
        if (c == null || gap || c.sampleRate != r.sampleRate || c.channels != r.channels ||
            c.sampleFormat != r.sampleFormat || c.frames >= segmentSeconds.toLong() * r.sampleRate) open(tStart, r)
        raf!!.write(r.pcm, 0, r.frames * r.bytesPerSample * r.channels)
        cur!!.frames += r.frames
        nextSample = r.firstSample + r.frames
    }

    private fun open(t: Double, r: AudioChunkRecord) {
        close()
        dir.mkdirs()
        val s = Segment("media/audio/s%d_seg_%04d.wav".format(streamId, segments.size + 1), t, r.sampleRate, r.channels,
            r.sampleFormat, streamId = streamId)
        segments += s
        cur = s
        raf = RandomAccessFile(File(dir, s.file.substringAfterLast('/')), "rw").apply { setLength(0); write(ByteArray(44)) }
    }

    /** Finishes the open segment (fills in the WAV header). */
    @Synchronized fun close() {
        val f = raf ?: return
        val s = cur!!
        val bps = when (s.sampleFormat) { 1 -> 2; 2 -> 3; else -> 4 }
        val data = s.frames * bps * s.channels
        val h = ByteBuffer.allocate(44).order(ByteOrder.LITTLE_ENDIAN)
        h.put("RIFF".toByteArray()).putInt((36 + data).toInt()).put("WAVE".toByteArray())
        h.put("fmt ".toByteArray()).putInt(16).putShort(if (s.sampleFormat == 3) 3 else 1).putShort(s.channels.toShort())
            .putInt(s.sampleRate).putInt(s.sampleRate * bps * s.channels).putShort((bps * s.channels).toShort()).putShort((bps * 8).toShort())
        h.put("data".toByteArray()).putInt(data.toInt())
        f.seek(0); f.write(h.array()); f.close()
        raf = null; cur = null
    }

    /** Segment files for the bundle, keyed by their path inside it. */
    fun media(): Map<String, ByteArray> = segments.associate { it.file to File(dir, it.file.substringAfterLast('/')).readBytes() }
}

/** One writer per audio stream id (main array, optional ultrasonic channel...). */
class AudioStreams(private val dir: File, private val segmentSeconds: Int = 60) {
    private val writers = sortedMapOf<Int, AudioStreamWriter>()
    @Synchronized fun add(tStart: Double, r: AudioChunkRecord) =
        writers.getOrPut(r.streamId) { AudioStreamWriter(dir, segmentSeconds, r.streamId) }.add(tStart, r)
    @Synchronized fun close() = writers.values.forEach { it.close() }
    val segments get() = writers.values.flatMap { it.segments }
    val droppedFrames get() = writers.values.sumOf { it.droppedFrames }
    fun media(): Map<String, ByteArray> = writers.values.fold(emptyMap()) { m, w -> m + w.media() }
}

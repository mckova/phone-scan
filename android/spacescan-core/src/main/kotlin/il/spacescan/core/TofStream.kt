package il.spacescan.core

import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Frame stream of the USB-C add-on (PROPOSAL v1, see docs/usb-protocol.md).
 *
 * The same byte stream is carried either over a TCP socket (the add-on enumerates as a
 * USB network adapter, CDC-NCM, which iPhone accepts without MFi) or over a raw USB bulk
 * endpoint on Android. Little endian:
 *
 *   u32  magic 'TOF1' (0x31464F54)
 *   u16  width, u16 height              (54 x 42, or binned)
 *   u64  sensor timestamp, ns           (add-on clock; the phone estimates the offset)
 *   u16  range_mm[width*height]         (0 = no target)
 *   u8   confidence[width*height]       (0..255)
 */
object TofStream {
    const val MAGIC = 0x31464F54
    const val HEADER = 4 + 2 + 2 + 8

    /** Parses one frame if [b] (in read mode) holds a whole one; skips bytes up to the next magic. */
    fun parse(b: ByteBuffer): DepthFrame? {
        b.order(ByteOrder.LITTLE_ENDIAN)
        while (b.remaining() >= 4 && b.getInt(b.position()) != MAGIC) b.get()
        if (b.remaining() < HEADER) return null
        val p = b.position()
        val w = b.getShort(p + 4).toInt() and 0xffff
        val h = b.getShort(p + 6).toInt() and 0xffff
        val n = w * h
        if (n == 0 || n > 512 * 512) { b.get(); return parse(b) } // corrupt header: resync
        if (b.remaining() < HEADER + n * 3) return null
        val ts = b.getLong(p + 8)
        b.position(p + HEADER)
        val ranges = FloatArray(n) {
            val mm = b.short.toInt() and 0xffff
            if (mm == 0) Float.NaN else mm / 1000f
        }
        val conf = FloatArray(n) { (b.get().toInt() and 0xff) / 255f }
        return DepthFrame(ts, w, h, ranges, conf)
    }

    /** Reads frames from any byte stream (socket, USB bulk adapter, recorded file) until it ends. */
    fun read(input: InputStream, onFrame: (DepthFrame) -> Unit, isRunning: () -> Boolean = { true }) {
        val chunk = ByteArray(64 * 1024)
        val acc = ByteBuffer.allocate(512 * 1024).order(ByteOrder.LITTLE_ENDIAN)
        while (isRunning()) {
            val n = input.read(chunk)
            if (n < 0) break
            if (acc.remaining() < n) acc.clear() // overflow: drop and resync on next magic
            acc.put(chunk, 0, n)
            acc.flip()
            while (true) onFrame(parse(acc) ?: break)
            acc.compact()
        }
    }

    /** Encoder, used by tests, the recorder and as reference for the firmware. */
    fun encode(f: DepthFrame): ByteArray {
        val n = f.width * f.height
        val b = ByteBuffer.allocate(HEADER + n * 3).order(ByteOrder.LITTLE_ENDIAN)
        b.putInt(MAGIC).putShort(f.width.toShort()).putShort(f.height.toShort()).putLong(f.timestampNs)
        for (r in f.ranges) b.putShort(if (r.isNaN()) 0 else (r * 1000f).toInt().coerceIn(1, 65535).toShort())
        for (c in f.confidence) b.put((c * 255f).toInt().coerceIn(0, 255).toByte())
        return b.array()
    }
}

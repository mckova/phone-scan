package il.spacescan.core

import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.CRC32

/**
 * Decoder for the stock firmware of the RemiFM USB-LiDAR-VL53L9 board (USB CDC serial,
 * VID:PID cafe:4010), protocol v1 as documented in its firmware/app/protocol.h:
 *
 *   sync 0xA5 0x5A | type u8 | version u8 | seq u32 | t_us u64 | length u32 | payload | crc32 (zlib)
 *
 * Host -> device commands are single ASCII bytes ('C' calibration, 'L' LiDAR on, 'l' off,
 * 'I'/'i' IMU on/off, 'V' info).
 *
 * LiDAR frames are ST *raw* frames (14 842 bytes). Turning them into ranges needs ST's
 * vl53l9-transform-c library plus the sensor's calibration blob (PKT_LIDAR_CALIB); that runs
 * through JNI in the app (see docs/usb-protocol.md). This class only does the framing.
 */
object RemiFmStream {
    const val VID = 0xCAFE
    const val PID = 0x4010
    const val PKT_INFO = 0x01
    const val PKT_LOG = 0x02
    const val PKT_STATUS = 0x03
    const val PKT_IMU = 0x10
    const val PKT_LIDAR_FRAME = 0x20
    const val PKT_LIDAR_CALIB = 0x21
    const val HEADER = 20
    const val MAX_PAYLOAD = 16384
    const val RAW_FRAME_SIZE = 14842
    const val CALIB_SIZE = 2332

    class Packet(val type: Int, val seq: Long, val tUs: Long, val payload: ByteArray)

    /** Header of a PKT_LIDAR_FRAME payload, followed by the raw ST frame. */
    class RawLidarFrame(val frame: Long, val width: Int, val height: Int, val tUs: Long, val raw: ByteArray)

    class Stats { var packets = 0L; var crcErrors = 0L; var seqGaps = 0L; internal var lastSeq = -1L }

    /** One packet if [b] (read mode) holds a whole valid one. Bad CRC: skip a byte and resync. */
    fun parse(b: ByteBuffer, stats: Stats = Stats()): Packet? {
        b.order(ByteOrder.LITTLE_ENDIAN)
        while (true) {
            while (b.remaining() >= 2 && !(b.get(b.position()) == 0xA5.toByte() && b.get(b.position() + 1) == 0x5A.toByte())) b.get()
            if (b.remaining() < HEADER) return null
            val p = b.position()
            val len = b.getInt(p + 16)
            if (len < 0 || len > MAX_PAYLOAD) { b.get(); continue }
            if (b.remaining() < HEADER + len + 4) return null
            val crc = CRC32()
            val arr = ByteArray(HEADER + len)
            b.get(p, arr)
            crc.update(arr)
            val want = b.getInt(p + HEADER + len).toLong() and 0xffffffffL
            if (crc.value != want) { stats.crcErrors++; b.get(); continue }
            b.position(p + HEADER + len + 4)
            val seq = b.getInt(p + 4).toLong() and 0xffffffffL
            if (stats.lastSeq >= 0 && seq != ((stats.lastSeq + 1) and 0xffffffffL)) stats.seqGaps++
            stats.lastSeq = seq
            stats.packets++
            return Packet(arr[2].toInt() and 0xff, seq, b.getLong(p + 8), arr.copyOfRange(HEADER, HEADER + len))
        }
    }

    fun lidarFrame(p: Packet): RawLidarFrame? {
        if (p.type != PKT_LIDAR_FRAME || p.payload.size < 12) return null
        val b = ByteBuffer.wrap(p.payload).order(ByteOrder.LITTLE_ENDIAN)
        val frame = b.getInt(0).toLong() and 0xffffffffL
        val w = b.getShort(4).toInt() and 0xffff
        val h = b.getShort(6).toInt() and 0xffff
        val size = b.getInt(8)
        if (size != p.payload.size - 12) return null
        return RawLidarFrame(frame, w, h, p.tUs, p.payload.copyOfRange(12, p.payload.size))
    }

    fun read(input: InputStream, onPacket: (Packet) -> Unit, stats: Stats = Stats(), isRunning: () -> Boolean = { true }) {
        val chunk = ByteArray(64 * 1024)
        val acc = ByteBuffer.allocate(256 * 1024).order(ByteOrder.LITTLE_ENDIAN)
        while (isRunning()) {
            val n = input.read(chunk)
            if (n < 0) break
            if (acc.remaining() < n) acc.clear()
            acc.put(chunk, 0, n)
            acc.flip()
            while (true) onPacket(parse(acc, stats) ?: break)
            acc.compact()
        }
    }

    /** Encoder (tests, replay tools). Mirrors the firmware's proto_tx.c. */
    fun encode(type: Int, seq: Long, tUs: Long, payload: ByteArray): ByteArray {
        val b = ByteBuffer.allocate(HEADER + payload.size + 4).order(ByteOrder.LITTLE_ENDIAN)
        b.put(0xA5.toByte()).put(0x5A.toByte()).put(type.toByte()).put(1)
            .putInt(seq.toInt()).putLong(tUs).putInt(payload.size).put(payload)
        val crc = CRC32(); crc.update(b.array(), 0, HEADER + payload.size)
        b.putInt(crc.value.toInt())
        return b.array()
    }
}

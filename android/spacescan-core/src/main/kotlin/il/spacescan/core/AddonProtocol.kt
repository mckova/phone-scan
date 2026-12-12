package il.spacescan.core

import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/**
 * Add-on v1 (option 1 hardware: ESP32-P4 + STEVAL-VL53L9 + MLX90640 + SHT40 + LiPo).
 * See docs/addon-protocol-v1.md. One byte stream on TCP 5760, carried over the add-on's
 * Wi-Fi access point (192.168.8.1), USB-C as a network adapter (CDC-NCM, 192.168.7.1), or
 * reassembled from BLE notifications. Little endian.
 *
 *   TOF1: legacy header, see [TofStream]
 *   other: u32 magic | u32 length | u64 device ns | payload[length]
 *
 * Unknown magics are skipped by their length, so newer firmware never breaks older apps.
 * No barometer or compass on this hardware (removed 2026-12-10).
 */
sealed interface AddonRecord { val deviceNs: Long }

data class TofRecord(val frame: DepthFrame) : AddonRecord { override val deviceNs get() = frame.timestampNs }

/** SHT40 (+ optional light sensor). Temperature reads high inside the case: trust humidity more. */
data class EnvRecord(override val deviceNs: Long, val humidityPct: Float, val temperatureC: Float, val lux: Float?) : AddonRecord

/** MLX90640, row major, degrees C. */
class ThermalRecord(override val deviceNs: Long, val width: Int, val height: Int, val celsius: FloatArray,
                    val ambientC: Float?) : AddonRecord {
    fun at(col: Int, row: Int) = celsius[row * width + col]
}

data class BatteryRecord(override val deviceNs: Long, val percent: Int, val charging: Boolean) : AddonRecord

data class ImuRecord(override val deviceNs: Long, val accel: Vec3, val gyro: Vec3) : AddonRecord

/** A sweep recorded on the add-on: the raw WAV file bytes (48 kHz, as captured, no processing). */
class WavRecord(override val deviceNs: Long, val wav: ByteArray) : AddonRecord

/**
 * Continuous raw audio from the add-on's array, as captured: no mixdown, no gain per channel.
 * [deviceNs] is the time of the first sample; [firstSample] counts samples since the stream
 * started, so a gap (lost chunk) is visible. Sample formats: 1 = int16, 2 = int24 (3 bytes),
 * 3 = float32. Channel meaning (AmbiX W,Y,Z,X or raw capsules) comes from status.audio.
 * [streamId]: 0 = the main array; others (e.g. an ultrasonic channel at its own rate) are
 * separate streams with their own rate, format and sample counter.
 */
class AudioChunkRecord(override val deviceNs: Long, val sampleRate: Int, val channels: Int, val sampleFormat: Int,
                       val firstSample: Long, val pcm: ByteArray, val streamId: Int = 0) : AddonRecord {
    val bytesPerSample get() = when (sampleFormat) { 1 -> 2; 2 -> 3; 3 -> 4; else -> error("sample format $sampleFormat") }
    val frames get() = pcm.size / (bytesPerSample * channels)
}

/** A piece of a file stored on the add-on (sweep impulse responses, sweep log), sent on file_get. */
/** "Mark this moment": the user pressed the add-on's button (kind 1 = short press). The app opens a quick tag. */
data class MarkRecord(override val deviceNs: Long, val kind: Int) : AddonRecord

class FileChunkRecord(override val deviceNs: Long, val name: String, val offset: Long, val data: ByteArray) : AddonRecord

/** Clock echo: [phoneSendNs] is what the phone wrote into the CLK1 request. */
data class ClockRecord(override val deviceNs: Long, val phoneSendNs: Long) : AddonRecord

data class UnknownRecord(override val deviceNs: Long, val magic: Int, val length: Int) : AddonRecord

object AddonProtocol {
    fun magic(s: String) = s.toByteArray().let { (it[0].toInt() and 0xff) or ((it[1].toInt() and 0xff) shl 8) or ((it[2].toInt() and 0xff) shl 16) or ((it[3].toInt() and 0xff) shl 24) }
    val ENV1 = magic("ENV1"); val THM1 = magic("THM1"); val BAT1 = magic("BAT1"); val IMU1 = magic("IMU1")
    val CLK1 = magic("CLK1"); val WAV1 = magic("WAV1"); val AUD1 = magic("AUD1"); val FIL1 = magic("FIL1"); val MRK1 = magic("MRK1")
    const val HEADER = 16
    const val MAX_RECORD = 8 * 1024 * 1024
    const val DATA_PORT = 5760
    const val COMMAND_PORT = 5761
    const val WIFI_HOST = "192.168.8.1"
    const val USB_HOST = "192.168.7.1"
    private val known by lazy { setOf(ENV1, THM1, BAT1, IMU1, CLK1, WAV1, AUD1, FIL1, MRK1) }

    /** One record if [b] (read mode) holds a whole one; null = need more bytes. Resyncs on garbage. */
    fun parse(b: ByteBuffer): AddonRecord? {
        b.order(ByteOrder.LITTLE_ENDIAN)
        while (true) {
            if (b.remaining() < HEADER) return null
            val p = b.position()
            val m = b.getInt(p)
            if (m == TofStream.MAGIC) return TofStream.parse(b)?.let { TofRecord(it) }
            val len = b.getInt(p + 4)
            if (len < 0 || len > MAX_RECORD || !plausible(m)) { b.get(); continue }
            if (b.remaining() < HEADER + len) return null
            val ts = b.getLong(p + 8)
            val body = b.duplicate().order(ByteOrder.LITTLE_ENDIAN).position(p + HEADER).limit(p + HEADER + len) as ByteBuffer
            b.position(p + HEADER + len)
            return decode(m, ts, len, body)
        }
    }

    /** A known magic, or 4 printable ASCII chars (a future record type): anything else is garbage. */
    private fun plausible(m: Int) = m in known || (0..3).all { ((m ushr (8 * it)) and 0xff) in 0x30..0x5a }

    private fun decode(m: Int, ts: Long, len: Int, d: ByteBuffer): AddonRecord = when {
        m == ENV1 && len >= 8 -> EnvRecord(ts, d.float, d.float, if (len >= 12) d.float else null)
        m == THM1 && len >= 4 -> {
            val w = d.short.toInt() and 0xffff; val h = d.short.toInt() and 0xffff
            if (len < 4 + 2 * w * h) UnknownRecord(ts, m, len)
            else {
                val c = FloatArray(w * h) { (d.short.toInt() and 0xffff) / 100f - 273.15f }
                ThermalRecord(ts, w, h, c, if (d.remaining() >= 4) d.float else null)
            }
        }
        m == BAT1 && len >= 2 -> BatteryRecord(ts, d.get().toInt() and 0xff, d.get().toInt() != 0)
        m == IMU1 && len >= 24 -> ImuRecord(ts, Vec3(d.float.toDouble(), d.float.toDouble(), d.float.toDouble()),
            Vec3(d.float.toDouble(), d.float.toDouble(), d.float.toDouble()))
        m == CLK1 && len >= 8 -> ClockRecord(ts, d.long)
        m == WAV1 -> WavRecord(ts, ByteArray(len).also { d.get(it) })
        m == AUD1 && len >= 20 -> {
            val sid = d.short.toInt() and 0xffff; d.short // reserved
            AudioChunkRecord(ts, d.int, d.short.toInt() and 0xffff, d.short.toInt() and 0xffff, d.long,
                ByteArray(len - 20).also { d.get(it) }, sid)
        }
        m == MRK1 && len >= 1 -> MarkRecord(ts, d.get().toInt() and 0xff)
        m == FIL1 && len >= 10 -> {
            val nl = d.short.toInt() and 0xffff
            val name = ByteArray(nl).also { d.get(it) }.decodeToString()
            val off = d.long
            FileChunkRecord(ts, name, off, ByteArray(d.remaining()).also { d.get(it) })
        }
        else -> UnknownRecord(ts, m, len)
    }

    fun read(input: InputStream, onRecord: (AddonRecord) -> Unit, isRunning: () -> Boolean = { true }) {
        val chunk = ByteArray(64 * 1024)
        var acc = ByteBuffer.allocate(1024 * 1024).order(ByteOrder.LITTLE_ENDIAN)
        while (isRunning()) {
            val n = input.read(chunk)
            if (n < 0) break
            if (acc.remaining() < n) {
                // a WAV record can be larger than the buffer: grow up to the limit, else resync
                acc = if (acc.capacity() < MAX_RECORD * 2) ByteBuffer.allocate(acc.capacity() * 2).order(ByteOrder.LITTLE_ENDIAN).also { acc.flip(); it.put(acc) }
                else acc.also { it.clear() }
            }
            acc.put(chunk, 0, n)
            acc.flip()
            while (true) onRecord(parse(acc) ?: break)
            acc.compact()
        }
    }

    // ---------------------------------------------------------------- encoders (tests, reference for firmware)
    fun record(magic: Int, ts: Long, payload: ByteArray): ByteArray =
        ByteBuffer.allocate(HEADER + payload.size).order(ByteOrder.LITTLE_ENDIAN)
            .putInt(magic).putInt(payload.size).putLong(ts).put(payload).array()

    fun encode(r: AddonRecord): ByteArray = when (r) {
        is TofRecord -> TofStream.encode(r.frame)
        is MarkRecord -> record(MRK1, r.deviceNs, byteArrayOf(r.kind.toByte()))
        is EnvRecord -> record(ENV1, r.deviceNs, le(if (r.lux != null) 12 else 8).putFloat(r.humidityPct).putFloat(r.temperatureC).also { b -> r.lux?.let { b.putFloat(it) } }.array())
        is ThermalRecord -> record(THM1, r.deviceNs, le(4 + 2 * r.celsius.size + (if (r.ambientC != null) 4 else 0)).apply {
            putShort(r.width.toShort()); putShort(r.height.toShort())
            r.celsius.forEach { putShort(Math.round((it + 273.15f) * 100f).toShort()) }
            r.ambientC?.let { putFloat(it) }
        }.array())
        is BatteryRecord -> record(BAT1, r.deviceNs, byteArrayOf(r.percent.toByte(), if (r.charging) 1 else 0))
        is ImuRecord -> record(IMU1, r.deviceNs, le(24).apply { listOf(r.accel, r.gyro).forEach { putFloat(it.x.toFloat()); putFloat(it.y.toFloat()); putFloat(it.z.toFloat()) } }.array())
        is FileChunkRecord -> r.name.toByteArray().let { nb ->
            record(FIL1, r.deviceNs, le(2 + nb.size + 8 + r.data.size).putShort(nb.size.toShort()).put(nb).putLong(r.offset).put(r.data).array())
        }
        is ClockRecord -> record(CLK1, r.deviceNs, le(8).putLong(r.phoneSendNs).array())
        is WavRecord -> record(WAV1, r.deviceNs, r.wav)
        is AudioChunkRecord -> record(AUD1, r.deviceNs, le(20 + r.pcm.size).putShort(r.streamId.toShort()).putShort(0).putInt(r.sampleRate).putShort(r.channels.toShort())
            .putShort(r.sampleFormat.toShort()).putLong(r.firstSample).put(r.pcm).array())
        is UnknownRecord -> record(r.magic, r.deviceNs, ByteArray(r.length))
    }

    private fun le(n: Int) = ByteBuffer.allocate(n).order(ByteOrder.LITTLE_ENDIAN)
}

/**
 * Device clock -> phone clock. The phone sends CLK1 with its own send time; the add-on echoes it
 * with its clock. offset = device - (send + rtt/2); the sample with the smallest round trip wins
 * (least queueing), and the fit also follows slow drift between the two crystals.
 */
class ClockSync {
    private data class S(val phone: Long, val offset: Long, val rtt: Long)
    private val samples = ArrayList<S>()
    private val raw = ArrayList<LongArray>()

    @Synchronized
    fun add(phoneSendNs: Long, deviceNs: Long, phoneRecvNs: Long) {
        val rtt = phoneRecvNs - phoneSendNs
        if (rtt < 0) return
        samples += S(phoneSendNs + rtt / 2, deviceNs - (phoneSendNs + rtt / 2), rtt)
        raw += longArrayOf(phoneSendNs, deviceNs, phoneRecvNs)
    }

    /** Every ping of the scan as (phone send ns, device ns, phone receive ns): goes into the bundle so the
     *  cloud can put files that waited on the add-on's SD (device clock) on scan time, refitted over the
     *  whole scan. */
    @Synchronized
    fun samples(): List<LongArray> = raw.map { it.copyOf() }

    val ready get() = samples.isNotEmpty()
    val bestRttNs get() = samples.minOfOrNull { it.rtt }

    /** Phone time of a device timestamp. Uses the lowest-RTT third of samples; linear in time for drift. */
    fun toPhoneNs(deviceNs: Long): Long {
        check(ready) { "no clock samples yet" }
        val good = samples.sortedBy { it.rtt }.take(maxOf(1, samples.size / 3)).sortedBy { it.phone }
        if (good.size < 2 || good.last().phone - good.first().phone < 1_000_000_000L) return deviceNs - good.first().offset
        val mx = good.map { it.phone.toDouble() }.average(); val my = good.map { it.offset.toDouble() }.average()
        val slope = good.sumOf { (it.phone - mx) * (it.offset - my) } / good.sumOf { (it.phone - mx) * (it.phone - mx) }
        // offset(p) = my + slope (p - mx); device = p + offset(p)  =>  p = (device - my + slope mx) / (1 + slope)
        return ((deviceNs - my + slope * mx) / (1 + slope)).toLong()
    }
}

/** Command channel, TCP 5761: one JSON object per line each way. */
object AddonCommands {
    fun start(id: Int) = """{"cmd":"start","id":$id}"""
    fun stop(id: Int) = """{"cmd":"stop","id":$id}"""
    fun status(id: Int) = """{"cmd":"status","id":$id}"""
    fun clock(id: Int, phoneNs: Long) = """{"cmd":"clock","id":$id,"phone_ns":$phoneNs}"""
    fun rate(id: Int, tofHz: Int, thermalHz: Int) = """{"cmd":"rate","id":$id,"tof_hz":$tofHz,"thermal_hz":$thermalHz}"""
    /** The add-on plays the sweep on its speaker and records on its mic; the WAV comes back as WAV1. */
    fun sweep(id: Int, f0: Double = 100.0, f1: Double = 16000.0, duration: Double = 2.5, sampleRate: Int = 48000, gap: Double = 0.6) =
        """{"cmd":"sweep","id":$id,"f0":$f0,"f1":$f1,"duration":$duration,"sample_rate":$sampleRate,"gap":$gap}"""

    fun otaBegin(id: Int, size: Int, sha256: String, version: String, signatureB64: String) =
        """{"cmd":"ota_begin","id":$id,"size":$size,"sha256":"$sha256","version":"$version","signature":"$signatureB64"}"""
    fun otaChunk(id: Int, offset: Int, dataB64: String) = """{"cmd":"ota_chunk","id":$id,"offset":$offset,"data":"$dataB64"}"""
    fun otaEnd(id: Int) = """{"cmd":"ota_end","id":$id}"""
    fun otaConfirm(id: Int) = """{"cmd":"ota_confirm","id":$id}"""

    /**
     * Scan mode (CADABRA acoustic module spec, 2026-12-10): the add-on records [ambientS] seconds of
     * room noise, then plays an ESS sweep every [interval] s for as long as the scan runs, computes
     * each sweep's impulse response on board and stores one file per sweep (all mics).
     */
    fun scanStart(id: Int, f0: Double = 150.0, f1: Double = 15000.0, duration: Double = 0.5, gap: Double = 1.5,
                  interval: Double = 2.0, ambientS: Double = 10.0, irSeconds: Double = 0.8, scan: String = "") =
        """{"cmd":"scan_start","id":$id,"scan":"$scan","sweep":{"f0":$f0,"f1":$f1,"duration":$duration,"gap":$gap,"interval":$interval,"ir_s":$irSeconds},"ambient_s":$ambientS}"""
    fun scanStop(id: Int) = """{"cmd":"scan_stop","id":$id}"""
    fun filesList(id: Int) = """{"cmd":"files_list","id":$id}"""
    fun fileGet(id: Int, name: String, offset: Long, length: Int) = """{"cmd":"file_get","id":$id,"name":"$name","offset":$offset,"length":$length}"""
    /** Status LED, app-level states only (the device itself shows sweep blink, tag, low battery and
     *  "data waiting on the microSD"): "room_end" (green), "attention" (e.g. mount re-check needed),
     *  "auto" (back to the device's own states). */
    fun led(id: Int, state: String): String {
        require(state in setOf("room_end", "attention", "auto")) { "unknown LED state" }
        return """{"cmd":"led","id":$id,"state":"$state"}"""
    }
    fun fileDelete(id: Int, name: String) = """{"cmd":"file_delete","id":$id,"name":"$name"}"""

    /** Minimal field reader for the replies (flat JSON, no nesting needed). */
    fun field(json: String, key: String): String? =
        Regex("\"" + Regex.escape(key) + "\"\\s*:\\s*(\"((?:[^\"\\\\]++|\\\\.)*+)\"|[^,}\\]]+)").find(json)?.let { m -> if (m.groupValues[1].startsWith("\"")) m.groupValues[2] else m.groupValues[1].trim() }
}

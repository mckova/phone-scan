package il.spacescan.core

import java.io.BufferedReader
import java.io.InputStream
import java.io.Writer
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.LinkedBlockingQueue
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread

/**
 * One connection to the v1 add-on, independent of how the bytes travel (Wi-Fi socket, USB
 * network socket, BLE reassembled stream). The app gives it the data stream (5760), the
 * command channel (5761) and the phone clock that ARCore frames use; it hands back every
 * record already converted to phone time, so LiDAR frames, thermal frames, humidity samples
 * and sweeps all line up with the camera poses.
 */
class AddonSession(
    private val data: InputStream,
    private val cmdIn: BufferedReader,
    private val cmdOut: Writer,
    private val phoneClockNs: () -> Long,
    private val closeTransport: () -> Unit = {}, // closes the sockets / BLE link; unblocks the readers
) : AutoCloseable {
    interface Listener {
        fun onDepth(frame: DepthFrame) {}
        fun onEnv(phoneNs: Long, r: EnvRecord) {}
        fun onThermal(phoneNs: Long, r: ThermalRecord) {}
        fun onBattery(r: BatteryRecord) {}
        fun onAudio(phoneNs: Long, r: AudioChunkRecord) {}
        fun onMark(phoneNs: Long, r: MarkRecord) {}
        fun onError(e: Throwable) {}
    }

    data class Status(val firmware: String, val serial: String, val sensors: List<String>, val battery: Int?, val raw: String,
                      val geometryJson: String? = null)
    class SweepResult(val wav: ByteArray, val startPhoneNs: Long, val speakerMicM: Double?)

    val clock = ClockSync()
    @Volatile var battery: BatteryRecord? = null; private set
    /**
     * LiDAR mounting rotation about its optical axis, from status geometry "lidar_rotation_deg"
     * (v1 layout: 180, the board is mounted upside down). Frames are turned back to sensor-upright
     * before fusion, so the per-phone extrinsics stay those of an upright sensor.
     */
    @Volatile var lidarRotationDeg = 0; private set
    @Volatile private var statusSeen = false // records wait until the clock and the mounting are known
    @Volatile private var running = true
    private val ids = AtomicInteger(1)
    private val replies = ConcurrentHashMap<Int, LinkedBlockingQueue<String>>()
    private val wavs = LinkedBlockingQueue<WavRecord>()
    private val fileChunks = LinkedBlockingQueue<FileChunkRecord>()
    private val early = ArrayList<AddonRecord>() // records that arrive before the clock is known

    fun start(listener: Listener) {
        this.listener = listener
        thread(name = "addon-data", isDaemon = true) {
            try { AddonProtocol.read(data, { onRecord(it, listener) }) { running } } catch (e: Exception) { if (running) listener.onError(e) }
        }
        thread(name = "addon-cmd", isDaemon = true) {
            try {
                while (running) {
                    val line = cmdIn.readLine() ?: break
                    AddonCommands.field(line, "id")?.toIntOrNull()?.let { replies[it]?.offer(line) }
                }
            } catch (e: Exception) { if (running) listener.onError(e) }
        }
        thread(name = "addon-clock", isDaemon = true) {
            var k = 0
            while (running) {
                try { send(AddonCommands.clock(ids.getAndIncrement(), phoneClockNs())) } catch (e: Exception) { if (running) listener.onError(e); break }
                Thread.sleep(if (k++ < 10) 200 else 5000) // dense at first, then follow drift
            }
        }
    }

    @Synchronized private fun onRecord(r: AddonRecord, l: Listener) {
        if (r is ClockRecord) {
            clock.add(r.phoneSendNs, r.deviceNs, phoneClockNs())
            flush(l)
            return
        }
        if (r is BatteryRecord) { battery = r; l.onBattery(r); return }
        if (r is WavRecord) { wavs.offer(r); return }
        if (r is FileChunkRecord) { fileChunks.offer(r); return }
        if (!clock.ready || !statusSeen) { synchronized(early) { if (early.size < 2000) early += r }; return }
        flush(l)
        dispatch(r, l)
    }

    private var listener: Listener? = null
    @Synchronized private fun flush(l: Listener) {
        if (!clock.ready || !statusSeen) return
        val pending = synchronized(early) { early.toList().also { early.clear() } }
        pending.forEach { dispatch(it, l) }
    }

    private fun dispatch(r: AddonRecord, l: Listener) {
        when (r) {
            is TofRecord -> r.frame.let {
                val rot = lidarRotationDeg == 180
                l.onDepth(DepthFrame(clock.toPhoneNs(it.timestampNs), it.width, it.height,
                    if (rot) it.ranges.reversedArray() else it.ranges, if (rot) it.confidence.reversedArray() else it.confidence))
            }
            is EnvRecord -> l.onEnv(clock.toPhoneNs(r.deviceNs), r)
            is ThermalRecord -> l.onThermal(clock.toPhoneNs(r.deviceNs), r)
            is AudioChunkRecord -> l.onAudio(clock.toPhoneNs(r.deviceNs), r)
            is MarkRecord -> l.onMark(clock.toPhoneNs(r.deviceNs), r)
            else -> Unit // IMU (alignment only), unknown future records
        }
    }

    @Synchronized private fun send(line: String) { cmdOut.write(line); cmdOut.write("\n"); cmdOut.flush() }

    private fun request(make: (Int) -> String, timeoutMs: Long): String {
        val id = ids.getAndIncrement()
        val q = LinkedBlockingQueue<String>().also { replies[id] = it }
        try {
            send(make(id))
            return q.poll(timeoutMs, TimeUnit.MILLISECONDS) ?: error("add-on did not answer ${make(id)}")
        } finally { replies.remove(id) }
    }

    fun status(): Status {
        val s = request(AddonCommands::status, 2000)
        val sensors = Regex("\"sensors\"\\s*:\\s*\\[([^]]*)]").find(s)?.groupValues?.get(1)
            ?.split(',')?.map { it.trim().trim('"') }?.filter { it.isNotEmpty() } ?: emptyList()
        return Status(AddonCommands.field(s, "fw") ?: "unknown", AddonCommands.field(s, "serial") ?: "unknown",
            sensors, AddonCommands.field(s, "battery")?.toIntOrNull(), s, objectField(s, "geometry")).also { st ->
            val rot = st.geometryJson?.let { AddonCommands.field(it, "lidar_rotation_deg") }?.toDoubleOrNull()?.toInt() ?: 0
            require(rot == 0 || rot == 180) { "unsupported LiDAR mounting rotation $rot" }
            lidarRotationDeg = rot
            statusSeen = true
            listener?.let { flush(it) }
        }
    }

    /** A nested JSON object value, by brace matching (status.geometry). */
    private fun objectField(json: String, key: String): String? {
        val i = json.indexOf("\"$key\"").takeIf { it >= 0 } ?: return null
        val start = json.indexOf('{', i).takeIf { it >= 0 } ?: return null
        var depth = 0
        for (k in start until json.length) {
            if (json[k] == '{') depth++
            if (json[k] == '}' && --depth == 0) return json.substring(start, k + 1)
        }
        return null
    }

    /**
     * Firmware update over the command channel (same on Wi-Fi, USB and BLE). Names and fields as
     * in the hardware thread's simulation (lidar-acoustic/sim/test_ota.py); replies are
     * {"ok": bool, "err": code, "offset": n}.
     *   ota_begin {version, size, sha256, signature} -> {ok, offset}: offset > 0 resumes an
     *       interrupted transfer of the same image. Refusals: busy_scanning, battery_low (<30%),
     *       too_large, not_newer, bad_signature.
     *   ota_chunk {offset, data(base64)} -> {ok, offset = next}; bad_offset carries the right one.
     *   ota_end -> the add-on checks size + SHA-256 (+ signature), marks the idle slot pending and
     *       reboots into it ({ok, reboot: true}).
     * After reconnecting, [confirmFirmware] checks the new version runs and sends ota_confirm;
     * an unconfirmed image is rolled back on the next boot.
     */
    fun updateFirmware(image: ByteArray, version: String, signatureB64: String, chunk: Int = 4096,
                       progress: (Int, Int) -> Unit = { _, _ -> }) {
        val sha = java.security.MessageDigest.getInstance("SHA-256").digest(image).joinToString("") { "%02x".format(it) }
        val begin = request({ AddonCommands.otaBegin(it, image.size, sha, version, signatureB64) }, 10_000)
        fail(begin, "update refused")
        var off = AddonCommands.field(begin, "offset")?.toIntOrNull()?.coerceIn(0, image.size) ?: 0
        val b64 = java.util.Base64.getEncoder()
        var badOffsets = 0
        while (off < image.size) {
            val end = minOf(image.size, off + chunk)
            val r = request({ AddonCommands.otaChunk(it, off, b64.encodeToString(image.copyOfRange(off, end))) }, 10_000)
            val next = AddonCommands.field(r, "offset")?.toIntOrNull()
            if (AddonCommands.field(r, "err") == "bad_offset" && next != null && badOffsets++ < 3) { off = next; continue }
            fail(r, "update failed at $off")
            off = next ?: end
            progress(off, image.size)
        }
        fail(request(AddonCommands::otaEnd, 30_000), "update rejected")
    }

    /** After the reboot: the new version must be running; then it is made permanent. */
    fun confirmFirmware(version: String) {
        val st = status()
        check(st.firmware == version) { "add-on runs ${st.firmware}, expected $version (rolled back?)" }
        fail(request(AddonCommands::otaConfirm, 5_000), "confirm failed")
    }

    private fun fail(reply: String, what: String) {
        if (AddonCommands.field(reply, "ok") == "false") error("$what: ${AddonCommands.field(reply, "err") ?: reply}")
    }

    // ------------------------------------------------------------------ scan mode + files on the add-on

    /** tier 1 = goes live during the scan (sweeps, ambient, env, reduced LiDAR); 2 = full-rate extras. */
    data class DeviceFile(val name: String, val size: Long, val sha256: String, val tier: Int = 1)

    fun scanStart(scan: String = "") = fail(request({ AddonCommands.scanStart(it, scan = scan) }, 5_000), "scan start")
    fun scanStop() = fail(request(AddonCommands::scanStop, 5_000), "scan stop")

    fun listFiles(): List<DeviceFile> {
        val r = request(AddonCommands::filesList, 10_000)
        fail(r, "files_list")
        return Regex("""\{[^{}]*"name"[^{}]*}""").findAll(r).map { m ->
            DeviceFile(AddonCommands.field(m.value, "name")!!, AddonCommands.field(m.value, "size")!!.toLong(),
                AddonCommands.field(m.value, "sha256") ?: "", AddonCommands.field(m.value, "tier")?.toIntOrNull() ?: 1)
        }.toList()
    }

    /**
     * Pulls one file (BLE or TCP). [have] = bytes already received in an earlier, interrupted
     * attempt; the transfer continues from there. Verified against the add-on's SHA-256.
     */
    fun fetchFile(f: DeviceFile, have: ByteArray = ByteArray(0), chunk: Int = 4096, progress: (Long) -> Unit = {}): ByteArray {
        val out = java.io.ByteArrayOutputStream().apply { write(have) }
        var tries = 0
        while (out.size() < f.size) {
            val off = out.size().toLong()
            fileChunks.clear()
            val r = request({ AddonCommands.fileGet(it, f.name, off, chunk) }, 10_000)
            fail(r, "file_get ${f.name}")
            val c = fileChunks.poll(5_000, TimeUnit.MILLISECONDS)
            if (c == null || c.name != f.name || c.offset != off) { check(++tries <= 5) { "file ${f.name}: no data at $off" }; continue }
            out.write(c.data); progress(out.size().toLong())
        }
        val bytes = out.toByteArray()
        if (f.sha256.isNotEmpty()) {
            val sha = java.security.MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
            check(sha == f.sha256) { "file ${f.name} corrupted in transfer" }
        }
        return bytes
    }

    /** One piece of a file on the add-on's microSD, for relaying straight to the cloud (nothing kept on the phone). */
    fun readChunk(name: String, offset: Long, length: Int): ByteArray {
        repeat(5) {
            fileChunks.clear()
            fail(request({ AddonCommands.fileGet(it, name, offset, length) }, 10_000), "file_get $name")
            val c = fileChunks.poll(5_000, TimeUnit.MILLISECONDS)
            if (c != null && c.name == name && c.offset == offset) return c.data
        }
        error("file $name: no data at $offset")
    }

    /** Only after the cloud confirmed the file's SHA-256 (RelayUploader does this). */
    fun deleteFile(name: String) = fail(request({ AddonCommands.fileDelete(it, name) }, 5_000), "file_delete $name")

    fun startStream() { request(AddonCommands::start, 2000) }
    fun stopStream() { request(AddonCommands::stop, 2000) }

    /** The add-on plays the sweep on its speaker and records it on its own mic (raw, 48 kHz). */
    fun sweep(timeoutMs: Long = 10_000): SweepResult {
        wavs.clear()
        val reply = request({ AddonCommands.sweep(it) }, timeoutMs)
        AddonCommands.field(reply, "error")?.let { error("sweep failed: $it") }
        val wav = wavs.poll(timeoutMs, TimeUnit.MILLISECONDS) ?: error("no sweep recording")
        val startDev = AddonCommands.field(reply, "t_start_ns")?.toLongOrNull() ?: wav.deviceNs
        return SweepResult(wav.wav, clock.toPhoneNs(startDev), AddonCommands.field(reply, "speaker_mic_m")?.toDoubleOrNull())
    }

    override fun close() {
        running = false
        runCatching { closeTransport() } // a blocked readLine holds the reader's lock: close the transport, not the reader
        runCatching { data.close() }
    }
}

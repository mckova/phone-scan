package il.phonescan.core

import il.spacescan.core.AudioStreamWriter
import il.spacescan.core.Author
import il.spacescan.core.AuthorRole
import il.spacescan.core.Quat
import il.spacescan.core.RecordingNotice
import il.spacescan.core.ScanBundleWriter
import il.spacescan.core.SweepSignal
import il.spacescan.core.Trajectory
import il.spacescan.core.Vec3
import il.spacescan.core.VideoInfo
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import java.util.zip.ZipFile
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
import kotlin.random.Random
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class PhoneSweepsTest {
    private val fs = DeviceSchedule.SAMPLE_RATE

    /** Simulates the phone: a looping sweep train heard by 2 mics with different delays + noise, recorded in
     *  ~20 ms chunks into the shared AudioStreamWriter, then cut per sweep. */
    private fun record(dir: File, seconds: Double, tRec0: Double, tPlay0: Double, delays: IntArray): AudioStreamWriter {
        val period = sweepPeriod(fs)
        val rnd = Random(1)
        val w = AudioStreamWriter(dir)
        val total = (seconds * fs).toInt()
        val chunk = 960
        var first = 0L
        while (first < total) {
            val n = minOf(chunk, total - first.toInt())
            val pcm = FloatArray(n * 2)
            for (i in 0 until n) for (c in 0..1) {
                val t = tRec0 + (first + i).toDouble() / fs
                val k = ((t - tPlay0) * fs).toInt() - delays[c]
                val s = if (k >= 0) period[k % period.size] * 0.5f else 0f
                pcm[2 * i + c] = s + (rnd.nextFloat() - 0.5f) * 1e-3f
            }
            w.add(tRec0 + first.toDouble() / fs, floatToInt24Chunk(0, fs, 2, first, pcm))
            first += n
        }
        w.close()
        return w
    }

    @Test fun `each cut holds its sweep after the pre-roll, both channels, 24-bit`() {
        val dir = Files.createTempDirectory("ps").toFile()
        val tPlay0 = 10.0
        val w = record(dir, 20.0, tRec0 = 9.0, tPlay0 = tPlay0, delays = intArrayOf(40, 50)) // residual after presentation timestamps: ~1 ms (acoustic path + converter)
        val starts = (0 until 4).map { tPlay0 + it * DeviceSchedule.PERIOD_S }
        val cuts = SweepCutter(w.segments, dir).cut(starts, speakerMicM = 0.12)
        assertEquals(4, cuts.size)
        val sweep = SweepSignal.generate(DeviceSchedule.F0, DeviceSchedule.F1, DeviceSchedule.SWEEP_S, fs)
        val quad = run { // same chirp, 90 degrees shifted (cos instead of sin), same fades
            val r = kotlin.math.ln(DeviceSchedule.F1 / DeviceSchedule.F0); val d = DeviceSchedule.SWEEP_S
            FloatArray(sweep.size) { i -> val t = i.toDouble() / fs
                val ph = 2 * kotlin.math.PI * DeviceSchedule.F0 * d / r * (kotlin.math.exp(t * r / d) - 1)
                val s0 = kotlin.math.sin(ph); if (kotlin.math.abs(s0) > 1e-3) (sweep[i] / s0 * kotlin.math.cos(ph)).toFloat()
                else kotlin.math.cos(ph).toFloat() * (if (i < 480) i / 479f else if (i >= sweep.size - 480) (sweep.size - 1 - i) / 479f else 1f) }
        }
        for (c in cuts) {
            val b = ByteBuffer.wrap(c.wav).order(ByteOrder.LITTLE_ENDIAN)
            assertEquals(2, b.getShort(22).toInt()); assertEquals(fs, b.getInt(24)); assertEquals(24, b.getShort(34).toInt())
            val frames = (c.wav.size - 44) / 6
            assertEquals((DeviceSchedule.PERIOD_S * fs).toInt(), frames)
            for (ch in 0..1) {
                val x = DoubleArray(frames) { i ->
                    val o = 44 + i * 6 + ch * 3
                    ((c.wav[o].toInt() and 0xff) or ((c.wav[o + 1].toInt() and 0xff) shl 8) or (c.wav[o + 2].toInt() shl 16)).toDouble()
                }
                // brute-force matched filter around the expected lag (pre-roll + mic delay)
                val expect = (DeviceSchedule.PRE_ROLL_S * fs).toInt() + intArrayOf(40, 50)[ch]
                // 18-20 kHz is narrowband, so the raw correlation has several near-equal carrier peaks:
                // take the envelope (in-phase + quadrature reference) to find the true arrival
                val lag = (expect - 50..expect + 50).maxBy { l ->
                    val c = sweep.indices.sumOf { i -> x[l + i] * sweep[i] }
                    val q = sweep.indices.sumOf { i -> x[l + i] * quad[i] }
                    c * c + q * q
                }
                assertTrue(kotlin.math.abs(expect - lag) <= 1, "channel $ch expected $expect but was $lag")
            }
            assertTrue(c.event.rawPeakDbfs!!.all { it in -10.0..-8.0 }, "${c.event.rawPeakDbfs}") // 0.7 x 0.5 = -9.1 dBFS
        }
        assertEquals(starts[1] + 0.25, cuts[1].event.t, 1e-9)
        assertEquals("phone", cuts[0].event.source)
    }

    @Test fun `a sweep on a recording gap is skipped, not spliced`() {
        val dir = Files.createTempDirectory("ps").toFile()
        val w = record(dir, 5.0, tRec0 = 0.0, tPlay0 = 0.5, delays = intArrayOf(0, 0))
        val cuts = SweepCutter(w.segments, dir).cut(listOf(0.5, 4.0), speakerMicM = 0.1)
        assertEquals(listOf("sw1"), cuts.map { it.event.id })
    }

    @Test fun `local files are listed by tier with hashes and removed only on delete`() {
        val root = Files.createTempDirectory("lf").toFile()
        File(root, "media/sweeps").mkdirs(); File(root, "media/video").mkdirs()
        File(root, "media/sweeps/sweep_0001.wav").writeBytes(ByteArray(100) { it.toByte() })
        File(root, "media/video/rgb.mp4").writeBytes(ByteArray(10))
        val lf = LocalFiles(root)
        val l = lf.list().associateBy { it.name }
        assertEquals(1, l["media/sweeps/sweep_0001.wav"]!!.tier); assertEquals(2, l["media/video/rgb.mp4"]!!.tier)
        assertEquals(LocalFiles.sha256(File(root, "media/video/rgb.mp4")), l["media/video/rgb.mp4"]!!.sha256)
        assertEquals(ByteArray(10) { (it + 5).toByte() }.toList(), lf.read("media/sweeps/sweep_0001.wav", 5, 10).toList())
        lf.delete("media/video/rgb.mp4")
        assertEquals(100L, lf.pendingBytes())
    }

    /**
     * A whole phone-only scan through PhoneScanSession, the way the app drives it: 60 s walk around a 4 x 3 x 2.6 m
     * room, ARCore-like poses + depth images (ray cast), phone audio with the sweep train, a note, a video file.
     * tools/check_phone_bundle.py feeds the result to the real cloud ingest.
     * Output path: env PHONESCAN_BUNDLE_OUT (written to a temp dir when unset).
     */
    @Test fun `phone-only scan session writes a bundle the cloud can take`() {
        val out = System.getenv("PHONESCAN_BUNDLE_OUT")?.takeIf { it.isNotEmpty() }?.let { File(it) } ?: File(Files.createTempDirectory("b").toFile(), "phone.sscan")
        out.parentFile.mkdirs()
        val work = Files.createTempDirectory("scan").toFile()
        val s = PhoneScanSession(work, "Pixel 8 Pro (simulated)", "ARCore raw depth")
        s.bootNowNs = { 5_000_000_000_000L + 61_000_000_000L }
        val boot0 = 5_000_000_000_000L
        val (w, h, f) = Triple(160, 120, 120.0)
        for (i in 0..1800) { // 30 fps
            val t = i / 30.0
            val a = if (t < 10) 0.0 else (t - 10) / 50 * 2 * Math.PI
            // AR world (Y up): room x 0..4, z -3..0, y 0..2.6; walk an ellipse at 1.4 m, looking outwards
            val px = 2.0 + 1.0 * cos(a); val pz = -1.5 + 0.8 * sin(a); val py = 1.4
            val yaw = a + Math.PI / 2 * (i % 4) // look around: four directions in turn
            val q = doubleArrayOf(0.0, sin(yaw / 2), 0.0, cos(yaw / 2))
            val ns = boot0 + (t * 1e9).toLong()
            s.onPose(ns, px, py, pz, q[0], q[1], q[2], q[3])
            if (i % 3 != 0) continue // depth at 10 fps
            val depth = FloatArray(w * h); val conf = FloatArray(w * h) { 0.9f }
            val rot = Quat(q[0], q[1], q[2], q[3])
            for (v in 0 until h) for (u in 0 until w) {
                val rc = Vec3((u + 0.5 - w / 2) / f, -(v + 0.5 - h / 2) / f, -1.0).normalized()
                val d = rot.rotate(rc)
                var tm = Double.MAX_VALUE
                fun hit(o: Double, dd: Double, lo: Double, hi: Double) {
                    if (dd > 1e-9) tm = minOf(tm, (hi - o) / dd) else if (dd < -1e-9) tm = minOf(tm, (lo - o) / dd)
                }
                hit(px, d.x, 0.0, 4.0); hit(py, d.y, 0.0, 2.6); hit(pz, d.z, -3.0, 0.0)
                depth[v * w + u] = (tm * -rc.z).toFloat()
            }
            s.onDepth(ns, w, h, depth, conf, f, f, w / 2.0, h / 2.0)
        }
        s.addNote("n1", boot0 + 20_000_000_000L, 4.0, 1.0, -1.5, "סדק בקיר מזרחי", "defect")
        s.setVideoIntrinsics(1400.0, 1400.0, 960.0, 540.0, 1920, 1080)
        File(s.filesRoot, "media/video/arcore.mp4").apply { parentFile.mkdirs() }.writeBytes(ByteArray(4096) { 1 })
        val rec = record(s.audioDir, 60.0, tRec0 = 0.0, tPlay0 = DeviceSchedule.AMBIENT_S, delays = intArrayOf(40, 46))
        val starts = generateSequence(DeviceSchedule.AMBIENT_S) { it + DeviceSchedule.PERIOD_S }.takeWhile { it + 2.0 <= 60.0 }.toList()
        val r = s.finish(out, PhoneAudioInfo("UNPROCESSED", 2, 48000, true, "builtin_stereo"), rec.segments, starts, 0.12,
            "media/video/arcore.mp4", Author("u-test", AuthorRole.INSPECTOR), true to true,
            RecordingNotice(-3.0, "he-1", false, false), 65.0 to 50.0)
        assertEquals(25, r.sweeps)
        assertTrue(r.points > 10_000, "points ${r.points}")
        ZipFile(out).use { z ->
            val m = String(z.getInputStream(z.getEntry("manifest.json")).readBytes())
            assertTrue("\"capture_kind\": \"phone_only\"" in m && "media/video/frame_times.bin" in m, m)
        }
        // copy the heavy files next to the bundle for tools/check_phone_bundle.py
        val files = File(out.parentFile, out.nameWithoutExtension + "_files").apply { deleteRecursively() }
        s.filesRoot.copyRecursively(files)
        println("phone bundle: $out (${r.sweeps} sweeps, ${r.points} points, ${r.deviceFiles} files, ${r.pendingBytes / 1_000_000} MB waiting)")
    }
}

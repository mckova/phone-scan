package il.phonescan.core

import il.spacescan.core.AmbientAudio
import il.spacescan.core.AudioStreamWriter
import il.spacescan.core.Author
import il.spacescan.core.DepthFrame
import il.spacescan.core.Note
import il.spacescan.core.PointFusion
import il.spacescan.core.Pose
import il.spacescan.core.Quat
import il.spacescan.core.RecordingNotice
import il.spacescan.core.ScanBundleWriter
import il.spacescan.core.SensorIntrinsics
import il.spacescan.core.Trajectory
import il.spacescan.core.Vec3
import il.spacescan.core.VideoInfo
import il.spacescan.core.yUpToZUp
import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.time.Instant
import java.util.TreeMap

/**
 * Everything a phone-only scan collects, with no Android or iOS types, so it is tested on any JVM.
 * The platform layer (ARCore activity) feeds it poses, depth images and the recorded audio; at the end it
 * writes the same light .sscan bundle as the add-on path and leaves the heavy files under [filesRoot]
 * (media/...) for LocalFiles + RelayUploader, which delete them once the cloud has verified them.
 *
 * Clock: every input is in phone boot-clock nanoseconds; scan time 0 = the first tracked frame.
 */
class PhoneScanSession(private val workDir: File, private val device: String, private val depthName: String) {
    val filesRoot = File(workDir, "files").apply { mkdirs() }
    val audioDir = File(workDir, "audio").apply { mkdirs() }
    private val trajectory = Trajectory()
    private val poses = TreeMap<Long, Pose>()
    private var fusion: PointFusion? = null
    private var intrinsics: SensorIntrinsics? = null
    private var t0Ns: Long? = null
    private var utcT0: String? = null
    private val frameTimes = ArrayList<Double>()
    private var videoIntrinsics: DoubleArray? = null
    private var videoSize = 0 to 0
    val notes = mutableListOf<Note>()
    var depthFrames = 0; private set

    @Synchronized fun scanTime(bootNs: Long): Double {
        val t0 = t0Ns ?: bootNs.also {
            t0Ns = it
            utcT0 = Instant.ofEpochMilli(System.currentTimeMillis() - (bootNowNs() - it) / 1_000_000).toString()
        }
        return (bootNs - t0) / 1e9
    }

    /** Overridable for tests; on Android = SystemClock.elapsedRealtimeNanos(). */
    var bootNowNs: () -> Long = { System.nanoTime() }

    /** One tracked camera frame (AR world, Y up, ARCore/ARKit camera pose). Also a video frame time. */
    @Synchronized fun onPose(bootNs: Long, tx: Double, ty: Double, tz: Double, qx: Double, qy: Double, qz: Double, qw: Double) {
        val pose = Pose(Vec3(tx, ty, tz), Quat(qx, qy, qz, qw))
        poses[bootNs] = pose
        while (poses.size > 120) poses.pollFirstEntry()
        val t = scanTime(bootNs)
        trajectory.add(t, yUpToZUp(pose.translation), pose.rotation)
        frameTimes += t
    }

    fun setVideoIntrinsics(fx: Double, fy: Double, cx: Double, cy: Double, width: Int, height: Int) {
        videoIntrinsics = doubleArrayOf(fx, fy, cx, cy); videoSize = width to height
    }

    /**
     * One depth image (metres along the optical axis, NaN = none; confidence 0..1), pinhole intrinsics at the
     * depth image size. Fused with the camera pose of the same timestamp (ARCore/ARKit give depth per camera frame).
     */
    @Synchronized fun onDepth(bootNs: Long, w: Int, h: Int, depthM: FloatArray, confidence: FloatArray,
                              fx: Double, fy: Double, cx: Double, cy: Double) {
        val pose = poses[bootNs] ?: poses.floorEntry(bootNs)?.takeIf { bootNs - it.key < 40_000_000 }?.value ?: return
        val intr = intrinsics?.takeIf { it.width == w && it.height == h }
            ?: SensorIntrinsics.pinhole(w, h, fx, fy, cx, cy).also { intrinsics = it; fusion = fusion ?: PointFusion(it, Pose.IDENTITY, false, maxRange = 8.0) }
        fusion!!.add(DepthFrame(bootNs, w, h, depthM, confidence), pose)
        depthFrames++
    }

    /** A note pinned at an AR hit point (AR world, Y up). */
    @Synchronized fun addNote(id: String, bootNs: Long, x: Double, y: Double, z: Double, text: String, kind: String = "note",
                              audioName: String? = null) {
        notes += Note(id, yUpToZUp(Vec3(x, y, z)), kind = kind, text = text, audio = audioName, t = scanTime(bootNs))
    }

    data class Result(val bundle: File, val sweeps: Int, val points: Int, val deviceFiles: Int, val pendingBytes: Long)

    /**
     * After the scan: cuts the sweeps out of the phone recording, moves audio into [filesRoot], writes the light
     * bundle. [videoFile] (bundle name, e.g. media/video/arcore.mp4) must already be inside [filesRoot].
     */
    fun finish(bundle: File, audio: PhoneAudioInfo, segments: List<AudioStreamWriter.Segment>, sweepStarts: List<Double>,
               speakerMicM: Double, videoFile: String?, author: Author?, consent: Pair<Boolean, Boolean>,
               notice: RecordingNotice?, depthFovDeg: Pair<Double, Double>): Result {
        val cuts = SweepCutter(segments, audioDir).cut(sweepStarts, speakerMicM)
        for (c in cuts) File(filesRoot, c.name).apply { parentFile.mkdirs() }.writeBytes(c.wav)
        for (s in segments) File(audioDir, s.file.substringAfterLast('/')).copyTo(File(filesRoot, s.file), overwrite = true)
        audioDir.deleteRecursively()
        // video frame times (float64 scan seconds, one per tracked camera frame) next to the video
        val frameTimesName = videoFile?.let { it.substringBeforeLast('/') + "/frame_times.bin" }
        if (videoFile != null) {
            val b = ByteBuffer.allocate(frameTimes.size * 8).order(ByteOrder.LITTLE_ENDIAN)
            frameTimes.forEach { b.putDouble(it) }
            File(filesRoot, frameTimesName!!).apply { parentFile.mkdirs() }.writeBytes(b.array())
        }
        // room noise (CADABRA N2): the start of the continuous recording, before the first sweep
        val seg0 = segments.firstOrNull()
        val ambient = seg0?.let { s0 ->
            val end = (sweepStarts.firstOrNull() ?: (s0.tStart + s0.frames.toDouble() / s0.sampleRate)) - 0.05
            val dur = minOf(DeviceSchedule.AMBIENT_S, end - s0.tStart)
            if (dur >= 1.0) AmbientAudio(s0.file, 0.0, dur) else null
        }
        val lf = LocalFiles(filesRoot)
        val dev = lf.list().map { lf.describe(it.name, it.tier) }
        val pts = synchronized(this) { fusion?.export() ?: FloatArray(0) }
        val intr = intrinsics
        ScanBundleWriter(device, depthName, (intr?.width ?: 0) to (intr?.height ?: 0), depthFovDeg, 8.0).write(
            bundle, pts, notes = notes.toList(), trajectory = trajectory, acoustic = cuts.map { it.event },
            consent = consent, author = author, clockUtcT0 = utcT0, audio = audio.manifest(),
            audioStreams = segments, audioFormat = "capsules", deviceFiles = dev,
            video = videoFile?.let { VideoInfo(it, frameTimes.firstOrNull() ?: 0.0, videoIntrinsics, videoSize.first, videoSize.second, frameTimesName) },
            recordingNotice = notice, ambient = ambient)
        return Result(bundle, cuts.size, pts.size / 4, dev.size, lf.pendingBytes())
    }
}

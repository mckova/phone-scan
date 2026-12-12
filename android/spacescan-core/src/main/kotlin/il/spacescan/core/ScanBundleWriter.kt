package il.spacescan.core

import java.io.File
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream

/** Mirrors pipeline/spacescan/scanformat.py. Keep FORMAT_VERSION in step with it. */
const val FORMAT_VERSION = "0.1"

enum class DefectCategory(val key: String, val hebrew: String) {
    MOISTURE("moisture", "רטיבות"), CRACK("crack", "סדק"), ELECTRICAL("electrical", "חשמל"),
    PLUMBING("plumbing", "אינסטלציה"), FINISH("finish", "גמר"), OTHER("other", "אחר"),
}

enum class AuthorRole(val key: String, val hebrew: String) {
    APPRAISER("appraiser", "שמאי"), INSPECTOR("inspector", "בודק ליקויים"), ENGINEER("engineer", "מהנדס"),
    CONTRACTOR("contractor", "קבלן / שיפוצניק"), SURVEYOR("surveyor", "מודד"), OWNER("owner", "בעל הנכס"),
    TENANT("tenant", "דייר"), OTHER("other", "אחר"),
}

/** A note is also a label: who said what about which spot, and when during the scan. */
data class Note(
    val id: String,
    val position: Vec3, // bundle frame (Z up)
    val kind: String = "defect", // defect | observation | material | note
    val category: DefectCategory = DefectCategory.OTHER,
    val text: String = "",
    val audio: String? = null, // media/<id>.m4a, transcribed server-side
    val photos: List<String> = emptyList(),
    val severity: String? = null,
    val t: Double? = null, // scan clock, seconds
    val authorRole: AuthorRole? = null, // null = the account's role (manifest.author); set only for e.g. a tenant speaking
    val authorId: String? = null, // pseudonymous
    val material: String? = null,
    val tags: List<String> = emptyList(),
)

/** One sweep recording; the phone's position at [t] comes from the trajectory. */
data class AcousticEvent(
    val id: String,
    val t: Double,
    val audio: String, // media/<id>.wav
    val f0: Double = 100.0, val f1: Double = 16000.0, val duration: Double = 2.5,
    val sampleRate: Int = 48000, val gap: Double = 0.6,
    val temperatureC: Double = 22.0, val speakerMicM: Double = 0.15,
    val source: String = "addon", // "addon" (its speaker + mic) | "phone"
    // add-on sweep file metadata (files_list): one 4-mic IR per sweep
    val kind: String? = null, // "ir" when the add-on already deconvolved it
    val irScale: Double? = null,
    val rawPeakDbfs: List<Double>? = null, // per mic, raw recording (acceptance A1)
    val syncFlag: Boolean? = null, // firmware: a mic's direct-path peak > 0.5 sample off the unit's calibrated delay
    val syncDevSamples: List<Double>? = null,
)

/** The on-screen "recording" notice shown before every scan (CADABRA v6 privacy). The scan may not start
 *  until it has been shown and, if other people are present, they have been told. */
data class RecordingNotice(
    val tShown: Double, // scan time, seconds (negative = before the scan started)
    val textVersion: String,
    val othersPresent: Boolean,
    val othersInformed: Boolean,
) {
    /** Why the scan may not start, or null. */
    fun problem(scanStart: Double = 0.0): String? = when {
        tShown > scanStart -> "הודעת \"מקליט\" חייבת להופיע לפני תחילת ההקלטה"
        othersPresent && !othersInformed -> "יש אנשים נוספים במקום: צריך לאשר שהם יודעים שמקליטים"
        else -> null
    }
}

/** One SHT40 reading on the scan clock. */
data class EnvSample(val t: Double, val humidityPct: Float, val temperatureC: Float, val lux: Float? = null)

/** One MLX90640 frame on the scan clock, degrees C, row major. */
class ThermalSample(val t: Double, val width: Int, val height: Int, val celsius: FloatArray)

/**
 * What the add-on is and how it sits on the phone. Offsets are the sensor pose in the phone
 * camera frame (metres, ARCore camera axes), from the one-time calibration of this phone + mount.
 */
data class AddonInfo(
    val model: String = "SpaceScan add-on v1 (ESP32-P4)",
    val firmware: String = "unknown",
    val serial: String = "unknown",
    val transport: String = "unknown", // wifi | usb | ble
    val sensors: List<String> = listOf("VL53L9CX", "MLX90640", "SHT40"),
    val batteryStart: Int? = null,
    val batteryEnd: Int? = null,
    val clockRttMs: Double? = null,
    val clockSamples: List<LongArray> = emptyList(), // ClockSync.samples(): [phone send ns, device ns, phone recv ns]
    val scanT0PhoneNs: Long? = null, // phone ns of scan time 0: scan t = (phone ns - this) / 1e9
    val lidarInCamera: Pose? = null,
    val thermalInCamera: Pose? = null,
    val thermalFovDeg: Pair<Double, Double> = 55.0 to 35.0, // MLX90640-D55
    /** As the add-on reports it in status (sensor positions on its front face, mm); stored verbatim. */
    val geometryJson: String? = null,
)

/** Phone pose samples: t (s), position and orientation in the bundle frame. */
class Trajectory {
    private val rows = ArrayList<DoubleArray>()
    fun add(t: Double, p: Vec3, q: Quat) { rows += doubleArrayOf(t, p.x, p.y, p.z, q.x, q.y, q.z, q.w) }
    val size get() = rows.size
    fun toBytes(): ByteArray {
        val b = ByteBuffer.allocate(rows.size * 64).order(ByteOrder.LITTLE_ENDIAN)
        for (r in rows) for (v in r) b.putDouble(v)
        return b.array()
    }
}

/** From the user's account profile: who made the scan. Every note inherits this role. */
data class Author(val id: String, val role: AuthorRole)

/** Phone video. intrinsics = fx, fy, cx, cy in pixels at width x height (ARCore Camera.getImageIntrinsics or
 *  Camera2 LENS_INTRINSIC_CALIBRATION); the camera pose per frame is the trajectory at that frame's time. */
data class VideoInfo(val file: String, val t0ScanS: Double, val intrinsics: DoubleArray? = null, val width: Int = 0, val height: Int = 0,
                     val frameTimes: String? = null) // media file: float64 scan seconds, one per video frame

/** Room noise for acceptance A2: a file of its own, or a span of a continuous stream (phone-only scans). */
data class AmbientAudio(val file: String, val tStartS: Double? = null, val durationS: Double? = null)

class ScanBundleWriter(
    private val device: String,
    private val sensor: String,
    private val sensorZones: Pair<Int, Int>,
    private val fovDeg: Pair<Double, Double>,
    private val maxRange: Double = 8.8,
) {
    fun write(
        file: File,
        points: FloatArray, // interleaved x, y, z, confidence
        notes: List<Note> = emptyList(),
        property: Map<String, String> = emptyMap(),
        media: Map<String, ByteArray> = emptyMap(),
        trajectory: Trajectory? = null,
        acoustic: List<AcousticEvent> = emptyList(),
        consent: Pair<Boolean, Boolean> = false to false, // (user contributes data, occupant agreed)
        author: Author? = null,
        env: List<EnvSample> = emptyList(),
        thermal: List<ThermalSample> = emptyList(),
        addon: AddonInfo? = null,
        clockUtcT0: String? = null, // ISO 8601 UTC of scan time 0
        audio: Map<String, String> = emptyMap(), // source, sample_rate, channels, noise_suppression, agc...
        audioStreams: List<AudioStreamWriter.Segment> = emptyList(), // continuous raw array audio (files in media)
        audioFormat: String = "ambix", // stream 0: "ambix" (W,Y,Z,X SN3D) | "capsules" (raw A-format, geometry in manifest.addon)
        // files left on the add-on's microSD (not in this bundle): the app relays them to the cloud, never to disk
        deviceFiles: List<AddonSession.DeviceFile> = emptyList(),
        video: VideoInfo? = null, // phone video (relayed like device files); first frame on scan time
        soundTags: List<SoundTag> = emptyList(), // tagged during the recording: user chips, button marks, auto candidates
        recordingNotice: RecordingNotice? = null,
        ambient: AmbientAudio? = null,
    ) {
        require(points.size % 4 == 0)
        ZipOutputStream(file.outputStream().buffered()).use { z ->
            if (soundTags.isNotEmpty()) z.entry("sound_tags.json", ("[" + soundTags.joinToString(",") { g ->
                obj(mapOf("id" to str(g.id), "t_start" to g.tStart.toString(), "t_end" to g.tEnd.toString(),
                    "source" to str(g.source), "origin" to str(g.origin), "confidence" to (g.confidence?.toString() ?: "null"),
                    "suggested" to (g.suggested?.let { str(it) } ?: "null"), "text" to str(g.text),
                    "direction_device" to (g.directionDevice?.joinToString(",", "[", "]") ?: "null")))
            } + "]").toByteArray())
            z.entry("manifest.json", manifest(consent, author, addon, clockUtcT0, audio, thermal.firstOrNull(), deviceFiles, video, recordingNotice, ambient).toByteArray())
            val buf = ByteBuffer.allocate(points.size * 4).order(ByteOrder.LITTLE_ENDIAN)
            buf.asFloatBuffer().put(points)
            z.entry("points.bin", buf.array())
            z.entry("notes.json", notes.joinToString(",\n", "[\n", "\n]") { noteJson(it) }.toByteArray())
            z.entry("property.json", obj(property.mapValues { str(it.value) }).toByteArray())
            trajectory?.let { z.entry("trajectory.bin", it.toBytes()) }
            if (acoustic.isNotEmpty()) z.entry("acoustic.json", acoustic.joinToString(",\n", "[\n", "\n]") { acousticJson(it) }.toByteArray())
            if (env.isNotEmpty()) z.entry("env.json", env.joinToString(",\n", "[\n", "\n]") {
                obj(mapOf("t" to it.t.toString(), "rh" to it.humidityPct.toString(), "temp_c" to it.temperatureC.toString(),
                    "lux" to (it.lux?.toString() ?: "null")))
            }.toByteArray())
            if (thermal.isNotEmpty()) {
                // float32 records [t, c_0 .. c_{w*h-1}]; size in manifest.thermal
                val n = thermal.first().celsius.size
                val tb = ByteBuffer.allocate(thermal.size * (n + 1) * 4).order(ByteOrder.LITTLE_ENDIAN)
                for (f in thermal) { require(f.celsius.size == n); tb.putFloat(f.t.toFloat()); f.celsius.forEach { tb.putFloat(it) } }
                z.entry("thermal.bin", tb.array())
            }
            if (audioStreams.isNotEmpty()) z.entry("audio_streams.json", audioStreams.joinToString(",\n", "[\n", "\n]") {
                obj(mapOf("file" to str(it.file), "t_start" to it.tStart.toString(), "sample_rate" to it.sampleRate.toString(),
                    "channels" to it.channels.toString(), "sample_format" to str(when (it.sampleFormat) { 1 -> "int16"; 2 -> "int24"; else -> "float32" }),
                    "frames" to it.frames.toString(), "stream" to it.streamId.toString(),
                    "format" to str(if (it.streamId == 0) audioFormat else "other"),
                    "channel_labels" to (if (it.streamId == 0 && audioFormat == "ambix" && it.channels == 4) "[\"W\", \"Y\", \"Z\", \"X\"]" else "null")))
            }.toByteArray())
            for ((name, data) in media) z.entry(name, data)
        }
    }

    private fun ZipOutputStream.entry(name: String, data: ByteArray) {
        putNextEntry(ZipEntry(name)); write(data); closeEntry()
    }

    private fun acousticJson(e: AcousticEvent) = obj(
        mapOf(
            "id" to str(e.id), "t" to e.t.toString(), "audio" to str(e.audio),
            "signal" to obj(
                mapOf(
                    "type" to str("exp_sweep"), "f0" to e.f0.toString(), "f1" to e.f1.toString(),
                    "duration" to e.duration.toString(), "sample_rate" to e.sampleRate.toString(), "gap" to e.gap.toString(),
                ),
            ),
            "temperature_c" to e.temperatureC.toString(), "speaker_mic_m" to e.speakerMicM.toString(), "source" to str(e.source),
        ) + listOfNotNull(
            e.kind?.let { "kind" to str(it) }, e.irScale?.let { "ir_scale" to it.toString() },
            e.rawPeakDbfs?.let { "raw_peak_dbfs" to it.joinToString(",", "[", "]") },
            e.syncFlag?.let { "sync_flag" to it.toString() },
            e.syncDevSamples?.let { "sync_dev_samples" to it.joinToString(",", "[", "]") },
        ),
    )

    private fun pose(p: Pose?) = p?.let { "{\"t\": [${it.translation.x}, ${it.translation.y}, ${it.translation.z}], \"q\": [${it.rotation.x}, ${it.rotation.y}, ${it.rotation.z}, ${it.rotation.w}]}" } ?: str("unknown")

    private fun addonJson(a: AddonInfo, th: ThermalSample?) = obj(mapOf(
        "model" to str(a.model), "firmware" to str(a.firmware), "serial" to str(a.serial), "transport" to str(a.transport),
        "sensors" to a.sensors.joinToString(", ", "[", "]") { str(it) },
        "battery_start" to (a.batteryStart?.toString() ?: str("unknown")), "battery_end" to (a.batteryEnd?.toString() ?: str("unknown")),
        "clock_rtt_ms" to (a.clockRttMs?.toString() ?: str("unknown")),
        "clock_samples" to "[" + a.clockSamples.joinToString(",") { "[${it[0]},${it[1]},${it[2]}]" } + "]",
        "scan_t0_phone_ns" to (a.scanT0PhoneNs?.toString() ?: "null"),
        "lidar_in_camera" to pose(a.lidarInCamera), "thermal_in_camera" to pose(a.thermalInCamera),
        "geometry" to (a.geometryJson ?: str("unknown")),
    ) + (th?.let { mapOf("thermal" to obj(mapOf("width" to it.width.toString(), "height" to it.height.toString(),
        "fov_deg" to "[${a.thermalFovDeg.first}, ${a.thermalFovDeg.second}]"))) } ?: emptyMap()))

    private fun manifest(consent: Pair<Boolean, Boolean>, author: Author?, addon: AddonInfo?, clockUtcT0: String?,
                         audio: Map<String, String>, th: ThermalSample?,
                         deviceFiles: List<AddonSession.DeviceFile>, video: VideoInfo?, notice: RecordingNotice?,
                         ambient: AmbientAudio?) = obj(
        mapOf(
            "format_version" to str(FORMAT_VERSION),
            "device" to str(device),
            "sensor" to obj(
                mapOf(
                    "model" to str(sensor),
                    "zones" to "[${sensorZones.first}, ${sensorZones.second}]",
                    "fov_deg" to "[${fovDeg.first}, ${fovDeg.second}]",
                    "max_range_m" to maxRange.toString(),
                ),
            ),
            "frame" to str("world, metres, z up"),
            "consent" to obj(mapOf("data_contribution" to consent.first.toString(), "occupant_consent" to consent.second.toString(),
                "recording_notice" to (notice?.let { n -> obj(mapOf("shown" to "true", "t_shown" to n.tShown.toString(),
                    "text_version" to str(n.textVersion), "others_present" to n.othersPresent.toString(),
                    "others_informed" to n.othersInformed.toString())) } ?: "null"))),
        ) + (author?.let { mapOf("author" to obj(mapOf("id" to str(it.id), "role" to str(it.role.key)))) } ?: emptyMap())
            + (addon?.let { mapOf("addon" to addonJson(it, th)) } ?: emptyMap())
            + (clockUtcT0?.let { mapOf("clock" to obj(mapOf("utc_t0" to str(it), "source" to str("phone")))) } ?: emptyMap())
            + (if (audio.isNotEmpty()) mapOf("audio" to obj(audio.mapValues { (_, v) -> v.toIntOrNull()?.toString() ?: str(v) })) else emptyMap())
            + (if (deviceFiles.isNotEmpty()) mapOf("device_files" to "[" + deviceFiles.joinToString(",") {
                obj(mapOf("name" to str(it.name), "size" to it.size.toString(), "sha256" to str(it.sha256), "tier" to it.tier.toString()))
            } + "]") else emptyMap())
            + (video?.let { mapOf("video" to obj(mapOf("file" to str(it.file), "t0_scan_s" to it.t0ScanS.toString(),
                "clock" to str("elapsedRealtimeNanos"), "frame_times" to (it.frameTimes?.let { f -> str(f) } ?: "null"),
                "intrinsics" to (it.intrinsics?.let { k -> obj(mapOf("fx" to k[0].toString(), "fy" to k[1].toString(),
                    "cx" to k[2].toString(), "cy" to k[3].toString(), "width" to it.width.toString(), "height" to it.height.toString())) } ?: "null")))) }
                ?: emptyMap<String, String>())
            + (ambient?.let { a -> mapOf("ambient_audio" to str(a.file)) + (if (a.tStartS != null && a.durationS != null)
                mapOf("ambient_audio_span" to "[${a.tStartS}, ${a.durationS}]") else emptyMap()) } ?: emptyMap()),
    )

    private fun noteJson(n: Note) = obj(
        mapOf(
            "id" to str(n.id),
            "position" to "[${n.position.x}, ${n.position.y}, ${n.position.z}]",
            "kind" to str(n.kind),
            "category" to str(n.category.key),
            "text" to str(n.text),
            "audio" to (n.audio?.let { str(it) } ?: "null"),
            "photos" to n.photos.joinToString(", ", "[", "]") { str(it) },
            "severity" to (n.severity?.let { str(it) } ?: "null"),
            "t" to (n.t?.toString() ?: "null"),
            "author_role" to (n.authorRole?.let { str(it.key) } ?: "null"),
            "author_id" to (n.authorId?.let { str(it) } ?: "null"),
            "material" to (n.material?.let { str(it) } ?: "null"),
            "tags" to n.tags.joinToString(", ", "[", "]") { str(it) },
        ),
    )

    companion object {
        fun str(s: String): String = buildString {
            append('"')
            for (ch in s) when {
                ch == '"' -> append("\\\"")
                ch == '\\' -> append("\\\\")
                ch == '\n' -> append("\\n")
                ch == '\r' -> append("\\r")
                ch == '\t' -> append("\\t")
                ch < ' ' -> append("\\u%04x".format(ch.code))
                else -> append(ch)
            }
            append('"')
        }

        fun obj(m: Map<String, String>) = m.entries.joinToString(", ", "{", "}") { "${str(it.key)}: ${it.value}" }
    }
}

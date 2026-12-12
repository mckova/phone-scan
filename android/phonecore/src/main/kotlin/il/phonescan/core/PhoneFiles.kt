package il.phonescan.core

import il.spacescan.core.AddonSession
import il.spacescan.core.RelayUploader
import java.io.File
import java.io.RandomAccessFile
import java.security.MessageDigest

/**
 * Phone-only scans have no add-on microSD, so the heavy files (continuous audio, video, full depth)
 * wait in the app's private folder until the cloud has them. Same protocol and order as the add-on
 * relay (RelayUploader + cloud/uploads.py): a file is deleted only after the cloud answers verified
 * (SHA-256 matched), so the phone holds a scan only until the next good connection.
 *
 * Files are kept under [root] with their bundle names (root/media/...).
 */
class LocalFiles(private val root: File) : RelayUploader.Source {
    /** Registers what the light bundle will list in manifest.device_files. */
    fun describe(name: String, tier: Int): AddonSession.DeviceFile {
        val f = File(root, name)
        return AddonSession.DeviceFile(name, f.length(), sha256(f), tier)
    }

    override fun list(): List<RelayUploader.DeviceFile> =
        root.walkTopDown().filter { it.isFile }.map {
            val name = it.relativeTo(root).invariantSeparatorsPath
            RelayUploader.DeviceFile(name, it.length(), sha256(it), tierOf(name))
        }.toList()

    override fun read(name: String, offset: Long, length: Int): ByteArray =
        RandomAccessFile(File(root, name), "r").use { f ->
            val b = ByteArray(length); f.seek(offset); f.readFully(b); b
        }

    override fun delete(name: String) { File(root, name).delete() }

    /** Bytes still waiting on the phone (shown to the user: "not uploaded yet"). */
    fun pendingBytes(): Long = root.walkTopDown().filter { it.isFile }.sumOf { it.length() }

    companion object {
        /** Tier 1 = what the scan is processed with (sweeps); tier 2 = full extras (audio stream, video, depth). */
        fun tierOf(name: String): Int = if ("/sweeps/" in name) 1 else 2

        fun sha256(f: File): String {
            val md = MessageDigest.getInstance("SHA-256")
            f.inputStream().buffered(1 shl 16).use { s ->
                val buf = ByteArray(1 shl 16)
                while (true) { val n = s.read(buf); if (n < 0) break; md.update(buf, 0, n) }
            }
            return md.digest().joinToString("") { "%02x".format(it) }
        }
    }
}

/**
 * How the phone's audio was captured, for manifest.audio (the cloud copies it to package.capture.audio).
 * Phone audio is a different class of data from the add-on's 4-capsule array: 1-2 channels at
 * fixed, model-specific positions, OS signal path. It is labelled so it is never mixed into FOA training.
 */
data class PhoneAudioInfo(
    val source: String, // "UNPROCESSED" | "VOICE_RECOGNITION" | "ios_measurement"
    val channels: Int,
    val sampleRate: Int = DeviceSchedule.SAMPLE_RATE,
    val unprocessedSupported: Boolean,
    val stereoLayout: String? = null, // e.g. "bottom+top" (Android) | "front_stereo" (iOS data source)
) {
    fun manifest(): Map<String, String> = mapOf(
        "source" to "phone_$source".lowercase(),
        "array" to "phone_builtin", // NOT addon_foa: no tetrahedral array, no per-unit calibration
        "sample_rate" to sampleRate.toString(), "channels" to channels.toString(),
        "format" to "capsules", "sample_format" to "int24",
        "noise_suppression" to if (unprocessedSupported) "off" else "unknown",
        "agc" to if (unprocessedSupported) "off" else "unknown",
        "echo_cancellation" to "off",
        "unprocessed_supported" to unprocessedSupported.toString(),
        "stereo_layout" to (stereoLayout ?: "mono"),
        "capture_kind" to "phone_only",
    )
}

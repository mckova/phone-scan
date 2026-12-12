package il.spacescan.core

/**
 * Add-on -> phone -> cloud, with nothing kept on the phone (May, 2026-12-10: a scan is ~660 MB and
 * must not fill people's phones; the app is the only path to the cloud).
 *
 * The add-on's microSD is the store of record. The phone holds ONE chunk in memory at a time: it asks
 * the cloud how much of a file it already has, reads the next chunk from the add-on, sends it, and
 * repeats. When the cloud answers verified (SHA-256 matched) the add-on deletes its copy. If the
 * network or the link drops, nothing is lost: the next run (next connection, hours later) resumes
 * from what the cloud reports. Order (CADABRA, 2026-12-11): room responses (one IR per sweep; their
 * poses are already in the light bundle), then LiDAR, then thermal/env, then background audio, then
 * video. Over BLE only tier 1 is relayed.
 */
class RelayUploader(private val source: Source, private val cloud: Cloud, private val chunk: Int = 256 * 1024) {
    data class DeviceFile(val name: String, val size: Long, val sha256: String, val tier: Int = 1)

    companion object {
        /** Lower goes first. Same rule as the cloud's uploads.priority(). */
        fun priority(name: String): Int {
            val n = name.lowercase()
            return when {
                "/sweeps/sweep_" in n || n.startsWith("sweeps/sweep_") -> 0 // room responses
                "/lidar/" in n || n.endsWith(".rec") -> 1
                "ambient" in n || "/audio/" in n || "aud_" in n -> 3 // background audio
                "/video/" in n || n.endsWith(".mp4") -> 4
                else -> 2 // thermal, env, anything else small
            }
        }
    }
    data class CloudState(val received: Long, val verified: Boolean)

    /** The add-on side (AddonSession over USB, the add-on's Wi-Fi or BLE). */
    interface Source {
        fun list(): List<DeviceFile>
        fun read(name: String, offset: Long, length: Int): ByteArray
        fun delete(name: String)
    }

    /** The cloud side: GET/PUT /v1/scans/{id}/uploads/{name}. put throws Conflict on a 409. */
    interface Cloud {
        fun state(scanId: String, name: String): CloudState
        fun put(scanId: String, name: String, offset: Long, data: ByteArray): CloudState
    }
    class Conflict(val received: Long) : Exception("cloud has $received bytes")
    class Rejected(msg: String) : Exception(msg) // e.g. SHA-256 mismatch: the cloud dropped the file

    /** Where a file of the add-on goes: the cloud scan and the file's name in that scan's manifest. */
    data class Route(val scanId: String, val name: String)

    data class Result(val verified: List<String>, val remaining: List<String>, val bytesSent: Long)

    /** [route]: the add-on names files "<scan uuid>/media/…"; the app knows which cloud scan each uuid is
     *  (after the light bundle went up). Files of a scan not uploaded yet are skipped this time. */
    fun run(route: (DeviceFile) -> Route?, maxTier: Int = 2, onProgress: (String, Long, Long) -> Unit = { _, _, _ -> }): Result {
        val done = mutableListOf<String>(); val left = mutableListOf<String>(); var sent = 0L
        val files = source.list().filter { it.tier <= maxTier }.sortedWith(compareBy({ priority(it.name) }, { it.tier }, { it.name }))
        for (f in files) {
            val (scan, cname) = route(f) ?: continue
            try {
                var st = cloud.state(scan, cname)
                var restarts = 0
                while (!st.verified) {
                    val n = minOf(chunk.toLong(), f.size - st.received).toInt()
                    val bytes = source.read(f.name, st.received, n)
                    st = try { cloud.put(scan, cname, st.received, bytes).also { sent += bytes.size } }
                         catch (c: Conflict) { CloudState(c.received, false) }
                         catch (r: Rejected) { check(++restarts <= 2) { "${f.name}: ${r.message}" }; CloudState(0, false) }
                    onProgress(f.name, st.received, f.size)
                }
                source.delete(f.name) // only now: the cloud has it and the hash matched
                done += f.name
            } catch (e: Exception) {
                left += f.name // link or network gone: stays on the add-on, next run resumes
                if (e is java.io.IOException) break
            }
        }
        return Result(done, left + files.map { it.name }.filter { it !in done && it !in left }, sent)
    }
}

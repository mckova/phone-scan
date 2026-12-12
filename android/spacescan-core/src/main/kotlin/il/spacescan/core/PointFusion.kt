package il.spacescan.core

import kotlin.math.floor

/**
 * Fuses depth frames into a voxel-downsampled point cloud in the bundle frame (Z up, metres).
 *
 * Each voxel keeps the mean of its points and a hit count, so memory stays bounded during a
 * 10-minute scan (~15 fps x 2268 zones = 20M raw points) and density still means something
 * to the plan extractor downstream.
 */
class PointFusion(
    private val intrinsics: SensorIntrinsics,
    private val extrinsics: Pose, // sensor -> camera
    private val radialRanges: Boolean = true,
    val voxel: Double = 0.01,
    private val minConfidence: Float = 0.2f,
    private val maxRange: Double = 8.8,
) {
    private class Acc { var x = 0.0; var y = 0.0; var z = 0.0; var n = 0; var c = 0f }

    private val voxels = HashMap<Long, Acc>(1 shl 20)
    val coverage = Coverage()
    var frames = 0; private set

    /** cameraToWorld: the phone camera pose for this frame, in the AR world (Y up). */
    fun add(frame: DepthFrame, cameraToWorld: Pose) {
        val sensorToWorld = cameraToWorld * extrinsics
        val origin = yUpToZUp(sensorToWorld.translation)
        for (i in 0 until frame.width * frame.height) {
            val r = frame.ranges[i]
            if (r.isNaN() || r <= 0f || r > maxRange || frame.confidence[i] < minConfidence) continue
            val ray = intrinsics.rays[i]
            val d = if (radialRanges) r.toDouble() else r.toDouble() / -ray.z
            val pw = yUpToZUp(sensorToWorld.apply(ray * d))
            val key = key(pw)
            val a = voxels.getOrPut(key) { Acc() }
            a.x += pw.x; a.y += pw.y; a.z += pw.z; a.n += 1; a.c += frame.confidence[i]
            coverage.mark(origin, pw)
        }
        frames++
    }

    val size: Int get() = voxels.size

    /** Interleaved [x, y, z, confidence] per voxel, ready for the bundle's points.bin. */
    fun export(): FloatArray {
        val out = FloatArray(voxels.size * 4)
        var j = 0
        for (a in voxels.values) {
            out[j++] = (a.x / a.n).toFloat()
            out[j++] = (a.y / a.n).toFloat()
            out[j++] = (a.z / a.n).toFloat()
            // confidence grows with repeated observation
            out[j++] = (a.c / a.n) * minOf(1f, 0.34f * a.n)
        }
        return out
    }

    private fun key(p: Vec3): Long {
        val ix = floor(p.x / voxel).toLong() + OFFSET
        val iy = floor(p.y / voxel).toLong() + OFFSET
        val iz = floor(p.z / voxel).toLong() + OFFSET
        return (ix and MASK) or ((iy and MASK) shl 21) or ((iz and MASK) shl 42)
    }

    private companion object {
        const val OFFSET = 1L shl 20
        const val MASK = (1L shl 21) - 1
    }
}

/**
 * Live coverage for the scanning UI: which 10 cm floor cells have their ceiling seen
 * (a room is "done" when its ceiling is covered and its walls have been seen near the top).
 */
class Coverage(val cell: Double = 0.10) {
    private val ceilingHits = HashMap<Long, Int>()
    private var topZ = Double.NEGATIVE_INFINITY

    fun mark(origin: Vec3, p: Vec3) {
        if (p.z > topZ) topZ = p.z
        // points well above the phone that face down are ceiling candidates
        if (p.z > origin.z + 0.6 && p.z > topZ - 0.08) {
            val k = (floor(p.x / cell).toLong() shl 32) xor (floor(p.y / cell).toLong() and 0xffffffffL)
            ceilingHits[k] = (ceilingHits[k] ?: 0) + 1
        }
    }

    /** Covered ceiling area in m2; the UI compares it with the area of the draft plan. */
    val ceilingAreaM2: Double get() = ceilingHits.size * cell * cell

    fun coveredCells(): List<Pair<Int, Int>> = ceilingHits.keys.map { (it shr 32).toInt() to it.toInt() }
}

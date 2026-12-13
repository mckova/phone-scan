package il.phonescan.core

import java.io.BufferedOutputStream
import java.io.File
import java.io.FileOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlin.math.PI
import kotlin.math.atan2
import kotlin.math.floor
import kotlin.math.hypot
import kotlin.math.roundToInt
import kotlin.math.sqrt

/**
 * The live 3D model of ANY space (room, apartment, yard, street), built from every raw depth frame:
 * a 2 cm voxel map with the camera colour of each voxel. Nothing is ever dropped while scanning, so all that
 * was scanned stays on screen. Works in ARCore world coordinates (metres, y up).
 *
 * Guidance for any space: around the phone's current spot, 36 horizontal directions (10 deg each) and a
 * downward band; a direction counts as seen once there are surface voxels in it within [maxRangeM].
 * The sky never returns depth, so upward directions are not required (outdoors would never finish).
 */
class SpaceMap(val voxelM: Float = 0.02f, val maxRangeM: Float = 8f) {
    private class Vox(var x: Float, var y: Float, var z: Float, var r: Float, var g: Float, var b: Float, var n: Int)

    private val vox = HashMap<Long, Vox>(1 shl 16)
    private val pending = FloatArrayList()
    private val cells = HashMap<Long, Int>() // 10 cm top-down cells (x, z) -> voxel count
    private var station = floatArrayOf(Float.NaN, 0f, 0f)
    private val level = BooleanArray(36)
    private val down = BooleanArray(36)
    var minX = Float.POSITIVE_INFINITY; private set
    var maxX = Float.NEGATIVE_INFINITY; private set
    var minY = Float.POSITIVE_INFINITY; private set
    var maxY = Float.NEGATIVE_INFINITY; private set
    var minZ = Float.POSITIVE_INFINITY; private set
    var maxZ = Float.NEGATIVE_INFINITY; private set

    val size: Int get() = synchronized(this) { vox.size }

    private fun key(i: Int, j: Int, k: Int): Long =
        ((i.toLong() and 0x1FFFFF) shl 42) or ((j.toLong() and 0x1FFFFF) shl 21) or (k.toLong() and 0x1FFFFF)

    /** One measured surface point (world, metres) and its camera colour (0..1). */
    @Synchronized
    fun add(x: Float, y: Float, z: Float, r: Float, g: Float, b: Float) {
        val i = floor(x / voxelM).toInt(); val j = floor(y / voxelM).toInt(); val k = floor(z / voxelM).toInt()
        val kk = key(i, j, k)
        val v = vox[kk]
        if (v != null) {
            val n = v.n + 1
            v.x += (x - v.x) / n; v.y += (y - v.y) / n; v.z += (z - v.z) / n
            v.r += (r - v.r) / n; v.g += (g - v.g) / n; v.b += (b - v.b) / n; v.n = n
            return
        }
        vox[kk] = Vox(x, y, z, r, g, b, 1)
        pending.add(x, y, z, r, g, b)
        if (x < minX) minX = x; if (x > maxX) maxX = x
        if (y < minY) minY = y; if (y > maxY) maxY = y
        if (z < minZ) minZ = z; if (z > maxZ) maxZ = z
        val ck = key(floor(x / 0.1f).toInt(), 0, floor(z / 0.1f).toInt())
        cells[ck] = (cells[ck] ?: 0) + 1
        mark(x, y, z)
    }

    /** New voxels since the last call, interleaved x y z r g b, for the GPU buffer. */
    @Synchronized
    fun drainNew(): FloatArray { val a = pending.toArray(); pending.clear(); return a }

    private fun mark(x: Float, y: Float, z: Float) {
        if (station[0].isNaN()) return
        val dx = x - station[0]; val dy = y - station[1]; val dz = z - station[2]
        val d = hypot(dx, dz)
        if (d > maxRangeM || hypot(d, dy) < 0.3f) return
        val bin = (((atan2(dz.toDouble(), dx.toDouble()) + PI) / (2 * PI) * 36).toInt()).coerceIn(0, 35)
        val elev = atan2(dy.toDouble(), d.toDouble()) * 180 / PI
        when {
            elev < -20 -> down[bin] = true
            elev < 40 -> level[bin] = true
        }
    }

    /** Phone position (world). When it has moved 1.5 m from the last spot, coverage restarts around the new spot. */
    @Synchronized
    fun setPhone(x: Float, y: Float, z: Float): Boolean {
        if (!station[0].isNaN() && hypot(x - station[0], z - station[2]) < 1.5f) return false
        station = floatArrayOf(x, y, z)
        level.fill(false); down.fill(false)
        for (v in vox.values) mark(v.x, v.y, v.z)
        return true
    }

    /** 0..100: 85% for the ring of directions around, 15% for the ground below. */
    @Synchronized
    fun coveragePct(): Int = ((level.count { it } / 36.0 * 85) + (down.count { it } / 36.0 * 15)).roundToInt()

    @Synchronized fun levelBins(): BooleanArray = level.copyOf()

    /** World bearing (atan2(z, x), radians) of the middle of the largest unseen gap of the ring, or null when closed. */
    @Synchronized
    fun gapBearing(): Double? {
        if (level.all { it }) return null
        if (level.none { it }) return null
        var best = -1; var bestLen = 0
        for (s in 0 until 36) {
            if (level[s] || !level[(s + 35) % 36]) continue
            var len = 0
            while (len < 36 && !level[(s + len) % 36]) len++
            if (len > bestLen) { bestLen = len; best = s }
        }
        val mid = best + bestLen / 2.0
        return -PI + mid * (2 * PI / 36)
    }

    /** Top-down footprint that holds any scanned surface, m² (10 cm cells). */
    @Synchronized fun footprintM2(): Double = cells.size * 0.01

    /** Bounding box sides (x, y = height, z), metres. */
    @Synchronized fun extent(): FloatArray =
        if (vox.isEmpty()) floatArrayOf(0f, 0f, 0f) else floatArrayOf(maxX - minX, maxY - minY, maxZ - minZ)

    /** Top-down cells (x, z centre) for the mini map. */
    @Synchronized
    fun cellCentres(): FloatArray {
        val out = FloatArray(cells.size * 2); var i = 0
        for (k in cells.keys) {
            val ci = ((k shr 42) and 0x1FFFFF).toInt().let { if (it and 0x100000 != 0) it or -0x200000 else it }
            val ck = (k and 0x1FFFFF).toInt().let { if (it and 0x100000 != 0) it or -0x200000 else it }
            out[i++] = (ci + 0.5f) * 0.1f; out[i++] = (ck + 0.5f) * 0.1f
        }
        return out
    }

    /**
     * The model as a binary PLY (x y z float, red green blue uchar), z up like the bundle (ARCore x, -z, y).
     * Opens in MeshLab, CloudCompare, Blender and most 3D viewers.
     */
    @Synchronized
    fun writePly(file: File): Int {
        file.parentFile?.mkdirs()
        val n = vox.size
        BufferedOutputStream(FileOutputStream(file), 1 shl 16).use { os ->
            os.write(("ply\nformat binary_little_endian 1.0\ncomment phone-scan SpaceMap ${voxelM * 100} cm voxels, metres, z up\n" +
                "element vertex $n\nproperty float x\nproperty float y\nproperty float z\n" +
                "property uchar red\nproperty uchar green\nproperty uchar blue\nend_header\n").toByteArray())
            val b = ByteBuffer.allocate(15).order(ByteOrder.LITTLE_ENDIAN)
            for (v in vox.values) {
                b.clear()
                b.putFloat(v.x); b.putFloat(-v.z); b.putFloat(v.y)
                b.put((v.r.coerceIn(0f, 1f) * 255).roundToInt().toByte())
                b.put((v.g.coerceIn(0f, 1f) * 255).roundToInt().toByte())
                b.put((v.b.coerceIn(0f, 1f) * 255).roundToInt().toByte())
                os.write(b.array(), 0, 15)
            }
        }
        return n
    }

    companion object {
        /** Reads a PLY written by [writePly]: interleaved x y z r g b floats (z up), for the model viewer. */
        fun readPly(file: File): FloatArray {
            val bytes = file.readBytes()
            val head = String(bytes, 0, minOf(bytes.size, 2048), Charsets.ISO_8859_1)
            val end = head.indexOf("end_header\n") + "end_header\n".length
            val n = Regex("element vertex (\\d+)").find(head)!!.groupValues[1].toInt()
            val b = ByteBuffer.wrap(bytes, end, n * 15).order(ByteOrder.LITTLE_ENDIAN)
            val out = FloatArray(n * 6)
            for (i in 0 until n) {
                out[i * 6] = b.float; out[i * 6 + 1] = b.float; out[i * 6 + 2] = b.float
                out[i * 6 + 3] = (b.get().toInt() and 255) / 255f
                out[i * 6 + 4] = (b.get().toInt() and 255) / 255f
                out[i * 6 + 5] = (b.get().toInt() and 255) / 255f
            }
            return out
        }

        fun dist(a: FloatArray, b: FloatArray) = sqrt((a[0] - b[0]) * (a[0] - b[0]) + (a[1] - b[1]) * (a[1] - b[1]) + (a[2] - b[2]) * (a[2] - b[2]))
    }
}

/** Growable float list without boxing. */
class FloatArrayList {
    private var a = FloatArray(6 * 4096)
    var size = 0; private set
    fun add(x: Float, y: Float, z: Float, r: Float, g: Float, b: Float) {
        if (size + 6 > a.size) a = a.copyOf(a.size * 2)
        a[size] = x; a[size + 1] = y; a[size + 2] = z; a[size + 3] = r; a[size + 4] = g; a[size + 5] = b
        size += 6
    }
    fun toArray(): FloatArray = a.copyOf(size)
    fun clear() { size = 0 }
}

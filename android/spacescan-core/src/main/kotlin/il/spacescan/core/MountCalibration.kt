package il.spacescan.core

import kotlin.math.abs
import kotlin.math.acos
import kotlin.math.sqrt

/**
 * In-app calibration of where the add-on sits on THIS phone (first mount; again if the mount moves).
 * The vendor measures LiDAR -> box per unit at assembly (unit profile); box -> phone depends on the
 * user's phone and mount, so it is solved here:
 *
 *   The user points the phone at a printed flat target (A4, ArUco board) from 4-6 different angles.
 *   For each view the phone camera gives the target plane (board pose from the image + intrinsics)
 *   and the LiDAR gives the same plane (least-squares fit of the points on the board). A plane is
 *   n . x = d. With LiDAR -> camera (R, t): n_cam = R n_lidar and d_cam = d_lidar + n_cam . t.
 *   R from the normals (Kabsch, needs >= 3 non-parallel views), t from the distances (least squares).
 *
 * Then box -> camera = (LiDAR -> camera) x (box -> LiDAR), and box -> phone device frame through the
 * camera's fixed mounting in the phone (ARCore/Camera2 give it).
 */
object MountCalibration {
    data class Plane(val n: DoubleArray, val d: Double) // unit normal, n . x = d (metres)
    data class View(val camera: Plane, val lidar: Plane)
    data class Result(val r: Array<DoubleArray>, val t: DoubleArray, val rotRmsDeg: Double, val distRmsMm: Double,
                      val views: Int, val conditioning: Double) {
        /** Usable: enough angle spread between the views and small residuals. */
        val ok get() = conditioning > 0.05 && rotRmsDeg < 1.0 && distRmsMm < 5.0
    }

    /** Least-squares plane through LiDAR points on the board (x,y,z interleaved), normal toward the sensor. */
    fun fitPlane(pts: DoubleArray): Plane {
        val n = pts.size / 3
        require(n >= 10) { "too few points on the target" }
        val c = DoubleArray(3) { k -> (0 until n).sumOf { pts[3 * it + k] } / n }
        val m = Array(3) { DoubleArray(3) }
        for (i in 0 until n) for (a in 0..2) for (b in 0..2) m[a][b] += (pts[3 * i + a] - c[a]) * (pts[3 * i + b] - c[b])
        val (vals, vecs) = Linear.eigSym3(m)
        var nv = vecs[vals.indices.minBy { vals[it] }]
        var d = dot(nv, c)
        if (d < 0) { nv = DoubleArray(3) { -nv[it] }; d = -d }
        return Plane(nv, d)
    }

    fun solve(views: List<View>): Result {
        require(views.size >= 3) { "need at least 3 views of the target" }
        // R: maximise sum n_cam . (R n_lidar)  (Kabsch on the normals)
        val h = Array(3) { DoubleArray(3) }
        for (v in views) for (a in 0..2) for (b in 0..2) h[a][b] += v.lidar.n[a] * v.camera.n[b]
        val r = Linear.kabsch(h)
        // conditioning: smallest singular value of the stacked camera normals / sqrt(views)
        val nn = Array(3) { DoubleArray(3) }
        for (v in views) for (a in 0..2) for (b in 0..2) nn[a][b] += v.camera.n[a] * v.camera.n[b]
        val cond = sqrt(Linear.eigSym3(nn).first.min().coerceAtLeast(0.0) / views.size)
        // t: n_cam . t = d_cam - d_lidar
        val ata = Array(3) { DoubleArray(3) }; val atb = DoubleArray(3)
        for (v in views) { val y = v.camera.d - v.lidar.d
            for (a in 0..2) { atb[a] += v.camera.n[a] * y; for (b in 0..2) ata[a][b] += v.camera.n[a] * v.camera.n[b] } }
        val t = Linear.solve3(ata, atb)
        val rot = views.map { v -> Math.toDegrees(acos(dot(v.camera.n, mul(r, v.lidar.n)).coerceIn(-1.0, 1.0))) }
        val dist = views.map { v -> (v.camera.d - v.lidar.d - dot(v.camera.n, t)) * 1000 }
        return Result(r, t, sqrt(rot.sumOf { it * it } / rot.size), sqrt(dist.sumOf { it * it } / dist.size), views.size, cond)
    }

    /** Quick re-check after the box is put back on (magnet ring: it may sit turned a little each time).
     *  One or two views of the target are enough: the stored LiDAR -> camera is tested on them. */
    data class Check(val rotDeg: Double, val distMm: Double, val views: Int) {
        val ok get() = rotDeg < 0.5 && distMm < 5.0
    }

    fun check(r: Array<DoubleArray>, t: DoubleArray, views: List<View>): Check {
        require(views.isNotEmpty())
        val rot = views.map { v -> Math.toDegrees(acos(dot(v.camera.n, mul(r, v.lidar.n)).coerceIn(-1.0, 1.0))) }
        val dist = views.map { v -> abs(v.camera.d - v.lidar.d - dot(v.camera.n, t)) * 1000 }
        return Check(rot.sorted()[rot.size / 2], dist.sorted()[dist.size / 2], views.size)
    }

    /** A ring mount turns about its own axis, i.e. about the phone's back normal = the rear camera's
     *  optical axis (camera Z). From >= 2 views, solve only that angle (closed form) and keep t.
     *  Returns the corrected R and its check; if that is still not ok, run the full calibration. */
    fun reattach(r: Array<DoubleArray>, t: DoubleArray, views: List<View>): Pair<Array<DoubleArray>, Check> {
        require(views.size >= 2) { "two views of the target after re-attaching" }
        var s = 0.0; var c = 0.0
        for (v in views) { val a = mul(r, v.lidar.n); val b = v.camera.n
            s += a[0] * b[1] - a[1] * b[0]; c += a[0] * b[0] + a[1] * b[1] }
        val th = Math.atan2(s, c)
        val rz = arrayOf(doubleArrayOf(Math.cos(th), -Math.sin(th), 0.0), doubleArrayOf(Math.sin(th), Math.cos(th), 0.0), doubleArrayOf(0.0, 0.0, 1.0))
        val r2 = Array(3) { i -> DoubleArray(3) { j -> (0..2).sumOf { k -> rz[i][k] * r[k][j] } } }
        return r2 to check(r2, t, views)
    }

    /** box -> camera from (LiDAR -> camera) and the unit profile's (box -> LiDAR). */
    fun compose(rA: Array<DoubleArray>, tA: DoubleArray, rB: Array<DoubleArray>, tB: DoubleArray): Pair<Array<DoubleArray>, DoubleArray> {
        val r = Array(3) { i -> DoubleArray(3) { j -> (0..2).sumOf { rA[i][it] * rB[it][j] } } }
        val t = DoubleArray(3) { i -> (0..2).sumOf { rA[i][it] * tB[it] } + tA[i] }
        return r to t
    }

    fun dot(a: DoubleArray, b: DoubleArray) = a[0] * b[0] + a[1] * b[1] + a[2] * b[2]
    fun mul(r: Array<DoubleArray>, v: DoubleArray) = DoubleArray(3) { i -> r[i][0] * v[0] + r[i][1] * v[1] + r[i][2] * v[2] }
}

/** Small 3x3 linear algebra (no dependencies on the phone). */
object Linear {
    /** Symmetric 3x3: eigenvalues and eigenvectors (Jacobi). vecs[k] is the k-th eigenvector. */
    fun eigSym3(m0: Array<DoubleArray>): Pair<DoubleArray, Array<DoubleArray>> {
        val a = Array(3) { m0[it].copyOf() }
        val v = Array(3) { i -> DoubleArray(3) { j -> if (i == j) 1.0 else 0.0 } }
        repeat(60) {
            var p = 0; var q = 1
            if (abs(a[0][2]) > abs(a[p][q])) { p = 0; q = 2 }
            if (abs(a[1][2]) > abs(a[p][q])) { p = 1; q = 2 }
            if (abs(a[p][q]) < 1e-15) return@repeat
            val th = 0.5 * Math.atan2(2 * a[p][q], a[q][q] - a[p][p])
            val c = Math.cos(th); val s = Math.sin(th)
            for (k in 0..2) { val akp = a[k][p]; val akq = a[k][q]; a[k][p] = c * akp - s * akq; a[k][q] = s * akp + c * akq }
            for (k in 0..2) { val apk = a[p][k]; val aqk = a[q][k]; a[p][k] = c * apk - s * aqk; a[q][k] = s * apk + c * aqk }
            for (k in 0..2) { val vkp = v[k][p]; val vkq = v[k][q]; v[k][p] = c * vkp - s * vkq; v[k][q] = s * vkp + c * vkq }
        }
        return DoubleArray(3) { a[it][it] } to Array(3) { k -> DoubleArray(3) { v[it][k] } }
    }

    /** Rotation R maximising trace(R H^T) where H = sum (a b^T): b ~ R a. Via SVD from eig of H^T H. */
    fun kabsch(h: Array<DoubleArray>): Array<DoubleArray> {
        // H = U S V^T ; R = V diag(1,1,det) U^T
        val hth = Array(3) { i -> DoubleArray(3) { j -> (0..2).sumOf { h[it][i] * h[it][j] } } }
        val (s2, vv) = eigSym3(hth)
        val order = s2.indices.sortedByDescending { s2[it] }
        val v = order.map { vv[it] }
        val u = v.mapIndexed { k, vk ->
            val hv = DoubleArray(3) { i -> (0..2).sumOf { h[i][it] * vk[it] } }
            val nrm = sqrt(hv.sumOf { it * it })
            if (nrm > 1e-12) DoubleArray(3) { hv[it] / nrm } else DoubleArray(3)
        }.toMutableList()
        // third axis from the first two keeps U orthonormal when a singular value is ~0
        u[2] = cross(u[0], u[1]).let { c -> if (MountCalibration.dot(c, u[2]) < 0) DoubleArray(3) { -c[it] } else c }
        val det = det3(Array(3) { i -> DoubleArray(3) { j -> v[j][i] } }) * det3(Array(3) { i -> DoubleArray(3) { j -> u[j][i] } })
        val d = doubleArrayOf(1.0, 1.0, if (det < 0) -1.0 else 1.0)
        return Array(3) { i -> DoubleArray(3) { j -> (0..2).sumOf { k -> v[k][i] * d[k] * u[k][j] } } }
    }

    fun cross(a: DoubleArray, b: DoubleArray) = doubleArrayOf(a[1] * b[2] - a[2] * b[1], a[2] * b[0] - a[0] * b[2], a[0] * b[1] - a[1] * b[0])
    fun det3(m: Array<DoubleArray>) = m[0][0] * (m[1][1] * m[2][2] - m[1][2] * m[2][1]) - m[0][1] * (m[1][0] * m[2][2] - m[1][2] * m[2][0]) + m[0][2] * (m[1][0] * m[2][1] - m[1][1] * m[2][0])
    fun solve3(a: Array<DoubleArray>, b: DoubleArray): DoubleArray {
        val d = det3(a); require(abs(d) > 1e-12) { "views too similar: tilt the phone more" }
        return DoubleArray(3) { c -> det3(Array(3) { i -> DoubleArray(3) { j -> if (j == c) b[i] else a[i][j] } }) / d }
    }
}

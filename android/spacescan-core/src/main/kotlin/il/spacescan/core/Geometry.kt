package il.spacescan.core

import kotlin.math.sqrt

/** Minimal vector / rigid-transform math, so :core has no Android or library dependency. */
data class Vec3(val x: Double, val y: Double, val z: Double) {
    operator fun plus(o: Vec3) = Vec3(x + o.x, y + o.y, z + o.z)
    operator fun minus(o: Vec3) = Vec3(x - o.x, y - o.y, z - o.z)
    operator fun times(k: Double) = Vec3(x * k, y * k, z * k)
    fun norm() = sqrt(x * x + y * y + z * z)
    fun normalized(): Vec3 = this * (1.0 / norm())
}

/** Unit quaternion (x, y, z, w), same convention as ARCore's Pose. */
data class Quat(val x: Double, val y: Double, val z: Double, val w: Double) {
    fun rotate(v: Vec3): Vec3 {
        // v' = q v q*, expanded
        val tx = 2 * (y * v.z - z * v.y)
        val ty = 2 * (z * v.x - x * v.z)
        val tz = 2 * (x * v.y - y * v.x)
        return Vec3(
            v.x + w * tx + (y * tz - z * ty),
            v.y + w * ty + (z * tx - x * tz),
            v.z + w * tz + (x * ty - y * tx),
        )
    }

    operator fun times(o: Quat) = Quat(
        w * o.x + x * o.w + y * o.z - z * o.y,
        w * o.y - x * o.z + y * o.w + z * o.x,
        w * o.z + x * o.y - y * o.x + z * o.w,
        w * o.w - x * o.x - y * o.y - z * o.z,
    )

    companion object {
        val IDENTITY = Quat(0.0, 0.0, 0.0, 1.0)
        fun axisAngle(axis: Vec3, rad: Double): Quat {
            val a = axis.normalized()
            val s = kotlin.math.sin(rad / 2)
            return Quat(a.x * s, a.y * s, a.z * s, kotlin.math.cos(rad / 2))
        }
    }
}

/** Rigid transform: p_out = rotation * p_in + translation. */
data class Pose(val translation: Vec3, val rotation: Quat) {
    fun apply(p: Vec3): Vec3 = rotation.rotate(p) + translation
    operator fun times(o: Pose) = Pose(apply(o.translation), rotation * o.rotation)

    companion object {
        val IDENTITY = Pose(Vec3(0.0, 0.0, 0.0), Quat.IDENTITY)
    }
}

/**
 * ARCore / ARKit world frames are Y-up. Scan bundles are Z-up (x, y on the floor plane).
 * (x, y, z)_arcore -> (x, -z, y)_bundle
 */
fun yUpToZUp(p: Vec3) = Vec3(p.x, -p.z, p.y)

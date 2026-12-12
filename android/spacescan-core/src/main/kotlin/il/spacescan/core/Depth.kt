package il.spacescan.core

import kotlin.math.tan

/**
 * One depth frame from any source (USB-C ToF add-on, ARCore depth, a recorded file).
 *
 * Sensor frame uses the camera convention of ARCore: +X right, +Y up, looking along -Z.
 * ranges are metres along each zone's ray (dToF reports radial distance); NaN = no return.
 */
class DepthFrame(
    val timestampNs: Long,
    val width: Int,
    val height: Int,
    val ranges: FloatArray,
    val confidence: FloatArray, // 0..1 per zone
) {
    init {
        require(ranges.size == width * height && confidence.size == width * height)
    }
}

/** Where each zone's ray points, in the sensor frame. */
class SensorIntrinsics(val width: Int, val height: Int, val rays: Array<Vec3>) {
    companion object {
        /** Evenly spaced zones over a rectangular field of view (the VL53L9CX model). */
        fun fromFov(width: Int, height: Int, fovHDeg: Double, fovVDeg: Double): SensorIntrinsics {
            val rays = Array(width * height) { i ->
                val col = i % width
                val row = i / width
                val ax = Math.toRadians(-fovHDeg / 2 + fovHDeg * col / (width - 1))
                val ay = Math.toRadians(fovVDeg / 2 - fovVDeg * row / (height - 1)) // row 0 = top
                Vec3(tan(ax), tan(ay), -1.0).normalized()
            }
            return SensorIntrinsics(width, height, rays)
        }

        /** Pinhole depth image (ARCore depth): ray through each pixel centre. */
        fun pinhole(width: Int, height: Int, fx: Double, fy: Double, cx: Double, cy: Double): SensorIntrinsics {
            val rays = Array(width * height) { i ->
                val u = i % width + 0.5
                val v = i / width + 0.5
                Vec3((u - cx) / fx, -(v - cy) / fy, -1.0).normalized()
            }
            return SensorIntrinsics(width, height, rays)
        }

        val VL53L9CX = fromFov(54, 42, 55.0, 42.0)
    }
}

/**
 * Anything that produces depth frames. The app does not care whether depth comes from the
 * USB-C add-on or from ARCore's own depth: it fuses frames with the phone's tracked pose.
 */
interface DepthSource {
    val name: String
    val intrinsics: SensorIntrinsics

    /** Sensor -> phone camera transform, from the per-model calibration. */
    val extrinsics: Pose

    /** Range values in [ranges] are radial (true) or along the optical axis (false). */
    val radialRanges: Boolean

    fun start(listener: (DepthFrame) -> Unit)
    fun stop()
}

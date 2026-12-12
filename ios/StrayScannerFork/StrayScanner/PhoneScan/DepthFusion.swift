//  Phone-only scan (fork addition). LiDAR depth (ARKit sceneDepth, 256 x 192, metres along the optical axis) fused
//  into 1 cm voxels in the bundle frame (Z up), the same reduction as space-scan's PointFusion.kt, so the cloud
//  floor-plan code gets the same kind of points.bin as from the add-on.

import ARKit
import simd

final class DepthFusion {
    private struct Acc { var x = 0.0, y = 0.0, z = 0.0, n = 0, c: Float = 0 }
    private var voxels: [Int64: Acc] = [:]
    private let voxel = 0.01
    static let confLevels: [Float] = [0.2, 0.6, 1.0] // ARConfidenceLevel low / medium / high
    private(set) var frames = 0
    private(set) var size = (0, 0)

    /// ARKit world is Y up; bundles are Z up: (x, y, z) -> (x, -z, y).
    static func zUp(_ p: simd_float3) -> simd_double3 { simd_double3(Double(p.x), Double(-p.z), Double(p.y)) }

    func add(_ frame: ARFrame, step: Int = 2) {
        guard let sd = frame.sceneDepth else { return }
        let depth = sd.depthMap
        let w = CVPixelBufferGetWidth(depth), h = CVPixelBufferGetHeight(depth)
        size = (w, h)
        // camera intrinsics are for the captured image; scale to the depth map
        let img = frame.camera.imageResolution
        let k = frame.camera.intrinsics
        let sx = Float(w) / Float(img.width), sy = Float(h) / Float(img.height)
        let fx = k[0][0] * sx, fy = k[1][1] * sy, cx = k[2][0] * sx, cy = k[2][1] * sy
        let T = frame.camera.transform
        CVPixelBufferLockBaseAddress(depth, .readOnly)
        defer { CVPixelBufferUnlockBaseAddress(depth, .readOnly) }
        let conf: CVPixelBuffer? = sd.confidenceMap
        if let c = conf { CVPixelBufferLockBaseAddress(c, .readOnly) }
        defer { if let c = conf { CVPixelBufferUnlockBaseAddress(c, .readOnly) } }
        let dRow = CVPixelBufferGetBytesPerRow(depth)
        let dBase = CVPixelBufferGetBaseAddress(depth)!
        let cRow = conf.map { CVPixelBufferGetBytesPerRow($0) } ?? 0
        let cBase = conf.flatMap { CVPixelBufferGetBaseAddress($0) }
        for v in stride(from: 0, to: h, by: step) {
            let drow = dBase.advanced(by: v * dRow).assumingMemoryBound(to: Float32.self)
            for u in stride(from: 0, to: w, by: step) {
                let d = drow[u]
                if !(d > 0.1 && d < 5.0) { continue } // iPhone LiDAR is rated to ~5 m
                var c: Float = 1
                if let cb = cBase { c = DepthFusion.confLevels[Int(cb.advanced(by: v * cRow + u).assumingMemoryBound(to: UInt8.self).pointee)] }
                if c < 0.5 { continue } // ARKit confidence low: skip, as PointFusion's minConfidence
                // camera frame: +x right, +y up, looking along -z (image v grows downwards)
                let pc = simd_float4((Float(u) + 0.5 - cx) / fx * d, -(Float(v) + 0.5 - cy) / fy * d, -d, 1)
                let pw = T * pc
                let p = DepthFusion.zUp(simd_float3(pw.x, pw.y, pw.z))
                let key = (Int64(floor(p.x / voxel)) & 0x1FFFFF) << 42 | (Int64(floor(p.y / voxel)) & 0x1FFFFF) << 21 | (Int64(floor(p.z / voxel)) & 0x1FFFFF)
                var a = voxels[key] ?? Acc()
                a.x += p.x; a.y += p.y; a.z += p.z; a.n += 1; a.c += c
                voxels[key] = a
            }
        }
        frames += 1
    }

    /// Interleaved float32 [x, y, z, confidence], as points.bin.
    func export() -> Data {
        var d = Data(capacity: voxels.count * 16)
        for a in voxels.values {
            let n = Double(a.n)
            d.leF32(Float(a.x / n)); d.leF32(Float(a.y / n)); d.leF32(Float(a.z / n))
            d.leF32(a.c / Float(a.n) * min(1, 0.34 * Float(a.n)))
        }
        return d
    }
    var count: Int { voxels.count }
}

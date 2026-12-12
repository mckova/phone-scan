//  Phone-only scan (fork addition). Barometer (floor / level changes) and magnetometer (heading), raw, as JSON lines on
//  the scan clock. iPhones have no room temperature, humidity or public ambient-light sensor: those streams are absent.

import CoreMotion
import Foundation

final class EnvSensors {
    private let altimeter = CMAltimeter()
    private let motion = CMMotionManager()
    private let queue = OperationQueue()
    private let out: FileHandle
    private let scanTime: (Double) -> Double
    private(set) var present: [String] = []

    init(url: URL, scanTime: @escaping (Double) -> Double) throws {
        try FileManager.default.createDirectory(at: url.deletingLastPathComponent(), withIntermediateDirectories: true)
        FileManager.default.createFile(atPath: url.path, contents: nil)
        out = try FileHandle(forWritingTo: url)
        self.scanTime = scanTime
        queue.maxConcurrentOperationCount = 1
    }

    private func log(_ t: Double, _ type: String, _ v: [Double]) {
        let line = String(format: "{\"t\": %.4f, \"type\": \"%@\", \"v\": [%@]}\n", scanTime(t), type,
                          v.map { String($0) }.joined(separator: ","))
        out.write(Data(line.utf8))
    }

    func start() {
        if CMAltimeter.isRelativeAltitudeAvailable() {
            present.append("pressure_hpa")
            altimeter.startRelativeAltitudeUpdates(to: queue) { [weak self] d, _ in
                guard let d = d else { return }
                self?.log(d.timestamp, "pressure_hpa", [d.pressure.doubleValue * 10, d.relativeAltitude.doubleValue])
            }
        }
        if motion.isMagnetometerAvailable {
            present.append("magnetic_ut")
            motion.magnetometerUpdateInterval = 0.05
            motion.startMagnetometerUpdates(to: queue) { [weak self] d, _ in
                guard let d = d else { return }
                self?.log(d.timestamp, "magnetic_ut", [d.magneticField.x, d.magneticField.y, d.magneticField.z])
            }
        }
    }

    func stop() {
        altimeter.stopRelativeAltitudeUpdates()
        motion.stopMagnetometerUpdates()
        queue.waitUntilAllOperationsAreFinished()
        try? out.close()
    }
}

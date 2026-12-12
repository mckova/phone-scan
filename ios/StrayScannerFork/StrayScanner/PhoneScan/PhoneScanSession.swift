//  Phone-only scan (fork addition): everything the add-on collects that an iPhone can collect by itself, in the same
//  .sscan bundle and cloud upload as the add-on path (space-scan pipeline), so phone-only scans land in the same
//  processing, labelling, CADABRA export and MuJoCo export.
//
//  Streams: LiDAR depth (fused to points.bin; raw frames kept by Stray Scanner), pose trajectory, video (Stray's
//  rgb.mp4 + per-frame times), phone speaker/mic sweeps + continuous raw audio, barometer + magnetometer, notes.
//  Not available on a phone: thermal camera, humidity, room temperature, 4-channel FOA array.

import ARKit
import Foundation
import UIKit

final class PhoneScanSession {
    let workDir: URL
    let filesRoot: URL       // heavy files (media/...), deleted after the cloud verifies them
    private let fusion = DepthFusion()
    private let audio: SweepAudio
    private var env: EnvSensors?
    private var t0Host: Double?
    private var utcT0: String?
    private var traj = Data()
    private var frameTimes = Data()
    private var frameCount = 0
    private var notes: [[String: Any]] = []
    private var videoIntrinsics: [String: Any]?
    private let lock = NSLock()
    private var noticeShownHost: Double
    private let othersPresent: Bool

    static var scansDir: URL {
        FileManager.default.urls(for: .documentDirectory, in: .userDomainMask)[0].appendingPathComponent("phone-scans")
    }

    /// `noticeShownHost`: host time the "recording" notice was accepted (must be before the scan starts).
    init(noticeShownHost: Double, othersPresent: Bool) throws {
        workDir = PhoneScanSession.scansDir.appendingPathComponent(UUID().uuidString)
        filesRoot = workDir.appendingPathComponent("files")
        try FileManager.default.createDirectory(at: filesRoot.appendingPathComponent("media/audio"), withIntermediateDirectories: true)
        audio = SweepAudio(url: filesRoot.appendingPathComponent("media/audio/s0_seg_0001.wav"))
        self.noticeShownHost = noticeShownHost
        self.othersPresent = othersPresent
    }

    func scanTime(_ host: Double) -> Double {
        if t0Host == nil {
            t0Host = host
            let age = ProcessInfo.processInfo.systemUptime - host
            utcT0 = ISO8601DateFormatter().string(from: Date().addingTimeInterval(-age))
        }
        return host - t0Host!
    }

    func start() throws {
        _ = scanTime(ProcessInfo.processInfo.systemUptime)
        try audio.start()
        env = try EnvSensors(url: filesRoot.appendingPathComponent("media/sensors/phone_sensors.jsonl"), scanTime: { [weak self] in self?.scanTime($0) ?? 0 })
        env?.start()
    }

    /// Every ARFrame while recording (ARSession delegate queue).
    func add(_ frame: ARFrame) {
        guard case .normal = frame.camera.trackingState else { return }
        lock.lock(); defer { lock.unlock() }
        let t = scanTime(frame.timestamp)
        let T = frame.camera.transform
        let p = DepthFusion.zUp(simd_float3(T.columns.3.x, T.columns.3.y, T.columns.3.z))
        let q = simd_quatf(T)
        traj.leF64(t); traj.leF64(p.x); traj.leF64(p.y); traj.leF64(p.z)
        traj.leF64(Double(q.imag.x)); traj.leF64(Double(q.imag.y)); traj.leF64(Double(q.imag.z)); traj.leF64(Double(q.real))
        frameTimes.leF64(t)
        if videoIntrinsics == nil {
            let k = frame.camera.intrinsics, r = frame.camera.imageResolution
            videoIntrinsics = ["fx": k[0][0], "fy": k[1][1], "cx": k[2][0], "cy": k[2][1], "width": Int(r.width), "height": Int(r.height)]
        }
        frameCount += 1
        if frameCount % 3 == 0 { fusion.add(frame) } // 20 Hz depth into the voxel map; Stray keeps every raw frame
    }

    /// A note pinned where the screen centre hits a surface (ARKit raycast), on the scan clock.
    func addNote(_ text: String, frame: ARFrame, session: ARSession) -> Bool {
        let q = frame.raycastQuery(from: CGPoint(x: 0.5, y: 0.5), allowing: .estimatedPlane, alignment: .any)
        guard let hit = session.raycast(q).first else { return false }
        let c = hit.worldTransform.columns.3
        let p = DepthFusion.zUp(simd_float3(c.x, c.y, c.z))
        lock.lock(); defer { lock.unlock() }
        notes.append(["id": "n\(notes.count + 1)", "position": [p.x, p.y, p.z], "kind": "note", "category": "other",
                      "text": text, "audio": NSNull(), "photos": [], "severity": NSNull(), "t": scanTime(frame.timestamp),
                      "author_role": NSNull(), "author_id": NSNull(), "material": NSNull(), "tags": []])
        return true
    }

    struct Result { let bundle: URL; let sweeps: Int; let points: Int; let files: Int }

    /// After the scan. `strayDir` = the Stray Scanner dataset folder (rgb.mp4, depth/, confidence/, odometry.csv, imu.csv).
    func finish(strayDir: URL?) throws -> Result {
        audio.stop()
        env?.stop()
        let fm = FileManager.default
        // sweeps: one raw window per sweep from the continuous recording
        var acoustic: [[String: Any]] = []
        for (k, h) in audio.sweepStartsHost().enumerated() {
            guard let wav = try audio.cutSweep(atHost: h) else { continue }
            let name = String(format: "media/sweeps/sweep_%04d.wav", k + 1)
            let url = filesRoot.appendingPathComponent(name)
            try fm.createDirectory(at: url.deletingLastPathComponent(), withIntermediateDirectories: true)
            try wav.write(to: url)
            acoustic.append(["id": "sw\(k + 1)", "t": scanTime(h) + SweepAudio.sweepS / 2, "audio": name,
                             "signal": ["type": "exp_sweep", "f0": SweepAudio.f0, "f1": SweepAudio.f1, "duration": SweepAudio.sweepS,
                                        "sample_rate": Int(SweepAudio.fs), "gap": SweepAudio.periodS - SweepAudio.sweepS - 0.005],
                             "temperature_c": 22.0, "speaker_mic_m": 0.12, "source": "phone",
                             "raw_peak_dbfs": SweepAudio.peakDbfs(wav, channels: audio.channels)])
        }
        // video + raw LiDAR frames from Stray Scanner (tier 2)
        var video: [String: Any]?
        if let s = strayDir {
            let mp4 = s.appendingPathComponent("rgb.mp4")
            if fm.fileExists(atPath: mp4.path) {
                let dst = filesRoot.appendingPathComponent("media/video/rgb.mp4")
                try fm.createDirectory(at: dst.deletingLastPathComponent(), withIntermediateDirectories: true)
                try? fm.removeItem(at: dst)
                try fm.copyItem(at: mp4, to: dst)
                try frameTimes.write(to: filesRoot.appendingPathComponent("media/video/frame_times.bin"))
                video = ["file": "media/video/rgb.mp4", "t0_scan_s": 0.0, "clock": "ios_host_time",
                         "intrinsics": videoIntrinsics ?? NSNull(), "frame_times": "media/video/frame_times.bin",
                         "note": "Stray Scanner rgb.mp4; per-frame poses in media/lidar/stray_dataset.zip odometry.csv"]
            }
            let z = try ZipWriter(url: filesRoot.appendingPathComponent("media/lidar/stray_dataset.zip"))
            for sub in ["depth", "confidence"] {
                for f in (try? fm.contentsOfDirectory(at: s.appendingPathComponent(sub), includingPropertiesForKeys: nil)) ?? [] {
                    try z.add("\(sub)/\(f.lastPathComponent)", file: f)
                }
            }
            for f in ["odometry.csv", "imu.csv", "camera_matrix.csv"] where fm.fileExists(atPath: s.appendingPathComponent(f).path) {
                try z.add(f, file: s.appendingPathComponent(f))
            }
            try z.close()
        }
        // heavy files: listed in the manifest with size + sha256, uploaded after the bundle
        var deviceFiles: [[String: Any]] = []
        for url in fm.enumerator(at: filesRoot, includingPropertiesForKeys: [.isRegularFileKey])!.compactMap({ $0 as? URL })
        where (try? url.resourceValues(forKeys: [.isRegularFileKey]).isRegularFile) == true {
            let name = String(url.path.dropFirst(filesRoot.path.count + 1))
            let size = (try fm.attributesOfItem(atPath: url.path)[.size] as? NSNumber)?.intValue ?? 0
            deviceFiles.append(["name": name, "size": size, "sha256": try CloudUpload.sha256(url), "tier": name.contains("/sweeps/") ? 1 : 2])
        }
        let streams: [[String: Any]] = audio.firstSampleHost.map { h in
            [["file": "media/audio/s0_seg_0001.wav", "t_start": scanTime(h), "sample_rate": Int(SweepAudio.fs), "channels": audio.channels,
              "sample_format": "int24", "frames": audio.framesWritten, "stream": 0, "format": "capsules", "channel_labels": NSNull()]]
        } ?? []
        let manifest: [String: Any] = [
            "format_version": "0.1",
            "device": "\(PhoneScanSession.modelId()) (phone only)",
            "sensor": ["model": "iPhone LiDAR (ARKit sceneDepth)", "zones": [fusion.size.0, fusion.size.1], "fov_deg": [65, 50], "max_range_m": 5.0],
            "frame": "world, metres, z up",
            "tracking": "ARKit world tracking",
            "consent": ["data_contribution": true, "occupant_consent": true,
                        "recording_notice": ["shown": true, "t_shown": noticeShownHost - (t0Host ?? noticeShownHost), "text_version": "he-phone-1",
                                             "others_present": othersPresent, "others_informed": othersPresent]],
            "clock": ["utc_t0": utcT0 ?? "unknown", "source": "phone"],
            "audio": ["source": "phone_ios_measurement", "array": "phone_builtin", "sample_rate": Int(SweepAudio.fs),
                      "channels": audio.channels, "format": "capsules", "sample_format": "int24",
                      "noise_suppression": "off", "agc": "off", "echo_cancellation": "off",
                      "stereo_layout": audio.stereoLayout ?? "mono", "capture_kind": "phone_only"],
            "device_files": deviceFiles,
        ].merging(ambientSpan().map { ["ambient_audio": "media/audio/s0_seg_0001.wav", "ambient_audio_span": $0] as [String: Any] } ?? [:]) { a, _ in a }
        .merging(video.map { ["video": $0] } ?? [:]) { a, _ in a }
        // light bundle
        let bundle = workDir.appendingPathComponent("bundle.sscan")
        let z = try ZipWriter(url: bundle)
        func json(_ o: Any) throws -> Data { try JSONSerialization.data(withJSONObject: o, options: [.prettyPrinted]) }
        try z.add("manifest.json", data: try json(manifest))
        lock.lock()
        try z.add("points.bin", data: fusion.export())
        try z.add("trajectory.bin", data: traj)
        try z.add("notes.json", data: try json(notes))
        lock.unlock()
        try z.add("property.json", data: try json([String: String]()))
        if !acoustic.isEmpty { try z.add("acoustic.json", data: try json(acoustic)) }
        if !streams.isEmpty { try z.add("audio_streams.json", data: try json(streams)) }
        try z.close()
        return Result(bundle: bundle, sweeps: acoustic.count, points: fusion.count, files: deviceFiles.count)
    }

    /// Room noise (CADABRA N2): the start of the continuous recording, before the first sweep. [start in file s, duration s].
    private func ambientSpan() -> [Double]? {
        guard let h0 = audio.firstSampleHost else { return nil }
        let end = (audio.sweepStartsHost().first ?? (h0 + Double(audio.framesWritten) / SweepAudio.fs)) - 0.05
        let dur = min(SweepAudio.ambientS, end - h0)
        return dur >= 1 ? [0, dur] : nil
    }

    static func modelId() -> String {
        var s = utsname(); uname(&s)
        return withUnsafeBytes(of: &s.machine) { String(cString: $0.bindMemory(to: CChar.self).baseAddress!) }
    }
}

extension PhoneScanSession {
    /// Server URL + token come from the app settings (UserDefaults "cloud_url" / "cloud_token"; set in the
    /// Information screen). Without them the scan stays on the phone and goes up after a later scan.
    static func uploadIfConfigured() {
        let d = UserDefaults.standard
        guard let s = d.string(forKey: "cloud_url"), let base = URL(string: s), let token = d.string(forKey: "cloud_token"), !token.isEmpty else {
            print("phone scan kept on the phone: no cloud server configured")
            return
        }
        Task.detached {
            let r = await CloudUpload.uploadAll(base: base, token: token)
            print("phone scans uploaded: \(r.done), waiting: \(r.waiting)")
        }
    }
}

//  Phone-only scan (fork addition).
//  The add-on's sweep train (150 Hz-15 kHz exponential sweep, 0.5 s, every 2 s, after 10 s of room noise) played on
//  the iPhone speaker and recorded raw by the built-in mics for the whole walk.
//  AVAudioSession mode .measurement turns off the voice processing (AGC, noise suppression) that would flatten
//  the reverberation tail; stereo capture where the mic data source supports it (iPhone XS and later, iOS 14+).
//  Timing: input and output host times are on the same clock as ARFrame.timestamp (mach host time, seconds).

import AVFoundation

final class SweepAudio {
    static let fs: Double = 48_000
    static let f0 = 150.0, f1 = 15_000.0, sweepS = 0.5, periodS = 2.0, ambientS = 10.0

    private let engine = AVAudioEngine()
    private let player = AVAudioPlayerNode()
    private var file: AVAudioFile?
    let url: URL
    private(set) var channels: Int = 1
    private(set) var stereoLayout: String?
    private(set) var firstSampleHost: Double?   // host seconds of the first recorded sample
    private(set) var framesWritten: Int64 = 0
    private(set) var firstSweepHost: Double?    // host seconds the first sweep leaves the speaker
    private(set) var stopHost: Double = 0

    init(url: URL) { self.url = url }

    /// Same formula as pipeline acoustic.py Sweep.signal() and the Android SweepSignal.
    static func sweepPeriod(level: Float = 0.7) -> [Float] {
        let n = Int(sweepS * fs), total = Int(periodS * fs)
        let r = log(f1 / f0), fade = Int(0.01 * fs)
        var out = [Float](repeating: 0, count: total)
        for i in 0..<n {
            let t = Double(i) / fs
            var x = sin(2 * Double.pi * f0 * sweepS / r * (exp(t * r / sweepS) - 1))
            if i < fade { x *= Double(i) / Double(fade - 1) }
            if i >= n - fade { x *= Double(n - 1 - i) / Double(fade - 1) }
            out[i] = Float(x) * level
        }
        return out
    }

    func start() throws {
        let s = AVAudioSession.sharedInstance()
        try s.setCategory(.playAndRecord, mode: .measurement, options: [.defaultToSpeaker])
        try s.setPreferredSampleRate(SweepAudio.fs)
        try s.setActive(true)
        if let mic = s.availableInputs?.first(where: { $0.portType == .builtInMic }) {
            try? s.setPreferredInput(mic)
            // the back data source points at the room the phone camera sees; stereo if it offers it
            let sources = mic.dataSources ?? []
            if let src = sources.first(where: { $0.orientation == .back }) ?? sources.first {
                if src.supportedPolarPatterns?.contains(.stereo) == true {
                    try? src.setPreferredPolarPattern(.stereo)
                    stereoLayout = "ios_\(src.dataSourceName.lowercased())_stereo"
                }
                try? mic.setPreferredDataSource(src)
                if stereoLayout != nil { try? s.setPreferredInputNumberOfChannels(2) }
            }
        }
        let input = engine.inputNode
        let inFmt = input.outputFormat(forBus: 0)
        channels = Int(inFmt.channelCount)
        // 24-bit integer WAV on disk (CADABRA format), float in memory
        let settings: [String: Any] = [AVFormatIDKey: kAudioFormatLinearPCM, AVSampleRateKey: inFmt.sampleRate,
                                       AVNumberOfChannelsKey: channels, AVLinearPCMBitDepthKey: 24,
                                       AVLinearPCMIsFloatKey: false, AVLinearPCMIsBigEndianKey: false,
                                       AVLinearPCMIsNonInterleaved: false]
        file = try AVAudioFile(forWriting: url, settings: settings, commonFormat: .pcmFormatFloat32, interleaved: false)
        let inLatency = s.inputLatency
        input.installTap(onBus: 0, bufferSize: 4096, format: inFmt) { [weak self] buf, when in
            guard let self = self, let f = self.file else { return }
            if self.firstSampleHost == nil, when.isHostTimeValid {
                self.firstSampleHost = AVAudioTime.seconds(forHostTime: when.hostTime) - inLatency
            }
            try? f.write(from: buf)
            self.framesWritten += Int64(buf.frameLength)
        }
        let mono = AVAudioFormat(standardFormatWithSampleRate: SweepAudio.fs, channels: 1)!
        engine.attach(player)
        engine.connect(player, to: engine.mainMixerNode, format: mono)
        let period = SweepAudio.sweepPeriod()
        let buf = AVAudioPCMBuffer(pcmFormat: mono, frameCapacity: AVAudioFrameCount(period.count))!
        buf.frameLength = buf.frameCapacity
        period.withUnsafeBufferPointer { buf.floatChannelData![0].update(from: $0.baseAddress!, count: period.count) }
        try engine.start()
        // first sweep after the room-noise period, then looped on the audio clock: exactly every 2 s
        let startHost = mach_absolute_time() + AVAudioTime.hostTime(forSeconds: SweepAudio.ambientS)
        player.scheduleBuffer(buf, at: nil, options: .loops)
        player.play(at: AVAudioTime(hostTime: startHost))
        firstSweepHost = AVAudioTime.seconds(forHostTime: startHost) + s.outputLatency
    }

    func stop() {
        stopHost = AVAudioTime.seconds(forHostTime: mach_absolute_time())
        player.stop()
        engine.inputNode.removeTap(onBus: 0)
        engine.stop()
        file = nil // closes the WAV
        try? AVAudioSession.sharedInstance().setActive(false, options: .notifyOthersOnDeactivation)
    }

    /// Host-time starts of the sweeps that were played completely.
    func sweepStartsHost() -> [Double] {
        guard let t0 = firstSweepHost else { return [] }
        var out: [Double] = [], t = t0
        while t + SweepAudio.periodS <= stopHost { out.append(t); t += SweepAudio.periodS }
        return out
    }

    /// One 2 s raw window per sweep (5 ms before it), all channels, 24-bit WAV, like the Android SweepCutter.
    func cutSweep(atHost t: Double) throws -> Data? {
        guard let h0 = firstSampleHost else { return nil }
        let f = try AVAudioFile(forReading: url, commonFormat: .pcmFormatFloat32, interleaved: false)
        let start = AVAudioFramePosition(((t - 0.005) - h0) * f.processingFormat.sampleRate)
        let n = AVAudioFrameCount(SweepAudio.periodS * f.processingFormat.sampleRate)
        guard start >= 0, start + AVAudioFramePosition(n) <= f.length else { return nil }
        f.framePosition = start
        let buf = AVAudioPCMBuffer(pcmFormat: f.processingFormat, frameCapacity: n)!
        try f.read(into: buf, frameCount: n)
        return SweepAudio.wav24(buf)
    }

    static func wav24(_ b: AVAudioPCMBuffer) -> Data {
        let ch = Int(b.format.channelCount), n = Int(b.frameLength), sr = UInt32(b.format.sampleRate)
        var d = Data()
        d.append(contentsOf: Array("RIFF".utf8)); d.le32(UInt32(36 + n * ch * 3)); d.append(contentsOf: Array("WAVE".utf8))
        d.append(contentsOf: Array("fmt ".utf8)); d.le32(16); d.le16(1); d.le16(UInt16(ch)); d.le32(sr)
        d.le32(sr * UInt32(3 * ch)); d.le16(UInt16(3 * ch)); d.le16(24)
        d.append(contentsOf: Array("data".utf8)); d.le32(UInt32(n * ch * 3))
        d.reserveCapacity(44 + n * ch * 3)
        for i in 0..<n { for c in 0..<ch {
            let v = Int32((max(-1, min(1, b.floatChannelData![c][i])) * 8_388_607).rounded())
            d.append(UInt8(truncatingIfNeeded: v)); d.append(UInt8(truncatingIfNeeded: v >> 8)); d.append(UInt8(truncatingIfNeeded: v >> 16))
        } }
        return d
    }

    static func peakDbfs(_ wav: Data, channels: Int) -> [Double] {
        var peak = [Int32](repeating: 0, count: channels)
        wav.withUnsafeBytes { (p: UnsafeRawBufferPointer) in
            var i = 44
            while i + 2 < p.count {
                let v = Int32(p[i]) | (Int32(p[i + 1]) << 8) | (Int32(Int8(bitPattern: p[i + 2])) << 16)
                let c = ((i - 44) / 3) % channels
                peak[c] = max(peak[c], abs(v)); i += 3
            }
        }
        return peak.map { $0 == 0 ? -300 : (200 * log10(Double($0) / 8_388_607)).rounded() / 10 }
    }
}

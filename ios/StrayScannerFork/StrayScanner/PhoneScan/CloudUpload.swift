//  Phone-only scan (fork addition). Same cloud API as the add-on relay (space-scan cloud/api.py + uploads.py):
//  POST /v1/scans with the light bundle, then PUT /v1/scans/{id}/uploads/{name}?offset=N in 1 MB chunks, sweeps first,
//  video last. A file is deleted from the phone only when the cloud answers verified (SHA-256 matched); after a
//  network drop the next run resumes from the cloud's `received`.

import CryptoKit
import Foundation

final class CloudUpload {
    let base: URL
    let token: String
    init(base: URL, token: String) { self.base = base; self.token = token }

    static func sha256(_ url: URL) throws -> String {
        let h = try FileHandle(forReadingFrom: url)
        defer { try? h.close() }
        var hasher = SHA256()
        while let d = try h.read(upToCount: 1 << 20), !d.isEmpty { hasher.update(data: d) }
        return hasher.finalize().map { String(format: "%02x", $0) }.joined()
    }

    /// Same order as uploads.priority(): sweeps, LiDAR, other, audio, video.
    static func priority(_ n: String) -> Int {
        let s = n.lowercased()
        if s.contains("/sweeps/sweep_") { return 0 }
        if s.contains("/lidar/") || s.hasSuffix(".rec") { return 1 }
        if s.contains("ambient") || s.contains("/audio/") { return 3 }
        if s.contains("/video/") || s.hasSuffix(".mp4") { return 4 }
        return 2
    }

    private func request(_ method: String, _ path: String, query: String? = nil) -> URLRequest {
        var c = URLComponents(url: base.appendingPathComponent(path), resolvingAgainstBaseURL: false)!
        if let q = query { c.percentEncodedQuery = q }
        var r = URLRequest(url: c.url!)
        r.httpMethod = method
        r.setValue("Bearer \(token)", forHTTPHeaderField: "Authorization")
        r.timeoutInterval = 120
        return r
    }

    private func send(_ r: URLRequest, body: Data? = nil) async throws -> (Int, [String: Any]) {
        let (data, resp) = try await (body == nil ? URLSession.shared.data(for: r) : URLSession.shared.upload(for: r, from: body!))
        let code = (resp as? HTTPURLResponse)?.statusCode ?? 0
        let json = (try? JSONSerialization.jsonObject(with: data)) as? [String: Any] ?? [:]
        return (code, json)
    }

    func postBundle(_ url: URL) async throws -> String {
        let (code, j) = try await send(request("POST", "v1/scans"), body: try Data(contentsOf: url))
        guard code == 201 || code == 200, let id = j["scan_id"] as? String else { throw URLError(.badServerResponse) }
        return id
    }

    /// Uploads every file under `filesRoot`; returns names still waiting.
    func uploadFiles(scanId: String, filesRoot: URL) async -> [String] {
        let fm = FileManager.default
        let all = (fm.enumerator(at: filesRoot, includingPropertiesForKeys: nil)?.compactMap { $0 as? URL } ?? [])
            .filter { (try? $0.resourceValues(forKeys: [.isRegularFileKey]).isRegularFile) == true }
            .map { String($0.path.dropFirst(filesRoot.path.count + 1)) }
            .sorted { (CloudUpload.priority($0), $0) < (CloudUpload.priority($1), $1) }
        var left: [String] = []
        for name in all {
            let url = filesRoot.appendingPathComponent(name)
            let path = "v1/scans/\(scanId)/uploads/\(name)"
            do {
                let (sc, st) = try await send(request("GET", path))
                var received = sc == 200 ? (st["received"] as? Int ?? 0) : 0
                var verified = sc == 200 && (st["verified"] as? Bool ?? false)
                let h = try FileHandle(forReadingFrom: url)
                defer { try? h.close() }
                while !verified {
                    try h.seek(toOffset: UInt64(received))
                    let chunk = try h.read(upToCount: 1 << 20) ?? Data()
                    let (code, j) = try await send(request("PUT", path, query: "offset=\(received)"), body: chunk)
                    if code == 409, let d = j["detail"] as? [String: Any], let r = d["received"] as? Int { received = r; continue }
                    guard code == 200 else { throw URLError(.badServerResponse) }
                    received = j["received"] as? Int ?? received
                    verified = j["verified"] as? Bool ?? false
                    if !verified && chunk.isEmpty { throw URLError(.cannotParseResponse) } // all sent but hash rejected
                }
                try fm.removeItem(at: url) // the cloud has it and the hash matched
            } catch {
                left.append(name)
                if (error as? URLError)?.code == .notConnectedToInternet { break }
            }
        }
        return left
    }

    /// Every scan still on the phone; a scan folder goes only when the bundle and all its files are in the cloud.
    static func uploadAll(base: URL, token: String) async -> (done: Int, waiting: Int) {
        let c = CloudUpload(base: base, token: token)
        let fm = FileManager.default
        var done = 0, waiting = 0
        for d in (try? fm.contentsOfDirectory(at: PhoneScanSession.scansDir, includingPropertiesForKeys: nil)) ?? [] {
            let bundle = d.appendingPathComponent("bundle.sscan"), idFile = d.appendingPathComponent("cloud_id")
            guard fm.fileExists(atPath: bundle.path) else { continue }
            do {
                var id = (try? String(contentsOf: idFile, encoding: .utf8))?.trimmingCharacters(in: .whitespacesAndNewlines) ?? ""
                if id.isEmpty { id = try await c.postBundle(bundle); try id.write(to: idFile, atomically: true, encoding: .utf8) }
                let left = await c.uploadFiles(scanId: id, filesRoot: d.appendingPathComponent("files"))
                if left.isEmpty { try? fm.removeItem(at: d); done += 1 } else { waiting += 1 }
            } catch { waiting += 1 }
        }
        return (done, waiting)
    }
}

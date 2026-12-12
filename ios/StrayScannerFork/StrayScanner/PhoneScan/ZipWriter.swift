//  Phone-only scan (fork addition). Minimal ZIP writer, STORED entries (no compression), streaming to a file.
//  Enough for the .sscan bundle and for packing the Stray depth folders; no third-party dependency.

import Foundation

final class ZipWriter {
    private struct Entry { let name: Data; let crc: UInt32; let size: UInt32; let offset: UInt32 }
    private let handle: FileHandle
    private var entries: [Entry] = []
    private var offset: UInt64 = 0

    init(url: URL) throws {
        FileManager.default.createFile(atPath: url.path, contents: nil)
        handle = try FileHandle(forWritingTo: url)
    }

    func add(_ name: String, data: Data) throws {
        precondition(offset + UInt64(data.count) < UInt64(UInt32.max), "bundle over 4 GB needs ZIP64")
        let n = Data(name.utf8)
        let crc = CRC32.checksum(data)
        var h = Data()
        h.le32(0x04034b50); h.le16(20); h.le16(0x0800) /* UTF-8 names */; h.le16(0) /* stored */
        h.le16(0); h.le16(0x21) /* 1980-01-01 */
        h.le32(crc); h.le32(UInt32(data.count)); h.le32(UInt32(data.count)); h.le16(UInt16(n.count)); h.le16(0)
        h.append(n)
        entries.append(Entry(name: n, crc: crc, size: UInt32(data.count), offset: UInt32(offset)))
        handle.write(h); handle.write(data)
        offset += UInt64(h.count + data.count)
    }

    func add(_ name: String, file: URL) throws { try add(name, data: try Data(contentsOf: file, options: .mappedIfSafe)) }

    func close() throws {
        let start = offset
        var cd = Data()
        for e in entries {
            cd.le32(0x02014b50); cd.le16(20); cd.le16(20); cd.le16(0x0800); cd.le16(0); cd.le16(0); cd.le16(0x21)
            cd.le32(e.crc); cd.le32(e.size); cd.le32(e.size); cd.le16(UInt16(e.name.count))
            cd.le16(0); cd.le16(0); cd.le16(0); cd.le16(0); cd.le32(0); cd.le32(e.offset)
            cd.append(e.name)
        }
        var end = Data()
        end.le32(0x06054b50); end.le16(0); end.le16(0); end.le16(UInt16(entries.count)); end.le16(UInt16(entries.count))
        end.le32(UInt32(cd.count)); end.le32(UInt32(start)); end.le16(0)
        handle.write(cd); handle.write(end)
        try handle.close()
    }
}

enum CRC32 {
    private static let table: [UInt32] = (0..<256).map { i -> UInt32 in
        var c = UInt32(i)
        for _ in 0..<8 { c = (c & 1) != 0 ? 0xEDB88320 ^ (c >> 1) : c >> 1 }
        return c
    }
    static func checksum(_ data: Data) -> UInt32 {
        var c: UInt32 = 0xFFFFFFFF
        data.withUnsafeBytes { (p: UnsafeRawBufferPointer) in
            for b in p { c = table[Int((c ^ UInt32(b)) & 0xFF)] ^ (c >> 8) }
        }
        return c ^ 0xFFFFFFFF
    }
}

extension Data {
    mutating func le16(_ v: UInt16) { var x = v.littleEndian; Swift.withUnsafeBytes(of: &x) { append(contentsOf: $0) } }
    mutating func le32(_ v: UInt32) { var x = v.littleEndian; Swift.withUnsafeBytes(of: &x) { append(contentsOf: $0) } }
    mutating func leF32(_ v: Float) { le32(v.bitPattern) }
    mutating func leF64(_ v: Double) { var x = v.bitPattern.littleEndian; Swift.withUnsafeBytes(of: &x) { append(contentsOf: $0) } }
}

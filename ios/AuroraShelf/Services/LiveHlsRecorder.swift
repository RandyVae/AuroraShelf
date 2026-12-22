import Foundation

public struct LiveRecordingFile: Identifiable, Hashable, Sendable {
    public var id: String { path }
    public let name: String
    public let path: String
    public let sizeBytes: Int64
    public let modifiedAt: Date
}

@MainActor
public final class LiveHlsRecorder: ObservableObject {
    public static let shared = LiveHlsRecorder()

    @Published public private(set) var isRecording = false
    @Published public private(set) var activeTitle = ""
    @Published public private(set) var bytesWritten: Int64 = 0
    @Published public private(set) var volumeIndex = 1
    @Published public private(set) var statusMessage: String?

    nonisolated private static let maxVolumeBytes: Int64 = 250 * 1024 * 1024
    private var recordTask: Task<Void, Never>?

    private init() {}

    public static func recordingsDirectory() -> URL {
        let appSupport = FileManager.default.urls(for: .applicationSupportDirectory, in: .userDomainMask).first!
        let dir = appSupport.appendingPathComponent("live_recordings", isDirectory: true)
        try? FileManager.default.createDirectory(at: dir, withIntermediateDirectories: true)
        return dir
    }

    public func listRecordings() -> [LiveRecordingFile] {
        let dir = Self.recordingsDirectory()
        let urls = (try? FileManager.default.contentsOfDirectory(at: dir, includingPropertiesForKeys: [.fileSizeKey, .contentModificationDateKey])) ?? []
        return urls
            .filter { $0.pathExtension == "ts" || $0.pathExtension == "m4s" }
            .compactMap { url in
                let vals = try? url.resourceValues(forKeys: [.fileSizeKey, .contentModificationDateKey])
                return LiveRecordingFile(
                    name: url.lastPathComponent,
                    path: url.path,
                    sizeBytes: Int64(vals?.fileSize ?? 0),
                    modifiedAt: vals?.contentModificationDate ?? .distantPast
                )
            }
            .sorted { $0.modifiedAt > $1.modifiedAt }
    }

    public func deleteRecording(at path: String) {
        try? FileManager.default.removeItem(atPath: path)
    }

    public func start(title: String, playlistURL: String, headers: [String: String] = [:]) {
        guard playlistURL.lowercased().hasPrefix("https://") else {
            statusMessage = "仅支持录制 HTTPS HLS 流"
            return
        }
        guard !isRecording else { return }
        isRecording = true
        activeTitle = title
        bytesWritten = 0
        volumeIndex = 1
        statusMessage = "录制中"

        let safe = title.components(separatedBy: CharacterSet.alphanumerics.inverted).joined(separator: "_")
        let prefix = safe.isEmpty ? "live" : String(safe.prefix(32))
        let stamp = Int(Date().timeIntervalSince1970)
        let dir = Self.recordingsDirectory()

        recordTask = Task.detached(priority: .utility) { [weak self] in
            var seen = Set<String>()
            var vol = 1
            var volBytes: Int64 = 0
            var totalBytes: Int64 = 0
            var activeURL = playlistURL
            var fileURL = dir.appendingPathComponent("\(prefix)_\(stamp)_part\(vol).ts")
            FileManager.default.createFile(atPath: fileURL.path, contents: nil)
            var handle = try? FileHandle(forWritingTo: fileURL)

            defer {
                try? handle?.close()
                let finalBytes = totalBytes
                let finalVol = vol
                Task { @MainActor [weak self] in
                    self?.isRecording = false
                    self?.statusMessage = "已保存 \(finalBytes / 1024) KB（\(finalVol) 卷）"
                }
            }

            while !Task.isCancelled {
                guard let url = URL(string: activeURL) else { break }
                var req = URLRequest(url: url, timeoutInterval: 15)
                headers.forEach { req.setValue($1, forHTTPHeaderField: $0) }
                guard let (data, resp) = try? await URLSession.shared.data(for: req),
                      let http = resp as? HTTPURLResponse,
                      (200..<300).contains(http.statusCode),
                      let m3u8 = String(data: data, encoding: .utf8) else {
                    try? await Task.sleep(nanoseconds: 2_500_000_000)
                    continue
                }
                let parsedRaw = await AuroraCoreManager.shared.parseHlsMediaPlaylistJson(baseUrl: activeURL, m3u8Text: m3u8)
                guard let pData = parsedRaw.data(using: .utf8),
                      let obj = (try? JSONSerialization.jsonObject(with: pData)) as? [String: Any] else {
                    try? await Task.sleep(nanoseconds: 2_500_000_000)
                    continue
                }
                if let variant = obj["variant_url"] as? String, variant.lowercased().hasPrefix("https://") {
                    activeURL = variant
                    continue
                }
                let segs = (obj["segments"] as? [[String: Any]]) ?? []
                for seg in segs {
                    if Task.isCancelled { break }
                    guard let segURLStr = seg["url"] as? String,
                          !seen.contains(segURLStr),
                          let segURL = URL(string: segURLStr) else { continue }
                    seen.insert(segURLStr)
                    if seen.count > 400, let first = seen.first { seen.remove(first) }
                    var sReq = URLRequest(url: segURL, timeoutInterval: 15)
                    headers.forEach { sReq.setValue($1, forHTTPHeaderField: $0) }
                    guard let (segData, sResp) = try? await URLSession.shared.data(for: sReq),
                          let sHttp = sResp as? HTTPURLResponse,
                          (200..<300).contains(sHttp.statusCode) else { continue }
                    if volBytes + Int64(segData.count) > Self.maxVolumeBytes {
                        try? handle?.close()
                        vol += 1
                        volBytes = 0
                        fileURL = dir.appendingPathComponent("\(prefix)_\(stamp)_part\(vol).ts")
                        FileManager.default.createFile(atPath: fileURL.path, contents: nil)
                        handle = try? FileHandle(forWritingTo: fileURL)
                    }
                    try? handle?.write(contentsOf: segData)
                    volBytes += Int64(segData.count)
                    totalBytes += Int64(segData.count)
                    let curTotal = totalBytes
                    let curVol = vol
                    await MainActor.run { [weak self] in
                        self?.bytesWritten = curTotal
                        self?.volumeIndex = curVol
                        self?.statusMessage = "录制中 · 分卷 \(curVol)"
                    }
                }
                if (obj["is_endlist"] as? Bool) == true { break }
                let target = (obj["target_duration_sec"] as? Double) ?? 4.0
                let sleepNs = UInt64(max(1.5, min(6.0, target * 0.8)) * 1_000_000_000)
                try? await Task.sleep(nanoseconds: sleepNs)
            }
        }
    }

    public func stop() {
        recordTask?.cancel()
        recordTask = nil
        isRecording = false
    }
}

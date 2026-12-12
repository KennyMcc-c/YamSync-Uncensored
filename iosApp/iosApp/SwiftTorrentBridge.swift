import Foundation
import ComposeApp
import LibTorrent

private func torrentHex(_ data: Data) -> String {
    data.map { String(format: "%02x", $0) }.joined()
}

final class SwiftTorrentFile: NSObject, IosTorrentFile {
    let handle: TorrentHandle
    let entry: FileEntry
    let path: String
    let infoHash: String

    init(handle: TorrentHandle, entry: FileEntry, path: String, hash: String) {
        self.handle = handle
        self.entry = entry
        self.path = path
        self.infoHash = hash
    }

    func getInfoHash() -> String { infoHash }
    func getFileIndex() -> Int32 { Int32(entry.index) }
    func getFileName() -> String { entry.name }
    func getFilePath() -> String { path }
    func getTotalSize() -> Int64 { Int64(clamping: entry.size) }
    func getFileOffset() -> Int64 { Int64(clamping: entry.offset) }
    func getPieceLength() -> Int32 { Int32(clamping: entry.pieceLength) }
    func getFirstPiece() -> Int32 { Int32(clamping: entry.begin_idx) }
    func getLastPiece() -> Int32 { Int32(clamping: max(entry.end_idx, entry.begin_idx + 1) - 1) }
}

final class SwiftTorrentStatus: NSObject, IosTorrentStatus {
    private let percentValue: Int32
    private let downloadedValue: Int64
    private let totalValue: Int64
    private let peersValue: Int32
    private let rateValue: Int64
    private let completeValue: Bool

    init(percent: Int, downloaded: Int64, total: Int64, peers: Int, rate: Int64, complete: Bool) {
        percentValue = Int32(clamping: percent)
        downloadedValue = downloaded
        totalValue = total
        peersValue = Int32(clamping: peers)
        rateValue = rate
        completeValue = complete
    }

    func getPercent() -> Int32 { percentValue }
    func getDownloadedBytes() -> Int64 { downloadedValue }
    func getTotalBytes() -> Int64 { totalValue }
    func getPeers() -> Int32 { peersValue }
    func getDownloadRate() -> Int64 { rateValue }
    func isComplete() -> Bool { completeValue }
}

final class SwiftTorrentBridge: NSObject, IosTorrentBridge {
    private let sessionLock = NSLock()
    private let filesLock = NSLock()
    private let errorLock = NSLock()
    private var sessionValue: Session?
    private var files: [String: SwiftTorrentFile] = [:]
    private var errorValue = ""

    private func setError(_ message: String) {
        errorLock.lock()
        errorValue = message
        errorLock.unlock()
    }

    func lastError() -> String {
        errorLock.lock()
        defer { errorLock.unlock() }
        return errorValue
    }

    private func normalizeHash(_ magnetOrHash: String) -> String {
        if let range = magnetOrHash.range(
            of: "btih:([0-9a-fA-F]{40})", options: .regularExpression
        ) {
            let value = String(magnetOrHash[range])
            return String(value.dropFirst(5).prefix(40)).lowercased()
        }
        var raw = magnetOrHash.trimmingCharacters(in: .whitespacesAndNewlines)
        if raw.hasPrefix("torrent:") { raw.removeFirst("torrent:".count) }
        return String(raw.split(separator: ":").first ?? Substring(raw)).lowercased()
    }

    private func makeSession() -> Session {
        sessionLock.lock()
        defer { sessionLock.unlock() }
        if let sessionValue { return sessionValue }

        let caches = FileManager.default.urls(for: .cachesDirectory, in: .userDomainMask)[0]
        let root = caches.appendingPathComponent("YamSyncTorrent", isDirectory: true)
        let torrents = root.appendingPathComponent("metadata", isDirectory: true)
        let resume = root.appendingPathComponent("resume", isDirectory: true)
        for url in [root, torrents, resume] {
            try? FileManager.default.createDirectory(at: url, withIntermediateDirectories: true)
        }

        let settings = Session.Settings()
        settings.agentName = "YamSync/1.9.15"
        settings.peerFingerprint = "-YS1915-"
        settings.preallocateStorage = false
        settings.maxActiveTorrents = 8
        settings.maxDownloadingTorrents = 4
        settings.maxUploadingTorrents = 4
        settings.maxDownloadSpeed = 0
        settings.maxUploadSpeed = 0
        settings.isDhtEnabled = true
        settings.isLsdEnabled = true
        settings.isUtpEnabled = true
        settings.isUpnpEnabled = false
        settings.isNatEnabled = false
        settings.encryptionPolicy = .disabled
        settings.validateHttpsTrackers = true
        settings.portBindRetries = 20
        settings.outgoingInterfaces = ""
        settings.listenInterfaces = "0.0.0.0:6881"
        settings.proxyType = .none
        settings.proxyHostname = ""
        settings.proxyHostPort = 0
        settings.proxyAuthRequired = false
        settings.proxyUsername = ""
        settings.proxyPassword = ""
        settings.proxyPeerConnections = false

        let created = Session(
            root,
            torrentsPath: torrents,
            fastResumePath: resume,
            settings: settings,
            storages: [:]
        )
        sessionValue = created
        return created
    }

    private func findHandle(_ session: Session, hash: String) -> TorrentHandle? {
        session.torrents.first { handle in
            handle.infoHashes.hasV1 && torrentHex(handle.infoHashes.v1).lowercased() == hash
        }
    }

    private func isAudio(_ name: String) -> Bool {
        let ext = URL(fileURLWithPath: name).pathExtension.lowercased()
        return ["mp3", "flac", "m4a", "m4b", "aac", "wav", "aiff", "aif", "alac", "caf", "ogg", "opus", "wma"].contains(ext)
    }

    private func chooseFile(_ entries: [FileEntry], preferred: Int) -> FileEntry? {
        let nonempty = entries.filter { $0.size > 0 }
        if preferred >= 0, let exact = nonempty.first(where: { Int($0.index) == preferred }) { return exact }
        return nonempty.filter { isAudio($0.name) }.max(by: { $0.size < $1.size })
            ?? nonempty.max(by: { $0.size < $1.size })
    }

    func open(magnet: String, preferredFileIndex: Int32) -> IosTorrentFile? {
        let hash = normalizeHash(magnet)
        let requested = Int(preferredFileIndex)
        let lookupKey = requested >= 0 ? "\(hash):\(requested)" : nil

        filesLock.lock()
        let cached = lookupKey != nil ? files[lookupKey!] : files.first(where: { $0.key.hasPrefix("\(hash):") })?.value
        filesLock.unlock()
        if let cached { setError(""); return cached }
        guard hash.count == 40, let url = URL(string: magnet) else {
            setError("Некорректная magnet-ссылка")
            return nil
        }

        let session = makeSession()
        var handle = findHandle(session, hash: hash)
        if handle == nil {
            let downloadable = MagnetURI(unsafeWithMagnetURI: url)
            handle = session.addTorrent(downloadable)
        }
        guard let handle else {
            setError("Торрент не добавился в нативную сессию")
            return nil
        }
        handle.resume()

        let deadline = Date().addingTimeInterval(45)
        var snapshot = handle.snapshot
        while Date() < deadline {
            handle.updateSnapshot()
            snapshot = handle.snapshot
            if snapshot.hasMetadata && !snapshot.files.isEmpty { break }
            Thread.sleep(forTimeInterval: 0.15)
        }
        guard snapshot.hasMetadata, !snapshot.files.isEmpty,
              let entry = chooseFile(snapshot.files, preferred: requested) else {
            setError("Не удалось получить сведения о раздаче за 45 секунд (нет пиров?)")
            return nil
        }
        guard entry.pieceLength > 0, entry.size > 0,
              let downloadPath = snapshot.downloadPath else {
            setError("Раздача не содержит читаемого аудиофайла")
            return nil
        }

        handle.setAllFilesPriority(.dontDownload)
        filesLock.lock()
        let active = files.values.filter { $0.infoHash == hash }
        filesLock.unlock()
        for file in active { file.handle.setFilePriority(.topPriority, at: Int(file.entry.index)) }
        handle.setFilePriority(.topPriority, at: Int(entry.index))
        handle.setSequentialDownload(true)
        handle.setFirstLastPriorityDownload(true)
        handle.resume()
        handle.setPieceDeadline(Int(entry.begin_idx), milliseconds: 0)

        let file = SwiftTorrentFile(
            handle: handle,
            entry: entry,
            path: downloadPath.appendingPathComponent(entry.path).path,
            hash: hash
        )
        filesLock.lock()
        files["\(hash):\(entry.index)"] = file
        filesLock.unlock()
        setError("")
        return file
    }

    private func waitForPiece(_ file: SwiftTorrentFile, piece: Int) -> Bool {
        let deadline = Date().addingTimeInterval(60)
        while Date() < deadline {
            file.handle.setPiecePriority(7, at: piece)
            file.handle.setPieceDeadline(piece, milliseconds: 0)
            if file.handle.hasPiece(piece) { return true }
            Thread.sleep(forTimeInterval: 0.12)
        }
        return false
    }

    func readAt(file: IosTorrentFile, position: Int64, size: Int32) -> Data? {
        guard let file = file as? SwiftTorrentFile else {
            setError("Неизвестный дескриптор торрент-файла")
            return nil
        }
        let total = file.getTotalSize()
        if position >= total { return Data() }
        guard position >= 0, size > 0, file.getPieceLength() > 0 else {
            setError("Некорректный диапазон чтения раздачи")
            return nil
        }
        let end = min(position + Int64(size), total)
        let pieceLength = Int64(file.getPieceLength())
        let offset = file.getFileOffset()
        let first = Int((offset + position) / pieceLength)
        let last = Int((offset + end - 1) / pieceLength)
        let lastFilePiece = Int(file.getLastPiece())

        for piece in first...min(last + 4, lastFilePiece) {
            file.handle.setPiecePriority(7, at: piece)
        }
        for piece in first...last where !waitForPiece(file, piece: piece) {
            let peers = status(file: file)?.getPeers() ?? 0
            setError("Кусок \(piece) не скачался за минуту; пиров: \(peers)")
            return nil
        }

        guard let handle = FileHandle(forReadingAtPath: file.path) else {
            setError("Файл раздачи не найден: \(file.entry.name)")
            return nil
        }
        defer { try? handle.close() }
        handle.seek(toFileOffset: UInt64(position))
        let wanted = Int(end - position)
        let data = handle.readData(ofLength: wanted)
        guard data.count == wanted else {
            setError("Короткое чтение раздачи: \(data.count) из \(wanted) байт")
            return nil
        }
        setError("")
        return data
    }

    func status(file: IosTorrentFile) -> IosTorrentStatus? {
        guard let file = file as? SwiftTorrentFile else { return nil }
        file.handle.updateSnapshot()
        let snapshot = file.handle.snapshot
        let total = file.getTotalSize()
        let offset = file.getFileOffset()
        let length = Int64(file.getPieceLength())
        guard total > 0, length > 0 else {
            return SwiftTorrentStatus(percent: 100, downloaded: 0, total: total, peers: 0, rate: 0, complete: true)
        }
        let pieces = snapshot.pieces ?? []
        var downloaded: Int64 = 0
        for piece in Int(file.getFirstPiece())...Int(file.getLastPiece()) {
            guard piece >= 0, piece < pieces.count, pieces[piece].boolValue else { continue }
            let start = Int64(piece) * length
            let selectedStart = max(offset, start)
            let selectedEnd = min(offset + total, start + length)
            downloaded += max(0, selectedEnd - selectedStart)
        }
        let complete = downloaded == total
        let percent = complete ? 100 : min(99, Int(Double(downloaded) * 100 / Double(total)))
        return SwiftTorrentStatus(
            percent: percent,
            downloaded: downloaded,
            total: total,
            peers: Int(snapshot.numberOfPeers),
            rate: Int64(clamping: snapshot.downloadRate),
            complete: complete
        )
    }

    func delete(magnet: String) -> Bool {
        let hash = normalizeHash(magnet)
        filesLock.lock()
        let opened = files.values.filter { $0.infoHash == hash }
        let openedKeys = files.keys.filter { $0.hasPrefix("\(hash):") }
        for key in openedKeys { files.removeValue(forKey: key) }
        filesLock.unlock()

        let session = makeSession()
        var handles = opened.map { $0.handle }
        if handles.isEmpty, let existing = findHandle(session, hash: hash) { handles = [existing] }
        guard !handles.isEmpty else {
            setError("Открытая торрент-загрузка не найдена")
            return false
        }
        var unique: [ObjectIdentifier: TorrentHandle] = [:]
        for handle in handles { unique[ObjectIdentifier(handle)] = handle }
        for handle in unique.values { session.removeTorrent(handle, deleteFiles: false) }

        let root = session.downloadPath
        var success = true
        for file in opened {
            let standardized = URL(fileURLWithPath: file.path).standardizedFileURL.path
            guard standardized.hasPrefix(root + "/") else { continue }
            if FileManager.default.fileExists(atPath: standardized) {
                do { try FileManager.default.removeItem(atPath: standardized) }
                catch { success = false }
            }
        }
        setError(success ? "" : "Не все файлы раздачи удалось удалить")
        return success
    }
}

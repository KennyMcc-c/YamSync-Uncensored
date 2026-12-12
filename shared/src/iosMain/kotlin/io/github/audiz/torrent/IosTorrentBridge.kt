package io.github.audiz.torrent

import kotlin.concurrent.Volatile
import platform.Foundation.NSData

/** Описание одного выбранного аудиофайла внутри раздачи. */
interface IosTorrentFile {
    fun getInfoHash(): String
    fun getFileIndex(): Int
    fun getFileName(): String
    fun getFilePath(): String
    fun getTotalSize(): Long
    fun getFileOffset(): Long
    fun getPieceLength(): Int
    fun getFirstPiece(): Int
    fun getLastPiece(): Int
}

/** Снимок прогресса именно выбранного файла, а не всей раздачи. */
interface IosTorrentStatus {
    fun getPercent(): Int
    fun getDownloadedBytes(): Long
    fun getTotalBytes(): Long
    fun getPeers(): Int
    fun getDownloadRate(): Long
    fun isComplete(): Boolean
}

/**
 * Нативный Swift/libtorrent-мост. Методы могут блокировать вызывающий поток:
 * Kotlin вызывает их только из фоновых корутин, никогда из UI Main.
 */
interface IosTorrentBridge {
    fun open(magnet: String, preferredFileIndex: Int): IosTorrentFile?
    fun readAt(file: IosTorrentFile, position: Long, size: Int): NSData?
    fun status(file: IosTorrentFile): IosTorrentStatus?
    fun delete(magnet: String): Boolean
    fun lastError(): String
}

object IosTorrentBridgeRegistry {
    @Volatile
    internal var bridge: IosTorrentBridge? = null

    fun register(bridge: IosTorrentBridge) {
        this.bridge = bridge
    }
}

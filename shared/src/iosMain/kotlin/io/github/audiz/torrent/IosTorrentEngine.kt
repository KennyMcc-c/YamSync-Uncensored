package io.github.audiz.torrent

import io.github.audiz.core.currentTimeMillis
import io.github.audiz.fckcensor.TorrentRegistry
import kotlinx.cinterop.BetaInteropApi
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.usePinned
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import platform.Foundation.getBytes

/** Общий iOS-движок для скачивания и AVAssetResourceLoader. */
@OptIn(ExperimentalForeignApi::class, BetaInteropApi::class)
internal object IosTorrentEngine {
    private val openMutex = Mutex()
    private val files = mutableMapOf<String, IosTorrentFile>()

    private fun key(hash: String, index: Int) = "$hash:$index"

    private fun cached(hash: String, preferredFileIndex: Int): IosTorrentFile? =
        if (preferredFileIndex >= 0) files[key(hash, preferredFileIndex)]
        else files.entries.firstOrNull { it.key.startsWith("$hash:") }?.value

    suspend fun open(magnetOrHash: String, preferredFileIndex: Int = -1): IosTorrentFile? =
        openMutex.withLock {
            val hash = normalizeHash(magnetOrHash)
            cached(hash, preferredFileIndex)?.let { return@withLock it }
            val bridge = IosTorrentBridgeRegistry.bridge ?: run {
                TorrentRegistry.lastStatus = "Нативный торрент-движок iOS не зарегистрирован"
                return@withLock null
            }
            TorrentRegistry.lastStatus = "Подключаюсь к пирам (DHT)…"
            val magnet = if (magnetOrHash.startsWith("magnet:")) {
                TorrentRegistry.withTrackers(magnetOrHash)
            } else {
                TorrentRegistry.magnetOf(hash, null)
            }
            val file = withContext(Dispatchers.Default) {
                runCatching { bridge.open(magnet, preferredFileIndex) }.getOrNull()
            }
            if (file == null) {
                TorrentRegistry.lastStatus = bridge.lastError().ifBlank {
                    "Не удалось получить сведения о раздаче (нет пиров?)"
                }
                return@withLock null
            }
            files[key(file.getInfoHash(), file.getFileIndex())] = file
            publish(file)
            file
        }

    suspend fun readAt(file: IosTorrentFile, position: Long, size: Int): ByteArray =
        withContext(Dispatchers.Default) {
            val bridge = IosTorrentBridgeRegistry.bridge
                ?: error("Нативный торрент-движок iOS не зарегистрирован")
            val data = bridge.readAt(file, position, size)
                ?: error(bridge.lastError().ifBlank { "Не удалось прочитать куски раздачи" })
            val length = data.length.toInt()
            if (length == 0) return@withContext ByteArray(0)
            check(length <= size) { "Торрент-движок вернул больше запрошенных данных" }
            ByteArray(length).also { bytes ->
                bytes.usePinned { pinned ->
                    data.getBytes(pinned.addressOf(0), length = data.length)
                }
            }.also { publish(file) }
        }

    fun publish(file: IosTorrentFile) {
        val bridge = IosTorrentBridgeRegistry.bridge ?: return
        val status = runCatching { bridge.status(file) }.getOrNull() ?: return
        val complete = status.isComplete()
        val peers = status.getPeers()
        val speed = formatSpeed(status.getDownloadRate())
        val message = when {
            complete -> "Торрент: файл скачан — ${file.getFileName()}"
            peers == 0 -> "Торрент: ${status.getPercent()}% · поиск пиров · $speed"
            else -> "Торрент: ${status.getPercent()}% · $peers пиров · $speed"
        }
        TorrentRegistry.publishProgress(
            TorrentRegistry.Progress(
                infoHash = file.getInfoHash(),
                fileIndex = file.getFileIndex(),
                fileName = file.getFileName(),
                percent = status.getPercent(),
                downloadedBytes = status.getDownloadedBytes(),
                totalBytes = status.getTotalBytes(),
                peers = peers,
                downloadRateBytesPerSecond = status.getDownloadRate(),
                message = message,
                updatedAtMs = currentTimeMillis(),
            )
        )
    }

    fun isComplete(file: IosTorrentFile): Boolean =
        IosTorrentBridgeRegistry.bridge?.status(file)?.isComplete() == true

    fun progressPercent(file: IosTorrentFile): Int =
        IosTorrentBridgeRegistry.bridge?.status(file)?.getPercent() ?: 0

    suspend fun delete(magnet: String): Boolean = withContext(Dispatchers.Default) {
        val bridge = IosTorrentBridgeRegistry.bridge ?: return@withContext false
        val result = runCatching { bridge.delete(magnet) }.getOrDefault(false)
        val hash = normalizeHash(magnet)
        val iterator = files.entries.iterator()
        while (iterator.hasNext()) {
            if (iterator.next().key.startsWith("$hash:")) iterator.remove()
        }
        result
    }

    fun normalizeHash(magnetOrHash: String): String {
        val match = Regex("btih:([0-9a-fA-F]{40})").find(magnetOrHash)
        val raw = match?.groupValues?.get(1)
            ?: magnetOrHash.trim().removePrefix("torrent:").substringBefore(':')
        return raw.lowercase()
    }

    private fun formatSpeed(bytesPerSecond: Long): String = when {
        bytesPerSecond >= 1024L * 1024L ->
            "${((bytesPerSecond / 1048576.0) * 10.0).toLong() / 10.0} МБ/с"
        bytesPerSecond >= 1024L -> "${bytesPerSecond / 1024L} КБ/с"
        else -> "$bytesPerSecond Б/с"
    }
}

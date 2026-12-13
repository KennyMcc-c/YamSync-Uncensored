package io.github.audiz.torrent

import io.github.audiz.core.currentTimeMillis
import io.github.audiz.fckcensor.TorrentRegistry
import io.github.audiz.inspectLocalAudioFile
import io.github.audiz.player.LocalTrackResolver
import io.github.audiz.sanitizeDirName
import io.github.audiz.sanitizeKeepSpaces
import kotlinx.cinterop.BetaInteropApi
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import platform.Foundation.NSFileManager
import platform.Foundation.NSFileSize
import platform.Foundation.NSNumber
import platform.Foundation.NSURL
import platform.Foundation.NSURLIsExcludedFromBackupKey
import platform.Foundation.NSUUID

/** Скачивание выбранного файла раздачи через настоящий нативный libtorrent. */
@OptIn(BetaInteropApi::class, ExperimentalForeignApi::class)
actual suspend fun torrentDownloadToLibrary(
    magnet: String,
    title: String,
    artist: String,
    storagePath: String,
    selected: TorrentAudioFile?,
    batch: Set<Int>,
): Boolean = withContext(Dispatchers.Default) {
    val file = IosTorrentEngine.open(magnet, -1) ?: return@withContext false
    val deadline = currentTimeMillis() + 20 * 60_000L
    while (!IosTorrentEngine.isComplete(file)) {
        if (currentTimeMillis() > deadline) {
            TorrentRegistry.lastStatus = "Таймаут скачивания ${file.getInfoHash()} (${file.getFileName()})"
            return@withContext false
        }
        IosTorrentEngine.publish(file)
        TorrentRegistry.lastStatus =
            "Торрент: скачивание ${IosTorrentEngine.progressPercent(file)}% — ${file.getFileName()}"
        delay(1000)
    }

    val fileManager = NSFileManager.defaultManager
    val sourcePath = file.getFilePath()
    val sourceSize = (fileManager.attributesOfItemAtPath(sourcePath, error = null)
        ?.get(NSFileSize) as? NSNumber)?.longValue ?: 0L
    if (!fileManager.fileExistsAtPath(sourcePath) || sourceSize != file.getTotalSize()) {
        TorrentRegistry.lastStatus = "Файл раздачи не найден или скачан не полностью"
        return@withContext false
    }

    val baseName = file.getFileName().substringBeforeLast('.')
    val ext = file.getFileName().substringAfterLast('.', "mp3")
    val finalName = if (title.isNotBlank() && !baseName.contains(title, ignoreCase = true)) {
        "$baseName — $title.$ext"
    } else {
        file.getFileName()
    }
    val artistDir = "$storagePath/Torrent/${sanitizeDirName(artist.ifBlank { "Торрент" })}"
    val targetPath = "$artistDir/${sanitizeKeepSpaces(finalName)}"
    val partPath = "$artistDir/.${NSUUID.UUID().UUIDString}.part.$ext"

    try {
        fileManager.createDirectoryAtPath(
            artistDir, withIntermediateDirectories = true, attributes = null, error = null,
        )
        if (!fileManager.copyItemAtPath(sourcePath, toPath = partPath, error = null)) {
            error("Не удалось скопировать файл раздачи")
        }
        val copiedSize = (fileManager.attributesOfItemAtPath(partPath, error = null)
            ?.get(NSFileSize) as? NSNumber)?.longValue ?: 0L
        if (copiedSize != file.getTotalSize()) error("Скопированы не все байты торрента")
        val inspection = inspectLocalAudioFile(partPath)
        if (!inspection.isValid) error(inspection.error ?: "Аудиофайл не прошёл проверку")
        if (fileManager.fileExistsAtPath(targetPath) &&
            !fileManager.removeItemAtPath(targetPath, error = null)
        ) error("Не удалось заменить прежний файл")
        if (!fileManager.moveItemAtPath(partPath, toPath = targetPath, error = null)) {
            error("Не удалось опубликовать скачанный файл")
        }
        runCatching {
            NSURL.fileURLWithPath(targetPath).setResourceValue(
                NSNumber(bool = true), forKey = NSURLIsExcludedFromBackupKey, error = null,
            )
        }
        LocalTrackResolver.invalidateAllCaches()
        TorrentRegistry.lastStatus = "Скачано с торрента: ${file.getFileName()}"
        true
    } catch (e: CancellationException) {
        throw e
    } catch (e: Throwable) {
        TorrentRegistry.lastStatus = "Не удалось сохранить торрент: ${e.message}"
        false
    } finally {
        if (fileManager.fileExistsAtPath(partPath)) {
            fileManager.removeItemAtPath(partPath, error = null)
        }
    }
}

actual suspend fun torrentDeleteDownload(magnet: String): Boolean {
    val deleted = IosTorrentEngine.delete(magnet)
    TorrentRegistry.unregisterMagnet(magnet)
    TorrentRegistry.lastStatus = if (deleted) {
        "Торрент-загрузка удалена"
    } else {
        IosTorrentBridgeRegistry.bridge?.lastError()?.ifBlank { null }
            ?: "Открытая торрент-загрузка не найдена"
    }
    return deleted
}

internal actual suspend fun torrentContents(magnet: String, timeoutSeconds: Int): List<TorrentAudioFile>? = null

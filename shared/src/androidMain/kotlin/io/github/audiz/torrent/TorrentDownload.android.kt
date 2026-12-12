package io.github.audiz.torrent

import io.github.audiz.fckcensor.TorrentRegistry
import io.github.audiz.player.LocalTrackResolver
import io.github.audiz.sanitizeDirName
import io.github.audiz.sanitizeKeepSpaces
import io.github.audiz.temporaryAudioFile
import io.github.audiz.util.AppLogger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext
import java.io.File

/**
 * Android: скачать раздачу по magnet целиком и сохранить выбранный аудио-файл
 * в музыкальную библиотеку (подкаталог «Торрент» внутри storagePath).
 *
 * Прогресс публикуется в TorrentRegistry.lastStatus — его же показывает плеер
 * и экран поиска торрентов. Таймаут скачивания — 20 минут (флаки бывают
 * большими, мобильная сеть медленная); по таймауту возвращаем false.
 */
actual suspend fun torrentDownloadToLibrary(
    magnet: String,
    title: String,
    artist: String,
    storagePath: String,
): Boolean = withContext(Dispatchers.IO) {
    val open = runCatching { TorrentEngine.ensureOpen(magnet, -1) }.getOrNull()
        ?: return@withContext false
    val hash = open.infoHash

    val deadline = System.currentTimeMillis() + 20 * 60_000L
    while (!TorrentEngine.isComplete(open)) {
        if (System.currentTimeMillis() > deadline) {
            AppLogger.w("TorrentDownload", "Таймаут скачивания $hash (${open.fileName})")
            return@withContext false
        }
        TorrentRegistry.lastStatus =
            "Торрент: скачивание ${TorrentEngine.progressPercent(open)}% — ${open.fileName}"
        delay(1000)
    }

    // OpenResult.filePath уже абсолютный; повторное добавление cache/torrent
    // создавало неправильный путь и скачивание завершалось «файл не сошёлся».
    val file = File(open.filePath)
    if (!file.isFile || file.length() != open.totalSize) {
        AppLogger.w("TorrentDownload", "Файл не сошёлся: ${file.absolutePath}")
        return@withContext false
    }

    // Имя файла: «<имя файла из раздачи> — <название трека>.<расширение>».
    val baseName = open.fileName.substringBeforeLast('.')
    val ext = open.fileName.substringAfterLast('.', "mp3")
    val finalName = if (title.isNotBlank() && !baseName.contains(title, ignoreCase = true)) {
        "$baseName — $title.$ext"
    } else {
        open.fileName
    }
    val safeArtist = artist.ifBlank { "Торрент" }

    runCatching {
        val artistDir = File("$storagePath/Torrent", sanitizeDirName(safeArtist)).apply { mkdirs() }
        val target = File(artistDir, sanitizeKeepSpaces(finalName))
        val partial = temporaryAudioFile(target)
        file.inputStream().use { input ->
            partial.outputStream().buffered().use { output -> input.copyTo(output) }
        }
        if (partial.length() != open.totalSize) {
            partial.delete()
            throw java.io.IOException("Скопированы не все байты торрента")
        }
        if (target.exists() && !target.delete()) throw java.io.IOException("Не удалось заменить старый файл")
        if (!partial.renameTo(target)) {
            partial.inputStream().use { input ->
                target.outputStream().buffered().use { output -> input.copyTo(output) }
            }
            partial.delete()
        }
        LocalTrackResolver.invalidateAllCaches()
    }.onFailure {
        AppLogger.e("TorrentDownload", "Не удалось сохранить в библиотеку", it)
        return@withContext false
    }

    TorrentRegistry.lastStatus = "Скачано с торрента: ${open.fileName}"
    true
}

actual suspend fun torrentDeleteDownload(magnet: String): Boolean = withContext(Dispatchers.IO) {
    val deleted = TorrentEngine.delete(magnet)
    TorrentRegistry.unregisterMagnet(magnet)
    TorrentRegistry.lastStatus = if (deleted) "Торрент-загрузка удалена" else "Открытая торрент-загрузка не найдена"
    deleted
}

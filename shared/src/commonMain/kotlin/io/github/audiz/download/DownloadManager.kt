package io.github.audiz.download

import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import io.github.audiz.DispatcherIO
import io.github.audiz.api.MusicRepository
import io.github.audiz.clearAllDownloadedMusic
import io.github.audiz.clearPlaylistsCache
import io.github.audiz.copyFileToDirectPath
import io.github.audiz.copyFileToFolder
import io.github.audiz.deleteTrackFile
import io.github.audiz.loadAppConfig
import io.github.audiz.localFileExists
import io.github.audiz.inspectLocalAudioFile
import io.github.audiz.player.LocalTrackResolver
import io.github.audiz.saveAppConfig
import io.github.audiz.saveFileToDirectPath
import io.github.audiz.saveVerifiedTrackFile
import io.github.audiz.saveTrackToFolder
import io.github.audiz.sanitizeDirName
import io.github.audiz.models.BatchTrackDownloadInfo
import io.github.audiz.models.FullTrackInfo
import io.github.audiz.models.isLocalTrackId
import io.github.audiz.trackFileExists
import io.github.audiz.ui.CoverImageLoader
import io.github.audiz.util.AudioMetadataTagger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.MutableStateFlow
import io.github.audiz.util.AppLogger

/** Не даёт полной фоновой предзагрузке конкурировать за память с пакетным скачиванием альбома. */
object DownloadMemoryGuard {
    private val albumActive = MutableStateFlow(false)
    val isAlbumActive: Boolean get() = albumActive.value
    internal fun setAlbumActive(active: Boolean) { albumActive.value = active }
}

data class TrackDownloadFailure(val message: String, val retryable: Boolean)

/** Повтор имеет смысл только для временных сетевых ошибок, а не для прав, токенов и невалидного аудио. */
internal fun isRetryableDownloadFailure(message: String): Boolean {
    val m = message.lowercase()
    return listOf(
        "timeout", "timed out", "обрыв", "оборвал", "connect", "socket", "reset",
        "http 429", "http 500", "http 502", "http 503", "http 504",
        "unexpected end", "short read", "диапазон",
    ).any { it in m }
}

/** Отсекает preview, обрыв и чужой аудиофайл, но допускает разницу контейнеров и пауз на краях. */
internal fun audioDurationMismatchError(expectedMs: Long, actualMs: Long): String? {
    if (expectedMs <= 0L || actualMs <= 0L) return null
    val toleranceMs = maxOf(15_000L, expectedMs / 10L)
    val differenceMs = if (actualMs >= expectedMs) actualMs - expectedMs else expectedMs - actualMs
    if (differenceMs <= toleranceMs) return null
    return "длительность ${actualMs / 1000L} с вместо ожидаемых ${expectedMs / 1000L} с"
}

internal fun buildAlbumDownloadSummary(
    albumTitle: String,
    newlyDownloaded: Int,
    alreadyPresent: Int,
    failedTitles: List<String>,
): String {
    val counts = "скачано сейчас и проверено: $newlyDownloaded; уже на диске и проверено: $alreadyPresent"
    if (failedTitles.isEmpty()) {
        return if (newlyDownloaded == 0 && alreadyPresent > 0) {
            "✅ Альбом «$albumTitle»: новые загрузки не выполнялись — $alreadyPresent файлов уже были на диске и прошли проверку"
        } else {
            "✅ Альбом «$albumTitle»: $counts"
        }
    }
    val details = failedTitles.take(2).joinToString("; ")
    return "Альбом «$albumTitle»: $counts; ошибок: ${failedTitles.size}. $details" +
        if (failedTitles.size > 2) "…" else ""
}

class DownloadManager(
    private val scope: CoroutineScope,
    private val repository: MusicRepository,
    val localTrackResolver: LocalTrackResolver,
    private val getSelectedQuality: () -> String,
    private val getPlayingTrackId: () -> String?,
    private val getPlayingTrackTitle: () -> String,
    private val getPlayingArtistName: () -> String,
    private val getPlayingFilePath: () -> String?,
    private val onUpdatePlayingFilePath: (String) -> Unit = {},
    private val onStopPlayback: () -> Unit = {},
    private val onTrackDeleted: ((trackId: String, wasPlaying: Boolean, removePlaylistEntries: Boolean) -> Unit)? = null,
    private val onAllTracksCleared: (() -> Unit)? = null,
    private val onError: (String) -> Unit = {},
    private val onStatusMessage: (String) -> Unit = {},
    private val findTrackInfo: ((String) -> FullTrackInfo?)? = null,
    private val getPlayingTrackCoverUrl: (() -> String?)? = null,
    private val onStorageStatusMessage: (String) -> Unit = onStatusMessage
) {
    /**
     * Вторичный конструктор для 100% обратной совместимости.
     */
    constructor(
        scope: CoroutineScope,
        repository: MusicRepository,
        getMusicStoragePath: () -> String,
        getSelectedQuality: () -> String,
        getPlayingTrackId: () -> String?,
        getPlayingTrackTitle: () -> String,
        getPlayingArtistName: () -> String,
        getPlayingFilePath: () -> String?,
        onUpdatePlayingFilePath: (String) -> Unit = {},
        onStopPlayback: () -> Unit = {},
        onTrackDeleted: ((trackId: String, wasPlaying: Boolean, removePlaylistEntries: Boolean) -> Unit)? = null,
        onAllTracksCleared: (() -> Unit)? = null,
        onError: (String) -> Unit = {},
        onStatusMessage: (String) -> Unit = {},
        findTrackInfo: ((String) -> FullTrackInfo?)? = null,
        getPlayingTrackCoverUrl: (() -> String?)? = null
    ) : this(
        scope = scope,
        repository = repository,
        localTrackResolver = LocalTrackResolver(getMusicStoragePath),
        getSelectedQuality = getSelectedQuality,
        getPlayingTrackId = getPlayingTrackId,
        getPlayingTrackTitle = getPlayingTrackTitle,
        getPlayingArtistName = getPlayingArtistName,
        getPlayingFilePath = getPlayingFilePath,
        onUpdatePlayingFilePath = onUpdatePlayingFilePath,
        onStopPlayback = onStopPlayback,
        onTrackDeleted = onTrackDeleted,
        onAllTracksCleared = onAllTracksCleared,
        onError = onError,
        onStatusMessage = onStatusMessage,
        findTrackInfo = findTrackInfo,
        getPlayingTrackCoverUrl = getPlayingTrackCoverUrl
    )

    private val getMusicStoragePath: () -> String get() = localTrackResolver.getMusicStoragePath
    var downloadingTrackId by mutableStateOf<String?>(null)
        private set

    private companion object {
        const val MAX_ALBUM_TRACK_ATTEMPTS = 2
    }

    var lastTrackDownloadFailure by mutableStateOf<TrackDownloadFailure?>(null)
        private set

    var isTrackDownloading by mutableStateOf(false)
        private set

    var downloadVersion by mutableStateOf(0)
        private set

    var isRecordToDiskActive by mutableStateOf(loadAppConfig(io.github.audiz.AppConfigKeys.RECORD_TO_DISK)?.toBooleanStrictOrNull() ?: false)
        private set

    fun incrementDownloadVersion() {
        localTrackResolver.invalidateCache()
        downloadVersion++
    }

    fun toggleRecordToDisk(active: Boolean = !isRecordToDiskActive) {
        isRecordToDiskActive = active
        saveAppConfig(io.github.audiz.AppConfigKeys.RECORD_TO_DISK, active.toString())
        AppLogger.d("DownloadManager", "Record to disk установлен в: $active")

        // Если включили сохранение во время воспроизведения несохраненного трека — сохраняем его на диск
        val playingId = getPlayingTrackId()
        if (active && getPlayingFilePath() == null && playingId != null) {
            downloadTrack(playingId, getPlayingTrackTitle(), getPlayingArtistName())
        }
    }

    val isCurrentTrackSavingToDisk: Boolean
        get() = isTrackDownloading && downloadingTrackId == getPlayingTrackId()

    /**
     * 🔥 Скачивание трека по клику (с автоматическим встраиванием обложки и метаданных)
     */
    fun downloadTrack(
        trackId: String,
        trackTitle: String,
        artistName: String,
        albumTitle: String? = null,
        year: String? = null,
        coverUri: String? = null
    ) {
        if (isTrackDownloading) return
        if (isLocalTrackId(trackId)) {
            onError("✅ Файл уже находится на диске: $trackTitle")
            return
        }

        scope.launch {
            isTrackDownloading = true
            downloadingTrackId = trackId
            onStatusMessage("Скачивание: $trackTitle")
            try {
                val quality = getSelectedQuality()
                val audioData = repository.downloadTrackAudio(trackId, quality = quality)

                val rawExtension = audioData.type.substringBefore("-")
                val extension = if (rawExtension.equals("aac", ignoreCase = true)) "m4a" else rawExtension
                val cleanArtist = artistName.trim()
                val cleanTitle = trackTitle.trim()
                val fullFileName = sanitizeKeepSpaces(if (cleanArtist.isNotEmpty()) {
                    "$cleanArtist — $cleanTitle.$extension"
                } else {
                    "$cleanTitle.$extension"
                })

                val qualityFolder = if (quality == "2") "HQ" else "LQ"
                val storagePath = getMusicStoragePath()
                val basePath = "$storagePath/$qualityFolder"

                if (trackFileExists(basePath, cleanArtist, fullFileName)) {
                    val existingPath = getDownloadedTrackPath(cleanArtist, cleanTitle)
                    val inspection = existingPath?.let(::inspectLocalAudioFile)
                    if (inspection?.isValid == true) {
                        AppLogger.d("DownloadManager", "⏭️ Проверенный трек уже существует: $fullFileName")
                        onError("✅ Уже скачан и проверен: $fullFileName")
                        onStatusMessage("Уже скачан и проверен: $fullFileName")
                        return@launch
                    }
                    throw IllegalStateException(
                        "Существующий файл не прошёл проверку: ${inspection?.error ?: "не найден"}. Удалите его вручную перед повторной загрузкой.",
                    )
                }

                val taggedBytes = prepareAndTagAudio(
                    trackId = trackId,
                    cleanTitle = cleanTitle,
                    cleanArtist = cleanArtist,
                    extension = extension,
                    rawAudioBytes = audioData.result,
                    albumTitle = albumTitle,
                    year = year,
                    coverUri = coverUri
                )

                AppLogger.d("DownloadManager", "Saving to: $basePath / $cleanArtist / $fullFileName (size: ${taggedBytes.size} bytes)")
                val inspection = saveVerifiedTrackFile(basePath, cleanArtist, fullFileName, taggedBytes)
                check(inspection.isValid) {
                    "Загруженный файл не прошёл проверку: ${inspection.error ?: "неизвестная ошибка"}. Файл не удалён автоматически."
                }
                incrementDownloadVersion()
                onStatusMessage("Скачан и проверен: $fullFileName")

                if (getPlayingTrackId() == trackId) {
                    onUpdatePlayingFilePath(inspection.path)
                }
            } catch (e: OutOfMemoryError) {
                AppLogger.e("DownloadManager", "OOM при скачивании $trackId ($trackTitle)", e)
                val userMsg = "Недостаточно памяти для скачивания и добавления тегов. Трек не сохранён."
                onError(userMsg)
                onStatusMessage(userMsg)
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                val msg = e.message ?: e.toString()
                // Сохраняем исходную причину CDN/источника: слово host в тексте
                // не доказывает отсутствие интернета и не должно скрывать ошибку.
                val userMsg = "Ошибка скачивания трека: $msg"
                onError(userMsg)
                onStatusMessage(userMsg)
            } finally {
                isTrackDownloading = false
                downloadingTrackId = null
            }
        }
    }

    var albumDownloadCurrent by mutableStateOf(0)
        private set
    var albumDownloadTotal by mutableStateOf(0)
        private set

    /** Пакетное скачивание уже открытого Deezer-альбома в правах текущей сессии. */
    fun downloadAlbum(
        tracks: List<FullTrackInfo>,
        albumTitle: String,
        year: String? = null,
        coverUri: String? = null,
    ) {
        if (isTrackDownloading || tracks.isEmpty()) return
        scope.launch {
            isTrackDownloading = true
            DownloadMemoryGuard.setAlbumActive(true)
            albumDownloadCurrent = 0
            albumDownloadTotal = tracks.size
            var newlyDownloaded = 0
            var alreadyPresent = 0
            val failedTitles = mutableListOf<String>()
            val sharedCoverUri = coverUri?.takeIf { it.isNotBlank() }
            var sharedCoverBytes: ByteArray? = null
            var sharedCoverLoaded = false
            try {
                for ((index, track) in tracks.withIndex()) {
                    val artist = track.artists.joinToString(", ") { it.name }
                    downloadingTrackId = track.id
                    val existingBefore = getDownloadedTrackPath(artist, track.title)
                    var path: String? = null
                    var failure: TrackDownloadFailure? = null
                    for (attempt in 1..MAX_ALBUM_TRACK_ATTEMPTS) {
                        onStatusMessage(
                            if (existingBefore != null) {
                                "Deezer: ${index + 1}/${tracks.size} — ${track.title}: проверка существующего файла"
                            } else {
                                "Deezer: ${index + 1}/${tracks.size} — ${track.title}" +
                                    if (attempt > 1) " (временный сбой, повтор $attempt/$MAX_ALBUM_TRACK_ATTEMPTS)" else ""
                            },
                        )
                        if (existingBefore == null && sharedCoverUri != null && !sharedCoverLoaded) {
                            sharedCoverLoaded = true
                            sharedCoverBytes = try {
                                CoverImageLoader.formatCoverUrl(sharedCoverUri, 600)?.let { repository.fetchImageBytes(it) }
                            } catch (e: CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                AppLogger.e("DownloadManager", "Не удалось загрузить обложку альбома: ${e.message}", e)
                                null
                            }
                        }
                        path = ensureTrackFile(
                            trackId = track.id,
                            trackTitle = track.title,
                            artistName = artist,
                            albumTitle = albumTitle,
                            year = year,
                            coverUri = sharedCoverUri ?: track.coverUri,
                            coverBytesOverride = sharedCoverBytes,
                            skipCoverFetch = sharedCoverUri != null,
                            notifyDownloadChanged = false,
                            expectedDurationMs = track.durationMs,
                        )
                        if (path != null) {
                            failure = null
                            break
                        }
                        failure = lastTrackDownloadFailure
                            ?: TrackDownloadFailure("Неизвестная ошибка загрузки", retryable = false)
                        AppLogger.e(
                            "DownloadManager",
                            "Альбом «$albumTitle»: ${track.id} (${track.title}), попытка $attempt: ${failure.message}",
                        )
                        if (!failure.retryable || attempt == MAX_ALBUM_TRACK_ATTEMPTS) break
                        onStatusMessage("Deezer: ${track.title}: ${failure.message}. Один повтор…")
                        delay(750L)
                    }
                    when {
                        path == null -> failedTitles += "${track.title}: ${failure?.message ?: "ошибка"}"
                        existingBefore != null && path == existingBefore -> alreadyPresent++
                        else -> newlyDownloaded++
                    }
                    albumDownloadCurrent = index + 1
                }
                incrementDownloadVersion()
                onStatusMessage(
                    buildAlbumDownloadSummary(albumTitle, newlyDownloaded, alreadyPresent, failedTitles),
                )
            } catch (e: CancellationException) {
                throw e
            } catch (e: OutOfMemoryError) {
                AppLogger.e("DownloadManager", "OOM при скачивании альбома «$albumTitle»", e)
                onError("Недостаточно памяти при скачивании альбома. Текущий трек не сохранён.")
            } catch (e: Exception) {
                onError("Ошибка скачивания альбома: ${e.message ?: e.toString()}")
            } finally {
                DownloadMemoryGuard.setAlbumActive(false)
                isTrackDownloading = false
                downloadingTrackId = null
                // Итоговый прогресс остаётся на экране до следующей операции.
            }
        }
    }

    fun deleteTrack(
        trackId: String,
        trackTitle: String,
        artistName: String,
        exactFilePath: String? = null,
        removePlaylistEntries: Boolean = true
    ) {
        scope.launch {
            try {
                val cleanArtist = artistName.trim()
                val cleanTitle = trackTitle.trim()

                val resolvedPath = withContext(DispatcherIO) {
                    when {
                        exactFilePath != null -> exactFilePath
                        trackId.startsWith("local:") -> trackId.removePrefix("local:")
                        isLocalTrackId(trackId) -> trackId
                        localFileExists(trackId) -> trackId
                        else -> {
                            localTrackResolver.findLocalTrackFile(
                                trackId = trackId,
                                artist = cleanArtist,
                                title = cleanTitle,
                                selectedQuality = getSelectedQuality()
                            )
                        }
                    }
                }

                val playingFilePath = getPlayingFilePath()?.removePrefix("local:")
                val localPath = resolvedPath ?: if (
                    (getPlayingTrackId() == trackId || getPlayingTrackId()?.removePrefix("local:") == trackId.removePrefix("local:")) &&
                    playingFilePath != null && withContext(DispatcherIO) { localFileExists(playingFilePath) }
                ) {
                    playingFilePath
                } else null

                val playingId = getPlayingTrackId()
                val isPlayingCurrent = (playingId != null && (
                    playingId == trackId ||
                    playingId.removePrefix("local:") == trackId.removePrefix("local:") ||
                    (localPath != null && (playingId == localPath || playingId.removePrefix("local:") == localPath))
                )) || (playingFilePath != null && (
                    playingFilePath == trackId ||
                    playingFilePath == trackId.removePrefix("local:") ||
                    (localPath != null && playingFilePath == localPath)
                ))

                // Если трек сейчас играет, останавливаем его воспроизведение перед удалением файла с диска
                if (isPlayingCurrent) {
                    onStopPlayback()
                }
                val storagePath = getMusicStoragePath()

                val success = withContext(DispatcherIO) {
                    deleteTrackFile(
                        basePath = if (exactFilePath == null) storagePath else "",
                        artist = cleanArtist,
                        trackTitle = cleanTitle,
                        localFilePath = localPath
                    )
                }

                if (success) {
                    LocalTrackResolver.invalidateAllCaches()
                    downloadVersion++
                    onTrackDeleted?.invoke(trackId, isPlayingCurrent, removePlaylistEntries)
                    onError("🗑️ Трек удален с диска: $cleanTitle")
                } else {
                    onError("Не удалось найти или удалить файл на диске: $cleanTitle")
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                onError("Ошибка при удалении трека: ${e.message}")
            }
        }
    }

    fun clearPlaylistsCache() {
        scope.launch {
            try {
                val storagePath = getMusicStoragePath()
                val count = withContext(DispatcherIO) {
                    io.github.audiz.clearPlaylistsCache(storagePath)
                }
                onStorageStatusMessage("✅ Кеш плейлистов очищен ($count файлов удалено)")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                onStorageStatusMessage("❌ Ошибка очистки кеша: ${e.message}")
            }
        }
    }

    fun clearAllDownloadedMusic() {
        scope.launch {
            try {
                onStopPlayback()
                val storagePath = getMusicStoragePath()
                val count = withContext(DispatcherIO) {
                    io.github.audiz.clearAllDownloadedMusic(storagePath)
                }
                localTrackResolver.invalidateCache()
                downloadVersion++
                onAllTracksCleared?.invoke()
                onStorageStatusMessage("✅ Удалено скачанных треков: $count шт.")
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                onStorageStatusMessage("❌ Ошибка удаления музыки: ${e.message}")
            }
        }
    }

    fun sanitizeKeepSpaces(input: String): String = LocalTrackResolver.sanitizeKeepSpaces(input)

    /**
     * Проверка, скачан ли трек на диск (в HQ или LQ или в корневую папку)
     */
    fun isTrackDownloaded(artistName: String, trackTitle: String): Boolean {
        @Suppress("UNUSED_VARIABLE")
        val version = downloadVersion
        return localTrackResolver.isTrackDownloaded(artistName, trackTitle)
    }

    fun getDownloadedTrackPath(artistName: String, trackTitle: String): String? {
        return localTrackResolver.getDownloadedTrackPath(artistName, trackTitle)
    }

    /**
     * Гарантирует наличие файла трека на диске (находит существующий или скачивает его с встраиванием тегов)
     */
    suspend fun ensureTrackFile(
        trackId: String,
        trackTitle: String,
        artistName: String,
        albumTitle: String? = null,
        year: String? = null,
        coverUri: String? = null,
        coverBytesOverride: ByteArray? = null,
        skipCoverFetch: Boolean = false,
        notifyDownloadChanged: Boolean = true,
        expectedDurationMs: Long = 0L,
    ): String? = ensureTrackFileWithInfo(
        trackId = trackId,
        trackTitle = trackTitle,
        artistName = artistName,
        batchInfo = null,
        albumTitle = albumTitle,
        year = year,
        coverUri = coverUri,
        coverBytesOverride = coverBytesOverride,
        skipCoverFetch = skipCoverFetch,
        notifyDownloadChanged = notifyDownloadChanged,
        expectedDurationMs = expectedDurationMs,
    )

    suspend fun ensureTrackFileWithInfo(
        trackId: String,
        trackTitle: String,
        artistName: String,
        batchInfo: BatchTrackDownloadInfo? = null,
        albumTitle: String? = null,
        year: String? = null,
        coverUri: String? = null,
        coverBytesOverride: ByteArray? = null,
        skipCoverFetch: Boolean = false,
        notifyDownloadChanged: Boolean = true,
        expectedDurationMs: Long = 0L,
    ): String? {
        lastTrackDownloadFailure = null
        if (trackId.startsWith("local:")) {
            val localPath = trackId.removePrefix("local:")
            if (localFileExists(localPath)) {
                val inspection = inspectLocalAudioFile(localPath)
                val durationError = audioDurationMismatchError(expectedDurationMs, inspection.durationMs)
                if (inspection.isValid && durationError == null) return localPath
                lastTrackDownloadFailure = TrackDownloadFailure(
                    "Существующий файл не прошёл проверку: ${inspection.error ?: durationError}. Файл не удалён.",
                    retryable = false,
                )
                return null
            }
        }

        val existing = getDownloadedTrackPath(artistName, trackTitle)
        if (existing != null) {
            val inspection = inspectLocalAudioFile(existing)
            val durationError = audioDurationMismatchError(expectedDurationMs, inspection.durationMs)
            if (inspection.isValid && durationError == null) return existing
            lastTrackDownloadFailure = TrackDownloadFailure(
                "Существующий файл не прошёл проверку: ${inspection.error ?: durationError}. " +
                    "Файл не удалён; удалите его вручную перед повторной загрузкой.",
                retryable = false,
            )
            return null
        }

        return try {
            val quality = getSelectedQuality()
            // Пакетная ссылка Яндекса ускоряет обычную загрузку, но не должна
            // перекрывать явно выбранный пользователем источник. Для ручного
            // выбора идём через тот же repository.downloadTrackAudio, что и
            // одиночное скачивание; остальной файловый пайплайн не меняется.
            val useSelectedSource = io.github.audiz.fckcensor.YtmFallback
                .hasManualUncensorOverride(trackId)
            val audioData = if (batchInfo != null && !useSelectedSource) {
                repository.downloadTrackAudioFromInfo(batchInfo)
            } else {
                repository.downloadTrackAudio(trackId, quality = quality)
            }

            val rawExtension = audioData.type.substringBefore("-")
            val extension = if (rawExtension.equals("aac", ignoreCase = true)) "m4a" else rawExtension
            val cleanArtist = artistName.trim()
            val cleanTitle = trackTitle.trim()
            val fullFileName = sanitizeKeepSpaces(if (cleanArtist.isNotEmpty()) {
                "$cleanArtist — $cleanTitle.$extension"
            } else {
                "$cleanTitle.$extension"
            })

            val qualityFolder = if (quality == "2") "HQ" else "LQ"
            val storagePath = getMusicStoragePath()
            val basePath = "$storagePath/$qualityFolder"

            val taggedBytes = prepareAndTagAudio(
                trackId = trackId,
                cleanTitle = cleanTitle,
                cleanArtist = cleanArtist,
                extension = extension,
                rawAudioBytes = audioData.result,
                albumTitle = albumTitle,
                year = year,
                coverUri = coverUri,
                coverBytesOverride = coverBytesOverride,
                skipCoverFetch = skipCoverFetch,
            )

            val inspection = saveVerifiedTrackFile(basePath, cleanArtist, fullFileName, taggedBytes)
            val durationError = audioDurationMismatchError(expectedDurationMs, inspection.durationMs)
            if (!inspection.isValid || durationError != null) {
                lastTrackDownloadFailure = TrackDownloadFailure(
                    "Загруженный файл не прошёл проверку: ${inspection.error ?: durationError}. " +
                        "Он не засчитан как успешная загрузка и не удалён автоматически.",
                    retryable = false,
                )
                return null
            }
            val savedPath = inspection.path
            AppLogger.i(
                "DownloadManager",
                "Проверено: $savedPath; ${inspection.format}, ${inspection.sizeBytes} байт, " +
                    "${inspection.durationMs} мс, оценка ${inspection.estimatedBitrateKbps ?: "?"} кбит/с",
            )
            if (notifyDownloadChanged) incrementDownloadVersion()

            if (getPlayingTrackId() == trackId) {
                onUpdatePlayingFilePath(savedPath)
            }
            savedPath
        } catch (e: OutOfMemoryError) {
            lastTrackDownloadFailure = TrackDownloadFailure(
                "Недостаточно памяти при загрузке или добавлении тегов; трек не сохранён", retryable = false,
            )
            AppLogger.e("DownloadManager", "OOM при подготовке $trackId ($trackTitle)", e)
            null
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            val message = e.message ?: e::class.simpleName ?: "Ошибка загрузки"
            lastTrackDownloadFailure = TrackDownloadFailure(message, isRetryableDownloadFailure(message))
            AppLogger.e("DownloadManager", "Ошибка подготовки $trackId ($trackTitle): $message", e)
            null
        }
    }

    /**
     * ⚡ Запрос ссылок аудиопотоков батчем (порциями до 10 треков)
     */
    suspend fun getBatchTrackDownloadInfo(trackIds: List<String>): Map<String, BatchTrackDownloadInfo> {
        val quality = getSelectedQuality()
        val regularTrackIds = trackIds.filterNot {
            io.github.audiz.fckcensor.YtmFallback.hasManualUncensorOverride(it)
        }
        if (regularTrackIds.isEmpty()) return emptyMap()
        return repository.getBatchTrackDownloadInfo(regularTrackIds, quality = quality)
    }

    fun saveTrackToCustomFolder(
        track: FullTrackInfo,
        targetDirectory: String,
        customFileName: String? = null,
        onComplete: ((String?) -> Unit)? = null
    ) {
        scope.launch {
            try {
                val cleanArtist = track.artists.joinToString(", ") { it.name }.trim()
                val cleanTitle = track.title.trim()
                val defaultBaseTitle = if (cleanArtist.isNotEmpty()) "$cleanArtist — $cleanTitle" else cleanTitle
                val chosenBaseTitle = customFileName?.trim()?.ifBlank { null } ?: defaultBaseTitle

                onStatusMessage("⏳ Сохранение '$chosenBaseTitle' в папку...")

                var localSrcPath: String? = null
                if (track.id.startsWith("local:")) {
                    val p = track.id.removePrefix("local:")
                    if (localFileExists(p)) localSrcPath = p
                }
                if (localSrcPath == null) {
                    val downloaded = getDownloadedTrackPath(cleanArtist, cleanTitle)
                    if (downloaded != null && localFileExists(downloaded)) {
                        localSrcPath = downloaded
                    }
                }
                if (localSrcPath == null) {
                    val currentPlayPath = getPlayingFilePath()?.removePrefix("local:")
                    if (currentPlayPath != null && (getPlayingTrackId() == track.id || getPlayingTrackId() == track.realId) && localFileExists(currentPlayPath)) {
                        localSrcPath = currentPlayPath
                    }
                }

                if (localSrcPath != null) {
                    val ext = localSrcPath.substringAfterLast('.', "mp3")
                    val rawName = if (chosenBaseTitle.endsWith(".$ext", ignoreCase = true)) {
                        chosenBaseTitle
                    } else {
                        "$chosenBaseTitle.$ext"
                    }
                    val fileName = sanitizeKeepSpaces(rawName)
                    val saved = withContext(DispatcherIO) {
                        copyFileToFolder(localSrcPath, targetDirectory, fileName)
                    }
                    if (saved != null) {
                        onStatusMessage("✅ Файл сохранён: $fileName")
                        onComplete?.invoke(saved)
                    } else {
                        onStatusMessage("❌ Ошибка копирования файла")
                        onComplete?.invoke(null)
                    }
                    return@launch
                }

                val quality = getSelectedQuality()
                val audioData = repository.downloadTrackAudio(track.id, quality = quality)
                val rawExtension = audioData.type.substringBefore("-")
                val extension = if (rawExtension.equals("aac", ignoreCase = true)) "m4a" else rawExtension
                val rawName = if (chosenBaseTitle.endsWith(".$extension", ignoreCase = true)) {
                    chosenBaseTitle
                } else {
                    "$chosenBaseTitle.$extension"
                }
                val fileName = sanitizeKeepSpaces(rawName)

                val taggedBytes = prepareAndTagAudio(
                    trackId = track.id,
                    cleanTitle = cleanTitle,
                    cleanArtist = cleanArtist,
                    extension = extension,
                    rawAudioBytes = audioData.result,
                    albumTitle = track.albums.firstOrNull()?.title,
                    year = track.albums.firstOrNull()?.year?.toString(),
                    coverUri = track.coverUri
                )

                val saved = withContext(DispatcherIO) {
                    saveTrackToFolder(targetDirectory, fileName, taggedBytes)
                }

                if (saved != null) {
                    onStatusMessage("✅ Трек скачан и сохранён: $fileName")
                    onComplete?.invoke(saved)
                } else {
                    onStatusMessage("❌ Ошибка сохранения трека на диск")
                    onComplete?.invoke(null)
                }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                onStatusMessage("❌ Ошибка: ${e.message ?: e.toString()}")
                onComplete?.invoke(null)
            }
        }
    }

    fun saveTrackToFilePath(
        track: FullTrackInfo,
        targetFilePath: String,
        onComplete: ((String?) -> Unit)? = null
    ) {
        scope.launch {
            try {
                val cleanArtist = track.artists.joinToString(", ") { it.name }.trim()
                val cleanTitle = track.title.trim()
                val baseTitle = if (cleanArtist.isNotEmpty()) "$cleanArtist — $cleanTitle" else cleanTitle

                onStatusMessage("⏳ Сохранение '$baseTitle'...")

                var localSrcPath: String? = null
                if (track.id.startsWith("local:")) {
                    val p = track.id.removePrefix("local:")
                    if (localFileExists(p)) localSrcPath = p
                }
                if (localSrcPath == null) {
                    val downloaded = getDownloadedTrackPath(cleanArtist, cleanTitle)
                    if (downloaded != null && localFileExists(downloaded)) {
                        localSrcPath = downloaded
                    }
                }
                if (localSrcPath == null) {
                    val currentPlayPath = getPlayingFilePath()?.removePrefix("local:")
                    if (currentPlayPath != null && (getPlayingTrackId() == track.id || getPlayingTrackId() == track.realId) && localFileExists(currentPlayPath)) {
                        localSrcPath = currentPlayPath
                    }
                }

                if (localSrcPath != null) {
                    val ext = localSrcPath.substringAfterLast('.', "mp3")
                    val normalizedPath = if (targetFilePath.substringAfterLast('/', "").contains('.')) {
                        targetFilePath
                    } else {
                        "$targetFilePath.$ext"
                    }
                    val saved = withContext(DispatcherIO) {
                        copyFileToDirectPath(localSrcPath, normalizedPath)
                    }
                    if (saved != null) {
                        val fileName = saved.substringAfterLast('/', saved.substringAfterLast('\\', saved))
                        onStatusMessage("✅ Файл сохранён: $fileName")
                        onComplete?.invoke(saved)
                    } else {
                        onStatusMessage("❌ Ошибка копирования файла")
                        onComplete?.invoke(null)
                    }
                    return@launch
                }

                val quality = getSelectedQuality()
                val audioData = repository.downloadTrackAudio(track.id, quality = quality)
                val rawExtension = audioData.type.substringBefore("-")
                val extension = if (rawExtension.equals("aac", ignoreCase = true)) "m4a" else rawExtension

                val normalizedPath = if (targetFilePath.substringAfterLast('/', "").contains('.')) {
                    targetFilePath
                } else {
                    "$targetFilePath.$extension"
                }

                val taggedBytes = prepareAndTagAudio(
                    trackId = track.id,
                    cleanTitle = cleanTitle,
                    cleanArtist = cleanArtist,
                    extension = extension,
                    rawAudioBytes = audioData.result,
                    albumTitle = track.albums.firstOrNull()?.title,
                    year = track.albums.firstOrNull()?.year?.toString(),
                    coverUri = track.coverUri
                )

                val saved = withContext(DispatcherIO) {
                    saveFileToDirectPath(normalizedPath, taggedBytes)
                }

                if (saved != null) {
                    val fileName = saved.substringAfterLast('/', saved.substringAfterLast('\\', saved))
                    onStatusMessage("✅ Трек скачан и сохранён: $fileName")
                    onComplete?.invoke(saved)
                } else {
                    onStatusMessage("❌ Ошибка сохранения трека на диск")
                    onComplete?.invoke(null)
                }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                onStatusMessage("❌ Ошибка: ${e.message ?: e.toString()}")
                onComplete?.invoke(null)
            }
        }
    }

    private suspend fun prepareAndTagAudio(
        trackId: String,
        cleanTitle: String,
        cleanArtist: String,
        extension: String,
        rawAudioBytes: ByteArray,
        albumTitle: String? = null,
        year: String? = null,
        coverUri: String? = null,
        coverBytesOverride: ByteArray? = null,
        skipCoverFetch: Boolean = false,
    ): ByteArray {
        val info = findTrackInfo?.invoke(trackId)
        var effectiveCoverUri = coverUri ?: info?.coverUri
        var effectiveAlbum = albumTitle ?: info?.albums?.firstOrNull()?.title
        var effectiveYear = year ?: info?.albums?.firstOrNull()?.year?.toString()

        if (effectiveCoverUri == null && getPlayingTrackId() == trackId) {
            effectiveCoverUri = getPlayingTrackCoverUrl?.invoke()
        }

        // У Deezer-треков (dz:) нет карточки в Яндекс API — пропускаем запрос деталей
        if (effectiveCoverUri == null && !isLocalTrackId(trackId) &&
            !io.github.audiz.fckcensor.DeezerClient.isDeezerTrackId(trackId)
        ) {
            try {
                val details = repository.getTracksDetails(listOf(trackId))
                val fetched = details.result.firstOrNull()
                if (fetched != null) {
                    effectiveCoverUri = fetched.coverUri
                    if (effectiveAlbum == null) effectiveAlbum = fetched.albums.firstOrNull()?.title
                    if (effectiveYear == null) effectiveYear = fetched.albums.firstOrNull()?.year?.toString()
                }
            } catch (e: Exception) { if (e is CancellationException) throw e }
        }

        val coverBytes = if (skipCoverFetch) {
            coverBytesOverride
        } else {
            coverBytesOverride ?: effectiveCoverUri?.let { uri ->
                val url = CoverImageLoader.formatCoverUrl(uri, 600)
                if (url != null) repository.fetchImageBytes(url) else null
            }
        }

        return AudioMetadataTagger.embedMetadata(
            audioBytes = rawAudioBytes,
            extension = extension,
            title = cleanTitle,
            artist = cleanArtist,
            album = effectiveAlbum,
            year = effectiveYear,
            coverBytes = coverBytes
        )
    }
}

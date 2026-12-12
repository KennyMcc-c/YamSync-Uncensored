package io.github.audiz.fckcensor

import io.github.audiz.core.CoreLogger
import io.github.audiz.models.TrackStreamMeta

/**
 * Восстановление удалённых из Яндекс Музыки треков (упор на FckCensor,
 * как договорились): трек в «любимом» остался, а Яндекс его уже не отдаёт
 * (404 / нет потока). Без обработки такой трек просто падал с ошибкой.
 *
 * Лестница восстановления, по приоритету:
 *  1. Точная база FckCensor/ym-liberty по ID трека (если запись есть —
 *     это готовый MP3 без цензуры, берётся как есть);
 *  2. Поиск той же записи в YouTube Music («Исполнитель — Название»,
 *     первый точный хит) и прямой поток оттуда.
 *
 * Вызывается ТОЛЬКО когда Яндекс уже ответил ошибкой — работающие треки
 * не трогаются вообще.
 */
object DeletedTrackRestore {

    /**
     * Найти рабочий поток для трека, который Яндекс отдал как удалённый.
     * [fetchContentSize] — сетевой замер размера URL (инжектируется сверху).
     * null — восстановить не удалось.
     */
    suspend fun findRestoreMeta(
        trackId: String,
        title: String?,
        artist: String?,
        fetchContentSize: suspend (String) -> Long?,
    ): TrackStreamMeta? {
        val realId = trackId.removePrefix("local:").substringBefore(':')

        // 1. Точная база ym-liberty (готовый MP3 по ID трека)
        val numeric = realId.toLongOrNull()
        if (numeric != null) {
            YmLibertyStore.lookup(numeric)?.let { url ->
                val size = runCatching { fetchContentSize(url) }.getOrNull() ?: 0L
                CoreLogger.i("DeletedTrackRestore", "Восстановлен из ym-liberty: $title (id=$realId)")
                return TrackStreamMeta(
                    directUrl = url,
                    aesKey = ByteArray(0),
                    codec = "mp3",
                    bitrate = null,
                    totalSizeBytes = size,
                    encrypted = false,
                    sourceId = "ym-liberty:$realId",
                )
            }
        }

        // 2. Тот же трек в YouTube Music: «Исполнитель — Название», первый хит.
        val cleanTitle = title?.takeIf { it.isNotBlank() } ?: return null
        val query = listOfNotNull(artist?.takeIf { it.isNotBlank() }, cleanTitle).joinToString(" — ")
        val hit = runCatching { YtmCatalog.searchTracks(query, limit = 3) }
            .getOrNull()
            ?.firstOrNull { hit ->
                // страховка от чужих каверов: совпадение названия без учёта регистра
                hit.title.trim().equals(cleanTitle.trim(), ignoreCase = true) ||
                    hit.title.trim().startsWith(cleanTitle.trim(), ignoreCase = true)
            }
            ?: return null
        val stream = runCatching { YtmCatalog.getStream(hit.videoId) }.getOrNull() ?: return null
        val size = stream.contentLength ?: runCatching { fetchContentSize(stream.url) }.getOrNull() ?: 0L
        // короткий кодек («mp4»), а не полный MIME — как у остальных источников
        val codec = stream.mimeType.substringAfter('/').substringBefore(';').trim().ifBlank { "mp4" }
        CoreLogger.i("DeletedTrackRestore", "Восстановлен через YouTube Music: $query → ${hit.videoId}")
        return TrackStreamMeta(
            directUrl = stream.url,
            aesKey = ByteArray(0),
            codec = codec,
            bitrate = stream.bitrate.takeIf { it > 0 }?.div(1000),
            totalSizeBytes = size,
            encrypted = false,
            sourceId = hit.videoId,
        )
    }
}

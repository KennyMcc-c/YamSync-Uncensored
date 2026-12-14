package io.github.audiz.fckcensor

import io.github.audiz.core.CoreLogger
import io.github.audiz.models.TrackStreamMeta
import kotlinx.coroutines.CancellationException

/** Восстановление удалённого трека только по точному ID во включённой базе. */
object DeletedTrackRestore {
    suspend fun findRestoreMeta(
        trackId: String,
        title: String? = null,
        artist: String? = null,
        fetchContentSize: suspend (String) -> Long?,
    ): TrackStreamMeta? {
        if (!FckCensorSettings.control.liberty) return null
        val realId = trackId.removePrefix("local:").substringBefore(':').toLongOrNull() ?: return null
        try {
            YmLibertyStore.ensureLoaded(force = false)
        } catch (error: CancellationException) {
            throw error
        } catch (_: Exception) {
            // Дисковый снимок всё ещё может содержать точную запись.
        }
        val url = YmLibertyStore.loadedUrl(realId) ?: return null
        val size = runCatching { fetchContentSize(url) }.getOrNull() ?: 0L
        CoreLogger.i("DeletedTrackRestore", "Восстановлен из ym-liberty: ${title ?: realId} (id=$realId)")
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

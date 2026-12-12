package io.github.audiz.api

import io.github.audiz.models.*
import kotlinx.coroutines.CancellationException

internal fun isCdnHttp403(error: Throwable): Boolean {
    var current: Throwable? = error
    val visited = mutableSetOf<Throwable>()
    while (current != null && visited.add(current)) {
        if (Regex("CDN вернул HTTP 403(?:\\b|:)").containsMatchIn(current.message.orEmpty())) return true
        current = current.cause
    }
    return false
}

/** Один свежий resolve после 403; повторный вызов fetch внутри fresh не зацикливается. */
internal suspend fun <T> retryWithFreshExternalUrlOn403(
    eligible: Boolean,
    fetch: suspend () -> T,
    invalidate: suspend () -> Unit,
    fresh: suspend () -> T?,
): T {
    try {
        return fetch()
    } catch (error: Exception) {
        if (error is CancellationException || !eligible || !isCdnHttp403(error)) throw error
        invalidate()
        return fresh() ?: throw error
    }
}

class MusicRepository(
    val context: ApiSessionContext = ApiSessionContext(),
    val searchClient: SearchClient = SearchClient(context),
    val playlistsClient: PlaylistsClient = PlaylistsClient(context, searchClient),
    val mediaStreamClient: MediaStreamClient = MediaStreamClient(context),
    val ynisonService: YnisonService = YnisonService(context.client),
    val waveClient: WaveClient = WaveClient(context, ynisonService)
) {
    fun getAccessToken(): String = context.accessToken

    fun getSessionToken(): String = context.accessToken

    fun updateAccessToken(newToken: String) {
        context.updateAccessToken(newToken)
    }

    fun updateSessionCookie(newCookie: String) {
        updateAccessToken(newCookie)
    }

    suspend fun getUserId(): String? = context.getUserId()

    suspend fun getAccountUid(): String? = context.getAccountUid()

    suspend fun getAccountPlusInfo(): Boolean = context.getAccountPlusInfo()

    suspend fun getLikedArtists(): List<FullArtistInfo> = playlistsClient.getLikedArtists()

    suspend fun getLikedArtistIds(): Set<Long> = playlistsClient.getLikedArtistIds()

    suspend fun likeTrack(trackIdWithAlbum: String): Boolean =
        playlistsClient.likeTrack(trackIdWithAlbum)

    suspend fun unlikeTrack(trackIdWithAlbum: String): Boolean =
        playlistsClient.unlikeTrack(trackIdWithAlbum)

    suspend fun dislikeTrack(trackIdWithAlbum: String): Boolean =
        playlistsClient.dislikeTrack(trackIdWithAlbum)

    suspend fun undislikeTrack(trackIdWithAlbum: String): Boolean =
        playlistsClient.undislikeTrack(trackIdWithAlbum)

    suspend fun searchInstant(query: String): YandexMusicResponse =
        searchClient.searchInstant(query)

    suspend fun searchSuggestions(query: String): YandexMusicResponse =
        searchClient.searchInstant(query, pageSize = 6, types = "artist,track")

    suspend fun searchFull(query: String, type: String, page: Int = 0, pageSize: Int = 50): List<TypedResult> =
        searchClient.searchFull(query, type, page, pageSize)

    suspend fun getTrackIds(artistId: String): YandexArtistTrackIdsResponse =
        searchClient.getTrackIds(artistId)

    suspend fun getTracksDetails(trackIds: List<String>): YandexTracksDetailsResponse =
        io.github.audiz.fckcensor.FckCensorSpoofer.applyTracks(searchClient.getTracksDetails(trackIds))

    suspend fun getLikesPlaylistUuid(): String =
        playlistsClient.getLikesPlaylistUuid()

    suspend fun getPlaylistWithTracksByUuid(uuid: String): Pair<List<String>, List<FullTrackInfo>> =
        playlistsClient.getPlaylistWithTracksByUuid(uuid)

    suspend fun getPlaylistTrackIdsByUuid(uuid: String): List<String> =
        playlistsClient.getPlaylistTrackIdsByUuid(uuid)

    suspend fun getPlaylistWithTracksByUidKind(uid: Long, kind: Long): Pair<List<String>, List<FullTrackInfo>> =
        playlistsClient.getPlaylistWithTracksByUidKind(uid, kind)

    suspend fun getAlbumWithTracks(albumId: Long): Pair<List<String>, List<FullTrackInfo>> =
        playlistsClient.getAlbumWithTracks(albumId)

    suspend fun getPlaylistTrackIds(uid: Long, kind: Long): List<String> =
        playlistsClient.getPlaylistTrackIds(uid, kind)

    suspend fun getPersonalPlaylists(): List<PersonalPlaylistItemData> =
        playlistsClient.getPersonalPlaylists()

    suspend fun getEditorialShowcase(): EditorialShowcaseData =
        playlistsClient.getEditorialShowcase()

    suspend fun getChart(chartId: String = "russia"): ChartCollection? =
        playlistsClient.getChart(chartId)

    suspend fun getUserPlaylists(): List<PlaylistInfo> =
        playlistsClient.getUserPlaylists()

    suspend fun getPlaylistDetails(uid: Long, kind: Long): YandexPlaylistDetails? =
        playlistsClient.getPlaylistDetails(uid, kind)

    suspend fun addTrackToPlaylist(kind: Long, trackId: String, albumId: Long? = null): Boolean =
        playlistsClient.addTrackToPlaylist(kind, trackId, albumId)

    suspend fun removeTrackFromPlaylist(kind: Long, trackId: String): Boolean =
        playlistsClient.removeTrackFromPlaylist(kind, trackId)

    suspend fun createPlaylist(title: String, visibility: String = "public"): PlaylistInfo? =
        playlistsClient.createPlaylist(title, visibility)

    suspend fun renamePlaylist(kind: Long, newTitle: String, uid: Long? = null): PlaylistInfo? =
        playlistsClient.renamePlaylist(kind, newTitle, uid)

    suspend fun getHistoryTrackIds(): List<String> =
        playlistsClient.getHistoryTrackIds()

    suspend fun downloadTrackAudio(
        trackId: String,
        quality: String = "1",
        customTimestamp: String? = null
    ): DownloadedTrackAudio {
        // FckCensor: Deezer-треки (dz:), треки YouTube Music (ytm:) и треки с
        // выбранным источником качаем только из их источника — валидной
        // ссылки Яндекса у них нет. Дефолт: dz → Deezer, ytm → YouTube Music.
        val strictReplacement = io.github.audiz.fckcensor.DeezerClient.isDeezerTrackId(trackId) ||
            io.github.audiz.fckcensor.YtmCatalog.isYtmTrackId(trackId) ||
            io.github.audiz.fckcensor.YtmFallback.hasManualUncensorOverride(trackId)
        // Заведомо цензурные треки тоже качаем расцензуренными, если замена найдётся;
        // при неудаче (и только для них) откатываемся на оригинал Яндекса.
        val preferReplacement = strictReplacement ||
            runCatching { io.github.audiz.fckcensor.YtmFallback.isKnownCensoredTrack(trackId) }
                .getOrDefault(false)
        if (preferReplacement) {
            val pinnedOverride = io.github.audiz.fckcensor.YtmFallback.getOverride(trackId) != null
            val meta = (if (pinnedOverride) null else io.github.audiz.fckcensor.FckCensorSpoofer
                .replacementStreamMeta(trackId) { url -> mediaStreamClient.fetchContentSize(url) })
                ?: io.github.audiz.fckcensor.YtmFallback
                    .resolve(trackId, allowDeezerPreview = false) { url -> mediaStreamClient.fetchContentSize(url) }
            if (meta != null) {
                return fetchReplacementAudio(trackId, meta)
            }
            if (strictReplacement) {
                val reason = when {
                    io.github.audiz.fckcensor.DeezerClient.isDeezerTrackId(trackId) ->
                        if (io.github.audiz.fckcensor.DeezerGateway.isLoggedIn) {
                            io.github.audiz.fckcensor.DeezerGateway.lastError
                        } else {
                            "полный поток недоступен без входа; 30-секундное preview не сохраняется"
                        }
                    io.github.audiz.fckcensor.YtmCatalog.isYtmTrackId(trackId) ->
                        io.github.audiz.fckcensor.YtmCatalog.lastError
                    else -> null
                }
                throw io.github.audiz.fckcensor.UncensoredSourceUnavailableException(
                    "Источник без цензуры временно недоступен" +
                        if (reason.isNullOrBlank()) "" else ": $reason"
                )
            }
        }
        // Торрент-источник (TorrentRegistry): скачивание идёт через движок,
        // Яндексу незачем отдавать трек.
        if (io.github.audiz.fckcensor.TorrentRegistry.has(trackId)) {
            throw io.github.audiz.fckcensor.UncensoredSourceUnavailableException(
                "Трек скачивается с торрента"
            )
        }
        return try {
            mediaStreamClient.downloadTrackAudio(trackId, quality, customTimestamp)
        } catch (e: io.github.audiz.fckcensor.UncensoredSourceUnavailableException) {
            throw e
        } catch (_: Exception) {
            // Трек удалён из Яндекса — пробуем восстановить (FckCensor → YTM).
            val ta = io.github.audiz.fckcensor.YtmFallback.titleAndArtistsOf(trackId)
            val meta = io.github.audiz.fckcensor.DeletedTrackRestore
                .findRestoreMeta(trackId, ta?.first, ta?.second) { url -> mediaStreamClient.fetchContentSize(url) }
                ?: throw io.github.audiz.fckcensor.UncensoredSourceUnavailableException(
                    "Трек удалён из Яндекс Музыки и не нашёлся в базах восстановления"
                )
            DownloadedTrackAudio(
                result = fetchDecodedAudio(meta),
                type = meta.codec,
                bitrate = meta.bitrate,
            )
        }
    }

    private suspend fun fetchReplacementAudio(
        trackId: String,
        meta: io.github.audiz.models.TrackStreamMeta,
    ): DownloadedTrackAudio {
        fun downloaded(freshMeta: io.github.audiz.models.TrackStreamMeta, bytes: ByteArray) =
            DownloadedTrackAudio(result = bytes, type = freshMeta.codec, bitrate = freshMeta.bitrate)

        // sourceId есть у YouTube/внешних кандидатов. Точные статические базы и
        // Deezer здесь не перерезолвим: их права и схема ссылок другие.
        val eligible = !meta.encrypted && !meta.dzBlowfish && meta.sourceId != null &&
            meta.sourceId != io.github.audiz.fckcensor.YtmFallback.DZ_FULL_SOURCE_ID &&
            meta.sourceId != io.github.audiz.fckcensor.YtmFallback.DZ_ORIGINAL_OVERRIDE
        return retryWithFreshExternalUrlOn403(
            eligible = eligible,
            fetch = { downloaded(meta, fetchDecodedAudio(meta)) },
            invalidate = { io.github.audiz.fckcensor.YtmFallback.invalidate(trackId) },
            fresh = {
                // Для ручного выбора resolveForcedSelection использует тот же
                // override/videoId; noteSourceFailure и автоподбор не вызываются.
                val freshMeta = io.github.audiz.fckcensor.YtmFallback.resolve(
                    trackId,
                    allowDeezerPreview = false,
                ) { url -> mediaStreamClient.fetchContentSize(url) }
                freshMeta?.let { downloaded(it, fetchDecodedAudio(it)) }
            },
        )
    }

    /** Скачивание внешнего источника с тем же декодированием, что и поток. */
    private suspend fun fetchDecodedAudio(meta: io.github.audiz.models.TrackStreamMeta): ByteArray {
        if (!meta.dzBlowfish && !meta.encrypted) {
            return mediaStreamClient.fetchBytes(meta.directUrl, meta.userAgent)
        }
        check(meta.totalSizeBytes > 0L && meta.totalSizeBytes <= Int.MAX_VALUE) {
            "Некорректный размер зашифрованного аудио: ${meta.totalSizeBytes}"
        }
        val result = ByteArray(meta.totalSizeBytes.toInt())
        val chunkSize = 512 * 1024L
        var position = 0L
        while (position < meta.totalSizeBytes) {
            val end = minOf(position + chunkSize - 1L, meta.totalSizeBytes - 1L)
            val encrypted = mediaStreamClient.fetchEncryptedRange(
                meta.directUrl, position, end, meta.userAgent,
            )
            val decoded = when {
                meta.dzBlowfish -> io.github.audiz.fckcensor.DzCrypto.decryptChunk(
                    encrypted, meta.aesKey, position,
                )
                else -> decryptAesCtrChunk(encrypted, meta.aesKey, position)
            }
            check(decoded.size.toLong() == end - position + 1L) {
                "Обрыв скачивания на диапазоне $position-$end"
            }
            decoded.copyInto(result, position.toInt())
            position = end + 1L
        }
        return result
    }

    suspend fun getBatchTrackDownloadInfo(
        trackIds: List<String>,
        quality: String = "1",
        customTimestamp: String? = null
    ): Map<String, BatchTrackDownloadInfo> =
        mediaStreamClient.getBatchTrackDownloadInfo(trackIds, quality, customTimestamp)

    suspend fun downloadTrackAudioFromInfo(info: BatchTrackDownloadInfo): DownloadedTrackAudio =
        mediaStreamClient.downloadTrackAudioFromInfo(info)

    /**
     * Колбэк: отдали мету ЗАМЕНЫ (не Яндекса). Плеер по ней уточняет
     * длительность аудио (у версий «без цензуры» она отличается от релизной).
     */
    @kotlin.concurrent.Volatile
    var onReplacementStreamMeta: ((trackId: String, meta: TrackStreamMeta) -> Unit)? = null

    suspend fun getTrackStreamMeta(
        trackId: String,
        quality: String = "1",
        customTimestamp: String? = null
    ): TrackStreamMeta {
        // Ручной выбор пользователя важнее автоматической библиотеки подмен.
        // В обычном авто-режиме приоритет точных библиотек сохраняется.
        if (io.github.audiz.fckcensor.YtmFallback.getOverride(trackId) == null) {
            io.github.audiz.fckcensor.FckCensorSpoofer
                .replacementStreamMeta(trackId) { url -> mediaStreamClient.fetchContentSize(url) }
                ?.let {
                    runCatching { onReplacementStreamMeta?.invoke(trackId, it) }
                    return it
                }
        }
        // FckCensor: фолбэк на YouTube Music для цензурных треков вне списка
        io.github.audiz.fckcensor.YtmFallback
            .resolve(trackId) { url -> mediaStreamClient.fetchContentSize(url) }
            ?.let {
                runCatching { onReplacementStreamMeta?.invoke(trackId, it) }
                return it
            }
        // FckCensor: при ручном выборе источника НЕ откатываемся на зацензуренный
        // оригинал — бросаем ошибку, плеер перезапросит свежую ссылку источника.
        if (io.github.audiz.fckcensor.YtmFallback.hasManualUncensorOverride(trackId)) {
            throw io.github.audiz.fckcensor.UncensoredSourceUnavailableException(
                "Выбранный источник без цензуры временно недоступен"
            )
        }
        // FckCensor: треки из каталогов Deezer (dz:) и YouTube Music (ytm:)
        // в Яндексе отсутствуют — оригинала нет, поэтому при неудаче резолва
        // сразу честная ошибка, а не битый запрос в Яндекс API.
        if (io.github.audiz.fckcensor.DeezerClient.isDeezerTrackId(trackId)) {
            val reason = io.github.audiz.fckcensor.DeezerGateway.lastError
            throw io.github.audiz.fckcensor.UncensoredSourceUnavailableException(
                buildString {
                    append("Трек из каталога Deezer временно недоступен")
                    if (!reason.isNullOrBlank()) append(": ").append(reason)
                    if (!io.github.audiz.fckcensor.DeezerGateway.isLoggedIn) {
                        append(". Войди в Deezer в настройках — без аккаунта играет только 30-секундный фрагмент")
                    }
                }
            )
        }
        if (io.github.audiz.fckcensor.YtmCatalog.isYtmTrackId(trackId)) {
            val reason = io.github.audiz.fckcensor.YtmCatalog.lastError
            throw io.github.audiz.fckcensor.UncensoredSourceUnavailableException(
                "Трек из каталога YouTube Music временно недоступен" +
                    if (!reason.isNullOrBlank()) ": $reason" else ": не удалось получить поток"
            )
        }
        // FckCensor: торрент-источник (TorrentRegistry) — байты идут из
        // торрента через TorrentMediaDataSource, мета из Яндекса не нужна.
        if (io.github.audiz.fckcensor.TorrentRegistry.has(trackId)) {
            throw io.github.audiz.fckcensor.UncensoredSourceUnavailableException(
                "Трек воспроизводится с торрента"
            )
        }
        return try {
            mediaStreamClient.getTrackStreamMeta(trackId, quality, customTimestamp)
        } catch (e: io.github.audiz.fckcensor.UncensoredSourceUnavailableException) {
            throw e
        } catch (_: Exception) {
            // Яндекс отдал ошибку (трек удалён/недоступен) — пробуем
            // восстановить: точная база ym-liberty → YouTube Music.
            val ta = io.github.audiz.fckcensor.YtmFallback.titleAndArtistsOf(trackId)
            io.github.audiz.fckcensor.DeletedTrackRestore
                .findRestoreMeta(trackId, ta?.first, ta?.second) { url -> mediaStreamClient.fetchContentSize(url) }
                ?.also { runCatching { onReplacementStreamMeta?.invoke(trackId, it) } }
                ?: throw io.github.audiz.fckcensor.UncensoredSourceUnavailableException(
                    "Трек удалён из Яндекс Музыки и не нашёлся в базах восстановления"
                )
        }
    }

    /**
     * Принудительно ПЕРЕзапросить мету потока, сбросив кэши замен.
     * Нужно потоковому плееру, когда URL замены протух посреди трека
     * (ссылки googlevideo живут ~6 ч): свежий резолв = свежая ссылка.
     */
    suspend fun refreshTrackStreamMeta(
        trackId: String,
        quality: String = "1",
    ): TrackStreamMeta {
        io.github.audiz.fckcensor.YtmFallback.invalidate(trackId)
        return getTrackStreamMeta(trackId, quality)
    }

    suspend fun fetchEncryptedRange(
        directUrl: String,
        startByte: Long,
        endByte: Long,
        userAgent: String? = null,
    ): ByteArray = mediaStreamClient.fetchEncryptedRange(directUrl, startByte, endByte, userAgent)

    suspend fun fetchBytes(url: String): ByteArray =
        mediaStreamClient.fetchBytes(url)

    suspend fun fetchImageBytes(url: String): ByteArray? =
        mediaStreamClient.fetchImageBytes(url)

    suspend fun fetchYnisonWaveSessionId(): String? =
        waveClient.fetchYnisonWaveSessionId()

    suspend fun getWavePersonalCatalog(): WavePersonalCatalog =
        waveClient.getWavePersonalCatalog()

    val lastYnisonHost: String? get() = waveClient.lastYnisonHost

    val lastYnisonError: String? get() = waveClient.lastYnisonError

    suspend fun cloneRotorSessionRaw(waveSessionId: String): String =
        waveClient.cloneRotorSessionRaw(waveSessionId)

    fun parseRotorResponse(jsonStr: String): RotorSessionResponse =
        waveClient.parseRotorResponse(jsonStr)

    suspend fun cloneRotorSession(waveSessionId: String): RotorSessionResponse =
        waveClient.cloneRotorSession(waveSessionId)

    suspend fun createRotorSessionRaw(seeds: List<String>): String =
        waveClient.createRotorSessionRaw(seeds)

    suspend fun createRotorSession(seeds: List<String>): RotorSessionResponse =
        waveClient.createRotorSession(seeds)

    suspend fun getRotorNextTracks(
        radioSessionId: String,
        feedbacks: List<RotorFeedbackItem>,
        remainingQueue: List<String> = emptyList()
    ): RotorSessionResponse =
        waveClient.getRotorNextTracks(radioSessionId, feedbacks, remainingQueue)

    suspend fun getRotorNextTracks(
        radioSessionId: String,
        batchId: String,
        currentTrackIdWithAlbum: String,
        playedSeconds: Double,
        remainingQueue: List<String> = emptyList(),
        eventType: String = "skip"
    ): RotorSessionResponse =
        waveClient.getRotorNextTracks(
            radioSessionId = radioSessionId,
            batchId = batchId,
            currentTrackIdWithAlbum = currentTrackIdWithAlbum,
            playedSeconds = playedSeconds,
            remainingQueue = remainingQueue,
            eventType = eventType
        )

    suspend fun getRotorNextTracksRaw(
        radioSessionId: String,
        feedbacks: List<RotorFeedbackItem>,
        remainingQueue: List<String> = emptyList()
    ): String =
        waveClient.getRotorNextTracksRaw(radioSessionId, feedbacks, remainingQueue)

    suspend fun sendRotorFeedbackTrackStarted(
        radioSessionId: String,
        batchId: String,
        trackIdWithAlbum: String,
        timestamp: String = currentIsoUtcTimestamp()
    ): Boolean =
        waveClient.sendRotorFeedbackTrackStarted(radioSessionId, batchId, trackIdWithAlbum, timestamp)

    suspend fun sendPlayReport(
        trackId: String,
        albumId: String,
        radioSessionId: String,
        batchId: String,
        totalPlayedSeconds: Double,
        endPositionSeconds: Double,
        trackLengthSeconds: Double,
        startTimestamp: String,
        endTimestamp: String = currentIsoUtcTimestamp(),
        changeReason: String = "finish",
        playId: String = generatePlayUuid()
    ): Boolean =
        waveClient.sendPlayReport(
            trackId = trackId,
            albumId = albumId,
            radioSessionId = radioSessionId,
            batchId = batchId,
            totalPlayedSeconds = totalPlayedSeconds,
            endPositionSeconds = endPositionSeconds,
            trackLengthSeconds = trackLengthSeconds,
            startTimestamp = startTimestamp,
            endTimestamp = endTimestamp,
            changeReason = changeReason,
            playId = playId
        )
}

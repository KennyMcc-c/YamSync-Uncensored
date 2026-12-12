package io.github.audiz.ui

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Download
import androidx.compose.material.icons.filled.DownloadForOffline
import androidx.compose.material.icons.filled.Person
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.UnfoldMore
import androidx.compose.material.icons.filled.Waves
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.painter.BitmapPainter
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import io.github.audiz.DeezerLikesStore
import io.github.audiz.core.PortableConcurrentMap
import io.github.audiz.models.ArtistAlbumBrief
import io.github.audiz.models.ChartPositionInfo
import io.github.audiz.models.FullArtistInfo
import io.github.audiz.models.FullTrackInfo
import io.github.audiz.player.PlaybackQueueManager
import io.github.audiz.tracklist.TrackListScrollRequest

@Composable
private fun LazyListState.OnBottomReached(buffer: Int = 2, onLoadMore: () -> Unit) {
    val shouldLoadMore = remember {
        derivedStateOf {
            val layoutInfo = layoutInfo
            val totalItemsNumber = layoutInfo.totalItemsCount
            val lastVisibleItemIndex = (layoutInfo.visibleItemsInfo.lastOrNull()?.index ?: 0) + 1
            totalItemsNumber > 1 && lastVisibleItemIndex >= (totalItemsNumber - buffer)
        }
    }
    LaunchedEffect(shouldLoadMore.value) {
        if (shouldLoadMore.value) onLoadMore()
    }
}

/**
 * Сохранённые позиции скролла списков (идентичность экрана → индекс/смещение).
 * Возврат «назад» из альбома снова показывает тот же экран с тем же списком —
 * без этого скролл сбрасывался наверх, хотя данные восстанавливались.
 */
private val savedListScrollPositions = PortableConcurrentMap<String, Pair<Int, Int>>()

internal fun artistAlbumListKey(album: ArtistAlbumBrief): String =
    if (album.id != 0L) {
        "catalog:${album.id}"
    } else {
        // У локальных альбомов нет каталожного id: 0 повторяется у каждого.
        // artist + title уникальны после группировки в buildDownloadedAlbums.
        "local:${album.artistName.orEmpty().lowercase()}\u0000${album.title.lowercase()}"
    }

private fun playlistTrackCountLabel(count: Int): String {
    val noun = when {
        count % 100 in 11..14 -> "треков"
        count % 10 == 1 -> "трек"
        count % 10 in 2..4 -> "трека"
        else -> "треков"
    }
    return "$count $noun"
}

@Composable
fun ArtistTracksList(
    tracks: List<FullTrackInfo>,
    canLoadMore: Boolean,
    onLoadMore: () -> Unit,
    onBackClick: () -> Unit,
    onPlayTrack: (trackId: String, trackTitle: String, artistName: String) -> Unit,
    playingTrackId: String? = null,
    isPlaying: Boolean = false,
    isPaused: Boolean = false,
    onTogglePlayPause: () -> Unit = {},
    totalTracksCount: Int = tracks.size,
    isLoading: Boolean = false,
    isLoadingAllPages: Boolean = false,
    onLoadAllClick: () -> Unit = {},
    title: String = "Загружено треков",
    onRefresh: (() -> Unit)? = null,
    onAddToPlaylist: ((FullTrackInfo) -> Unit)? = null,
    onArtistClick: ((artistId: String, artistName: String) -> Unit)? = null,
    onStartArtistWave: ((artistId: String, artistName: String) -> Unit)? = null,
    scrollToTrackRequest: TrackListScrollRequest? = null,
    onScrollToTrackHandled: (TrackListScrollRequest) -> Unit = {},
    highlightedTrackId: String? = null,
    isPlaybackQueue: Boolean = true,
    chartPositions: Map<String, ChartPositionInfo> = emptyMap(),
    modifier: Modifier = Modifier,
    // Идентичность экрана для сохранения позиции скролла при навигации
    // «список → альбом → назад». Пустая строка — функция выключена.
    listIdentity: String = "",
    onQueuePlaylistTrack: ((FullTrackInfo) -> Unit)? = null,
    onManagePlaylistTrackRemoval: ((FullTrackInfo) -> Unit)? = null,
    // Пункт «Скачать» в меню трека (включая треки Deezer)
    onDownloadTrack: ((FullTrackInfo) -> Unit)? = null,
    contentPadding: PaddingValues = PaddingValues(bottom = 16.dp),
    // FckCensor: альбомы исполнителя + выбор источника для всего исполнителя
    artistAlbums: List<ArtistAlbumBrief> = emptyList(),
    artistAlbumsLoading: Boolean = false,
    onArtistAlbumClick: ((albumId: Long, albumTitle: String) -> Unit)? = null,
    // FckCensor: лайк открытого альбома (сердечко в шапке экрана альбома)
    albumLike: ArtistAlbumBrief? = null,
    isAlbumLiked: (Long) -> Boolean = { false },
    onToggleAlbumLike: (() -> Unit)? = null,
    onDownloadAlbum: (() -> Unit)? = null,
    albumDownloadInProgress: Boolean = false,
    // Клик по названию альбома под треком → открыть альбом
    onAlbumClick: ((albumId: Long, albumTitle: String) -> Unit)? = null,
    // Вкладки экрана «Мне нравится»: Треки / Исполнители / Альбомы (синхронизация с Яндексом)
    likesTabsEnabled: Boolean = false,
    likesTab: Int = 0,
    onLikesTabChange: (Int) -> Unit = {},
    favoriteArtists: List<FullArtistInfo> = emptyList(),
    favoriteAlbums: List<ArtistAlbumBrief> = emptyList(),
    favoritesLoading: Boolean = false,
    onOpenFavoriteArtist: ((FullArtistInfo) -> Unit)? = null,
    onOpenFavoriteAlbum: ((ArtistAlbumBrief) -> Unit)? = null,
    onUnlikeArtist: ((FullArtistInfo) -> Unit)? = null,
    onUnlikeAlbum: ((ArtistAlbumBrief) -> Unit)? = null,
    // FckCensor: расцензуренные (explicit) альбомы по френдли-тегу
    explicitAlbums: List<ArtistAlbumBrief> = emptyList(),
    explicitAlbumsLoading: Boolean = false,
    onOpenExplicitAlbum: ((ArtistAlbumBrief) -> Unit)? = null,
    // FckCensor: сердечко лайка открытого исполнителя Deezer (в шапке)
    dzArtistLike: DeezerLikesStore.DzArtist? = null,
    isDzArtistLiked: (Long) -> Boolean = { false },
    onToggleDzArtistLike: (() -> Unit)? = null,
    ytmArtistLike: io.github.audiz.YtmLikesStore.YtArtist? = null,
    isYtmArtistLiked: (String) -> Boolean = { false },
    onToggleYtmArtistLike: (() -> Unit)? = null,
    // FckCensor: торрент — пункты меню трека и вкладка «Торрент» в лайках
    // FckCensor: запрос для кнопки «С торрента» (исполнитель или альбом на экране)
    torrentQuery: String = "",
    torrentMenuItems: (@Composable (track: FullTrackInfo, dismiss: () -> Unit) -> Unit)? = null,
    onPlayTorrentTrack: ((io.github.audiz.TorrentLikesStore.TrTrack) -> Unit)? = null,
    onOpenTorrentSearch: ((String) -> Unit)? = null,
    onUnlikeTorrentTrack: ((io.github.audiz.TorrentLikesStore.TrTrack) -> Unit)? = null,
    onUnlikeTorrentArtist: ((io.github.audiz.TorrentLikesStore.TrArtist) -> Unit)? = null,
    onUnlikeTorrentAlbum: ((io.github.audiz.TorrentLikesStore.TrAlbum) -> Unit)? = null,
) {
    val listState = rememberLazyListState()
    val visibleTrackIndices by listState.rememberVisiblePlaylistTrackIndices()
    listState.OnBottomReached { if (canLoadMore) onLoadMore() }

    // v1.9.1: при уходе в альбом позиция списка запоминается, при возврате
    // «назад» — восстанавливается. currentKey через rememberUpdatedState,
    // чтобы гонки переключения экрана писали в слот НОВОГО экрана, а не
    // затирали позицию родительского списка уехавшим в ноль индексом.
    if (listIdentity.isNotBlank()) {
        val currentKey by rememberUpdatedState(listIdentity)
        LaunchedEffect(listIdentity) {
            savedListScrollPositions[listIdentity]?.let { (idx, off) ->
                if (idx in tracks.indices || (tracks.isEmpty() && idx == 0)) {
                    listState.scrollToItem(idx, off)
                }
            }
            if (savedListScrollPositions.size > 60) savedListScrollPositions.clear()
            snapshotFlow { currentKey to (listState.firstVisibleItemIndex to listState.firstVisibleItemScrollOffset) }
                .collect { (key, pos) -> savedListScrollPositions[key] = pos }
        }
    }

    val scrollTargetIndex = scrollToTrackRequest?.let { request ->
        tracks.indexOfFirst { PlaybackQueueManager.isSameTrack(it, request.trackId) }
    } ?: -1
    LaunchedEffect(scrollToTrackRequest, scrollTargetIndex, tracks.size, isLoading, canLoadMore) {
        val request = scrollToTrackRequest ?: return@LaunchedEffect
        when {
            scrollTargetIndex >= 0 -> {
                listState.scrollToItem(scrollTargetIndex)
                onScrollToTrackHandled(request)
            }
            isLoading -> Unit
            canLoadMore -> onLoadMore()
            else -> onScrollToTrackHandled(request)
        }
    }

    val commonArtist = remember(tracks, title) {
        if (tracks.isNotEmpty() && !title.startsWith("Треки:")) {
            val firstArtist = tracks.firstOrNull()?.artists?.firstOrNull()
            if (firstArtist != null && tracks.all { t -> t.artists.any { it.name.equals(firstArtist.name, ignoreCase = true) } }) {
                firstArtist
            } else null
        } else null
    }
    val waveArtist = remember(tracks, title, commonArtist) {
        commonArtist ?: if (title.startsWith("Треки:")) {
            tracks.firstOrNull()?.artists?.firstOrNull { it.id > 0L && it.name.isNotBlank() }
        } else null
    }

    Column(modifier = modifier) {
        Row(
            modifier = Modifier.fillMaxWidth().padding(
                horizontal = 8.dp,
                vertical = 4.dp,
            ),
            verticalAlignment = Alignment.CenterVertically
        ) {
            TopBarIconButton(
                icon = Icons.AutoMirrored.Filled.ArrowBack,
                contentDescription = "Назад",
                size = 40.dp,
                outlined = true,
                onClick = onBackClick,
            )
            Spacer(modifier = Modifier.width(8.dp))
            val total = if (totalTracksCount > tracks.size) totalTracksCount else tracks.size
            Row(
                modifier = Modifier.weight(1f),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(6.dp),
            ) {
                Text(
                    text = title,
                    modifier = Modifier.weight(1f, fill = false),
                    style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = "· " + when {
                        isLoading && tracks.isEmpty() -> "Загрузка…"
                        isLoading -> "Обновление…"
                        tracks.isEmpty() -> "Нет треков"
                        total > tracks.size -> "${tracks.size} из $total"
                        else -> playlistTrackCountLabel(total)
                    },
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }

            if (commonArtist != null && onArtistClick != null) {
                Spacer(modifier = Modifier.width(8.dp))
                TopBarIconButton(
                    icon = Icons.Filled.Person,
                    contentDescription = "Все треки: ${commonArtist.name}",
                    outlined = true,
                    onClick = { onArtistClick(commonArtist.id.toString(), commonArtist.name) }
                )
            }

            if (waveArtist != null && waveArtist.id > 0L && onStartArtistWave != null) {
                Spacer(modifier = Modifier.width(8.dp))
                TopBarIconButton(
                    icon = Icons.Filled.Waves,
                    contentDescription = "Волна по артисту: ${waveArtist.name}",
                    outlined = true,
                    onClick = { onStartArtistWave(waveArtist.id.toString(), waveArtist.name) }
                )
            }

            // FckCensor: сердечко лайка открытого исполнителя Deezer
            if (dzArtistLike != null && onToggleDzArtistLike != null) {
                Spacer(modifier = Modifier.width(8.dp))
                LikeHeart(
                    liked = isDzArtistLiked(dzArtistLike.id),
                    contentDescription = if (isDzArtistLiked(dzArtistLike.id)) "Убрать исполнителя из любимых" else "Любимый исполнитель",
                    onClick = onToggleDzArtistLike,
                )
            }

            // FckCensor: сердечко лайка открытого исполнителя YouTube Music
            if (ytmArtistLike != null && onToggleYtmArtistLike != null) {
                Spacer(modifier = Modifier.width(8.dp))
                LikeHeart(
                    liked = isYtmArtistLiked(ytmArtistLike.browseId),
                    contentDescription = if (isYtmArtistLiked(ytmArtistLike.browseId)) "Убрать исполнителя из любимых" else "Любимый исполнитель",
                    onClick = onToggleYtmArtistLike,
                )
            }

            // FckCensor: сердечко лайка открытого альбома (клик по альбому под треком)
            if (albumLike != null && onToggleAlbumLike != null) {
                Spacer(modifier = Modifier.width(8.dp))
                LikeHeart(
                    liked = isAlbumLiked(albumLike.id),
                    contentDescription = if (isAlbumLiked(albumLike.id)) "Убрать альбом из любимых" else "Любимый альбом",
                    onClick = onToggleAlbumLike,
                )
            }

            if (onDownloadAlbum != null) {
                Spacer(modifier = Modifier.width(8.dp))
                TopBarIconButton(
                    icon = Icons.Filled.Download,
                    contentDescription = "Скачать весь альбом из Deezer",
                    outlined = true,
                    isLoading = albumDownloadInProgress,
                    onClick = onDownloadAlbum,
                )
            }

            // FckCensor: кнопка «С торрента» на экранах исполнителя и альбома —
            // открывает поиск раздач по текущему экрану (не на экране лайков)
            if (onOpenTorrentSearch != null && !likesTabsEnabled) {
                Spacer(modifier = Modifier.width(8.dp))
                TopBarIconButton(
                    icon = Icons.Filled.DownloadForOffline,
                    contentDescription = "С торрента: найти раздачи для этого экрана",
                    outlined = true,
                    onClick = { onOpenTorrentSearch(torrentQuery) },
                )
            }

            if (onRefresh != null) {
                Spacer(modifier = Modifier.width(8.dp))
                TopBarIconButton(
                    icon = Icons.Filled.Refresh,
                    contentDescription = "Обновить список",
                    outlined = true,
                    onClick = onRefresh
                )
            }

            if (canLoadMore && total > tracks.size) {
                Spacer(modifier = Modifier.width(8.dp))
                TopBarIconButton(
                    icon = Icons.Filled.UnfoldMore,
                    contentDescription = "Прогрузить весь список треков",
                    outlined = true,
                    isLoading = isLoadingAllPages,
                    onClick = onLoadAllClick
                )
            }
        }

        Spacer(modifier = Modifier.height(4.dp))

        // Вкладки экрана «Мне нравится»: Треки / Артисты / Альбомы — «шторка» под шапкой
        if (likesTabsEnabled) {
            Surface(
                modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp),
                shape = RoundedCornerShape(14.dp),
                color = MaterialTheme.colorScheme.surfaceContainerHigh,
            ) {
                TabRow(
                    selectedTabIndex = likesTab.coerceIn(0, 4),
                    modifier = Modifier.fillMaxWidth(),
                    containerColor = Color.Transparent,
                    contentColor = MaterialTheme.colorScheme.primary,
                    divider = {},
                ) {
                    val tabLabels = listOf("Треки", "Артисты", "Альбомы", "Explicit", "Торрент")
                    tabLabels.forEachIndexed { index, label ->
                        Tab(
                            selected = likesTab == index,
                            onClick = { onLikesTabChange(index) },
                            text = {
                                Text(
                                    text = label,
                                    // компактный шрифт: подписи вкладок не обрезаются троеточием
                                    style = MaterialTheme.typography.labelLarge.copy(fontSize = 12.sp),
                                    maxLines = 1,
                                    softWrap = false,
                                    overflow = TextOverflow.Clip,
                                )
                            },
                        )
                    }
                }
            }
        }

        // Альбомы исполнителя — только на странице исполнителя,
        // на экране «Мне нравится» (likesTabsEnabled) ряд не показываем
        if (!likesTabsEnabled && (artistAlbums.isNotEmpty() || artistAlbumsLoading)) {
            ArtistAlbumsRow(
                albums = artistAlbums,
                loading = artistAlbumsLoading,
                onAlbumClick = onArtistAlbumClick,
            )
            Spacer(modifier = Modifier.height(4.dp))
        }

        BoxWithConstraints(modifier = Modifier.fillMaxWidth().weight(1f)) {
            // Вкладки «Исполнители»/«Альбомы» экрана «Мне нравится» — данные из Яндекс Музыки
            if (likesTabsEnabled && likesTab == 4) {
                TorrentLikesTab(
                    onPlayTrack = onPlayTorrentTrack,
                    onOpenSearch = onOpenTorrentSearch,
                    onUnlikeTrack = onUnlikeTorrentTrack,
                    onUnlikeArtist = onUnlikeTorrentArtist,
                    onUnlikeAlbum = onUnlikeTorrentAlbum,
                    contentPadding = contentPadding,
                )
                return@BoxWithConstraints
            }
            if (likesTabsEnabled && likesTab != 0) {
                LikesFavoritesTab(
                    tab = likesTab,
                    artists = favoriteArtists,
                    albums = if (likesTab == 3) explicitAlbums else favoriteAlbums,
                    loading = if (likesTab == 3) explicitAlbumsLoading else favoritesLoading,
                    onOpenArtist = onOpenFavoriteArtist,
                    onOpenAlbum = if (likesTab == 3) onOpenExplicitAlbum else onOpenFavoriteAlbum,
                    onUnlikeArtist = onUnlikeArtist,
                    onUnlikeAlbum = if (likesTab == 3) null else onUnlikeAlbum,
                    contentPadding = contentPadding,
                )
                return@BoxWithConstraints
            }

            val narrowRows = maxWidth < 360.dp
            if (tracks.isEmpty()) {
                if (isLoading) {
                    Box(
                        modifier = Modifier.fillMaxSize(),
                        contentAlignment = Alignment.Center
                    ) {
                        Column(
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(12.dp)
                        ) {
                            CircularProgressIndicator(
                                modifier = Modifier.size(36.dp),
                                color = MaterialTheme.colorScheme.primary
                            )
                            Text(
                                text = "Загрузка треков...",
                                style = MaterialTheme.typography.bodyMedium,
                                color = MaterialTheme.colorScheme.onSurfaceVariant
                            )
                        }
                    }
                } else {
                    Box(
                        modifier = Modifier.fillMaxSize(),
                        contentAlignment = Alignment.Center
                    ) {
                        Text(
                            text = "Треков не найдено",
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            } else {
                LazyColumn(
                    state = listState,
                    modifier = Modifier.fillMaxSize(),
                    contentPadding = contentPadding,
                ) {
                    itemsIndexed(tracks, key = { index, track -> "${track.id}_$index" }) { index, track ->
                        val artistsString = track.artists.joinToString { it.name }
                        val isCurrentTrackActive = (isPlaying || isPaused) &&
                            PlaybackQueueManager.isSameTrack(track, playingTrackId)
                        val isCurrentTrackPlaying = isCurrentTrackActive && isPlaying && !isPaused && isPlaybackQueue
                        val isHighlighted = highlightedTrackId != null && PlaybackQueueManager.isSameTrack(track, highlightedTrackId)
                        val chartPos = chartPositions[track.id] ?: chartPositions[track.id.substringBefore(":")]
                        val loadThumbnail by remember(index, listState) {
                            derivedStateOf { index in visibleTrackIndices }
                        }
                        PlaylistTrackRow(
                            track = track,
                            artists = artistsString,
                            loadThumbnail = loadThumbnail,
                            isFirst = index == 0,
                            isLast = index == tracks.lastIndex,
                            isActive = isCurrentTrackActive || isHighlighted,
                            isPlaying = isCurrentTrackPlaying,
                            chartPosition = chartPos,
                            narrow = narrowRows,
                            onActivate = {
                                if (isCurrentTrackActive && isPlaybackQueue) onTogglePlayPause()
                                else onPlayTrack(track.id, track.title, artistsString)
                            },
                            onAddToPlaylist = onAddToPlaylist?.let { add -> { add(track) } },
                            onQueue = onQueuePlaylistTrack?.let { enqueue -> { enqueue(track) } },
                            onRemove = onManagePlaylistTrackRemoval?.let { remove -> { remove(track) } },
                            extraMenuItems = torrentMenuItems?.let { items ->
                                { dismiss -> items(track, dismiss) }
                            },
                            onAlbumClick = onAlbumClick,
                            onDownload = onDownloadTrack?.let { dl -> { dl(track) } },
                        )
                    }
                    if (canLoadMore) {
                        item {
                            Box(modifier = Modifier.fillMaxWidth().padding(16.dp), contentAlignment = Alignment.Center) {
                                CircularProgressIndicator(modifier = Modifier.size(24.dp))
                            }
                        }
                    }
                }

                PlatformScrollbar(
                    modifier = Modifier.align(Alignment.CenterEnd).fillMaxHeight(),
                    state = listState
                )
            }
        }
    }

}

/** Вкладки «Исполнители»/«Альбомы» экрана «Мне нравится» — данные подгружаются из Яндекс Музыки. */
@Composable
private fun LikesFavoritesTab(
    tab: Int,
    artists: List<FullArtistInfo>,
    albums: List<ArtistAlbumBrief>,
    loading: Boolean,
    onOpenArtist: ((FullArtistInfo) -> Unit)?,
    onOpenAlbum: ((ArtistAlbumBrief) -> Unit)?,
    onUnlikeArtist: ((FullArtistInfo) -> Unit)?,
    onUnlikeAlbum: ((ArtistAlbumBrief) -> Unit)?,
    contentPadding: PaddingValues,
) {
    when {
        loading && artists.isEmpty() && albums.isEmpty() -> Box(
            modifier = Modifier.fillMaxSize(),
            contentAlignment = Alignment.Center,
        ) {
            Column(
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(12.dp)
            ) {
                CircularProgressIndicator(
                    modifier = Modifier.size(36.dp),
                    color = MaterialTheme.colorScheme.primary
                )
                Text(
                    text = "Загрузка из Яндекс Музыки...",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
        }
        (tab == 1 && artists.isEmpty()) || (tab == 2 && albums.isEmpty()) || (tab == 3 && albums.isEmpty()) -> Box(
            modifier = Modifier.fillMaxSize(),
            contentAlignment = Alignment.Center,
        ) {
            Text(
                text = when (tab) {
                    1 -> "Любимых исполнителей пока нет.\nЛайкни исполнителя в поиске (сердечко в строке)."
                    3 -> "Расцензуренные альбомы по френдли-тегу не найдены.\nПроверь подключение или обнови позже."
                    else -> "Любимых альбомов пока нет.\nЛайкни альбом в поиске (сердечко в строке)."
                },
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        else -> LazyColumn(
            modifier = Modifier.fillMaxSize(),
            contentPadding = contentPadding,
        ) {
            if (tab == 1) {
                items(artists, key = { "artist_${it.id}" }) { artist ->
                    CompactEntityRow(
                        title = artist.name,
                        coverUrl = artist.coverUri,
                        coverType = ContentType.ARTIST,
                        typeLabel = "Исполнитель",
                        typeColor = MaterialTheme.colorScheme.tertiary,
                        meta = emptyList(),
                        onClick = { onOpenArtist?.invoke(artist) },
                        trailing = if (onUnlikeArtist != null) {
                            {
                                LikeHeart(
                                    liked = true,
                                    contentDescription = "Убрать из любимых",
                                ) { onUnlikeArtist.invoke(artist) }
                            }
                        } else null,
                    )
                }
            } else {
                items(albums, key = { "album_${it.id}" }) { album ->
                    CompactEntityRow(
                        title = album.title.ifBlank { "Без названия" },
                        coverUrl = album.coverUri,
                        coverType = ContentType.ALBUM,
                        typeLabel = listOfNotNull(
                            if (tab == 3) "Explicit" else "Альбом",
                            album.year?.takeIf { it > 0 }?.toString(),
                        ).joinToString(" · "),
                        typeColor = MaterialTheme.colorScheme.secondary,
                        meta = listOfNotNull(
                            album.artistName,
                            if (album.trackCount > 0) "${album.trackCount} треков" else null,
                        ),
                        onClick = { onOpenAlbum?.invoke(album) },
                        trailing = if (onUnlikeAlbum != null) {
                            {
                                LikeHeart(
                                    liked = true,
                                    contentDescription = "Убрать из любимых",
                                ) { onUnlikeAlbum.invoke(album) }
                            }
                        } else null,
                    )
                }
            }
        }
    }
}

/** Вкладка «Торрент» экрана «Мне нравится»: лайкнутые с торрента треки,
 *  исполнители и альбомы (TorrentLikesStore, локально, без синхронизации). */
@Composable
private fun TorrentLikesTab(
    onPlayTrack: ((io.github.audiz.TorrentLikesStore.TrTrack) -> Unit)?,
    onOpenSearch: ((String) -> Unit)?,
    onUnlikeTrack: ((io.github.audiz.TorrentLikesStore.TrTrack) -> Unit)?,
    onUnlikeArtist: ((io.github.audiz.TorrentLikesStore.TrArtist) -> Unit)?,
    onUnlikeAlbum: ((io.github.audiz.TorrentLikesStore.TrAlbum) -> Unit)?,
    contentPadding: PaddingValues,
) {
    val store = io.github.audiz.TorrentLikesStore
    if (store.tracks.isEmpty() && store.artists.isEmpty() && store.albums.isEmpty()) {
        Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            Text(
                text = "Здесь появятся скачанные торрент-раздачи.\n" +
                    "Открой ⋮ у трека → «Скачать с торрента».\n" +
                    "После скачивания запускается только локальный файл.",
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        return
    }
    LazyColumn(
        modifier = Modifier.fillMaxSize(),
        contentPadding = contentPadding,
    ) {
        if (store.tracks.isNotEmpty()) {
            item(key = "tr_head_t") {
                Text(
                    "Треки",
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp),
                )
            }
            items(store.tracks, key = { "trt_${it.trackId}" }) { t ->
                CompactEntityRow(
                    title = t.title.ifBlank { "Без названия" },
                    coverUrl = t.coverUrl,
                    coverType = ContentType.ALBUM,
                    typeLabel = "Торрент",
                    typeColor = MaterialTheme.colorScheme.tertiary,
                    meta = listOfNotNull(t.artist.takeIf { it.isNotBlank() }),
                    onClick = { onPlayTrack?.invoke(t) },
                    trailing = onUnlikeTrack?.let { unlike ->
                        {
                            LikeHeart(liked = true, contentDescription = "Убрать из торрента-лайков") {
                                unlike(t)
                            }
                        }
                    },
                )
            }
        }
        if (store.artists.isNotEmpty()) {
            item(key = "tr_head_a") {
                Text(
                    "Исполнители",
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp),
                )
            }
            items(store.artists, key = { "tra_${it.name.hashCode()}" }) { a ->
                CompactEntityRow(
                    title = a.name,
                    coverUrl = null,
                    coverType = ContentType.ARTIST,
                    typeLabel = "Торрент",
                    typeColor = MaterialTheme.colorScheme.tertiary,
                    meta = emptyList(),
                    onClick = { onOpenSearch?.invoke(a.name) },
                    trailing = onUnlikeArtist?.let { unlike ->
                        {
                            LikeHeart(liked = true, contentDescription = "Убрать из торрента-лайков") {
                                unlike(a)
                            }
                        }
                    },
                )
            }
        }
        if (store.albums.isNotEmpty()) {
            item(key = "tr_head_al") {
                Text(
                    "Альбомы",
                    style = MaterialTheme.typography.labelLarge,
                    fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp),
                )
            }
            items(store.albums, key = { "tral_${(it.title + it.artist).hashCode()}" }) { a ->
                CompactEntityRow(
                    title = a.title.ifBlank { "Без названия" },
                    coverUrl = null,
                    coverType = ContentType.ALBUM,
                    typeLabel = "Торрент",
                    typeColor = MaterialTheme.colorScheme.tertiary,
                    meta = listOfNotNull(a.artist.takeIf { it.isNotBlank() }),
                    onClick = {
                        onOpenSearch?.invoke(
                            listOfNotNull(a.artist.takeIf { it.isNotBlank() }, a.title).joinToString(" ")
                        )
                    },
                    trailing = onUnlikeAlbum?.let { unlike ->
                        {
                            LikeHeart(liked = true, contentDescription = "Убрать из торрента-лайков") {
                                unlike(a)
                            }
                        }
                    },
                )
            }
        }
    }
}

@Composable
private fun ArtistAlbumsRow(
    albums: List<ArtistAlbumBrief>,
    loading: Boolean,
    onAlbumClick: ((Long, String) -> Unit)?,
) {
    Column(modifier = Modifier.fillMaxWidth()) {
        Text(
            text = "Альбомы",
            style = MaterialTheme.typography.labelLarge,
            fontWeight = FontWeight.SemiBold,
            modifier = Modifier.padding(horizontal = 12.dp, vertical = 4.dp),
        )
        LazyRow(
            contentPadding = PaddingValues(horizontal = 12.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
        ) {
            items(albums, key = ::artistAlbumListKey) { album ->
                ArtistAlbumCard(album = album, onClick = { onAlbumClick?.invoke(album.id, album.title) })
            }
            if (loading) {
                item {
                    Box(
                        modifier = Modifier.size(width = 120.dp, height = 150.dp),
                        contentAlignment = Alignment.Center,
                    ) {
                        CircularProgressIndicator(modifier = Modifier.size(24.dp))
                    }
                }
            }
        }
    }
}

@Composable
private fun ArtistAlbumCard(album: ArtistAlbumBrief, onClick: () -> Unit) {
    Column(
        modifier = Modifier
            .width(120.dp)
            .clip(RoundedCornerShape(10.dp))
            .clickable(onClick = onClick)
            .padding(2.dp),
    ) {
        Box(
            modifier = Modifier
                .size(116.dp)
                .clip(RoundedCornerShape(10.dp))
                .background(MaterialTheme.colorScheme.surfaceContainerHighest),
            contentAlignment = Alignment.Center,
        ) {
            val coverUrl = album.coverUri?.replace("%%", "200")
            // Общий хэлпер с ретраями: раньше карточка альбома делала одну попытку,
            // и сбой CDN/VPN навсегда оставлял букву-заглушку до переоткрытия экрана.
            val artwork = rememberCoverBitmap(coverUrl, 200)
            if (artwork != null) {
                Image(
                    painter = remember(artwork) { BitmapPainter(artwork, filterQuality = FilterQuality.Medium) },
                    contentDescription = null,
                    modifier = Modifier.fillMaxSize(),
                    contentScale = ContentScale.Crop,
                )
            } else {
                Text(
                    text = (album.title.firstOrNull() ?: '♪').uppercase(),
                    style = MaterialTheme.typography.headlineMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        Spacer(modifier = Modifier.height(4.dp))
        Text(
            text = album.title.ifBlank { "Без названия" },
            style = MaterialTheme.typography.bodySmall,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Text(
            text = listOfNotNull(
                album.artistName,
                album.year?.takeIf { it > 0 }?.toString(),
                if (album.trackCount > 0) "${album.trackCount} тр." else null,
            ).joinToString(" · "),
            style = MaterialTheme.typography.labelSmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
    }
}


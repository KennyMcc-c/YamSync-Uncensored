package io.github.audiz.ui


import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.FilterQuality
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.graphics.painter.BitmapPainter
import androidx.compose.ui.layout.ContentScale
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.PlaylistAdd
import androidx.compose.material.icons.automirrored.filled.PlaylistAddCheck
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import io.github.audiz.models.FullTrackInfo

private val CompactButtonSize = 28.dp

/** 1 234 → «1,2 тыс.», 2 811 657 → «2,8 млн». */
internal fun formatCompactCount(value: Int): String = formatCompactCount(value.toLong())

internal fun formatCompactCount(value: Long): String = when {
    value >= 1_000_000 -> "${value / 1_000_000},${(value % 1_000_000) / 100_000} млн"
    value >= 10_000 -> "${value / 1_000} тыс."
    value >= 1_000 -> "${value / 1_000},${(value % 1_000) / 100} тыс."
    else -> value.toString()
}

@Composable
internal fun searchTypeColor(type: String): Color {
    val isDark = MaterialTheme.colorScheme.surface.luminance() < 0.5f
    return when (type) {
        "artist" -> if (isDark) Color(0xFFD0BCFF) else Color(0xFF6750A4)
        "playlist" -> if (isDark) Color(0xFFFB7185) else Color(0xFFE11D48)
        "album" -> if (isDark) Color(0xFF38BDF8) else Color(0xFF0284C7)
        else -> MaterialTheme.colorScheme.onSurfaceVariant
    }
}

/**
 * Квадратная обложка компактной строки (исполнитель/альбом/плейлист/трек).
 * Пока картинка грузится или если её нет — иконка типа на нейтральной подложке.
 * Исполнителям — круглая рамка, остальным — скруглённый квадрат.
 */
@Composable
internal fun RowCoverThumb(
    coverUrl: String?,
    type: ContentType,
    size: Dp,
    modifier: Modifier = Modifier,
) {
    val bitmap = rememberCoverBitmap(coverUrl, 200)
    val shape = if (
        type == ContentType.ARTIST &&
        LocalAppStyle.current.style == AppInterfaceStyle.ORIGINAL
    ) {
        CircleShape
    } else {
        LocalAppStyle.current.coverShape
    }
    Box(
        modifier = modifier
            .size(size)
            .clip(shape)
            .background(MaterialTheme.colorScheme.surfaceContainerHighest),
        contentAlignment = Alignment.Center,
    ) {
        if (bitmap != null) {
            Image(
                painter = remember(bitmap) { BitmapPainter(bitmap, filterQuality = FilterQuality.Medium) },
                contentDescription = null,
                modifier = Modifier.fillMaxSize(),
                contentScale = ContentScale.Crop,
            )
        } else {
            ContentTypeIcon(type, modifier = Modifier.size(size / 2))
        }
    }
}

@Composable
internal fun CompactEntityRow(
    title: String,
    typeLabel: String,
    typeColor: Color,
    meta: List<String>,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    artistId: String? = null,
    coverUrl: String? = null,
    coverType: ContentType = ContentType.ALBUM,
    trailing: (@Composable () -> Unit)? = null
) {
    val tokens = LocalAppStyle.current
    val shape = tokens.cardShape
    Row(
        modifier = modifier
            .fillMaxWidth()
            .clip(shape)
            .background(
                if (tokens.style == AppInterfaceStyle.ORIGINAL) {
                    typeColor.copy(alpha = 0.14f)
                } else {
                    appCardColor()
                }
            )
            .border(
                width = if (tokens.style == AppInterfaceStyle.ORIGINAL) 0.5.dp else tokens.cardBorderWidth,
                color = if (tokens.style == AppInterfaceStyle.ORIGINAL) {
                    typeColor.copy(alpha = 0.28f)
                } else {
                    MaterialTheme.colorScheme.primary.copy(alpha = tokens.cardBorderAlpha)
                },
                shape = shape,
            )
            .pointerHoverIcon(PointerIcon.Hand)
            .clickable(onClick = onClick)
            .padding(horizontal = 12.dp, vertical = if (tokens.compactRows) 7.dp else 10.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        RowCoverThumb(coverUrl = coverUrl, type = coverType, size = 44.dp)
        Spacer(modifier = Modifier.width(10.dp))
        Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Text(
                    text = typeLabel.uppercase(),
                    style = MaterialTheme.typography.labelSmall,
                    fontWeight = FontWeight.SemiBold,
                    color = typeColor,
                    maxLines = 1
                )
                AiArtistBadge(artistId)
            }
            Text(
                text = title,
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            val metaText = meta.filter { it.isNotBlank() }.joinToString(" · ")
            if (metaText.isNotEmpty()) {
                Text(
                    text = metaText,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
        if (trailing != null) {
            trailing()
            Spacer(modifier = Modifier.width(4.dp))
        }
        Icon(
            imageVector = Icons.Filled.ChevronRight,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f),
            modifier = Modifier.size(20.dp)
        )
    }
}

@Composable
internal fun CompactTrackRow(
    track: FullTrackInfo,
    state: TrackItemState,
    actions: TrackItemActions,
    modifier: Modifier = Modifier
) {
    val artists = track.artists.joinToString { it.name }
    val album = track.albums.firstOrNull()?.title?.takeIf { it.isNotBlank() }

    val tokens = LocalAppStyle.current
    val cardShape = tokens.cardShape
    Column(
        modifier = modifier
            .fillMaxWidth()
            .clip(cardShape)
            .background(
                if (state.isActive) MaterialTheme.colorScheme.primaryContainer.copy(alpha = 0.55f)
                else if (tokens.style == AppInterfaceStyle.ORIGINAL) {
                    MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.5f)
                } else appCardColor()
            )
            .border(
                tokens.cardBorderWidth,
                MaterialTheme.colorScheme.primary.copy(alpha = tokens.cardBorderAlpha),
                cardShape,
            )
            .padding(horizontal = 12.dp, vertical = if (tokens.compactRows) 7.dp else 10.dp)
    ) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            RowCoverThumb(coverUrl = track.coverUri, type = ContentType.TRACK, size = 44.dp)
            Spacer(modifier = Modifier.width(10.dp))
            Column(modifier = Modifier.weight(1f)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            if (state.isPlaying) {
                NowPlayingIndicator(isPlaying = true)
                Spacer(modifier = Modifier.width(6.dp))
            }
            Text(
                text = track.title,
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f)
            )
            if (track.durationMs > 0) {
                val sec = track.durationMs / 1000
                Text(
                    text = "${sec / 60}:${(sec % 60).toString().padStart(2, '0')}",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.8f),
                    modifier = Modifier.padding(start = 8.dp)
                )
            }
        }
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Row(
                verticalAlignment = Alignment.CenterVertically,
                modifier = Modifier.weight(1f).padding(end = 8.dp)
            ) {
                if (artists.isNotBlank()) {
                    Row(
                        modifier = Modifier.weight(2f, fill = false),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(4.dp)
                    ) {
                        Text(
                            text = artists,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f, fill = false)
                        )
                        AiArtistBadge(track.artists)
                    }
                }
                if (album != null) {
                    Text(
                        text = if (artists.isNotBlank()) " · $album" else album,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false)
                    )
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
                if (state.isActive) {
                    FilledIconButton(
                        icon = if (state.isPlaying) Icons.Filled.Pause else Icons.Filled.PlayArrow,
                        contentDescription = if (state.isPlaying) "Пауза" else "Воспроизвести",
                        size = CompactButtonSize,
                        onClick = actions.onTogglePlayPause
                    )
                } else {
                    OutlineIconButton(
                        icon = Icons.Filled.PlayArrow,
                        contentDescription = "Воспроизвести",
                        size = CompactButtonSize,
                        onClick = actions.onPlay
                    )
                }
                actions.onAddToPlaylist?.let { add ->
                    OutlineIconButton(
                        icon = if (state.isInPlaylist) Icons.AutoMirrored.Filled.PlaylistAddCheck else Icons.AutoMirrored.Filled.PlaylistAdd,
                        contentDescription = if (state.isInPlaylist) "В плейлисте" else "Добавить в плейлист",
                        size = CompactButtonSize,
                        contentColor = if (state.isInPlaylist) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant,
                        borderColor = if (state.isInPlaylist) MaterialTheme.colorScheme.primary.copy(alpha = 0.5f) else MaterialTheme.colorScheme.outline,
                        onClick = add
                    )
                }
                if (state.isDownloading) {
                    CircularProgressIndicator(
                        modifier = Modifier.size(CompactButtonSize).padding(5.dp),
                        strokeWidth = 2.dp
                    )
                } else {
                    DownloadStateButton(
                        isDownloaded = state.isDownloaded,
                        size = CompactButtonSize,
                        onClick = actions.onDownload
                    )
                    if (state.isDownloaded && actions.onDelete != null) {
                        OutlineIconButton(
                            icon = Icons.Filled.DeleteOutline,
                            contentDescription = "Удалить с диска",
                            size = CompactButtonSize,
                            borderColor = MaterialTheme.colorScheme.error.copy(alpha = 0.5f),
                            contentColor = MaterialTheme.colorScheme.error,
                            onClick = actions.onDelete
                        )
                    }
                }
            }
        }
            }
        }
        if (state.isActive) {
            Spacer(modifier = Modifier.height(4.dp))
            ThinTrackProgressBar(
                playbackPositionMs = state.playbackPositionMs,
                playbackDurationMs = state.playbackDurationMs,
                onSeek = actions.onSeek
            )
        }
    }
}

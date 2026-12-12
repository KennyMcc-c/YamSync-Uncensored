package io.github.audiz.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.audiz.fckcensor.DeezerClient
import io.github.audiz.fckcensor.DeezerGateway
import io.github.audiz.fckcensor.YtmFallback
import io.github.audiz.fckcensor.YtmMatcher
import io.github.audiz.models.FullTrackInfo
import kotlinx.coroutines.CancellationException

/**
 * Диалог ручного выбора источника аудио (меню трека → «Источник аудио…»).
 * Позволяет принудительно выбрать конкретную версию, если автоматический
 * подбор нашёл цензурную копию (на YouTube официальные загрузки часто «чистые»).
 */
@Composable
internal fun TrackSourcePickerDialog(track: FullTrackInfo, onDismiss: () -> Unit) {
    var alternatives by remember(track.id) { mutableStateOf<List<YtmMatcher.Candidate>?>(null) }
    var loadFailed by remember(track.id) { mutableStateOf(false) }
    var isSearching by remember(track.id) { mutableStateOf(true) }
    var searchAttempt by remember(track.id) { mutableStateOf(0) }
    var selected by remember(track.id) { mutableStateOf(YtmFallback.getOverride(track.id)) }

    LaunchedEffect(track.id, searchAttempt) {
        alternatives = null
        loadFailed = false
        isSearching = true
        try {
            val result = YtmFallback.listAlternatives(track.id, track) { partial ->
                // Не ждём остальные запросы, если часть источников уже ответила.
                if (partial.isNotEmpty()) alternatives = partial
            }
            alternatives = result
        } catch (e: Exception) {
            if (e is CancellationException) throw e
            loadFailed = true
        } finally {
            isSearching = false
        }
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        title = { Text("Источник аудио", maxLines = 1) },
        text = {
            Column(
                Modifier
                    .heightIn(max = 420.dp)
                    .verticalScroll(rememberScrollState()),
                verticalArrangement = Arrangement.spacedBy(4.dp),
            ) {
                Text(
                    track.title,
                    style = MaterialTheme.typography.titleSmall,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Column(Modifier.selectableGroup()) {
                    SourceRow(
                        title = "Авто (по умолчанию)",
                        subtitle = when {
                            io.github.audiz.fckcensor.YtmCatalog.isYtmTrackId(track.id) ->
                                "Напрямую с YouTube Music — без подбора замен"
                            DeezerClient.isDeezerTrackId(track.id) && DeezerGateway.isLoggedIn ->
                                "Полный трек с Deezer — без подбора замен"
                            DeezerClient.isDeezerTrackId(track.id) ->
                                "Напрямую с Deezer (превью 30 с) — без подбора замен"
                            else -> "Приложение сам выбирает лучший источник"
                        },
                        checked = selected == null,
                    ) {
                        YtmFallback.setOverride(track.id, null)
                        selected = null
                    }
                    if (DeezerClient.isDeezerTrackId(track.id)) {
                        // Для трека из каталога Deezer «оригинал Яндекса» не
                        // существует — вместо него родная версия с Deezer:
                        // полный трек при входе в аккаунт, иначе превью 30 с.
                        val dzSubtitle = if (DeezerGateway.isLoggedIn)
                            "Полный трек с Deezer · твой аккаунт"
                        else
                            "Превью 30 секунд — для полного трека войди в Deezer в настройках"
                        SourceRow(
                            title = "Оригинал Deezer",
                            subtitle = dzSubtitle,
                            checked = selected == YtmFallback.DZ_ORIGINAL_OVERRIDE,
                        ) {
                            YtmFallback.setOverride(track.id, YtmFallback.DZ_ORIGINAL_OVERRIDE)
                            selected = YtmFallback.DZ_ORIGINAL_OVERRIDE
                        }
                    } else if (!io.github.audiz.fckcensor.YtmCatalog.isYtmTrackId(track.id)) {
                        // У ytm:-трека «оригинала Яндекса» не существует — строка не нужна
                        SourceRow(
                            title = "Оригинал Яндекс Музыки",
                            subtitle = "Цензура как в Яндексе — без замен",
                            checked = selected == YtmFallback.ORIGINAL_OVERRIDE,
                        ) {
                            YtmFallback.setOverride(track.id, YtmFallback.ORIGINAL_OVERRIDE)
                            selected = YtmFallback.ORIGINAL_OVERRIDE
                        }
                    }
                }

                when {
                    alternatives.isNullOrEmpty() && isSearching ->
                        Text(
                            "Ищу варианты…",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(top = 8.dp),
                        )
                    loadFailed && alternatives.isNullOrEmpty() ->
                        Text(
                            "Не удалось завершить поиск вариантов",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                            modifier = Modifier.padding(top = 8.dp),
                        )
                    alternatives.isNullOrEmpty() ->
                        Text(
                            "Источники не вернули подходящих версий",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(top = 8.dp),
                        )
                    else -> {
                        Text(
                            if (isSearching) "Найденные версии · поиск продолжается…" else "Найденные версии",
                            style = MaterialTheme.typography.labelLarge,
                            modifier = Modifier.padding(top = 8.dp),
                        )
                        Column(Modifier.selectableGroup()) {
                            alternatives.orEmpty().forEach { cand ->
                                val dur = if (cand.durationSec > 0) " · ${cand.durationSec / 60}:${(cand.durationSec % 60).toString().padStart(2, '0')}" else ""
                                val marker = if (YtmMatcher.hasUncensoredMarker(cand.title)) " · без цензуры?" else ""
                                SourceRow(
                                    title = cand.title,
                                    subtitle = (cand.uploader + dur + marker).trim(' ', '·'),
                                    checked = selected == cand.videoId,
                                ) {
                                    YtmFallback.setOverride(track.id, cand.videoId)
                                    selected = cand.videoId
                                }
                            }
                        }
                    }
                }
                if (!isSearching && alternatives.isNullOrEmpty()) {
                    TextButton(onClick = { searchAttempt++ }) {
                        Text("Повторить поиск")
                    }
                }
            }
        },
        confirmButton = {
            TextButton(onClick = onDismiss, modifier = Modifier.pointerHoverIcon(PointerIcon.Hand)) {
                Text("Готово")
            }
        },
    )
}

@Composable
private fun SourceRow(title: String, subtitle: String, checked: Boolean, onClick: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 48.dp)
            .selectable(selected = checked, role = Role.RadioButton, onClick = onClick)
            .pointerHoverIcon(PointerIcon.Hand),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        RadioButton(selected = checked, onClick = null)
        Column(Modifier.weight(1f)) {
            Text(title, style = MaterialTheme.typography.bodyMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
            if (subtitle.isNotBlank()) {
                Text(
                    subtitle,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

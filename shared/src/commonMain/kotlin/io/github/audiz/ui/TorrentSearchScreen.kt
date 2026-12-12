package io.github.audiz.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.DeleteOutline
import androidx.compose.material.icons.filled.DownloadForOffline
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import io.github.audiz.fckcensor.TorrentRegistry
import io.github.audiz.fckcensor.TorrentSearch
import io.github.audiz.AppConfigKeys
import io.github.audiz.loadAppConfig
import io.github.audiz.saveAppConfig

private fun fmtSize(bytes: Long): String = when {
    bytes >= 1L shl 30 -> "${formatTorrentDecimal(bytes / 1073741824.0, 1)} ГБ"
    bytes >= 1L shl 20 -> "${formatTorrentDecimal(bytes / 1048576.0, 1)} МБ"
    bytes >= 1L shl 10 -> "${formatTorrentDecimal(bytes / 1024.0, 0)} КБ"
    else -> "$bytes Б"
}

private fun formatTorrentDecimal(value: Double, decimals: Int): String {
    if (decimals == 0) return kotlin.math.round(value).toLong().toString()
    val scaled = kotlin.math.round(value * 10.0).toLong()
    return "${scaled / 10}.${scaled % 10}"
}

/** Принимает только явно вставленную пользователем cookie его собственной сессии. */
internal fun normalizeRuTrackerSessionCookie(raw: String): String? {
    if (raw.contains('\r') || raw.contains('\n')) return null
    val value = raw.trim().removePrefix("Cookie:").trim()
    if (value.isEmpty()) return null
    val parts = value.split(';').map { it.trim() }.filter { it.isNotEmpty() }
    val session = parts.firstOrNull { it.startsWith("bb_session=") }
        ?.substringAfter('=')?.trim()
    if (session.isNullOrEmpty()) return null
    return parts.joinToString("; ")
}

/**
 * Экран поиска торрент-раздач (открывается из кнопки «С торрента» и из меню трека).
 * Вводишь «исполнитель название» (или вставляешь magnet-ссылку) — получаешь список
 * раздач для скачивания в библиотеку (подкаталог «Торрент»). Потоковый
 * запуск отключён: воспроизводятся только полностью скачанные локальные файлы.
 */
@Composable
fun TorrentSearchScreen(
    query: String,
    onQueryChange: (String) -> Unit,
    results: List<TorrentSearch.Result>,
    searching: Boolean,
    error: String?,
    engineReport: String,
    fallbackQuery: String?,
    onSearch: () -> Unit,
    onDownload: (TorrentSearch.Result) -> Unit,
    onDelete: (TorrentSearch.Result) -> Unit,
    onDownloadMagnet: (String) -> Unit,
    onClose: () -> Unit,
) {
    var showRuTrackerLogin by remember { mutableStateOf(false) }
    var hasRuTrackerSession by remember { mutableStateOf(!loadAppConfig(AppConfigKeys.RUTRACKER_COOKIE).isNullOrBlank()) }
    var hasRuTrackerUserAgent by remember {
        mutableStateOf(!loadAppConfig(AppConfigKeys.RUTRACKER_USER_AGENT).isNullOrBlank())
    }
    val ruTrackerNeedsUserAgent = remember(hasRuTrackerSession, hasRuTrackerUserAgent) {
        loadAppConfig(AppConfigKeys.RUTRACKER_COOKIE).orEmpty().contains("cf_clearance=", ignoreCase = true) &&
            !hasRuTrackerUserAgent
    }
    var ruTrackerCookieDraft by remember { mutableStateOf("") }
    var ruTrackerUserAgentDraft by remember {
        mutableStateOf(loadAppConfig(AppConfigKeys.RUTRACKER_USER_AGENT).orEmpty())
    }
    var ruTrackerCookieError by remember { mutableStateOf<String?>(null) }
    val uriHandler = LocalUriHandler.current
    val status by produceState<String?>(initialValue = TorrentRegistry.lastStatus) {
        while (true) {
            value = TorrentRegistry.lastStatus
            kotlinx.coroutines.delay(500)
        }
    }
    val torrentProgress by produceState<TorrentRegistry.Progress?>(initialValue = TorrentRegistry.lastProgress) {
        while (true) {
            value = TorrentRegistry.lastProgress
            kotlinx.coroutines.delay(500)
        }
    }

    Surface(modifier = Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.surface) {
        Column(modifier = Modifier.fillMaxSize().padding(12.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    "Торрент-поиск",
                    style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.Bold,
                    modifier = Modifier.weight(1f),
                )
                IconButton(onClick = onClose) {
                    Icon(Icons.Filled.Close, contentDescription = "Закрыть")
                }
            }
            Text(
                "Источники: RuTor, NNM-Club, RuTracker и другие независимые каталоги. " +
                    "RuTracker может потребовать вход и доступен не всегда из-за Cloudflare. " +
                    "Потоковый запуск отключён: скачивание идёт через DHT и пиров, затем трек доступен как локальный файл.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Row(verticalAlignment = Alignment.CenterVertically) {
                TextButton(onClick = { showRuTrackerLogin = true }, enabled = !searching) {
                    Text(
                        when {
                            ruTrackerNeedsUserAgent -> "RuTracker: укажите User-Agent"
                            hasRuTrackerSession -> "RuTracker: cookie сохранены"
                            else -> "Вход в RuTracker"
                        },
                    )
                }
            }
            Spacer(modifier = Modifier.height(4.dp))

            OutlinedTextField(
                value = query,
                onValueChange = onQueryChange,
                modifier = Modifier.fillMaxWidth(),
                placeholder = { Text("Исполнитель — название, или magnet:…") },
                singleLine = true,
                trailingIcon = {
                    IconButton(onClick = onSearch, enabled = !searching) {
                        if (searching) {
                            CircularProgressIndicator(
                                modifier = Modifier.width(20.dp).height(20.dp),
                                strokeWidth = 2.dp,
                            )
                        } else {
                            Icon(Icons.Filled.Search, contentDescription = "Искать")
                        }
                    }
                },
            )
            Spacer(modifier = Modifier.height(8.dp))

            // Вставленная magnet-ссылка: скачиваем без поисковых сайтов.
            val trimmed = query.trim()
            if (trimmed.startsWith("magnet:", ignoreCase = true)) {
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(12.dp),
                    color = MaterialTheme.colorScheme.primaryContainer,
                ) {
                    Row(
                        modifier = Modifier.padding(12.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Column(modifier = Modifier.weight(1f)) {
                            Text("Magnet-ссылка распознана", fontWeight = FontWeight.Bold)
                            Text(
                                "Файл будет скачан напрямую через DHT и пиров.",
                                style = MaterialTheme.typography.bodySmall,
                            )
                        }
                        Button(onClick = { onDownloadMagnet(trimmed) }) { Text("Скачать") }
                    }
                }
                Spacer(modifier = Modifier.height(8.dp))
            }

            error?.let {
                Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodyMedium)
                Spacer(modifier = Modifier.height(8.dp))
            }
            fallbackQuery?.let {
                Text(
                    "Дополнительно объединены результаты упрощённого запроса «$it».",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.tertiary,
                )
                Spacer(modifier = Modifier.height(8.dp))
            }
            if (!searching && engineReport.isNotBlank()) {
                Text(
                    "Движки: $engineReport",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                Spacer(modifier = Modifier.height(8.dp))
            }

            val activeProgress = torrentProgress
            if (activeProgress != null || !status.isNullOrBlank()) {
                Surface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(12.dp),
                    color = MaterialTheme.colorScheme.primaryContainer,
                ) {
                    Column(modifier = Modifier.padding(12.dp)) {
                        Text(
                            activeProgress?.message ?: status.orEmpty(),
                            style = MaterialTheme.typography.bodyMedium,
                            fontWeight = FontWeight.SemiBold,
                        )
                        Spacer(modifier = Modifier.height(8.dp))
                        if (activeProgress != null) {
                            LinearProgressIndicator(
                                progress = { activeProgress.percent / 100f },
                                modifier = Modifier.fillMaxWidth().height(6.dp),
                            )
                            Spacer(modifier = Modifier.height(6.dp))
                            Text(
                                "${activeProgress.percent}% · " +
                                    "${fmtSize(activeProgress.downloadedBytes)} из ${fmtSize(activeProgress.totalBytes)} · " +
                                    "пиров: ${activeProgress.peers}",
                                style = MaterialTheme.typography.bodySmall,
                            )
                        } else {
                            LinearProgressIndicator(modifier = Modifier.fillMaxWidth().height(6.dp))
                        }
                    }
                }
                Spacer(modifier = Modifier.height(8.dp))
            }

            LazyColumn(verticalArrangement = Arrangement.spacedBy(6.dp)) {
                items(results, key = { it.infoHash }) { r ->
                    Surface(
                        modifier = Modifier.fillMaxWidth(),
                        shape = RoundedCornerShape(12.dp),
                        color = MaterialTheme.colorScheme.surfaceContainerHigh,
                    ) {
                        Row(
                            modifier = Modifier.padding(horizontal = 12.dp, vertical = 8.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(modifier = Modifier.weight(1f)) {
                                Text(
                                    r.title,
                                    style = MaterialTheme.typography.bodyLarge,
                                    maxLines = 2,
                                    overflow = TextOverflow.Ellipsis,
                                )
                                Text(
                                    "${fmtSize(r.sizeBytes)} · раздают: ${r.seeds} · ${r.source}",
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                if (activeProgress?.infoHash.equals(r.infoHash, ignoreCase = true)) {
                                    Spacer(modifier = Modifier.height(6.dp))
                                    LinearProgressIndicator(
                                        progress = { activeProgress!!.percent / 100f },
                                        modifier = Modifier.fillMaxWidth().height(4.dp),
                                    )
                                    Text(
                                        "Выбранный файл: ${activeProgress!!.percent}%",
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.primary,
                                    )
                                }
                            }
                            IconButton(onClick = { onDownload(r) }) {
                                Icon(Icons.Filled.DownloadForOffline, contentDescription = "Скачать с торрента")
                            }
                            IconButton(onClick = { onDelete(r) }) {
                                Icon(Icons.Filled.DeleteOutline, contentDescription = "Удалить торрент-загрузку")
                            }
                        }
                    }
                }
            }
        }
    }
    if (showRuTrackerLogin) {
        AlertDialog(
            onDismissRequest = { showRuTrackerLogin = false },
            title = { Text("Сессия RuTracker") },
            text = {
                Column(
                    modifier = Modifier.verticalScroll(rememberScrollState()),
                    verticalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Text(
                        "Бесконечная проверка Cloudflare во встроенном окне отключена. " +
                            "Приложение не обходит защиту сайта и не может автоматически забрать сессию из внешнего браузера.",
                        style = MaterialTheme.typography.bodySmall,
                    )
                    TextButton(onClick = { uriHandler.openUri(io.github.audiz.fckcensor.TorrentSearch.RUTRACKER_LOGIN_URL) }) {
                        Text("Открыть страницу входа в браузере")
                    }
                    Text(
                        "После входа вставьте cookie своей сессии, содержащую bb_session=…. " +
                            "Можно вставить всю строку Cookie. Она хранится только в настройках приложения; никому её не передавайте. " +
                            "Действительность сессии и права аккаунта проверятся при поиске.",
                        style = MaterialTheme.typography.bodySmall,
                    )
                    OutlinedTextField(
                        value = ruTrackerCookieDraft,
                        onValueChange = {
                            ruTrackerCookieDraft = it
                            ruTrackerCookieError = null
                        },
                        modifier = Modifier.fillMaxWidth(),
                        label = { Text("Cookie сессии") },
                        placeholder = {
                            Text(if (hasRuTrackerSession) "Пусто — сохранить текущую Cookie" else "bb_session=…")
                        },
                        isError = ruTrackerCookieError != null,
                        minLines = 2,
                        maxLines = 4,
                    )
                    Text(
                        "Если в Cookie есть cf_clearance, также вставьте User-Agent того же браузера, " +
                            "в котором пройден вход: Cloudflare связывает эти параметры. " +
                            "Для обычной bb_session поле можно оставить пустым.",
                        style = MaterialTheme.typography.bodySmall,
                    )
                    OutlinedTextField(
                        value = ruTrackerUserAgentDraft,
                        onValueChange = {
                            ruTrackerUserAgentDraft = it
                            ruTrackerCookieError = null
                        },
                        modifier = Modifier.fillMaxWidth(),
                        label = { Text("User-Agent браузера") },
                        placeholder = { Text("Mozilla/5.0 …") },
                        isError = ruTrackerCookieError != null,
                        minLines = 2,
                        maxLines = 4,
                    )
                    ruTrackerCookieError?.let {
                        Text(it, color = MaterialTheme.colorScheme.error, style = MaterialTheme.typography.bodySmall)
                    }
                }
            },
            confirmButton = {
                Button(onClick = {
                    val normalized = if (ruTrackerCookieDraft.isBlank() && hasRuTrackerSession) {
                        normalizeRuTrackerSessionCookie(loadAppConfig(AppConfigKeys.RUTRACKER_COOKIE).orEmpty())
                    } else {
                        normalizeRuTrackerSessionCookie(ruTrackerCookieDraft)
                    }
                    val normalizedUserAgent = TorrentSearch.normalizeRuTrackerUserAgent(ruTrackerUserAgentDraft)
                    when {
                        normalized == null -> {
                            ruTrackerCookieError = "Нужна непустая cookie вида bb_session=…, без переносов строк"
                        }
                        ruTrackerUserAgentDraft.isNotBlank() && normalizedUserAgent == null -> {
                            ruTrackerCookieError = "User-Agent должен быть одной ASCII-строкой длиной до 512 символов"
                        }
                        normalized.contains("cf_clearance=", ignoreCase = true) && normalizedUserAgent == null -> {
                            ruTrackerCookieError = "Для cf_clearance вставьте User-Agent того же браузера"
                        }
                        else -> {
                            saveAppConfig(AppConfigKeys.RUTRACKER_COOKIE, normalized)
                            saveAppConfig(AppConfigKeys.RUTRACKER_USER_AGENT, normalizedUserAgent.orEmpty())
                            hasRuTrackerSession = true
                            hasRuTrackerUserAgent = normalizedUserAgent != null
                            showRuTrackerLogin = false
                            ruTrackerCookieDraft = ""
                            onSearch()
                        }
                    }
                }) { Text("Сохранить и проверить поиском") }
            },
            dismissButton = {
                TextButton(onClick = { showRuTrackerLogin = false }) { Text("Отмена") }
            },
        )
    }
}

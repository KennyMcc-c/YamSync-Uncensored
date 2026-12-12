package io.github.audiz.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Refresh
import androidx.compose.material.icons.filled.Search
import androidx.compose.material3.Button
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.input.pointer.PointerIcon
import androidx.compose.ui.input.pointer.pointerHoverIcon
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.unit.dp
import io.github.audiz.AppConfigKeys
import io.github.audiz.currentTimeMillis
import io.github.audiz.saveAppConfig
import io.github.audiz.fckcensor.DeezerGateway
import io.github.audiz.fckcensor.FckCensorControl
import io.github.audiz.fckcensor.YtmCatalog
import io.github.audiz.fckcensor.YtmDeviceAuth
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

@Composable
internal fun FckCensorSettings(state: SettingsState, actions: SettingsActions) {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("Расцензурирование", style = MaterialTheme.typography.titleMedium)
        Text(
            "Убирает «чистую» цензуру из треков Яндекс Музыки. Агрессивный режим ищет " +
                "нецензурные версии на YouTube через ретрансляторы (Piped, Invidious, Cobalt) — " +
                "подмена срабатывает не мгновенно, а при первом воспроизведении трека.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant
        )
        Column(Modifier.selectableGroup()) {
            FckCensorControl.entries.forEach { control ->
                val selected = state.fckCensorControl == control
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 48.dp)
                        .selectable(selected, role = Role.RadioButton) { actions.onSaveFckCensorControl(control) }
                        .pointerHoverIcon(PointerIcon.Hand),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    RadioButton(selected = selected, onClick = null)
                    Column(Modifier.weight(1f)) {
                        Text(control.title, style = MaterialTheme.typography.bodyMedium)
                        Text(
                            control.summary,
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
        }

        Spacer(Modifier.height(4.dp))
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Button(
                onClick = actions.onProbeFckSources,
                enabled = !state.fckProbeInProgress,
                modifier = Modifier.pointerHoverIcon(PointerIcon.Hand),
            ) {
                Icon(Icons.Filled.Search, contentDescription = null)
                Spacer(Modifier.padding(2.dp))
                Text(if (state.fckProbeInProgress) "Проверка…" else "Проверить источники")
            }
            OutlinedButton(
                onClick = actions.onResetFckMatchCache,
                modifier = Modifier.pointerHoverIcon(PointerIcon.Hand),
            ) {
                Icon(Icons.Filled.Refresh, contentDescription = null)
                Spacer(Modifier.padding(2.dp))
                Text("Сбросить кэш подбора")
            }
        }
        state.fckSourcesStatus?.let { status ->
            Text(
                status,
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }

        if (state.fckRecentReplacements.isNotEmpty()) {
            Spacer(Modifier.height(4.dp))
            Text("Расцензурировано в этой сессии", style = MaterialTheme.typography.labelLarge)
            Column(
                Modifier
                    .heightIn(max = 180.dp)
                    .verticalScroll(rememberScrollState())
            ) {
                state.fckRecentReplacements.forEach { line ->
                    Text(
                        line,
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(vertical = 2.dp)
                    )
                }
            }
        }

        Spacer(Modifier.height(4.dp))
        Text(
            "Вход в аккаунты Deezer и Google Music вынесен в отдельную вкладку настроек " +
                "«Вход в Deezer и Google Music».",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/**
 * Отдельная вкладка настроек «Вход в Deezer и Google Music» (запрос Якова):
 * оба аккаунта в одном месте, инструкции написаны под ТЕЛЕФОН (без F12).
 */
@Composable
internal fun AccountsSettings() {
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text(
            "Здесь входят аккаунты каталогов Deezer и YouTube Music. " +
                "Важно: если у тебя VPN с выбором приложений (per-app), " +
                "добавь туда YamSync — иначе приложение ходит в обход VPN " +
                "и Google/Deezer для него остаются заблокированными.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        DeezerAccountBlock()
        Spacer(Modifier.height(12.dp))
        YtmAccountBlock()
    }
}

/**
 * Deezer-аккаунт: вход по ARL-токену открывает ПОЛНЫЕ треки с Deezer
 * (для треков каталога Deezer это источник по умолчанию). Без входа —
 * 30-секундные превью и подбор с внешних источников, как раньше.
 */
@Composable
private fun DeezerAccountBlock() {
    var loggedIn by remember { mutableStateOf(DeezerGateway.isLoggedIn) }
    var userName by remember { mutableStateOf(DeezerGateway.currentUserName) }
    var arl by remember { mutableStateOf("") }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf<String?>(null) }
    var showWebLogin by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()

    if (showWebLogin) {
        WebLoginDialog(
            target = WebLoginTarget.DEEZER,
            onResult = { capturedArl ->
                showWebLogin = false
                scope.launch {
                    busy = true
                    val ok = runCatching { DeezerGateway.loginWithArl(capturedArl) }.getOrDefault(false)
                    busy = false
                    if (ok) {
                        loggedIn = true
                        userName = DeezerGateway.currentUserName
                        error = null
                    } else {
                        error = "Токен получен, но вход не подтвердился — попробуй ещё раз"
                    }
                }
            },
            onDismiss = { showWebLogin = false },
        )
    }

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("Deezer-аккаунт", style = MaterialTheme.typography.titleMedium)
        Text(
            "С аккаунтом треки Deezer играют ПОЛНОСТЬЮ с самого Deezer " +
                "(бесплатный аккаунт — MP3 128 кбит/с, премиум — выше). " +
                "Без аккаунта — только 30-секундные превью.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (loggedIn) {
            Text(
                "Вход выполнен: ${userName ?: "аккаунт Deezer"}. Полные треки включены.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.primary,
            )
            OutlinedButton(
                onClick = {
                    DeezerGateway.logout()
                    loggedIn = false
                    userName = null
                },
                modifier = Modifier.pointerHoverIcon(PointerIcon.Hand),
            ) {
                Text("Выйти из Deezer")
            }
        } else {
            Button(
                onClick = { showWebLogin = true },
                enabled = !busy,
                modifier = Modifier.pointerHoverIcon(PointerIcon.Hand),
            ) {
                Text("Войти через браузер (почта; Google может быть заблокирован)")
            }
            Text(
                "Кнопка «Войти через Google» на странице Deezer может не сработать " +
                    "(Google блокирует встроенные браузеры) — тогда войди по ПОЧТЕ " +
                    "и паролю Deezer.\n" +
                    "Способ 2 — вручную, с ТЕЛЕФОНА: поставь бесплатный Kiwi Browser " +
                    "(в нём есть инструменты разработчика) → открой deezer.com и войди " +
                    "в аккаунт → ⋮ меню → «Инструменты разработчика» → вкладка " +
                    "«Хранилище/Application» → Cookies → deezer.com → найди «arl» → " +
                    "долгий тап по значению → Copy. Вставь сюда. " +
                    "С компьютера проще: F12 → Application → Cookies → arl.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            OutlinedTextField(
                value = arl,
                onValueChange = { arl = it; error = null },
                label = { Text("ARL-токен") },
                singleLine = true,
                enabled = !busy,
                modifier = Modifier.fillMaxWidth(),
            )
            Button(
                onClick = {
                    scope.launch {
                        busy = true
                        val ok = runCatching { DeezerGateway.loginWithArl(arl) }.getOrDefault(false)
                        busy = false
                        if (ok) {
                            loggedIn = true
                            userName = DeezerGateway.currentUserName
                            arl = ""
                        } else {
                            error = "Не удалось войти: токен недействителен или нет сети/VPN"
                        }
                    }
                },
                enabled = !busy && arl.isNotBlank(),
                modifier = Modifier.pointerHoverIcon(PointerIcon.Hand),
            ) {
                Text(if (busy) "Вход…" else "Войти по токену")
            }
            error?.let {
                Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
            }
        }
    }
}

/**
 * YouTube Music-аккаунт. Три способа входа, по убыванию надёжности:
 * 1) по коду «как на ТВ» (OAuth device flow — без WebView, Google такой
 *    вход не блокирует, токены обновляются сами);
 * 2) через встроенный браузер (Google может отказать — «небезопасный
 *    браузер», на части устройств гарантированно не работает);
 * 3) ручная вставка cookie-строки.
 */
@Composable
private fun YtmAccountBlock() {
    var authorized by remember { mutableStateOf(YtmCatalog.isAuthorized) }
    var cookie by remember { mutableStateOf("") }
    var error by remember { mutableStateOf<String?>(null) }
    var showWebLogin by remember { mutableStateOf(false) }
    // Вход по коду (device flow)
    var deviceUserCode by remember { mutableStateOf<String?>(null) }
    var deviceVerifyUrl by remember { mutableStateOf<String?>(null) }
    var deviceBusy by remember { mutableStateOf(false) }
    var deviceJob by remember { mutableStateOf<Job?>(null) }
    // Диагностика поиска
    var diag by remember { mutableStateOf<String?>(null) }
    var diagBusy by remember { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val clipboard = LocalClipboardManager.current

    fun logout() {
        deviceJob?.cancel()
        deviceJob = null
        saveAppConfig(AppConfigKeys.YTM_COOKIE, "")
        saveAppConfig(AppConfigKeys.YTM_ACCESS_TOKEN, "")
        saveAppConfig(AppConfigKeys.YTM_REFRESH_TOKEN, "")
        saveAppConfig(AppConfigKeys.YTM_TOKEN_EXPIRES_AT, "")
        authorized = false
        deviceUserCode = null
    }

    fun startDeviceLogin() {
        if (deviceBusy) return
        deviceJob?.cancel()
        deviceJob = scope.launch {
            deviceBusy = true
            error = null
            val requested = YtmDeviceAuth.requestDeviceCode()
            val code = when (requested) {
                is YtmDeviceAuth.CodeRequestResult.Ok -> requested.code
                YtmDeviceAuth.CodeRequestResult.NetworkError -> {
                    // Ровно тот случай из скриншота: соединение сорвано на
                    // уровне TLS — DPI-сброс. VPN у пользователя per-app и
                    // приложение в него не входит — объясняем прямо.
                    error = "Соединение с google.com сорвалось (похоже на блокировку провайдером). " +
                        "Если VPN включён, а тут всё равно ошибка — в настройках VPN-приложения " +
                        "добавь YamSync в список приложений, которые идут через VPN, и повтори."
                    deviceBusy = false
                    return@launch
                }
                is YtmDeviceAuth.CodeRequestResult.GoogleError -> {
                    error = "Google ответил отказом: ${requested.reason}"
                    deviceBusy = false
                    return@launch
                }
            }
            deviceUserCode = code.userCode
            deviceVerifyUrl = code.verificationUrl
            var intervalMs = code.intervalSec.coerceIn(3L, 30L) * 1000L
            val deadline = currentTimeMillis() + code.expiresInSec * 1000L
            while (isActive && currentTimeMillis() < deadline) {
                delay(intervalMs)
                if (!isActive) break
                when (val r = YtmDeviceAuth.pollToken(code.deviceCode)) {
                    is YtmDeviceAuth.PollResult.Pending -> Unit
                    is YtmDeviceAuth.PollResult.SlowDown -> intervalMs += 5_000L
                    is YtmDeviceAuth.PollResult.Failed -> {
                        error = "Вход не завершён: ${r.reason}"
                        deviceUserCode = null
                        break
                    }
                    is YtmDeviceAuth.PollResult.Success -> {
                        saveAppConfig(AppConfigKeys.YTM_ACCESS_TOKEN, r.tokens.accessToken)
                        saveAppConfig(AppConfigKeys.YTM_REFRESH_TOKEN, r.tokens.refreshToken ?: "")
                        saveAppConfig(
                            AppConfigKeys.YTM_TOKEN_EXPIRES_AT,
                            ((currentTimeMillis() / 1000L + r.tokens.expiresInSec) * 1000L).toString(),
                        )
                        deviceUserCode = null
                        authorized = YtmCatalog.isAuthorized
                        break
                    }
                }
            }
            if (deviceUserCode != null) {
                error = "Код истёк — запроси новый"
                deviceUserCode = null
            }
            deviceBusy = false
        }
    }

    if (showWebLogin) {
        WebLoginDialog(
            target = WebLoginTarget.YOUTUBE_MUSIC,
            onResult = { capturedCookies ->
                saveAppConfig(AppConfigKeys.YTM_COOKIE, capturedCookies)
                authorized = YtmCatalog.isAuthorized
                showWebLogin = false
                error = null
            },
            onDismiss = { showWebLogin = false },
        )
    }

    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Text("YouTube Music-аккаунт", style = MaterialTheme.typography.titleMedium)
        Text(
            "С аккаунтом треки из каталога YouTube Music играют напрямую и стабильнее. " +
                "Подойдёт обычный бесплатный Google-аккаунт.",
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
        if (authorized) {
            Text(
                "Вход выполнен. Каталог YouTube Music работает с твоим аккаунтом.",
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.primary,
            )
            OutlinedButton(
                onClick = ::logout,
                modifier = Modifier.pointerHoverIcon(PointerIcon.Hand),
            ) {
                Text("Выйти из YouTube Music")
            }
        } else {
            if (deviceUserCode != null) {
                Text(
                    "Открой в любом браузере (на этом телефоне или ПК):",
                    style = MaterialTheme.typography.bodySmall,
                )
                Text(
                    deviceVerifyUrl ?: "https://www.google.com/device",
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.primary,
                )
                Text("и введи код:", style = MaterialTheme.typography.bodySmall)
                Row(
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    SelectionContainer {
                        Text(
                            deviceUserCode.orEmpty(),
                            style = MaterialTheme.typography.headlineMedium,
                        )
                    }
                    OutlinedButton(
                        onClick = {
                            clipboard.setText(AnnotatedString(deviceUserCode.orEmpty()))
                        },
                        modifier = Modifier.pointerHoverIcon(PointerIcon.Hand),
                    ) {
                        Text("Скопировать")
                    }
                }
                Text(
                    "Ожидаю подтверждения… окно можно закрыть, вход продолжится.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                OutlinedButton(
                    onClick = {
                        deviceJob?.cancel()
                        deviceJob = null
                        deviceUserCode = null
                        deviceBusy = false
                    },
                    modifier = Modifier.pointerHoverIcon(PointerIcon.Hand),
                ) {
                    Text("Отмена")
                }
            } else {
                Button(
                    onClick = ::startDeviceLogin,
                    enabled = !deviceBusy,
                    modifier = Modifier.pointerHoverIcon(PointerIcon.Hand),
                ) {
                    Text(if (deviceBusy) "Запрашиваю код…" else "Войти по коду (как на ТВ)")
                }
                Text(
                    "Способ 1 (надёжный): приложение покажет код, ты вводишь его " +
                        "на google.com/device в любом браузере — WebView не нужен, " +
                        "Google такой вход не блокирует. Токен продлевается сам. " +
                        "Нужен доступ приложения к Google: если VPN per-app — добавь YamSync в него.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                OutlinedButton(
                    onClick = { showWebLogin = true },
                    enabled = !deviceBusy,
                    modifier = Modifier.pointerHoverIcon(PointerIcon.Hand),
                ) {
                    Text("Войти через браузер (может не сработать)")
                }
                Text(
                    "Способ 2 — вручную, с ТЕЛЕФОНА: поставь Kiwi Browser (в нём есть " +
                        "инструменты разработчика) → открой music.youtube.com, войди в " +
                        "Google-аккаунт → ⋮ → «Инструменты разработчика» → «Сеть/Network» → " +
                        "обнови страницу → тапни любой запрос к music.youtube.com → " +
                        "заголовок «Cookie» → долгий тап по значению → Copy. Вставь сюда. " +
                        "Подойдёт и просто значение SAPISID (начинается с «SAPISID=»). " +
                        "С компьютера: F12 → Network → Cookie, как раньше.",
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
                OutlinedTextField(
                    value = cookie,
                    onValueChange = { cookie = it; error = null },
                    label = { Text("Cookie music.youtube.com (или SAPISID=…)") },
                    singleLine = true,
                    enabled = !deviceBusy,
                    modifier = Modifier.fillMaxWidth(),
                )
                Button(
                    onClick = {
                        val trimmed = cookie.trim()
                        // Принимаем и целиком заголовок Cookie, и одно значение SAPISID
                        val normalized = when {
                            trimmed.startsWith("SAPISID=", ignoreCase = true) -> {
                                val v = trimmed.substringAfter('=')
                                "__Secure-3PAPISID=$v; SAPISID=$v"
                            }
                            trimmed.startsWith("__Secure-3PAPISID=", ignoreCase = true) -> {
                                val v = trimmed.substringAfter('=')
                                "$trimmed; SAPISID=$v"
                            }
                            else -> trimmed
                        }
                        if (!normalized.contains("SAPISID=") && !normalized.contains("__Secure-3PAPISID=")) {
                            error = "В строке нет cookie SAPISID — скопируй заголовок Cookie целиком"
                        } else {
                            saveAppConfig(AppConfigKeys.YTM_COOKIE, normalized)
                            cookie = ""
                            authorized = YtmCatalog.isAuthorized
                        }
                    },
                    enabled = cookie.isNotBlank() && !deviceBusy,
                    modifier = Modifier.pointerHoverIcon(PointerIcon.Hand),
                ) {
                    Text("Войти по cookie")
                }
            }
        }
        // Диагностика доступности поиска — работает и с аккаунтом, и без.
        OutlinedButton(
            onClick = {
                diagBusy = true
                diag = null
                scope.launch {
                    val hits = runCatching { YtmCatalog.searchTracks("кино", limit = 5) }.getOrNull()
                    diag = when {
                        hits == null -> "Поиск: ошибка запроса (${YtmCatalog.lastError ?: "нет сети"})"
                        hits.isNotEmpty() -> "Поиск работает: найдено ${hits.size} треков (запрос «кино»)"
                        else -> "Поиск вернул пусто (${YtmCatalog.lastError ?: "пустой ответ YouTube"})"
                    }
                    diagBusy = false
                }
            },
            enabled = !diagBusy,
            modifier = Modifier.pointerHoverIcon(PointerIcon.Hand),
        ) {
            Text(if (diagBusy) "Проверяю…" else "Проверить поиск YouTube Music")
        }
        diag?.let {
            Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.primary)
        }
        error?.let {
            Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
        }
    }
}

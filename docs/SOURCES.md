# Источники, каталоги данных и зеркала

Документ описывает источники, реально присутствующие в коде YamSync FckCensor `1.9.15`. Это не список сервисов, работоспособность которых гарантируется: публичные инстансы и каталоги могут меняться, ограничивать запросы или отключаться.

## 1. Каталоги точных подмен FckCensor

Используются точные соответствия по ID трека Яндекс Музыки и файлам каталогов. Наличие названия в индексе само по себе не считается доказательством доступного аудио.

| Репозиторий | Используемые данные |
|---|---|
| `Hazzz895/FckCensorData` | `list_v2.json`, точные аудиоподмены и связанные записи |
| `S4YN3X/FkCensorData` | `list_v2.json` и связанные записи |
| `fcensor-data/FkCensorData` | актуальный распределённый `list_v2.json`; при совпадении ID имеет приоритет |
| `seuyh/FckCensorDataAdditional` | дополнительный `list_v2.json` |
| `Mag1c3R/Yandex-Music-UnCensored-Data` | `extra.json`; только записи с реальными аудиоссылками |

Общий `index.json` с записями `pending_review` не используется как доказанная аудиоподмена.

### Зеркала каталогов

В зависимости от конкретного каталога применяются:

- jsDelivr: `https://cdn.jsdelivr.net/gh/<owner>/<repo>@main/<file>`;
- raw GitHub: `https://raw.githubusercontent.com/<owner>/<repo>/main/<file>`;
- Hugging Face для опубликованных там копий:
  - `https://huggingface.co/datasets/Hazzz895/fckcensordata/resolve/main/list_v2.json`;
  - `https://huggingface.co/datasets/S4YN3X/fkcensordata/resolve/main/list_v2.json`.

Точные аудиофайлы первого каталога также запрашиваются через:

- `https://cdn.jsdelivr.net/gh/Hazzz895/FckCensorData@main/tracks/`;
- `https://raw.githubusercontent.com/Hazzz895/FckCensorData/main/tracks/`.

Списки обновляются с интервалом около 12 часов. Группы last-good кэша сохраняются независимо, поэтому сбой одного каталога не должен затирать последнюю удачную копию остальных.

## 2. Каталог ym-liberty

Основной репозиторий:

- `gagayhhad-tech/ym-liberty-db`.

Дополнительный совместимый каталог:

- `Hazzz895/FckCensorData`.

Используемые файлы:

- `list.json` — точное соответствие `yandexTrackId → MP3 URL`;
- `reports.json` — дополнительные записи и сообщения каталога;
- совместимый `list.json` из FckCensor.

Зеркала основного `list.json` и `reports.json`:

1. `https://cdn.jsdelivr.net/gh/gagayhhad-tech/ym-liberty-db@main/<file>`;
2. `https://huggingface.co/datasets/gagayhhad-tech/ym-liberty-db/resolve/main/<file>`;
3. `https://raw.githubusercontent.com/gagayhhad-tech/ym-liberty-db/main/<file>`.

Для совместимого `list.json` из FckCensor:

1. `https://cdn.jsdelivr.net/gh/Hazzz895/FckCensorData@main/list.json`;
2. `https://huggingface.co/datasets/Hazzz895/fckcensordata/resolve/main/list.json`;
3. `https://raw.githubusercontent.com/Hazzz895/FckCensorData/main/list.json`.

Используется локальный last-good кэш. Точное соответствие из базы идёт перед эвристическим поиском YouTube. Прямые raw-ссылки в записях могут преобразовываться в jsDelivr-эквиваленты.

## 3. Поиск альтернатив YouTube и YouTube Music

Модуль `YtmFallback` выполняет параллельные поисковые запросы, передаёт частичные результаты в диалог выбора, объединяет ответы по `videoId` и ранжирует их через `YtmMatcher.pickRanked()`.

Используются:

- каталог и поиск YouTube Music;
- YouTube InnerTube;
- найденные видео как кандидаты для ручного выбора;
- Piped и Invidious как вспомогательные поисковые/API-стратегии;
- локальный кэш разрешения источников.

Проект не содержит полный встроенный PipePipe/SABR-движок и не заявляет yt-dlp как компонент приложения. Авторизация YouTube Music не гарантирует обход anti-bot-проверок.

## 4. Встроенные Piped-инстансы

- `https://pipedapi.kavin.rocks`
- `https://pipedapi.adminforge.de`
- `https://pipedapi.reallyaweso.me`
- `https://api.piped.private.coffee`
- `https://pipedapi.r4fo.com`
- `https://pipedapi.leptons.xyz`
- `https://pa.il.ax`
- `https://piped-api.garudalinux.org`

## 5. Встроенные Invidious-инстансы

- `https://yt.chocolatemoo53.com`
- `https://inv.nadeko.net`
- `https://invidious.nerdvpn.de`
- `https://invidious.tiekoetter.com`
- `https://inv.tux.pizza`
- `https://iv.melmac.space`
- `https://invidious.f5.si`
- `https://invidious.jing.rocks`
- `https://yewtu.be`

Список может пополняться во время работы из официального каталога состояния инстансов:

- `https://api.invidious.io/instances.json?sort_by=health`

Обновление списка запускается при старте плеера и затем периодически. Добавляются только подходящие API-хосты из ответа каталога.

## 6. Встроенные Cobalt-инстансы

- `https://api.cobalt.tools`
- `https://cobalt-backend.canine.tools`
- `https://co.otomir23.me`
- `https://cobalt-api.biteater.cc`
- `https://api.dl.ixhby.dev`
- `https://c.kattai.dev`
- `https://cblt.axi.pm`
- `https://downloadapi.stuff.solutions`

Piped, Invidious и Cobalt ротируются через общий механизм `InstancePool.nextHosts()`. Учитываются недавние ошибки и успехи; запросы к нескольким выбранным инстансам могут выполняться параллельно. Владельцы инстансов не связаны с автором приложения.

## 7. Internet Archive

Для соответствующей стратегии используются публичные API и файлы Internet Archive:

- поиск: `https://archive.org/advancedsearch.php`;
- метаданные: `https://archive.org/metadata/<identifier>`;
- скачивание: `https://archive.org/download/<identifier>/<file>`.

Найденная запись не обязана совпадать с нужной музыкальной версией; применимость определяется метаданными и внутренним сопоставлением.

## 8. Deezer

Используются каталог, поиск и аудиоданные Deezer в пределах прав текущего аккаунта. Подписка, лицензии и региональные ограничения не обходятся. Если доступен только 30-секундный preview, он не маскируется под полноценный поток.

## 9. Торрент-поиск и раздачи

Поисковые движки запускаются параллельно. Результаты дедуплицируются по infohash и сортируются с учётом сидов. Для скачивания используются magnet-ссылки, BitTorrent, DHT и `libtorrent`.

| Движок | Адреса |
|---|---|
| Nyaa RSS | `https://nyaa.si`, `https://nyaa.iss.ink` |
| SolidTorrents | `https://solidtorrents.to`, `https://solidtorrents.net` |
| Knaben | `https://api.knaben.org/v1` |
| 1337x | `https://1337x.to`, `https://1337x.st`, `https://x1337x.ws`, `https://x1337x.eu`, `https://x1337x.cc` |
| RuTor | `https://rutor.is`, `https://rutor.info` |
| NNM-Club | `https://nnmclub.to` |
| RuTracker | `https://rutracker.org`, `https://rutracker.net` |
| TorAPI | `https://torapi.vercel.app`, `https://toruapi.vercel.app` |

TorAPI используется как резервный источник названий и infohash для RuTracker. **RuTracker в версии `1.9.15` не работает**; это вынесено в Known issues и не представляется как успешный пустой поиск.

Поисковый HTTP-запрос и BitTorrent-скачивание независимы. VPN может быть нужен для доступа к поисковому сайту, но не является обязательным для DHT/пиров. Ошибки Cloudflare, HTTP 403 и таймауты не приравниваются к нулю найденных раздач.

## 10. Основные музыкальные API и локальные данные

Дополнительно приложение обращается к:

- Яндекс Музыке — аккаунт, каталог, лайки, плейлисты, рекомендации и аудио в пределах прав аккаунта;
- YouTube/YouTube Music — поиск, каталог и доступные аудиопотоки;
- GitHub Releases этого репозитория — проверка обновлений.

Очередь, Up Next, ручные overrides, лайки, плейлисты, JSON-кэши и аудиокэши хранятся локально. Ручной override привязывается к каноническому ID трека и сохраняется между запусками. Старые значения отменённого псевдоисточника `fckcensor-exact` при загрузке не восстанавливаются как рабочий выбор.

## 11. Что намеренно не является источником

- Неизвестные приватные прокси автора.
- Передача чужих Cookie или OAuth-токенов публичным инстансам.
- Обход прав Deezer-аккаунта.
- Молчаливый 30-секундный preview вместо полного трека.
- Полный PipePipe/SABR или встроенный yt-dlp.
- Гарантированный доступ ко всем роликам YouTube и всем раздачам.

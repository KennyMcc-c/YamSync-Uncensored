package io.github.audiz.fckcensor

import io.github.audiz.core.CoreLogger
import io.github.audiz.models.FullTrackInfo
import io.github.audiz.models.TrackStreamMeta
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.async
import kotlinx.coroutines.awaitAll
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.supervisorScope
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import io.github.audiz.core.PortableConcurrentMap
import io.github.audiz.core.PortableConcurrentSet
import io.github.audiz.core.currentTimeMillis

/**
 * Фолбэк на внешние источники (YouTube Music через ретрансляторы) для
 * расцензуривания треков, которых нет в базе FckCensorData.
 *
 * Детектор «подозрения на цензуру»:
 *  - ID известен FckCensorData ([FckCensorStore.isKnownCensored]),
 *  - в `version` есть «цензур»,
 *  - ID есть в reports.json ym-liberty.
 * (`contentWarning == "explicit"` — НЕ признак цензуры: так Яндекс помечает
 * треки С матом, т.е. заведомо нецензурные.)
 * Плюс [FckCensorSettings.aggressive]: источники пробуются для треков без
 * сигналов цензуры, но только русскоязычных (кириллица) — Яндекс не цензурит
 * иностранную музыку, и подмена там лишь ухудшала качество.
 *
 * Контексты регистрируются из PlaybackManager (playTrack / addToUpNext /
 * refreshRestoredTrackMetadata). Резолв: [UncensorSources.searchAny] → матчинг
 * [YtmMatcher.pickBest] → [UncensorSources.streamAny] → TrackStreamMeta
 * с encrypted=false (обход AES-CTR). Кэш: мета 4 ч, неудача 30 мин.
 */
object YtmFallback {

    @kotlin.concurrent.Volatile
    var enabled: Boolean = true

    /** Колбэк об успешной замене (UI: список расцензурированных треков). */
    @kotlin.concurrent.Volatile
    var onReplacement: ((String) -> Unit)? = null

    // ---- ручной выбор источника (меню трека) ----

    /** Значение оверрайда: всегда играть оригинал Яндекса (без замен). */
    const val ORIGINAL_OVERRIDE = "orig"

    /** Значение оверрайда: агрессивно расцензурировать всё (приоритет маркеру «без цензуры»). */
    const val AGGRESSIVE_OVERRIDE = "aggr"

    /** Значение оверрайда: для трека Deezer играть его версию с Deezer. */
    const val DZ_ORIGINAL_OVERRIDE = "dzorig"

    /** sourceId полного потока Deezer (не videoId — в блоклист мёртвых не заносится). */
    const val DZ_FULL_SOURCE_ID = "dzfull"

    /** sourceId прямого потока YouTube Music (каталог ytm:). */
    const val YTM_DIRECT_SOURCE_ID = "ytmdirect"

    /** trackId → videoId внешнего источника или [ORIGINAL_OVERRIDE]/[AGGRESSIVE_OVERRIDE]/[DZ_ORIGINAL_OVERRIDE]. */
    private val overrides = PortableConcurrentMap<String, String>()

    /**
     * Текущий оверрайд для трека (null = авто). Учитываются алиасы id.
     * Выбор источника — строго поканально (по треку), скоупы не поддерживаются.
     */
    internal fun trackAliases(trackId: String): List<String> {
        val clean = trackId.removePrefix("local:")
        val numericBase = clean.substringBefore(':')
            .takeIf { it.isNotEmpty() && it.all(Char::isDigit) }
        return listOfNotNull(
            trackId.takeIf { it.isNotBlank() },
            clean.takeIf { it.isNotBlank() },
            numericBase,
        ).distinct()
    }

    private fun canonicalOverrideKey(trackId: String): String = trackAliases(trackId).last()

    fun getOverride(trackId: String): String? {
        for (key in trackAliases(trackId)) overrides[key]?.let { return it }
        return null
    }

    /** Касается ли изменение оверрайда [changedKey] данного трека (для мгновенного перезапуска). */
    fun scopeAffects(changedKey: String, trackId: String): Boolean =
        trackAliases(changedKey).any { it in trackAliases(trackId) }

    /** Слушатель изменений оверрайдов (персистентность — на стороне shared). */
    @kotlin.concurrent.Volatile
    var onOverrideChanged: ((trackId: String, value: String?) -> Unit)? = null

    /** Треки, для которых следующий resolve — оригинал Яндекса (один раз, после сбоя замены). */
    private val bypassOnceIds = PortableConcurrentSet<String>()

    /** Дать следующей попытке сыграть оригинал Яндекса, минуя все замены (один раз). */
    fun bypassOnce(trackId: String) {
        // Ручной выбор и заведомо цензурный трек никогда не переводим на
        // оригинал: сетевой сбой источника не является согласием на цензуру.
        if (hasManualUncensorOverride(trackId) || isKnownCensoredTrack(trackId)) {
            CoreLogger.d("YtmFallback", "Bypass оригинала запрещён для $trackId")
            return
        }
        bypassOnceIds.addAll(trackAliases(trackId))
    }

    internal fun hasPendingBypass(trackId: String): Boolean =
        trackAliases(trackId).any { it in bypassOnceIds }

    /** Участвовал ли трек в подмене (оверрайд или успешный авто-резолв). */
    fun isReplaced(trackId: String): Boolean {
        if (getOverride(trackId) != null) return true
        val clean = trackId.removePrefix("local:")
        if (getOverride(clean) != null) return true
        if (matchCache[trackId]?.first != null) return true
        if (matchCache[clean]?.first != null) return true
        return false
    }

    /** Установить/снять оверрайд источника (null = авто). */
    fun setOverride(trackId: String, value: String?) {
        val aliases = trackAliases(trackId)
        if (value == null) {
            aliases.forEach { overrides.remove(it) }
        } else {
            // Одна каноническая запись на все представления одного numeric ID.
            // Старый алиас с albumId не должен перекрывать свежий выбор.
            aliases.dropLast(1).forEach { overrides.remove(it) }
            overrides[canonicalOverrideKey(trackId)] = value
        }
        // Выбор пользователя отменяет блоклист мёртвых источников:
        // свежий выбор — свежая попытка со всеми кандидатами.
        aliases.forEach { failedSourceIds.remove(it) }
        onOverrideChanged?.invoke(canonicalOverrideKey(trackId), value)
    }

    /** Снимок оверрайдов для сохранения. */
    fun overrideSnapshot(): Map<String, String> = overrides.snapshot()

    /**
     * Выбран ли пользователем НЕцензурный источник для трека
     * (конкретный videoId или агрессивный режим; «orig» не считается).
     * Для таких треков оригинал Яндекса играть нельзя — только выбранный
     * источник, даже если он временно недоступен.
     */
    fun hasManualUncensorOverride(trackId: String): Boolean {
        val ov = getOverride(trackId) ?: return false
        return ov != ORIGINAL_OVERRIDE
    }

    /**
     * Заведомо цензурный ли трек (по зарегистрированному контексту).
     * Для таких при сбое замены откат на оригинал запрещён — оригинал
     * и есть цензура. Агрессивные подмены НЕцензурных треков сюда не входят
     * (им оригинал можно).
     */
    fun isKnownCensoredTrack(trackId: String): Boolean =
        contextFor(trackId)?.censored == true ||
            DeezerClient.isDeezerTrackId(trackId) ||
            YtmCatalog.isYtmTrackId(trackId) ||
            // Оракул Deezer подтвердил цензуру — на оригинал не откатываемся
            oracleCensoredIds.contains(trackId) ||
            (contextFor(trackId)?.let { isArtistCensored(it.artists) } == true &&
                contextFor(trackId)?.explicitMarked != true)

    /** Массовая загрузка сохранённых оверрайдов (при старте приложения).
     *  Ключи скоуп-оверрайдов старых версий (album:/artist:) игнорируются.
     *  `fckcensor-exact` из отменённой biography-fix тоже пропускаем: в прежнем
     *  резолвере это не videoId, иначе такой трек навсегда остался бы без потока. */
    fun loadOverrides(saved: Map<String, String>) {
        if (saved.isEmpty()) return
        saved.filterKeys { !it.startsWith("album:") && !it.startsWith("artist:") }
            .filterValues { it != "fckcensor-exact" }
            .forEach { (key, value) -> overrides[canonicalOverrideKey(key)] = value }
    }

    /**
     * Кандидаты-альтернативы для ручного выбора (меню трека).
     * Длительность не фильтруем — показываем всё, что похоже по названию/артисту.
     *
     * Варианты запроса выполняются параллельно: последовательный проход раньше
     * мог держать диалог пустым почти минуту. [onPartialResults] получает уже
     * найденные совпадения, а общий бюджет не даёт зависнуть всему поиску.
     */
    suspend fun listAlternatives(
        trackId: String,
        info: FullTrackInfo?,
        onPartialResults: (List<YtmMatcher.Candidate>) -> Unit = {},
    ): List<YtmMatcher.Candidate> {
        val ctx = contextFor(trackId) ?: (info?.let {
            TrackContext(
                title = it.title,
                version = it.version,
                artists = it.artists.map { a -> a.name }.filter { n -> n.isNotBlank() },
                durationMs = it.durationMs,
                censored = false,
            )
        }) ?: return emptyList()
        if (ctx.title.isBlank()) return emptyList()

        val merged = LinkedHashMap<String, YtmMatcher.Candidate>()
        val mergeMutex = Mutex()
        suspend fun rankedSnapshot(): List<YtmMatcher.Candidate> =
            YtmMatcher.pickRanked(ctx.title, ctx.artists, 0, merged.values.toList(), strictOnly = false)

        withTimeoutOrNull(ALTERNATIVES_TOTAL_TIMEOUT_MS) {
            supervisorScope {
                buildQueries(ctx).distinct().map { query ->
                    async {
                        val found = try {
                            UncensorSources.searchAny(query)
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Exception) {
                            emptyList()
                        }
                        val partial = mergeMutex.withLock {
                            for (candidate in found) merged.putIfAbsent(candidate.videoId, candidate)
                            rankedSnapshot()
                        }
                        onPartialResults(partial)
                    }
                }.awaitAll()
            }
        }
        return mergeMutex.withLock { rankedSnapshot() }
    }

    private const val ALTERNATIVES_TOTAL_TIMEOUT_MS = 16_000L

    // ---- контексты треков ----

    data class TrackContext(
        val title: String,
        val version: String?,
        val artists: List<String>,
        val durationMs: Long,
        val censored: Boolean,
        val albumId: Long? = null,
        val artistIds: List<Long> = emptyList(),
        /** Яндекс сам пометил трек explicit (contentWarning == "explicit") —
         *  значит аудио Яндекса заведомо НЕ цензурное, оракул не нужен. */
        val explicitMarked: Boolean = false,
    )

    private val contexts = PortableConcurrentMap<String, TrackContext>()

    fun registerTrack(trackId: String, info: FullTrackInfo?) {
        if (info == null || info.title.isBlank()) return
        val realId = info.realId ?: info.id.substringBefore(':')
        val version = info.version
        // ВАЖНО: contentWarning == "explicit" НЕ является признаком цензуры —
        // в Яндексе «explicit» помечает трек С матом, т.е. заведомо
        // нецензурный. Раньше эта пометка ошибочно считалась цензурой, и
        // все explicit-треки (почти вся зарубежная музыка) улетали на
        // внешние источники с худшим качеством вместо оригинала Яндекса.
        val censored = DeezerClient.isDeezerTrackId(trackId) ||
            DeezerClient.isDeezerTrackId(info.id) ||
            FckCensorStore.isKnownCensored(realId) ||
            (version != null && version.contains("цензур", ignoreCase = true)) ||
            (realId.toLongOrNull()?.let { YmLibertyStore.isReportedCensored(it) } == true) ||
            // Само ПРИСУТСТВИЕ трека в базе расцензуренных ym-liberty — тоже
            // сигнал цензуры: такие треки идут в автоподбор сразу, а точная
            // замена по ID сработает первым шагом резолва (приоритет каталогов).
            (realId.toLongOrNull()?.let { YmLibertyStore.containsLoaded(it) } == true)
        // Исполнитель с доказанной цензурой запоминается: его ОСТАЛЬНЫЕ треки
        // Яндекс цензурит тем же молчаливым способом — оракул для каждого
        // следующего трека не нужен (и название латиницей уже не помеха).
        if (censored) markArtistCensored(info.artists.map { it.name }.filter { it.isNotBlank() })
        val ctx = TrackContext(
            title = info.title,
            version = version,
            artists = info.artists.map { it.name }.filter { it.isNotBlank() },
            durationMs = info.durationMs,
            censored = censored,
            albumId = info.albums.firstOrNull()?.id?.takeIf { it > 0L },
            artistIds = info.artists.map { it.id }.filter { it > 0L },
            explicitMarked = info.contentWarning == "explicit",
        )
        contexts[trackId] = ctx
        contexts[info.id] = ctx
        realId.toLongOrNull()?.let { contexts[it.toString()] = ctx }
    }

    /** Название и исполнители зарегистрированного трека (для восстановления
     *  удалённых треков и прочих фолбэков, где нужен запрос поиска). */
    fun titleAndArtistsOf(trackId: String): Pair<String, String>? {
        val c = contextFor(trackId) ?: return null
        return c.title to c.artists.joinToString(", ")
    }

    private fun contextFor(trackId: String): TrackContext? {
        contexts[trackId]?.let { return it }
        val clean = trackId.removePrefix("local:")
        contexts[clean]?.let { return it }
        contexts[clean.substringBefore(':')]?.let { return it }
        return null
    }

    // ---- кэш ----

    /** null-значение = негативный результат (источники не справились). */
    private val matchCache = PortableConcurrentMap<String, Pair<TrackStreamMeta?, Long>>()
    private val resolveLocks = PortableConcurrentMap<String, Mutex>()

    /**
     * Мёртвые источники по треку: videoId, чей поток отказал во время
     * воспроизведения. Без этого перерезолв после сбоя выбирал ТОТ ЖЕ
     * videoId (кэш матча инвалидирован, но поиск даёт прежний рейтинг) —
     * трек снова падал на той же мёртвой ссылке, и плеер уходил на
     * следующий. Блоклист живёт до успешного резолва или смены оверрайда.
     */
    private val failedSourceIds = PortableConcurrentMap<String, PortableConcurrentSet<String>>()

    /**
     * Отметить, что текущий внешний источник трека умер при воспроизведении.
     * Следующий резолв выберет ДРУГОГО кандидата из рейтинга.
     */
    fun noteSourceFailure(trackId: String) {
        val meta = matchCache[trackId]?.first ?: return
        val src = meta.sourceId ?: return
        // Источники Deezer — не кандидаты внешнего рейтинга, блоклист их не касается
        if (src == DZ_ORIGINAL_OVERRIDE || src == DZ_FULL_SOURCE_ID || src == YTM_DIRECT_SOURCE_ID) return
        failedSourceIds.getOrPut(trackId) { PortableConcurrentSet() }.add(src)
        CoreLogger.d("YtmFallback", "Источник $src для $trackId помечен мёртвым, перерезолв выберет другой")
    }

    // Ссылки на потоки живут ограниченное время — кэш меты держим с запасом
    private const val MATCH_TTL_MS = 4L * 60 * 60 * 1000
    private const val MISS_TTL_MS = 30L * 60 * 1000

    // ---- персистентный кэш резолва (переживает перезапуск приложения) ----
    //
    // Повторный запуск трека после перезапуска приложения раньше заново шёл
    // в поиск по внешним источникам (секунды ожидания). Ссылки живут ~6 ч,
    // TTL кэша 4 ч — сохраняем только ПОЛОЖИТельные результаты; мёртвая
    // ссылка самолечится штатным путём (invalidate + свежий резолв).
    interface CacheStore {
        fun loadRaw(): String?
        fun saveRaw(raw: String)
    }

    @kotlin.concurrent.Volatile
    var cacheStore: CacheStore? = null

    @kotlin.concurrent.Volatile
    private var persistentCacheLoaded = false

    private val cacheJson by lazy {
        kotlinx.serialization.json.Json { ignoreUnknownKeys = true; isLenient = true }
    }

    /**
     * Старая дисковая схема хранит только незашифрованные потоки. Deezer full
     * нельзя восстанавливать без Blowfish-ключа и dzBlowfish, а старые #dz-записи
     * уже могли потерять эти поля — пропускаем их при загрузке.
     */
    internal fun isPersistentCacheKeyEligible(id: String): Boolean = "#dz" !in id

    internal fun isPersistentCacheMetaEligible(id: String, meta: TrackStreamMeta): Boolean =
        isPersistentCacheKeyEligible(id) &&
            !meta.encrypted && !meta.dzBlowfish && meta.aesKey.isEmpty() &&
            meta.sourceId != DZ_FULL_SOURCE_ID && meta.sourceId != DZ_ORIGINAL_OVERRIDE

    /** Ленивая загрузка дискового кэша при первом резолве (вызывать под локом не обязательно). */
    private fun loadPersistentCache() {
        if (persistentCacheLoaded) return
        persistentCacheLoaded = true
        val raw = runCatching { cacheStore?.loadRaw() }.getOrNull()?.takeIf { it.isNotBlank() } ?: return
        val now = currentTimeMillis()
        runCatching {
            kotlinx.serialization.json.Json.parseToJsonElement(raw).jsonArray.forEach { el ->
                val o = el.jsonObject
                val id = o["id"]?.jsonPrimitive?.content ?: return@forEach
                if (!isPersistentCacheKeyEligible(id)) return@forEach
                val url = o["url"]?.jsonPrimitive?.content ?: return@forEach
                val exp = o["exp"]?.jsonPrimitive?.longOrNull ?: return@forEach
                if (exp <= now) return@forEach
                val persistedSize = o["size"]?.jsonPrimitive?.longOrNull ?: 0L
                if (persistedSize <= 0L) return@forEach
                val meta = TrackStreamMeta(
                    directUrl = url,
                    aesKey = ByteArray(0),
                    codec = o["codec"]?.jsonPrimitive?.content ?: "mp3",
                    bitrate = o["br"]?.jsonPrimitive?.intOrNull,
                    totalSizeBytes = persistedSize,
                    encrypted = false,
                    userAgent = o["ua"]?.jsonPrimitive?.contentOrNull,
                )
                matchCache.putIfAbsent(id, meta to exp)
            }
            CoreLogger.d("YtmFallback", "Дисковый кэш резолва загружен: ${matchCache.size} записей")
        }
    }

    /** Снапшот положительных записей на диск (неудачи не персистим). */
    private fun persistCache() {
        val store = cacheStore ?: return
        val now = currentTimeMillis()
        runCatching {
            val entries = matchCache.snapshot().entries
                .filter { (id, p) ->
                    p.first?.let { meta -> isPersistentCacheMetaEligible(id, meta) } == true && p.second > now
                }
                .take(500)
            val arr = kotlinx.serialization.json.JsonArray(
                entries.map { (id, p) ->
                    val meta = p.first!!
                    kotlinx.serialization.json.buildJsonObject {
                        put("id", id)
                        put("url", meta.directUrl)
                        put("codec", meta.codec)
                        put("br", meta.bitrate ?: 0)
                        put("size", meta.totalSizeBytes)
                        meta.userAgent?.let { put("ua", it) }
                        put("exp", p.second)
                    }
                }
            )
            store.saveRaw(arr.toString())
        }
    }

    // ---- API ----

    suspend fun resolve(
        trackId: String,
        allowDeezerPreview: Boolean = true,
        fetchSize: suspend (String) -> Long?,
    ): TrackStreamMeta? {
        if (!enabled) return null
        loadPersistentCache()

        // После сбоя замены — один раз играем оригинал Яндекса. Но ручной
        // источник обрабатывается РАНЬШЕ bypass и никогда им не отменяется.
        val cleanId = trackId.removePrefix("local:")
        val bypassKey = trackAliases(trackId).firstOrNull { it in bypassOnceIds }

        // Ручной выбор источника имеет приоритет над авто-режимом.
        val ov = getOverride(trackId)
        var forceAggressive = false
        if (ov != null) {
            when (ov) {
                ORIGINAL_OVERRIDE -> return null
                AGGRESSIVE_OVERRIDE -> forceAggressive = true
                DZ_ORIGINAL_OVERRIDE -> {
                    val lock = resolveLocks.getOrPut(trackId + "#dz") { Mutex() }
                    return lock.withLock {
                        resolveDzOriginal(trackId, fetchSize, allowPreview = allowDeezerPreview)
                    }
                }
                else -> {
                    val lock = resolveLocks.getOrPut(trackId + "#ov") { Mutex() }
                    return lock.withLock {
                        resolveForcedSelection(trackId, ov, fetchSize)
                    }
                }
            }
        }

        if (bypassKey != null) {
            trackAliases(trackId).forEach { bypassOnceIds.remove(it) }
            if (ov == null && !isKnownCensoredTrack(trackId)) {
                CoreLogger.d("YtmFallback", "Bypass: один раз играем оригинал для $trackId")
                return null
            }
            CoreLogger.d("YtmFallback", "Bypass оригинала проигнорирован для $trackId")
        }

        // Треки YouTube Music (ytm:) играют через поток того же videoId:
        // сначала прямой Innertube, затем внешние резервы. Поисковый автоподбор
        // другого трека не запускается. Нет потока — честный null.
        if (YtmCatalog.isYtmTrackId(trackId)) {
            val ytmLock = resolveLocks.getOrPut("$trackId#ytm") { Mutex() }
            return ytmLock.withLock { resolveYtmDirect(trackId, fetchSize) }
        }

        // Треки Deezer — тоже только напрямую с Deezer, без внешнего подбора:
        // с аккаунтом (ARL) — полный трек, без аккаунта — 30-секундное превью.
        if (DeezerClient.isDeezerTrackId(trackId)) {
            val dzLock = resolveLocks.getOrPut("$trackId#dz") { Mutex() }
            return dzLock.withLock {
                resolveDzOriginal(trackId, fetchSize, allowPreview = allowDeezerPreview)
            }
        }

        val ctx = contextFor(trackId) ?: return null
        if (!ctx.censored) {
            // Агрессивный режим: для треков БЕЗ сигналов цензуры замена имеет
            // смысл только там, где Яндекс вообще цензурит, — в русскоязычной
            // музыке. Иностранные треки Яндекс не цензурит, и подмена лишь
            // ухудшала качество (YouTube ~128 kbps вместо оригинала Яндекса).
            // Явный выбор пользователя (forceAggressive) — без языковых гейтов.
            val aggressiveApplies = forceAggressive ||
                (FckCensorSettings.aggressive && looksRussian(ctx))
            if (!aggressiveApplies) {
                // Исполнитель уже доказанно цензурный (списки/ym-liberty/
                // прошлый вердикт оракула): Яндекс цензурит его поголовно,
                // подбор сразу, без повторных проверок и без языкового гейта.
                if (isArtistCensored(ctx.artists)) {
                    CoreLogger.i(
                        "YtmFallback",
                        "«${ctx.title}»: исполнитель ${ctx.artists.firstOrNull()} цензурится Яндексом — подбираем замену"
                    )
                } else {
                    // Оракул Deezer: Яндекс часто крутит цензуру МОЛЧА (без версии
                    // «цензурная» и без списков) — тогда автоподмена не срабатывала
                    // вообще. Ловим такие треки по расхождению меток: тот же трек
                    // на Deezer помечен explicit_lyrics, а копия в Яндексе пометки
                    // explicit не имеет → Яндекс играет зацензуренный вариант.
                    if (!dzOracleSaysCensored(ctx)) return null
                    oracleCensoredIds.add(trackId)
                    CoreLogger.i(
                        "YtmFallback",
                        "Оракул Deezer: «${ctx.title}» — вероятно цензура " +
                            "(explicit на Deezer, без пометки в Яндексе), подбираем замену"
                    )
                }
            }
        }

        val lock = resolveLocks.getOrPut(trackId) { Mutex() }
        return lock.withLock {
            val now = currentTimeMillis()
            matchCache[trackId]?.let { (cached, expiresAt) ->
                if (expiresAt > now) return@withLock cached
            }
            try {
                // 1. Точная база ym-liberty: замена строго по ID трека Яндекса,
                //    без поиска и матчинга — самый надёжный источник.
                val realId = trackId.removePrefix("local:").substringBefore(':').toLongOrNull()
                if (realId != null) {
                    val url = YmLibertyStore.lookup(realId)
                    if (url != null) {
                        val size = fetchSize(url)
                        if (size != null && size > 0L) {
                            CoreLogger.i("YtmFallback", "Замена ym-liberty для «${ctx.title}» ($realId)")
                            onReplacement?.invoke("«${ctx.title}» → YM Liberty")
                            val meta = TrackStreamMeta(
                                directUrl = url,
                                aesKey = ByteArray(0),
                                codec = "mp3",
                                bitrate = null,
                                totalSizeBytes = size,
                                encrypted = false,
                            )
                            matchCache[trackId] = meta to (now + MATCH_TTL_MS)
                            persistCache()
                            return@withLock meta
                        }
                        CoreLogger.d("YtmFallback", "ym-liberty URL недоступен для $realId, идём в поиск")
                    }
                }
                // 2. Поиск по внешним источникам. Если оракул нашёл исполнителя
                // на Deezer под другим именем (УННВ → UNNV), добавляем алиас
                // ПЕРВЫМ: заливы на YouTube подписаны международным написанием,
                // по яндекс-имени такой трек не находился вообще.
                val resolveCtx = dzAliasFor(ctx)
                    ?.let { alias -> ctx.copy(artists = listOf(alias) + ctx.artists) }
                    ?: ctx
                val result = doResolve(trackId, resolveCtx, strictOnly = !ctx.censored && !forceAggressive, fetchSize)
                matchCache[trackId] = result to (now + if (result != null) MATCH_TTL_MS else MISS_TTL_MS)
                // Блоклист мёртвых источников при успехе НЕ чистим: «лучший»
                // кандидат может быть мёртв надолго (видео удалено/геоблок),
                // а его повторный выбор при протухании ссылки снова уронит трек.
                // Чистится только сменой оверрайда, clearCaches и перезапуском.
                if (result != null) persistCache()
                result
            } catch (e: Exception) {
                if (e is CancellationException) throw e
                CoreLogger.e("YtmFallback", "Ошибка фолбэка для $trackId: ${e.message}")
                matchCache[trackId] = null to (now + MISS_TTL_MS)
                null
            }
        }
    }

    /** Сбросить кэш резолва трека (смена оверрайда, недоступность потока). */
    fun invalidate(trackId: String) {
        matchCache.remove(trackId)
        val ovPrefix = "$trackId#ov:"
        val dzPrefix = "$trackId#dz"
        matchCache.keysSnapshot()
            .filter { it.startsWith(ovPrefix) || it.startsWith(dzPrefix) }
            .forEach { matchCache.remove(it) }
        persistCache()
    }

    /**
     * Неуспешный ручной резолв не меняет выбор и не запускает автоподбор.
     * Отдельная политика позволяет проверить это регрессионным тестом без сети.
     */
    internal suspend fun resolveForcedSelection(
        trackId: String,
        videoId: String,
        fetchSize: suspend (String) -> Long?,
        streamResolve: suspend () -> TrackStreamMeta? = {
            resolveForced(trackId, videoId, fetchSize)
        },
    ): TrackStreamMeta? {
        streamResolve()?.let { return it }
        CoreLogger.i(
            "YtmFallback",
            "Принудительный источник $videoId временно недоступен для $trackId; выбор сохранён"
        )
        return null
    }

    /** Принудительный поток для выбранного пользователем кандидата. */
    private suspend fun resolveForced(
        trackId: String,
        videoId: String,
        fetchSize: suspend (String) -> Long?,
    ): TrackStreamMeta? {
        // Отдельный ключ кэша: иначе устаревший авто-резолв перебил бы
        // только что выбранный пользователем источник (кэш авто 4 ч).
        val cacheKey = "$trackId#ov:$videoId"
        val now = currentTimeMillis()
        matchCache[cacheKey]?.let { (cached, expiresAt) ->
            if (expiresAt > now && cached != null) return cached
        }
        val stream = UncensorSources.streamAny(videoId) ?: run {
            CoreLogger.d("YtmFallback", "Принудительный источник недоступен: $videoId")
            return null
        }
        val size = stream.contentLength?.takeIf { it > 0L } ?: fetchSize(stream.url) ?: 0L
        if (size <= 0L) {
            CoreLogger.d("YtmFallback", "Принудительный источник не отдал аудио-байты: $videoId")
            return null
        }
        val codec = audioContainerExtension(stream.mimeType)
        val meta = TrackStreamMeta(
            directUrl = stream.url,
            aesKey = ByteArray(0),
            codec = codec,
            bitrate = stream.bitrate,
            totalSizeBytes = size,
            encrypted = false,
            sourceId = videoId,
            userAgent = stream.userAgent,
        )
        matchCache[cacheKey] = meta to (now + MATCH_TTL_MS)
        CoreLogger.i("YtmFallback", "Принудительная замена для $trackId → $videoId")
        return meta
    }

    /**
     * «Оригинал Deezer»: при живой сессии ([DeezerGateway]) — ПОЛНЫЙ трек
     * с CDN Deezer (зашифрован BF_CBC_STRIPE, дешифруется на лету); без
     * сессии бесплатный API отдаёт только 30-секундное превью — оно играет,
     * только если [allowPreview] (явный выбор пользователя в пикере).
     * Ключ кэша включает режим, чтобы вход/выход из аккаунта не оставлял
     * устаревший вариант.
     */
    /** Расширение соответствует фактическому контейнеру, а не только кодеку Opus/AAC. */
    internal fun audioContainerExtension(mimeType: String): String {
        val mime = mimeType.lowercase()
        return when {
            "mp4" in mime -> "m4a"
            "mpeg" in mime || "mp3" in mime -> "mp3"
            "ogg" in mime -> if ("opus" in mime) "opus" else "ogg"
            "webm" in mime || "opus" in mime -> "webm"
            else -> "m4a"
        }
    }

    /** Нормализация внешнего/прямого YTM-потока в единый формат плеера. */
    internal fun directStreamMeta(stream: YtmMatcher.AudioStream, size: Long): TrackStreamMeta {
        val codec = audioContainerExtension(stream.mimeType)
        return TrackStreamMeta(
            directUrl = stream.url,
            aesKey = ByteArray(0),
            codec = codec,
            bitrate = (stream.bitrate / 1000).coerceAtLeast(1),
            totalSizeBytes = size,
            encrypted = false,
            sourceId = YTM_DIRECT_SOURCE_ID,
            userAgent = stream.userAgent,
        )
    }

    /**
     * Прямой поток YouTube Music для трека ytm:<videoId>. Отдельный ключ кэша
     * (#ytm): ссылки googlevideo живут ~6 ч, перерезолв по инвалидеции
     * возьмёт свежую. Резервы получают поток того же videoId, без поискового
     * подбора другого трека.
     */
    private suspend fun resolveYtmDirect(
        trackId: String,
        fetchSize: suspend (String) -> Long?,
    ): TrackStreamMeta? {
        val cacheKey = "$trackId#ytm"
        val now = currentTimeMillis()
        matchCache[cacheKey]?.let { (cached, expiresAt) ->
            if (expiresAt > now && cached != null) return cached
        }
        val videoId = YtmCatalog.videoIdOf(trackId) ?: return null
        // streamAny сохраняет прямой Innertube первым, а при LOGIN_REQUIRED
        // подключает Cobalt/Piped/Invidious/Archive вместо бесконечного повтора
        // одних и тех же player-запросов. Поисковый каталог здесь не меняется.
        val stream = UncensorSources.streamAny(videoId) ?: run {
            CoreLogger.d("YtmFallback", "YouTube Music и внешние резервы не отдали поток для $videoId")
            return null
        }
        val size = stream.contentLength?.takeIf { it > 0L } ?: fetchSize(stream.url) ?: 0L
        if (size <= 0L) {
            YtmCatalog.lastError = "YouTube Music: ссылка открылась, но размер аудио неизвестен"
            return null
        }
        val meta = directStreamMeta(stream, size)
        matchCache[cacheKey] = meta to (now + MATCH_TTL_MS)
        CoreLogger.i("YtmFallback", "Прямой поток YouTube Music для $trackId (${stream.mimeType}, ${stream.bitrate}bps)")
        return meta
    }

    internal suspend fun resolveDzOriginal(
        trackId: String,
        fetchSize: suspend (String) -> Long?,
        allowPreview: Boolean = true,
    ): TrackStreamMeta? {
        val loggedIn = DeezerGateway.isLoggedIn
        // У строгого скачивания отдельный ключ: закэшированное во время
        // воспроизведения превью не должно возвращаться до проверки allowPreview.
        val cacheKey = "$trackId#dz:${if (loggedIn) "full" else if (allowPreview) "prev" else "strict"}"
        val now = currentTimeMillis()
        // Проверка должна идти ДО чтения кэша: иначе превью, сохранённое
        // предыдущим воспроизведением, могло быть скачано как полный трек.
        if (!loggedIn && !allowPreview) return null
        matchCache[cacheKey]?.let { (cached, expiresAt) ->
            if (expiresAt > now && cached != null) return cached
        }
        val dzId = DeezerClient.deezerIdOf(trackId) ?: return null

        if (loggedIn) {
            DeezerGateway.getFullStream(dzId, probeSize = fetchSize)?.let { full ->
                val size = full.sizeBytes
                val meta = TrackStreamMeta(
                    directUrl = full.url,
                    aesKey = full.key,
                    codec = if (full.format == "FLAC") "flac" else "mp3",
                    bitrate = full.bitrate,
                    totalSizeBytes = size,
                    encrypted = false,
                    sourceId = DZ_FULL_SOURCE_ID,
                    dzBlowfish = true,
                )
                matchCache[cacheKey] = meta to (now + MATCH_TTL_MS)
                CoreLogger.i("YtmFallback", "Полный трек Deezer для $trackId (${full.format}, $size байт)")
                return meta
            }
            CoreLogger.d("YtmFallback", "Полный поток Deezer недоступен для $dzId: ${DeezerGateway.lastError}")
            // После входа превью нельзя молча выдавать за аккаунтный поток:
            // пользователь иначе получает ровно 30 секунд без причины сбоя.
            return null
        }

        val previewUrl = DeezerClient.getTrack(dzId)?.previewUrl ?: run {
            CoreLogger.d("YtmFallback", "Deezer не отдал превью для $dzId")
            return null
        }
        val meta = TrackStreamMeta(
            directUrl = previewUrl,
            aesKey = ByteArray(0),
            codec = "mp3",
            bitrate = 128,
            totalSizeBytes = fetchSize(previewUrl) ?: 0L,
            encrypted = false,
            sourceId = DZ_ORIGINAL_OVERRIDE,
        )
        matchCache[cacheKey] = meta to (now + MATCH_TTL_MS)
        CoreLogger.i("YtmFallback", "Оригинал Deezer для $trackId → превью 30 с")
        return meta
    }

    private suspend fun doResolve(
        trackId: String,
        ctx: TrackContext,
        strictOnly: Boolean,
        fetchSize: suspend (String) -> Long?,
    ): TrackStreamMeta? {
        // Варианты поисковых запросов: основной артист, затем все артисты
        // (помогает, когда фичеринг указан по-разному на Яндексе и YouTube)
        val queries = buildQueries(ctx)

        // Варианты запросов запускаем ПАРАЛЛЕЛЬНО (раньше — последовательно:
        // худший случай N × таймаут источников подряд), но сливаем результаты
        // строго в исходном порядке — итоговый пул кандидатов и тай-брейки
        // совпадают с прежними. При строгом совпадении остальные отменяем.
        val candidates = LinkedHashMap<String, YtmMatcher.Candidate>()
        coroutineScope {
            val searches = queries.map { q ->
                async {
                    try {
                        UncensorSources.searchAny(q)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        emptyList()
                    }
                }
            }
            for (s in searches) {
                for (c in s.await()) candidates.putIfAbsent(c.videoId, c)
                // Строгий матч уже возможен — дополнительные запросы не нужны
                if (YtmMatcher.pickRanked(
                        ctx.title, ctx.artists, ctx.durationMs, candidates.values.toList(), strictOnly = true,
                    ).isNotEmpty()
                ) {
                    searches.forEach { it.cancel() }
                    break
                }
            }
        }
        if (candidates.isEmpty()) {
            CoreLogger.d("YtmFallback", "Источники не дали кандидатов для «${queries.first()}»")
            return null
        }

        // Сначала строгий проход; для агрессивного режима — второй шанс
        // с ослабленной длительностью (название и артист всё равно совпадают)
        var ranked = YtmMatcher.pickRanked(
            ctx.title, ctx.artists, ctx.durationMs, candidates.values.toList(), strictOnly = strictOnly,
        )
        if (ranked.isEmpty() && strictOnly) {
            ranked = YtmMatcher.pickRanked(
                ctx.title, ctx.artists, ctx.durationMs, candidates.values.toList(), strictOnly = false,
            )
        }
        if (ranked.isEmpty()) {
            // Финальный fallback: только версии с маркером «без цензуры»/explicit,
            // окно длительности расширено до ±30 с (интро/аутро таких загрузок).
            ranked = YtmMatcher.pickRanked(
                ctx.title, ctx.artists, ctx.durationMs, candidates.values.toList(),
                markedOnly = true, markedLimitOverrideMs = 30_000L,
            )
            if (ranked.isNotEmpty()) {
                CoreLogger.d("YtmFallback", "«${ctx.title}»: обычные окна не сработали, взята помеченная версия (±30 с)")
            }
        }
        if (ranked.isEmpty()) {
            CoreLogger.d("YtmFallback", "Ни один из ${candidates.size} кандидатов не прошёл фильтры")
            return null
        }

        // Извлекаем поток для трёх лучших кандидатов ПАРАЛЛЕЛЬНО (раньше —
        // последовательно: худший случай 3 × 8 с), но выбираем строго в
        // порядке ранжирования: итоговый кандидат совпадает с прежним —
        // официальный аплоад может быть заблокирован, а зеркальный — работать.
        // Источники, помеченные мёртвыми во время воспроизведения,
        // выбывают из выдачи; если выбыли ВСЕ — игнорируем блоклист
        // (лучше ещё раз проверить старый, чем вообще без замены).
        val excluded = failedSourceIds[trackId]?.snapshot().orEmpty()
        val usable = if (excluded.isEmpty()) ranked else
            ranked.filter { it.videoId !in excluded }.ifEmpty { ranked }
        coroutineScope {
            val top = usable.take(3)
            val streams = top.map { cand ->
                async {
                    try {
                        UncensorSources.streamAny(cand.videoId)
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        null
                    }
                }
            }
            for ((i, s) in streams.withIndex()) {
                val stream = s.await() ?: continue
                val cand = top[i]
                val size = stream.contentLength?.takeIf { it > 0L } ?: fetchSize(stream.url) ?: 0L
                if (size <= 0L) {
                    CoreLogger.d("YtmFallback", "Кандидат ${cand.videoId} не отдал аудио-байты, пробуем следующий")
                    continue
                }
                streams.forEach { it.cancel() }
                val codec = audioContainerExtension(stream.mimeType)

                CoreLogger.i("YtmFallback", "Замена для «${ctx.title}» → ${cand.videoId} (${stream.mimeType}, ${size} байт)")
                onReplacement?.invoke("«${ctx.title}» → ${cand.videoId}")
                return@coroutineScope TrackStreamMeta(
                    directUrl = stream.url,
                    aesKey = ByteArray(0),
                    codec = codec,
                    bitrate = stream.bitrate,
                    totalSizeBytes = size,
                    encrypted = false,
                    sourceId = cand.videoId,
                    userAgent = stream.userAgent,
                )
            }
            null
        }?.let { return it }
        CoreLogger.d("YtmFallback", "Поток не получен ни для одного из кандидатов")
        return null
    }

    /**
     * Похоже ли на русскоязычный трек (кириллица в названии или артисте).
     * Цензура Яндекса — явление русскоязычного сегмента; для латиницы
     * агрессивная замена не нужна и только портит качество.
     */
    private fun looksRussian(ctx: TrackContext): Boolean {
        val hay = ctx.title + " " + ctx.artists.joinToString(" ")
        return hay.any { it in 'А'..'я' || it == 'Ё' || it == 'ё' }
    }

    // ---- Оракул цензуры через Deezer ----
    //
    // Яндекс цензурит часть русскоязычных треков МОЛЧА: ни version «цензурная»,
    // ни метки, ни записи в списках — автоподмена такие треки пропускала.
    // При этом Яндекс добросовестно маркирует explicit-оригиналы значком (!).
    // Значит, если тот же трек на Deezer помечен explicit_lyrics, а копия в
    // Яндексе пометки explicit НЕ имеет — Яндекс почти наверняка играет
    // зацензуренный вариант. Проверка — один поиск в Deezer на первом
    // воспроизведении трека, вердикт кэшируется (положительный — 7 дней,
    // отрицательный — 12 часов). Гейты, чтобы не тронуть лишнего:
    // только русскоязычные треки (Яндекс цензурит только их) и только
    // непомеченные explicit (помеченный explicit в Яндексе = заведомо
    // нецензурное аудио, оракул не нужен и сети не тратим).

    private val dzCensorOracle = PortableConcurrentMap<String, Pair<Boolean, Long>>()
    private val dzOracleLocks = PortableConcurrentMap<String, Mutex>()
    private const val DZ_ORACLE_POS_TTL_MS = 7L * 24 * 60 * 60 * 1000
    private const val DZ_ORACLE_NEG_TTL_MS = 12L * 60 * 60 * 1000

    // Исполнители с ДОКАЗАННОЙ цензурой (нормализованное имя → отметка времени):
    // источник доказательства — любой сигнал (списки, ym-liberty, версия
    // «цензурная», положительный оракул Deezer). Яндекс цензурит артиста
    // поголовно, поэтому остальные его треки идут в подбор БЕЗ опроса Deezer
    // и без языкового гейта (у FRIENDLY THUG/УННВ латинские названия).
    // explicit-пометка Яндекса по-прежнему отменяет подбор (трек не цензурный).
    private val dzCensoredArtists = PortableConcurrentMap<String, Long>()
    private const val DZ_ARTIST_TTL_MS = 30L * 24 * 60 * 60 * 1000

    /** Треки, для которых оракул Deezer вынес положительный вердикт. */
    private val oracleCensoredIds = PortableConcurrentSet<String>()

    /** Ключ оракула (артист|название|длит.) → имя исполнителя на Deezer,
     *  если оно отличается от яндекс-написания (УННВ → UNNV). Используется
     *  как дополнительный вариант в запросах замены и скоринге кандидатов. */
    private val dzArtistAliases = PortableConcurrentMap<String, String>()

    private fun markArtistCensored(artists: List<String>) {
        val first = artists.firstOrNull() ?: return
        val key = normalizeOracleText(first)
        if (key.isNotBlank()) dzCensoredArtists[key] = currentTimeMillis()
    }

    /** Исполнитель доказанно цензурный (свежая запись)? */
    internal fun isArtistCensored(artists: List<String>): Boolean {
        val first = artists.firstOrNull() ?: return false
        val key = normalizeOracleText(first)
        val ts = dzCensoredArtists[key] ?: return false
        return currentTimeMillis() - ts < DZ_ARTIST_TTL_MS
    }

    private fun dzOracleCached(key: String): Boolean? {
        val (verdict, ts) = dzCensorOracle[key] ?: return null
        val ttl = if (verdict) DZ_ORACLE_POS_TTL_MS else DZ_ORACLE_NEG_TTL_MS
        return if (currentTimeMillis() - ts < ttl) verdict else null
    }

    private suspend fun dzOracleSaysCensored(ctx: TrackContext): Boolean {
        if (ctx.explicitMarked) return false
        if (!looksRussian(ctx)) return false
        if (ctx.title.isBlank() || ctx.artists.isEmpty()) return false
        val key = "${ctx.artists.first()}|${ctx.title}|${ctx.durationMs}".lowercase()
        dzOracleCached(key)?.let { return it }
        val lock = dzOracleLocks.getOrPut(key) { Mutex() }
        return lock.withLock {
            dzOracleCached(key)?.let { return@withLock it }
            val verdict = runCatching { dzOracleQuery(ctx) }
                .onFailure { if (it is CancellationException) throw it }
                .getOrDefault(false)
            dzCensorOracle[key] = verdict to currentTimeMillis()
            if (verdict) markArtistCensored(ctx.artists)
            verdict
        }
    }

    private suspend fun dzOracleQuery(ctx: TrackContext): Boolean {
        val hits = DeezerClient.searchTracks("${ctx.artists.first()} ${ctx.title}", limit = 5)
        if (hits.any { hit -> oracleStrictMatch(hit, ctx) }) return true
        // Слабый матч: артист на Deezer записан иначе (УННВ → UNNV и т.п.).
        // Засчитываем, только если название совпало ТОЧНО, длительность
        // сошлась и такой explicit-хит ровно один (нет одноимённых треков
        // других исполнителей — иначе ложные срабатывания).
        oracleWeakMatch(hits, ctx)?.let { hit -> rememberDzAlias(ctx, hit.artistName); return true }
        // Совсем пусто — артист мешает поиску: пробуем по одному названию.
        if (hits.isEmpty()) {
            val byTitle = DeezerClient.searchTracks(ctx.title, limit = 5)
            oracleWeakMatch(byTitle, ctx)?.let { hit -> rememberDzAlias(ctx, hit.artistName); return true }
        }
        return false
    }

    private fun oracleStrictMatch(hit: DeezerClient.DeezerTrack, ctx: TrackContext): Boolean =
        hit.explicitLyrics &&
            oracleTextMatches(hit.title, ctx.title) &&
            ctx.artists.any { oracleTextMatches(it, hit.artistName) } &&
            oracleDurationMatches(hit, ctx)

    private fun oracleDurationMatches(hit: DeezerClient.DeezerTrack, ctx: TrackContext): Boolean =
        ctx.durationMs <= 0L || hit.durationSec <= 0L ||
            kotlin.math.abs(ctx.durationMs - hit.durationSec * 1000L) <= 6000L

    private fun oracleWeakMatch(hits: List<DeezerClient.DeezerTrack>, ctx: TrackContext): DeezerClient.DeezerTrack? {
        val titleNorm = normalizeOracleText(ctx.title)
        val weak = hits.filter { hit ->
            hit.explicitLyrics &&
                normalizeOracleText(hit.title) == titleNorm &&
                oracleDurationMatches(hit, ctx)
        }
        return weak.singleOrNull()
    }

    /**
     * Запоминаем, под каким именем исполнитель известен на Deezer/YouTube
     * (УННВ → UNNV): замену на YouTube искать по яндекс-имени бесполезно —
     * заливы подписаны международным написанием.
     */
    private fun rememberDzAlias(ctx: TrackContext, artistName: String) {
        val norm = normalizeOracleText(artistName)
        if (norm.isEmpty()) return
        if (ctx.artists.any { normalizeOracleText(it) == norm }) return
        dzArtistAliases["${ctx.artists.first()}|${ctx.title}|${ctx.durationMs}".lowercase()] = artistName
    }

    /** Алиас исполнителя с Deezer для этого трека (если оракул его нашёл). */
    private fun dzAliasFor(ctx: TrackContext): String? =
        dzArtistAliases["${ctx.artists.firstOrNull()}|${ctx.title}|${ctx.durationMs}".lowercase()]

    /** Строгое сравнение «тот же трек/артист»: регистр, скобки, знаки — прочь;
     *  равенство или включение одной нормализованной строки в другую. */
    internal fun oracleTextMatches(a: String, b: String): Boolean {
        val na = normalizeOracleText(a)
        val nb = normalizeOracleText(b)
        if (na.isEmpty() || nb.isEmpty()) return false
        return na == nb || na.startsWith(nb) || nb.startsWith(na)
    }

    private fun normalizeOracleText(s: String): String = s
        .lowercase()
        .replace(Regex("\\s*[(\\[][^)\\]]*[)\\]]"), " ")
        .replace(Regex("[^0-9a-zа-яё ]+"), " ")
        .replace(Regex("\\s+"), " ")
        .trim()

    private fun buildQueries(ctx: TrackContext): List<String> {
        val t = ctx.title.trim()
        val artists = ctx.artists.filter { it.isNotBlank() }
        val base = when {
            artists.isEmpty() -> listOf(t)
            artists.size == 1 -> listOf("$t ${artists[0]}")
            else -> listOf("$t ${artists[0]}", "$t ${artists.joinToString(" ")}")
        }
        // Первым запросом ищем с ПРЕФИКСОМ «без цензуры» — именно в таком виде
        // заливают расцензуренные версии на YouTube («без цензуры METOX — Биография»),
        // затем вариант с суффиксом, затем обычный запрос.
        return if (artists.isNotEmpty()) {
            listOf("без цензуры ${base.first()}", "${base.first()} без цензуры") + base
        } else {
            listOf("без цензуры $t", "$t без цензуры") + base
        }
    }

    fun clearCaches() {
        matchCache.clear()
        contexts.clear()
        failedSourceIds.clear()
        dzCensorOracle.clear()
        dzCensoredArtists.clear()
        oracleCensoredIds.clear()
        dzArtistAliases.clear()
        persistCache()
    }
}

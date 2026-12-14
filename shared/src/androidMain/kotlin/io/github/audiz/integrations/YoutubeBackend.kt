/* SPDX-License-Identifier: GPL-3.0-only
 * Adapted from Nari MusicService. Only direct audio, no video or transcoding.
 */
package io.github.audiz.integrations

import android.content.Context
import android.os.Build
import io.github.audiz.fckcensor.YoutubeEngine
import io.github.audiz.fckcensor.YoutubeFailure
import io.github.audiz.fckcensor.YtmCatalog
import io.github.audiz.fckcensor.YtmMatcher
import io.github.audiz.models.DownloadedTrackAudio
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext
import com.yausername.youtubedl_android.YoutubeDL
import com.yausername.youtubedl_android.YoutubeDLRequest
import org.json.JSONArray
import org.json.JSONObject
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.locks.ReentrantReadWriteLock

internal object YoutubeAudioFormats {
    const val selector = "bestaudio[ext=m4a][protocol^=https][vcodec=none]/" +
        "bestaudio[protocol^=https][vcodec=none]/bestaudio[vcodec=none]"

    fun mimeType(extension: String, declared: String?): String {
        declared?.takeIf { it.isNotBlank() }?.let { return it }
        return when (extension.lowercase()) {
            "webm" -> "audio/webm"
            "ogg", "oga", "opus" -> "audio/ogg"
            "mp3" -> "audio/mpeg"
            else -> "audio/mp4"
        }
    }

    fun containerType(bytes: ByteArray): String {
        if (bytes.size < 12) throw YoutubeFailure("download_failed", "Получен пустой аудиофайл")
        return when {
            String(bytes, 4, 4, Charsets.US_ASCII) == "ftyp" -> "m4a"
            String(bytes, 0, 4, Charsets.US_ASCII) == "OggS" -> "ogg"
            bytes[0] == 0x1A.toByte() && bytes[1] == 0x45.toByte() &&
                bytes[2] == 0xDF.toByte() && bytes[3] == 0xA3.toByte() -> "webm"
            String(bytes, 0, 3, Charsets.US_ASCII) == "ID3" ||
                (bytes[0] == 0xFF.toByte() && bytes[1].toInt() and 0xE0 == 0xE0) -> "mp3"
            else -> throw YoutubeFailure("format_unavailable", "YouTube вернул неподдерживаемый аудиоконтейнер")
        }
    }
}

internal class YoutubeClientRotation(
    // Default uses yt-dlp's current clients (with QuickJS when available). The explicit
    // JS-less and embeddable fallbacks avoid the previously unreliable android_vr CDN path.
    private val allClients: List<String?> = listOf(null, "web_embedded", "visionos"),
) {
    private val failedClients = java.util.concurrent.ConcurrentHashMap<String, MutableSet<String>>()
    private val activeClients = java.util.concurrent.ConcurrentHashMap<String, String>()

    private fun key(client: String?) = client ?: "default"

    fun candidates(videoId: String): List<String?> {
        val failed = failedClients[videoId].orEmpty()
        val available = allClients.filter { key(it) !in failed }
        return available.ifEmpty {
            failedClients.remove(videoId)
            allClients
        }
    }

    fun noteSuccess(videoId: String, client: String?) {
        activeClients[videoId] = key(client)
    }

    fun noteFailure(videoId: String) {
        val client = activeClients[videoId] ?: "default"
        failedClients.computeIfAbsent(videoId) {
            java.util.concurrent.ConcurrentHashMap.newKeySet()
        }.add(client)
    }
}

/** Короткий кэш именно выбранного videoId: повторный inspect/запуск не вызывает yt-dlp заново. */
internal class YoutubeStreamCache(
    private val ttlMs: Long = 10L * 60 * 1000,
    private val now: () -> Long = System::currentTimeMillis,
) {
    private data class Entry(val stream: YtmMatcher.AudioStream, val expiresAt: Long)
    private val entries = ConcurrentHashMap<String, Entry>()

    fun get(videoId: String): YtmMatcher.AudioStream? {
        val entry = entries[videoId] ?: return null
        if (entry.expiresAt <= now()) {
            entries.remove(videoId, entry)
            return null
        }
        return entry.stream
    }

    fun put(videoId: String, stream: YtmMatcher.AudioStream) {
        if (entries.size >= 64) entries.clear()
        entries[videoId] = Entry(stream, now() + ttlMs)
    }

    fun invalidate(videoId: String) {
        entries.remove(videoId)
    }
}

internal class YoutubeBackend(private val context: Context) : YoutubeEngine {
    // Каждая extractor-попытка занимает отдельный слот: гонка двух клиентов
    // не превышает прежний предел нативных процессов.
    private val slots = Semaphore(2)
    private val clientRotation = YoutubeClientRotation()
    private val streamCache = YoutubeStreamCache()
    private val searchCache = ConcurrentHashMap<String, Pair<Long, List<YtmCatalog.YtmTrack>>>()

    private val BUNDLED_VERSION = "2026.12.06"
    private val BUNDLED_SHA = "72dc239eb5d7706361f166198753981d5353ef2d44672d0a5034a57ce595b26d"
    private val QUICKJS_VERSION = "2026-06-04"
    private val quickJsHashes = mapOf(
        "arm64-v8a" to "500300b2951795d0a91bf1076ee07a735705b9398e7bc8090b08e3ca174f14d9",
        "armeabi-v7a" to "b721cee68d6b187b6eeae4382a2e85349dbb7aa9374ea0417daffcaba2d50a09",
        "x86" to "358780c24c1299c3a1d83181685ab2995c1c65ab7f6986a619693aeafcdf6ed8",
        "x86_64" to "f7eac8838fdf50b1d555a62f2282afaafdd0be22f77dca4c7b75cb151b0369d6",
    )
    private val lock = ReentrantReadWriteLock()
    @Volatile private var initialized = false
    @Volatile private var quickJsPath: String? = null
    private fun prefs(context: Context) = context.getSharedPreferences("yamsync_youtube_v1", Context.MODE_PRIVATE)
    private fun executable(context: Context) = File(context.noBackupFilesDir, "${YoutubeDL.baseName}/${YoutubeDL.ytdlpDirName}/${YoutubeDL.ytdlpBin}")

    /** Installs only the ABI shipped in this APK; a failure preserves yt-dlp's JS-less fallback. */
    private fun installQuickJs(context: Context): String? {
        val abi = Build.SUPPORTED_ABIS.firstOrNull { it in quickJsHashes } ?: return null
        val expectedSha = quickJsHashes.getValue(abi)
        val target = File(context.noBackupFilesDir, "yamsync-quickjs/qjs")
        val p = prefs(context)
        if (p.getString("quickjs", "") == QUICKJS_VERSION && target.isFile) {
            target.setExecutable(true, false)
            if (target.canExecute()) return target.absolutePath
        }
        val stage = File(target.path + ".new")
        return try {
            check(target.parentFile?.mkdirs() == true || target.parentFile?.isDirectory == true)
            context.assets.open("youtube/quickjs/$abi/qjs").use { input ->
                stage.outputStream().use { input.copyTo(it) }
            }
            val sha = MessageDigest.getInstance("SHA-256").digest(stage.readBytes())
                .joinToString("") { "%02x".format(it) }
            check(sha == expectedSha) { "Повреждён встроенный QuickJS" }
            check(stage.setExecutable(true, false) || stage.canExecute())
            Files.move(
                stage.toPath(), target.toPath(),
                StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING,
            )
            check(target.setExecutable(true, false) || target.canExecute())
            p.edit().putString("quickjs", QUICKJS_VERSION).apply()
            target.absolutePath
        } catch (_: Exception) {
            stage.delete()
            null
        }
    }

    @Synchronized private fun init(context: Context) {
        if (initialized) return
        YoutubeDL.init(context)
        val previous = File(executable(context).path + ".previous")
        if (previous.exists()) Files.move(previous.toPath(), executable(context).toPath(), StandardCopyOption.REPLACE_EXISTING)
        val p = prefs(context)
        if (p.getString("bundle", "") != BUNDLED_VERSION) {
            val manual = p.getString("version", "").orEmpty()
            if (manual <= BUNDLED_VERSION) {
                val target = executable(context)
                val stage = File(target.path + ".new")
                context.assets.open("youtube/yt-dlp").use { input -> stage.outputStream().use { input.copyTo(it) } }
                val sha = MessageDigest.getInstance("SHA-256").digest(stage.readBytes()).joinToString("") { "%02x".format(it) }
                check(sha == BUNDLED_SHA) { "Повреждён встроенный yt-dlp" }
                Files.move(stage.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
                p.edit().putString("version", BUNDLED_VERSION).apply()
            }
            p.edit().putString("bundle", BUNDLED_VERSION).apply()
        }
        quickJsPath = installQuickJs(context)
        initialized = true
    }

    override val version: String
        get() = prefs(context).getString("version", BUNDLED_VERSION) ?: BUNDLED_VERSION

    private fun execute(context: Context, request: YoutubeDLRequest, processId: String, timeout: Long = 180,
                        active: () -> Unit = {}, progress: ((Float, Long, String) -> Unit)? = null): String {
        init(context)
        lock.readLock().lock()
        val watchdog = Executors.newSingleThreadScheduledExecutor()
        val timedOut = java.util.concurrent.atomic.AtomicBoolean(false)
        try {
            request.addOption("--ignore-config").addOption("--no-plugin-dirs").addOption("--no-colors")
                .addOption("--socket-timeout", 10).addOption("--retries", 1).addOption("--extractor-retries", 1).addOption("--fragment-retries", 2)
                .addOption("--no-playlist")
            quickJsPath?.let { request.addOption("--js-runtimes", "quickjs:$it") }
            val start = System.nanoTime()
            watchdog.scheduleAtFixedRate({
                try {
                    active()
                    if (TimeUnit.NANOSECONDS.toSeconds(System.nanoTime() - start) > timeout) {
                        timedOut.set(true)
                        YoutubeDL.destroyProcessById(processId)
                    }
                } catch (_: Exception) { YoutubeDL.destroyProcessById(processId) }
            }, 1, 1, TimeUnit.SECONDS)
            active()
            return YoutubeDL.execute(request, processId, progress).out.also { active() }
        } catch (error: Exception) {
            active() // Preserve explicit cancellation instead of reporting it as a YouTube restriction.
            val (code, message) = if (timedOut.get()) "timeout" to "YouTube не ответил вовремя." else YoutubeProtocol.error(error.message.orEmpty())
            throw YoutubeFailure(code, message)
        } finally {
            watchdog.shutdownNow()
            lock.readLock().unlock()
        }
    }

    override suspend fun search(query: String): List<YtmCatalog.YtmTrack> {
        val normalized = query.trim()
        val key = normalized.lowercase()
        val now = System.currentTimeMillis()
        searchCache[key]?.let { (expiresAt, tracks) ->
            if (expiresAt > now) return tracks
            searchCache.remove(key)
        }
        val tracks = slots.withPermit {
            withContext(Dispatchers.IO) {
                val (spec, range) = YoutubeProtocol.searchSpec(normalized, 0)
                val request = YoutubeDLRequest(spec).addOption("--flat-playlist")
                    .addOption("--skip-download").addOption("--dump-single-json")
                if (spec.startsWith("ytsearch")) request.addOption("--playlist-items", "${range.first}:${range.last}")
                val job = currentCoroutineContext()
                val raw = JSONObject(execute(context, request, "search-${System.nanoTime()}", 12, { job.ensureActive() }))
                val entries = raw.optJSONArray("entries") ?: JSONArray().put(raw)
                (0 until entries.length()).mapNotNull { i ->
                    val item = entries.optJSONObject(i) ?: return@mapNotNull null
                    val track = runCatching { YoutubeProtocol.track(item) }.getOrNull() ?: return@mapNotNull null
                    if (track.optBoolean("live") || !track.optBoolean("available")) return@mapNotNull null
                    val id = track.getString("youtube_id")
                    YtmCatalog.YtmTrack(id, track.getString("title"), track.getString("artist"), null,
                        track.optLong("duration_ms") / 1000, "https://i.ytimg.com/vi/$id/hqdefault.jpg",
                        track.optString("album").takeIf { it.isNotBlank() })
                }
            }
        }
        if (tracks.isNotEmpty()) {
            if (searchCache.size >= 32) searchCache.clear()
            searchCache[key] = (now + 5L * 60 * 1000) to tracks
        }
        return tracks
    }

    override fun noteStreamFailure(videoId: String) {
        streamCache.invalidate(videoId)
        clientRotation.noteFailure(videoId)
    }

    private fun audio(video: String, client: String? = null) =
        YoutubeDLRequest(YoutubeProtocol.url(video))
            .addOption("-f", YoutubeAudioFormats.selector).addOption("--match-filters", "!is_live")
            .apply { if (client != null) addOption("--extractor-args", "youtube:player_client=$client") }

    private fun streamFromJson(result: JSONObject): YtmMatcher.AudioStream {
        val format = YoutubeProtocol.selectedAudioFormat(result)
            ?: throw YoutubeFailure("format_unavailable", "YouTube не вернул поддерживаемый прямой аудиопоток")
        val url = format.getString("url")
        val ext = format.optString("ext").lowercase().takeIf { it.isNotBlank() } ?: "m4a"
        val mime = YoutubeAudioFormats.mimeType(ext, format.optString("mime_type"))
        if (!url.startsWith("https://") || format.optBoolean("has_drm")) {
            throw YoutubeFailure("format_unavailable", "YouTube не вернул поддерживаемый прямой аудиопоток")
        }
        val size = format.optLong("filesize").takeIf { it > 0 }
            ?: format.optLong("filesize_approx").takeIf { it > 0 }
        val headers = format.optJSONObject("http_headers") ?: result.optJSONObject("http_headers")
        return YtmMatcher.AudioStream(
            url, mime, (format.optDouble("abr", 0.0) * 1000).toInt(), size,
            headers?.optString("User-Agent")?.takeIf { it.isNotBlank() },
        )
    }

    private data class StreamAttempt(
        val client: String?,
        val stream: YtmMatcher.AudioStream? = null,
        val failure: YoutubeFailure? = null,
    )

    override suspend fun stream(videoId: String): YtmMatcher.AudioStream {
        streamCache.get(videoId)?.let { return it }
        return coroutineScope {
            val candidates = clientRotation.candidates(videoId)
            val results = Channel<StreamAttempt>(capacity = candidates.size)
            val jobs = candidates.map { client ->
                async(Dispatchers.IO) {
                    try {
                        val stream = slots.withPermit {
                            val job = currentCoroutineContext()
                            val request = audio(videoId, client)
                                .addOption("--skip-download").addOption("--dump-single-json")
                            val result = JSONObject(execute(
                                context, request, "stream-${System.nanoTime()}", 22, { job.ensureActive() },
                            ))
                            streamFromJson(result)
                        }
                        results.send(StreamAttempt(client, stream = stream))
                    } catch (cancelled: CancellationException) {
                        throw cancelled
                    } catch (failure: YoutubeFailure) {
                        results.send(StreamAttempt(client, failure = failure))
                    } catch (error: Exception) {
                        val (code, message) = YoutubeProtocol.error(error.message.orEmpty())
                        results.send(StreamAttempt(client, failure = YoutubeFailure(code, message)))
                    }
                }
            }
            var lastFailure: YoutubeFailure? = null
            for (index in jobs.indices) {
                val attempt = results.receive()
                attempt.stream?.let { stream ->
                    jobs.forEach { it.cancel() }
                    clientRotation.noteSuccess(videoId, attempt.client)
                    streamCache.put(videoId, stream)
                    return@coroutineScope stream
                }
                lastFailure = attempt.failure ?: lastFailure
                if (lastFailure?.code in setOf(
                        "age_restricted", "account_required", "geo_restricted", "unavailable", "drm",
                    )
                ) {
                    jobs.forEach { it.cancel() }
                    break
                }
            }
            jobs.forEach { it.cancel() }
            throw lastFailure ?: YoutubeFailure("unavailable", "Аудиопоток YouTube недоступен")
        }
    }

    override suspend fun download(videoId: String) = slots.withPermit {
        withContext(Dispatchers.IO) {
            val job = currentCoroutineContext()
            val stage = Files.createTempDirectory(context.cacheDir.toPath(), "yamsync-yt-").toFile()
            var lastFailure: YoutubeFailure? = null
            try {
                check(stage.usableSpace > 64_000_000L) { "Не хватает места для временного файла" }
                for (client in clientRotation.candidates(videoId)) {
                    try {
                        // Расширение выбирает yt-dlp по фактическому формату: M4A больше не навязывается WebM/Opus.
                        val request = audio(videoId, client).addOption("--max-filesize", "48M")
                            .addOption("--no-continue").addOption("--no-mtime").addOption("--no-progress")
                            .addOption("-o", File(stage, "track.%(ext)s").absolutePath)
                        execute(context, request, "download-${stage.name}", 300, {
                            job.ensureActive()
                            check(stage.listFiles().orEmpty().none { it.length() > 48L * 1024 * 1024 })
                        })
                        val file = stage.listFiles().orEmpty().filter {
                            it.isFile && it.name.startsWith("track.") && !it.name.endsWith(".part")
                        }.maxByOrNull { it.length() }
                            ?: throw YoutubeFailure("download_failed", "Трек не получен")
                        if (file.length() !in 12L..(48L * 1024 * 1024)) {
                            throw YoutubeFailure("download_failed", "Трек не получен или больше 48 МБ")
                        }
                        val bytes = file.readBytes()
                        val type = YoutubeAudioFormats.containerType(bytes)
                        clientRotation.noteSuccess(videoId, client)
                        return@withContext DownloadedTrackAudio(result = bytes, type = type)
                    } catch (failure: YoutubeFailure) {
                        lastFailure = failure
                        if (failure.code in setOf("age_restricted", "account_required", "geo_restricted", "unavailable", "drm")) break
                    }
                }
                throw lastFailure ?: YoutubeFailure("unavailable", "Аудио YouTube недоступно")
            } finally {
                stage.listFiles().orEmpty().filter { it.isFile }.forEach { it.delete() }
                stage.delete()
            }
        }
    }

    override suspend fun update(channel: String): String = withContext(Dispatchers.IO) {
        init(context)
        check(lock.writeLock().tryLock()) { "Дождитесь завершения запросов и загрузок YouTube" }
        val target = executable(context)
        val previous = File(target.path + ".previous")
        try {
            val backup = File(target.path + ".backup-tmp")
            Files.copy(target.toPath(), backup.toPath(), StandardCopyOption.REPLACE_EXISTING)
            Files.move(backup.toPath(), previous.toPath(), StandardCopyOption.REPLACE_EXISTING)
            val updateChannel = when (channel.lowercase()) {
                "nightly" -> YoutubeDL.UpdateChannel.NIGHTLY
                else -> YoutubeDL.UpdateChannel.STABLE
            }
            val outcome = YoutubeDL.updateYoutubeDL(context, updateChannel)
            check(outcome != null) { "Не удалось получить версию с GitHub" }
            val version = YoutubeDL.execute(YoutubeDLRequest(emptyList()).addOption("--ignore-config").addOption("--version")).out.trim()
            check(version.matches(Regex("""\d{4}\.\d{2}\.\d{2}(?:\.\d+)?"""))) { "Неверная версия yt-dlp" }
            prefs(context).edit().putString("version", version).apply()
            previous.delete()
            version
        } catch (_: Exception) {
            if (previous.exists()) Files.move(previous.toPath(), target.toPath(), StandardCopyOption.REPLACE_EXISTING)
            throw YoutubeFailure("update_failed", "Не удалось обновить yt-dlp с GitHub; предыдущая версия сохранена")
        } finally { lock.writeLock().unlock() }
    }
}

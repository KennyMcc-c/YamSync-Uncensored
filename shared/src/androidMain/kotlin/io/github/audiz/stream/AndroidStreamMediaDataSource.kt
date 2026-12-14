package io.github.audiz.stream

import android.media.MediaDataSource
import io.github.audiz.api.MusicRepository
import io.github.audiz.api.decryptAesCtrChunk
import io.github.audiz.models.TrackStreamMeta
import kotlinx.coroutines.*
import java.io.IOException
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean
import io.github.audiz.util.AppLogger

/**
 * 🎵 Нативный Android MediaDataSource для потокового воспроизведения аудио чанками.
 *
 * Преимущества:
 * - Прямое взаимодействие с MediaPlayer без локального HTTP-сервера
 * - Мгновенный запуск воспроизведения по мере готовности первого чанка (256 КБ)
 * - Экономия мобильного трафика: при быстром перелистывании треков загружаются
 *   только фактически запрошенные плером байты, а не весь файл целиком
 * - Поддержка произвольной перемотки (seek) без ожидания выкачивания всего трека
 */
class AndroidStreamMediaDataSource(
    private val repository: MusicRepository,
    private val trackId: String,
    private val quality: String,
    private val onClosed: (AndroidStreamMediaDataSource) -> Unit = {},
    private val onMetaLoaded: ((TrackStreamMeta) -> Unit)? = null,
    private val onStreamReadFailed: () -> Unit = {},
) : MediaDataSource() {

    private val isClosed = AtomicBoolean(false)
    private val failureNotified = AtomicBoolean(false)
    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())

    @Volatile private var meta: TrackStreamMeta? = null
    @Volatile private var metaGeneration: Long = 0L
    private val metaLock = Any()

    private val chunkSize = 256 * 1024L
    private val chunkCache = ConcurrentHashMap<Long, ByteArray>()
    private val prefetchJobs = ConcurrentHashMap<Long, Job>()

    private companion object {
        const val MAX_CHUNK_ATTEMPTS = 4
    }

    private fun getOrFetchMeta(): TrackStreamMeta? {
        meta?.let { return it }
        if (isClosed.get()) return null

        synchronized(metaLock) {
            meta?.let { return it }
            if (isClosed.get()) return null

            return try {
                runBlocking(Dispatchers.IO) {
                    val fetched = repository.getTrackStreamMeta(trackId, quality)
                    meta = fetched
                    onMetaLoaded?.invoke(fetched)
                    fetched
                }
            } catch (e: Exception) {
                AppLogger.e("AndroidStreamMediaDataSource", "Ошибка получения метаданных для $trackId: ${e.message}", e)
                null
            }
        }
    }

    override fun getSize(): Long {
        if (isClosed.get()) return -1L
        return try {
            val m = getOrFetchMeta() ?: return -1L
            m.totalSizeBytes
        } catch (e: IOException) {
            throw e
        } catch (t: Throwable) {
            AppLogger.e("AndroidStreamMediaDataSource", "Ошибка getSize: ${t.message}", t)
            -1L
        }
    }

    override fun readAt(position: Long, buffer: ByteArray?, offset: Int, size: Int): Int {
        if (isClosed.get() || buffer == null) return -1
        if (size <= 0 || position < 0L || offset < 0 || offset >= buffer.size) return 0

        return try {
            val m = getOrFetchMeta() ?: if (isClosed.get()) return -1 else throw IOException("Нет данных потока")
            val totalSize = m.totalSizeBytes
            if (totalSize <= 0L) throw IOException("Неизвестный размер потока")
            if (position >= totalSize) return -1

            val bytesToRead = minOf(size.toLong(), totalSize - position).toInt()
            if (bytesToRead <= 0) return 0

            var totalCopied = 0
            var currentPos = position
            var currentOffset = offset
            var remaining = bytesToRead

            while (remaining > 0 && !isClosed.get()) {
                val chunkIndex = currentPos / chunkSize
                val offsetInChunk = (currentPos % chunkSize).toInt()
                val chunkData = getOrFetchChunk(chunkIndex) ?: break

                val available = chunkData.size - offsetInChunk
                if (available <= 0) break

                val maxBufferCanHold = buffer.size - currentOffset
                if (maxBufferCanHold <= 0) break

                val toCopy = minOf(remaining, minOf(available, maxBufferCanHold))
                if (toCopy <= 0) break

                System.arraycopy(chunkData, offsetInChunk, buffer, currentOffset, toCopy)

                totalCopied += toCopy
                currentPos += toCopy
                currentOffset += toCopy
                remaining -= toCopy

                val nextChunkIndex = chunkIndex + 1L
                val nextStart = nextChunkIndex * chunkSize
                val activeMeta = meta ?: m
                if (nextStart < activeMeta.totalSizeBytes && !chunkCache.containsKey(nextChunkIndex) && !prefetchJobs.containsKey(nextChunkIndex)) {
                    prefetchNextChunk(nextChunkIndex)
                }
            }

            when {
                totalCopied > 0 -> totalCopied
                isClosed.get() -> -1
                else -> throw IOException("Поток оборвался до конца файла ($position из $totalSize)")
            }
        } catch (e: IOException) {
            if (!isClosed.get() && failureNotified.compareAndSet(false, true)) onStreamReadFailed()
            throw e
        } catch (e: Exception) {
            if (isClosed.get()) return -1
            if (failureNotified.compareAndSet(false, true)) onStreamReadFailed()
            throw IOException("Ошибка чтения потока на позиции $position", e)
        }
    }

    /**
     * Чанк с повторами. Раньше ОДИН сетевой сбой возвращал null → readAt
     * отдавал -1 → MediaPlayer считал это концом потока → трек «доигрывал»
     * посередине и перескакивал на следующий. Теперь:
     *  1) до 4 попыток с нарастающей паузой;
     *  2) после 2-й неудачи — ПЕРЕзапрос меты (ссылки googlevideo протухают
     *     ~6 ч, замена получает свежий URL и докачивает тот же чанк);
     *  3) если всё равно не вышло — IOException (ошибка плеера → наш
     *     перезапуск трека), а НЕ мнимый EOF.
     */
    private fun getOrFetchChunk(chunkIndex: Long): ByteArray? {
        chunkCache[chunkIndex]?.let { return it }
        if (isClosed.get()) return null

        val activeJob = prefetchJobs[chunkIndex]
        if (activeJob != null && activeJob.isActive) {
            try {
                runBlocking(Dispatchers.IO) {
                    activeJob.join()
                }
            } catch (_: Exception) {}
            chunkCache[chunkIndex]?.let { return it }
        }

        if (isClosed.get()) return null

        return synchronized(this) {
            chunkCache[chunkIndex]?.let { return it }
            if (isClosed.get()) return null

            var currentMeta = meta ?: getOrFetchMeta() ?: return null
            var lastError: Exception? = null
            var attempt = 0
            while (attempt < MAX_CHUNK_ATTEMPTS && !isClosed.get()) {
                attempt++
                try {
                    return@synchronized runBlocking(Dispatchers.IO) {
                        val startByte = chunkIndex * chunkSize
                        val endByte = minOf(startByte + chunkSize - 1L, currentMeta.totalSizeBytes - 1L)
                        val enc = repository.fetchEncryptedRange(currentMeta.directUrl, startByte, endByte, currentMeta.userAgent)
                        if (enc.size.toLong() != endByte - startByte + 1L) throw IOException("Неполный ответ аудиосервера")
                        val dec = when {
                            currentMeta.dzBlowfish -> io.github.audiz.fckcensor.DzCrypto.decryptChunk(enc, currentMeta.aesKey, startByte)
                            currentMeta.encrypted -> decryptAesCtrChunk(enc, currentMeta.aesKey, startByte)
                            else -> enc
                        }
                        rememberChunk(chunkIndex, dec)
                        dec
                    }
                } catch (e: Exception) {
                    lastError = e
                    if (!isClosed.get()) {
                        AppLogger.d("AndroidStreamMediaDataSource",
                            "Чанк $chunkIndex, попытка $attempt/$MAX_CHUNK_ATTEMPTS: ${e.message}")
                    }
                    val cdnForbidden = generateSequence<Throwable>(e) { it.cause }
                        .any { it.message.orEmpty().contains("403") }
                    if ((attempt == 2 || (attempt == 1 && cdnForbidden)) && !isClosed.get()) {
                        // CDN 403 означает протухшую подпись URL: обновляем её сразу,
                        // не дожидаясь двух одинаковых неуспешных запросов.
                        // URL замены мог протухнуть — перезапрашиваем мету (свежий резолв)
                        val fresh = runCatching {
                            runBlocking(Dispatchers.IO) {
                                repository.refreshTrackStreamMeta(trackId, quality)
                            }
                        }.getOrNull()
                        if (fresh != null && fresh.directUrl.isNotBlank()) {
                            installRefreshedMeta(fresh)
                            currentMeta = fresh
                            AppLogger.d("AndroidStreamMediaDataSource", "Мета перезапрошена, новый URL для чанка $chunkIndex")
                        }
                    }
                    if (attempt < MAX_CHUNK_ATTEMPTS && !isClosed.get()) {
                        try { Thread.sleep(400L * attempt) } catch (_: InterruptedException) {}
                    }
                }
            }
            if (isClosed.get()) return null
            throw IOException("Не удалось загрузить чанк $chunkIndex для $trackId после $MAX_CHUNK_ATTEMPTS попыток", lastError)
        }
    }

    private fun installRefreshedMeta(fresh: TrackStreamMeta) {
        val old = meta
        val sameAudioLayout = old != null &&
            old.totalSizeBytes == fresh.totalSizeBytes &&
            old.codec == fresh.codec &&
            old.encrypted == fresh.encrypted &&
            old.dzBlowfish == fresh.dzBlowfish &&
            old.sourceId == fresh.sourceId &&
            old.aesKey.contentEquals(fresh.aesKey)
        if (!sameAudioLayout) {
            // Нельзя склеивать байты разных кодеков, ключей или версий трека.
            // URL может обновляться без очистки: это тот же аудиолayout.
            metaGeneration++
            chunkCache.clear()
            prefetchJobs.values.forEach { it.cancel() }
            prefetchJobs.clear()
        }
        meta = fresh
    }

    private fun prefetchNextChunk(chunkIndex: Long) {
        if (isClosed.get()) return
        val m = meta ?: return
        val requestGeneration = metaGeneration
        val job = scope.launch {
            try {
                val startByte = chunkIndex * chunkSize
                val endByte = minOf(startByte + chunkSize - 1L, m.totalSizeBytes - 1L)
                val enc = repository.fetchEncryptedRange(m.directUrl, startByte, endByte, m.userAgent)
                if (isActive && !isClosed.get() && requestGeneration == metaGeneration &&
                    enc.size.toLong() == endByte - startByte + 1L) {
                    val dec = when {
                        m.dzBlowfish -> io.github.audiz.fckcensor.DzCrypto.decryptChunk(enc, m.aesKey, startByte)
                        m.encrypted -> decryptAesCtrChunk(enc, m.aesKey, startByte)
                        else -> enc
                    }
                    // Повторная проверка после дешифровки: refresh мог произойти,
                    // пока CPU обрабатывал большой чанк.
                    if (requestGeneration == metaGeneration) rememberChunk(chunkIndex, dec)
                }
            } catch (e: Exception) {
                if (e is CancellationException) throw e
            } finally {
                prefetchJobs.remove(chunkIndex, coroutineContext[Job])
            }
        }
        prefetchJobs[chunkIndex] = job
    }

    // Keep a small window around playback. Seeking backwards fetches evicted ranges again.
    private fun rememberChunk(index: Long, data: ByteArray) {
        if (isClosed.get()) return
        chunkCache[index] = data
        if (chunkCache.size > 12) {
            for (key in chunkCache.keys) if (key !in index - 9..index + 2) chunkCache.remove(key)
        }
    }

    override fun close() {
        if (isClosed.compareAndSet(false, true)) {
            onClosed(this)
            scope.cancel()
            prefetchJobs.values.forEach { it.cancel() }
            prefetchJobs.clear()
            chunkCache.clear()
        }
    }
}

package io.github.audiz.torrent

import android.media.MediaDataSource
import io.github.audiz.fckcensor.TorrentRegistry
import io.github.audiz.util.AppLogger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import java.io.IOException
import java.util.concurrent.atomic.AtomicBoolean

/**
 * MediaDataSource, читающий аудио прямо из торрента (потоковое воспроизведение
 * «с торрента»): запрашиваемые плеером диапазоны отдаются из кусков раздачи,
 * докачка идёт последовательно в фоне. MediaPlayer видит обычный файл
 * с произвольным доступом — перемотка работает естественно.
 */
class TorrentMediaDataSource(
    private val trackId: String,
) : MediaDataSource() {

    private val isClosed = AtomicBoolean(false)

    @Volatile
    private var opened: TorrentEngine.OpenResult? = null
    private val openLock = Any()

    private fun ensureOpen(): TorrentEngine.OpenResult? {
        opened?.let { return it }
        if (isClosed.get()) return null
        synchronized(openLock) {
            opened?.let { return it }
            val entry = TorrentRegistry.get(trackId)
            val preferred = TorrentRegistry.parseVirtualId(trackId)?.second ?: entry?.fileIndex ?: -1
            val magnet = entry?.magnet ?: trackId
            val meta = runBlocking(Dispatchers.IO) {
                TorrentEngine.open(magnet, preferred)
            } ?: run {
                AppLogger.e("TorrentMediaDataSource", "Не удалось открыть торрент для $trackId")
                null
            }
            if (isClosed.get()) return null
            opened = meta
            return meta
        }
    }

    override fun getSize(): Long {
        if (isClosed.get()) throw IOException("DataSource закрыт")
        return ensureOpen()?.totalSize ?: throw IOException(
            TorrentRegistry.lastStatus ?: "Торрент не открывается (нет пиров?)"
        )
    }

    override fun readAt(position: Long, buffer: ByteArray, offset: Int, size: Int): Int {
        if (isClosed.get()) return -1
        if (size <= 0) return 0
        return try {
            // Некоторые MediaPlayer начинают readAt до/без успешного getSize.
            // Открытие должно быть идемпотентным и в этой точке тоже.
            val meta = ensureOpen() ?: throw IOException(
                TorrentRegistry.lastStatus ?: "Торрент не открывается (нет пиров?)"
            )
            val data = TorrentEngine.readAt(meta, position, size)
            if (data.isEmpty()) -1
            else {
                System.arraycopy(data, 0, buffer, offset, data.size)
                data.size
            }
        } catch (e: IOException) {
            AppLogger.e("TorrentMediaDataSource", "readAt($position): ${e.message}")
            // -1 означает нормальный EOF. Таймаут/отсутствие куска — ошибка,
            // её нельзя маскировать под корректное окончание трека.
            throw e
        } catch (e: Exception) {
            AppLogger.e("TorrentMediaDataSource", "readAt($position): ${e::class.simpleName} ${e.message}")
            throw IOException("Ошибка чтения торрента: ${e.message}", e)
        }
    }

    override fun close() {
        if (isClosed.compareAndSet(false, true)) {
            // Торрент НЕ удаляем из сессии: он продолжает качаться/раздаваться
            // фоном (пригодится для следующего трека и «Скачать с торрента»).
            opened = null
        }
    }
}

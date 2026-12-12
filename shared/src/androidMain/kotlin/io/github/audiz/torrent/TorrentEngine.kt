package io.github.audiz.torrent

import com.frostwire.jlibtorrent.Priority
import com.frostwire.jlibtorrent.SessionManager
import com.frostwire.jlibtorrent.TorrentHandle
import com.frostwire.jlibtorrent.TorrentInfo
import com.frostwire.jlibtorrent.TorrentStatus
import io.github.audiz.AppContextHolder
import io.github.audiz.fckcensor.TorrentPieceMath
import io.github.audiz.fckcensor.TorrentRegistry
import io.github.audiz.util.AppLogger
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.io.RandomAccessFile
import java.util.concurrent.ConcurrentHashMap

/**
 * Торрент-движок поверх jlibtorrent (libtorrent 2.1, frostwire AAR).
 *
 * Протокол (DHT/пиры/магниты) не блокируется РКН — работает без VPN, это
 * и есть смысл функции «с торрента». Задачи:
 *  - поднять торрент по magnet (.torrent-файлы тоже можно: magnet собираем
 *    из infohash, metadata качаем через DHT/пиры);
 *  - выбрать аудио-файл (по индексу из TorrentRegistry или самый крупный
 *    .mp3/.flac/.m4a/.ogg в раздаче);
 *  - качать СТРОГО последовательно (setSequentialDownload), чтобы плееру
 *    хватало первых кусков сразу — потоковое воспроизведение;
 *  - отдавать произвольные диапазоны байт (MediaDataSource ждёт readAt с
 *    любого смещения — перемотка работает, куски догоняются по приоритету);
 *  - по окончании файла отдавать его путь для «Скачать с торрента»
 *    (копирование в музыкальную библиотеку делает вызывающий код).
 *
 * Сессия одна на приложение, живёт пока живёт процесс. Раздача после
 * скачивания продолжается в пределах сессии (отдаём сколько смогли).
 */
object TorrentEngine {

    data class OpenResult(
        val infoHash: String,
        val fileIndex: Int,
        val fileName: String,
        val filePath: String,
        val totalSize: Long,
        val pieceLength: Int,
        /** Первый кусок, пересекающий файл (в координатах всего торрента). */
        val firstPiece: Int,
        /** Смещение файла в общем потоке торрента, байт. */
        val fileOffset: Long,
        val numPieces: Int,
    )

    private val scope = CoroutineScope(Dispatchers.IO + SupervisorJob())
    private val session = SessionManager()
    private val openMutex = Mutex()

    /** infoHash(lower) → handle: живые торренты сессии. */
    private val handles = ConcurrentHashMap<String, TorrentHandle>()

    /** infoHash:fileIndex → мета файла. В одной раздаче могут открываться разные треки. */
    private val metas = ConcurrentHashMap<String, OpenResult>()

    private fun metaKey(hash: String, fileIndex: Int): String = "$hash:$fileIndex"

    private fun anyMeta(hash: String): OpenResult? =
        metas.values.firstOrNull { it.infoHash == hash }

    @Volatile
    private var filesDir: File? = null

    internal fun dir(): File {
        filesDir?.let { return it }
        val d = File(AppContextHolder.appContext.cacheDir, "torrent").apply { mkdirs() }
        filesDir = d
        return d
    }

    private fun ensureSession() {
        if (!session.isRunning) {
            session.start()
            AppLogger.i("TorrentEngine", "libtorrent-сессия запущена (DHT enabled)")
        }
    }

    /** infoHash из magnet/реестра → нижний регистр без префиксов. */
    fun normalizeHash(magnetOrHash: String): String {
        val m = Regex("btih:([0-9a-fA-F]{40})").find(magnetOrHash)
        val raw = m?.groupValues?.get(1)
            ?: magnetOrHash.trim().removePrefix("torrent:").substringBefore(':')
        return raw.lowercase()
    }

    private fun magnetUri(magnetOrHash: String, displayName: String?): String {
        if (magnetOrHash.startsWith("magnet:")) return TorrentRegistry.withTrackers(magnetOrHash)
        return TorrentRegistry.magnetOf(magnetOrHash, displayName)
    }

    /**
     * Открыть торрент: скачать metadata (если magnet), добавить в сессию,
     * выбрать файл, настроить приоритеты. null — не вышло (нет пиров/таймаут).
     */
    suspend fun open(magnetOrHash: String, preferredFileIndex: Int = -1): OpenResult? =
        openMutex.withLock {
            ensureSession()
            val hash = normalizeHash(magnetOrHash)
            if (preferredFileIndex >= 0) {
                metas[metaKey(hash, preferredFileIndex)]?.let { return it }
            } else {
                anyMeta(hash)?.let { return it }
            }

            TorrentRegistry.lastStatus = "Подключаюсь к пирам (DHT)…"
            val bytes = runCatching {
                // 45 с на metadata — на мобильной сети первый контакт может быть долгим
                session.fetchMagnet(magnetUri(magnetOrHash, null), 45, dir())
            }.getOrElse {
                AppLogger.e("TorrentEngine", "fetchMagnet: ${it.message}", it)
                null
            } ?: run {
                TorrentRegistry.lastStatus = "Не удалось получить сведения о раздаче (нет пиров?)"
                return null
            }
            val ti = runCatching { TorrentInfo.bdecode(bytes) }.getOrNull() ?: run {
                TorrentRegistry.lastStatus = "Получены повреждённые сведения о раздаче"
                return null
            }
            // fetchMagnet уже мог добавить раздачу в сессию. Повторный
            // download безопасен для существующего handle, ошибку дубликата
            // не считаем отказом открытия.
            runCatching { session.download(ti, dir()) }
                .onFailure { AppLogger.d("TorrentEngine", "Раздача уже в сессии: ${it.message}") }

            val handle = session.find(ti)
            if (handle == null || !handle.isValid) {
                TorrentRegistry.lastStatus = "Торрент не добавился в сессию"
                return null
            }
            handles[hash] = handle

            val fs = ti.files()
            val count = fs.numFiles()
            val fileIndex = pickFileIndex(fs, count, preferredFileIndex)
            val fileName = fs.fileName(fileIndex)
            val totalSize = fs.fileSize(fileIndex)
            val pieceLength = ti.pieceLength()
            val fileOffset = fs.fileOffset(fileIndex)
            val firstPiece = (fileOffset / pieceLength).toInt()
            val numPieces = ti.numPieces()

            // Качаем только открытые файлы, остальные — игнор. Если пользователь
            // открыл другой трек той же раздачи, прежний файл не отключаем:
            // его DataSource продолжает читаться по собственной мете.
            val priorities = Array(count) { Priority.IGNORE }
            priorities[fileIndex] = Priority.SEVEN
            metas.values.filter { it.infoHash == hash && it.fileIndex in 0 until count }
                .forEach { priorities[it.fileIndex] = Priority.SEVEN }
            handle.prioritizeFiles(priorities)
            runCatching { handle.setFlags(com.frostwire.jlibtorrent.TorrentFlags.SEQUENTIAL_DOWNLOAD) }
            runCatching { handle.resume() }
            handle.setPieceDeadline(firstPiece, 0)

            val actualSavePath = runCatching { handle.savePath() }.getOrNull()
                ?.takeIf { it.isNotBlank() } ?: dir().absolutePath
            val meta = OpenResult(
                infoHash = hash,
                fileIndex = fileIndex,
                fileName = fileName,
                // Путь берём из фактического handle, а не предполагаем его:
                // libtorrent может использовать собственный save_path.
                filePath = File(actualSavePath, fs.filePath(fileIndex)).absolutePath,
                totalSize = totalSize,
                pieceLength = pieceLength,
                firstPiece = firstPiece,
                fileOffset = fileOffset,
                numPieces = numPieces,
            )
            metas[metaKey(hash, fileIndex)] = meta
            publishProgress(meta, handle, "Торрент: подготовка «$fileName»…")
            progressLoop(hash, handle, meta)
            AppLogger.i("TorrentEngine", "Открыт торрент $hash, файл #$fileIndex '$fileName' ($totalSize байт), путь ${meta.filePath}")
            meta
        }

    /** Если preferredFileIndex некорректен — самый крупный аудио-файл, иначе самый крупный файл. */
    private fun pickFileIndex(fs: com.frostwire.jlibtorrent.FileStorage, count: Int, preferred: Int): Int {
        if (preferred in 0 until count) return preferred
        var bestAudio = -1
        var bestAudioSize = -1L
        var bestAny = -1
        var bestAnySize = -1L
        for (i in 0 until count) {
            val size = fs.fileSize(i)
            if (size <= 0L) continue
            val name = fs.fileName(i).lowercase()
            if (bestAnySize < size) { bestAny = i; bestAnySize = size }
            if (io.github.audiz.fckcensor.TorrentSearch.isAudioFileName(name) && bestAudioSize < size) {
                bestAudio = i; bestAudioSize = size
            }
        }
        return if (bestAudio >= 0) bestAudio else bestAny.coerceAtLeast(0)
    }

    private fun progressLoop(hash: String, handle: TorrentHandle, meta: OpenResult) {
        scope.launch {
            while (isActive && handle.isValid) {
                val st = runCatching { handle.status() }.getOrNull() ?: break
                val value = selectedFileProgress(meta, handle)
                val speed = formatSpeed(st.downloadRate().toLong())
                val message = when {
                    value.complete -> "Торрент: файл скачан — ${meta.fileName}"
                    st.numPeers() == 0 -> "Торрент: ${value.percent}% · поиск пиров · $speed"
                    else -> "Торрент: ${value.percent}% · ${st.numPeers()} пиров · $speed"
                }
                publishProgress(meta, handle, message, st, value)
                if (value.complete) break
                delay(800)
            }
        }
    }

    private fun selectedFileProgress(
        meta: OpenResult,
        handle: TorrentHandle,
    ): TorrentPieceMath.Value = TorrentPieceMath.calculate(
        totalSize = meta.totalSize,
        fileOffset = meta.fileOffset,
        pieceLength = meta.pieceLength,
    ) { piece ->
        runCatching { handle.havePiece(piece) }.getOrDefault(false)
    }

    private fun publishProgress(
        meta: OpenResult,
        handle: TorrentHandle,
        message: String,
        status: TorrentStatus? = runCatching { handle.status() }.getOrNull(),
        value: TorrentPieceMath.Value = selectedFileProgress(meta, handle),
    ) {
        TorrentRegistry.publishProgress(
            TorrentRegistry.Progress(
                infoHash = meta.infoHash,
                fileIndex = meta.fileIndex,
                fileName = meta.fileName,
                percent = value.percent,
                downloadedBytes = value.downloadedBytes,
                totalBytes = meta.totalSize,
                peers = status?.numPeers() ?: 0,
                downloadRateBytesPerSecond = status?.downloadRate()?.toLong() ?: 0L,
                message = message,
                updatedAtMs = System.currentTimeMillis(),
            ),
        )
    }

    private fun formatSpeed(bytesPerSecond: Long): String = when {
        bytesPerSecond >= 1024L * 1024L -> "%.1f МБ/с".format(bytesPerSecond / 1048576.0)
        bytesPerSecond >= 1024L -> "%.0f КБ/с".format(bytesPerSecond / 1024.0)
        else -> "$bytesPerSecond Б/с"
    }

    /** Ждать появления куска [piece], максимум [timeoutMs]. false — не дождались. */
    fun waitPiece(hash: String, piece: Int, timeoutMs: Long = 60_000L): Boolean {
        val handle = handles[hash] ?: return false
        val deadline = System.currentTimeMillis() + timeoutMs
        while (System.currentTimeMillis() < deadline) {
            if (!handle.isValid) return false
            runCatching { handle.piecePriority(piece, Priority.SEVEN) }
            // Deadline важнее последовательного режима при перемотке: иначе
            // libtorrent продолжает качать начало, а запрошенный кусок ждёт.
            runCatching { handle.setPieceDeadline(piece, 0) }
            if (runCatching { handle.havePiece(piece) }.getOrDefault(false)) return true
            val st = runCatching { handle.status() }.getOrNull()
            if (st != null && (st.state() == TorrentStatus.State.DOWNLOADING ||
                    st.state() == TorrentStatus.State.FINISHED ||
                    st.state() == TorrentStatus.State.SEEDING ||
                    st.state() == TorrentStatus.State.CHECKING_FILES)) {
                // норм, качаем — ждём дальше
            }
            Thread.sleep(120)
        }
        return false
    }

    /**
     * Прочитать [size] байт с позиции [position] файла торрента.
     * Блокирует поток до готовности нужных кусков. IOException при таймауте.
     */
    @Throws(java.io.IOException::class)
    fun readAt(meta: OpenResult, position: Long, size: Int): ByteArray {
        val hash = meta.infoHash
        if (position < 0 || position >= meta.totalSize) return ByteArray(0)
        val end = minOf(position + size, meta.totalSize)
        val want = (end - position).toInt()
        val fileEnd = meta.fileOffset + meta.totalSize
        val lastPiece = ((fileEnd - 1) / meta.pieceLength).toInt()
        val firstNeeded = ((meta.fileOffset + position) / meta.pieceLength).toInt()
        val lastNeeded = ((meta.fileOffset + end - 1) / meta.pieceLength).toInt()

        // просим куски заранее: текущие + следующие 4 (опережающая загрузка)
        handles[hash]?.let { h ->
            for (p in firstNeeded..minOf(lastNeeded + 4, lastPiece)) {
                runCatching { h.piecePriority(p, Priority.SEVEN) }
            }
        }
        for (p in firstNeeded..lastNeeded) {
            if (!waitPiece(hash, p)) {
                val handle = handles[hash]
                val status = handle?.let { runCatching { it.status() }.getOrNull() }
                if (handle != null) {
                    publishProgress(
                        meta,
                        handle,
                        "Торрент: кусок $p не получен · ${status?.numPeers() ?: 0} пиров",
                        status,
                    )
                }
                throw java.io.IOException(
                    "Кусок $p не скачался за минуту; пиров: ${status?.numPeers() ?: 0}",
                )
            }
        }

        val file = File(meta.filePath)
        if (!file.isFile) throw java.io.IOException("Файл раздачи не найден: ${meta.filePath}")
        RandomAccessFile(file, "r").use { raf ->
            raf.seek(position)
            val buf = ByteArray(want)
            var read = 0
            while (read < want) {
                val n = raf.read(buf, read, want - read)
                if (n < 0) break
                read += n
            }
            if (read != want) {
                throw java.io.IOException(
                    "Короткое чтение раздачи: $read из $want байт, позиция $position",
                )
            }
            return buf
        }
    }

    /** Файл полностью скачан? Проверяются куски выбранного файла, а не
     *  finish-флаг всей раздачи: остальные файлы могут быть выключены. */
    fun isComplete(meta: OpenResult): Boolean {
        val handle = handles[meta.infoHash]
        if (handle == null) {
            val file = File(meta.filePath)
            return file.isFile && file.length() >= meta.totalSize
        }
        return selectedFileProgress(meta, handle).complete
    }

    /** Сколько процентов выбранного файла скачано (0..100). */
    fun progressPercent(meta: OpenResult): Int {
        val handle = handles[meta.infoHash] ?: return if (isComplete(meta)) 100 else 0
        return selectedFileProgress(meta, handle).percent
    }

    /** Отдать handle (для докачки «Скачать с торрента» уже открытого). */
    fun ensureOpen(magnetOrHash: String, preferredFileIndex: Int = -1): OpenResult? {
        val hash = normalizeHash(magnetOrHash)
        if (preferredFileIndex >= 0) {
            metas[metaKey(hash, preferredFileIndex)]?.let { return it }
        } else {
            anyMeta(hash)?.let { return it }
        }
        return runBlockingIO { open(magnetOrHash, preferredFileIndex) }
    }

    private fun <T> runBlockingIO(block: suspend () -> T): T =
        kotlinx.coroutines.runBlocking(Dispatchers.IO) { block() }

    /** Освободить торрент (при закрытии data source / очистке реестра). */
    fun release(hash: String) {
        handles.remove(hash)?.let { h ->
            runCatching { session.remove(h) }
        }
        metas.entries.removeAll { (_, meta) -> meta.infoHash == hash }
    }

    /** Удалить открытые файлы раздачи с диска и убрать задачу из сессии. */
    fun delete(hashOrMagnet: String): Boolean {
        val hash = normalizeHash(hashOrMagnet)
        val openedFiles = metas.values.filter { it.infoHash == hash }.map { File(it.filePath) }.distinct()
        if (openedFiles.isEmpty()) return false
        release(hash)
        var deleted = true
        val root = dir().canonicalFile
        for (file in openedFiles) {
            if (file.exists() && !file.delete()) deleted = false
            var parent = file.parentFile
            while (parent != null && parent.canonicalFile != root && parent.listFiles()?.isEmpty() == true) {
                parent.delete()
                parent = parent.parentFile
            }
        }
        return deleted
    }

    fun shutdown() {
        runCatching { if (session.isRunning) session.stop() }
        handles.clear()
        metas.clear()
    }
}

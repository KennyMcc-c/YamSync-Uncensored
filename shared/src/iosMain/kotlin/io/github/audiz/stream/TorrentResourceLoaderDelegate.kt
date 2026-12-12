package io.github.audiz.stream

import io.github.audiz.core.CoreLogger
import io.github.audiz.fckcensor.TorrentRegistry
import io.github.audiz.torrent.IosTorrentEngine
import io.github.audiz.torrent.IosTorrentFile
import kotlinx.cinterop.BetaInteropApi
import kotlinx.cinterop.ExperimentalForeignApi
import kotlinx.cinterop.addressOf
import kotlinx.cinterop.usePinned
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import platform.AVFoundation.AVAssetResourceLoader
import platform.AVFoundation.AVAssetResourceLoaderDelegateProtocol
import platform.AVFoundation.AVAssetResourceLoadingRequest
import platform.Foundation.NSData
import platform.Foundation.create
import platform.Foundation.NSError
import platform.Foundation.NSLock
import platform.darwin.NSObject
import kotlin.concurrent.Volatile

/** Потоковое чтение выбранного торрент-файла с поддержкой Range и перемотки. */
@OptIn(ExperimentalForeignApi::class, BetaInteropApi::class)
class TorrentResourceLoaderDelegate(
    private val trackId: String,
) : NSObject(), AVAssetResourceLoaderDelegateProtocol {
    private val scope = CoroutineScope(Dispatchers.Default + SupervisorJob())
    private val jobsLock = NSLock()
    private val activeJobs = mutableMapOf<AVAssetResourceLoadingRequest, Job>()

    @Volatile
    private var opened: IosTorrentFile? = null

    private suspend fun ensureOpen(): IosTorrentFile {
        opened?.let { return it }
        val entry = TorrentRegistry.get(trackId)
        val preferred = TorrentRegistry.parseVirtualId(trackId)?.second ?: entry?.fileIndex ?: -1
        val magnet = entry?.magnet ?: trackId
        val file = IosTorrentEngine.open(magnet, preferred)
            ?: error(TorrentRegistry.lastStatus ?: "Торрент не открывается (нет пиров?)")
        opened = file
        return file
    }

    @kotlinx.cinterop.ObjCSignatureOverride
    override fun resourceLoader(
        resourceLoader: AVAssetResourceLoader,
        shouldWaitForLoadingOfRequestedResource: AVAssetResourceLoadingRequest,
    ): Boolean {
        val request = shouldWaitForLoadingOfRequestedResource
        val job = scope.launch {
            try {
                val file = ensureOpen()
                request.contentInformationRequest?.let { info ->
                    info.contentType = contentType(file.getFileName())
                    info.contentLength = file.getTotalSize()
                    info.byteRangeAccessSupported = true
                }
                val dataRequest = request.dataRequest
                if (dataRequest == null) {
                    request.finishLoading()
                    return@launch
                }
                val totalSize = file.getTotalSize()
                if (dataRequest.currentOffset >= totalSize) {
                    request.finishLoading()
                    return@launch
                }
                val requestedEnd = if (dataRequest.requestsAllDataToEndOfResource) {
                    totalSize - 1L
                } else {
                    minOf(
                        dataRequest.requestedOffset + dataRequest.requestedLength - 1L,
                        totalSize - 1L,
                    )
                }
                var position = dataRequest.currentOffset
                val chunkSize = 256 * 1024L
                while (position <= requestedEnd && isActive) {
                    val end = minOf(position + chunkSize - 1L, requestedEnd)
                    val bytes = IosTorrentEngine.readAt(file, position, (end - position + 1L).toInt())
                    if (bytes.isEmpty()) {
                        if (position >= totalSize) break
                        error("Торрент вернул пустой диапазон до окончания файла")
                    }
                    bytes.usePinned { pinned ->
                        dataRequest.respondWithData(
                            NSData.create(bytes = pinned.addressOf(0), length = bytes.size.toULong())
                        )
                    }
                    position += bytes.size
                }
                if (isActive) request.finishLoading()
            } catch (_: CancellationException) {
                // AVFoundation отменил запрос при перемотке или смене трека.
            } catch (e: Throwable) {
                CoreLogger.e("TorrentResourceLoader", "Ошибка чтения $trackId: ${e.message}")
                TorrentRegistry.lastStatus = e.message
                request.finishLoadingWithError(
                    NSError.errorWithDomain("io.github.audiz.torrent", -2, null)
                )
            } finally {
                jobsLock.lock()
                try { activeJobs.remove(request) } finally { jobsLock.unlock() }
            }
        }
        jobsLock.lock()
        try { activeJobs[request] = job } finally { jobsLock.unlock() }
        return true
    }

    @kotlinx.cinterop.ObjCSignatureOverride
    override fun resourceLoader(
        resourceLoader: AVAssetResourceLoader,
        didCancelLoadingRequest: AVAssetResourceLoadingRequest,
    ) {
        jobsLock.lock()
        val job = try { activeJobs.remove(didCancelLoadingRequest) } finally { jobsLock.unlock() }
        job?.cancel()
    }

    fun cancelAll() {
        jobsLock.lock()
        val jobs = try {
            val current = activeJobs.values.toList()
            activeJobs.clear()
            current
        } finally { jobsLock.unlock() }
        jobs.forEach { it.cancel() }
        scope.cancel()
    }

    private fun contentType(fileName: String): String = when (fileName.substringAfterLast('.', "").lowercase()) {
        "mp3" -> "public.mp3"
        "flac" -> "org.xiph.flac"
        "wav" -> "com.microsoft.waveform-audio"
        "aac" -> "public.aac-audio"
        "m4a", "m4b", "mp4", "alac" -> "com.apple.m4a-audio"
        else -> "public.audio"
    }
}

package io.github.audiz.playlist

import io.github.audiz.download.SavedTrack
import io.github.audiz.download.TrackDownloadFailure
import io.github.audiz.download.TrackDownloadResult

data class FailedDownloadTrack(
    val trackId: String,
    val label: String,
    val reason: String,
) {
    val title: String get() = label.substringAfterLast('/')
}

data class PlaylistDownloadReport(
    val playlistTitle: String,
    val newlyDownloadedCount: Int,
    val alreadyOnDiskCount: Int,
    val failedTracks: List<FailedDownloadTrack>,
) {
    val summary: String get() = "Загружено $newlyDownloadedCount · Уже на диске $alreadyOnDiskCount · Ошибок ${failedTracks.size}"
}

internal class PlaylistDownloads {
    val paths = linkedSetOf<String>()
    private val failures = mutableListOf<FailedDownloadTrack>()
    private var existing = 0
    var saved = 0
        private set
    val failed get() = failures.size

    fun record(id: String, label: String, result: TrackDownloadResult) {
        when (result) {
            is SavedTrack -> {
                paths.add(result.path)
                saved++
                if (result.alreadyPresent) existing++
            }
            is TrackDownloadFailure -> failures.add(FailedDownloadTrack(id, label, result.message))
        }
    }

    fun report(title: String) = PlaylistDownloadReport(title, saved - existing, existing, failures.toList())
}

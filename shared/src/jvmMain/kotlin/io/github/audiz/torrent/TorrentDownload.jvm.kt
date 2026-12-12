package io.github.audiz.torrent

/** Desktop-заглушка: торрент-движок подключён только в Android-сборке. */
actual suspend fun torrentDownloadToLibrary(
    magnet: String,
    title: String,
    artist: String,
    storagePath: String,
): Boolean = false

actual suspend fun torrentDeleteDownload(magnet: String): Boolean = false

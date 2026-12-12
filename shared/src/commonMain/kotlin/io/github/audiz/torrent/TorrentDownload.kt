package io.github.audiz.torrent

/**
 * Скачать раздачу по magnet-ссылке ЦЕЛИКОМ и положить выбранный аудио-файл
 * в музыкальную библиотеку (подкаталог «Торрент»).
 *
 * Возвращает true, если файл успешно сохранён в библиотеку.
 * Android: реальный движок (jlibtorrent) — ждёт завершения скачивания
 * с прогрессом в статусной строке, затем копирует файл в хранилище.
 * Desktop/JVM: заглушка — на десктопе торрент-интеграция не подключена.
 */
expect suspend fun torrentDownloadToLibrary(
    magnet: String,
    title: String,
    artist: String,
    storagePath: String,
): Boolean

/** Удалить файлы выбранной торрент-загрузки и освободить её в движке. */
expect suspend fun torrentDeleteDownload(magnet: String): Boolean

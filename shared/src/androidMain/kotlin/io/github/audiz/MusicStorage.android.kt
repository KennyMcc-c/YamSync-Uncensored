package io.github.audiz

import android.os.Environment
import java.io.File
import java.io.FileOutputStream

private fun publicMusicDir(): File =
    File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_MUSIC), "YandexDownloader")

private fun appExternalMusicDir(): File? = runCatching {
    AppContextHolder.appContext.getExternalFilesDir(Environment.DIRECTORY_MUSIC)
        ?.let { File(it, "YandexDownloader") }
}.getOrNull()

private fun appInternalMusicDir(): File? = runCatching {
    File(AppContextHolder.appContext.filesDir, "Music/YandexDownloader")
}.getOrNull()

/** canWrite() на Android/FUSE не гарантирует open(): проверяем именно создание
 *  небольшого аудиофайла и сразу удаляем только созданный нами probe. */
private fun canCreateAudioFile(dir: File): Boolean {
    val probe = File(dir, "yamsync-write-${System.nanoTime()}.mp3")
    return try {
        if (!dir.exists() && !dir.mkdirs() && !dir.isDirectory) return false
        FileOutputStream(probe).use { it.write(0) }
        true
    } catch (_: Exception) {
        false
    } finally {
        if (probe.exists()) probe.delete()
    }
}

actual fun getDefaultMusicDir(): String {
    val public = publicMusicDir()
    if (canCreateAudioFile(public)) return public.absolutePath
    // Общая Music может запрещать File API при scoped storage. Папки самого
    // приложения доступны без MANAGE_EXTERNAL_STORAGE и без новых разрешений.
    val appExternal = appExternalMusicDir()
    if (appExternal != null && canCreateAudioFile(appExternal)) return appExternal.absolutePath
    val appInternal = appInternalMusicDir()
    if (appInternal != null && canCreateAudioFile(appInternal)) return appInternal.absolutePath
    return appExternal?.absolutePath ?: appInternal?.absolutePath ?: public.absolutePath
}

internal actual fun additionalMusicStorageDirs(): List<String> =
    listOfNotNull(publicMusicDir(), appExternalMusicDir(), appInternalMusicDir())
        // App-specific Music/YandexDownloader изначально может не существовать.
        // Старый filter молча выбрасывал оба рабочих fallback до первой записи,
        // поэтому EPERM в общей Music повторялся в той же общей Music.
        .onEach { dir -> if (!dir.exists()) runCatching { dir.mkdirs() } }
        .filter { it.isDirectory }
        .distinctBy { runCatching { it.canonicalPath }.getOrDefault(it.absolutePath) }
        .map { it.absolutePath }

actual fun saveMusicStoragePath(path: String) {
    AppContextHolder.saveStoragePath(path)
}

actual fun loadMusicStoragePath(): String? {
    return AppContextHolder.loadStoragePath()
}

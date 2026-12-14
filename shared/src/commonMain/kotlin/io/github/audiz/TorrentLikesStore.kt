package io.github.audiz

import androidx.compose.runtime.mutableStateListOf
import io.github.audiz.fckcensor.TorrentRegistry
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive

/**
 * Лайки «Торрент»: треки, исполнители и альбомы, воспроизведённые/скачанные
 * с торрента (запрос Якова: «сохранялись по лайку в отдельную вкладку Торрент»).
 *
 * Трек хранит СВОЙ id (Яндекс/Deezer/YTM) + magnet торрента: лайк остаётся
 * «настоящим» треком (играется как обычно), а связь с торрентом подхватывает
 * TorrentRegistry. Исполнители и альбомы хранят имя и magnet (может быть
 * пустым — тогда по лайку открывается поиск торрента по имени).
 */
object TorrentLikesStore {

    data class TrTrack(
        /** id исходного трека (Яндекс/Deezer/YTM) или torrent:<hash>:<idx>. */
        val trackId: String,
        val title: String,
        val artist: String,
        val magnet: String,
        val durationMs: Long = 0L,
        val coverUrl: String? = null,
    ) {
        /** Виртуальный id, если лайкнут «голый» торрент без исходного трека. */
        val effectiveTrackId: String get() = trackId
    }

    data class TrArtist(
        val name: String,
        val magnet: String = "",
    )

    data class TrAlbum(
        val title: String,
        val artist: String = "",
        val magnet: String = "",
    )

    val tracks = mutableStateListOf<TrTrack>()
    val artists = mutableStateListOf<TrArtist>()
    val albums = mutableStateListOf<TrAlbum>()

    private val json = Json { ignoreUnknownKeys = true; isLenient = true }

    @kotlin.concurrent.Volatile
    private var initialized = false

    fun init() {
        if (initialized) return
        initialized = true
        try {
            val raw = loadAppConfig(AppConfigKeys.TORRENT_LIKES) ?: return
            val root = runCatching { json.parseToJsonElement(raw).jsonObject }.getOrNull() ?: return
            tracks.addAll(root["tracks"].readList { o ->
                val id = o["id"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() } ?: return@readList null
                val magnet = o["magnet"]?.jsonPrimitive?.content.orEmpty()
                TrTrack(
                    trackId = id,
                    title = o["title"]?.jsonPrimitive?.content.orEmpty(),
                    artist = o["artist"]?.jsonPrimitive?.content.orEmpty(),
                    magnet = magnet,
                    durationMs = o["durationMs"]?.jsonPrimitive?.content?.toLongOrNull() ?: 0L,
                    coverUrl = o["cover"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() },
                )
            })
            artists.addAll(root["artists"].readList { o ->
                TrArtist(
                    name = o["name"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() } ?: return@readList null,
                    magnet = o["magnet"]?.jsonPrimitive?.content.orEmpty(),
                )
            })
            albums.addAll(root["albums"].readList { o ->
                TrAlbum(
                    title = o["title"]?.jsonPrimitive?.content?.takeIf { it.isNotBlank() } ?: return@readList null,
                    artist = o["artist"]?.jsonPrimitive?.content.orEmpty(),
                    magnet = o["magnet"]?.jsonPrimitive?.content.orEmpty(),
                )
            })
        } catch (_: Exception) {
            // повреждённое хранилище — начинаем с чистого листа
        }
    }

    fun isTrackLiked(trackId: String): Boolean = tracks.any { it.trackId == trackId }

    fun toggleTrack(track: TrTrack): Boolean {
        val idx = tracks.indexOfFirst { it.trackId == track.trackId }
        val liked: Boolean
        if (idx >= 0) {
            tracks.removeAt(idx)
            liked = false
        } else {
            tracks.add(0, track)
            liked = true
        }
        persist()
        return liked
    }

    fun toggleArtist(artist: TrArtist): Boolean {
        val idx = artists.indexOfFirst { it.name.equals(artist.name, ignoreCase = true) }
        val liked: Boolean
        if (idx >= 0) {
            artists.removeAt(idx)
            liked = false
        } else {
            artists.add(0, artist)
            liked = true
        }
        persist()
        return liked
    }

    fun toggleAlbum(album: TrAlbum): Boolean {
        val idx = albums.indexOfFirst {
            it.title.equals(album.title, ignoreCase = true) &&
                it.artist.equals(album.artist, ignoreCase = true)
        }
        val liked: Boolean
        if (idx >= 0) {
            albums.removeAt(idx)
            liked = false
        } else {
            albums.add(0, album)
            liked = true
        }
        persist()
        return liked
    }

    /** Убрать лайк по id трека. */
    fun removeTrack(trackId: String) {
        if (tracks.removeAll { it.trackId == trackId }) persist()
    }

    private inline fun <T> JsonElement?.readList(crossinline read: (JsonObject) -> T?): List<T> {
        val arr = (this as? JsonArray) ?: return emptyList()
        return arr.mapNotNull { el -> runCatching { read(el.jsonObject) }.getOrNull() }
    }

    private fun persist() {
        try {
            val root = JsonObject(
                mapOf(
                    "tracks" to JsonArray(tracks.map { t ->
                        JsonObject(
                            mapOf(
                                "id" to JsonPrimitive(t.trackId),
                                "title" to JsonPrimitive(t.title),
                                "artist" to JsonPrimitive(t.artist),
                                "magnet" to JsonPrimitive(t.magnet),
                                "durationMs" to JsonPrimitive(t.durationMs.toString()),
                                "cover" to JsonPrimitive(t.coverUrl ?: ""),
                            )
                        )
                    }),
                    "artists" to JsonArray(artists.map { a ->
                        JsonObject(
                            mapOf(
                                "name" to JsonPrimitive(a.name),
                                "magnet" to JsonPrimitive(a.magnet),
                            )
                        )
                    }),
                    "albums" to JsonArray(albums.map { a ->
                        JsonObject(
                            mapOf(
                                "title" to JsonPrimitive(a.title),
                                "artist" to JsonPrimitive(a.artist),
                                "magnet" to JsonPrimitive(a.magnet),
                            )
                        )
                    }),
                )
            )
            saveAppConfig(AppConfigKeys.TORRENT_LIKES, root.toString())
        } catch (_: Exception) {
        }
    }
}

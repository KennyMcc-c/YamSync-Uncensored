package io.github.audiz

import kotlin.test.AfterTest
import kotlin.test.BeforeTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class TorrentLikesStoreTest {
    @BeforeTest
    fun setUp() = clearStore()

    @AfterTest
    fun tearDown() = clearStore()

    @Test
    fun trackLikeTogglesWithoutCreatingDuplicates() {
        val track = TorrentLikesStore.TrTrack("42", "Track", "Artist", "magnet:?xt=urn:btih:test")
        assertTrue(TorrentLikesStore.toggleTrack(track))
        assertEquals(1, TorrentLikesStore.tracks.size)
        assertTrue(TorrentLikesStore.isTrackLiked("42"))

        assertFalse(TorrentLikesStore.toggleTrack(track))
        assertTrue(TorrentLikesStore.tracks.isEmpty())
    }

    @Test
    fun albumIdentityIncludesArtistIgnoringCase() {
        val first = TorrentLikesStore.TrAlbum("Album", "Artist")
        val same = TorrentLikesStore.TrAlbum("album", "ARTIST")
        val other = TorrentLikesStore.TrAlbum("Album", "Other")

        assertTrue(TorrentLikesStore.toggleAlbum(first))
        assertFalse(TorrentLikesStore.toggleAlbum(same))
        assertTrue(TorrentLikesStore.toggleAlbum(other))
        assertEquals(1, TorrentLikesStore.albums.size)
    }

    private fun clearStore() {
        TorrentLikesStore.tracks.clear()
        TorrentLikesStore.artists.clear()
        TorrentLikesStore.albums.clear()
    }
}

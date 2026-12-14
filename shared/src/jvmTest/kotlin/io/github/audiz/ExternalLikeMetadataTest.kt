package io.github.audiz

import io.github.audiz.models.FullAlbumInfo
import io.github.audiz.models.FullArtistInfo
import io.github.audiz.models.FullTrackInfo
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class ExternalLikeMetadataTest {

    private fun track(id: String, title: String) = FullTrackInfo(
        id = id,
        title = title,
        artists = listOf(FullArtistInfo(name = "$title artist")),
        albums = listOf(FullAlbumInfo(title = "$title album")),
        durationMs = 180_000L,
        coverUri = "$title-cover",
    )

    @Test
    fun unrelatedWaveTrackCannotReplaceExternalTrackMetadata() {
        val selected = track("ytm:abcDEF_1234", "Selected")
        val staleWave = track("123456", "ГАМОРА — Аййй")

        val result = preferredExternalLikeInfo(
            trackId = selected.id,
            trackInfo = selected,
            waveTrack = staleWave,
        )

        assertEquals(selected, result)
    }

    @Test
    fun unrelatedWaveTrackIsNotUsedAsFallback() {
        val staleWave = track("dz:123456", "Wrong")

        val result = preferredExternalLikeInfo(
            trackId = "ytm:abcDEF_1234",
            trackInfo = null,
            waveTrack = staleWave,
        )

        assertNull(result)
    }

    @Test
    fun matchingWaveTrackRemainsValidFallback() {
        val selected = track("dz:123456", "Selected")

        val result = preferredExternalLikeInfo(
            trackId = selected.id,
            trackInfo = null,
            waveTrack = selected,
        )

        assertEquals(selected, result)
    }
}

package io.github.audiz.fckcensor

import kotlinx.coroutines.runBlocking
import kotlin.test.AfterTest
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DeletedTrackRestoreTest {
    private val previousControl = FckCensorSettings.control

    @AfterTest
    fun tearDown() {
        FckCensorSettings.applyControl(previousControl)
        YmLibertyStore.resetForTests()
    }

    @Test
    fun restoresOnlyExactNumericIdFromEnabledLibertySnapshot() = runBlocking {
        FckCensorSettings.applyControl(FckCensorControl.BOTH)
        val expectedUrl = "https://cdn.example.org/tracks/107845496.mp3"
        YmLibertyStore.resetForTests(
            """{"tracks":{"107845496":"$expectedUrl","999":"https://cdn.example.org/tracks/other.mp3"}}"""
        )
        var fetchedUrl: String? = null

        val meta = DeletedTrackRestore.findRestoreMeta(
            trackId = "local:107845496:ignored-suffix",
            title = "Биография",
            artist = "Metox",
            fetchContentSize = { url -> fetchedUrl = url; 10_297_469L },
        )

        assertEquals(expectedUrl, fetchedUrl)
        assertEquals(expectedUrl, meta?.directUrl)
        assertEquals("mp3", meta?.codec)
        assertEquals(10_297_469L, meta?.totalSizeBytes)
        assertFalse(meta?.encrypted ?: true)
        assertEquals("ym-liberty:107845496", meta?.sourceId)
        assertTrue(meta?.aesKey?.isEmpty() == true)
    }

    @Test
    fun similarTitleAndUnknownOrMalformedIdsNeverRestoreAnotherTrack() = runBlocking {
        FckCensorSettings.applyControl(FckCensorControl.BOTH)
        YmLibertyStore.resetForTests(
            """{"tracks":{"107845496":"https://cdn.example.org/tracks/exact.mp3"}}"""
        )
        var fetchCalled = false

        val missing = DeletedTrackRestore.findRestoreMeta("999", "Биография", "Metox") {
            fetchCalled = true
            1L
        }
        val malformed = DeletedTrackRestore.findRestoreMeta("not-a-number", "Биография", "Metox") {
            fetchCalled = true
            1L
        }

        assertNull(missing)
        assertNull(malformed)
        assertFalse(fetchCalled)
    }

    @Test
    fun disabledLibertyDoesNotLoadOrRestore() = runBlocking {
        FckCensorSettings.applyControl(FckCensorControl.DATABASE)
        YmLibertyStore.resetForTests(
            """{"tracks":{"107845496":"https://cdn.example.org/tracks/exact.mp3"}}"""
        )
        var fetchCalled = false

        val meta = DeletedTrackRestore.findRestoreMeta("107845496") {
            fetchCalled = true
            1L
        }

        assertNull(meta)
        assertFalse(fetchCalled)
    }
}

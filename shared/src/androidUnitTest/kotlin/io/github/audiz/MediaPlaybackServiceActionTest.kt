package io.github.audiz

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class MediaPlaybackServiceActionTest {
    @Test
    fun stopForDeletionNeverRequestsProcessExit() {
        assertFalse(mediaServiceRequestsProcessExit(MediaPlaybackService.ACTION_STOP))
        assertFalse(mediaServiceRequestsProcessExit(MediaPlaybackService.ACTION_PAUSE))
        assertFalse(mediaServiceRequestsProcessExit(null))
    }

    @Test
    fun onlyExplicitCloseRequestsProcessExit() {
        assertTrue(mediaServiceRequestsProcessExit(MediaPlaybackService.ACTION_CLOSE_APP))
    }

    @Test
    fun youtubeResolverCannotBeKilledByLegacyTwelveSecondTimeout() {
        assertEquals(40_000L, playbackPrepareTimeoutMs("ytm:video-id", isTorrent = false))
        assertEquals(12_000L, playbackPrepareTimeoutMs("12345", isTorrent = false))
        assertEquals(150_000L, playbackPrepareTimeoutMs("ytm:video-id", isTorrent = true))
    }
}

package io.github.audiz.player

import io.github.audiz.models.FullTrackInfo
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PlayerRepeatModeTest {
    @Test
    fun repeatButtonCyclesQueueTrackAndOff() {
        assertEquals(RepeatMode.QUEUE, RepeatMode.OFF.next())
        assertEquals(RepeatMode.TRACK, RepeatMode.QUEUE.next())
        assertEquals(RepeatMode.OFF, RepeatMode.TRACK.next())
    }

    @Test
    fun savedRepeatModeIsValidated() {
        RepeatMode.entries.forEach { assertEquals(it, RepeatMode.fromSaved(it.name)) }
        assertEquals(RepeatMode.OFF, RepeatMode.fromSaved(null))
        assertEquals(RepeatMode.OFF, RepeatMode.fromSaved("track"))
        assertEquals(RepeatMode.OFF, RepeatMode.fromSaved("unknown"))
    }

    @Test
    fun repeatModeSurvivesManagerRecreation() {
        val manager = PlaybackQueueManager()
        val previous = manager.repeatMode
        try {
            manager.repeatMode = RepeatMode.TRACK
            assertEquals(RepeatMode.TRACK, PlaybackQueueManager().repeatMode)
        } finally {
            manager.repeatMode = previous
        }
    }

    @Test
    fun completedShuffleCycleDoesNotRestartWhenRepeatIsOff() {
        val manager = PlaybackQueueManager()
        val tracks = listOf(track("1"), track("2"), track("3"))
        tracks.forEach { manager.recordPlayedInCycle(it.id) }
        val playedBefore = manager.playedInCycleTrackIds.toSet()

        assertFalse(manager.hasUnplayedShuffleCandidate("3", tracks))
        assertEquals(playedBefore, manager.playedInCycleTrackIds)
        assertNull(manager.lastCompletedCycleTrackId)
    }

    @Test
    fun shuffleProbeFindsUnplayedTrackWithoutMutatingCycle() {
        val manager = PlaybackQueueManager()
        val tracks = listOf(track("1"), track("2"), track("3"))
        manager.recordPlayedInCycle("1")
        val playedBefore = manager.playedInCycleTrackIds.toSet()

        assertTrue(manager.hasUnplayedShuffleCandidate("1", tracks))
        assertEquals(playedBefore, manager.playedInCycleTrackIds)
    }

    private fun track(id: String) = FullTrackInfo(id = id, title = "Track $id")
}

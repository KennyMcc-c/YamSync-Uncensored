package io.github.audiz.player

import java.io.File
import kotlin.io.path.createTempDirectory
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull

class LocalTrackResolverTest {
    @Test
    fun doesNotUseAnotherArtistsDownloadWithTheSameTitle() {
        val directory = createTempDirectory().toFile()
        try {
            val file = directory.resolve("LQ/Roger Sanchez/Roger Sanchez — Lost.m4a")
            file.parentFile.mkdirs()
            file.createNewFile()
            val resolver = LocalTrackResolver { directory.absolutePath }

            assertNull(resolver.findLocalTrackFile("52334482", "The Cranberries", "Lost"))
            assertFalse(resolver.isTrackDownloaded("The Cranberries", "Lost"))
            assertNull(resolver.getDownloadedTrackPath("", "Lost"))
            assertEquals(file, resolver.getDownloadedTrackPath("Roger Sanchez", "Lost")?.let { File(it) })
            assertEquals(file, resolver.findLocalTrackFile("local:${file.absolutePath}", "", "")?.let { File(it) })
        } finally {
            directory.deleteRecursively()
        }
    }

    @Test
    fun matchesNamesAsWrittenByTheDownloader() {
        val directory = createTempDirectory().toFile()
        try {
            val file = directory.resolve("HQ/Artist _ Band, Guest/Artist _ Band, Guest — Why_.flac")
            file.parentFile.mkdirs()
            file.createNewFile()
            val resolver = LocalTrackResolver { directory.absolutePath }

            assertEquals(file, resolver.getDownloadedTrackPath("Artist / Band, Guest", "Why?")?.let { File(it) })
        } finally {
            directory.deleteRecursively()
        }
    }
}

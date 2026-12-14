package io.github.audiz.integrations

import io.github.audiz.fckcensor.YoutubeFailure
import io.github.audiz.fckcensor.YtmMatcher
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertNull
import kotlin.test.assertTrue

class YoutubeBackendPolicyTest {
    @Test
    fun formatSelectorKeepsM4aPreferenceButAcceptsOtherAudioContainers() {
        assertTrue(YoutubeAudioFormats.selector.startsWith("bestaudio[ext=m4a]"))
        assertTrue(YoutubeAudioFormats.selector.contains("bestaudio[protocol^=https][vcodec=none]"))
        assertTrue(YoutubeAudioFormats.selector.endsWith("bestaudio[vcodec=none]"))
    }

    @Test
    fun mimeTypeUsesActualContainerAndHonoursServerDeclaration() {
        assertEquals("audio/webm", YoutubeAudioFormats.mimeType("webm", null))
        assertEquals("audio/webm", YoutubeAudioFormats.mimeType("WEBM", ""))
        assertEquals("audio/ogg", YoutubeAudioFormats.mimeType("opus", null))
        assertEquals("audio/mpeg", YoutubeAudioFormats.mimeType("mp3", null))
        assertEquals("audio/mp4", YoutubeAudioFormats.mimeType("m4a", null))
        assertEquals("audio/x-custom", YoutubeAudioFormats.mimeType("webm", "audio/x-custom"))
    }

    @Test
    fun downloadedContainerIsDetectedFromSignatureNotFileName() {
        val m4a = ByteArray(32).also { "ftyp".encodeToByteArray().copyInto(it, 4) }
        val ogg = ByteArray(32).also { "OggS".encodeToByteArray().copyInto(it) }
        val webm = byteArrayOf(0x1A, 0x45, 0xDF.toByte(), 0xA3.toByte()) + ByteArray(28)
        val mp3 = ByteArray(32).also { "ID3".encodeToByteArray().copyInto(it) }

        assertEquals("m4a", YoutubeAudioFormats.containerType(m4a))
        assertEquals("ogg", YoutubeAudioFormats.containerType(ogg))
        assertEquals("webm", YoutubeAudioFormats.containerType(webm))
        assertEquals("mp3", YoutubeAudioFormats.containerType(mp3))
        assertFailsWith<YoutubeFailure> { YoutubeAudioFormats.containerType(ByteArray(32)) }
        assertFailsWith<YoutubeFailure> { YoutubeAudioFormats.containerType(ByteArray(4)) }
    }

    @Test
    fun streamFailureRotatesOnlyActiveClientAndRecoversAfterAllFailed() {
        val rotation = YoutubeClientRotation(listOf(null, "android_vr", "web_embedded"))
        val video = "dQw4w9WgXcQ"
        assertEquals(listOf(null, "android_vr", "web_embedded"), rotation.candidates(video))

        rotation.noteSuccess(video, "android_vr")
        rotation.noteFailure(video)
        assertEquals(listOf(null, "web_embedded"), rotation.candidates(video))

        rotation.noteSuccess(video, null)
        rotation.noteFailure(video)
        rotation.noteSuccess(video, "web_embedded")
        rotation.noteFailure(video)
        assertEquals(listOf(null, "android_vr", "web_embedded"), rotation.candidates(video))
    }

    @Test
    fun failureWithoutSuccessfulClientStartsWithDefault() {
        val rotation = YoutubeClientRotation()
        val video = "dQw4w9WgXcQ"
        rotation.noteFailure(video)
        assertEquals(listOf("web_embedded", "visionos"), rotation.candidates(video))
    }

    @Test
    fun botgateIsExplainedAsIpRestrictionNotQuickJsFailure() {
        val (code, message) = YoutubeProtocol.error("Sign in to confirm you're not a bot")
        assertEquals("login_required", code)
        assertTrue("IP" in message)
        assertTrue("QuickJS" in message)
    }

    @Test
    fun resolvedStreamIsReusedOnlyForSameVideoAndUntilExpiry() {
        var now = 1_000L
        val cache = YoutubeStreamCache(ttlMs = 500, now = { now })
        val video = "dQw4w9WgXcQ"
        val stream = YtmMatcher.AudioStream("https://example.test/audio", "audio/mp4", 128_000, 1234)
        cache.put(video, stream)

        assertTrue(cache.get(video) === stream)
        assertNull(cache.get("abcDEF12345"))
        now += 501
        assertNull(cache.get(video))
    }

    @Test
    fun cdnFailureInvalidatesResolvedUrl() {
        val cache = YoutubeStreamCache(now = { 1_000L })
        val video = "dQw4w9WgXcQ"
        cache.put(video, YtmMatcher.AudioStream("https://example.test/expired", "audio/mp4", 128_000, null))
        cache.invalidate(video)
        assertNull(cache.get(video))
    }
}

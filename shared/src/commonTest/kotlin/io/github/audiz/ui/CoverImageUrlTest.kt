package io.github.audiz.ui

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull

class CoverImageUrlTest {
    @Test
    fun protocolRelativeYandexCoverBecomesHttps() {
        assertEquals(
            "https://avatars.yandex.net/get-music-content/123/400x400",
            CoverImageLoader.formatCoverUrl(
                "//avatars.yandex.net/get-music-content/123/%%",
                400,
            ),
        )
    }

    @Test
    fun hostWithoutSchemeBecomesHttps() {
        assertEquals(
            "https://avatars.yandex.net/get-music-content/123/200x200",
            CoverImageLoader.formatCoverUrl(
                "avatars.yandex.net/get-music-content/123/%%",
                200,
            ),
        )
    }

    @Test
    fun readyHttpsUrlIsPreserved() {
        assertEquals(
            "https://example.com/cover/300x300",
            CoverImageLoader.formatCoverUrl("https://example.com/cover/%%", 300),
        )
    }

    @Test
    fun missingCoverReturnsNull() {
        assertNull(CoverImageLoader.formatCoverUrl(null))
        assertNull(CoverImageLoader.formatCoverUrl("  "))
    }
}

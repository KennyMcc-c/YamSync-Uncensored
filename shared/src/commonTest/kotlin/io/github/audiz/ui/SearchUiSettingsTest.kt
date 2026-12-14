package io.github.audiz.ui

import io.github.audiz.search.SearchSource
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class SearchUiSettingsTest {
    @Test
    fun sourceOrderDropsUnknownAndDuplicatesAndAppendsNewSources() {
        val restored = normalizeSearchSourceOrder(
            "DEEZER,YANDEX,DEEZER,UNKNOWN, YOUTUBE_VIDEO "
        )
        assertEquals(listOf(SearchSource.DEEZER, SearchSource.YANDEX, SearchSource.YOUTUBE_VIDEO), restored.take(3))
        assertEquals(SearchSource.entries.toSet(), restored.toSet())
        assertEquals(SearchSource.entries.size, restored.size)
    }

    @Test
    fun emptyOrInvalidOrderFallsBackToAllSources() {
        assertEquals(SearchSource.entries, normalizeSearchSourceOrder(null))
        assertEquals(SearchSource.entries, normalizeSearchSourceOrder("unknown"))
    }

    @Test
    fun hiddenSourcesIgnoreUnknownNames() {
        val hidden = normalizeHiddenSearchSources("YANDEX,unknown,YANDEX")
        assertEquals(setOf(SearchSource.YANDEX), hidden)
    }

    @Test
    fun atLeastOneSourceRemainsVisible() {
        val order = normalizeSearchSourceOrder("DEEZER,YANDEX,YOUTUBE_MUSIC,YOUTUBE_VIDEO")
        val hidden = normalizeHiddenSearchSources(SearchSource.entries.joinToString(",") { it.name }, order)
        assertFalse(SearchSource.YOUTUBE_VIDEO in hidden)
        assertEquals(SearchSource.entries.size - 1, hidden.size)
        assertTrue(order.any { it !in hidden })
    }
}

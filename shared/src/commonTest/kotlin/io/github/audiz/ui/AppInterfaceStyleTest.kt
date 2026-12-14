package io.github.audiz.ui

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class AppInterfaceStyleTest {
    @Test
    fun everyInterfaceStyleHasStablePersistedKey() {
        assertEquals(6, AppInterfaceStyle.entries.size)
        AppInterfaceStyle.entries.forEach { style ->
            assertEquals(style, AppInterfaceStyle.fromKey(style.key))
            assertTrue(style.title.isNotBlank())
            assertTrue(style.description.isNotBlank())
        }
    }

    @Test
    fun legacyStyleKeysMigrateWithoutLosingSelection() {
        assertEquals(AppInterfaceStyle.FOCUS, AppInterfaceStyle.fromKey("soft"))
        assertEquals(AppInterfaceStyle.CASSETTE, AppInterfaceStyle.fromKey("pulse"))
    }

    @Test
    fun unknownOrMissingStyleUsesOriginal() {
        assertEquals(AppInterfaceStyle.ORIGINAL, AppInterfaceStyle.fromKey(null))
        assertEquals(AppInterfaceStyle.ORIGINAL, AppInterfaceStyle.fromKey(""))
        assertEquals(AppInterfaceStyle.ORIGINAL, AppInterfaceStyle.fromKey("unknown"))
    }
}

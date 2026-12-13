package io.github.audiz.settings

import kotlin.test.Test
import kotlin.test.assertEquals

class InitialInterfaceModeTest {
    @Test
    fun newInstallsAndInvalidPreferencesUseMobile() {
        assertEquals("mobile", initialInterfaceMode(null))
        assertEquals("mobile", initialInterfaceMode("unknown"))
    }

    @Test
    fun respectsManualSelectionOnNextLaunch() {
        for (mode in listOf("mobile", "desktop", "car")) {
            assertEquals(mode, initialInterfaceMode(mode))
        }
    }
}

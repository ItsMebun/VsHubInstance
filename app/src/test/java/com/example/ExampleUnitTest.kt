package com.example

import org.junit.Assert.*
import org.junit.Test

class ExampleUnitTest {
    @Test
    fun maxOldSpaceSizeIsSafelyClamped() {
        assertEquals(256, ServerProcess.computeMaxOldSpaceMb(totalMemMb = 8192, isLowRamDevice = true))
        assertEquals(256, ServerProcess.computeMaxOldSpaceMb(totalMemMb = 1500, isLowRamDevice = false))
        assertEquals(512, ServerProcess.computeMaxOldSpaceMb(totalMemMb = 4096, isLowRamDevice = false))
        assertEquals(768, ServerProcess.computeMaxOldSpaceMb(totalMemMb = 6144, isLowRamDevice = false))
        assertEquals(768, ServerProcess.computeMaxOldSpaceMb(totalMemMb = 16384, isLowRamDevice = false))
    }

    @Test
    fun serverReadyLogMatcherRejectsArbitraryPortStrings() {
        assertFalse(ServerProcess.isServerReadyLogLine("Trying port :8080 for debug log"))
        assertTrue(ServerProcess.isServerReadyLogLine("Extension host agent listening on 8080"))
        assertTrue(ServerProcess.isServerReadyLogLine("Web UI available at http://127.0.0.1:8080"))
    }

    @Test
    fun clipboardCoercionRefusesContentUris() {
        assertTrue(ClipboardBridge.canCoerceWithoutProviderRead(hasTextMime = true, hasUri = false))
        assertFalse(ClipboardBridge.canCoerceWithoutProviderRead(hasTextMime = true, hasUri = true))
        assertFalse(ClipboardBridge.canCoerceWithoutProviderRead(hasTextMime = false, hasUri = false))
    }
}

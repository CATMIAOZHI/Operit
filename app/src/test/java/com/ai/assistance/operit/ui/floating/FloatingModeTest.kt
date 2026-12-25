package com.ai.assistance.operit.ui.floating

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class FloatingModeTest {
    @Test fun removedChatWindowModesSavedByOldVersionsOpenNothing() {
        for (mode in FloatingMode.entries) assertEquals(mode, FloatingMode.named(mode.name))
        for (name in listOf("WINDOW", "BALL", "", null)) assertNull(name, FloatingMode.named(name))
    }
}

package com.ai.assistance.operit.ui.floating

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Test

class FloatingModeTest {
    @Test fun newLaunchAndStickyRestoreAllowOnlyAssistantOcrAndResults() {
        val allowed = setOf(FloatingMode.FULLSCREEN, FloatingMode.VOICE_BALL, FloatingMode.SCREEN_OCR, FloatingMode.RESULT_DISPLAY)
        for (mode in FloatingMode.entries) {
            assertEquals(mode.name, mode in allowed, FloatingMode.canStart(requested = mode))
            assertEquals(mode.name, mode in allowed, FloatingMode.canStart(requested = null, restoring = mode))
        }
        assertFalse(FloatingMode.canStart(requested = null))
    }
}

package com.ai.assistance.operit.ui.floating

import com.ai.assistance.operit.data.model.ChatMessage
import com.ai.assistance.operit.services.core.TranscriptStructure
import com.ai.assistance.operit.services.core.TranscriptViewport
import com.ai.assistance.operit.services.core.boundedTranscriptRows
import com.ai.assistance.operit.ui.floating.ui.window.screen.FloatingMessageKey
import com.ai.assistance.operit.ui.floating.ui.window.screen.floatingTranscriptReady
import com.ai.assistance.operit.ui.floating.ui.window.screen.floatingViewportRange
import org.junit.Assert.*
import org.junit.Test

class FloatingTranscriptWindowTest {
    @Test fun floatingScreenBytecodeLoads() {
        Class.forName("com.ai.assistance.operit.ui.floating.ui.window.screen.FloatingChatWindowScreenKt",
            false, javaClass.classLoader)
    }

    @Test fun floatingPagesUseOnlyRowsVisibleInTheRequestingWindow() {
        val chat = "shared-window-chat"
        TranscriptViewport.record(chat, 500L..510L)
        val keys = sequenceOf("floating_load_older_history", FloatingMessageKey(chat, "ai", 30),
            "floating_sending:42", FloatingMessageKey("previous-chat", "user", 3000),
            FloatingMessageKey(chat, "user", 12))
        val floating = floatingViewportRange(chat, keys)
        assertEquals(12L..30L, floating)
        assertNull(floatingViewportRange(chat, sequenceOf("floating_loading_indicator")))
        assertEquals(500L..510L, TranscriptViewport.get(chat))
        val rows = (1L..600L).map { ChatMessage(timestamp = it, sender = "ai", content = "") }
        val structure = TranscriptStructure(emptyList())
        val floatPage = boundedTranscriptRows(rows, structure, false, false, floating)
        val mainPage = boundedTranscriptRows(rows, structure, false, false, TranscriptViewport.get(chat))
        assertTrue(floatPage.any { it.timestamp == 12L })
        assertTrue(mainPage.none { it.timestamp == 12L })
    }

    @Test fun coldSelectionAndChatSwitchesWaitForTheirOwnCommittedWindow() {
        assertFalse(floatingTranscriptReady(null, null, null, resolved = null))
        assertFalse(floatingTranscriptReady(null, null, null, resolved = false))
        assertFalse(floatingTranscriptReady(null, null, "saved", resolved = true))
        assertFalse(floatingTranscriptReady("old", "old", "saved", resolved = true))
        assertFalse(floatingTranscriptReady("saved", "old", "saved", resolved = true))
        assertFalse(floatingTranscriptReady("saved", null, null, resolved = true))
        assertTrue(floatingTranscriptReady("saved", "saved", null, resolved = true))
        assertTrue(floatingTranscriptReady(null, null, null, resolved = true))
    }
}

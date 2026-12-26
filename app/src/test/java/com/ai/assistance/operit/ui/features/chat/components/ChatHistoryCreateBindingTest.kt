package com.ai.assistance.operit.ui.features.chat.components

import com.ai.assistance.operit.ui.features.chat.viewmodel.ChatHistoryDisplayMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class ChatHistoryCreateBindingTest {
    @Test
    fun characterCardBindingUsesTheActiveCardName() {
        assertEquals(
            "Rainy",
            resolveCardNameForCreate(
                historyDisplayMode = ChatHistoryDisplayMode.BY_CHARACTER_CARD,
                activeCharacterCardName = "Rainy",
            ),
        )
    }

    @Test
    fun folderViewDefersCharacterCardResolutionToPreserveOpeningStatementBehavior() {
        assertNull(
            resolveCardNameForCreate(
                historyDisplayMode = ChatHistoryDisplayMode.BY_FOLDER,
                activeCharacterCardName = "Rainy",
            ),
        )
    }
}

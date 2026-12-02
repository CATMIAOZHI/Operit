package com.ai.assistance.operit.services.core

import androidx.compose.ui.text.input.TextFieldValue
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Test

class ChatComposerDraftsTest {
    private val first = TextFieldValue("first send")

    @Test
    fun competingSelectionLeavesTheEmptyDraftInItsOriginalSlot() {
        val drafts = ChatComposerDrafts()
        assertEquals("", drafts.switch(null, "B", first, adoptEmpty = false).text)
        assertNull(drafts.get("B"))
        assertSame(first, drafts.switch("B", null, TextFieldValue("B draft"), adoptEmpty = false))
        assertEquals("B draft", drafts.get("B")?.text)
    }

    @Test
    fun explicitlyCreatedChatTakesTheFirstDraftExactlyOnce() {
        val drafts = ChatComposerDrafts()
        assertSame(first, drafts.switch(null, "created", first, adoptEmpty = true))
        assertNull(drafts.get(null))
        assertEquals("", drafts.switch("created", null, first, adoptEmpty = false).text)
        assertSame(first, drafts.get("created"))
    }

    @Test
    fun persistedButUndispatchedFirstChatRecoversItsOwnDraftWhileAnotherChatIsOpen() {
        val drafts = ChatComposerDrafts()
        drafts.switch(null, "B", first, adoptEmpty = false)
        drafts.save("B", TextFieldValue("visible in B"))
        drafts.restoreFirstChatDraft("created", first.text)

        assertSame(first, drafts.get("created"))
        assertNull(drafts.get(null))
        assertEquals("visible in B", drafts.get("B")?.text)
    }

    @Test
    fun recoveryPreservesLaterEditsInBothSlotsAndDoesNotDuplicateTheSubmittedText() {
        val drafts = ChatComposerDrafts()
        drafts.save(null, TextFieldValue("next empty draft"))
        drafts.save("created", TextFieldValue("next in created"))
        repeat(2) { drafts.restoreFirstChatDraft("created", first.text) }
        assertEquals("next empty draft", drafts.get(null)?.text)
        assertEquals("first send\n\nnext in created", drafts.get("created")?.text)
    }
}

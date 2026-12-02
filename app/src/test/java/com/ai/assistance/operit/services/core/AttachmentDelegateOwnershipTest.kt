package com.ai.assistance.operit.services.core

import com.ai.assistance.operit.data.model.AttachmentInfo
import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.kotlin.mock

class AttachmentDelegateOwnershipTest {
    private val delegate = AttachmentDelegate(mock(), mock())
    private fun file(name: String) = AttachmentInfo(name, name, "text/plain", 1)

    @Test fun resultsForAnEmptyDraftAndAnEarlierChatStayWithTheirOwners() {
        delegate.addAttachments(listOf(file("before-selection")), null)
        delegate.setActiveChat("A")
        delegate.setActiveChat("B")
        delegate.addAttachments(listOf(file("picked-in-A")), "A")
        delegate.addAttachments(listOf(file("picked-without-selection")), null)
        assertTrue(delegate.attachments.value.isEmpty())

        delegate.setActiveChat("A")
        assertEquals(listOf("picked-in-A"), delegate.attachments.value.map { it.filePath })
        delegate.setActiveChat(null)
        assertEquals(listOf("before-selection", "picked-without-selection"), delegate.attachments.value.map { it.filePath })
    }

    @Test fun turningOffACaptureToggleTakesOutOnlyWhatItCapturedInThatChat() {
        val picked = file("picked")
        val screen = file("screen").copy(capture = com.ai.assistance.operit.data.model.AttachmentCapture.SCREEN)
        val place = file("location").copy(capture = com.ai.assistance.operit.data.model.AttachmentCapture.LOCATION)
        val otherChatScreen = file("screen-b").copy(capture = com.ai.assistance.operit.data.model.AttachmentCapture.SCREEN)
        delegate.addAttachments(listOf(picked, screen, place), "A")
        delegate.addAttachments(listOf(otherChatScreen), "B")

        delegate.discardCaptured("A", com.ai.assistance.operit.data.model.AttachmentCapture.SCREEN)

        assertEquals(listOf("picked", "location"), delegate.attachmentsFor("A").map { it.filePath })
        assertEquals(listOf("screen-b"), delegate.attachmentsFor("B").map { it.filePath })
    }

    @Test fun acknowledgementOnlyRemovesSubmittedInstancesFromTheirOwnDraft() {
        val original = file("photo")
        val sent = file("document")
        val replacement = original.copy()
        delegate.setActiveChat("A")
        delegate.updateAttachments(listOf(original, sent))
        val submitted = delegate.attachmentsFor("A")
        delegate.updateAttachments(listOf(replacement, sent))
        delegate.setActiveChat("B")
        delegate.updateAttachments(listOf(original))
        delegate.removeSubmittedAttachments("A", submitted)

        assertSame(original, delegate.attachments.value.single())
        assertSame(replacement, delegate.attachmentsFor("A").single())
    }

    @Test fun defaultTargetUsesTheSelectedChatBeforeTheDisplayCatchesUp() {
        var selection: String? = "A"
        val attachments = AttachmentDelegate(mock(), mock()) { selection }
        attachments.setActiveChat("A")
        selection = "B"
        val picked = file("picked-in-B")
        attachments.updateAttachments(listOf(picked))
        selection = null
        val unassigned = file("no-selection")
        attachments.updateAttachments(listOf(unassigned))

        assertTrue(attachments.attachments.value.isEmpty())
        assertSame(picked, attachments.attachmentsFor("B").single())
        assertSame(unassigned, attachments.attachmentsFor(null).single())
    }

    @Test fun firstChatRetryMovesOnlySubmittedInstancesStillInTheEmptyDraft() {
        val unchanged = file("kept")
        val original = file("edited")
        val replacement = original.copy()
        val later = file("later")
        val existing = file("already-in-first-chat")
        delegate.updateAttachments(listOf(unchanged, original), null)
        val submitted = delegate.attachmentsFor(null)
        delegate.updateAttachments(listOf(unchanged, replacement, later), null)
        delegate.addAttachments(listOf(existing), "first")
        delegate.setActiveChat("other")

        repeat(2) { delegate.moveSubmittedAttachments(null, "first", submitted) }

        assertEquals(listOf(existing, unchanged), delegate.attachmentsFor("first"))
        val emptyDraft = delegate.attachmentsFor(null)
        assertEquals(2, emptyDraft.size)
        assertSame(replacement, emptyDraft[0])
        assertSame(later, emptyDraft[1])
        assertTrue(delegate.attachments.value.isEmpty())
    }
}

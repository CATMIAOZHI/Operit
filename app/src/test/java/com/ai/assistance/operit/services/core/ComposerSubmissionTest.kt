package com.ai.assistance.operit.services.core

import androidx.compose.ui.text.input.TextFieldValue
import com.ai.assistance.operit.data.model.AttachmentInfo
import com.ai.assistance.operit.data.model.ChatMessage
import com.ai.assistance.operit.services.ChatServiceUiBridge
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.kotlin.mock
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever

class ComposerSubmissionTest {
    private val file = AttachmentInfo("path", "name", "text/plain", 1)
    private val quote = ChatMessage(sender = "ai", content = "quoted", timestamp = 1)

    @Test
    fun firstSendKeepsEmptyOwnerOriginalDraftAndExactAttachmentsDuringCreation() {
        val attachments = mutableListOf(file)
        val submitted = ComposerSubmission(null, "draft", "transformed", true, attachments, quote)
        attachments[0] = file.copy()
        quote.content = "later"

        assertNull(submitted.sourceChatId)
        assertEquals("draft", submitted.draftToClear)
        assertEquals("transformed", submitted.text)
        assertSame(file, submitted.attachments.single())
        assertSame(quote, submitted.originalReply)
        assertEquals("quoted", submitted.reply?.content)
    }

    @Test
    fun delayedExplicitTextLeavesNextDraftAttachmentAndReplyForItsOwnSend() {
        val submitted = ComposerSubmission("A", "next", "buffered", false, listOf(file), quote)
        assertEquals("buffered", submitted.text)
        assertNull(submitted.draftToClear)
        assertEquals(emptyList<AttachmentInfo>(), submitted.attachments)
        assertNull(submitted.reply)
    }

    @Test
    fun editResendKeepsTheMessageBoxTextButTakesItsFilesAndQuote() {
        val captured = ComposerSubmission("A", "another edit sent back", null, true, listOf(file), quote)
        val edit = captured.withText("edited", takeDraftText = false)
        assertEquals("edited", edit.text)
        assertFalse(edit.clearsDraftText)
        assertSame(file, edit.attachments.single())
        assertSame(quote, edit.originalReply)
        // A later hook rewrite keeps it that way.
        assertFalse(edit.withText("hooked").clearsDraftText)
        assertTrue(captured.withText("plain send").clearsDraftText)
    }

    @Test
    fun hookCanReplaceOnlyTextAfterTheComposerAndOriginalQuoteChange() {
        val attachments = mutableListOf(file)
        val captured = ComposerSubmission("A", "before hook", null, true, attachments, quote)
        assertTrue(captured.stillQuotes(quote))
        assertFalse(captured.stillQuotes(quote.copy()))
        quote.content = "edited while waiting"
        attachments[0] = file.copy(content = "new")

        val transformed = captured.withText("after hook")
        assertEquals("A", transformed.sourceChatId)
        assertEquals("before hook", transformed.draftToClear)
        assertEquals("after hook", transformed.text)
        assertSame(file, transformed.attachments.single())
        assertSame(quote, transformed.originalReply)
        assertEquals("quoted", transformed.reply?.content)
        assertFalse(transformed.stillQuotes(quote))

        val buffered = transformed.withText("later", takeDraft = false)
        assertNull(buffered.draftToClear)
        assertNull(buffered.reply)
        assertTrue(buffered.attachments.isEmpty())
    }

    @Test
    fun rejectedFirstSendReturnsItsFilesToTheCreatedChatAfterSwitchingAway() {
        val files = AttachmentDelegate(mock(), mock())
        val drafts = ChatComposerDrafts()
        val first = TextFieldValue("first")
        files.updateAttachments(listOf(file), null)
        val submitted = ComposerSubmission(null, first.text, null, true, files.attachmentsFor(null), quote)
        val uiBridge = mock<ChatServiceUiBridge>()
        val frozenReply = requireNotNull(submitted.reply)
        quote.content = "newer content"
        val firstDraft = drafts.switch(null, "created", first, adoptEmpty = true)
        drafts.switch("created", "B", firstDraft, adoptEmpty = false)
        drafts.save("B", TextFieldValue("next"))
        files.setActiveChat("B")

        submitted.restoreFirstChatFilesAndReply("created", files, uiBridge)
        whenever(uiBridge.getReplyToMessage("created")).thenReturn(quote)
        submitted.restoreFirstChatFilesAndReply("created", files, uiBridge)

        verify(uiBridge).restoreReplyToMessage(frozenReply, "created")
        assertEquals("quoted", frozenReply.content)
        assertEquals("first", drafts.get("created")?.text)
        assertSame(file, files.attachmentsFor("created").single())
        assertEquals("next", drafts.get("B")?.text)
        assertEquals(emptyList<AttachmentInfo>(), files.attachments.value)
        assertEquals(emptyList<AttachmentInfo>(), files.attachmentsFor(null))
    }
}

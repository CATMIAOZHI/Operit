package com.ai.assistance.operit.ui.features.chat.viewmodel

import com.ai.assistance.operit.data.model.ChatMessage
import androidx.compose.ui.text.input.TextFieldValue
import com.ai.assistance.operit.data.model.AttachmentInfo
import com.ai.assistance.operit.services.core.ComposerSubmission
import com.ai.assistance.operit.services.core.MessageCoordinationDelegate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.kotlin.mock
import org.mockito.kotlin.verify

class BufferedComposerMessageTest {
    private val row = ChatMessage(timestamp = 10, sender = "user", content = "好")
    private val submission = ComposerSubmission("A", "好", null, true, emptyList(), null)
    private val pending = BufferedComposerMessage(row, MainComposerClick(submission, TextFieldValue("好"), 0, 0), null)

    @Test
    fun delayedSendRequiresOriginalChatEvenWhenOldRowStillShows() {
        assertFalse(pending.canSubmit({ false }, row))
        assertFalse(pending.canSubmit({ it == "B" }, row))
        assertTrue(pending.canSubmit({ it == "A" }, row))
    }

    @Test
    fun repeatedTextAndEditedRowsCannotReplaceOriginalMessage() {
        assertFalse(pending.canSubmit({ true }, row.copy(timestamp = 11)))
        assertFalse(pending.canSubmit({ true }, row.copy(content = "编辑后")))
        assertFalse(pending.canSubmit({ true }, row.copy(sender = "ai")))
        assertFalse(pending.canSubmit({ true }, null))
    }

    @Test
    fun mutableHistoryRowCannotRewriteAnAlreadyBufferedSubmission() {
        row.content = "后来的编辑"
        assertEquals("好", pending.submittedText)
        assertFalse(pending.canSubmit({ true }, row))
    }

    @Test
    fun timerDispatchExcludesCurrentDraftAttachmentsAndQuoteAndReplacesTheBubbleOnlyWhenTaken() {
        val delegate = mock<MessageCoordinationDelegate>()
        val allowed = { true }
        val finished: (Boolean) -> Unit = {}
        val replacing = com.ai.assistance.operit.data.model.EditedUserMessage(10, "好")
        pending.submit(delegate, allowed, replacing, finished)
        verify(delegate).trySendCapturedComposerMessage(
            pending.submission, admissionAllowed = allowed, onComposerResult = finished,
            turnOptions = com.ai.assistance.operit.data.model.ChatTurnOptions(replacedUserMessage = replacing),
        )
        assertEquals("A", pending.submission.sourceChatId)
        assertEquals("好", pending.submission.text)
        assertEquals(emptyList<AttachmentInfo>(), pending.submission.attachments)
        assertEquals(null, pending.submission.reply)
        assertEquals(null, pending.submission.draftToClear)
    }

    @Test
    fun leavingOrDisablingMergeWarnsOnceForUnsentRowsOnly() {
        val buffer = WaifuMergeBuffer()
        var rejections = 0
        buffer.add(pending)
        buffer.cancel { rejections++ }
        buffer.cancel { rejections++ }
        assertEquals(1, rejections)

        buffer.add(pending)
        assertEquals(listOf(pending), buffer.take())
        buffer.cancel { rejections++ }
        assertEquals(1, rejections)
    }

    @Test
    fun rejectedEditSurvivesAlongsideTheNewerDraft() {
        assertEquals("edit", draftWithRejectedEdit("", "edit"))
        assertEquals("edit", draftWithRejectedEdit("edit", "edit"))
        assertEquals("next\n\nedit", draftWithRejectedEdit("next", "edit"))
    }
}

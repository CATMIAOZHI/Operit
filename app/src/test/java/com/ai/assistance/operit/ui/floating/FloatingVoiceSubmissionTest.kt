package com.ai.assistance.operit.ui.floating

import com.ai.assistance.operit.data.model.PromptFunctionType
import com.ai.assistance.operit.ui.floating.ui.fullscreen.viewmodel.fullscreenHasSendContent
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever

class FloatingVoiceSubmissionTest {
    @Test fun reopenedFullscreenAcceptsExistingFileWithoutCaptureToggles() {
        assertTrue(fullscreenHasSendContent("", hasFiles = true, captureRequested = false))
        assertFalse(fullscreenHasSendContent(" ", hasFiles = false, captureRequested = false))
    }

    @Test fun delayedVoiceRejectionAppendsToLatestDraftInOriginalChat() {
        val target = FloatingComposerTarget(mock(), "voice-draft-a")
        val next = target.copy(chatId = "voice-draft-b")
        FloatContext.storeDraft(target, "typed while sending")
        FloatContext.storeDraft(next, "other chat")
        retainFloatingVoiceDraft(target, "spoken words")
        assertEquals("typed while sending\nspoken words", FloatContext.draft(target))
        assertEquals("other chat", FloatContext.draft(next))
    }

    @Test fun firstChatRejectionRetainsSpeechOnlyOnceInAssignedChat() {
        val emptySlot = FloatingComposerTarget(mock(), null)
        val assigned = emptySlot.copy(chatId = "voice-first-chat")
        val context = mock<FloatContext>()
        val type = PromptFunctionType.VOICE
        whenever(context.sendTo(eq(emptySlot), eq("voice"), eq(type), any(), any(), any())).thenCallRealMethod()
        whenever(context.isComposerTargetCurrent(emptySlot)).thenReturn(true)
        FloatContext.storeDraft(emptySlot, "typed before speaking")
        FloatContext.storeDraft(assigned, "typed in new chat")
        val reject: FloatingSend = { _, _, _, result ->
            result(assigned, false, "channel")
            false
        }
        whenever(context.onSendMessage).thenReturn(reject)
        assertFalse(context.sendTo(emptySlot, "voice", type, consumeDraft = false, onRejected = { owner ->
            retainFloatingVoiceDraft(owner, "voice")
        }))
        assertEquals("", FloatContext.draft(emptySlot))
        assertEquals("typed in new chat\ntyped before speaking\nvoice", FloatContext.draft(assigned))
        verify(context).showSendRejection("channel")
    }

    @Test fun firstVoiceAcceptanceMovesTheTypedDraftEvenWhenItSoundsTheSame() {
        val emptySlot = FloatingComposerTarget(mock(), null)
        val created = emptySlot.copy(chatId = "voice-accepted")
        val context = mock<FloatContext>()
        val type = PromptFunctionType.VOICE
        whenever(context.sendTo(eq(emptySlot), eq("same"), eq(type), any(), any(), any())).thenCallRealMethod()
        whenever(context.isComposerTargetCurrent(emptySlot)).thenReturn(true)
        FloatContext.storeDraft(emptySlot, "same")
        var finish: () -> Unit = {}
        val send: FloatingSend = { _, _, _, result -> finish = { result(created, true, null) }; true }
        whenever(context.onSendMessage).thenReturn(send)
        assertTrue(context.sendTo(emptySlot, "same", type, consumeDraft = false))
        FloatContext.storeDraft(created, "new edit")
        finish()
        assertEquals("", FloatContext.draft(emptySlot))
        assertEquals("new edit\nsame", FloatContext.draft(created))
    }

    @Test fun rejectionAfterDraftCopyToNewChatDoesNotRepeatItsText() {
        assertEquals("typed\nvoice", mergeFloatingDraftText("typed", "typed\nvoice"))
        assertEquals("typed\nvoice", mergeFloatingDraftText("typed\nvoice", "voice"))
    }

    @Test fun lateSpeechFromAReplacedEmptyComposerDoesNotTakeOverTheNewOnesDraft() {
        val core = mock<com.ai.assistance.operit.services.ChatServiceCore>()
        val replaced = FloatingComposerTarget(core, null, 1, 5)
        val shown = replaced.copy(selectionGeneration = 2)
        val created = shown.copy(chatId = "late-speech-created")
        val context = mock<FloatContext>()
        val type = PromptFunctionType.CHAT
        whenever(context.sendTo(eq(shown), eq("typed"), eq(type), any(), any(), any())).thenCallRealMethod()
        whenever(context.isComposerTargetCurrent(shown)).thenReturn(true)
        var finish: () -> Unit = {}
        val send: FloatingSend = { _, _, _, result -> finish = { result(created, true, null) }; true }
        whenever(context.onSendMessage).thenReturn(send)

        FloatContext.storeDraft(shown, "typed")
        assertTrue(context.sendTo(shown, "typed", type))
        retainFloatingVoiceDraft(replaced, "late words")
        finish()

        // The shown composer still owns the empty draft, so the late words follow its message
        // instead of waiting in the next empty composer.
        assertEquals("", FloatContext.draft(shown))
        assertEquals("typed\nlate words", FloatContext.draft(created))
    }

    @Test fun firstVoicePreservesLaterEditsWithTheComposerThatMadeThem() {
        val emptySlot = FloatingComposerTarget(mock(), null, 1, 5)
        val context = mock<FloatContext>()
        val type = PromptFunctionType.VOICE
        whenever(context.sendTo(eq(emptySlot), eq("speech"), eq(type), any(), any(), any())).thenCallRealMethod()
        whenever(context.isComposerTargetCurrent(emptySlot)).thenReturn(true)
        for (sameSelection in listOf(true, false)) {
            val created = emptySlot.copy(chatId = "voice-created-$sameSelection")
            val later = if (sameSelection) emptySlot else emptySlot.copy(selectionGeneration = 3)
            var finish: () -> Unit = {}
            val send: FloatingSend = { _, _, _, result ->
                finish = { result(created, true, null) }
                true
            }
            whenever(context.onSendMessage).thenReturn(send)
            FloatContext.storeDraft(emptySlot, "original")
            assertTrue(context.sendTo(emptySlot, "speech", type, consumeDraft = false))
            FloatContext.storeDraft(later, "typed later")
            finish()
            assertEquals(if (sameSelection) "typed later" else "original", FloatContext.draft(created))
            assertEquals(if (sameSelection) "" else "typed later", FloatContext.draft(later))
        }
    }
}

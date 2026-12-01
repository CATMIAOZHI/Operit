package com.ai.assistance.operit.ui.floating

import com.ai.assistance.operit.data.model.PromptFunctionType
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.mockito.kotlin.any
import org.mockito.kotlin.eq
import org.mockito.kotlin.mock
import org.mockito.kotlin.verify
import org.mockito.kotlin.whenever

class FloatingComposerSubmissionTest {
    private val context = mock<FloatContext>()
    private val type = PromptFunctionType.CHAT

    private fun wire(target: FloatingComposerTarget, text: String, send: FloatingSend) {
        whenever(context.sendTo(eq(target), eq(text), eq(type), any(), any(), any())).thenCallRealMethod()
        whenever(context.isComposerTargetCurrent(target)).thenReturn(true)
        whenever(context.onSendMessage).thenReturn(send)
        FloatContext.storeDraft(target, text)
    }

    @Test fun rejectedFirstSendKeepsTheDraftWithItsCore() {
        val first = FloatingComposerTarget(mock(), null)
        val other = FloatingComposerTarget(mock(), null)
        wire(first, "first") { owner, _, _, result ->
            result(owner, false, null)
            false
        }
        FloatContext.storeDraft(other, "other")
        var rejected = false
        assertFalse(context.sendTo(first, "first", type, onRejected = { rejected = true }) { error("Rejected") })
        assertTrue(rejected)
        verify(context).showSendRejection(null)
        assertEquals("first", FloatContext.draft(first))
        assertEquals("other", FloatContext.draft(other))
    }

    @Test fun lateAcceptanceKeepsLaterEditsAndUsesTheCapturedRoute() {
        val submitted = FloatingComposerTarget(mock(), "floating-submitted")
        val next = submitted.copy(chatId = "floating-next")
        lateinit var accept: () -> Unit
        wire(submitted, "first") { route, text, _, result ->
            assertEquals(submitted, route)
            assertEquals("first", text)
            accept = { result(route, true, null) }
            true
        }
        assertTrue(context.sendTo(submitted, "first", type) {})
        FloatContext.storeDraft(submitted, "edited")
        FloatContext.storeDraft(next, "next")
        accept()
        assertEquals("edited", FloatContext.draft(submitted))
        assertEquals("next", FloatContext.draft(next))
    }

    @Test fun staleKeyboardCallbackCannotSubmitOrDiscardText() {
        val old = FloatingComposerTarget(mock(), "floating-stale")
        wire(old, "keep") { _, _, _, _ -> error("Stale callback reached dispatch") }
        whenever(context.isComposerTargetCurrent(old)).thenReturn(false)
        assertFalse(context.sendTo(old, "keep", type) { error("Rejected") })
        verify(context).showSendRejection(null)
        assertEquals("keep", FloatContext.draft(old))
    }

    @Test fun serviceRefusalUsesTheSameSingleNoticeAsAStaleKeyboard() {
        val target = FloatingComposerTarget(mock(), "service-refusal")
        val service = mock<com.ai.assistance.operit.services.FloatingChatService>()
        whenever(service.onSendMessage(eq(target), eq("keep"), eq(type), any())).thenCallRealMethod()
        whenever(service.acceptsComposerTarget(target)).thenReturn(false)
        wire(target, "keep", service::onSendMessage)
        assertFalse(context.sendTo(target, "keep", type))
        verify(context).showSendRejection(null)
        assertEquals("keep", FloatContext.draft(target))
    }

    @Test fun rejectedFirstSendRetainsTheSubmittedTextInItsCreatedChatAfterSwitch() {
        val first = FloatingComposerTarget(mock(), null)
        val created = first.copy(chatId = "floating-created")
        val next = first.copy(chatId = "floating-switched")
        lateinit var reject: () -> Unit
        wire(first, "submitted") { _, _, _, result ->
            reject = { result(created, false, null) }
            true
        }
        assertTrue(context.sendTo(first, "submitted", type) { error("Rejected") })
        FloatContext.storeDraft(next, "another chat")
        whenever(context.composerTarget).thenReturn(next)
        reject()
        assertEquals("submitted", FloatContext.draft(created))
        assertEquals("", FloatContext.draft(first))
        assertEquals("another chat", FloatContext.draft(next))
    }

    @Test fun pendingSendCannotBeAdmittedAfterReturningToItsOriginalChatOrRuntime() {
        val core = mock<com.ai.assistance.operit.services.ChatServiceCore>()
        val history = mock<com.ai.assistance.operit.services.core.ChatHistoryDelegate>()
        val selection = kotlinx.coroutines.flow.MutableStateFlow(1L)
        whenever(core.getChatHistoryDelegate()).thenReturn(history)
        whenever(history.selectionGeneration).thenReturn(selection)
        whenever(history.composerReady("A")).thenReturn(true)
        val target = FloatingComposerTarget(core, "A", selection.value, 1)
        var admit: () -> Unit = {}
        wire(target, "keep") { route, _, _, result ->
            admit = { result(route, route.matchesRoute(core, 1), null) }
            true
        }
        assertTrue(context.sendTo(target, "keep", type) { error("Admitted stale send") })
        assertTrue(target.matchesRoute(core, 1))
        assertFalse(target.matchesRoute(core, 3))
        selection.value++ // A -> B
        selection.value++ // B -> A
        admit()
        verify(context).showSendRejection(null)
        assertEquals("keep", FloatContext.draft(target))
    }
}

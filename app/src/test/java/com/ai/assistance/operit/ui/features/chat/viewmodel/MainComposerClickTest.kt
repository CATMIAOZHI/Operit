package com.ai.assistance.operit.ui.features.chat.viewmodel

import androidx.compose.ui.text.input.TextFieldValue
import com.ai.assistance.operit.data.model.AttachmentInfo
import com.ai.assistance.operit.data.model.ChatMessage
import com.ai.assistance.operit.services.core.AttachmentDelegate
import com.ai.assistance.operit.services.core.ChatComposerDrafts
import com.ai.assistance.operit.services.core.ComposerSubmission
import com.ai.assistance.operit.ui.features.chat.components.style.input.common.ChatInputEvents
import com.ai.assistance.operit.ui.features.chat.components.style.input.common.ChatInputHook
import com.ai.assistance.operit.ui.features.chat.components.style.input.common.ChatInputHookContext
import com.ai.assistance.operit.ui.features.chat.components.style.input.common.ChatInputHookRegistry
import com.ai.assistance.operit.ui.features.chat.components.style.input.common.ChatInputHookResult
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.mockito.kotlin.mock

class MainComposerClickTest {
    private val file = AttachmentInfo("/document", "document", "text/plain", 1)
    private val quote = ChatMessage(sender = "ai", content = "original", timestamp = 1)
    private val captured = ComposerSubmission("A", "question", null, true, listOf(file), quote)
    private val click = MainComposerClick(captured, TextFieldValue("question"), 1, 2)

    @Test
    fun delayedHookRejectsEditsReattachmentsQuoteChangesAndReopeningTheSameChat() {
        assertTrue(click.matches(1, 2, listOf(file), quote))
        assertFalse(click.matches(2, 2, listOf(file), quote))
        assertFalse(click.matches(1, 3, listOf(file), quote))
        assertFalse(click.matches(1, 2, listOf(file.copy()), quote))
        assertFalse(click.matches(1, 2, emptyList(), quote))
        assertFalse(click.matches(1, 2, listOf(file), quote.copy()))
        quote.content = "edited"
        assertFalse(click.matches(1, 2, listOf(file), quote))
    }

    @Test
    fun replacingAnAttachmentOrQuoteWhileTheRegisteredHookWaitsRejectsWithoutDispatch() = runBlocking {
        for (replaceFile in listOf(true, false)) {
            val files = AttachmentDelegate(mock(), mock())
            files.updateAttachments(listOf(file), "A")
            val drafts = ChatComposerDrafts().apply { save("A", click.edit) }
            var currentQuote = quote
            val request = ChatInputHookContext(mock(), ChatInputEvents.SUBMIT_REQUESTED, chatId = "A", text = click.edit.text)
            val entered = CompletableDeferred<Unit>()
            val release = CompletableDeferred<Unit>()
            val hook = object : ChatInputHook {
                override val id = "main-composer-delayed-submit-test"
                override suspend fun onEvent(context: ChatInputHookContext): ChatInputHookResult? {
                    if (context.context !== request.context) return null
                    entered.complete(Unit)
                    release.await()
                    return ChatInputHookResult(text = "hook result", action = "replace")
                }
            }
            val events = mutableListOf<String>()
            ChatInputHookRegistry.register(hook)
            try {
                val attempt = launch(start = CoroutineStart.UNDISPATCHED) {
                    click.submitAfterHook(
                        request, stillCurrent = { it.matches(1, 2, files.attachmentsFor("A"), currentQuote) },
                        onRejected = { events.add("rejected") },
                    ) { decision ->
                        click.submit(requireNotNull(decision.text), dispatch = { input, result ->
                            events.add("dispatched")
                            drafts.save("A", TextFieldValue(""))
                            files.removeSubmittedAttachments("A", input.attachments)
                            result(true)
                        }, onAccepted = { events.add(ChatInputEvents.SUBMITTED) }, onRejected = { events.add("rejected") })
                    }
                }
                assertTrue(entered.isCompleted)
                assertFalse(attempt.isCompleted)
                val replacementFile = if (replaceFile) file.copy() else file
                val replacementQuote = if (replaceFile) quote else quote.copy(content = "new reply")
                files.updateAttachments(listOf(replacementFile), "A")
                currentQuote = replacementQuote
                release.complete(Unit)
                attempt.join()

                assertEquals(listOf("rejected"), events)
                assertEquals(click.edit, drafts.get("A"))
                assertSame(replacementFile, files.attachmentsFor("A").single())
                assertSame(replacementQuote, currentQuote)
            } finally {
                release.complete(Unit)
                ChatInputHookRegistry.unregister(hook.id)
            }
        }
    }

    @Test
    fun reservationDoesNotPublishAcceptanceOrConsumeNewerContents() {
        for (accepted in listOf(true, false)) {
            var complete: ((Boolean) -> Unit)? = null
            val events = mutableListOf<String>()
            click.submit("hook result", dispatch = { payload, result ->
                assertEquals("hook result", payload.text)
                assertEquals("question", payload.draftToClear)
                assertSame(file, payload.attachments.single())
                assertSame(quote, payload.originalReply)
                assertNotSame(quote, payload.reply)
                assertEquals("original", payload.reply?.content)
                complete = result
            }, onAccepted = { events.add("submitted") }, onRejected = { events.add("rejected") })
            assertTrue(events.isEmpty())
            requireNotNull(complete)(accepted)
            assertEquals(listOf(if (accepted) "submitted" else "rejected"), events)
        }
    }

    @Test
    fun rejectedEditSurvivesAlongsideTheNewerDraft() {
        assertEquals("edit", draftWithRejectedEdit("", "edit"))
        assertEquals("edit", draftWithRejectedEdit("edit", "edit"))
        assertEquals("next\n\nedit", draftWithRejectedEdit("next", "edit"))
    }
}

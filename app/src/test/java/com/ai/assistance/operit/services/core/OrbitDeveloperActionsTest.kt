package com.ai.assistance.operit.services.core

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.ai.assistance.operit.api.chat.compaction.CompactionSnapshots
import com.ai.assistance.operit.api.chat.prediction.ComposerPredictionSnapshot
import com.ai.assistance.operit.data.dao.ChatContentDao
import com.ai.assistance.operit.data.model.ChatMessage
import com.ai.assistance.operit.data.model.ChatMessageDisplayMode
import com.ai.assistance.operit.data.model.ChatTurnOptions
import com.ai.assistance.operit.data.model.EditedUserMessage
import com.ai.assistance.operit.data.preferences.OrbitProfile
import com.ai.assistance.operit.data.preferences.OrbitSettings
import com.ai.assistance.operit.data.preferences.OrbitSideChat
import com.ai.assistance.operit.ui.features.chat.components.lastOrbitReply
import com.ai.assistance.operit.ui.features.chat.viewmodel.allowsDeveloperEdit
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.kotlin.*
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class OrbitDeveloperActionsTest {
    @Test fun onlyDeveloperTalkChatsCanEdit() {
        val profile = OrbitProfile("o", "role", "main", "Orbit", ownedChatIds = setOf("side", "worker"),
            sideChats = listOf(OrbitSideChat("side", "side", 1)))
        val settings = OrbitSettings(listOf(profile), "o", developerMode = true)
        assertTrue(settings.allowsDeveloperEdit("main"))
        assertTrue(settings.allowsDeveloperEdit("side"))
        assertFalse(settings.copy(developerMode = false).allowsDeveloperEdit("main"))
        assertFalse(settings.copy(activeOrbitId = null).allowsDeveloperEdit("side"))
        assertFalse(settings.allowsDeveloperEdit("worker"))
        assertFalse(settings.allowsDeveloperEdit("audit"))
    }

    @Test fun onlyLatestCompletedOwnerTurnCanRegenerate() {
        val user = ChatMessage("user", "question", 1)
        val reply = ChatMessage("ai", "answer", 2)
        assertEquals(2L, lastOrbitReply(listOf(user, reply), false))
        assertNull(lastOrbitReply(listOf(user.copy(content = "  "), reply), false))
        assertNull(lastOrbitReply(listOf(user, reply), true))
        assertNull(lastOrbitReply(listOf(user, reply, user.copy(timestamp = 3)), false))
        assertNull(lastOrbitReply(listOf(user.copy(displayMode = ChatMessageDisplayMode.HIDDEN_PLACEHOLDER), reply), false))
        assertNull(lastOrbitReply(listOf(user, reply.copy(displayMode = ChatMessageDisplayMode.ASSISTANT_INTERMEDIATE)), false))
    }

    @Test fun resendUsesTheSameOrbitComposerWithNoUnrelatedDraftFilesOrReply() {
        val delegate = mock<MessageCoordinationDelegate>()
        val draft = ComposerSubmission("side", "draft", null, true, listOf(mock()), ChatMessage("ai", "quote"))
        val allowed = { true }
        val result: (Boolean) -> Unit = {}
        val edit = EditedUserMessage(1, "original", ChatContentDao.TailMark(2, 2), allowed)
        delegate.submitEditedQuestion(draft, edit, "edited", allowed, result)
        val submitted = argumentCaptor<ComposerSubmission>()
        verify(delegate).trySendCapturedComposerMessage(submitted.capture(), any(), eq(allowed),
            eq(result), eq(ChatTurnOptions(replacedUserMessage = edit)))
        assertEquals("side", submitted.firstValue.sourceChatId)
        assertEquals("edited", submitted.firstValue.text)
        assertNull(submitted.firstValue.draftToClear)
        assertNull(submitted.firstValue.reply)
        assertTrue(submitted.firstValue.attachments.isEmpty())
    }

    @Test fun busyChatRefusesEditAndCommittedEditInvalidatesTheKeptRequest() = runTest {
        val processing = mock<MessageProcessingDelegate>()
        whenever(processing.nonFatalErrorEvent).thenReturn(MutableSharedFlow())
        val coordinator = MessageCoordinationDelegate(ApplicationProvider.getApplicationContext(), backgroundScope, mock(), processing, mock(), mock(),
            mock(), mock(), { null }, mock())
        val chat = "dev-edit"
        val reply = listOf(ChatMessage("ai", "reply", 2, completedAt = 3))
        val snapshot = mock<ComposerPredictionSnapshot>()
        val generation = CompactionSnapshots.begin(chat)
        CompactionSnapshots.put(chat, snapshot, 2, generation)
        assertFalse(coordinator.editIdleOrbitHistory(chat, { false }) { error("busy") })
        assertSame(snapshot, CompactionSnapshots.forConversation(chat, reply))
        assertTrue(coordinator.editIdleOrbitHistory(chat, { true }) {
            assertFalse(coordinator.editIdleOrbitHistory(chat, { true }) { error("concurrent") })
            true
        })
        CompactionSnapshots.put(chat, snapshot, 2, generation)
        assertNull(CompactionSnapshots.forConversation(chat, reply))
    }
}

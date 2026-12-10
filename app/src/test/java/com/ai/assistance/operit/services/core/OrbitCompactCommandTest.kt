package com.ai.assistance.operit.services.core

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.ai.assistance.operit.R
import com.ai.assistance.operit.api.chat.EnhancedAIService
import com.ai.assistance.operit.api.chat.compaction.IsolatedSummary
import com.ai.assistance.operit.api.chat.enhance.withSummaryConnection
import com.ai.assistance.operit.core.chat.AIMessageManager
import com.ai.assistance.operit.data.model.ChatMessage
import com.ai.assistance.operit.data.model.ConversationSummaryConfig
import com.ai.assistance.operit.ui.features.chat.viewmodel.UiStateDelegate
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withContext
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito
import org.mockito.kotlin.*
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class OrbitCompactCommandTest {
    @Test fun composerRoutesCommandToOneSummaryAndNeverSendsOrQueuesItsText(): Unit = runBlocking {
        val context = ApplicationProvider.getApplicationContext<Application>()
        val chatId = "orbit-compact-test"
        val history = mock<ChatHistoryDelegate>()
        val processing = mock<MessageProcessingDelegate>()
        val apiConfig = mock<ApiConfigDelegate>()
        val tokens = mock<TokenStatisticsDelegate>()
        val ui = UiStateDelegate()
        val scope = CoroutineScope(coroutineContext + SupervisorJob())
        val rows = listOf(ChatMessage("user", "Original question", 10), ChatMessage("ai", "Original reply", 20))
        whenever(history.chatHistories).thenReturn(MutableStateFlow(emptyList()))
        whenever(history.getRuntimeChatHistory(chatId)).thenReturn(rows)
        whenever(history.addSummaryMessage(any(), eq(20L), isNull(), eq(chatId), anyOrNull())).thenReturn(true)
        whenever(processing.nonFatalErrorEvent).thenReturn(MutableSharedFlow())
        whenever(processing.inputProcessingStateByChatId).thenReturn(MutableStateFlow(emptyMap()))
        whenever(tokens.getLastCurrentWindowSize(chatId)).thenReturn(5000L, 700L)
        val settings = ChatContextSettings("test", 32f, 32f, false, 32f, 0.8f, false, false, 10)
        whenever(apiConfig.resolveChatContextSettings(null, chatId, null)).thenReturn(settings)

        Mockito.mockConstruction(EnhancedAIService::class.java).use {
            try {
                val model = EnhancedAIService.getChatInstance(context, chatId)
                whenever(model.generateSummary(any(), isNull(), any())).thenReturn("Offline summary")
                AIMessageManager.initialize(context)
                val coordinator = spy(MessageCoordinationDelegate(
                    context, scope, history, processing, tokens, apiConfig, mock(), ui, { model }, mock()))
                doReturn(ConversationSummaryConfig()).whenever(coordinator).readSummaryConfig(chatId)
                doReturn(700).whenever(coordinator).refreshStableContextWindow(chatId)

                val sent = mutableListOf<String>()
                var cleared = 0
                fun submit(text: String, developer: Boolean, busy: Boolean) {
                    coordinator.submitComposerDraft(chatId, text, developer, { busy }, { cleared++ }, { sent += text })
                }

                submit("/compact", developer = false, busy = false)
                submit("/compact notes", developer = true, busy = false)
                submit("/compact", developer = true, busy = true)
                assertEquals(context.getString(R.string.chat_shortcut_busy), ui.chatNotices.value[chatId])
                assertEquals(0, cleared)
                verify(history, never()).getRuntimeChatHistory(chatId)

                submit("  /CoMpAcT\t", developer = true, busy = false)
                assertEquals(1, cleared)
                withTimeout(10_000) { coordinator.isSummarizing.first { !it } }
                assertEquals(listOf("/compact", "/compact notes"), sent)
                assertEquals(context.getString(R.string.chat_manual_compact_tokens, 5000L, 700L), ui.chatNotices.value[chatId])
                val transcript = argumentCaptor<List<Pair<String, String>>>()
                verify(model).generateSummary(transcript.capture(), isNull(), any())
                assertEquals(rows.map { it.content }, transcript.firstValue.map { it.second.substringAfter(": ") })
                val saved = argumentCaptor<ChatMessage>()
                verify(history).addSummaryMessage(saved.capture(), eq(20L), isNull(), eq(chatId), anyOrNull())
                assertEquals("summary", saved.firstValue.sender)
                assertTrue(saved.firstValue.content.startsWith("Offline summary"))
                verify(history, never()).addMessageIfAllowed(any(), anyOrNull(), any(), anyOrNull())
                verifyNoMoreInteractions(model)

                whenever(history.getRuntimeChatHistory(chatId)).thenReturn(listOf(saved.firstValue))
                submit("/compact", developer = true, busy = false)
                withTimeout(10_000) { coordinator.isSummarizing.first { !it } }
                assertEquals(context.getString(R.string.chat_no_messages_to_summarize), ui.chatNotices.value[chatId])
                verify(model, times(1)).generateSummary(any(), anyOrNull(), any())

                // The automatic writer has already asked the model. A command adopts that result.
                val writingAhead = CompletableDeferred<Unit>()
                whenever(model.generateSummary(any(), isNull(), any())).thenAnswer {
                    writingAhead.complete(Unit)
                    "Precomputed summary"
                }
                whenever(history.getRuntimeChatHistory(chatId)).thenReturn(rows)
                whenever(apiConfig.resolveChatContextSettings(null, chatId, null)).thenReturn(settings.copy(enableSummary = true))
                coordinator.onTurnCompleted(chatId, 32_000)
                withTimeout(10_000) { writingAhead.await() }
                submit("/compact", developer = true, busy = false)
                withTimeout(10_000) { coordinator.isSummarizing.first { !it } }
                verify(model, times(2)).generateSummary(any(), isNull(), any())
                verify(history).addSummaryMessage(argThat { content.startsWith("Precomputed summary") },
                    eq(20L), isNull(), eq(chatId), anyOrNull())

                whenever(model.generateSummary(any(), isNull(), any())).thenThrow(IllegalStateException("Offline model error"))
                submit("/compact", developer = true, busy = false)
                withTimeout(10_000) { coordinator.isSummarizing.first { !it } }
                assertTrue(ui.chatNotices.value[chatId].orEmpty().contains("Offline model error"))
                assertNull(ui.chatNotices.value["other-chat"])
                assertNull(ui.errorMessage.value)
                verify(history, times(2)).addSummaryMessage(any(), anyOrNull(), anyOrNull(), eq(chatId), anyOrNull())

                // Stop belongs to this particular command, even when an old button is tapped later.
                doReturn("Unused").whenever(model).generateSummary(any(), isNull(), any())
                val generating = CompletableDeferred<Unit>()
                val connectionClosed = CountDownLatch(1)
                whenever(model.generateSummary(any(), isNull(), any())).doSuspendableAnswer {
                    assertEquals(false, currentCoroutineContext()[IsolatedSummary]?.background)
                    withContext(Dispatchers.IO) {
                        withSummaryConnection(connectionClosed::countDown) {
                            generating.complete(Unit)
                            check(connectionClosed.await(5, TimeUnit.SECONDS)) { "Read was not interrupted" }
                            "Disconnected"
                        }
                    }
                }
                submit("/compact", developer = true, busy = false)
                withTimeout(10_000) { generating.await() }
                val stop = requireNotNull(coordinator.manualCompactRun).stop
                stop()
                withTimeout(10_000) { coordinator.isSummarizing.first { !it } }
                assertEquals(context.getString(R.string.chat_manual_compact_cancelled), ui.chatNotices.value[chatId])
                assertEquals(0L, connectionClosed.count)
                verify(processing, never()).cancelMessage(any())

                doReturn("Committed summary").whenever(model).generateSummary(any(), isNull(), any())
                doThrow(IllegalStateException("Estimate failed")).whenever(coordinator).refreshStableContextWindow(chatId)
                submit("/compact", developer = true, busy = false)
                stop()
                withTimeout(10_000) { coordinator.isSummarizing.first { !it } }
                verify(history).addSummaryMessage(argThat { content.startsWith("Committed summary") },
                    eq(20L), isNull(), eq(chatId), anyOrNull())
                assertEquals(context.getString(R.string.chat_manual_compact_done), ui.chatNotices.value[chatId])
                assertEquals(6, cleared)
            } finally {
                scope.cancel()
                EnhancedAIService.releaseChatInstance(chatId)
            }
        }
    }
}

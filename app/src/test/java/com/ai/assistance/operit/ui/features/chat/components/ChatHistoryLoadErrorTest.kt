package com.ai.assistance.operit.ui.features.chat.components

import android.app.Application
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.test.core.app.ApplicationProvider
import com.ai.assistance.operit.R
import com.ai.assistance.operit.data.model.ChatMessage
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class ChatHistoryLoadErrorTest {
    @get:Rule val compose = createComposeRule()

    @Test fun failedMainTranscriptShowsRetryAndKeepsPreviousChatHidden() {
        val app = ApplicationProvider.getApplicationContext<Application>()
        val failed = mutableStateOf(true)
        var retries = 0
        val retry = {
            retries++
            failed.value = false
        }
        val oldText = "previous conversation"
        val oldRows = listOf(ChatMessage(sender = "user", content = oldText, timestamp = 10))
        compose.setContent {
            ChatArea(
                chatHistory = oldRows, currentChatId = "selected", isLoading = false, transcriptReady = false,
                onRetryTranscript = if (failed.value) retry else null,
                userMessageColor = Color.White, aiMessageColor = Color.White, userTextColor = Color.Black,
                aiTextColor = Color.Black, systemMessageColor = Color.White, systemTextColor = Color.Black,
                thinkingBackgroundColor = Color.White, thinkingTextColor = Color.Black,
            )
        }
        val errorText = app.getString(R.string.chat_history_load_failed)
        compose.onNodeWithText(errorText).assertExists()
        compose.onNodeWithText(oldText).assertDoesNotExist()
        compose.onNodeWithText(app.getString(R.string.action_retry)).performClick()
        compose.onNodeWithText(errorText).assertDoesNotExist()
        compose.onNodeWithText(oldText).assertDoesNotExist()
        assertEquals(1, retries)
    }
}

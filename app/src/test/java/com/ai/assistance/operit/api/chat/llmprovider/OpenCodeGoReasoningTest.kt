package com.ai.assistance.operit.api.chat.llmprovider

import android.content.Context
import com.ai.assistance.operit.core.chat.hooks.PromptTurn
import com.ai.assistance.operit.core.chat.hooks.PromptTurnKind
import com.ai.assistance.operit.core.tools.packTool.PackageManager
import com.ai.assistance.operit.data.model.ApiProviderType
import com.ai.assistance.operit.data.model.ModelConfigData
import com.ai.assistance.operit.data.model.ModelProtocol
import com.ai.assistance.operit.data.model.ModelProtocolSettings
import com.ai.assistance.operit.data.preferences.ModelConfigManager
import com.ai.assistance.operit.util.AppLogger
import com.ai.assistance.operit.util.ChatUtils
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Test
import org.mockito.Mockito

class OpenCodeGoReasoningTest {
    private val model = "deepseek-v4.1-flash"

    /** Whether the service built for a Go account counts, and so sends, the reasoning of earlier replies. */
    private fun sendsReasoning(settings: Map<String, ModelProtocolSettings>): Boolean = runBlocking {
        val config = ModelConfigData(
            id = "go", name = "Go", apiKey = "test-only-key",
            apiEndpoint = "https://opencode.ai/zen/go/v1/chat/completions", modelName = model,
            apiProviderType = ApiProviderType.OPENCODE_GO, apiProviderTypeId = ApiProviderType.OPENCODE_GO.name,
            modelProtocolSettings = settings,
        )
        val context = Mockito.mock(Context::class.java)
        Mockito.`when`(context.applicationContext).thenReturn(context)
        val service = AIServiceFactory.createService(config, Mockito.mock(ModelConfigManager::class.java), context)
        fun history(reasoning: String) = listOf(
            PromptTurn(PromptTurnKind.USER, "question"),
            PromptTurn(PromptTurnKind.ASSISTANT, reasoning + "answer"),
            PromptTurn(PromptTurnKind.USER, "continue"),
        )
        val reasoning = ChatUtils.PROVIDER_REASONING_OPEN_TAG + "long reasoning ".repeat(4000) + "</think>"
        service.calculateInputTokens(history(reasoning), null) > service.calculateInputTokens(history(""), null) + 1000
    }

    @Test
    fun goSendsReasoningBackUnlessPlainChatCompletionsWasChosen() {
        // The factory asks the plugin registry first; no plugin is installed here.
        val pluginSupport = Class.forName("com.ai.assistance.operit.plugins.toolpkg.ToolPkgHookBridgeSupportKt")
        val noPlugins = Mockito.mock(PackageManager::class.java)
        Mockito.mockStatic(AppLogger::class.java).use { Mockito.mockStatic(pluginSupport) { noPlugins }.use {
            // No entry for the model, and one that only says "follow the provider".
            assertEquals(true, sendsReasoning(emptyMap()))
            assertEquals(true, sendsReasoning(mapOf(model to ModelProtocolSettings())))
            assertEquals(true, sendsReasoning(mapOf(model to ModelProtocolSettings(ModelProtocol.CHAT_REASONING))))
            assertEquals(false, sendsReasoning(mapOf(model to ModelProtocolSettings(ModelProtocol.CHAT_COMPLETIONS))))
        } }
    }
}

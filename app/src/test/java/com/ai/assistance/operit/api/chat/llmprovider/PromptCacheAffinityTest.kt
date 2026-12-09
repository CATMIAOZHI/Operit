package com.ai.assistance.operit.api.chat.llmprovider

import android.content.Context
import com.ai.assistance.operit.core.chat.hooks.PromptTurn
import com.ai.assistance.operit.core.chat.hooks.PromptTurnKind
import com.ai.assistance.operit.data.model.ApiProviderType
import com.ai.assistance.operit.data.model.ModelParameter
import com.ai.assistance.operit.data.model.ParameterValueType
import com.ai.assistance.operit.data.model.ToolPrompt
import com.ai.assistance.operit.util.AppLogger
import com.ai.assistance.operit.util.stream.StreamLogger
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import okio.Buffer
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.mockito.Mockito

class PromptCacheAffinityTest {
    @Test fun officialRoutesKeepAffinityAcrossTurnsAndToolChanges() = runBlocking {
        withContext(Dispatchers.IO) {
            Mockito.mockStatic(AppLogger::class.java).use {
                StreamLogger.setEnabled(false)
                try {
                    for (endpoint in listOf(
                        "https://api.openai.com/v1/chat/completions", "https://api.openai.com/v1/responses",
                        "https://api.moonshot.cn/v1/chat/completions", "https://api.moonshot.ai/v1/responses",
                        "https://api.kimi.com/coding/v1/chat/completions", "https://api.kimi.ai/coding/v1/responses",
                        "https://api.mistral.ai/v1/chat/completions", "https://api.x.ai/v1/chat/completions",
                        "https://open.bigmodel.cn/api/v1/responses", "https://api.z.ai/api/v1/responses",
                    )) checkRequests(endpoint, expectAutomaticKey = true)
                    checkRequests("https://opencode.ai/inference/go/v1/chat/completions", expectAutomaticKey = false)
                    checkRequests("https://api.openai.com.example.test/v1/responses", expectAutomaticKey = false)
                    checkRequests("https://open.bigmodel.cn/api/paas/v4/chat/completions", expectAutomaticKey = false)
                    checkRequests("https://api.x.ai/v1/chat/completions", expectAutomaticKey = false,
                        headers = mapOf("X-Grok-Conv-Id" to "custom-conversation"))
                    checkRequests("https://api.x.ai/v1/responses", expectAutomaticKey = false,
                        headers = mapOf("X-Grok-Conv-Id" to "custom-conversation"))
                } finally {
                    StreamLogger.setEnabled(true)
                }
            }
        }
    }

    private suspend fun checkRequests(endpoint: String, expectAutomaticKey: Boolean, headers: Map<String, String> = emptyMap()) {
        val responses = endpoint.endsWith("/responses")
        val bodies = mutableListOf<JSONObject>()
        val client = OkHttpClient.Builder().addInterceptor { chain ->
            val req = chain.request()
            bodies += JSONObject(Buffer().also { req.body!!.writeTo(it) }.readUtf8())
            val text = if (responses) """{"output":[{"type":"message","content":[{"type":"output_text","text":"ok"}]}]}"""
                else """{"choices":[{"message":{"role":"assistant","content":"ok"},"finish_reason":"stop"}]}"""
            Response.Builder().request(req).protocol(Protocol.HTTP_1_1).code(200).message("ok")
                .body(text.toResponseBody()).build()
        }.build()
        val token = SingleApiKeyProvider("offline")
        val provider = when {
            responses -> OpenAIResponsesProvider(endpoint, token, "test", client, headers,
                responsesProviderType = if (endpoint.startsWith("https://api.openai.com/") || headers.isNotEmpty()) ApiProviderType.OPENAI_RESPONSES
                    else ApiProviderType.OPENAI_RESPONSES_GENERIC, enableToolCall = true)
            endpoint.contains("kimi.") || endpoint.contains("moonshot.") -> KimiProvider(endpoint, token, "test", client, enableToolCall = true)
            endpoint.contains("mistral.") -> MistralProvider(endpoint, token, "test", client, enableToolCall = true)
            else -> OpenAIProvider(endpoint, token, "test", client, headers, enableToolCall = true)
        }
        val context = Mockito.mock(Context::class.java)
        val first = listOf(PromptTurn(PromptTurnKind.SYSTEM, "rules"), PromptTurn(PromptTurnKind.USER, "read"))
        val next = first + PromptTurn(PromptTurnKind.ASSISTANT, "ok") + PromptTurn(PromptTurnKind.USER, "again")
        val explicit = ModelParameter(id = "cache", name = "cache", apiName = "prompt_cache_key",
            defaultValue = "custom", currentValue = "custom", isEnabled = true, valueType = ParameterValueType.STRING)
        suspend fun send(session: String, history: List<PromptTurn>, tool: String, parameters: List<ModelParameter<*>> = emptyList()) =
            withContext(OpenCodeSessionContext(session)) {
                provider.sendMessage(context, history, parameters, enableThinking = endpoint.contains("api.kimi.com/"), stream = false,
                    availableTools = listOf(ToolPrompt(name = tool, description = tool)),
                    onTokensUpdated = { _, _, _ -> }, onNonFatalError = {}, enableRetry = false).collect {}
            }
        send("chat-a", first, "read")
        send("chat-a", next, "write")
        val messages = if (responses) "input" else "messages"
        val prefix = bodies[0].getJSONArray(messages)
        for (i in 0 until prefix.length()) {
            assertEquals(endpoint, prefix.get(i).toString(), bodies[1].getJSONArray(messages).get(i).toString())
        }
        assertEquals(endpoint, expectAutomaticKey, bodies[0].has("prompt_cache_key"))
        assertEquals(endpoint, bodies[0].opt("prompt_cache_key"), bodies[1].opt("prompt_cache_key"))
        if (expectAutomaticKey) {
            send("chat-b", first, "read")
            assertNotEquals(endpoint, bodies[0].getString("prompt_cache_key"), bodies.last().getString("prompt_cache_key"))
            send("chat-a", next, "read", listOf(explicit))
            assertEquals("custom", bodies.last().getString("prompt_cache_key"))
        }
    }
}

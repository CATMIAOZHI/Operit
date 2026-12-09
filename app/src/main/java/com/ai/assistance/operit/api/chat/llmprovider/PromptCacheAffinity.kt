package com.ai.assistance.operit.api.chat.llmprovider

import com.ai.assistance.operit.data.model.ModelParameter
import com.ai.assistance.operit.data.model.ParameterValueType
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull

/** Only send a routing key to Chat/Responses endpoints that publish support for it. */
internal class PromptCacheAffinity(endpoint: String, customHeaders: Map<String, String>) {
    private val host = endpoint.toHttpUrlOrNull()?.takeIf { url ->
        if (!url.isHttps || url.port != 443) return@takeIf false
        val path = url.encodedPath.removeSuffix("/")
        when (url.host) {
            "api.openai.com", "api.moonshot.cn", "api.moonshot.ai", "api.x.ai" -> path in openAiPaths
            "api.kimi.com", "api.kimi.ai" -> path == "/coding/v1/chat/completions" || path == "/coding/v1/responses"
            "api.mistral.ai" -> path == "/v1/chat/completions"
            "open.bigmodel.cn", "api.z.ai" -> path == "/api/v1/responses"
            else -> false
        }
    }?.host
    val hasExplicitRoutingHeader = host == "api.x.ai" && customHeaders.keys.any { it.equals("x-grok-conv-id", true) }

    fun parameters(session: String?, requestId: String, configured: List<ModelParameter<*>>): List<ModelParameter<*>> {
        if (host == null || hasExplicitRoutingHeader || configured.any { it.isEnabled && it.apiName == "prompt_cache_key" }) {
            return configured
        }
        // Kimi Code also requires a key for standalone requests that have no ongoing conversation.
        val scope = session?.takeIf { it.isNotBlank() }
            ?: if (host == "api.kimi.com" || host == "api.kimi.ai") requestId else return configured
        val key = providerSessionIdForScope("prompt-cache:$host:$scope")
        return configured + ModelParameter(
            id = "prompt_cache_key", name = "prompt_cache_key", apiName = "prompt_cache_key",
            defaultValue = key, currentValue = key, isEnabled = true, valueType = ParameterValueType.STRING,
        )
    }

    private companion object {
        val openAiPaths = setOf("/v1/chat/completions", "/v1/responses")
    }
}

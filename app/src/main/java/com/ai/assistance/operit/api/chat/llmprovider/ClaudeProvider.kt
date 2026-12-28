package com.ai.assistance.operit.api.chat.llmprovider

import android.content.Context
import com.ai.assistance.operit.util.AppLogger
import com.ai.assistance.operit.core.chat.timeBody
import com.ai.assistance.operit.core.chat.withPerf
import com.ai.assistance.operit.R
import com.ai.assistance.operit.core.chat.hooks.PromptTurn
import com.ai.assistance.operit.core.chat.hooks.PromptTurnKind
import com.ai.assistance.operit.core.chat.hooks.toPromptTurns
import com.ai.assistance.operit.data.api.ClaudeOAuthProtocol
import com.ai.assistance.operit.data.model.ApiProviderType
import com.ai.assistance.operit.data.model.ModelOption
import com.ai.assistance.operit.data.model.ModelParameter
import com.ai.assistance.operit.data.model.ToolPrompt
import com.ai.assistance.operit.data.preferences.ApiPreferences
import com.ai.assistance.operit.data.stats.ProviderUsageNormalizer
import com.ai.assistance.operit.data.stats.ProviderUsageSnapshot
import com.ai.assistance.operit.data.stats.TokenCostCalculator.saturatedAdd
import com.ai.assistance.operit.api.chat.llmprovider.EndpointCompleter
import com.ai.assistance.operit.util.ChatUtils
import com.ai.assistance.operit.util.HttpLogSanitizer
import com.ai.assistance.operit.util.StreamingJsonXmlConverter
import com.ai.assistance.operit.util.ChatMarkupRegex
import com.ai.assistance.operit.util.TokenCacheManager
import com.ai.assistance.operit.util.exceptions.UserCancellationException
import com.ai.assistance.operit.util.stream.MutableSharedStream
import com.ai.assistance.operit.util.stream.SharedStream
import com.ai.assistance.operit.util.stream.Stream
import com.ai.assistance.operit.util.stream.StreamCollector
import com.ai.assistance.operit.util.stream.TextStreamEvent
import com.ai.assistance.operit.util.stream.TextStreamEventType
import com.ai.assistance.operit.util.stream.withEventChannel
import com.ai.assistance.operit.util.stream.stream
import com.ai.assistance.operit.api.chat.llmprovider.MediaLinkParser
import java.io.IOException
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import java.util.UUID
import kotlinx.coroutines.*
import okhttp3.*
import okhttp3.MediaType.Companion.toMediaType
import org.json.JSONArray
import org.json.JSONObject

/** Anthropic Claude API的实现，处理Claude特有的API格式 */
internal fun shouldPropagateClaudeCancellation(isManuallyCancelled: Boolean): Boolean =
    isManuallyCancelled

internal fun applyCallerSuppliedClaudeThinkingParameters(
    requestJson: JSONObject,
    modelParameters: List<ModelParameter<*>>,
    enableThinking: Boolean = true,
): Boolean {
    if (!enableThinking) {
        return false
    }

    fun parseObjectParameter(apiName: String): JSONObject? {
        val rawValue =
            modelParameters
                .lastOrNull { it.apiName == apiName && it.isEnabled }
                ?.currentValue
                ?.toString()
                ?.trim()
                ?.takeIf(String::isNotEmpty)
                ?: return null
        return runCatching { JSONObject(rawValue) }
            .getOrElse { error ->
                runCatching {
                    AppLogger.w(
                        "ClaudeProvider",
                        "Ignoring malformed caller-supplied $apiName object",
                        error,
                    )
                }
                null
            }
    }

    val explicitThinking =
        parseObjectParameter("thinking")
    val explicitOutputConfig =
        parseObjectParameter("output_config")

    explicitThinking?.let { requestJson.put("thinking", it) }
    explicitOutputConfig?.let { requestJson.put("output_config", it) }
    return explicitThinking != null
}

class ClaudeProvider(
    private val apiEndpoint: String,
    private val apiKeyProvider: ApiKeyProvider,
    private val modelName: String,
    private val client: OkHttpClient,
    private val customHeaders: Map<String, String> = emptyMap(),
    private val providerType: ApiProviderType = ApiProviderType.ANTHROPIC,
    private val supportsVision: Boolean = true,
    private val enableToolCall: Boolean = false, // 是否启用Tool Call接口（预留，Claude有原生tool支持）
    private val enableClaude1hPromptCache: Boolean = false,
    private val configId: String = "",
) : AIService {
    internal val mediaBudget = MediaRequestBudget(images = supportsVision, toolImages = !enableToolCall)
    // private val client: OkHttpClient = HttpClientFactory.instance

    private val JSON = "application/json".toMediaType()
    private val ANTHROPIC_VERSION = "2023-06-01" // Claude API版本
    private val PROMPT_CACHE_CONTROL_TYPE = "ephemeral"
    private val EMPTY_MESSAGE_TEXT = "[Empty]"

    // 当前活跃的Call对象，用于取消流式传输
    private var activeCall: Call? = null
    private var activeResponse: Response? = null
    @Volatile private var isManuallyCancelled = false

    /**
     * Claude Pro/Max 订阅凭证走 Claude Code 的 OAuth 协议：Bearer 认证、额外的 beta 头、
     * 必须置于首位的身份 system 块，以及带前缀的工具名。
     */
    private val isClaudeAccount: Boolean
        get() = providerType == ApiProviderType.CLAUDE_ACCOUNT

    /** 响应中的工具名去掉订阅前缀，保持上层执行时使用原始名称。 */
    private fun modelToolName(wireName: String): String =
        if (isClaudeAccount) ClaudeOAuthProtocol.modelToolName(wireName) else wireName

    /** 发往订阅 OAuth 的工具名加上前缀；其余情况原样发出。 */
    private fun wireToolName(name: String): String =
        if (isClaudeAccount) ClaudeOAuthProtocol.wireToolName(name) else name

    /**
     * 将运行时探测到的 thinking 格式与菜单使用的配置/模型键关联。
     */
    private val thinkingFormatKey =
        ClaudeThinkingFormatState.key(
            configId = configId,
            providerTypeId = providerType.name,
            apiEndpoint = apiEndpoint,
            modelName = modelName,
        )

    private data class BuiltRequestBody(
        val body: RequestBody,
        val thinkingFormat: ClaudeThinkingFormat?,
    )

    /**
     * 由客户端错误（如4xx状态码）触发的API异常，是否重试由统一策略决定
     */
    class NonRetriableException(
        message: String,
        override val statusCode: Int,
        cause: Throwable? = null
    ) : IOException(message, cause), HttpStatusCodeException

    // 添加token计数器
    private val tokenCacheManager = TokenCacheManager()

    // 公开token计数
    override val inputTokenCount: Int
        get() = tokenCacheManager.totalInputTokenCount
    override val cachedInputTokenCount: Int
        get() = tokenCacheManager.cachedInputTokenCount
    override val outputTokenCount: Int
        get() = tokenCacheManager.outputTokenCount

    // 供应商:模型标识符
    override val providerModel: String
        get() = "${providerType.name}:$modelName"

    // 重置token计数
    override fun resetTokenCounts() {
        tokenCacheManager.resetTokenCounts()
    }

    private fun logLargeString(tag: String, message: String, prefix: String = "") {
        val maxLogSize = 3000
        if (message.length > maxLogSize) {
            // 向上取整，否则长度正好整除时会多输出一个空块
            val chunkCount = (message.length + maxLogSize - 1) / maxLogSize
            for (i in 0 until chunkCount) {
                val start = i * maxLogSize
                val end = minOf((i + 1) * maxLogSize, message.length)
                val chunkMessage = message.substring(start, end)
                AppLogger.d(tag, "$prefix Part ${i + 1}/$chunkCount: $chunkMessage")
            }
        } else {
            AppLogger.d(tag, "$prefix$message")
        }
    }

    private fun logFinalOutput(content: CharSequence, prefix: String = "Claude final output: ") {
        if (!AppLogger.logResponseBodies) return
        val finalOutput = content.toString()
        if (finalOutput.isBlank()) {
            AppLogger.d("AIService", "${prefix.trimEnd()}[empty]")
            return
        }
        logLargeString("AIService", finalOutput, prefix)
    }

    // 取消当前流式传输
    override fun cancelStreaming() {
        isManuallyCancelled = true

        // 1. 强制关闭 Response（这会立即中断流读取操作）
        activeResponse?.let {
            try {
                it.close()
                AppLogger.d("AIService", "已强制关闭Response流")
            } catch (e: Exception) {
                AppLogger.w("AIService", "关闭Response时出错: ${e.message}")
            }
        }
        activeResponse = null

        // 2. 取消 Call
        activeCall?.let {
            if (!it.isCanceled()) {
                it.cancel()
                AppLogger.d("AIService", "已取消当前流式传输，Call已中断")
            }
        }
        activeCall = null

        AppLogger.d("AIService", "取消标志已设置，流读取将立即被中断")
    }

    /** Anthropic 的输入、缓存读取和写入可分散在同一响应的多个 SSE 事件中。 */
    private class ResponseInputUsage {
        private var input: Long? = null
        private var promptIncludingCache: Long? = null
        private var read: Long? = null
        private var write: Long? = null

        fun update(usage: JSONObject, snapshot: ProviderUsageSnapshot, counts: TokenCacheManager): ProviderUsageSnapshot {
            if (snapshot.uncachedInputTokens == null && snapshot.cachedInputTokens == null &&
                snapshot.cacheWriteTokens == null) return snapshot

            usage.optLong("input_tokens", -1).takeIf { it >= 0 }?.let { input = it }
            usage.optLong("prompt_tokens", -1).takeIf { it >= 0 }?.let { promptIncludingCache = it }
            snapshot.cachedInputTokens?.let { read = it }
            snapshot.cacheWriteTokens?.let { write = it }
            val cached = read
            val created = write
            val nativeInput = input
            val prompt = promptIncludingCache
            val uncached = nativeInput ?: if (prompt != null && cached != null) (prompt - cached).coerceAtLeast(0) else null
            // UI 实时显示已知用量，账本与下一轮上下文基准只使用可以确定的总量。
            val max = Int.MAX_VALUE.toLong()
            counts.updateActualTokens(
                actualInput = saturatedAdd(uncached ?: prompt ?: 0, created ?: 0).coerceAtMost(max).toInt(),
                cachedInput = (cached ?: 0).coerceAtMost(max).toInt(),
            )
            val total = when {
                nativeInput != null && cached != null && created != null ->
                    saturatedAdd(saturatedAdd(nativeInput, cached), created)
                prompt != null && created != null -> saturatedAdd(prompt, created)
                snapshot.completeSnapshot -> unsplitInputAtStop()
                else -> null
            }
            val reportsUncached = snapshot.uncachedInputTokens != null ||
                (nativeInput == null && snapshot.cachedInputTokens != null)
            return snapshot.copy(totalInputTokens = total, uncachedInputTokens = if (reportsUncached) uncached else null)
        }

        // 只给 input_tokens 或 prompt_tokens 时，等响应结束确认没有缓存分量再沿用旧总量语义。
        fun unsplitInputAtStop(): Long? = if (read == null && write == null) input ?: promptIncludingCache else null
    }

    private suspend fun applyAnthropicUsage(
        usage: JSONObject?,
        onTokensUpdated: suspend (input: Int, cachedInput: Int, output: Int) -> Unit,
        source: String,
        overwriteOutputTokens: Boolean,
        onUsageReported: (suspend (com.ai.assistance.operit.data.stats.ProviderUsageSnapshot, attempt: Int) -> Unit)? = null,
        attemptNumber: Int = 1,
        completeSnapshot: Boolean = false,
        responseInput: ResponseInputUsage = ResponseInputUsage(),
    ): Boolean {
        usage ?: return false
        val snapshot = ProviderUsageNormalizer.anthropic(usage, completeSnapshot)?.let {
            responseInput.update(usage, it, tokenCacheManager)
        }
        val output = snapshot?.outputTokens ?: usage.optLong("completion_tokens", -1).takeIf { it >= 0 }
        if (snapshot == null && output == null) return false

        if (overwriteOutputTokens && output != null) {
            tokenCacheManager.setOutputTokens(output.coerceAtMost(Int.MAX_VALUE.toLong()).toInt())
        }

        AppLogger.d(
            "AIService",
            "Claude[$source]Token: 输入=${tokenCacheManager.totalInputTokenCount}, 缓存=${tokenCacheManager.cachedInputTokenCount}, 输出=${tokenCacheManager.outputTokenCount}"
        )

        onTokensUpdated(
            tokenCacheManager.totalInputTokenCount,
            tokenCacheManager.cachedInputTokenCount,
            tokenCacheManager.outputTokenCount
        )
        if (snapshot != null) onUsageReported?.invoke(snapshot, attemptNumber)
        return true
    }

    // ==================== Tool Call 支持 ====================

    /**
     * XML转义/反转义工具
     */
    private object XmlEscaper {
        fun escape(text: String): String {
            return text.replace("&", "&amp;")
                    .replace("<", "&lt;")
                    .replace(">", "&gt;")
                    .replace("\"", "&quot;")
                    .replace("'", "&apos;")
        }

        fun unescape(text: String): String {
            return text.replace("&lt;", "<")
                    .replace("&gt;", ">")
                    .replace("&quot;", "\"")
                    .replace("&apos;", "'")
                    .replace("&amp;", "&")
        }
    }

    private fun sanitizeToolCallId(raw: String): String {
        val sb = StringBuilder(raw.length)
        for (ch in raw) {
            if ((ch in 'a'..'z') || (ch in 'A'..'Z') || (ch in '0'..'9') || ch == '_' || ch == '-') {
                sb.append(ch)
            } else {
                sb.append('_')
            }
        }
        var out = sb.toString().replace(Regex("_+"), "_")
        out = out.trim('_')
        return if (out.isEmpty()) "toolu" else out
    }

    private fun stableIdHashPart(raw: String): String {
        val hash = raw.hashCode()
        val positive = if (hash == Int.MIN_VALUE) 0 else kotlin.math.abs(hash)
        var base = positive.toString(36)
        base = base.filter { it.isLetterOrDigit() }.lowercase()
        return if (base.isEmpty()) "0" else base
    }

    /**
     * 解析XML格式的tool调用，转换为Claude Tool格式
     * @return Pair<文本内容, tool_use数组>
     */
    private fun parseXmlToolCalls(content: String): Pair<String, JSONArray?> {
        if (!enableToolCall) return Pair(content, null)

        val matches = ChatMarkupRegex.toolCallPattern.findAll(content)

        if (!matches.any()) {
            return Pair(content, null)
        }

        val toolUses = JSONArray()
        var textContent = content
        var callIndex = 0

        matches.forEach { match ->
            val toolName = match.groupValues[2]
            val toolBody = match.groupValues[3]

            // 解析参数
            val input = JSONObject()

            ChatMarkupRegex.toolParamPattern.findAll(toolBody).forEach { paramMatch ->
                val paramName = paramMatch.groupValues[1]
                val paramValue = XmlEscaper.unescape(paramMatch.groupValues[2].trim())
                input.put(paramName, paramValue)
            }

            // 构建tool_use对象（Claude格式）
            val toolNamePart = sanitizeToolCallId(toolName)
            val hashPart = stableIdHashPart("${toolName}:${input}")
            val callId = sanitizeToolCallId("toolu_${toolNamePart}_${hashPart}_$callIndex")
            toolUses.put(JSONObject().apply {
                put("type", "tool_use")
                put("id", callId)
                // 这里保持模型侧原名：工具结果的配对、以及工具执行都按这个名字进行，
                // 订阅 OAuth 的前缀只在真正发出去时（queueToolUses）才加上。
                put("name", toolName)
                put("input", input)
            })

            callIndex++
            AppLogger.d("AIService", "XML→ClaudeToolUse: $toolName -> ID: $callId")

            // 从文本内容中移除tool标签
            textContent = textContent.replace(match.value, "")
        }
        
        return Pair(textContent.trim(), toolUses)
    }
    
    /**
     * 解析XML格式的tool_result，转换为Claude Tool Result格式
     * @return Pair<文本内容, tool_result数组>
     */
    private fun parseXmlToolResults(content: String): Pair<String, List<Pair<String, String>>?> {
        if (!enableToolCall) return Pair(content, null)
        
        val matches = ChatMarkupRegex.toolResultAnyPattern.findAll(content)
        
        if (!matches.any()) {
            return Pair(content, null)
        }
        
        val results = mutableListOf<Pair<String, String>>()
        var textContent = content
        matches.forEach { match ->
            val fullContent = match.groupValues[2].trim()
            val contentMatch = ChatMarkupRegex.contentTag.find(fullContent)
            val resultContent = if (contentMatch != null) {
                contentMatch.groupValues[1].trim()
            } else {
                fullContent
            }
            
            val openingTag = match.value.substringBefore('>')
            val resultName =
                ChatMarkupRegex.nameAttr.find(openingTag)?.groupValues?.getOrNull(1).orEmpty()
            results.add(Pair(resultName, resultContent))
            textContent = textContent.replace(match.value, "").trim()
            
            AppLogger.d("AIService", "解析Claude tool_result $resultName, content length=${resultContent.length}")
        }
        
        return Pair(textContent.trim(), results)
    }
    
    /**
     * 从ToolPrompt列表构建Claude格式的Tool Definitions
     */
    private fun buildToolDefinitionsForClaude(toolPrompts: List<ToolPrompt>): JSONArray {
        val tools = JSONArray()
        
        for (tool in toolPrompts) {
            tools.put(JSONObject().apply {
                // 订阅 OAuth 只接受 Claude Code 自己的工具名，因此自定义工具带前缀上线
                put("name", wireToolName(tool.name))
                // 组合description和details作为完整描述
                val fullDescription = if (tool.details.isNotEmpty()) {
                    "${tool.description}\n${tool.details}"
                } else {
                    tool.description
                }
                put("description", fullDescription)
                
                // 使用结构化参数构建input_schema
                val inputSchema = buildSchemaFromStructured(tool.parametersStructured ?: emptyList())
                put("input_schema", inputSchema)
            })
        }
        
        return tools
    }
    
    /**
     * 从结构化参数构建JSON Schema（Claude格式）
     */
    private fun buildSchemaFromStructured(params: List<com.ai.assistance.operit.data.model.ToolParameterSchema>): JSONObject {
        val schema = JSONObject().apply {
            put("type", "object")
        }
        
        val properties = JSONObject()
        val required = JSONArray()
        
        for (param in params) {
            properties.put(param.name, JSONObject().apply {
                put("type", param.type)
                put("description", param.description)
                if (param.default != null) {
                    put("default", param.default)
                }
            })
            
            if (param.required) {
                required.put(param.name)
            }
        }
        
        schema.put("properties", properties)
        if (required.length() > 0) {
            schema.put("required", required)
        }
        
        return schema
    }
    
    /**
     * 构建包含文本和图片的content数组
     */
    private fun appendTextContentBlock(target: JSONArray, text: String): Boolean {
        if (text.isBlank()) {
            return false
        }
        target.put(JSONObject().apply {
            put("type", "text")
            put("text", text)
        })
        return true
    }

    private fun nonEmptyContentText(text: String): String {
        return if (text.isBlank()) EMPTY_MESSAGE_TEXT else text
    }

    private fun buildContentArray(text: String, allowEmptyArray: Boolean = false): JSONArray {
        val contentArray = JSONArray()

        val textAfterMediaRemoval = if (MediaLinkParser.hasMediaLinks(text)) {
            AppLogger.w("AIService", "检测到音视频链接，但Claude格式当前仅支持图片，多媒体链接将被移除")
            MediaLinkParser.removeMediaLinks(text).trim()
        } else {
            text
        }
        
        // 检查是否包含图片链接
        if (MediaLinkParser.hasImageLinks(textAfterMediaRemoval)) {
            val textWithoutLinks = MediaLinkParser.removeImageLinks(textAfterMediaRemoval).trim()

            if (supportsVision) {
                MediaLinkParser.extractImageLinks(textAfterMediaRemoval).forEach { link ->
                    contentArray.put(JSONObject().apply {
                        put("type", "image")
                        put("source", JSONObject().apply {
                            put("type", "base64")
                            put("media_type", link.mimeType)
                            put("data", link.base64Data)
                        })
                    })
                }
            } else {
                AppLogger.d("AIService", "当前Claude模型未启用识图，图片链接已省略")
            }

            // 添加文本（如果有）
            appendTextContentBlock(contentArray, textWithoutLinks)
        } else {
            // 纯文本消息
            appendTextContentBlock(contentArray, textAfterMediaRemoval)
        }

        if (!allowEmptyArray && contentArray.length() == 0) {
            AppLogger.d("AIService", "发现空的Claude消息，填充为[空消息]")
            appendTextContentBlock(contentArray, EMPTY_MESSAGE_TEXT)
        }
        
        return contentArray
    }

    private fun appendContentBlocks(target: JSONArray, blocks: JSONArray) {
        for (index in 0 until blocks.length()) {
            target.put(blocks.get(index))
        }
    }

    private data class ClaudeSerializedHistory(
        val messagesArray: JSONArray,
        val systemBlocks: JSONArray?
    )

    private fun cacheControlObject(): JSONObject {
        return JSONObject().apply {
            put("type", PROMPT_CACHE_CONTROL_TYPE)
            if (enableClaude1hPromptCache) {
                put("ttl", "1h")
            }
        }
    }

    private fun attachCacheControlIfAbsent(block: JSONObject): Boolean {
        if (block.has("cache_control")) {
            return false
        }
        block.put("cache_control", cacheControlObject())
        return true
    }

    private fun findLastContentBlock(messagesArray: JSONArray): JSONObject? {
        for (messageIndex in messagesArray.length() - 1 downTo 0) {
            val messageObject = messagesArray.optJSONObject(messageIndex) ?: continue
            val contentArray = messageObject.optJSONArray("content") ?: continue
            for (contentIndex in contentArray.length() - 1 downTo 0) {
                val contentBlock = contentArray.optJSONObject(contentIndex)
                if (contentBlock != null) {
                    return contentBlock
                }
            }
        }
        return null
    }

    private fun applyStableCacheBreakpoints(
        tools: JSONArray?,
        systemBlocks: JSONArray?,
        messagesArray: JSONArray
    ): Int {
        var breakpoints = 0

        if (tools != null && tools.length() > 0) {
            val lastTool = tools.optJSONObject(tools.length() - 1)
            if (lastTool != null && attachCacheControlIfAbsent(lastTool)) {
                breakpoints++
            }
        }

        if (systemBlocks != null && systemBlocks.length() > 0) {
            val lastSystemBlock = systemBlocks.optJSONObject(systemBlocks.length() - 1)
            if (lastSystemBlock != null && attachCacheControlIfAbsent(lastSystemBlock)) {
                breakpoints++
            }
        }

        val lastMessageBlock = findLastContentBlock(messagesArray)
        if (lastMessageBlock != null && attachCacheControlIfAbsent(lastMessageBlock)) {
            breakpoints++
        }

        return breakpoints
    }

    private fun buildComparableHistory(
        systemBlocks: JSONArray?,
        messagesArray: JSONArray
    ): List<Pair<String, String>> {
        val comparableHistory = mutableListOf<Pair<String, String>>()

        if (systemBlocks != null && systemBlocks.length() > 0) {
            comparableHistory.add("system" to stableJsonValue(systemBlocks))
        }

        for (messageIndex in 0 until messagesArray.length()) {
            val messageObject = messagesArray.optJSONObject(messageIndex) ?: continue
            val role = messageObject.optString("role")
            val contentArray = messageObject.optJSONArray("content") ?: JSONArray()
            comparableHistory.add(role to stableJsonValue(contentArray))
        }

        return comparableHistory
    }

    private fun stableJsonValue(value: Any?): String {
        return when (value) {
            null -> "null"
            is JSONObject -> {
                val keys = mutableListOf<String>()
                val iterator = value.keys()
                while (iterator.hasNext()) {
                    keys.add(iterator.next())
                }
                keys.sort()
                keys.joinToString(prefix = "{", postfix = "}") { key ->
                    "\"$key\":${stableJsonValue(value.opt(key))}"
                }
            }
            is JSONArray -> {
                (0 until value.length()).joinToString(prefix = "[", postfix = "]") { index ->
                    stableJsonValue(value.opt(index))
                }
            }
            is String -> JSONObject.quote(value)
            is Number,
            is Boolean -> value.toString()
            else -> JSONObject.quote(value.toString())
        }
    }

    private fun buildSerializedHistory(
        chatHistory: List<PromptTurn>,
        preserveThinkInHistory: Boolean
    ): ClaudeSerializedHistory {
        val messagesArray = JSONArray()
        val effectiveHistory =
            StructuredToolCallBridge.compileHistoryForProvider(
                chatHistory,
                useToolCall = enableToolCall
            )

        val systemMessages = effectiveHistory.filter { it.kind == PromptTurnKind.SYSTEM }
        val systemPrompt =
            systemMessages
                .takeIf { it.isNotEmpty() }
                ?.joinToString("\n\n") { it.content }
        val systemBlocks =
            systemPrompt
                ?.takeIf { it.isNotBlank() }
                ?.let { prompt ->
                    JSONArray().put(
                        JSONObject().apply {
                            put("type", "text")
                            put("text", prompt)
                        }
                    )
                }

        val historyWithoutSystem = effectiveHistory.filter { it.kind != PromptTurnKind.SYSTEM }
        var queuedAssistantToolText: String? = null
        var queuedToolUses = JSONArray()
        val queuedOpenToolUses = mutableListOf<StructuredToolCallBridge.OpenToolCall>()
        val openToolUses = mutableListOf<StructuredToolCallBridge.OpenToolCall>()
        var nextToolUseOrdinal = 0

        fun generatedToolUseId(ordinal: Int): String {
            val raw = "${stableIdHashPart("tool_use:$ordinal")}_$ordinal"
            val cleaned = raw.filter { it.isLetterOrDigit() }
            val suffix = when {
                cleaned.isEmpty() -> "toolu00000"
                cleaned.length == 9 -> cleaned
                cleaned.length > 9 -> cleaned.takeLast(9)
                else -> (cleaned + stableIdHashPart(raw) + "000000000").take(9)
            }
            return "toolu_$suffix"
        }

        fun appendQueuedAssistantToolText(text: String) {
            if (text.isBlank()) return
            queuedAssistantToolText =
                if (queuedAssistantToolText.isNullOrBlank()) {
                    text
                } else {
                    queuedAssistantToolText + "\n" + text
                }
        }

        fun queueToolUses(textContent: String, toolUses: JSONArray) {
            appendQueuedAssistantToolText(textContent)
            for (i in 0 until toolUses.length()) {
                val sourceToolUse = toolUses.optJSONObject(i) ?: continue
                val toolUse = JSONObject(sourceToolUse.toString())
                val toolUseId = generatedToolUseId(nextToolUseOrdinal++)
                toolUse.put("id", toolUseId)
                // 声明与回放的工具名必须一致：订阅 OAuth 只接受带前缀的自定义工具名，
                // 而配对与执行用的名字（下面的 OpenToolCall）仍是模型侧原名。
                decodeProviderToolName(toolUse.opt("name"))?.let { toolUse.put("name", wireToolName(it)) }
                queuedToolUses.put(toolUse)
                queuedOpenToolUses.add(
                    StructuredToolCallBridge.OpenToolCall(
                        toolUseId,
                        StructuredToolCallBridge.toolCallName(sourceToolUse)
                    )
                )
            }
        }

        fun emitQueuedToolUsesIfNeeded() {
            if (queuedToolUses.length() == 0) return

            val contentArray = JSONArray()
            if (!queuedAssistantToolText.isNullOrBlank()) {
                appendContentBlocks(contentArray, buildContentArray(queuedAssistantToolText!!))
            }
            for (i in 0 until queuedToolUses.length()) {
                contentArray.put(queuedToolUses.getJSONObject(i))
            }

            messagesArray.put(
                JSONObject().apply {
                    put("role", "assistant")
                    put("content", contentArray)
                }
            )

            openToolUses.addAll(queuedOpenToolUses)
            queuedAssistantToolText = null
            queuedToolUses = JSONArray()
            queuedOpenToolUses.clear()
        }

        fun appendCancelledOpenToolUses(target: JSONArray, reason: String): Boolean {
            emitQueuedToolUsesIfNeeded()
            if (openToolUses.isEmpty()) return false

            AppLogger.w(
                "AIService",
                "发现未完成的tool_use，按缺失结果补齐: count=${openToolUses.size}, reason=$reason"
            )
            for (openToolUse in openToolUses) {
                target.put(
                    JSONObject().apply {
                        put("type", "tool_result")
                        put("tool_use_id", openToolUse.id)
                        put(
                            "content",
                            StructuredToolCallBridge.unmatchedToolResultContent(
                                reason,
                                openToolUse.matchingName
                            )
                        )
                    }
                )
            }
            openToolUses.clear()
            return true
        }

        fun flushOpenToolUsesAsCancelled(reason: String) {
            val contentArray = JSONArray()
            if (!appendCancelledOpenToolUses(contentArray, reason)) return
            messagesArray.put(
                JSONObject().apply {
                    put("role", "user")
                    put("content", contentArray)
                }
            )
        }

        for (turn in historyWithoutSystem) {
            val content =
                if (!preserveThinkInHistory && turn.kind == PromptTurnKind.ASSISTANT) {
                    ChatUtils.removeThinkingContent(turn.content)
                } else {
                    turn.content
                }

            if (enableToolCall) {
                when (turn.kind) {
                    PromptTurnKind.SYSTEM -> Unit

                    PromptTurnKind.ASSISTANT -> {
                        val (textContent, toolUses) = parseXmlToolCalls(content)
                        if (toolUses != null && toolUses.length() > 0) {
                            if (openToolUses.isNotEmpty()) {
                                flushOpenToolUsesAsCancelled("assistant_tool_use_before_result")
                            }
                            queueToolUses(textContent, toolUses)
                        } else {
                            flushOpenToolUsesAsCancelled("assistant_boundary")
                            messagesArray.put(
                                JSONObject().apply {
                                    put("role", "assistant")
                                    put("content", buildContentArray(content))
                                }
                            )
                        }
                    }

                    PromptTurnKind.TOOL_CALL -> {
                        val (textContent, toolUses) = parseXmlToolCalls(content)
                        if (toolUses != null && toolUses.length() > 0) {
                            if (openToolUses.isNotEmpty()) {
                                flushOpenToolUsesAsCancelled("typed_tool_use_before_result")
                            }
                            queueToolUses(textContent, toolUses)
                        } else {
                            flushOpenToolUsesAsCancelled("typed_tool_call_without_payload")
                            messagesArray.put(
                                JSONObject().apply {
                                    put("role", "assistant")
                                    put("content", buildContentArray(content))
                                }
                            )
                        }
                    }

                    PromptTurnKind.USER,
                    PromptTurnKind.SUMMARY -> {
                        val contentArray = JSONArray()
                        appendCancelledOpenToolUses(contentArray, "user_boundary")
                        appendContentBlocks(
                            contentArray,
                            buildContentArray(
                                content,
                                allowEmptyArray = contentArray.length() > 0
                            )
                        )
                        messagesArray.put(
                            JSONObject().apply {
                                put("role", "user")
                                put("content", contentArray)
                            }
                        )
                    }

                    PromptTurnKind.TOOL_RESULT -> {
                        emitQueuedToolUsesIfNeeded()
                        val (textContent, toolResults) = parseXmlToolResults(content)
                        val resultsList = toolResults ?: emptyList()

                            if (resultsList.isNotEmpty() && openToolUses.isNotEmpty()) {
                                val contentArray = JSONArray()
                                val matchedCalls =
                                    StructuredToolCallBridge.consumeMatchingToolCalls(
                                        openToolUses,
                                        resultsList.map { it.first }
                                    )
                                matchedCalls.forEach { matchedCall ->
                                    val resultContent = resultsList[matchedCall.resultIndex].second
                                    contentArray.put(
                                        JSONObject().apply {
                                            put("type", "tool_result")
                                            put("tool_use_id", matchedCall.call.id)
                                            put("content", nonEmptyContentText(resultContent))
                                        }
                                    )
                                    AppLogger.d(
                                        "AIService",
                                        "历史XML→ClaudeToolResult: ID=${matchedCall.call.id}, content length=${resultContent.length}"
                                    )
                                }

                                if (matchedCalls.size < resultsList.size) {
                                    AppLogger.w(
                                        "AIService",
                                        "发现未匹配的tool_result: ${resultsList.size - matchedCalls.size}"
                                    )
                                }

                                appendCancelledOpenToolUses(contentArray, "tool_result_partial_batch")

                                if (textContent.isNotEmpty()) {
                                    appendContentBlocks(contentArray, buildContentArray(textContent))
                                }

                            messagesArray.put(
                                JSONObject().apply {
                                    put("role", "user")
                                    put("content", contentArray)
                                }
                            )
                        } else {
                            val contentArray = JSONArray()
                            appendCancelledOpenToolUses(contentArray, "tool_result_without_structured_match")
                            if (textContent.isNotEmpty()) {
                                appendContentBlocks(contentArray, buildContentArray(textContent))
                            }
                            if (contentArray.length() > 0) {
                                messagesArray.put(
                                    JSONObject().apply {
                                        put("role", "user")
                                        put("content", contentArray)
                                    }
                                )
                            }
                        }
                    }
                }
            } else {
                val claudeRole =
                    when (turn.kind) {
                        PromptTurnKind.ASSISTANT,
                        PromptTurnKind.TOOL_CALL -> "assistant"
                        else -> "user"
                    }
                val contentArray = buildContentArray(content)
                val messageObject = JSONObject()
                messageObject.put("role", claudeRole)
                messageObject.put("content", contentArray)
                messagesArray.put(messageObject)
            }
        }

        flushOpenToolUsesAsCancelled("history_end")

        return ClaudeSerializedHistory(
            messagesArray = messagesArray,
            systemBlocks = systemBlocks
        )
    }

    /**
     * 构建Claude的消息体和计算Token的核心逻辑
     */
    private fun buildMessagesAndCountTokens(
            chatHistory: List<PromptTurn>,
            preserveThinkInHistory: Boolean,
            tools: JSONArray?,
            requestParameters: JSONObject,
    ): Triple<JSONArray, JSONArray?, Int> {
        val serializedHistory = buildSerializedHistory(chatHistory, preserveThinkInHistory)
        val effectiveTools = tools ?: requestParameters.optJSONArray("tools")
        val customSystem = if (!isClaudeAccount && serializedHistory.systemBlocks == null) {
            requestParameters.optJSONArray("system")
        } else null
        fun hasCacheControl(blocks: JSONArray?): Boolean =
            blocks != null && (0 until blocks.length()).any { blocks.optJSONObject(it)?.has("cache_control") == true }

        // 显式配置决定断点的位置和 TTL；叠加默认断点可能超过四个或打乱 TTL 顺序。
        val callerControlsCache = requestParameters.has("cache_control") ||
            (tools == null && hasCacheControl(effectiveTools)) || hasCacheControl(customSystem)
        val breakpointsApplied =
            if (callerControlsCache) 0 else applyStableCacheBreakpoints(
                tools = tools,
                systemBlocks = serializedHistory.systemBlocks,
                messagesArray = serializedHistory.messagesArray
            )
        val toolsJson = effectiveTools?.takeIf { it.length() > 0 }?.toString()
        val comparableHistory =
            buildComparableHistory(
                systemBlocks = serializedHistory.systemBlocks ?: customSystem,
                messagesArray = serializedHistory.messagesArray
            )
        val tokenCount =
            tokenCacheManager.calculateInputTokens(
                comparableHistory,
                toolsJson
            )
        AppLogger.d("AIService", "Claude显式缓存断点已应用: count=$breakpointsApplied")
        return Triple(
            serializedHistory.messagesArray,
            serializedHistory.systemBlocks,
            tokenCount
        )
    }
    override suspend fun calculateInputTokens(
            chatHistory: List<PromptTurn>,
            availableTools: List<ToolPrompt>?
    ): Int {
        val serializedHistory = buildSerializedHistory(chatHistory, preserveThinkInHistory = false)
        val tools =
            if (enableToolCall && availableTools != null && availableTools.isNotEmpty()) {
                buildToolDefinitionsForClaude(availableTools).takeIf { it.length() > 0 }
            } else {
                null
            }
        applyStableCacheBreakpoints(
            tools = tools,
            systemBlocks = serializedHistory.systemBlocks,
            messagesArray = serializedHistory.messagesArray
        )
        val toolsJson = tools?.toString()
        val comparableHistory =
            buildComparableHistory(
                systemBlocks = serializedHistory.systemBlocks,
                messagesArray = serializedHistory.messagesArray
            )
        return tokenCacheManager.calculateInputTokens(
            comparableHistory,
            toolsJson,
            updateState = false
        )
    }

    // 创建Claude API请求体
    private fun createRequestBody(
            context: Context,
            chatHistory: List<PromptTurn>,
            modelParameters: List<ModelParameter<*>> = emptyList(),
            enableThinking: Boolean,
            stream: Boolean = true,
            availableTools: List<ToolPrompt>? = null,
            preserveThinkInHistory: Boolean = false
    ): BuiltRequestBody {
        val jsonObject = JSONObject()
        jsonObject.put("model", modelName)
        jsonObject.put("stream", stream)

        // 添加已启用的模型参数
        addParameters(jsonObject, modelParameters)

        val maxTokensValue =
            applyClaudeEffectiveMaxTokensParameter(
                requestJson = jsonObject,
                providerType = providerType,
                modelName = modelName,
                modelParameters = modelParameters,
            )

        // 添加 Tool Call 工具定义（如果启用且有可用工具）
        var tools: JSONArray? = null
        if (enableToolCall && availableTools != null && availableTools.isNotEmpty()) {
            val builtTools = buildToolDefinitionsForClaude(availableTools)
            if (builtTools.length() > 0) {
                tools = builtTools
                jsonObject.put("tools", builtTools)
                AppLogger.d("AIService", "已添加 ${builtTools.length()} 个 Claude Tool Definitions")
            }
        }

        val (messagesArray, systemBlocks, _) =
            buildMessagesAndCountTokens(chatHistory, preserveThinkInHistory, tools, jsonObject)

        jsonObject.put("messages", messagesArray)

        // Claude对系统消息的处理有所不同，它使用system参数
        val effectiveSystemBlocks =
            if (isClaudeAccount) claudeCodeSystemBlocks(systemBlocks) else systemBlocks
        if (effectiveSystemBlocks != null) {
            jsonObject.put("system", effectiveSystemBlocks)
        }

        // 添加 extended/adaptive thinking 支持；显式调用方参数优先于默认推断。
        val hasExplicitThinking =
            applyCallerSuppliedClaudeThinkingParameters(
                requestJson = jsonObject,
                modelParameters = modelParameters,
                enableThinking = enableThinking,
            )
        var appliedThinkingFormat: ClaudeThinkingFormat? = null
        if (!hasExplicitThinking && enableThinking) {
            val format = getThinkingFormat()
            appliedThinkingFormat = format
            when (format) {
                ClaudeThinkingFormat.ADAPTIVE -> {
                    // adaptive thinking: thinking.type=adaptive + display=summarized
                    // Opus 4.8/4.7 default display to "omitted" (empty thinking),
                    // must explicitly set "summarized" to receive thinking content.
                    val thinkingObject = JSONObject()
                    thinkingObject.put("type", "adaptive")
                    thinkingObject.put("display", "summarized")
                    jsonObject.put("thinking", thinkingObject)

                    AppLogger.d("AIService", "启用Claude adaptive thinking, display=summarized")
                }
                ClaudeThinkingFormat.ENABLED -> {
                    // enabled thinking: thinking.type=enabled + budget_tokens
                    val thinkingObject = JSONObject()
                    thinkingObject.put("type", "enabled")

                    val budgetTokensValue =
                        resolveClaudeThinkingBudgetTokens(modelParameters, maxTokensValue)
                    thinkingObject.put("budget_tokens", budgetTokensValue)

                    jsonObject.put("thinking", thinkingObject)
                    AppLogger.d("AIService", "启用Claude extended thinking, budget_tokens=$budgetTokensValue")
                }
            }
        }

        if (AppLogger.logRequestBodies) {
            RequestBodyLog.write("AIService", "Claude请求体: ", jsonObject)
        }
        return BuiltRequestBody(
            body = JsonBytesRequestBody(jsonObject.toString().toByteArray(Charsets.UTF_8), JSON),
            thinkingFormat = appliedThinkingFormat,
        )
    }

    /**
     * 订阅 OAuth 请求要求首个 system 块是 Claude Code 的身份标识，其余系统提示依次排在其后。
     * 没有系统提示时同样要单独发送该身份块。
     */
    private fun claudeCodeSystemBlocks(systemBlocks: JSONArray?): JSONArray {
        val blocks =
            JSONArray().put(
                JSONObject().apply {
                    put("type", "text")
                    put("text", ClaudeOAuthProtocol.SYSTEM_INSTRUCTION)
                }
            )
        if (systemBlocks != null) {
            for (index in 0 until systemBlocks.length()) {
                systemBlocks.opt(index)?.let { blocks.put(it) }
            }
        }
        return blocks
    }

    /**
     * 判断模型是否推荐使用 adaptive thinking 格式。
     * 仅做启发式匹配，覆盖已知官方模型家族和常见中转命名。
     */
    private fun prefersAdaptiveThinking(): Boolean {
        return prefersClaudeAdaptiveThinkingModel(modelName)
    }

    /**
     * 获取当前模型应使用的 thinking 格式。
     * 优先返回缓存值（包含回退后的正确结果）；
     * 无缓存时根据模型名启发式推断。
     */
    private fun getThinkingFormat(): ClaudeThinkingFormat {
        return ClaudeThinkingFormatState.get(thinkingFormatKey)
            ?: if (prefersAdaptiveThinking()) ClaudeThinkingFormat.ADAPTIVE
            else ClaudeThinkingFormat.ENABLED
    }

    /**
     * 在检测到 API 返回 thinking type 不兼容的 400 错误后，
     * 翻转当前缓存的 thinking 格式并记录日志。
     */
    private fun flipThinkingFormat(failedFormat: ClaudeThinkingFormat): ClaudeThinkingFormat {
        val flipped =
            ClaudeThinkingFormatState.transitionAfterFailure(thinkingFormatKey, failedFormat)
        AppLogger.w(
            "AIService",
            "【Claude Thinking 回退】$modelName detected thinking type incompatibility, " +
            "transitioned $failedFormat → $flipped (cached for subsequent requests)"
        )
        return flipped
    }

    /**
     * 检测异常是否由 thinking type 不兼容导致（API 返回400）。
     * 匹配关键词：thinking.type / thinking_type / "enabled" is not supported / "adaptive" is not supported
     * 同时检查 Anthropic 直接错误和通过中转平台转发的错误。
     */
    private fun isThinkingTypeError(e: Exception): Boolean {
        if (e !is NonRetriableException && e !is IOException) return false
        val msg = e.message?.lowercase() ?: return false
        // Anthropic 官方 / AWS Bedrock 的错误格式
        return msg.contains("thinking") && (
            msg.contains("is not supported") ||
            msg.contains("not supported for this model") ||
            msg.contains("type.") ||
            msg.contains("unsupported") ||
            msg.contains("invalid")
        )
    }

    // 添加模型参数
    private fun addParameters(jsonObject: JSONObject, modelParameters: List<ModelParameter<*>>) {
        for (param in modelParameters) {
            if (param.isEnabled) {
                when (param.apiName) {
                    "temperature" ->
                            jsonObject.put("temperature", (param.currentValue as Number).toFloat())
                    "top_p" -> jsonObject.put("top_p", (param.currentValue as Number).toFloat())
                    "top_k" -> jsonObject.put("top_k", (param.currentValue as Number).toInt())
                    "max_tokens" ->
                            jsonObject.put("max_tokens", (param.currentValue as Number).toInt())
                    "max_tokens_to_sample" ->
                            jsonObject.put(
                                    "max_tokens_to_sample",
                                    (param.currentValue as Number).toInt()
                            )
                    "stop_sequences" -> {
                        // 处理停止序列
                        val stopSequences = param.currentValue as? List<*>
                        if (stopSequences != null) {
                            val stopArray = JSONArray()
                            stopSequences.forEach { stopArray.put(it.toString()) }
                            jsonObject.put("stop_sequences", stopArray)
                        }
                    }
                    // 忽略thinking相关参数，因为它们会在单独的部分处理
                    "thinking",
                    "budget_tokens",
                    "output_config" -> {
                        // 忽略，在特定部分处理
                    }
                    else -> {
                        // 添加其他Claude特定参数
                        when (param.valueType) {
                            com.ai.assistance.operit.data.model.ParameterValueType.INT ->
                                    jsonObject.put(param.apiName, param.currentValue as Int)
                            com.ai.assistance.operit.data.model.ParameterValueType.FLOAT ->
                                    jsonObject.put(param.apiName, param.currentValue as Float)
                            com.ai.assistance.operit.data.model.ParameterValueType.STRING ->
                                    jsonObject.put(param.apiName, param.currentValue as String)
                            com.ai.assistance.operit.data.model.ParameterValueType.BOOLEAN ->
                                    jsonObject.put(param.apiName, param.currentValue as Boolean)
                            com.ai.assistance.operit.data.model.ParameterValueType.OBJECT -> {
                                val raw = param.currentValue.toString().trim()
                                val parsed: Any? = try {
                                    when {
                                        raw.startsWith("{") -> JSONObject(raw)
                                        raw.startsWith("[") -> JSONArray(raw)
                                        else -> null
                                    }
                                } catch (e: Exception) {
                                    AppLogger.w("AIService", "Claude OBJECT参数解析失败: ${param.apiName}", e)
                                    null
                                }
                                if (parsed != null) {
                                    jsonObject.put(param.apiName, parsed)
                                } else {
                                    jsonObject.put(param.apiName, raw)
                                }
                            }
                        }
                    }
                }
                AppLogger.d("AIService", "添加Claude参数 ${param.apiName} = ${param.currentValue}")
            }
        }
    }

    // 创建请求
    private val openCodeGoHeaders = OpenCodeGoHeaders()

    private suspend fun createRequest(requestBody: RequestBody, stream: Boolean): Request {
        val currentApiKey = apiKeyProvider.getApiKey()
        val completedEndpoint = EndpointCompleter.completeEndpoint(apiEndpoint, providerType)
        val builder =
                Request.Builder()
                        .url(completedEndpoint)
                        .post(requestBody)
                        .addHeader("anthropic-version", ANTHROPIC_VERSION)
                        .addHeader("Content-Type", "application/json")

        if (isClaudeAccount) {
            // 订阅令牌只以 Bearer 提交，并需带上 Claude Code 的 beta 与客户端指纹头
            builder.addHeader("Authorization", "Bearer $currentApiKey")
            builder.addHeader("anthropic-beta", ClaudeOAuthProtocol.OAUTH_BETA)
            builder.addHeader("User-Agent", ClaudeOAuthProtocol.USER_AGENT)
            builder.addHeader(
                "Accept",
                if (stream) "text/event-stream" else "application/json",
            )
            ClaudeOAuthProtocol.FINGERPRINT_HEADERS.forEach { (name, value) ->
                builder.addHeader(name, value)
            }
            builder.addHeader("X-Claude-Code-Session-Id", ClaudeOAuthProtocol.sessionId(currentApiKey))
            builder.addHeader("x-client-request-id", UUID.randomUUID().toString())
        } else {
            builder.addHeader("x-api-key", currentApiKey)
        }

        // 添加自定义请求头
        customHeaders.forEach { (key, value) ->
            builder.addHeader(key, value)
        }

        openCodeGoHeaders.applyTo(builder)
        val request = builder.build()
        AppLogger.d("AIService", "Claude请求URL: ${HttpLogSanitizer.urlForLog(request.url)}")
        AppLogger.d("AIService", "Claude请求头: \n${HttpLogSanitizer.headersForLog(request.headers)}")
        return request
    }

    private fun resolveRetryErrorText(context: Context, exception: Exception): String {
        return when (exception) {
            is SocketTimeoutException -> context.getString(R.string.provider_error_timeout)
            is UnknownHostException -> context.getString(R.string.provider_error_unknown_host)
            else -> exception.message?.takeIf { it.isNotBlank() }
                ?: context.getString(R.string.provider_error_network_interrupted)
        }
    }

    private suspend fun handleRetryableError(
        context: Context,
        exception: Exception,
        retryCount: Int,
        maxRetries: Int,
        enableRetry: Boolean,
        onNonFatalError: suspend (String) -> Unit,
        buildRetryMessage: (String, Int) -> String
    ): Int {
        if (exception is UserCancellationException || exception is CancellationException) {
            throw exception
        }
        if (isManuallyCancelled) {
            AppLogger.d("AIService", "【Claude】请求被用户取消，停止重试。")
            throw UserCancellationException(context.getString(R.string.openai_error_request_cancelled), exception)
        }
        // Only a new login brings the account back; retrying would only wait.
        if (exception is com.ai.assistance.operit.data.api.AccountLoginExpiredException) throw exception

        val errorText = resolveRetryErrorText(context, exception)

        if (!enableRetry || com.ai.assistance.operit.api.chat.compaction.ContextCompaction.isContextOverflow(exception)) {
            throw IOException(errorText, exception)
        }

        // A server refused the account and the pool moved to one this request has not tried:
        // trying it does not spend a retry. Once per account, so this ends with the pool.
        if (freeAccountSwitchRetry(apiKeyProvider, exception)) {
            delay(LlmRetryPolicy.nextDelayMs(1))
            return retryCount
        }

        val newRetryCount = retryCount + 1
        if (newRetryCount > maxRetries) {
            com.ai.assistance.operit.core.chat.currentLlmPerf()?.devEvent(
                com.ai.assistance.operit.core.chat.OrbitDevRecorder.EVENT_RETRY,
                context.getString(R.string.orbit_dev_event_retry_gave_up, maxRetries, errorText),
            )
            AppLogger.e("AIService", "【Claude】$errorText 且达到最大重试次数($maxRetries)", exception)
            throw IOException(
                context.getString(R.string.openai_error_connection_timeout, maxRetries, errorText),
                exception
            )
        }

        val retryDelayMs = LlmRetryPolicy.nextDelayMs(newRetryCount, exception, context)
        com.ai.assistance.operit.core.chat.currentLlmPerf()?.devEvent(
            com.ai.assistance.operit.core.chat.OrbitDevRecorder.EVENT_RETRY,
            context.getString(R.string.orbit_dev_event_retry, newRetryCount, maxRetries, retryDelayMs, errorText),
        )
        AppLogger.w("AIService", "【Claude】$errorText，将在 ${retryDelayMs}ms 后进行第 $newRetryCount 次重试...", exception)
        retryNotice(apiKeyProvider, exception, "AIService") {
            LlmRetryPolicy.notice(context, exception, retryDelayMs, newRetryCount) { buildRetryMessage(errorText, newRetryCount) }
        }
            ?.let { onNonFatalError(it) }
        delay(retryDelayMs)
        return newRetryCount
    }

    override suspend fun sendMessage(
            context: Context,
            chatHistory: List<PromptTurn>,
            modelParameters: List<ModelParameter<*>>,
            enableThinking: Boolean,
            stream: Boolean,
            availableTools: List<ToolPrompt>?,
            preserveThinkInHistory: Boolean,
            onTokensUpdated: suspend (input: Int, cachedInput: Int, output: Int) -> Unit,
            onUsageReported: (suspend (com.ai.assistance.operit.data.stats.ProviderUsageSnapshot, attempt: Int) -> Unit)?,
            onNonFatalError: suspend (error: String) -> Unit,
            enableRetry: Boolean,
            statsCategory: com.ai.assistance.operit.data.stats.TokenStatCategory?
    ): Stream<String> {
        val eventChannel = MutableSharedStream<TextStreamEvent>(replay = Int.MAX_VALUE)
        val responseStream = stream {
        isManuallyCancelled = false

        val maxRetries = LlmRetryPolicy.MAX_RETRY_ATTEMPTS
        var retryCount = 0
        var lastException: Exception? = null
        val receivedContent = StringBuilder()
        val requestSavepointId = "attempt_${UUID.randomUUID().toString().replace("-", "")}"
        var thinkingFormatFlipped = false  // limit thinking format flip to once

        suspend fun emitSavepoint(id: String) {
            eventChannel.emit(TextStreamEvent(TextStreamEventType.SAVEPOINT, id))
        }

        suspend fun emitRollback(id: String) {
            if (receivedContent.isNotEmpty()) {
                receivedContent.setLength(0)
            }
            eventChannel.emit(TextStreamEvent(TextStreamEventType.ROLLBACK, id))
        }

        fun parseAnthropicNonStreaming(jsonResponse: JSONObject): String {
            val content = jsonResponse.optJSONArray("content") ?: return ""
            if (content.length() <= 0) return ""
            val fullText = StringBuilder()
            for (i in 0 until content.length()) {
                val block = content.optJSONObject(i) ?: continue
                when (block.optString("type")) {
                    "text" -> {
                        val text = block.optString("text", "")
                        if (text.isNotEmpty()) fullText.append(text)
                    }
                    "thinking" -> {
                        val thinking = block.optString("thinking", "")
                        if (thinking.isNotEmpty()) {
                            fullText.append('\n').append(ChatUtils.PROVIDER_REASONING_OPEN_TAG)
                            fullText.append(ChatUtils.escapeProviderReasoningMarkup(thinking))
                            fullText.append("</think>\n")
                        }
                    }
                    "redacted_thinking" -> {
                    }
                    "tool_use" -> {
                        if (enableToolCall) {
                            val toolName = modelToolName(block.optProviderToolName() ?: "")
                            if (toolName.isNotEmpty()) {
                                val toolTagName = ChatMarkupRegex.generateRandomToolTagName()
                                fullText.append("\n<$toolTagName name=\"$toolName\">")
                                val input = block.optJSONObject("input")
                                if (input != null) {
                                    val converter = StreamingJsonXmlConverter()
                                    val events = converter.feed(input.toString())
                                    events.forEach { event ->
                                        when (event) {
                                            is StreamingJsonXmlConverter.Event.Tag -> fullText.append(event.text)
                                            is StreamingJsonXmlConverter.Event.Content -> fullText.append(event.text)
                                        }
                                    }
                                    val flushEvents = converter.flush()
                                    flushEvents.forEach { event ->
                                        when (event) {
                                            is StreamingJsonXmlConverter.Event.Tag -> fullText.append(event.text)
                                            is StreamingJsonXmlConverter.Event.Content -> fullText.append(event.text)
                                        }
                                    }
                                }
                                fullText.append("\n</$toolTagName>\n")
                            }
                        }
                    }
                }
            }
            return fullText.toString()
        }

        fun parseOpenAiNonStreaming(jsonResponse: JSONObject): String {
            val choices = jsonResponse.optJSONArray("choices") ?: return ""
            if (choices.length() <= 0) return ""
            val first = choices.optJSONObject(0) ?: return ""
            val messageObj = first.optJSONObject("message")
            return messageObj?.optString("content", "") ?: ""
        }

        emitSavepoint(requestSavepointId)

        AppLogger.d("AIService", "准备连接到Claude AI服务...")
        val reconnect = LlmReconnect(context, client, apiEndpoint, enableRetry, { isManuallyCancelled })
        while (retryCount <= maxRetries) {
            reconnect.ready()
            tokenCacheManager.setOutputTokens(0)
            if (isManuallyCancelled) {
                AppLogger.d("AIService", "【Claude】请求被用户取消，停止重试。")
                throw UserCancellationException(context.getString(R.string.openai_error_request_cancelled))
            }

            var attemptedThinkingFormat: ClaudeThinkingFormat? = null
            val call = try {
                if (retryCount > 0) {
                    AppLogger.d(
                        "AIService",
                        "【Claude 重试】原子回滚后重新请求，本轮已撤回内容长度: ${receivedContent.length}"
                    )
                }

                val perf = com.ai.assistance.operit.core.chat.currentLlmPerf()
                val builtRequestBody = perf.timeBody({ it.body.contentLength() }) { withContext(Dispatchers.IO) { createRequestBody(
                    context,
                    chatHistory,
                    modelParameters,
                    enableThinking,
                    stream,
                    availableTools,
                    preserveThinkInHistory
                ) } }
                perf?.captured(providerModel, builtRequestBody.body)
                attemptedThinkingFormat = builtRequestBody.thinkingFormat
                onTokensUpdated(
                    tokenCacheManager.totalInputTokenCount,
                    tokenCacheManager.cachedInputTokenCount,
                    tokenCacheManager.outputTokenCount
                )
                val request = createRequest(builtRequestBody.body, stream)
                announceAccountSwitch(apiKeyProvider, onNonFatalError)
                client.newCall(reconnect.sending(request.withPerf(perf), stream))
            } catch (e: Exception) {
                throw e
            }

            activeCall = call
            kotlin.coroutines.coroutineContext[com.ai.assistance.operit.core.chat.SamplingInterrupt]
                ?.bindAbort { call.cancel() }
            try {
                AppLogger.d("AIService", "正在建立连接...")
                withContext(Dispatchers.IO) {
                    val response = call.execute()
                    activeResponse = response
                    try {
                        if (!response.isSuccessful) {
                            val errorBody = response.body?.string() ?: context.getString(R.string.openai_error_no_error_details)
                            // 4xx错误仍保留单独的异常类型，具体是否重试由统一策略决定
                            if (response.code in 400..499) {
                                throw LlmRetryPolicy.withRetryAfter(response, NonRetriableException(
                                    context.getString(R.string.openai_error_api_request_failed_with_status, response.code, errorBody),
                                    statusCode = response.code
                                ))
                            }
                            throw LlmRetryPolicy.withRetryAfter(response,
                                IOException(context.getString(R.string.openai_error_api_request_failed_with_status, response.code, errorBody)))
                        }

                        AppLogger.d("AIService", "连接成功，等待响应...")
                        val responseBody = response.body ?: throw IOException(context.getString(R.string.provider_error_response_empty))

                        val contentType = response.header("Content-Type") ?: ""
                        AppLogger.d(
                            "AIService",
                            "Claude响应状态: code=${response.code}, contentType=$contentType"
                        )

                        val preview = runCatching { response.peekBody(4096).string() }.getOrNull().orEmpty()
                        val previewTrim = preview.trimStart()
                        val looksLikeJson = previewTrim.startsWith("{") || previewTrim.startsWith("[")
                        val looksLikeSse = previewTrim.startsWith("data:") || preview.contains("\ndata:")
                        val isEventStream = contentType.contains("event-stream", ignoreCase = true)
                        AppLogger.d(
                            "AIService",
                            "Claude响应格式检测: looksLikeJson=$looksLikeJson, looksLikeSse=$looksLikeSse, isEventStream=$isEventStream"
                        )

                        if (stream && !looksLikeSse && looksLikeJson) {
                            // 服务器没按流式回，整段一次到达：计时按非流式算。
                            com.ai.assistance.operit.core.chat.currentLlmPerf()?.actualStreaming(false)
                            val responseText = responseBody.string().trim()
                            val json = JSONObject(responseText)
                            val resultText = parseAnthropicNonStreaming(json).ifBlank { parseOpenAiNonStreaming(json) }
                            if (resultText.isNotBlank()) {
                                emit(resultText)
                                receivedContent.append(resultText)
                                tokenCacheManager.addOutputTokens(ChatUtils.estimateTokenCount(resultText))
                            }
                            val usageApplied = applyAnthropicUsage(
                                usage = json.optJSONObject("usage"),
                                onTokensUpdated = onTokensUpdated,
                                source = "non_streaming_json",
                                overwriteOutputTokens = true,
                                onUsageReported = onUsageReported,
                                attemptNumber = retryCount + 1,
                                completeSnapshot = true
                            )
                            if (resultText.isBlank() && !usageApplied) {
                                throw IOException(context.getString(R.string.provider_error_parsing_failed))
                            }
                            if (resultText.isNotBlank() && !usageApplied) {
                                onTokensUpdated(
                                    tokenCacheManager.totalInputTokenCount,
                                    tokenCacheManager.cachedInputTokenCount,
                                    tokenCacheManager.outputTokenCount
                                )
                            }
                            if (shouldPropagateClaudeCancellation(isManuallyCancelled)) {
                                throw UserCancellationException(
                                    context.getString(R.string.openai_error_request_cancelled)
                                )
                            }
                            return@withContext
                        }

                        if (!stream) {
                            val responseText = responseBody.string().trim()
                            val json = JSONObject(responseText)
                            val resultText = parseAnthropicNonStreaming(json).ifBlank { parseOpenAiNonStreaming(json) }
                            if (resultText.isNotBlank()) {
                                emit(resultText)
                                receivedContent.append(resultText)
                                tokenCacheManager.addOutputTokens(ChatUtils.estimateTokenCount(resultText))
                            }
                            val usageApplied = applyAnthropicUsage(
                                usage = json.optJSONObject("usage"),
                                onTokensUpdated = onTokensUpdated,
                                source = "non_streaming_response",
                                overwriteOutputTokens = true,
                                onUsageReported = onUsageReported,
                                attemptNumber = retryCount + 1,
                                completeSnapshot = true
                            )
                            if (resultText.isNotBlank() && !usageApplied) {
                                onTokensUpdated(
                                    tokenCacheManager.totalInputTokenCount,
                                    tokenCacheManager.cachedInputTokenCount,
                                    tokenCacheManager.outputTokenCount
                                )
                            }
                            return@withContext
                        }

                        val reader = responseBody.charStream().buffered()
                        val responseInput = ResponseInputUsage()
                        var receivedStop = false
                        var currentToolParser: StreamingJsonXmlConverter? = null
                        var currentToolTagName: String? = null
                        var isInToolCall = false
                        var isInThinkingBlock = false
                        var emittedAny = false
                        var toolUseStarted = false
                        // The current tool call's raw arguments so far, for a phone act that starts early.
                        val toolArguments = StringBuilder()
                        var toolCallIndex = -1
                        var toolCallName = ""
                        // Text or thinking the user has actually seen; an empty block's tags do not count.
                        var wroteContent = false
                        val nonSseJsonLinesBuffer = StringBuilder()

                        while (true) {
                            val rawLine = reader.readLine() ?: break
                            val line = rawLine.trim()
                            if (activeCall?.isCanceled() == true) {
                                AppLogger.d("AIService", "流式传输已被取消，提前退出处理")
                                break
                            }
                            if (!line.startsWith("data:")) {
                                // 某些兼容端点可能直接返回 JSON/JSONL（不带 SSE 的 data: 前缀）
                                if ((line.startsWith("{") || line.startsWith("[")) &&
                                    nonSseJsonLinesBuffer.length < 2_000_000
                                ) {
                                    nonSseJsonLinesBuffer.append(line).append('\n')
                                }
                                continue
                            }
                            val data = line.substringAfter("data:").trimStart()
                            if (data == "[DONE]") {
                                receivedStop = true
                                break
                            }
                            if (data.isBlank()) continue

                            val jsonResponse = runCatching { JSONObject(data) }.getOrNull() ?: continue
                            val type = jsonResponse.optString("type", "")

                            // OpenAI-style chunk (no `type`)
                            if (type.isBlank()) {
                                val choices = jsonResponse.optJSONArray("choices")
                                val first = choices?.optJSONObject(0)
                                val delta = first?.optJSONObject("delta")
                                val content = delta?.optString("content", "").orEmpty()
                                if (content.isNotEmpty()) {
                                    emittedAny = true
                                    tokenCacheManager.addOutputTokens(ChatUtils.estimateTokenCount(content))
                                    onTokensUpdated(
                                        tokenCacheManager.totalInputTokenCount,
                                        tokenCacheManager.cachedInputTokenCount,
                                        tokenCacheManager.outputTokenCount
                                    )
                                    emit(content)
                                    receivedContent.append(content)
                                }
                                continue
                            }

                            when (type) {
                                "ping" -> {
                                }
                                "message_start" -> {
                                    applyAnthropicUsage(
                                        usage = jsonResponse.optJSONObject("message")?.optJSONObject("usage"),
                                        onTokensUpdated = onTokensUpdated,
                                        source = "message_start",
                                        overwriteOutputTokens = false,
                                        responseInput = responseInput,
                                        onUsageReported = onUsageReported,
                                        attemptNumber = retryCount + 1
                                    )
                                }
                                "content_block_start" -> {
                                    val contentBlock = jsonResponse.optJSONObject("content_block")
                                    if (contentBlock != null) {
                                        when (contentBlock.optString("type")) {
                                            "tool_use" -> {
                                                if (enableToolCall) {
                                                    val toolName = modelToolName(contentBlock.optProviderToolName() ?: "")
                                                    if (toolName.isNotEmpty()) {
                                                        // Mailbox boundary: commentary or thinking is written and
                                                        // no tool markup has been emitted for this reply yet.
                                                        if (!toolUseStarted) {
                                                            toolUseStarted = true
                                                            if (wroteContent) {
                                                                kotlin.coroutines.coroutineContext[com.ai.assistance.operit.core.chat.SamplingInterrupt]?.checkpoint()
                                                            }
                                                        }
                                                        val toolTagName = ChatMarkupRegex.generateRandomToolTagName()
                                                        currentToolTagName = toolTagName
                                                        val toolStartTag = "\n<$toolTagName name=\"$toolName\">"
                                                        emittedAny = true
                                                        emit(toolStartTag)
                                                        receivedContent.append(toolStartTag)

                                                        currentToolParser = StreamingJsonXmlConverter()
                                                        isInToolCall = true
                                                        toolCallIndex++
                                                        toolCallName = toolName
                                                        toolArguments.setLength(0)

                                                        val input = contentBlock.optJSONObject("input")
                                                        // Arguments given whole at the start (rather than streamed) count too.
                                                        if (input != null && input.length() > 0) toolArguments.append(input.toString())
                                                        // Told even with no arguments yet, so only the reply's first tool call can act early.
                                                        kotlin.coroutines.coroutineContext[com.ai.assistance.operit.core.tools.phone.PhoneActTap]
                                                            ?.onArguments(toolCallIndex, toolCallName) { toolArguments.toString() }
                                                        if (input != null) {
                                                            val events = currentToolParser!!.feed(input.toString())
                                                            events.forEach { event ->
                                                                when (event) {
                                                                    is StreamingJsonXmlConverter.Event.Tag -> {
                                                                        emit(event.text)
                                                                        receivedContent.append(event.text)
                                                                    }
                                                                    is StreamingJsonXmlConverter.Event.Content -> {
                                                                        emit(event.text)
                                                                        receivedContent.append(event.text)
                                                                    }
                                                                }
                                                            }
                                                        }
                                                    }
                                                }
                                            }
                                            "thinking" -> {
                                                val thinkingStartTag =
                                                    "\n${ChatUtils.PROVIDER_REASONING_OPEN_TAG}"
                                                emittedAny = true
                                                emit(thinkingStartTag)
                                                receivedContent.append(thinkingStartTag)
                                                isInThinkingBlock = true

                                                val initialThinking = contentBlock.optString("thinking", "")
                                                if (initialThinking.isNotEmpty()) {
                                                    if (initialThinking.isNotBlank()) wroteContent = true
                                                    tokenCacheManager.addOutputTokens(ChatUtils.estimateTokenCount(initialThinking))
                                                    onTokensUpdated(
                                                        tokenCacheManager.totalInputTokenCount,
                                                        tokenCacheManager.cachedInputTokenCount,
                                                        tokenCacheManager.outputTokenCount
                                                    )
                                                    val protectedThinking =
                                                        ChatUtils.escapeProviderReasoningMarkup(initialThinking)
                                                    emit(protectedThinking)
                                                    receivedContent.append(protectedThinking)
                                                }
                                            }
                                            "redacted_thinking" -> {
                                            }
                                        }
                                    }
                                }
                                "content_block_delta" -> {
                                    val delta = jsonResponse.optJSONObject("delta")
                                    if (delta != null) {
                                        val deltaType = delta.optString("type", "")
                                        if (deltaType == "text_delta" || delta.has("text")) {
                                            val content = delta.optString("text", "")
                                            if (content.isNotEmpty()) {
                                                emittedAny = true
                                                if (content.isNotBlank()) wroteContent = true
                                                tokenCacheManager.addOutputTokens(ChatUtils.estimateTokenCount(content))
                                                onTokensUpdated(
                                                    tokenCacheManager.totalInputTokenCount,
                                                    tokenCacheManager.cachedInputTokenCount,
                                                    tokenCacheManager.outputTokenCount
                                                )
                                                emit(content)
                                                receivedContent.append(content)
                                            }
                                        } else if (isInThinkingBlock && (deltaType == "thinking_delta" || delta.has("thinking"))) {
                                            val thinking = delta.optString("thinking", "")
                                            if (thinking.isNotEmpty()) {
                                                emittedAny = true
                                                if (thinking.isNotBlank()) wroteContent = true
                                                tokenCacheManager.addOutputTokens(ChatUtils.estimateTokenCount(thinking))
                                                onTokensUpdated(
                                                    tokenCacheManager.totalInputTokenCount,
                                                    tokenCacheManager.cachedInputTokenCount,
                                                    tokenCacheManager.outputTokenCount
                                                )
                                                val protectedThinking =
                                                    ChatUtils.escapeProviderReasoningMarkup(thinking)
                                                emit(protectedThinking)
                                                receivedContent.append(protectedThinking)
                                            }
                                        } else if (enableToolCall && isInToolCall && currentToolParser != null && deltaType == "input_json_delta") {
                                            val partialJson = delta.optString("partial_json", "")
                                            if (partialJson.isNotEmpty()) {
                                                toolArguments.append(partialJson)
                                                kotlin.coroutines.coroutineContext[com.ai.assistance.operit.core.tools.phone.PhoneActTap]
                                                    ?.onArguments(toolCallIndex, toolCallName) { toolArguments.toString() }
                                                val events = currentToolParser!!.feed(partialJson)
                                                events.forEach { event ->
                                                    when (event) {
                                                        is StreamingJsonXmlConverter.Event.Tag -> {
                                                            emit(event.text)
                                                            receivedContent.append(event.text)
                                                        }
                                                        is StreamingJsonXmlConverter.Event.Content -> {
                                                            emit(event.text)
                                                            receivedContent.append(event.text)
                                                        }
                                                    }
                                                }
                                            }
                                        }
                                    }
                                }
                                "content_block_stop" -> {
                                    if (isInToolCall && currentToolParser != null) {
                                        val events = currentToolParser!!.flush()
                                        events.forEach { event ->
                                            when (event) {
                                                is StreamingJsonXmlConverter.Event.Tag -> {
                                                    emit(event.text)
                                                    receivedContent.append(event.text)
                                                }
                                                is StreamingJsonXmlConverter.Event.Content -> {
                                                    emit(event.text)
                                                    receivedContent.append(event.text)
                                                }
                                            }
                                        }
                                        val toolTagName =
                                            requireNotNull(currentToolTagName) { "Missing Claude tool XML tag name" }
                                        val toolEndTag = "\n</$toolTagName>\n"
                                        emit(toolEndTag)
                                        receivedContent.append(toolEndTag)

                                        isInToolCall = false
                                        currentToolParser = null
                                        currentToolTagName = null
                                    } else if (isInThinkingBlock) {
                                        val thinkingEndTag = "</think>\n"
                                        emit(thinkingEndTag)
                                        receivedContent.append(thinkingEndTag)
                                        isInThinkingBlock = false
                                        // Mail waits for the tool results once a tool has started, and an
                                        // empty thinking block alone does not restart the reply.
                                        if (!toolUseStarted && wroteContent) {
                                            kotlin.coroutines.coroutineContext[com.ai.assistance.operit.core.chat.SamplingInterrupt]?.checkpoint()
                                        }
                                    }
                                }
                                "message_delta" -> {
                                    applyAnthropicUsage(
                                        usage = jsonResponse.optJSONObject("usage"),
                                        onTokensUpdated = onTokensUpdated,
                                        source = "message_delta",
                                        overwriteOutputTokens = true,
                                        responseInput = responseInput,
                                        onUsageReported = onUsageReported,
                                        attemptNumber = retryCount + 1,
                                    )
                                }
                                "message_stop" -> {
                                    receivedStop = true
                                    if (isInToolCall && currentToolParser != null) {
                                        val events = currentToolParser!!.flush()
                                        events.forEach { event ->
                                            when (event) {
                                                is StreamingJsonXmlConverter.Event.Tag -> {
                                                    emit(event.text)
                                                    receivedContent.append(event.text)
                                                }
                                                is StreamingJsonXmlConverter.Event.Content -> {
                                                    emit(event.text)
                                                    receivedContent.append(event.text)
                                                }
                                            }
                                        }
                                        val toolTagName =
                                            requireNotNull(currentToolTagName) { "Missing Claude tool XML tag name" }
                                        val toolEndTag = "\n</$toolTagName>\n"
                                        emit(toolEndTag)
                                        receivedContent.append(toolEndTag)
                                        isInToolCall = false
                                        currentToolParser = null
                                        currentToolTagName = null
                                    }
                                    if (isInThinkingBlock) {
                                        val thinkingEndTag = "</think>\n"
                                        emit(thinkingEndTag)
                                        receivedContent.append(thinkingEndTag)
                                        isInThinkingBlock = false
                                    }
                                    break
                                }
                            }
                        }

                        if (shouldPropagateClaudeCancellation(isManuallyCancelled)) {
                            throw UserCancellationException(
                                context.getString(R.string.openai_error_request_cancelled)
                            )
                        }
                        if (receivedStop) responseInput.unsplitInputAtStop()?.let { total ->
                            onUsageReported?.invoke(
                                ProviderUsageSnapshot(
                                    totalInputTokens = total,
                                    reasoningIncludedInOutput = true,
                                    source = ProviderUsageNormalizer.SOURCE_ANTHROPIC,
                                ),
                                retryCount + 1,
                            )
                        }

                        if (!emittedAny && nonSseJsonLinesBuffer.isNotBlank()) {
                            val buffered = nonSseJsonLinesBuffer.toString().trim()
                            AppLogger.w(
                                "AIService",
                                "Claude流式返回疑似JSON/JSONL(无data:前缀)，尝试回退解析。preview=${buffered.take(200)}"
                            )

                            // 先尝试整体当成一个JSON对象解析
                            val wholeJson = runCatching { JSONObject(buffered) }.getOrNull()
                            if (wholeJson != null) {
                                val resultText = parseAnthropicNonStreaming(wholeJson)
                                    .ifBlank { parseOpenAiNonStreaming(wholeJson) }
                                if (resultText.isNotBlank()) {
                                    emittedAny = true
                                    emit(resultText)
                                    receivedContent.append(resultText)
                                    tokenCacheManager.addOutputTokens(ChatUtils.estimateTokenCount(resultText))
                                }
                                val usageApplied = applyAnthropicUsage(
                                    usage = wholeJson.optJSONObject("usage"),
                                    onTokensUpdated = onTokensUpdated,
                                    source = "buffered_json_fallback",
                                    overwriteOutputTokens = true,
                                    onUsageReported = onUsageReported,
                                    attemptNumber = retryCount + 1,
                                    completeSnapshot = true
                                )
                                if (resultText.isNotBlank() && !usageApplied) {
                                    onTokensUpdated(
                                        tokenCacheManager.totalInputTokenCount,
                                        tokenCacheManager.cachedInputTokenCount,
                                        tokenCacheManager.outputTokenCount
                                    )
                                }
                            } else {
                                // 再尝试逐行解析（JSONL），优先支持 OpenAI-style delta
                                buffered.lineSequence().forEach { jsonLine ->
                                    val t = jsonLine.trim()
                                    if (!t.startsWith("{")) return@forEach
                                    val obj = runCatching { JSONObject(t) }.getOrNull() ?: return@forEach
                                    val choices = obj.optJSONArray("choices") ?: return@forEach
                                    val first = choices.optJSONObject(0) ?: return@forEach
                                    val delta = first.optJSONObject("delta") ?: return@forEach
                                    val content = delta.optString("content", "")
                                    if (content.isNotBlank()) {
                                        emittedAny = true
                                        tokenCacheManager.addOutputTokens(ChatUtils.estimateTokenCount(content))
                                        onTokensUpdated(
                                            tokenCacheManager.totalInputTokenCount,
                                            tokenCacheManager.cachedInputTokenCount,
                                            tokenCacheManager.outputTokenCount
                                        )
                                        emit(content)
                                        receivedContent.append(content)
                                    }
                                }
                            }
                        }

                        if (!emittedAny && previewTrim.isNotEmpty() && looksLikeJson) {
                            AppLogger.w("AIService", "Claude流式响应未解析到任何内容，可能不是SSE，preview=${previewTrim.take(200)}")
                        }
                    } finally {
                        response.close()
                        AppLogger.d("AIService", "【Claude】关闭响应连接")
                    }
                }

                // Cancellation can race with fallback parsing after the stream loop. Recheck at
                // the final success boundary so a manually cancelled request is never completed.
                if (shouldPropagateClaudeCancellation(isManuallyCancelled)) {
                    throw UserCancellationException(
                        context.getString(R.string.openai_error_request_cancelled)
                    )
                }
                AppLogger.d("AIService", "【Claude】请求成功完成")
                logFinalOutput(receivedContent, "Claude final output summary: ")
                return@stream
            } catch (e: Exception) {
                lastException = e
                kotlin.coroutines.coroutineContext[com.ai.assistance.operit.core.chat.SamplingInterrupt]?.throwIfInterrupted()
                emitRollback(requestSavepointId)

                // 检测 thinking type 不兼容错误，自动翻转格式并立即重试
                val failedThinkingFormat = attemptedThinkingFormat
                if (
                    enableThinking &&
                        !thinkingFormatFlipped &&
                        failedThinkingFormat != null &&
                        isThinkingTypeError(e)
                ) {
                    flipThinkingFormat(failedThinkingFormat)
                    thinkingFormatFlipped = true
                    onNonFatalError(
                        context.getString(R.string.provider_error_retry_message,
                            "Thinking format incompatibility detected, switching format",
                            retryCount + 1)
                    )
                    // 不增加 retryCount，因为这是格式问题而非网络问题
                    AppLogger.w("AIService", "【Claude】Thinking格式不兼容，已自动切换，准备立即重试")
                } else if (isManuallyCancelled || !reconnect.again(e)) {
                    retryCount = handleRetryableError(
                        context,
                        e,
                        retryCount,
                        maxRetries,
                        enableRetry,
                        onNonFatalError
                    ) { errorText, retryNumber ->
                        context.getString(R.string.provider_error_retry_message, errorText, retryNumber)
                    }
                }
            } finally {
                activeCall = null
                activeResponse = null
            }
        }

        lastException?.let { ex ->
            AppLogger.e("AIService", "【Claude】重试失败，请检查网络连接", ex)
        } ?: AppLogger.e("AIService", "【Claude】重试失败，请检查网络连接")
        throw IOException(
            context.getString(
                R.string.openai_error_connection_timeout,
                maxRetries,
                lastException?.message ?: context.getString(R.string.provider_error_network_interrupted)
            ),
            lastException
        )
        }
        return responseStream.withEventChannel(eventChannel)
    }

    /**
     * 获取模型列表 注意：此方法直接调用ModelListFetcher获取模型列表
     * @return 模型列表结果
     */
    override suspend fun getModelsList(context: Context): Result<List<ModelOption>> {
        // 调用ModelListFetcher获取模型列表
        return ModelListFetcher.getModelsList(
            context = context,
            apiKey = apiKeyProvider.getApiKey(),
            apiEndpoint = apiEndpoint,
            apiProviderType = providerType
        )
    }

    override suspend fun testConnection(
        context: Context,
        onUsageReported: (suspend (com.ai.assistance.operit.data.stats.ProviderUsageSnapshot, attempt: Int) -> Unit)?
    ): Result<String> {
        return try {
            // 通过发送一条短消息来测试完整的连接、认证和API端点。
            // 这比getModelsList更可靠，因为它直接命中了聊天API。
            // 提供一个通用的系统提示，以防止某些需要它的模型出现错误。
            val testHistory = listOf("system" to "You are a helpful assistant.").toPromptTurns()
            val stream = sendMessage(
                context,
                testHistory + PromptTurn(kind = PromptTurnKind.USER, content = "Hi"),
                emptyList(),
                false,
                onTokensUpdated = { _, _, _ -> },
                onUsageReported = onUsageReported,
                onNonFatalError = {},
                enableRetry = false
            )

            // 消耗流以确保连接有效。
            // 对 "Hi" 的响应应该很短，所以这会很快完成。
            stream.collect { _ -> }

            Result.success(context.getString(R.string.openai_connection_success))
        } catch (e: kotlinx.coroutines.CancellationException) {
            // 取消必须原样传播，不能变成 Result.failure
            throw e
        } catch (e: Exception) {
            AppLogger.e("AIService", "连接测试失败", e)
            Result.failure(IOException(context.getString(R.string.openai_connection_test_failed, e.message ?: ""), e))
        }
    }
}

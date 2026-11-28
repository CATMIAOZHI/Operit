package com.ai.assistance.operit.api.chat.llmprovider

import com.ai.assistance.operit.core.chat.hooks.PromptTurn
import com.ai.assistance.operit.core.chat.hooks.PromptTurnKind
import com.ai.assistance.operit.data.model.ToolParameterSchema
import com.ai.assistance.operit.data.model.ToolPrompt
import com.ai.assistance.operit.util.AppLogger
import com.ai.assistance.operit.util.ChatMarkupRegex
import com.ai.assistance.operit.util.ChatUtils
import kotlin.math.abs
import org.json.JSONArray
import org.json.JSONObject

internal object StructuredToolCallBridge {
    private const val PACKAGE_PROXY_TOOL_NAME = "package_proxy"
    // Chats from the removed CLI tool mode still hold `proxy` calls whose results carry the target's name.
    private const val LEGACY_CLI_PROXY_TOOL_NAME = "proxy"
    private const val PROXY_TARGET_TOOL_NAME_PARAM = "tool_name"

    private enum class ProviderHistoryBlockType {
        ASSISTANT,
        USER_INPUT,
        TOOL_RESULT
    }

    private data class ToolResultRecord(
        val name: String?,
        val content: String
    )

    /** A tool call that has been sent to the model but has no result answering it yet. */
    data class OpenToolCall(
        val id: String,
        val matchingName: String,
    )

    data class MatchedToolCall(val resultIndex: Int, val call: OpenToolCall)

    /**
     * The executable tool name behind a queued tool call, unwrapping proxy envelopes so the tool
     * result emitted by execution is matched back to the call that produced it. Gemini passes a
     * bare `functionCall` with an object-valued `args`; Claude passes `input`; OpenAI-style
     * providers wrap the function and serialize its `arguments`.
     */
    fun toolCallName(toolCall: JSONObject): String {
        val function = toolCall.optJSONObject("function") ?: toolCall
        val name = function.optProviderToolName().orEmpty().trim()
        // History retains the model's original call. Match the executable name using the same
        // deterministic routing rules as execution, without changing its provider call ID.
        val arguments = runCatching {
            val raw = when {
                function.has("arguments") -> function.opt("arguments")
                function.has("args") -> function.opt("args")
                else -> function.opt("input")
            }
            when (raw) {
                is JSONObject -> raw
                is String -> JSONObject(raw)
                else -> JSONObject()
            }
        }.getOrNull()
        val tool = arguments?.let {
            com.ai.assistance.operit.data.model.AITool(name, it.keys().asSequence().map { key ->
                com.ai.assistance.operit.data.model.ToolParameter(key, it.get(key).toString())
            }.toList())
        }
        // An old CLI-mode `proxy` call ran as its target, after the same repairs; only this history
        // reading unwraps it, execution no longer accepts it.
        if (name == LEGACY_CLI_PROXY_TOOL_NAME) {
            tool?.let { com.ai.assistance.operit.core.tools.ToolCallRepairRouter.legacyCliProxyTarget(it) }
                ?.let { return it }
        }
        if (tool != null) {
            val invocation = com.ai.assistance.operit.data.model.ToolInvocation(
                tool = tool,
                rawText = "",
                responseLocation = 0..0,
            )
            com.ai.assistance.operit.core.tools.ToolCallRepairRouter.route(invocation)?.let {
                return it.targetToolName
            }
        }
        if (name != PACKAGE_PROXY_TOOL_NAME && name != LEGACY_CLI_PROXY_TOOL_NAME) {
            return name
        }

        val targetName = proxyTargetToolName(function, name)
        return if (targetName.isNotBlank()) targetName else name
    }

    private fun proxyTargetToolName(function: JSONObject, proxyName: String): String {
        return try {
            val rawArguments = when {
                function.has("arguments") -> function.opt("arguments")
                function.has("args") -> function.opt("args")
                else -> function.opt("input")
            }
            val arguments =
                when (rawArguments) {
                    is JSONObject -> rawArguments
                    is String -> JSONObject(rawArguments)
                    else -> null
                } ?: return ""
            arguments
                .optString(PROXY_TARGET_TOOL_NAME_PARAM, "")
                .trim()
        } catch (e: Exception) {
            AppLogger.w("StructuredToolCallBridge", "$proxyName arguments are not valid JSON", e)
            ""
        }
    }

    /**
     * Consumes only the open tool call whose name exactly matches each result. Tool results are not
     * guaranteed to come back in call order (denied invocations are hoisted to the front of the
     * result list), so pairing by position alone can attach a result to the wrong call ID.
     *
     * @return matched calls with their source result indexes; unmatched results remain unconsumed.
     */
    fun consumeMatchingToolCalls(
        openToolCalls: MutableList<OpenToolCall>,
        resultToolNames: List<String?>
    ): List<MatchedToolCall> {
        val calls = openToolCalls.toList()
        // A result saved before the terminal was built in names its old super_admin tool, while its
        // call is read under the built-in name (see matchingName).
        fun exact(name: String?) = com.ai.assistance.operit.core.tools.TerminalTools.canonical(name?.trim().orEmpty())
        val callExact = calls.map { exact(it.matchingName) }
        val resultExact = resultToolNames.map(::exact)
        // A package-style name and the built-in it is repaired to are one tool here: whether a call
        // reads as one or the other depends on today's rules and packages, not on when it ran.
        val callGroup = callExact.map(::historyName)
        val resultGroup = resultExact.map { if (it.isEmpty()) it else historyName(it) }
        val byGroup = HashMap<String, ArrayDeque<Int>>()
        val byName = HashMap<String, ArrayDeque<Int>>()
        calls.indices.forEach {
            byGroup.getOrPut(callGroup[it]) { ArrayDeque() }.add(it)
            byName.getOrPut(callExact[it]) { ArrayDeque() }.add(it)
        }
        val callsInGroup = byGroup.mapValues { it.value.size }
        val resultsInGroup = resultGroup.filter { it.isNotEmpty() }.groupingBy { it }.eachCount()
        // Tools whose calls and results do not carry the same names (one side read as the
        // package-style name, the other as the built-in).
        val callsNamed = callExact.groupingBy { it }.eachCount()
        val resultsNamed = resultExact.filter { it.isNotEmpty() }.groupingBy { it }.eachCount()
        val renamed = (callsNamed.keys + resultsNamed.keys)
            .filter { callsNamed[it] != resultsNamed[it] }.mapTo(HashSet(), ::historyName)
        val used = BooleanArray(calls.size)
        fun ArrayDeque<Int>?.takeFirst(): Int? {
            while (this != null && isNotEmpty()) { val call = removeFirst(); if (!used[call]) return call }
            return null
        }
        val matched = ArrayList<MatchedToolCall>(minOf(calls.size, resultToolNames.size))
        val unmatched = ArrayList<Int>()
        resultToolNames.indices.forEach { result ->
            val group = resultGroup[result]
            if (group.isEmpty()) return@forEach
            // The exact name first: older versions saved denied results ahead of the rest, so names,
            // not positions, tell those apart. Only a complete batch of a tool whose names changed
            // between call and result pairs by position, as results are saved in call order.
            val call = if (group in renamed && resultsInGroup[group] == callsInGroup[group]) byGroup[group].takeFirst()
                else byName[resultExact[result]].takeFirst() ?: byGroup[group].takeFirst()
            if (call != null) {
                used[call] = true
                matched.add(MatchedToolCall(result, calls[call]))
                // Not logged: the whole history is paired again on every request, so a long chat would
                // write thousands of identical lines.
            } else {
                unmatched += result
            }
        }
        if (unmatched.isNotEmpty()) {
            // One line per batch, with a few examples, so a broken old history stays cheap to replay.
            val pending = calls.filterIndexed { i, _ -> !used[i] }
            AppLogger.w("ToolResultCorrelation",
                "No matching call for ${unmatched.size} result(s): " +
                    unmatched.take(5).joinToString { "$it:${resultExact[it]}" } +
                    "; pending ${pending.size}: " + pending.take(5).joinToString { "${it.id}:${it.matchingName}" })
        }
        openToolCalls.clear()
        calls.filterIndexedTo(openToolCalls) { i, _ -> !used[i] }
        return matched
    }

    /** The tool a call and its result belong to, with package-style names folded into their built-in. */
    private fun historyName(name: String): String =
        com.ai.assistance.operit.core.tools.ToolCallRepairRules.historyName(
            com.ai.assistance.operit.core.tools.TerminalTools.canonical(name))

    /**
     * Keeps provider tool-call history protocol-valid without claiming an execution completed or
     * that the user cancelled it.
     */
    fun unmatchedToolResultContent(reason: String, toolName: String?): String {
        val toolLabel = toolName?.trim().orEmpty().ifEmpty { "未知工具" }
        val detail =
            when (reason) {
                "tool_result_partial_batch", "tool_result_without_structured_match" ->
                    "没有匹配到执行结果"
                "typed_tool_call_without_payload" -> "调用没有可执行参数"
                "tool_call_api_disabled" -> "工具调用协议已关闭"
                "user_boundary", "system_boundary", "assistant_boundary",
                "assistant_tool_call_before_result", "typed_tool_call_before_result",
                "typed_function_call_before_result", "typed_tool_use_before_result",
                "assistant_function_call_before_result", "assistant_tool_use_before_result",
                "history_end" -> "后续对话历史已到达，但未返回执行结果"
                else -> "调用在未返回执行结果时结束"
            }
        return "工具结果缺失：$toolLabel $detail。"
    }

    fun buildToolsJson(toolPrompts: List<ToolPrompt>?): String? {
        if (toolPrompts.isNullOrEmpty()) {
            return null
        }
        val tools = buildToolDefinitions(toolPrompts)
        return if (tools.length() > 0) tools.toString() else null
    }

    fun buildToolsArray(toolPrompts: List<ToolPrompt>?): JSONArray {
        if (toolPrompts.isNullOrEmpty()) {
            return JSONArray()
        }
        return buildToolDefinitions(toolPrompts)
    }

    fun buildMessagesJson(
        history: List<PromptTurn>,
        preserveThinkInHistory: Boolean
    ): String {
        return buildStructuredMessages(history, preserveThinkInHistory).toString()
    }

    fun compileHistoryForProvider(
        history: List<PromptTurn>,
        useToolCall: Boolean
    ): List<PromptTurn> {
        if (history.isEmpty()) {
            return history
        }

        val compiled = mutableListOf<PromptTurn>()
        var currentBlockType: ProviderHistoryBlockType? = null
        var currentContent = StringBuilder()
        var currentMetadata: Map<String, Any?> = emptyMap()

        fun flushCurrentBlock() {
            val blockType = currentBlockType ?: return
            compiled.add(
                PromptTurn(
                    kind =
                        when (blockType) {
                            ProviderHistoryBlockType.ASSISTANT -> PromptTurnKind.ASSISTANT
                            ProviderHistoryBlockType.USER_INPUT -> PromptTurnKind.USER
                            ProviderHistoryBlockType.TOOL_RESULT ->
                                if (useToolCall) PromptTurnKind.TOOL_RESULT else PromptTurnKind.USER
                        },
                    content = currentContent.toString().trim(),
                    metadata = currentMetadata
                )
            )
            currentBlockType = null
            currentContent = StringBuilder()
            currentMetadata = emptyMap()
        }

        fun appendToBlock(blockType: ProviderHistoryBlockType, turn: PromptTurn) {
            if (currentBlockType != blockType) {
                flushCurrentBlock()
                currentBlockType = blockType
            }
            val trimmedContent = turn.content.trim()
            if (trimmedContent.isNotEmpty()) {
                if (currentContent.isNotEmpty()) {
                    currentContent.append("\n")
                }
                currentContent.append(trimmedContent)
            }
            if (turn.metadata.isNotEmpty()) {
                currentMetadata = currentMetadata + turn.metadata
            }
        }

        for (turn in history) {
            when (turn.kind) {
                PromptTurnKind.SYSTEM -> {
                    flushCurrentBlock()
                    compiled.add(turn)
                }
                PromptTurnKind.ASSISTANT,
                PromptTurnKind.TOOL_CALL -> appendToBlock(ProviderHistoryBlockType.ASSISTANT, turn)
                PromptTurnKind.TOOL_RESULT -> appendToBlock(ProviderHistoryBlockType.TOOL_RESULT, turn)
                PromptTurnKind.USER,
                PromptTurnKind.SUMMARY -> appendToBlock(ProviderHistoryBlockType.USER_INPUT, turn)
            }
        }

        flushCurrentBlock()
        return compiled
    }

    fun convertToolCallPayloadToXml(content: String): String {
        if (content.isBlank()) {
            return content
        }

        if (ChatMarkupRegex.containsAnyToolLikeTag(content)) {
            return content
        }

        val toolCalls = parsePossibleToolCallsFromText(content) ?: return content
        val xml = convertToolCallsToXml(toolCalls)
        return if (xml.isBlank()) content else xml
    }

    private fun buildStructuredMessages(
        history: List<PromptTurn>,
        preserveThinkInHistory: Boolean
    ): JSONArray {
        val mergedHistory = compileHistoryForProvider(history, useToolCall = true)
        val messagesArray = JSONArray()
        var queuedAssistantToolText: String? = null
        var queuedToolCalls = JSONArray()
        val queuedOpenToolCalls = mutableListOf<OpenToolCall>()
        val openToolCalls = mutableListOf<OpenToolCall>()
        var nextToolCallOrdinal = 0

        fun appendQueuedAssistantToolText(text: String) {
            if (text.isBlank()) return
            queuedAssistantToolText =
                if (queuedAssistantToolText.isNullOrBlank()) {
                    text
                } else {
                    queuedAssistantToolText + "\n" + text
                }
        }

        fun queueToolCalls(textContent: String, toolCalls: JSONArray) {
            appendQueuedAssistantToolText(textContent)
            for (i in 0 until toolCalls.length()) {
                val sourceToolCall = toolCalls.optJSONObject(i) ?: continue
                val toolCall = JSONObject(sourceToolCall.toString())
                val callId = generatedToolCallId(nextToolCallOrdinal++)
                toolCall.put("id", callId)
                queuedToolCalls.put(toolCall)
                queuedOpenToolCalls.add(OpenToolCall(callId, toolCallName(toolCall)))
            }
        }

        fun emitQueuedToolCallsIfNeeded() {
            if (queuedToolCalls.length() == 0) return

            messagesArray.put(
                JSONObject().apply {
                    put("role", "assistant")
                    if (!queuedAssistantToolText.isNullOrBlank()) {
                        put("content", queuedAssistantToolText)
                    }
                    put("tool_calls", queuedToolCalls)
                }
            )

            openToolCalls.addAll(queuedOpenToolCalls)
            queuedAssistantToolText = null
            queuedToolCalls = JSONArray()
            queuedOpenToolCalls.clear()
        }

        fun flushOpenToolCallsAsUnmatched(reason: String) {
            emitQueuedToolCallsIfNeeded()
            if (openToolCalls.isEmpty()) return

            AppLogger.w(
                "StructuredToolCallBridge",
                "发现未匹配的tool_calls，按工具结果缺失处理: count=${openToolCalls.size}, reason=$reason"
            )

            for (openToolCall in openToolCalls) {
                messagesArray.put(
                    JSONObject().apply {
                        put("role", "tool")
                        put("tool_call_id", openToolCall.id)
                        put("content", unmatchedToolResultContent(reason, openToolCall.matchingName))
                    }
                )
            }
            openToolCalls.clear()
        }

        for (turn in mergedHistory) {
            val rawContent =
                if (!preserveThinkInHistory && turn.kind == PromptTurnKind.ASSISTANT) {
                    ChatUtils.removeThinkingContent(turn.content)
                } else {
                    turn.content
                }
            val content = ChatUtils.stripOpenAiResponsesProtocolMarkup(rawContent)

            when (turn.kind) {
                PromptTurnKind.SYSTEM -> {
                    flushOpenToolCallsAsUnmatched("system_boundary")
                    messagesArray.put(
                        JSONObject().apply {
                            put("role", "system")
                            put("content", nonEmptyContent(content))
                        }
                    )
                }

                PromptTurnKind.USER,
                PromptTurnKind.SUMMARY -> {
                    flushOpenToolCallsAsUnmatched("user_boundary")
                    messagesArray.put(
                        JSONObject().apply {
                            put("role", "user")
                            put("content", nonEmptyContent(content))
                        }
                    )
                }

                PromptTurnKind.ASSISTANT -> {
                    val (textContent, parsedToolCalls) = parseXmlToolCalls(content)
                    val toolCalls =
                        if (parsedToolCalls != null) {
                            wrapPackageToolCallsWithProxy(parsedToolCalls)
                        } else {
                            null
                        }

                    if (toolCalls != null && toolCalls.length() > 0) {
                        flushOpenToolCallsAsUnmatched("assistant_tool_call_before_result")
                        queueToolCalls(textContent, toolCalls)
                    } else {
                        flushOpenToolCallsAsUnmatched("assistant_boundary")
                        messagesArray.put(
                            JSONObject().apply {
                                put("role", "assistant")
                                put("content", nonEmptyContent(content))
                            }
                        )
                    }
                }

                PromptTurnKind.TOOL_CALL -> {
                    val (textContent, parsedToolCalls) = parseXmlToolCalls(content)
                    val toolCalls =
                        if (parsedToolCalls != null) {
                            wrapPackageToolCallsWithProxy(parsedToolCalls)
                        } else {
                            null
                        }

                    if (toolCalls != null && toolCalls.length() > 0) {
                        flushOpenToolCallsAsUnmatched("typed_tool_call_before_result")
                        queueToolCalls(textContent, toolCalls)
                    } else {
                        flushOpenToolCallsAsUnmatched("typed_tool_call_without_payload")
                        messagesArray.put(
                            JSONObject().apply {
                                put("role", "assistant")
                                put("content", nonEmptyContent(content))
                            }
                        )
                    }
                }

                PromptTurnKind.TOOL_RESULT -> {
                    emitQueuedToolCallsIfNeeded()
                    val (textContent, toolResults) = parseXmlToolResults(content)
                    val resultsList = toolResults ?: emptyList()

                    if (resultsList.isNotEmpty() && openToolCalls.isNotEmpty()) {
                        val matchedCalls =
                            consumeMatchingToolCalls(openToolCalls, resultsList.map { it.name })
                        matchedCalls.forEach { matchedCall ->
                            val result = resultsList[matchedCall.resultIndex]
                            val toolMessage = JSONObject().apply {
                                put("role", "tool")
                                put("tool_call_id", matchedCall.call.id)
                                if (!result.name.isNullOrBlank()) {
                                    put("name", result.name)
                                }
                                put("content", nonEmptyContent(result.content))
                            }
                            messagesArray.put(toolMessage)
                        }
                        if (matchedCalls.size < resultsList.size) {
                            // Keep diagnostics on the module logger; logDebug is not a project API.
                            AppLogger.d(
                                "StructuredToolCallBridge",
                                "发现未匹配的tool_result: ${resultsList.size - matchedCalls.size}"
                            )
                        }

                        flushOpenToolCallsAsUnmatched("tool_result_partial_batch")
                        if (textContent.isNotBlank()) {
                            messagesArray.put(
                                JSONObject().apply {
                                    put("role", "user")
                                    put("content", textContent)
                                }
                            )
                        }
                    } else {
                        flushOpenToolCallsAsUnmatched("tool_result_without_structured_match")
                        if (textContent.isNotBlank()) {
                            messagesArray.put(
                                JSONObject().apply {
                                    put("role", "user")
                                    put("content", textContent)
                                }
                            )
                        }
                    }
                }
            }
        }

        flushOpenToolCallsAsUnmatched("history_end")
        return messagesArray
    }
    private fun nonEmptyContent(content: String): String {
        return if (content.isBlank()) "[Empty]" else content
    }

    private fun buildToolDefinitions(toolPrompts: List<ToolPrompt>): JSONArray {
        val tools = JSONArray()

        for (tool in toolPrompts) {
            tools.put(JSONObject().apply {
                put("type", "function")
                put("function", JSONObject().apply {
                    put("name", tool.name)
                    val fullDescription = if (tool.details.isNotEmpty()) {
                        "${tool.description}\n${tool.details}"
                    } else {
                        tool.description
                    }
                    put("description", fullDescription)
                    put("parameters", buildSchemaFromStructured(tool.parametersStructured ?: emptyList()))
                })
            })
        }

        return tools
    }

    private fun buildSchemaFromStructured(params: List<ToolParameterSchema>): JSONObject {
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
        // OpenAI-style tool schemas must keep `required` as an array, including an empty one.
        schema.put("required", required)

        return schema
    }

    private fun convertToolCallsToXml(toolCalls: JSONArray): String {
        val xml = StringBuilder()

        for (i in 0 until toolCalls.length()) {
            val toolCall = toolCalls.optJSONObject(i) ?: continue
            val function = toolCall.optJSONObject("function") ?: continue
            val name = function.optProviderToolName() ?: ""
            if (name.isBlank()) {
                continue
            }

            val argumentsRaw = function.optString("arguments", "")
            val paramsObj = kotlin.runCatching {
                JSONObject(argumentsRaw)
            }.getOrNull()

            val toolTagName = ChatMarkupRegex.generateRandomToolTagName()
            xml.append("\n<")
                .append(toolTagName)
                .append(" name=\"")
                .append(name)
                .append("\">")

            if (paramsObj != null) {
                val keys = paramsObj.keys()
                while (keys.hasNext()) {
                    val key = keys.next()
                    val value = paramsObj.opt(key)
                    xml.append("\n<param name=\"")
                        .append(key)
                        .append("\">")
                        .append(escapeXml(value?.toString() ?: ""))
                        .append("</param>")
                }
            } else if (argumentsRaw.isNotBlank()) {
                xml.append("\n<param name=\"_raw_arguments\">")
                    .append(escapeXml(argumentsRaw))
                    .append("</param>")
            }

            xml.append("\n</")
                .append(toolTagName)
                .append(">\n")
        }

        return xml.toString().trimEnd()
    }

    private fun parsePossibleToolCallsFromText(content: String): JSONArray? {
        val trimmed = content.trim()
        if (trimmed.isBlank()) {
            return null
        }

        val candidates = LinkedHashSet<String>()
        candidates.add(trimmed)

        val extractedJson = ChatUtils.extractJson(trimmed).trim()
        if (extractedJson.isNotBlank()) {
            candidates.add(extractedJson)
        }

        val extractedArray = ChatUtils.extractJsonArray(trimmed).trim()
        if (extractedArray.isNotBlank()) {
            candidates.add(extractedArray)
        }

        val fencedRegex = Regex("```(?:json)?\\s*([\\s\\S]*?)```", RegexOption.IGNORE_CASE)
        fencedRegex.findAll(trimmed).forEach { match ->
            val fenced = match.groupValues.getOrNull(1)?.trim().orEmpty()
            if (fenced.isNotBlank()) {
                candidates.add(fenced)
            }
        }

        for (candidate in candidates) {
            val fromObject = kotlin.runCatching {
                extractToolCallsFromAny(JSONObject(candidate))
            }.getOrNull()
            if (fromObject != null && fromObject.length() > 0) {
                return fromObject
            }

            val fromArray = kotlin.runCatching {
                extractToolCallsFromAny(JSONArray(candidate))
            }.getOrNull()
            if (fromArray != null && fromArray.length() > 0) {
                return fromArray
            }
        }

        return null
    }

    private fun extractToolCallsFromAny(root: JSONObject): JSONArray? {
        root.optJSONArray("tool_calls")?.let { array ->
            val normalized = normalizeToolCalls(array)
            if (normalized.length() > 0) {
                return normalized
            }
        }

        root.optJSONObject("function_call")?.let { functionCall ->
            val normalized = normalizeSingleToolCall(functionCall, 0)
            if (normalized != null) {
                return JSONArray().put(normalized)
            }
        }

        if (root.optString("type", "") == "function_call") {
            val normalized = normalizeSingleToolCall(root, 0)
            if (normalized != null) {
                return JSONArray().put(normalized)
            }
        }

        root.optJSONArray("output")?.let { outputArray ->
            val normalized = normalizeToolCalls(outputArray)
            if (normalized.length() > 0) {
                return normalized
            }
        }

        return null
    }

    private fun extractToolCallsFromAny(root: JSONArray): JSONArray? {
        val normalized = normalizeToolCalls(root)
        return if (normalized.length() > 0) normalized else null
    }

    private fun normalizeToolCalls(source: JSONArray): JSONArray {
        val normalized = JSONArray()
        for (i in 0 until source.length()) {
            val item = source.optJSONObject(i) ?: continue
            val normalizedCall = normalizeSingleToolCall(item, i) ?: continue
            normalized.put(normalizedCall)
        }
        return normalized
    }

    private fun normalizeSingleToolCall(raw: JSONObject, index: Int): JSONObject? {
        val functionObject = raw.optJSONObject("function")
        val functionCallObject = raw.optJSONObject("function_call")

        val name = functionObject.optProviderToolName()
            ?: raw.optProviderToolName()
            ?: functionCallObject.optProviderToolName()
            ?: ""
        if (name.isBlank()) {
            return null
        }

        val argumentsValue: Any? = when {
            functionObject != null && functionObject.has("arguments") -> functionObject.opt("arguments")
            raw.has("arguments") -> raw.opt("arguments")
            functionCallObject != null && functionCallObject.has("arguments") -> functionCallObject.opt("arguments")
            else -> null
        }

        val arguments = when (argumentsValue) {
            is JSONObject, is JSONArray -> argumentsValue.toString()
            is String -> if (argumentsValue.isBlank()) "{}" else argumentsValue
            null -> "{}"
            else -> argumentsValue.toString()
        }

        val rawId = raw.optString("id", "")
            .ifBlank { raw.optString("call_id", "") }
            .ifBlank { "call_${sanitizeToolCallId(name)}_$index" }
        val callId = sanitizeToolCallId(rawId)

        return JSONObject().apply {
            put("id", callId)
            put("type", "function")
            put("function", JSONObject().apply {
                put("name", name)
                put("arguments", arguments)
            })
        }
    }

    private fun parseXmlToolCalls(content: String): Pair<String, JSONArray?> {
        val matches = ChatMarkupRegex.toolCallPattern.findAll(content)
        if (!matches.any()) {
            return content to null
        }

        val toolCalls = JSONArray()
        var textContent = content
        var callIndex = 0

        matches.forEach { match ->
            val toolName = match.groupValues[2]
            val toolBody = match.groupValues[3]

            val params = JSONObject()
            ChatMarkupRegex.toolParamPattern.findAll(toolBody).forEach { paramMatch ->
                val paramName = paramMatch.groupValues[1]
                val paramValue = XmlEscaper.unescape(paramMatch.groupValues[2].trim())
                params.put(paramName, paramValue)
            }

            val toolNamePart = sanitizeToolCallId(toolName)
            val hashPart = stableIdHashPart("${toolName}:${params}")
            val callId = sanitizeToolCallId("call_${toolNamePart}_${hashPart}_$callIndex")

            toolCalls.put(JSONObject().apply {
                put("id", callId)
                put("type", "function")
                put("function", JSONObject().apply {
                    put("name", toolName)
                    put("arguments", params.toString())
                })
            })

            callIndex++
            textContent = textContent.replace(match.value, "")
        }

        return textContent.trim() to toolCalls
    }

    private fun wrapPackageToolCallsWithProxy(toolCalls: JSONArray): JSONArray {
        val wrappedToolCalls = JSONArray()

        for (i in 0 until toolCalls.length()) {
            val toolCall = toolCalls.optJSONObject(i) ?: continue
            val function = toolCall.optJSONObject("function")
            if (function == null) {
                wrappedToolCalls.put(toolCall)
                continue
            }

            val toolName = function.optProviderToolName() ?: ""
            if (!toolName.contains(":") || toolName == "package_proxy") {
                wrappedToolCalls.put(toolCall)
                continue
            }

            val rawArguments = function.optString("arguments", "{}")
            val originalArguments = JSONObject(if (rawArguments.isBlank()) "{}" else rawArguments)
            val wrappedFunction = JSONObject(function.toString()).apply {
                put("name", "package_proxy")
                put(
                    "arguments",
                    JSONObject().apply {
                        put("tool_name", toolName)
                        put("params", originalArguments)
                    }.toString()
                )
            }

            wrappedToolCalls.put(JSONObject(toolCall.toString()).apply {
                put("function", wrappedFunction)
            })
        }

        return wrappedToolCalls
    }

    private fun parseXmlToolResults(content: String): Pair<String, List<ToolResultRecord>?> {
        val matches = ChatMarkupRegex.toolResultAnyPattern.findAll(content)
        if (!matches.any()) {
            return content to null
        }

        val results = mutableListOf<ToolResultRecord>()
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
            val resultName = ChatMarkupRegex.nameAttr.find(openingTag)?.groupValues?.getOrNull(1)
            results.add(ToolResultRecord(resultName, resultContent))
            textContent = textContent.replace(match.value, "").trim()
        }

        return textContent.trim() to results
    }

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

    private fun escapeXml(text: String): String {
        return XmlEscaper.escape(text)
    }

    private fun sanitizeToolCallId(raw: String): String {
        val output = buildString(raw.length) {
            raw.forEach { ch ->
                if (ch.isLetterOrDigit() || ch == '_' || ch == '-') {
                    append(ch)
                } else {
                    append('_')
                }
            }
        }.replace(Regex("_+"), "_").trim('_')
        return if (output.isEmpty()) "call" else output
    }

    private fun generatedToolCallId(ordinal: Int): String {
        val raw = "${stableIdHashPart("tool_call:$ordinal")}_$ordinal"
        val cleaned = raw.filter { it.isLetterOrDigit() }
        if (cleaned.isEmpty()) return "call00000"
        if (cleaned.length == 9) return cleaned
        if (cleaned.length > 9) return cleaned.takeLast(9)
        val filler = stableIdHashPart(raw)
        return (cleaned + filler + "000000000").take(9)
    }

    private fun stableIdHashPart(raw: String): String {
        val hash = raw.hashCode()
        val positive = if (hash == Int.MIN_VALUE) 0 else abs(hash)
        val base = positive.toString(36).filter { it.isLetterOrDigit() }.lowercase()
        return if (base.isEmpty()) "0" else base
    }
}

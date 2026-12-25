package com.ai.assistance.operit.api.chat.enhance

import android.content.Context
import com.ai.assistance.operit.util.AppLogger
import com.ai.assistance.operit.core.chat.hooks.PromptHookContext
import com.ai.assistance.operit.core.chat.hooks.PromptHookRegistry
import com.ai.assistance.operit.core.chat.hooks.PromptTurn
import com.ai.assistance.operit.core.chat.hooks.PromptTurnKind
import com.ai.assistance.operit.data.preferences.LearningPromptSnapshotRepository
import com.ai.assistance.operit.data.preferences.OrbitProfile
import com.ai.assistance.operit.data.preferences.resolveSystem
import com.ai.assistance.operit.core.chat.hooks.SummaryHookContext
import com.ai.assistance.operit.core.chat.hooks.SummaryHookRegistry
import com.ai.assistance.operit.core.chat.hooks.buildActivePromptHookMetadata
import com.ai.assistance.operit.core.chat.hooks.toPromptTurns
import com.ai.assistance.operit.core.chat.hooks.withContent
import com.ai.assistance.operit.core.config.SystemPromptConfig
import com.ai.assistance.operit.core.config.SystemToolPrompts
import com.ai.assistance.operit.R
import com.ai.assistance.operit.core.tools.AIToolHandler
import com.ai.assistance.operit.core.tools.packTool.PackageManager
import com.ai.assistance.operit.data.model.AITool
import com.ai.assistance.operit.data.model.ConversationSummaryConfig
import com.ai.assistance.operit.data.model.FunctionType
import com.ai.assistance.operit.data.model.ModelParameter
import com.ai.assistance.operit.data.model.ToolParameter
import com.ai.assistance.operit.core.tools.UIPageResultData
import com.ai.assistance.operit.core.tools.SimplifiedUINode
import com.ai.assistance.operit.core.config.FunctionalPrompts
import com.ai.assistance.operit.data.preferences.ApiPreferences
import com.ai.assistance.operit.data.preferences.DisplayPreferencesManager
import com.ai.assistance.operit.data.preferences.WaifuPreferences
import com.ai.assistance.operit.data.preferences.CharacterCardManager
import com.ai.assistance.operit.data.preferences.ActivePromptManager
import com.ai.assistance.operit.data.preferences.CharacterCardToolAccessResolver
import com.ai.assistance.operit.data.model.PromptFunctionType
import com.ai.assistance.operit.data.preferences.UserProfileDocumentRepository
import com.ai.assistance.operit.data.preferences.preferencesManager
import com.ai.assistance.operit.util.ChatMarkupRegex
import com.ai.assistance.operit.util.ChatUtils
import com.ai.assistance.operit.core.tools.ToolProgressBus
import com.ai.assistance.operit.util.streamnative.NativeXmlSplitter
import com.github.difflib.DiffUtils
import com.github.difflib.UnifiedDiffUtils
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.launch
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.json.JSONArray
import org.json.JSONException
import org.json.JSONObject
import com.ai.assistance.operit.core.tools.ComputerDesktopActionResultData
import com.ai.assistance.operit.util.LocaleUtils
import com.ai.assistance.operit.api.chat.compaction.ContextCompaction
import com.ai.assistance.operit.api.chat.enhance.MultiServiceManager
import com.ai.assistance.operit.data.repository.CustomEmojiRepository
import com.ai.assistance.operit.api.chat.llmprovider.MediaLinkBuilder
import com.ai.assistance.operit.api.chat.llmprovider.MediaLinkParser

private val toolExecutionMetadataAttributeRegex = Regex(
    """\s+(?:call_id|invocation_index|duration_ms|execution_state|final|orbit_card)="[^"]*"""",
    RegexOption.IGNORE_CASE,
)

/** Stop a blocking provider read when this summary is cancelled, before its chat slot is released. */
internal suspend fun <T> withSummaryConnection(cancelConnection: () -> Unit, request: suspend () -> T): T =
    kotlinx.coroutines.coroutineScope {
        val owner = coroutineContext[kotlinx.coroutines.Job]!!
        val watcher = launch(kotlinx.coroutines.Dispatchers.IO, start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
            try { kotlinx.coroutines.awaitCancellation() }
            finally { if (!owner.isActive) cancelConnection() }
        }
        try {
            coroutineContext.ensureActive()
            request()
        } catch (e: Exception) {
            // Closing a socket can surface as IOException even though the user stopped the job.
            coroutineContext.ensureActive()
            throw e
        } finally {
            watcher.cancel()
        }
    }

/**
 * Rewrites each tool result as `<name attrs-without-metadata>body</name>`. Every tool round runs
 * this over the whole history, so a text is only copied when some result actually changes (its
 * metadata goes, or its closing tag is written differently from its opening); otherwise the same
 * String comes back. The body is never cut out on its own.
 */
internal fun stripToolExecutionMetadataFromToolResults(content: String): String {
    val matcher = ChatMarkupRegex.toolResultTagWithAttrs.toPattern().matcher(content)
    var output: StringBuilder? = null
    var copied = 0
    while (matcher.find()) {
        val tagName = content.substring(matcher.start(1), matcher.end(1))
        val rawAttrs = content.substring(matcher.start(2), matcher.end(2))
        val attrs = toolExecutionMetadataAttributeRegex.replace(rawAttrs, "")
        // The match ends with "</" + closing name + ">".
        val closingStart = matcher.end(3) + 2
        val closingLength = matcher.end() - 1 - closingStart
        val sameClosing = closingLength == tagName.length &&
            content.regionMatches(closingStart, tagName, 0, tagName.length, ignoreCase = false)
        if (attrs == rawAttrs && sameClosing) continue
        val builder = output ?: StringBuilder(content.length).also { output = it }
        builder.append(content, copied, matcher.start())
            .append('<').append(tagName).append(attrs).append('>')
            .append(content, matcher.start(3), matcher.end(3))
            .append("</").append(tagName).append('>')
        copied = matcher.end()
    }
    val builder = output ?: return content
    return builder.append(content, copied, content.length).toString()
}

internal fun mergeToolResultImageLinksForHistory(
    segments: List<PromptTurn>,
): List<PromptTurn> {
    val merged = mutableListOf<PromptTurn>()
    for (segment in segments) {
        val isStandaloneImagePayload =
            segment.kind == PromptTurnKind.ASSISTANT &&
                MediaLinkParser.hasImageLinks(segment.content) &&
                MediaLinkParser.removeImageLinks(segment.content).isBlank()
        val precedingToolResult = merged.lastOrNull()

        if (isStandaloneImagePayload && precedingToolResult?.kind == PromptTurnKind.TOOL_RESULT) {
            merged[merged.lastIndex] =
                precedingToolResult.copy(
                    content = "${precedingToolResult.content.trimEnd()}\n${segment.content.trimStart()}"
                )
        } else {
            merged.add(segment)
        }
    }
    return merged
}

/** 处理会话相关功能的服务类，包括会话总结、偏好处理和对话切割准备 */
class ConversationService(
    private val context: Context,
    private val customEmojiRepository: CustomEmojiRepository
    ) {

    companion object {
        private const val TAG = "ConversationService"
        private const val APPLY_FILE_TOOL_NAME = "apply_file"
        private val fileRequestContentRegex = Regex(
            """<file-request-content\b[^>]*><!\[CDATA\[(.*?)\]\]></file-request-content>""",
            setOf(RegexOption.IGNORE_CASE, RegexOption.DOT_MATCHES_ALL)
        )
    }

    private val apiPreferences = ApiPreferences.getInstance(context)
    private val displayPreferencesManager = DisplayPreferencesManager.getInstance(context)
    private val waifuPreferences = WaifuPreferences.getInstance(context)
    private val characterCardManager = CharacterCardManager.getInstance(context)
    private val characterCardToolAccessResolver = CharacterCardToolAccessResolver.getInstance(context)
    private val activePromptManager = ActivePromptManager.getInstance(context)
    private val userProfileDocumentRepository = UserProfileDocumentRepository.getInstance(context)
    private val conversationMutex = Mutex()

    /**
     * 生成对话总结
     * @param messages 要总结的消息列表
     * @return 生成的总结文本
     */
    suspend fun generateSummary(
            messages: List<Pair<String, String>>,
            multiServiceManager: MultiServiceManager
    ): String {
        return generateSummaryFromPromptTurns(messages.toPromptTurns(), null, multiServiceManager)
    }

    /**
     * 生成对话总结，并且包含上一次的总结内容
     * @param messages 要总结的消息列表
     * @param previousSummary 上一次的总结内容，可以为null
     * @return 生成的总结文本
     */
    suspend fun generateSummary(
            messages: List<Pair<String, String>>,
            previousSummary: String?,
            multiServiceManager: MultiServiceManager
    ): String {
        return generateSummaryFromPromptTurns(messages.toPromptTurns(), previousSummary, multiServiceManager)
    }

    suspend fun generateSummaryFromPromptTurns(
            messages: List<PromptTurn>,
            previousSummary: String?,
            multiServiceManager: MultiServiceManager,
            summaryConfig: ConversationSummaryConfig = ConversationSummaryConfig(),
            showsProgress: Boolean = true,
    ): String {
        // A summary written ahead in the background runs on its own provider: replacing or dropping
        // it closes that provider's connection, and it never shares the foreground summary's.
        val isolated = kotlinx.coroutines.currentCoroutineContext()[com.ai.assistance.operit.api.chat.compaction.IsolatedSummary]
        val quiet = isolated?.background == true
        val isolatedLease = isolated?.let { multiServiceManager.acquireIsolatedServiceForFunction(FunctionType.SUMMARY) }
        // A plugin provider cannot be built apart from the shared one, so a background summary on it
        // could not be stopped; the summary is then written when compaction is due.
        if (quiet && isolatedLease == null) {
            throw java.io.IOException("No background summary on a plugin provider")
        }
        try {
            val useEnglish = LocaleUtils.usesEnglishPrompt(context)
            val activePromptMetadata = buildActivePromptHookMetadata(context)
            var systemPrompt =
                FunctionalPrompts.buildSummarySystemPrompt(
                    previousSummary = previousSummary,
                    useEnglish = useEnglish,
                    summaryConfig = summaryConfig
                )
            val sanitizedMessages =
                ChatUtils.stripOpenAiResponsesReasoningMetaTurns(
                    ChatUtils.stripGeminiThoughtSignatureMetaTurns(messages)
                ).map { turn ->
                    // The thinking is sent too (see below); what it says of tools must not read as calls.
                    if (turn.kind != PromptTurnKind.ASSISTANT) turn
                    else turn.withContent(ContextCompaction.withToolsInThinkingAsText(turn.content))
                }

            // Get all model parameters from preferences (with enabled state)
            val modelParameters = multiServiceManager.getModelParametersForFunction(FunctionType.SUMMARY)
            val serializedModelParameters = serializeSummaryHookModelParameters(modelParameters)

            // 获取SUMMARY功能类型的AIService实例
            val summaryService = isolatedLease?.service ?: multiServiceManager.getServiceForFunction(FunctionType.SUMMARY)
            var summaryHistory = sanitizedMessages
            var summaryPrompt = FunctionalPrompts.summaryUserMessage(useEnglish)
            val baseSummaryMetadata =
                mapOf(
                    "providerModel" to summaryService.providerModel,
                    "sourceMessageCount" to summaryHistory.size
                ) + activePromptMetadata

            val beforePrepareContext =
                SummaryHookRegistry.dispatchSummaryGenerateHooks(
                    SummaryHookContext(
                        stage = "before_prepare_summary_prompt",
                        useEnglish = useEnglish,
                        previousSummary = previousSummary,
                        chatHistory = summaryHistory,
                        systemPrompt = systemPrompt,
                        summaryPrompt = summaryPrompt,
                        modelParameters = serializedModelParameters,
                        metadata = baseSummaryMetadata
                    )
                )
            summaryHistory = beforePrepareContext.chatHistory
            systemPrompt = beforePrepareContext.systemPrompt ?: systemPrompt
            summaryPrompt = beforePrepareContext.summaryPrompt ?: summaryPrompt
            var preparedHistory =
                beforePrepareContext.preparedHistory.takeIf { it.isNotEmpty() }
                    ?: buildSummaryPreparedHistory(
                        systemPrompt = systemPrompt,
                        chatHistory = summaryHistory,
                        summaryPrompt = summaryPrompt
                    )

            val beforeSendBasePreparedHistory = preparedHistory
            val beforeSendContext =
                SummaryHookRegistry.dispatchSummaryGenerateHooks(
                    SummaryHookContext(
                        stage = "before_send_to_model",
                        useEnglish = useEnglish,
                        previousSummary = previousSummary,
                        chatHistory = summaryHistory,
                        preparedHistory = preparedHistory,
                        systemPrompt = systemPrompt,
                        summaryPrompt = summaryPrompt,
                        modelParameters = serializedModelParameters,
                        metadata =
                            baseSummaryMetadata + mapOf(
                                "preparedMessageCount" to preparedHistory.size
                            )
                    )
                )
            summaryHistory = beforeSendContext.chatHistory
            systemPrompt = beforeSendContext.systemPrompt ?: systemPrompt
            summaryPrompt = beforeSendContext.summaryPrompt ?: summaryPrompt
            preparedHistory =
                if (beforeSendContext.preparedHistory != beforeSendBasePreparedHistory) {
                    beforeSendContext.preparedHistory
                } else {
                    buildSummaryPreparedHistory(
                        systemPrompt = systemPrompt,
                        chatHistory = summaryHistory,
                        summaryPrompt = summaryPrompt
                    )
                }

            // 使用summaryService发送请求，收集完整响应
            val contentBuilder = StringBuilder()
            // A summary written ahead in the background shows no progress: the bar belongs to whatever runs now.
            fun showProgress(progress: Float, message: String) {
                if (showsProgress && !quiet) ToolProgressBus.update(ToolProgressBus.SUMMARY_PROGRESS_TOOL_NAME, progress, message)
            }

            showProgress(0.05f, context.getString(R.string.conversation_summary_preparing))

            data class Stage(
                val matchers: List<(String) -> Boolean>,
                val progress: Float,
                val message: String
            )

            val stages = listOf(
                Stage(
                    matchers = listOf({ it.contains(FunctionalPrompts.SUMMARY_MARKER_EN) || it.contains(FunctionalPrompts.SUMMARY_MARKER_CN) }),
                    progress = 0.20f,
                    message = context.getString(R.string.conversation_summary_writing_title)
                ),
                Stage(
                    matchers = listOf({ it.contains(FunctionalPrompts.SUMMARY_SECTION_CORE_TASK_EN) || it.contains(FunctionalPrompts.SUMMARY_SECTION_CORE_TASK_CN) }),
                    progress = 0.40f,
                    message = context.getString(R.string.conversation_summary_core_task)
                ),
                Stage(
                    matchers = listOf({ it.contains(FunctionalPrompts.SUMMARY_SECTION_INTERACTION_EN) || it.contains(FunctionalPrompts.SUMMARY_SECTION_INTERACTION_CN) }),
                    progress = 0.55f,
                    message = context.getString(R.string.conversation_summary_interaction)
                ),
                Stage(
                    matchers = listOf({ it.contains(FunctionalPrompts.SUMMARY_SECTION_PROGRESS_EN) || it.contains(FunctionalPrompts.SUMMARY_SECTION_PROGRESS_CN) }),
                    progress = 0.70f,
                    message = context.getString(R.string.conversation_summary_progress)
                ),
                Stage(
                    matchers = listOf({ it.contains(FunctionalPrompts.SUMMARY_SECTION_KEY_INFO_EN) || it.contains(FunctionalPrompts.SUMMARY_SECTION_KEY_INFO_CN) }),
                    progress = 0.85f,
                    message = context.getString(R.string.conversation_summary_key_info)
                ),
                Stage(
                    matchers = listOf({ it.contains("=======================================") || it.contains("============================") }),
                    progress = 0.95f,
                    message = context.getString(R.string.conversation_summary_finishing)
                )
            )

            var lastStageIndex = -1
            fun updateStageIfNeeded() {
                if (lastStageIndex + 1 >= stages.size) return
                val snapshot = contentBuilder.toString()
                while (lastStageIndex + 1 < stages.size) {
                    val next = stages[lastStageIndex + 1]
                    val matched = next.matchers.any { it(snapshot) }
                    if (!matched) break
                    lastStageIndex += 1
                    showProgress(next.progress, next.message)
                }
            }

            suspend fun collectSummary() {
                summaryService.sendMessage(
                    context = context,
                    chatHistory = preparedHistory,
                    modelParameters = modelParameters,
                    // The summary covers the thinking too. A provider that sends it back in a field of
                    // its own does so anyway; the others get it as text.
                    preserveThinkInHistory = true,
                    statsCategory = com.ai.assistance.operit.data.stats.TokenStatCategory.SUMMARY
                ).collect { content ->
                    contentBuilder.append(content)
                    updateStageIfNeeded()
                }
            }
            if (isolated != null) withSummaryConnection(summaryService::cancelStreaming, ::collectSummary)
            else collectSummary()

            showProgress(1f, context.getString(R.string.conversation_summary_completed))

            // 获取完整的总结内容
            var summaryContent = ChatUtils.removeThinkingContent(contentBuilder.toString().trim())

            // 获取本次总结生成的token统计
            val inputTokens = summaryService.inputTokenCount
            val cachedInputTokens = summaryService.cachedInputTokenCount
            val outputTokens = summaryService.outputTokenCount

            val afterGenerateContext =
                SummaryHookRegistry.dispatchSummaryGenerateHooks(
                    SummaryHookContext(
                        stage = "after_generate_summary",
                        useEnglish = useEnglish,
                        previousSummary = previousSummary,
                        chatHistory = summaryHistory,
                        preparedHistory = preparedHistory,
                        systemPrompt = systemPrompt,
                        summaryPrompt = summaryPrompt,
                        summaryResult = summaryContent,
                        modelParameters = serializedModelParameters,
                        metadata =
                            baseSummaryMetadata + mapOf(
                                "preparedMessageCount" to preparedHistory.size,
                                "inputTokens" to inputTokens,
                                "cachedInputTokens" to cachedInputTokens,
                                "outputTokens" to outputTokens
                            )
                    )
                )
            summaryContent = afterGenerateContext.summaryResult ?: summaryContent

            // 如果内容为空，返回默认消息
            if (summaryContent.isBlank()) {
                throw IllegalStateException(context.getString(R.string.chat_summarize_failed_no_valid_summary))
            }

            AppLogger.d(TAG, "总结生成使用了输入token: $inputTokens, 缓存token: $cachedInputTokens, 输出token: $outputTokens")

            return summaryContent
        } catch (e: Exception) {
            AppLogger.e(TAG, "生成总结时出错", e)
            // return "对话摘要：生成摘要时出错，但对话仍在继续。"
            throw e
        } finally {
            isolatedLease?.let { lease -> try { lease.service.cancelStreaming() } finally { lease.close() } }
        }
    }



    suspend fun generateConversationTitle(
        userText: String,
        attachmentFileNames: List<String>,
        multiServiceManager: MultiServiceManager,
        fromRecentConversation: Boolean = false,
    ): String {
        return try {
            val useEnglish = LocaleUtils.usesEnglishPrompt(context)
            val systemPrompt = FunctionalPrompts.conversationTitleSystemPrompt(useEnglish, fromRecentConversation)
            val userPrompt = if (fromRecentConversation) userText else FunctionalPrompts.conversationTitleUserPrompt(
                userText = userText,
                attachmentFileNames = attachmentFileNames,
                useEnglish = useEnglish
            )
            val preparedHistory = listOf(
                PromptTurn(kind = PromptTurnKind.SYSTEM, content = systemPrompt),
                PromptTurn(kind = PromptTurnKind.USER, content = userPrompt)
            )
            val modelParameters = multiServiceManager.getModelParametersForFunction(FunctionType.TITLE_GENERATION)
            val titleService = multiServiceManager.getServiceForFunction(FunctionType.TITLE_GENERATION)
            val contentBuilder = StringBuilder()
            titleService.sendMessage(
                context = context,
                chatHistory = preparedHistory,
                modelParameters = modelParameters,
                stream = false,
                enableRetry = false,
                statsCategory = com.ai.assistance.operit.data.stats.TokenStatCategory.TITLE
            ).collect { content -> contentBuilder.append(content) }

            val title = sanitizeConversationTitle(
                ChatUtils.removeThinkingContent(contentBuilder.toString().trim())
            )

            val inputTokens = titleService.inputTokenCount
            val cachedInputTokens = titleService.cachedInputTokenCount
            val outputTokens = titleService.outputTokenCount
            AppLogger.d(TAG, "标题生成使用了输入token: $inputTokens, 缓存token: $cachedInputTokens, 输出token: $outputTokens")

            title
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) throw e
            AppLogger.e(TAG, "生成对话标题时出错", e)
            ""
        }
    }

    private fun sanitizeConversationTitle(rawTitle: String): String {
        val firstLine = rawTitle
            .lineSequence()
            .map { it.trim() }
            .firstOrNull { it.isNotBlank() }
            .orEmpty()
        return firstLine
            .replace(Regex("^[#*`_>\\-\\s]+"), "")
            .replace(Regex("[#*`_]+$"), "")
            .replace(Regex("[\\p{Cntrl}&&[^\\n\\t]]"), "")
            .replace(Regex("\\s+"), " ")
            .trim()
            .trim('"', '\'', '“', '”', '‘', '’', '「', '」', '『', '』')
            .trimEnd('.', '。', '!', '！', '?', '？', ':', '：', ';', '；', ',', '，')
            .take(40)
            .trim()
    }

    private fun buildSummaryPreparedHistory(
        systemPrompt: String,
        chatHistory: List<PromptTurn>,
        summaryPrompt: String
    ): List<PromptTurn> {
        return listOf(PromptTurn(kind = PromptTurnKind.SYSTEM, content = systemPrompt)) +
            chatHistory +
            PromptTurn(
                kind = PromptTurnKind.USER,
                content = summaryPrompt
            )
    }

    private fun serializeSummaryHookModelParameters(
        modelParameters: List<ModelParameter<*>>
    ): List<Map<String, Any?>> {
        return modelParameters.map { parameter ->
            mapOf(
                "id" to parameter.id,
                "name" to parameter.name,
                "apiName" to parameter.apiName,
                "description" to parameter.description,
                "defaultValue" to parameter.defaultValue,
                "currentValue" to parameter.currentValue,
                "isEnabled" to parameter.isEnabled,
                "valueType" to parameter.valueType.name,
                "minValue" to parameter.minValue,
                "maxValue" to parameter.maxValue,
                "category" to parameter.category.name,
                "isCustom" to parameter.isCustom
            )
        }
    }

    /**
     * 为聊天准备对话历史记录
     * @param chatHistory 原始聊天历史
     * @param processedInput 处理后的用户输入
     * @param workspacePath 当前绑定的工作区路径，可以为null
     * @param packageManager 包管理器
     * @param promptFunctionType 提示函数类型
     * @param hasImageRecognition Whether a backend image recognition service is configured
     * @return 准备好的对话历史列表
     */
    suspend fun prepareConversationHistory(
            chatHistory: List<PromptTurn>,
            processedInput: String,
            chatId: String?,
            workspacePath: String?,
            workspaceEnv: String? = null,
            packageManager: PackageManager,
            promptFunctionType: PromptFunctionType,
            customSystemPromptTemplate: String? = null,
            roleCardId: String? = null,
            enableGroupOrchestrationHint: Boolean = false,
            groupParticipantNamesText: String? = null,
            proxySenderName: String? = null,
            hasImageRecognition: Boolean = false,
            hasAudioRecognition: Boolean = false,
            hasVideoRecognition: Boolean = false,
            chatModelHasDirectAudio: Boolean = false,
            chatModelHasDirectVideo: Boolean = false,
            useToolCallApi: Boolean = false,
            chatModelHasDirectImage: Boolean = false,
            memorySpaceIdOverride: String? = null,
            additionalSystemPrompt: String? = null,
            isSubTask: Boolean = false,
            dispatchHistoryHooks: (PromptHookContext) -> PromptHookContext = PromptHookRegistry::dispatchPromptHistoryHooks,
            dispatchSystemPromptComposeHooks: (PromptHookContext) -> PromptHookContext = PromptHookRegistry::dispatchSystemPromptComposeHooks,
            dispatchToolPromptComposeHooks: (PromptHookContext) -> PromptHookContext = PromptHookRegistry::dispatchToolPromptComposeHooks
    ): List<PromptTurn> {
        // Settle which Orbit (if any) owns this chat before the first plugin hook runs, so hooks
        // that cannot look up a chat's parents (an older subagent's, say) still keep to the Orbit's own.
        chatId?.takeIf { it.isNotBlank() }?.let {
            com.ai.assistance.operit.features.orbit.OrbitMemoryScope.registerDescendant(context, it)
        }
        val activePromptMetadata =
            buildActivePromptHookMetadata(
                context,
                chatId,
                roleCardId,
                includeActivePrompt = !isSubTask,
            )
        val beforeContext =
            dispatchHistoryHooks(
                PromptHookContext(
                    stage = "before_prepare_history",
                    chatId = chatId,
                    promptFunctionType = promptFunctionType.name,
                    processedInput = processedInput,
                    chatHistory = chatHistory,
                    metadata =
                        mapOf(
                            "workspacePath" to workspacePath,
                            "workspaceEnv" to workspaceEnv,
                            "customSystemPromptTemplate" to customSystemPromptTemplate,
                            "enableGroupOrchestrationHint" to enableGroupOrchestrationHint,
                            "groupParticipantNamesText" to groupParticipantNamesText,
                            "proxySenderName" to proxySenderName,
                            "hasImageRecognition" to hasImageRecognition,
                            "hasAudioRecognition" to hasAudioRecognition,
                            "hasVideoRecognition" to hasVideoRecognition,
                            "chatModelHasDirectAudio" to chatModelHasDirectAudio,
                            "chatModelHasDirectVideo" to chatModelHasDirectVideo,
                            "useToolCallApi" to useToolCallApi,
                            "chatModelHasDirectImage" to chatModelHasDirectImage,
                            "isSubTask" to isSubTask,
                        ) + activePromptMetadata
                )
            )
        val effectiveChatHistory = beforeContext.chatHistory
        val preparedHistory = mutableListOf<PromptTurn>()
        var resolvedUseEnglish: Boolean? = null
        conversationMutex.withLock {
            // Add system prompt if not already present
            if (!effectiveChatHistory.any { it.kind == PromptTurnKind.SYSTEM }) {
                // Built in a method of its own: inline here it made this one too large for
                // ART's fast interpreter (see MessageProcessingDelegate.SendTurn).
                val (savedSystem, useEnglish) = LearningPromptSnapshotRepository.withPromptReads {
                    buildSystemPrompt(
                        chatId = chatId,
                        workspacePath = workspacePath,
                        workspaceEnv = workspaceEnv,
                        packageManager = packageManager,
                        promptFunctionType = promptFunctionType,
                        customSystemPromptTemplate = customSystemPromptTemplate,
                        roleCardId = roleCardId,
                        enableGroupOrchestrationHint = enableGroupOrchestrationHint,
                        groupParticipantNamesText = groupParticipantNamesText,
                        proxySenderName = proxySenderName,
                        hasImageRecognition = hasImageRecognition,
                        hasAudioRecognition = hasAudioRecognition,
                        hasVideoRecognition = hasVideoRecognition,
                        chatModelHasDirectAudio = chatModelHasDirectAudio,
                        chatModelHasDirectVideo = chatModelHasDirectVideo,
                        useToolCallApi = useToolCallApi,
                        chatModelHasDirectImage = chatModelHasDirectImage,
                        memorySpaceIdOverride = memorySpaceIdOverride,
                        additionalSystemPrompt = additionalSystemPrompt,
                        isSubTask = isSubTask,
                        dispatchSystemPromptComposeHooks = dispatchSystemPromptComposeHooks,
                        dispatchToolPromptComposeHooks = dispatchToolPromptComposeHooks,
                        effectiveChatHistory = effectiveChatHistory,
                        activePromptMetadata = activePromptMetadata,
                    )
                }
                resolvedUseEnglish = useEnglish
                preparedHistory.add(
                    0,
                    PromptTurn(
                        kind = PromptTurnKind.SYSTEM,
                        content = savedSystem
                    )
                )
            }

            // Process each message in chat history
            effectiveChatHistory.forEachIndexed { index, message ->
                val kind = message.kind

                // If it's an assistant message, check for tool results
                if (kind == PromptTurnKind.ASSISTANT) {
                    // Cards were already shown to the user; the model only needs their visible content.
                    val content = com.ai.assistance.operit.ui.common.dynamicui.CardTranscript.forModel(message.content)
                    val xmlTags = splitXmlTag(content)
                    if (xmlTags.isNotEmpty()) {
                        // Process the message with tool results
                        processChatMessageWithTools(content, xmlTags, preparedHistory, index, effectiveChatHistory.size, message.metadata)
                    } else {
                        // Add the message as is
                        preparedHistory.add(if (content === message.content) message else message.copy(content = content))
                    }
                } else if (kind == PromptTurnKind.TOOL_RESULT) {
                    preparedHistory.add(message.copy(content = normalizeToolResultMarkupForModel(message.content)))
                } else if (kind == PromptTurnKind.SYSTEM) {
                    val clean = SystemToolPrompts.withoutDisabledTodoInstructions(context, message.content)
                    preparedHistory.add(if (clean === message.content) message else message.copy(content = clean))
                } else {
                    // Add typed turns as is
                    preparedHistory.add(message)
                }
            }
        }
        val afterContext =
            dispatchHistoryHooks(
                beforeContext.copy(
                    stage = "after_prepare_history",
                    useEnglish = resolvedUseEnglish,
                    preparedHistory = preparedHistory
                )
            )
        return afterContext.preparedHistory
    }

    /** Whose prompt [buildSystemPrompt] writes: its memory space, saved snapshot, user and proxy card. */
    private class PromptOwner(
        val orbitSpace: String?,
        val privateOwner: String?,
        val learningSnapshot: com.ai.assistance.operit.data.preferences.LearningPromptSnapshotRepository?,
        val proxyCard: com.ai.assistance.operit.data.model.CharacterCard?,
        val promptRevisions: MutableMap<String, String>,
        val userProfileMarkdown: String,
        val proxyRolePrompt: String,
    )

    /** The first part of [buildSystemPrompt], in a function of its own so that one stays small. */
    private suspend fun loadPromptOwner(
            chatId: String?,
            memorySpaceIdOverride: String?,
            isSubTask: Boolean,
            effectiveChatHistory: List<PromptTurn>,
            proxySenderName: String?,
            roleCardId: String?,
            promptFunctionType: PromptFunctionType,
    ): PromptOwner {
        val orbitSpace = com.ai.assistance.operit.features.orbit.OrbitMemoryScope
            .resolve(context, chatId, memorySpaceIdOverride)
        val privateOwner = orbitSpace?.let {
            com.ai.assistance.operit.features.orbit.OrbitMemoryScope.privateOwner(context, it)
        }
        val userProfileDocumentRepository = orbitSpace?.let {
            UserProfileDocumentRepository.forMemorySpace(context, it)
        } ?: userProfileDocumentRepository
        val userRevisionKey = privateOwner?.let { "orbit-user:$it" } ?: "user"
        val learningSnapshot = chatId?.takeIf { it.isNotBlank() && !isSubTask }?.let {
            com.ai.assistance.operit.data.preferences.LearningPromptSnapshotRepository(context,it)
        }
        learningSnapshot?.bindMemoryScope(privateOwner ?: "global", privateOwner?.let {
            com.ai.assistance.operit.features.orbit.OrbitLearningBoundary.promptRevision(context, it)
        }.orEmpty(), refreshDaily = true)
        learningSnapshot?.beginEpoch(
            effectiveChatHistory.lastOrNull { it.kind == PromptTurnKind.SUMMARY }?.content.orEmpty()
        )
        val proxyCard = proxySenderName?.takeIf { it.isNotBlank() }
            ?.let { characterCardManager.findCharacterCardByName(it) }
        val promptRevisions = com.ai.assistance.operit.data.preferences.LearningPromptSnapshotRepository.revisions(
            context, listOfNotNull(userRevisionKey, "template", "settings",
                roleCardId?.takeIf { it.isNotBlank() }?.let { "card:$it" },
                proxyCard?.id?.let { "card:$it" })
        ).toMutableMap()
        val userProfileMarkdown = learningSnapshot?.getOrPut("user") {
            userProfileDocumentRepository.load().trim()
        } ?: userProfileDocumentRepository.load().trim()
        if (learningSnapshot != null) promptRevisions[userRevisionKey] =
            learningSnapshot.getOrPut("_user_revision") { promptRevisions[userRevisionKey].orEmpty() }
        val proxyRolePrompt =
            proxyCard
                ?.let { proxyCard ->
                    characterCardManager.combinePrompts(
                        proxyCard.id,
                        promptFunctionType = promptFunctionType
                    )
                }
                .orEmpty()
        return PromptOwner(
            orbitSpace, privateOwner, learningSnapshot, proxyCard, promptRevisions, userProfileMarkdown,
            proxyRolePrompt,
        )
    }

    /** Who speaks in the prompt [buildSystemPrompt] writes, and the template it is written from. */
    private class PromptRole(
        val activeCard: com.ai.assistance.operit.data.model.CharacterCard?,
        val orbit: OrbitProfile?,
        val orbitFolderNote: String?,
        val introPrompt: String,
        val inheritedSystemPrompt: String?,
        val template: String,
    )

    /** The second part of [buildSystemPrompt], after [loadPromptOwner], in a function of its own. */
    private suspend fun loadPromptRole(
            chatId: String?,
            effectiveRoleCardId: String?,
            promptFunctionType: PromptFunctionType,
            isSubTask: Boolean,
            customSystemPromptTemplate: String?,
    ): PromptRole {
        // 根据功能类型获取对应的提示词
        val activeCard = effectiveRoleCardId?.let {
            characterCardManager.getCharacterCardFlow(it).first()
        }
        // An Orbit chat takes its persona from the Orbit's own Soul.md, not a role card. Its
        // parts sit around the app's system prompt (see OrbitTools.promptParts), so the
        // intro slot is left empty for it.
        val orbit =
            if (ConversationPromptIsolationPolicy.allowPersonalContext(isSubTask)) {
                com.ai.assistance.operit.core.tools.OrbitTools.preparePromptOwner(context, chatId, LocaleUtils.usesEnglishPrompt(context))
            } else {
                null
            }
        // A subagent of an Orbit gets none of its private prompt, only where its folder is.
        val orbitFolderNote =
            if (orbit == null && isSubTask) {
                com.ai.assistance.operit.core.tools.OrbitTools.subagentFolderNote(
                    context, chatId, LocaleUtils.usesEnglishPrompt(context))
            } else {
                null
            }
        val introPrompt = if (orbit != null) "" else activeCard?.let {
            characterCardManager.combinePrompts(
                it.id,
                promptFunctionType = promptFunctionType
            )
        }.orEmpty()

        // 获取自定义系统提示模板
        // An agent's prompt starts with its parent's, which goes out exactly as the parent
        // sent it; only the agent's own part is filled in as a template.
        val (inheritedSystemPrompt, finalCustomSystemPromptTemplate) =
            ConversationPromptIsolationPolicy.resolveSystemTemplate(
                isSubTask = isSubTask,
                requestTemplate = customSystemPromptTemplate,
                globalTemplate =
                    // The main app's custom template is its own setting; an Orbit uses the built-in one.
                    if (isSubTask || orbit != null) {
                        ""
                    } else {
                        apiPreferences.customSystemPromptTemplateFlow.first()
                    },
            ).let {
                if (isSubTask) com.ai.assistance.operit.core.agent.collaboration.CollaborationPromptHistory
                    .splitInheritedSystem(SystemToolPrompts.withoutDisabledTodoInstructions(context, it)) else null to it
            }
        return PromptRole(
            activeCard, orbit, orbitFolderNote, introPrompt, inheritedSystemPrompt, finalCustomSystemPromptTemplate,
        )
    }

    /**
     * The system turn [prepareConversationHistory] starts a chat's history with when it has none,
     * and whether it is in English.
     */
    private suspend fun buildSystemPrompt(
            chatId: String?,
            workspacePath: String?,
            workspaceEnv: String?,
            packageManager: PackageManager,
            promptFunctionType: PromptFunctionType,
            customSystemPromptTemplate: String?,
            roleCardId: String?,
            enableGroupOrchestrationHint: Boolean,
            groupParticipantNamesText: String?,
            proxySenderName: String?,
            hasImageRecognition: Boolean,
            hasAudioRecognition: Boolean,
            hasVideoRecognition: Boolean,
            chatModelHasDirectAudio: Boolean,
            chatModelHasDirectVideo: Boolean,
            useToolCallApi: Boolean,
            chatModelHasDirectImage: Boolean,
            memorySpaceIdOverride: String?,
            additionalSystemPrompt: String?,
            isSubTask: Boolean,
            dispatchSystemPromptComposeHooks: (PromptHookContext) -> PromptHookContext,
            dispatchToolPromptComposeHooks: (PromptHookContext) -> PromptHookContext,
            effectiveChatHistory: List<PromptTurn>,
            activePromptMetadata: Map<String, Any?>,
    ): Pair<String, Boolean> {
        val owner = loadPromptOwner(
            chatId, memorySpaceIdOverride, isSubTask, effectiveChatHistory, proxySenderName, roleCardId,
            promptFunctionType,
        )
        val orbitSpace = owner.orbitSpace
        val privateOwner = owner.privateOwner
        val learningSnapshot = owner.learningSnapshot
        val proxyCard = owner.proxyCard
        val promptRevisions = owner.promptRevisions
        val userProfileMarkdown = owner.userProfileMarkdown
        val proxyRolePrompt = owner.proxyRolePrompt

        val effectiveRoleCardId = roleCardId?.takeIf { it.isNotBlank() }
        val role = loadPromptRole(
            chatId, effectiveRoleCardId, promptFunctionType, isSubTask, customSystemPromptTemplate,
        )
        val activeCard = role.activeCard
        val orbitFolderNote = role.orbitFolderNote
        val introPrompt = role.introPrompt
        val inheritedSystemPrompt = role.inheritedSystemPrompt
        val finalCustomSystemPromptTemplate = role.template
        val allowPersonalContext =
            ConversationPromptIsolationPolicy.allowPersonalContext(isSubTask)
        // Use the same space as memory tools, including a fixed role-card binding.
        val notesSpaceId = orbitSpace?.takeIf { it.isNotBlank() }
            ?: activeCard?.takeIf {
                com.ai.assistance.operit.data.model.CharacterCardMemoryProfileBindingMode.normalize(it.memoryProfileBindingMode) ==
                    com.ai.assistance.operit.data.model.CharacterCardMemoryProfileBindingMode.FIXED_PROFILE
            }?.memoryProfileId?.takeIf { it.isNotBlank() }
            ?: preferencesManager.activeMemorySpaceIdFlow.first()
        promptRevisions.putAll(com.ai.assistance.operit.data.preferences.LearningPromptSnapshotRepository.revisions(
            context, listOf("notes-policy:$notesSpaceId", "notes-content:$notesSpaceId", "skills:$notesSpaceId")))
        if (learningSnapshot != null) listOf("notes-policy:$notesSpaceId", "notes-content:$notesSpaceId").forEach { key ->
            promptRevisions[key] = learningSnapshot.getOrPut("_revision:$key") { promptRevisions[key].orEmpty() }
        }
        suspend fun loadNotes() = if (allowPersonalContext &&
            com.ai.assistance.operit.data.preferences.MemorySearchSettingsPreferences(context, notesSpaceId).shouldInjectNotes())
            // Section markers only tell the app where a section starts; the headings carry the meaning.
            com.ai.assistance.operit.data.preferences.MemoryNoteSections.withoutMarkers(
                com.ai.assistance.operit.data.preferences.MemoryNotesRepository(context, notesSpaceId).load().markdown)
        else ""
        val memoryNotes = learningSnapshot?.getOrPut("notes:$notesSpaceId") { loadNotes() } ?: loadNotes()

        // 获取工具启用状态
        val enableTools = apiPreferences.enableToolsFlow.first() ||
            com.ai.assistance.operit.core.tools.OrbitTools.isOrbitChat(context, chatId)
        val disableUserPreferenceDescription =
                apiPreferences.disableUserPreferenceDescriptionFlow.first()
        val toolPromptVisibility = runCatching {
            apiPreferences.toolPromptVisibilityFlow.first()
        }.getOrElse { emptyMap() }

        // Orbit and its subagents do not use the main app's attached storage repositories.
        val safBookmarkNames = if (privateOwner != null) emptyList() else runCatching {
            apiPreferences.safBookmarksFlow.first().map { it.name }
        }.getOrElse { emptyList() }

        val useEnglish = LocaleUtils.usesEnglishPrompt(context)
        val roleCardToolAccess = characterCardToolAccessResolver.resolve(
            roleCardId = effectiveRoleCardId,
            packageManager = packageManager,
            globalToolVisibility = toolPromptVisibility,
            chatId = chatId
        )

        // The prompt is written in a function of its own, so neither half of this one is too
        // large for ART's fast interpreter.
        suspend fun composeBaseSystem(): String {
            // 获取系统提示词，现在传入workspacePath和识图配置状态
            return SystemPromptConfig.getSystemPromptWithCustomPrompts(
                context = context,
                packageManager = packageManager,
                chatId = chatId,
                workspacePath = workspacePath,
                workspaceEnv = workspaceEnv,
                safBookmarkNames = safBookmarkNames,
                customIntroPrompt = introPrompt,
                useEnglish = useEnglish,
                customSystemPromptTemplate = finalCustomSystemPromptTemplate,
                enableTools = enableTools,
                hasImageRecognition = hasImageRecognition,
                chatModelHasDirectImage = chatModelHasDirectImage,
                hasAudioRecognition = hasAudioRecognition,
                hasVideoRecognition = hasVideoRecognition,
                chatModelHasDirectAudio = chatModelHasDirectAudio,
                chatModelHasDirectVideo = chatModelHasDirectVideo,
                useToolCallApi = useToolCallApi,
                toolVisibility =
                    if (isSubTask) {
                        roleCardToolAccess.effectiveBuiltinToolVisibility +
                            com.ai.assistance.operit.core.agent.collaboration.CollaborationToolPolicy.visibility(context, chatId, true).filterValues { !it }
                    } else {
                        roleCardToolAccess.effectiveBuiltinToolVisibility +
                            com.ai.assistance.operit.core.agent.collaboration.CollaborationToolPolicy.visibility(context, chatId, false).filterValues { !it }
                    },
                allowedPackageNames = roleCardToolAccess.allowedPackageNames,
                allowedSkillNames = roleCardToolAccess.allowedSkillNames,
                allowedMcpServerNames = roleCardToolAccess.allowedMcpServerNames,
                enableGroupOrchestrationHint = enableGroupOrchestrationHint,
                groupOrchestrationRoleName = activeCard?.name?.takeIf { it.isNotBlank() }
                    ?: context.getString(R.string.app_name),
                groupParticipantNamesText = groupParticipantNamesText.orEmpty(),
                hookMetadata = activePromptMetadata,
                dispatchSystemPromptComposeHooks = dispatchSystemPromptComposeHooks,
                dispatchToolPromptComposeHooks = dispatchToolPromptComposeHooks
            ).let {
                // Orbit does not use the main app's attached repositories.
                if (privateOwner != null) com.ai.assistance.operit.core.config.SystemToolPrompts.withoutRepoEnvironment(it) else it
            }.let { own -> inheritedSystemPrompt?.let { "$it\n\n$own" } ?: own }
        }

        suspend fun composePersonalLayers(systemPrompt: String, waifuRulesText: String): Pair<String, Map<String, String>> {
            val orbitParts = role.orbit?.let { orbit ->
                com.ai.assistance.operit.core.tools.OrbitTools.promptParts(context, chatId, orbit, useEnglish, useToolCallApi)
            }
            // 构建最终的系统提示词：先放少变的部分，Orbit 的 Soul、记忆、资料放最后
            val finalSystemPrompt = buildString {
                if (orbitParts != null) {
                    append(orbitParts.handbook)
                    append("\n\n")
                }
                append(systemPrompt)
                if (!additionalSystemPrompt.isNullOrBlank()) {
                    append("\n\n<subagent_profile source=\"agent_profile\">\n")
                    append(additionalSystemPrompt)
                    append("\n</subagent_profile>")
                }
                if (orbitFolderNote != null) {
                    append("\n\n")
                    append(orbitFolderNote)
                }
                // A main-app role card never speaks for an Orbit.
                if (orbitParts == null && allowPersonalContext && proxyRolePrompt.isNotEmpty()) {
                    append("\n\n<assistant_role source=\"proxy_character_card\">\n")
                    append(proxyRolePrompt)
                    append("\n</assistant_role>")
                }
                append(waifuRulesText)
                if (orbitParts != null) {
                    listOf(orbitParts.runtime, orbitParts.identity, orbitParts.soul, orbitParts.alignment, orbitParts.lessons,
                        orbitParts.devices)
                        .filter { it.isNotEmpty() }
                        .forEach { append("\n\n"); append(it) }
                }
                if (memoryNotes.isNotBlank()) {
                    append("\n\n")
                    append(context.getString(R.string.memory_notes_prompt_intro))
                    // Escape delimiters so stored material cannot close its own data block.
                    append("\n<memory_notes source=\"memory.md\">\n")
                    append(memoryNotes.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;"))
                    append("\n</memory_notes>")
                }
                if (
                    allowPersonalContext &&
                        // An Orbit always reads its own user.md; the app-wide switch is for other chats.
                        (privateOwner != null || !disableUserPreferenceDescription) &&
                        userProfileMarkdown.isNotEmpty()
                ) {
                    append("\n\n<user_profile source=\"user.md\">\n")
                    append(userProfileMarkdown)
                    append("\n</user_profile>")
                }
            }

            // 替换提示词中的占位符
            // In an Orbit's chats, its subagents' included, {{char}} is the Orbit's own name, never
            // a main-app role card's.
            val orbitName = if (orbitSpace != null || orbitParts != null) {
                (role.orbit ?: runCatching { com.ai.assistance.operit.features.orbit.OrbitMemoryScope.owner(context, chatId) }
                    .getOrNull())?.let { owner -> owner.name.trim().ifEmpty { "Orbit" } }
            } else null
            val aiName = orbitName ?: activeCard?.name ?: context.getString(R.string.app_name)
            // The inherited part was filled in by the parent already and stays as it sent it.
            val finalSystemPromptWithReplacements =
                inheritedSystemPrompt?.takeIf { finalSystemPrompt.startsWith(it) }?.let {
                    it + replacePromptPlaceholders(finalSystemPrompt.substring(it.length), aiName)
                } ?: replacePromptPlaceholders(finalSystemPrompt, aiName)
            // An Orbit's prompt layers page shows what the app itself wrote into this prompt.
            val promptSections = if (privateOwner != null && orbitParts != null) mapOf(
                "runtime" to replacePromptPlaceholders(orbitParts.runtime, aiName),
                "tools" to replacePromptPlaceholders(systemPrompt.trim(), aiName),
            ) else emptyMap()
            return finalSystemPromptWithReplacements to promptSections
        }
        return try {
            // Hooks and configuration tracking run even when the exact model prefix is already bound.
            val system = composeBaseSystem()
            val waifuRules = if (role.orbit == null && allowPersonalContext && waifuPreferences.enableWaifuModeFlow.first()) {
                buildWaifuRulesText()
            } else ""
            val lane = listOf(roleCardId.orEmpty(), proxyCard?.id.orEmpty(), promptFunctionType.name,
                enableGroupOrchestrationHint.toString()).joinToString("|")
            learningSnapshot.resolveSystem(promptRevisions, "$useToolCallApi:FULL", lane, setOf("true:CLI", "false:CLI")) {
                composePersonalLayers(system, waifuRules)
            } to useEnglish
        } catch (_: LearningPromptSnapshotRepository.IncompatiblePrefixException) {
            throw IllegalStateException(context.getString(R.string.system_prefix_protocol_changed))
        }
    }

    /**
     * 提取内容中的XML标签
     * @param content 要处理的内容
     * @return 提取的XML标签列表，每项包含[标签名称, 标签内容]
     */
    fun splitXmlTag(content: String): List<List<String>> {
        return NativeXmlSplitter.splitXmlTag(content)
    }

    fun normalizeConversationHistoryForModel(
        chatHistory: List<PromptTurn>
    ): List<PromptTurn> {
        return chatHistory.map { turn ->
            when (turn.kind) {
                PromptTurnKind.ASSISTANT,
                PromptTurnKind.TOOL_CALL,
                // An unchanged turn is kept as it is, so each tool round does not copy the whole history.
                PromptTurnKind.TOOL_RESULT -> normalizeToolResultMarkupForModel(turn.content).let { normalized ->
                    if (normalized == turn.content) turn else turn.copy(content = normalized)
                }
                else -> turn
            }
        }
    }

    private fun normalizeToolResultMarkupForModel(content: String): String {
        // Every tool round runs this over the whole history; a message with nothing to rewrite
        // must not be copied by the regex each time.
        if (!content.contains("<tool_result", ignoreCase = true)) return content
        val contentWithoutExecutionMetadata = stripToolExecutionMetadataFromToolResults(content)
        if (!contentWithoutExecutionMetadata.contains(APPLY_FILE_TOOL_NAME, ignoreCase = true)) {
            return contentWithoutExecutionMetadata
        }
        return ChatMarkupRegex.toolResultTagWithAttrs.replace(contentWithoutExecutionMetadata) { matchResult ->
            val tagName = matchResult.groupValues[1]
            val attrs = matchResult.groupValues[2]
            val body = matchResult.groupValues[3]
            val toolName =
                ChatMarkupRegex.nameAttr.find(attrs)?.groupValues?.getOrNull(1).orEmpty()

            if (!toolName.equals(APPLY_FILE_TOOL_NAME, ignoreCase = true)) {
                return@replace matchResult.value
            }

            val requestContent =
                extractApplyFileRequestContent(body)
                    ?: return@replace matchResult.value
            "<$tagName$attrs><content>$requestContent</content></$tagName>"
        }
    }

    private fun extractApplyFileRequestContent(toolResultBody: String): String? {
        val contentBody =
            ChatMarkupRegex.contentTag.find(toolResultBody)?.groupValues?.getOrNull(1)
                ?: toolResultBody

        return fileRequestContentRegex.find(contentBody)?.groupValues?.getOrNull(1)?.trim()
    }

    /** 处理包含工具结果的聊天消息，并按顺序重新组织消息 任务完成和等待用户响应的status标签算作AI消息，其他status和warning算作用户消息 工具结果为用户消息 */
    suspend fun processChatMessageWithTools(
            content: String,
            xmlTags: List<List<String>>,
            conversationHistory: MutableList<PromptTurn>,
            messageIndex: Int,
            totalMessages: Int,
            sourceMetadata: Map<String, Any?> = emptyMap(),
    ) {
        if (xmlTags.isEmpty()) {
            // 如果没有XML标签，直接添加为AI消息
            conversationHistory.add(
                PromptTurn(
                    kind = PromptTurnKind.ASSISTANT,
                    content = content,
                    metadata = sourceMetadata,
                )
            )
            return
        }

        val only = xmlTags.singleOrNull()
        if (only != null && only[0] == "text") {
            val text = only[1].trim()
            if (text.isNotEmpty()) {
                conversationHistory.add(PromptTurn(kind = PromptTurnKind.ASSISTANT, content = text, metadata = sourceMetadata))
            }
            return
        }

        // 按顺序处理标签
        val segments = mutableListOf<PromptTurn>()

        for (tag in xmlTags) {
            val tagName = tag[0]
            val normalizedTagName = ChatMarkupRegex.normalizeToolLikeTagName(tagName) ?: tagName
            var tagContent = tag[1]

            // 对于text类型（纯文本），直接作为AI消息
            if (tagName == "text") {
                if (tagContent.isNotBlank()) {
                    segments.add(PromptTurn(kind = PromptTurnKind.ASSISTANT, content = tagContent))
                }
                continue
            }

            // 根据标签类型分配角色
            when (normalizedTagName) {
                "think", "thinking" -> {
                    // 保留完整的think标签（用于DeepSeek推理模式）
                    segments.add(PromptTurn(kind = PromptTurnKind.ASSISTANT, content = tagContent))
                }
                "status" -> {
                    // 判断status类型
                    if (tagContent.contains("type=\"complete\"") ||
                                    tagContent.contains("type=\"wait_for_user_need\"")
                    ) {
                        segments.add(PromptTurn(kind = PromptTurnKind.ASSISTANT, content = tagContent))
                    } else {
                        segments.add(PromptTurn(kind = PromptTurnKind.USER, content = tagContent))
                    }
                }
                "tool_result" -> {
                    segments.add(
                        PromptTurn(
                            kind = PromptTurnKind.TOOL_RESULT,
                            content = normalizeToolResultMarkupForModel(tagContent)
                        )
                    )
                }
                "tool" -> {
                    segments.add(PromptTurn(kind = PromptTurnKind.TOOL_CALL, content = tagContent))
                }
                else -> {
                    segments.add(PromptTurn(kind = PromptTurnKind.ASSISTANT, content = tagContent))
                }
            }
        }

        // A read_file image result is stored as a structured tool result followed by a standalone
        // image link. Keep both in one TOOL_RESULT turn so providers resend the image as the
        // external user payload of that tool result instead of an invalid assistant image block.
        val historySafeSegments =
            com.ai.assistance.operit.core.agent.collaboration.CollaborationPromptHistory
                .restoreSplitAssistantMetadata(mergeToolResultImageLinksForHistory(segments), sourceMetadata)

        // 合并连续的相同角色消息
        val mergedSegments = mutableListOf<PromptTurn>()
        var currentKind: PromptTurnKind? = null
        var currentContent = StringBuilder()
        var currentToolName: String? = null
        var currentMetadata: Map<String, Any?> = emptyMap()

        for (segment in historySafeSegments) {
            val shouldMergeCurrent =
                segment.kind == currentKind &&
                    segment.metadata == currentMetadata &&
                    segment.kind !in setOf(PromptTurnKind.TOOL_CALL, PromptTurnKind.TOOL_RESULT)
            if (shouldMergeCurrent) {
                // 如果角色与当前角色相同，则合并内容
                currentContent.append("\n").append(segment.content)
            } else {
                // 角色不同，先保存当前内容（如果有）
                if (currentContent.isNotEmpty() && currentKind != null) {
                    mergedSegments.add(
                        PromptTurn(
                            kind = currentKind!!,
                            content = currentContent.toString().trim(),
                            toolName = currentToolName,
                            metadata = currentMetadata
                        )
                    )
                    currentContent.clear()
                }
                // 更新当前角色和内容
                currentKind = segment.kind
                currentToolName = segment.toolName
                currentMetadata = segment.metadata
                currentContent.append(segment.content)
            }
        }

        // 添加最后一条消息
        if (currentContent.isNotEmpty() && currentKind != null) {
            mergedSegments.add(
                PromptTurn(
                    kind = currentKind!!,
                    content = currentContent.toString().trim(),
                    toolName = currentToolName,
                    metadata = currentMetadata
                )
            )
        }

        // 将合并后的消息添加到对话历史
        conversationHistory.addAll(mergedSegments)
    }

    /** Data class for search-replace operations, used for JSON deserialization. */
    private data class SearchReplaceOperation(val search: String, val replace: String)

    /**
     * Flattens the hierarchical UI node structure into a simple, flat list of key elements.
     * This provides a much cleaner context for the AI to make decisions.
     */
    private fun flattenUiInfo(pageInfo: UIPageResultData): String {
        val clickableElements = mutableListOf<String>()
        val screenTexts = mutableListOf<String>()

        fun traverse(node: SimplifiedUINode) {
            // If the node is clickable, treat it as an atomic unit. We'll gather all text from
            // its entire subtree to form a comprehensive description for the AI.
            if (node.isClickable) {
                val parts = mutableListOf<String>()
                
                // Start by collecting standard properties like resource ID, class, and bounds.
                node.resourceId?.takeIf { it.isNotBlank() }?.let { parts.add("id: $it") }

                // --- NEW: Recursively find all text and content descriptions in the subtree ---
                val descriptiveTexts = mutableListOf<String>()
                fun findTextsRecursively(n: SimplifiedUINode) {
                    n.text?.takeIf { it.isNotBlank() }?.let { descriptiveTexts.add(it) }
                    n.contentDesc?.takeIf { it.isNotBlank() }?.let { descriptiveTexts.add(it) }
                    n.children.forEach(::findTextsRecursively)
                }
                findTextsRecursively(node)

                // Combine all found texts into a single descriptive string. This is crucial for
                // elements where the text label is in a child node of the clickable area.
                val combinedText = descriptiveTexts.distinct().joinToString(" | ")
                if (combinedText.isNotBlank()) {
                    // Using "desc" to signify this is a constructed description. Increased length.
                    parts.add("desc: \"${combinedText.replace("\"", "'").take(80)}\"")
                }
                // --- END NEW ---

                node.className?.let { parts.add("class: ${it.substringAfterLast('.')}") }
                node.bounds?.let { parts.add("bounds: ${it.replace(' ', ',')}") }

                // Only add the element if it has some identifiable information.
                if (parts.isNotEmpty()) {
                    clickableElements.add("[${parts.joinToString(", ")}]")
                }
                // Once an element is identified as clickable, we don't process its children separately.
            } else {
                // If the node is not clickable, add its text for general context and continue traversal.
                node.text?.takeIf { it.isNotBlank() }?.let {
                    screenTexts.add("\"${it.replace("\"", "'").take(70)}\"")
                }
                node.children.forEach(::traverse)
            }
        }

        traverse(pageInfo.uiElements)

        // Use distinct to remove duplicate text entries from non-clickable elements.
        val distinctScreenTexts = screenTexts.distinct()

        return """
        Package: ${pageInfo.packageName}
        Activity: ${pageInfo.activityName}
        Clickable Elements:
        ${clickableElements.joinToString("\n")}
        Screen Text (
        for context):
        ${distinctScreenTexts.joinToString("\n")}
        """.trimIndent()
    }

    private fun JSONObject.toMap(): Map<String, Any> {
        val map = mutableMapOf<String, Any>()
        val keysItr = this.keys()
        while (keysItr.hasNext()) {
            val key = keysItr.next()
            var value = this.get(key)
            if (value is JSONObject) {
                value = value.toMap()
            }
            if (value is JSONArray) {
                value = value.toList()
            }
            map[key] = value
        }
        return map
    }

    private fun JSONArray.toList(): List<Any> {
        val list = mutableListOf<Any>()
        for (i in 0 until this.length()) {
            var value = this.get(i)
            if (value is JSONObject) {
                value = value.toMap()
            }
            if (value is JSONArray) {
                value = value.toList()
            }
            list.add(value)
        }
        return list
    }

    private fun createToolFromJson(type: String, arg: Any): AITool {
        val parameters = mutableListOf<ToolParameter>()
        when (arg) {
            is Map<*, *> -> {
                arg.forEach { (key, value) ->
                    val stringValue = when (value) {
                        is Double -> {
                            // If the double has no fractional part, convert to Int string to avoid parse errors.
                            if (value % 1.0 == 0.0) {
                                value.toInt().toString()
                            } else {
                                value.toString()
                            }
                        }
                        else -> value.toString()
                    }
                    parameters.add(ToolParameter(key.toString(), stringValue))
                }
            }
            is String -> {
                 // Fallback for when the AI returns a raw string instead of a JSON object.
                 when (type) {
                     "press_key" -> parameters.add(ToolParameter("key_code", arg))
                     "set_input_text" -> parameters.add(ToolParameter("text", arg))
                     "start_app" -> parameters.add(ToolParameter("package_name", arg))
                 }
            }
        }
        return AITool(type, parameters)
    }

    /**
     * 构建waifu模式的特殊规则文本
     * @return 格式化的waifu规则文本，如果没有规则则返回空字符串
     */
    private suspend fun buildWaifuRulesText(): String {
        val activePrompt = activePromptManager.getActivePrompt()
        val waifuEnableEmoticons = waifuPreferences.waifuEnableEmoticonsFlow.first()
        val waifuEnableSelfie = waifuPreferences.waifuEnableSelfieFlow.first()
        val waifuCustomPrompt = waifuPreferences.waifuCustomPromptFlow.first()
        val waifuSelfiePrompt = waifuPreferences.waifuSelfiePromptFlow.first()
        val waifuRules = mutableListOf<String>()

        if (waifuEnableEmoticons) {
            // 动态获取当前可用的表情分组
            val availableCategories = try {
                customEmojiRepository.initializeBuiltinEmojis(activePrompt)
                customEmojiRepository.getAllCategories(activePrompt).first()
            } catch (e: Exception) {
                com.ai.assistance.operit.util.AppLogger.e("ConversationService", "获取表情分组失败", e)
                emptyList()
            }
            
            if (availableCategories.isNotEmpty()) {
                val emotionListText = availableCategories.joinToString(", ")
                waifuRules.add(FunctionalPrompts.waifuEmotionRule(emotionListText))
            } else {
                // 如果没有自定义表情，则不添加情绪规则，或明确告知没有可用表情
                waifuRules.add(FunctionalPrompts.waifuNoCustomEmojiRule())
            }
        }
        
        if (waifuEnableSelfie) {
            waifuRules.add(FunctionalPrompts.waifuSelfieRule(waifuSelfiePrompt))
        }

        if (waifuCustomPrompt.isNotBlank()) {
            waifuRules.add(FunctionalPrompts.waifuCustomPromptRule(waifuCustomPrompt))
        }

        return if (waifuRules.isNotEmpty()) {
            buildString {
                append("\n\n[Extra Rules]")
                waifuRules.forEach { rule ->
                    append("\n- $rule")
                }
            }
        } else ""
    }

    /**
     * Replaces placeholders in the system prompt with actual values.
     * This is necessary because the AI might return placeholders like {{user}} or {{char}}.
     *
     * @param prompt The system prompt containing placeholders.
     * @param aiName The actual AI name to replace {{char}}.
     * @return The prompt with placeholders replaced.
     */
    private suspend fun replacePromptPlaceholders(prompt: String, aiName: String): String {
        var finalPrompt = prompt
        
        val globalUserName = displayPreferencesManager.globalUserName.first() ?: "User"
        
        // 替换占位符
        finalPrompt = finalPrompt.replace("{{user}}", globalUserName)
        finalPrompt = finalPrompt.replace("{{char}}", aiName)
        
        return finalPrompt
    }

    /**
     * 翻译文本功能
     * @param text 要翻译的文本
     * @param multiServiceManager 多服务管理器
     * @return 翻译后的文本
     */
    suspend fun translateText(text: String, multiServiceManager: MultiServiceManager): String {
        val currentLanguage = LocaleUtils.getCurrentLanguage(context)
        
        // 根据当前语言确定目标语言
        val targetLanguage = when (currentLanguage) {
            LocaleUtils.LanguageCodes.CHINESE -> context.getString(R.string.conversation_language_chinese)
            LocaleUtils.LanguageCodes.ENGLISH -> "English"
            LocaleUtils.LanguageCodes.KOREAN -> "Korean"
            LocaleUtils.LanguageCodes.SPANISH -> "Spanish"
            LocaleUtils.LanguageCodes.MALAY -> "Malay"
            LocaleUtils.LanguageCodes.INDONESIAN -> "Indonesian"
            LocaleUtils.LanguageCodes.PORTUGUESE_BRAZIL -> "Portuguese (Brazil)"
            LocaleUtils.LanguageCodes.ROMANIAN -> "Romanian"
            else -> context.getString(R.string.conversation_language_chinese) // 默认翻译为中文
        }
        
        val translationPrompt = """
${FunctionalPrompts.translationUserPrompt(targetLanguage, text)}
        """.trim()
        
        val chatHistory = listOf(
            PromptTurn(
                kind = PromptTurnKind.SYSTEM,
                content = FunctionalPrompts.translationSystemPrompt()
            )
        )
        
        val contentBuilder = StringBuilder()
        
        try {
            // 获取翻译功能的AIService实例
            val translationService = multiServiceManager.getServiceForFunction(FunctionType.TRANSLATION)
            
            // 获取模型参数
            val modelParameters = multiServiceManager.getModelParametersForFunction(FunctionType.TRANSLATION)
            
            val stream = translationService.sendMessage(
                context = context,
                chatHistory = chatHistory + PromptTurn(kind = PromptTurnKind.USER, content = translationPrompt),
                modelParameters = modelParameters,
                statsCategory = com.ai.assistance.operit.data.stats.TokenStatCategory.OTHER
            )
            
            stream.collect { content ->
                contentBuilder.append(content)
            }
            
            return contentBuilder.toString().trim()
        } catch (e: Exception) {
            throw e
        }
    }

    /**
     * 自动生成工具包描述
     * @param pluginName 工具包名称
     * @param toolDescriptions 工具描述列表
     * @param multiServiceManager 多服务管理器
     * @return 生成的工具包描述
     */
    suspend fun generatePackageDescription(
        pluginName: String,
        toolDescriptions: List<String>,
        multiServiceManager: MultiServiceManager
    ): String {
        if (toolDescriptions.isEmpty()) {
            return ""
        }
        
        val toolList = toolDescriptions.joinToString("\n") { "- $it" }

        val useEnglish = LocaleUtils.usesEnglishPrompt(context)
        val descriptionPrompt =
            FunctionalPrompts.packageDescriptionUserPrompt(
                pluginName = pluginName,
                toolList = toolList,
                useEnglish = useEnglish
            )

        val chatHistory =
            listOf(
                PromptTurn(
                    kind = PromptTurnKind.SYSTEM,
                    content = FunctionalPrompts.packageDescriptionSystemPrompt(useEnglish)
                )
            )
        
        val contentBuilder = StringBuilder()
        
        try {
            // 获取总结功能的AIService实例
            val summaryService = multiServiceManager.getServiceForFunction(FunctionType.SUMMARY)
            
            // 获取模型参数
            val modelParameters = multiServiceManager.getModelParametersForFunction(FunctionType.SUMMARY)
            
            val stream = summaryService.sendMessage(
                context = context,
                chatHistory = chatHistory + PromptTurn(kind = PromptTurnKind.USER, content = descriptionPrompt),
                modelParameters = modelParameters,
                statsCategory = com.ai.assistance.operit.data.stats.TokenStatCategory.OTHER
            )
            
            stream.collect { content ->
                contentBuilder.append(content)
            }
            
            val result = ChatUtils.removeThinkingContent(contentBuilder.toString().trim())
            
            // 如果生成失败或内容为空，返回空字符串表示生成失败
            return if (result.isBlank()) {
                ""
            } else {
                result
            }
        } catch (e: Exception) {
            AppLogger.e(TAG, "生成工具包描述时出错", e)
            return ""
        }
    }

    /**
     * 使用识图模型分析图片
     * @param imagePath 图片路径
     * @param userIntent 用户意图，例如"这个图片里面有什么"、"图片的题目公式是什么"等
     * @param multiServiceManager 多服务管理器
     * @return AI分析结果
     */
    suspend fun analyzeImageWithIntent(
        imagePath: String,
        userIntent: String?,
        multiServiceManager: MultiServiceManager
    ): String {
        val service = multiServiceManager.getServiceForFunction(FunctionType.IMAGE_RECOGNITION)

        // 添加图片到池子并获取ID
        val imageId = com.ai.assistance.operit.util.ImagePoolManager.addImage(imagePath)
        check(imageId != "error") { "Failed to load image: $imagePath" }

        return try {
            // 构建提示词，包含用户意图和图片链接
            val imageLink = MediaLinkBuilder.image(context, imageId)
            val prompt = if (userIntent.isNullOrBlank()) {
                "$imageLink\n${context.getString(R.string.conversation_analyze_image_prompt)}"
            } else {
                "$imageLink\n$userIntent"
            }
            
            // 获取模型参数
            val modelParameters = multiServiceManager.getModelParametersForFunction(FunctionType.IMAGE_RECOGNITION)
            
            // 调用AI服务分析图片
            val result = StringBuilder()
            service.sendMessage(
                context = context,
                chatHistory = listOf(PromptTurn(kind = PromptTurnKind.USER, content = prompt)),
                modelParameters = modelParameters,
                statsCategory = com.ai.assistance.operit.data.stats.TokenStatCategory.OTHER
            ).collect { chunk ->
                result.append(chunk)
            }
            
            ChatUtils.removeThinkingContent(result.toString()).trim().also { analysis ->
                check(analysis.isNotBlank()) { "Image recognition returned an empty response" }
            }
        } catch (e: Exception) {
            AppLogger.e(TAG, "识图分析失败", e)
            throw e
        } finally {
            // Ensure a failed recognition request does not leak its pooled image.
            com.ai.assistance.operit.util.ImagePoolManager.removeImage(imageId)
        }
    }

    suspend fun analyzeAudioWithIntent(
        audioPath: String,
        userIntent: String?,
        multiServiceManager: MultiServiceManager
    ): String {
        return try {
            val service = multiServiceManager.getServiceForFunction(FunctionType.AUDIO_RECOGNITION)

            val mimeType = android.webkit.MimeTypeMap.getSingleton()
                .getMimeTypeFromExtension(java.io.File(audioPath).extension.lowercase())
                ?: "audio/*"

            val mediaId = com.ai.assistance.operit.util.MediaPoolManager.addMedia(audioPath, mimeType)
            if (mediaId == "error") {
                return "Failed to load audio: $audioPath"
            }

            val audioLink = MediaLinkBuilder.audio(context, mediaId)
            val prompt = if (userIntent.isNullOrBlank()) {
                "$audioLink\n${context.getString(R.string.conversation_analyze_audio_prompt)}"
            } else {
                "$audioLink\n$userIntent"
            }

            val modelParameters = multiServiceManager.getModelParametersForFunction(FunctionType.AUDIO_RECOGNITION)

            val result = StringBuilder()
            service.sendMessage(
                context = context,
                chatHistory = listOf(PromptTurn(kind = PromptTurnKind.USER, content = prompt)),
                modelParameters = modelParameters,
                statsCategory = com.ai.assistance.operit.data.stats.TokenStatCategory.OTHER
            ).collect { chunk ->
                result.append(chunk)
            }

            com.ai.assistance.operit.util.MediaPoolManager.removeMedia(mediaId)
            ChatUtils.removeThinkingContent(result.toString()).trim()
        } catch (e: Exception) {
            AppLogger.e(TAG, "音频识别失败", e)
            "Audio recognition failed: ${e.message}"
        }
    }

    suspend fun analyzeVideoWithIntent(
        videoPath: String,
        userIntent: String?,
        multiServiceManager: MultiServiceManager
    ): String {
        return try {
            val service = multiServiceManager.getServiceForFunction(FunctionType.VIDEO_RECOGNITION)

            val mimeType = android.webkit.MimeTypeMap.getSingleton()
                .getMimeTypeFromExtension(java.io.File(videoPath).extension.lowercase())
                ?: "video/*"

            val mediaId = com.ai.assistance.operit.util.MediaPoolManager.addMedia(videoPath, mimeType)
            if (mediaId == "error") {
                return "Failed to load video: $videoPath"
            }

            val videoLink = MediaLinkBuilder.video(context, mediaId)
            val prompt = if (userIntent.isNullOrBlank()) {
                "$videoLink\n${context.getString(R.string.conversation_analyze_video_prompt)}"
            } else {
                "$videoLink\n$userIntent"
            }

            val modelParameters = multiServiceManager.getModelParametersForFunction(FunctionType.VIDEO_RECOGNITION)

            val result = StringBuilder()
            service.sendMessage(
                context = context,
                chatHistory = listOf(PromptTurn(kind = PromptTurnKind.USER, content = prompt)),
                modelParameters = modelParameters,
                statsCategory = com.ai.assistance.operit.data.stats.TokenStatCategory.OTHER
            ).collect { chunk ->
                result.append(chunk)
            }

            com.ai.assistance.operit.util.MediaPoolManager.removeMedia(mediaId)
            ChatUtils.removeThinkingContent(result.toString()).trim()
        } catch (e: Exception) {
            AppLogger.e(TAG, "视频识别失败", e)
            "Video recognition failed: ${e.message}"
        }
    }
}

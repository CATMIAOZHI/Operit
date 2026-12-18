package com.ai.assistance.operit.services

import android.content.Context
import com.ai.assistance.operit.util.AppLogger
import androidx.compose.ui.text.input.TextFieldValue
import com.ai.assistance.operit.api.chat.EnhancedAIService
import com.ai.assistance.operit.data.model.AttachmentInfo
import com.ai.assistance.operit.data.model.ChatMessage
import com.ai.assistance.operit.data.model.ChatTurnOptions
import com.ai.assistance.operit.data.model.InputProcessingState
import com.ai.assistance.operit.data.model.PromptFunctionType
import com.ai.assistance.operit.services.core.ApiConfigDelegate
import com.ai.assistance.operit.services.core.AttachmentDelegate
import com.ai.assistance.operit.services.core.ChatSelectionMode
import com.ai.assistance.operit.services.core.ChatHistoryDelegate
import com.ai.assistance.operit.services.core.MessageCoordinationDelegate
import com.ai.assistance.operit.services.core.MessageProcessingDelegate
import com.ai.assistance.operit.services.core.ChatTurnTerminalSignal
import com.ai.assistance.operit.services.core.TokenStatisticsDelegate
import com.ai.assistance.operit.services.core.TranscriptViewport
import com.ai.assistance.operit.core.tools.AIToolHandler
import com.ai.assistance.operit.ui.features.chat.viewmodel.UiStateDelegate
import com.ai.assistance.operit.util.stream.SharedStream
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import java.util.concurrent.ConcurrentHashMap

/**
 * 聊天服务核心类
 * 
 * 整合所有聊天业务逻辑，可被 FloatingChatService 或 ChatViewModel 使用
 * 生命周期独立于 ViewModel，绑定到传入的 CoroutineScope
 */
class ChatServiceCore(
    private val context: Context,
    private val coroutineScope: CoroutineScope,
    private val selectionMode: ChatSelectionMode = ChatSelectionMode.FOLLOW_GLOBAL
) {
    companion object {
        private const val TAG = "ChatServiceCore"
    }

    // EnhancedAIService 实例（全局单例）
    private var enhancedAiService: EnhancedAIService? = null

    // 委托实例
    private lateinit var messageProcessingDelegate: MessageProcessingDelegate
    private lateinit var chatHistoryDelegate: ChatHistoryDelegate
    private lateinit var apiConfigDelegate: ApiConfigDelegate
    private lateinit var tokenStatisticsDelegate: TokenStatisticsDelegate
    private lateinit var attachmentDelegate: AttachmentDelegate
    private lateinit var uiStateDelegate: UiStateDelegate
    private lateinit var messageCoordinationDelegate: MessageCoordinationDelegate

    // 初始化状态
    private var initialized = false

    // 回调：当 EnhancedAIService 初始化或更新时（只给当前挂着的界面，见 attachUi）
    @Volatile private var onEnhancedAiServiceReady: ((EnhancedAIService) -> Unit)? = null
    
    // 额外的 onTurnComplete 回调（用于悬浮窗通知应用等场景）
    private var additionalOnTurnComplete: ((String?, Int, Int, Int) -> Unit)? = null
    private val pendingChatTurns =
        ConcurrentHashMap<String, CompletableDeferred<ChatTurnTerminalSignal>>()
    private val cancellationRequestedChatTurns = ConcurrentHashMap.newKeySet<String>()

    private fun Long.toTokenCountCallbackInt(): Int = coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()
    private var uiBridge: ChatServiceUiBridge = EmptyChatServiceUiBridge

    init {
        AppLogger.d(TAG, "ChatServiceCore 初始化")
        initializeDelegates()
    }
    
    private fun initializeDelegates() {
        // 初始化 UI 状态委托
        uiStateDelegate = UiStateDelegate()
        
        // 初始化 API 配置委托
        apiConfigDelegate = ApiConfigDelegate(
            context = context,
            coroutineScope = coroutineScope,
            onConfigChanged = { service ->
                enhancedAiService = service
                // 当服务初始化后，设置 token 统计收集器
                tokenStatisticsDelegate.setupCollectors()
                // 通知外部监听者
                onEnhancedAiServiceReady?.invoke(service)
                AppLogger.d(TAG, "EnhancedAIService 已更新")
            }
        )

        // 初始化 Token 统计委托
        tokenStatisticsDelegate = TokenStatisticsDelegate(
            coroutineScope = coroutineScope,
            getEnhancedAiService = { enhancedAiService }
        )

        // 初始化附件委托
        attachmentDelegate = AttachmentDelegate(
            context = context,
            toolHandler = AIToolHandler.getInstance(context),
            chatIdProvider = { currentChatId.value }
        )

        // 初始化聊天历史委托
        chatHistoryDelegate = ChatHistoryDelegate(
            context = context,
            coroutineScope = coroutineScope,
            selectionMode = selectionMode,
            onTokenStatisticsLoaded = { chatId, inputTokens, outputTokens, windowSize ->
                tokenStatisticsDelegate.setActiveChatId(chatId)
                tokenStatisticsDelegate.setTokenCounts(chatId, inputTokens, outputTokens, windowSize)
            },
            getEnhancedAiService = { enhancedAiService },
            ensureAiServiceAvailable = {
                // 确保 AI 服务可用
                if (enhancedAiService == null) {
                    enhancedAiService = EnhancedAIService.getInstance(context)
                }
            },
            getChatStatistics = {
                val (inputTokens, outputTokens) = tokenStatisticsDelegate.getCumulativeTokenCounts()
                val windowSize = tokenStatisticsDelegate.getLastCurrentWindowSize()
                Triple(inputTokens, outputTokens, windowSize)
            },
            onScrollToBottom = {
                messageProcessingDelegate.scrollToBottom()
            },
            bindComposerChat = { chatId, adoptEmpty ->
                if (::messageProcessingDelegate.isInitialized) messageProcessingDelegate.setActiveDraftChat(chatId, adoptEmpty)
                attachmentDelegate.setActiveChat(chatId)
            },
            onStableHistoryLoaded = { chatId ->
                if (::messageCoordinationDelegate.isInitialized &&
                    !messageProcessingDelegate.isChatLoading(chatId) &&
                    com.ai.assistance.operit.core.agent.collaboration.CollaborationCoordinator
                        .getInstance(context).isAgent(chatId)
                ) {
                    messageCoordinationDelegate.refreshStableContextWindow(chatId = chatId)
                }
            }
        )

        coroutineScope.launch {
            chatHistoryDelegate.currentChatId.collect { chatId ->
                if (chatHistoryDelegate.currentChatId.value != chatId) return@collect
                apiConfigDelegate.setContextChatId(chatId)
                tokenStatisticsDelegate.setActiveChatId(chatId)
                if (chatId != null) {
                    tokenStatisticsDelegate.bindChatService(
                        chatId,
                        EnhancedAIService.getChatInstance(context, chatId)
                    )
                }
            }
        }

        // 初始化消息处理委托
        messageProcessingDelegate = MessageProcessingDelegate(
            context = context,
            coroutineScope = coroutineScope,
            getEnhancedAiService = { enhancedAiService },
            getLatestChatMessage = { chatId -> chatHistoryDelegate.getChatHistoryTail(chatId, 1).lastOrNull() },
            getRuntimeChatHistory = { chatId, after -> chatHistoryDelegate.getRuntimeChatHistory(chatId, after) },
            findLatestUserMessageSentAt = { chatId, sentAt ->
                chatHistoryDelegate.findLatestUserMessageSentAt(chatId, sentAt)
            },
            hasUserMessage = { chatId, before -> chatHistoryDelegate.hasUserMessage(chatId, before) },
            addMessageToChat = { chatId, message ->
                chatHistoryDelegate.addMessageToChat(message, chatId)
            },
            replaceEditedUserMessage = { chatId, edit, replacement ->
                chatHistoryDelegate.replaceEditedUserMessage(chatId, edit, replacement)
            },
            removeResentOriginal = { chatId, timestamp ->
                chatHistoryDelegate.removeResentLeftovers(chatId, listOf(timestamp))
            },
            saveCurrentChat = {
                val (inputTokens, outputTokens) = tokenStatisticsDelegate.getCumulativeTokenCounts()
                val windowSize = tokenStatisticsDelegate.getLastCurrentWindowSize()
                chatHistoryDelegate.saveCurrentChat(inputTokens, outputTokens, windowSize)
            },
            showErrorMessage = { error ->
                AppLogger.e(TAG, "错误: $error")
                // 错误消息可以通过回调传递给 UI
            },
            updateChatTitle = { chatId, title ->
                chatHistoryDelegate.updateChatTitle(chatId, title)
            },
            getChatTitle = { chatId ->
                chatHistoryDelegate.chatHistories.value.firstOrNull { it.id == chatId }?.title
            },
            onTurnComplete = { chatId, service, nextWindowSize, turnOptions ->
                tokenStatisticsDelegate.updateCumulativeStatistics(chatId, service)
                val (inputTokens, outputTokens) = tokenStatisticsDelegate.getCumulativeTokenCounts(chatId)
                val windowSize = nextWindowSize?.toLong() ?: tokenStatisticsDelegate.getLastCurrentWindowSize(chatId)
                tokenStatisticsDelegate.setTokenCounts(chatId, inputTokens, outputTokens, windowSize)
                if (turnOptions.persistTurn) {
                    chatHistoryDelegate.saveCurrentChat(
                        inputTokens,
                        outputTokens,
                        windowSize,
                        chatIdOverride = chatId
                    )
                }
                if (turnOptions.persistTurn && !turnOptions.isSubTask && !turnOptions.isCollaborationAgent) {
                    messageCoordinationDelegate.onTurnCompleted(chatId, windowSize)
                }
                additionalOnTurnComplete?.invoke(
                    chatId,
                    inputTokens.toTokenCountCallbackInt(),
                    outputTokens.toTokenCountCallbackInt(),
                    windowSize.toTokenCountCallbackInt()
                )
            },
            onTurnTerminated = { signal ->
                // Pending goes first: a racing cancel then sees no pending turn and adds no mark.
                val pending = pendingChatTurns.remove(signal.turnId)
                cancellationRequestedChatTurns.remove(signal.turnId)
                pending?.complete(signal)
            },
            isTurnCancellationRequested = { turnId ->
                turnId in cancellationRequestedChatTurns
            },
            getIsAutoReadEnabled = {
                apiConfigDelegate.enableAutoRead.value
            },
            speakMessageHandler = { text, _, _ ->
                AppLogger.d(TAG, "朗读消息: $text")
            },
            onTokenLimitExceeded = { chatId, roleCardId, isGroupOrchestrationTurn, groupParticipantNamesText ->
                messageCoordinationDelegate.handleTokenLimitExceeded(
                    chatId = chatId,
                    roleCardId = roleCardId,
                    isGroupOrchestrationTurn = isGroupOrchestrationTurn,
                    groupParticipantNamesText = groupParticipantNamesText
                )
            },
            turnCompactorFor = { chatId, turnStartTimestamp ->
                messageCoordinationDelegate.turnCompactor(chatId, turnStartTimestamp)
            }
        )
        messageProcessingDelegate.setActiveDraftChat(chatHistoryDelegate.currentChatId.value)

        // 初始化消息协调委托
        messageCoordinationDelegate = MessageCoordinationDelegate(
            context = context,
            coroutineScope = coroutineScope,
            chatHistoryDelegate = chatHistoryDelegate,
            messageProcessingDelegate = messageProcessingDelegate,
            tokenStatsDelegate = tokenStatisticsDelegate,
            apiConfigDelegate = apiConfigDelegate,
            attachmentDelegate = attachmentDelegate,
            uiStateDelegate = uiStateDelegate,
            getEnhancedAiService = { enhancedAiService },
            uiBridge = uiBridge
        )

        chatHistoryDelegate.setBeforeDestructiveHistoryMutation { chatId ->
            messageCoordinationDelegate.cancelSummaryForDestructiveMutation(chatId)
            messageProcessingDelegate.cancelMessageForDestructiveMutation(chatId)
        }
        chatHistoryDelegate.setAfterDestructiveHistoryMutation { chatId ->
            messageCoordinationDelegate.refreshStableContextWindow(chatId = chatId)
        }

        initialized = true
        AppLogger.d(TAG, "所有委托已初始化")
    }

    // ========== 消息处理相关 ==========

    /** 发送用户消息（使用 MessageCoordinationDelegate，包含总结逻辑） */
    fun sendUserMessage(
        promptFunctionType: PromptFunctionType = PromptFunctionType.CHAT,
        roleCardIdOverride: String? = null,
        chatIdOverride: String? = null,
        messageTextOverride: String? = null,
        proxySenderNameOverride: String? = null,
        chatModelConfigIdOverride: String? = null,
        chatModelIndexOverride: Int? = null,
        turnOptions: ChatTurnOptions = ChatTurnOptions()
    ) {
        messageCoordinationDelegate.sendUserMessage(
            promptFunctionType = promptFunctionType,
            roleCardIdOverride = roleCardIdOverride,
            chatIdOverride = chatIdOverride,
            messageTextOverride = messageTextOverride,
            proxySenderNameOverride = proxySenderNameOverride,
            chatModelConfigIdOverride = chatModelConfigIdOverride,
            chatModelIndexOverride = chatModelIndexOverride,
            turnOptions = turnOptions
        )
    }

    /** 取消当前消息 */
    fun cancelCurrentMessage() {
        val chatId = chatHistoryDelegate.currentChatId.value
        // 先取消这个聊天的总结（如果正在进行）；别的聊天的总结不受影响
        if (chatId != null) messageCoordinationDelegate.cancelSummaryForChat(chatId)
        else messageCoordinationDelegate.cancelSummary()
        // 然后取消“当前聊天”的消息处理
        if (chatId != null) {
            messageProcessingDelegate.cancelMessage(chatId)
        }
    }

    fun cancelMessage(chatId: String) {
        messageCoordinationDelegate.cancelSummaryForChat(chatId)
        messageProcessingDelegate.cancelMessage(chatId)
    }

    suspend fun cancelMessageAndAwait(chatId: String) {
        messageCoordinationDelegate.cancelSummaryForChat(chatId)
        messageProcessingDelegate.cancelMessageAndAwait(chatId)
    }

    /** 更新用户消息 */
    fun updateUserMessage(message: String) {
        messageProcessingDelegate.updateUserMessage(message)
    }

    /** Fills the input box of [chatId] with [text], cursor at the end, without sending. */
    fun setDraftForChat(chatId: String, text: String) {
        messageProcessingDelegate.setDraftForChat(
            chatId, androidx.compose.ui.text.input.TextFieldValue(text, androidx.compose.ui.text.TextRange(text.length)))
    }

    fun draftForChat(chatId: String): String = messageProcessingDelegate.draftForChat(chatId)

    fun getResponseStream(chatId: String): SharedStream<String>? {
        return messageProcessingDelegate.getResponseStream(chatId)
    }

    suspend fun chatExists(chatId: String): Boolean =
        chatHistoryDelegate.chatExists(chatId)

    suspend fun getChatMetadata(
        chatId: String
    ): com.ai.assistance.operit.data.model.ChatHistory? =
        chatHistoryDelegate.getChatMetadata(chatId)

    fun registerChatTurn(turnId: String): CompletableDeferred<ChatTurnTerminalSignal> {
        val deferred = CompletableDeferred<ChatTurnTerminalSignal>()
        check(pendingChatTurns.putIfAbsent(turnId, deferred) == null) {
            "Turn is already registered: $turnId"
        }
        return deferred
    }

    fun failRegisteredChatTurn(turnId: String, chatId: String, error: String) {
        val pending = pendingChatTurns.remove(turnId)
        cancellationRequestedChatTurns.remove(turnId)
        pending?.complete(
            ChatTurnTerminalSignal.Failed(
                turnId = turnId,
                chatId = chatId,
                error = error,
            )
        )
    }

    fun cancelRegisteredChatTurn(turnId: String, chatId: String) {
        cancellationRequestedChatTurns.add(turnId)
        messageCoordinationDelegate.cancelSummaryForChat(chatId)
        messageProcessingDelegate.cancelMessage(chatId)
    }

    /** Stops turn [turnId] only while it is still the one running; a finished turn's chat is left alone. */
    fun cancelRegisteredChatTurnIfRunning(turnId: String, chatId: String): Boolean {
        if (!pendingChatTurns.containsKey(turnId)) return false
        cancellationRequestedChatTurns.add(turnId)
        // Ended in between: its end already cleared the mark, so this one would stay forever.
        if (!pendingChatTurns.containsKey(turnId)) {
            cancellationRequestedChatTurns.remove(turnId)
            return false
        }
        // Only that turn's own run is stopped: a newer turn in the same chat is left alone.
        messageProcessingDelegate.cancelTurn(chatId, turnId)
        return true
    }

    suspend fun cancelRegisteredChatTurnAndAwait(turnId: String, chatId: String) {
        val terminalSignal = pendingChatTurns[turnId]
        cancellationRequestedChatTurns.add(turnId)
        messageCoordinationDelegate.cancelSummaryForChat(chatId)
        messageProcessingDelegate.cancelMessageAndAwait(chatId)
        terminalSignal?.await()
    }

    // ========== 聊天历史相关 ==========

    /** 创建新的聊天 */
    fun createNewChat(
        characterCardName: String? = null,
        folderId: String? = null,
        inheritGroupFromCurrent: Boolean = true,
        setAsCurrentChat: Boolean = true,
        characterCardId: String? = null,
        withOpeningMessage: Boolean = true,
        onCreated: ((String) -> Unit)? = null,
        chatId: String? = null,
    ) {
        chatHistoryDelegate.createNewChat(
            characterCardName = characterCardName,
            folderId = folderId,
            inheritGroupFromCurrent = inheritGroupFromCurrent,
            setAsCurrentChat = setAsCurrentChat,
            characterCardId = characterCardId,
            withOpeningMessage = withOpeningMessage,
            onCreated = onCreated,
            chatId = chatId,
        )
    }

    /** 切换聊天 */
    fun switchChat(
        chatId: String,
        scrollToBottom: Boolean = true,
        pendingMark: com.ai.assistance.operit.data.preferences.ChatModelSelections.PendingMark? = null,
    ) {
        chatHistoryDelegate.switchChat(chatId, scrollToBottom = scrollToBottom, pendingMark = pendingMark)
    }

    /**
     * 切换聊天（仅切换本地状态，不写回全局 currentChatId）。
     * 悬浮窗可用此方法在窗口内切换会话，但不影响主界面。
     */
    fun switchChatLocal(chatId: String) {
        chatHistoryDelegate.switchChat(chatId, syncToGlobal = false)
    }

    /**
     * 将当前本地 chatId 写回全局 currentChatId，用于“返回主应用”时同步。
     */
    fun syncCurrentChatIdToGlobal() {
        val chatId = chatHistoryDelegate.currentChatId.value ?: return
        chatHistoryDelegate.switchChat(chatId, syncToGlobal = true)
    }

    /** 删除聊天历史 */
    suspend fun prepareChatDeletion(chatId: String) {
        messageCoordinationDelegate.cancelSummaryForDestructiveMutation(chatId)
        messageProcessingDelegate.cancelMessageForDestructiveMutation(chatId)
    }

    fun deleteChatHistory(chatId: String) {
        chatHistoryDelegate.deleteChatHistory(chatId)
    }

    /** 删除消息 */
    fun deleteMessage(index: Int) {
        chatHistoryDelegate.deleteMessage(index)
    }

    /** 清空当前聊天 */
    fun clearCurrentChat() {
        chatHistoryDelegate.clearCurrentChat()
    }

    /** 更新聊天标题 */
    fun updateChatTitle(chatId: String, title: String) {
        chatHistoryDelegate.updateChatTitle(chatId, title)
    }

    // ========== Token 统计相关 ==========

    /** 重置 token 统计 */
    fun resetTokenStatistics() {
        tokenStatisticsDelegate.resetTokenStatistics()
    }

    /** 更新累计统计 */
    fun updateCumulativeStatistics() {
        tokenStatisticsDelegate.updateCumulativeStatistics()
    }

    // ========== 附件管理相关 ==========

    /** 获取 AttachmentDelegate 实例 */
    fun getAttachmentDelegate(): AttachmentDelegate = attachmentDelegate

    /** 添加附件 */
    suspend fun handleAttachment(filePath: String) {
        attachmentDelegate.handleAttachment(filePath)
    }

    /** 移除附件 */
    fun removeAttachment(filePath: String) {
        attachmentDelegate.removeAttachment(filePath)
    }

    /** 清空所有附件 */
    fun clearAttachments() {
        attachmentDelegate.clearAttachments()
    }

    // ========== StateFlow 暴露 ==========

    // 消息处理相关
    val userMessage: StateFlow<TextFieldValue>
        get() = messageProcessingDelegate.userMessage

    val isLoading: StateFlow<Boolean>
        get() = messageProcessingDelegate.isLoading

    val activeStreamingChatIds: StateFlow<Set<String>>
        get() = messageProcessingDelegate.activeStreamingChatIds

    val inputProcessingStateByChatId: StateFlow<Map<String, InputProcessingState>>
        get() = messageProcessingDelegate.inputProcessingStateByChatId

    val currentTurnToolInvocationCountByChatId: StateFlow<Map<String, Int>>
        get() = messageProcessingDelegate.currentTurnToolInvocationCountByChatId

    val lastToolNameByChatId: StateFlow<Map<String, String>>
        get() = messageProcessingDelegate.lastToolNameByChatId

    val lastTurnToolInvocationCountByChatId: StateFlow<Map<String, Int>>
        get() = messageProcessingDelegate.lastTurnToolInvocationCountByChatId

    val scrollToBottomEvent: SharedFlow<Unit>
        get() = messageProcessingDelegate.scrollToBottomEvent

    val nonFatalErrorEvent: SharedFlow<String>
        get() = messageProcessingDelegate.nonFatalErrorEvent

    val isSummarizing: StateFlow<Boolean>
        get() = messageCoordinationDelegate.isSummarizing

    /** A summary started by a send, which holds that message until it is done. */
    val isSendTriggeredSummarizing: StateFlow<Boolean>
        get() = messageCoordinationDelegate.isSendTriggeredSummarizing

    /** A summary that holds up sends is being written for [chatId]; other chats go on meanwhile. */
    fun isSummarizingChat(chatId: String): Boolean =
        (messageCoordinationDelegate.isSummarizing.value &&
            messageCoordinationDelegate.summarizingChatId.value == chatId) ||
            (messageCoordinationDelegate.isSendTriggeredSummarizing.value &&
                messageCoordinationDelegate.sendTriggeredSummarizingChatId.value == chatId)

    /** [isSummarizingChat] as it changes. */
    fun summarizingChatFlow(chatId: String): kotlinx.coroutines.flow.Flow<Boolean> =
        kotlinx.coroutines.flow.combine(
            messageCoordinationDelegate.isSummarizing,
            messageCoordinationDelegate.summarizingChatId,
            messageCoordinationDelegate.isSendTriggeredSummarizing,
            messageCoordinationDelegate.sendTriggeredSummarizingChatId,
        ) { summarizing, summarizingId, sendSummarizing, sendSummarizingId ->
            (summarizing && summarizingId == chatId) || (sendSummarizing && sendSummarizingId == chatId)
        }

    /** [chatId] cannot take a new message yet: it is replying, preparing its model, or summarizing. */
    fun isChatBusy(chatId: String): Boolean =
        messageProcessingDelegate.isChatLoading(chatId) ||
            messageCoordinationDelegate.isPreparingModel(chatId) ||
            isSummarizingChat(chatId)

    /** A summary of [chatId] waits behind another chat's, or its reply waits to go on after one. */
    fun hasQueuedSummaryWork(chatId: String): Boolean = messageCoordinationDelegate.hasQueuedSummaryWork(chatId)

    /** A send to [chatId] is still choosing and loading its model; its user row is not in yet. */
    fun isPreparingModel(chatId: String): Boolean = messageCoordinationDelegate.isPreparingModel(chatId)

    /**
     * Sends a message to an existing chat and says whether it was taken. A refused send (the chat
     * is busy or summarizing) returns false and touches nothing else.
     */
    fun trySendUserMessageToExistingChat(
        chatId: String,
        messageText: String,
        turnOptions: ChatTurnOptions,
        attachments: List<AttachmentInfo> = emptyList(),
        replyToMessage: ChatMessage? = null,
        admissionAllowed: (() -> Boolean)? = null,
        onComposerResult: ((Boolean) -> Unit)? = null,
    ): Boolean =
        messageCoordinationDelegate.trySendUserMessageToExistingChat(
            promptFunctionType = PromptFunctionType.CHAT,
            chatId = chatId,
            messageText = messageText,
            attachments = attachments,
            turnOptions = turnOptions,
            replyToMessage = replyToMessage,
            admissionAllowed = admissionAllowed,
            onComposerResult = onComposerResult,
        )

    // 聊天历史相关
    val chatHistory: StateFlow<List<ChatMessage>>
        get() = chatHistoryDelegate.chatHistory

    val currentChatId: StateFlow<String?>
        get() = chatHistoryDelegate.currentChatId

    /** The chat whose message window has been loaded into [chatHistory] (empty chats included). */
    val displayedChatId: StateFlow<String?>
        get() = chatHistoryDelegate.displayedChatId

    val currentChatProcessMetadata get() = chatHistoryDelegate.processMetadata
    val currentChatHistoryReload get() = chatHistoryDelegate.historyReload
    suspend fun loadTranscriptProcess(key: Long, earlier: Boolean = false, viewport: (String) -> LongRange? = TranscriptViewport::get) =
        chatHistoryDelegate.loadTranscriptProcess(key, earlier, viewport = viewport)

    val currentChatHasOlderDisplayHistory: StateFlow<Boolean>
        get() = chatHistoryDelegate.hasOlderDisplayHistory

    val currentChatHasNewerDisplayHistory: StateFlow<Boolean>
        get() = chatHistoryDelegate.hasNewerDisplayHistory

    val currentChatIsLoadingDisplayWindow: StateFlow<Boolean>
        get() = chatHistoryDelegate.isLoadingDisplayWindow

    val chatHistories: StateFlow<List<com.ai.assistance.operit.data.model.ChatHistory>>
        get() = chatHistoryDelegate.chatHistories

    val showChatHistorySelector: StateFlow<Boolean>
        get() = chatHistoryDelegate.showChatHistorySelector

    // API 配置相关
    val enableThinkingMode: StateFlow<Boolean>
        get() = apiConfigDelegate.enableThinkingMode

    val enableMemoryAutoUpdate: StateFlow<Boolean>
        get() = apiConfigDelegate.enableMemoryAutoUpdate

    val enableAutoRead: StateFlow<Boolean>
        get() = apiConfigDelegate.enableAutoRead

    val contextLength: StateFlow<Float>
        get() = apiConfigDelegate.effectiveContextLength

    val summaryTokenThreshold: StateFlow<Float>
        get() = apiConfigDelegate.effectiveSummaryTokenThreshold

    val enableSummary: StateFlow<Boolean>
        get() = apiConfigDelegate.effectiveEnableSummary

    val enableTools: StateFlow<Boolean>
        get() = apiConfigDelegate.enableTools

    // Token 统计相关
    val cumulativeInputTokensFlow: StateFlow<Long>
        get() = tokenStatisticsDelegate.cumulativeInputTokensFlow

    val cumulativeOutputTokensFlow: StateFlow<Long>
        get() = tokenStatisticsDelegate.cumulativeOutputTokensFlow

    val currentWindowSizeFlow: StateFlow<Long>
        get() = tokenStatisticsDelegate.currentWindowSizeFlow

    val perRequestTokenCountFlow: StateFlow<Pair<Int, Int>?>
        get() = tokenStatisticsDelegate.perRequestTokenCountFlow

    // 附件相关
    val attachments: StateFlow<List<AttachmentInfo>>
        get() = attachmentDelegate.attachments

    val attachmentToastEvent: SharedFlow<String>
        get() = attachmentDelegate.toastEvent

    // ========== 其他方法 ==========

    /** 获取 UiStateDelegate 实例 */
    fun getUiStateDelegate(): UiStateDelegate = uiStateDelegate

    fun getApiConfigDelegate(): ApiConfigDelegate = apiConfigDelegate

    fun getTokenStatisticsDelegate(): TokenStatisticsDelegate = tokenStatisticsDelegate

    fun getChatHistoryDelegate(): ChatHistoryDelegate = chatHistoryDelegate

    fun getMessageProcessingDelegate(): MessageProcessingDelegate = messageProcessingDelegate

    fun getMessageCoordinationDelegate(): MessageCoordinationDelegate = messageCoordinationDelegate

    /** 获取 EnhancedAIService 实例 */
    fun getEnhancedAiService(): EnhancedAIService? = enhancedAiService

    /** 检查是否已初始化 */
    fun isInitialized(): Boolean = initialized
    
    /** 设置额外的 onTurnComplete 回调（用于悬浮窗通知应用等场景） */
    fun setAdditionalOnTurnComplete(callback: ((chatId: String?, inputTokens: Int, outputTokens: Int, windowSize: Int) -> Unit)?) {
        additionalOnTurnComplete = callback
    }

    private class AttachedUi(
        val bridge: ChatServiceUiBridge,
        val speak: (String, Boolean, String?) -> Unit,
        val onServiceReady: (EnhancedAIService) -> Unit,
    )
    private val attachedUis = ArrayList<AttachedUi>()

    /**
     * Ties this core's screen hooks (the quote, the attachment panel, speaking, the AI service once
     * ready) to one screen's view model. More than one can hold this core at once (Orbit's chat and
     * an audit record opened over it): the newest one is used, and when it goes, the one under it is
     * used again (told the current service), never none and never a cleared one.
     */
    fun attachUi(
        bridge: ChatServiceUiBridge,
        speak: (String, Boolean, String?) -> Unit,
        onServiceReady: (EnhancedAIService) -> Unit,
    ) {
        synchronized(attachedUis) {
            attachedUis.removeAll { it.bridge === bridge }
            attachedUis += AttachedUi(bridge, speak, onServiceReady)
            applyAttachedUi()
        }
        enhancedAiService?.let(onServiceReady)
    }

    /** The screen holding [bridge] is gone; the one attached before it (if any) takes over again. */
    fun detachUi(bridge: ChatServiceUiBridge) {
        val restored = synchronized(attachedUis) {
            val wasTop = attachedUis.lastOrNull()?.bridge === bridge
            if (!attachedUis.removeAll { it.bridge === bridge }) return
            applyAttachedUi()
            attachedUis.lastOrNull()?.takeIf { wasTop }
        }
        // The screen under it may have missed a service change while covered.
        restored?.let { top -> enhancedAiService?.let(top.onServiceReady) }
    }

    private fun applyAttachedUi() {
        val top = attachedUis.lastOrNull()
        setUiBridge(top?.bridge ?: EmptyChatServiceUiBridge)
        setSpeakMessageHandler(top?.speak ?: { _, _, _ -> })
        onEnhancedAiServiceReady = top?.onServiceReady
    }

    private fun setUiBridge(uiBridge: ChatServiceUiBridge) {
        this.uiBridge = uiBridge
        if (::messageCoordinationDelegate.isInitialized) {
            messageCoordinationDelegate.setUiBridge(uiBridge)
        }
    }

    fun setSpeakMessageHandler(handler: (String, Boolean, String?) -> Unit) {
        if (::messageProcessingDelegate.isInitialized) {
            messageProcessingDelegate.setSpeakMessageHandler(handler)
        }
    }
    
    /** 重新加载聊天消息（智能合并） */
    suspend fun reloadChatMessagesSmart(chatId: String) {
        chatHistoryDelegate.reloadChatMessagesSmart(chatId)
    }

    fun loadOlderMessagesForCurrentChat(viewport: (String) -> LongRange? = TranscriptViewport::get, hiddenSteps: Set<Long> = emptySet()) {
        coroutineScope.launch {
            chatHistoryDelegate.loadOlderMessagesForCurrentChat(viewport = viewport, hiddenSteps = hiddenSteps)
        }
    }

    fun loadNewerMessagesForCurrentChat(viewport: (String) -> LongRange? = TranscriptViewport::get, hiddenSteps: Set<Long> = emptySet()) {
        coroutineScope.launch {
            chatHistoryDelegate.loadNewerMessagesForCurrentChat(viewport = viewport, hiddenSteps = hiddenSteps)
        }
    }

    fun showLatestMessagesForCurrentChat() {
        coroutineScope.launch {
            chatHistoryDelegate.showLatestMessagesForCurrentChat()
        }
    }
}

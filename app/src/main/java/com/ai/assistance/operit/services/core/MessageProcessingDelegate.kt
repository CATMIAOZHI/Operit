package com.ai.assistance.operit.services.core

import android.content.Context
import com.ai.assistance.operit.util.AppLogger
import com.ai.assistance.operit.util.ChatUtils
import com.ai.assistance.operit.util.findDisplayEndTagRange
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import com.ai.assistance.operit.R
import com.ai.assistance.operit.api.chat.EnhancedAIService
import com.ai.assistance.operit.core.chat.AIMessageManager
import com.ai.assistance.operit.core.chat.TurnInputInbox
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import com.ai.assistance.operit.core.chat.logMessageTiming
import com.ai.assistance.operit.core.chat.messageTimingNow
import com.ai.assistance.operit.core.tools.ToolExecutionTimingRepository
import com.ai.assistance.operit.core.tools.agent.PhoneAgentJobRegistry
import com.ai.assistance.operit.data.model.*
import com.ai.assistance.operit.data.model.InputProcessingState as EnhancedInputProcessingState
import com.ai.assistance.operit.data.model.PromptFunctionType
import com.ai.assistance.operit.util.stream.SharedStream
import com.ai.assistance.operit.util.stream.TextStreamEventCarrier
import com.ai.assistance.operit.util.stream.TextStreamEventType
import com.ai.assistance.operit.util.stream.TextStreamRevisionTracker
import com.ai.assistance.operit.util.stream.replayAfter
import com.ai.assistance.operit.util.TtsSegmenter
import com.ai.assistance.operit.util.WaifuMessageProcessor
import com.ai.assistance.operit.data.preferences.ApiPreferences
import com.ai.assistance.operit.data.preferences.CharacterCardManager
import com.ai.assistance.operit.data.preferences.WaifuPreferences
import com.ai.assistance.operit.data.preferences.FunctionalConfigManager
import com.ai.assistance.operit.data.preferences.ModelConfigManager
import com.ai.assistance.operit.data.preferences.UserPreferencesManager
import com.ai.assistance.operit.data.repository.SubagentRunRepository
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asSharedFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import com.ai.assistance.operit.core.tools.ToolProgressBus
import com.ai.assistance.operit.ui.features.chat.components.part.permissionDenialDisplayText
import com.ai.assistance.operit.ui.permissions.permissionDenialSummary
import com.ai.assistance.operit.ui.permissions.PermissionReviewCircuitBreaker
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.coroutineContext

internal fun preferToolBoundarySnapshot(
    boundarySnapshot: EnhancedAIService.ToolExecutionBoundarySnapshot?,
    replayCandidate: String,
): String {
    boundarySnapshot ?: return replayCandidate
    if (replayCandidate.length <= boundarySnapshot.replayCharCount) {
        return boundarySnapshot.displayContent.toString()
    }
    return boundarySnapshot.displayContent.toString() +
        replayCandidate.substring(boundarySnapshot.replayCharCount)
}

internal fun boundaryAfterRollback(
    current: EnhancedAIService.ToolExecutionBoundarySnapshot?,
    sealed: EnhancedAIService.ToolExecutionBoundarySnapshot?,
    processedRevisionEventCount: Int,
): EnhancedAIService.ToolExecutionBoundarySnapshot? =
    current?.takeIf { it.revisionEventCount >= processedRevisionEventCount } ?: sealed

/** A delayed collector may see a tool boundary from after the request it is replaying. */
internal fun samplingPrefix(
    replay: String,
    current: EnhancedAIService.ToolExecutionBoundarySnapshot?,
    steering: EnhancedAIService.ToolExecutionBoundarySnapshot?,
    eventCount: Int,
): String? {
    fun precedesRequest(boundary: EnhancedAIService.ToolExecutionBoundarySnapshot) =
        boundary.revisionEventCount < eventCount && boundary.replayCharCount <= replay.length
    val known = current?.takeIf(::precedesRequest) ?: steering?.takeIf(::precedesRequest) ?: return null
    return preferToolBoundarySnapshot(known, replay)
}

/** Cancellation bypasses provider EOF finalization, so close only Operit's own reasoning envelope. */
internal fun finalizeInterruptedStreamingContent(content: String): String {
    var searchFrom = 0
    while (true) {
        val openingIndex =
            content.indexOf(ChatUtils.PROVIDER_REASONING_OPEN_TAG, startIndex = searchFrom)
        if (openingIndex < 0) return content

        val bodyStart = openingIndex + ChatUtils.PROVIDER_REASONING_OPEN_TAG.length
        val closingRange = findDisplayEndTagRange(content, tagName = "think", fromIndex = bodyStart)
        if (closingRange == null) return "$content</think>"

        searchFrom = closingRange.last + 1
    }
}

/** 委托类，负责处理消息处理相关功能 */
class MessageProcessingDelegate(
        private val context: Context,
        private val coroutineScope: CoroutineScope,
        private val getEnhancedAiService: () -> EnhancedAIService?,
        /** The chat's newest message, read alone. */
        private val getLatestChatMessage: suspend (String) -> ChatMessage?,
        /** The model's view of a chat; rows at or before the given time (a checkpoint) are not read. */
        private val getRuntimeChatHistory: suspend (chatId: String, afterTimestampExclusive: Long?) -> List<ChatMessage>,
        /** The chat's newest user message sent at this time, read alone. */
        private val findLatestUserMessageSentAt: suspend (chatId: String, sentAt: Long) -> ChatMessage?,
        private val hasUserMessage: suspend (String, Long?) -> Boolean,
        private val addMessageToChat: suspend (String, ChatMessage) -> Unit,
        private val replaceEditedUserMessage: suspend (String, com.ai.assistance.operit.data.model.EditedUserMessage, ChatMessage) -> Boolean,
        /** Drops the old copy of a message sent again, without stopping the turn that sends it. */
        private val removeResentOriginal: suspend (String, Long) -> Unit,
        private val saveCurrentChat: suspend () -> Unit,
        private val showErrorMessage: (String) -> Unit,
        private val updateChatTitle: (chatId: String, title: String) -> Unit,
        private val getChatTitle: (chatId: String) -> String?,
        private val onTurnComplete:
            suspend (chatId: String?, service: EnhancedAIService, nextWindowSize: Int?, turnOptions: ChatTurnOptions) -> Unit,
        private val onTurnTerminated: (ChatTurnTerminalSignal) -> Unit,
        private val isTurnCancellationRequested: (String) -> Boolean,
        private val onTokenLimitExceeded: suspend (
            chatId: String?,
            roleCardId: String?,
            isGroupOrchestrationTurn: Boolean,
            groupParticipantNamesText: String?
        ) -> Unit,
        /** Compacts a chat inside a running turn; null where the chat is compacted by stopping the turn. */
        private val turnCompactorFor: (chatId: String, turnStartTimestamp: Long) -> com.ai.assistance.operit.api.chat.compaction.TurnCompactor? =
            { _, _ -> null },
        // 添加自动朗读相关的回调
        private val getIsAutoReadEnabled: () -> Boolean,
        private var speakMessageHandler: (String, Boolean, String?) -> Unit
) {
    companion object {
        private const val TAG = "MessageProcessingDelegate"
        private const val MAX_PREDICTION_SNAPSHOTS = 3
        private const val STREAM_SCROLL_THROTTLE_MS = 200L
        private const val STREAM_PERSIST_INTERVAL_MS = 1000L
        private const val AUTO_READ_PREVIEW_MAX = 48
    }



    private fun fallbackConversationTitle(userText: String, attachments: List<AttachmentInfo>): String {
        return attachments.firstOrNull()?.fileName?.trim()?.takeIf { it.isNotBlank() }
            ?: context.getString(R.string.new_conversation)
    }

    private fun launchConversationTitleGeneration(
        chatId: String,
        userText: String,
        attachments: List<AttachmentInfo>,
        fallbackTitle: String
    ) {
        coroutineScope.launch(Dispatchers.IO) {
            try {
                val generatedTitle = EnhancedAIService.getChatInstance(context, chatId)
                    .generateConversationTitle(
                        userText = userText,
                        attachmentFileNames = attachments.map { it.fileName }
                    )
                    .trim()
                if (generatedTitle.isNotBlank() && getChatTitle(chatId) == fallbackTitle) {
                    updateChatTitle(chatId, generatedTitle)
                    // An Orbit side chat opened without a title is listed under this one too.
                    com.ai.assistance.operit.features.orbit.OrbitCompanion.adoptGeneratedTitle(context, chatId, generatedTitle)
                }
            } catch (e: Exception) {
                AppLogger.e(TAG, "生成对话标题失败", e)
            }
        }
    }

    private fun speechPreview(text: String): String {
        return text.replace("\n", "\\n").take(AUTO_READ_PREVIEW_MAX)
    }

    // 角色卡管理器
    private val characterCardManager = CharacterCardManager.getInstance(context)
    
    // 模型配置管理器
    private val modelConfigManager = ModelConfigManager(context)
    
    // 功能配置管理器，用于获取正确的模型配置ID
    private val functionalConfigManager = FunctionalConfigManager(context)
    private val subagentRunRepository = SubagentRunRepository.getInstance(context)

    private val _userMessage = MutableStateFlow(TextFieldValue(""))
    val userMessage: StateFlow<TextFieldValue> = _userMessage.asStateFlow()
    var draftRevision: Long = 0
        private set
    private val composerDrafts = ChatComposerDrafts()
    @Volatile
    private var activeDraftChatId: String? = null

    private val _isLoading = MutableStateFlow(false)
    val isLoading: StateFlow<Boolean> = _isLoading.asStateFlow()

    private val _activeStreamingChatIds = MutableStateFlow<Set<String>>(emptySet())
    val activeStreamingChatIds: StateFlow<Set<String>> = _activeStreamingChatIds.asStateFlow()
    private val _modelPreparingChatIds = MutableStateFlow<Set<String>>(emptySet())
    val modelPreparingChatIds: StateFlow<Set<String>> = _modelPreparingChatIds.asStateFlow()
    private val _activeRunStartedAt = MutableStateFlow<Map<String, Long>>(emptyMap())
    val activeRunStartedAt: StateFlow<Map<String, Long>> = _activeRunStartedAt.asStateFlow()
    /**
     * The running chats answering what the user said themselves: a turn they sent, or one they
     * steered into. Known when loading starts, before the user row is saved. Hidden turns (a
     * reaction, an approval, a background task) and subagent reports do not count.
     */
    private val _userWaitingChatIds = MutableStateFlow<Set<String>>(emptySet())
    val userWaitingChatIds: StateFlow<Set<String>> = _userWaitingChatIds.asStateFlow()

    private val _inputProcessingStateByChatId =
        MutableStateFlow<Map<String, EnhancedInputProcessingState>>(emptyMap())
    val inputProcessingStateByChatId: StateFlow<Map<String, EnhancedInputProcessingState>> =
        _inputProcessingStateByChatId.asStateFlow()

    private val _scrollToBottomEvent = MutableSharedFlow<Unit>(extraBufferCapacity = 1)
    val scrollToBottomEvent = _scrollToBottomEvent.asSharedFlow()

    private val _nonFatalErrorEvent = MutableSharedFlow<String>(extraBufferCapacity = 1)
    val nonFatalErrorEvent = _nonFatalErrorEvent.asSharedFlow()

    private val _composerPredictionSnapshots = MutableStateFlow<Map<String, com.ai.assistance.operit.api.chat.prediction.ComposerPredictionSnapshot>>(emptyMap())
    val composerPredictionSnapshots = _composerPredictionSnapshots.asStateFlow()

    private val composerPredictionGenerations = ConcurrentHashMap<String, String>()
    private val composerPredictionAttempts = ConcurrentHashMap<String, String>()

    /**
     * Adds [chatId]'s snapshot as the newest. Each holds that chat's whole request history and only
     * the shown chat's is ever used, so only the few latest chats keep one.
     */
    private fun Map<String, com.ai.assistance.operit.api.chat.prediction.ComposerPredictionSnapshot>.withPrediction(
        chatId: String,
        snapshot: com.ai.assistance.operit.api.chat.prediction.ComposerPredictionSnapshot,
    ) = ((this - chatId) + (chatId to snapshot)).entries.toList().takeLast(MAX_PREDICTION_SNAPSHOTS)
        .associate { it.key to it.value }

    /** Shared across ViewModel recreation: even cancelled/failed auxiliary calls count as attempted. */
    fun claimComposerPrediction(snapshot: com.ai.assistance.operit.api.chat.prediction.ComposerPredictionSnapshot): Boolean {
        if (_composerPredictionSnapshots.value[snapshot.chatId]?.sourceTurnId != snapshot.sourceTurnId) return false
        var claimed = false
        composerPredictionAttempts.compute(snapshot.chatId) { _, previous ->
            if (previous != snapshot.sourceTurnId) claimed = true
            snapshot.sourceTurnId
        }
        return claimed
    }

    fun invalidateComposerPrediction(chatId: String): String {
        val generation = java.util.UUID.randomUUID().toString()
        composerPredictionGenerations[chatId] = generation
        _composerPredictionSnapshots.update { it - chatId }
        return generation
    }

    private val _turnCompleteCounterByChatId = MutableStateFlow<Map<String, Long>>(emptyMap())
    val turnCompleteCounterByChatId: StateFlow<Map<String, Long>> =
        _turnCompleteCounterByChatId.asStateFlow()
    private val _currentTurnToolInvocationCountByChatId =
        MutableStateFlow<Map<String, Int>>(emptyMap())
    val currentTurnToolInvocationCountByChatId: StateFlow<Map<String, Int>> =
        _currentTurnToolInvocationCountByChatId.asStateFlow()
    private val _lastToolNameByChatId =
        MutableStateFlow<Map<String, String>>(emptyMap())
    val lastToolNameByChatId: StateFlow<Map<String, String>> =
        _lastToolNameByChatId.asStateFlow()
    private val _lastTurnToolInvocationCountByChatId =
        MutableStateFlow<Map<String, Int>>(emptyMap())
    val lastTurnToolInvocationCountByChatId: StateFlow<Map<String, Int>> =
        _lastTurnToolInvocationCountByChatId.asStateFlow()

    // 当前活跃的AI响应流
    private data class ChatRuntime(
        @Volatile var inputInbox: TurnInputInbox? = null,
        @Volatile var canSteer: Boolean = false,
        @Volatile var prepareSteeringInput: (suspend (String, List<AttachmentInfo>, ChatMessage?) -> String)? = null,
        val transcriptMutex: Mutex = Mutex(),
        val steeredTranscript: SteeredTranscript = SteeredTranscript(),
        var sendJob: Job? = null,
        var responseStream: SharedStream<String>? = null,
        @Volatile var streamingAiMessage: ChatMessage? = null,
        @Volatile var toolBoundarySnapshot: EnhancedAIService.ToolExecutionBoundarySnapshot? = null,
        @Volatile var steeringBoundarySnapshot: EnhancedAIService.ToolExecutionBoundarySnapshot? = null,
        var streamCollectionJob: Job? = null,
        var stateCollectionJob: Job? = null,
        var currentTurnOptions: ChatTurnOptions = ChatTurnOptions(),
        /**
         * Stops still winding down here (guarded by this runtime's lock). No turn starts while one
         * is: the chat's AI service is shared by its turns, and a stop's cleanup would reach a new one.
         */
        var stopsInProgress: Int = 0,
        /** A send admitted but whose job is not out yet: a stop waits for that job instead of missing it. */
        var startingJob: CompletableDeferred<Job?>? = null,
        var requestSentAt: Long = 0L,
        var requestStartElapsed: Long = 0L,
        @Volatile var runStartedElapsed: Long = 0L,
        @Volatile var userWaiting: Boolean = false,
        var firstResponseElapsed: Long? = null,
        val isLoading: MutableStateFlow<Boolean> = MutableStateFlow(false)
    )

    private val chatRuntimes = ConcurrentHashMap<String, ChatRuntime>()

    fun steeringTurnId(chatId: String): String? =
        chatRuntimes[chatId]?.takeIf { it.canSteer }?.inputInbox?.turnId

    suspend fun prepareSteeringInput(
        chatId: String, expectedTurnId: String, text: String, attachments: List<AttachmentInfo>,
        replyToMessage: ChatMessage? = null,
    ): String? {
        val runtime = chatRuntimes[chatId] ?: return null
        if (!runtime.canSteer || runtime.inputInbox?.turnId != expectedTurnId) return null
        if (attachments.isEmpty() && replyToMessage == null) return text
        val prepare = runtime.prepareSteeringInput ?: return null
        return withContext(Dispatchers.IO) { prepare(text, attachments, replyToMessage) }
    }

    fun pendingTurnInputKind(chatId: String): TurnInputInbox.PendingInputKind? =
        chatRuntimes[chatId]?.inputInbox?.pendingInputKind()

    fun turnInputInbox(chatId: String): TurnInputInbox? =
        chatRuntimes[chatId]?.takeIf { it.canSteer }?.inputInbox

    fun trySteerMessage(chatId: String, expectedTurnId: String, input: TurnInputInbox.Input): Boolean {
        val runtime = chatRuntimes[chatId] ?: return false
        val inbox = runtime.inputInbox ?: return false
        val accepted = inbox.turnId == expectedTurnId && runtime.canSteer && runtime.isLoading.value &&
            inbox.offer(input)
        // The user spoke into the running turn, so it now answers them too.
        if (accepted && input.agentPath == null && !runtime.userWaiting) {
            runtime.userWaiting = true
            updateGlobalLoadingState()
        }
        return accepted
    }

    private suspend fun persistAssistantMessage(chatId: String, message: ChatMessage) {
        val runtime = runtimeFor(chatId)
        runtime.transcriptMutex.withLock {
            runtime.steeredTranscript.project(message).forEach { row ->
                sentAsMessages(chatId, row).forEach { addMessageToChat(chatId, it) }
            }
        }
    }

    /** In an Orbit chat a finished reply with message breaks is saved as separate messages. */
    private suspend fun sentAsMessages(chatId: String, row: ChatMessage): List<ChatMessage> {
        if (row.contentStream != null || !row.content.contains("message_break", ignoreCase = true)) return listOf(row)
        val orbit = com.ai.assistance.operit.data.preferences.OrbitPreferences.getInstance(context).current().orbitForChat(chatId)
        if (orbit?.talkChatIds?.contains(chatId) != true) return listOf(row)
        return OrbitMessageBreaks.split(row) { timestamps ->
            withContext(Dispatchers.IO) {
                com.ai.assistance.operit.data.db.AppDatabase.getDatabase(context).chatContentDao()
                    .getMessagesByTimestamps(chatId, timestamps)
                    .associate { it.timestamp to (it.sender to it.content) }
            }
        }
    }
    private val lastScrollEmitMsByChatKey = ConcurrentHashMap<String, AtomicLong>()
    private val suppressIdleCompletedStateByChatId = ConcurrentHashMap<String, Boolean>()
    private val pendingAsyncSummaryUiByChatId = ConcurrentHashMap<String, Boolean>()
    private data class ModelPreparation(val job: Job, val userWaiting: Boolean)
    private val pendingModelPreparations = ConcurrentHashMap<String, ModelPreparation>()

    private fun chatKey(chatId: String?): String = chatId ?: "__DEFAULT_CHAT__"

    private fun tryEmitScrollToBottomThrottled(chatId: String?) {
        val key = chatKey(chatId)
        val now = System.currentTimeMillis()
        val last = lastScrollEmitMsByChatKey.getOrPut(key) { AtomicLong(0L) }
        val prev = last.get()
        if (now - prev >= STREAM_SCROLL_THROTTLE_MS && last.compareAndSet(prev, now)) {
            _scrollToBottomEvent.tryEmit(Unit)
        }
    }

    private fun forceEmitScrollToBottom(chatId: String?) {
        val key = chatKey(chatId)
        lastScrollEmitMsByChatKey.getOrPut(key) { AtomicLong(0L) }.set(System.currentTimeMillis())
        _scrollToBottomEvent.tryEmit(Unit)
    }

    private fun runtimeFor(chatId: String?): ChatRuntime {
        val key = chatKey(chatId)
        // Made at most once per chat: its lock is what admits turns.
        return chatRuntimes.computeIfAbsent(key) { ChatRuntime() }
    }

    @Synchronized
    private fun updateGlobalLoadingState() {
        val anyLoading = chatRuntimes.values.any { it.isLoading.value }
        val activeChatIds = chatRuntimes
            .filter { (_, runtime) -> runtime.isLoading.value }
            .keys
            .filter { it != "__DEFAULT_CHAT__" }
            .toSet()

        _activeRunStartedAt.value = activeChatIds.associateWith {
            chatRuntimes.getValue(it).runStartedElapsed
        }
        val preparing = pendingModelPreparations.toMap()
        _modelPreparingChatIds.value = preparing.keys
        _userWaitingChatIds.value = activeChatIds.filterTo(HashSet()) { chatRuntimes.getValue(it).userWaiting } +
            preparing.filterValues { it.userWaiting }.keys
        _activeStreamingChatIds.value = activeChatIds + preparing.keys
        _isLoading.value = anyLoading || pendingModelPreparations.isNotEmpty()
    }

    /** Keep queued dispatchers waiting while the UI asynchronously resolves a model route. */
    fun setPendingModelPreparation(chatId: String, preparation: Job, pending: Boolean, userWaiting: Boolean = false) {
        if (pending) pendingModelPreparations[chatId] = ModelPreparation(preparation, userWaiting)
        else pendingModelPreparations[chatId]?.takeIf { it.job === preparation }?.let {
            pendingModelPreparations.remove(chatId, it)
        }
        updateGlobalLoadingState()
    }

    private fun isTerminalInputState(state: EnhancedInputProcessingState): Boolean {
        return state is EnhancedInputProcessingState.Idle ||
            state is EnhancedInputProcessingState.Completed
    }

    private fun setChatInputProcessingState(
        chatId: String?,
        state: EnhancedInputProcessingState,
        clearToolProgress: Boolean = true,
    ) {
        if (chatId != null &&
            runtimeFor(chatId).isLoading.value &&
            isTerminalInputState(state)
        ) {
            return
        }
        if (chatId != null && suppressIdleCompletedStateByChatId.containsKey(chatId)) {
            if (isTerminalInputState(state)) {
                return
            }
        }
        if (clearToolProgress && state !is EnhancedInputProcessingState.ExecutingTool &&
            state !is EnhancedInputProcessingState.Summarizing
        ) {
            ToolProgressBus.clear()
        }
        val key = chatKey(chatId)
        val map = _inputProcessingStateByChatId.value.toMutableMap()
        map[key] = state
        _inputProcessingStateByChatId.value = map
    }

    fun setSuppressIdleCompletedStateForChat(chatId: String, suppress: Boolean) {
        if (suppress) {
            suppressIdleCompletedStateByChatId[chatId] = true
        } else {
            suppressIdleCompletedStateByChatId.remove(chatId)
        }
    }

    fun setPendingAsyncSummaryUiForChat(chatId: String, pending: Boolean) {
        if (pending) {
            pendingAsyncSummaryUiByChatId[chatId] = true
        } else {
            pendingAsyncSummaryUiByChatId.remove(chatId)
        }
    }

    fun setInputProcessingStateForChat(chatId: String, state: EnhancedInputProcessingState) {
        setChatInputProcessingState(chatId, state)
    }

    suspend fun buildUserMessageContentForGroupOrchestration(
        messageText: String,
        attachments: List<AttachmentInfo>,
        workspacePath: String?,
        workspaceEnv: String?,
        replyToMessage: ChatMessage?,
        multimodalCapabilities: ModelMultimodalCapabilities,
        chatId: String? = null
    ): String = withContext(Dispatchers.IO) {
        val totalStartTime = messageTimingNow()

        val finalMessageContent = AIMessageManager.buildUserMessageContent(
            context = context,
            messageText = messageText,
            attachments = attachments,
            workspacePath = workspacePath,
            workspaceEnv = workspaceEnv,
            replyToMessage = replyToMessage,
            enableDirectAudioProcessing = multimodalCapabilities.audio,
            enableDirectVideoProcessing = multimodalCapabilities.video,
            chatId = chatId
        )
        logMessageTiming(
            stage = "delegate.groupOrchestration.buildUserMessageContent",
            startTimeMs = totalStartTime,
            details =
                "attachments=${attachments.size}, capabilities=$multimodalCapabilities, finalLength=${finalMessageContent.length}"
        )
        finalMessageContent
    }

    /** A user message's content and the model it was built for; it goes to that model. */
    data class UserTurnContent(val content: String, val configId: String, val modelIndex: Int)

    /**
     * The content [sendUserMessage] gives a user message, built ahead and the same way: a send that
     * waits for a history summary shows exactly it meanwhile, then goes out with it.
     */
    suspend fun buildUserTurnContent(
        chatId: String?,
        messageText: String,
        attachments: List<AttachmentInfo>,
        workspacePath: String?,
        workspaceEnv: String?,
        replyToMessage: ChatMessage?,
        proxySenderName: String?,
        roleCardId: String?,
        chatModelConfigIdOverride: String?,
        chatModelIndexOverride: Int?,
        turnOptions: ChatTurnOptions,
    ): UserTurnContent = withContext(Dispatchers.IO) {
        val mapping = functionalConfigManager.getConfigMappingForFunction(FunctionType.CHAT)
        val overrideConfigId = chatModelConfigIdOverride?.takeIf { it.isNotBlank() }
        val configId = overrideConfigId ?: mapping.configId
        val modelIndex = if (overrideConfigId != null) chatModelIndexOverride ?: 0 else mapping.modelIndex
        val capabilities = modelConfigManager.getModelConfigFlow(configId).first().multimodalCapabilitiesForModel(modelIndex)
        val content = AIMessageManager.buildUserMessageContent(
            context = context,
            messageText = messageText.trim(),
            proxySenderName = proxySenderName,
            attachments = attachments,
            workspacePath = workspacePath,
            workspaceEnv = workspaceEnv,
            replyToMessage = replyToMessage,
            enableDirectAudioProcessing = capabilities.audio,
            enableDirectVideoProcessing = capabilities.video,
            chatId = chatId,
            roleCardId = roleCardId,
            isSubTask = turnOptions.isSubTask,
            promptHooksEnabled = turnOptions.promptHooksEnabled,
        )
        UserTurnContent(content, configId, modelIndex)
    }

    fun getResponseStream(chatId: String): SharedStream<String>? {
        return chatRuntimes[chatKey(chatId)]?.responseStream
    }

    /** Disk snapshots carry no stream, so reference forks must check the live segment here. */
    suspend fun isStreamingMessage(chatId: String, timestamp: Long): Boolean {
        val runtime = chatRuntimes[chatKey(chatId)] ?: return false
        return runtime.transcriptMutex.withLock {
            runtime.isLoading.value && runtime.streamingAiMessage?.let {
                runtime.steeredTranscript.finalTimestamp(it.timestamp) == timestamp
            } == true
        }
    }

    private fun resolveFinalContent(aiMessage: ChatMessage): String {
        val sharedStream = aiMessage.contentStream as? SharedStream<String>
        val replayChunks = sharedStream?.replayCache
        val eventCarrier = aiMessage.contentStream as? TextStreamEventCarrier

        return if (eventCarrier?.eventChannel?.replayCache?.isNotEmpty() == true) {
            aiMessage.content
        } else if (!replayChunks.isNullOrEmpty()) {
            replayChunks.joinToString(separator = "")
        } else {
            aiMessage.content
        }
    }

    private fun ChatMessage.withTurnMetrics(
        inputTokens: Int,
        outputTokens: Int,
        cachedInputTokens: Int,
        sentAt: Long,
        outputDurationMs: Long,
        waitDurationMs: Long
    ): ChatMessage {
        return copy(
            inputTokens = inputTokens,
            outputTokens = outputTokens,
            cachedInputTokens = cachedInputTokens,
            sentAt = sentAt,
            outputDurationMs = outputDurationMs,
            waitDurationMs = waitDurationMs
        )
    }

    private data class TurnCancellationSnapshot(
        val inputTokens: Int,
        val outputTokens: Int,
        val cachedInputTokens: Int,
        val sentAt: Long,
        val outputDurationMs: Long,
        val waitDurationMs: Long,
    )

    private fun readCurrentTurnCancellationSnapshot(chatId: String): TurnCancellationSnapshot? {
        val service =
            EnhancedAIService.getChatInstance(context, chatId)
                ?: getEnhancedAiService()
                ?: return null
        val runtime = runtimeFor(chatId)
        return runCatching {
            val snapshot = service.captureCurrentTurnTokenSnapshot()
            val sentAt = runtime.requestSentAt
            val firstResponseElapsed = runtime.firstResponseElapsed
            val waitDurationMs =
                if (runtime.requestStartElapsed > 0L && firstResponseElapsed != null) {
                    (firstResponseElapsed - runtime.requestStartElapsed).coerceAtLeast(0L)
                } else {
                    0L
                }
            val outputDurationMs =
                if (firstResponseElapsed != null) {
                    (messageTimingNow() - firstResponseElapsed).coerceAtLeast(0L)
                } else {
                    0L
                }
            TurnCancellationSnapshot(
                inputTokens = snapshot.inputTokens,
                outputTokens = snapshot.outputTokens,
                cachedInputTokens = snapshot.cachedInputTokens,
                sentAt = sentAt,
                outputDurationMs = outputDurationMs,
                waitDurationMs = waitDurationMs,
            )
        }.onFailure {
            AppLogger.w(TAG, "读取取消请求的统计快照失败", it)
        }.getOrNull()
    }

    private suspend fun detachStreamingAiMessage(
        chatId: String,
        snapshot: TurnCancellationSnapshot? = null,
        streamingMessageOverride: ChatMessage? = null,
        toolBoundarySnapshot: EnhancedAIService.ToolExecutionBoundarySnapshot? = null,
    ) {
        // Only the running turn holds a streaming reply; a stored message never carries its stream.
        val streamingMessage = streamingMessageOverride ?: return
        val finalContent =
            finalizeInterruptedStreamingContent(
                preferToolBoundarySnapshot(
                    toolBoundarySnapshot,
                    resolveFinalContent(streamingMessage),
                ),
            )
        streamingMessage.content = finalContent
        val completedAt = System.currentTimeMillis()
        val finalMessage =
            snapshot?.let { stats ->
                streamingMessage.withTurnMetrics(
                    inputTokens = stats.inputTokens,
                    outputTokens = stats.outputTokens,
                    cachedInputTokens = stats.cachedInputTokens,
                    sentAt = stats.sentAt.takeIf { it > 0L } ?: streamingMessage.sentAt,
                    outputDurationMs = stats.outputDurationMs,
                    waitDurationMs = stats.waitDurationMs,
                )
            }?.copy(content = finalContent, contentStream = null, completedAt = completedAt)
                ?: streamingMessage.copy(
                    content = finalContent,
                    contentStream = null,
                    completedAt = completedAt,
                )
        val matchingUserMessage =
            snapshot?.let { stats ->
                // Only for the counts on the user's message: a failed read must not cost the reply.
                try {
                    findLatestUserMessageSentAt(chatId, stats.sentAt.takeIf { it > 0L } ?: streamingMessage.sentAt)
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    AppLogger.w(TAG, "读取被停止回合的用户消息失败", e)
                    null
                }
            }
        withContext(Dispatchers.Main) {
            snapshot?.let { stats ->
                if (matchingUserMessage != null) {
                    addMessageToChat(
                        chatId,
                        matchingUserMessage.withTurnMetrics(
                            inputTokens = stats.inputTokens,
                            outputTokens = stats.outputTokens,
                            cachedInputTokens = stats.cachedInputTokens,
                            sentAt = stats.sentAt.takeIf { it > 0L } ?: matchingUserMessage.sentAt,
                            outputDurationMs = stats.outputDurationMs,
                            waitDurationMs = stats.waitDurationMs,
                        ),
                    )
                }
            }
            persistAssistantMessage(chatId, finalMessage)
        }
    }

    private suspend fun cancelMessageInternal(chatId: String, keepPartialResponse: Boolean, onlyTurnId: String? = null) {
        val chatRuntime = runtimeFor(chatId)
        synchronized(chatRuntime) {
            // A stop meant for one turn: once another turn runs here, there is nothing of it left to stop.
            if (onlyTurnId != null && chatRuntime.currentTurnOptions.turnId != onlyTurnId) return
            // From here until this stop is done no turn starts here, so all it touches is the stopped turn's.
            chatRuntime.stopsInProgress++
        }
        try {
            // Run to its end even if the caller stops waiting (a timeout around it): the chat is let go
            // only once nothing of the stopped turn can still reach the next one.
            withContext(kotlinx.coroutines.NonCancellable) { stopCurrentTurn(chatId, chatRuntime, keepPartialResponse) }
        } finally {
            synchronized(chatRuntime) {
                chatRuntime.stopsInProgress--
                if (chatRuntime.stopsInProgress == 0) {
                    chatRuntime.isLoading.value = false
                    // After loading is off (a finished state is ignored while loading) and before a
                    // new turn can be admitted, which takes this same lock.
                    setChatInputProcessingState(chatId, EnhancedInputProcessingState.Idle)
                }
            }
            updateGlobalLoadingState()
        }
    }

    private suspend fun stopCurrentTurn(chatId: String, chatRuntime: ChatRuntime, keepPartialResponse: Boolean) {
        invalidateComposerPrediction(chatId)
        chatRuntime.canSteer = false
        chatRuntime.prepareSteeringInput = null
        chatRuntime.inputInbox?.seal()
        val currentTurnOptions = chatRuntime.currentTurnOptions
        val cancellationSnapshot =
            if (keepPartialResponse) readCurrentTurnCancellationSnapshot(chatId) else null
        val initialCancellationStreamingMessage =
            if (keepPartialResponse) chatRuntime.streamingAiMessage else null
        val initialCancellationToolBoundarySnapshot =
            if (keepPartialResponse) chatRuntime.toolBoundarySnapshot else null
        // Read under the lock its job is put out under: the ticket gone means its job is seen here.
        val jobsToCancel = linkedSetOf<Job>()
        val starting = synchronized(chatRuntime) {
            chatRuntime.sendJob?.let { jobsToCancel.add(it) }
            chatRuntime.stateCollectionJob?.let { jobsToCancel.add(it) }
            chatRuntime.streamCollectionJob?.let { jobsToCancel.add(it) }
            chatRuntime.startingJob
        }
        // A send admitted a moment ago puts its job out right away (nothing in between suspends, and a
        // failure there says so); it is stopped here with the rest instead of starting after this stop.
        starting?.await()?.let { jobsToCancel.add(it) }

        clearCurrentTurnToolInvocationCount(chatId)
        AIMessageManager.cancelOperationAndAwait(chatId)
        val cancellationStreamingMessage =
            if (keepPartialResponse) {
                chatRuntime.streamingAiMessage ?: initialCancellationStreamingMessage
            } else {
                null
            }
        val cancellationToolBoundarySnapshot =
            if (keepPartialResponse) {
                chatRuntime.toolBoundarySnapshot ?: initialCancellationToolBoundarySnapshot
            } else {
                null
            }

        jobsToCancel.forEach { job -> job.cancel() }
        jobsToCancel.forEach { job ->
            try {
                job.join()
            } catch (_: kotlinx.coroutines.CancellationException) {
            }
        }

        chatRuntime.sendJob = null
        chatRuntime.stateCollectionJob = null
        chatRuntime.streamCollectionJob = null

        if (keepPartialResponse) {
            detachStreamingAiMessage(
                chatId = chatId,
                snapshot = cancellationSnapshot,
                streamingMessageOverride = cancellationStreamingMessage,
                toolBoundarySnapshot = cancellationToolBoundarySnapshot,
            )
        }
        // The partial reply is saved now; let go of the stopped turn's text.
        chatRuntime.transcriptMutex.withLock { chatRuntime.steeredTranscript.release() }

        chatRuntime.responseStream = null
        chatRuntime.streamingAiMessage = null
        chatRuntime.toolBoundarySnapshot = null
        chatRuntime.steeringBoundarySnapshot = null
        chatRuntime.currentTurnOptions = ChatTurnOptions()
        chatRuntime.requestSentAt = 0L
        chatRuntime.requestStartElapsed = 0L
        chatRuntime.firstResponseElapsed = null

        if (currentTurnOptions.persistTurn) {
            withContext(Dispatchers.IO) { saveCurrentChat() }
        }
    }

    fun cancelMessage(chatId: String) {
        coroutineScope.launch(Dispatchers.IO) {
            com.ai.assistance.operit.core.agent.collaboration.CollaborationCoordinator
                .getInstance(context).stopTreeForUser(chatId) {
                    cancelMessageInternal(chatId, keepPartialResponse = true)
                }
        }
    }

    /**
     * Stops turn [turnId] in [chatId] and the subagents under it, only while it is still the turn
     * running there. A turn not started yet is held off by its cancellation mark instead.
     */
    fun cancelTurn(chatId: String, turnId: String) {
        coroutineScope.launch(Dispatchers.IO) {
            val runtime = runtimeFor(chatId)
            if (runtime.currentTurnOptions.turnId != turnId) return@launch
            com.ai.assistance.operit.core.agent.collaboration.CollaborationCoordinator
                .getInstance(context).stopTreeForUser(
                    chatId,
                    stillWanted = { runtime.currentTurnOptions.turnId == turnId },
                ) {
                    cancelMessageInternal(chatId, keepPartialResponse = true, onlyTurnId = turnId)
                }
        }
    }

    suspend fun cancelMessageAndAwait(chatId: String) {
        withContext(Dispatchers.IO) {
            cancelMessageInternal(chatId, keepPartialResponse = true)
        }
    }

    suspend fun cancelMessageForDestructiveMutation(chatId: String) {
        cancelMessageInternal(chatId, keepPartialResponse = false)
    }

    /** A stopped temporary task keeps its database transcript, not an in-memory runtime forever. */
    @Synchronized
    fun releaseTaskChatRuntime(chatId: String) {
        val runtime = chatRuntimes[chatId] ?: return
        check(!runtime.isLoading.value && runtime.sendJob?.isActive != true) { "Task chat is still running" }
        chatRuntimes.remove(chatId, runtime)
        composerPredictionGenerations.remove(chatId)
        composerPredictionAttempts.remove(chatId)
        _composerPredictionSnapshots.update { it - chatId }
        _turnCompleteCounterByChatId.update { it - chatId }
        _currentTurnToolInvocationCountByChatId.update { it - chatId }
        _lastToolNameByChatId.update { it - chatId }
        _lastTurnToolInvocationCountByChatId.update { it - chatId }
    }

    init {
        AppLogger.d(TAG, "MessageProcessingDelegate初始化: 创建滚动事件流")
    }

    fun setActiveDraftChat(chatId: String?, adoptEmpty: Boolean = false) {
        val previousChatId = activeDraftChatId
        if (previousChatId == chatId) {
            return
        }
        draftRevision++

        val selectedDraft = composerDrafts.switch(previousChatId, chatId, _userMessage.value, adoptEmpty)
        activeDraftChatId = chatId
        _userMessage.value = selectedDraft
    }

    fun updateUserMessage(message: String) {
        setUserMessageDraft(TextFieldValue(message))
    }

    fun updateUserMessage(value: TextFieldValue) {
        setUserMessageDraft(value)
    }

    /**
     * Puts [value] in the input box of [chatId] without sending it. If that chat is not the one
     * shown yet, it waits as that chat's draft and appears when the chat opens.
     */
    fun setDraftForChat(chatId: String, value: TextFieldValue) {
        composerDrafts.save(chatId, value)
        if (activeDraftChatId == chatId) setUserMessageDraft(value)
    }

    fun draftForChat(chatId: String): String =
        if (activeDraftChatId == chatId) _userMessage.value.text else composerDrafts.get(chatId)?.text.orEmpty()

    fun clearSubmittedDraft(chatId: String, submittedText: String) {
        if (draftForChat(chatId) == submittedText) clearUserMessageDraft(chatId)
    }

    internal fun restoreFirstChatDraft(chatId: String, submittedText: String) {
        val selected = activeDraftChatId
        composerDrafts.restoreFirstChatDraft(chatId, submittedText)
        if (selected == null || selected == chatId) {
            setUserMessageDraft(composerDrafts.get(selected) ?: TextFieldValue(""))
        }
    }

    private fun setUserMessageDraft(value: TextFieldValue) {
        if (_userMessage.value != value) draftRevision++
        _userMessage.value = value
        composerDrafts.save(activeDraftChatId, value)
    }

    private fun clearUserMessageDraft(chatId: String) {
        composerDrafts.save(chatId, TextFieldValue(""))
        if (activeDraftChatId == chatId) {
            draftRevision++
            _userMessage.value = TextFieldValue("")
        }
    }

    fun scrollToBottom() {
        _scrollToBottomEvent.tryEmit(Unit)
    }

    fun getTurnCompleteCounter(chatId: String): Long {
        return _turnCompleteCounterByChatId.value[chatId] ?: 0L
    }

    fun isChatLoading(chatId: String): Boolean {
        return runtimeFor(chatId).isLoading.value
    }

    fun setSpeakMessageHandler(handler: (String, Boolean, String?) -> Unit) {
        speakMessageHandler = handler
    }

    private fun resetCurrentTurnToolInvocationCount(chatId: String) {
        _currentTurnToolInvocationCountByChatId.update { current ->
            current + (chatId to 0)
        }
        _lastToolNameByChatId.update { current ->
            current - chatId
        }
        _lastTurnToolInvocationCountByChatId.update { current ->
            current + (chatId to 0)
        }
    }

    private suspend fun recordCurrentTurnToolInvocation(chatId: String, toolName: String) {
        _currentTurnToolInvocationCountByChatId.update { current ->
            current + (chatId to ((current[chatId] ?: 0) + 1))
        }
        _lastTurnToolInvocationCountByChatId.update { current ->
            current + (chatId to ((current[chatId] ?: 0) + 1))
        }
        toolName.takeIf { it.isNotBlank() }?.let { resolvedToolName ->
            _lastToolNameByChatId.update { current ->
                current + (chatId to resolvedToolName)
            }
        }
        runCatching {
            subagentRunRepository.incrementToolInvocationCountByChildChatId(chatId)
        }.onFailure { error ->
            AppLogger.e(
                TAG,
                "Failed to persist Subagent tool invocation count: chatId=$chatId",
                error,
            )
        }
    }

    private fun clearCurrentTurnToolInvocationCount(chatId: String) {
        val updated = _currentTurnToolInvocationCountByChatId.value.toMutableMap()
        updated.remove(chatId)
        _currentTurnToolInvocationCountByChatId.value = updated
    }

    /** A route can fail or be cancelled before sendUserMessage owns the registered turn. */
    fun finishUnstartedTurn(chatId: String, options: ChatTurnOptions, error: String = "", cancelled: Boolean = false) {
        options.turnId?.let { turnId ->
            onTurnTerminated(if (cancelled) ChatTurnTerminalSignal.Cancelled(turnId, chatId)
                else ChatTurnTerminalSignal.Failed(turnId, chatId, error))
        }
    }

    fun sendUserMessage(
            attachments: List<AttachmentInfo> = emptyList(),
            chatId: String,
            messageTextOverride: String? = null,
            prebuiltUserMessage: ChatMessage? = null,
            proxySenderNameOverride: String? = null,
            workspacePath: String? = null,
            workspaceEnv: String? = null,
            promptFunctionType: PromptFunctionType = PromptFunctionType.CHAT,
            roleCardId: String?,
            enableThinking: Boolean = false,
            enableMemoryAutoUpdate: Boolean = true,
            maxTokens: Int,
            tokenUsageThreshold: Double,
            replyToMessage: ChatMessage? = null, // 新增回复消息参数
            isAutoContinuation: Boolean = false, // 标识是否为自动续写
            enableSummary: Boolean = true,
            chatModelConfigIdOverride: String? = null,
            chatModelIndexOverride: Int? = null,
            memorySpaceIdOverride: String? = null,
            suppressUserMessageInHistory: Boolean = false,
            isGroupOrchestrationTurn: Boolean = false,
            groupParticipantNamesText: String? = null,
            turnOptions: ChatTurnOptions = ChatTurnOptions()
    ): Boolean {
        val rawMessageText = messageTextOverride ?: _userMessage.value.text
        fun rejectRegisteredTurn(error: String) {
            turnOptions.turnId?.let { turnId ->
                onTurnTerminated(
                    ChatTurnTerminalSignal.Failed(
                        turnId = turnId,
                        chatId = chatId.orEmpty(),
                        error = error,
                    )
                )
            }
        }
        // 群组编排模式下，允许空消息（后续成员不需要用户消息）
        if (rawMessageText.isBlank() && attachments.isEmpty() && !isAutoContinuation && !isGroupOrchestrationTurn) {
            AppLogger.d(
                TAG,
                "sendUserMessage忽略: 空消息且无附件, chatId=$chatId, autoContinuation=$isAutoContinuation"
            )
            rejectRegisteredTurn("Message was empty")
            return false
        }
        val chatRuntime = runtimeFor(chatId)
        // Checked and taken at once, so two sends never both start, and none starts while a stop winds down.
        val starting = CompletableDeferred<Job?>()
        val admitted = synchronized(chatRuntime) {
            if (chatRuntime.isLoading.value || chatRuntime.stopsInProgress > 0) return@synchronized false
            chatRuntime.isLoading.value = true
            chatRuntime.currentTurnOptions = turnOptions
            chatRuntime.startingJob = starting
            true
        }
        if (!admitted) {
            AppLogger.w(
                TAG,
                "sendUserMessage忽略: chat正在处理中, chatId=$chatId, roleCardId=$roleCardId, override=${!messageTextOverride.isNullOrBlank()}, suppressUserMessageInHistory=$suppressUserMessageInHistory"
            )
            rejectRegisteredTurn("Chat is already processing another turn")
            return false
        }
        // From admission to its job being out nothing suspends; should anything here throw, the chat
        // is let go again and a stop waiting for the job is told there is none.
        try {

        val composerPredictionGeneration = invalidateComposerPrediction(chatId)
        val originalMessageText = rawMessageText.trim()
        var messageText = originalMessageText
        
        if (messageTextOverride == null) {
            clearUserMessageDraft(chatId)
        }
        resetCurrentTurnToolInvocationCount(chatId)
        // A task's terminal signal may still be pending after loading ended; never give it this turn's reasons.
        com.ai.assistance.operit.features.orbit.OrbitChatDecision.onTurnStarted(chatId, turnOptions.turnId)
        chatRuntime.responseStream = null
        chatRuntime.streamingAiMessage = null
        chatRuntime.toolBoundarySnapshot = null
        chatRuntime.steeringBoundarySnapshot = null
        // 压缩后的自动续写是同一个任务的后半段：重启计时会让用户看到长任务被清零。
        if (!isAutoContinuation || chatRuntime.runStartedElapsed <= 0L) {
            chatRuntime.runStartedElapsed = android.os.SystemClock.elapsedRealtime()
        }
        // A continuation after compaction is the same turn and keeps who it answers.
        if (!isAutoContinuation) {
            chatRuntime.userWaiting = turnOptions.persistTurn && !turnOptions.hideUserMessage &&
                !turnOptions.deliveredByTool && !turnOptions.isSubTask
        }
        chatRuntime.inputInbox = TurnInputInbox()
        chatRuntime.canSteer = false
        chatRuntime.prepareSteeringInput = null
        chatRuntime.steeredTranscript.clear()
        updateGlobalLoadingState()
        setChatInputProcessingState(chatId, EnhancedInputProcessingState.Processing(context.getString(R.string.message_processing)))

        // 性能日志：这一轮的起点只交给本轮主请求；没用上（插件接管、出错、还没开始就取消）时结束补一行。
        val perfStart = com.ai.assistance.operit.core.chat.LlmPerfStart(
            turnOptions.perfStartMs ?: com.ai.assistance.operit.core.chat.LlmRequestPerf.now())
        val turn =
            SendTurn(
                attachments = attachments,
                chatId = chatId,
                prebuiltUserMessage = prebuiltUserMessage,
                proxySenderNameOverride = proxySenderNameOverride,
                workspacePath = workspacePath,
                workspaceEnv = workspaceEnv,
                promptFunctionType = promptFunctionType,
                roleCardId = roleCardId,
                enableThinking = enableThinking,
                enableMemoryAutoUpdate = enableMemoryAutoUpdate,
                maxTokens = maxTokens,
                tokenUsageThreshold = tokenUsageThreshold,
                replyToMessage = replyToMessage,
                isAutoContinuation = isAutoContinuation,
                enableSummary = enableSummary,
                chatModelConfigIdOverride = chatModelConfigIdOverride,
                chatModelIndexOverride = chatModelIndexOverride,
                memorySpaceIdOverride = memorySpaceIdOverride,
                suppressUserMessageInHistory = suppressUserMessageInHistory,
                isGroupOrchestrationTurn = isGroupOrchestrationTurn,
                groupParticipantNamesText = groupParticipantNamesText,
                turnOptions = turnOptions,
                chatRuntime = chatRuntime,
                composerPredictionGeneration = composerPredictionGeneration,
                originalMessageText = originalMessageText,
                messageText = messageText,
                perfStart = perfStart,
            )
        val sendJob =
            // ATOMIC: a turn stopped before its body ran still runs it, so abortBeforeSend releases the chat.
            coroutineScope.launch(Dispatchers.IO + CoroutineName("ChatSend"), start = kotlinx.coroutines.CoroutineStart.ATOMIC) {
                // Preparing the message (model settings, attachments, saving it) runs before the turn's own
                // try/finally. A failure there must still release the chat, or it stays "generating" for good.
                var sendBodyStarted = false
                try {
                    // Waits for its job to be put out first, so even a turn stopped at once never
                    // lets the chat go before then (it is put out right after this is launched).
                    starting.await()
                    if (turnOptions.turnId?.let(isTurnCancellationRequested) == true) {
                        throw kotlinx.coroutines.CancellationException("Turn ${turnOptions.turnId} was cancelled before it started")
                    }
                    turn.prepareSend()
                    try {
                        sendBodyStarted = true
                        turn.runSend()
                    } catch (e: Exception) {
                        turn.failSend(e)
                    } finally {
                        turn.finishSend()
                    }
                    turn.cancellationToPropagate?.let { throw it }
                } catch (e: Throwable) {
                    if (sendBodyStarted) throw e
                    abortBeforeSend(chatId, chatRuntime, e, turnOptions.turnId)
                    if (e is kotlinx.coroutines.CancellationException) throw e
                }
            }
        sendJob.invokeOnCompletion {
            turnOptions.replacedUserMessage?.stored?.complete(false)
            perfStart.reportIfUnused(it)
            // A stop landing while the reply is being saved skips the turn's own end signal; whoever
            // waits on this turn (an Orbit task) must still hear it ended. A turn already ended is left alone.
            turnOptions.turnId?.let { turnId ->
                onTurnTerminated(
                    if (it == null || it is kotlinx.coroutines.CancellationException) {
                        ChatTurnTerminalSignal.Cancelled(turnId = turnId, chatId = chatId)
                    } else {
                        ChatTurnTerminalSignal.Failed(turnId = turnId, chatId = chatId, error = it.message ?: it.javaClass.simpleName)
                    }
                )
            }
        }
        synchronized(chatRuntime) {
            chatRuntime.sendJob = sendJob
            if (chatRuntime.startingJob === starting) chatRuntime.startingJob = null
        }
        starting.complete(sendJob)
        if (turnOptions.turnId?.let(isTurnCancellationRequested) == true) {
            sendJob.cancel(
                kotlinx.coroutines.CancellationException(
                    "Turn ${turnOptions.turnId} was cancelled before its send job was bound"
                )
            )
        }
        return true
        } catch (e: Throwable) {
            synchronized(chatRuntime) {
                if (chatRuntime.startingJob === starting) chatRuntime.startingJob = null
                if (chatRuntime.stopsInProgress == 0) {
                    chatRuntime.isLoading.value = false
                    chatRuntime.currentTurnOptions = ChatTurnOptions()
                }
            }
            starting.complete(null)
            updateGlobalLoadingState()
            throw e
        }
    }

    /**
     * One send of [sendUserMessage]: what it was asked to send, and what its steps hand on to each
     * other (prepareSend, then runSend, failSend if that fails, and finishSend). The steps were
     * once one coroutine, which compiled to a single method too large for ART's fast interpreter
     * (727 registers), so it ran on the slow one, where both native crashes (SIGSEGV) seen in
     * background turns happened. Each step is a method of its own now, small enough for the fast
     * interpreter, which makes that path much less likely.
     */
    private class SendTurn(
        val attachments: List<AttachmentInfo>,
        val chatId: String,
        val prebuiltUserMessage: ChatMessage?,
        val proxySenderNameOverride: String?,
        val workspacePath: String?,
        val workspaceEnv: String?,
        val promptFunctionType: PromptFunctionType,
        val roleCardId: String?,
        val enableThinking: Boolean,
        val enableMemoryAutoUpdate: Boolean,
        val maxTokens: Int,
        val tokenUsageThreshold: Double,
        val replyToMessage: ChatMessage?,
        val isAutoContinuation: Boolean,
        val enableSummary: Boolean,
        val chatModelConfigIdOverride: String?,
        val chatModelIndexOverride: Int?,
        val memorySpaceIdOverride: String?,
        val suppressUserMessageInHistory: Boolean,
        val isGroupOrchestrationTurn: Boolean,
        val groupParticipantNamesText: String?,
        val turnOptions: ChatTurnOptions,
        val chatRuntime: ChatRuntime,
        val composerPredictionGeneration: String,
        val originalMessageText: String,
        val messageText: String,
        val perfStart: com.ai.assistance.operit.core.chat.LlmPerfStart,
    ) {
        val effectivePersistTurn = turnOptions.persistTurn
        val effectiveHideUserMessage = effectivePersistTurn && turnOptions.hideUserMessage
        var sendUserMessageStartTime = 0L
        lateinit var multimodalCapabilities: com.ai.assistance.operit.data.model.ModelMultimodalCapabilities
        lateinit var finalMessageContent: String
        var userMessageAdded = false
        lateinit var userMessage: ChatMessage
        lateinit var aiMessage: ChatMessage
        val activeChatId = chatId
        var serviceForTurnComplete: EnhancedAIService? = null
        var shouldNotifyTurnComplete = false
        var finalInputStateAfterSend: EnhancedInputProcessingState? = null
        var isWaifuModeEnabled = false
        var didStreamAutoRead = false
        val effectiveRoleCardId = roleCardId
        val waifuEmittedMessages = mutableListOf<ChatMessage>()
        var syncWaifuMessageMetricsHandler: (suspend (ChatMessage) -> Unit)? = null
        var requestSentAt = 0L
        var requestStartElapsed = 0L
        var firstResponseElapsed: Long? = null
        var turnInputTokens = 0
        var turnOutputTokens = 0
        var turnCachedInputTokens = 0
        var calculateNextWindowSize: (suspend () -> Int?)? = null
        var cancellationToPropagate: kotlinx.coroutines.CancellationException? = null
        var terminalFailureMessage: String? = null
        var assistantMessageTimestampForTurn: Long? = null
        var compactionGenerationForTurn: Long? = null
        var turnInPlaceCompactionChatId: String? = null
        val toolBoundaryContentSnapshot =
            AtomicReference<EnhancedAIService.ToolExecutionBoundarySnapshot?>(null)
        // Final merged content produced by the stream-collection exit. resolveFinalContent()
        // prefers the raw replay cache when no revision event exists, so the finalizer must
        // not rebuild the content from that unmerged replay after the boundary merge ran.
        val boundaryMergedContent = AtomicReference<String?>(null)
    }

    // In an Orbit chat a message the owner typed that never reached the model gets a red
    // sign to send it again, as in a messenger, instead of an error dialog.
    private fun SendTurn.marksUnsentOrbitMessage(): Boolean =
        chatId != null && userMessageAdded && firstResponseElapsed == null &&
            !effectiveHideUserMessage && !turnOptions.isSubTask && !turnOptions.deliveredByTool &&
            com.ai.assistance.operit.data.preferences.OrbitPreferences.getInstance(context)
                .snapshot.orbitForChat(chatId) != null

    private suspend fun SendTurn.prepareSend() {
        sendUserMessageStartTime = messageTimingNow()
        // 检查这是否是聊天中的第一条用户消息（忽略AI的开场白）
        // An edit replaces its own row and everything after it, so only older user messages count.
        val isFirstMessage = !hasUserMessage(chatId, turnOptions.replacedUserMessage?.timestamp)
        val titleFallback =
            if (
                effectivePersistTurn &&
                    isFirstMessage &&
                    chatId != null &&
                    !turnOptions.isSubTask
            ) {
            fallbackConversationTitle(originalMessageText, attachments).also { fallbackTitle ->
                // An edit may still be refused when it is stored; its chat keeps its title until then.
                if (turnOptions.replacedUserMessage == null) updateChatTitle(chatId, fallbackTitle)
            }
        } else {
            null
        }

        AppLogger.d(TAG, "开始处理用户消息：附件数量=${attachments.size}")

        // 图片附件始终按需读取；音频和视频是否直传由当前模型的独立能力决定。
        val chatConfigMapping =
            functionalConfigManager.getConfigMappingForFunction(FunctionType.CHAT)
        val overrideConfigId = chatModelConfigIdOverride?.takeIf { it.isNotBlank() }
        val configId = overrideConfigId ?: chatConfigMapping.configId
        val modelIndex =
            if (overrideConfigId != null) {
                chatModelIndexOverride ?: 0
            } else {
                chatConfigMapping.modelIndex
            }
        val loadModelConfigStartTime = messageTimingNow()
        val currentModelConfig = modelConfigManager.getModelConfigFlow(configId).first()
        multimodalCapabilities =
            currentModelConfig.multimodalCapabilitiesForModel(modelIndex)
        AppLogger.d(
            TAG,
            "图片附件按需读取，当前模型多模态能力: $multimodalCapabilities (配置ID: $configId, 模型索引: $modelIndex)"
        )
        logMessageTiming(
            stage = "delegate.loadModelConfig",
            startTimeMs = loadModelConfigStartTime,
            details = "chatId=$chatId, configId=$configId"
        )

        // 1. 使用 AIMessageManager 构建最终消息
        val buildUserMessageStartTime = messageTimingNow()
        finalMessageContent = prebuiltUserMessage?.content ?: AIMessageManager.buildUserMessageContent(
            context = context,
            messageText = messageText,
            proxySenderName = proxySenderNameOverride,
            attachments = attachments,
            workspacePath = workspacePath,
            workspaceEnv = workspaceEnv,
            replyToMessage = replyToMessage,
            enableDirectAudioProcessing = multimodalCapabilities.audio,
            enableDirectVideoProcessing = multimodalCapabilities.video,
            chatId = chatId,
            roleCardId = roleCardId,
            isSubTask = turnOptions.isSubTask,
            promptHooksEnabled = turnOptions.promptHooksEnabled,
        )
        logMessageTiming(
            stage = "delegate.buildUserMessageContent",
            startTimeMs = buildUserMessageStartTime,
            details = "chatId=$chatId, attachments=${attachments.size}, finalLength=${finalMessageContent.length}"
        )

        // 自动继续且原本消息为空时，不添加到聊天历史（虽然会发送"继续"给AI）
        // 群组编排模式下，空消息也不添加到聊天历史
        val shouldAddUserMessageToChat =
            effectivePersistTurn &&
            !suppressUserMessageInHistory &&
            !(isAutoContinuation &&
                    originalMessageText.isBlank() &&
                    attachments.isEmpty()) &&
            !(isGroupOrchestrationTurn &&
                    originalMessageText.isBlank() &&
                    attachments.isEmpty())
        val userMessageTimestamp = turnOptions.userMessageTimestamp ?: ChatMessageTimestampAllocator.next()
        userMessage = ChatMessage(
            sender = "user",
            content = finalMessageContent,
            timestamp = userMessageTimestamp,
            roleName =
                resolveTranscriptRoleName(
                    override = turnOptions.userRoleNameOverride,
                    fallback = context.getString(R.string.message_role_user),
                ),
            completedAt = if (turnOptions.goesOnWithTask) userMessageTimestamp else 0L,
            displayMode = turnOptions.userTurnDisplayMode(hidden = effectiveHideUserMessage)
        )

        if (shouldAddUserMessageToChat && chatId != null) {
            // 等待消息添加到聊天历史完成，确保getChatHistory()包含新消息
            val addUserMessageStartTime = messageTimingNow()
            val edit = turnOptions.replacedUserMessage
            if (edit == null) addMessageToChat(chatId, userMessage)
            else check(replaceEditedUserMessage(chatId, edit, userMessage)) { "The edited message has changed" }
            userMessageAdded = true
            // A message sent again is saved under its own time: it is on its way now.
            com.ai.assistance.operit.core.chat.ChatSendFailures.clear(context, chatId, userMessage.timestamp)
            // Sent again: the new copy is saved as the latest message, so the old one goes.
            turnOptions.resendsMessageTimestamp?.let { old ->
                removeResentOriginal(chatId, old)
                com.ai.assistance.operit.core.chat.ChatSendFailures.clear(context, chatId, old)
            }
            logMessageTiming(
                stage = "delegate.addUserMessageToChat",
                startTimeMs = addUserMessageStartTime,
                details = "chatId=$chatId, contentLength=${userMessage.content.length}"
            )
            titleFallback?.let { fallbackTitle ->
                if (edit != null) updateChatTitle(chatId, fallbackTitle)
                launchConversationTitleGeneration(
                    chatId = chatId,
                    userText = originalMessageText,
                    attachments = attachments,
                    fallbackTitle = fallbackTitle
                )
            }
        }
    }

    private suspend fun SendTurn.runSend() {
        // if (!NetworkUtils.isNetworkAvailable(context)) {
        //     withContext(Dispatchers.Main) { showErrorMessage("网络连接不可用") }
        //     _isLoading.value = false
        //     setChatInputProcessingState(activeChatId, EnhancedInputProcessingState.Idle)
        //     return@launch
        // }

        val acquireServiceStartTime = messageTimingNow()
        val chatScopedService = EnhancedAIService.getChatInstance(context, activeChatId)
        val service =
            (chatScopedService
                ?: getEnhancedAiService())
                ?: run {
                    withContext(Dispatchers.Main) { showErrorMessage(context.getString(R.string.message_ai_service_not_initialized)) }
                    synchronized(chatRuntime) { if (chatRuntime.stopsInProgress == 0) chatRuntime.isLoading.value = false }
                    updateGlobalLoadingState()
                    setChatInputProcessingState(activeChatId, EnhancedInputProcessingState.Idle)
                    return
                }
        logMessageTiming(
            stage = "delegate.acquireService",
            startTimeMs = acquireServiceStartTime,
            details = "chatId=$activeChatId, reusedChatInstance=${chatScopedService != null}"
        )
        serviceForTurnComplete = service

        // 清除上一次可能残留的 Error 状态，避免 StateFlow 重放导致新一轮发送立即再次触发弹窗
        service.setInputProcessingState(EnhancedInputProcessingState.Processing(context.getString(R.string.message_processing)))

        // 监听此 chat 对应的 EnhancedAIService 状态，映射到 per-chat state
        chatRuntime.stateCollectionJob?.cancel()
        chatRuntime.stateCollectionJob =
            coroutineScope.launch {
                var lastErrorMessage: String? = null
                service.inputProcessingState.collect { state ->
                    // An agent changing phases must not clear the foreground chat's progress bar.
                    setChatInputProcessingState(activeChatId, state, clearToolProgress = !turnOptions.isCollaborationAgent)

                    if (state is EnhancedInputProcessingState.Error) {
                        val msg = state.message
                        if (state.unreachable && marksUnsentOrbitMessage()) {
                            lastErrorMessage = msg
                            activeChatId?.let {
                                com.ai.assistance.operit.core.chat.ChatSendFailures
                                    .mark(context, it, userMessage.timestamp)
                            }
                        } else if (msg != lastErrorMessage) {
                            lastErrorMessage = msg
                            withContext(Dispatchers.Main) {
                                showErrorMessage(msg)
                            }
                        }
                    } else {
                        lastErrorMessage = null
                    }
                }
            }

        val responseStartTime = messageTimingNow()

        val userPreferencesManager = UserPreferencesManager.getInstance(context)

        // 获取角色信息用于通知
        val loadRoleInfoStartTime = messageTimingNow()
        val (characterName, avatarUri) =
            effectiveRoleCardId?.let { cardId ->
                try {
                    val roleCard =
                        characterCardManager.getCharacterCardFlow(cardId).first()
                    val avatar =
                        userPreferencesManager
                            .getAiAvatarForCharacterCardFlow(roleCard.id)
                            .first()
                    Pair(roleCard.name, avatar)
                } catch (e: Exception) {
                    AppLogger.e(TAG, "获取角色信息失败: ${e.message}", e)
                    Pair(null, null)
                }
            } ?: Pair(null, null)
        val orbitOfChat = com.ai.assistance.operit.data.preferences.OrbitPreferences
            .getInstance(context)
            .current()
            .orbitForChat(activeChatId)
        val currentRoleName =
            resolveTranscriptRoleName(
                // An Orbit signs its replies with the name it chose for itself.
                override =
                    turnOptions.assistantRoleNameOverride
                        ?: orbitOfChat?.name?.takeIf { it.isNotBlank() },
                fallback = characterName ?: "Operit",
            )
        logMessageTiming(
            stage = "delegate.loadRoleInfo",
            startTimeMs = loadRoleInfoStartTime,
            details = "chatId=$activeChatId, roleCardId=$effectiveRoleCardId, roleName=$currentRoleName"
        )
        calculateNextWindowSize = {
            runCatching {
                AIMessageManager.calculateStableContextWindow(
                    enhancedAiService = service,
                    chatId = activeChatId,
                    messageContent = "",
                    // The estimate keeps only what follows the subagent's latest checkpoint, so only that is read.
                    chatHistory = getRuntimeChatHistory(
                        activeChatId,
                        com.ai.assistance.operit.core.agent.collaboration.CollaborationCoordinator
                            .getInstance(context).agentIndex(activeChatId)?.historyCutoff,
                    ),
                    workspacePath = workspacePath,
                    workspaceEnv = workspaceEnv,
                    promptFunctionType = promptFunctionType,
                    roleCardId = effectiveRoleCardId,
                    currentRoleName = currentRoleName,
                    splitHistoryByRole = true,
                    groupOrchestrationMode = isGroupOrchestrationTurn,
                    groupParticipantNamesText = groupParticipantNamesText,
                    chatModelConfigIdOverride = chatModelConfigIdOverride,
                    chatModelIndexOverride = chatModelIndexOverride,
                    memorySpaceIdOverride = memorySpaceIdOverride,
                    publishEstimate = false
                )
            }.onFailure {
                AppLogger.w(TAG, "回合结束后重算上下文窗口失败", it)
            }.getOrNull()
        }

        val loadChatHistoryStartTime = messageTimingNow()
        // A message sent again is sent once: its old copy is already gone, kept out here too.
        // A subagent's turn sends only what follows its checkpoint (filtered again below), so the
        // rows the checkpoint replaced are not read at all. A group turn keeps its own filtering.
        val chatHistory = getRuntimeChatHistory(
            activeChatId,
            turnOptions.collaborationHistoryCutoff.takeUnless { isGroupOrchestrationTurn },
        ).let { history ->
            turnOptions.resendsMessageTimestamp?.let { old -> history.filterNot { it.timestamp == old } }
                ?: history
        }
        logMessageTiming(
            stage = "delegate.loadChatHistory",
            startTimeMs = loadChatHistoryStartTime,
            details = "chatId=$activeChatId, size=${chatHistory.size}"
        )

        // 关闭总结时仍保留真实 limits，避免下游插件收到 0/Infinity 这类无效 JSON 值。
        val effectiveMaxTokens = maxTokens
        val effectiveEnableSummary = enableSummary && effectivePersistTurn
        // An Orbit turn that cannot run the normal summary (a hidden notice, or a chat that is
        // not on screen) compacts its context in place and goes on, so a long-running Orbit
        // chat never outgrows the model's window while the user is away.
        if (orbitOfChat != null && !effectiveEnableSummary && effectivePersistTurn &&
            !turnOptions.isCollaborationAgent && activeChatId != null &&
            !com.ai.assistance.operit.api.chat.enhance.InPlaceCompaction.contains(activeChatId)
        ) {
            com.ai.assistance.operit.api.chat.enhance.InPlaceCompaction.register(activeChatId, keepsLatestUserTurn = true)
            turnInPlaceCompactionChatId = activeChatId
        }
        val effectiveTokenUsageThreshold =
            if (effectiveEnableSummary || turnOptions.isCollaborationAgent ||
                // Background reading runs compact themselves in place instead of stopping.
                com.ai.assistance.operit.api.chat.enhance.InPlaceCompaction.contains(activeChatId)
            ) tokenUsageThreshold else Double.MAX_VALUE
        val effectiveOnTokenLimitExceeded = if (effectiveEnableSummary) {
            suspend {
                onTokenLimitExceeded(
                    activeChatId,
                    effectiveRoleCardId,
                    isGroupOrchestrationTurn,
                    groupParticipantNamesText
                )
            }
        } else {
            null
        }

        // 2. 使用 AIMessageManager 发送消息
        // 群组编排模式下，只有当消息内容不为空时才添加 [From user] 前缀
        val requestMessageContent =
            if (isGroupOrchestrationTurn &&
                finalMessageContent.trimStart().isNotEmpty() &&
                !finalMessageContent.trimStart().startsWith("[From user]")
            ) {
                "[From user]\n$finalMessageContent"
            } else {
                finalMessageContent
            }

        requestSentAt = System.currentTimeMillis()
        requestStartElapsed = messageTimingNow()
        chatRuntime.requestSentAt = requestSentAt
        chatRuntime.requestStartElapsed = requestStartElapsed
        chatRuntime.firstResponseElapsed = null
        if (userMessageAdded && chatId != null) {
            userMessage = userMessage.copy(sentAt = requestSentAt)
            addMessageToChat(chatId, userMessage)
        }

        val prepareResponseStreamStartTime = messageTimingNow()
        val aiMessageTimestamp = ChatMessageTimestampAllocator.next()
        assistantMessageTimestampForTurn = aiMessageTimestamp
        // The previous turn's request no longer ends this chat, even if this turn fails.
        if (chatId != null) {
            compactionGenerationForTurn =
                com.ai.assistance.operit.api.chat.compaction.CompactionSnapshots.begin(chatId)
        }
        val toolBoundaryMessageReady = CompletableDeferred<ChatMessage?>()
        coroutineContext[Job]?.invokeOnCompletion {
            toolBoundaryMessageReady.complete(null)
        }
        val responseStream = try {
            AIMessageManager.sendMessage(
            enhancedAiService = service,
            chatId = activeChatId,
            messageContent = requestMessageContent,
            // 仅在群组编排中去掉当前用户消息，避免重复拼接。
            chatHistory = if (isGroupOrchestrationTurn && (userMessageAdded || prebuiltUserMessage != null)) {
                // The orchestrator already persisted this turn. Remove only that message;
                // concurrent history updates may have appended other messages after it.
                val sentTimestamp = prebuiltUserMessage?.timestamp ?: userMessage.timestamp
                chatHistory.filterNot { it.sender == "user" && it.timestamp == sentTimestamp }
            } else {
                turnOptions.collaborationHistoryCutoff?.let { cutoff ->
                    chatHistory.filter { it.timestamp > cutoff }
                } ?: chatHistory
            },
            workspacePath = workspacePath,
            workspaceEnv = workspaceEnv,
            promptFunctionType = promptFunctionType,
            functionType = turnOptions.functionType,
            providerSessionId = turnOptions.providerSessionId,
            enableThinking = enableThinking,
            enableMemoryAutoUpdate = enableMemoryAutoUpdate,
            maxTokens = effectiveMaxTokens,
            tokenUsageThreshold = effectiveTokenUsageThreshold,
            onNonFatalError = { error ->
                _nonFatalErrorEvent.emit(error)
            },
            onTokenLimitExceeded = effectiveOnTokenLimitExceeded,
            // Everything this turn adds starts at its user message, or at its reply when it has none.
            // An Orbit chat compacting in the background gets one too, so its summary is saved in the
            // chat and the next wake-up starts from it instead of the whole history.
            turnCompactor = if ((effectiveOnTokenLimitExceeded != null || turnInPlaceCompactionChatId == activeChatId) &&
                activeChatId != null &&
                !isGroupOrchestrationTurn && !turnOptions.isCollaborationAgent
            ) {
                turnCompactorFor(activeChatId, if (userMessageAdded) userMessage.timestamp else aiMessageTimestamp)
            } else {
                null
            },
            characterName = characterName,
            avatarUri = avatarUri,
            roleCardId = effectiveRoleCardId,
            currentRoleName = currentRoleName,
            // An Orbit chat has one companion whose name can change; every reply in it is its own,
            // so replies signed with an earlier name must not be read back as someone else's.
            splitHistoryByRole = orbitOfChat == null,
            groupOrchestrationMode = isGroupOrchestrationTurn,
            groupParticipantNamesText = groupParticipantNamesText,
            proxySenderName = proxySenderNameOverride,
            onToolInvocation = { toolName ->
                recordCurrentTurnToolInvocation(chatId, toolName)
            },
            onToolExecutionBoundary = boundary@ { boundarySnapshot ->
                val snapshotMessage = toolBoundaryMessageReady.await() ?: return@boundary
                val targetChatId = chatId ?: return@boundary
                chatRuntime.transcriptMutex.withLock {
                    toolBoundaryContentSnapshot.set(boundarySnapshot)
                    chatRuntime.toolBoundarySnapshot = boundarySnapshot
                    chatRuntime.steeredTranscript.project(
                        snapshotMessage.copy(content = boundarySnapshot.displayContent.toString()),
                    ).forEach { addMessageToChat(targetChatId, it) }
                }
            },
            turnInputInbox = chatRuntime.inputInbox,
            // Wake notices, reactions and other delivered turns are not the user speaking.
            userTurn = !turnOptions.deliveredByTool && !turnOptions.isSubTask,
            onTurnInput = { texts, boundary ->
                val snapshotMessage = requireNotNull(toolBoundaryMessageReady.await())
                chatRuntime.transcriptMutex.withLock {
                    toolBoundaryContentSnapshot.set(boundary)
                    chatRuntime.toolBoundarySnapshot = boundary
                    chatRuntime.steeringBoundarySnapshot = boundary
                    chatRuntime.steeredTranscript.project(snapshotMessage.copy(
                        content = boundary.displayContent.toString(), contentStream = null,
                        displayMode = ChatMessageDisplayMode.ASSISTANT_INTERMEDIATE,
                    )).forEach { row -> sentAsMessages(chatId, row).forEach { addMessageToChat(chatId, it) } }
                    texts.forEach { input ->
                        val row = ChatMessage(
                            sender = "user", content = input.text,
                            roleName = input.agentPath ?: context.getString(R.string.message_role_user),
                            displayMode = when {
                                input.agentPath == null -> ChatMessageDisplayMode.NORMAL
                                input.startsAgentTurn -> ChatMessageDisplayMode.COLLABORATION_TASK
                                else -> ChatMessageDisplayMode.COLLABORATION_EVENT
                            },
                            // The row is ordered when the model takes it; for a user row,
                            // completedAt keeps when the user sent it. (sentAt stays empty:
                            // that is what marks a message slipped into a running reply.)
                            completedAt = input.sentAt,
                        )
                        // The sender's stand-in bubble steps aside once this row is shown.
                        input.saved(row.timestamp)
                        addMessageToChat(chatId, row)
                    }
                    val nextAssistantTimestamp = ChatMessageTimestampAllocator.next()
                    chatRuntime.steeredTranscript.add(
                        boundary.displayContent.toString(), nextAssistantTimestamp,
                        snapshotMessage.timestamp,
                    )
                    nextAssistantTimestamp.toString()
                }
            },
            notifyReplyOverride = turnOptions.notifyReply,
            chatModelConfigIdOverride = chatModelConfigIdOverride,
            chatModelIndexOverride = chatModelIndexOverride,
            chatReasoningLevelOverride = turnOptions.chatReasoningLevel,
            memorySpaceIdOverride = memorySpaceIdOverride,
            toolTimingScopeId = aiMessageTimestamp.toString(),
            disableWarning = turnOptions.disableWarning,
            isSubTask = turnOptions.isSubTask,
            toolsEnabled = turnOptions.toolsEnabled,
            isolatedToolPrompts = turnOptions.isolatedToolPrompts,
            terminalToolNames = turnOptions.terminalToolNames,
            promptHooksEnabled = turnOptions.promptHooksEnabled,
            systemPromptOverride = turnOptions.systemPromptOverride,
            collaborationHistory = turnOptions.collaborationHistory,
            collaborationInput = turnOptions.isCollaborationAgent,
            perfStart = perfStart,
        )
        } catch (error: Throwable) {
            toolBoundaryMessageReady.complete(null)
            throw error
        }
        logMessageTiming(
            stage = "delegate.prepareResponseStream",
            startTimeMs = prepareResponseStreamStartTime,
            details = "chatId=$activeChatId, requestLength=${requestMessageContent.length}, history=${chatHistory.size}"
        )

        // AIMessageManager 已返回可重放的共享流，这里直接复用，避免在 viewModelScope 上再包一层。
        val sharedCharStream = responseStream

        // 更新当前响应流，使其可以被其他组件（如悬浮窗）访问
        chatRuntime.responseStream = sharedCharStream

        // 获取当前使用的provider和model信息
        val loadProviderModelStartTime = messageTimingNow()
        val (provider, modelName) = try {
            service.getDisplayProviderAndModelForFunction(
                functionType = turnOptions.functionType,
                chatModelConfigIdOverride = chatModelConfigIdOverride,
                chatModelIndexOverride = chatModelIndexOverride
            )
        } catch (e: Exception) {
            AppLogger.e(TAG, "获取provider和model信息失败: ${e.message}", e)
            Pair("", "")
        }
        logMessageTiming(
            stage = "delegate.loadProviderModel",
            startTimeMs = loadProviderModelStartTime,
            details = "chatId=$activeChatId, provider=$provider, model=$modelName"
        )

        aiMessage = ChatMessage(
            sender = "ai",
            contentStream = sharedCharStream,
            timestamp = aiMessageTimestamp,
            roleName = currentRoleName,
            provider = provider,
            modelName = modelName,
            sentAt = requestSentAt
        )
        chatRuntime.streamingAiMessage = aiMessage
        AppLogger.d(
            TAG,
            "创建带流的AI消息, stream is null: ${aiMessage.contentStream == null}, timestamp: ${aiMessage.timestamp}"
        )

        // 检查是否启用waifu模式来决定是否显示流式过程
        val waifuPreferences = WaifuPreferences.getInstance(context)
        // The main app's waifu mode (split sentences, typing delay, emotion stickers) is not an Orbit's.
        isWaifuModeEnabled = waifuPreferences.enableWaifuModeFlow.first() &&
            runCatching { com.ai.assistance.operit.features.orbit.OrbitMemoryScope.owner(context, chatId) }
                .getOrNull() == null
        val collaborationEnabled =
            com.ai.assistance.operit.core.agent.collaboration.CollaborationToolPolicy
                .visibility(context, chatId, turnOptions.isSubTask)["spawn_agent"] == true
        chatRuntime.prepareSteeringInput = { text, inputAttachments, reply ->
            AIMessageManager.buildUserMessageContent(
                context = context, messageText = text, attachments = inputAttachments,
                workspacePath = workspacePath, workspaceEnv = workspaceEnv,
                replyToMessage = reply,
                enableDirectAudioProcessing = multimodalCapabilities.audio,
                enableDirectVideoProcessing = multimodalCapabilities.video,
                chatId = chatId, roleCardId = roleCardId,
                isSubTask = turnOptions.isSubTask, promptHooksEnabled = turnOptions.promptHooksEnabled,
            )
        }
        chatRuntime.canSteer = effectivePersistTurn && (!isWaifuModeEnabled || collaborationEnabled) &&
            (!turnOptions.isSubTask || turnOptions.isCollaborationAgent) && !isGroupOrchestrationTurn
        if (chatRuntime.canSteer) {
            com.ai.assistance.operit.core.agent.collaboration.CollaborationCoordinator
                .getInstance(context).deliverPending(chatId)
        }
        toolBoundaryMessageReady.complete(
            aiMessage.takeIf {
                effectivePersistTurn && chatId != null && (!isWaifuModeEnabled || collaborationEnabled)
            }
        )
        val waifuCharDelay = waifuPreferences.waifuCharDelayFlow.first()
        val waifuRemovePunctuation =
            if (isWaifuModeEnabled) {
                waifuPreferences.waifuRemovePunctuationFlow.first()
            } else {
                false
            }

        suspend fun emitWaifuSegment(segment: String) {
            if (segment.isBlank()) return

            val interrupt = waifuEmittedMessages.isEmpty()
            val segmentMessage =
                ChatMessage(
                    sender = "ai",
                    content = segment,
                    contentStream = null,
                    timestamp = ChatMessageTimestampAllocator.next(),
                    roleName = currentRoleName,
                    provider = provider,
                    modelName = modelName,
                    sentAt = requestSentAt
                )

            withContext(Dispatchers.Main) {
                waifuEmittedMessages += segmentMessage
                if (effectivePersistTurn && chatId != null) {
                    addMessageToChat(chatId, segmentMessage)
                }
                if (effectivePersistTurn && !com.ai.assistance.operit.ui.permissions.UnattendedChats.contains(chatId) && getIsAutoReadEnabled()) {
                    didStreamAutoRead = true
                    AppLogger.d(
                        TAG,
                        "autoRead[waifuStream] interrupt=$interrupt len=${segment.length} preview=\"${speechPreview(segment)}\""
                    )
                    speakMessageHandler(segment, interrupt, chatId)
                }
                tryEmitScrollToBottomThrottled(chatId)
            }
        }

        suspend fun syncWaifuMessageMetrics(sourceMessage: ChatMessage) {
            if (!effectivePersistTurn || chatId == null || waifuEmittedMessages.isEmpty()) return

            withContext(Dispatchers.Main) {
                waifuEmittedMessages.indices.forEach { index ->
                    val updatedMessage =
                        waifuEmittedMessages[index].copy(
                            inputTokens = sourceMessage.inputTokens,
                            outputTokens = sourceMessage.outputTokens,
                            cachedInputTokens = sourceMessage.cachedInputTokens,
                            sentAt = sourceMessage.sentAt,
                            outputDurationMs = sourceMessage.outputDurationMs,
                            waitDurationMs = sourceMessage.waitDurationMs,
                            completedAt = sourceMessage.completedAt,
                        )
                    waifuEmittedMessages[index] = updatedMessage
                    addMessageToChat(chatId, updatedMessage)
                }
            }
        }
        syncWaifuMessageMetricsHandler = { sourceMessage ->
            syncWaifuMessageMetrics(sourceMessage)
        }

        // 只有在非waifu模式下才添加初始的AI消息
        if (!isWaifuModeEnabled) {
            withContext(Dispatchers.Main) {
                if (effectivePersistTurn && chatId != null) {
                    val initialContent =
                        preferToolBoundarySnapshot(
                            toolBoundaryContentSnapshot.get(),
                            aiMessage.content,
                        )
                    aiMessage.content = initialContent
                    persistAssistantMessage(chatId, aiMessage.copy(content = initialContent))
                }
            }
        }

        // 启动一个独立的协程来收集流内容并持续更新数据库
        val streamCollectionResult = CompletableDeferred<Throwable?>()
        // A failed trailing save, reported once the collector has finished its own ending.
        val trailingSaveFailure = java.util.concurrent.atomic.AtomicReference<Throwable?>(null)
        chatRuntime.streamCollectionJob =
            coroutineScope.launch(Dispatchers.IO + CoroutineName("ChatStreamPersistence")) {
                try {
                    var hasLoggedFirstChunk = false
                    val lastStreamingPersistAt = java.util.concurrent.atomic.AtomicLong(0L)
                    val revisionTracker = TextStreamRevisionTracker()
                    // The trailing save below reads the reply from another coroutine.
                    val revisionLock = Any()
                    // Guarded by revisionLock: how often the reply changed, which change the
                    // record holds, and whether the trailing save is running.
                    var appendedVersion = 0L
                    var savedVersion = 0L
                    var trailingRunning = false
                    // Set once the reply is ending; no saver starts after it, and none clears it.
                    var trailingClosed = false
                    var trailingPersistJob: Job? = null
                    val collectorJob = coroutineContext[Job]
                    var processedRevisionEventCount = 0
                    var processedReplayCharCount = 0
                    val autoReadBuffer = StringBuilder()
                    var isFirstAutoReadSegment = true
                    val autoReadStream =
                        if (!isWaifuModeEnabled) {
                            WaifuMessageProcessor.streamTtsText(sharedCharStream)
                        } else {
                            null
                        }
                    val revisableStream = sharedCharStream as? TextStreamEventCarrier

                    fun flushAutoReadSegment(segment: String, interrupt: Boolean) {
                        val trimmed = segment.trim()
                        if (trimmed.isNotEmpty()) {
                            didStreamAutoRead = true
                            AppLogger.d(
                                TAG,
                                "autoRead[flush] interrupt=$interrupt didStreamAutoRead=$didStreamAutoRead len=${trimmed.length} preview=\"${speechPreview(trimmed)}\""
                            )
                            speakMessageHandler(trimmed, interrupt, chatId)
                        } else if (segment.isNotEmpty()) {
                            AppLogger.d(
                                TAG,
                                "autoRead[flush.skipBlank] rawLen=${segment.length}"
                            )
                        }
                    }

                    fun tryFlushAutoRead() {
                        // A turn that never enters the chat is not read aloud either.
                        if (!effectivePersistTurn || com.ai.assistance.operit.ui.permissions.UnattendedChats.contains(chatId) || !getIsAutoReadEnabled()) return
                        if (isWaifuModeEnabled) return
                        while (true) {
                            val bufferBefore = autoReadBuffer.length
                            val cutIdx = TtsSegmenter.nextSegmentEnd(autoReadBuffer)
                            if (cutIdx < 0) return

                            val seg = autoReadBuffer.substring(0, cutIdx)
                            autoReadBuffer.delete(0, cutIdx)
                            AppLogger.d(
                                TAG,
                                "autoRead[cut] cutIdx=$cutIdx bufferBefore=$bufferBefore bufferAfter=${autoReadBuffer.length} firstSegment=$isFirstAutoReadSegment rawLen=${seg.length} preview=\"${speechPreview(seg)}\""
                            )

                            flushAutoReadSegment(seg, interrupt = isFirstAutoReadSegment)
                            isFirstAutoReadSegment = false
                        }
                    }

                    fun claimStreamingSnapshot(): Boolean {
                        if (!effectivePersistTurn || isWaifuModeEnabled || chatId == null) return false
                        while (true) {
                            val last = lastStreamingPersistAt.get()
                            val now = messageTimingNow()
                            if (now - last < STREAM_PERSIST_INTERVAL_MS) return false
                            if (lastStreamingPersistAt.compareAndSet(last, now)) return true
                        }
                    }

                    /** The reply as it is now, marked as the version the record will hold. */
                    fun readForSave(): String = synchronized(revisionLock) {
                        savedVersion = appendedVersion
                        revisionTracker.currentContent().toString()
                    }

                    suspend fun persistStreamingSnapshotLocked(contentSnapshot: String) {
                        val targetChatId = chatId ?: return
                        val current = preferToolBoundarySnapshot(
                            toolBoundaryContentSnapshot.get(), contentSnapshot,
                        )
                        aiMessage.content = current
                        chatRuntime.steeredTranscript.project(aiMessage.copy(content = current))
                            .forEach { addMessageToChat(targetChatId, it) }
                    }

                    /** Saves the reply as it is now; read under the lock, so a save never puts back older text. */
                    suspend fun persistStreamingSnapshot() {
                        chatRuntime.transcriptMutex.withLock {
                            persistStreamingSnapshotLocked(readForSave())
                        }
                    }

                    /**
                     * A change that came too soon after the last save is saved a moment later, and
                     * again until the record holds the newest text. Without this, a tool's result
                     * (several quick chunks) reached the record only when the model wrote again, so
                     * pages reading the record missed it until then. One saver runs at a time.
                     */
                    fun scheduleTrailingSnapshot() {
                        if (!effectivePersistTurn || isWaifuModeEnabled || chatId == null) return
                        synchronized(revisionLock) {
                            if (trailingClosed || trailingRunning) return
                            trailingRunning = true
                        }
                        trailingPersistJob = launch {
                            try {
                                while (true) {
                                    // Stops only when nothing is left unsaved, decided with the
                                    // lock held so a change made meanwhile starts a new saver.
                                    val pending = synchronized(revisionLock) {
                                        (savedVersion < appendedVersion).also { if (!it) trailingRunning = false }
                                    }
                                    if (!pending) break
                                    val wait = lastStreamingPersistAt.get() + STREAM_PERSIST_INTERVAL_MS - messageTimingNow()
                                    if (wait > 0) {
                                        kotlinx.coroutines.delay(wait)
                                        continue
                                    }
                                    if (claimStreamingSnapshot()) persistStreamingSnapshot()
                                }
                            } catch (e: kotlinx.coroutines.CancellationException) {
                                throw e
                            } catch (e: Exception) {
                                // Fails the reply the way a save in the collector does, after the
                                // collector has wrapped up (see its catch below).
                                trailingSaveFailure.compareAndSet(null, e)
                                collectorJob?.cancel()
                            }
                        }
                    }

                    suspend fun drainRevisionEvents() {
                        val events = revisableStream?.eventChannel
                            ?.replayAfter(processedRevisionEventCount).orEmpty()
                        for (event in events) {
                            if (event.replayCharCount?.let { it > processedReplayCharCount } == true) {
                                break
                            }
                            processedRevisionEventCount++
                            when (event.eventType) {
                                TextStreamEventType.SAVEPOINT -> {
                                    synchronized(revisionLock) { revisionTracker.savepoint(event.id) }
                                    if (chatRuntime.steeringBoundarySnapshot != null && event.id.startsWith("sampling_")) {
                                        chatRuntime.transcriptMutex.withLock {
                                            val replay = synchronized(revisionLock) { revisionTracker.currentContent().toString() }
                                            samplingPrefix(
                                                replay, toolBoundaryContentSnapshot.get(),
                                                chatRuntime.steeringBoundarySnapshot, processedRevisionEventCount,
                                            )?.let { chatRuntime.steeredTranscript.samplingStarted(event.id, it) }
                                        }
                                    }
                                }

                                TextStreamEventType.ROLLBACK -> {
                                    // Provider rollback applies to the new response, not
                                    // the already persisted pre-steer assistant prefix.
                                    val snapshot =
                                        synchronized(revisionLock) {
                                            revisionTracker.rollback(event.id)?.toString()?.also { appendedVersion++ }
                                        }
                                            ?: continue
                                    chatRuntime.transcriptMutex.withLock {
                                        // The producer may already have published a boundary
                                        // that includes this delayed rollback event.
                                        val sealedBoundary = boundaryAfterRollback(
                                            toolBoundaryContentSnapshot.get(),
                                            chatRuntime.steeringBoundarySnapshot,
                                            processedRevisionEventCount,
                                        )
                                        toolBoundaryContentSnapshot.set(sealedBoundary)
                                        chatRuntime.toolBoundarySnapshot = sealedBoundary
                                        aiMessage.content = snapshot
                                        if (claimStreamingSnapshot()) {
                                            // Only this coroutine changes the reply, so this is the snapshot.
                                            persistStreamingSnapshotLocked(readForSave())
                                        } else {
                                            scheduleTrailingSnapshot()
                                        }
                                    }
                                    if (!isWaifuModeEnabled) {
                                        tryEmitScrollToBottomThrottled(chatId)
                                    }
                                }
                            }
                        }
                    }

                    val autoReadJob =
                        autoReadStream?.let { stream ->
                            launch {
                                try {
                                    stream.collect { char ->
                                        autoReadBuffer.append(char)
                                        tryFlushAutoRead()
                                    }
                                } catch (e: kotlinx.coroutines.CancellationException) {
                                    throw e
                                } catch (e: Exception) {
                                    // The primary collector reports the turn failure.
                                    AppLogger.d(TAG, "自动朗读流结束: ${e.message}")
                                }
                            }
                        }
                    val waifuSegmentsJob =
                        if (isWaifuModeEnabled) {
                            launch {
                                try {
                                    WaifuMessageProcessor.streamSegmentsWithTypingQueue(
                                        sourceStream = sharedCharStream,
                                        removePunctuation = waifuRemovePunctuation,
                                        charDelayMs = waifuCharDelay
                                    ).collect { segment ->
                                        emitWaifuSegment(segment)
                                    }
                                } catch (e: kotlinx.coroutines.CancellationException) {
                                    throw e
                                } catch (e: Exception) {
                                    AppLogger.d(TAG, "Waifu 展示流结束: ${e.message}")
                                }
                            }
                        } else {
                            null
                        }

                    try {
                        sharedCharStream.collect { chunk ->
                            drainRevisionEvents()
                            if (!hasLoggedFirstChunk) {
                                hasLoggedFirstChunk = true
                                if (firstResponseElapsed == null) {
                                    firstResponseElapsed = messageTimingNow()
                                    chatRuntime.firstResponseElapsed = firstResponseElapsed
                                    // The model got this chat's history, earlier unsent messages included.
                                    activeChatId?.let {
                                        com.ai.assistance.operit.core.chat.ChatSendFailures.clearChat(context, it)
                                    }
                                }
                                logMessageTiming(
                                    stage = "delegate.firstResponseChunk",
                                    startTimeMs = responseStartTime,
                                    details = "chatId=$activeChatId, firstChunkLength=${chunk.length}"
                                )
                            }
                            synchronized(revisionLock) {
                                revisionTracker.append(chunk)
                                appendedVersion++
                            }
                            processedReplayCharCount += chunk.length
                            if (claimStreamingSnapshot()) {
                                persistStreamingSnapshot()
                            } else {
                                scheduleTrailingSnapshot()
                            }
                            if (!isWaifuModeEnabled) {
                                tryEmitScrollToBottomThrottled(chatId)
                            }
                        }
                    } finally {
                        // The reply is saved whole when it ends; a pending partial save is not
                        // needed, and none may start now (it could land after the final one).
                        synchronized(revisionLock) { trailingClosed = true }
                        trailingPersistJob?.cancel()
                        kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                            trailingPersistJob?.join()
                        }
                        drainRevisionEvents()
                        // The finalizer uses aiMessage.content when revision events exist,
                        // so publish one immutable snapshot on every collection exit.
                        val replaySnapshot = revisionTracker.currentContent().toString()
                        val mergedContent =
                            preferToolBoundarySnapshot(
                                toolBoundaryContentSnapshot.get(),
                                replaySnapshot,
                            )
                        aiMessage.content = mergedContent
                        // The boundary merge is not idempotent: reapplying it against the
                        // already-merged content would duplicate the boundary region (the
                        // tail of the last tool call) whenever the round-manager display
                        // content is longer than the emitted replay prefix. Record the
                        // merged result and drop the raw snapshot so the finalizer keeps
                        // exactly this content instead of re-merging or falling back to
                        // the unmerged replay cache.
                        boundaryMergedContent.set(mergedContent)
                        toolBoundaryContentSnapshot.set(null)
                    }

                    autoReadJob?.join()
                    waifuSegmentsJob?.join()

                    if (effectivePersistTurn && !com.ai.assistance.operit.ui.permissions.UnattendedChats.contains(chatId) && getIsAutoReadEnabled() && !isWaifuModeEnabled) {
                        val remaining = autoReadBuffer.toString()
                        autoReadBuffer.clear()
                        AppLogger.d(
                            TAG,
                            "autoRead[remaining] firstSegment=$isFirstAutoReadSegment rawLen=${remaining.length} trimmedLen=${remaining.trim().length} preview=\"${speechPreview(remaining)}\""
                        )
                        flushAutoReadSegment(remaining, interrupt = isFirstAutoReadSegment)
                    }
                } catch (t: Throwable) {
                    // A failed trailing save cancels the collector; report that failure itself.
                    val failure = trailingSaveFailure.get() ?: t
                    if (!streamCollectionResult.isCompleted) {
                        streamCollectionResult.complete(failure)
                    }
                    // The sending coroutine awaits this result and owns failure reporting
                    // and partial-message persistence. Do not also crash this launch.
                    if (t is kotlinx.coroutines.CancellationException && failure === t) throw t
                } finally {
                    if (!streamCollectionResult.isCompleted) {
                        // Ended without noticing the cancel: a failed trailing save still counts.
                        streamCollectionResult.complete(trailingSaveFailure.get())
                    }
                }
            }

        val streamCollectionError = streamCollectionResult.await()
        if (streamCollectionError != null) {
            throw streamCollectionError
        }
        logMessageTiming(
            stage = "delegate.sharedStreamComplete",
            startTimeMs = responseStartTime,
            details = "chatId=$activeChatId"
        )

        runCatching {
            turnInputTokens = service.getCurrentInputTokenCount()
            turnOutputTokens = service.getCurrentOutputTokenCount()
            turnCachedInputTokens = service.getCurrentCachedInputTokenCount()
        }.onFailure {
            AppLogger.w(TAG, "读取本轮 token 统计失败", it)
        }

        val waitDurationMs =
            if (requestStartElapsed > 0L && firstResponseElapsed != null) {
                (firstResponseElapsed!! - requestStartElapsed).coerceAtLeast(0L)
            } else {
                0L
            }
        val outputDurationMs =
            if (firstResponseElapsed != null) {
                (messageTimingNow() - firstResponseElapsed!!).coerceAtLeast(0L)
            } else {
                0L
            }

        if (requestSentAt > 0L) {
            if (userMessageAdded && chatId != null) {
                userMessage =
                    userMessage.withTurnMetrics(
                        inputTokens = turnInputTokens,
                        outputTokens = turnOutputTokens,
                        cachedInputTokens = turnCachedInputTokens,
                        sentAt = requestSentAt,
                        outputDurationMs = outputDurationMs,
                        waitDurationMs = waitDurationMs
                    )
                addMessageToChat(chatId, userMessage)
            }

            aiMessage =
                aiMessage.withTurnMetrics(
                    inputTokens = turnInputTokens,
                    outputTokens = turnOutputTokens,
                    cachedInputTokens = turnCachedInputTokens,
                    sentAt = requestSentAt,
                    outputDurationMs = outputDurationMs,
                    waitDurationMs = waitDurationMs
                )
        }
        aiMessage = aiMessage.copy(completedAt = System.currentTimeMillis())

        if (isWaifuModeEnabled) {
            syncWaifuMessageMetricsHandler?.invoke(aiMessage)
        }

        val stateAfterStream =
            _inputProcessingStateByChatId.value[chatKey(chatId)]
        if (stateAfterStream !is EnhancedInputProcessingState.Error) {
            shouldNotifyTurnComplete = true
            finalInputStateAfterSend = EnhancedInputProcessingState.Completed
        }

        if (pendingAsyncSummaryUiByChatId.containsKey(chatId)) {
            setSuppressIdleCompletedStateForChat(chatId, true)
            finalInputStateAfterSend =
                EnhancedInputProcessingState.Summarizing(
                    context.getString(R.string.message_summarizing)
                )
        }

        logMessageTiming(
            stage = "delegate.responseProcessingComplete",
            startTimeMs = responseStartTime,
            details = "chatId=$activeChatId, waifu=$isWaifuModeEnabled, autoRead=$didStreamAutoRead"
        )
    }

    private suspend fun SendTurn.failSend(e: Exception) {
        if (e is kotlinx.coroutines.CancellationException) {
            AppLogger.d(TAG, "消息发送被取消")
            finalInputStateAfterSend = EnhancedInputProcessingState.Idle
            shouldNotifyTurnComplete = false
            cancellationToPropagate = e
        } else {
            AppLogger.e(TAG, "发送消息时出错", e)
            val rawFailureMessage = e.message ?: e.javaClass.simpleName
            // A permission denial carries a long English instruction for the model. Showing
            // it verbatim would put that internal text in the error dialog, so report the
            // same short conclusion the tool result shows.
            val userVisibleFailureMessage =
                permissionDenialSummary(context, rawFailureMessage) ?: rawFailureMessage
            // The turn terminal signal also carries this text to a subagent's caller, where the
            // model needs the original instruction (it explains what to do next), so only the
            // dialog and the input state get the short conclusion.
            terminalFailureMessage = rawFailureMessage
            setChatInputProcessingState(
                chatId,
                EnhancedInputProcessingState.Error(
                    context.getString(R.string.message_send_failed, userVisibleFailureMessage)
                )
            )
            val unsentOrbitMessage =
                com.ai.assistance.operit.core.chat.ChatSendFailures.isUnreachable(e) &&
                    marksUnsentOrbitMessage()
            if (unsentOrbitMessage && chatId != null) {
                com.ai.assistance.operit.core.chat.ChatSendFailures.mark(context, chatId, userMessage.timestamp)
            } else {
                withContext(Dispatchers.Main) {
                    showErrorMessage(
                        context.getString(R.string.message_send_failed, userVisibleFailureMessage)
                    )
                }
            }
        }
    }

    private suspend fun SendTurn.finishSend() {
        chatRuntime.canSteer = false
        chatRuntime.prepareSteeringInput = null
        turnInPlaceCompactionChatId?.let {
            com.ai.assistance.operit.api.chat.enhance.InPlaceCompaction.unregister(it)
        }
        val returnedForSummary = chatRuntime.inputInbox?.sealedForSummary == true
        val unconsumedInputs = chatRuntime.inputInbox?.close().orEmpty()
        unconsumedInputs.forEach {
            if (returnedForSummary) (it.returnedForSummary ?: it.returned)() else it.returned()
        }
        val finalizeMessageStartTime = messageTimingNow()
        val deferTurnCompleteToAsyncJob =
            if (cancellationToPropagate == null) {
                try {
                    finalizeMessageAndNotify(
                        chatId = chatId,
                        activeChatId = activeChatId,
                        aiMessageProvider = { aiMessage },
                        isWaifuModeEnabled = isWaifuModeEnabled,
                        skipFinalAutoRead = didStreamAutoRead && !isWaifuModeEnabled,
                        syncWaifuMessageMetrics = { sourceMessage ->
                            syncWaifuMessageMetricsHandler?.invoke(sourceMessage)
                        },
                        calculateNextWindowSize = calculateNextWindowSize,
                        finalContentTransform = { replayContent ->
                            // The stream-collection exit already merged the tool-boundary
                            // snapshot; reuse it so the raw replay cache (preferred by
                            // resolveFinalContent when no revision event exists) can never
                            // replace the merged content with a shorter unmerged prefix.
                            boundaryMergedContent.get()
                                ?: preferToolBoundarySnapshot(
                                    toolBoundaryContentSnapshot.get(),
                                    replayContent,
                                )
                        },
                        turnOptions = turnOptions,
                        dropWhenEmpty = returnedForSummary,
                    )
                } finally {
                    // The finalizer rethrows a cancellation raised while it was finishing, and
                    // that would skip the cleanup below: this conversation would then stay
                    // marked as generating for the rest of the process lifetime, which blocks
                    // both its background extraction and a manual one.
                    com.ai.assistance.operit.api.chat.library.MemoryLearningCoordinator
                        .foregroundEnded(context, chatId)
                }
            } else {
                AppLogger.d(TAG, "取消回合不执行消息收尾: chatId=$activeChatId")
                false
            }
        logMessageTiming(
            stage = "delegate.finalizeMessage",
            startTimeMs = finalizeMessageStartTime,
            details = "chatId=$activeChatId, notifyTurnComplete=$shouldNotifyTurnComplete"
        )

        // cleanup permits another turn to clear the shared transcript before terminal bookkeeping.
        val completedAssistantTimestamp = assistantMessageTimestampForTurn?.let {
            chatRuntime.steeredTranscript.finalTimestamp(it)
        }
        val cleanupRuntimeStartTime = messageTimingNow()
        // A stopped turn still saves its partial reply after this (cancelMessageInternal),
        // so its text is let go there instead.
        cleanupRuntimeAfterSend(chatId, chatRuntime, releaseTranscript = cancellationToPropagate == null)
        logMessageTiming(
            stage = "delegate.cleanupRuntime",
            startTimeMs = cleanupRuntimeStartTime,
            details = "chatId=$activeChatId"
        )

        if (!deferTurnCompleteToAsyncJob) {
            finalInputStateAfterSend?.let { terminalState ->
                setChatInputProcessingState(chatId, terminalState)
            }
        }

        if (shouldNotifyTurnComplete && !deferTurnCompleteToAsyncJob) {
            val service = serviceForTurnComplete
            if (service != null) {
                // Kept before the turn-complete callback, which may start a background
                // summary that resends this request to read it from the cache.
                try {
                    val compactionSnapshot = assistantMessageTimestampForTurn?.toString()
                        ?.let(service::takeCompactionSnapshot)
                    val compactionGeneration = compactionGenerationForTurn
                    if (compactionSnapshot != null && chatId != null && compactionGeneration != null &&
                        finalInputStateAfterSend is com.ai.assistance.operit.data.model.InputProcessingState.Completed &&
                        turnOptions.persistTurn && !turnOptions.isSubTask &&
                        !turnOptions.isCollaborationAgent && !isGroupOrchestrationTurn
                    ) {
                        com.ai.assistance.operit.api.chat.compaction.CompactionSnapshots.put(
                            chatId, compactionSnapshot, assistantMessageTimestampForTurn ?: Long.MAX_VALUE,
                            // A newer turn started after loading was released, or an edit, bumps it.
                            compactionGeneration,
                        )
                    }
                } catch (cancelled: kotlinx.coroutines.CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    AppLogger.w(TAG, "Unable to keep the turn's request for compaction", error)
                }
                notifyTurnComplete(
                    chatId,
                    activeChatId,
                    service,
                    calculateNextWindowSize,
                    turnOptions
                )
                try {
                    // Persistence and all tool rounds have settled. Group orchestration and
                    // internal/delivered turns do not represent a completed owner conversation.
                    val prediction = assistantMessageTimestampForTurn?.toString()?.let(service::takeComposerPredictionSnapshot)
                        ?.let { snapshot ->
                            getLatestChatMessage(chatId)?.takeIf {
                                it.sender == "ai" && it.contentStream == null && it.completedAt > 0L &&
                                    it.timestamp >= (assistantMessageTimestampForTurn ?: Long.MAX_VALUE)
                            }?.let { snapshot.copy(sourceMessageId = it.timestamp.toString()) }
                        }
                    if (prediction != null && composerPredictionGenerations[chatId] == composerPredictionGeneration &&
                        com.ai.assistance.operit.api.chat.prediction.isComposerPredictionCompletion(
                            finalInputStateAfterSend, turnOptions, isGroupOrchestrationTurn,
                        )
                    ) {
                        _composerPredictionSnapshots.update {
                            if (composerPredictionGenerations[chatId] == composerPredictionGeneration)
                                it.withPrediction(chatId, prediction) else it
                        }
                    }
                } catch (cancelled: kotlinx.coroutines.CancellationException) {
                    throw cancelled
                } catch (error: Exception) {
                    AppLogger.w(TAG, "Unable to prepare auxiliary composer prediction", error)
                }
            }
        }

        turnOptions.turnId?.let { turnId ->
            val terminalSignal =
                when {
                    cancellationToPropagate != null ->
                        ChatTurnTerminalSignal.Cancelled(
                            turnId = turnId,
                            chatId = activeChatId,
                        )
                    shouldNotifyTurnComplete && assistantMessageTimestampForTurn != null ->
                        ChatTurnTerminalSignal.Completed(
                            turnId = turnId,
                            chatId = activeChatId,
                            assistantMessageTimestamp =
                                requireNotNull(completedAssistantTimestamp),
                        )
                    else ->
                        ChatTurnTerminalSignal.Failed(
                            turnId = turnId,
                            chatId = activeChatId,
                            error =
                                terminalFailureMessage
                                    ?: "Turn ended without a final assistant result",
                        )
                }
            onTurnTerminated(terminalSignal)
        }

        logMessageTiming(
            stage = "delegate.sendUserMessage.total",
            startTimeMs = sendUserMessageStartTime,
            details = "chatId=$activeChatId, addedUserMessage=$userMessageAdded, enableSummary=$enableSummary, persistTurn=${turnOptions.persistTurn}"
        )
        val currentJob = coroutineContext[Job]
        if (currentJob != null && chatRuntime.sendJob === currentJob) {
            chatRuntime.sendJob = null
        }
    }

    suspend fun regenerateAiMessageVariant(
        chatId: String,
        targetMessageTimestamp: Long,
        requestMessageContent: String,
        requestHistory: List<ChatMessage>,
        workspacePath: String?,
        workspaceEnv: String?,
        promptFunctionType: PromptFunctionType,
        roleCardId: String,
        currentRoleName: String,
        enableThinking: Boolean,
        enableMemoryAutoUpdate: Boolean,
        maxTokens: Int,
        tokenUsageThreshold: Double,
        chatModelConfigIdOverride: String?,
        chatModelIndexOverride: Int?,
        memorySpaceIdOverride: String?,
        groupOrchestrationMode: Boolean,
        groupParticipantNamesText: String?,
        onVariantPreviewStarted: suspend (ChatMessage) -> Unit,
        onVariantReady: suspend (ChatMessage) -> Unit,
    ) {
        val chatRuntime = runtimeFor(chatId)
        if (chatRuntime.isLoading.value) {
            throw IllegalStateException(context.getString(R.string.chat_regenerate_busy))
        }
        val composerPredictionGeneration = invalidateComposerPrediction(chatId)
        ToolExecutionTimingRepository.clearScope(targetMessageTimestamp.toString())
        // A regenerated message keeps its turn scope, so the automatic-review circuit breaker has to
        // start over with it; otherwise the new attempt is stopped by the previous one's verdicts.
        PermissionReviewCircuitBreaker.clearTurn(chatId, targetMessageTimestamp.toString())

        val currentJob = coroutineContext[Job] ?: throw IllegalStateException("Missing coroutine job")
        var serviceForTerminalCleanup: EnhancedAIService? = null
        var shouldResetInputStateToIdle = false
        val busy = context.getString(R.string.chat_regenerate_busy)
        synchronized(chatRuntime) {
            // Taken at once, as a send is; not while a stop still winds down.
            if (chatRuntime.isLoading.value || chatRuntime.stopsInProgress > 0) throw IllegalStateException(busy)
            chatRuntime.isLoading.value = true
            chatRuntime.sendJob = currentJob
        }
        resetCurrentTurnToolInvocationCount(chatId)
        com.ai.assistance.operit.features.orbit.OrbitChatDecision.onTurnStarted(chatId, null)
        chatRuntime.runStartedElapsed = android.os.SystemClock.elapsedRealtime()
        // Regenerating is the user asking again.
        chatRuntime.userWaiting = true
        chatRuntime.isLoading.value = true
        updateGlobalLoadingState()
        setChatInputProcessingState(
            chatId,
            EnhancedInputProcessingState.Processing(context.getString(R.string.message_processing)),
        )
        var terminalState: EnhancedInputProcessingState? = null
        var exceptionToPropagate: Exception? = null

        try {
            val service =
                EnhancedAIService.getChatInstance(context, chatId)
                    ?: getEnhancedAiService()
                    ?: throw IllegalStateException(context.getString(R.string.message_ai_service_not_initialized))
            serviceForTerminalCleanup = service
            service.setInputProcessingState(
                EnhancedInputProcessingState.Processing(context.getString(R.string.message_processing))
            )

            chatRuntime.stateCollectionJob?.cancel()
            chatRuntime.stateCollectionJob =
                coroutineScope.launch {
                    var lastErrorMessage: String? = null
                    service.inputProcessingState.collect { state ->
                        setChatInputProcessingState(chatId, state)

                        if (state is EnhancedInputProcessingState.Error) {
                            val msg = state.message
                            if (msg != lastErrorMessage) {
                                lastErrorMessage = msg
                                withContext(Dispatchers.Main) {
                                    showErrorMessage(msg)
                                }
                            }
                        } else {
                            lastErrorMessage = null
                        }
                    }
                }

            val (provider, modelName) =
                service.getDisplayProviderAndModelForFunction(
                    functionType = FunctionType.CHAT,
                    chatModelConfigIdOverride = chatModelConfigIdOverride,
                    chatModelIndexOverride = chatModelIndexOverride,
                )

            var firstResponseElapsed: Long? = null
            val requestSentAt = System.currentTimeMillis()
            val requestStartElapsed = messageTimingNow()
            val effectiveRequestMessageContent =
                if (groupOrchestrationMode &&
                    requestMessageContent.trimStart().isNotEmpty() &&
                    !requestMessageContent.trimStart().startsWith("[From user]")
                ) {
                    "[From user]\n$requestMessageContent"
                } else {
                    requestMessageContent
                }

            val responseStream =
                AIMessageManager.sendMessage(
                    enhancedAiService = service,
                    chatId = chatId,
                    messageContent = effectiveRequestMessageContent,
                    chatHistory = requestHistory,
                    workspacePath = workspacePath,
                    workspaceEnv = workspaceEnv,
                    promptFunctionType = promptFunctionType,
                    enableThinking = enableThinking,
                    enableMemoryAutoUpdate = enableMemoryAutoUpdate,
                    maxTokens = maxTokens,
                    tokenUsageThreshold = tokenUsageThreshold,
                    onNonFatalError = { error -> _nonFatalErrorEvent.emit(error) },
                    characterName = currentRoleName,
                    roleCardId = roleCardId,
                    currentRoleName = currentRoleName,
                    splitHistoryByRole = true,
                    groupOrchestrationMode = groupOrchestrationMode,
                    groupParticipantNamesText = groupParticipantNamesText,
                    onToolInvocation = { toolName ->
                        recordCurrentTurnToolInvocation(chatId, toolName)
                    },
                    chatModelConfigIdOverride = chatModelConfigIdOverride,
                    chatModelIndexOverride = chatModelIndexOverride,
                    memorySpaceIdOverride = memorySpaceIdOverride,
                    toolTimingScopeId = targetMessageTimestamp.toString(),
                )

            val sharedResponseStream = responseStream
            chatRuntime.responseStream = sharedResponseStream

            val aiMessage =
                ChatMessage(
                    sender = "ai",
                    contentStream = sharedResponseStream,
                    timestamp = targetMessageTimestamp,
                    roleName = currentRoleName,
                    provider = provider,
                    modelName = modelName,
                    sentAt = requestSentAt,
                )
            onVariantPreviewStarted(aiMessage)

            val revisableStream = sharedResponseStream as? TextStreamEventCarrier
            val revisionTracker = TextStreamRevisionTracker()
            var processedRevisionEventCount = 0
            var processedReplayCharCount = 0

            fun drainRevisionEvents() {
                val events = revisableStream?.eventChannel
                    ?.replayAfter(processedRevisionEventCount).orEmpty()
                for (event in events) {
                    if (event.replayCharCount?.let { it > processedReplayCharCount } == true) {
                        break
                    }
                    processedRevisionEventCount++
                    when (event.eventType) {
                        TextStreamEventType.SAVEPOINT -> revisionTracker.savepoint(event.id)
                        TextStreamEventType.ROLLBACK ->
                            revisionTracker.rollback(event.id)?.let { snapshot ->
                                aiMessage.content = snapshot.toString()
                            }
                    }
                }
            }

            sharedResponseStream.collect { chunk ->
                drainRevisionEvents()
                if (firstResponseElapsed == null) {
                    firstResponseElapsed = messageTimingNow()
                }
                revisionTracker.append(chunk)
                processedReplayCharCount += chunk.length
            }

            drainRevisionEvents()
            aiMessage.content = revisionTracker.currentContent().toString()

            val finalContent = resolveFinalContent(aiMessage)
            var turnInputTokens = 0
            var turnOutputTokens = 0
            var turnCachedInputTokens = 0
            runCatching {
                turnInputTokens = service.getCurrentInputTokenCount()
                turnOutputTokens = service.getCurrentOutputTokenCount()
                turnCachedInputTokens = service.getCurrentCachedInputTokenCount()
            }.onFailure {
                AppLogger.w(TAG, "读取重新生成 token 统计失败", it)
            }

            val waitDurationMs =
                if (firstResponseElapsed != null) {
                    (firstResponseElapsed!! - requestStartElapsed).coerceAtLeast(0L)
                } else {
                    0L
                }
            val outputDurationMs =
                if (firstResponseElapsed != null) {
                    (messageTimingNow() - firstResponseElapsed!!).coerceAtLeast(0L)
                } else {
                    0L
                }

            val completedAt = System.currentTimeMillis()
            onVariantReady(
                aiMessage.withTurnMetrics(
                    inputTokens = turnInputTokens,
                    outputTokens = turnOutputTokens,
                    cachedInputTokens = turnCachedInputTokens,
                    sentAt = requestSentAt,
                    outputDurationMs = outputDurationMs,
                    waitDurationMs = waitDurationMs,
                ).copy(
                    content = finalContent,
                    contentStream = null,
                    completedAt = completedAt,
                )
            )
            com.ai.assistance.operit.api.chat.library.MemoryLearningCoordinator.sourceCommitted(
                context,chatId,targetMessageTimestamp.toString(),revisedTimestamp=targetMessageTimestamp)
            terminalState = EnhancedInputProcessingState.Completed
            shouldResetInputStateToIdle = true
        } catch (e: Exception) {
            if (e is kotlinx.coroutines.CancellationException) {
                terminalState = EnhancedInputProcessingState.Idle
            } else {
                AppLogger.e(TAG, "单条重新生成失败", e)
                setChatInputProcessingState(
                    chatId,
                    EnhancedInputProcessingState.Error(
                        context.getString(
                            R.string.chat_regenerate_single_failed,
                            // A failed regeneration can be the turn a permission denial
                            // stopped, so the dialog reports the same conclusion.
                            e.message?.let { permissionDenialDisplayText(context, it) }.orEmpty(),
                        )
                    ),
                )
            }
            exceptionToPropagate = e
        } finally {
            com.ai.assistance.operit.api.chat.library.MemoryLearningCoordinator.foregroundEnded(context,chatId)
            clearCurrentTurnToolInvocationCount(chatId)
            if (chatRuntime.sendJob === currentJob) {
                chatRuntime.sendJob = null
            }
            chatRuntime.stateCollectionJob?.cancel()
            chatRuntime.stateCollectionJob = null
            chatRuntime.responseStream = null
            synchronized(chatRuntime) { if (chatRuntime.stopsInProgress == 0) chatRuntime.isLoading.value = false }
            updateGlobalLoadingState()
            terminalState?.let { state ->
                setChatInputProcessingState(chatId, state)
            }
            val prediction = serviceForTerminalCleanup?.takeComposerPredictionSnapshot(targetMessageTimestamp.toString())
            // A regenerated reply's compaction copy is not kept for a summary; dropping it keeps
            // the whole request from staying on this chat's service for the life of the app.
            serviceForTerminalCleanup?.takeCompactionSnapshot(targetMessageTimestamp.toString())
            if (prediction != null && exceptionToPropagate == null &&
                terminalState is EnhancedInputProcessingState.Completed && !groupOrchestrationMode
            ) {
                _composerPredictionSnapshots.update {
                    if (composerPredictionGenerations[chatId] == composerPredictionGeneration)
                        it.withPrediction(chatId, prediction.copy(
                            sourceTurnId = com.ai.assistance.operit.api.chat.prediction.regeneratedPredictionTurnId(
                                targetMessageTimestamp, composerPredictionGeneration,
                            ),
                            sourceMessageId = targetMessageTimestamp.toString(),
                        )) else it
                }
            }
            if (shouldResetInputStateToIdle) {
                serviceForTerminalCleanup?.setInputProcessingState(EnhancedInputProcessingState.Idle)
                setChatInputProcessingState(chatId, EnhancedInputProcessingState.Idle)
            }
        }
        exceptionToPropagate?.let { throw it }
    }

    private suspend fun notifyTurnComplete(
        chatId: String?,
        activeChatId: String?,
        service: EnhancedAIService,
        calculateNextWindowSize: (suspend () -> Int?)? = null,
        turnOptions: ChatTurnOptions = ChatTurnOptions()
    ) {
        if (!chatId.isNullOrBlank()) {
            val updated = _turnCompleteCounterByChatId.value.toMutableMap()
            updated[chatId] = (updated[chatId] ?: 0L) + 1L
            _turnCompleteCounterByChatId.value = updated
        }
        val nextWindowSize = calculateNextWindowSize?.invoke()
        AppLogger.d(
            TAG,
            "回合完成: chatId=$activeChatId, nextWindow=$nextWindowSize, service=${service.javaClass.simpleName}"
        )
        onTurnComplete(activeChatId, service, nextWindowSize, turnOptions)
        if (chatId != null && com.ai.assistance.operit.api.chat.prediction.isComposerPredictionCompletion(
                EnhancedInputProcessingState.Completed, turnOptions, groupOrchestration = false)
        ) {
            com.ai.assistance.operit.data.updates.AppUpdateOffer.onUserTurnCompleted(context, chatId)
        }
    }

    private suspend fun finalizeMessageAndNotify(
        chatId: String?,
        activeChatId: String?,
        aiMessageProvider: () -> ChatMessage,
        isWaifuModeEnabled: Boolean,
        skipFinalAutoRead: Boolean,
        syncWaifuMessageMetrics: suspend (ChatMessage) -> Unit,
        calculateNextWindowSize: (suspend () -> Int?)? = null,
        finalContentTransform: (String) -> String = { it },
        turnOptions: ChatTurnOptions = ChatTurnOptions(),
        /** The turn was handed to compaction; a reply that never started is not kept. */
        dropWhenEmpty: Boolean = false,
    ): Boolean {
        try {
            val aiMessage = aiMessageProvider()
            // 优先使用共享流的全量重放缓存重建最终文本，避免完成信号早于收集协程处理尾部字符时丢字。
            val finalContent = finalContentTransform(resolveFinalContent(aiMessage))
            if (dropWhenEmpty && finalContent.isBlank() && !isWaifuModeEnabled) {
                // The provider rejected the request as too long before writing anything; the
                // compaction sends it again, so an empty reply row would stay behind as a blank bubble.
                if (turnOptions.persistTurn && chatId != null) {
                    withContext(Dispatchers.Main) { removeResentOriginal(chatId, aiMessage.timestamp) }
                }
                return false
            }
            aiMessage.content = finalContent
            val completedAt = System.currentTimeMillis()

            withContext(Dispatchers.IO) {
                if (isWaifuModeEnabled) {
                    syncWaifuMessageMetrics(aiMessage.copy(completedAt = completedAt))
                    forceEmitScrollToBottom(chatId)
                } else {
                    // 普通模式，直接清理流
                    val finalMessage =
                        aiMessage.copy(
                            content = finalContent,
                            contentStream = null,
                            completedAt = completedAt,
                        )
                    withContext(Dispatchers.Main) {
                        if (turnOptions.persistTurn && chatId != null) {
                            persistAssistantMessage(chatId, finalMessage)
                        }
                        AppLogger.d(
                            TAG,
                            "autoRead[final] enabled=${getIsAutoReadEnabled()} skipFinalAutoRead=$skipFinalAutoRead len=${finalContent.length} preview=\"${speechPreview(finalContent)}\""
                        )
                        // 如果启用了自动朗读，则朗读完整消息
                        if (turnOptions.persistTurn && !com.ai.assistance.operit.ui.permissions.UnattendedChats.contains(chatId) && getIsAutoReadEnabled() && !skipFinalAutoRead) {
                            speakMessageHandler(finalContent, true, chatId)
                        }
                        forceEmitScrollToBottom(chatId)
                    }
                }
            }
            if (turnOptions.persistTurn && !turnOptions.isSubTask && chatId != null) {
                com.ai.assistance.operit.api.chat.library.MemoryLearningCoordinator.sourceCommitted(
                    context, chatId, aiMessage.timestamp.toString())
            }
        } catch (e: UninitializedPropertyAccessException) {
            AppLogger.d(TAG, "AI消息未初始化，跳过流清理步骤")
        } catch (e: kotlinx.coroutines.CancellationException) {
            AppLogger.d(TAG, "消息收尾阶段被取消，跳过waifu收尾处理")
            throw e
        } catch (e: Exception) {
            AppLogger.e(TAG, "处理waifu模式时出错", e)
            try {
                val aiMessage = aiMessageProvider()
                val finalContent = aiMessage.content
                val finalMessage =
                    aiMessage.copy(
                        content = finalContent,
                        contentStream = null,
                        completedAt = System.currentTimeMillis(),
                    )
                withContext(Dispatchers.Main) {
                    if (turnOptions.persistTurn && chatId != null) {
                        persistAssistantMessage(chatId, finalMessage)
                    }
                }
            } catch (ex: Exception) {
                AppLogger.e(TAG, "回退到普通模式也失败", ex)
            }
        }
        return false
    }

    private fun cleanupRuntimeAfterSend(chatId: String, chatRuntime: ChatRuntime, releaseTranscript: Boolean = true) {
        com.ai.assistance.operit.api.chat.library.MemoryLearningCoordinator.foregroundEnded(context,chatId)
        // The turn's rows are saved by now: let go of its text, keeping only the row times.
        if (releaseTranscript) chatRuntime.steeredTranscript.release() else chatRuntime.steeredTranscript.closeStream()
        chatRuntime.steeringBoundarySnapshot = null
        chatRuntime.streamCollectionJob = null
        chatRuntime.stateCollectionJob?.cancel()
        chatRuntime.stateCollectionJob = null
        chatRuntime.responseStream = null
        chatRuntime.streamingAiMessage = null
        chatRuntime.toolBoundarySnapshot = null
        chatRuntime.currentTurnOptions = ChatTurnOptions()
        chatRuntime.requestSentAt = 0L
        chatRuntime.requestStartElapsed = 0L
        chatRuntime.firstResponseElapsed = null
        // A stop winding down keeps the chat busy until it is done (it releases it then).
        synchronized(chatRuntime) { if (chatRuntime.stopsInProgress == 0) chatRuntime.isLoading.value = false }

        updateGlobalLoadingState()
        clearCurrentTurnToolInvocationCount(chatId)
    }

    /**
     * The message failed (or was cancelled) while it was still being prepared, before the turn's own
     * cleanup was in place: release the chat, hand back any steering input it took, and end the turn.
     */
    private suspend fun abortBeforeSend(chatId: String?, chatRuntime: ChatRuntime, error: Throwable, turnId: String?) {
        val cancelled = error is kotlinx.coroutines.CancellationException
        val job = coroutineContext[Job]
        withContext(kotlinx.coroutines.NonCancellable) {
            if (cancelled) AppLogger.d(TAG, "消息准备阶段被取消") else AppLogger.e(TAG, "消息准备阶段出错", error)
            chatRuntime.canSteer = false
            chatRuntime.prepareSteeringInput = null
            chatRuntime.inputInbox?.close().orEmpty().forEach { it.returned() }
            cleanupRuntimeAfterSend(chatId.orEmpty(), chatRuntime)
            val message = error.message ?: error.javaClass.simpleName
            if (cancelled) {
                setChatInputProcessingState(chatId, EnhancedInputProcessingState.Idle)
            } else {
                val text = context.getString(R.string.message_send_failed, message)
                setChatInputProcessingState(chatId, EnhancedInputProcessingState.Error(text))
                withContext(Dispatchers.Main) { showErrorMessage(text) }
            }
            turnId?.let {
                onTurnTerminated(
                    if (cancelled) ChatTurnTerminalSignal.Cancelled(turnId = it, chatId = chatId.orEmpty())
                    else ChatTurnTerminalSignal.Failed(turnId = it, chatId = chatId.orEmpty(), error = message)
                )
            }
            if (job != null && chatRuntime.sendJob === job) chatRuntime.sendJob = null
        }
    }

    /**
     * 刷新聚合后的加载状态。
     * 仅重新计算全局/按会话的加载派生值，不会直接改写具体 chat 的 isLoading。
     */
    fun refreshGlobalLoadingState() {
        updateGlobalLoadingState()
    }
}

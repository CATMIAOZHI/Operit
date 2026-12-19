package com.ai.assistance.operit.ui.features.chat.viewmodel

import android.Manifest
import android.content.Context
import android.content.Intent
import android.provider.Settings
import com.ai.assistance.operit.util.AppLogger
import androidx.activity.result.ActivityResultLauncher
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.Typography
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.text.input.TextFieldValue.Companion
import androidx.core.content.FileProvider
import com.ai.assistance.operit.ui.features.chat.components.ChatStyle
import com.ai.assistance.operit.ui.features.chat.components.TranscriptExpansionState
import com.ai.assistance.operit.ui.features.chat.components.part.permissionDenialDisplayText
import androidx.lifecycle.ViewModel
import androidx.lifecycle.viewModelScope
import com.ai.assistance.operit.api.chat.ChatRuntimeHolder
import com.ai.assistance.operit.api.chat.ChatRuntimeSlot
import com.ai.assistance.operit.api.chat.EnhancedAIService
import com.ai.assistance.operit.api.chat.protocol.ExecutableToolProtocolParser
import com.ai.assistance.operit.core.chat.AIMessageManager
import com.ai.assistance.operit.core.tools.AIToolHandler
import com.ai.assistance.operit.core.tools.FileOperationData
import com.ai.assistance.operit.data.collects.ApiProviderConfigs
import com.ai.assistance.operit.data.model.ApiKeyFormatValidator
import com.ai.assistance.operit.data.model.ApiProviderType
import com.ai.assistance.operit.data.model.AttachmentInfo
import com.ai.assistance.operit.data.model.AITool
import com.ai.assistance.operit.data.model.ChatHistory
import com.ai.assistance.operit.data.model.ChatKind
import com.ai.assistance.operit.data.model.ChatMessage
import com.ai.assistance.operit.data.db.AppDatabase
import com.ai.assistance.operit.data.model.EditedUserMessage
import com.ai.assistance.operit.data.preferences.OrbitPreferences
import com.ai.assistance.operit.data.preferences.OrbitSettings
import com.ai.assistance.operit.data.model.ChatMessageLocatorPreview
import com.ai.assistance.operit.data.model.ChatTodo
import com.ai.assistance.operit.data.model.forSelectedModel
import com.ai.assistance.operit.api.chat.prediction.ComposerPredictionCoordinator
import com.ai.assistance.operit.api.chat.prediction.composerPredictionConfigIdentity
import com.ai.assistance.operit.api.chat.prediction.ComposerPredictionService
import com.ai.assistance.operit.core.agent.collaboration.CollaborationCoordinator
import com.ai.assistance.operit.data.model.FunctionType
import com.ai.assistance.operit.data.model.PromptFunctionType
import com.ai.assistance.operit.data.model.ToolParameter
import com.ai.assistance.operit.data.repository.ChatTodoRepository
import com.ai.assistance.operit.data.repository.observeChatTodos
import com.ai.assistance.operit.R
import com.ai.assistance.operit.ui.features.chat.webview.LocalWebServer
import com.ai.assistance.operit.ui.floating.FloatingMode
import com.ai.assistance.operit.ui.permissions.ToolPermissionSystem
import com.ai.assistance.operit.ui.permissions.ToolPermissionStop
import java.io.IOException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.drop
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import com.ai.assistance.operit.util.XmlTagStripper
import com.ai.assistance.operit.api.voice.VoiceService
import com.ai.assistance.operit.api.voice.VoiceServiceFactory
import com.ai.assistance.operit.data.preferences.SpeechServiceProfilesPreferences
import com.ai.assistance.operit.data.preferences.ActivePromptManager
import com.ai.assistance.operit.data.preferences.CharacterCardManager
import com.ai.assistance.operit.data.model.ActivePrompt
import com.ai.assistance.operit.util.WaifuMessageProcessor
import com.ai.assistance.operit.ui.features.chat.webview.workspace.CommandConfig
import com.ai.assistance.operit.ui.features.chat.webview.workspace.WorkspaceCommandExecutionState
import com.ai.assistance.operit.ui.features.chat.webview.workspace.WorkspaceConfigReader
import com.ai.assistance.operit.ui.features.chat.webview.workspace.WorkspacePreviewRefreshBus
import com.ai.assistance.operit.ui.features.chat.webview.workspace.WorkspacePreviewRefreshEvent
import com.ai.assistance.operit.ui.features.chat.webview.workspace.toWorkspaceCommandOutputEntries
import com.ai.assistance.operit.core.tools.system.Terminal
import com.ai.assistance.operit.util.TtsCleaner
import com.ai.assistance.operit.util.TtsSegmenter
import com.ai.assistance.operit.ui.features.chat.util.findMentionTokens
import com.ai.assistance.operit.ui.features.chat.util.findMentionTokenEndingAtCursor
import com.ai.assistance.operit.ui.features.chat.util.isMentionContinuation
import android.net.Uri
import android.os.Build
import androidx.annotation.RequiresApi
import java.io.File
// 使用 services/core 的 Delegate 类
import com.ai.assistance.operit.services.core.MessageProcessingDelegate
import com.ai.assistance.operit.services.core.ChatHistoryDelegate
import com.ai.assistance.operit.services.core.ApiConfigDelegate
import com.ai.assistance.operit.services.core.TokenStatisticsDelegate
import com.ai.assistance.operit.services.core.AttachmentDelegate
import com.ai.assistance.operit.services.core.MessageCoordinationDelegate
import com.ai.assistance.operit.services.core.ComposerSubmission
import com.ai.assistance.operit.data.model.InputProcessingState
import com.ai.assistance.operit.data.model.WorkspaceRenameResult
import com.ai.assistance.operit.services.ChatServiceCore
import com.ai.assistance.operit.services.core.submitEditedQuestion
import com.ai.assistance.operit.services.ChatServiceUiBridge
import com.ai.assistance.operit.services.EmptyChatServiceUiBridge
import com.ai.assistance.operit.ui.features.chat.util.MessageImageGenerator
import com.ai.assistance.operit.ui.features.chat.components.CharacterSelectorTarget
import com.ai.assistance.operit.ui.features.chat.components.style.input.common.PendingQueueMessageItem
enum class ChatHistoryDisplayMode {
    BY_CHARACTER_CARD,
    BY_FOLDER,
    CURRENT_CHARACTER_ONLY
}

internal fun OrbitSettings.allowsDeveloperEdit(chatId: String): Boolean {
    val owner = active ?: return false
    return developerMode && !owner.deleting && orbitForChat(chatId) == owner && ownerForChat(chatId) == owner
}

class ChatViewModel(private val context: Context) : ViewModel() {

    companion object {
        private const val TAG = "ChatViewModel"
        private const val SPEECH_PREVIEW_MAX = 48
    }

    private data class ActiveMentionTrigger(
        val triggerChar: Char,
        val triggerIndex: Int,
        val query: String,
    )



    private fun speechPreview(text: String): String {
        return text.replace("\n", "\\n").take(SPEECH_PREVIEW_MAX)
    }

    private fun logSpeechState(event: String, extra: String = "") {
        val suffix = if (extra.isNotBlank()) " $extra" else ""
        AppLogger.d(
            TAG,
            "speech[$event] session=${_isSpeechSessionActive.value} paused=${_isSpeechPaused.value} playing=${_isPlaying.value} autoRead=${isAutoReadEnabled.value}$suffix"
        )
    }

    // 添加语音服务
    private var voiceService: VoiceService? = null
    private var voiceStateCollectionJob: Job? = null
    /** Parent of every sentence of the current reading; cancelled as a whole when a new reading starts or speech stops. */
    private var speechGenerationJob: Job = kotlinx.coroutines.SupervisorJob(viewModelScope.coroutineContext[Job])
    /** The service [voiceStateCollectionJob] follows. */
    private var observedVoiceService: VoiceService? = null
    private var speechControlsHideJob: Job? = null
    private val speechServiceProfiles = SpeechServiceProfilesPreferences(context)
    private val activePromptManager = ActivePromptManager.getInstance(context)
    private val characterCardManager = CharacterCardManager.getInstance(context)

    // 添加语音播放状态
    private val _isPlaying = MutableStateFlow(false)
    val isPlaying: StateFlow<Boolean> = _isPlaying.asStateFlow()
    private val _isSpeechSessionActive = MutableStateFlow(false)
    val isSpeechSessionActive: StateFlow<Boolean> = _isSpeechSessionActive.asStateFlow()
    private val _isSpeechPaused = MutableStateFlow(false)
    val isSpeechPaused: StateFlow<Boolean> = _isSpeechPaused.asStateFlow()

    // A reply option whose queued message comes back has to be sent again before it can count.
    private val pendingMessageQueueStore = PendingMessageQueueStore { chatId, messageId ->
        com.ai.assistance.operit.features.orbit.OrbitOptions.backInQueue(chatId, messageId)
    }
    internal val pendingMessageQueueStates: StateFlow<Map<String, PendingMessageQueueState>> =
        pendingMessageQueueStore.states

    // 添加自动朗读状态 - Now managed by ApiConfigDelegate
    val isAutoReadEnabled: StateFlow<Boolean> by lazy { apiConfigDelegate.enableAutoRead }

    /**
     * The quote over an input box, with the chat it belongs to: one value, so the two never mismatch.
     * Not a data class: picking the same message again is a new value the state must take.
     */
    class ComposerReply(val chatId: String?, val message: ChatMessage)

    // The quote belongs to the chat it was picked in, like that chat's draft: [composerReply] is
    // the shown chat's ([replyChatId]); the others wait here until their chat is shown again.
    private val _composerReply = MutableStateFlow<ComposerReply?>(null)
    val composerReply: StateFlow<ComposerReply?> = _composerReply.asStateFlow()
    private val replyLock = Any()
    private var replyChatId: String? = null
    // Every chat keeps its quote like its draft until it is sent, cleared or the chat is deleted.
    private val repliesByChatId = HashMap<String, ChatMessage>()
    // Deleted chats: a late restore (a send found not to have gone out) must not bring a quote back.
    private val deletedReplyChats = HashSet<String>()

    private fun showReply(message: ChatMessage?) {
        _composerReply.value = message?.let { ComposerReply(replyChatId, it) }
    }

    /** Moves the shown quote to the chat now shown; every reply read or write goes through this first. */
    private fun syncReplyChat() = synchronized(replyLock) {
        val shown = chatHistoryDelegate.currentChatId.value
        val previous = replyChatId
        if (previous == shown) return@synchronized
        // Taken out first: keeping the left chat's quote must not push out the one being opened.
        val opening = shown?.let { repliesByChatId.remove(it) }
        val leaving = _composerReply.value?.message
        if (previous != null && leaving != null) repliesByChatId[previous] = leaving
        replyChatId = shown
        showReply(opening)
    }

    private fun replyFor(chatId: String?): ChatMessage? = synchronized(replyLock) {
        syncReplyChat()
        if (chatId == null || chatId == replyChatId) _composerReply.value?.message else repliesByChatId[chatId]
    }

    private fun setReplyFor(chatId: String?, message: ChatMessage?) = synchronized(replyLock) {
        syncReplyChat()
        val target = chatId ?: replyChatId
        if (message != null && target != null && target in deletedReplyChats) return@synchronized
        when {
            chatId == null || chatId == replyChatId -> showReply(message)
            message != null -> repliesByChatId[chatId] = message
            else -> repliesByChatId.remove(chatId)
        }
    }

    /** Clears [chatId]'s quote only while it is still [expected], the very pick a send took. */
    private fun clearReplyIf(chatId: String?, expected: ChatMessage) = synchronized(replyLock) {
        if (replyFor(chatId) === expected) setReplyFor(chatId, null)
    }

    /**
     * A deleted chat's quote goes with it, also the shown one, so leaving that chat cannot keep it.
     * A chat that comes back under its id (restored from a backup) takes quotes again.
     */
    private fun syncReplyChats(deleted: Set<String>, back: Set<String>) {
        if (deleted.isEmpty() && back.isEmpty()) return
        synchronized(replyLock) {
            deletedReplyChats -= back
            deletedReplyChats += deleted
            deleted.forEach { repliesByChatId.remove(it) }
            if (replyChatId in deleted) showReply(null)
        }
    }

    // API服务
    private var enhancedAiService: EnhancedAIService? = null

    // 工具处理器
    private val toolHandler = AIToolHandler.getInstance(context)
    private val chatRuntimeHolder = ChatRuntimeHolder.getInstance(context)

    // 工具权限系统
    private val toolPermissionSystem = ToolPermissionSystem.getInstance(context)
    
    // 终端管理器（用于执行工作区命令）
    private val terminal: Terminal? by lazy {
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            Terminal.getInstance(context)
        } else {
            null
        }
    }
    
    // 工作区终端会话映射表：workspacePath -> sessionId
    private val workspaceTerminalSessions = mutableMapOf<String, String>()
    private var workspaceCommandExecutionJob: Job? = null
    private var workspaceOpenJob: Job? = null
    private var inputProcessingStateListenerJob: Job? = null

    private lateinit var mainChatCore: ChatServiceCore
    private lateinit var attachmentDelegate: AttachmentDelegate
    /** This view model's hooks into the main chat core, handed back when it is cleared. */
    private var coreUiBridge: ChatServiceUiBridge? = null
    lateinit var uiStateDelegate: UiStateDelegate
        private set
    private lateinit var tokenStatsDelegate: TokenStatisticsDelegate
    private lateinit var apiConfigDelegate: ApiConfigDelegate
    private lateinit var chatHistoryDelegate: ChatHistoryDelegate
    private lateinit var messageProcessingDelegate: MessageProcessingDelegate
    private lateinit var floatingWindowDelegate: FloatingWindowDelegate
    private lateinit var messageCoordinationDelegate: MessageCoordinationDelegate

    private val composerPredictionCoordinator = ComposerPredictionCoordinator(viewModelScope) { snapshot ->
        if (messageProcessingDelegate.claimComposerPrediction(snapshot))
            ComposerPredictionService(context).predict(snapshot) else null
    }
    // Attachments only hide the cached suggestion; removing them must not spend another request.
    val composerPredictionText: StateFlow<String?> by lazy {
        combine(composerPredictionCoordinator.text, attachments) { text, pending ->
            text.takeIf { pending.isEmpty() }
        }.stateIn(viewModelScope, SharingStarted.Eagerly, null)
    }
    // Wait for persisted preferences before requests; a saved opt-out must never race loading.
    private val composerPredictionsEnabled =
        com.ai.assistance.operit.data.preferences.DisplayPreferencesManager.getInstance(context)
            .composerPredictionsEnabled.stateIn(viewModelScope, SharingStarted.Eagerly, false)
    private var composerPredictionContext: Any? = null
    private var predictionCollaboration: CollaborationCoordinator? = null

    private data class PredictionTranscriptEntry(
        val timestamp: Long, val sender: String, val content: String, val variant: Int,
    )
    private data class PredictionContext(
        val chatId: String,
        val sourceTurnId: String,
        val transcript: List<PredictionTranscriptEntry>,
        val config: com.ai.assistance.operit.data.model.ModelConfigData,
        val modelIndex: Int,
    )

    private fun currentPredictionContext(): PredictionContext? {
        if (!composerPredictionsEnabled.value) return null
        val chatId = currentChatId.value ?: return null
        if (displayedChatId.value != chatId || chatId in activeStreamingChatIds.value) return null
        val metadata = chatHistories.value.firstOrNull { it.id == chatId } ?: return null
        if (metadata.chatKind == ChatKind.SUBAGENT.name || metadata.characterGroupId != null || metadata.isHidden) return null
        val snapshot = messageProcessingDelegate.composerPredictionSnapshots.value[chatId] ?: return null
        val last = chatHistory.value.lastOrNull() ?: return null
        if (last.sender != "ai" || last.timestamp.toString() != snapshot.sourceMessageId || last.contentStream != null) return null
        val target = effectiveChatConfigTarget.value
        val config = apiConfigDelegate.effectiveChatConfig.value
        if (!target.isResolved || target.configId != config.id ||
            composerPredictionConfigIdentity(config.forSelectedModel(target.modelIndex)) !=
                composerPredictionConfigIdentity(snapshot.modelConfig)) return null
        if (predictionCollaboration?.blocksComposerPrediction(chatId) != false) return null
        return PredictionContext(chatId, snapshot.sourceTurnId, chatHistory.value.map {
            PredictionTranscriptEntry(it.timestamp, it.sender, it.content, it.selectedVariantIndex)
        }, composerPredictionConfigIdentity(config), target.modelIndex)
    }

    private fun setupComposerPredictions() {
        viewModelScope.launch {
            composerPredictionsEnabled.first { it }
            // Prediction needs the status/mail index. A disabled feature never starts this read.
            val coordinator = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                CollaborationCoordinator.getInstance(context)
            }
            predictionCollaboration = coordinator
            // All invalidating state is observed; draft typing intentionally is not.
            combine(
                currentChatId.map { Unit }, displayedChatId.map { Unit }, chatHistory.map { Unit },
                chatHistories.map { Unit }, apiConfigDelegate.effectiveChatConfig.map { Unit },
                effectiveChatConfigTarget.map { Unit },
                activeStreamingChatIds.map { Unit }, composerPredictionsEnabled.map { Unit },
                messageProcessingDelegate.composerPredictionSnapshots.map { Unit },
                coordinator.composerPredictionRevision.map { Unit },
            ) { }.collect {
                val key = currentPredictionContext()
                composerPredictionContext = key
                val snapshot = key?.let { messageProcessingDelegate.composerPredictionSnapshots.value[it.chatId] }
                composerPredictionCoordinator.update(composerPredictionsEnabled.value, key, snapshot) {
                    key != null && currentPredictionContext() == key
                }
            }
        }
        viewModelScope.launch {
            var previousChatId = currentChatId.value
            currentChatId.drop(1).collect {
                previousChatId?.let(messageProcessingDelegate::invalidateComposerPrediction)
                invalidateCurrentComposerPrediction()
                previousChatId = it
            }
        }
        viewModelScope.launch {
            activePromptManager.activePromptFlow.distinctUntilChanged().drop(1).collect { invalidateCurrentComposerPrediction() }
        }
        viewModelScope.launch {
            composerPredictionsEnabled.drop(1).collect { enabled ->
                if (!enabled) invalidateCurrentComposerPrediction()
            }
        }
        viewModelScope.launch {
            combine(
                enableThinkingMode, thinkingQualityLevel,
            ) { thinking, quality -> thinking to quality }
                .distinctUntilChanged().drop(1).collect { onPredictionThinkingChanged() }
        }
        viewModelScope.launch {
            // The open chat's own level, also when the web chat sets it; a chat switch is handled above.
            var last: Pair<String?, Int?>? = null
            combine(
                currentChatId,
                com.ai.assistance.operit.data.preferences.ChatModelSelections.getInstance(context).levels,
            ) { chatId, levels -> chatId to chatId?.let(levels::get) }
                .distinctUntilChanged()
                .collect { now ->
                    val before = last
                    last = now
                    if (before != null && before.first == now.first) onPredictionThinkingChanged()
                }
        }
        viewModelScope.launch {
            combine(
                enableTools, toolPromptVisibility,
                disableUserPreferenceDescription,
            ) { tools, visibility, preferences ->
                listOf(tools, visibility, preferences)
            }.distinctUntilChanged().drop(1).collect { invalidateCurrentComposerPrediction() }
        }
    }

    private fun onPredictionThinkingChanged() {
        if (composerPredictionCoordinator.invalidateForThinkingChange()) {
            composerPredictionContext = null
            currentChatId.value?.let { messageProcessingDelegate.invalidateComposerPrediction(it) }
        }
    }

    private fun invalidateCurrentComposerPrediction(chatId: String? = currentChatId.value) {
        composerPredictionCoordinator.invalidate()
        composerPredictionContext = null
        chatId?.let { messageProcessingDelegate.invalidateComposerPrediction(it) }
    }

    fun acceptComposerPrediction(expectedPrediction: String?, chatId: String?): Boolean {
        // Recheck at adoption as the UI may still contain a frame rendered before attachment change.
        if (!composerReady(chatId) || attachmentDelegate.attachmentsFor(chatId).isNotEmpty()) return false
        val draft = userMessage.value
        val text = composerPredictionCoordinator.textForAdoption(
            expected = expectedPrediction,
            draftEmpty = draft.text.isEmpty() && draft.composition == null,
            stillValid = { composerPredictionContext != null && currentPredictionContext() == composerPredictionContext },
        ) ?: return false
        return updateUserMessage(TextFieldValue(text, selection = TextRange(text.length)), chatId)
    }

    // Use lazy initialization for exposed properties to avoid circular reference issues
    // API配置相关
    val apiKey: StateFlow<String> by lazy { apiConfigDelegate.apiKey }
    val apiEndpoint: StateFlow<String> by lazy { apiConfigDelegate.apiEndpoint }
    val modelName: StateFlow<String> by lazy { apiConfigDelegate.modelName }
    val apiProviderType: StateFlow<ApiProviderType> by lazy { apiConfigDelegate.apiProviderType }
    val activeChatModelConfig by lazy { apiConfigDelegate.activeChatModelConfig }
    val activeChatConfigId by lazy { apiConfigDelegate.activeConfigId }
    val effectiveChatConfigTarget by lazy { apiConfigDelegate.effectiveChatConfigTarget }
    val isConfigured: StateFlow<Boolean> by lazy { apiConfigDelegate.isConfigured }
    val isApiConfigInitialized: StateFlow<Boolean> by lazy { apiConfigDelegate.isInitialized }

    private val _shouldShowConfigDialog = MutableStateFlow(false)
    val shouldShowConfigDialog: StateFlow<Boolean> = _shouldShowConfigDialog.asStateFlow()

    val featureToggles: StateFlow<Map<String, Boolean>> by lazy { apiConfigDelegate.featureToggles }
    val keepScreenOn: StateFlow<Boolean> by lazy { apiConfigDelegate.keepScreenOn }

    // 思考模式状态现在由ApiConfigDelegate管理
    val enableThinkingMode: StateFlow<Boolean> by lazy { apiConfigDelegate.enableThinkingMode }
    val thinkingQualityLevel: StateFlow<Int> by lazy { apiConfigDelegate.thinkingQualityLevel }
    val enableMemoryAutoUpdate: StateFlow<Boolean> by lazy { apiConfigDelegate.enableMemoryAutoUpdate }
    val enableTools: StateFlow<Boolean> by lazy { apiConfigDelegate.enableTools }
    val toolPromptVisibility: StateFlow<Map<String, Boolean>> by lazy { apiConfigDelegate.toolPromptVisibility }
    val disableStreamOutput: StateFlow<Boolean> by lazy { apiConfigDelegate.disableStreamOutput }
    val disableUserPreferenceDescription: StateFlow<Boolean> by lazy {
        apiConfigDelegate.disableUserPreferenceDescription
    }
    val summaryTokenThreshold: StateFlow<Float> by lazy { apiConfigDelegate.effectiveSummaryTokenThreshold }
    val enableSummary: StateFlow<Boolean> by lazy { apiConfigDelegate.effectiveEnableSummary }
    val enableSummaryByMessageCount: StateFlow<Boolean> by lazy {
        apiConfigDelegate.effectiveEnableSummaryByMessageCount
    }
    val summaryMessageCountThreshold: StateFlow<Int> by lazy {
        apiConfigDelegate.effectiveSummaryMessageCountThreshold
    }

    // 上下文长度
    val maxWindowSizeInK: StateFlow<Float> by lazy { apiConfigDelegate.effectiveContextLength }
    val baseContextLengthInK: StateFlow<Float> by lazy { apiConfigDelegate.effectiveBaseContextLength }
    val maxContextLengthInK: StateFlow<Float> by lazy {
        apiConfigDelegate.effectiveMaxContextLengthSetting
    }
    val enableMaxContextMode: StateFlow<Boolean> by lazy {
        apiConfigDelegate.effectiveEnableMaxContextMode
    }

    // 聊天历史相关
    val chatHistory: StateFlow<List<ChatMessage>> by lazy { chatHistoryDelegate.chatHistory }
    val displayedChatId: StateFlow<String?> by lazy { chatHistoryDelegate.displayedChatId }
    internal val initialLoadFailure get() = chatHistoryDelegate.initialLoadFailure
    internal fun retryInitialLoad(failure: com.ai.assistance.operit.services.core.InitialChatLoadFailure) =
        chatHistoryDelegate.retryInitialLoad(failure)
    val processMetadata by lazy { chatHistoryDelegate.processMetadata }
    val historyReload by lazy { chatHistoryDelegate.historyReload }
    suspend fun loadTranscriptProcess(key: Long, earlier: Boolean = false) = chatHistoryDelegate.loadTranscriptProcess(key, earlier)
    internal fun missingOrbitProcessFinals(chatId: String, timestamps: Set<Long>) =
        chatHistoryDelegate.missingOrbitProcessFinals(chatId, timestamps)
    internal suspend fun fillDeveloperWindow(chatId: String): com.ai.assistance.operit.services.core.ChatHistoryDelegate.DeveloperFill =
        chatHistoryDelegate.fillDeveloperWindow(chatId)
    internal suspend fun loadDeveloperTranscriptProcess(chatId: String, key: Long, earlier: Boolean) =
        chatHistoryDelegate.loadTranscriptProcess(key, earlier, developerChatId = chatId)
    val showChatHistorySelector: StateFlow<Boolean> by lazy {
        chatHistoryDelegate.showChatHistorySelector
    }
    val chatHistories: StateFlow<List<ChatHistory>> by lazy { chatHistoryDelegate.chatHistories }
    val chatHistoriesLoaded: StateFlow<Boolean> by lazy { chatHistoryDelegate.chatHistoriesLoaded }
    val chatFolders by lazy { chatHistoryDelegate.chatFolders }
    val currentChatId: StateFlow<String?> by lazy { chatHistoryDelegate.currentChatId }
    internal val openingChatId get() = chatHistoryDelegate.openingChatId
    internal val initialSelectionResolved get() = chatHistoryDelegate.initialSelectionResolved
    internal fun composerReady(expectedChatId: String?) = chatHistoryDelegate.composerReady(expectedChatId)
    val currentTodos: StateFlow<List<ChatTodo>> by lazy {
        val repository = ChatTodoRepository.getInstance(context)
        currentChatId
            .observeChatTodos(repository::observe)
            .stateIn(
                scope = viewModelScope,
                started = SharingStarted.WhileSubscribed(5_000),
                initialValue = emptyList(),
            )
    }
    val hasOlderDisplayHistory: StateFlow<Boolean> by lazy {
        chatHistoryDelegate.hasOlderDisplayHistory
    }
    val hasNewerDisplayHistory: StateFlow<Boolean> by lazy {
        chatHistoryDelegate.hasNewerDisplayHistory
    }
    val isLoadingDisplayWindow: StateFlow<Boolean> by lazy {
        chatHistoryDelegate.isLoadingDisplayWindow
    }

    // 消息处理相关
    val userMessage: StateFlow<TextFieldValue> by lazy { messageProcessingDelegate.userMessage }
    val isLoading: StateFlow<Boolean> by lazy { messageProcessingDelegate.isLoading }

    // 会话隔离：仅当“当前聊天ID == 正在流式的聊天ID”时，才显示处理中/停止按钮
    val activeStreamingChatIds: StateFlow<Set<String>> by lazy { messageProcessingDelegate.activeStreamingChatIds }
    val modelPreparingChatIds: StateFlow<Set<String>> by lazy { messageProcessingDelegate.modelPreparingChatIds }
    val activeRunStartedAt: StateFlow<Map<String, Long>> by lazy { messageProcessingDelegate.activeRunStartedAt }
    val userWaitingChatIds: StateFlow<Set<String>> by lazy { messageProcessingDelegate.userWaitingChatIds }
    val currentChatIsLoading: StateFlow<Boolean> by lazy {
        kotlinx.coroutines.flow.combine(
            chatHistoryDelegate.currentChatId,
            messageProcessingDelegate.activeStreamingChatIds
        ) { currentId, activeIds ->
            currentId != null && activeIds.contains(currentId)
        }.stateIn(
            scope = viewModelScope,
            started = kotlinx.coroutines.flow.SharingStarted.Eagerly,
            initialValue = false
        )
    }
    val currentChatInputProcessingState: StateFlow<InputProcessingState> by lazy {
        kotlinx.coroutines.flow.combine(
            chatHistoryDelegate.currentChatId,
            messageProcessingDelegate.inputProcessingStateByChatId
        ) { currentId, stateMap ->
            if (currentId == null) return@combine InputProcessingState.Idle
            stateMap[currentId] ?: InputProcessingState.Idle
        }.stateIn(
            scope = viewModelScope,
            started = kotlinx.coroutines.flow.SharingStarted.Eagerly,
            initialValue = InputProcessingState.Idle
        )
    }

    val scrollToBottomEvent: SharedFlow<Unit> by lazy {
        messageProcessingDelegate.scrollToBottomEvent
    }

    // UI状态相关
    val errorMessage: StateFlow<String?> by lazy { uiStateDelegate.errorMessage }
    val popupMessage: StateFlow<String?> by lazy { uiStateDelegate.popupMessage }
    val toastEvent: StateFlow<String?> by lazy { uiStateDelegate.toastEvent }
    internal val chatNotices get() = uiStateDelegate.chatNotices
    internal fun dismissChatNotice(chatId: String, message: String) = uiStateDelegate.dismissChatNotice(chatId, message)
    /** The permission choice as one of the slider's five stops; the level comes with it. */
    val masterPermissionStop: StateFlow<ToolPermissionStop> by lazy {
        uiStateDelegate.masterPermissionStop
    }

    // 聊天统计相关
    val currentWindowSize: StateFlow<Long> by lazy { tokenStatsDelegate.currentWindowSizeFlow }
    val inputTokenCount: StateFlow<Long> by lazy { tokenStatsDelegate.cumulativeInputTokensFlow }
    val outputTokenCount: StateFlow<Long> by lazy { tokenStatsDelegate.cumulativeOutputTokensFlow }
    val perRequestTokenCount: StateFlow<Pair<Int, Int>?> by lazy { tokenStatsDelegate.perRequestTokenCountFlow }



    // 悬浮窗相关
    val isFloatingMode: StateFlow<Boolean> by lazy { floatingWindowDelegate.isFloatingMode }
    val moveTaskToBackEvents: SharedFlow<Unit> by lazy { floatingWindowDelegate.moveTaskToBackEvents }

    // 附件相关
    val attachments: StateFlow<List<AttachmentInfo>> by lazy { attachmentDelegate.attachments }

    // 聊天历史搜索状态
    private val _chatHistorySearchQuery = MutableStateFlow("")
    val chatHistorySearchQuery: StateFlow<String> = _chatHistorySearchQuery.asStateFlow()

    fun onChatHistorySearchQueryChange(query: String) {
        _chatHistorySearchQuery.value = query
    }

    fun setHistoryDisplayMode(mode: ChatHistoryDisplayMode) {
        _historyDisplayMode.value = mode
    }

    fun setAutoSwitchCharacterCard(enabled: Boolean) {
        _autoSwitchCharacterCard.value = enabled
    }

    fun toggleAutoSwitchCharacterCard() {
        setAutoSwitchCharacterCard(!_autoSwitchCharacterCard.value)
    }

    fun setAutoSwitchChatOnCharacterSelect(enabled: Boolean) {
        _autoSwitchChatOnCharacterSelect.value = enabled
    }

    private val _historyDisplayMode =
            MutableStateFlow(ChatHistoryDisplayMode.CURRENT_CHARACTER_ONLY)
    val historyDisplayMode: StateFlow<ChatHistoryDisplayMode> = _historyDisplayMode.asStateFlow()

    private val _autoSwitchCharacterCard = MutableStateFlow(false)
    val autoSwitchCharacterCard: StateFlow<Boolean> = _autoSwitchCharacterCard.asStateFlow()

    private val _autoSwitchChatOnCharacterSelect = MutableStateFlow(false)
    val autoSwitchChatOnCharacterSelect: StateFlow<Boolean> =
        _autoSwitchChatOnCharacterSelect.asStateFlow()
    
    // 总结状态
    val isSummarizing: StateFlow<Boolean> by lazy {
        if (::messageCoordinationDelegate.isInitialized) {
            messageCoordinationDelegate.isSummarizing
        } else {
            MutableStateFlow(false)
        }
    }
    val isSendTriggeredSummarizing: StateFlow<Boolean> by lazy {
        if (::messageCoordinationDelegate.isInitialized) {
            messageCoordinationDelegate.isSendTriggeredSummarizing
        } else {
            MutableStateFlow(false)
        }
    }
    /** Which chat [isSummarizing] and [isSendTriggeredSummarizing] are about; other chats are not held up. */
    val summarizingChatId: StateFlow<String?> by lazy {
        if (::messageCoordinationDelegate.isInitialized) {
            messageCoordinationDelegate.summarizingChatId
        } else {
            MutableStateFlow(null)
        }
    }
    val sendTriggeredSummarizingChatId: StateFlow<String?> by lazy {
        if (::messageCoordinationDelegate.isInitialized) {
            messageCoordinationDelegate.sendTriggeredSummarizingChatId
        } else {
            MutableStateFlow(null)
        }
    }
    /** Messages the user sent that wait for their chat's history summary, by chat. */
    val summaryHeldSends: StateFlow<Map<String, com.ai.assistance.operit.services.core.MessageCoordinationDelegate.SummaryHeldSend>> by lazy {
        if (::messageCoordinationDelegate.isInitialized) {
            messageCoordinationDelegate.summaryHeldSends
        } else {
            MutableStateFlow(emptyMap())
        }
    }

    // 添加一个用于跟踪附件面板状态的变量
    private val _attachmentPanelState = MutableStateFlow(false)
    val attachmentPanelState: StateFlow<Boolean> = _attachmentPanelState

    // 添加WebView显示状态的状态流
    private val _showWebView = MutableStateFlow(false)
    val showWebView: StateFlow<Boolean> = _showWebView.asStateFlow()

    private val _isWorkspacePreparing = MutableStateFlow(false)
    val isWorkspacePreparing: StateFlow<Boolean> = _isWorkspacePreparing.asStateFlow()

    // 添加工作区状态
    val isWorkspaceOpen: StateFlow<Boolean> by lazy {
        combine(currentChatId, chatHistories) { id, histories ->
            histories.find { it.id == id }?.workspace?.isNotBlank() == true
        }.stateIn(viewModelScope, SharingStarted.Eagerly, false)
    }

    // 添加AI电脑显示状态的状态流
    private val _showAiComputer = MutableStateFlow(false)
    val showAiComputer: StateFlow<Boolean> = _showAiComputer

    // 添加WebView刷新控制流 - 使用Int计数器避免重复刷新问题
    private val _webViewRefreshCounter = MutableStateFlow(0)
    val webViewRefreshCounter: StateFlow<Int> = _webViewRefreshCounter

    // 控制 @ mention 建议面板的可见性
    private val _showMentionSuggestionPanel = MutableStateFlow(false)
    private val _contextEditor = MutableStateFlow<com.ai.assistance.operit.ui.features.chat.components.ChatContextEditorTarget?>(null)
    val contextEditor = _contextEditor.asStateFlow()
    private val _contextEditorSaving = MutableStateFlow(false)
    val contextEditorSaving = _contextEditorSaving.asStateFlow()
    private var contextEditorRequest = 0L
    val resolvedChatContext get() = apiConfigDelegate.effectiveResolvedContext

    fun dismissContextEditor() { contextEditorRequest++; _contextEditor.value = null }

    fun openContextEditor(draft: String? = null) {
        val chatId = currentChatId.value ?: return
        val target = apiConfigDelegate.effectiveChatConfigTarget.value
        val configId = target.configId
        val revision = messageProcessingDelegate.draftRevision
        val request = ++contextEditorRequest
        viewModelScope.launch {
            try {
                val resolved = apiConfigDelegate.loadChatContext(chatId, configId,
                    target.modelIndex.takeIf { target.isResolved })
                if (currentChatId.value != chatId || request != contextEditorRequest) return@launch
                _contextEditor.value = com.ai.assistance.operit.ui.features.chat.components.ChatContextEditorTarget(
                    chatId, configId, resolved.policy, resolved.capacityK, draft, revision)
                hideMentionSuggestionPanel()
            } catch (e: CancellationException) { throw e
            } catch (e: Exception) {
                uiStateDelegate.showToast(context.getString(R.string.chat_context_save_failed))
            }
        }
    }

    fun saveContextEditor(policy: com.ai.assistance.operit.data.model.ChatContextPolicy) {
        val target = _contextEditor.value ?: return
        if (_contextEditorSaving.value || currentChatId.value != target.chatId) return
        _contextEditorSaving.value = true
        viewModelScope.launch {
            try {
                apiConfigDelegate.updateChatContextPolicy(target.chatId, target.configId) { policy }
                if (_contextEditor.value == target) _contextEditor.value = null
                clearShortcutDraft(target.chatId, target.draft, target.draftRevision)
                uiStateDelegate.showToast(context.getString(R.string.chat_context_saved))
            } catch (e: CancellationException) { throw e
            } catch (e: Exception) {
                uiStateDelegate.showToast(context.getString(R.string.chat_context_save_failed))
            } finally {
                _contextEditorSaving.value = false
            }
        }
    }

    private fun clearShortcutDraft(chatId: String, draft: String?, revision: Long) {
        if (draft != null && currentChatId.value == chatId && userMessage.value.text == draft &&
            userMessage.value.composition == null && messageProcessingDelegate.draftRevision == revision) {
            messageProcessingDelegate.updateUserMessage(TextFieldValue(""))
            hideMentionSuggestionPanel()
        }
    }

    fun executeChatShortcut(shortcut: com.ai.assistance.operit.ui.features.chat.util.ChatShortcut, draft: String, chatId: String?) {
        if (chatId == null || !composerReady(chatId)) return
        val revision = messageProcessingDelegate.draftRevision
        if (isCurrentTranscriptReadOnly() || userMessage.value.text != draft ||
            userMessage.value.composition != null) return
        val argument = com.ai.assistance.operit.ui.features.chat.util.chatShortcutArgument(draft, shortcut)
        if (!com.ai.assistance.operit.ui.features.chat.util.isValidShortcutArgument(shortcut, argument)) return
        if (shortcut == com.ai.assistance.operit.ui.features.chat.util.ChatShortcut.COMPACT) {
            if (isChatBusy(chatId)) {
                uiStateDelegate.showToast(context.getString(R.string.chat_shortcut_busy))
                return
            }
            messageCoordinationDelegate.manuallySummarizeConversation(chatId) {
                clearShortcutDraft(chatId, draft, revision)
            }
            hideMentionSuggestionPanel()
            return
        }
        if (argument.isEmpty()) {
            openContextEditor(draft)
            return
        }
        val configId = apiConfigDelegate.effectiveChatConfigTarget.value.configId
        viewModelScope.launch {
            try {
                apiConfigDelegate.updateChatContextPolicy(chatId, configId) { policy ->
                    when (shortcut) {
                        com.ai.assistance.operit.ui.features.chat.util.ChatShortcut.CONTEXT ->
                            policy.copy(windowK = requireNotNull(com.ai.assistance.operit.ui.features.chat.util.parseContextK(argument)), maxMode = false)
                        com.ai.assistance.operit.ui.features.chat.util.ChatShortcut.AUTO_COMPACT ->
                            policy.copy(compactAtK = com.ai.assistance.operit.ui.features.chat.util.parseContextK(argument), autoCompact = true)
                        com.ai.assistance.operit.ui.features.chat.util.ChatShortcut.MAX ->
                            policy.copy(maxMode = argument.equals("on", true))
                        else -> policy
                    }
                }
                clearShortcutDraft(chatId, draft, revision)
                uiStateDelegate.showToast(context.getString(R.string.chat_context_saved))
            } catch (e: CancellationException) { throw e
            } catch (e: Exception) {
                uiStateDelegate.showToast(context.getString(R.string.chat_context_save_failed))
            }
        }
    }
    val showMentionSuggestionPanel: StateFlow<Boolean> = _showMentionSuggestionPanel.asStateFlow()

    // 当前 @ mention 的搜索词
    private val _mentionSearchQuery = MutableStateFlow("")
    val mentionSearchQuery: StateFlow<String> = _mentionSearchQuery.asStateFlow()

    private val _mentionSuggestionTriggerChar = MutableStateFlow<Char?>(null)
    val mentionSuggestionTriggerChar: StateFlow<Char?> = _mentionSuggestionTriggerChar.asStateFlow()

    private val _workspaceCommandExecutionState =
        MutableStateFlow<WorkspaceCommandExecutionState?>(null)
    val workspaceCommandExecutionState: StateFlow<WorkspaceCommandExecutionState?> =
        _workspaceCommandExecutionState.asStateFlow()

    // 文件选择相关回调
    private var fileChooserCallback: ((Int, Intent?) -> Unit)? = null

    init {
        // Initialize delegates in correct order to avoid circular references
        initializeDelegates()
        viewModelScope.launch {
            currentChatId.collect { dismissContextEditor() }
        }
        // The quote chip follows the shown chat, like the draft text does.
        viewModelScope.launch {
            currentChatId.collect { syncReplyChat() }
        }
        // Messages sent here into Orbit's running reply show in the floating window too until their rows are in.
        viewModelScope.launch {
            pendingMessageQueueStore.states.collect { states ->
                com.ai.assistance.operit.services.floating.FloatingOrbit.publishAppSending(
                    states.flatMap { (chatId, state) ->
                        state.messages.filter { it.isSteering }.map {
                            com.ai.assistance.operit.services.floating.FloatingOrbit.Sending(
                                id = Long.MIN_VALUE / 2 - it.id, chatId = chatId,
                                content = it.steeringText ?: it.text, savedAt = it.savedAt, at = it.steeringAt,
                            )
                        }
                    },
                )
            }
        }
        setupComposerPredictions()

        // Setup additional components
        setupPermissionSystemCollection()
        setupAttachmentDelegateToastCollection()
        viewModelScope.launch {
            var previousIds: Set<String> = emptySet()
            chatHistories.collect { histories ->
                val ids = histories.mapTo(mutableSetOf()) { it.id }
                pendingMessageQueueStore.syncExistingChatIds(ids)
                // A deleted chat's quote goes with it (only chats seen before and gone now).
                syncReplyChats(deleted = previousIds - ids, back = ids - previousIds)
                previousIds = ids
            }
        }

        // 初始化语音服务
        initializeVoiceService()

        // 配置提示只跟随当前活跃聊天配置，避免被其他未使用配置误伤。
        viewModelScope.launch {
            combine(
                isApiConfigInitialized,
                activeChatModelConfig,
                activeChatConfigId,
                effectiveChatConfigTarget
            ) { initialized, config, activeConfigId, effectiveConfigTarget ->
                initialized &&
                    config != null &&
                    config.id == activeConfigId &&
                    effectiveConfigTarget.isResolved &&
                    effectiveConfigTarget.configId == activeConfigId &&
                    ApiProviderType.fromProviderTypeId(config.apiProviderTypeId) ==
                        ApiProviderType.DEEPSEEK &&
                    ApiProviderConfigs.requiresApiKey(
                        ApiProviderType.DEEPSEEK,
                        config.apiEndpoint
                    ) &&
                    !ApiKeyFormatValidator.hasUsableKey(config)
            }.collect { shouldShow ->
                _shouldShowConfigDialog.value = shouldShow
            }
        }
    }

    private fun initializeDelegates() {
        mainChatCore = chatRuntimeHolder.getCore(ChatRuntimeSlot.MAIN)
        uiStateDelegate = mainChatCore.getUiStateDelegate()
        tokenStatsDelegate = mainChatCore.getTokenStatisticsDelegate()
        apiConfigDelegate = mainChatCore.getApiConfigDelegate()
        attachmentDelegate = mainChatCore.getAttachmentDelegate()
        chatHistoryDelegate = mainChatCore.getChatHistoryDelegate()
        messageProcessingDelegate = mainChatCore.getMessageProcessingDelegate()
        messageCoordinationDelegate = mainChatCore.getMessageCoordinationDelegate()

        enhancedAiService = mainChatCore.getEnhancedAiService()
        val bridge = object : ChatServiceUiBridge {
                    override fun updateWebServerForCurrentChat(chatId: String) {
                        this@ChatViewModel.updateWebServerForCurrentChat(chatId)
                    }

                    override fun resetAttachmentPanelState() {
                        this@ChatViewModel.resetAttachmentPanelState()
                    }

                    override fun clearReplyToMessage(chatId: String?) {
                        setReplyFor(chatId, null)
                    }

                    override fun getReplyToMessage(chatId: String?): ChatMessage? = replyFor(chatId)

                    override fun restoreReplyToMessage(message: ChatMessage, chatId: String?) {
                        setReplyFor(chatId, message)
                    }
                }
        coreUiBridge = bridge
        // Another screen's view model may share this core (an audit record over Orbit's chat): its
        // leaving gives the core back to this one, so the quote here is never read as none.
        mainChatCore.attachUi(
            bridge,
            speak = { text, interrupt, chatId -> speakMessage(text, interrupt, chatId) },
            onServiceReady = { service ->
                enhancedAiService = service
                setupInputProcessingStateListener(service)
            },
        )

        floatingWindowDelegate =
                FloatingWindowDelegate(
                        context = context,
                        coroutineScope = viewModelScope,
                        inputProcessingState = this.currentChatInputProcessingState
                )
    }

    private fun setupPermissionSystemCollection() {
        viewModelScope.launch {
            // The stop carries both settings, and the level the rest of the app reads follows it.
            toolPermissionSystem.permissionStopFlow.collect { stop ->
                uiStateDelegate.updateMasterPermissionStop(stop)
            }
        }
    }

    private fun setupAttachmentDelegateToastCollection() {
        viewModelScope.launch {
            attachmentDelegate.toastEvent.collect { message -> uiStateDelegate.showToast(message) }
        }
    }

    private fun checkIfShouldCreateNewChat() {
        viewModelScope.launch {
            // 检查历史记录加载后是否需要创建新聊天
            if (chatHistoryDelegate.checkIfShouldCreateNewChat() && isConfigured.value) {
                chatHistoryDelegate.createNewChat()
            }
        }
    }

    /** 设置服务相关的流收集逻辑 */
    /**
     * 设置输入处理状态监听
     * 当 EnhancedAIService 初始化或更新时调用
     */
    private fun setupInputProcessingStateListener(service: EnhancedAIService) {
        AppLogger.d(TAG, "EnhancedAIService 已就绪，开始监听输入处理状态")
        inputProcessingStateListenerJob?.cancel()
        inputProcessingStateListenerJob = viewModelScope.launch {
            try {
                service.inputProcessingState.collect { state ->
                    if (::messageProcessingDelegate.isInitialized && messageProcessingDelegate.isLoading.value) {
                        return@collect
                    }
                    if (state is InputProcessingState.Completed && 
                        ::messageCoordinationDelegate.isInitialized &&
                        (messageCoordinationDelegate.isSummarizing.value ||
                         messageCoordinationDelegate.isSendTriggeredSummarizing.value)
                    ) {
                        val targetChatId =
                            if (messageCoordinationDelegate.isSummarizing.value) {
                                messageCoordinationDelegate.summarizingChatId.value
                            } else {
                                messageCoordinationDelegate.sendTriggeredSummarizingChatId.value
                            }

                        if (targetChatId != null) {
                            messageProcessingDelegate.setInputProcessingStateForChat(
                                targetChatId,
                                InputProcessingState.Summarizing(context.getString(R.string.chat_summarizing_memory),
                                    messageCoordinationDelegate.manualCompactRun?.takeIf { it.chatId == targetChatId })
                            )
                        }
                    } else if (::messageProcessingDelegate.isInitialized) {
                        val currentChatId = chatHistoryDelegate.currentChatId.value
                        if (currentChatId != null) {
                            if (messageCoordinationDelegate.manualCompactRun?.chatId == currentChatId) return@collect
                            messageProcessingDelegate.setInputProcessingStateForChat(currentChatId, state)
                        }
                    }
                }
            } catch (e: CancellationException) {
                AppLogger.d(TAG, "输入处理状态监听已取消")
            } catch (e: Exception) {
                AppLogger.e(TAG, "输入处理状态收集出错: ${e.message}", e)
                uiStateDelegate.showErrorMessage(context.getString(R.string.chat_input_processing_collect_failed, e.message ?: ""))
            }
        }
    }

    // API配置相关方法
    fun updateApiKey(key: String) = apiConfigDelegate.updateApiKey(key)

    fun updateApiEndpoint(endpoint: String) = apiConfigDelegate.updateApiEndpoint(endpoint)

    fun updateModelName(modelName: String) = apiConfigDelegate.updateModelName(modelName)

    fun updateApiProviderType(providerType: ApiProviderType) = apiConfigDelegate.updateApiProviderType(providerType)
    fun saveApiSettings() = apiConfigDelegate.saveApiSettings()
    suspend fun saveDeepSeekConfiguration(configId: String, apiKey: String) {
        apiConfigDelegate.saveDeepSeekConfiguration(configId, apiKey)
    }
    fun useDefaultConfig() {
        invalidateCurrentComposerPrediction()
        if (apiConfigDelegate.useDefaultConfig()) {
            uiStateDelegate.showToast(context.getString(R.string.chat_use_default_config_continue))
        } else {
            // 修改：使用错误弹窗而不是Toast显示配置错误
            uiStateDelegate.showErrorMessage(context.getString(R.string.chat_default_config_incomplete))
        }
    }
    fun toggleFeature(featureKey: String) {
        apiConfigDelegate.toggleFeature(featureKey)
    }

    // 切换思考模式的方法现在委托给ApiConfigDelegate
    fun toggleThinkingMode() {
        onPredictionThinkingChanged()
        apiConfigDelegate.toggleThinkingMode()
    }

    fun setThinkingMode(enabled: Boolean) {
        onPredictionThinkingChanged()
        apiConfigDelegate.setThinkingMode(enabled)
    }
    fun updateThinkingQualityLevel(level: Int) {
        onPredictionThinkingChanged()
        apiConfigDelegate.updateThinkingQualityLevel(level)
    }

    /** The composer's thinking level: only [chatId] changes, other chats keep theirs. */
    fun updateChatThinkingQualityLevel(chatId: String?, level: Int) {
        onPredictionThinkingChanged()
        com.ai.assistance.operit.ui.features.orbit.selectChatThinkingLevel(context, chatId, level)
    }

    // 切换记忆自动更新的方法现在委托给ApiConfigDelegate
    fun toggleMemoryAutoUpdate() {
        apiConfigDelegate.toggleMemoryAutoUpdate()
    }

    // 更新上下文长度
    fun updateContextLength(length: Float) {
        apiConfigDelegate.updateContextLength(length)
    }

    fun updateMaxContextLength(length: Float) {
        apiConfigDelegate.updateMaxContextLength(length)
    }

    fun toggleEnableMaxContextMode() {
        apiConfigDelegate.toggleEnableMaxContextMode()
    }

    fun updateSummaryTokenThreshold(threshold: Float) {
        apiConfigDelegate.updateSummaryTokenThreshold(threshold)
    }

    fun toggleEnableSummary() {
        apiConfigDelegate.toggleEnableSummary()
    }

    fun toggleEnableSummaryByMessageCount() {
        apiConfigDelegate.toggleEnableSummaryByMessageCount()
    }

    fun updateSummaryMessageCountThreshold(threshold: Int) {
        apiConfigDelegate.updateSummaryMessageCountThreshold(threshold)
    }

    fun toggleTools() {
        invalidateCurrentComposerPrediction()
        apiConfigDelegate.toggleTools()
    }

    fun saveToolPromptVisibility(toolName: String, isVisible: Boolean) {
        invalidateCurrentComposerPrediction()
        apiConfigDelegate.saveToolPromptVisibility(toolName, isVisible)
    }

    fun saveToolPromptVisibilityMap(visibilityMap: Map<String, Boolean>) {
        invalidateCurrentComposerPrediction()
        apiConfigDelegate.saveToolPromptVisibilityMap(visibilityMap)
    }

    val toolPromptOrder: StateFlow<List<String>> by lazy { apiConfigDelegate.toolPromptOrder }

    fun saveToolPromptOrder(order: List<String>) {
        invalidateCurrentComposerPrediction()
        apiConfigDelegate.saveToolPromptOrder(order)
    }

    fun toggleDisableStreamOutput() {
        apiConfigDelegate.toggleDisableStreamOutput()
    }

    fun toggleDisableUserPreferenceDescription() {
        invalidateCurrentComposerPrediction()
        apiConfigDelegate.toggleDisableUserPreferenceDescription()
    }

    // 聊天历史相关方法
    fun createNewChat(
        characterCardName: String? = null,
        characterGroupId: String? = null,
        inheritGroupFromCurrent: Boolean = true,
    ) {
        invalidateCurrentComposerPrediction()
        chatHistoryDelegate.createNewChat(
            characterCardName = characterCardName,
            characterGroupId = characterGroupId,
            inheritGroupFromCurrent = inheritGroupFromCurrent,
        )
    }

    fun createFolderWithInitialChat(
        parentFolderId: String?,
        folderName: String,
        characterCardName: String?,
        characterGroupId: String?,
        onResult: (Result<String>) -> Unit,
    ) {
        chatHistoryDelegate.createFolderWithInitialChat(
            parentFolderId = parentFolderId,
            folderName = folderName,
            characterCardName = characterCardName,
            characterGroupId = characterGroupId,
            onResult = onResult,
        )
    }

    /** [refreshWorkspace] is false for a chat shown inside Orbit, which never shows the chat page's workspace. */
    fun switchChat(chatId: String, scrollToBottom: Boolean = true, refreshWorkspace: Boolean = true) {
        invalidateCurrentComposerPrediction()
        messageProcessingDelegate.invalidateComposerPrediction(chatId)
        chatHistoryDelegate.switchChat(chatId, scrollToBottom = scrollToBottom)
        chatRuntimeHolder.syncMainChatSelectionToFloating(chatId)

        // 如果当前WebView正在显示，则更新工作区并触发刷新
        if (refreshWorkspace && _showWebView.value) {
            viewModelScope.launch {
                try {
                    prepareWorkspaceServerForCurrentChat(chatId)
                    refreshWebView()
                } catch (e: Exception) {
                    AppLogger.e(TAG, "切换聊天后更新工作区服务失败", e)
                    uiStateDelegate.showErrorMessage(
                        context.getString(R.string.chat_update_workspace_server_failed, e.message ?: "")
                    )
                }
            }
        }

        if (_autoSwitchCharacterCard.value) {
            viewModelScope.launch {
                autoSwitchCharacterTargetForChat(chatId)
            }
        }
    }

    /**
     * 仅切换主聊天页的内存态，不改全局 currentChatId。
     *
     * 隐藏审计 transcript 使用此路径，退出或进程重启后仍以用户原来的可见聊天为全局选择。
     */
    fun switchChatLocally(chatId: String, scrollToBottom: Boolean = false) {
        invalidateCurrentComposerPrediction()
        messageProcessingDelegate.invalidateComposerPrediction(chatId)
        chatHistoryDelegate.switchChat(
            chatId = chatId,
            syncToGlobal = false,
            scrollToBottom = scrollToBottom,
        )
    }

    fun loadOlderMessagesForCurrentChat(preserveTail: Boolean = false, hiddenSteps: Set<Long> = emptySet()) {
        viewModelScope.launch {
            chatHistoryDelegate.loadOlderMessagesForCurrentChat(preserveTail, hiddenSteps = hiddenSteps)
        }
    }

    fun loadNewerMessagesForCurrentChat(hiddenSteps: Set<Long> = emptySet()) {
        viewModelScope.launch {
            chatHistoryDelegate.loadNewerMessagesForCurrentChat(hiddenSteps = hiddenSteps)
        }
    }

    fun showLatestMessagesForCurrentChat() {
        viewModelScope.launch {
            chatHistoryDelegate.showLatestMessagesForCurrentChat()
        }
    }

    suspend fun loadChatMessageLocatorPreviews(
        chatId: String,
        query: String = "",
    ): List<ChatMessageLocatorPreview> =
        chatHistoryDelegate.loadChatMessageLocatorPreviews(chatId, query)

    suspend fun revealMessageForCurrentChat(targetTimestamp: Long): Boolean =
        chatHistoryDelegate.revealMessageForCurrentChat(targetTimestamp)

    fun deleteChatHistory(chatId: String) {
        invalidateCurrentComposerPrediction(chatId)
        chatHistoryDelegate.deleteChatHistory(chatId) { deleted ->
            if (deleted) {
                pendingMessageQueueStore.removeChat(chatId)
                TranscriptExpansionState.clear(chatId)
            } else {
                uiStateDelegate.showToast(context.getString(R.string.chat_locked_cannot_delete))
            }
        }
    }

    fun clearCurrentChat() {
        invalidateCurrentComposerPrediction()
        chatHistoryDelegate.clearCurrentChat { deleted, deletedChatId ->
            if (deleted) {
                deletedChatId?.let {
                    pendingMessageQueueStore.removeChat(it)
                    TranscriptExpansionState.clear(it)
                }
                uiStateDelegate.showToast(context.getString(R.string.chat_cleared))
            } else {
                uiStateDelegate.showToast(context.getString(R.string.chat_locked_cannot_delete))
            }
        }
    }
    fun toggleChatHistorySelector() = chatHistoryDelegate.toggleChatHistorySelector()
    fun showChatHistorySelector(show: Boolean) {
        chatHistoryDelegate.showChatHistorySelector(show)
    }

    fun switchActiveCharacterTarget(target: CharacterSelectorTarget) {
        invalidateCurrentComposerPrediction()
        viewModelScope.launch {
            when (target) {
                is CharacterSelectorTarget.CharacterCardTarget -> {
                    activePromptManager.setActivePrompt(ActivePrompt.CharacterCard(target.id))
                }
                is CharacterSelectorTarget.CharacterGroupTarget -> {
                    activePromptManager.setActivePrompt(ActivePrompt.CharacterGroup(target.id))
                }
            }

            if (_autoSwitchChatOnCharacterSelect.value) {
                autoSwitchChatForCharacterTarget(target)
            }
        }
    }

    private suspend fun autoSwitchCharacterTargetForChat(chatId: String) {
        val targetHistory = chatHistories.value.firstOrNull { it.id == chatId } ?: return
        runCatching {
            activePromptManager.activateForChatBinding(
                characterCardName = targetHistory.characterCardName,
                characterGroupId = targetHistory.characterGroupId
            )
        }.onFailure { throwable ->
            AppLogger.w(TAG, "Auto switch character target failed: ${throwable.message}")
        }
    }

    private suspend fun autoSwitchChatForCharacterTarget(target: CharacterSelectorTarget) {
        runCatching {
            when (target) {
                is CharacterSelectorTarget.CharacterCardTarget -> {
                    val targetCard = characterCardManager.getCharacterCard(target.id)
                    val latestChat = findLatestChatForCharacterCard(targetCard)
                    if (latestChat != null) {
                        switchChat(latestChat.id)
                    } else {
                        chatHistoryDelegate.createNewChat(characterCardId = target.id)
                    }
                }
                is CharacterSelectorTarget.CharacterGroupTarget -> {
                    val targetGroupId = target.id.trim()
                    val latestChat =
                        chatHistories.value
                            .asSequence()
                            .filter { history ->
                                history.characterGroupId?.trim() == targetGroupId
                            }
                            .maxByOrNull { it.updatedAt }
                    if (latestChat != null) {
                        switchChat(latestChat.id)
                    } else {
                        chatHistoryDelegate.createNewChat(characterGroupId = targetGroupId)
                    }
                }
            }
        }.onFailure { throwable ->
            AppLogger.w(TAG, "Auto switch chat for character target failed: ${throwable.message}")
        }
    }

    private fun findLatestChatForCharacterCard(targetCard: com.ai.assistance.operit.data.model.CharacterCard): ChatHistory? {
        val targetCardName = targetCard.name.trim()
        return chatHistories.value
            .asSequence()
            .filter { history ->
                val historyGroupId = history.characterGroupId?.trim()?.takeIf { it.isNotBlank() }
                if (!historyGroupId.isNullOrBlank()) {
                    return@filter false
                }
                val historyCardName = history.characterCardName?.trim()?.takeIf { it.isNotBlank() }
                if (targetCard.isDefault) {
                    historyCardName == null || historyCardName == targetCardName
                } else {
                    historyCardName == targetCardName
                }
            }
            .maxByOrNull { it.updatedAt }
    }

    private fun isCurrentTranscriptReadOnly(): Boolean {
        val chatId = currentChatId.value ?: return false
        return chatHistories.value.firstOrNull { it.id == chatId }?.chatKind ==
            ChatKind.SUBAGENT.name
    }

    /** 创建对话分支 */
    fun createBranch(upToMessageTimestamp: Long? = null) {
        invalidateCurrentComposerPrediction()
        if (isCurrentTranscriptReadOnly()) return
        chatHistoryDelegate.createBranch(upToMessageTimestamp)
        uiStateDelegate.showToast(context.getString(R.string.chat_branch_created))
    }

    /** 插入总结 */
    fun insertSummary(message: ChatMessage) {
        invalidateCurrentComposerPrediction()
        if (isCurrentTranscriptReadOnly()) return
        performInsertSummary(message)
    }

    private fun performInsertSummary(message: ChatMessage) {
        viewModelScope.launch {
            try {
                // 获取当前会话ID并绑定
                val currentChatId = chatHistoryDelegate.currentChatId.value
                if (currentChatId == null) {
                    uiStateDelegate.showToast(context.getString(R.string.chat_no_active_conversation))
                    return@launch
                }
                if (message.sender != "user" && message.sender != "ai") {
                    uiStateDelegate.showToast(context.getString(R.string.chat_no_messages_to_summarize))
                    return@launch
                }
                
                // 设置输入处理状态（按chatId隔离）
                messageProcessingDelegate.setInputProcessingStateForChat(
                    currentChatId,
                    InputProcessingState.Summarizing(context.getString(R.string.chat_summarizing_generating))
                )

                val beforeTimestamp = if (message.sender == "ai") message.timestamp else null
                val afterTimestamp = if (message.sender == "user") message.timestamp else null
                val messagesToSummarize =
                    chatHistoryDelegate
                        .loadMessagesForSummaryInsertion(
                            chatId = currentChatId,
                            beforeTimestampExclusive = afterTimestamp,
                            upToTimestampInclusive = beforeTimestamp,
                        ).filter { it.sender == "user" || it.sender == "ai" }

                if (messagesToSummarize.isEmpty()) {
                    uiStateDelegate.showToast(context.getString(R.string.chat_no_messages_to_summarize))
                    messageProcessingDelegate.setInputProcessingStateForChat(currentChatId, InputProcessingState.Idle)
                    return@launch
                }
                
                // 显示生成中提示
                uiStateDelegate.showToast(context.getString(R.string.chat_summarizing_generating))
                
                // 调用AI生成总结
                if (enhancedAiService == null) {
                    uiStateDelegate.showToast(context.getString(R.string.chat_ai_service_not_initialized))
                    messageProcessingDelegate.setInputProcessingStateForChat(currentChatId, InputProcessingState.Idle)
                    return@launch
                }

                // 检查是否是群聊
                val currentChat = chatHistoryDelegate.chatHistories.value.firstOrNull { it.id == currentChatId }
                val isGroupChat = currentChat?.characterGroupId != null
                val summaryConfig = messageCoordinationDelegate.readSummaryConfig(currentChatId)

                val summaryMessage = AIMessageManager.summarizeMemory(
                    enhancedAiService!!,
                    messagesToSummarize,
                    chatId = currentChatId,
                    autoContinue = false,
                    isGroupChat = isGroupChat,
                    summaryConfig = summaryConfig
                )

                if (summaryMessage != null) {
                    // 插入总结消息
                    chatHistoryDelegate.addSummaryMessage(
                        summaryMessage = summaryMessage.let {
                            val text = com.ai.assistance.operit.core.agent.collaboration.CollaborationCoordinator
                                .checkpoint(currentChatId, it.content)
                            if (text === it.content) it else it.copy(content = text)
                        },
                        beforeTimestamp = beforeTimestamp,
                        afterTimestamp = afterTimestamp,
                        chatIdOverride = currentChatId,
                    )

                    messageCoordinationDelegate.refreshStableContextWindow(chatId = currentChatId)

                    uiStateDelegate.showToast(context.getString(R.string.chat_summary_inserted))
                } else {
                    uiStateDelegate.showToast(context.getString(R.string.chat_summary_generation_failed))
                }
                
                // 清除输入处理状态
                messageProcessingDelegate.setInputProcessingStateForChat(currentChatId, InputProcessingState.Idle)
            } catch (e: CancellationException) {
                AppLogger.d(TAG, "插入总结已取消")
                val currentChatId = chatHistoryDelegate.currentChatId.value
                if (currentChatId != null) {
                    messageProcessingDelegate.setInputProcessingStateForChat(
                        currentChatId,
                        InputProcessingState.Idle
                    )
                }
            } catch (e: Exception) {
                AppLogger.e(TAG, "插入总结时发生错误", e)
                uiStateDelegate.showToast(context.getString(R.string.chat_insert_summary_failed, e.message ?: ""))
                // 发生错误时也需要清除状态
                val currentChatId = chatHistoryDelegate.currentChatId.value
                if (currentChatId != null) {
                    messageProcessingDelegate.setInputProcessingStateForChat(currentChatId, InputProcessingState.Idle)
                }
            }
        }
    }

    /** 删除单条消息 */
    fun deleteMessage(index: Int) {
        invalidateCurrentComposerPrediction()
        if (isCurrentTranscriptReadOnly()) return
        AppLogger.d(TAG, "准备删除消息，索引: $index")
        val chatIdSnapshot = chatHistoryDelegate.currentChatId.value
        val historySnapshot = chatHistoryDelegate.chatHistory.value
        val timestampSnapshot = historySnapshot.getOrNull(index)?.timestamp
        if (chatIdSnapshot != null && timestampSnapshot != null) {
            chatHistoryDelegate.deleteMessageByTimestamp(chatIdSnapshot, timestampSnapshot)
        } else {
            chatHistoryDelegate.deleteMessage(index)
        }
    }

    /** 从指定索引删除后续所有消息 */
    fun deleteMessagesFrom(index: Int) {
        invalidateCurrentComposerPrediction()
        if (isCurrentTranscriptReadOnly()) return
        viewModelScope.launch {
            AppLogger.d(TAG, "准备从索引 $index 开始删除后续消息")
            chatHistoryDelegate.deleteMessagesFrom(index)
        }
    }

    /** 批量删除消息 */
    fun deleteMessagesByTimestamp(timestamps: Set<Long>) {
        invalidateCurrentComposerPrediction()
        if (isCurrentTranscriptReadOnly()) return
        val chatId = chatHistoryDelegate.currentChatId.value ?: return
        viewModelScope.launch {
            chatHistoryDelegate.deleteMessagesByTimestamps(chatId, timestamps.toList())
        }
    }

    /**
     * Sends again an Orbit message that never reached the model, with exactly the same content.
     * It is saved again under its own time, so it is never deleted: if the send cannot start, it
     * simply stays, still marked. A marked message is always the newest the user sent (a later
     * turn that reached the model clears the marks), so its reply lands right after it.
     * False when the chat is replying now and nothing was started.
     */
    fun resendUnsentMessage(chatId: String, message: ChatMessage, admissionAllowed: () -> Boolean): Boolean {
        invalidateCurrentComposerPrediction()
        if (!admissionAllowed() || !composerReady(chatId) || isCurrentTranscriptReadOnly() || message.sender != "user") return false
        if (isChatBusy(chatId)) {
            showToast(context.getString(R.string.orbit_resend_busy))
            return false
        }
        viewModelScope.launch {
            // A failed turn may have left an empty reply row behind.
            val emptyReplies = chatHistoryDelegate.chatHistory.value
                .filter { it.timestamp > message.timestamp && it.sender == "ai" && it.content.isBlank() }
                .map { it.timestamp }
            // Kept off the destructive delete: that one also clears the chat's todos.
            chatHistoryDelegate.removeResentLeftovers(chatId, emptyReplies)
            // Sent as the latest message, as a messenger does; the turn drops the old copy once the
            // new one is saved, so the model gets it once and the reply comes right after it.
            messageCoordinationDelegate.trySendUserMessageToExistingChat(
                promptFunctionType = PromptFunctionType.CHAT,
                chatId = chatId,
                messageText = message.content,
                turnOptions = com.ai.assistance.operit.data.model.ChatTurnOptions(
                    useComposerReply = false,
                    resendsMessageTimestamp = message.timestamp,
                ),
                prebuiltUserMessage = ChatMessage(sender = "user", content = message.content),
                // The message is already in the chat; a summary held for it would save a copy and
                // could hand it to the input box. The next ordinary send summarizes if needed.
                skipSummaryCheck = true,
                admissionAllowed = { admissionAllowed() && composerReady(chatId) },
                onComposerResult = { accepted -> if (!accepted) showToast(context.getString(R.string.orbit_resend_busy)) },
            )
        }
        return true
    }

    fun deleteMessages(indices: Set<Int>) {
        invalidateCurrentComposerPrediction()
        if (isCurrentTranscriptReadOnly()) return
        viewModelScope.launch {
            AppLogger.d(TAG, "准备批量删除消息，索引: $indices")
            val chatIdSnapshot = chatHistoryDelegate.currentChatId.value
            if (chatIdSnapshot == null) {
                uiStateDelegate.showToast(context.getString(R.string.chat_no_active_conversation))
                return@launch
            }

            val historySnapshot = chatHistoryDelegate.chatHistory.value
            val sortedIndices = indices.sortedDescending()
            val timestamps = mutableListOf<Long>()
            for (index in sortedIndices) {
                val message = historySnapshot.getOrNull(index)
                if (message == null) {
                    AppLogger.w(TAG, "批量删除消息索引无效: index=$index, historySize=${historySnapshot.size}")
                    uiStateDelegate.showErrorMessage(context.getString(R.string.chat_invalid_message_index))
                    return@launch
                }
                timestamps += message.timestamp
            }

            chatHistoryDelegate.deleteMessagesByTimestamps(chatIdSnapshot, timestamps)
            AppLogger.d(TAG, "批量删除完成")
        }
    }

    fun setMessageFavorite(timestamp: Long, isFavorite: Boolean) {
        chatHistoryDelegate.setMessageFavorite(timestamp, isFavorite)
    }

    /** 分享消息为图片 */
    fun shareMessages(
        context: Context,
        messageIndices: Set<Int>,
        userMessageColor: Color,
        aiMessageColor: Color,
        userTextColor: Color,
        aiTextColor: Color,
        systemMessageColor: Color,
        systemTextColor: Color,
        thinkingBackgroundColor: Color,
        thinkingTextColor: Color,
        chatStyle: ChatStyle,
        cursorUserBubbleLiquidGlass: Boolean = false,
        cursorUserBubbleWaterGlass: Boolean = false,
        bubbleUserBubbleLiquidGlass: Boolean = false,
        bubbleUserBubbleWaterGlass: Boolean = false,
        bubbleAiBubbleLiquidGlass: Boolean = false,
        bubbleAiBubbleWaterGlass: Boolean = false,
        initialThinkingExpanded: Boolean = false,
        expandThinkToolsGroups: Boolean = false,
        includeBackground: Boolean = true,
        borderWidthDp: Float = 1.5f,
        forceShowThinkingProcess: Boolean = false,
        onSuccess: (Uri) -> Unit,
        onError: (String) -> Unit
    ) {
        viewModelScope.launch {
            try {
                AppLogger.d(TAG, "开始生成分享图片，消息索引: $messageIndices")
                
                // 获取当前聊天历史
                val currentHistory = chatHistoryDelegate.chatHistory.value
                
                // 验证索引有效性
                if (messageIndices.any { it < 0 || it >= currentHistory.size }) {
                    onError(context.getString(R.string.chat_invalid_message_index))
                    return@launch
                }
                
                // 获取选中的消息
                val selectedMessages = messageIndices.sorted().map { currentHistory[it] }
                
                AppLogger.d(TAG, "准备生成图片，选中消息数量: ${selectedMessages.size}")
                
                // 生成图片（内部会自动处理线程切换）
                val imageFile = MessageImageGenerator
                    .generateMessageImage(
                        context = context,
                        messages = selectedMessages,
                        userMessageColor = userMessageColor,
                        aiMessageColor = aiMessageColor,
                        userTextColor = userTextColor,
                        aiTextColor = aiTextColor,
                        systemMessageColor = systemMessageColor,
                        systemTextColor = systemTextColor,
                        thinkingBackgroundColor = thinkingBackgroundColor,
                        thinkingTextColor = thinkingTextColor,
                        chatStyle = chatStyle,
                        cursorUserBubbleLiquidGlass = cursorUserBubbleLiquidGlass,
                        cursorUserBubbleWaterGlass = cursorUserBubbleWaterGlass,
                        bubbleUserBubbleLiquidGlass = bubbleUserBubbleLiquidGlass,
                        bubbleUserBubbleWaterGlass = bubbleUserBubbleWaterGlass,
                        bubbleAiBubbleLiquidGlass = bubbleAiBubbleLiquidGlass,
                        bubbleAiBubbleWaterGlass = bubbleAiBubbleWaterGlass,
                        initialThinkingExpanded = initialThinkingExpanded,
                        expandThinkToolsGroups = expandThinkToolsGroups,
                        includeBackground = includeBackground,
                        borderWidthDp = borderWidthDp,
                        forceShowThinkingProcess = forceShowThinkingProcess
                    )
                
                AppLogger.d(TAG, "图片文件生成成功: ${imageFile.absolutePath}, 大小: ${imageFile.length()} bytes")
                
                // 使用 FileProvider 获取 Uri
                val uri = FileProvider.getUriForFile(
                    context,
                    "${context.packageName}.fileprovider",
                    imageFile
                )
                
                AppLogger.d(TAG, "Uri 获取成功: $uri")
                
                onSuccess(uri)
                
            } catch (e: Exception) {
                AppLogger.e(TAG, "生成分享图片失败", e)
                onError(context.getString(R.string.chat_generate_share_image_failed, e.message ?: ""))
            }
        }
    }

    fun saveCurrentChat() {
        viewModelScope.launch {
            val (inputTokens, outputTokens) = tokenStatsDelegate.getCumulativeTokenCounts()
            val currentWindowSize = tokenStatsDelegate.getLastCurrentWindowSize()
            chatHistoryDelegate.saveCurrentChat(inputTokens, outputTokens, currentWindowSize)
        }
    }

    // 添加消息编辑方法
    fun updateMessage(index: Int, editedMessage: ChatMessage) {
        invalidateCurrentComposerPrediction()
        if (isCurrentTranscriptReadOnly()) return
        viewModelScope.launch {
            try {
                val currentHistory = chatHistoryDelegate.chatHistory.value
                if (currentHistory.getOrNull(index) == null) {
                    uiStateDelegate.showErrorMessage(context.getString(R.string.chat_invalid_message_index))
                    return@launch
                }

                // 直接在数据库中更新该条消息
                chatHistoryDelegate.addMessageToChat(
                    editedMessage,
                    clearTodosAfterUpdate = true,
                )

                messageCoordinationDelegate.refreshStableContextWindow(chatId = currentChatId.value)

                // 显示成功提示
                uiStateDelegate.showToast(context.getString(R.string.chat_message_updated))
            } catch (e: Exception) {
                AppLogger.e(TAG, "更新消息失败", e)
                uiStateDelegate.showErrorMessage(context.getString(R.string.chat_update_message_failed, e.message ?: ""))
            }
        }
    }

    /**
     * 修改记忆：一次保存回复正文和它这一轮的协作消息。
     *
     * 协作消息各自写回自己那条，绝不并进 AI 正文——模型下一轮仍然把子代理的话读成子代理说的，
     * 而不是当成自己说过的；删除同理，删掉的就是那条消息本身。
     */
    fun saveMemoryEdit(
        chatId: String,
        editedMessage: ChatMessage,
        fragmentContents: Map<Long, String>,
        deletedFragments: Set<Long>,
        onDone: (saved: Boolean) -> Unit,
    ) {
        if (isCurrentTranscriptReadOnly()) return onDone(false)
        viewModelScope.launch {
            var saved = false
            try {
                val currentHistory = chatHistoryDelegate.chatHistory.value
                // 写入绑在打开编辑器时的会话与那一行上：中途切会话或窗口刷新都不该落到别处。
                val fragmentUpdates = fragmentContents.map { (timestamp, content) ->
                    currentHistory.firstOrNull { it.timestamp == timestamp }
                        ?.copy(content = content, contentStream = null)
                }
                if (chatHistoryDelegate.currentChatId.value != chatId ||
                    currentHistory.none { it.timestamp == editedMessage.timestamp } ||
                    fragmentUpdates.any { it == null }
                ) {
                    showEditTargetGone()
                    return@launch
                }

                // Checked again where it is written: a message deleted meanwhile is not brought back.
                if (!chatHistoryDelegate.saveMemoryEdit(
                        chatId, editedMessage, fragmentUpdates.filterNotNull(), deletedFragments,
                    )
                ) {
                    showEditTargetGone()
                    return@launch
                }
                saved = true

                // A deletion already refreshed the context along with the window.
                if (deletedFragments.isEmpty()) {
                    messageCoordinationDelegate.refreshStableContextWindow(chatId = chatId)
                }

                uiStateDelegate.showToast(context.getString(R.string.chat_message_updated))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                AppLogger.e(TAG, "保存修改记忆失败", e)
                // Once stored, only the context refresh failed: the edit is kept and not reported lost.
                if (!saved) {
                    uiStateDelegate.showErrorMessage(
                        context.getString(R.string.chat_update_message_failed, e.message ?: ""),
                    )
                }
            } finally {
                onDone(saved)
            }
        }
    }

    /** The message an editor was opened on is no longer where it was; nothing was saved. */
    fun showEditTargetGone() {
        uiStateDelegate.showErrorMessage(context.getString(R.string.chat_invalid_message_index))
    }

    fun regenerateSingleAiMessage(index: Int) {
        invalidateCurrentComposerPrediction()
        if (isCurrentTranscriptReadOnly()) return
        viewModelScope.launch {
            try {
                messageCoordinationDelegate.regenerateSingleAiMessage(index)
            } catch (e: CancellationException) {
                AppLogger.d(TAG, "单条重新生成已取消")
            } catch (e: Exception) {
                AppLogger.e(TAG, "单条重新生成失败", e)
                uiStateDelegate.showErrorMessage(
                    context.getString(
                        R.string.chat_regenerate_single_failed,
                        // A failed regeneration can be the turn a permission denial stopped, so the
                        // dialog reports the same conclusion the transcript does.
                        e.message?.let { permissionDenialDisplayText(context, it) }.orEmpty(),
                    ),
                )
            }
        }
    }

    fun switchMessageVariant(index: Int, targetVariantIndex: Int) {
        invalidateCurrentComposerPrediction()
        if (isCurrentTranscriptReadOnly()) return
        viewModelScope.launch {
            try {
                val currentHistory = chatHistoryDelegate.chatHistory.value
                val targetMessage = currentHistory.getOrNull(index)
                if (targetMessage == null) {
                    uiStateDelegate.showErrorMessage(context.getString(R.string.chat_invalid_message_index))
                    return@launch
                }
                if (targetMessage.sender != "ai") {
                    uiStateDelegate.showErrorMessage(context.getString(R.string.chat_only_ai_message_allowed))
                    return@launch
                }
                chatHistoryDelegate.selectMessageVariant(targetMessage.timestamp, targetVariantIndex)
                messageCoordinationDelegate.refreshStableContextWindow(chatId = currentChatId.value)
            } catch (e: Exception) {
                AppLogger.e(TAG, "切换回答版本失败", e)
                uiStateDelegate.showErrorMessage(
                    context.getString(R.string.chat_switch_variant_failed, e.message ?: ""),
                )
            }
        }
    }

    fun deleteCurrentMessageVariant(index: Int) {
        invalidateCurrentComposerPrediction()
        if (isCurrentTranscriptReadOnly()) return
        viewModelScope.launch {
            try {
                val currentHistory = chatHistoryDelegate.chatHistory.value
                val targetMessage = currentHistory.getOrNull(index)
                if (targetMessage == null) {
                    uiStateDelegate.showErrorMessage(context.getString(R.string.chat_invalid_message_index))
                    return@launch
                }
                if (targetMessage.sender != "ai") {
                    uiStateDelegate.showErrorMessage(context.getString(R.string.chat_only_ai_message_allowed))
                    return@launch
                }
                if (targetMessage.variantCount <= 1) {
                    uiStateDelegate.showErrorMessage(
                        context.getString(R.string.chat_delete_single_variant_unavailable),
                    )
                    return@launch
                }
                chatHistoryDelegate.deleteMessageVariant(
                    timestamp = targetMessage.timestamp,
                    variantIndex = targetMessage.selectedVariantIndex,
                )
                messageCoordinationDelegate.refreshStableContextWindow(chatId = currentChatId.value)
            } catch (e: Exception) {
                AppLogger.e(TAG, "删除当前消息候选失败", e)
                uiStateDelegate.showErrorMessage(
                    context.getString(R.string.chat_delete_single_variant_failed, e.message ?: ""),
                )
            }
        }
    }

    /**
     * 回档到指定消息并重新发送
     * @param timestamp 要回档到的原消息时间戳
     * @param editedContent 编辑后的消息内容（如果有）
     */
    /**
     * Edits the user row at [timestamp] in [chatId], which held [originalContent] when the editor
     * opened. [tail] is the history from there on as the confirmation described it
     * ([checkEditResend]): a message stored after that makes the edit fail instead of being
     * deleted with the old turns, and a null [tail] refuses the edit.
     */
    fun rewindAndResendMessage(
        chatId: String, timestamp: Long, originalContent: String, editedContent: String,
        tail: com.ai.assistance.operit.data.dao.ChatContentDao.TailMark?, admissionAllowed: () -> Boolean,
        developerResult: ((Boolean) -> Unit)? = null,
    ) {
        invalidateCurrentComposerPrediction()
        fun rejected() = developerResult?.invoke(false) ?: refuseEditResend(chatId, editedContent)
        val submission = messageCoordinationDelegate.captureComposerSubmission(chatId)
        val generation = chatHistoryDelegate.selectionGeneration.value
        fun canEdit() = admissionAllowed() && chatHistoryDelegate.selectionGeneration.value == generation &&
            !isChatBusy(chatId) && chatRuntimeHolder.floatingCore.value?.isChatBusy(chatId) != true
        // The stored row itself is checked when the edit is saved: still a user row with [originalContent].
        if (tail == null || submission == null || !canEdit() || isCurrentTranscriptReadOnly()) {
            rejected()
            return
        }
        val edit = EditedUserMessage(timestamp, originalContent, tail,
            orbitDeveloperAdmission = admissionAllowed.takeIf { developerResult != null })
        messageCoordinationDelegate.submitEditedQuestion(
            submission, edit, editedContent, ::canEdit,
        ) { accepted ->
            if (!accepted) rejected()
            else if (developerResult != null) {
                viewModelScope.launch { refreshFloatingHistory(chatId) }
                developerResult(true)
            }
        }
    }

    private suspend fun refreshFloatingHistory(chatId: String) {
        chatRuntimeHolder.floatingCore.value?.takeIf { it.currentChatId.value == chatId }
            ?.getChatHistoryDelegate()?.reloadAfterDeveloperEdit(chatId)
    }

    internal fun ownsDeveloperChat(chatId: String): Boolean =
        OrbitPreferences.getInstance(context).snapshot.allowsDeveloperEdit(chatId) &&
            composerReady(chatId) && !isCurrentTranscriptReadOnly()

    /** A resend owns the main core's preparation and loading state once admitted. */
    internal fun developerChatAvailable(chatId: String, sending: Boolean = false): Boolean =
        ownsDeveloperChat(chatId) && (sending || !mainChatCore.isChatBusy(chatId)) &&
            !CollaborationCoordinator.hasActiveWorkers(chatId) &&
            chatRuntimeHolder.floatingCore.value?.isChatBusy(chatId) != true

    internal suspend fun developerWorkersIdle(chatId: String): Boolean =
        !AppDatabase.getDatabase(context).subagentRunDao().hasActiveDescendant(chatId)

    internal suspend fun developerQuestion(chatId: String): ChatMessage? {
        val at = AppDatabase.getDatabase(context).messageDao().latestReplayableQuestion(chatId) ?: return null
        return com.ai.assistance.operit.data.repository.ChatHistoryManager.getInstance(context)
            .loadChatMessagesByTimestamps(chatId, listOf(at)).singleOrNull()
    }

    internal suspend fun isLatestDeveloperReply(chatId: String, timestamp: Long): Boolean =
        AppDatabase.getDatabase(context).messageDao().latestTurnRow(chatId) == timestamp

    /** A null content deletes one row. A confirmed tail instead rolls back to the user draft. */
    internal suspend fun editDeveloperMessage(
        chatId: String, source: ChatMessage, content: String?,
        rollback: com.ai.assistance.operit.data.dao.ChatContentDao.TailMark?,
        visible: () -> Boolean,
    ): Boolean {
        invalidateCurrentComposerPrediction(chatId)
        fun allowed() = visible() && developerChatAvailable(chatId)
        suspend fun afterCommit() = withContext(kotlinx.coroutines.NonCancellable) {
            if (rollback != null) {
                val plain = withContext(Dispatchers.Default) { XmlTagStripper.stripXmlLikeTags(source.content) }
                keepEditDraft(chatId, plain)
                showToast(context.getString(R.string.chat_rolled_back_message_in_input))
            } else if (content != null) showToast(context.getString(R.string.chat_message_updated))
            refreshFloatingHistory(chatId)
            withContext(Dispatchers.Default) {
                try {
                    messageCoordinationDelegate.refreshStableContextWindow(chatId)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    AppLogger.e(TAG, "Failed to refresh edited Orbit context", e)
                }
                Unit
            }
        }
        return messageCoordinationDelegate.editIdleOrbitHistory(chatId, ::allowed, ::afterCommit) {
            if (rollback != null) {
                val edit = EditedUserMessage(source.timestamp, source.content, rollback, ::allowed)
                chatHistoryDelegate.replaceEditedUserMessage(chatId, edit, replacement = null)
            } else {
                val edited = if (content == null) source else source.copy(content = content, contentStream = null)
                val deleted = if (content == null) setOf(source.timestamp) else emptySet()
                chatHistoryDelegate.saveMemoryEdit(chatId, edited, emptyList(), deleted, source, ::allowed)
            }
        }
    }

    /** An edit-and-resend that did not go: the edit waits in [chatId]'s message box, said once. */
    fun refuseEditResend(chatId: String, editedContent: String) {
        keepEditDraft(chatId, editedContent)
        showComposerRejection()
    }

    /** An edit-and-resend the user chose not to send: its text waits in [chatId]'s message box. */
    fun keepEditDraft(chatId: String, editedContent: String) {
        val draft = messageProcessingDelegate.draftForChat(chatId)
        val restored = draftWithRejectedEdit(draft, editedContent)
        if (restored != draft) messageProcessingDelegate.setDraftForChat(chatId, TextFieldValue(restored, TextRange(restored.length)))
    }

    /** What an edit-and-resend confirmation shows, and the history it was read from. */
    class EditResendCheck(
        val removesToolCalls: Boolean,
        val tail: com.ai.assistance.operit.data.dao.ChatContentDao.TailMark?,
    )

    /**
     * Reads the tool warning and the history from the edited row ([chatId], [timestamp]) on
     * together: the history is read before and after the warning, and kept only when unchanged.
     * Null when the edit cannot go now (the chat is busy), so no confirmation is shown. A null
     * [EditResendCheck.tail] (the history changed meanwhile, or could not be read) makes the
     * confirmed edit fail safely.
     */
    suspend fun checkEditResend(chatId: String, timestamp: Long): EditResendCheck? {
        fun busy() = isChatBusy(chatId) || chatRuntimeHolder.floatingCore.value?.isChatBusy(chatId) == true
        if (busy()) return null
        return try {
            val before = chatHistoryDelegate.editTailMark(chatId, timestamp)
            val removesToolCalls = chatHistoryDelegate.anyMessageFrom(chatId, timestamp) { message ->
                messageHasExecutableToolCall(message.sender, message.content)
            }
            when {
                busy() -> null
                chatHistoryDelegate.editTailMark(chatId, timestamp) == before -> EditResendCheck(removesToolCalls, before)
                // Changed while it was read: the warning may not describe it, so the edit will fail.
                else -> EditResendCheck(removesToolCalls, null)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            AppLogger.e(TAG, "读取编辑位置之后的历史失败", e)
            EditResendCheck(removesToolCalls = true, tail = null)
        }
    }

    /**
     * 判断撤回是否会丢弃调用过工具的轮次。
     *
     * 撤回只删除对话记录，不会撤销 AI 写入磁盘的文件改动。此时 AI 失去了这些操作的上下文，重新回答
     * 时可能出现重复操作或判断偏差，需要在确认框中额外提示。
     */
    suspend fun willRevertDropToolCalls(index: Int): Boolean {
        val timestamp = chatHistoryDelegate.chatHistory.value.getOrNull(index)?.timestamp ?: return false
        return dropsToolCallsFrom(currentChatId.value, timestamp)
    }

    private suspend fun dropsToolCallsFrom(chatId: String?, timestamp: Long): Boolean =
        try {
            chatId != null && chatHistoryDelegate.anyMessageFrom(chatId, timestamp) { message ->
                messageHasExecutableToolCall(message.sender, message.content)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            AppLogger.e(TAG, "检查撤回轮次的工具调用失败", e)
            false
        }

    fun rollbackToMessage(index: Int) {
        invalidateCurrentComposerPrediction()
        if (isCurrentTranscriptReadOnly()) return
        viewModelScope.launch {
            try {
                val currentHistory = chatHistoryDelegate.chatHistory.value.toMutableList()

                if (index < 0 || index >= currentHistory.size) {
                    uiStateDelegate.showErrorMessage(context.getString(R.string.chat_invalid_message_index))
                    return@launch
                }

                val targetMessage = currentHistory[index]

                // 目前UI只允许对用户消息执行回滚，这里再做一次保护
                if (targetMessage.sender != "user") {
                    uiStateDelegate.showErrorMessage(context.getString(R.string.chat_only_user_message_allowed))
                    return@launch
                }

                // 删除目标消息及其之后的所有消息
                val timestampOfFirstDeletedMessage = currentHistory[index].timestamp
                chatHistoryDelegate.truncateChatHistory(timestampOfFirstDeletedMessage)

                val plainText = XmlTagStripper.stripXmlLikeTags(targetMessage.content)
                updateUserMessage(TextFieldValue(plainText))

                uiStateDelegate.showToast(context.getString(R.string.chat_rolled_back_message_in_input))
            } catch (e: Exception) {
                AppLogger.e(TAG, "回滚到指定消息失败", e)
                uiStateDelegate.showErrorMessage(context.getString(R.string.chat_rollback_failed, e.message ?: ""))
            }
        }
    }

    // 消息处理相关方法
    fun updateUserMessage(value: TextFieldValue, chatId: String? = currentChatId.value): Boolean {
        if (!composerReady(chatId)) return false
        val normalization = com.ai.assistance.operit.ui.features.chat.util.normalizeAttachedMentionDeletion(
            userMessage.value, value, { attachmentDelegate.isAttachedMention(it, chatId) }
        )
        val normalizedValue = normalization.value
        val removedMentionToken = normalization.removedMentionToken

        if (
            !removedMentionToken.isNullOrBlank() &&
                !containsMentionToken(normalizedValue.text, removedMentionToken)
        ) {
            attachmentDelegate.removePackageAttachment(removedMentionToken, chatId)
            attachmentDelegate.removeWorkspaceMentionAttachment(removedMentionToken, chatId)
        }

        if (chatId == null) messageProcessingDelegate.updateUserMessage(normalizedValue)
        else messageProcessingDelegate.setDraftForChat(chatId, normalizedValue)
        updateMentionSuggestionState(normalizedValue)
        return true
    }

    fun insertRoleMention(roleName: String, chatId: String?) {
        if (!composerReady(chatId)) return
        val trimmedRoleName = roleName.trim()
        if (trimmedRoleName.isEmpty()) return

        val mentionText = "@$trimmedRoleName"
        val current = userMessage.value
        val text = current.text
        val selectionStart = current.selection.start.coerceIn(0, text.length)
        val selectionEnd = current.selection.end.coerceIn(0, text.length)

        val before = text.substring(0, selectionStart)
        val after = text.substring(selectionEnd)

        val needLeadingSpace = before.isNotEmpty() && !before.last().isWhitespace()
        val insertion = buildString {
            if (needLeadingSpace) append(' ')
            append(mentionText)
            if (after.isEmpty() || !after.first().isWhitespace()) {
                append(' ')
            }
        }

        val newText = before + insertion + after
        val newCursor = (before.length + insertion.length).coerceAtMost(newText.length)
        updateUserMessage(TextFieldValue(newText, selection = TextRange(newCursor)), chatId)
    }

    private fun replaceCurrentMentionToken(token: String, chatId: String?) {
        val trimmedToken = token.trim()
        if (trimmedToken.isEmpty()) return

        val current = userMessage.value
        val activeMention = findActiveMentionTrigger(current) ?: return
        val text = current.text
        val cursor = current.selection.start.coerceIn(0, text.length)
        val before = text.substring(0, activeMention.triggerIndex)
        val after = text.substring(cursor)
        val insertion =
            buildString {
                append(activeMention.triggerChar)
                append(trimmedToken)
                if (after.isEmpty() || !after.first().isWhitespace()) {
                    append(' ')
                }
            }

        val newText = before + insertion + after
        val newCursor = (before.length + insertion.length).coerceAtMost(newText.length)
        updateUserMessage(TextFieldValue(newText, selection = TextRange(newCursor)), chatId)
    }

    fun selectMentionPackage(packageName: String, chatId: String? = currentChatId.value) {
        if (!composerReady(chatId)) return
        val trimmedPackageName = packageName.trim()
        if (trimmedPackageName.isEmpty()) return

        replaceCurrentMentionToken(trimmedPackageName, chatId)
        attachMentionPackage(trimmedPackageName, chatId)
        hideMentionSuggestionPanel()
    }

    fun selectMentionWorkspaceEntry(relativePath: String, chatId: String? = currentChatId.value) {
        if (!composerReady(chatId)) return
        val normalizedRelativePath = relativePath.trim().replace('\\', '/')
        if (normalizedRelativePath.isEmpty()) return

        replaceCurrentMentionToken(normalizedRelativePath, chatId)

        val activeChat =
            chatHistories.value.firstOrNull { it.id == chatId }
        val workspacePath = activeChat?.workspace
        if (!workspacePath.isNullOrBlank()) {
            attachMentionWorkspaceEntry(
                workspacePath = workspacePath,
                relativePath = normalizedRelativePath,
                workspaceEnv = activeChat.workspaceEnv,
                chatId = chatId,
            )
        }

        hideMentionSuggestionPanel()
    }

    fun sendUserMessage(promptFunctionType: PromptFunctionType = PromptFunctionType.CHAT) {
        sendComposerMessage(currentChatId.value, promptFunctionType)
    }

    internal fun submitMainComposerDraft(chatId: String?, orbitDeveloperMode: Boolean, queueBlocked: Boolean, send: () -> Unit) {
        val draft = userMessage.value.text
        messageCoordinationDelegate.submitComposerDraft(
            chatId, draft, orbitDeveloperMode,
            busy = { queueBlocked || mainChatCore.isChatBusy(it) || chatRuntimeHolder.floatingCore.value?.isChatBusy(it) == true },
            clearCommand = {
                // A command consumes just its text. Keep attachments and quoted messages for the next send.
                if (currentChatId.value == chatId && userMessage.value.text == draft) {
                    messageProcessingDelegate.updateUserMessage(TextFieldValue(""))
                    hideMentionSuggestionPanel()
                }
            },
            send = send,
        )
    }

    internal fun captureComposerClick(chatId: String?): MainComposerClick? {
        val submission = messageCoordinationDelegate.captureComposerSubmission(chatId) ?: return null
        val edit = userMessage.value
        if (submission.draftToClear != edit.text) return null
        return MainComposerClick(submission, edit, messageProcessingDelegate.draftRevision, chatHistoryDelegate.selectionGeneration.value)
    }

    internal fun composerClickUnchanged(click: MainComposerClick): Boolean {
        val id = click.submission.sourceChatId
        return composerReady(id) && click.matches(
            messageProcessingDelegate.draftRevision, chatHistoryDelegate.selectionGeneration.value,
            attachmentDelegate.attachmentsFor(id), replyFor(id),
        )
    }

    internal fun sendComposerMessage(
        expectedChatId: String?,
        promptFunctionType: PromptFunctionType = PromptFunctionType.CHAT,
        textOverride: String? = null,
        admissionAllowed: (() -> Boolean)? = null,
        onRejected: (() -> Unit)? = null,
    ): Boolean {
        val submission = messageCoordinationDelegate.captureComposerSubmission(expectedChatId)
        if (submission == null) {
            onRejected?.invoke()
            return false
        }
        return sendCapturedComposerMessage(
            textOverride?.let { submission.withText(it) } ?: submission, promptFunctionType, admissionAllowed,
        ) { accepted -> if (!accepted) onRejected?.invoke() }
    }

    internal fun sendCapturedComposerMessage(
        submitted: ComposerSubmission,
        promptFunctionType: PromptFunctionType = PromptFunctionType.CHAT,
        admissionAllowed: (() -> Boolean)?,
        onResult: (Boolean) -> Unit,
    ): Boolean {
        val chatId = submitted.sourceChatId
        if (admissionAllowed?.invoke() == false || !composerReady(chatId) || isCurrentTranscriptReadOnly()) {
            onResult(false)
            return false
        }
        invalidateCurrentComposerPrediction()
        hideMentionSuggestionPanel()
        if (chatId != null && promptFunctionType == PromptFunctionType.CHAT &&
            sendIntoFloatingOrbitTurn(chatId, submitted)) {
            onResult(true)
            return true
        }
        return messageCoordinationDelegate.trySendCapturedComposerMessage(
            submitted, promptFunctionType, admissionAllowed = admissionAllowed, onComposerResult = onResult,
        )
    }

    internal fun showComposerRejection() = showSubmissionFeedback(R.string.chat_send_rejected_draft_kept)
    internal fun showBufferedRejection() = showSubmissionFeedback(R.string.chat_waifu_send_rejected_kept)

    private fun showSubmissionFeedback(message: Int) {
        android.os.Handler(android.os.Looper.getMainLooper()).post {
            android.widget.Toast.makeText(context.applicationContext, message, android.widget.Toast.LENGTH_SHORT).show()
        }
    }

    /**
     * Orbit is replying in the floating window's runtime (the window started it): the composer's
     * message goes into that reply, or waits for it, instead of starting a second reply here.
     */
    private fun sendIntoFloatingOrbitTurn(chatId: String, submitted: ComposerSubmission): Boolean {
        if (!isOrbitChat(chatId) || !floatingBusyOn(chatId)) return false
        val text = submitted.text.trim()
        val taken = submitted.attachments
        if (text.isBlank() && taken.isEmpty()) return false
        // The quote goes with this message, as when it waits in the queue.
        val reply = submitted.reply
        com.ai.assistance.operit.services.floating.FloatingOrbit.sendWhileBusy(context, mainChatCore, chatId, text, taken, reply) {
            restoreLostOrbitMessage(chatId, text, taken, reply)
        }
        submitted.draftToClear?.let { messageProcessingDelegate.clearSubmittedDraft(chatId, it) }
        attachmentDelegate.removeSubmittedAttachments(chatId, taken)
        submitted.originalReply?.let { if (reply == it) clearReplyIf(chatId, it) }
        return true
    }

    /** Orbit's [chatId] is replying in the floating window's runtime (not in this one). */
    fun isFloatingOrbitBusy(chatId: String): Boolean = isOrbitChat(chatId) && floatingBusyOn(chatId)

    /** A message that did not go out after all: back where the user wrote it, unless they are writing something else there now. */
    private fun restoreLostOrbitMessage(
        chatId: String, text: String, taken: List<com.ai.assistance.operit.data.model.AttachmentInfo>, reply: ChatMessage?,
    ) {
        AppLogger.w(TAG, "Orbit 消息未发出")
        if (messageProcessingDelegate.draftForChat(chatId).isBlank() && attachmentDelegate.attachmentsFor(chatId).isEmpty()) {
            messageProcessingDelegate.setDraftForChat(chatId, TextFieldValue(text, TextRange(text.length)))
            attachmentDelegate.addAttachments(taken, chatId)
            if (reply != null && replyFor(chatId) == null) setReplyFor(chatId, reply)
            showToast(context.getString(R.string.orbit_send_lost_restored))
        } else {
            pendingMessageQueueStore.enqueue(chatId, text, false, taken, reply)
            showToast(context.getString(R.string.orbit_send_lost, text.ifBlank { taken.joinToString("、") { it.fileName } }))
        }
    }

    private fun isOrbitChat(chatId: String): Boolean =
        com.ai.assistance.operit.data.preferences.OrbitPreferences.getInstance(context).snapshot.orbitForChat(chatId) != null

    /** The floating window's runtime is working on [chatId] while this one is not. */
    private fun floatingBusyOn(chatId: String): Boolean =
        !messageProcessingDelegate.isChatLoading(chatId) &&
            chatRuntimeHolder.floatingCore.value?.isChatBusy(chatId) == true

    fun steeringTurnId(chatId: String): String? = messageProcessingDelegate.steeringTurnId(chatId)

    /**
     * Sends a reply option the user tapped in an Orbit chat as their next message. While Orbit is
     * still replying it goes into the current turn, like a message typed then; if the turn cannot
     * take it, it waits in the queue for the turn to end. False if it could not be sent at all.
     */
    /**
     * Sends a tapped Orbit reply option as the user's message. Its arrival is seen where user
     * messages are saved; while [waiting] stays true, [onLost] is called if the chat goes idle with
     * the message neither saved nor queued, wherever the user is in the app by then.
     */
    fun sendOrbitOption(chatId: String, text: String, waiting: () -> Boolean, onLost: () -> Unit, admissionAllowed: () -> Boolean): Boolean {
        val started = startOrbitOption(chatId, text, admissionAllowed)
        if (started) watchOrbitOption(chatId, text, waiting, onLost)
        return started
    }

    private fun startOrbitOption(chatId: String, text: String, admissionAllowed: () -> Boolean): Boolean {
        if (!admissionAllowed() || !composerReady(chatId) || isCurrentTranscriptReadOnly() || text.isBlank()) return false
        if (floatingBusyOn(chatId)) {
            // Orbit is replying in the floating window's runtime: the option goes into that reply.
            com.ai.assistance.operit.services.floating.FloatingOrbit.sendWhileBusy(context, mainChatCore, chatId, text, emptyList()) {}
            return true
        }
        if (!isChatBusy(chatId)) {
            return messageCoordinationDelegate.trySendUserMessageToExistingChat(
                promptFunctionType = PromptFunctionType.CHAT,
                chatId = chatId,
                messageText = text,
                turnOptions = com.ai.assistance.operit.data.model.ChatTurnOptions(useComposerReply = false),
                admissionAllowed = { admissionAllowed() && composerReady(chatId) },
            )
        }
        // The chat is busy now, so the queue is marked blocked and sends by itself once it is free.
        val id = pendingMessageQueueStore.enqueue(chatId, text, true) ?: return false
        com.ai.assistance.operit.features.orbit.OrbitOptions.queued(chatId, text, id) {
            pendingMessageQueueStore.states.value[chatId]?.messages?.any { it.id == id && !it.isSteering } == true
        }
        val item = pendingMessageQueueStore.remove(chatId, id) ?: return true
        // Into the running reply; when it cannot take it, it waits in the shared line (so later
        // messages, also the floating window's, go after it).
        val turnId = steeringTurnId(chatId)
        if (turnId == null) {
            if (!sendQueuedWhenFree(chatId, item)) pendingMessageQueueStore.restore(chatId, item)
            return true
        }
        viewModelScope.launch {
            if (!trySteerQueuedMessage(chatId, turnId, item) && !sendQueuedWhenFree(chatId, item)) {
                pendingMessageQueueStore.restore(chatId, item)
            }
        }
        return true
    }

    /** Watches for an option that was dropped: the chat idle for a while, nothing queued, still not saved. */
    private fun watchOrbitOption(chatId: String, text: String, waiting: () -> Boolean, onLost: () -> Unit) {
        viewModelScope.launch {
            withTimeoutOrNull(30 * 60_000L) {
                var idleSince = 0L
                while (waiting()) {
                    val queued = pendingMessageQueueStore.states.value[chatId]?.messages?.any { it.text == text } == true ||
                        com.ai.assistance.operit.services.floating.FloatingOrbit.isSending(chatId)
                    val now = System.currentTimeMillis()
                    if (queued || isChatBusy(chatId)) idleSince = 0L
                    else if (idleSince == 0L) idleSince = now
                    else if (now - idleSince >= 3_000) { onLost(); break }
                    delay(500)
                }
            }
        }
    }

    /**
     * An Orbit message the running turn cannot take (not open for messages yet, or it refused):
     * it waits for the chat to be free in the one shared line, with the floating window's, so
     * messages go out in the order sent. Shown as sent meanwhile. False when it cannot go at all.
     */
    fun sendQueuedWhenFree(chatId: String, item: PendingQueueMessageItem): Boolean {
        if (!pendingMessageQueueStore.isCurrentGeneration(chatId, item.chatGeneration)) return false
        if (chatId == currentChatId.value && isCurrentTranscriptReadOnly()) return false
        pendingMessageQueueStore.remove(chatId, item.id)
        // A tapped option counts as on its way, so its saved row confirms it.
        com.ai.assistance.operit.features.orbit.OrbitOptions.dispatching(chatId, item.id)
        com.ai.assistance.operit.services.floating.FloatingOrbit.sendWhenFree(
            context, mainChatCore, chatId, item.text, item.attachments, item.replyToMessage,
        ) { restoreLostOrbitMessage(chatId, item.text, item.attachments, item.replyToMessage) }
        return true
    }

    suspend fun trySteerQueuedMessage(chatId: String, expectedTurnId: String, item: PendingQueueMessageItem): Boolean {
        if (!pendingMessageQueueStore.isCurrentGeneration(chatId, item.chatGeneration)) return false
        if (chatId == currentChatId.value && isCurrentTranscriptReadOnly()) return false
        // Shown as sent at once (its text, or its files' names), also while an earlier message is
        // still being handed over; then handed over in the order sent, with the floating window's too.
        val sentAt = System.currentTimeMillis()
        val plain = com.ai.assistance.operit.services.floating.FloatingOrbit.plainPlaceholder(item.text, item.attachments)
        pendingMessageQueueStore.restore(
            chatId,
            item.copy(isSteering = true, steeringAt = sentAt, steeringText = plain),
        )
        // Its quote is made on the side and added while the bubble still shows the plain text; the
        // hand-over below does not wait for it, so messages keep the order they were sent in.
        if (item.replyToMessage != null && plain.isNotBlank()) viewModelScope.launch {
            val shown = com.ai.assistance.operit.services.floating.FloatingOrbit.placeholder(
                context, item.text, item.attachments, item.replyToMessage,
            )
            pendingMessageQueueStore.replaceSteeringText(chatId, item.id, plain, shown)
        }
        return try {
            com.ai.assistance.operit.services.floating.FloatingOrbit.inOrder(chatId) {
                steerQueued(chatId, expectedTurnId, item, sentAt)
            }
        } catch (e: CancellationException) {
            pendingMessageQueueStore.remove(chatId, item.id)
            throw e
        }
    }

    private suspend fun steerQueued(
        chatId: String, expectedTurnId: String, item: PendingQueueMessageItem, sentAt: Long,
    ): Boolean {
        if (com.ai.assistance.operit.services.floating.FloatingOrbit.isWaitingFree(chatId)) {
            // An earlier message waits for the chat to be free: this one waits behind it, in order.
            return sendQueuedWhenFree(chatId, item)
        }
        fun giveBack(): Boolean {
            pendingMessageQueueStore.remove(chatId, item.id)
            return false
        }
        val preparedText = try {
            messageProcessingDelegate.prepareSteeringInput(
                chatId, expectedTurnId, item.text, item.attachments, item.replyToMessage
            ) ?: return giveBack()
        } catch (e: CancellationException) {
            pendingMessageQueueStore.remove(chatId, item.id)
            throw e
        } catch (e: Exception) {
            AppLogger.e(TAG, "Failed to prepare queued attachments for steering", e)
            return giveBack()
        }
        if (!pendingMessageQueueStore.isCurrentGeneration(chatId, item.chatGeneration)) return giveBack()
        if (chatId == currentChatId.value && isCurrentTranscriptReadOnly()) return giveBack()
        // Its bubble now shows what its row will (attachments, quote).
        pendingMessageQueueStore.replace(
            chatId,
            item.copy(isSteering = true, steeringText = preparedText, steeringAt = sentAt),
        )
        com.ai.assistance.operit.features.orbit.OrbitOptions.dispatching(chatId, item.id)
        val accepted = messageProcessingDelegate.trySteerMessage(
            chatId,
            expectedTurnId,
            com.ai.assistance.operit.core.chat.TurnInputInbox.Input(
                text = preparedText,
                consumed = { pendingMessageQueueStore.remove(chatId, item.id) },
                saved = { rowTimestamp ->
                    pendingMessageQueueStore.markSaved(chatId, item.id, rowTimestamp)
                    com.ai.assistance.operit.services.floating.FloatingOrbit.appSaved(
                        context,
                        com.ai.assistance.operit.services.floating.FloatingOrbit.Sending(
                            id = Long.MIN_VALUE / 2 - item.id, chatId = chatId, content = preparedText,
                            savedAt = rowTimestamp, at = sentAt,
                        ),
                    )
                },
                returned = { pendingMessageQueueStore.returnSteer(chatId, item) },
                // The turn only paused to compact its context: send the message once it goes on.
                returnedForSummary = { pendingMessageQueueStore.returnSteer(chatId, item, sendLater = true) },
                sentAt = sentAt,
            ),
        )
        if (!accepted) pendingMessageQueueStore.remove(chatId, item.id)
        return accepted
    }

    fun submitDynamicUi(
        owner: com.ai.assistance.operit.ui.common.dynamicui.DynamicUiOwner,
        text: String,
        admissionAllowed: () -> Boolean,
    ): Boolean {
        if (!admissionAllowed() || !composerReady(owner.chatId) ||
            isCurrentTranscriptReadOnly() || isChatBusy(owner.chatId) || text.length > 40_000) return false
        val message = chatHistory.value.firstOrNull { it.timestamp == owner.timestamp } ?: return false
        if (message.sender != "ai" || message.isVariantPreview || message.selectedVariantIndex != owner.variant) return false
        // Dynamic UI belongs to the words of this reply. Tool cards following it can come from
        // earlier pages, and do not own a Dynamic UI action.
        if (message.content != owner.content) {
            val speech = com.ai.assistance.operit.ui.features.chat.components.OrbitSpeech
            if (speech.splitCards(speech.of(message.content)).first != speech.splitCards(owner.content).first) return false
        }
        return messageCoordinationDelegate.trySendUserMessageToExistingChat(
            promptFunctionType = PromptFunctionType.CHAT,
            chatId = owner.chatId,
            messageText = text,
            attachments = emptyList(),
            turnOptions = com.ai.assistance.operit.data.model.ChatTurnOptions(useComposerReply = false),
            admissionAllowed = { admissionAllowed() && composerReady(owner.chatId) },
        )
    }

    fun sendQueuedTextMessage(
        text: String,
        chatId: String,
        chatGeneration: Long,
        attachments: List<AttachmentInfo> = emptyList(),
        promptFunctionType: PromptFunctionType = PromptFunctionType.CHAT,
        replyToMessage: ChatMessage? = null,
        queueItemId: Long? = null,
        onResult: (Boolean) -> Unit,
    ) {
        if (!pendingMessageQueueStore.isCurrentGeneration(chatId, chatGeneration) ||
            (chatId == currentChatId.value && isCurrentTranscriptReadOnly()) || isChatBusy(chatId)) {
            onResult(false)
            return
        }
        hideMentionSuggestionPanel()
        queueItemId?.let { com.ai.assistance.operit.features.orbit.OrbitOptions.dispatching(chatId, it) }
        messageCoordinationDelegate.trySendUserMessageToExistingChat(
            promptFunctionType = promptFunctionType,
            chatId = chatId,
            messageText = text,
            attachments = attachments,
            // A queued message took its quote (or none) along when it was queued.
            turnOptions = com.ai.assistance.operit.data.model.ChatTurnOptions(useComposerReply = false),
            replyToMessage = replyToMessage,
            onComposerResult = onResult,
        )
    }

    private fun isChatBusy(chatId: String): Boolean {
        val summarizingThisChat =
            messageCoordinationDelegate.isSummarizing.value &&
                messageCoordinationDelegate.summarizingChatId.value == chatId
        val sendTriggeredSummaryForThisChat =
            messageCoordinationDelegate.isSendTriggeredSummarizing.value &&
                messageCoordinationDelegate.sendTriggeredSummarizingChatId.value == chatId
        return messageProcessingDelegate.isChatLoading(chatId) ||
            summarizingThisChat ||
            sendTriggeredSummaryForThisChat ||
            // An Orbit chat has one reply at a time, wherever it runs.
            (isOrbitChat(chatId) && floatingBusyOn(chatId))
    }

    /**
     * Queues the composer's draft and its attachments; returns the queued item's id.
     * The quoted message moves from the composer into the queued item, so it goes with this message.
     */
    fun enqueuePendingQueueMessage(chatId: String, isQueueBlocked: Boolean): Long? {
        // The submitted draft remains visible until route preparation succeeds. It must not also
        // become a queued/steered turn through a stale button or keyboard callback. A turn Orbit
        // gets ready for itself (no message of the user's waits) took no draft: this one may queue.
        if (!composerReady(chatId)) return null
        if (chatId in modelPreparingChatIds.value && (!isOrbitChat(chatId) || chatId in userWaitingChatIds.value)) return null
        val snapshot = attachmentDelegate.attachmentsFor(chatId)
        val draft = messageProcessingDelegate.draftForChat(chatId)
        val text = draft.trim()
        if (text.isEmpty() && snapshot.isEmpty()) return null
        val reply = replyFor(chatId)
        val id = pendingMessageQueueStore.enqueue(chatId, text, isQueueBlocked, snapshot, reply) ?: return null
        messageProcessingDelegate.clearSubmittedDraft(chatId, draft)
        attachmentDelegate.removeSubmittedAttachments(chatId, snapshot)
        if (reply != null) clearReplyIf(chatId, reply)
        return id
    }

    fun restoreQueuedAttachments(chatId: String, item: PendingQueueMessageItem) {
        attachmentDelegate.addAttachments(item.attachments, chatId)
        item.replyToMessage?.let { setReplyFor(chatId, it) }
    }

    fun removePendingQueueMessage(chatId: String, messageId: Long): PendingQueueMessageItem? =
        pendingMessageQueueStore.remove(chatId, messageId)

    /** The user deleted or took back a queued message; a reply option it carried can be tapped again. */
    fun cancelPendingQueueMessage(chatId: String, messageId: Long): PendingQueueMessageItem? =
        pendingMessageQueueStore.remove(chatId, messageId)?.also {
            com.ai.assistance.operit.features.orbit.OrbitOptions.queueCancelled(messageId)
        }

    fun restorePendingQueueMessage(chatId: String, message: PendingQueueMessageItem) {
        pendingMessageQueueStore.restore(chatId, message)
    }

    fun isPendingQueueItemCurrent(chatId: String, message: PendingQueueMessageItem): Boolean =
        pendingMessageQueueStore.isCurrentGeneration(chatId, message.chatGeneration)

    fun setPendingQueueExpanded(chatId: String, expanded: Boolean) {
        pendingMessageQueueStore.setExpanded(chatId, expanded)
    }

    fun hasPendingQueueAutoDequeue(chatId: String, isQueueBlocked: Boolean): Boolean =
        pendingMessageQueueStore.hasPendingAutoDequeue(chatId, isQueueBlocked)

    fun takeNextPendingQueueAutoDequeue(chatId: String): PendingQueueMessageItem? =
        pendingMessageQueueStore.takeNextAutoDequeue(chatId)

    /** Messages queued in [chatId] stay queued when its reply stops now (Orbit restarting), instead of being sent. */
    fun holdPendingQueue(chatId: String) {
        // Only a reply that is about to stop would send them; an idle chat sends nothing on its own.
        if (isChatBusy(chatId)) pendingMessageQueueStore.suppressNextAutoDequeue(chatId)
    }

    fun isPendingQueueTargetBusy(chatId: String): Boolean = isChatBusy(chatId)

    /**
     * Hands a merged message over without waiting on anything, so the batch the timer took can
     * no longer be cancelled on its way. The bubble stays until the send is taken; the turn then
     * replaces exactly that row, and only while it is still the chat's last stored row: a message
     * stored after it (by another window, say) makes the send fail instead of being dropped.
     */
    internal fun sendMergedVisibleMessage(buffered: BufferedComposerMessage, admissionAllowed: () -> Boolean, onAccepted: () -> Unit) {
        val allowed = { admissionAllowed() && chatHistoryDelegate.selectionGeneration.value == buffered.selectionGeneration }
        if (!allowed() || isCurrentTranscriptReadOnly() || !buffered.canSubmit(::composerReady, chatHistory.value.lastOrNull())) {
            showBufferedRejection()
            return
        }
        val lastMessage = buffered.message
        val onlyThisRow = com.ai.assistance.operit.data.dao.ChatContentDao.TailMark(1, lastMessage.timestamp)
        val replacing = com.ai.assistance.operit.data.model.EditedUserMessage(lastMessage.timestamp, lastMessage.content, onlyThisRow)
        buffered.submit(messageCoordinationDelegate, allowed, replacing) { success ->
            if (success) onAccepted() else showBufferedRejection()
        }
    }

    internal suspend fun addVisibleComposerMessage(
        click: MainComposerClick, text: String, noticeMessage: String?, admissionAllowed: () -> Boolean,
    ): BufferedComposerMessage? {
        val chatId = click.submission.sourceChatId ?: return null
        if (!admissionAllowed() || !composerClickUnchanged(click) || isCurrentTranscriptReadOnly()) return null
        val messageText = text.trim()
        if (messageText.isBlank()) return null

        val isFirstMessage = !chatHistoryDelegate.hasUserMessage(chatId)
        if (!admissionAllowed() || !composerClickUnchanged(click)) return null
        val fallbackTitle = if (isFirstMessage) {
            context.getString(R.string.new_conversation).also { chatHistoryDelegate.updateChatTitle(chatId, it) }
        } else {
            null
        }
        val message = ChatMessage(
            sender = "user",
            content = messageText,
            roleName = context.getString(R.string.message_role_user)
        )
        val admission = com.ai.assistance.operit.services.core.ComposerAdmission {
            admissionAllowed() && composerClickUnchanged(click)
        }
        val buffered = BufferedComposerMessage(message, click, noticeMessage)
        val added = withContext(kotlinx.coroutines.NonCancellable) {
            chatHistoryDelegate.addMessageIfAllowed(message, chatId, admission = admission).also {
                if (it) messageProcessingDelegate.clearSubmittedDraft(chatId, click.edit.text)
            }
        }
        if (!added) return null
        fallbackTitle?.let { titleToPreserve ->
            viewModelScope.launch(Dispatchers.IO) {
                try {
                    val generatedTitle = EnhancedAIService.getChatInstance(context, chatId)
                        .generateConversationTitle(userText = messageText)
                        .trim()
                    val currentTitle = chatHistoryDelegate.chatHistories.value.firstOrNull { it.id == chatId }?.title
                    if (generatedTitle.isNotBlank() && currentTitle == titleToPreserve) {
                        chatHistoryDelegate.updateChatTitle(chatId, generatedTitle)
                    }
                } catch (e: Exception) {
                    AppLogger.e(TAG, "生成可见用户消息对话标题失败", e)
                }
            }
        }
        return buffered
    }

    private fun mentionDraft(chatId: String?): String =
        if (chatId != null) messageProcessingDelegate.draftForChat(chatId)
        else if (composerReady(null)) userMessage.value.text else ""

    private fun attachMentionPackage(packageName: String, chatId: String?) {
        viewModelScope.launch {
            try {
                attachmentDelegate.attachPackage(packageName, chatId)
                if (!containsMentionToken(mentionDraft(chatId), packageName)) {
                    attachmentDelegate.removePackageAttachment(packageName, chatId)
                }
            } catch (e: Exception) {
                AppLogger.e(TAG, "添加 mention 包附件失败", e)
                uiStateDelegate.showToast(context.getString(R.string.attachment_package_failed, packageName))
            }
        }
    }

    private fun attachMentionWorkspaceEntry(
        workspacePath: String,
        relativePath: String,
        workspaceEnv: String?,
        chatId: String?,
    ) {
        viewModelScope.launch {
            try {
                attachmentDelegate.attachWorkspaceMention(
                    workspacePath = workspacePath,
                    relativePath = relativePath,
                    workspaceEnv = workspaceEnv,
                    targetChatId = chatId,
                )
                if (!containsMentionToken(mentionDraft(chatId), relativePath)) {
                    attachmentDelegate.removeWorkspaceMentionAttachment(relativePath, chatId)
                }
            } catch (e: Exception) {
                AppLogger.e(TAG, "添加 mention 工作区附件失败", e)
                uiStateDelegate.showToast(context.getString(R.string.attachment_cannot_attach, relativePath))
            }
        }
    }

    private fun containsMentionToken(text: String, token: String): Boolean {
        val trimmedToken = token.trim()
        if (trimmedToken.isEmpty()) return false

        return findMentionTokens(text).any { mentionToken ->
            text.substring(mentionToken.start + 1, mentionToken.contentEndExclusive) == trimmedToken
        }
    }

    fun cancelCurrentMessage() {
        chatHistoryDelegate.currentChatId.value?.let(::cancelMessage)
    }

    fun cancelMessage(chatId: String) {
        invalidateCurrentComposerPrediction(chatId)
        if (::messageCoordinationDelegate.isInitialized) {
            if (messageCoordinationDelegate.cancelManualCompactIfRunning(chatId)) return
            messageCoordinationDelegate.cancelSummaryForChat(chatId)
        }
        messageProcessingDelegate.cancelMessage(chatId)
    }

    // UI状态相关方法
    fun showErrorMessage(message: String) = uiStateDelegate.showErrorMessage(message)
    fun clearError() = uiStateDelegate.clearError()
    fun dismissErrorDialog() {
        uiStateDelegate.clearError()
        val chatId = chatHistoryDelegate.currentChatId.value
        if (chatId != null) {
            messageProcessingDelegate.setInputProcessingStateForChat(chatId, InputProcessingState.Idle)
            EnhancedAIService.getChatInstance(context, chatId)?.setInputProcessingState(InputProcessingState.Idle)
        }
    }
    fun popupMessage(message: String) = uiStateDelegate.showPopupMessage(message)
    fun clearPopupMessage() = uiStateDelegate.clearPopupMessage()
    fun showToast(message: String) = uiStateDelegate.showToast(message)
    fun clearToastEvent() = uiStateDelegate.clearToastEvent()

    // 悬浮窗相关方法
    fun onFloatingButtonClick(
        mode: FloatingMode,
        permissionLauncher: ActivityResultLauncher<String>,
        colorScheme: ColorScheme,
        typography: Typography,
        moveTaskToBackOnReady: Boolean = false
    ) {
        if (!mode.available) {
            showToast(context.getString(R.string.floating_chat_temporarily_disabled))
            return
        }
        viewModelScope.launch {
            // 如果悬浮窗已经开启，则关闭它
            if (isFloatingMode.value) {
                toggleFloatingMode()
                return@launch
            }

            when(mode) {
                FloatingMode.WINDOW -> launchFloatingWindowWithPermissionCheck(permissionLauncher) {
                    launchFloatingModeIn(
                        mode = FloatingMode.WINDOW,
                        colorScheme = colorScheme,
                        typography = typography,
                        moveTaskToBackOnReady = moveTaskToBackOnReady
                    )
                }
                FloatingMode.FULLSCREEN -> launchFullscreenVoiceModeWithPermissionCheck(permissionLauncher, colorScheme, typography)
                FloatingMode.SCREEN_OCR -> launchFloatingWindowWithPermissionCheck(permissionLauncher) {
                    launchFloatingModeIn(
                        mode = FloatingMode.SCREEN_OCR,
                        colorScheme = colorScheme,
                        typography = typography,
                        moveTaskToBackOnReady = moveTaskToBackOnReady
                    )
                }
                FloatingMode.BALL,
                FloatingMode.VOICE_BALL,
                FloatingMode.RESULT_DISPLAY -> {
                    // 这些模式暂时不处理，或者可以添加默认行为
                    AppLogger.d(TAG, "未实现的悬浮窗模式: $mode")
                }
            }
        }
    }


    fun toggleFloatingMode(colorScheme: ColorScheme? = null, typography: Typography? = null) {
        floatingWindowDelegate.toggleFloatingMode(colorScheme, typography)
    }

    fun setMasterPermissionStop(stop: ToolPermissionStop) {
        // Take the choice now. Storage comes back a frame or two later, and until it does the menus
        // would fall back to the stop that was there before (the old level once tools flip on).
        uiStateDelegate.updateMasterPermissionStop(stop)
        viewModelScope.launch { toolPermissionSystem.savePermissionStop(stop) }
    }

    // 附件相关方法
    /** Attachments still being added, per chat: sending or queueing holds off meanwhile (see [attachmentsPending]). */
    private val attachmentsInFlight = MutableStateFlow<Map<String?, Int>>(emptyMap())

    private fun countInFlight(chatId: String?, delta: Int) =
        attachmentsInFlight.update { all ->
            val next = (all[chatId] ?: 0) + delta
            if (next > 0) all + (chatId to next) else all - chatId
        }

    /**
     * True while an attachment added to [chatId] (a long paste turned into a file, say) is not in
     * its list yet: sending now would leave it for the next message.
     */
    fun attachmentsPending(chatId: String?): Boolean = chatId in attachmentsInFlight.value

    /**
     * A long paste left the input box ([shown] is what it shows now) to become a .txt attachment.
     * Counted as in flight from this call. When it cannot be attached, the paste goes back into
     * that chat's draft: as it was if the draft did not change meanwhile, else at its end.
     */
    fun handleLongPaste(next: TextFieldValue, pasted: IntRange, shown: TextFieldValue, chatId: String? = currentChatId.value) {
        if (!composerReady(chatId)) return
        if (chatId == null) {
            updateUserMessage(next, chatId)
            return
        }
        countInFlight(chatId, 1)
        // A toast of its own, so the text leaving the box is not a mystery. The chat's processing
        // state stays the reply's: it would offer a cancel meant for the model.
        showToast(context.getString(R.string.chat_processing_attachment))
        viewModelScope.launch {
            var staged: java.io.File? = null
            try {
                staged = com.ai.assistance.operit.ui.features.chat.components.style.input.common
                    .stageLongPaste(context, next.text, pasted)
                if (staged == null) showToast(context.getString(R.string.paste_attachment_failed))
                val added = staged != null && attachmentDelegate.handleAttachment(staged.absolutePath, chatId)
                if (!added) {
                    val draft = messageProcessingDelegate.draftForChat(chatId)
                    val restored = if (draft == shown.text) next else {
                        val text = draft + (if (draft.isEmpty() || draft.endsWith("\n")) "" else "\n") +
                            next.text.substring(pasted.first, pasted.last + 1)
                        TextFieldValue(text, TextRange(text.length))
                    }
                    messageProcessingDelegate.setDraftForChat(chatId, restored)
                }
            } finally {
                countInFlight(chatId, -1)
                staged?.let {
                    com.ai.assistance.operit.ui.features.chat.components.style.input.common
                        .releaseStagedPasteLater(context, it.absolutePath)
                }
            }
        }
    }

    /** Handles a file or image attachment selected by the user */
    fun handleAttachment(filePath: String, targetChatId: String? = currentChatId.value) {
        if (!composerReady(targetChatId)) return
        // Counted right away, before anything can be sent.
        countInFlight(targetChatId, 1)
        viewModelScope.launch {
            try {
                // 显示附件处理进度
                if (targetChatId != null) messageProcessingDelegate.setInputProcessingStateForChat(
                    targetChatId,
                    InputProcessingState.Processing(context.getString(R.string.chat_processing_attachment))
                )

                // To the chat it was added in, even if the user switches while it copies.
                attachmentDelegate.handleAttachment(filePath, targetChatId)

                // 清除附件处理进度显示
                if (targetChatId != null) messageProcessingDelegate.setInputProcessingStateForChat(targetChatId, InputProcessingState.Idle)
            } catch (e: Exception) {
                AppLogger.e(TAG, "处理附件失败", e)
                // 修改: 使用错误弹窗而不是 Toast 显示附件处理错误
                uiStateDelegate.showErrorMessage(context.getString(R.string.chat_attachment_processing_failed, e.message ?: ""))
                // 发生错误时也需要清除进度显示
                if (targetChatId != null) {
                    messageProcessingDelegate.setInputProcessingStateForChat(targetChatId, InputProcessingState.Idle)
                }
            }
        }.invokeOnCompletion {
            countInFlight(targetChatId, -1)
            // A picture pasted from the keyboard waits in a cache copy; it goes however this ended.
            com.ai.assistance.operit.ui.features.chat.components.style.input.common
                .releaseStagedPasteLater(context, filePath)
        }
    }

    /** Removes an attachment the user took out of the input box, by its file path */
    fun removeAttachment(filePath: String, chatId: String? = currentChatId.value) {
        if (composerReady(chatId)) attachmentDelegate.discardAttachment(filePath, chatId)
    }

    /**
     * Puts an edited copy of a picture in the input box in place of [oldPath], in the same spot.
     * Returns once it is there; throws if it could not be, so the editor keeps the changes.
     */
    suspend fun replaceEditedImage(oldPath: String, edited: java.io.File, fileName: String, chatId: String? = currentChatId.value) {
        // A message being got ready to send has already taken the pictures in the box.
        fun sending() = chatId != null && chatId in modelPreparingChatIds.value
        check(composerReady(chatId) && !sending()) { context.getString(R.string.attachment_edit_save_failed) }
        try {
            attachmentDelegate.replaceEditedImage(oldPath, edited, fileName, targetChatId = chatId, keepOld = ::sending)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            AppLogger.e(TAG, "Could not replace an edited picture", e)
            throw e
        }
    }

    /** Quotes an Orbit's own files in the input box, in place (no copies). */
    /**
     * Quotes [files] in the input box of [targetChatId], or of the chat open now. The files go to
     * that chat even if another is opened meanwhile; the caller shows it.
     */
    fun attachOrbitFiles(files: List<java.io.File>, targetChatId: String? = currentChatId.value) {
        if (files.isEmpty()) return
        viewModelScope.launch {
            try {
                attachmentDelegate.attachOrbitFiles(files, targetChatId)
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                AppLogger.e(TAG, "Could not quote Orbit files", e)
                uiStateDelegate.showErrorMessage(context.getString(R.string.chat_attachment_processing_failed, e.message ?: ""))
            }
        }
    }

    /** Inserts a reference to an attachment at the current cursor position in the user's message */
    fun insertAttachmentReference(attachment: AttachmentInfo, chatId: String? = currentChatId.value) {
        if (!composerReady(chatId)) return
        val currentMessage = userMessage.value
        val attachmentRef = attachmentDelegate.createAttachmentReference(attachment)

        // Insert at the end of the current message
        val currentText = currentMessage.text
        val newText = "$currentText $attachmentRef "
        updateUserMessage(TextFieldValue(newText, selection = TextRange(newText.length)), chatId)

        // Show a toast to confirm insertion
        uiStateDelegate.showToast(context.getString(R.string.chat_inserted_attachment_ref, attachment.fileName))
    }

    /** 隐藏 @ mention 建议面板 */
    fun hideMentionSuggestionPanel() {
        clearMentionSuggestionState()
    }

    /** Captures the current screen content and attaches it to the message */
    fun captureScreenContent(chatId: String? = currentChatId.value) {
        if (!composerReady(chatId)) return
        viewModelScope.launch {
            try {
                // 显示屏幕内容获取进度
                if (chatId != null) messageProcessingDelegate.setInputProcessingStateForChat(
                    chatId,
                    InputProcessingState.Processing(context.getString(R.string.chat_fetching_screen_content))
                )
                uiStateDelegate.showToast(context.getString(R.string.chat_fetching_screen_content))

                // 直接委托给attachmentDelegate执行
                attachmentDelegate.captureScreenContent(target = chatId)

                // 清除进度显示
                if (chatId != null) messageProcessingDelegate.setInputProcessingStateForChat(chatId, InputProcessingState.Idle)
            } catch (e: Exception) {
                AppLogger.e(TAG, "截取屏幕内容失败", e)
                uiStateDelegate.showErrorMessage(context.getString(R.string.chat_capture_screen_failed, e.message ?: ""))
                if (chatId != null) {
                    messageProcessingDelegate.setInputProcessingStateForChat(chatId, InputProcessingState.Idle)
                }
            }
        }
    }

    /** 获取设备当前通知数据并添加为附件 */
    fun captureNotifications(chatId: String? = currentChatId.value) {
        if (!composerReady(chatId)) return
        viewModelScope.launch {
            try {
                // 显示通知获取进度
                if (chatId != null) messageProcessingDelegate.setInputProcessingStateForChat(
                    chatId,
                    InputProcessingState.Processing(context.getString(R.string.chat_fetching_notifications))
                )
                uiStateDelegate.showToast(context.getString(R.string.chat_fetching_notifications))

                // 直接委托给attachmentDelegate执行
                attachmentDelegate.captureNotifications(target = chatId)

                // 清除进度显示
                if (chatId != null) messageProcessingDelegate.setInputProcessingStateForChat(chatId, InputProcessingState.Idle)
            } catch (e: Exception) {
                AppLogger.e(TAG, "获取通知数据失败", e)
                uiStateDelegate.showErrorMessage(context.getString(R.string.chat_fetch_notifications_failed, e.message ?: ""))
                if (chatId != null) {
                    messageProcessingDelegate.setInputProcessingStateForChat(chatId, InputProcessingState.Idle)
                }
            }
        }
    }

    /** 获取设备当前位置数据并添加为附件 */
    fun captureLocation(chatId: String? = currentChatId.value) {
        if (!composerReady(chatId)) return
        viewModelScope.launch {
            try {
                // 显示位置获取进度
                if (chatId != null) messageProcessingDelegate.setInputProcessingStateForChat(
                    chatId,
                    InputProcessingState.Processing(context.getString(R.string.chat_fetching_location))
                )
                uiStateDelegate.showToast(context.getString(R.string.chat_fetching_location))

                // 直接委托给attachmentDelegate执行
                attachmentDelegate.captureLocation(target = chatId)
                
                // 隐藏进度状态
                if (chatId != null) messageProcessingDelegate.setInputProcessingStateForChat(chatId, InputProcessingState.Idle)
            } catch (e: Exception) {
                AppLogger.e(TAG, "Error capturing location", e)
                uiStateDelegate.showToast(context.getString(R.string.chat_fetch_location_failed, e.message ?: ""))
                if (chatId != null) {
                    messageProcessingDelegate.setInputProcessingStateForChat(chatId, InputProcessingState.Idle)
                }
            }
        }
    }

    /**
     * 捕获记忆文件夹作为附件
     */
    fun captureMemoryFolders(folderPaths: List<String>, chatId: String? = currentChatId.value) {
        if (!composerReady(chatId)) return
        viewModelScope.launch {
            try {
                // 显示记忆文件夹附着进度
                if (chatId != null) messageProcessingDelegate.setInputProcessingStateForChat(
                    chatId,
                    InputProcessingState.Processing(context.getString(R.string.chat_attaching_memory_folders))
                )
                uiStateDelegate.showToast(context.getString(R.string.chat_attaching_memory_folders))

                // 直接委托给attachmentDelegate执行
                attachmentDelegate.captureMemoryFolders(folderPaths, chatId)

                // 清除进度显示
                if (chatId != null) messageProcessingDelegate.setInputProcessingStateForChat(chatId, InputProcessingState.Idle)
            } catch (e: Exception) {
                AppLogger.e(TAG, "附着记忆文件夹失败", e)
                uiStateDelegate.showErrorMessage(context.getString(R.string.chat_attach_memory_folders_failed, e.message ?: ""))
                if (chatId != null) {
                    messageProcessingDelegate.setInputProcessingStateForChat(chatId, InputProcessingState.Idle)
                }
            }
        }
    }

    /** Handles a photo taken by the camera */
    fun handleTakenPhoto(uri: Uri, chatId: String? = currentChatId.value) {
        if (!composerReady(chatId)) return
        viewModelScope.launch {
            attachmentDelegate.handleTakenPhoto(uri, chatId)
        }
    }

    /** Attaches a package's prompt content to the current message as an attachment */
    fun attachPackage(packageName: String, chatId: String? = currentChatId.value) {
        if (!composerReady(chatId)) return
        viewModelScope.launch {
            try {
                attachmentDelegate.attachPackage(packageName, chatId)
            } catch (e: Exception) {
                AppLogger.e(TAG, "添加包附件失败", e)
                uiStateDelegate.showToast(context.getString(R.string.attachment_package_failed, packageName))
            }
        }
    }

    private fun updateMentionSuggestionState(value: TextFieldValue) {
        if (value.composition == null && value.selection.collapsed &&
            value.selection.end == value.text.length &&
            com.ai.assistance.operit.ui.features.chat.util.chatShortcutSuggestions(value.text).isNotEmpty()) {
            _showMentionSuggestionPanel.value = true
            _mentionSuggestionTriggerChar.value = '/'
            _mentionSearchQuery.value = value.text.drop(1)
            return
        }
        val activeMention = findActiveMentionTrigger(value)
        if (activeMention == null) {
            clearMentionSuggestionState()
            return
        }

        _showMentionSuggestionPanel.value = true
        _mentionSuggestionTriggerChar.value = activeMention.triggerChar
        _mentionSearchQuery.value = activeMention.query
    }

    private fun clearMentionSuggestionState() {
        _showMentionSuggestionPanel.value = false
        _mentionSuggestionTriggerChar.value = null
        _mentionSearchQuery.value = ""
    }

    private fun findActiveMentionTrigger(value: TextFieldValue): ActiveMentionTrigger? {
        val text = value.text
        val cursor = value.selection.start.coerceIn(0, text.length)
        var index = cursor - 1
        while (index >= 0) {
            val currentChar = text[index]
            if (currentChar.isWhitespace()) {
                return null
            }
            if (currentChar != '@' && currentChar != '/') {
                index -= 1
                continue
            }
            if (currentChar == '@' && index > 0 && isMentionContinuation(text[index - 1], '@')) {
                index -= 1
                continue
            }
            if (currentChar == '/' && index > 0 && !text[index - 1].isWhitespace()) {
                index -= 1
                continue
            }

            val query = text.substring(index + 1, cursor)
            if (query.any(Char::isWhitespace)) {
                return null
            }

            return ActiveMentionTrigger(
                triggerChar = currentChar,
                triggerIndex = index,
                query = query.trim(),
            )
        }
        return null
    }

    private suspend fun awaitCurrentChat(chatId: String, maxWaitCount: Int = 40): Boolean {
        var waitCount = 0
        while (currentChatId.value != chatId && waitCount < maxWaitCount) {
            delay(50)
            waitCount++
        }
        return currentChatId.value == chatId
    }

    private suspend fun resolveTargetChatIdForSharedContent(targetChatId: String?, switchedByCaller: Boolean = false): String? {
        if (!targetChatId.isNullOrBlank()) {
            // The page opens the chat itself; the share is kept for that chat whether or not it is open yet.
            if (switchedByCaller) return targetChatId
            if (currentChatId.value != targetChatId) {
                switchChat(targetChatId)
                if (!awaitCurrentChat(targetChatId)) {
                    AppLogger.e(TAG, "Failed to switch to target chat: $targetChatId")
                    return null
                }
            }
            return targetChatId
        }

        val existingChatIds = chatHistories.value.mapTo(mutableSetOf()) { it.id }
        val previousCurrentChatId = currentChatId.value
        createNewChat()

        var waitCount = 0
        var createdChatId: String? = null
        while (createdChatId.isNullOrBlank() && waitCount < 40) {
            createdChatId = chatHistories.value.firstOrNull { it.id !in existingChatIds }?.id
                ?: currentChatId.value
                    ?.takeIf { it != previousCurrentChatId && it !in existingChatIds }
            if (createdChatId.isNullOrBlank()) {
                delay(50)
                waitCount++
            }
        }

        if (createdChatId.isNullOrBlank()) {
            AppLogger.e(TAG, "Failed to detect newly created chat")
            return null
        }

        if (currentChatId.value != createdChatId) {
            switchChat(createdChatId)
            if (!awaitCurrentChat(createdChatId)) {
                AppLogger.e(TAG, "Failed to activate newly created chat: $createdChatId")
                return null
            }
        }

        return createdChatId
    }

    /**
     * Handles shared files from external apps
     * Attaches files to the selected chat or a newly created chat, then pre-fills the message
     */
    /** The draft of [chatId] with [text] added after what is already typed, cursor at the end. */
    private fun mergeIntoDraft(chatId: String, text: String): TextFieldValue {
        val draft = messageProcessingDelegate.draftForChat(chatId).trimEnd()
        val merged = if (draft.isBlank() || draft.trim() == text) text else "$draft\n\n$text"
        return TextFieldValue(merged, androidx.compose.ui.text.TextRange(merged.length))
    }

    /** [switchedByCaller]: the page itself opens [targetChatId]; the text goes to that chat's box without switching here. */
    fun handleSharedText(text: String, targetChatId: String? = null, switchedByCaller: Boolean = false) {
        val sharedText = text.trim()
        if (sharedText.isBlank()) return

        viewModelScope.launch {
            try {
                val chatId = resolveTargetChatIdForSharedContent(targetChatId, switchedByCaller)
                if (chatId == null) {
                    AppLogger.e(TAG, "Failed to prepare target chat for shared text")
                    uiStateDelegate.showErrorMessage(
                        context.getString(R.string.chat_prepare_shared_target_failed)
                    )
                    return@launch
                }

                // What the user had typed there stays, with the shared text after it.
                messageProcessingDelegate.setDraftForChat(chatId, mergeIntoDraft(chatId, sharedText))
            } catch (e: Exception) {
                AppLogger.e(TAG, "处理分享文本失败", e)
                uiStateDelegate.showErrorMessage(
                    context.getString(R.string.chat_process_shared_files_failed, e.message ?: "")
                )
            }
        }
    }

    fun handleSharedFiles(
        uris: List<Uri>, targetChatId: String? = null, sharedText: String? = null, switchedByCaller: Boolean = false,
    ) {
        AppLogger.d(TAG, "handleSharedFiles called with ${uris.size} file(s)")
        uris.forEachIndexed { index, uri ->
            AppLogger.d(TAG, "  [$index] URI: $uri")
        }
        
        viewModelScope.launch {
            try {
                val chatId = resolveTargetChatIdForSharedContent(targetChatId, switchedByCaller)
                if (chatId == null) {
                    AppLogger.e(TAG, "Failed to prepare target chat for shared files")
                    uiStateDelegate.showErrorMessage(
                        context.getString(R.string.chat_prepare_shared_target_failed)
                    )
                    return@launch
                }

                AppLogger.d(TAG, "Target chat prepared successfully: $chatId")

                // Show processing state
                messageProcessingDelegate.setInputProcessingStateForChat(
                    chatId,
                    InputProcessingState.Processing(context.getString(R.string.chat_processing_shared_files))
                )

                // Attach each file
                AppLogger.d(TAG, "Starting to attach ${uris.size} file(s)...")
                uris.forEachIndexed { index, uri ->
                    val filePath = uri.toString()
                    AppLogger.d(TAG, "Attaching file [$index]: $filePath")
                    // The whole batch goes to the chat chosen, even if another is opened meanwhile.
                    attachmentDelegate.handleAttachment(filePath, chatId)
                    delay(100) // Small delay between files
                }
                AppLogger.d(TAG, "All files attached successfully")
                
                val text = sharedText?.trim()
                if (!text.isNullOrBlank()) {
                    messageProcessingDelegate.setDraftForChat(chatId, mergeIntoDraft(chatId, text))
                } else if (messageProcessingDelegate.draftForChat(chatId).isBlank()) {
                    AppLogger.d(TAG, "Setting pre-filled message")
                    messageProcessingDelegate.setDraftForChat(
                        chatId, TextFieldValue(context.getString(R.string.chat_prefill_check_file)))
                }

                // Clear processing state
                messageProcessingDelegate.setInputProcessingStateForChat(chatId, InputProcessingState.Idle)
                
                AppLogger.d(TAG, "Successfully processed shared files")
                uiStateDelegate.showToast(context.getString(R.string.chat_added_files_count, uris.size))
            } catch (e: Exception) {
                AppLogger.e(TAG, "处理分享文件失败", e)
                uiStateDelegate.showErrorMessage(context.getString(R.string.chat_process_shared_files_failed, e.message ?: ""))
                val chatId = currentChatId.value
                if (chatId != null) {
                    messageProcessingDelegate.setInputProcessingStateForChat(chatId, InputProcessingState.Idle)
                }
            }
        }
    }

    /** 确保AI服务可用，如果当前实例为空则创建一个默认实例 */
    fun ensureAiServiceAvailable() {
        if (enhancedAiService == null) {
            viewModelScope.launch {
                try {
                    // 使用默认配置或保存的配置创建一个新实例
                    AppLogger.d(TAG, "创建默认EnhancedAIService实例")
                    apiConfigDelegate.useDefaultConfig()

                    // 等待服务实例创建完成
                    var retryCount = 0
                    while (enhancedAiService == null && retryCount < 3) {
                        kotlinx.coroutines.delay(500)
                        retryCount++
                    }

                    if (enhancedAiService == null) {
                        AppLogger.e(TAG, "无法创建EnhancedAIService实例")
                        // 修改: 使用错误弹窗而不是 Toast 显示服务初始化错误
                        uiStateDelegate.showErrorMessage(context.getString(R.string.chat_ai_service_init_network_hint))
                    } else {
                        AppLogger.d(TAG, "成功创建EnhancedAIService实例")
                    }
                } catch (e: Exception) {
                    AppLogger.e(TAG, "创建EnhancedAIService实例时出错", e)
                    // 修改: 使用错误弹窗而不是 Toast 显示服务初始化错误
                    uiStateDelegate.showErrorMessage(context.getString(R.string.chat_ai_service_init_failed, e.message ?: ""))
                }
            }
        }
    }

    /** 重置附件面板状态 - 在发送消息后关闭附件面板 */
    fun resetAttachmentPanelState() {
        _attachmentPanelState.value = false
    }

    /** 更新附件面板状态 */
    fun updateAttachmentPanelState(isExpanded: Boolean) {
        _attachmentPanelState.value = isExpanded
    }

    // WebView控制方法
    fun toggleWebView() {
        if (_showWebView.value) {
            workspaceOpenJob?.cancel()
            _isWorkspacePreparing.value = false
            _showWebView.value = false
            return
        }

        if (_isWorkspacePreparing.value) {
            AppLogger.d(TAG, "工作区正在准备中，忽略重复打开请求")
            return
        }

        workspaceOpenJob?.cancel()
        workspaceOpenJob = viewModelScope.launch {
            _isWorkspacePreparing.value = true
            try {
                if (_showAiComputer.value) {
                    _showAiComputer.value = false
                    AppLogger.d(TAG, "AI电脑已关闭（由于打开工作区）")
                }

                val chatId = awaitWorkspaceChatId()
                if (chatId != null) {
                    prepareWorkspaceServerForCurrentChat(chatId)
                } else {
                    AppLogger.w(TAG, "打开工作区时未获取到聊天ID，将直接显示工作区页面")
                }

                _showWebView.value = true
            } catch (e: CancellationException) {
                AppLogger.d(TAG, "工作区打开流程已取消")
                throw e
            } catch (e: IOException) {
                AppLogger.e(TAG, "Failed to start workspace web server", e)
                showErrorMessage(context.getString(R.string.chat_start_workspace_server_failed))
            } catch (e: Exception) {
                AppLogger.e(TAG, "打开工作区失败", e)
                uiStateDelegate.showErrorMessage(
                    context.getString(R.string.chat_update_workspace_server_failed, e.message ?: "")
                )
            } finally {
                _isWorkspacePreparing.value = false
            }
        }
    }

    private suspend fun awaitWorkspaceChatId(): String? {
        currentChatId.value?.let { return it }

        createNewChat()

        var waitCount = 0
        while (currentChatId.value == null && waitCount < 10) {
            delay(100)
            waitCount++
        }

        return currentChatId.value
    }

    private fun isWorkspaceServerEnabled(workspacePath: String, workspaceEnv: String?): Boolean {
        if (workspaceEnv?.startsWith("repo:", ignoreCase = true) == true) {
            return false
        }
        return WorkspaceConfigReader.readConfig(workspacePath).server.enabled
    }

    private suspend fun prepareWorkspaceServer(workspacePath: String, workspaceEnv: String?): Boolean {
        return withContext(Dispatchers.IO) {
            val webServer = LocalWebServer.getInstance(context, LocalWebServer.ServerType.WORKSPACE)
            val serverEnabled = isWorkspaceServerEnabled(workspacePath, workspaceEnv)

            if (!serverEnabled) {
                if (webServer.isRunning()) {
                    webServer.stop()
                }
                false
            } else {
                if (!webServer.isRunning()) {
                    webServer.start()
                }
                webServer.updateChatWorkspace(workspacePath, workspaceEnv)
                true
            }
        }
    }

    private suspend fun prepareWorkspaceServerForCurrentChat(chatId: String) {
        val chat = chatHistories.value.find { it.id == chatId }
        val workspacePath = chat?.workspace
        val workspaceEnv = chat?.workspaceEnv

        if (workspacePath == null) {
            AppLogger.w(TAG, "Chat $chatId has no workspace bound. Web server not updated.")
            return
        }

        if (prepareWorkspaceServer(workspacePath, workspaceEnv)) {
            AppLogger.d(TAG, "Web服务器工作空间已更新为: $workspacePath env=$workspaceEnv for chat $chatId")
        } else {
            AppLogger.d(TAG, "工作区服务器已按配置禁用: $workspacePath env=$workspaceEnv for chat $chatId")
        }
    }


    // 更新当前聊天ID的Web服务器工作空间
    fun updateWebServerForCurrentChat(chatId: String) {
        viewModelScope.launch {
            try {
                prepareWorkspaceServerForCurrentChat(chatId)
            } catch (e: Exception) {
                AppLogger.e(TAG, "更新Web服务器工作空间失败", e)
                uiStateDelegate.showErrorMessage(
                    context.getString(R.string.chat_update_workspace_server_failed, e.message ?: "")
                )
            }
        }
    }

    // 强制WebView刷新
    fun refreshWebView() {
        _webViewRefreshCounter.value += 1
    }

    private fun notifyWorkspacePreviewRefresh(
        workspacePath: String,
        workspaceEnv: String?,
        affectedPaths: List<String>,
        source: String
    ) {
        WorkspacePreviewRefreshBus.tryEmit(
            WorkspacePreviewRefreshEvent(
                workspacePath = workspacePath,
                workspaceEnv = workspaceEnv,
                affectedPaths = affectedPaths,
                source = source
            )
        )
    }

    private fun resolveWorkspaceEnvForPath(workspacePath: String): String? {
        val activeChatId = currentChatId.value
        val activeChat =
            chatHistories.value.firstOrNull { history ->
                history.id == activeChatId && history.workspace == workspacePath
            }
        if (activeChat != null) {
            return activeChat.workspaceEnv
        }
        return chatHistories.value.firstOrNull { it.workspace == workspacePath }?.workspaceEnv
    }

    // 用于启动文件选择器并处理结果
    fun startFileChooserForResult(intent: Intent, callback: (Int, Intent?) -> Unit) {
        fileChooserCallback = callback
        // 通过UIStateDelegate广播一个请求，让Activity处理文件选择
        uiStateDelegate.requestFileChooser(intent)
    }

    // 供Activity调用，处理文件选择结果
    fun handleFileChooserResult(resultCode: Int, data: Intent?) {
        fileChooserCallback?.invoke(resultCode, data)
        fileChooserCallback = null
    }

    /** 设置权限系统的颜色方案 */
    fun setPermissionSystemColorScheme(colorScheme: ColorScheme?) {
        toolPermissionSystem.setColorScheme(colorScheme)
    }

    fun launchFloatingModeIn(
            mode: FloatingMode,
            colorScheme: ColorScheme? = null,
            typography: Typography? = null,
            moveTaskToBackOnReady: Boolean = false
    ) {
        floatingWindowDelegate.launchInMode(mode, colorScheme, typography, moveTaskToBackOnReady)
    }
    
    /**
     * 从Widget启动悬浮窗到指定模式（使用默认主题）
     */
    fun launchFloatingWindowInMode(mode: FloatingMode) {
        launchFloatingModeIn(mode, null, null)
    }

    fun launchWindowFloatingModeAfterMicPermissionGranted(
            colorScheme: ColorScheme? = null,
            typography: Typography? = null,
            moveTaskToBackOnReady: Boolean = false
    ) {
        if (!FloatingMode.WINDOW.available) {
            showToast(context.getString(R.string.floating_chat_temporarily_disabled))
            return
        }
        if (!Settings.canDrawOverlays(context)) {
            openOverlayPermissionSettings()
            return
        }

        launchFloatingModeIn(
            mode = FloatingMode.WINDOW,
            colorScheme = colorScheme,
            typography = typography,
            moveTaskToBackOnReady = moveTaskToBackOnReady
        )
    }

    fun launchFloatingWindowWithPermissionCheck(
            launcher: ActivityResultLauncher<String>,
            onPermissionGranted: () -> Unit
    ) {
        val hasMicPermission =
                android.content.pm.PackageManager.PERMISSION_GRANTED ==
                        context.checkSelfPermission(Manifest.permission.RECORD_AUDIO)
        val canDrawOverlays = Settings.canDrawOverlays(context)

        if (!hasMicPermission) {
            launcher.launch(Manifest.permission.RECORD_AUDIO)
        } else if (!canDrawOverlays) {
            openOverlayPermissionSettings()
        } else {
            onPermissionGranted()
        }
    }

    fun launchFullscreenVoiceModeWithPermissionCheck(
            launcher: ActivityResultLauncher<String>,
            colorScheme: ColorScheme? = null,
            typography: Typography? = null
    ) {
        val hasMicPermission =
                android.content.pm.PackageManager.PERMISSION_GRANTED ==
                        context.checkSelfPermission(Manifest.permission.RECORD_AUDIO)
        val canDrawOverlays = Settings.canDrawOverlays(context)

        if (!hasMicPermission) {
            launcher.launch(Manifest.permission.RECORD_AUDIO)
        } else if (!canDrawOverlays) {
            openOverlayPermissionSettings()
        } else {
            // Directly launch fullscreen voice mode
            launchFloatingModeIn(FloatingMode.FULLSCREEN, colorScheme, typography)
        }
    }

    private fun openOverlayPermissionSettings() {
        val intent =
                Intent(
                        Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                        Uri.parse("package:${context.packageName}")
                )
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(intent)
        showToast(context.getString(R.string.chat_need_overlay_permission_start_voice_assistant))
    }

    override fun onCleared() {
        com.ai.assistance.operit.services.floating.FloatingOrbit.publishAppSending(emptyList())
        super.onCleared()
        inputProcessingStateListenerJob?.cancel()
        voiceStateCollectionJob?.cancel()
        // 清理悬浮窗资源
        floatingWindowDelegate.cleanup()

        if (::mainChatCore.isInitialized) coreUiBridge?.let { mainChatCore.detachUi(it) }
        
        // 清理语音服务资源
        // An Orbit's own voice is released through the factory, so its slot does not keep a closed service.
        voiceService?.let { if (voiceServiceIsOwn) VoiceServiceFactory.releaseOwnInstance(it) else it.shutdown() }

        // 不再在这里停止Web服务器，因为使用的是单例模式
        // 服务器应在应用退出时由Application类或专门的服务管理类关闭
        // 这样可以在界面切换时保持服务器的连续运行
    }

    /** 更新指定聊天的标题 */
    fun updateChatTitle(chatId: String, newTitle: String) {
        titleGenerationJobs[chatId]?.cancel()
        chatHistoryDelegate.updateChatTitle(chatId, newTitle)
    }

    private val _regeneratingTitleIds = MutableStateFlow<Set<String>>(emptySet())
    suspend fun estimateConversationCost(chatId: String): com.ai.assistance.operit.data.stats.ChatCostEstimate =
        com.ai.assistance.operit.data.stats.estimateChatCost(context, chatId)

    val regeneratingTitleIds: StateFlow<Set<String>> = _regeneratingTitleIds
    private val titleGenerationJobs = mutableMapOf<String, kotlinx.coroutines.Job>()

    fun regenerateChatTitle(chatId: String) {
        if (chatId in _regeneratingTitleIds.value) return
        val originalTitle = chatHistories.value.firstOrNull { it.id == chatId }?.title ?: return
        _regeneratingTitleIds.value += chatId
        val job = viewModelScope.launch(start = kotlinx.coroutines.CoroutineStart.LAZY) {
            try {
                val recentText = com.ai.assistance.operit.core.config.RecentConversationTitleInput.build(
                    chatHistoryDelegate.getRecentChatHistoryForTitle(chatId).map { it.sender to it.content },
                )
                if (recentText.isBlank()) {
                    uiStateDelegate.showErrorMessage(context.getString(R.string.chat_title_no_content))
                    return@launch
                }
                val title = withTimeoutOrNull(60_000L) {
                    EnhancedAIService.getChatInstance(context, chatId)
                        .generateConversationTitle(userText = recentText, fromRecentConversation = true)
                }.orEmpty()
                if (title.isBlank()) {
                    uiStateDelegate.showErrorMessage(context.getString(R.string.chat_title_generation_failed))
                } else if (chatHistories.value.firstOrNull { it.id == chatId }?.title == originalTitle) {
                    // 用户在请求期间手动改名或删除对话时，不用迟到的结果覆盖其操作。
                    chatHistoryDelegate.updateChatTitleAndWait(chatId, title)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                uiStateDelegate.showErrorMessage(context.getString(R.string.chat_title_generation_failed))
            } finally {
                _regeneratingTitleIds.value -= chatId
                titleGenerationJobs.remove(chatId)
            }
        }
        titleGenerationJobs[chatId] = job
        job.start()
    }

    /** 更新指定聊天绑定的角色卡 */
    fun updateChatCharacterCardBinding(chatId: String, characterCardName: String?) {
        chatHistoryDelegate.updateChatCharacterCard(chatId, characterCardName)
    }

    /** 更新指定聊天绑定的群组角色卡 */
    fun updateChatCharacterGroupBinding(chatId: String, characterGroupId: String?) {
        chatHistoryDelegate.updateChatCharacterGroup(chatId, characterGroupId)
    }

    /** 同时更新指定聊天绑定的角色卡与群组 */
    fun updateChatCharacterBinding(
        chatId: String,
        characterCardName: String?,
        characterGroupId: String?
    ) {
        chatHistoryDelegate.updateChatCharacterBinding(chatId, characterCardName, characterGroupId)
    }

    /** 更新指定聊天的标题 */
    fun bindChatToWorkspace(chatId: String, workspace: String, workspaceEnv: String? = null) {
        // 1. Persist the change
        chatHistoryDelegate.bindChatToWorkspace(chatId, workspace, workspaceEnv)

        // 2. Update the web server with the new path and refresh
        viewModelScope.launch {
            try {
                if (prepareWorkspaceServer(workspace, workspaceEnv)) {
                    AppLogger.d(TAG, "Web server workspace updated to: $workspace env=$workspaceEnv for chat $chatId")
                } else {
                    AppLogger.d(TAG, "Workspace server disabled by config for: $workspace env=$workspaceEnv")
                }

                // 3. Trigger a refresh of the WebView
                refreshWebView()
            } catch (e: Exception) {
                AppLogger.e(TAG, "Failed to update web server workspace after binding", e)
                uiStateDelegate.showErrorMessage(
                    context.getString(R.string.chat_update_workspace_server_failed, e.message ?: "")
                )
            }
        }
    }

    /** 解绑聊天的工作区 */
    fun unbindChatFromWorkspace(chatId: String) {
        // 1. Persist the change
        chatHistoryDelegate.unbindChatFromWorkspace(chatId)

        // 2. Stop the web server or clear workspace
        viewModelScope.launch {
            try {
                withContext(Dispatchers.IO) {
                    val webServer = LocalWebServer.getInstance(context, LocalWebServer.ServerType.WORKSPACE)
                    if (webServer.isRunning()) {
                        webServer.stop()
                    }
                }
                AppLogger.d(TAG, "Web server stopped after unbinding workspace for chat $chatId")

                // 3. Trigger a refresh of the WebView
                refreshWebView()
            } catch (e: Exception) {
                AppLogger.e(TAG, "Failed to stop web server after unbinding", e)
                uiStateDelegate.showErrorMessage(
                    context.getString(R.string.chat_stop_workspace_server_failed, e.message ?: "")
                )
            }
        }
    }

    suspend fun renameWorkspace(
        chatId: String,
        newWorkspaceName: String
    ): WorkspaceRenameResult {
        val result = chatHistoryDelegate.renameWorkspaceAndChat(chatId, newWorkspaceName)
        runCatching {
            if (prepareWorkspaceServer(result.workspacePath, result.workspaceEnv)) {
                AppLogger.d(
                    TAG,
                    "Web server workspace renamed to: ${result.workspacePath} env=${result.workspaceEnv} for chat $chatId"
                )
            } else {
                AppLogger.d(
                    TAG,
                    "Workspace server disabled by config after rename: ${result.workspacePath} env=${result.workspaceEnv}"
                )
            }
            refreshWebView()
        }.onFailure { e ->
            AppLogger.e(TAG, "Failed to refresh workspace after rename", e)
            uiStateDelegate.showErrorMessage(
                context.getString(R.string.chat_update_workspace_server_failed, e.message ?: "")
            )
        }
        return result
    }

    /** 在工作区中执行命令（来自 config.json 按钮） */
    @RequiresApi(Build.VERSION_CODES.O)
    fun executeCommandInWorkspace(command: CommandConfig, workspacePath: String) {
        val toolName = command.tool?.trim().orEmpty()
        if (toolName.isNotEmpty()) {
            executeWorkspaceTool(command, workspacePath, toolName)
            return
        }

        val commandText = command.command?.trim().orEmpty()
        if (commandText.isBlank()) {
            uiStateDelegate.showErrorMessage(
                context.getString(R.string.chat_execute_command_failed, "No command/tool configured")
            )
            return
        }

        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            uiStateDelegate.showErrorMessage(context.getString(R.string.chat_terminal_requires_android_8))
            return
        }
        val terminalInstance = terminal ?: return

        if (command.usesDedicatedSession) {
            executeBackgroundWorkspaceCommand(command, workspacePath, commandText)
            return
        }

        if (workspaceCommandExecutionJob?.isActive == true) {
            uiStateDelegate.showToast(context.getString(R.string.workspace_command_already_running))
            return
        }

        workspaceCommandExecutionJob = viewModelScope.launch {
            var sessionId: String? = null
            try {
                AppLogger.d(TAG, "Executing workspace command: $commandText in $workspacePath")
                
                val workspaceDir = File(workspacePath)

                // 使用工作区的共享会话
                var sharedSessionId = workspaceTerminalSessions[workspacePath]

                // 如果会话不存在或已关闭，创建新会话
                if (sharedSessionId == null || terminalInstance.terminalState.value.sessions.none { it.id == sharedSessionId }) {
                    val workspaceName = workspaceDir.name.take(4) // 只取前4位

                    sharedSessionId = terminalInstance.createSession("Workspace: $workspaceName")

                    // 保存会话 ID
                    workspaceTerminalSessions[workspacePath] = sharedSessionId

                    AppLogger.d(
                        TAG,
                        "Created new workspace terminal session $sharedSessionId for $workspacePath"
                    )
                }

                sessionId = sharedSessionId

                val activeSessionId = sessionId ?: return@launch

                terminalInstance.executeCommand(activeSessionId, "cd \"${workspaceDir.absolutePath}\"")

                _workspaceCommandExecutionState.value =
                    WorkspaceCommandExecutionState(
                        workspacePath = workspacePath,
                        commandLabel = command.label,
                        commandText = commandText,
                        sessionId = activeSessionId,
                        usesDedicatedSession = command.usesDedicatedSession
                    )

                terminalInstance.executeCommandFlow(activeSessionId, commandText).collect { event ->
                    val currentState = _workspaceCommandExecutionState.value
                    if (currentState?.sessionId != activeSessionId) {
                        return@collect
                    }

                    if (event.isCompleted) {
                        val finalEntries = event.outputChunk.toWorkspaceCommandOutputEntries()
                        _workspaceCommandExecutionState.value =
                            currentState.copy(
                                outputEntries =
                                    finalEntries.takeIf { it.isNotEmpty() }
                                        ?: currentState.outputEntries,
                                isRunning = false,
                                isCancelling = false
                            )
                        notifyWorkspacePreviewRefresh(
                            workspacePath = workspacePath,
                            workspaceEnv = resolveWorkspaceEnvForPath(workspacePath),
                            affectedPaths = listOf(workspacePath),
                            source = "workspace_command:${command.id}"
                        )
                    } else {
                        val appendedEntries = event.outputChunk.toWorkspaceCommandOutputEntries()
                        if (appendedEntries.isEmpty()) {
                            return@collect
                        }
                        _workspaceCommandExecutionState.value =
                            currentState.copy(
                                outputEntries = currentState.outputEntries + appendedEntries
                            )
                    }
                }

                val currentState = _workspaceCommandExecutionState.value
                if (currentState?.sessionId == activeSessionId && !currentState.isVisible) {
                    _workspaceCommandExecutionState.value = null
                }
            } catch (e: Exception) {
                AppLogger.e(TAG, "Failed to execute workspace command", e)
                if (_workspaceCommandExecutionState.value?.sessionId == sessionId) {
                    _workspaceCommandExecutionState.value = null
                }
                uiStateDelegate.showErrorMessage(
                    context.getString(R.string.chat_execute_command_failed, e.message ?: "")
                )
            } finally {
                workspaceCommandExecutionJob = null
            }
        }
    }

    @RequiresApi(Build.VERSION_CODES.O)
    private fun executeBackgroundWorkspaceCommand(
        command: CommandConfig,
        workspacePath: String,
        commandText: String
    ) {
        viewModelScope.launch {
            try {
                AppLogger.d(TAG, "Executing background workspace command: $commandText in $workspacePath")

                val terminalInstance = terminal ?: run {
                    uiStateDelegate.showErrorMessage(context.getString(R.string.chat_terminal_requires_android_8))
                    return@launch
                }
                val workspaceDir = File(workspacePath)
                val sessionTitle = command.sessionTitle ?: command.label
                val dedicatedSessionId = terminalInstance.createSession(sessionTitle)

                terminalInstance.executeCommand(dedicatedSessionId, "cd \"${workspaceDir.absolutePath}\"")
                terminalInstance.sendInput(dedicatedSessionId, commandText + "\r")
                openAiComputerForTerminalSession()

                AppLogger.d(
                    TAG,
                    "Background workspace command started in dedicated terminal session $dedicatedSessionId"
                )
            } catch (e: Exception) {
                AppLogger.e(TAG, "Failed to execute background workspace command", e)
                uiStateDelegate.showErrorMessage(
                    context.getString(R.string.chat_execute_command_failed, e.message ?: "")
                )
            }
        }
    }

    private fun openAiComputerForTerminalSession() {
        if (_showWebView.value) {
            _showWebView.value = false
            AppLogger.d(TAG, "工作区已关闭（由于打开后台命令终端）")
        }
        _showAiComputer.value = true
    }

    fun dismissWorkspaceCommandExecutionDialog(workspacePath: String) {
        val currentState = _workspaceCommandExecutionState.value ?: return
        if (currentState.workspacePath != workspacePath) {
            return
        }
        _workspaceCommandExecutionState.value =
            if (currentState.isRunning) {
                currentState.copy(isVisible = false)
            } else {
                null
            }
    }

    @RequiresApi(Build.VERSION_CODES.O)
    fun cancelWorkspaceCommandExecution() {
        val currentState = _workspaceCommandExecutionState.value ?: return
        if (!currentState.isRunning || currentState.isCancelling || Build.VERSION.SDK_INT < Build.VERSION_CODES.O) {
            return
        }

        _workspaceCommandExecutionState.value = currentState.copy(isCancelling = true)
        terminal?.sendInterruptSignal(currentState.sessionId)
    }

    private fun executeWorkspaceTool(command: CommandConfig, workspacePath: String, toolName: String) {
        viewModelScope.launch {
            try {
                val workspaceDir = File(workspacePath)
                val toolParameters = command.toolParameters.map { (name, value) ->
                    ToolParameter(
                        name = name,
                        value = resolveWorkspaceToolParameterValue(name, value, workspaceDir)
                    )
                }
                val tool = AITool(
                    name = toolName,
                    parameters = toolParameters,
                    description = "Workspace action: ${command.label}"
                )

                AppLogger.d(TAG, "Executing workspace tool: $toolName with ${toolParameters.size} params")
                val result = withContext(Dispatchers.IO) { toolHandler.executeTool(tool) }

                if (!result.success) {
                    uiStateDelegate.showErrorMessage(
                        context.getString(
                            R.string.chat_execute_command_failed,
                            result.error ?: "Tool execution failed"
                        )
                    )
                } else {
                    val affectedPaths =
                        when (val data = result.result) {
                            is FileOperationData -> listOf(data.path)
                            else -> listOf(workspacePath)
                        }
                    notifyWorkspacePreviewRefresh(
                        workspacePath = workspacePath,
                        workspaceEnv = resolveWorkspaceEnvForPath(workspacePath),
                        affectedPaths = affectedPaths,
                        source = "workspace_tool:$toolName"
                    )
                }
            } catch (e: Exception) {
                AppLogger.e(TAG, "Failed to execute workspace tool", e)
                uiStateDelegate.showErrorMessage(
                    context.getString(R.string.chat_execute_command_failed, e.message ?: "")
                )
            }
        }
    }

    private fun resolveWorkspaceToolParameterValue(name: String, rawValue: String, workspaceDir: File): String {
        val workspacePath = workspaceDir.absolutePath
        val expanded = rawValue
            .replace("${'$'}WORKSPACE", workspacePath)
            .replace("${'$'}{WORKSPACE}", workspacePath)

        if (!isPathLikeToolParameter(name)) {
            return expanded
        }

        val trimmed = expanded.trim()
        if (trimmed.isEmpty() || trimmed.contains("://")) {
            return expanded
        }

        val file = File(trimmed)
        if (file.isAbsolute) {
            return trimmed
        }

        return File(workspaceDir, trimmed).absolutePath
    }

    private fun isPathLikeToolParameter(name: String): Boolean {
        val lowered = name.lowercase()
        return lowered.contains("path") || lowered.contains("file") || lowered.contains("dir")
    }

    fun onWorkspaceButtonClick() {
        toggleWebView()
    }

    fun onAiComputerButtonClick() {
        toggleAiComputer()
    }

    // AI电脑控制方法
    fun toggleAiComputer() {
        viewModelScope.launch {
            // 如果要显示AI电脑，先关闭工作区
            if (!_showAiComputer.value && _showWebView.value) {
                _showWebView.value = false
                AppLogger.d(TAG, "工作区已关闭（由于打开AI电脑）")
            }
            
            val newShowState = !_showAiComputer.value
            _showAiComputer.value = newShowState
            
            if (newShowState) {
                // 初始化AI电脑管理器
                try {
                    AppLogger.d(TAG, "AI电脑已启动")
                } catch (e: Exception) {
                    AppLogger.e(TAG, "启动AI电脑失败", e)
                    _showAiComputer.value = false
                    uiStateDelegate.showErrorMessage(
                        context.getString(R.string.chat_start_ai_computer_failed, e.message ?: "")
                    )
                }
            } else {
                AppLogger.d(TAG, "AI电脑已关闭")
            }
        }
    }



    /** 初始化语音服务 */
    private fun initializeVoiceService() {
        // 监听当前 TTS 档案的变化
        viewModelScope.launch {
            // Only a real change of the app's profile: adding another profile (an Orbit's own voice) is not one.
            speechServiceProfiles.currentTtsProfileFlow.distinctUntilChanged().collect { profile ->
                try {
                    AppLogger.d(TAG, "TTS档案变化，重新初始化语音服务: profile=${profile.id} type=${profile.serviceType}")

                    val initialized = recreateVoiceService()
                    if (!initialized) {
                        AppLogger.w(TAG, "语音服务初始化失败")
                    } else {
                        AppLogger.i(TAG, "语音服务初始化成功")
                    }
                } catch (e: Exception) {
                    AppLogger.e(TAG, "初始化语音服务时出错", e)
                }
            }
        }
    }

    private suspend fun recreateVoiceService(): Boolean {
        // An Orbit reading in its own voice is not the app's service; let it go on.
        if (voiceServiceIsOwn) {
            VoiceServiceFactory.resetInstance()
            return true
        }
        voiceService?.stop()
        // An Orbit may have started reading in its own voice while the old service stopped.
        if (voiceServiceIsOwn) {
            VoiceServiceFactory.resetInstance()
            return true
        }
        voiceStateCollectionJob?.cancel()
        VoiceServiceFactory.resetInstance()
        val currentVoiceService = VoiceServiceFactory.getInstance(context)
        // Looking up the app profile suspends. Leave a newly started Orbit reading in control.
        if (voiceServiceIsOwn) return true
        voiceService = currentVoiceService
        val initialized = currentVoiceService.initialize()
        // Another reading took over while this one started: leave the controls with it.
        if (voiceService !== currentVoiceService) return initialized
        if (initialized) {
            observeVoiceState(currentVoiceService)
        } else {
            _isPlaying.value = false
            _isSpeechSessionActive.value = false
            _isSpeechPaused.value = false
        }
        return initialized
    }

    /** Whether [voiceService] is an Orbit's own voice rather than the app's read-aloud service. */
    private var voiceServiceIsOwn = false

    /** The chat whose text is being read aloud; only it adds more sentences to the reading. */
    private var speechChatId: String? = null

    /** Bumped on the main thread by each interrupting reading and by stop; older readings then quit. */
    private var speechGeneration = 0L

    /**
     * The service the last reading went to, for stop, pause and resume: they act on what is playing,
     * even after the chat or its voice changed. Only with nothing started yet is one made.
     */
    private suspend fun playingVoiceService(): VoiceService? = voiceService ?: ensureActiveVoiceService()

    private suspend fun ensureActiveVoiceService(
        own: SpeechServiceProfilesPreferences.TtsProfile? = null,
        isCurrent: () -> Boolean = { true },
    ): VoiceService? {
        // An Orbit with its own voice gets a separate service, so the app's never replaces it.
        val latestVoiceService = if (own != null) VoiceServiceFactory.getOwnInstance(context, own)
            else VoiceServiceFactory.getInstance(context)
        if (!isCurrent()) return null
        voiceServiceIsOwn = own != null
        if (voiceService !== latestVoiceService) {
            AppLogger.d(TAG, "检测到TTS服务实例已切换，更新聊天页引用")
            voiceStateCollectionJob?.cancel()
            voiceService = latestVoiceService
            logSpeechState("voiceService.swap", "provider=${latestVoiceService.javaClass.simpleName}")
        }

        val currentVoiceService = voiceService ?: return null
        logSpeechState("voiceService.ensure", "provider=${currentVoiceService.javaClass.simpleName} initialized=${currentVoiceService.isInitialized}")
        if (!currentVoiceService.isInitialized) {
            val initialized = currentVoiceService.initialize()
            logSpeechState("voiceService.initializeResult", "provider=${currentVoiceService.javaClass.simpleName} initialized=$initialized")
            if (!initialized) {
                return null
            }
        }

        // The controls follow only the service of the reading still going on.
        if (voiceService === currentVoiceService && isCurrent() &&
            (voiceStateCollectionJob?.isActive != true || observedVoiceService !== currentVoiceService)) {
            observeVoiceState(currentVoiceService)
        }
        return currentVoiceService
    }

    private fun cancelSpeechControlsHide(reason: String) {
        if (speechControlsHideJob?.isActive == true) {
            speechControlsHideJob?.cancel()
            logSpeechState("cancelHide", "reason=$reason")
        }
        speechControlsHideJob = null
    }

    private fun observeVoiceState(service: VoiceService) {
        voiceStateCollectionJob?.cancel()
        cancelSpeechControlsHide("observeVoiceState.restart provider=${service::class.java.simpleName}")
        observedVoiceService = service
        voiceStateCollectionJob = viewModelScope.launch {
            service.speakingStateFlow.collect { isSpeaking ->
                _isPlaying.value = isSpeaking
                logSpeechState(
                    event = "speakingStateFlow",
                    extra = "provider=${service::class.java.simpleName} emitted=$isSpeaking"
                )
                if (isSpeaking || !_isSpeechSessionActive.value || _isSpeechPaused.value || isAutoReadEnabled.value) {
                    cancelSpeechControlsHide(
                        "stateChanged provider=${service::class.java.simpleName} emitted=$isSpeaking"
                    )
                    return@collect
                }

                cancelSpeechControlsHide("reschedule provider=${service::class.java.simpleName}")
                logSpeechState("scheduleHide", "reason=idle provider=${service::class.java.simpleName} delayMs=3000")
                speechControlsHideJob = viewModelScope.launch {
                    delay(3000)
                    if (!_isPlaying.value && _isSpeechSessionActive.value && !_isSpeechPaused.value && !isAutoReadEnabled.value) {
                        _isSpeechSessionActive.value = false
                        logSpeechState("hideControls", "reason=idleTimeout provider=${service::class.java.simpleName}")
                    } else {
                        logSpeechState("skipHide", "reason=stateChangedDuringDelay provider=${service::class.java.simpleName}")
                    }
                }
            }
        }
    }

    /** 朗读消息内容 */
    fun speakMessage(message: String) {
        speakMessage(message, interrupt = true)
    }

    /** [chatId] is the chat the text comes from (auto-read); null means the open chat. */
    fun speakMessage(message: String, interrupt: Boolean, chatId: String? = null) {
        // Auto-read calls come from the reply's worker thread; who owns the reading is decided on
        // the main thread only, in the order the calls came.
        if (android.os.Looper.myLooper() != android.os.Looper.getMainLooper()) {
            viewModelScope.launch(Dispatchers.Main) { speakMessage(message, interrupt, chatId) }
            return
        }
        val source = chatId ?: currentChatId.value
        // A reading belongs to the chat that started it: another chat's reply, still streaming,
        // does not add its sentences in between (or swap the voice back and forth).
        if (!interrupt && chatId != null && speechChatId != null && chatId != speechChatId) return
        if (interrupt || speechChatId == null) speechChatId = source
        if (interrupt) {
            endSpeechGeneration()
            logSpeechState("cancelPlaybackJob", "reason=newInterruptingSpeak")
        }
        val generation = speechGeneration
        // Earlier sentences may still be waiting for the voice to start; after every wait they check
        // that their reading is still the current one before touching the voice or the controls.
        fun stale() = generation != speechGeneration || source != speechChatId
        viewModelScope.launch(speechGenerationJob) {
            try {
                cancelSpeechControlsHide("newSpeak")
                // Read once: the voice and its reading rules come from the same profile. An Orbit
                // chat speaks in its Orbit's own voice when it has one.
                val own = com.ai.assistance.operit.features.orbit.OrbitVoice.ownTtsProfileForChat(context, source)
                // Another chat started a reading while the voice was looked up: this sentence is not part of it.
                if (stale()) return@launch
                val currentVoiceService = ensureActiveVoiceService(own) { !stale() }
                if (stale()) return@launch
                _isSpeechSessionActive.value = true
                _isSpeechPaused.value = false
                logSpeechState(
                    "speakMessage.start",
                    "interrupt=$interrupt provider=${currentVoiceService?.javaClass?.simpleName} rawLen=${message.length} preview=\"${speechPreview(message)}\""
                )
                if (currentVoiceService == null) {
                    _isSpeechSessionActive.value = false
                    logSpeechState("speakMessage.abort", "reason=noVoiceService")
                    uiStateDelegate.showToast(context.getString(R.string.chat_voice_service_init_failed))
                    AppLogger.e(TAG, "语音服务不可用")
                    return@launch
                }

                val cleanerRegexs = (own ?: speechServiceProfiles.getCurrentTtsProfile()).cleanerRegexs
                val cleanedText = TtsCleaner.clean(message, cleanerRegexs)
                val cleanMessage = WaifuMessageProcessor.cleanContentForWaifu(cleanedText)
                AppLogger.d(
                    TAG,
                    "speech[cleaned] rawLen=${message.length} cleanedLen=${cleanedText.length} finalLen=${cleanMessage.length} preview=\"${speechPreview(cleanMessage)}\""
                )

                if (cleanMessage.isBlank()) {
                    AppLogger.d(TAG, "朗读内容为空，跳过请求")
                    _isSpeechSessionActive.value = false
                    logSpeechState("speakMessage.abort", "reason=blankAfterClean")
                    return@launch
                }

                val segments = if (currentVoiceService.supportsLongText) listOf(cleanMessage)
                    else TtsSegmenter.split(cleanMessage)
                AppLogger.d(TAG, "speech[segments] count=${segments.size} lengths=${segments.joinToString(prefix = "[", postfix = "]") { it.length.toString() }}")
                var isFirstSegment = true
                for ((index, segment) in segments.withIndex()) {
                    if (_isSpeechPaused.value) {
                        logSpeechState("waitResume", "segmentIndex=$index")
                        isSpeechPaused.filter { !it }.first()
                        logSpeechState("resumeObserved", "segmentIndex=$index")
                    }
                    if (stale()) return@launch

                    AppLogger.d(
                        TAG,
                        "speech[segmentSpeak] index=$index/${segments.lastIndex} interrupt=${if (isFirstSegment) interrupt else false} len=${segment.length} preview=\"${speechPreview(segment)}\""
                    )
                    val success = currentVoiceService.speak(
                        text = segment,
                        interrupt = if (isFirstSegment) interrupt else false,
                        rate = null,
                        pitch = null
                    )
                    AppLogger.d(TAG, "speech[segmentResult] index=$index success=$success provider=${currentVoiceService.javaClass.simpleName}")

                    if (!success) {
                        logSpeechState("segmentFailed", "index=$index")
                        uiStateDelegate.showToast(context.getString(R.string.chat_speak_failed))
                        break
                    }
                    isFirstSegment = false
                }
            } catch (e: CancellationException) {
                logSpeechState(
                    "speakMessage.cancelled",
                    "paused=${_isSpeechPaused.value} session=${_isSpeechSessionActive.value} message=${e.message}"
                )
            } catch (e: Exception) {
                logSpeechState("speakMessage.exception", "type=${e::class.java.simpleName} message=${e.message}")
                AppLogger.e(TAG, "朗读消息失败", e)
                uiStateDelegate.showToast(context.getString(R.string.chat_speak_message_failed, e.message ?: "Unknown error"))
            }
        }
    }

    /** 停止朗读 */
    /** Ends the current reading: all its sentences stop, even ones still waiting inside a voice service. */
    private fun endSpeechGeneration() {
        speechGeneration++
        speechGenerationJob.cancel()
        speechGenerationJob = kotlinx.coroutines.SupervisorJob(viewModelScope.coroutineContext[Job])
    }

    fun stopSpeaking() {
        endSpeechGeneration()
        viewModelScope.launch {
            try {
                logSpeechState("stopSpeaking.request")
                cancelSpeechControlsHide("stopSpeaking")
                playingVoiceService()?.stop()
                _isSpeechPaused.value = false
                _isSpeechSessionActive.value = false
                logSpeechState("stopSpeaking.done")
            } catch (e: Exception) {
                logSpeechState("stopSpeaking.exception", "type=${e::class.java.simpleName} message=${e.message}")
                AppLogger.e(TAG, "停止朗读失败", e)
            }
        }
    }

    fun pauseSpeaking() {
        viewModelScope.launch {
            try {
                logSpeechState("pauseSpeaking.request")
                cancelSpeechControlsHide("pauseSpeaking")
                // Cancelling speak closes the provider and discards queued audio. Pause must
                // keep the owning job alive so resume can continue the same utterance.
                val success = playingVoiceService()?.pause() == true
                if (success) {
                    _isSpeechPaused.value = true
                    _isSpeechSessionActive.value = true
                    cancelSpeechControlsHide("pauseSpeaking.done")
                    logSpeechState("pauseSpeaking.done", "success=true")
                } else {
                    logSpeechState("pauseSpeaking.done", "success=false")
                }
            } catch (e: Exception) {
                logSpeechState("pauseSpeaking.exception", "type=${e::class.java.simpleName} message=${e.message}")
                AppLogger.e(TAG, "暂停朗读失败", e)
            }
        }
    }

    fun resumeSpeaking() {
        viewModelScope.launch {
            try {
                logSpeechState("resumeSpeaking.request")
                cancelSpeechControlsHide("resumeSpeaking")
                val success = playingVoiceService()?.resume() == true
                if (success) {
                    _isSpeechPaused.value = false
                    _isSpeechSessionActive.value = true
                    logSpeechState("resumeSpeaking.done", "success=true")
                } else {
                    logSpeechState("resumeSpeaking.done", "success=false")
                }
            } catch (e: Exception) {
                logSpeechState("resumeSpeaking.exception", "type=${e::class.java.simpleName} message=${e.message}")
                AppLogger.e(TAG, "继续朗读失败", e)
            }
        }
    }

    fun toggleAutoRead() {
        AppLogger.d(TAG, "speech[toggleAutoRead] before=${isAutoReadEnabled.value}")
        apiConfigDelegate.toggleAutoRead()
        // Stop speaking if auto-read is being turned off.
        // We check the new value directly from the delegate's state flow.
        viewModelScope.launch {
            // A small delay to allow the state flow to update, although it's often fast.
            delay(50)
            AppLogger.d(TAG, "speech[toggleAutoRead] after=${isAutoReadEnabled.value}")
            if (!isAutoReadEnabled.value) {
                stopSpeaking()
            }
        }
    }

    fun disableAutoRead() {
        if (isAutoReadEnabled.value) {
            AppLogger.d(TAG, "speech[disableAutoRead] current=true")
            apiConfigDelegate.toggleAutoRead() // This will set it to false
            stopSpeaking()
        }
    }

    fun enableAutoReadAndSpeak(content: String) {
        AppLogger.d(TAG, "speech[enableAutoReadAndSpeak] autoReadBefore=${isAutoReadEnabled.value} len=${content.length} preview=\"${speechPreview(content)}\"")
        if (!isAutoReadEnabled.value) {
            apiConfigDelegate.toggleAutoRead() // This will set it to true
        }
        speakMessage(content)
    }

    /** 设置回复目标消息 */
    fun setReplyToMessage(message: ChatMessage, chatId: String? = null) {
        // Each pick is its own value: a send clears only the pick it took, not the same message
        // picked again meanwhile.
        // Kept without its stream: a waiting quote holds only the text it quotes.
        val picked = message.copy(contentStream = null)
        setReplyFor(chatId, picked)
        // The quote's text is cleaned up once, off the main thread, before a send needs it.
        viewModelScope.launch(Dispatchers.Default) {
            runCatching { com.ai.assistance.operit.core.chat.AIMessageManager.replyTag(context, picked) }
        }
    }

    /** 清除回复状态 */
    fun clearReplyToMessage() {
        setReplyFor(null, null)
    }

    /** Clears the quote of [chatId]'s input box; nothing when no chat owns the box. */
    fun clearReplyToMessage(chatId: String?) {
        if (chatId != null) setReplyFor(chatId, null)
    }

    fun manuallyUpdateMemory() {
        messageCoordinationDelegate.manuallyUpdateMemory()
    }

    fun enqueueSelectedMessagesForMemoryAutoSave(messages: List<ChatMessage>) {
        messageCoordinationDelegate.enqueueSelectedMessagesForMemoryAutoSave(messages)
    }

    fun manuallySummarizeConversation() {
        messageCoordinationDelegate.manuallySummarizeConversation()
    }

}

/**
 * 判断一条消息是否属于"调用过工具"的轮次，用于撤回前的提示判断。
 *
 * 只认 AI 消息里会被真正执行的工具调用：用户消息中的示例文本（例如"记忆文件夹"附件内联的
 * `<tool …>` 示例）以及代码块中的写法都不算。这里复用执行路径的解析器，避免"正文里出现工具
 * 标签"被当成"执行过工具"。
 *
 * 这是尽力而为的判断：只检查当前对话的行，子代理/协作模式产生的是各自独立的对话行，直接由
 * 工具包或 JS 在别处执行的调用也看不到。漏报只会少一条提示，不会误报。
 */
internal fun messageHasExecutableToolCall(sender: String, content: String): Boolean {
    if (sender != "ai" || content.isEmpty()) {
        return false
    }
    return ExecutableToolProtocolParser.parse(content).isNotEmpty()
}

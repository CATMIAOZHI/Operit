package com.ai.assistance.operit.services.core

import android.content.Context
import com.ai.assistance.operit.R
import com.ai.assistance.operit.util.AppLogger
import com.ai.assistance.operit.api.chat.EnhancedAIService
import com.ai.assistance.operit.core.chat.AIMessageManager
import com.ai.assistance.operit.core.chat.hooks.PromptTurn
import com.ai.assistance.operit.core.chat.hooks.PromptTurnKind
import com.ai.assistance.operit.core.config.FunctionalPrompts
import com.ai.assistance.operit.api.chat.enhance.MultiServiceManager
import com.ai.assistance.operit.api.chat.llmprovider.AIService
import com.ai.assistance.operit.data.model.ModelParameter
import com.ai.assistance.operit.data.model.ModelMultimodalCapabilities
import com.ai.assistance.operit.data.model.CharacterCard
import com.ai.assistance.operit.data.model.ConversationSummaryConfig
import com.ai.assistance.operit.data.model.FunctionType
import com.ai.assistance.operit.data.model.PromptFunctionType
import com.ai.assistance.operit.data.model.ChatMessage
import com.ai.assistance.operit.core.agent.collaboration.CollaborationCoordinator
import com.ai.assistance.operit.data.model.ChatTurnOptions
import com.ai.assistance.operit.data.model.userTurnDisplayMode
import com.ai.assistance.operit.data.model.InputProcessingState
import com.ai.assistance.operit.data.model.CharacterCardChatModelBindingMode
import com.ai.assistance.operit.data.model.CharacterCardMemoryProfileBindingMode
import com.ai.assistance.operit.data.model.ActivePrompt
import com.ai.assistance.operit.data.model.multimodalCapabilitiesForModel
import com.ai.assistance.operit.data.model.unionMultimodalCapabilities
import com.ai.assistance.operit.core.tools.ToolProgressBus
import com.ai.assistance.operit.ui.features.chat.viewmodel.UiStateDelegate
import com.ai.assistance.operit.data.preferences.CharacterCardManager
import com.ai.assistance.operit.data.preferences.CharacterGroupCardManager
import com.ai.assistance.operit.data.preferences.ActivePromptManager
import com.ai.assistance.operit.data.preferences.DisplayPreferencesManager
import com.ai.assistance.operit.data.preferences.preferencesManager
import com.ai.assistance.operit.data.preferences.ModelConfigManager
import com.ai.assistance.operit.data.preferences.FunctionalConfigManager
import com.ai.assistance.operit.data.preferences.FunctionConfigMapping
import com.ai.assistance.operit.services.ChatServiceUiBridge
import com.ai.assistance.operit.util.ChatMarkupRegex
import com.ai.assistance.operit.util.ChatUtils
import com.ai.assistance.operit.util.stream.Stream
import com.ai.assistance.operit.util.LocaleUtils
import com.ai.assistance.operit.data.repository.MemoryAutoSaveCandidateRepository
import com.ai.assistance.operit.api.chat.compaction.ContextCompaction
import com.ai.assistance.operit.api.chat.compaction.IsolatedSummary
import com.ai.assistance.operit.api.chat.compaction.TurnCompactor
import kotlinx.coroutines.sync.withLock
import com.ai.assistance.operit.data.model.ChatMessageTimestampAllocator
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.withTimeoutOrNull
import org.json.JSONArray
import org.json.JSONObject
import kotlin.coroutines.coroutineContext
import java.util.concurrent.ConcurrentHashMap

/**
 * 消息协调委托类
 * 负责消息发送、自动总结、附件清理等核心协调逻辑
 */
class MessageCoordinationDelegate(
    private val context: Context,
    private val coroutineScope: CoroutineScope,
    private val chatHistoryDelegate: ChatHistoryDelegate,
    private val messageProcessingDelegate: MessageProcessingDelegate,
    private val tokenStatsDelegate: TokenStatisticsDelegate,
    private val apiConfigDelegate: ApiConfigDelegate,
    private val attachmentDelegate: AttachmentDelegate,
    private val uiStateDelegate: UiStateDelegate,
    private val getEnhancedAiService: () -> EnhancedAIService?,
    private var uiBridge: ChatServiceUiBridge
) {
    companion object {
        private const val TAG = "MessageCoordinationDelegate"

        // Shared by the main and the floating window's cores: either may write a chat's summary
        // ahead, and whichever sends next at the line swaps it in instead of writing another.
        private val heldSummaries = ConcurrentHashMap<String, HeldSummary>()
        private val summaryHandoffLock = Any()
        /** Per chat: rises whenever its background summaries are taken or dropped, so stale ones are not used. */
        private val summaryGenerations = ConcurrentHashMap<String, java.util.concurrent.atomic.AtomicLong>()
        /**
         * Saving a summary and a whole-chat compaction reading the chat take a chat's lock, shared by
         * both cores: one saved first is in what the compaction reads, one saved after it is turned
         * away by the generation it moved on. Striped, so chats that come and go leave nothing behind.
         */
        private val summarySaveLocks = Array(32) { kotlinx.coroutines.sync.Mutex() }
        private fun summarySaveLock(chatId: String) = summarySaveLocks[Math.floorMod(chatId.hashCode(), summarySaveLocks.size)]
        /**
         * Chats a whole-chat summary (a manual or over-the-limit one, or one before a send) is being
         * written for, in either core: one at a time per chat, and a turn saves none of its own meanwhile.
         */
        private val wholeSummariesRunning = ConcurrentHashMap<String, WholeSummaryRun>()
        // Under the lock a turn claims its own summary with, so the two are ordered.
        private fun beginWholeSummary(chatId: String): WholeSummaryRun? = synchronized(summaryHandoffLock) {
            WholeSummaryRun().takeIf { wholeSummariesRunning.putIfAbsent(chatId, it) == null }
        }
        private fun endWholeSummary(chatId: String, run: WholeSummaryRun) { wholeSummariesRunning.remove(chatId, run) }
    }

    /** One whole-chat summary being written: only the one that began it ends it. */
    private class WholeSummaryRun

    // 总结状态（使用 summarizeHistory 时）
    private val _isSummarizing = MutableStateFlow(false)
    val isSummarizing: StateFlow<Boolean> = _isSummarizing.asStateFlow()

    private val _isUpdatingMemory = MutableStateFlow(false)

    private val _summarizingChatId = MutableStateFlow<String?>(null)
    val summarizingChatId: StateFlow<String?> = _summarizingChatId.asStateFlow()

    // 发送消息触发的异步总结状态（等待发送前总结时）
    private val _isSendTriggeredSummarizing = MutableStateFlow(false)
    val isSendTriggeredSummarizing: StateFlow<Boolean> = _isSendTriggeredSummarizing.asStateFlow()

    private val _sendTriggeredSummarizingChatId = MutableStateFlow<String?>(null)
    val sendTriggeredSummarizingChatId: StateFlow<String?> = _sendTriggeredSummarizingChatId.asStateFlow()

    /**
     * A message the user sent that waits for the chat's history to be summarized first. It is shown
     * in the chat right away, and taken out of the input box so it cannot be sent a second time.
     * [content]: the message as it will be sent, once built (attachments and reply included).
     * [heldAt]: when it was sent, for the time line above it. [sentAfter]: once handed to the turn,
     * the newest history time before it; the real message is the user's first one after that time,
     * and the waiting copy hides when it shows up.
     */
    data class SummaryHeldSend(
        val id: Long,
        val text: String,
        val content: String? = null,
        val heldAt: Long = System.currentTimeMillis(),
        val sentAfter: Long? = null,
    )
    private val heldSendIds = java.util.concurrent.atomic.AtomicLong()
    private val _summaryHeldSends = MutableStateFlow<Map<String, SummaryHeldSend>>(emptyMap())
    val summaryHeldSends: StateFlow<Map<String, SummaryHeldSend>> = _summaryHeldSends.asStateFlow()

    // 保存总结任务的 Job 引用，用于取消
    private var summaryJob: Job? = null
    internal var manualCompactRun: InputProcessingState.ManualCompaction? = null
        private set
    private var sendTriggeredSummaryJob: Job? = null
    /**
     * Who holds the summary-before-send slot: the send that took it, then its summary job. Only the
     * holder gives it back, so a stopped summary cannot clear a slot another send took since.
     */
    private var sendSummarySlotOwner: Any? = null
    private val sendSummarySlotLock = Any()
    /**
     * A stop of the summary before send holds its slot until it is done; a second stop of the same
     * summary waits for it instead of taking the slot over, so the slot never changes hands mid-stop.
     */
    private class SummaryStop(val chatId: String?) {
        val done = kotlinx.coroutines.CompletableDeferred<Unit>()
    }

    /** Gives the summary-before-send slot back when [owner] still holds it; whether it did. */
    private fun releaseSendSummarySlot(owner: Any?): Boolean = synchronized(sendSummarySlotLock) {
        if (owner == null || sendSummarySlotOwner !== owner) return@synchronized false
        sendSummarySlotOwner = null
        _sendTriggeredSummarizingChatId.value = null
        _isSendTriggeredSummarizing.value = false
        true
    }

    /**
     * A summary written ahead in the background (OpenCode's background compaction). It covers the
     * first [coveredCount] runtime messages and goes in at [insertAt]; it is only used while those
     * messages are unchanged ([coveredFingerprint]) and the summary settings are the same.
     */
    private class HeldSummary(
        val coveredCount: Int,
        val coveredFingerprint: Long,
        val insertAt: Int,
        val config: ConversationSummaryConfig,
        job: kotlinx.coroutines.Deferred<ChatMessage?>,
        /** Background summaries that failed since the last compaction, this one included once it has. */
        val failures: Int,
    ) {
        /** Once done, swapped for one holding only the result (see [keepOnlyResultWhenDone]). */
        @Volatile var job: kotlinx.coroutines.Deferred<ChatMessage?> = job
            private set

        /**
         * Once the job that writes this summary is done, keeps only its result. That job is lazy, and
         * a lazy job keeps its code, with the whole history it read (and, for one written inside a
         * turn, the turn's compactor and an earlier held summary), for as long as the job is kept.
         * The entry itself stays the same, so a turn that looked at it still finds it.
         */
        fun keepOnlyResultWhenDone() {
            val writing = job
            writing.invokeOnCompletion { cause ->
                stopped = cause is CancellationException
                val result = if (cause != null) null else runCatching {
                    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class) writing.getCompleted()
                }.getOrNull()
                job = kotlinx.coroutines.CompletableDeferred(result)
            }
        }

        /** Stopped rather than failed (its core went away, or it was dropped): not a failure to count. */
        @Volatile var stopped = false
            private set

        /**
         * Ended without a summary, other than by being stopped. Read from one state of the job: the
         * writing job is cancelled before its completion handler records [stopped].
         */
        val failedNotStopped: Boolean
            get() = job.let { current ->
                current.isCompleted && !current.isCancelled && !stopped && runCatching {
                    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class) current.getCompleted()
                }.getOrNull() == null
            }

        val failed: Boolean
            get() = job.let { current ->
                current.isCompleted && (current.isCancelled || runCatching {
                    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class) current.getCompleted()
                }.getOrNull() == null)
            }

        /** Failed background summaries in a row: none once this one is written, one more when it failed. */
        val failuresSoFar: Int
            get() = when {
                job.isCompleted && !failed -> 0
                failedNotStopped -> failures + 1
                else -> failures
            }
    }
    /** Summaries a running turn writes of the chat before it (see [turnCompactor]); held until the line or the turn's end. */
    private val turnSummaries = ConcurrentHashMap<String, kotlinx.coroutines.Deferred<ChatMessage?>>()
    /** Stands for "no held summary" where one is remembered by identity. */
    private val NONE_HELD = Any()
    /** Per chat: checking for a turn's summary and starting one happen as one step across turns. */
    private val turnSummaryLocks = ConcurrentHashMap<String, kotlinx.coroutines.sync.Mutex>()
    /** Per chat: a summary a stopped turn waits to run while another chat is summarized. */
    private val queuedSummaries = ConcurrentHashMap<String, Job>()
    private val precomputeMutex = kotlinx.coroutines.sync.Mutex()
    private fun summaryGenerationOf(chatId: String): Long = summaryGenerations[chatId]?.get() ?: 0L
    private fun bumpSummaryGeneration(chatId: String): Long =
        summaryGenerations.getOrPut(chatId) { java.util.concurrent.atomic.AtomicLong() }.incrementAndGet()

    // A core serves foreground chats and Orbit task chats concurrently.
    private data class LastSendRoute(
        val promptFunctionType: PromptFunctionType = PromptFunctionType.CHAT,
        val modelConfigId: String? = null,
        val modelIndex: Int? = null,
        val memorySpaceId: String? = null,
        /** The model is the chat's quick-switch choice, looked up again when the turn continues. */
        val modelFromChatChoice: Boolean = false,
    )
    private val lastSendRoutes = ConcurrentHashMap<String, LastSendRoute>()

    private var nonFatalErrorCollectorJob: Job? = null
    private val characterCardManager = CharacterCardManager.getInstance(context)
    private val characterGroupCardManager = CharacterGroupCardManager.getInstance(context)
    private val activePromptManager = ActivePromptManager.getInstance(context)
    private val displayPreferencesManager = DisplayPreferencesManager.getInstance(context)
    private val modelConfigManager = ModelConfigManager(context)
    private val functionalConfigManager = FunctionalConfigManager(context)
    private val plannerServiceManager = MultiServiceManager(context)
    private data class PendingAutoContinuationRequest(
        val chatId: String,
        val promptFunctionType: PromptFunctionType,
        val chatModelConfigIdOverride: String?,
        val chatModelIndexOverride: Int?,
        val memorySpaceIdOverride: String?,
        val roleCardIdOverride: String?,
        val isGroupOrchestrationTurn: Boolean,
        val groupParticipantNamesText: String?,
        var waitJob: Job? = null
    )

    private val pendingAutoContinuationByChatId =
        ConcurrentHashMap<String, PendingAutoContinuationRequest>()
    private val pendingModelPreparationByChatId = ConcurrentHashMap<String, Job>()
    private val pendingGroupComposers = ConcurrentHashMap.newKeySet<String>()

    /** A send to [chatId] is still choosing and loading its model; another send is refused until then. */
    fun isPreparingModel(chatId: String): Boolean = pendingModelPreparationByChatId.containsKey(chatId)

    /**
     * A summary of [chatId] still waits behind another chat's, or its reply waits to go on after one.
     * A new turn would cancel both, so the chat is not free for one yet.
     */
    fun hasQueuedSummaryWork(chatId: String): Boolean =
        queuedSummaries.containsKey(chatId) || pendingAutoContinuationByChatId.containsKey(chatId)

    init {
        ensureNonFatalErrorCollectorStarted()
    }

    private fun ensureNonFatalErrorCollectorStarted() {
        if (nonFatalErrorCollectorJob?.isActive == true) return
        nonFatalErrorCollectorJob = coroutineScope.launch {
            messageProcessingDelegate.nonFatalErrorEvent.collect { errorMessage ->
                uiStateDelegate.showToast(errorMessage)
            }
        }
    }



    private fun fallbackConversationTitle(userText: String, attachments: List<com.ai.assistance.operit.data.model.AttachmentInfo>): String {
        return attachments.firstOrNull()?.fileName?.trim()?.takeIf { it.isNotBlank() }
            ?: context.getString(R.string.new_conversation)
    }

    private fun launchConversationTitleGeneration(
        chatId: String,
        userText: String,
        attachments: List<com.ai.assistance.operit.data.model.AttachmentInfo>,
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
                val currentTitle = chatHistoryDelegate.chatHistories.value.firstOrNull { it.id == chatId }?.title
                if (generatedTitle.isNotBlank() && currentTitle == fallbackTitle) {
                    chatHistoryDelegate.updateChatTitle(chatId, generatedTitle)
                }
            } catch (e: Exception) {
                AppLogger.e(TAG, "生成群组对话标题失败", e)
            }
        }
    }

    private suspend fun recalculateStableWindowSize(
        service: EnhancedAIService,
        chatId: String?,
        roleCardId: String?,
        promptFunctionType: PromptFunctionType = PromptFunctionType.CHAT,
        groupOrchestrationMode: Boolean = false,
        groupParticipantNamesText: String? = null,
        chatModelConfigIdOverride: String? = null,
        chatModelIndexOverride: Int? = null,
        memorySpaceIdOverride: String? = null
    ): Int {
        val currentChat = chatHistoryDelegate.chatHistories.value.firstOrNull { it.id == chatId }
        val currentRoleName =
            roleCardId?.let {
                runCatching { characterCardManager.getCharacterCardFlow(it).first().name }
                    .getOrNull()
            }
        return AIMessageManager.calculateStableContextWindow(
            enhancedAiService = service,
            chatId = chatId,
            chatHistory = chatId?.let { chatHistoryDelegate.getRuntimeChatHistory(it) }.orEmpty(),
            workspacePath = currentChat?.workspace,
            workspaceEnv = currentChat?.workspaceEnv,
            promptFunctionType = promptFunctionType,
            roleCardId = roleCardId,
            currentRoleName = currentRoleName,
            splitHistoryByRole = true,
            groupOrchestrationMode = groupOrchestrationMode,
            groupParticipantNamesText = groupParticipantNamesText,
            chatModelConfigIdOverride = chatModelConfigIdOverride,
            chatModelIndexOverride = chatModelIndexOverride,
            memorySpaceIdOverride = memorySpaceIdOverride,
            publishEstimate = false
        )
    }

    private suspend fun resolveBoundRoleCardId(chatId: String?): String? {
        if (chatId.isNullOrBlank()) {
            return null
        }
        val chatMeta = chatHistoryDelegate.chatHistories.value.firstOrNull { it.id == chatId } ?: return null
        if (!chatMeta.characterGroupId.isNullOrBlank()) {
            return null
        }
        val characterCardName = chatMeta.characterCardName?.takeIf { it.isNotBlank() } ?: return null
        return runCatching { characterCardManager.findCharacterCardByName(characterCardName)?.id }.getOrNull()
    }

    private suspend fun resolveWindowEstimateRoleCardId(
        chatId: String?,
        roleCardId: String?
    ): String? {
        // An Orbit chat always sends under the default card, so its estimate must build the same prompt.
        if (!chatId.isNullOrBlank() &&
            com.ai.assistance.operit.data.preferences.OrbitPreferences.getInstance(context)
                .loadedSettingsBlocking().ownerForChat(chatId) != null
        ) {
            return com.ai.assistance.operit.data.preferences.CharacterCardManager.DEFAULT_CHARACTER_CARD_ID
        }
        return roleCardId
            ?: resolveBoundRoleCardId(chatId)
            ?: runCatching { activePromptManager.resolveActiveCardIdForSend() }.getOrNull()
    }

    private suspend fun resolveRegenerationRoleCardId(
        chatId: String,
        message: ChatMessage,
    ): String {
        val roleName = message.roleName.trim()
        if (roleName.isNotEmpty()) {
            val card = characterCardManager.findCharacterCardByName(roleName)
            if (card != null) {
                return card.id
            }
        }
        return resolveWindowEstimateRoleCardId(chatId, null)
            ?: CharacterCardManager.DEFAULT_CHARACTER_CARD_ID
    }

    private fun isGroupChatSession(chatId: String?): Boolean {
        if (chatId.isNullOrBlank()) return false
        return chatHistoryDelegate.chatHistories.value
            .firstOrNull { it.id == chatId }
            ?.characterGroupId
            ?.isNotBlank() == true
    }

    private fun resolveWindowEstimateService(chatId: String?): EnhancedAIService? {
        return if (chatId.isNullOrBlank()) {
            getEnhancedAiService()
        } else {
            EnhancedAIService.getChatInstance(context, chatId)
        }
    }

    suspend fun refreshStableContextWindow(
        chatId: String? = null,
        roleCardId: String? = null,
        promptFunctionType: PromptFunctionType? = null,
        groupOrchestrationMode: Boolean = false,
        groupParticipantNamesText: String? = null,
        chatModelConfigIdOverride: String? = null,
        chatModelIndexOverride: Int? = null,
        memorySpaceIdOverride: String? = null
    ): Int? {
        val targetChatId = chatId ?: chatHistoryDelegate.currentChatId.value ?: return null
        val service = resolveWindowEstimateService(targetChatId) ?: return null
        val effectiveRoleCardId = resolveWindowEstimateRoleCardId(targetChatId, roleCardId)
        val lastRoute = lastSendRoutes[targetChatId]
        val effectivePromptFunctionType = promptFunctionType ?: lastRoute?.promptFunctionType ?: PromptFunctionType.CHAT
        val lastModel =
            if (chatModelConfigIdOverride == null || chatModelIndexOverride == null) lastRouteModel(targetChatId, lastRoute)
            else null
        val effectiveChatModelConfigIdOverride =
            chatModelConfigIdOverride ?: lastModel?.first
        val effectiveChatModelIndexOverride =
            chatModelIndexOverride ?: lastModel?.second
        val effectiveMemorySpaceIdOverride =
            memorySpaceIdOverride
                ?: lastRoute?.memorySpaceId
                ?: effectiveRoleCardId?.let { resolveRoleCardMemoryProfileOverride(it) }

        val newWindowSize =
            recalculateStableWindowSize(
                service = service,
                chatId = targetChatId,
                roleCardId = effectiveRoleCardId,
                promptFunctionType = effectivePromptFunctionType,
                groupOrchestrationMode = groupOrchestrationMode,
                groupParticipantNamesText = groupParticipantNamesText,
                chatModelConfigIdOverride = effectiveChatModelConfigIdOverride,
                chatModelIndexOverride = effectiveChatModelIndexOverride,
                memorySpaceIdOverride = effectiveMemorySpaceIdOverride
            )
        val (inputTokens, outputTokens) = tokenStatsDelegate.getCumulativeTokenCounts(targetChatId)
        chatHistoryDelegate.saveCurrentChat(
            inputTokens = inputTokens,
            outputTokens = outputTokens,
            actualContextWindowSize = newWindowSize.toLong(),
            chatIdOverride = targetChatId
        )
        withContext(Dispatchers.Main) {
            tokenStatsDelegate.setTokenCounts(
                targetChatId,
                inputTokens,
                outputTokens,
                newWindowSize.toLong()
            )
        }
        AppLogger.d(
            TAG,
            "上下文窗口已刷新: chatId=$targetChatId, window=$newWindowSize, " +
                "input=$inputTokens, output=$outputTokens, service=${service.javaClass.simpleName}, " +
                "promptType=$effectivePromptFunctionType"
        )
        return newWindowSize
    }

    private fun composerSubmission(chatId: String?, text: String? = null, takeDraft: Boolean = true): ComposerSubmission {
        val draft = if (chatId == null) messageProcessingDelegate.userMessage.value.text else messageProcessingDelegate.draftForChat(chatId)
        return ComposerSubmission(
            chatId, draft, text, takeDraft, attachmentDelegate.attachmentsFor(chatId), uiBridge.getReplyToMessage(chatId),
        )
    }

    internal fun captureComposerSubmission(expectedChatId: String?): ComposerSubmission? =
        if (chatHistoryDelegate.composerReady(expectedChatId)) composerSubmission(expectedChatId) else null

    private fun takeSubmittedComposer(targetId: String, submitted: ComposerSubmission) {
        if (submitted.draftToClear == null) return
        if (submitted.clearsDraftText) messageProcessingDelegate.clearSubmittedDraft(targetId, submitted.draftToClear)
        attachmentDelegate.removeSubmittedAttachments(submitted.sourceChatId, submitted.attachments)
        if (submitted.stillQuotes(uiBridge.getReplyToMessage(targetId))) {
            uiBridge.clearReplyToMessage(targetId)
        }
        if (chatHistoryDelegate.currentChatId.value == targetId) uiBridge.resetAttachmentPanelState()
    }

    private fun restoreFirstComposer(createdId: String?, submitted: ComposerSubmission, dispatched: Boolean) {
        if (createdId == null || submitted.sourceChatId != null) return
        // Dispatch starts after the text slot has been adopted. A competing selection can precede that.
        if (!dispatched) submitted.draftToClear?.let { messageProcessingDelegate.restoreFirstChatDraft(createdId, it) }
        submitted.restoreFirstChatFilesAndReply(createdId, attachmentDelegate, uiBridge)
    }

    fun trySendComposerMessage(
        expectedChatId: String?,
        promptFunctionType: PromptFunctionType = PromptFunctionType.CHAT,
        messageTextOverride: String? = null,
        admissionAllowed: (() -> Boolean)? = null,
        onComposerResult: ((Boolean) -> Unit)? = null,
        takeComposerDraft: Boolean = messageTextOverride == null,
    ): Boolean {
        val captured = captureComposerSubmission(expectedChatId)
        if (captured == null) {
            onComposerResult?.invoke(false)
            return false
        }
        return trySendCapturedComposerMessage(
            captured.withText(messageTextOverride ?: captured.text, takeComposerDraft), promptFunctionType, admissionAllowed, onComposerResult,
        )
    }

    internal fun trySendCapturedComposerMessage(
        submission: ComposerSubmission,
        promptFunctionType: PromptFunctionType = PromptFunctionType.CHAT,
        admissionAllowed: (() -> Boolean)? = null,
        onComposerResult: ((Boolean) -> Unit)? = null,
        turnOptions: ChatTurnOptions = ChatTurnOptions(),
    ): Boolean = submitWithComposerResult(onComposerResult) { report ->
        val submitted = submission
        val expectedChatId = submitted.sourceChatId
        if (!chatHistoryDelegate.composerReady(expectedChatId) || admissionAllowed?.invoke() == false) return@submitWithComposerResult false
        if (submitted.text.isBlank() && submitted.attachments.isEmpty()) return@submitWithComposerResult false
        fun send(id: String): Boolean {
            val admission = ComposerAdmission.forSelection(chatHistoryDelegate.selectionGeneration) {
                chatHistoryDelegate.composerReady(id) && admissionAllowed?.invoke() != false
            }
            fun finish(accepted: Boolean) {
                try {
                    if (!accepted) restoreFirstComposer(id, submitted, dispatched = true)
                } finally {
                    report(accepted)
                }
            }
            return submitWithComposerResult(::finish) { complete ->
                sendMessageInternal(
                    promptFunctionType, chatIdOverride = id, composer = submitted, onComposerResult = complete,
                    turnOptions = turnOptions,
                    // The developer edits a complete stored row, including its attachment and reply markup.
                    prebuiltUserMessage = if (turnOptions.replacedUserMessage?.orbitDeveloperAdmission != null)
                        ChatMessage(sender = "user", content = submitted.text) else null,
                    enableGroupOrchestration = turnOptions.replacedUserMessage?.orbitDeveloperAdmission == null,
                    admission = admission,
                )
            }
        }
        if (expectedChatId != null) return@submitWithComposerResult send(expectedChatId)
        chatHistoryDelegate.createChatForEmptyComposer(
            onReady = { id -> send(id) },
            onUnavailable = { createdId ->
                try {
                    restoreFirstComposer(createdId, submitted, dispatched = false)
                } finally {
                    report(false)
                }
            },
        )
    }

    /**
     * 发送用户消息
     * 检查是否有当前对话，如果没有则自动创建新对话
     */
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
        fun send(target: String?, submitted: ComposerSubmission? = null, report: ((Boolean) -> Unit)? = null) = sendMessageInternal(
            promptFunctionType,
            roleCardIdOverride = roleCardIdOverride,
            chatIdOverride = target,
            messageTextOverride = messageTextOverride,
            proxySenderNameOverride = proxySenderNameOverride,
            chatModelConfigIdOverride = chatModelConfigIdOverride,
            chatModelIndexOverride = chatModelIndexOverride,
            turnOptions = turnOptions,
            composer = submitted,
            onComposerResult = report,
        )
        if (chatIdOverride.isNullOrBlank() && chatHistoryDelegate.currentChatId.value == null) {
            val submitted = composerSubmission(null, messageTextOverride, messageTextOverride == null && !turnOptions.deliveredByTool)
            chatHistoryDelegate.createChatForEmptyComposer(
                onReady = { id ->
                    submitWithComposerResult({ accepted ->
                        if (!accepted) restoreFirstComposer(id, submitted, dispatched = true)
                    }) { report -> send(id, submitted, report) }
                },
                onUnavailable = { createdId ->
                    restoreFirstComposer(createdId, submitted, dispatched = false)
                    val error = context.getString(R.string.chat_cannot_create_new)
                    uiStateDelegate.showErrorMessage(error)
                    messageProcessingDelegate.finishUnstartedTurn(createdId.orEmpty(), turnOptions, error)
                },
            )
        } else send(chatIdOverride)
    }

    fun trySendUserMessageToExistingChat(
        promptFunctionType: PromptFunctionType,
        chatId: String,
        messageText: String,
        attachments: List<com.ai.assistance.operit.data.model.AttachmentInfo> = emptyList(),
        turnOptions: ChatTurnOptions = ChatTurnOptions(),
        replyToMessage: ChatMessage? = null,
        /** Sent with exactly this content (a message sent again) instead of building it from [messageText]. */
        prebuiltUserMessage: ChatMessage? = null,
        skipSummaryCheck: Boolean = false,
        admissionAllowed: (() -> Boolean)? = null,
        onComposerResult: ((Boolean) -> Unit)? = null,
    ): Boolean {
        fun send(report: ((Boolean) -> Unit)?): Boolean {
            if (chatId.isBlank()) return false
            return sendMessageInternal(
                promptFunctionType = promptFunctionType,
                skipSummaryCheck = skipSummaryCheck,
                chatIdOverride = chatId,
                messageTextOverride = messageText,
                attachmentsOverride = attachments,
                prebuiltUserMessage = prebuiltUserMessage,
                // A message that carries its own quote leaves whatever the composer quotes now alone.
                turnOptions = if (replyToMessage != null) turnOptions.copy(useComposerReply = false) else turnOptions,
                replyToMessageOverride = replyToMessage,
                admission = admissionAllowed?.let { allowed ->
                    ComposerAdmission.forSelection(chatHistoryDelegate.selectionGeneration) { chatHistoryDelegate.composerReady(chatId) && allowed() }
                },
                onComposerResult = report,
            )
        }
        return if (onComposerResult == null && admissionAllowed == null) send(null)
        else submitWithComposerResult(onComposerResult, ::send)
    }

    suspend fun regenerateSingleAiMessage(index: Int) {
        val chatId =
            chatHistoryDelegate.currentChatId.value
                ?: throw IllegalStateException(context.getString(R.string.chat_no_active_conversation))
        if (messageProcessingDelegate.isChatLoading(chatId)) {
            throw IllegalStateException(context.getString(R.string.chat_regenerate_busy))
        }

        val currentHistory = chatHistoryDelegate.chatHistory.value
        val targetMessage =
            currentHistory.getOrNull(index)
                ?: throw IndexOutOfBoundsException(context.getString(R.string.chat_invalid_message_index))
        if (targetMessage.sender != "ai") {
            throw IllegalArgumentException(context.getString(R.string.chat_only_ai_message_allowed))
        }
        val runtimeHistory =
            chatHistoryDelegate.getRuntimeChatHistoryUpTo(
                chatId = chatId,
                upToTimestampInclusive = targetMessage.timestamp
            )
        val targetRuntimeIndex = runtimeHistory.indexOfFirst { it.timestamp == targetMessage.timestamp }
        if (targetRuntimeIndex < 0) {
            throw IndexOutOfBoundsException(context.getString(R.string.chat_invalid_message_index))
        }
        val requestHistory = runtimeHistory.take(targetRuntimeIndex)
        val requestMessageContent =
            requestHistory.lastOrNull()
                ?.takeIf { it.sender == "user" }
                ?.content
                .orEmpty()

        val currentChat = chatHistoryDelegate.chatHistories.value.firstOrNull { it.id == chatId }
        val groupParticipantNamesText = buildBoundGroupParticipantNamesText(chatId)
        val groupOrchestrationMode = groupParticipantNamesText != null
        val workspacePath = currentChat?.workspace
        val workspaceEnv = currentChat?.workspaceEnv
        val roleCardId = resolveRegenerationRoleCardId(chatId, targetMessage)
        val currentRoleName =
            runCatching { characterCardManager.getCharacterCardFlow(roleCardId).first().name }
                .getOrDefault(targetMessage.roleName)
                .ifBlank { targetMessage.roleName }

        // An Orbit's chat takes no override: its own model routing (quick switch, then the
        // Orbit's settings) answers, as when sending. Elsewhere the quick switch, then a fixed card.
        val (resolvedChatModelConfigIdOverride, resolvedChatModelIndexOverride) =
            if (isOrbitOwnedChat(chatId)) Pair(null, null)
            else chatModelChoice(chatId, knownOwnChat = true)
                ?: resolveRoleCardChatModelOverrides(roleCardId).takeIf { it.first != null }
                ?: Pair(null, null)
        val resolvedMemorySpaceIdOverride =
            resolveRoleCardMemoryProfileOverride(roleCardId)
        val chatContextSettings =
            resolveChatContextSettingsForRequest(resolvedChatModelConfigIdOverride, chatId,
                resolvedChatModelIndexOverride)

        chatHistoryDelegate.clearTodoSnapshot(chatId)
        var previewStream: Stream<String>? = null
        try {
            messageProcessingDelegate.regenerateAiMessageVariant(
                chatId = chatId,
                targetMessageTimestamp = targetMessage.timestamp,
                requestMessageContent = requestMessageContent,
                requestHistory = requestHistory,
                workspacePath = workspacePath,
                workspaceEnv = workspaceEnv,
                promptFunctionType = lastSendRoutes[chatId]?.promptFunctionType ?: PromptFunctionType.CHAT,
                roleCardId = roleCardId,
                currentRoleName = currentRoleName,
                enableThinking = apiConfigDelegate.enableThinkingMode.value,
                enableMemoryAutoUpdate = apiConfigDelegate.enableMemoryAutoUpdate.value,
                maxTokens =
                    (chatContextSettings.effectiveContextLength * 1024)
                        .toLong()
                        .coerceIn(0L, Int.MAX_VALUE.toLong())
                        .toInt(),
                tokenUsageThreshold = chatContextSettings.summaryTokenThreshold.toDouble(),
                chatModelConfigIdOverride = resolvedChatModelConfigIdOverride,
                chatModelIndexOverride = resolvedChatModelIndexOverride,
                memorySpaceIdOverride = resolvedMemorySpaceIdOverride,
                groupOrchestrationMode = groupOrchestrationMode,
                groupParticipantNamesText = groupParticipantNamesText,
                onVariantPreviewStarted = { previewMessage ->
                    previewStream = checkNotNull(previewMessage.contentStream)
                    chatHistoryDelegate.addMessageToChat(
                        previewMessage.copy(
                            content = "",
                            selectedVariantIndex = targetMessage.variantCount,
                            variantCount = targetMessage.variantCount + 1,
                            isVariantPreview = true,
                        ),
                        chatIdOverride = chatId,
                    )
                },
                onVariantReady = { variantMessage ->
                    chatHistoryDelegate.addMessageVariant(
                        timestamp = targetMessage.timestamp,
                        message = variantMessage,
                        previewStream = checkNotNull(previewStream),
                        chatIdOverride = chatId,
                    )
                    runCatching {
                        refreshStableContextWindow(
                            chatId = chatId,
                            roleCardId = roleCardId,
                            groupOrchestrationMode = groupOrchestrationMode,
                            groupParticipantNamesText = groupParticipantNamesText,
                            chatModelConfigIdOverride = resolvedChatModelConfigIdOverride,
                            chatModelIndexOverride = resolvedChatModelIndexOverride,
                            memorySpaceIdOverride = resolvedMemorySpaceIdOverride
                        )
                    }.onFailure {
                        AppLogger.w(TAG, "单条重新生成后刷新上下文窗口失败", it)
                    }
                },
            )
        } catch (e: Exception) {
            previewStream?.let { owned ->
                kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                    runCatching { chatHistoryDelegate.discardVariantPreview(chatId, targetMessage.timestamp, owned) }
                        .onFailure { AppLogger.w(TAG, "单条重新生成失败后恢复聊天显示失败", it) }
                }
            }
            throw e
        }
    }

    /**
     * 内部发送消息的逻辑
     */
    private fun sendMessageInternal(
        promptFunctionType: PromptFunctionType,
        isContinuation: Boolean = false,
        skipSummaryCheck: Boolean = false,
        isAutoContinuation: Boolean = false,
        roleCardIdOverride: String? = null,
        chatIdOverride: String? = null,
        messageTextOverride: String? = null,
        attachmentsOverride: List<com.ai.assistance.operit.data.model.AttachmentInfo>? = null,
        prebuiltUserMessage: ChatMessage? = null,
        proxySenderNameOverride: String? = null,
        chatModelConfigIdOverride: String? = null,
        chatModelIndexOverride: Int? = null,
        memorySpaceIdOverride: String? = null,
        suppressUserMessageInHistory: Boolean = false,
        forceDisableSummary: Boolean = false,
        enableGroupOrchestration: Boolean = true,
        isGroupOrchestrationTurn: Boolean = false,
        groupParticipantNamesText: String? = null,
        turnOptions: ChatTurnOptions = ChatTurnOptions(),
        replyToMessageOverride: ChatMessage? = null,
        composer: ComposerSubmission? = null,
        admission: ComposerAdmission? = null,
        onComposerResult: ((Boolean) -> Unit)? = null,
    ): Boolean {
        if (admission?.canPrepare() == false) return false
        val isBackgroundSend =
            !chatIdOverride.isNullOrBlank() && chatIdOverride != chatHistoryDelegate.currentChatId.value
        // A turn that disables the summary keeps its chat intact: a later turn may continue that
        // conversation and rely on the earlier prompt still being there verbatim.
        val summaryDisabled = forceDisableSummary || turnOptions.disableSummary
        // 自动续聊由总结消息中的续接指令驱动，不能消费用户尚未提交的编辑器状态。
        // A tool-delivered turn is not the user's send, so it must not take or clear the composer.
        val shouldReadComposerState =
            !isBackgroundSend && !isAutoContinuation && !turnOptions.deliveredByTool
        val effectiveMessageTextOverride = if (isAutoContinuation) "" else messageTextOverride
        // 获取当前聊天ID和工作区路径
        val chatId = chatIdOverride ?: chatHistoryDelegate.currentChatId.value
        if (chatId == null) {
            uiStateDelegate.showErrorMessage(context.getString(R.string.chat_no_active_conversation))
            return false
        }
        // Only the chat being summarized waits; other chats (an Orbit task, a reply from WeChat) go on.
        // Also while the other window summarizes it.
        if (wholeSummaryRunning(chatId)) return false
        // A new message in a chat whose stopped turn still waits to be summarized replaces that turn:
        // the waiting summary ends first, and this turn compacts by itself.
        if (!isAutoContinuation) {
            queuedSummaries[chatId]?.takeIf { it !== summaryJob }?.cancel()
        }
        // Another chat holds the one summary-before-send there is. This chat skips its own and
        // compacts inside its turn instead; a group chat, which cannot, waits as before.
        val otherChatSendSummarizing =
            _isSendTriggeredSummarizing.value && _sendTriggeredSummarizingChatId.value != chatId
        if (otherChatSendSummarizing && (isGroupOrchestrationTurn || isGroupChatSession(chatId))) return false
        // A new message may again be compacted once if the provider rejects it as too long.
        if (!isContinuation && !isAutoContinuation) {
            com.ai.assistance.operit.api.chat.compaction.ContextOverflowRecovery.reset(chatId)
        }
        if (pendingModelPreparationByChatId.containsKey(chatId)) {
            messageProcessingDelegate.finishUnstartedTurn(chatId, turnOptions,
                context.getString(R.string.chat_regenerate_busy))
            return false
        }
        if (!isAutoContinuation) {
            cancelPendingAutoContinuation(chatId, restoreIdleIfPendingState = false)
        }
        val groupId = if (turnOptions.persistTurn && !turnOptions.isSubTask && enableGroupOrchestration) {
            groupForOrchestration(
                chatId = chatId,
                promptFunctionType = promptFunctionType,
                isContinuation = isContinuation,
                isAutoContinuation = isAutoContinuation,
                skipSummaryCheck = skipSummaryCheck,
                roleCardIdOverride = roleCardIdOverride,
                proxySenderNameOverride = proxySenderNameOverride,
                messageTextOverride = messageTextOverride,
                chatIdOverride = chatIdOverride.takeIf { composer == null }
            )
        } else null
        if (groupId != null) {
            val groupInput = composer ?: composerSubmission(chatId)
            if (messageProcessingDelegate.isChatLoading(chatId) || !pendingGroupComposers.add(chatId)) return false
            var handedOff = false
            coroutineScope.launch {
                val handled = runCatching {
                    orchestrateGroupConversation(
                        chatId = chatId,
                        groupId = groupId,
                        promptFunctionType = promptFunctionType,
                        turnOptions = turnOptions,
                        submitted = groupInput,
                        admission = admission,
                        onUserMessageSaved = {
                            handedOff = true
                            onComposerResult?.invoke(true)
                        },
                    )
                }.getOrElse { throwable ->
                    if (throwable is CancellationException) throw throwable
                    AppLogger.e(TAG, "群组编排失败", throwable)
                    false
                }
                if (!handled && !handedOff) {
                    handedOff = sendMessageInternal(
                        promptFunctionType = promptFunctionType,
                        isContinuation = isContinuation,
                        skipSummaryCheck = skipSummaryCheck,
                        isAutoContinuation = isAutoContinuation,
                        roleCardIdOverride = roleCardIdOverride,
                        chatIdOverride = chatId,
                        messageTextOverride = messageTextOverride,
                        proxySenderNameOverride = proxySenderNameOverride,
                        chatModelConfigIdOverride = chatModelConfigIdOverride,
                        chatModelIndexOverride = chatModelIndexOverride,
                        suppressUserMessageInHistory = suppressUserMessageInHistory,
                        forceDisableSummary = summaryDisabled,
                        enableGroupOrchestration = false,
                        turnOptions = turnOptions,
                        composer = groupInput,
                        admission = admission,
                        onComposerResult = onComposerResult,
                    )
                }
            }.invokeOnCompletion {
                pendingGroupComposers.remove(chatId)
                if (!handedOff) onComposerResult?.invoke(false)
            }
            return true
        }
        // 性能日志：从这里算用户这条消息的耗时（含等总结、读配置），随本次发送带过去。
        val perfMark = com.ai.assistance.operit.core.chat.LlmRequestPerf.now()
        fun logUnsent(cause: Throwable?, where: String) =
            com.ai.assistance.operit.core.chat.LlmRequestPerf.logUnsent(perfMark, cause, where)
        val currentChat = chatHistoryDelegate.chatHistories.value.find { it.id == chatId }
        val workspacePath = currentChat?.workspace
        val workspaceEnv = currentChat?.workspaceEnv

        if (!isBackgroundSend) {
            // 更新本地Web服务器的聊天ID
            uiBridge.updateWebServerForCurrentChat(chatId)
        }

        // 获取当前附件列表
        val currentAttachments =
            composer?.attachments ?: attachmentsOverride ?: if (shouldReadComposerState) attachmentDelegate.attachmentsFor(chatId) else emptyList()
        val pendingText = composer?.text ?: effectiveMessageTextOverride ?: messageProcessingDelegate.userMessage.value.text
        val pendingReply = when {
            composer != null -> composer.reply
            replyToMessageOverride != null -> replyToMessageOverride
            shouldReadComposerState && turnOptions.useComposerReply -> uiBridge.getReplyToMessage(chatId)
            else -> null
        }
        val pendingWindowSize = tokenStatsDelegate.currentWindowSizeFlow.value
        val orbitPreferences = com.ai.assistance.operit.data.preferences.OrbitPreferences.getInstance(context)
        val ownerSnapshot = orbitPreferences.loadedSnapshot()
        // Cold preferences and Orbit routes may wait on DataStore or Room. Reserve this chat while
        // preparing, so a later click cannot overtake this send or consume a newer composer draft.
        val edit = turnOptions.replacedUserMessage
        val prepareAsynchronously = edit != null || ownerSnapshot == null || ownerSnapshot.ownerForChat(chatId) != null
        var preparationError: String? = null
        suspend fun prepareAndSend(): Boolean {
            // Subagent owns an independent AgentProfile and must never inherit the active role card.
            // An Orbit chat runs under the default card: its persona comes from the Orbit's Soul.md,
            // so the role card it was made from no longer affects it.
            val isOrbitChat =
                (ownerSnapshot ?: orbitPreferences.current()).ownerForChat(chatId) != null
            if (edit?.orbitDeveloperAdmission != null && !isOrbitChat) return false
            var orbitReasoningLevel: Int? = null
            val roleCardId =
                roleCardIdOverride?.takeIf { it.isNotBlank() }
                    ?: if (turnOptions.isSubTask) {
                        null
                    } else if (isOrbitChat) {
                        com.ai.assistance.operit.data.preferences.CharacterCardManager.DEFAULT_CHARACTER_CARD_ID
                    } else {
                        activePromptManager.resolveActiveCardIdForSend()
                    }
            var modelFromChatChoice = false
            val resolvedOverrides = try {
                if (promptFunctionType == PromptFunctionType.CHAT) {
                    val (resolvedChatModelConfigIdOverride, resolvedChatModelIndexOverride) =
                        when {
                            !chatModelConfigIdOverride.isNullOrBlank() -> {
                                Pair(chatModelConfigIdOverride, chatModelIndexOverride ?: 0)
                            }
                            isOrbitChat -> {
                                val route = withContext(Dispatchers.IO) {
                                    com.ai.assistance.operit.features.orbit.OrbitModels.route(
                                        context, turnOptions.functionType, chatId, turnOptions.orbitModelRole)
                                }
                                // A subagent keeps the reasoning its spawn chose.
                                orbitReasoningLevel = route?.backgroundReasoningLevel
                                    ?.takeUnless { turnOptions.isCollaborationAgent }
                                modelFromChatChoice = route?.fromChatChoice == true
                                Pair(route?.mapping?.configId, route?.mapping?.modelIndex)
                            }
                            isAutoContinuation -> {
                                // The chat's quick switch is looked up again: it may have changed
                                // while the history was being compressed.
                                val lastRoute = lastSendRoutes[chatId]
                                chatModelChoice(chatId, knownOwnChat = true)
                                    ?: lastRoute?.takeUnless { it.modelFromChatChoice }
                                        ?.let { Pair(it.modelConfigId, it.modelIndex) }
                                    ?: roleCardId?.let(::resolveRoleCardChatModelOverrides)?.takeIf { it.first != null }
                                    ?: Pair(null, null)
                            }
                            else -> {
                                // The chat's own quick switch wins; otherwise a role card that
                                // fixes the model; otherwise the configured main model.
                                chatModelChoice(chatId, knownOwnChat = true)?.also { modelFromChatChoice = true }
                                    ?: roleCardId?.let(::resolveRoleCardChatModelOverrides)?.takeIf { it.first != null }
                                    ?: Pair(null, null)
                            }
                        }
                    val resolvedMemorySpaceIdOverride =
                        withContext(Dispatchers.IO) { com.ai.assistance.operit.features.orbit.OrbitMemoryScope.resolve(context, chatId, when {
                            !memorySpaceIdOverride.isNullOrBlank() -> memorySpaceIdOverride
                            isAutoContinuation -> lastSendRoutes[chatId]?.memorySpaceId
                            else -> roleCardId?.let { resolveRoleCardMemoryProfileOverride(it) }
                        }) }
                    Triple(
                        resolvedChatModelConfigIdOverride,
                        resolvedChatModelIndexOverride,
                        resolvedMemorySpaceIdOverride
                    )
                } else {
                    Triple(null, null, null)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                AppLogger.e(TAG, "解析角色卡对话模型绑定失败", e)
                preparationError = e.message ?: context.getString(R.string.role_card_chat_model_binding_parse_failed)
                uiStateDelegate.showErrorMessage(checkNotNull(preparationError))
                return false
            }
            val resolvedChatModelConfigIdOverride = resolvedOverrides.first
            val resolvedChatModelIndexOverride = resolvedOverrides.second
            val resolvedMemorySpaceIdOverride = resolvedOverrides.third
            val chatContextSettings =
                withContext(Dispatchers.IO) {
                    resolveChatContextSettingsForRequest(resolvedChatModelConfigIdOverride, chatId,
                        resolvedChatModelIndexOverride)
                }

            if (!isAutoContinuation && !turnOptions.isSubTask) {
                lastSendRoutes[chatId] = LastSendRoute(promptFunctionType,
                    resolvedChatModelConfigIdOverride, resolvedChatModelIndexOverride, resolvedMemorySpaceIdOverride,
                    modelFromChatChoice)
            }

            // 当前请求使用的Token使用率阈值，默认使用配置值
            val tokenUsageThresholdForSend = chatContextSettings.summaryTokenThreshold.toDouble()
            val maxTokensForSend =
                (chatContextSettings.effectiveContextLength * 1024)
                    .toLong()
                    .coerceIn(0L, Int.MAX_VALUE.toLong())
                    .toInt()

            val proxySenderName = proxySenderNameOverride?.takeIf { it.isNotBlank() }

            // 如果是proxy sender，视为关闭记忆自动更新
            val shouldEnableMemoryAutoUpdate = if (proxySenderName.isNullOrBlank()) {
                apiConfigDelegate.enableMemoryAutoUpdate.value
            } else {
                false
            }

            fun sendPreparedMessage(
                afterSummary: Boolean = false,
                composerTaken: Boolean = false,
                prebuiltOverride: ChatMessage? = null,
                userMessageTimestamp: Long? = null,
                /** The model [prebuiltOverride] was built for, so it is not sent to another one. */
                prebuiltFor: MessageProcessingDelegate.UserTurnContent? = null,
            ): Boolean {
                // 调用messageProcessingDelegate发送消息，并传递附件信息和工作区路径
                if (admission?.admit() == false) return false
                val accepted = messageProcessingDelegate.sendUserMessage(
                    attachments = currentAttachments,
                    chatId = chatId,
                    messageTextOverride = if (composer != null || afterSummary || prepareAsynchronously) pendingText else effectiveMessageTextOverride,
                    prebuiltUserMessage = prebuiltOverride ?: prebuiltUserMessage,
                    proxySenderNameOverride = proxySenderName,
                    workspacePath = workspacePath,
                    workspaceEnv = workspaceEnv,
                    promptFunctionType = promptFunctionType,
                    roleCardId = roleCardId,
                    enableThinking = apiConfigDelegate.enableThinkingMode.value,
                    enableMemoryAutoUpdate = shouldEnableMemoryAutoUpdate,
                    maxTokens = maxTokensForSend,
                    tokenUsageThreshold = tokenUsageThresholdForSend,
                    replyToMessage = pendingReply,
                    isAutoContinuation = isAutoContinuation,
                    // A send held for its summary keeps the summary its chat had when it was sent,
                    // also when the screen moved to another chat meanwhile.
                    enableSummary = !turnOptions.isCollaborationAgent && !summaryDisabled && !isBackgroundSend &&
                        (afterSummary || chatHistoryDelegate.currentChatId.value == chatId) && chatContextSettings.enableSummary,
                    chatModelConfigIdOverride = prebuiltFor?.configId ?: resolvedChatModelConfigIdOverride,
                    chatModelIndexOverride = prebuiltFor?.modelIndex ?: resolvedChatModelIndexOverride,
                    memorySpaceIdOverride = resolvedMemorySpaceIdOverride,
                    suppressUserMessageInHistory = suppressUserMessageInHistory,
                    isGroupOrchestrationTurn = isGroupOrchestrationTurn,
                    groupParticipantNamesText = groupParticipantNamesText,
                    turnOptions = (orbitReasoningLevel?.let { turnOptions.copy(chatReasoningLevel = it) } ?: turnOptions)
                        .copy(perfStartMs = perfMark, userMessageTimestamp = userMessageTimestamp ?: turnOptions.userMessageTimestamp)
                )

                // The input box was already emptied when the summary began; what is in it now is new.
                if (composerTaken) return accepted
                if (composer != null) {
                    if (accepted && edit == null) takeSubmittedComposer(chatId, composer)
                    return accepted
                }
                if (accepted && prepareAsynchronously && shouldReadComposerState && effectiveMessageTextOverride == null) {
                    messageProcessingDelegate.clearSubmittedDraft(chatId, pendingText)
                }
                // The quote this send took leaves its chat's composer, like the draft, also when the
                // user has moved to another chat meanwhile; one picked since then stays.
                if (accepted && shouldReadComposerState && !isContinuation && turnOptions.useComposerReply &&
                    replyToMessageOverride == null && pendingReply != null &&
                    uiBridge.getReplyToMessage(chatId) === pendingReply) {
                    uiBridge.clearReplyToMessage(chatId)
                }
                // 只有在非续写（即用户主动发送）时才清空附件和UI状态
                if (accepted && shouldReadComposerState && !isContinuation) {
                    if (attachmentsOverride == null) {
                        attachmentDelegate.removeSubmittedAttachments(chatId, currentAttachments)
                        if (chatHistoryDelegate.currentChatId.value == chatId) uiBridge.resetAttachmentPanelState()
                    }
                    if (afterSummary && !prepareAsynchronously && effectiveMessageTextOverride == null) {
                        messageProcessingDelegate.clearSubmittedDraft(chatId, pendingText)
                    }
                }
                return accepted
            }

            if (messageProcessingDelegate.isChatLoading(chatId)) return false
            if (pendingText.isBlank() && currentAttachments.isEmpty() && !isAutoContinuation && !isGroupOrchestrationTurn) return false

            // 如果不是续写，检查是否需要总结
            if (edit == null && !turnOptions.isCollaborationAgent && !summaryDisabled && turnOptions.persistTurn && !isBackgroundSend &&
                chatHistoryDelegate.currentChatId.value == chatId && !isContinuation && !skipSummaryCheck &&
                !otherChatSendSummarizing) {
                // The conversation's text is read only when it is needed: to count messages for the
                // summary check, or to write a summary. Most sends need neither, and a long chat's
                // text is the costliest thing to read.
                var loadedMessages: List<ChatMessage>? = null
                suspend fun currentMessages(): List<ChatMessage> =
                    loadedMessages ?: chatHistoryDelegate.getRuntimeChatHistory(chatId).also { loadedMessages = it }
                val currentTokens = pendingWindowSize

                val isShouldGenerateSummary = AIMessageManager.shouldGenerateSummary(
                    messages = if (chatContextSettings.enableSummary && chatContextSettings.enableSummaryByMessageCount)
                        currentMessages() else emptyList(),
                    currentTokens = currentTokens.coerceAtMost(Int.MAX_VALUE.toLong()).toInt(),
                    maxTokens = maxTokensForSend,
                    tokenUsageThreshold = tokenUsageThresholdForSend,
                    enableSummary = chatContextSettings.enableSummary,
                    enableSummaryByMessageCount = chatContextSettings.enableSummaryByMessageCount,
                    summaryMessageCountThreshold = chatContextSettings.summaryMessageCountThreshold
                )
                val ceiling = (maxTokensForSend.toDouble() * tokenUsageThresholdForSend)
                    .coerceIn(0.0, Int.MAX_VALUE.toDouble()).toInt()
                // A summary written in the background is held until the line (OpenCode): swapping it
                // in earlier would throw away the provider's prompt cache.
                val wantsSendSummary = isShouldGenerateSummary && chatHistoryDelegate.currentChatId.value == chatId
                // The one summary-before-send slot is taken here in one step: another chat may have
                // taken it while this send was being prepared.
                val sendSlotOwner = Any()
                val ownsSlot = wantsSendSummary &&
                    synchronized(sendSummarySlotLock) {
                        _isSendTriggeredSummarizing.compareAndSet(false, true).also { taken ->
                            if (taken) {
                                sendSummarySlotOwner = sendSlotOwner
                                _sendTriggeredSummarizingChatId.value = chatId
                            }
                        }
                    }
                // One whole-chat summary of a chat at a time, also across cores: the other window
                // began one just now, so this send waits as it would above.
                val wholeRun = if (ownsSlot) {
                    beginWholeSummary(chatId) ?: run {
                        releaseSendSummarySlot(sendSlotOwner)
                        return false
                    }
                } else null
                val ownsSendSummary = wholeRun != null
                if (wantsSendSummary && !ownsSendSummary) {
                    // This chat's turn compacts by itself; a group chat cannot and waits.
                    if (isGroupOrchestrationTurn || isGroupChatSession(chatId)) return false
                }
                if (wholeRun != null) {
                    // Until the summary job takes the slot over, leaving this block gives it back.
                    var slotHandedOver = false
                    try {
                    // Read again where no summary is being saved, not the count check's earlier read:
                    // one saved before is in it.
                    val snapshotMessages = summarySaveLock(chatId).withLock {
                        chatHistoryDelegate.getRuntimeChatHistory(chatId)
                    }
                    // A summary already written in the background is swapped in when it still fits.
                    val heldSummary = if (isGroupOrchestrationTurn || isGroupChatSession(chatId)) {
                        discardHeldSummary(chatId)
                        null
                    } else {
                        takeHeldSummary(
                            chatId, snapshotMessages, readSummaryConfig(chatId), ceiling,
                            ContextCompaction.estimateTokens(pendingText),
                        )
                    }
                    // The newest conversation stays word for word after the summary.
                    val insertPosition = heldSummary?.insertAt
                        ?: ContextCompaction.summaryPosition(snapshotMessages, ContextCompaction.keepTokens(ceiling))
                    val beforeTimestamp = snapshotMessages.getOrNull(insertPosition - 1)?.timestamp
                    val afterTimestamp = snapshotMessages.getOrNull(insertPosition)?.timestamp

                    // The summary takes a while. Take the message out of the input box now and show it
                    // as sent, so the user does not send it again; it goes out once the summary is in.
                    val takesComposer = shouldReadComposerState && effectiveMessageTextOverride == null && !isContinuation
                    // A message the user sent from the input box or the queue goes back to the input box
                    // if it cannot be sent; one sent by a tool or in the background has no box to go to.
                    val restoresToComposer = shouldReadComposerState && !isContinuation
                    val heldReply = pendingReply?.takeIf { restoresToComposer }
                    val heldAttachments = currentAttachments.takeIf { restoresToComposer }.orEmpty()
                    // Saved before the input box is emptied, so closing the app mid-summary cannot lose it.
                    val heldKey = java.util.UUID.randomUUID().toString().takeIf { restoresToComposer }
                    if (admission?.admit() == false) return false
                    if (heldKey != null) {
                        HeldSendStore.save(context, heldKey,
                            HeldSendStore.Saved(chatId, pendingText, heldAttachments, heldReply))
                    }
                    if (takesComposer && composer != null) {
                        takeSubmittedComposer(chatId, composer)
                    } else if (takesComposer) {
                        messageProcessingDelegate.clearSubmittedDraft(chatId, pendingText)
                        if (attachmentsOverride == null) {
                            // One by one: an attachment still being imported must stay in the box.
                            attachmentDelegate.removeSubmittedAttachments(chatId, heldAttachments)
                            if (chatHistoryDelegate.currentChatId.value == chatId) uiBridge.resetAttachmentPanelState()
                        }
                        if (heldReply != null && turnOptions.useComposerReply && uiBridge.getReplyToMessage(chatId) === heldReply) {
                            uiBridge.clearReplyToMessage(chatId)
                        }
                    }
                    val showsHeld = !turnOptions.hideUserMessage && !turnOptions.deliveredByTool && !turnOptions.isSubTask
                    val newestBefore = snapshotMessages.maxOfOrNull { it.timestamp } ?: 0L
                    // The sent message keeps this time, so the waiting copy and it look the same. It is
                    // after every message so far and after the summary, which goes in among them.
                    val held = SummaryHeldSend(
                        heldSendIds.incrementAndGet(),
                        pendingText.trim(),
                        heldAt = ChatMessageTimestampAllocator.next(maxOf(System.currentTimeMillis(), newestBefore + 2)),
                    ).takeIf { showsHeld }
                    if (held != null) _summaryHeldSends.update { it + (chatId to held) }
                    // Built now with its attachments and reply, so the waiting message shows what the
                    // sent one will, and is sent with exactly that.
                    val heldBuild =
                        if (held != null && prebuiltUserMessage == null && !isGroupOrchestrationTurn) {
                            coroutineScope.async(Dispatchers.IO) {
                                try {
                                    messageProcessingDelegate.buildUserTurnContent(
                                        chatId = chatId, messageText = pendingText, attachments = currentAttachments,
                                        workspacePath = workspacePath, workspaceEnv = workspaceEnv,
                                        replyToMessage = pendingReply, proxySenderName = proxySenderName,
                                        roleCardId = roleCardId,
                                        chatModelConfigIdOverride = resolvedChatModelConfigIdOverride,
                                        chatModelIndexOverride = resolvedChatModelIndexOverride,
                                        turnOptions = turnOptions,
                                    ).also { built ->
                                        _summaryHeldSends.update { sends ->
                                            sends[chatId]?.takeIf { it.id == held.id }
                                                ?.let { sends + (chatId to it.copy(content = built.content)) } ?: sends
                                        }
                                    }
                                } catch (e: CancellationException) {
                                    throw e
                                } catch (e: Exception) {
                                    AppLogger.w(TAG, "Could not build the waiting message ahead: ${e.message}")
                                    null
                                }
                            }
                        } else null

                    // 总结完成并保存后才发送；协程等待不会阻塞 UI 线程。
                    var sentAfterSummary = false
                    slotHandedOver = true
                    launchSummaryBeforeSend(
                        snapshotMessages = snapshotMessages,
                        beforeTimestamp = beforeTimestamp,
                        afterTimestamp = afterTimestamp,
                        originalChatId = chatId,
                        slotOwner = sendSlotOwner,
                        wholeRun = wholeRun,
                        heldSummary = heldSummary?.job,
                        // Already written: saving it takes a moment, nothing to show as compressing.
                        quiet = heldSummary != null && heldSummary.job.isCompleted && !heldSummary.failed,
                        roleCardId = roleCardId,
                        chatModelConfigIdOverride = resolvedChatModelConfigIdOverride,
                        chatModelIndexOverride = resolvedChatModelIndexOverride,
                        memorySpaceIdOverride = resolvedMemorySpaceIdOverride,
                        // Waits for the one build already under way, still as part of the summary (cancelable,
                        // other sends held back); building again would run its hooks twice.
                        beforeReady = { heldBuild?.await() },
                        onReady = {
                            @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
                            val built = heldBuild?.getCompleted()
                            if (heldBuild != null && built == null) {
                                // Could not be built: it goes back to the input box (onSettled), not sent half-made.
                                if (restoresToComposer) uiStateDelegate.showErrorMessage(context.getString(R.string.chat_held_send_build_failed))
                            } else {
                                sentAfterSummary = sendPreparedMessage(
                                    afterSummary = true,
                                    composerTaken = takesComposer,
                                    prebuiltOverride = built?.let { ChatMessage(sender = "user", content = it.content) },
                                    userMessageTimestamp = held?.heldAt,
                                    prebuiltFor = built,
                                )
                                if (sentAfterSummary && held != null) releaseHeldSendWhenShown(chatId, held, newestBefore)
                            }
                        },
                        onSettled = { cause ->
                            heldBuild?.cancel()
                            if (!sentAfterSummary) {
                                logUnsent(cause, "等总结后没发出")
                                if (held != null) dropHeldSend(chatId, held)
                                // Not sent: give the whole message back to the input box, never drop it.
                                if (restoresToComposer) {
                                    coroutineScope.launch(Dispatchers.Main.immediate) {
                                        restoreHeldComposer(chatId, pendingText, heldAttachments, heldReply)
                                        heldKey?.let { HeldSendStore.forget(context, it) }
                                    }
                                }
                            } else {
                                heldKey?.let { forgetHeldWhenSaved(chatId, it, held?.heldAt, pendingText, heldAttachments, heldReply) }
                            }
                        },
                    )

                    return true
                    } finally {
                        if (!slotHandedOver) {
                            releaseSendSummarySlot(sendSlotOwner)
                            endWholeSummary(chatId, wholeRun)
                        }
                    }
                }
            }

            // A turn Orbit is sent by the app (a wake-up, a background task, a tapback notice) does
            // not run the summary above; it compacts inside its turn. At the line it starts from the
            // summary already written ahead instead, as a send by the user does, so it does not stop
            // to write one. Only a ready one is used: nothing here waits. A send by the user is never
            // one of these (it is not delivered by a tool), also when the screen changed chat meanwhile.
            if ((isOrbitChat || com.ai.assistance.operit.api.chat.enhance.InPlaceCompaction.contains(chatId)) &&
                turnOptions.deliveredByTool && (summaryDisabled || isBackgroundSend) &&
                edit == null && !isContinuation && !isAutoContinuation && !skipSummaryCheck && turnOptions.persistTurn &&
                !turnOptions.isCollaborationAgent && !turnOptions.isSubTask && !isGroupOrchestrationTurn &&
                chatContextSettings.enableSummary && !isGroupChatSession(chatId)
            ) {
                try {
                    swapInReadySummaryBeforeTurn(
                        chatId,
                        compactionCeiling(chatContextSettings.effectiveContextLength, tokenUsageThresholdForSend),
                        ContextCompaction.estimateTokens(pendingText),
                        stillSending = {
                            admission?.canPrepare() != false && !messageProcessingDelegate.isChatLoading(chatId)
                        },
                    )
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    // The turn still compacts inside itself when it has to.
                    AppLogger.w(TAG, "Summary written ahead not swapped in before the turn: ${e.message}")
                }
            }
            if (edit?.orbitDeveloperAdmission != null) discardHeldSummary(chatId)
            val accepted = sendPreparedMessage()
            if (!accepted || edit == null) return accepted
            // The processing slot was reserved. Only consume this draft once its replacement is durable.
            val saved = withContext(kotlinx.coroutines.NonCancellable) { edit.stored.await() }
            if (saved && composer != null) takeSubmittedComposer(chatId, composer)
            return saved
        }

        // Keep the established synchronous admission path for main-app chats.
        if (!prepareAsynchronously) {
            val accepted = try {
                runBlocking { prepareAndSend() }
            } catch (e: Throwable) {
                logUnsent(e, "发送入口准备出错")
                if (onComposerResult != null || composer != null) return false
                throw e
            }
            if (!accepted) logUnsent(null, "发送入口没受理")
            if (accepted) onComposerResult?.invoke(true)
            return accepted
        }
        if (messageProcessingDelegate.isChatLoading(chatId) ||
            (pendingText.isBlank() && currentAttachments.isEmpty() && !isAutoContinuation && !isGroupOrchestrationTurn)) return false
        var handedOff = false
        val preparation = coroutineScope.launch(Dispatchers.Main.immediate, start = CoroutineStart.LAZY) {
            try {
                handedOff = prepareAndSend()
                if (!handedOff) {
                    messageProcessingDelegate.finishUnstartedTurn(chatId, turnOptions,
                        preparationError ?: context.getString(R.string.role_card_chat_model_binding_parse_failed))
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val error = e.message ?: context.getString(R.string.role_card_chat_model_binding_parse_failed)
                uiStateDelegate.showErrorMessage(error)
                messageProcessingDelegate.finishUnstartedTurn(chatId, turnOptions, error)
            }
        }
        if (pendingModelPreparationByChatId.putIfAbsent(chatId, preparation) != null) {
            preparation.cancel()
            messageProcessingDelegate.finishUnstartedTurn(chatId, turnOptions,
                context.getString(R.string.chat_regenerate_busy))
            return false
        }
        messageProcessingDelegate.setPendingModelPreparation(chatId, preparation, true,
            userWaiting = turnOptions.persistTurn && !turnOptions.hideUserMessage &&
                !turnOptions.deliveredByTool && !turnOptions.isSubTask)
        messageProcessingDelegate.setInputProcessingStateForChat(chatId,
            InputProcessingState.Processing(context.getString(R.string.message_processing)))
        // Completion also runs if the parent scope was cancelled before the lazy body could start.
        preparation.invokeOnCompletion { cause ->
            if (!handedOff) logUnsent(cause, "发送入口准备没完成")
            if (!handedOff && !messageProcessingDelegate.isChatLoading(chatId)) {
                messageProcessingDelegate.setInputProcessingStateForChat(chatId, InputProcessingState.Idle)
            }
            pendingModelPreparationByChatId.remove(chatId, preparation)
            messageProcessingDelegate.setPendingModelPreparation(chatId, preparation, false)
            if (cause is CancellationException && !handedOff) {
                messageProcessingDelegate.finishUnstartedTurn(chatId, turnOptions, cancelled = true)
            }
            onComposerResult?.invoke(handedOff)
        }
        preparation.start()
        return true
    }

    private fun groupForOrchestration(
        chatId: String,
        promptFunctionType: PromptFunctionType,
        isContinuation: Boolean,
        isAutoContinuation: Boolean,
        skipSummaryCheck: Boolean,
        roleCardIdOverride: String?,
        proxySenderNameOverride: String?,
        messageTextOverride: String?,
        chatIdOverride: String?
    ): String? {
        if (promptFunctionType != PromptFunctionType.CHAT) return null
        if (isContinuation || isAutoContinuation || skipSummaryCheck) return null
        if (!roleCardIdOverride.isNullOrBlank() || !proxySenderNameOverride.isNullOrBlank()) return null
        if (!messageTextOverride.isNullOrBlank() || !chatIdOverride.isNullOrBlank()) return null
        // An Orbit chat always speaks as its Orbit and compacts before every request, whatever
        // character group the rest of the app has selected.
        if (com.ai.assistance.operit.data.preferences.OrbitPreferences.getInstance(context)
                .loadedSettingsBlocking().ownerForChat(chatId) != null
        ) return null
        val activePrompt = runBlocking { activePromptManager.getActivePrompt() }
        return (activePrompt as? ActivePrompt.CharacterGroup)?.id?.takeIf { it.isNotBlank() }
    }

    private suspend fun orchestrateGroupConversation(
        chatId: String,
        groupId: String,
        promptFunctionType: PromptFunctionType,
        turnOptions: ChatTurnOptions,
        submitted: ComposerSubmission,
        admission: ComposerAdmission?,
        onUserMessageSaved: () -> Unit,
    ): Boolean {
        val group = characterGroupCardManager.getCharacterGroupCard(groupId) ?: return false

        val orderedMembers = group.members
            .sortedBy { it.orderIndex }
            .filter { it.characterCardId.isNotBlank() }
        AppLogger.d(
            TAG,
            "回答规划: plan=${group.id}, members=${group.members.size}, activeMembers=${orderedMembers.size}"
        )
        if (orderedMembers.isEmpty()) {
            return false
        }

        val originalUserText = submitted.text.trim()
        val attachments = submitted.attachments
        val hasAttachments = attachments.isNotEmpty()
        AppLogger.d(
            TAG,
            "群组编排输入: chatId=$chatId, userTextLength=${originalUserText.length}, hasAttachments=$hasAttachments"
        )
        if (originalUserText.isBlank() && !hasAttachments) {
            AppLogger.d(TAG, "群组编排终止: 输入为空且无附件")
            return false
        }
        val currentChat = chatHistoryDelegate.chatHistories.value.firstOrNull { it.id == chatId }
        val workspacePath = currentChat?.workspace
        val workspaceEnv = currentChat?.workspaceEnv
        val replyToMessage = submitted.reply
        val memberCardsById = orderedMembers
            .associate { member ->
                member.characterCardId to
                    runCatching {
                        characterCardManager.getCharacterCard(member.characterCardId)
                    }.getOrNull()
            }
            .filterValues { it != null }
            .mapValues { it.value!! }
        // A quick switch in this chat answers for every member, so its model alone decides.
        val groupMultimodalCapabilities =
            chatModelChoice(chatId)?.let { (configId, modelIndex) ->
                runCatching {
                    modelConfigManager.getModelConfigFlow(checkNotNull(configId)).first()
                        .multimodalCapabilitiesForModel(modelIndex ?: 0)
                }.getOrNull()
            } ?: resolveGroupMultimodalCapabilities(memberCardsById.values)

        val isFirstMessage = !chatHistoryDelegate.hasUserMessage(chatId, turnOptions.replacedUserMessage?.timestamp)
        val titleFallback = if (isFirstMessage) {
            fallbackConversationTitle(originalUserText, attachments)
        } else {
            null
        }

        val finalUserMessageContent =
            messageProcessingDelegate.buildUserMessageContentForGroupOrchestration(
                messageText = originalUserText,
                attachments = attachments,
                workspacePath = workspacePath,
                workspaceEnv = workspaceEnv,
                replyToMessage = replyToMessage,
                multimodalCapabilities = groupMultimodalCapabilities,
                chatId = chatId
            )
        val userMessage = ChatMessage(
            sender = "user",
            content = finalUserMessageContent,
            roleName = context.getString(R.string.message_role_user),
            displayMode = turnOptions.userTurnDisplayMode(hidden = turnOptions.hideUserMessage)
        )
        val edit = turnOptions.replacedUserMessage
        val stored = if (edit == null) chatHistoryDelegate.addMessageIfAllowed(userMessage, chatId, admission = admission)
            else chatHistoryDelegate.replaceEditedUserMessage(chatId, edit, userMessage, admission)
        if (!stored) return edit != null // A rejected edit must not retry against a different history row.
        takeSubmittedComposer(chatId, submitted)
        onUserMessageSaved()
        if (currentChat?.characterGroupId != group.id) {
            chatHistoryDelegate.updateChatCharacterBinding(chatId, null, group.id)
        }
        messageProcessingDelegate.setInputProcessingStateForChat(
            chatId,
            InputProcessingState.Processing(context.getString(R.string.role_response_planner_planning))
        )
        titleFallback?.let { fallbackTitle ->
            chatHistoryDelegate.updateChatTitle(chatId, fallbackTitle)
            launchConversationTitleGeneration(
                chatId = chatId,
                userText = originalUserText,
                attachments = attachments,
                fallbackTitle = fallbackTitle
            )
        }

        var userMessageInsertedForCurrentUserTurn = true
        val groupParticipantNamesText = buildGroupParticipantNamesText(
            members = orderedMembers,
            memberCardsById = memberCardsById
        )

        val plannedRounds = planResponseOrder(
            userText = originalUserText,
            members = orderedMembers,
            memberCardsById = memberCardsById
        ) ?: run {
            AppLogger.w(TAG, "回答规划失败，终止本轮群组编排")
            val message = context.getString(R.string.role_response_planner_failed)
            uiStateDelegate.showErrorMessage(message)
            messageProcessingDelegate.setInputProcessingStateForChat(
                chatId,
                InputProcessingState.Error(message)
            )
            return true
        }

        if (plannedRounds.rounds.isEmpty() || plannedRounds.rounds.all { round -> round.all { !it.speak } }) {
            AppLogger.d(TAG, "回答规划本轮全部跳过发言")
            messageProcessingDelegate.setInputProcessingStateForChat(
                chatId,
                InputProcessingState.Completed
            )
            return true
        }

        AppLogger.d(TAG, "回答规划完成: 共 ${plannedRounds.rounds.size} 轮对话")

        // 执行多轮对话
        plannedRounds.rounds.forEachIndexed { roundIndex, roundMembers ->
            AppLogger.d(TAG, "开始执行第 ${roundIndex + 1} 轮，成员数: ${roundMembers.size}")

            roundMembers.forEachIndexed { memberIndex, plannedMember ->
                if (!plannedMember.speak) {
                    AppLogger.d(TAG, "跳过成员: member=${plannedMember.id}")
                    return@forEachIndexed
                }

                val member = orderedMembers.firstOrNull { it.characterCardId == plannedMember.id }
                    ?: return@forEachIndexed
                val memberCard = runCatching { characterCardManager.getCharacterCard(member.characterCardId) }.getOrNull()
                    ?: return@forEachIndexed
                val memberName = memberCard.name

                messageProcessingDelegate.setInputProcessingStateForChat(
                    chatId,
                    InputProcessingState.Processing(
                        context.getString(R.string.role_response_planner_member_replying, memberName)
                    )
                )

                val targetTurnCounter = messageProcessingDelegate.getTurnCompleteCounter(chatId) + 1L

                // 第一轮第一个成员使用原始用户消息，其他使用空消息（不添加"继续"）
                val isFirstMemberOfFirstRound = roundIndex == 0 && memberIndex == 0
                val memberMessage = if (isFirstMemberOfFirstRound) {
                    originalUserText
                } else {
                    ""
                }

                AppLogger.d(
                    TAG,
                    "回答规划成员发送: round=${roundIndex + 1}, member=$memberName, targetTurnCounter=$targetTurnCounter, suppressUserMessage=$userMessageInsertedForCurrentUserTurn"
                )

                sendMessageInternal(
                    promptFunctionType = promptFunctionType,
                    isContinuation = !isFirstMemberOfFirstRound,
                    skipSummaryCheck = true,
                    isAutoContinuation = false,
                    roleCardIdOverride = member.characterCardId,
                    chatIdOverride = chatId,
                    messageTextOverride = memberMessage,
                    attachmentsOverride = if (isFirstMemberOfFirstRound) attachments else emptyList(),
                    prebuiltUserMessage = if (isFirstMemberOfFirstRound) userMessage else null,
                    proxySenderNameOverride = null,
                    chatModelConfigIdOverride = null,
                    chatModelIndexOverride = null,
                    suppressUserMessageInHistory = userMessageInsertedForCurrentUserTurn,
                    forceDisableSummary = true,
                    enableGroupOrchestration = false,
                    isGroupOrchestrationTurn = true,
                    groupParticipantNamesText = groupParticipantNamesText,
                    // The quote is already in the user's row; a member must not take one picked since.
                    turnOptions = turnOptions.copy(useComposerReply = false, replacedUserMessage = null)
                )
                userMessageInsertedForCurrentUserTurn = true

                val completed = awaitTurnComplete(chatId, targetTurnCounter)
                if (!completed) {
                    val currentCounter = messageProcessingDelegate.getTurnCompleteCounter(chatId)
                    AppLogger.w(
                        TAG,
                        "回答规划成员等待超时: member=$memberName, targetTurnCounter=$targetTurnCounter, currentTurnCounter=$currentCounter"
                    )
                    return@forEachIndexed
                }
            }
        }

        AppLogger.d(TAG, "群组编排结束: chatId=$chatId")
        maybeSummarizeAfterGroupRound(chatId, promptFunctionType)
        return true
    }

    private data class PlannedMember(
        val id: String,
        val speak: Boolean
    )

    private data class PlannedRounds(
        val rounds: List<List<PlannedMember>>
    )

    private suspend fun planResponseOrder(
        userText: String,
        members: List<com.ai.assistance.operit.data.model.GroupMemberConfig>,
        memberCardsById: Map<String, CharacterCard>
    ): PlannedRounds? {
        val service = getEnhancedAiService() ?: return null
        val plannerService = runCatching {
            service.getAIServiceForFunction(FunctionType.ROLE_RESPONSE_PLANNER)
        }.getOrNull() ?: return null

        val modelParameters = runCatching {
            plannerServiceManager.getModelParametersForFunction(FunctionType.ROLE_RESPONSE_PLANNER)
        }.getOrElse { emptyList<ModelParameter<*>>() }

        val memberLines = members.mapNotNull { member ->
            val card = memberCardsById[member.characterCardId] ?: return@mapNotNull null
            "- id: ${member.characterCardId}, name: ${card.name}"
        }.joinToString("\n")

        val prompt = FunctionalPrompts.buildGroupRoleResponsePlannerPrompt(
            memberLines = memberLines,
            userText = userText,
            useEnglish = false
        )

        val contentBuilder = StringBuilder()
        runCatching {
            val stream = plannerService.sendMessage(
                context = context,
                chatHistory = listOf(PromptTurn(kind = PromptTurnKind.USER, content = prompt)),
                modelParameters = modelParameters,
                enableThinking = false,
                stream = false,
                preserveThinkInHistory = false,
                statsCategory = com.ai.assistance.operit.data.stats.TokenStatCategory.OTHER
            )
            stream.collect { chunk -> contentBuilder.append(chunk) }
        }.onFailure {
            AppLogger.e(TAG, "回答规划模型调用失败: ${it.message}", it)
            return null
        }

        val rawContent = ChatUtils.removeThinkingContent(contentBuilder.toString()).trim()
        return parsePlannedRounds(
            rawContent = rawContent,
            memberIds = members.map { it.characterCardId }.toSet(),
            memberNameToId = memberCardsById.values.associate { it.name.trim() to it.id }
        )
    }

    private fun parsePlannedRounds(
        rawContent: String,
        memberIds: Set<String>,
        memberNameToId: Map<String, String>
    ): PlannedRounds? {
        if (rawContent.isBlank()) return null
        val trimmed = rawContent.trim()
        val jsonText = when {
            trimmed.startsWith("{") && trimmed.endsWith("}") -> trimmed
            trimmed.contains("{") && trimmed.contains("}") -> {
                val start = trimmed.indexOf("{")
                val end = trimmed.lastIndexOf("}")
                if (start >= 0 && end > start) trimmed.substring(start, end + 1) else trimmed
            }
            else -> trimmed
        }

        fun resolveId(value: String?): String? {
            val trimmedValue = value?.trim().orEmpty()
            if (trimmedValue.isBlank()) return null
            if (memberIds.contains(trimmedValue)) return trimmedValue
            return memberNameToId[trimmedValue]
        }

        fun parseMemberFromJson(item: Any): PlannedMember? {
            return when (item) {
                is String -> {
                    val id = resolveId(item) ?: return null
                    PlannedMember(id, true)
                }
                is JSONObject -> {
                    val id = resolveId(
                        item.optString("id")
                            .ifBlank { item.optString("memberId") }
                            .ifBlank { item.optString("roleId") }
                            .ifBlank { item.optString("name") }
                    ) ?: return null
                    val skip = item.optBoolean("skip", false)
                    val speak = item.optBoolean("speak", !skip)
                    PlannedMember(id, speak)
                }
                else -> null
            }
        }

        return runCatching {
            val obj = JSONObject(jsonText)

            // 尝试解析新格式：{"rounds":[[...],[...]]}
            val roundsArray = obj.optJSONArray("rounds")
            if (roundsArray != null) {
                val rounds = mutableListOf<List<PlannedMember>>()
                for (i in 0 until roundsArray.length()) {
                    val roundArray = roundsArray.optJSONArray(i) ?: continue
                    val roundMembers = mutableListOf<PlannedMember>()
                    val seen = mutableSetOf<String>()

                    for (j in 0 until roundArray.length()) {
                        val member = parseMemberFromJson(roundArray.get(j)) ?: continue
                        if (seen.add(member.id)) {
                            roundMembers.add(member)
                        }
                    }

                    if (roundMembers.isNotEmpty()) {
                        rounds.add(roundMembers)
                    }
                }

                return@runCatching PlannedRounds(rounds)
            }

            // 兼容旧格式：{"order":[...]}
            val orderArray = obj.optJSONArray("order")
                ?: obj.optJSONArray("plan")
                ?: obj.optJSONArray("members")

            if (orderArray != null) {
                val members = mutableListOf<PlannedMember>()
                val seen = mutableSetOf<String>()

                for (i in 0 until orderArray.length()) {
                    val member = parseMemberFromJson(orderArray.get(i)) ?: continue
                    if (seen.add(member.id)) {
                        members.add(member)
                    }
                }

                return@runCatching PlannedRounds(listOf(members))
            }

            null
        }.getOrNull()
    }

    private suspend fun buildGroupParticipantNamesText(
        members: List<com.ai.assistance.operit.data.model.GroupMemberConfig>,
        memberCardsById: Map<String, CharacterCard>
    ): String {
        val useEnglish = LocaleUtils.usesEnglishPrompt(context)
        val userName = displayPreferencesManager.globalUserName.first()?.trim().orEmpty()
        val formattedUserName = if (userName.isNotBlank()) {
            "$userName（用户）"
        } else {
            "用户（用户）"
        }
        val participantNames = members
            .sortedBy { it.orderIndex }
            .mapNotNull { member -> memberCardsById[member.characterCardId]?.name?.trim()?.takeIf { it.isNotBlank() } }
            .distinct() + formattedUserName
        return if (useEnglish) participantNames.joinToString(", ") else participantNames.joinToString("、")
    }

    private suspend fun buildBoundGroupParticipantNamesText(chatId: String): String? {
        val groupId = chatHistoryDelegate.chatHistories.value
            .firstOrNull { it.id == chatId }
            ?.characterGroupId
            ?.takeIf { it.isNotBlank() }
            ?: return null
        val group = characterGroupCardManager.getCharacterGroupCard(groupId) ?: return null
        val memberCardsById = group.members
            .associate { member ->
                member.characterCardId to characterCardManager.getCharacterCard(member.characterCardId)
            }
        return buildGroupParticipantNamesText(
            members = group.members,
            memberCardsById = memberCardsById
        )
    }

    private suspend fun awaitTurnComplete(
        chatId: String,
        targetCounter: Long,
        timeoutMs: Long = 180_000L
    ): Boolean {
        val start = System.currentTimeMillis()
        AppLogger.d(TAG, "等待回合完成: chatId=$chatId, targetCounter=$targetCounter, timeoutMs=$timeoutMs")
        val completed = withTimeoutOrNull(timeoutMs) {
            messageProcessingDelegate.turnCompleteCounterByChatId.first { counters ->
                (counters[chatId] ?: 0L) >= targetCounter
            }
            true
        } ?: false
        val elapsed = System.currentTimeMillis() - start
        AppLogger.d(
            TAG,
            "等待回合完成结果: chatId=$chatId, targetCounter=$targetCounter, completed=$completed, elapsedMs=$elapsed"
        )
        return completed
    }

    private fun isSamePendingAutoContinuation(
        chatId: String,
        request: PendingAutoContinuationRequest
    ): Boolean {
        return pendingAutoContinuationByChatId[chatId] === request
    }

    private fun restoreIdleIfCurrentlySummarizing(chatId: String) {
        val currentState = messageProcessingDelegate.inputProcessingStateByChatId.value[chatId]
        if (currentState is InputProcessingState.Summarizing) {
            messageProcessingDelegate.setInputProcessingStateForChat(chatId, InputProcessingState.Idle)
        }
    }

    private fun removePendingAutoContinuation(chatId: String): PendingAutoContinuationRequest? {
        return pendingAutoContinuationByChatId.remove(chatId)
    }

    private fun cancelPendingAutoContinuation(
        chatId: String,
        restoreIdleIfPendingState: Boolean
    ) {
        val removed = removePendingAutoContinuation(chatId) ?: return
        removed.waitJob?.cancel()
        messageProcessingDelegate.setSuppressIdleCompletedStateForChat(chatId, false)
        if (restoreIdleIfPendingState) {
            restoreIdleIfCurrentlySummarizing(chatId)
        }
        AppLogger.d(TAG, "已取消待派发的自动续聊: chatId=$chatId")
    }

    private fun queuePendingAutoContinuation(
        chatId: String,
        promptFunctionType: PromptFunctionType,
        chatModelConfigIdOverride: String?,
        chatModelIndexOverride: Int?,
        memorySpaceIdOverride: String?,
        roleCardIdOverride: String? = null,
        isGroupOrchestrationTurn: Boolean = false,
        groupParticipantNamesText: String? = null
    ) {
        cancelPendingAutoContinuation(chatId, restoreIdleIfPendingState = false)
        messageProcessingDelegate.setSuppressIdleCompletedStateForChat(chatId, true)
        val request =
            PendingAutoContinuationRequest(
                chatId = chatId,
                promptFunctionType = promptFunctionType,
                chatModelConfigIdOverride = chatModelConfigIdOverride,
                chatModelIndexOverride = chatModelIndexOverride,
                memorySpaceIdOverride = memorySpaceIdOverride,
                roleCardIdOverride = roleCardIdOverride,
                isGroupOrchestrationTurn = isGroupOrchestrationTurn,
                groupParticipantNamesText = groupParticipantNamesText
            )
        pendingAutoContinuationByChatId[chatId] = request
        request.waitJob =
            coroutineScope.launch {
                try {
                    while (isSamePendingAutoContinuation(chatId, request)) {
                        if (!messageProcessingDelegate.isChatLoading(chatId)) {
                            break
                        }
                        val targetCounter = messageProcessingDelegate.getTurnCompleteCounter(chatId) + 1L
                        val completed = awaitTurnComplete(chatId, targetCounter)
                        if (!completed) {
                            AppLogger.w(TAG, "等待上一轮完成超时，取消自动续聊: chatId=$chatId")
                            if (isSamePendingAutoContinuation(chatId, request)) {
                                removePendingAutoContinuation(chatId)
                                messageProcessingDelegate.setSuppressIdleCompletedStateForChat(chatId, false)
                                restoreIdleIfCurrentlySummarizing(chatId)
                            }
                            return@launch
                        }
                    }
                    if (!isSamePendingAutoContinuation(chatId, request)) {
                        return@launch
                    }
                    AppLogger.d(TAG, "上一轮已完成，开始派发自动续聊: chatId=$chatId")
                    sendMessageInternal(
                        promptFunctionType = request.promptFunctionType,
                        isContinuation = true,
                        isAutoContinuation = true,
                        roleCardIdOverride = request.roleCardIdOverride,
                        chatIdOverride = chatId,
                        chatModelConfigIdOverride = request.chatModelConfigIdOverride,
                        chatModelIndexOverride = request.chatModelIndexOverride,
                        memorySpaceIdOverride = request.memorySpaceIdOverride,
                        isGroupOrchestrationTurn = request.isGroupOrchestrationTurn,
                        groupParticipantNamesText = request.groupParticipantNamesText
                    )
                    val started = messageProcessingDelegate.isChatLoading(chatId)
                    if (isSamePendingAutoContinuation(chatId, request)) {
                        removePendingAutoContinuation(chatId)
                        messageProcessingDelegate.setSuppressIdleCompletedStateForChat(chatId, false)
                    }
                    if (!started) {
                        AppLogger.w(TAG, "自动续聊派发后未启动发送，恢复Idle: chatId=$chatId")
                        restoreIdleIfCurrentlySummarizing(chatId)
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    AppLogger.e(TAG, "派发自动续聊时出错: ${e.message}", e)
                    if (isSamePendingAutoContinuation(chatId, request)) {
                        removePendingAutoContinuation(chatId)
                        messageProcessingDelegate.setSuppressIdleCompletedStateForChat(chatId, false)
                        restoreIdleIfCurrentlySummarizing(chatId)
                    }
                }
            }
        AppLogger.d(TAG, "已排队自动续聊，等待当前回合完全结束: chatId=$chatId")
    }

    private suspend fun maybeSummarizeAfterGroupRound(
        chatId: String,
        promptFunctionType: PromptFunctionType
    ) {
        val lastRoute = lastSendRoutes[chatId]
        val lastModel = lastRouteModel(chatId, lastRoute)
        val chatContextSettings =
            resolveChatContextSettingsForRequest(lastModel?.first, chatId, lastModel?.second)
        if (!chatContextSettings.enableSummary) return

        val currentMessages = chatHistoryDelegate.getRuntimeChatHistory(chatId)
        val currentTokens = tokenStatsDelegate.getLastCurrentWindowSize(chatId)
        val maxTokens =
            (chatContextSettings.effectiveContextLength * 1024)
                .toLong()
                .coerceIn(0L, Int.MAX_VALUE.toLong())
                .toInt()
        val shouldSummarize = AIMessageManager.shouldGenerateSummary(
            messages = currentMessages,
            currentTokens = currentTokens.coerceAtMost(Int.MAX_VALUE.toLong()).toInt(),
            maxTokens = maxTokens,
            tokenUsageThreshold = chatContextSettings.summaryTokenThreshold.toDouble(),
            enableSummary = chatContextSettings.enableSummary,
            enableSummaryByMessageCount = chatContextSettings.enableSummaryByMessageCount,
            summaryMessageCountThreshold = chatContextSettings.summaryMessageCountThreshold
        )
        if (shouldSummarize) {
            // 群组编排后的总结，标记为群聊模式
            summarizeHistory(
                autoContinue = false,
                promptFunctionType = promptFunctionType,
                chatIdOverride = chatId,
                // The summary looks the chat's last model up itself, when it needs it.
                isGroupChat = true
            )
        }
    }

    private suspend fun resolveGroupMultimodalCapabilities(
        memberCards: Collection<CharacterCard>,
    ): ModelMultimodalCapabilities {
        functionalConfigManager.initializeIfNeeded()
        modelConfigManager.initializeIfNeeded()
        val defaultMapping =
            functionalConfigManager.getConfigMappingForFunction(FunctionType.CHAT)
        return memberCards
            .map { roleCard ->
                val (configIdOverride, modelIndexOverride) =
                    resolveRoleCardChatModelOverrides(roleCard)
                Pair(
                    configIdOverride ?: defaultMapping.configId,
                    modelIndexOverride ?: defaultMapping.modelIndex,
                )
            }
            .distinct()
            .mapNotNull { (configId, modelIndex) ->
                runCatching {
                    modelConfigManager
                        .getModelConfigFlow(configId)
                        .first()
                        .multimodalCapabilitiesForModel(modelIndex)
                }.onFailure { error ->
                    AppLogger.w(
                        TAG,
                        "读取群聊成员多模态能力失败: configId=$configId, modelIndex=$modelIndex, error=${error.message}",
                    )
                }.getOrNull()
            }
            .unionMultimodalCapabilities()
    }

    private fun resolveRoleCardChatModelOverrides(roleCard: CharacterCard): Pair<String?, Int?> {
        val bindingMode = CharacterCardChatModelBindingMode.normalize(roleCard.chatModelBindingMode)
        return if (
            bindingMode == CharacterCardChatModelBindingMode.FIXED_CONFIG &&
            !roleCard.chatModelConfigId.isNullOrBlank()
        ) {
            Pair(roleCard.chatModelConfigId, roleCard.chatModelIndex.coerceAtLeast(0))
        } else {
            Pair(null, null)
        }
    }

    private fun resolveRoleCardChatModelOverrides(roleCardId: String): Pair<String?, Int?> {
        val roleCard = runBlocking { characterCardManager.getCharacterCardFlow(roleCardId).first() }
        return resolveRoleCardChatModelOverrides(roleCard)
    }

    /**
     * The model this chat switched to with the composer's quick switch, if it still exists. An
     * Orbit's chats leave it to [com.ai.assistance.operit.features.orbit.OrbitModels.route], which
     * knows when a task turn keeps its own model. [knownOwnChat]: the caller already knows the chat
     * is not an Orbit's.
     */
    private suspend fun chatModelChoice(chatId: String, knownOwnChat: Boolean = false): Pair<String?, Int?>? =
        withContext(Dispatchers.IO) {
            if (!knownOwnChat && isOrbitOwnedChat(chatId)) null
            else com.ai.assistance.operit.data.preferences.ChatModelSelections.getInstance(context).mapping(chatId)
        }?.let { Pair(it.configId, it.modelIndex) }

    /**
     * The model [lastRoute] used. A quick-switch pick is looked up again, so one deleted since
     * falls back to the main model like the composer does.
     */
    private suspend fun lastRouteModel(chatId: String, lastRoute: LastSendRoute?): Pair<String?, Int?>? =
        if (lastRoute?.modelFromChatChoice == true) chatModelChoice(chatId, knownOwnChat = true)
        else lastRoute?.let { Pair(it.modelConfigId, it.modelIndex) }

    /** Whether an Orbit owns [chatId], or did before it was deleted. */
    private suspend fun isOrbitOwnedChat(chatId: String): Boolean {
        val orbits = com.ai.assistance.operit.data.preferences.OrbitPreferences.getInstance(context).current()
        return orbits.ownerForChat(chatId) != null || chatId in orbits.chatOwners
    }

    private fun resolveRoleCardMemoryProfileOverride(roleCardId: String): String? {
        val roleCard = runBlocking { characterCardManager.getCharacterCardFlow(roleCardId).first() }
        val bindingMode =
            CharacterCardMemoryProfileBindingMode.normalize(roleCard.memoryProfileBindingMode)
        return if (
            bindingMode == CharacterCardMemoryProfileBindingMode.FIXED_PROFILE &&
            !roleCard.memoryProfileId.isNullOrBlank()
        ) {
            roleCard.memoryProfileId
        } else {
            null
        }
    }

    private suspend fun resolveChatContextSettingsForRequest(
        chatModelConfigIdOverride: String?,
        chatId: String,
        chatModelIndexOverride: Int?,
    ): ChatContextSettings {
        return apiConfigDelegate.resolveChatContextSettings(chatModelConfigIdOverride, chatId,
            chatModelIndexOverride)
    }

    /**
     * 手动更新记忆
     */
    fun manuallyUpdateMemory() {
        // Manual updates wrote only the old memory graph, which is read-only now; new memory is
        // organized automatically after chats.
        uiStateDelegate.showToast(context.getString(R.string.memory_legacy_read_only))
    }

    @Suppress("UNUSED_PARAMETER")
    fun enqueueSelectedMessagesForMemoryAutoSave(selectedMessages: List<ChatMessage>) {
        // The old memory graph is read-only; its extraction queue never runs again.
        uiStateDelegate.showToast(context.getString(R.string.memory_legacy_read_only))
    }

    /** Route a tap from the main composer before a normal send, input hook, or in-turn queue can take the text. */
    internal fun submitComposerDraft(
        chatId: String?, draft: String, orbitDeveloperMode: Boolean,
        busy: (String) -> Boolean, clearCommand: () -> Unit, send: () -> Unit,
    ) {
        if (chatId == null || !com.ai.assistance.operit.ui.features.chat.util.isOrbitCompactCommand(draft, orbitDeveloperMode)) {
            send()
            return
        }
        if (busy(chatId)) {
            uiStateDelegate.showChatNotice(chatId, context.getString(R.string.chat_shortcut_busy))
            return
        }
        manuallySummarizeConversation(chatId, onCommandStarted = clearCommand)
    }

    /** [onBusy]: nothing was started, as a summary is being written here or, of this chat, in the other window. */
    fun manuallySummarizeConversation(
        chatId: String? = chatHistoryDelegate.currentChatId.value,
        onBusy: () -> Unit = {},
        onCommandStarted: (() -> Unit)? = null,
        onSuccess: () -> Unit = {},
    ) {
        fun notifyManual(message: String) {
            if (onCommandStarted != null && chatId != null) uiStateDelegate.showChatNotice(chatId, message)
            else uiStateDelegate.showToast(message)
        }
        if (_isSummarizing.value || chatId != null && wholeSummaryRunning(chatId)) {
            notifyManual(context.getString(R.string.chat_summarizing_please_wait))
            onBusy()
            return
        }
        // Claim the summary slot during the command click, before another tap can start a turn.
        val start = if (onCommandStarted != null) CoroutineStart.UNDISPATCHED else CoroutineStart.DEFAULT
        coroutineScope.launch(start = start) {
            val currentChatId = chatId ?: return@launch
            val before = tokenStatsDelegate.getLastCurrentWindowSize(currentChatId)
            val success =
                summarizeHistory(
                    autoContinue = false,
                    chatIdOverride = currentChatId,
                    isGroupChat = isGroupChatSession(currentChatId),
                    onManualCommandStarted = onCommandStarted,
                )
            if (success) {
                onSuccess()
                val after = tokenStatsDelegate.getLastCurrentWindowSize(currentChatId)
                val message = when {
                    onCommandStarted == null -> context.getString(R.string.chat_conversation_summary_generated)
                    before > 0 && after > 0 -> context.getString(R.string.chat_manual_compact_tokens, before, after)
                    else -> context.getString(R.string.chat_manual_compact_done)
                }
                notifyManual(message)
            } else if (wholeSummaryRunning(currentChatId)) {
                // The other window began one first.
                notifyManual(context.getString(R.string.chat_summarizing_please_wait))
                onBusy()
            }
        }
    }

    /**
     * 处理Token超限的情况，触发一次历史总结并继续。
     */
    fun handleTokenLimitExceeded(
        chatId: String?,
        roleCardId: String?,
        isGroupOrchestrationTurn: Boolean,
        groupParticipantNamesText: String?
    ) {
        AppLogger.d(TAG, "接收到Token超限信号，开始执行总结并继续...")
        // The job takes the one summary slot only once it holds the summary (see summarizeHistory),
        // so another chat's running summary keeps its own job.
        coroutineScope.launch {
            val self = coroutineContext[Job]
            // A stop of this chat or a new message in it cancels the summary while it waits.
            if (chatId != null && self != null) queuedSummaries.put(chatId, self)?.cancel()
            try {
                summarizeHistory(
                    autoContinue = true,
                    chatIdOverride = chatId,
                    roleCardIdOverride = roleCardId,
                    isGroupChat = isGroupChatSession(chatId),
                    isGroupOrchestrationTurn = isGroupOrchestrationTurn,
                    groupParticipantNamesText = groupParticipantNamesText,
                    queueBehindOtherChat = true,
                )
            } finally {
                if (chatId != null && self != null) queuedSummaries.remove(chatId, self)
                if (summaryJob === self) summaryJob = null
            }
        }
    }

    private suspend fun cancelSummaryStreamingInternal(
        chatId: String? = chatHistoryDelegate.currentChatId.value,
    ) {
        runCatching {
            (chatId?.let { EnhancedAIService.getChatInstance(context, it) } ?: getEnhancedAiService())
                ?.getAIServiceForFunction(FunctionType.SUMMARY)
                ?.cancelStreaming()
        }.onFailure { throwable ->
            AppLogger.w(TAG, "取消 SUMMARY 流失败: ${throwable.message}")
        }
        ToolProgressBus.clear()
    }

    /**
     * 取消正在进行的总结操作
     */
    private suspend fun cancelSummaryInternal(targetChatId: String? = null) {
        val currentChatId = targetChatId ?: chatHistoryDelegate.currentChatId.value
        // A summary still waiting for another chat's ends with its own waiting state.
        currentChatId?.let { queuedSummaries[it] }?.takeIf { it !== summaryJob }?.let { waiting ->
            waiting.cancel()
            try { waiting.join() } catch (_: CancellationException) {}
        }
        currentChatId?.let { pendingModelPreparationByChatId[it] }?.let { preparation ->
            preparation.cancel()
            preparation.join()
        }
        val shouldCancelSummary =
            _isSummarizing.value &&
                (targetChatId == null || _summarizingChatId.value == targetChatId)
        val shouldCancelAsyncSummary =
            _isSendTriggeredSummarizing.value &&
                (targetChatId == null || _sendTriggeredSummarizingChatId.value == targetChatId)
        val shouldCancelPendingAutoContinuation =
            if (targetChatId != null) {
                pendingAutoContinuationByChatId.containsKey(targetChatId)
            } else {
                currentChatId != null && pendingAutoContinuationByChatId.containsKey(currentChatId)
            }
        val shouldCancelCurrentSummarizingUi =
            currentChatId != null &&
                messageProcessingDelegate.inputProcessingStateByChatId.value[currentChatId] is InputProcessingState.Summarizing

        if (!shouldCancelSummary &&
            !shouldCancelAsyncSummary &&
            !shouldCancelPendingAutoContinuation &&
            !shouldCancelCurrentSummarizingUi
        ) {
            if (targetChatId == null) {
                // 兜住尚未被协调层标记，但底层 SUMMARY 请求仍在执行的场景。
                cancelSummaryStreamingInternal(currentChatId)
            }
            return
        }

        AppLogger.d(TAG, "取消正在进行的总结操作: chatId=$targetChatId")

        val affectedChatIds = linkedSetOf<String>()
        val jobsToCancel = linkedSetOf<Job>()

        // The stop takes the slot over at once and keeps it until it is done: a send still preparing
        // then finds it is no longer its own and does not start, the stopping job does not give it
        // back, and no other send can take it while this stop still stops a stream or clears state.
        // Checked again where the slot is taken over: the chat that held it may have given it back,
        // and another chat taken it, since the check above.
        var stop: SummaryStop? = null
        var earlierStop: SummaryStop? = null
        if (shouldCancelAsyncSummary) synchronized(sendSummarySlotLock) {
            val holder = _sendTriggeredSummarizingChatId.value
            if (_isSendTriggeredSummarizing.value && (targetChatId == null || holder == targetChatId)) {
                val owner = sendSummarySlotOwner
                if (owner is SummaryStop) {
                    earlierStop = owner
                } else {
                    stop = SummaryStop(holder).also { sendSummarySlotOwner = it }
                    holder?.let { affectedChatIds.add(it) }
                    sendTriggeredSummaryJob?.let { jobsToCancel.add(it) }
                }
            }
        }
        // A stop of this summary is under way already: it stops the stream and clears the chat's state.
        // Stopping them again could hit a new summary of the chat that starts once it is done.
        val repeatStop = earlierStop
        if (repeatStop != null && !shouldCancelSummary && !shouldCancelPendingAutoContinuation) {
            repeatStop.done.await()
            return
        }

        if (shouldCancelSummary) {
            _summarizingChatId.value?.let { affectedChatIds.add(it) }
            summaryJob?.let { jobsToCancel.add(it) }
            summaryJob = null
            // The running summary releases its slot in finally; releasing it before join lets
            // another chat start, then the cancelled summary would clear that chat's slot.
        }

        try {
            // Once this stop took the slot over, it is seen through even if its caller is cancelled:
            // the slot is given back only after the stopped job has ended. Any other stop stays cancelable.
            withContext(
                if (stop != null) kotlinx.coroutines.NonCancellable else kotlin.coroutines.EmptyCoroutineContext,
            ) {
                if (shouldCancelPendingAutoContinuation) {
                    val pendingChatId = targetChatId ?: currentChatId
                    if (!pendingChatId.isNullOrBlank()) {
                        affectedChatIds.add(pendingChatId)
                        pendingAutoContinuationByChatId[pendingChatId]?.waitJob?.let { jobsToCancel.add(it) }
                        removePendingAutoContinuation(pendingChatId)
                    }
                }

                if (shouldCancelCurrentSummarizingUi) {
                    currentChatId?.let { affectedChatIds.add(it) }
                }
                // The chat a stop already under way stops is left to it, stream and state alike.
                repeatStop?.chatId?.let { affectedChatIds.remove(it) }

                // 先取消协程（同步，下一个挂起点前生效，整理好的消息不会再被发出），再取消 SUMMARY 模型请求，最后清理 UI。
                jobsToCancel.forEach { job -> job.cancel() }
                if (affectedChatIds.isEmpty()) {
                    if (repeatStop == null) cancelSummaryStreamingInternal(currentChatId)
                }
                else affectedChatIds.forEach { cancelSummaryStreamingInternal(it) }

                jobsToCancel.forEach { job ->
                    try {
                        job.join()
                    } catch (_: CancellationException) {
                    }
                }
                // A stop of the same summary already under way finishes it, state and slot included.
                repeatStop?.done?.await()

                messageProcessingDelegate.refreshGlobalLoadingState()
            }
        } finally {
            // Cleared, then given back, in one step: a send taking the slot next keeps its own state.
            // A job stopped before it ran, or a send stopped while preparing, never gave it back itself.
            synchronized(sendSummarySlotLock) {
                affectedChatIds.forEach { chatId ->
                    messageProcessingDelegate.setPendingAsyncSummaryUiForChat(chatId, false)
                    messageProcessingDelegate.setSuppressIdleCompletedStateForChat(chatId, false)
                    messageProcessingDelegate.setInputProcessingStateForChat(
                        chatId,
                        InputProcessingState.Idle
                    )
                }
                stop?.let { releaseSendSummarySlot(it) }
            }
            stop?.done?.complete(Unit)
        }
    }

    fun cancelSummary() {
        coroutineScope.launch {
            cancelSummaryInternal()
        }
    }

    fun cancelSummaryForChat(chatId: String) {
        coroutineScope.launch {
            cancelSummaryInternal(chatId)
        }
    }

    /** Stopping the command leaves any independently running child agents alone. */
    fun cancelManualCompactIfRunning(chatId: String): Boolean {
        val run = manualCompactRun?.takeIf { it.chatId == chatId } ?: return false
        run.stop()
        return true
    }

    suspend fun cancelSummaryForDestructiveMutation(chatId: String) {
        cancelSummaryInternal(chatId)
        lastSendRoutes.remove(chatId)
        discardHeldSummary(chatId)
        com.ai.assistance.operit.api.chat.compaction.CompactionSnapshots.clear(chatId)
    }

    /** Use the same exclusive history slot as compaction. Never stop a running turn to edit it. */
    internal suspend fun editIdleOrbitHistory(
        chatId: String, allowed: () -> Boolean, afterCommit: suspend () -> Unit = {}, write: suspend () -> Boolean,
    ): Boolean {
        val slot = beginWholeSummary(chatId) ?: return false
        try {
            if (!allowed()) return false
            discardHeldSummary(chatId)
            val saved = summarySaveLock(chatId).withLock {
                // Admission still checks the screen's lifetime inside Room. Once committed, finish
                // invalidating the snapshot and refreshing the window even if the page goes away.
                withContext(kotlinx.coroutines.NonCancellable) {
                    if (!allowed() || !write()) return@withContext false
                    com.ai.assistance.operit.api.chat.compaction.CompactionSnapshots.clear(chatId)
                    true
                }
            }
            // Keep competing sends out until the edited window has been counted. Other chats
            // sharing this summary lock are free to save their own summaries in the meantime.
            if (saved) afterCommit()
            return saved
        } finally {
            endWholeSummary(chatId, slot)
        }
    }

    /** The held message went to its turn: hide the waiting copy once the turn is over (its real message is in by then). */
    private fun releaseHeldSendWhenShown(chatId: String, held: SummaryHeldSend, newestBefore: Long) {
        _summaryHeldSends.update { sends ->
            sends[chatId]?.takeIf { it.id == held.id }?.let { sends + (chatId to it.copy(sentAfter = newestBefore)) } ?: sends
        }
        coroutineScope.launch {
            messageProcessingDelegate.activeStreamingChatIds.first { chatId !in it }
            dropHeldSend(chatId, held)
        }
    }

    private fun dropHeldSend(chatId: String, held: SummaryHeldSend) {
        _summaryHeldSends.update { if (it[chatId]?.id == held.id) it - chatId else it }
    }

    /**
     * The held message was handed to its turn; its saved copy stays until the message row is in the
     * chat. If the turn ends without saving it (an error while building or storing it), the message
     * goes back to the input box.
     */
    private fun forgetHeldWhenSaved(
        chatId: String,
        key: String,
        savedAt: Long?,
        text: String,
        attachments: List<com.ai.assistance.operit.data.model.AttachmentInfo>,
        reply: ChatMessage?,
    ) {
        coroutineScope.launch(Dispatchers.IO) {
            val dao = com.ai.assistance.operit.data.db.AppDatabase.getDatabase(context).orbitTaskDao()
            suspend fun saved() = savedAt == null || dao.hasUserMessageAt(chatId, savedAt)
            // The message is saved within seconds of the turn starting; a turn stuck before that
            // (for example a full disk) gives the message back instead of being watched forever.
            withTimeoutOrNull(120_000L) {
                while (!saved() && messageProcessingDelegate.isChatLoading(chatId)) delay(200)
            }
            if (!saved()) restoreHeldComposer(chatId, text, attachments, reply)
            HeldSendStore.forget(context, key)
        }
    }

    /**
     * Puts a message that could not be sent back in the input box. Whatever the user wrote there in
     * the meantime stays, after it; their attachments are kept alongside the message's own.
     * A chat deleted meanwhile gets nothing back: its draft and quote would stay behind it. Only a
     * chat known to be gone: when the check itself fails, the message comes back as before.
     */
    private suspend fun restoreHeldComposer(
        chatId: String,
        text: String,
        attachments: List<com.ai.assistance.operit.data.model.AttachmentInfo>,
        reply: ChatMessage?,
    ) {
        if (chatHistoryDelegate.chatExistsOrNull(chatId) == false) return
        withContext(Dispatchers.Main.immediate) {
            val restoredText = text.trim()
            if (restoredText.isNotEmpty()) {
                val draft = messageProcessingDelegate.draftForChat(chatId).trim()
                val merged = if (draft.isEmpty() || draft == restoredText) restoredText else "$restoredText\n\n$draft"
                messageProcessingDelegate.setDraftForChat(
                    chatId,
                    androidx.compose.ui.text.input.TextFieldValue(merged, androidx.compose.ui.text.TextRange(merged.length)),
                )
            }
            // Attachments come back to the chat they were sent from, like its text; each chat keeps
            // its own unsent files.
            attachmentDelegate.addAttachments(attachments, chatId)
            if (reply != null && uiBridge.getReplyToMessage(chatId) == null) uiBridge.restoreReplyToMessage(reply, chatId)
        }
    }

    /**
     * After a persisted turn: once the chat nears its compaction line, its summary is written in
     * the background, so the next send that compacts can swap it in instead of waiting for one.
     */
    fun onTurnCompleted(chatId: String?, windowSize: Long) {
        if (chatId.isNullOrBlank()) return
        val generation = summaryGenerationOf(chatId)
        // Hashing and measuring the whole history stays off the main thread.
        coroutineScope.launch(Dispatchers.Default) {
            try {
                precomputeMutex.withLock { precomputeSummary(chatId, windowSize, generation) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                AppLogger.w(TAG, "Background summary not started: ${e.message}")
            }
        }
    }

    private suspend fun precomputeSummary(chatId: String, windowSize: Long, generation: Long) {
        if (summaryGenerationOf(chatId) != generation) return
        // Any chat may get one ahead of time, also one not on screen (an Orbit wake-up, a WeChat reply).
        // Not a task run's own chat: it sends one turn and its held summary is dropped when the run ends.
        if (chatId.startsWith("orbit-task-")) return
        if (wholeSummaryRunning(chatId)) return
        if (isGroupChatSession(chatId)) return
        // A summary the last turn started is still being written; it saves itself when done.
        if (turnSummaries[chatId]?.isActive == true) return
        val settings = lastSendRoutes[chatId].let {
            resolveChatContextSettingsForRequest(it?.modelConfigId, chatId, it?.modelIndex)
        }
        if (!settings.enableSummary) return
        val ceiling = compactionCeiling(settings.effectiveContextLength, settings.summaryTokenThreshold.toDouble())
        if (ceiling <= 0) return
        if (windowSize < ContextCompaction.precomputeFrom(ceiling)) return

        val messages = chatHistoryDelegate.getRuntimeChatHistory(chatId)
        if (messages.lastOrNull()?.sender != "ai") return
        writeAhead(chatId, messages, ceiling, generation)
    }

    /**
     * Writes the chat's summary of [messages] ahead of time and holds it (OpenCode's background
     * compaction), unless the one held is being written, still fits, or failed too often. It covers
     * them all and goes in where the newest part of them stays word for word. Under
     * [precomputeMutex]; [generation] is the chat's when [messages] were read, and [wanted] is asked
     * again right before one is started.
     */
    private suspend fun writeAhead(
        chatId: String,
        messages: List<ChatMessage>,
        ceiling: Int,
        generation: Long,
        wanted: () -> Boolean = { true },
        /** [messages] may be an older read: a held one covering more of the chat is newer and stays. */
        olderRead: Boolean = false,
    ) {
        val summaryConfig = readSummaryConfig(chatId)
        val service = getEnhancedAiService() ?: return
        // Checking the one held now against the whole history is costly: done outside the lock the
        // other core's sends and edits take, which then only makes sure it is still that one.
        val peeked = heldSummaries[chatId]
        val peekedFits = peeked != null && !peeked.failed && heldStillFits(peeked, messages, summaryConfig, ceiling, 0)
        if (peekedFits) return
        val insertAt = ContextCompaction.summaryPosition(messages, ContextCompaction.keepTokens(ceiling))
        val fingerprint = ContextCompaction.fingerprint(messages)
        // A send or edit can invalidate this preparation while the history/config loads.
        // Register and start only while taking/discarding a held summary cannot interleave.
        val replaced = synchronized(summaryHandoffLock) {
            if (summaryGenerationOf(chatId) != generation || wholeSummaryRunning(chatId)) return
            if (!wanted()) return
            val existing = heldSummaries[chatId]
            // Changed meanwhile: the next finished turn looks again.
            if (existing !== peeked) return
            if (olderRead && existing != null && existing.coveredCount > messages.size) return
            val failures = existing?.failuresSoFar ?: 0
            if (existing != null) {
                if (failures >= ContextCompaction.PRECOMPUTE_MAX_FAILURES) return
                // Summarizing the same conversation again would repeat the same request.
                if (existing.coveredCount == messages.size && existing.coveredFingerprint == fingerprint) return
            }
            val job = coroutineScope.async(
                Dispatchers.Default + IsolatedSummary(background = true),
                start = kotlinx.coroutines.CoroutineStart.LAZY,
            ) {
                try {
                    writeSummary(service, messages, chatId, autoContinue = false, isGroupChat = false, summaryConfig = summaryConfig)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    AppLogger.w(TAG, "Background summary failed: ${e.message}")
                    null
                }
            }
            val held = HeldSummary(
                coveredCount = messages.size,
                coveredFingerprint = fingerprint,
                insertAt = insertAt,
                config = summaryConfig,
                job = job,
                failures = failures,
            )
            heldSummaries[chatId] = held
            held.keepOnlyResultWhenDone()
            job.start()
            existing
        }
        replaced?.job?.cancel()
        AppLogger.d(TAG, "Background summary started: chatId=$chatId, messages=${messages.size}, ceiling=$ceiling")
    }

    /**
     * For a turn that compacts inside itself (an Orbit wake-up or background task): at the
     * compaction line, the summary written ahead in the background, when it is ready and still
     * fits, is saved before the turn the way a send by the user swaps it in, keeping the newest
     * conversation word for word. Below the line, with no ready summary, or with the conversation
     * moved on from it, nothing changes (the held summary stays held) and the turn compacts inside
     * itself as before. [stillSending] is asked right before anything is changed. The turn measures
     * its window itself when it is sent. Returns whether a summary was saved.
     */
    private suspend fun swapInReadySummaryBeforeTurn(
        chatId: String,
        ceiling: Int,
        pendingTokens: Int,
        stillSending: () -> Boolean,
    ): Boolean {
        if (ceiling <= 0 || wholeSummaryRunning(chatId)) return false
        // Only when the window the chat's last turn measured (unknown, 0, after a restart) is over the
        // line already: this turn's request holds all of it and more, so it would compact inside
        // itself anyway. This turn's own text is not added in: a rough count of it can be over what
        // the turn measures, and a summary saved then would come before it is due. A turn that only
        // its own text takes over the line compacts inside itself, as before.
        if (tokenStatsDelegate.getLastCurrentWindowSize(chatId) < ceiling) return false
        // Only one already written: waiting for one is what this saves the turn from.
        val held = heldSummaries[chatId] ?: return false
        if (!held.job.isCompleted || held.failed) return false
        // Reading the chat and checking it still fits is the costly part: off the main thread.
        val (messages, fits) = withContext(Dispatchers.Default) {
            val messages = chatHistoryDelegate.getRuntimeChatHistory(chatId)
            messages to heldStillFits(held, messages, readSummaryConfig(chatId), ceiling, pendingTokens)
        }
        if (!fits || !stillSending()) return false
        // Taken only if it is still the very summary checked: one started meanwhile is not finished.
        // Off the main thread: a background summary of another chat holds this lock while it reads.
        var takenGeneration = 0L
        val taken = withContext(Dispatchers.Default) {
            synchronized(summaryHandoffLock) {
                heldSummaries.remove(chatId, held).also { if (it) takenGeneration = bumpSummaryGeneration(chatId) }
            }
        }
        if (!taken) return false
        turnSummaries.remove(chatId)?.cancel()
        val summary = runCatching {
            @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class) held.job.getCompleted()
        }.getOrNull() ?: return false
        val saved = summarySaveLock(chatId).withLock {
            chatHistoryDelegate.addSummaryMessage(
                summaryMessage = summary.withRunningChildren(chatId),
                beforeTimestamp = messages.getOrNull(held.insertAt - 1)?.timestamp,
                afterTimestamp = messages.getOrNull(held.insertAt)?.timestamp,
                chatIdOverride = chatId,
            ) { summaryGenerationOf(chatId) == takenGeneration && !wholeSummaryRunning(chatId) }
        }
        if (saved) AppLogger.d(TAG, "Swapped in the summary written in the background before the turn: chatId=$chatId")
        return saved
    }

    /** A summary that holds up sends is being written for [chatId]. */
    private fun isSummarizingChat(chatId: String): Boolean =
        (_isSendTriggeredSummarizing.value && _sendTriggeredSummarizingChatId.value == chatId) ||
            (_isSummarizing.value && _summarizingChatId.value == chatId)

    /** [isSummarizingChat], or a whole-chat compaction of it running in the other core. */
    private fun wholeSummaryRunning(chatId: String): Boolean =
        isSummarizingChat(chatId) || wholeSummariesRunning.containsKey(chatId)

    /** The held summary still describes [messages], and what follows it fits beside it. */
    private fun heldStillFits(
        held: HeldSummary,
        messages: List<ChatMessage>,
        summaryConfig: ConversationSummaryConfig,
        ceiling: Int,
        pendingTokens: Int,
    ): Boolean {
        if (held.config != summaryConfig || messages.size < held.coveredCount || held.insertAt > held.coveredCount) return false
        if (ContextCompaction.fingerprint(messages.subList(0, held.coveredCount)) != held.coveredFingerprint) return false
        val tail = ContextCompaction.estimateTokens(messages.subList(held.insertAt, messages.size)).toLong() + pendingTokens
        return tail <= ContextCompaction.heldTailLimit(ceiling)
    }

    /** Takes the chat's held summary when it can be swapped in; otherwise stops it and returns null. */
    private fun takeHeldSummary(
        chatId: String,
        messages: List<ChatMessage>,
        summaryConfig: ConversationSummaryConfig,
        ceiling: Int,
        pendingTokens: Int,
    ): HeldSummary? {
        val held = synchronized(summaryHandoffLock) {
            bumpSummaryGeneration(chatId)
            heldSummaries.remove(chatId)
        } ?: return null
        turnSummaries.remove(chatId)?.cancel()
        if (!held.failed && heldStillFits(held, messages, summaryConfig, ceiling, pendingTokens)) return held
        held.job.cancel()
        return null
    }

    private suspend fun awaitHeldSummary(held: kotlinx.coroutines.Deferred<ChatMessage?>): ChatMessage? =
        try {
            held.await()
        } catch (e: CancellationException) {
            held.cancel()
            // A cancelled caller stops here. If only the held summary stopped, write a fresh one.
            kotlinx.coroutines.currentCoroutineContext().ensureActive()
            null
        }

    /** Stops the chat's background summary; a compaction or an edit makes it useless. */
    private suspend fun discardHeldSummary(chatId: String?) {
        if (chatId == null) return
        val discarded = synchronized(summaryHandoffLock) {
            bumpSummaryGeneration(chatId)
            heldSummaries.remove(chatId)
        }
        turnSummaries.remove(chatId)?.let { job ->
            job.cancel()
            try { job.join() } catch (_: CancellationException) {}
        }
        // A held summary only returns its text and saves nothing itself, so it is not waited for;
        // it may be another core's, still in a slow summary hook.
        discarded?.job?.cancel()
        // A task run's chat is gone for good and never writes ahead: its generation is not kept.
        if (chatId.startsWith("orbit-task-")) summaryGenerations.remove(chatId)
    }

    /**
     * Compaction inside a running turn of [chatId] (see [com.ai.assistance.operit.api.chat.compaction.TurnCompactor]).
     * The first summary covers the chat before [turnStartTimestamp] and is saved right before it as
     * soon as it is written, even after the turn ended, so the next turn starts from it as well.
     * Later ones cover the turn's finished steps too and live in the turn only.
     */
    fun turnCompactor(chatId: String, turnStartTimestamp: Long): com.ai.assistance.operit.api.chat.compaction.TurnCompactor? =
        if (isGroupChatSession(chatId)) null else InTurnCompactor(chatId, turnStartTimestamp)

    private inner class InTurnCompactor(
        private val chatId: String,
        private val turnStart: Long,
    ) : com.ai.assistance.operit.api.chat.compaction.TurnCompactor {
        private val mutex = turnSummaryLocks.getOrPut(chatId) { kotlinx.coroutines.sync.Mutex() }
        /** The summary of the chat before the turn, written but held: it is saved only once handed out at the line. */
        @Volatile private var job: kotlinx.coroutines.Deferred<ChatMessage?>? = null
        /** What [job] covers and under which generation and settings, to save it or keep it for later. */
        // Only the count and the last time: the messages themselves are the summary job's alone,
        // so they are let go once it is written instead of staying for the rest of the turn.
        @Volatile private var coveredCount = 0
        @Volatile private var coveredLastTimestamp = 0L
        @Volatile private var coveredFingerprint = 0L
        @Volatile private var coveredGeneration = 0L
        @Volatile private var coveredConfig: ConversationSummaryConfig? = null
        /** [job] was started at the line (no second try). */
        @Volatile private var jobAtLine = false
        /** One summary of the chat before the turn: once it is handed out, failed or not needed, later ones cover the turn's steps. */
        @Volatile private var settled = false
        /**
         * The chat's held summary [prepare] last looked at, or [NONE_HELD] when there was none to write;
         * the chat before the turn does not change during it, so it is not read again for the same one.
         */
        @Volatile private var checkedHeld: Any? = null
        private val preparing = java.util.concurrent.atomic.AtomicBoolean(false)

        override val beforeTurnPending: Boolean
            get() = !settled

        override fun prepare(ceiling: Int) {
            if (settled || job != null || ceiling <= 0) return
            if ((heldSummaries[chatId] ?: NONE_HELD) === checkedHeld) return
            if (!preparing.compareAndSet(false, true)) return
            // Taken now: a summary the turn starts at the line before this runs moves the chat on,
            // and this one then starts nothing.
            val generation = summaryGenerationOf(chatId)
            coroutineScope.launch(Dispatchers.Default) {
                try {
                    if (settled || job != null || ended) return@launch
                    if (isGroupChatSession(chatId) || wholeSummaryRunning(chatId)) return@launch
                    if (turnSummaries[chatId]?.isActive == true) return@launch
                    val messages = chatHistoryDelegate.getRuntimeChatHistoryUpTo(chatId, turnStart - 1)
                    if (messages.none { it.sender == "user" || it.sender == "ai" } || messages.last().sender == "summary") {
                        checkedHeld = NONE_HELD
                        return@launch
                    }
                    // The same summary a send between turns writes and swaps in: it outlives the turn.
                    precomputeMutex.withLock {
                        // One written of a later conversation (a turn that ended meanwhile, here or in
                        // another core) is not replaced by this older read.
                        writeAhead(chatId, messages, ceiling, generation, wanted = { !settled && job == null && !ended }, olderRead = true)
                    }
                    checkedHeld = heldSummaries[chatId] ?: NONE_HELD
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    AppLogger.w(TAG, "Summary inside the turn not started: ${e.message}")
                } finally {
                    preparing.set(false)
                }
            }
        }

        override suspend fun planHeld(
            ceiling: Int,
            cut: (dropped: Set<Long>, kept: Set<Long>) -> Int?,
        ): com.ai.assistance.operit.api.chat.compaction.TurnCompactor.HeldCut? {
            if (settled || ceiling <= 0) return null
            val held = heldSummaries[chatId] ?: return null
            if (held.failed) return null
            return withContext(Dispatchers.Default) {
                val messages = chatHistoryDelegate.getRuntimeChatHistoryUpTo(chatId, turnStart - 1)
                if (!heldStillFits(held, messages, readSummaryConfig(chatId), ceiling, 0)) return@withContext null
                val dropped = HashSet<Long>(held.insertAt * 2)
                for (index in 0 until held.insertAt) dropped.add(messages[index].timestamp)
                val kept = HashSet<Long>((messages.size - held.insertAt) * 2)
                for (index in held.insertAt until messages.size) kept.add(messages[index].timestamp)
                val index = cut(dropped, kept) ?: return@withContext null
                com.ai.assistance.operit.api.chat.compaction.TurnCompactor.HeldCut(
                    index, pending = !held.job.isCompleted, held = held, fingerprint = ContextCompaction.fingerprint(messages),
                )
            }
        }

        override suspend fun takeHeld(
            plan: com.ai.assistance.operit.api.chat.compaction.TurnCompactor.HeldCut,
            fits: suspend (String) -> Boolean,
        ): String? {
            val held = plan.held as? HeldSummary ?: return null
            if (settled) return null
            // Stopping the turn while it waits leaves the summary held for the next send.
            held.job.join()
            if (settled || held.failed) return null
            val summary = runCatching {
                @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class) held.job.getCompleted()
            }.getOrNull() ?: return null
            // The request it makes still has to come under the line; otherwise it stays held and the
            // whole chat before the turn is summarized instead.
            val checkpoint = summary.withRunningChildren(chatId)
            if (!fits(checkpoint.content)) return null
            return withContext(Dispatchers.Default + kotlinx.coroutines.NonCancellable) {
                val messages = chatHistoryDelegate.getRuntimeChatHistoryUpTo(chatId, turnStart - 1)
                // The rows the request was cut at are still the chat before the turn.
                if (ContextCompaction.fingerprint(messages) != plan.fingerprint) return@withContext null
                // Taken only if it is still that summary, and only once: the turn's end or another send may take it.
                var takenGeneration = 0L
                val taken = synchronized(this@InTurnCompactor) {
                    !settled && synchronized(summaryHandoffLock) {
                        heldSummaries.remove(chatId, held).also { if (it) takenGeneration = bumpSummaryGeneration(chatId) }
                    }.also { if (it) settled = true }
                }
                if (!taken) return@withContext null
                val saved = summarySaveLock(chatId).withLock {
                    chatHistoryDelegate.addSummaryMessage(
                        summaryMessage = checkpoint,
                        beforeTimestamp = messages.getOrNull(held.insertAt - 1)?.timestamp,
                        afterTimestamp = messages.getOrNull(held.insertAt)?.timestamp,
                        chatIdOverride = chatId,
                    ) {
                        // A compaction that began after it was taken (a manual one, in either core)
                        // reads the chat without it and goes in instead.
                        summaryGenerationOf(chatId) == takenGeneration && !wholeSummaryRunning(chatId)
                    }
                }
                if (!saved) {
                    // Not saved: the turn writes one of the whole chat before it instead.
                    synchronized(this@InTurnCompactor) { settled = false }
                    return@withContext null
                }
                AppLogger.d(TAG, "Swapped in the summary written in the background inside the turn: chatId=$chatId")
                checkpoint.content
            }
        }

        override suspend fun takeReady(): String? {
            if (settled) return null
            val current = job ?: return null
            // Not written yet, or failed in the background: [await] writes it at the line.
            if (!current.isCompleted || failed(current)) return null
            return finish(current)
        }

        override suspend fun await(): String? {
            // A background summary that fails while the turn waits for it is written once more here.
            repeat(2) {
                if (settled) return null
                mutex.withLock { start(atLine = true) }
                if (settled) return null
                val current = job ?: return null
                // Stopping the turn leaves the summary running; the turn's end keeps it for the next send.
                current.join()
                if (!failed(current) || jobAtLine) return finish(current)
            }
            return null
        }

        /** A summary of the start of the request, up to the turn's latest reply at the time it began. */
        private inner class StepJob(val covered: List<PromptTurn>, val job: kotlinx.coroutines.Deferred<String?>) {
            val failed: Boolean
                get() = job.isCompleted && (job.isCancelled || resultOrNull().isNullOrBlank())

            fun resultOrNull(): String? = if (!job.isCompleted || job.isCancelled) null else runCatching {
                @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class) job.getCompleted()
            }.getOrNull()

            /** Still covers the start of [history] and leaves at most [tailLimit] tokens after it. */
            fun fits(history: List<PromptTurn>, tailLimit: Int): Boolean {
                if (covered.size > history.size || history.subList(0, covered.size) != covered) return false
                var tail = 0L
                for (index in covered.size until history.size) {
                    tail += ContextCompaction.estimateTokens(history[index].content)
                    if (tail > tailLimit) return false
                }
                return true
            }
        }

        @Volatile private var steps: StepJob? = null
        /** Background summaries of the turn's steps that failed since one was last swapped in. */
        private val stepFailures = java.util.concurrent.atomic.AtomicInteger()
        @Volatile private var ended = false

        override fun prepareSteps(history: List<PromptTurn>, anchor: Int, tailLimit: Int) {
            synchronized(this) {
                if (ended || anchor <= 0 || anchor > history.size) return
                val existing = steps
                if (existing != null) {
                    val fits = existing.fits(history, tailLimit)
                    if (fits && !existing.failed) return
                    // Not again for the same reply, nor after too many failures (OpenCode's rules).
                    if (existing.covered.size == anchor && history.subList(0, anchor) == existing.covered) return
                    existing.job.cancel()
                    steps = null
                }
                if (stepFailures.get() >= ContextCompaction.PRECOMPUTE_MAX_FAILURES) return
                val covered = history.subList(0, anchor).toList()
                steps = StepJob(covered, launchStepSummary(covered, background = true))
            }
            AppLogger.d(TAG, "Summary of the turn's steps started in the background: chatId=$chatId, covers=$anchor")
        }

        override fun takeReadySteps(history: List<PromptTurn>, tailLimit: Int): TurnCompactor.StepSummary? =
            synchronized(this) {
                val existing = steps ?: return null
                if (!existing.job.isCompleted || existing.failed || !existing.fits(history, tailLimit)) return null
                steps = null
                stepFailures.set(0)
                TurnCompactor.StepSummary(existing.covered.size,
                    CollaborationCoordinator.checkpoint(chatId, existing.resultOrNull() ?: return null))
            }

        override suspend fun awaitSteps(history: List<PromptTurn>, anchor: Int, tailLimit: Int): TurnCompactor.StepSummary? {
            val held = synchronized(this) {
                if (ended) return null
                steps?.takeIf { !it.failed && it.fits(history, tailLimit) }
            }
            if (held != null) {
                held.job.join()
                val text = held.resultOrNull()
                if (!text.isNullOrBlank()) {
                    synchronized(this) { if (steps === held) steps = null }
                    stepFailures.set(0)
                    return TurnCompactor.StepSummary(held.covered.size, CollaborationCoordinator.checkpoint(chatId, text))
                }
            }
            if (anchor <= 0 || anchor > history.size) return null
            // At the line a summary is written even after failures: the request cannot go out without one.
            val fresh = synchronized(this) {
                if (ended) return null
                steps?.job?.cancel()
                val covered = history.subList(0, anchor).toList()
                StepJob(covered, launchStepSummary(covered, background = false)).also { steps = it }
            }
            AppLogger.d(TAG, "Summary of the turn's steps started at the line: chatId=$chatId, covers=$anchor")
            fresh.job.join()
            synchronized(this) { if (steps === fresh) steps = null }
            val text = fresh.resultOrNull()?.takeIf { it.isNotBlank() } ?: return null
            stepFailures.set(0)
            return TurnCompactor.StepSummary(fresh.covered.size, CollaborationCoordinator.checkpoint(chatId, text))
        }

        override fun endTurn() {
            val unused = synchronized(this) {
                ended = true
                steps?.job?.cancel()
                steps = null
                if (settled) null else job.also { settled = true }
            } ?: return
            // The summary of the chat before the turn was not needed in it: the next send that
            // reaches the line swaps it in instead of writing one.
            turnSummaries.remove(chatId, unused)
            val config = coveredConfig
            val kept = config != null && synchronized(summaryHandoffLock) {
                if (summaryGenerationOf(chatId) != coveredGeneration || heldSummaries.containsKey(chatId)) {
                    false
                } else {
                    val held = HeldSummary(
                        coveredCount = coveredCount,
                        coveredFingerprint = coveredFingerprint,
                        insertAt = coveredCount,
                        config = config,
                        job = unused,
                        failures = 0,
                    )
                    heldSummaries[chatId] = held
                    held.keepOnlyResultWhenDone()
                    true
                }
            }
            if (!kept) unused.cancel()
        }

        /**
         * Writes a summary of [covered], a request of this turn, with the chat's own summary rules.
         * It lives in the turn only: the turn's reply is still being written and has no place for it.
         * A [background] one runs on a provider of its own; at the line it uses the usual one (a
         * plugin provider has no separate one).
         */
        private fun launchStepSummary(covered: List<PromptTurn>, background: Boolean): kotlinx.coroutines.Deferred<String?> =
            coroutineScope.async(Dispatchers.Default + summaryContext(background)) {
                val text = try {
                    val service = getEnhancedAiService()
                    if (service == null) {
                        null
                    } else {
                        val now = System.currentTimeMillis()
                        val messages = covered.mapNotNull { turn ->
                            val sender = when (turn.kind) {
                                PromptTurnKind.SYSTEM -> return@mapNotNull null
                                PromptTurnKind.SUMMARY -> "summary"
                                PromptTurnKind.ASSISTANT, PromptTurnKind.TOOL_CALL -> "ai"
                                PromptTurnKind.USER, PromptTurnKind.TOOL_RESULT -> "user"
                            }
                            ChatMessage(sender = sender, content = turn.content, timestamp = now)
                        }
                        AIMessageManager.summarizeMemory(
                            enhancedAiService = service,
                            messages = messages,
                            autoContinue = false,
                            isGroupChat = false,
                            summaryConfig = readSummaryConfig(chatId),
                            chatId = chatId,
                        )?.content
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    AppLogger.w(TAG, "Summary of the turn's steps failed: ${e.message}")
                    null
                }
                if (text.isNullOrBlank()) stepFailures.incrementAndGet()
                text
            }

        /** Hands the summary out once, saving it before the turn; a second call gets nothing. */
        private suspend fun finish(done: kotlinx.coroutines.Deferred<ChatMessage?>): String? {
            synchronized(this) {
                if (settled) return null
                settled = true
            }
            val written = if (done.isCancelled) null else runCatching {
                @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class) done.getCompleted()
            }.getOrNull()
            return written?.let { saveBeforeTurn(it, coveredLastTimestamp, coveredFingerprint, coveredGeneration) }
        }

        private fun summaryContext(background: Boolean): kotlin.coroutines.CoroutineContext =
            if (background) IsolatedSummary(background = true) else kotlin.coroutines.EmptyCoroutineContext

        private fun failed(done: kotlinx.coroutines.Deferred<ChatMessage?>): Boolean =
            done.isCompleted && (done.isCancelled || runCatching {
                @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class) done.getCompleted()
            }.getOrNull() == null)

        /**
         * Starts this turn's summary of the whole chat before it, at the line, when the chat's held
         * summary could not go in with the rows after it kept; it is held until handed out. One an
         * earlier turn started that is still being written is waited for. The held summary, when it
         * still covers the start of the chat, is carried on: only what came after it is added.
         */
        private suspend fun start(atLine: Boolean) {
            if (settled) return
            // A compaction of the whole chat is running (a manual one): it goes in instead.
            if (wholeSummaryRunning(chatId)) return
            job?.let { current ->
                if (!atLine || !failed(current)) return
                job = null
            }
            turnSummaries[chatId]?.takeIf { it.isActive }?.let { earlier ->
                if (!atLine) return
                earlier.join()
            }
            val messages = chatHistoryDelegate.getRuntimeChatHistoryUpTo(chatId, turnStart - 1)
            if (messages.none { it.sender == "user" || it.sender == "ai" } || messages.last().sender == "summary") {
                settled = true
                return
            }
            val service = getEnhancedAiService() ?: run { settled = true; return }
            val summaryConfig = readSummaryConfig(chatId)
            val fingerprint = ContextCompaction.fingerprint(messages)
            // A summary written ahead for the start of this conversation (after the last turn, or
            // left by it) is carried on: only what came after it is added to it.
            val peeked = heldSummaries[chatId]
            val peekedFits = peeked != null && !peeked.failed && peeked.config == summaryConfig &&
                peeked.insertAt <= peeked.coveredCount && peeked.coveredCount <= messages.size &&
                ContextCompaction.fingerprint(messages.subList(0, peeked.coveredCount)) == peeked.coveredFingerprint
            // Published in one step with the turn's end: a turn that ended meanwhile starts nothing
            // and leaves the chat's held summary and generation alone.
            val reusedHeld = synchronized(this) {
                if (settled) return
                val (generation, held) = synchronized(summaryHandoffLock) {
                    // A whole-chat summary began meanwhile (in either window): it goes in instead.
                    if (wholeSummaryRunning(chatId)) return
                    bumpSummaryGeneration(chatId) to heldSummaries.remove(chatId)
                }
                val reused = held?.takeIf { it === peeked && peekedFits }
                if (held != null && reused == null) held.job.cancel()
                val written = coroutineScope.async(
                    Dispatchers.Default + summaryContext(background = !atLine),
                    start = CoroutineStart.LAZY,
                ) {
                    try {
                        val earlier = reused?.job?.let { held ->
                            held.join()
                            if (held.isCancelled) null else runCatching {
                                @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class) held.getCompleted()
                            }.getOrNull()
                        }
                        when {
                            reused == null || earlier == null ->
                                writeSummary(service, messages, chatId, autoContinue = false, isGroupChat = false, summaryConfig = summaryConfig)
                            reused.coveredCount == messages.size -> earlier
                            // Only the messages after the earlier summary are summarized, on top of it.
                            // It covers up to coveredCount; insertAt is only where it was to be saved.
                            else -> AIMessageManager.summarizeMemory(
                                enhancedAiService = service,
                                messages = messages.subList(0, reused.coveredCount) + earlier +
                                    messages.subList(reused.coveredCount, messages.size),
                                autoContinue = false,
                                isGroupChat = false,
                                summaryConfig = summaryConfig,
                                chatId = chatId,
                            )
                        }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        AppLogger.w(TAG, "Summary inside the turn failed: ${e.message}")
                        null
                    }
                }
                coveredCount = messages.size
                coveredLastTimestamp = messages.last().timestamp
                coveredFingerprint = fingerprint
                coveredGeneration = generation
                coveredConfig = summaryConfig
                jobAtLine = atLine
                job = written
                turnSummaries[chatId] = written
                // Done, it is only this turn's: nothing else keeps it.
                written.invokeOnCompletion { turnSummaries.remove(chatId, written) }
                // Dropping this summary also stops the earlier one it was building on.
                if (reused != null) written.invokeOnCompletion { cause -> if (cause != null) reused.job.cancel() }
                written.start()
                reused != null
            }
            AppLogger.d(TAG, "Summary inside the turn started: chatId=$chatId, messages=${messages.size}, reused=$reusedHeld, atLine=$atLine")
        }

        /** Saves the summary right before the turn while the conversation it covers is unchanged. */
        private suspend fun saveBeforeTurn(
            summary: ChatMessage,
            coveredLastTimestamp: Long,
            fingerprint: Long,
            generation: Long,
        ): String? = withContext(kotlinx.coroutines.NonCancellable) {
            if (summaryGenerationOf(chatId) != generation) return@withContext null
            val now = chatHistoryDelegate.getRuntimeChatHistoryUpTo(chatId, turnStart - 1)
            if (ContextCompaction.fingerprint(now) != fingerprint) {
                AppLogger.d(TAG, "Summary inside the turn dropped: the conversation before it changed, chatId=$chatId")
                return@withContext null
            }
            val checkpoint = summary.withRunningChildren(chatId)
            val saved = summarySaveLock(chatId).withLock {
                chatHistoryDelegate.addSummaryMessage(
                    summaryMessage = checkpoint,
                    beforeTimestamp = coveredLastTimestamp,
                    afterTimestamp = null,
                    chatIdOverride = chatId,
                ) { summaryGenerationOf(chatId) == generation && !wholeSummaryRunning(chatId) }
            }
            if (!saved) return@withContext null
            AppLogger.d(TAG, "Summary inside the turn saved: chatId=$chatId")
            checkpoint.content
        }
    }

    private fun compactionCeiling(contextLengthK: Float, threshold: Double): Int =
        ((contextLengthK * 1024).toDouble() * threshold).coerceIn(0.0, Int.MAX_VALUE.toDouble()).toInt()

    private fun ChatMessage.withRunningChildren(chatId: String): ChatMessage {
        val text = CollaborationCoordinator.checkpoint(chatId, content)
        return if (text === content) this else copy(content = text)
    }

    /**
     * The chat's summary, written by resending the latest turn's request when the summary model is
     * the model that served it (reading the conversation from the provider's cache), and by the
     * separate summary request otherwise.
     */
    private suspend fun writeSummary(
        service: EnhancedAIService,
        messages: List<ChatMessage>,
        chatId: String,
        autoContinue: Boolean,
        isGroupChat: Boolean,
        summaryConfig: ConversationSummaryConfig,
    ): ChatMessage? = AIMessageManager.summarizeMemory(
        enhancedAiService = service,
        messages = messages,
        autoContinue = autoContinue,
        isGroupChat = isGroupChat,
        summaryConfig = summaryConfig,
        chatId = chatId,
        cachedGenerator = cachedSummaryGenerator(chatId, messages, isGroupChat),
    )

    private suspend fun cachedSummaryGenerator(
        chatId: String,
        messages: List<ChatMessage>,
        isGroupChat: Boolean,
    ): (suspend (ConversationSummaryConfig) -> String?)? {
        if (isGroupChat || com.ai.assistance.operit.core.chat.hooks.SummaryHookRegistry.hasHooks()) return null
        val snapshot = com.ai.assistance.operit.api.chat.compaction.CompactionSnapshots.forConversation(chatId, messages)
            ?: return null
        val chatService = EnhancedAIService.getChatInstance(context, chatId)
        val summaryModel = try {
            chatService.summaryModelConfig()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return null
        }
        if (summaryModel.id != snapshot.modelConfig.id || summaryModel.modelName != snapshot.modelConfig.modelName) return null
        return { config ->
            try {
                val english = LocaleUtils.usesEnglishPrompt(context)
                val rules = FunctionalPrompts.buildSummarySystemPrompt(null, english, config)
                chatService.generateCachedSummary(snapshot, ContextCompaction.checkpointInstruction(rules, english))
            } catch (e: kotlinx.coroutines.TimeoutCancellationException) {
                AppLogger.w(TAG, "Summary through the chat's cache timed out; using the summary request")
                null
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                AppLogger.w(TAG, "Summary through the chat's cache failed; using the summary request: ${e.message}")
                null
            }
        }
    }

    private fun launchSummaryBeforeSend(
        snapshotMessages: List<ChatMessage>,
        beforeTimestamp: Long?,
        afterTimestamp: Long?,
        originalChatId: String?,
        /** Holds the summary-before-send slot for this summary; given back when it ends. */
        slotOwner: Any,
        /** This chat's one whole summary, taken for it; given back when it ends. */
        wholeRun: WholeSummaryRun,
        /** A summary written ahead in the background for exactly these messages, awaited instead of a new one. */
        heldSummary: kotlinx.coroutines.Deferred<ChatMessage?>? = null,
        /** Shows no compressing state: the summary is already written. */
        quiet: Boolean = false,
        roleCardId: String?,
        chatModelConfigIdOverride: String? = null,
        chatModelIndexOverride: Int? = null,
        memorySpaceIdOverride: String? = null,
        /** Runs at the end of the summary work, before its state is cleared; may wait. */
        beforeReady: suspend () -> Unit = {},
        onReady: () -> Unit,
        /** Called once the summary is over, whether or not [onReady] ran; the cause is null on a normal end. */
        onSettled: (Throwable?) -> Unit = {},
    ) {
        if (snapshotMessages.isEmpty() || originalChatId == null) {
            heldSummary?.cancel()
            originalChatId?.let { endWholeSummary(it, wholeRun) }
            // A send that took the slot for this summary gives it back.
            releaseSendSummarySlot(slotOwner)
            onSettled(null)
            return
        }

        val asyncSummaryJob =
            coroutineScope.launch(start = CoroutineStart.LAZY) {
            try {
                val service = checkNotNull(getEnhancedAiService()) { context.getString(R.string.chat_ai_service_unavailable_summarize) }

                // 检查是否是群聊
                val currentChat = chatHistoryDelegate.chatHistories.value.firstOrNull { it.id == originalChatId }
                val isGroupChat = currentChat?.characterGroupId != null

                val summaryConfig = readSummaryConfig(originalChatId)
                val heldMessage = heldSummary?.let { awaitHeldSummary(it) }
                if (heldMessage != null) AppLogger.d(TAG, "Swapped in the summary written in the background: chatId=$originalChatId")
                val summaryMessage = heldMessage ?: writeSummary(
                    service = service,
                    messages = snapshotMessages,
                    chatId = originalChatId,
                    autoContinue = false,
                    isGroupChat = isGroupChat,
                    summaryConfig = summaryConfig,
                ) ?: error(context.getString(R.string.chat_summarize_failed_no_valid_summary))

                // Saved and sent in its own chat also when the screen moved to another one: the
                // message was already taken as sent.
                val saved = summarySaveLock(originalChatId).withLock {
                    chatHistoryDelegate.addSummaryMessage(
                        summaryMessage = summaryMessage.withRunningChildren(originalChatId),
                        beforeTimestamp = beforeTimestamp,
                        afterTimestamp = afterTimestamp,
                        chatIdOverride = originalChatId,
                    )
                }

                check(saved) { context.getString(R.string.chat_summarize_failed_no_valid_summary) }
                refreshStableContextWindow(
                    chatId = originalChatId,
                    roleCardId = roleCardId,
                    chatModelConfigIdOverride = chatModelConfigIdOverride,
                    chatModelIndexOverride = chatModelIndexOverride,
                    memorySpaceIdOverride = memorySpaceIdOverride
                )
                beforeReady()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                AppLogger.e(TAG, "Summary before send failed: ${e.message}", e)
                uiStateDelegate.showErrorMessage(context.getString(R.string.chat_summarize_generation_failed, e.message.orEmpty()))
                return@launch
            } finally {
                // Only its own slot and state: once stopped, another send of this chat may hold them.
                // Cleared and given back in one step, so a send taking the slot next keeps its state.
                synchronized(sendSummarySlotLock) {
                val ownSlot = sendSummarySlotOwner === slotOwner
                val nowSummarizing = !ownSlot && _isSendTriggeredSummarizing.value &&
                    _sendTriggeredSummarizingChatId.value == originalChatId
                if (!nowSummarizing) {
                messageProcessingDelegate.setPendingAsyncSummaryUiForChat(originalChatId, false)
                messageProcessingDelegate.setSuppressIdleCompletedStateForChat(originalChatId, false)

                // 如果当前处于 Summarizing 状态（例如主界面在回复完成后锁定了总结状态），
                // 当异步总结结束时，主动恢复到 Idle
                val currentState =
                    messageProcessingDelegate.inputProcessingStateByChatId.value[originalChatId]
                if (currentState is InputProcessingState.Summarizing) {
                    messageProcessingDelegate.setInputProcessingStateForChat(
                        originalChatId,
                        InputProcessingState.Idle
                    )
                }
                }
                if (ownSlot) releaseSendSummarySlot(slotOwner)
                }
            }
            // Finally clears the summary UI before the normal send enters Processing.
            kotlinx.coroutines.currentCoroutineContext().ensureActive()
            onReady()
        }
        // Also when it is stopped before it ever ran, so nothing it holds stays referenced.
        asyncSummaryJob.invokeOnCompletion { cause ->
            synchronized(sendSummarySlotLock) {
                if (sendTriggeredSummaryJob === asyncSummaryJob) sendTriggeredSummaryJob = null
            }
            // Also when it never started: the send took the chat's one whole summary for it.
            endWholeSummary(originalChatId, wholeRun)
            if (cause != null) heldSummary?.cancel()
            onSettled(cause)
        }
        // 标记：有一次发送触发的异步总结正在进行。槽由发送方以 slotOwner 占下；它的身份和这个任务在同一步
        // 登记，停止总能拿到任务。准备期间已被停止（槽已不是它的）就不开始，消息回到输入框。
        val stillHolds = synchronized(sendSummarySlotLock) {
            // Already over when its scope has ended: its completion handler ran, nothing is registered.
            (sendSummarySlotOwner === slotOwner && !asyncSummaryJob.isCompleted).also { holds ->
                if (holds) {
                    _isSendTriggeredSummarizing.value = true
                    _sendTriggeredSummarizingChatId.value = originalChatId
                    sendTriggeredSummaryJob = asyncSummaryJob
                    if (!quiet) {
                        messageProcessingDelegate.setPendingAsyncSummaryUiForChat(originalChatId, true)
                        messageProcessingDelegate.setSuppressIdleCompletedStateForChat(originalChatId, true)
                        messageProcessingDelegate.setInputProcessingStateForChat(
                            originalChatId,
                            InputProcessingState.Summarizing(context.getString(R.string.chat_compressing_history))
                        )
                    }
                }
            }
        }
        if (!stillHolds) {
            heldSummary?.cancel()
            // Never started: its completion handler gives the message back.
            asyncSummaryJob.cancel()
            // Still this send's when it was not stopped (its scope ended): given back here.
            releaseSendSummarySlot(slotOwner)
            return
        }
        asyncSummaryJob.start()
    }

    /**
     * 执行历史总结并自动继续对话的核心逻辑
     */
    private suspend fun summarizeHistory(
        autoContinue: Boolean = true,
        promptFunctionType: PromptFunctionType? = null,
        chatIdOverride: String? = null,
        chatModelConfigIdOverride: String? = null,
        chatModelIndexOverride: Int? = null,
        memorySpaceIdOverride: String? = null,
        roleCardIdOverride: String? = null,
        isGroupChat: Boolean = false,
        isGroupOrchestrationTurn: Boolean = false,
        groupParticipantNamesText: String? = null,
        /**
         * A turn stopped for this summary: when another chat is being summarized it waits its turn
         * instead of being dropped, and becomes the job a cancel of this chat stops.
         */
        queueBehindOtherChat: Boolean = false,
        onManualCommandStarted: (() -> Unit)? = null,
    ): Boolean {
        val currentChatId = chatIdOverride ?: chatHistoryDelegate.currentChatId.value
        fun showSummaryError(message: String) {
            if (onManualCommandStarted != null && currentChatId != null) uiStateDelegate.showChatNotice(currentChatId, message)
            else uiStateDelegate.showErrorMessage(message)
        }
        var waited = false
        var ownRun: WholeSummaryRun? = null
        try {
            fun showWaiting() {
                if (!waited && currentChatId != null) {
                    // Shown as compressing while it waits, so the chat does not look finished.
                    messageProcessingDelegate.setSuppressIdleCompletedStateForChat(currentChatId, true)
                    messageProcessingDelegate.setInputProcessingStateForChat(
                        currentChatId,
                        InputProcessingState.Summarizing(context.getString(R.string.chat_compressing_history))
                    )
                }
                waited = true
            }
            while (true) {
                // The other window summarizing this chat: a turn stopped for its summary waits for it
                // and then goes on; anything else is turned away.
                if (currentChatId != null && wholeSummariesRunning.containsKey(currentChatId)) {
                    if (!queueBehindOtherChat) {
                        AppLogger.d(TAG, "这个聊天已在另一处总结，忽略本次请求")
                        return false
                    }
                    showWaiting()
                    // Then it writes its own, which tells the turn to go on (the other window's does not).
                    while (wholeSummariesRunning.containsKey(currentChatId)) delay(300)
                }
                while (!_isSummarizing.compareAndSet(false, true)) {
                    if (!queueBehindOtherChat || _summarizingChatId.value == currentChatId) {
                        AppLogger.d(TAG, "已在总结中，忽略本次请求")
                        return false
                    }
                    showWaiting()
                    _isSummarizing.first { !it }
                }
                // One whole summary of a chat at a time, also across windows; taken before any state shows it.
                if (currentChatId == null) break
                ownRun = beginWholeSummary(currentChatId)
                if (ownRun != null) break
                _isSummarizing.value = false
                if (!queueBehindOtherChat) {
                    AppLogger.d(TAG, "这个聊天已在另一处总结，忽略本次请求")
                    return false
                }
            }
        } catch (e: CancellationException) {
            if (waited && currentChatId != null) {
                // Only what is still its own: a newer waiting summary or a summary now running on the
                // chat keeps the flag; a new turn keeps the state it shows.
                val self = kotlinx.coroutines.currentCoroutineContext()[Job]
                if (queuedSummaries[currentChatId] === self && !isSummarizingChat(currentChatId)) {
                    messageProcessingDelegate.setSuppressIdleCompletedStateForChat(currentChatId, false)
                    if (messageProcessingDelegate.inputProcessingStateByChatId.value[currentChatId] is InputProcessingState.Summarizing &&
                        !messageProcessingDelegate.isChatLoading(currentChatId)
                    ) {
                        messageProcessingDelegate.setInputProcessingStateForChat(currentChatId, InputProcessingState.Idle)
                    }
                }
            }
            throw e
        }
        _summarizingChatId.value = currentChatId
        if (queueBehindOtherChat || onManualCommandStarted != null) {
            summaryJob = kotlinx.coroutines.currentCoroutineContext()[Job]
        }
        if (onManualCommandStarted != null && currentChatId != null) {
            val owner = requireNotNull(summaryJob)
            manualCompactRun = InputProcessingState.ManualCompaction(currentChatId) { owner.cancel() }
        }
        if (currentChatId != null) {
            messageProcessingDelegate.setSuppressIdleCompletedStateForChat(currentChatId, true)
            messageProcessingDelegate.setInputProcessingStateForChat(
                currentChatId,
                InputProcessingState.Summarizing(context.getString(R.string.chat_compressing_history), manualCompactRun)
            )
        }
        val lastRoute = currentChatId?.let(lastSendRoutes::get)
        // The turn that continues after the summary works out its model again (a quick switch made
        // meanwhile counts); only a model the caller fixed is carried over as such.
        val continuationModelConfigIdOverride = chatModelConfigIdOverride
        val continuationModelIndexOverride = chatModelIndexOverride
        val effectiveMemorySpaceIdOverride =
            memorySpaceIdOverride
                ?: lastRoute?.memorySpaceId
                // A role card that cannot be read now leaves the memory as it is; the summary goes on.
                ?: roleCardIdOverride?.let { runCatching { resolveRoleCardMemoryProfileOverride(it) }.getOrNull() }
        val effectiveIsGroupChat = isGroupChat || isGroupChatSession(currentChatId)

        var summarySuccess = false
        var commandSummarySaved = false
        try {
            if (onManualCommandStarted != null && currentChatId != null) {
                onManualCommandStarted()
                uiStateDelegate.showChatNotice(currentChatId, context.getString(R.string.chat_manual_compact_started))
            }
            // Looked up inside the try, so a failed or cancelled lookup still releases the summary lock.
            val effectiveChatModel =
                if (chatModelConfigIdOverride != null) Pair(chatModelConfigIdOverride, chatModelIndexOverride)
                else currentChatId?.let { lastRouteModel(it, lastRoute) }
            val effectiveChatModelConfigIdOverride = effectiveChatModel?.first
            val service = getEnhancedAiService()
            if (service == null) {
                showSummaryError(context.getString(R.string.chat_ai_service_unavailable_summarize))
                return false
            }
            // The command can use the same background summary as a send, with its original anchors.
            val useHeldSummary = onManualCommandStarted != null && !effectiveIsGroupChat
            if (!useHeldSummary) discardHeldSummary(currentChatId)

            val currentMessages =
                currentChatId?.let { id ->
                    // Read where no other summary is being saved (in either core), and after it moves
                    // the chat on: one saved before is in what this one summarizes, and one not saved
                    // yet no longer is.
                    summarySaveLock(id).withLock {
                        synchronized(summaryHandoffLock) { bumpSummaryGeneration(id) }
                        chatHistoryDelegate.getRuntimeChatHistory(id)
                    }
                }.orEmpty()
            if (onManualCommandStarted != null && currentChatId != null) {
                // Retained rows can be edited in place, so timestamps alone cannot mark them unchanged.
                val tail = currentMessages.asReversed().asSequence().takeWhile { it.sender != "summary" }
                if (tail.none { it.sender == "user" || it.sender == "ai" }) {
                    uiStateDelegate.showChatNotice(currentChatId, context.getString(R.string.chat_no_messages_to_summarize))
                    return false
                }
            }
            if (currentMessages.isEmpty()) {
                AppLogger.d(TAG, "历史记录为空，无需总结")
                return false
            }
            val contextSettings = resolveChatContextSettingsForRequest(effectiveChatModelConfigIdOverride,
                currentChatId!!, effectiveChatModel?.second)
            val ceiling = compactionCeiling(contextSettings.effectiveContextLength, contextSettings.summaryTokenThreshold.toDouble())
            val summaryConfig = readSummaryConfig(currentChatId)
            val precomputed = if (useHeldSummary) withContext(Dispatchers.Default) {
                val held = takeHeldSummary(currentChatId, currentMessages, summaryConfig, ceiling, 0)
                if (held == null) {
                    discardHeldSummary(currentChatId)
                    null
                } else awaitHeldSummary(held.job)?.let { it to held.insertAt }
            } else null
            // The newest conversation stays word for word after the summary.
            // An unfinished blank reply may be deleted and cannot anchor a freshly written summary.
            val anchors = if (precomputed != null) currentMessages else currentMessages.filterNot {
                it.sender == "ai" && it.completedAt <= 0L && it.content.isBlank()
            }
            val insertPosition = precomputed?.second ?:
                ContextCompaction.summaryPosition(anchors, ContextCompaction.keepTokens(ceiling))
            val beforeTimestamp =
                anchors.getOrNull(insertPosition - 1)?.timestamp
            val afterTimestamp =
                anchors.getOrNull(insertPosition)?.timestamp
            val summaryMessage = precomputed?.first ?: withContext(
                if (onManualCommandStarted != null) IsolatedSummary(background = false) else kotlin.coroutines.EmptyCoroutineContext
            ) {
                writeSummary(
                    service = service,
                    messages = currentMessages,
                    chatId = currentChatId,
                    autoContinue = autoContinue,
                    isGroupChat = effectiveIsGroupChat,
                    summaryConfig = summaryConfig,
                )
            }

            if (summaryMessage != null) {
                val commandJob = if (onManualCommandStarted != null) coroutineContext[Job] else null
                // Once admitted under the history lock, finish the save even if Stop arrives.
                val saveContext = if (commandJob != null) kotlinx.coroutines.NonCancellable else kotlin.coroutines.EmptyCoroutineContext
                val saved = withContext(saveContext) {
                    chatHistoryDelegate.addSummaryMessage(
                        summaryMessage = summaryMessage.withRunningChildren(currentChatId),
                        beforeTimestamp = beforeTimestamp,
                        afterTimestamp = afterTimestamp,
                        chatIdOverride = currentChatId,
                        stillWanted = commandJob?.let { job -> { job.isActive } },
                    ).also { commandSummarySaved = it && commandJob != null }
                }
                coroutineContext.ensureActive()
                check(saved) { "Conversation changed before compaction could be saved" }

                // Only a model the caller fixed is passed on; otherwise the refresh looks the chat's
                // model up again, so a quick-switch model deleted while summarizing falls back.
                refreshStableContextWindow(
                    chatId = currentChatId,
                    roleCardId = roleCardIdOverride,
                    groupOrchestrationMode = isGroupOrchestrationTurn,
                    groupParticipantNamesText = groupParticipantNamesText,
                    chatModelConfigIdOverride = chatModelConfigIdOverride,
                    chatModelIndexOverride = chatModelIndexOverride,
                    memorySpaceIdOverride = effectiveMemorySpaceIdOverride
                )
                summarySuccess = true
            } else {
                AppLogger.w(TAG, "总结失败或无需总结")
                showSummaryError(context.getString(R.string.chat_summarize_failed_no_valid_summary))
            }
        } catch (e: CancellationException) {
            // 总结被取消，这是正常流程
            AppLogger.d(TAG, "总结操作被取消")
            if (onManualCommandStarted != null && currentChatId != null) {
                val result = if (commandSummarySaved) R.string.chat_manual_compact_done else R.string.chat_manual_compact_cancelled
                uiStateDelegate.showChatNotice(currentChatId, context.getString(result))
            }
            throw e // 重新抛出取消异常，让协程正确取消
        } catch (e: Exception) {
            AppLogger.e(TAG, "生成总结时出错: ${e.message}", e)
            if (commandSummarySaved && currentChatId != null) {
                uiStateDelegate.showChatNotice(currentChatId, context.getString(R.string.chat_manual_compact_done))
            } else showSummaryError(context.getString(R.string.chat_summarize_generation_failed, e.message.orEmpty()))
        } finally {
            if (onManualCommandStarted != null) {
                manualCompactRun = null
                if (summaryJob === kotlinx.coroutines.currentCoroutineContext()[Job]) summaryJob = null
            }
            ownRun?.let { run -> currentChatId?.let { endWholeSummary(it, run) } }
            _isSummarizing.value = false
            if (_summarizingChatId.value == currentChatId) {
                _summarizingChatId.value = null
            }
            val wasSummarizing =
                currentChatId != null &&
                    messageProcessingDelegate.inputProcessingStateByChatId.value[currentChatId] is InputProcessingState.Summarizing

            // 刷新聚合加载状态；这里只更新派生值，不会直接解除当前 chat 的加载锁
            messageProcessingDelegate.refreshGlobalLoadingState()

            if (summarySuccess) {
                if (autoContinue) {
                    if (currentChatId != null) {
                        val continuationPromptType = promptFunctionType ?: lastRoute?.promptFunctionType ?: PromptFunctionType.CHAT
                        if (messageProcessingDelegate.isChatLoading(currentChatId)) {
                            AppLogger.d(TAG, "总结成功，但上一轮仍在处理中，转为排队自动续聊...")
                            queuePendingAutoContinuation(
                                chatId = currentChatId,
                                promptFunctionType = continuationPromptType,
                                chatModelConfigIdOverride = continuationModelConfigIdOverride,
                                chatModelIndexOverride = continuationModelIndexOverride,
                                memorySpaceIdOverride = effectiveMemorySpaceIdOverride,
                                roleCardIdOverride = roleCardIdOverride,
                                isGroupOrchestrationTurn = isGroupOrchestrationTurn,
                                groupParticipantNamesText = groupParticipantNamesText
                            )
                        } else {
                            messageProcessingDelegate.setSuppressIdleCompletedStateForChat(currentChatId, false)
                            AppLogger.d(TAG, "总结成功，自动继续对话...")
                            sendMessageInternal(
                                promptFunctionType = continuationPromptType,
                                isContinuation = true,
                                isAutoContinuation = true,
                                roleCardIdOverride = roleCardIdOverride,
                                chatIdOverride = currentChatId,
                                chatModelConfigIdOverride = continuationModelConfigIdOverride,
                                chatModelIndexOverride = continuationModelIndexOverride,
                                memorySpaceIdOverride = effectiveMemorySpaceIdOverride,
                                isGroupOrchestrationTurn = isGroupOrchestrationTurn,
                                groupParticipantNamesText = groupParticipantNamesText
                            )
                            if (!messageProcessingDelegate.isChatLoading(currentChatId)) {
                                AppLogger.w(TAG, "自动续聊未能启动，恢复Idle: chatId=$currentChatId")
                                restoreIdleIfCurrentlySummarizing(currentChatId)
                            }
                        }
                    }
                } else if (wasSummarizing) {
                    // 总结成功且不自动续写时，主动恢复到Idle
                    if (currentChatId != null) {
                        messageProcessingDelegate.setSuppressIdleCompletedStateForChat(currentChatId, false)
                        messageProcessingDelegate.setInputProcessingStateForChat(currentChatId, InputProcessingState.Idle)
                    }
                }
            } else if (wasSummarizing) {
                // 总结未成功时也恢复到Idle，避免卡在Summarizing状态
                if (currentChatId != null) {
                    messageProcessingDelegate.setSuppressIdleCompletedStateForChat(currentChatId, false)
                    messageProcessingDelegate.setInputProcessingStateForChat(currentChatId, InputProcessingState.Idle)
                }
            } else if (currentChatId != null) {
                messageProcessingDelegate.setSuppressIdleCompletedStateForChat(currentChatId, false)
            }
        }
        return summarySuccess
    }

    fun setUiBridge(uiBridge: ChatServiceUiBridge) {
        this.uiBridge = uiBridge
        if (uiBridge !== com.ai.assistance.operit.services.EmptyChatServiceUiBridge) {
            // Messages that were waiting for a summary when the app last closed go back to the input box.
            coroutineScope.launch(Dispatchers.Main.immediate) {
                val saved = withContext(Dispatchers.IO) { HeldSendStore.claimAll(context) }
                saved.forEach { held ->
                    val attachments = held.attachments.filter {
                        it.content.isNotEmpty() || java.io.File(it.filePath).exists()
                    }
                    restoreHeldComposer(held.chatId, held.text, attachments, held.reply)
                }
            }
        }
    }

    /** 从当前聊天绑定的模型配置中读取总结配置。 */
    suspend fun readSummaryConfig(chatId: String? = chatHistoryDelegate.currentChatId.value): ConversationSummaryConfig {
        return try {
            val service = chatId?.let { EnhancedAIService.getChatInstance(context, it) }
                ?: EnhancedAIService.getInstance(context)
            val config = service.getModelConfigForFunction(FunctionType.CHAT)
            ConversationSummaryConfig(
                globalRules = config.summaryCustomRules.takeIf { it.isNotBlank() },
                sectionOverrides = config.summarySectionOverrides,
                dialogueReviewEnabled = config.enableSummaryDialogueReview,
                dialogueReviewTitle = config.summaryDialogueReviewTitle
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            AppLogger.w(TAG, "读取总结配置失败", e)
            ConversationSummaryConfig()
        }
    }
}

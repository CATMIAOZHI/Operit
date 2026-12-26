package com.ai.assistance.operit.api.chat

import android.content.Context
import com.ai.assistance.operit.core.chat.hooks.ChatRuntimeHookContext
import com.ai.assistance.operit.core.chat.hooks.ChatRuntimeHookEvent
import com.ai.assistance.operit.core.chat.hooks.ChatRuntimeHookRegistry
import com.ai.assistance.operit.data.model.InputProcessingState
import com.ai.assistance.operit.services.ChatServiceCore
import com.ai.assistance.operit.services.core.ChatSelectionMode
import com.ai.assistance.operit.util.AppLogger
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch

class ChatRuntimeHolder private constructor(context: Context) {
    private val appContext = context.applicationContext
    private val runtimeScope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val mainCore = ChatServiceCore(appContext, runtimeScope, selectionMode = ChatSelectionMode.FOLLOW_GLOBAL)
    private val _floatingCore = MutableStateFlow<ChatServiceCore?>(null)
    val floatingCore = _floatingCore.asStateFlow()
    private val pendingSync = ConcurrentHashMap<ChatRuntimeSlot, PendingSync>()
    private val _activeConversationCount = MutableStateFlow(0)
    val activeConversationCount: StateFlow<Int> = _activeConversationCount.asStateFlow()
    private val _currentSessionToolCount = MutableStateFlow(0)
    val currentSessionToolCount: StateFlow<Int> = _currentSessionToolCount.asStateFlow()

    init {
        observeStats()
        observeRuntimeHooks(ChatRuntimeSlot.MAIN, mainCore)
    }

    @Synchronized
    fun getCore(slot: ChatRuntimeSlot): ChatServiceCore {
        getExistingCore(slot)?.let { return it }
        val core = ChatServiceCore(appContext, runtimeScope, selectionMode = ChatSelectionMode.LOCAL_ONLY)
        _floatingCore.value = core
        setupCrossSessionSync()
        observeRuntimeHooks(slot, core)
        return core
    }

    fun getExistingCore(slot: ChatRuntimeSlot): ChatServiceCore? =
        if (slot == ChatRuntimeSlot.MAIN) mainCore else floatingCore.value

    fun streamingChatIdsNow(): Set<String> =
        mainCore.activeStreamingChatIds.value + floatingCore.value?.activeStreamingChatIds?.value.orEmpty()

    /** The chats with a turn going on, in the app or the floating window. */
    val streamingChatIds: Flow<Set<String>> get() =
        combine(mainCore.activeStreamingChatIds, observeFloating(emptySet()) { it.activeStreamingChatIds }) { main, floating ->
            main + floating
        }.distinctUntilChanged()

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    fun <T> observeFloating(empty: T, select: (ChatServiceCore) -> Flow<T>): Flow<T> =
        floatingCore.flatMapLatest { core -> core?.let(select) ?: flowOf(empty) }

    fun isQuiet(chatId: String): Boolean {
        // Also not while a summary of it waits for its turn: a new turn would cancel that summary and
        // the reply meant to go on after it. Those waits end on their own (a timeout or the summary).
        fun quiet(core: ChatServiceCore) = chatId !in core.activeStreamingChatIds.value &&
            !core.isSummarizingChat(chatId) && !core.hasQueuedSummaryWork(chatId)
        return quiet(mainCore) && floatingCore.value?.let(::quiet) != false
    }

    fun quietFlow(chatId: String): Flow<Boolean> {
        fun quiet(core: ChatServiceCore) = combine(core.activeStreamingChatIds, core.summarizingChatFlow(chatId)) {
            active, summarizing -> chatId !in active && !summarizing
        }
        return combine(quiet(mainCore), observeFloating(true, ::quiet)) { main, floating -> main && floating }
    }

    /** How many turns ran to their end in [chatId] since the app started; one that was stopped does not count. */
    fun completedTurns(chatId: String): Long = listOfNotNull(mainCore, floatingCore.value)
        .sumOf { it.getMessageProcessingDelegate().getTurnCompleteCounter(chatId) }

    private fun observeStats() {
        runtimeScope.launch {
            combine(
                mainCore.activeStreamingChatIds,
                observeFloating(emptySet()) { it.activeStreamingChatIds }
            ) { mainActiveChatIds, floatingActiveChatIds ->
                (mainActiveChatIds + floatingActiveChatIds).size
            }.collect { count ->
                _activeConversationCount.value = count
            }
        }

        runtimeScope.launch {
            combine(
                mainCore.activeStreamingChatIds,
                mainCore.currentTurnToolInvocationCountByChatId,
                observeFloating(emptySet()) { it.activeStreamingChatIds },
                observeFloating(emptyMap()) { it.currentTurnToolInvocationCountByChatId }
            ) { mainActiveChatIds, mainCounts, floatingActiveChatIds, floatingCounts ->
                countCurrentTurnToolsForActiveChats(mainActiveChatIds, mainCounts) +
                    countCurrentTurnToolsForActiveChats(floatingActiveChatIds, floatingCounts)
            }.collect { count ->
                _currentSessionToolCount.value = count
            }
        }
    }

    private data class RuntimeHookObservation(
        val stateByChatId: Map<String, InputProcessingState>,
        val activeChatIds: Set<String>,
        val toolInvocationCountByChatId: Map<String, Int>
    )

    private fun observeRuntimeHooks(slot: ChatRuntimeSlot, core: ChatServiceCore) {
        val previousStates = mutableMapOf<String, InputProcessingState>()
        runtimeScope.launch {
            combine(
                core.inputProcessingStateByChatId,
                core.activeStreamingChatIds,
                core.currentTurnToolInvocationCountByChatId
            ) { states, active, counts -> RuntimeHookObservation(states, active, counts) }.collect { observation ->
                observation.stateByChatId.forEach { (chatId, state) ->
                    if (chatId == DEFAULT_CHAT_KEY || previousStates.put(chatId, state) == state) return@forEach
                    ChatRuntimeHookRegistry.dispatchAsync(
                        event = ChatRuntimeHookEvent.STATE_CHANGED,
                        context = ChatRuntimeHookContext(
                            context = appContext,
                            chatId = chatId,
                            slot = slot,
                            state = state,
                            activeChatIds = observation.activeChatIds,
                            currentTurnToolInvocationCount = observation.toolInvocationCountByChatId[chatId] ?: 0,
                            activeConversationCount = activeConversationCount.value,
                            currentSessionToolCount = currentSessionToolCount.value
                        )
                    )
                }
                previousStates.keys.retainAll(observation.stateByChatId.keys)
            }
        }
    }

    private fun countCurrentTurnToolsForActiveChats(
        activeChatIds: Set<String>,
        countMap: Map<String, Int>
    ): Int {
        return activeChatIds.sumOf { chatId -> countMap[chatId] ?: 0 }
    }

    private fun setupCrossSessionSync() {
        registerChatSelectionSync(
            sourceSlot = ChatRuntimeSlot.MAIN,
            targetSlot = ChatRuntimeSlot.FLOATING
        )
        registerTurnSync(
            sourceSlot = ChatRuntimeSlot.MAIN,
            targetSlot = ChatRuntimeSlot.FLOATING
        )
        registerTurnSync(
            sourceSlot = ChatRuntimeSlot.FLOATING,
            targetSlot = ChatRuntimeSlot.MAIN
        )
    }

    private fun registerTurnSync(
        sourceSlot: ChatRuntimeSlot,
        targetSlot: ChatRuntimeSlot
    ) {
        val sourceCore = getCore(sourceSlot)
        val targetCore = getCore(targetSlot)

        sourceCore.setAdditionalOnTurnComplete { chatId, inputTokens, outputTokens, windowSize ->
            if (chatId.isNullOrBlank()) {
                return@setAdditionalOnTurnComplete
            }
            if (targetCore.currentChatId.value != chatId) {
                return@setAdditionalOnTurnComplete
            }

            runtimeScope.launch {
                try {
                    targetCore.reloadChatMessagesSmart(chatId)
                    targetCore.getTokenStatisticsDelegate()
                        .setTokenCounts(chatId, inputTokens, outputTokens, windowSize)
                    AppLogger.d(
                        TAG,
                        "跨 Session smart 同步完成: $sourceSlot -> $targetSlot, chatId=$chatId, input=$inputTokens, output=$outputTokens, window=$windowSize"
                    )
                } catch (e: Exception) {
                    AppLogger.e(
                        TAG,
                        "跨 Session smart 同步失败: $sourceSlot -> $targetSlot, chatId=$chatId",
                        e
                    )
                }
            }
        }
    }

    fun syncMainChatSelectionToFloating(chatId: String) {
        if (chatId.isBlank()) return
        syncChatSelection(
            sourceSlot = ChatRuntimeSlot.MAIN,
            targetSlot = ChatRuntimeSlot.FLOATING,
            chatId = chatId
        )
    }

    private fun registerChatSelectionSync(
        sourceSlot: ChatRuntimeSlot,
        targetSlot: ChatRuntimeSlot
    ) {
        val sourceCore = getCore(sourceSlot)

        runtimeScope.launch {
            combine(sourceCore.currentChatId, sourceCore.getChatHistoryDelegate().initialSelectionResolved) { id, resolved ->
                id to resolved
            }.collect { (chatId, resolved) ->
                if (!chatId.isNullOrBlank()) syncChatSelection(sourceSlot, targetSlot, chatId)
                else if (resolved) getExistingCore(targetSlot)?.getChatHistoryDelegate()?.confirmInitialSelection()
            }
        }
    }

    /**
     * Per target slot, a sync still on its way: the chat it asked for and the chat the target showed
     * then. A main chat switch is synced both directly and by watching the main chat; while the first
     * request is on its way the target shows its old chat, and the second must not load it again.
     * It is forgotten as soon as the target moves, or after a while if the switch never lands.
     */
    private class PendingSync(val chatId: String, val shown: String?)

    private fun syncChatSelection(
        sourceSlot: ChatRuntimeSlot,
        targetSlot: ChatRuntimeSlot,
        chatId: String
    ) {
        val targetCore = getExistingCore(targetSlot) ?: return
        val shown = targetCore.currentChatId.value
        if (shown == chatId) {
            return
        }
        // Asked already and the target has not moved since: that request is still on its way.
        val pending = pendingSync[targetSlot]
        if (pending != null && pending.chatId == chatId && pending.shown == shown) {
            return
        }
        val token = PendingSync(chatId, shown)
        pendingSync[targetSlot] = token
        runtimeScope.launch {
            kotlinx.coroutines.withTimeoutOrNull(PENDING_SYNC_TIMEOUT_MS) {
                targetCore.currentChatId.first { it != shown }
            }
            pendingSync.remove(targetSlot, token)
        }

        try {
            targetCore.switchChatLocal(chatId)
            AppLogger.d(
                TAG,
                "跨 Session 当前聊天同步: $sourceSlot -> $targetSlot, chatId=$chatId"
            )
        } catch (e: Exception) {
            pendingSync.remove(targetSlot, token)
            AppLogger.e(
                TAG,
                "跨 Session 当前聊天同步失败: $sourceSlot -> $targetSlot, chatId=$chatId",
                e
            )
        }
    }

    companion object {
        private const val TAG = "ChatRuntimeHolder"
        private const val PENDING_SYNC_TIMEOUT_MS = 10_000L
        private const val DEFAULT_CHAT_KEY = "__DEFAULT_CHAT__"

        @Volatile
        private var instance: ChatRuntimeHolder? = null

        fun getInstance(context: Context): ChatRuntimeHolder {
            return instance ?: synchronized(this) {
                instance ?: ChatRuntimeHolder(context.applicationContext).also {
                    instance = it
                }
            }
        }
    }
}

package com.ai.assistance.operit.services.core

import android.content.Context
import com.ai.assistance.operit.util.AppLogger
import com.ai.assistance.operit.R
import com.ai.assistance.operit.api.chat.EnhancedAIService
import com.ai.assistance.operit.data.model.ChatHistory
import com.ai.assistance.operit.data.model.ChatFolderEntity
import com.ai.assistance.operit.data.model.ChatMessage
import com.ai.assistance.operit.data.model.ChatMessageLocatorPreview
import com.ai.assistance.operit.data.model.WorkspaceRenameResult
import com.ai.assistance.operit.data.repository.ChatHistoryManager
import java.time.LocalDateTime
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import com.ai.assistance.operit.data.preferences.CharacterCardManager
import com.ai.assistance.operit.data.preferences.ActivePromptManager
import com.ai.assistance.operit.data.model.ActivePrompt
import com.ai.assistance.operit.data.model.ChatMessageTimestampAllocator
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.coroutines.CancellationException

/** 委托类，负责管理聊天历史相关功能 */
class ChatHistoryDelegate(
        private val context: Context,
        private val coroutineScope: CoroutineScope,
        private val selectionMode: ChatSelectionMode = ChatSelectionMode.FOLLOW_GLOBAL,
        private val onTokenStatisticsLoaded: (chatId: String, inputTokens: Int, outputTokens: Int, windowSize: Int) -> Unit,
        private val getEnhancedAiService: () -> EnhancedAIService?,
        private val ensureAiServiceAvailable: () -> Unit = {}, // 确保AI服务可用的回调
        private val getChatStatistics: () -> Triple<Long, Long, Long> = { Triple(0L, 0L, 0L) }, // 获取（输入token, 输出token, 窗口大小）
        private val onScrollToBottom: () -> Unit = {}, // 滚动到底部事件回调
        private val onStableHistoryLoaded: suspend (String) -> Unit = {},
) {
    companion object {
        private const val TAG = "ChatHistoryDelegate"
        private const val DISPLAY_WINDOW_QUERY_BATCH_SIZE = 80
        // This constant is now in AIMessageManager
        // private const val SUMMARY_CHUNK_SIZE = 8

        private fun Long.toPersistedTokenCount(): Int = coerceIn(0L, Int.MAX_VALUE.toLong()).toInt()
    }

    private val chatHistoryManager = ChatHistoryManager.getInstance(context)
    private val characterCardManager = CharacterCardManager.getInstance(context) // 新增
    private val activePromptManager = ActivePromptManager.getInstance(context)
    private val isInitialized = AtomicBoolean(false)
    private val historyUpdateMutex = Mutex()
    private val transcriptProcessMutex = Mutex()
    private val allowAddMessage = AtomicBoolean(true) // 控制是否允许添加消息，切换对话时设为false
    private var beforeDestructiveHistoryMutation: (suspend (String) -> Unit)? = null
    private var afterDestructiveHistoryMutation: (suspend (String) -> Unit)? = null

    // This is no longer needed here as summary logic is moved.
    // private val apiPreferences = ApiPreferences(context)

    // State flows
    private val _chatHistory = MutableStateFlow<List<ChatMessage>>(emptyList())
    val chatHistory: StateFlow<List<ChatMessage>> = _chatHistory.asStateFlow()
    private val _displayedChatId = MutableStateFlow<String?>(null)
    val displayedChatId: StateFlow<String?> = _displayedChatId.asStateFlow()
    private val currentChatWindow = CurrentChatWindowController()
    val hasOlderDisplayHistory: StateFlow<Boolean> = currentChatWindow.hasOlderDisplayHistory
    val hasNewerDisplayHistory: StateFlow<Boolean> = currentChatWindow.hasNewerDisplayHistory
    val isLoadingDisplayWindow: StateFlow<Boolean> = currentChatWindow.isLoadingDisplayWindow
    private val latestDisplayPageCountByChatId = mutableMapOf<String, Int>()
    private val displayBoundsByChatId = mutableMapOf<String, Pair<Long, Long>>()
    private val displayTimestampsByChatId = LinkedHashMap<String, List<Long>>()
    private val _processMetadata =
        MutableStateFlow<List<com.ai.assistance.operit.data.model.ChatMessageProcessMetadata>>(emptyList())
    val processMetadata = _processMetadata.asStateFlow()

    fun setBeforeDestructiveHistoryMutation(handler: suspend (String) -> Unit) {
        beforeDestructiveHistoryMutation = handler
    }

    fun setAfterDestructiveHistoryMutation(handler: suspend (String) -> Unit) {
        afterDestructiveHistoryMutation = handler
    }

    private suspend fun prepareChatForDestructiveMutation(chatId: String) {
        if (_currentChatId.value == chatId) currentChatWindow.invalidateLoads()
        beforeDestructiveHistoryMutation?.invoke(chatId)
    }

    private suspend fun finishDestructiveHistoryMutation(chatId: String) {
        afterDestructiveHistoryMutation?.invoke(chatId)
    }

    private fun clearCurrentChatHistoryInMemory() {
        _chatHistory.value = emptyList()
        _displayedChatId.value = null
        _processMetadata.value = emptyList()
        structureMemo = null
        currentChatWindow.reset()
    }

    private fun setCurrentChatMessagesInMemory(
        messages: List<ChatMessage>,
        hasOlderPersistedHistory: Boolean? = null,
        hasNewerPersistedHistory: Boolean? = null,
    ) {
        currentChatWindow.applyMessages(
            messages = messages,
            chatHistoryFlow = _chatHistory,
            hasOlderPersistedHistory = hasOlderPersistedHistory,
            hasNewerPersistedHistory = hasNewerPersistedHistory,
        )
        val chatId = _currentChatId.value
        if (chatId != null && _displayedChatId.value == chatId) {
            rememberDisplayBounds(chatId, messages)
        }
    }

    private fun rememberDisplayBounds(chatId: String, messages: List<ChatMessage>) {
        val logical = topLevelMessages(messages)
        val first = logical.firstOrNull()?.timestamp
        val last = logical.lastOrNull()?.timestamp
        if (first != null && last != null) {
            displayBoundsByChatId[chatId] = first to last
            displayTimestampsByChatId.remove(chatId)
            displayTimestampsByChatId[chatId] = messages.map { it.timestamp }
            if (displayTimestampsByChatId.size > 100) {
                val oldest = displayTimestampsByChatId.keys.first()
                displayTimestampsByChatId.remove(oldest)
                displayBoundsByChatId.remove(oldest)
            }
        } else {
            displayBoundsByChatId.remove(chatId)
            displayTimestampsByChatId.remove(chatId)
        }
    }

    private fun topLevelMessages(messages: List<ChatMessage>): List<ChatMessage> {
        val structure = currentStructure()
        return messages.filter { message ->
            structure.turnByTimestamp[message.timestamp]?.let {
                it.finalTimestamp == message.timestamp
            } ?: true
        }
    }

    private fun retainLoadedProcessBodies(logical: List<ChatMessage>): List<ChatMessage> {
        val loaded = _chatHistory.value
        val retained = currentStructure().retainedTimestamps(
            logical.mapTo(hashSetOf()) { it.timestamp }, loaded.map { it.timestamp })
        return (logical + loaded.filter { it.timestamp in retained })
            .distinctBy { it.timestamp }.sortedBy { it.timestamp }
    }

    /**
     * The structure of the metadata now shown. Built once per metadata snapshot: the window is
     * updated on every new message.
     */
    @Volatile private var structureMemo: Pair<List<com.ai.assistance.operit.data.model.ChatMessageProcessMetadata>, TranscriptStructure>? = null

    private fun currentStructure(): TranscriptStructure {
        val metadata = _processMetadata.value
        structureMemo?.let { (of, structure) -> if (of === metadata) return structure }
        return TranscriptStructure(metadata).also { structureMemo = metadata to it }
    }

    /** Pages read for the window, with the metadata they were picked from. */
    private class TranscriptPages(val messages: List<ChatMessage>, val known: KnownMetadata)

    /**
     * The part of the conversation's metadata around what is shown, cut where no reply process is
     * split (see [readMetadataSlice]), with the store's message-write count from just before. A
     * load reuses it for the window it picked instead of reading it a second time.
     */
    private class KnownMetadata(val slice: MetadataSlice, val writes: Long) {
        val metadata get() = slice.rows
    }

    /** The metadata holding [low]..[high] (null [high]: to the newest row); see [readMetadataSlice]. */
    private suspend fun readMetadata(
        chatId: String,
        low: Long?,
        high: Long?,
        wantOlder: (MetadataSlice) -> Boolean = { false },
        wantNewer: (MetadataSlice) -> Boolean = { false },
    ): KnownMetadata {
        val writes = chatHistoryManager.messageWriteCount()
        val slice = readMetadataSlice(
            before = { time, limit -> chatHistoryManager.loadChatMessageProcessMetadataBefore(chatId, time, limit) },
            after = { time, limit -> chatHistoryManager.loadChatMessageProcessMetadataAfter(chatId, time, limit) },
            at = { time -> chatHistoryManager.loadChatMessageProcessMetadataBetween(chatId, time, time) },
            low = low, high = high, wantOlder = wantOlder, wantNewer = wantNewer,
        )
        return KnownMetadata(slice, writes)
    }

    /** The metadata holding every row of [messages]; the newest rows when there are none. */
    private suspend fun readMetadataCovering(chatId: String, messages: List<ChatMessage>): KnownMetadata =
        if (messages.isEmpty()) readMetadata(chatId, null, null)
        else readMetadata(chatId, messages.minOf { it.timestamp }, messages.maxOf { it.timestamp })

    private fun KnownMetadata.covers(messages: List<ChatMessage>): Boolean =
        messages.isEmpty() || slice.covers(messages.minOf { it.timestamp }, messages.maxOf { it.timestamp })

    /**
     * Whether [known] still describes [chatId]: no message was saved since it was read, and when it
     * reaches the newest message, that is still the newest (checked in the store itself, since a
     * save is reported to the write count a moment after it lands). Otherwise it is read again.
     */
    private suspend fun stillCurrent(chatId: String, known: KnownMetadata): Boolean {
        if (chatHistoryManager.messageWriteCount() != known.writes) return false
        if (!known.slice.atEnd) return true
        val newest = chatHistoryManager.newestMessageTimestamp(chatId)
        // Checked again after the lookup: a save reported while it ran counts too. Rows the window
        // holds are grouped by their own in-memory fields anyway (ResponseProcessMessages), so a
        // save not yet reported can only leave rows outside the window briefly out of date.
        return newest == known.metadata.lastOrNull()?.timestamp &&
            chatHistoryManager.messageWriteCount() == known.writes
    }

    private suspend fun refreshCurrentChatDisplayFlags(
        chatId: String,
        messages: List<ChatMessage> = _chatHistory.value,
    ) {
        val slice = readMetadataCovering(chatId, messages).slice
        val loadResult = withContext(Dispatchers.Default) { buildCurrentChatLoadResult(chatId, messages, slice) }
        setCurrentChatMessagesInMemory(
            messages = loadResult.messages,
            hasOlderPersistedHistory = loadResult.hasOlderPersistedHistory,
            hasNewerPersistedHistory = loadResult.hasNewerPersistedHistory,
        )
    }

    private suspend fun buildCurrentChatLoadResult(
        chatId: String,
        messages: List<ChatMessage>,
        slice: MetadataSlice,
        structure: TranscriptStructure = TranscriptStructure(slice.rows),
    ): CurrentChatWindowLoadResult {
        val topLevel = structure.topLevelRows.mapTo(hashSetOf()) { it.timestamp }
        val visible = messages.map { it.timestamp }.filter { it in topLevel }
        val displayStartTimestamp = visible.firstOrNull()
        val displayEndTimestamp = visible.lastOrNull()
        // Rows before or after the slice always include one shown on its own: a cut follows a
        // finished reply row and comes before the owner's own row.
        val hasOlderPersistedHistory =
            displayStartTimestamp != null &&
                (!slice.atStart || topLevel.any { it < displayStartTimestamp })
        val hasNewerPersistedHistory =
            displayEndTimestamp != null &&
                (!slice.atEnd || topLevel.any { it > displayEndTimestamp })
        return CurrentChatWindowLoadResult(
            messages = messages,
            hasOlderPersistedHistory = hasOlderPersistedHistory,
            hasNewerPersistedHistory = hasNewerPersistedHistory,
        )
    }

    private suspend fun applyCurrentChatDisplayWindow(
        chatId: String,
        messages: List<ChatMessage>,
        expectedMessages: List<ChatMessage>? = null,
        generation: Long = currentChatWindow.generation(),
        mergePage: Boolean = false,
        // The metadata the pages were picked from, when they were just read: it is not read a
        // second time for the same load.
        known: KnownMetadata? = null,
    ): List<ChatMessage>? {
        val shown = if (mergePage) messages + _chatHistory.value else messages
        val current = known?.takeIf { it.covers(shown) && stillCurrent(chatId, it) }
            ?: readMetadataCovering(chatId, shown)
        val metadata = current.metadata
        val structure = withContext(Dispatchers.Default) { TranscriptStructure(metadata) }
        val present = messages.mapTo(mutableSetOf()) { it.timestamp }
        val missingFinals = messages.mapNotNull { structure.turnByTimestamp[it.timestamp]?.finalTimestamp }
            .distinct().filterNot { it in present }
        val completeWindow = (messages + chatHistoryManager.loadChatMessagesByTimestamps(chatId, missingFinals))
            .sortedBy { it.timestamp }
        val loadResult = withContext(Dispatchers.Default) {
            buildCurrentChatLoadResult(chatId, completeWindow, current.slice, structure)
        }
        // Checked last, just before showing (nothing waits between it and the commit): a message
        // saved after the metadata reached the newest row is newer history the window lacks.
        val newestStored = if (current.slice.atEnd) chatHistoryManager.newestMessageTimestamp(chatId) else null
        if (_currentChatId.value != chatId || !currentChatWindow.isCurrent(generation)) return null
        val built = if (mergePage) {
            // Merge into the state at submission, not the snapshot taken before IO.
            val merged = mergeLoadedTranscriptMessages(_chatHistory.value, loadResult.messages)
            buildCurrentChatLoadResult(chatId, merged, current.slice, structure)
        } else loadResult
        // Both lists are in time order, so their last rows are their newest.
        val committed = if (newestStored != null && built.messages.isNotEmpty() &&
            newestStored > maxOf(built.messages.last().timestamp, metadata.lastOrNull()?.timestamp ?: Long.MIN_VALUE)
        ) {
            built.copy(hasNewerPersistedHistory = true)
        } else built
        if (!currentChatWindow.tryApplyLoadResult(
                committed, _chatHistory, generation, expectedMessages)) return null
        _processMetadata.value = metadata
        // Only when this very list was kept: an equal list leaves the older one (and its own
        // structure, if built) in place, and this structure must not hold the other list alive.
        if (_processMetadata.value === metadata) structureMemo = metadata to structure
        if (_currentChatId.value == chatId) {
            _displayedChatId.value = chatId
            rememberDisplayBounds(chatId, committed.messages)
        }
        if (loadResult.messages.isEmpty()) {
            latestDisplayPageCountByChatId.remove(chatId)
        } else if (!loadResult.hasNewerPersistedHistory && !committed.hasNewerPersistedHistory) {
            latestDisplayPageCountByChatId[chatId] =
                countDisplayPages(loadResult.messages).coerceIn(1, MAX_DISPLAY_PAGE_COUNT)
        }
        return committed.messages
    }

    private fun currentDisplayPageCount(): Int {
        return countDisplayPages(_chatHistory.value).coerceIn(1, MAX_DISPLAY_PAGE_COUNT)
    }

    private suspend fun collectNewestDisplayPages(
        chatId: String,
        pageCount: Int,
        endTimestampInclusive: Long? = null,
    ): TranscriptPages {
        return loadTranscriptPages(chatId, pageCount, upTo = endTimestampInclusive)
    }

    private suspend fun collectOlderDisplayPagesBefore(
        chatId: String,
        beforeTimestampExclusive: Long,
        pageCount: Int,
    ): TranscriptPages {
        return loadTranscriptPages(chatId, pageCount, before = beforeTimestampExclusive, keep = _chatHistory.value)
    }

    private suspend fun collectNewerDisplayPagesAfter(
        chatId: String,
        afterTimestampExclusive: Long,
        pageCount: Int,
    ): TranscriptPages {
        return loadTranscriptPages(chatId, pageCount, after = afterTimestampExclusive, keep = _chatHistory.value)
    }

    /**
     * [pageCount] display pages before [before], after [after], or up to [upTo] (else the newest),
     * with the reply rows an Orbit chat shows. Only the metadata around them is read, going further
     * only until there are enough pages; [keep] (the window they join) is read with it.
     */
    private suspend fun loadTranscriptPages(
        chatId: String,
        pageCount: Int,
        before: Long? = null,
        after: Long? = null,
        upTo: Long? = null,
        keep: List<ChatMessage> = emptyList(),
    ): TranscriptPages {
        fun candidatesOf(structure: TranscriptStructure) = structure.topLevelRows.filter {
            (before == null || it.timestamp < before) && (after == null || it.timestamp > after) &&
                (upTo == null || it.timestamp <= upTo)
        }.map { ChatMessage(timestamp = it.timestamp, sender = it.sender, content = "") }
        // Newer pages are counted forward from [after], so they are whole as soon as the page after
        // them starts, without reading on to the end of a long chat.
        fun enoughNewer(slice: MetadataSlice) =
            forwardDisplayPagesEnd(candidatesOf(TranscriptStructure(slice.rows)), pageCount) != null
        // Older pages, split back from [before], are whole once there are more than asked for.
        fun enoughOlder(slice: MetadataSlice) =
            splitDisplayPages(candidatesOf(TranscriptStructure(slice.rows))).size > pageCount
        val keepLow = keep.minOfOrNull { it.timestamp }
        val keepHigh = keep.maxOfOrNull { it.timestamp }
        val snapshot = if (after != null) {
            readMetadata(chatId, low = minOf(after, keepLow ?: after), high = maxOf(after, keepHigh ?: after),
                wantNewer = { !enoughNewer(it) })
        } else {
            val anchor = before ?: upTo
            val high = when {
                anchor == null -> null
                keepHigh != null -> maxOf(anchor, keepHigh)
                else -> anchor
            }
            readMetadata(chatId, low = anchor?.let { minOf(it, keepLow ?: it) }, high = high,
                wantOlder = { !enoughOlder(it) })
        }
        val structure = withContext(Dispatchers.Default) { TranscriptStructure(snapshot.metadata) }
        val timestamps = withContext(Dispatchers.Default) {
            val candidates = candidatesOf(structure)
            val page = if (after != null) {
                forwardDisplayPagesEnd(candidates, pageCount)?.let { candidates.subList(0, it) } ?: candidates
            } else takeNewestDisplayPages(candidates, pageCount)
            page.map { it.timestamp }
        }
        // An Orbit chat draws every row as something Orbit said, with no process to fold: what it
        // said (and the cards it sent) before the user spoke up mid-reply is a row of that reply's
        // process, so it comes along with the reply.
        val isOrbitChat = try {
            com.ai.assistance.operit.data.preferences.OrbitPreferences.getInstance(context).current().orbitForChat(chatId) != null
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (_: Exception) {
            false
        }
        val withProcess = if (!isOrbitChat) timestamps else {
            val finals = timestamps.toHashSet()
            timestamps + structure.turns.filter { it.finalTimestamp in finals }.flatMap { it.memberTimestamps }
        }
        return TranscriptPages(chatHistoryManager.loadChatMessagesByTimestamps(chatId, withProcess), snapshot)
    }

    suspend fun loadTranscriptProcess(key: Long) {
        if (!transcriptProcessMutex.tryLock()) return
        try {
        val chatId = _currentChatId.value ?: return
        val generation = currentChatWindow.generation()
        // The turn's final row is in the window, so the metadata around the window holds the turn.
        val structure = TranscriptStructure(readMetadataCovering(chatId, _chatHistory.value).metadata)
        val turn = structure.turns.firstOrNull { it.key == key } ?: return
        val present = _chatHistory.value.mapTo(hashSetOf()) { it.timestamp }
        if (turn.finalTimestamp !in present) return
        val missing = turn.memberTimestamps.filterNot { it in present }.take(32)
        if (missing.isEmpty()) return
        val loaded = chatHistoryManager.loadChatMessagesByTimestamps(chatId, missing)
        if (_currentChatId.value != chatId || !currentChatWindow.isCurrent(generation)) return
        if (_chatHistory.value.none { it.timestamp == turn.finalTimestamp }) return
        val current = _chatHistory.value
        val merged = (loaded + current).associateBy { it.timestamp }.values.sortedBy { it.timestamp }
        applyCurrentChatDisplayWindow(chatId, merged, expectedMessages = current, generation = generation)
        } finally {
            transcriptProcessMutex.unlock()
        }
    }

    private suspend fun loadLatestCurrentChatDisplayWindow(
        chatId: String,
        pageCount: Int = 1,
    ): List<ChatMessage> {
        val generation = currentChatWindow.generation()
        val pages = collectNewestDisplayPages(chatId, pageCount.coerceIn(1, MAX_DISPLAY_PAGE_COUNT))
        return applyCurrentChatDisplayWindow(
            chatId = chatId,
            messages = pages.messages,
            generation = generation,
            known = pages.known,
        ) ?: _chatHistory.value
    }

    private suspend fun reloadCurrentChatDisplayHistory(chatId: String): List<ChatMessage> {
        val generation = currentChatWindow.generation()
        while (_currentChatId.value == chatId && currentChatWindow.isCurrent(generation)) {
            val currentMessages = _chatHistory.value
            val hasNewer = currentChatWindow.hasPersistedNewerHistoryNow()
            // From the window's first row to its last, or on to the newest when it shows the newest.
            val known = currentMessages.takeIf { it.isNotEmpty() }?.let { shown ->
                readMetadata(chatId, shown.minOf { it.timestamp }, if (hasNewer) shown.maxOf { it.timestamp } else null)
            }
            val structure = TranscriptStructure(known?.metadata.orEmpty())
            val timestamps = retainedTranscriptReloadTimestamps(
                structure, currentMessages.map { it.timestamp }, hasNewer,
            )
            // Storage stays authoritative for edits/deletions. A concurrent page/process
            // load invalidates this snapshot; retry rather than discard newly opened rows.
            val reloaded = chatHistoryManager.loadChatMessagesByTimestamps(chatId, timestamps)
            val pages = if (reloaded.isEmpty()) collectNewestDisplayPages(chatId, 1) else null
            val committed = applyCurrentChatDisplayWindow(
                chatId, pages?.messages ?: reloaded, expectedMessages = currentMessages, generation = generation,
                known = pages?.known ?: known,
            )
            if (committed != null) return committed
        }
        return _chatHistory.value
    }

    private suspend fun runDestructiveHistoryMutation(
        chatId: String,
        mutation: suspend () -> Boolean
    ) {
        prepareChatForDestructiveMutation(chatId)
        val didMutate = historyUpdateMutex.withLock { mutation() }
        if (didMutate) {
            finishDestructiveHistoryMutation(chatId)
        }
    }

    private suspend fun runCurrentChatDestructiveHistoryMutation(
        mismatchMessage: String,
        mutation: suspend (String) -> Boolean
    ) {
        val chatIdSnapshot = _currentChatId.value ?: return
        prepareChatForDestructiveMutation(chatIdSnapshot)
        val didMutate =
            historyUpdateMutex.withLock {
                val currentChatId = _currentChatId.value
                if (currentChatId != chatIdSnapshot) {
                    AppLogger.w(
                        TAG,
                        "$mismatchMessage: expected=$chatIdSnapshot, actual=$currentChatId"
                    )
                    return@withLock false
                }
                mutation(chatIdSnapshot)
            }
        if (didMutate) {
            finishDestructiveHistoryMutation(chatIdSnapshot)
        }
    }

    suspend fun getChatHistory(chatId: String): List<ChatMessage> =
        chatHistoryManager.loadChatMessages(chatId)

    /** The newest [limit] messages of a chat, oldest first. */
    suspend fun getChatHistoryTail(chatId: String, limit: Int): List<ChatMessage> =
        chatHistoryManager.loadChatMessagesDesc(chatId, limit).asReversed()

    /** The messages stored at these exact times, oldest first. Errors are thrown. */
    suspend fun getChatMessagesAt(chatId: String, timestamps: List<Long>): List<ChatMessage> =
        chatHistoryManager.loadChatMessagesByTimestamps(chatId, timestamps)

    /** The newest user message sent at [sentAt], read alone. Errors are thrown. */
    suspend fun findLatestUserMessageSentAt(chatId: String, sentAt: Long): ChatMessage? {
        val timestamp = chatHistoryManager.findLatestUserTimestampSentAt(chatId, sentAt) ?: return null
        return chatHistoryManager.loadChatMessagesByTimestamps(chatId, listOf(timestamp))
            .lastOrNull { it.sender == "user" && it.sentAt == sentAt }
    }

    /** Walks a whole chat page by page without holding it. Errors are thrown. */
    suspend fun forEachChatHistoryPage(
        chatId: String,
        pageSize: Int,
        onPage: suspend (List<ChatMessage>) -> Unit,
    ) = chatHistoryManager.forEachChatMessagePage(chatId, pageSize, onPage)

    /**
     * The messages whose speaker [mayMatch] accepts (sender, shown role name, display mode), oldest
     * first, without loading the rest of the chat. Errors are thrown.
     */
    suspend fun getChatHistoryMatchingRole(
        chatId: String,
        mayMatch: (sender: String, roleName: String, displayMode: String) -> Boolean,
    ): List<ChatMessage> = chatHistoryManager.loadMessagesMatchingRoleOrThrow(chatId, mayMatch)

    /** Who speaks in the messages stored at [timestamp], with empty contents. Errors are thrown. */
    suspend fun getMessageSpeakersAt(chatId: String, timestamp: Long): List<ChatMessage> =
        chatHistoryManager.loadMessageSpeakersAtOrThrow(chatId, timestamp)

    suspend fun getRecentChatHistoryForTitle(chatId: String): List<ChatMessage> =
        chatHistoryManager.loadChatMessagesDesc(chatId, limit = 48).asReversed()

    suspend fun chatExists(chatId: String): Boolean =
        chatHistoryManager.chatExists(chatId)

    suspend fun chatExistsOrNull(chatId: String): Boolean? =
        chatHistoryManager.chatExistsOrNull(chatId)

    suspend fun getChatMetadata(chatId: String): ChatHistory? =
        chatHistoryManager.getChatMetadata(chatId)

    suspend fun getRuntimeChatHistory(chatId: String, afterTimestampExclusive: Long? = null): List<ChatMessage> =
        chatHistoryManager.loadRuntimeChatMessages(chatId, afterTimestampExclusive)

    suspend fun getRuntimeChatHistoryUpTo(
        chatId: String,
        upToTimestampInclusive: Long
    ): List<ChatMessage> =
        chatHistoryManager.loadRuntimeChatMessagesUpTo(chatId, upToTimestampInclusive)

    suspend fun loadMessagesForSummaryInsertion(
        chatId: String,
        beforeTimestampExclusive: Long? = null,
        upToTimestampInclusive: Long? = null,
    ): List<ChatMessage> =
        chatHistoryManager.loadMessagesAfterLatestSummaryInRange(
            chatId = chatId,
            beforeTimestampExclusive = beforeTimestampExclusive,
            upToTimestampInclusive = upToTimestampInclusive,
        )

    suspend fun loadChatMessageLocatorPreviews(
        chatId: String,
        query: String = "",
    ): List<ChatMessageLocatorPreview> =
        chatHistoryManager.loadChatMessageLocatorPreviews(chatId, query)

    suspend fun hasUserMessage(chatId: String): Boolean = chatHistoryManager.hasUserMessage(chatId)

    /** How many user turns the chat stores, counted in the database. */
    suspend fun countUserMessages(chatId: String): Int =
        chatHistoryManager.countMessagesBySender(chatId, "user")

    suspend fun revealMessageForCurrentChat(targetTimestamp: Long): Boolean {
        if (_chatHistory.value.any { it.timestamp == targetTimestamp }) {
            return true
        }

        val chatId = _currentChatId.value ?: return false
        currentChatWindow.invalidateLoads()
        val generation = currentChatWindow.generation()
        if (!currentChatWindow.beginLoadingDisplayWindow()) {
            return false
        }
        return try {
            val around = readMetadata(chatId, targetTimestamp, targetTimestamp)
            val structure = TranscriptStructure(around.metadata)
            if (structure.rows.none { it.timestamp == targetTimestamp }) {
                currentChatWindow.finishLoadingDisplayWindowFailure()
                return false
            }
            val finalTimestamp = structure.turnByTimestamp[targetTimestamp]?.finalTimestamp ?: targetTimestamp
            val page = loadTranscriptPages(chatId, 1, upTo = finalTimestamp)
            val target = chatHistoryManager.loadChatMessagesByTimestamps(chatId, listOf(targetTimestamp))
            val revealedMessages = (page.messages + target).distinctBy { it.timestamp }.sortedBy { it.timestamp }
            applyCurrentChatDisplayWindow(chatId, revealedMessages, generation = generation, known = page.known)
            _chatHistory.value.any { it.timestamp == targetTimestamp }
        } catch (e: Exception) {
            currentChatWindow.finishLoadingDisplayWindowFailure(generation)
            if (e is CancellationException) throw e
            AppLogger.e(TAG, "定位当前聊天消息失败", e)
            false
        }
    }

    suspend fun loadOlderMessagesForCurrentChat(): Boolean {
        val chatId = _currentChatId.value ?: return false
        val generation = currentChatWindow.generation()
        val currentMessages = topLevelMessages(_chatHistory.value)
        val displayStartTimestamp = currentMessages.firstOrNull()?.timestamp ?: return false
        if (!currentChatWindow.hasPersistedOlderHistoryNow() || !currentChatWindow.beginLoadingDisplayWindow()) {
            return false
        }

        return try {
            val olderPage =
                collectOlderDisplayPagesBefore(
                    chatId = chatId,
                    beforeTimestampExclusive = displayStartTimestamp,
                    pageCount = 1,
                )
            if (olderPage.messages.isEmpty()) {
                currentChatWindow.finishLoadingDisplayWindowFailure(generation)
                false
            } else {
                applyCurrentChatDisplayWindow(
                    chatId = chatId,
                    messages = olderPage.messages,
                    generation = generation,
                    mergePage = true,
                    known = olderPage.known,
                )
                true
            }
        } catch (e: CancellationException) {
            currentChatWindow.finishLoadingDisplayWindowFailure(generation)
            throw e
        } catch (e: Exception) {
            currentChatWindow.finishLoadingDisplayWindowFailure(generation)
            AppLogger.e(TAG, "加载当前聊天更早历史失败", e)
            false
        }
    }

    suspend fun loadNewerMessagesForCurrentChat(): Boolean {
        val chatId = _currentChatId.value ?: return false
        val generation = currentChatWindow.generation()
        val currentMessages = topLevelMessages(_chatHistory.value)
        if (currentMessages.isEmpty()) {
            return false
        }
        if (!currentChatWindow.hasPersistedNewerHistoryNow()) {
            return false
        }
        if (!currentChatWindow.beginLoadingDisplayWindow()) {
            return false
        }

        return try {
            val newerPage =
                currentMessages.lastOrNull()?.timestamp?.let { displayEndTimestamp ->
                    if (currentChatWindow.hasPersistedNewerHistoryNow()) {
                        collectNewerDisplayPagesAfter(
                            chatId = chatId,
                            afterTimestampExclusive = displayEndTimestamp,
                            pageCount = 1,
                        )
                    } else {
                        null
                    }
                }

            applyCurrentChatDisplayWindow(chatId, newerPage?.messages.orEmpty(), generation = generation,
                mergePage = true, known = newerPage?.known)
            true
        } catch (e: CancellationException) {
            currentChatWindow.finishLoadingDisplayWindowFailure(generation)
            throw e
        } catch (e: Exception) {
            currentChatWindow.finishLoadingDisplayWindowFailure(generation)
            AppLogger.e(TAG, "加载当前聊天更新历史失败", e)
            false
        }
    }

    suspend fun showLatestMessagesForCurrentChat(): Boolean {
        val chatId = _currentChatId.value ?: return false
        if (!currentChatWindow.hasNewerDisplayHistoryNow() && _chatHistory.value.isNotEmpty()) {
            return false
        }
        currentChatWindow.invalidateLoads()
        val generation = currentChatWindow.generation()
        if (!currentChatWindow.beginLoadingDisplayWindow()) {
            return false
        }
        return try {
            loadLatestCurrentChatDisplayWindow(chatId)
            true
        } catch (e: Exception) {
            currentChatWindow.finishLoadingDisplayWindowFailure(generation)
            if (e is CancellationException) throw e
            AppLogger.e(TAG, "切换到当前聊天最新窗口失败", e)
            false
        }
    }

    private val _showChatHistorySelector = MutableStateFlow(false)
    val showChatHistorySelector: StateFlow<Boolean> = _showChatHistorySelector.asStateFlow()

    private val _chatHistories = MutableStateFlow<List<ChatHistory>>(emptyList())
    val chatHistories: StateFlow<List<ChatHistory>> = _chatHistories.asStateFlow()
    private val _chatHistoriesLoaded = MutableStateFlow(false)
    val chatHistoriesLoaded: StateFlow<Boolean> = _chatHistoriesLoaded.asStateFlow()
    private val _chatFolders = MutableStateFlow<List<ChatFolderEntity>>(emptyList())
    val chatFolders: StateFlow<List<ChatFolderEntity>> = _chatFolders.asStateFlow()

    private val _currentChatId = MutableStateFlow<String?>(null)
    val currentChatId: StateFlow<String?> = _currentChatId.asStateFlow()

    // This is no longer the responsibility of this delegate
    // private var summarizationPerformed = false

    init {
        initialize()
    }

    private fun initialize() {
        if (!isInitialized.compareAndSet(false, true)) {
            return
        }

        coroutineScope.launch {
            chatHistoryManager.allChatHistoriesUpdatesFlow.collect { histories ->
                _chatHistories.value = histories
                _chatHistoriesLoaded.value = true

                val currentId = _currentChatId.value
                if (currentId != null && histories.none { it.id == currentId }) {
                    val exists = chatHistoryManager.chatExists(currentId)
                    if (!exists) {
                        AppLogger.w(TAG, "当前聊天已不存在，清除currentChatId: $currentId")
                        if (selectionMode == ChatSelectionMode.FOLLOW_GLOBAL) {
                            chatHistoryManager.clearCurrentChatId()
                        }
                        _currentChatId.value = null
                        clearCurrentChatHistoryInMemory()
                    }
                }
            }
        }
        coroutineScope.launch {
            chatHistoryManager.chatFoldersFlow.collect { folders ->
                _chatFolders.value = folders
            }
        }

        when (selectionMode) {
            ChatSelectionMode.FOLLOW_GLOBAL -> {
                coroutineScope.launch {
                    var firstRestore = true
                    chatHistoryManager.currentChatIdFlow.collect { chatId ->
                        // On start, a saved Orbit chat (left when the app closed on the Orbit page) is
                        // swapped for the latest normal chat before it is ever shown. The Orbit page
                        // opens its own chat itself.
                        // Only the very first value is the restored one; later values (even after a
                        // null start) are the user's own choice, such as opening the Orbit page.
                        val restoring = firstRestore
                        firstRestore = false
                        if (restoring && chatId != null) {
                            val replacement = normalChatInsteadOfOrbit(chatId)
                            if (replacement != chatId) {
                                if (replacement != null) chatHistoryManager.setCurrentChatId(replacement)
                                else chatHistoryManager.clearCurrentChatId()
                                return@collect
                            }
                        }
                        if (chatId != null && chatId != _currentChatId.value) {
                            if (!chatHistoryManager.chatExists(chatId)) {
                                AppLogger.w(TAG, "currentChatId不存在于数据库，已清除: $chatId")
                                chatHistoryManager.clearCurrentChatId()
                                _currentChatId.value = null
                                clearCurrentChatHistoryInMemory()
                                return@collect
                            }
                            AppLogger.d(TAG, "检测到聊天ID变化: ${_currentChatId.value} -> $chatId")
                            _currentChatId.value = chatId
                            loadChatMessages(chatId)
                        } else if (chatId == null && _currentChatId.value == null) {
                            AppLogger.d(TAG, "首次初始化，没有当前聊天")
                            currentChatWindow.reset()
                        }
                    }
                }
            }
            ChatSelectionMode.LOCAL_ONLY -> {
                coroutineScope.launch {
                    val initialChatId =
                        withTimeoutOrNull(300) {
                            chatHistoryManager.currentChatIdFlow.first { it != null }
                        } ?: chatHistoryManager.currentChatIdFlow.value

                    if (initialChatId == null) {
                        AppLogger.d(TAG, "本地会话初始化时没有 currentChatId")
                        return@launch
                    }
                    val startChatId = normalChatInsteadOfOrbit(initialChatId) ?: return@launch

                    if (!chatHistoryManager.chatExists(startChatId)) {
                        AppLogger.w(TAG, "初始 currentChatId 不存在，跳过本地会话初始化: $startChatId")
                        return@launch
                    }

                    AppLogger.d(TAG, "本地会话初始化 currentChatId: $startChatId")
                    _currentChatId.value = startChatId
                    loadChatMessages(startChatId)
                }
            }
        }

        // 监听活跃目标变更：仅当当前为角色卡时才同步开场白
        coroutineScope.launch {
            activePromptManager.activePromptFlow.collect { activePrompt ->
                if (activePrompt is ActivePrompt.CharacterCard) {
                    val chatId = _currentChatId.value ?: return@collect
                    syncOpeningStatementIfNoUserMessage(chatId)
                }
            }
        }
    }

    /** [chatId], or when it belongs to an Orbit, the most recently updated normal chat (null if none). */
    private suspend fun normalChatInsteadOfOrbit(chatId: String): String? {
        // A failure here only keeps the saved chat; it must never stop the chat-id collector.
        return try {
            val settings = com.ai.assistance.operit.data.preferences.OrbitPreferences.getInstance(context).current()
            val orbitChats = com.ai.assistance.operit.features.orbit.OrbitChatVisibility.orbitChatIds(settings)
            if (chatId !in orbitChats) return chatId
            chatHistoryManager.getVisibleChatHistoriesSnapshot()
                .filter { it.chatKind != com.ai.assistance.operit.data.model.ChatKind.SUBAGENT.name && it.id !in orbitChats }
                .maxByOrNull { it.updatedAt }?.id
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            AppLogger.w(TAG, "Could not check the restored chat against Orbit: ${e.message}")
            chatId
        }
    }

    private suspend fun loadChatMessages(chatId: String) {
        currentChatWindow.invalidateLoads()
        try {
            chatHistoryManager.repairRepeatedIntermediateMessages(chatId)
            val initialPageCount = latestDisplayPageCountByChatId[chatId] ?: 1
            val bounds = displayBoundsByChatId[chatId]
            // The rows the chat showed when it was left, when it was left with any. Their exact
            // times were kept; when they were not, the metadata between the bounds picks them.
            var restoredMetadata: KnownMetadata? = null
            val restoredMessages = bounds?.let {
                val timestamps = displayTimestampsByChatId[chatId] ?: run {
                    val metadata = readMetadata(chatId, it.first, it.second).also { m -> restoredMetadata = m }.metadata
                    TranscriptStructure(metadata).topLevelRows
                        .filter { row -> row.timestamp >= it.first && row.timestamp <= it.second }
                        .map { row -> row.timestamp }
                }
                chatHistoryManager.loadChatMessagesByTimestamps(chatId, timestamps)
            }.orEmpty()
            val messages = if (restoredMessages.isNotEmpty()) {
                applyCurrentChatDisplayWindow(chatId, restoredMessages, known = restoredMetadata) ?: _chatHistory.value
            } else {
                loadLatestCurrentChatDisplayWindow(chatId, pageCount = initialPageCount)
            }
            AppLogger.d(TAG, "加载聊天 $chatId 的消息：${messages.size} 条")

            // 查找聊天元数据，更新token统计
            val selectedChat = _chatHistories.value.find { it.id == chatId }
            if (selectedChat != null) {
                onTokenStatisticsLoaded(chatId, selectedChat.inputTokens, selectedChat.outputTokens, selectedChat.currentWindowSize)


            }

            // 打开历史对话时也执行开场白同步：仅当当前会话还没有用户消息时
            syncOpeningStatementIfNoUserMessage(chatId)
            onStableHistoryLoaded(chatId)

        } catch (e: Exception) {
            AppLogger.e(TAG, "加载聊天消息失败", e)
        } finally {
            allowAddMessage.set(true)
            AppLogger.d(TAG, "聊天 $chatId 加载流程结束，已允许添加消息")
        }
    }

    /**
     * 智能重新加载聊天消息，通过 timestamp 匹配已存在的消息，保持原实例不变
     * 这样可以防止UI重组，提高性能
     * 
     * @param chatId 聊天ID
     */
    suspend fun reloadChatMessagesSmart(chatId: String) {
        try {
            historyUpdateMutex.withLock {
                try {
                    val reloadedMessages = reloadCurrentChatDisplayHistory(chatId)
                    AppLogger.d(TAG, "智能重新加载聊天 $chatId 完成: ${reloadedMessages.size} 条消息")
                } catch (e: Exception) {
                    AppLogger.e(TAG, "智能重新加载聊天消息失败", e)
                }
            }
        } finally {
            allowAddMessage.set(true)
            AppLogger.d(TAG, "聊天 $chatId 智能重载流程结束，已允许添加消息")
        }
    }

    private suspend fun syncOpeningStatementIfNoUserMessage(chatId: String) {
        AppLogger.d(TAG, "开始同步开场白，聊天ID: $chatId")
        // An Orbit chat keeps the opening it was made with; later role card edits do not reach it.
        if (
            com.ai.assistance.operit.data.preferences.OrbitPreferences.getInstance(context)
                .current()
                .orbitForChat(chatId) != null
        ) {
            return
        }

        historyUpdateMutex.withLock {
            val chatMeta = _chatHistories.value.firstOrNull { it.id == chatId }
            if (!chatMeta?.characterGroupId.isNullOrBlank()) {
                AppLogger.d(TAG, "聊天 $chatId 绑定群组角色卡，跳过开场白同步")
                return@withLock
            }

            val hasUserMessage = chatHistoryManager.hasUserMessage(chatId)
            
            AppLogger.d(
                TAG,
                "从数据库检查消息 - 内存消息数: ${_chatHistory.value.size}, 是否有用户消息: $hasUserMessage",
            )
            
            if (hasUserMessage) {
                AppLogger.d(TAG, "聊天 $chatId 已存在用户消息，跳过开场白同步")
                return@withLock
            }

            val boundCardName = chatMeta?.characterCardName
            val boundCard = boundCardName?.let { characterCardManager.findCharacterCardByName(it) }
            val activePrompt = activePromptManager.getActivePrompt()
            val activeCard = when (activePrompt) {
                is ActivePrompt.CharacterCard -> characterCardManager.getCharacterCard(activePrompt.id)
                is ActivePrompt.CharacterGroup -> null
            }
            val effectiveCard = boundCard ?: activeCard

            // 如果没有有效的角色卡，使用默认角色卡
            if (effectiveCard == null) {
                AppLogger.d(TAG, "没有有效的角色卡，跳过开场白处理")
                return@withLock
            }

            val opening = effectiveCard.openingStatement
            val roleName = effectiveCard.name
            if (boundCard == null && boundCardName != null) {
                AppLogger.w(TAG, "绑定角色卡未找到，回退使用当前活跃角色卡: $boundCardName")
            }
            AppLogger.d(TAG, "获取角色卡信息 - 名称: $roleName, 开场白长度: ${opening.length}, 是否为空: ${opening.isBlank()}, 绑定角色卡: $boundCardName")

            // 使用数据库中的消息作为基准，但优先使用内存中的消息（如果已加载）
            val currentMessages = _chatHistory.value.toMutableList()
            val existingIndex = currentMessages.indexOfFirst { it.sender == "ai" }
            AppLogger.d(TAG, "当前消息数量: ${currentMessages.size}, 现有AI消息索引: $existingIndex")

            if (existingIndex >= 0) {
                val existing = currentMessages[existingIndex]
                val isOpeningMessage = existing.provider.isBlank() && existing.modelName.isBlank()
                if (opening.isNotBlank()) {
                    if (isOpeningMessage) {
                        if (existing.content != opening || existing.roleName != roleName) {
                            AppLogger.d(TAG, "更新现有开场白消息 - 原内容长度: ${existing.content.length}, 新内容长度: ${opening.length}, 原角色名: ${existing.roleName}, 新角色名: $roleName")
                            val updated = existing.copy(content = opening, roleName = roleName)
                            currentMessages[existingIndex] = updated
                            setCurrentChatMessagesInMemory(currentMessages)
                            chatHistoryManager.updateMessage(chatId, updated)
                            AppLogger.d(TAG, "开场白消息更新完成")
                        } else {
                            AppLogger.d(TAG, "开场白内容未变化，无需更新")
                        }
                    } else {
                        AppLogger.d(TAG, "已有AI消息非开场白，跳过同步")
                    }
                } else {
                    if (isOpeningMessage) {
                        AppLogger.d(TAG, "开场白为空，删除现有AI开场白消息，时间戳: ${existing.timestamp}")
                        currentMessages.removeAt(existingIndex)
                        setCurrentChatMessagesInMemory(currentMessages)
                        chatHistoryManager.deleteMessage(chatId, existing.timestamp)
                        AppLogger.d(TAG, "AI消息删除完成")
                    } else {
                        AppLogger.d(TAG, "开场白为空但现有AI消息非开场白，跳过删除")
                    }
                }
            } else if (opening.isNotBlank()) {
                val openingMessage = ChatMessage(
                    sender = "ai",
                    content = opening,
                    timestamp = ChatMessageTimestampAllocator.next(),
                    roleName = roleName,
                    provider = "", // 开场白不是AI生成，使用空值
                    modelName = "" // 开场白不是AI生成，使用空值
                )
                AppLogger.d(TAG, "添加新开场白消息 - 时间戳: ${openingMessage.timestamp}, 角色名: $roleName, 内容长度: ${opening.length}")
                currentMessages.add(openingMessage)
                setCurrentChatMessagesInMemory(currentMessages)
                chatHistoryManager.addMessage(chatId, openingMessage)
                AppLogger.d(TAG, "开场白消息添加完成，当前消息总数: ${currentMessages.size}")
            } else {
                AppLogger.d(TAG, "无现有AI消息且开场白为空，无需操作")
            }
        }
        
        AppLogger.d(TAG, "开场白同步完成，聊天ID: $chatId")
    }

    /** 检查是否应该创建新聊天，确保同步 */
    fun checkIfShouldCreateNewChat(): Boolean {
        // 只有当历史记录和当前对话ID都已加载，且未创建过初始对话时才检查
        if (!isInitialized.get() || _currentChatId.value == null) {
            return false
        }
        return true
    }

    private data class ResolvedNewChatTarget(
        val characterCardName: String?,
        val characterGroupId: String?,
        val openingMessage: ChatMessage?,
    )

    private suspend fun resolveNewChatTarget(
        characterCardName: String? = null,
        characterGroupId: String? = null,
        characterCardId: String? = null,
    ): ResolvedNewChatTarget {
        val activePrompt = activePromptManager.getActivePrompt()
        val effectiveCharacterGroupId =
            characterGroupId?.takeIf { it.isNotBlank() }
                ?: (
                    activePrompt as? ActivePrompt.CharacterGroup
                )?.id?.takeIf {
                    characterCardName == null && characterCardId.isNullOrBlank()
                }
        val activeCard =
            (activePrompt as? ActivePrompt.CharacterCard)
                ?.let { characterCardManager.getCharacterCard(it.id) }
        val resolvedCard =
            if (effectiveCharacterGroupId == null) {
                characterCardId
                    ?.takeIf { it.isNotBlank() }
                    ?.let { characterCardManager.getCharacterCard(it) }
                    ?: activeCard
            } else {
                null
            }

        val effectiveCharacterCardName =
            if (effectiveCharacterGroupId == null) {
                characterCardName ?: resolvedCard?.name
            } else {
                null
            }
        val openingMessage =
            if (
                effectiveCharacterGroupId == null &&
                    characterCardName == null &&
                    resolvedCard != null &&
                    resolvedCard.openingStatement.isNotBlank()
            ) {
                ChatMessage(
                    sender = "ai",
                    content = resolvedCard.openingStatement,
                    timestamp = ChatMessageTimestampAllocator.next(),
                    roleName = resolvedCard.name,
                    provider = "",
                    modelName = "",
                )
            } else {
                null
            }
        return ResolvedNewChatTarget(
            characterCardName = effectiveCharacterCardName,
            characterGroupId = effectiveCharacterGroupId,
            openingMessage = openingMessage,
        )
    }

    /** 创建新的聊天 */
    fun createNewChat(
        characterCardName: String? = null,
        characterGroupId: String? = null,
        folderId: String? = null,
        inheritGroupFromCurrent: Boolean = true,
        setAsCurrentChat: Boolean = true,
        characterCardId: String? = null,
        withOpeningMessage: Boolean = true,
        onCreated: ((String) -> Unit)? = null,
        chatId: String? = null,
    ) {
        coroutineScope.launch {
            val (inputTokens, outputTokens, windowSize) = getChatStatistics()
            saveCurrentChat(inputTokens, outputTokens, windowSize) // 使用获取到的完整统计数据

            // 获取当前对话ID，以便继承分组
            val currentChatId = _currentChatId.value
            val inheritGroupFromChatId = if (inheritGroupFromCurrent) currentChatId else null
            val target =
                resolveNewChatTarget(
                    characterCardName = characterCardName,
                    characterGroupId = characterGroupId,
                    characterCardId = characterCardId,
                )

            val shouldSyncCurrentChatToGlobal =
                selectionMode == ChatSelectionMode.FOLLOW_GLOBAL && setAsCurrentChat

            // 创建新对话，如果有当前对话则继承其分组，并绑定角色卡。
            // It is made current only below, after it has taken the model picked while no chat was open.
            val newChat = chatHistoryManager.createNewChat(
                folderId = folderId,
                inheritGroupFromChatId = inheritGroupFromChatId,
                characterCardName = target.characterCardName,
                characterGroupId = target.characterGroupId,
                setAsCurrentChat = false,
                chatId = chatId,
            )
            val selections = com.ai.assistance.operit.data.preferences.ChatModelSelections.getInstance(context)
            val pendingClaim =
                if (setAsCurrentChat) {
                    selections.adoptPending(newChat.id)
                } else {
                    null
                }
            try {
                if (shouldSyncCurrentChatToGlobal) chatHistoryManager.setCurrentChatId(newChat.id)

                if (withOpeningMessage) target.openingMessage?.let { chatHistoryManager.addMessage(newChat.id, it) }

                // 等待数据库Flow更新，确保新对话在列表中（最多等待500ms）
                withTimeoutOrNull(500) {
                    _chatHistories.first { histories ->
                        histories.any { it.id == newChat.id }
                    }
                }

                if (setAsCurrentChat) {
                    if (selectionMode == ChatSelectionMode.FOLLOW_GLOBAL) {
                        // FOLLOW_GLOBAL 由 currentChatId 的 collector 负责驱动切换与加载。
                        chatHistoryManager.setCurrentChatId(newChat.id)
                    } else {
                        // LOCAL_ONLY 不写回全局 currentChatId，只切换悬浮窗自己的本地会话。
                        _currentChatId.value = newChat.id
                        loadChatMessages(newChat.id)
                    }
                    onTokenStatisticsLoaded(newChat.id, 0, 0, 0)
                }
                if (pendingClaim != null) awaitShown(newChat.id)
            } finally {
                // Shown now (or failed): the picks it took leave the no-chat composer.
                pendingClaim?.let(selections::releasePending)
            }
            onCreated?.invoke(newChat.id)
        }
    }

    /**
     * The picks made with no chat open stay on the composer until [chatId] is the chat shown, so it
     * never shows the defaults for a moment; then they are let go, having gone to [chatId].
     */
    private suspend fun awaitShown(chatId: String) {
        withTimeoutOrNull(500) { _currentChatId.first { it == chatId } }
    }

    fun createFolderWithInitialChat(
        parentFolderId: String?,
        folderName: String,
        characterCardName: String? = null,
        characterGroupId: String? = null,
        characterCardId: String? = null,
        onResult: (Result<String>) -> Unit,
    ) {
        coroutineScope.launch {
            // 只把「创建」纳入失败判定：Room 事务一旦提交，文件夹和初始对话就已持久化。
            val creationResult =
                runCatching {
                    val (inputTokens, outputTokens, windowSize) = getChatStatistics()
                    saveCurrentChat(inputTokens, outputTokens, windowSize)
                    val target =
                        resolveNewChatTarget(
                            characterCardName = characterCardName,
                            characterGroupId = characterGroupId,
                            characterCardId = characterCardId,
                        )
                    chatHistoryManager.createFolderWithInitialChat(
                        parentFolderId = parentFolderId,
                        folderName = folderName,
                        characterCardName = target.characterCardName,
                        characterGroupId = target.characterGroupId,
                        openingMessage = target.openingMessage,
                    ).id
                }

            // 创建已提交成功后，后续的选中/切换失败（如 DataStore 写入失败）不应把
            // 整个创建报告为失败，否则对话框保持打开并邀请重试，导致重复创建。
            creationResult.onSuccess { newChatId ->
                // As for a plain new chat: the model picked with none open goes to the chat opened now.
                val selections = com.ai.assistance.operit.data.preferences.ChatModelSelections.getInstance(context)
                val pendingClaim = selections.adoptPending(newChatId)
                runCatching {
                    withTimeoutOrNull(500) {
                        _chatHistories.first { histories ->
                            histories.any { it.id == newChatId }
                        }
                    }

                    if (selectionMode == ChatSelectionMode.FOLLOW_GLOBAL) {
                        chatHistoryManager.setCurrentChatId(newChatId)
                    } else {
                        _currentChatId.value = newChatId
                        loadChatMessages(newChatId)
                    }
                    onTokenStatisticsLoaded(newChatId, 0, 0, 0)
                }.onFailure { selectionError ->
                    AppLogger.e(TAG, "Failed to select newly created chat $newChatId", selectionError)
                }
                if (pendingClaim != null) {
                    try {
                        awaitShown(newChatId)
                    } finally {
                        selections.releasePending(pendingClaim)
                    }
                }
            }

            creationResult.exceptionOrNull()?.let { error ->
                AppLogger.e(TAG, "Failed to create folder with initial chat", error)
            }
            onResult(creationResult)
        }
    }

    /** 切换聊天 */
    fun switchChat(
        chatId: String,
        syncToGlobal: Boolean = true,
        scrollToBottom: Boolean = true,
        pendingMark: com.ai.assistance.operit.data.preferences.ChatModelSelections.PendingMark? = null,
    ) {
        // The picks made with no chat open up to now (or up to [pendingMark], taken by a caller that
        // made this chat and let it take them); only these are dropped once the chat opens.
        val selections = com.ai.assistance.operit.data.preferences.ChatModelSelections.getInstance(context)
        val dropMark = pendingMark ?: selections.pendingMark()
        coroutineScope.launch {
            // 切换对话时，禁止添加消息
            allowAddMessage.set(false)
            AppLogger.d(TAG, "切换对话到 $chatId (syncToGlobal=$syncToGlobal)，已禁止添加消息")

            try {
                val (inputTokens, outputTokens, windowSize) = getChatStatistics()
                saveCurrentChat(inputTokens, outputTokens, windowSize) // 切换前使用正确的窗口大小保存

                if (syncToGlobal) {
                    chatHistoryManager.setCurrentChatId(chatId)
                    // _currentChatId.value will be updated by the collector, no need to set it here.
                    // loadChatMessages(chatId) is also called by the collector.

                    // 等待切换完成，并确保加载流程已经恢复消息添加。
                    withTimeoutOrNull(500) {
                        while (_currentChatId.value != chatId || !allowAddMessage.get()) {
                            delay(10)
                        }
                    }
                } else {
                    // 本地切换：只更新内存态（供悬浮窗使用），不写回 DataStore。
                    _currentChatId.value = chatId
                    loadChatMessages(chatId)
                }

                if (scrollToBottom) {
                    onScrollToBottom()
                }
            } finally {
                // An existing chat was opened: picks made with none open do not carry over to it.
                // Let go only now, so the composer shows them, not the defaults, until it switches.
                selections.dropPending(dropMark)
                if (!allowAddMessage.get()) {
                    allowAddMessage.set(true)
                    AppLogger.w(
                        TAG,
                        "切换对话流程结束时消息添加仍被禁用，已恢复状态: chatId=$chatId, syncToGlobal=$syncToGlobal"
                    )
                }
            }
        }
    }

    /** 创建对话分支 */
    fun createBranch(upToMessageTimestamp: Long? = null) {
        coroutineScope.launch {
            val (inputTokens, outputTokens, windowSize) = getChatStatistics()
            saveCurrentChat(inputTokens, outputTokens, windowSize) // 保存当前聊天

            val currentChatId = _currentChatId.value
            if (currentChatId != null) {
                // 创建分支
                val branchChat = chatHistoryManager.createBranch(currentChatId, upToMessageTimestamp)
                _currentChatId.value = branchChat.id
                loadChatMessages(branchChat.id)
                
                // 加载分支的 token 统计（继承自父对话）
                onTokenStatisticsLoaded(
                    branchChat.id,
                    branchChat.inputTokens,
                    branchChat.outputTokens,
                    branchChat.currentWindowSize
                )
                
                delay(200)
                onScrollToBottom()
            }
        }
    }

    private data class ChatDeletionReplacementTarget(
        val characterCardName: String? = null,
        val characterCardId: String? = null,
        val characterGroupId: String? = null,
        val includeUnboundChats: Boolean = false
    )

    private suspend fun resolveDeletionReplacementTarget(chat: ChatHistory): ChatDeletionReplacementTarget {
        val normalizedGroupId = chat.characterGroupId?.trim()?.takeIf { it.isNotBlank() }
        if (!normalizedGroupId.isNullOrBlank()) {
            return ChatDeletionReplacementTarget(characterGroupId = normalizedGroupId)
        }

        val normalizedCardName = chat.characterCardName?.trim()?.takeIf { it.isNotBlank() }
        if (!normalizedCardName.isNullOrBlank()) {
            val matchedCard = runCatching {
                characterCardManager.findCharacterCardByName(normalizedCardName)
            }.getOrNull()
            return ChatDeletionReplacementTarget(
                characterCardName = normalizedCardName,
                characterCardId = matchedCard?.id,
                includeUnboundChats = matchedCard?.isDefault == true
            )
        }

        return when (val activePrompt = runCatching { activePromptManager.getActivePrompt() }.getOrNull()) {
            is ActivePrompt.CharacterGroup -> {
                ChatDeletionReplacementTarget(
                    characterGroupId = activePrompt.id.trim().takeIf { it.isNotBlank() }
                )
            }

            is ActivePrompt.CharacterCard -> {
                val activeCard = runCatching {
                    characterCardManager.getCharacterCard(activePrompt.id)
                }.getOrNull()
                if (activeCard != null) {
                    ChatDeletionReplacementTarget(
                        characterCardName = activeCard.name,
                        characterCardId = activeCard.id,
                        includeUnboundChats = activeCard.isDefault
                    )
                } else {
                    ChatDeletionReplacementTarget()
                }
            }

            null -> ChatDeletionReplacementTarget()
        }
    }

    private fun matchesDeletionReplacementTarget(
        history: ChatHistory,
        target: ChatDeletionReplacementTarget
    ): Boolean {
        val historyGroupId = history.characterGroupId?.trim()?.takeIf { it.isNotBlank() }
        val historyCardName = history.characterCardName?.trim()?.takeIf { it.isNotBlank() }

        if (!target.characterGroupId.isNullOrBlank()) {
            return historyGroupId == target.characterGroupId
        }

        if (!target.characterCardName.isNullOrBlank()) {
            if (!historyGroupId.isNullOrBlank()) {
                return false
            }
            return if (target.includeUnboundChats) {
                historyCardName == null || historyCardName == target.characterCardName
            } else {
                historyCardName == target.characterCardName
            }
        }

        return historyGroupId == null && historyCardName == null
    }

    private fun findLatestDeletionReplacementChat(
        deletingChatId: String,
        target: ChatDeletionReplacementTarget
    ): ChatHistory? {
        return _chatHistories.value
            .asSequence()
            .filter { history -> history.id != deletingChatId }
            .filter { history -> matchesDeletionReplacementTarget(history, target) }
            .maxByOrNull { history -> history.updatedAt }
    }

    private suspend fun awaitCurrentChatSelection(chatId: String, timeoutMs: Long = 1200L): Boolean {
        return withTimeoutOrNull(timeoutMs) {
            while (_currentChatId.value != chatId) {
                delay(20)
            }
            true
        } ?: false
    }

    private suspend fun awaitCurrentChatChangeFrom(
        previousChatId: String,
        timeoutMs: Long = 1200L
    ): Boolean {
        return withTimeoutOrNull(timeoutMs) {
            while (_currentChatId.value == previousChatId || _currentChatId.value == null) {
                delay(20)
            }
            true
        } ?: false
    }

    private suspend fun moveCurrentChatAwayBeforeDeletion(currentChat: ChatHistory): Boolean {
        val target = resolveDeletionReplacementTarget(currentChat)
        val replacementChat = findLatestDeletionReplacementChat(currentChat.id, target)
        if (replacementChat != null) {
            switchChat(
                replacementChat.id,
                syncToGlobal = selectionMode == ChatSelectionMode.FOLLOW_GLOBAL
            )
            return awaitCurrentChatSelection(replacementChat.id)
        }

        createNewChat(
            characterCardName = target.characterCardName,
            characterGroupId = target.characterGroupId,
            inheritGroupFromCurrent = true,
            setAsCurrentChat = true,
            characterCardId = target.characterCardId
        )
        return awaitCurrentChatChangeFrom(currentChat.id)
    }

    /** 删除聊天历史 */
    fun deleteChatHistory(chatId: String, onResult: (Boolean) -> Unit = {}) {
        coroutineScope.launch {
            if (!chatHistoryManager.canDeleteChatHistory(chatId)) {
                onResult(false)
                return@launch
            }
            prepareChatForDestructiveMutation(chatId)
            val deleted =
                if (chatId == _currentChatId.value) {
                    val currentChat = _chatHistories.value.firstOrNull { it.id == chatId }
                    if (currentChat == null || !moveCurrentChatAwayBeforeDeletion(currentChat)) {
                        false
                    } else {
                        chatHistoryManager.deleteChatHistory(chatId)
                    }
                } else {
                    chatHistoryManager.deleteChatHistory(chatId)
                }
            onResult(deleted)
        }
    }

    /** 删除单条消息 */
    fun deleteMessage(index: Int) {
        coroutineScope.launch {
            runCurrentChatDestructiveHistoryMutation("删除消息时当前会话已变化，放弃操作") { chatId ->
                val currentMessages = _chatHistory.value.toMutableList()
                if (index < 0 || index >= currentMessages.size) {
                    return@runCurrentChatDestructiveHistoryMutation false
                }

                val messageToDelete = currentMessages[index]
                chatHistoryManager.deleteMessage(chatId, messageToDelete.timestamp)
                reloadCurrentChatDisplayHistory(chatId)
                true
            }
        }
    }

    fun deleteMessageByTimestamp(chatId: String, timestamp: Long) {
        coroutineScope.launch {
            runDestructiveHistoryMutation(chatId) {
                chatHistoryManager.deleteMessage(chatId, timestamp)

                if (_currentChatId.value == chatId) {
                    reloadCurrentChatDisplayHistory(chatId)
                }
                true
            }
        }
    }

    /**
     * Drops rows a message Orbit sends again leaves behind: the empty replies of its failed turn,
     * and its old copy once the new one is saved and its turn is running. Not an edit that stops
     * the chat's turn, and the chat's plan (todos) stays.
     */
    suspend fun removeResentLeftovers(chatId: String, timestamps: Collection<Long>) {
        if (timestamps.isEmpty()) return
        historyUpdateMutex.withLock {
            timestamps.distinct().forEach { chatHistoryManager.deleteMessage(chatId, it, clearTodos = false) }
            if (_currentChatId.value == chatId) {
                val shown = _chatHistory.value
                val left = shown.filterNot { it.timestamp in timestamps }
                if (left.size != shown.size) setCurrentChatMessagesInMemory(left)
            }
        }
    }

    suspend fun deleteMessagesByTimestamps(chatId: String, timestamps: List<Long>) {
        if (timestamps.isEmpty()) {
            return
        }

        runDestructiveHistoryMutation(chatId) {
            timestamps.distinct().forEach { timestamp ->
                chatHistoryManager.deleteMessage(chatId, timestamp)
            }

            if (_currentChatId.value == chatId) {
                reloadCurrentChatDisplayHistory(chatId)
            }
            true
        }
    }

    fun setMessageFavorite(timestamp: Long, isFavorite: Boolean) {
        coroutineScope.launch {
            val chatId = _currentChatId.value ?: return@launch
            val shouldReloadCurrentChat =
                historyUpdateMutex.withLock {
                    chatHistoryManager.setMessageFavorite(chatId, timestamp, isFavorite)
                    chatId == _currentChatId.value
                }
            if (shouldReloadCurrentChat && chatId == _currentChatId.value) {
                reloadCurrentChatDisplayHistory(chatId)
            }
        }
    }

    suspend fun deleteMessageVariant(timestamp: Long, variantIndex: Int) {
        val chatId = _currentChatId.value ?: throw IllegalStateException("No active chat")
        val shouldReloadCurrentChat =
            historyUpdateMutex.withLock {
                chatHistoryManager.deleteMessageVariant(chatId, timestamp, variantIndex)
                chatId == _currentChatId.value
            }
        if (shouldReloadCurrentChat && chatId == _currentChatId.value) {
            reloadCurrentChatDisplayHistory(chatId)
        }
    }

    /** 从指定索引删除后续所有消息 */
    suspend fun deleteMessagesFrom(index: Int) {
        runCurrentChatDestructiveHistoryMutation("批量删除后续消息时当前会话已变化，放弃操作") { chatId ->
                val currentMessages = _chatHistory.value
                if (index < 0 || index >= currentMessages.size) {
                    return@runCurrentChatDestructiveHistoryMutation false
                }

                val messageToStartDeletingFrom = currentMessages[index]
                chatHistoryManager.deleteMessagesFrom(chatId, messageToStartDeletingFrom.timestamp)
                reloadCurrentChatDisplayHistory(chatId)
                true
            }
    }

    suspend fun selectMessageVariant(timestamp: Long, selectedVariantIndex: Int) {
        val chatId = _currentChatId.value ?: throw IllegalStateException("No active chat")
        val shouldReloadCurrentChat = historyUpdateMutex.withLock {
            chatHistoryManager.selectMessageVariant(chatId, timestamp, selectedVariantIndex)
            chatId == _currentChatId.value
        }
        if (shouldReloadCurrentChat && chatId == _currentChatId.value) {
            reloadCurrentChatDisplayHistory(chatId)
        }
    }

    suspend fun clearTodoSnapshot(chatId: String) {
        historyUpdateMutex.withLock {
            chatHistoryManager.clearTodoSnapshot(chatId)
        }
    }

    suspend fun addMessageVariant(
        timestamp: Long,
        message: ChatMessage,
        chatIdOverride: String? = null,
    ): Int {
        val chatId = chatIdOverride ?: _currentChatId.value ?: throw IllegalStateException("No active chat")
        val isCurrentChat = chatId == _currentChatId.value
        val selectedVariantIndex = historyUpdateMutex.withLock {
            val selectedVariantIndex =
                chatHistoryManager.addMessageVariant(chatId, timestamp, message)
            selectedVariantIndex
        }
        if (isCurrentChat && chatId == _currentChatId.value) {
            reloadCurrentChatDisplayHistory(chatId)
        }
        return selectedVariantIndex
    }

    /** 清空当前聊天 */
    fun clearCurrentChat(onResult: (deleted: Boolean, deletedChatId: String?) -> Unit = { _, _ -> }) {
        coroutineScope.launch {
            val chatId = _currentChatId.value
            if (chatId == null) {
                createNewChat()
                onResult(false, null)
                return@launch
            }

            if (!chatHistoryManager.canDeleteChatHistory(chatId)) {
                onResult(false, chatId)
                return@launch
            }
            prepareChatForDestructiveMutation(chatId)
            val currentChat = _chatHistories.value.firstOrNull { it.id == chatId }
            val deleted =
                if (currentChat == null || !moveCurrentChatAwayBeforeDeletion(currentChat)) {
                    false
                } else {
                    chatHistoryManager.deleteChatHistory(chatId)
                }
            onResult(deleted, chatId)
        }
    }

    /** 保存当前聊天到持久存储 */
    suspend fun saveCurrentChat(
        inputTokens: Long = 0L,
        outputTokens: Long = 0L,
        actualContextWindowSize: Long = 0L,
        chatIdOverride: String? = null
    ) {
        val chatId = chatIdOverride ?: _currentChatId.value
        chatId?.let {
            if (
                _chatHistory.value.isNotEmpty() ||
                    inputTokens != 0L ||
                    outputTokens != 0L ||
                    actualContextWindowSize != 0L
            ) {
                chatHistoryManager.updateChatTokenCounts(
                    it,
                    inputTokens.toPersistedTokenCount(),
                    outputTokens.toPersistedTokenCount(),
                    actualContextWindowSize.toPersistedTokenCount()
                )
            }
        }
    }

    /** 绑定聊天到工作区 */
    fun bindChatToWorkspace(chatId: String, workspace: String, workspaceEnv: String?) {
        coroutineScope.launch {
            // 1. Update the database
            chatHistoryManager.updateChatWorkspace(chatId, workspace, workspaceEnv)

            // 2. Manually update the UI state to reflect the change immediately
            val updatedHistories = _chatHistories.value.map {
                if (it.id == chatId) {
                    it.copy(workspace = workspace, workspaceEnv = workspaceEnv, updatedAt = LocalDateTime.now())
                } else {
                    it
                }
            }
            _chatHistories.value = updatedHistories
        }
    }

    /** 更新聊天绑定的角色卡 */
    fun updateChatCharacterCard(chatId: String, characterCardName: String?) {
        updateChatCharacterBinding(chatId, characterCardName, null)
    }

    /** 更新聊天绑定的群组角色卡 */
    fun updateChatCharacterGroup(chatId: String, characterGroupId: String?) {
        updateChatCharacterBinding(chatId, null, characterGroupId)
    }

    /** 同时更新聊天绑定的角色卡与群组 */
    fun updateChatCharacterBinding(
        chatId: String,
        characterCardName: String?,
        characterGroupId: String?
    ) {
        coroutineScope.launch {
            chatHistoryManager.updateChatCharacterBinding(chatId, characterCardName, characterGroupId)

            val updatedHistories = _chatHistories.value.map {
                if (it.id == chatId) {
                    it.copy(
                        characterCardName = characterCardName,
                        characterGroupId = characterGroupId,
                        updatedAt = LocalDateTime.now()
                    )
                } else {
                    it
                }
            }
            _chatHistories.value = updatedHistories
        }
    }

    /** 解绑聊天的工作区 */
    fun unbindChatFromWorkspace(chatId: String) {
        coroutineScope.launch {
            // 1. Update the database (set workspace to null)
            chatHistoryManager.updateChatWorkspace(chatId, null, null)

            // 2. Manually update the UI state to reflect the change immediately
            val updatedHistories = _chatHistories.value.map {
                if (it.id == chatId) {
                    it.copy(workspace = null, workspaceEnv = null, updatedAt = LocalDateTime.now())
                } else {
                    it
                }
            }
            _chatHistories.value = updatedHistories
        }
    }

    /** 更新聊天标题 */
    fun updateChatTitle(chatId: String, title: String) {
        coroutineScope.launch {
            updateChatTitleAndWait(chatId, title)
        }
    }

    suspend fun updateChatTitleAndWait(chatId: String, title: String) {
        // 更新数据库
        chatHistoryManager.updateChatTitle(chatId, title)

        // 更新UI状态
        val updatedHistories =
            _chatHistories.value.map {
                if (it.id == chatId) {
                    it.copy(title = title, updatedAt = LocalDateTime.now())
                } else {
                    it
                }
            }
        _chatHistories.value = updatedHistories
    }

    suspend fun renameWorkspaceAndChat(
        chatId: String,
        newWorkspaceName: String
    ): WorkspaceRenameResult {
        val result = chatHistoryManager.renameManagedWorkspace(chatId, newWorkspaceName)
        _chatHistories.value =
            _chatHistories.value.map {
                if (it.id == chatId) {
                    it.copy(
                        title = result.workspaceName,
                        workspace = result.workspacePath,
                        workspaceEnv = result.workspaceEnv,
                        updatedAt = LocalDateTime.now()
                    )
                } else {
                    it
                }
            }
        return result
    }

    /**
     * 向聊天历史添加或更新消息。
     *
     * @param message 待添加或更新的消息
     * @param chatIdOverride 可选：指定聊天会话ID（不使用`currentChatId`）
     *
     * 行为逻辑：
     *   - 已存在同时间戳消息：更新内存与数据库（保持UI与持久层一致）。
     *   - 不存在：追加到内存，并持久化。
     */
    private fun upsertCurrentChatMessageInMemory(message: ChatMessage): Boolean {
        val currentMessages = _chatHistory.value
        val existingIndex = currentMessages.indexOfFirst { it.timestamp == message.timestamp }

        if (existingIndex >= 0) {
            if (message.contentStream == null || currentMessages[existingIndex].contentStream == null) {
                AppLogger.d(TAG, "更新当前会话内存消息, ts: ${message.timestamp}")
                setCurrentChatMessagesInMemory(
                    currentMessages.mapIndexed { index, existingMessage ->
                        if (index == existingIndex) {
                            message
                        } else {
                            existingMessage
                        }
                    },
                )
            }
            return true
        }

        if (currentChatWindow.hasPersistedNewerHistoryNow()) {
            AppLogger.d(TAG, "当前显示窗口不是最新窗口，跳过内存追加消息, ts: ${message.timestamp}")
            return false
        }

        val updatedMessages = currentMessages + message
        AppLogger.d(TAG, "向当前会话内存追加消息, ts: ${message.timestamp}")
        setCurrentChatMessagesInMemory(
            messages = updatedMessages,
            hasOlderPersistedHistory = currentChatWindow.hasPersistedOlderHistoryNow(),
            hasNewerPersistedHistory = false,
        )
        return false
    }

    suspend fun addMessageToChat(
        message: ChatMessage,
        chatIdOverride: String? = null,
        clearTodosAfterUpdate: Boolean = false,
    ) {
        historyUpdateMutex.withLock {
            val targetChatId = chatIdOverride ?: _currentChatId.value ?: return@withLock

            val isCurrentChat = (targetChatId == _currentChatId.value)

            // A tapped Orbit reply option counts as sent once its user message is stored.
            suspend fun persist() {
                chatHistoryManager.updateMessage(targetChatId, message, clearTodosAfterUpdate)
                if (message.sender == "user") {
                    com.ai.assistance.operit.features.orbit.OrbitOptions.onUserMessageSaved(
                        targetChatId, message.content, message.timestamp)
                }
            }

            if (message.isVariantPreview) {
                if (isCurrentChat) {
                    upsertCurrentChatMessageInMemory(message)
                }
                return@withLock
            }

            // 仅在切换当前会话时阻止写入，后台会话仍允许写入
            if (isCurrentChat && !allowAddMessage.get()) {
                AppLogger.d(
                    TAG,
                    "当前会话正在切换，跳过内存刷新但继续持久化消息: timestamp=${message.timestamp}"
                )
                persist()
                return@withLock
            }

            if (!isCurrentChat) {
                    // 非当前会话：使用“更新或插入”语义，避免每个chunk都插入新消息
                persist()
                return@withLock
            }

            val didUpdateVisibleMessage = upsertCurrentChatMessageInMemory(message)
            val isVisibleNewMessage =
                !currentChatWindow.hasPersistedNewerHistoryNow() &&
                    _chatHistory.value.any { it.timestamp == message.timestamp }

            if (didUpdateVisibleMessage) {
                persist()
            } else {
                AppLogger.d(
                    TAG,
                    "添加新消息到聊天 $targetChatId, isCurrent=$isCurrentChat, stream is null: ${message.contentStream == null}, ts: ${message.timestamp}"
                )
                if (isVisibleNewMessage) {
                    // Absence from the paged display window does not mean absence from storage.
                    persist()
                    refreshCurrentChatDisplayFlags(targetChatId)
                } else {
                    persist()
                }
            }
        }
    }

    /**
     * 异步向聊天历史添加或更新消息（供不需要等待完成的场景使用）
     */
    fun addMessageToChatAsync(message: ChatMessage, chatIdOverride: String? = null) {
        coroutineScope.launch {
            addMessageToChat(message, chatIdOverride)
        }
    }

    /**
     * 读取指定时间戳起（含）之后的持久化消息。用于撤回前的提示判断，不受当前显示窗口限制。
     */
    suspend fun loadMessagesFromTimestamp(
        chatId: String?,
        startTimestampInclusive: Long,
    ): List<ChatMessage> {
        val targetChatId = chatId ?: return emptyList()
        return chatHistoryManager.loadChatMessagesFromTimestamp(targetChatId, startTimestampInclusive)
    }

    /**
     * 截断聊天记录，会同步删除数据库中指定时间戳之后的消息，并从 SQL 重新加载当前显示窗口。
     *
     * @param timestampOfFirstDeletedMessage 用于删除数据库记录的起始时间戳。如果为null，则清空所有消息。
     */
    suspend fun truncateChatHistory(timestampOfFirstDeletedMessage: Long?) {
        runCurrentChatDestructiveHistoryMutation("截断聊天历史时当前会话已变化，放弃操作") { chatIdSnapshot ->
            if (timestampOfFirstDeletedMessage != null) {
                // 从数据库中删除指定时间戳之后的消息
                chatHistoryManager.deleteMessagesFrom(
                        chatIdSnapshot,
                        timestampOfFirstDeletedMessage
                )
            } else {
                // 如果时间戳为空，则清除该聊天的所有消息
                chatHistoryManager.clearChatMessages(chatIdSnapshot)
            }

            if (timestampOfFirstDeletedMessage == null) {
                clearCurrentChatHistoryInMemory()
            } else {
                reloadCurrentChatDisplayHistory(chatIdSnapshot)
            }
            true
        }
    }

    /**
     * 在前后锚点之间添加一条总结消息。
     *
     * @param summaryMessage 要添加的总结消息。
     * @param beforeTimestamp 前置锚点消息时间戳，可为空。
     * @param afterTimestamp 后置锚点消息时间戳，可为空。
     */
    suspend fun addSummaryMessage(
        summaryMessage: ChatMessage,
        beforeTimestamp: Long?,
        afterTimestamp: Long?,
        chatIdOverride: String? = null,
    ): Boolean = historyUpdateMutex.withLock {
        val chatId = chatIdOverride ?: _currentChatId.value ?: return@withLock false
        val isCurrentChat = chatId == _currentChatId.value
        val currentDisplayStartTimestamp = currentChatWindow.currentDisplayStartTimestamp()
        val currentDisplayEndTimestamp = currentChatWindow.currentDisplayEndTimestamp()
        val currentPageCount = currentDisplayPageCount()
        val persistedSummaryMessage =
            chatHistoryManager.addSummaryMessageBetweenSliceNeighbors(
                chatId = chatId,
                message = summaryMessage,
                beforeTimestamp = beforeTimestamp,
                afterTimestamp = afterTimestamp,
            )

        if (persistedSummaryMessage == null) {
            AppLogger.w(
                TAG,
                "总结消息插入被跳过: chatId=$chatId, before=$beforeTimestamp, after=$afterTimestamp",
            )
            return@withLock false
        }

        AppLogger.d(
            TAG,
            "添加总结消息: chatId=$chatId, persistedTimestamp=${persistedSummaryMessage.timestamp}, before=$beforeTimestamp, after=$afterTimestamp",
        )

        // 更新消息列表
        if (isCurrentChat) {
            if (
                currentDisplayEndTimestamp != null &&
                persistedSummaryMessage.timestamp > currentDisplayEndTimestamp
            ) {
                val pages = collectNewestDisplayPages(
                    chatId = chatId,
                    pageCount = currentPageCount,
                    endTimestampInclusive = persistedSummaryMessage.timestamp,
                )
                applyCurrentChatDisplayWindow(chatId = chatId, messages = pages.messages, known = pages.known)
            } else if (
                currentDisplayStartTimestamp != null &&
                persistedSummaryMessage.timestamp < currentDisplayStartTimestamp
            ) {
                // A summary placed before the loaded messages (the newest part stays beside it) is
                // found by scrolling up; jumping to it would pull the latest messages off screen.
            } else {
                reloadCurrentChatDisplayHistory(chatId)
            }
        }
        true
    }

    // This function is moved to AIMessageManager
    /*
    fun shouldGenerateSummary(
        messages: List<ChatMessage>,
        currentTokens: Int,
        maxTokens: Int
    ): Boolean { ... }
    */

    // This function is moved to AIMessageManager
    /*
    suspend fun summarizeMemory(messages: List<ChatMessage>) { ... }
    */
    
    /**
     * 找到合适的总结插入位置。
     * 新的逻辑是，总结应该插入在上一个已完成对话轮次的末尾，
     * 即最后一条AI消息之后。
     */
    fun findProperSummaryPosition(messages: List<ChatMessage>): Int {
        // 从后往前找，找到最近的一条AI消息的索引。
        val lastAiMessageIndex = messages.indexOfLast { it.sender == "ai" }

        // 摘要应该被放置在最后一条AI消息之后，这标志着一个完整对话轮次的结束。
        // 如果没有找到AI消息（例如，在聊天的开始），lastAiMessageIndex将是-1，
        // 我们将在索引0处插入，这是正确的行为。
        return lastAiMessageIndex + 1
    }

    /** 切换是否显示聊天历史选择器 */
    fun toggleChatHistorySelector() {
        _showChatHistorySelector.value = !_showChatHistorySelector.value
    }

    /** 显示或隐藏聊天历史选择器 */
    fun showChatHistorySelector(show: Boolean) {
        _showChatHistorySelector.value = show
    }

    // This function is moved to AIMessageManager and renamed to getMemoryFromMessages
    /*
    fun getMemory(includePlanInfo: Boolean = true): List<Pair<String, String>> { ... }
    */

    /** 获取EnhancedAIService实例 */
    private fun getEnhancedAiService(): EnhancedAIService? {
        // 使用构造函数中传入的callback获取EnhancedAIService实例
        return getEnhancedAiService.invoke()
    }

    /** 通过回调获取当前token统计数据 */
    private fun getCurrentTokenCounts(): Pair<Long, Long> {
        // 使用构造函数中传入的回调获取当前token统计数据
        val stats = getChatStatistics()
        return Pair(stats.first, stats.second)
    }
}

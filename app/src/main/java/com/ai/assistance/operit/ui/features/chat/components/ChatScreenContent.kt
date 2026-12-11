package com.ai.assistance.operit.ui.features.chat.components

import com.ai.assistance.operit.ui.features.orbit.OrbitAwareAlertDialog
import com.ai.assistance.operit.ui.features.orbit.LocalOrbitChatAppearance
import com.ai.assistance.operit.ui.features.orbit.orbitDismissLayer
import android.annotation.SuppressLint
import android.content.ActivityNotFoundException
import android.content.Intent
import android.net.Uri
import com.ai.assistance.operit.util.AppLogger
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowBack
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import androidx.core.content.FileProvider
import com.ai.assistance.operit.data.model.ChatHistory
import com.ai.assistance.operit.data.model.ChatMessage
import com.ai.assistance.operit.data.model.ActivePrompt

import com.ai.assistance.operit.data.preferences.UserPreferencesManager
import com.ai.assistance.operit.data.repository.ChatHistoryManager
import com.ai.assistance.operit.ui.features.chat.viewmodel.ChatViewModel
import com.ai.assistance.operit.ui.features.chat.viewmodel.ChatHistoryDisplayMode
import com.ai.assistance.operit.ui.features.chat.components.style.bubble.BubbleImageStyleConfig
import com.ai.assistance.operit.ui.features.chat.components.style.bubble.BubbleStyleChatMessage
import com.ai.assistance.operit.ui.features.chat.components.style.cursor.CursorStyleChatMessage
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import androidx.compose.material.icons.filled.Cancel
import androidx.compose.material.icons.filled.CheckCircle
import androidx.compose.material.icons.filled.Close
import androidx.compose.material.icons.filled.Pause
import androidx.compose.material.icons.filled.PlayArrow
import androidx.compose.material.icons.filled.Stop
import androidx.compose.material.icons.filled.SelectAll
import androidx.compose.material.icons.filled.Send
import androidx.compose.material.icons.filled.Share
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.TextFieldDefaults
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.InputChip
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.window.Dialog
import androidx.compose.material.icons.filled.Delete
import androidx.compose.ui.res.stringResource
import com.ai.assistance.operit.R
import com.ai.assistance.operit.ui.features.chat.components.MessageEditor
import com.ai.assistance.operit.ui.main.screens.GestureStateHolder
import kotlin.math.roundToInt

/**
 * 待确认的撤回请求。索引与"是否丢弃工具轮次"一起写入，避免连续点击时两次异步判断互相覆盖。
 */
private data class MessageRevertRequest(
    val index: Int,
    val removesToolCalls: Boolean,
    val editedContent: String? = null,
    val targetTimestamp: Long? = null,
    /** For an edit: the history the confirmation was read from; the edit fails if it changed. */
    val tail: com.ai.assistance.operit.data.dao.ChatContentDao.TailMark? = null,
    /** For an edit: the chat and the text the row had when the editor opened. */
    val chatId: String? = null,
    val originalContent: String? = null,
)

/** The row an editor was opened on, fixed then, so a later window refresh cannot swap it. */
private data class EditTarget(val chatId: String, val timestamp: Long, val originalContent: String)

@SuppressLint("UnusedBoxWithConstraintsScope")
@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun ChatScreenContent(
        modifier: Modifier = Modifier,
        admissionAllowed: () -> Boolean,
        paddingValues: PaddingValues,
        bottomInset: Dp = 0.dp,
         actualViewModel: ChatViewModel,
         enableMessageDialogs: Boolean = true,
         readOnlyTranscript: Boolean = false,
         // Read the chat with its tool details, but offer nothing that rewrites it.
         lockTranscript: Boolean = false,
         // The chat this screen was asked to show (a host such as Orbit sets it); until the shared chat
         // has switched to it, the previous chat is not drawn under the host's look.
         expectedChatId: String? = null,
         enableToolDetailDialogs: Boolean? = null,  // 工具详情弹窗开关，null 时跟随 enableDialogs
         showChatHistorySelector: Boolean,
        chatHistory: List<ChatMessage>,
        isLoading: Boolean,
        userMessageColor: Color,
        aiMessageColor: Color,
        userTextColor: Color,
        aiTextColor: Color,
        systemMessageColor: Color,
        systemTextColor: Color,
        thinkingBackgroundColor: Color,
        thinkingTextColor: Color,
        hasBackgroundImage: Boolean,
        editingMessageIndex: MutableState<Int?>,
        editingMessageContent: MutableState<String>,
        chatScreenGestureConsumed: Boolean,
        onChatScreenGestureConsumed: (Boolean) -> Unit,
        currentDrag: Float,
        onCurrentDragChange: (Float) -> Unit,
        verticalDrag: Float,
        onVerticalDragChange: (Float) -> Unit,
        dragThreshold: Float,
        autoScrollToBottom: Boolean,
        onAutoScrollToBottomChange: (Boolean) -> Unit,
        coroutineScope: CoroutineScope,
        chatHistories: List<ChatHistory>,
        currentChatId: String,
        chatHeaderTransparent: Boolean,
        chatHeaderHistoryIconColor: Int?,
          chatHeaderPipIconColor: Int?,
          chatHeaderOverlayMode: Boolean,
        chatStyle: ChatStyle,
        cursorUserBubbleLiquidGlass: Boolean = false,
        cursorUserBubbleWaterGlass: Boolean = false,
        bubbleUserBubbleLiquidGlass: Boolean = false,
        bubbleUserBubbleWaterGlass: Boolean = false,
        bubbleAiBubbleLiquidGlass: Boolean = false,
        bubbleAiBubbleWaterGlass: Boolean = false,
        historyListState: LazyListState,
        showCharacterSelector: Boolean,
        onShowCharacterSelectorChange: (Boolean) -> Unit,
        onSwitchCharacter: (CharacterSelectorTarget) -> Unit,
        onOpenCharacterSettings: () -> Unit,
        onExitHiddenReadingAuditRun: () -> Unit,
        chatAreaHorizontalPadding: Float = 16f,
        bubbleUserImageStyle: BubbleImageStyleConfig? = null,
        bubbleAiImageStyle: BubbleImageStyleConfig? = null,
        bubbleUserRoundedCornersEnabled: Boolean = true,
        bubbleAiRoundedCornersEnabled: Boolean = true,
        bubbleUserContentPaddingLeft: Float = 12f,
        bubbleUserContentPaddingRight: Float = 12f,
        bubbleAiContentPaddingLeft: Float = 12f,
        bubbleAiContentPaddingRight: Float = 12f,
        showChatFloatingDotsAnimation: Boolean = true,
        headerContent: (@Composable () -> Unit)? = null,
        configurationNotice: @Composable () -> Unit = {},
        /**
         * Set on an audit record page: the subagent header only goes back, or to another record of
         * the same batch through this (the page checks it before showing it).
         */
        onPickRecord: ((String) -> Unit)? = null,
) {
    val density = LocalDensity.current
    var headerHeight by remember { mutableStateOf(0.dp) }

    // Multi-select mode state
    var isMultiSelectMode by remember { mutableStateOf(false) }
    if (isMultiSelectMode) DisposableEffect(currentChatId) {
        val viewport = com.ai.assistance.operit.services.core.TranscriptViewport
        viewport.beginSelection(currentChatId)
        onDispose { viewport.endSelection(currentChatId) }
    }
    val selectionScope = androidx.compose.runtime.rememberCoroutineScope()
    val transcriptSelection = remember(currentChatId) { TranscriptSelection(selectionScope) }
    var selectedMessageIndices by transcriptSelection.forMessages(chatHistory)
    // An Orbit chat selects only the messages it shows; its bar copies, shares and keeps them.
    val orbitMessageHost = if (LocalOrbitChatLook.current) {
        com.ai.assistance.operit.ui.features.orbit.LocalOrbitMessageHost.current
    } else null
    val currentOrbitHost = androidx.compose.runtime.rememberUpdatedState(orbitMessageHost)
    // Sharing picked Orbit messages draws them as one picture, with the bubbles this chat shows.
    val shareOrbitPicture = orbitMessageHost?.let { host ->
        com.ai.assistance.operit.ui.features.orbit.rememberOrbitPictureShare(host, chatAreaHorizontalPadding.dp) { message ->
            when (chatStyle) {
                ChatStyle.CURSOR -> CursorStyleChatMessage(
                    message = message,
                    userMessageColor = userMessageColor,
                    userMessageLiquidGlassEnabled = cursorUserBubbleLiquidGlass,
                    userMessageWaterGlassEnabled = cursorUserBubbleWaterGlass,
                    aiMessageColor = aiMessageColor,
                    userTextColor = userTextColor,
                    aiTextColor = aiTextColor,
                    systemMessageColor = systemMessageColor,
                    systemTextColor = systemTextColor,
                    thinkingBackgroundColor = thinkingBackgroundColor,
                    thinkingTextColor = thinkingTextColor,
                    supportToolMarkup = true,
                    enableDialogs = false,
                )
                ChatStyle.BUBBLE -> BubbleStyleChatMessage(
                    message = message,
                    userMessageColor = userMessageColor,
                    aiMessageColor = aiMessageColor,
                    userTextColor = userTextColor,
                    aiTextColor = aiTextColor,
                    systemMessageColor = systemMessageColor,
                    systemTextColor = systemTextColor,
                    userMessageLiquidGlassEnabled = bubbleUserBubbleLiquidGlass,
                    userMessageWaterGlassEnabled = bubbleUserBubbleWaterGlass,
                    aiMessageLiquidGlassEnabled = bubbleAiBubbleLiquidGlass,
                    aiMessageWaterGlassEnabled = bubbleAiBubbleWaterGlass,
                    userBubbleImageStyle = bubbleUserImageStyle,
                    aiBubbleImageStyle = bubbleAiImageStyle,
                    bubbleUserRoundedCornersEnabled = bubbleUserRoundedCornersEnabled,
                    bubbleAiRoundedCornersEnabled = bubbleAiRoundedCornersEnabled,
                    bubbleUserContentPaddingLeft = bubbleUserContentPaddingLeft,
                    bubbleUserContentPaddingRight = bubbleUserContentPaddingRight,
                    bubbleAiContentPaddingLeft = bubbleAiContentPaddingLeft,
                    bubbleAiContentPaddingRight = bubbleAiContentPaddingRight,
                    enableDialogs = false,
                )
            }
        }
    }
    // Where "select to here" starts: the message picked last, else the picked one nearest.
    var selectionAnchor by remember(currentChatId) { mutableStateOf<Long?>(null) }
    // A reply of several bubbles can be picked in part: its picked bubbles, by message time. A reply
    // picked whole has no entry.
    var selectedMessagePieces by remember(currentChatId) { mutableStateOf(emptyMap<Long, Set<Int>>()) }
    val pickContext = LocalContext.current
    // The bubble picked last, with its reply's time: "select to here" goes on from it.
    var selectionAnchorPiece by remember(currentChatId) { mutableStateOf<Pair<Long, Int>?>(null) }
    val pickMessagePieces: (Int, Set<Int>, Int) -> Unit = { index, pieces, count ->
        chatHistory.getOrNull(index)?.timestamp?.let { stamp ->
            val stamps = transcriptSelection.timestamps
            val inSelection = stamp in stamps
            val before = selectedMessagePieces[stamp] ?: if (inSelection) (0 until count).toSet() else emptySet()
            selectedMessagePieces =
                if (pieces.isEmpty() || pieces.size >= count) selectedMessagePieces - stamp
                else selectedMessagePieces + (stamp to pieces)
            // The selection is copied only when the reply goes in or out of it.
            if (pieces.isEmpty() && inSelection) transcriptSelection.remove(stamp)
            else if (pieces.isNotEmpty() && !inSelection) transcriptSelection.add(stamp)
            // Only a bubble newly picked moves where "select to here" starts.
            (pieces - before).singleOrNull()?.let { added ->
                selectionAnchor = stamp
                selectionAnchorPiece = stamp to added
            }
        }
    }
    fun selectable(message: ChatMessage) = (message.sender == "user" || message.sender == "ai") &&
        (orbitMessageHost == null || !OrbitSpeech.hidden(message))
    // Only the plain chat's "select all" needs every selectable message, and only while selecting.
    val selectableMessageIndices = remember(chatHistory, orbitMessageHost != null, isMultiSelectMode) {
        if (!isMultiSelectMode || orbitMessageHost != null) emptySet()
        else chatHistory.indices.filterTo(LinkedHashSet()) { selectable(chatHistory[it]) }
    }
    // Another Orbit chat on screen starts with nothing selected.
    LaunchedEffect(currentChatId) {
        if (orbitMessageHost != null) isMultiSelectMode = false
    }
    // Worked out off the main thread from the selection as it was, and applied only if it is
    // still the same: a range may span a long stretch of the chat.
    var rangeJob by remember(currentChatId) { mutableStateOf<kotlinx.coroutines.Job?>(null) }
    // A copy, share or keep waiting for "select to here" to finish; only one at a time.
    var pickedExportJob by remember(currentChatId) { mutableStateOf<kotlinx.coroutines.Job?>(null) }
    // Another chat on screen: work still waiting on this chat's selection stops with it.
    DisposableEffect(currentChatId) {
        onDispose {
            rangeJob?.cancel()
            pickedExportJob?.cancel()
        }
    }
    val selectRangeTo: (Int) -> Unit = range@{ target ->
        // While picked messages are being copied, shared or kept, the selection stays as it is.
        if (pickedExportJob?.isActive == true) return@range
        val history = chatHistory
        val stamps = transcriptSelection.timestamps
        val piecesNow = selectedMessagePieces
        val anchor = selectionAnchor
        val anchorPiece = selectionAnchorPiece
        // The last tap wins: a range still being worked out is dropped.
        rangeJob?.cancel()
        rangeJob = orbitMessageHost?.scope?.launch {
            val result = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
                // The anchor is found directly; only without it is the whole selection looked through.
                val from = anchor?.takeIf { it in stamps }?.let { TranscriptSelection.find(history, it) }?.takeIf { it >= 0 }
                    ?: TranscriptSelection.indicesOf(history, stamps).minByOrNull { kotlin.math.abs(it - target) }
                    ?: return@withContext null
                val low = minOf(from, target)
                val high = maxOf(from, target)
                val grownStamps = HashSet(stamps)
                for (i in low..high) {
                    if ((i - low) % 1024 == 0) ensureActive()
                    history.getOrNull(i)?.takeIf(::selectable)?.let { grownStamps += it.timestamp }
                }
                // Every reply in the range is picked whole, but the one it starts from: picked in
                // part, it gains the bubbles from the one picked last on toward the range.
                val grownPieces = if (piecesNow.isEmpty()) piecesNow else {
                    val start = history.getOrNull(from)
                    val lowStamp = history.getOrNull(low)?.timestamp
                    val highStamp = history.getOrNull(high)?.timestamp
                    piecesNow.mapNotNull { (stamp, set) ->
                        when {
                            stamp == start?.timestamp && set.isNotEmpty() -> {
                                val count = com.ai.assistance.operit.ui.features.orbit.OrbitMessageActions.bubbleCount(pickContext, start)
                                val last = anchorPiece?.takeIf { it.first == stamp && it.second in set }?.second
                                val grown = set + if (target > from) (last ?: set.min()) until count
                                    else 0..(last ?: set.max())
                                if (grown.size >= count) null else stamp to grown
                            }
                            lowStamp != null && highStamp != null && stamp in lowStamp..highStamp -> null
                            else -> stamp to set
                        }
                    }.toMap()
                }
                // Made into the selection's own set here, so the main thread only swaps it in.
                Triple(PickedTimes.of(grownStamps), grownPieces, history.getOrNull(target)?.timestamp)
            } ?: return@launch
            if (transcriptSelection.timestamps === stamps && selectedMessagePieces === piecesNow) {
                transcriptSelection.replace(result.first)
                selectedMessagePieces = result.second
                selectionAnchor = result.third
                selectionAnchorPiece = null
            }
        }
    }
    // In an Orbit the selection bar follows the back swipe down before selecting ends.
    val selectionBack = com.ai.assistance.operit.ui.features.orbit.rememberOrbitBackMotion()
    com.ai.assistance.operit.ui.features.orbit.OrbitBackHandler(
        selectionBack, enabled = orbitMessageHost != null && isMultiSelectMode,
    ) {
        rangeJob?.cancel()
        pickedExportJob?.cancel()
        selectionAnchorPiece = null
        isMultiSelectMode = false
        selectedMessageIndices = emptySet()
        selectedMessagePieces = emptyMap()
    }
    var isGeneratingImage by remember { mutableStateOf(false) }
    var showSharePreviewDialog by remember { mutableStateOf(false) }
    var showDeleteSelectedConfirmDialog by remember { mutableStateOf(false) }
    var sharePreviewUri by remember { mutableStateOf<Uri?>(null) }
    var sharePreviewThinkingExpanded by remember { mutableStateOf(false) }
    var sharePreviewExpandThinkToolsGroups by remember { mutableStateOf(false) }
    var sharePreviewIncludeBackground by remember { mutableStateOf(hasBackgroundImage) }
    var sharePreviewBorderWidth by remember { mutableStateOf(1.5f) }

    // Export state
    val context = LocalContext.current
    var showExportPlatformDialog by remember { mutableStateOf(false) }
    var showAndroidExportDialog by remember { mutableStateOf(false) }
    var showWindowsExportDialog by remember { mutableStateOf(false) }
    var showExportProgressDialog by remember { mutableStateOf(false) }
    var exportJob by remember { mutableStateOf<kotlinx.coroutines.Job?>(null) }
    DisposableEffect(exportJob) {
        val completion = exportJob?.invokeOnCompletion {
            if (it is kotlinx.coroutines.CancellationException) showExportProgressDialog = false
        }
        onDispose { completion?.dispose() }
    }
    var showExportCompleteDialog by remember { mutableStateOf(false) }
    var exportProgress by remember { mutableStateOf(0f) }
    var exportStatus by remember { mutableStateOf("") }
    var exportSuccess by remember { mutableStateOf(false) }
    var exportFilePath by remember { mutableStateOf<String?>(null) }
    var exportErrorMessage by remember { mutableStateOf<String?>(null) }
    var webContentDir by remember { mutableStateOf<File?>(null) }
    var editingMessageType by remember { mutableStateOf<String?>(null) }
    var editingTarget by remember { mutableStateOf<EditTarget?>(null) }
    // 这一轮回复里的协作消息：它们各自是独立消息，编辑器里按发生顺序作为内容片段呈现。
    val editingMemoryFragments = remember { mutableStateOf<List<MemoryEditFragment>>(emptyList()) }
    var pendingRollback by remember { mutableStateOf<MessageRevertRequest?>(null) }
    var pendingRewind by remember { mutableStateOf<MessageRevertRequest?>(null) }
    // The edit-and-resend check lives with this screen: if the screen goes while it reads, the
    // check is cancelled and the edit goes back to its chat instead of to a confirmation no one sees.
    val editCheckScope = rememberCoroutineScope()
    // One edit-and-resend at a time: a second one while a check or confirmation waits goes back to its chat.
    val editCheckJob = remember { arrayOfNulls<kotlinx.coroutines.Job>(1) }
    var memorySaveInFlight by remember { mutableStateOf(false) }
    /** A confirmation that can no longer be shown here: its edit goes back to its own chat, said once. */
    fun dropPendingRewind() {
        val pending = pendingRewind ?: return
        pendingRewind = null
        val chatId = pending.chatId
        val edited = pending.editedContent
        if (chatId != null && edited != null) actualViewModel.refuseEditResend(chatId, edited)
    }
    LaunchedEffect(currentChatId) {
        if (pendingRewind?.chatId != currentChatId) dropPendingRewind()
    }
    // The screen going away with a confirmation still shown: its edit goes back to its chat.
    DisposableEffect(Unit) {
        onDispose { dropPendingRewind() }
    }
    val hasOlderDisplayHistory by actualViewModel.hasOlderDisplayHistory.collectAsState()
    val processMetadata by actualViewModel.processMetadata.collectAsState()
    val displayedChatId by actualViewModel.displayedChatId.collectAsState()
    val openingChatId by actualViewModel.openingChatId.collectAsState()
    val initialLoadFailure by actualViewModel.initialLoadFailure.collectAsState()
    val retryTranscript: (() -> Unit)? = initialLoadFailure?.takeIf {
        it.matchesSelection(currentChatId, openingChatId, expectedChatId)
    }?.let { failure -> { actualViewModel.retryInitialLoad(failure) } }
    val hasNewerDisplayHistory by actualViewModel.hasNewerDisplayHistory.collectAsState()
    val isLoadingDisplayWindow by actualViewModel.isLoadingDisplayWindow.collectAsState()
    val transcriptReady = displayedChatId == currentChatId && (openingChatId == null || openingChatId == currentChatId) &&
        (expectedChatId == null || currentChatId == expectedChatId)
    val developerView = lockTranscript && LocalShowHiddenChatRows.current && transcriptReady
    // Orbit's own look leaves the rows it does not draw (a task's hidden wake-up message, a quiet
    // reply) out of the shared window as it pages past them; the developer view loads them back.
    // Its opening slide waits for that first fill, so the slide shows them too.
    val devFilling = remember(currentChatId, developerView) { mutableStateOf(developerView) }
    val devWindowShape = if (developerView) {
        Triple(chatHistory.firstOrNull()?.timestamp, chatHistory.lastOrNull()?.timestamp, chatHistory.size)
    } else null
    LaunchedEffect(developerView, currentChatId, devWindowShape) {
        if (!developerView) return@LaunchedEffect
        // Waits out a page being read or a change made meanwhile; after a few tries the window's next
        // change tries again, and the opening slide stops waiting.
        repeat(20) {
            val done = try {
                actualViewModel.fillDeveloperWindow(currentChatId) !=
                    com.ai.assistance.operit.services.core.ChatHistoryDelegate.DeveloperFill.RETRY
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                // Tried again like a busy window, so one failed read does not leave the holes.
                com.ai.assistance.operit.util.AppLogger.e("ChatScreenContent", "Developer view could not fill the window", e)
                false
            }
            if (done) {
                devFilling.value = false
                return@LaunchedEffect
            }
            kotlinx.coroutines.delay(150)
        }
        devFilling.value = false
    }
    val outerPreparing = LocalTranscriptPreparing.current
    val transcriptPreparing = if (developerView && outerPreparing != null) {
        val inner = remember(outerPreparing) { mutableStateOf(true) }
        LaunchedEffect(outerPreparing, inner, devFilling) {
            snapshotFlow { inner.value || devFilling.value }.collect { outerPreparing.value = it }
        }
        inner
    } else outerPreparing
    // The floating window may be showing the same core. Its physical page stays intact while the
    // developer view also shows the final answer of a process cut by that page.
    val displayedRows = if (developerView) key(currentChatId) {
        val timestamps = remember(chatHistory) { chatHistory.mapTo(hashSetOf()) { it.timestamp } }
        val missing = remember(timestamps, processMetadata) {
            actualViewModel.missingOrbitProcessFinals(currentChatId, timestamps)
        }
        if (missing.isEmpty()) chatHistory else {
            val manager = remember(context) { ChatHistoryManager.getInstance(context) }
            val reload by actualViewModel.historyReload.collectAsState()
            val finals by key(missing) {
                produceState(emptyList<ChatMessage>(), processMetadata, reload) {
                    value = manager.loadChatMessagesByTimestamps(currentChatId, missing)
                }
            }
            remember(chatHistory, finals) {
                if (finals.isEmpty()) chatHistory else (chatHistory + finals).sortedBy { it.timestamp }
            }
        }
    } else chatHistory
    val loadProcess: suspend (Long, Boolean) -> Unit = if (developerView) {
        { key, earlier -> actualViewModel.loadDeveloperTranscriptProcess(currentChatId, key, earlier) }
    } else actualViewModel::loadTranscriptProcess
    
    // 监听朗读状态
    val isSpeechSessionActive by actualViewModel.isSpeechSessionActive.collectAsState()
    val isSpeechPaused by actualViewModel.isSpeechPaused.collectAsState()
    val isAutoReadEnabled by actualViewModel.isAutoReadEnabled.collectAsState()
    val transcriptLocked = readOnlyTranscript || lockTranscript
    LaunchedEffect(transcriptLocked) {
        if (transcriptLocked) {
            isMultiSelectMode = false
            selectedMessageIndices = emptySet()
            editingMessageIndex.value = null
            editingMemoryFragments.value = emptyList()
            pendingRollback = null
            dropPendingRewind()
        }
    }
    LaunchedEffect(isSpeechSessionActive, isSpeechPaused, isAutoReadEnabled) {
        AppLogger.d(
            "ChatScreenContent",
            "speechControls session=$isSpeechSessionActive paused=$isSpeechPaused autoRead=$isAutoReadEnabled visible=${isSpeechSessionActive || isSpeechPaused || isAutoReadEnabled}"
        )
    }
    // 打开编辑器的那一刻才去读这一轮的协作消息，所以回调本身可以一直复用，不受转录刷新影响。
    val latestChatHistory by rememberUpdatedState(chatHistory)
    val latestChatId by rememberUpdatedState(currentChatId)
    val latestTranscriptLocked by rememberUpdatedState(transcriptLocked)
    val latestAdmission by rememberUpdatedState(admissionAllowed)
    val orbitLookForEdit by rememberUpdatedState(LocalOrbitChatLook.current)
    val onSelectMessageToEditCallback = remember(
        editingMessageIndex,
        editingMessageContent,
        editingMemoryFragments,
    ) {
        { index: Int, message: ChatMessage, senderType: String ->
            // An Orbit chat shows messages without their thinking and tool calls; the editor must
            // still get the whole stored message, or saving would drop them.
            // Other chats already show the stored messages and are left as they are.
            val storedByTime =
                if (orbitLookForEdit) actualViewModel.chatHistory.value.associateBy { it.timestamp } else emptyMap()
            val stored = storedByTime[message.timestamp]
            val source =
                if (orbitLookForEdit) latestChatHistory.map { shown -> storedByTime[shown.timestamp] ?: shown }
                else latestChatHistory
            editingMessageIndex.value = index
            editingMessageContent.value = (stored ?: message).content
            editingMessageType = senderType
            editingTarget = EditTarget(latestChatId, message.timestamp, (stored ?: message).content)
            editingMemoryFragments.value =
                if (senderType == "ai") {
                    collaborationMemoryFragments(source, index, includeAssistant = true)
                } else {
                    emptyList()
                }
        }
    }

    val activeRunStartedAt by actualViewModel.activeRunStartedAt.collectAsState()
    val orbitUserWaiting = if (LocalOrbitChatLook.current && !LocalOrbitChatAppearance.current.detailedRunStatus) {
        currentChatId in actualViewModel.userWaitingChatIds.collectAsState().value
    } else false
    val summaryHeldSends by actualViewModel.summaryHeldSends.collectAsState()
    // Messages handed to Orbit's running turn: shown as sent at once, until their chat rows are in.
    val pendingQueueStates by actualViewModel.pendingMessageQueueStates.collectAsState()
    // Sent here while the floating window's runtime runs Orbit's reply: they go through that runtime,
    // and show here the same way until their rows are in.
    val floatingSends by com.ai.assistance.operit.services.floating.FloatingOrbit.sending.collectAsState()
    val steeringSends = remember(pendingQueueStates, floatingSends, currentChatId, chatHistory) {
        val queued = pendingQueueStates[currentChatId]?.messages?.filter { it.isSteering }.orEmpty()
        val newestUser = chatHistory.lastOrNull { it.sender == "user" }?.timestamp ?: Long.MIN_VALUE
        // In the order they were sent, wherever from: the rows come in that order.
        (queued + floatingSends
            .filter { it.chatId == currentChatId && (it.sentSince == null || newestUser < it.sentSince) }
            .map {
                com.ai.assistance.operit.ui.features.chat.components.style.input.common.PendingQueueMessageItem(
                    id = Long.MIN_VALUE / 2 - it.id, text = it.content, isSteering = true,
                    savedAt = it.savedAt, steeringText = it.content, steeringAt = it.at,
                )
            }).sortedBy { it.steeringAt }
    }
    // The rows only see this chat's unsent messages; another chat's change keeps the same value.
    // The developer view keeps them too, to show which messages never went out.
    val unsentInChat = if ((orbitMessageHost != null || LocalShowHiddenChatRows.current) && !transcriptLocked) {
        val failedFlow = remember { com.ai.assistance.operit.core.chat.ChatSendFailures.failed(context) }
        val failed by failedFlow.collectAsState()
        val timestamps = failed[currentChatId].orEmpty()
        val latestScroll by androidx.compose.runtime.rememberUpdatedState(onAutoScrollToBottomChange)
        remember(timestamps, actualViewModel, currentChatId, admissionAllowed) {
            OrbitUnsentMessages(timestamps) { message ->
                // Follow the chat again, so the reply that comes is in view.
                if (actualViewModel.resendUnsentMessage(currentChatId, message, admissionAllowed)) latestScroll(true)
            }
        }
    } else null
    val developerActions = if (developerView && !readOnlyTranscript && expectedChatId == currentChatId &&
        LocalOrbitReadOnlyChannel.current == null && com.ai.assistance.operit.ui.main.components.LocalIsCurrentScreen.current &&
        com.ai.assistance.operit.ui.features.chat.screens.LocalOrbitDeveloperMode.current &&
        actualViewModel.ownsDeveloperChat(currentChatId)
    ) key(actualViewModel, currentChatId) {
        val lastReply = remember(displayedRows, hasNewerDisplayHistory) { lastOrbitReply(displayedRows, hasNewerDisplayHistory) }
        val reload by actualViewModel.historyReload.collectAsState()
        rememberOrbitDeveloperActions(currentChatId, actualViewModel, lastReply, reload, onAutoScrollToBottomChange)
    } else null
    androidx.compose.runtime.CompositionLocalProvider(
        LocalOrbitDeveloperActions provides developerActions,
        com.ai.assistance.operit.ui.common.dynamicui.LocalDynamicUiSubmit provides
            if (transcriptLocked) null else { owner, text -> actualViewModel.submitDynamicUi(owner, text, admissionAllowed) },
        com.ai.assistance.operit.ui.features.orbit.LocalOrbitOptionSend provides
            if (transcriptLocked) null else { id, text, waiting, onLost ->
                actualViewModel.sendOrbitOption(id, text, waiting, onLost, admissionAllowed)
            },
        LocalOrbitUnsentMessages provides unsentInChat,
        LocalTranscriptPreparing provides transcriptPreparing,
    ) {
    Box(modifier = modifier.fillMaxSize().padding(paddingValues)) {
        // A page's own header (Orbit's) always floats over the chat: messages slide softly under
        // its fade instead of stopping at a hard edge, whatever the chat header settings are.
        if ((chatHeaderOverlayMode && chatHeaderTransparent) || headerContent != null) {
            // 覆盖模式：Header浮动在ChatArea之上
            Box(modifier = Modifier.fillMaxSize()) {
                ChatArea(
                        chatHistory = displayedRows,
                        currentChatId = currentChatId,
                        isLoading = isLoading,
                        activeRunStartedAt = activeRunStartedAt[currentChatId],
                        orbitUserWaiting = orbitUserWaiting,
                        summaryHeldSend = summaryHeldSends[currentChatId],
                        steeringSends = steeringSends,
                        enableDialogs = enableMessageDialogs && !readOnlyTranscript,
                        allowTranscriptMutation = !transcriptLocked,
                        enableToolDetailDialogs = enableToolDetailDialogs ?: enableMessageDialogs,
                        userMessageColor = userMessageColor,
                        aiMessageColor = aiMessageColor,
                        userTextColor = userTextColor,
                        aiTextColor = aiTextColor,
                        systemMessageColor = systemMessageColor,
                        systemTextColor = systemTextColor,
                        thinkingBackgroundColor = thinkingBackgroundColor,
                        thinkingTextColor = thinkingTextColor,
                        hasBackgroundImage = hasBackgroundImage,
                        modifier = Modifier.fillMaxSize(),
                        onSelectMessageToEdit = onSelectMessageToEditCallback,
                        onDeleteMessage = { index -> actualViewModel.deleteMessage(index) },
                        onDeleteCurrentMessageVariant = { index ->
                            actualViewModel.deleteCurrentMessageVariant(index)
                        },
                        onDeleteMessagesFrom = { index -> actualViewModel.deleteMessagesFrom(index) },
                        onRollbackToMessage = { index ->
                            coroutineScope.launch {
                                pendingRollback =
                                    MessageRevertRequest(
                                        index = index,
                                        removesToolCalls =
                                            actualViewModel.willRevertDropToolCalls(index),
                                    )
                            }
                        },
                        onRegenerateMessage = { index -> actualViewModel.regenerateSingleAiMessage(index) },
                        onSwitchMessageVariant = { index, targetVariantIndex ->
                            actualViewModel.switchMessageVariant(index, targetVariantIndex)
                        },
                        onSpeakMessage = { content -> actualViewModel.speakMessage(content) },
                        onAutoReadMessage = { content -> actualViewModel.enableAutoReadAndSpeak(content) },
                        onReplyToMessage = { message -> actualViewModel.setReplyToMessage(message, currentChatId) },
                        onToggleFavoriteMessage = { timestamp, isFavorite ->
                            actualViewModel.setMessageFavorite(timestamp, isFavorite)
                        },
                        onCreateBranch = { timestamp -> actualViewModel.createBranch(timestamp) },
                        onInsertSummary = { message -> actualViewModel.insertSummary(message) },
                        onMentionRoleFromAvatar = { roleName -> actualViewModel.insertRoleMention(roleName, currentChatId) },
                        autoScrollToBottom = autoScrollToBottom,
                        onAutoScrollToBottomChange = onAutoScrollToBottomChange,
                        hasOlderDisplayHistory = hasOlderDisplayHistory,
                        processMetadata = processMetadata,
                        onLoadProcess = loadProcess,
                        transcriptReady = transcriptReady,
                        onRetryTranscript = retryTranscript,
                        hasNewerDisplayHistory = hasNewerDisplayHistory,
                        isLoadingDisplayWindow = isLoadingDisplayWindow,
                        onLoadOlderDisplayWindow = actualViewModel::loadOlderMessagesForCurrentChat,
                        onLoadNewerDisplayWindow = actualViewModel::loadNewerMessagesForCurrentChat,
                        onShowLatestDisplayWindow = {
                            actualViewModel.showLatestMessagesForCurrentChat()
                        },
                        loadMessageLocatorEntries = { chatId, query ->
                            actualViewModel.loadChatMessageLocatorPreviews(chatId, query)
                        },
                        onRevealMessageForLocator = { targetTimestamp ->
                            actualViewModel.revealMessageForCurrentChat(targetTimestamp)
                        },
                        topPadding = headerHeight,
                        bottomPadding = bottomInset,
                        chatStyle = chatStyle,
                        cursorUserBubbleLiquidGlass = cursorUserBubbleLiquidGlass,
                        cursorUserBubbleWaterGlass = cursorUserBubbleWaterGlass,
                        bubbleUserBubbleLiquidGlass = bubbleUserBubbleLiquidGlass,
                        bubbleUserBubbleWaterGlass = bubbleUserBubbleWaterGlass,
                        bubbleAiBubbleLiquidGlass = bubbleAiBubbleLiquidGlass,
                        bubbleAiBubbleWaterGlass = bubbleAiBubbleWaterGlass,
                        isMultiSelectMode = isMultiSelectMode,
                        selectedTimestamps = transcriptSelection.timestamps,
                        onToggleMultiSelectMode = { initialIndex ->
                            isMultiSelectMode = !isMultiSelectMode
                            selectedMessagePieces = emptyMap()
                            selectionAnchorPiece = null
                            rangeJob?.cancel()
                            pickedExportJob?.cancel()
                            if (!isMultiSelectMode) {
                                selectedMessageIndices = emptySet()
                            } else if (initialIndex != null) {
                                // 进入多选模式时，自动选中触发的消息
                                selectedMessageIndices = setOf(initialIndex)
                                selectionAnchor = chatHistory.getOrNull(initialIndex)?.timestamp
                            }
                        },
                        onToggleMessageSelection = { index ->
                            // By time, one message in or out: the rest of the selection is not touched.
                            chatHistory.getOrNull(index)?.timestamp?.let { stamp ->
                                selectedMessagePieces = selectedMessagePieces - stamp
                                if (stamp in transcriptSelection.timestamps) transcriptSelection.remove(stamp)
                                else {
                                    selectionAnchor = stamp
                                    selectionAnchorPiece = null
                                    transcriptSelection.add(stamp)
                                }
                            }
                        },
                        onSelectMessageRangeTo = if (orbitMessageHost != null) selectRangeTo else null,
                        selectedMessagePieces = selectedMessagePieces,
                        onPickMessagePieces = if (orbitMessageHost != null) pickMessagePieces else null,
                        horizontalPadding = chatAreaHorizontalPadding.dp,
                        bubbleUserImageStyle = bubbleUserImageStyle,
                        bubbleAiImageStyle = bubbleAiImageStyle,
                        bubbleUserRoundedCornersEnabled = bubbleUserRoundedCornersEnabled,
                        bubbleAiRoundedCornersEnabled = bubbleAiRoundedCornersEnabled,
                        bubbleUserContentPaddingLeft = bubbleUserContentPaddingLeft,
                        bubbleUserContentPaddingRight = bubbleUserContentPaddingRight,
                        bubbleAiContentPaddingLeft = bubbleAiContentPaddingLeft,
                        bubbleAiContentPaddingRight = bubbleAiContentPaddingRight,
                        showChatFloatingDotsAnimation = showChatFloatingDotsAnimation,
                )
                Column(
                    Modifier.onGloballyPositioned { coordinates ->
                        headerHeight = with(density) { coordinates.size.height.toDp() }
                    }
                ) {
                    headerContent?.invoke() ?: ChatScreenHeader(
                        actualViewModel = actualViewModel,
                        showChatHistorySelector = showChatHistorySelector,
                        chatHeaderTransparent = chatHeaderTransparent,
                        chatHeaderHistoryIconColor = chatHeaderHistoryIconColor,
                        chatHeaderPipIconColor = chatHeaderPipIconColor,
                        onExitHiddenReadingAuditRun = onExitHiddenReadingAuditRun,
                        onCharacterSwitcherClick = { onShowCharacterSelectorChange(true) },
                        onPickRecord = onPickRecord,
                    )
                    configurationNotice()
                }
            }
        } else {
            Column(modifier = Modifier.fillMaxSize()) {
                headerContent?.invoke() ?: ChatScreenHeader(
                        actualViewModel = actualViewModel,
                        showChatHistorySelector = showChatHistorySelector,
                        chatHeaderTransparent = chatHeaderTransparent,
                        chatHeaderHistoryIconColor = chatHeaderHistoryIconColor,
                        chatHeaderPipIconColor = chatHeaderPipIconColor,
                        onExitHiddenReadingAuditRun = onExitHiddenReadingAuditRun,
                        onCharacterSwitcherClick = { onShowCharacterSelectorChange(true) },
                        onPickRecord = onPickRecord,
                )
                configurationNotice()
                ChatArea(
                        chatHistory = displayedRows,
                        currentChatId = currentChatId,
                        isLoading = isLoading,
                        activeRunStartedAt = activeRunStartedAt[currentChatId],
                        orbitUserWaiting = orbitUserWaiting,
                        summaryHeldSend = summaryHeldSends[currentChatId],
                        steeringSends = steeringSends,
                        enableDialogs = enableMessageDialogs && !readOnlyTranscript,
                        allowTranscriptMutation = !transcriptLocked,
                        enableToolDetailDialogs = enableToolDetailDialogs ?: enableMessageDialogs,
                        userMessageColor = userMessageColor,
                        aiMessageColor = aiMessageColor,
                        userTextColor = userTextColor,
                        aiTextColor = aiTextColor,
                        systemMessageColor = systemMessageColor,
                        systemTextColor = systemTextColor,
                        thinkingBackgroundColor = thinkingBackgroundColor,
                        thinkingTextColor = thinkingTextColor,
                        hasBackgroundImage = hasBackgroundImage,
                        modifier = Modifier.fillMaxSize(),
                        onSelectMessageToEdit = onSelectMessageToEditCallback,
                        onDeleteMessage = { index -> actualViewModel.deleteMessage(index) },
                        onDeleteCurrentMessageVariant = { index ->
                            actualViewModel.deleteCurrentMessageVariant(index)
                        },
                        onDeleteMessagesFrom = { index -> actualViewModel.deleteMessagesFrom(index) },
                        onRollbackToMessage = { index ->
                            coroutineScope.launch {
                                pendingRollback =
                                    MessageRevertRequest(
                                        index = index,
                                        removesToolCalls =
                                            actualViewModel.willRevertDropToolCalls(index),
                                    )
                            }
                        },
                        onRegenerateMessage = { index -> actualViewModel.regenerateSingleAiMessage(index) },
                        onSwitchMessageVariant = { index, targetVariantIndex ->
                            actualViewModel.switchMessageVariant(index, targetVariantIndex)
                        },
                        onSpeakMessage = { content -> actualViewModel.speakMessage(content) },
                        onReplyToMessage = { message -> actualViewModel.setReplyToMessage(message, currentChatId) },
                        onToggleFavoriteMessage = { timestamp, isFavorite ->
                            actualViewModel.setMessageFavorite(timestamp, isFavorite)
                        },
                        onCreateBranch = { timestamp -> actualViewModel.createBranch(timestamp) },
                        onInsertSummary = { message -> actualViewModel.insertSummary(message) },
                        onAutoReadMessage = { content -> actualViewModel.enableAutoReadAndSpeak(content) },
                        onMentionRoleFromAvatar = { roleName -> actualViewModel.insertRoleMention(roleName, currentChatId) },
                        autoScrollToBottom = autoScrollToBottom,
                        onAutoScrollToBottomChange = onAutoScrollToBottomChange,
                        hasOlderDisplayHistory = hasOlderDisplayHistory,
                        processMetadata = processMetadata,
                        onLoadProcess = loadProcess,
                        transcriptReady = transcriptReady,
                        onRetryTranscript = retryTranscript,
                        hasNewerDisplayHistory = hasNewerDisplayHistory,
                        isLoadingDisplayWindow = isLoadingDisplayWindow,
                        onLoadOlderDisplayWindow = actualViewModel::loadOlderMessagesForCurrentChat,
                        onLoadNewerDisplayWindow = actualViewModel::loadNewerMessagesForCurrentChat,
                        onShowLatestDisplayWindow = {
                            actualViewModel.showLatestMessagesForCurrentChat()
                        },
                        loadMessageLocatorEntries = { chatId, query ->
                            actualViewModel.loadChatMessageLocatorPreviews(chatId, query)
                        },
                        onRevealMessageForLocator = { targetTimestamp ->
                            actualViewModel.revealMessageForCurrentChat(targetTimestamp)
                        },
                        bottomPadding = bottomInset,
                        chatStyle = chatStyle,
                        cursorUserBubbleLiquidGlass = cursorUserBubbleLiquidGlass,
                        cursorUserBubbleWaterGlass = cursorUserBubbleWaterGlass,
                        bubbleUserBubbleLiquidGlass = bubbleUserBubbleLiquidGlass,
                        bubbleUserBubbleWaterGlass = bubbleUserBubbleWaterGlass,
                        bubbleAiBubbleLiquidGlass = bubbleAiBubbleLiquidGlass,
                        bubbleAiBubbleWaterGlass = bubbleAiBubbleWaterGlass,
                        isMultiSelectMode = isMultiSelectMode,
                        selectedTimestamps = transcriptSelection.timestamps,
                        horizontalPadding = chatAreaHorizontalPadding.dp,
                        onToggleMultiSelectMode = { initialIndex ->
                            isMultiSelectMode = !isMultiSelectMode
                            selectedMessagePieces = emptyMap()
                            selectionAnchorPiece = null
                            rangeJob?.cancel()
                            pickedExportJob?.cancel()
                            if (!isMultiSelectMode) {
                                selectedMessageIndices = emptySet()
                            } else if (initialIndex != null) {
                                // 进入多选模式时，自动选中触发的消息
                                selectedMessageIndices = setOf(initialIndex)
                                selectionAnchor = chatHistory.getOrNull(initialIndex)?.timestamp
                            }
                        },
                        onToggleMessageSelection = { index ->
                            // By time, one message in or out: the rest of the selection is not touched.
                            chatHistory.getOrNull(index)?.timestamp?.let { stamp ->
                                selectedMessagePieces = selectedMessagePieces - stamp
                                if (stamp in transcriptSelection.timestamps) transcriptSelection.remove(stamp)
                                else {
                                    selectionAnchor = stamp
                                    selectionAnchorPiece = null
                                    transcriptSelection.add(stamp)
                                }
                            }
                        },
                        onSelectMessageRangeTo = if (orbitMessageHost != null) selectRangeTo else null,
                        selectedMessagePieces = selectedMessagePieces,
                        onPickMessagePieces = if (orbitMessageHost != null) pickMessagePieces else null,
                        showChatFloatingDotsAnimation = showChatFloatingDotsAnimation,
                        bubbleUserImageStyle = bubbleUserImageStyle,
                        bubbleAiImageStyle = bubbleAiImageStyle,
                        bubbleUserRoundedCornersEnabled = bubbleUserRoundedCornersEnabled,
                        bubbleAiRoundedCornersEnabled = bubbleAiRoundedCornersEnabled,
                        bubbleUserContentPaddingLeft = bubbleUserContentPaddingLeft,
                        bubbleUserContentPaddingRight = bubbleUserContentPaddingRight,
                        bubbleAiContentPaddingLeft = bubbleAiContentPaddingLeft,
                        bubbleAiContentPaddingRight = bubbleAiContentPaddingRight,
                )
            }
        }

        // 多选模式底部操作栏
        // In Orbit's chat, an "added" note above the message box lifts the bar over it (0 elsewhere).
        OrbitNoteLift(
            Modifier
                .align(Alignment.BottomCenter)
                .padding(start = 16.dp, top = 16.dp, end = 16.dp, bottom = bottomInset + 16.dp)
        ) {
        AnimatedVisibility(
            visible = isMultiSelectMode && !transcriptLocked,
            modifier = Modifier.orbitDismissLayer(selectionBack, fromBottom = true),
            enter = fadeIn() + slideInVertically(initialOffsetY = { it }),
            exit = fadeOut() + slideOutVertically(targetOffsetY = { it }),
        ) {
            if (orbitMessageHost != null) {
                val actions = com.ai.assistance.operit.ui.features.orbit.OrbitMessageActions
                // Each picked message with the bubbles picked of it (null: the whole message).
                fun pickedParts(
                    stamps: Set<Long> = transcriptSelection.timestamps,
                    history: List<ChatMessage> = chatHistory,
                    pieces: Map<Long, Set<Int>> = selectedMessagePieces,
                ) = TranscriptSelection.indicesOf(history, stamps).mapNotNull { index ->
                    history.getOrNull(index)?.let { it to pieces[it.timestamp] }
                }
                // A reply picked in part whose picked bubbles are gone (it changed) is left out.
                fun picked(parts: List<Pair<ChatMessage, Set<Int>?>>) = parts.mapNotNull { (message, pieces) ->
                    if (pieces == null) message else actions.partOf(context, message, pieces)
                }
                fun done() {
                    selectionAnchorPiece = null
                    rangeJob?.cancel()
                    pickedExportJob?.cancel()
                    isMultiSelectMode = false
                    selectedMessageIndices = emptySet()
                    selectedMessagePieces = emptyMap()
                }
                val liveSpeech = LocalOrbitLiveSpeech.current
                fun exportPicked(work: suspend (Set<Long>, List<ChatMessage>, Map<Long, Set<Int>>) -> Unit) {
                    if (pickedExportJob?.isActive == true) return
                    val latest = liveSpeech?.value
                    val history = if (latest == null) chatHistory else chatHistory.map {
                        if (it.timestamp == latest.first) it.copy(content = latest.second) else it
                    }
                    // Waits for "select to here" (no other can start meanwhile); closing selecting
                    // cancels the wait, so it never reads another selection.
                    pickedExportJob = orbitMessageHost.scope.launch {
                        rangeJob?.join()
                        val stamps = transcriptSelection.timestamps
                        val pieces = selectedMessagePieces
                        pickedExportJob = null
                        done()
                        orbitMessageHost.scope.launch { work(stamps, history, pieces) }
                    }
                }
                // The bar counts bubbles: a reply of three bubbles picked whole is three.
                // Counted at once for a usual selection; a very large one is counted off the main
                // thread, showing the number of messages until then (never an older selection's count).
                // A reply picked in part counts the picked bubbles it still has.
                fun countOf(parts: List<Pair<ChatMessage, Set<Int>?>>, check: () -> Unit = {}) =
                    parts.sumOf { (message, pieces) ->
                        check()
                        val all = actions.bubbleCount(context, message)
                        pieces?.count { it < all } ?: all
                    }
                // At once only from the splits the chat already made; anything else off the main thread.
                // Worked out again only when the picked messages change: a small selection is keyed
                // by those messages, a large one by the selection alone. The reply being written
                // counts as one until it is done.
                val writing = LocalOrbitWritingTimestamp.current
                val pickedStamps = transcriptSelection.timestamps
                // The reply being written is keyed by its time alone, so its words do not restart counting.
                // Found by binary search only; a picked message not found so is left to the background.
                val smallParts = if (pickedStamps.size <= 200) {
                    TranscriptSelection.indicesOrNull(chatHistory, pickedStamps)?.mapNotNull { index ->
                        chatHistory.getOrNull(index)?.let { message ->
                            (if (message.timestamp == writing) message.copy(content = "", contentStream = null) else message) to
                                selectedMessagePieces[message.timestamp]
                        }
                    }
                } else null
                val quickCount = remember(smallParts, writing) {
                    smallParts?.fold(0 as Int?) { sum, (message, pieces) ->
                        if (sum == null) return@fold null
                        if (message.timestamp == writing) return@fold sum + 1
                        val all = actions.knownBubbleCount(context, message) ?: return@fold null
                        sum + (pieces?.count { it < all } ?: all)
                    }
                }
                val slowCount = remember(pickedStamps, selectedMessagePieces, smallParts, writing) { mutableStateOf<Int?>(null) }
                LaunchedEffect(slowCount) {
                    if (quickCount == null) {
                        val indices = pickedStamps
                        val history = chatHistory
                        val pieces = selectedMessagePieces
                        slowCount.value = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
                            val parts = pickedParts(indices, history, pieces)
                            countOf(parts.filter { it.first.timestamp != writing }) { ensureActive() } +
                                parts.count { it.first.timestamp == writing }
                        }
                    }
                }
                val pickedCount = quickCount ?: slowCount.value ?: pickedStamps.size
                com.ai.assistance.operit.ui.features.orbit.OrbitSelectionBar(
                    count = pickedCount,
                    onClose = ::done,
                    // Each action waits for a "select to here" still being worked out, then takes the
                    // selection as it is and works it out off the main thread.
                    onCopy = {
                        exportPicked { stamps, history, pieces ->
                            val messages = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
                                picked(pickedParts(stamps, history, pieces))
                            }
                            com.ai.assistance.operit.ui.features.orbit.OrbitMessageActions.copy(
                                context,
                                com.ai.assistance.operit.ui.features.orbit.OrbitMessageActions.transcript(context, orbitMessageHost, messages),
                            )
                        }
                    },
                    onShare = {
                        val shareChat = orbitMessageHost.chatId
                        exportPicked { stamps, history, pieces ->
                            val picks = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
                                pickedParts(stamps, history, pieces).sortedBy { it.first.timestamp }
                                    .map { (message, part) -> com.ai.assistance.operit.ui.features.orbit.OrbitShareImage.Pick(message, part) }
                            }
                            // Drawn only for the chat they were picked in, should another be on screen by now.
                            if (picks.isNotEmpty() && currentOrbitHost.value?.chatId == shareChat) shareOrbitPicture?.invoke(picks)
                        }
                    },
                    onKeep = {
                        exportPicked { stamps, history, pieces ->
                            val items = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
                                pickedParts(stamps, history, pieces).map { (message, part) ->
                                    actions.favoriteOf(context, orbitMessageHost, message, part = part)
                                }
                            }
                            com.ai.assistance.operit.ui.features.orbit.OrbitMessageActions.keep(context, orbitMessageHost, items)
                        }
                    },
                )
            } else Surface(
                modifier = Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(12.dp),
                tonalElevation = 2.dp,
                shadowElevation = 4.dp,
                color = MaterialTheme.colorScheme.surface.copy(alpha = 0.97f)
            ) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = 16.dp, vertical = 10.dp),
                    horizontalArrangement = Arrangement.SpaceBetween,
                    verticalAlignment = Alignment.CenterVertically
                ) {
                    // 显示选中数量
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(8.dp)
                    ) {
                        // 取消按钮移到左侧
                        IconButton(
                            onClick = {
                                isMultiSelectMode = false
                                selectedMessageIndices = emptySet()
                            },
                            modifier = Modifier.size(32.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Filled.Close,
                                contentDescription = stringResource(R.string.exit_multi_select),
                                tint = MaterialTheme.colorScheme.onSurface,
                                modifier = Modifier.size(18.dp)
                            )
                        }
                        
                        Text(
                            text = if (selectedMessageIndices.isEmpty()) {
                                stringResource(R.string.multi_select)
                            } else {
                                stringResource(R.string.selected_count, selectedMessageIndices.size)
                            },
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurface,
                            fontWeight = androidx.compose.ui.text.font.FontWeight.Medium
                        )
                    }

                    Row(
                        horizontalArrangement = Arrangement.spacedBy(6.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        val allSelectableSelected =
                            selectableMessageIndices.isNotEmpty() &&
                                    selectableMessageIndices.all { selectedMessageIndices.contains(it) }

                        TextButton(
                            onClick = {
                                selectedMessageIndices =
                                        if (allSelectableSelected) {
                                            emptySet()
                                        } else {
                                            selectableMessageIndices
                                        }
                            },
                            enabled = selectableMessageIndices.isNotEmpty(),
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
                        ) {
                            Icon(
                                imageVector = Icons.Default.SelectAll,
                                contentDescription = stringResource(
                                        if (allSelectableSelected) R.string.clear_selection else R.string.select_all_messages
                                ),
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(16.dp)
                            )
                        }

                        // "Add selected to memory" fed only the old memory graph, which is read-only now.

                        // 分享按钮
                        FilledIconButton(
                            onClick = {
                                if (selectedMessageIndices.isNotEmpty() && !isGeneratingImage) {
                                    // 预览参数仅对本次截图生效，不污染正常聊天展示状态
                                    sharePreviewUri = null
                                    sharePreviewThinkingExpanded = false
                                    sharePreviewExpandThinkToolsGroups = false
                                    sharePreviewIncludeBackground = hasBackgroundImage
                                    sharePreviewBorderWidth = 1.5f
                                    showSharePreviewDialog = true
                                }
                            },
                            enabled = selectedMessageIndices.isNotEmpty() && !isGeneratingImage,
                            modifier = Modifier.size(32.dp),
                            colors = IconButtonDefaults.filledIconButtonColors(
                                containerColor = MaterialTheme.colorScheme.primaryContainer,
                                contentColor = MaterialTheme.colorScheme.onPrimaryContainer,
                                disabledContainerColor = MaterialTheme.colorScheme.surfaceVariant,
                                disabledContentColor = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.38f)
                            )
                        ) {
                            Icon(
                                imageVector = Icons.Default.Share,
                                contentDescription = stringResource(R.string.share_selected),
                                modifier = Modifier.size(16.dp)
                            )
                        }

                        // 删除按钮
                        FilledIconButton(
                            onClick = {
                                if (selectedMessageIndices.isNotEmpty()) {
                                    showDeleteSelectedConfirmDialog = true
                                }
                            },
                            enabled = selectedMessageIndices.isNotEmpty(),
                            modifier = Modifier.size(32.dp),
                            colors = IconButtonDefaults.filledIconButtonColors(
                                containerColor = MaterialTheme.colorScheme.errorContainer,
                                contentColor = MaterialTheme.colorScheme.onErrorContainer,
                                disabledContainerColor = MaterialTheme.colorScheme.surfaceVariant,
                                disabledContentColor = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.38f)
                            )
                        ) {
                            Icon(
                                imageVector = Icons.Default.Delete,
                                contentDescription = stringResource(R.string.delete_selected),
                                modifier = Modifier.size(16.dp)
                            )
                        }
                    }
                }
            }
        }
        }

        // Stop reading button
        BoxWithConstraints(modifier = Modifier.fillMaxSize()) {
            val density = LocalDensity.current
            val endPadding = 16.dp
            val bottomPadding = 80.dp
            val fabSize = 40.dp

            val containerWidthPx = with(density) { maxWidth.toPx() }
            val containerHeightPx = with(density) { maxHeight.toPx() }
            val fabSizePx = with(density) { fabSize.toPx() }
            val bottomInsetPx = with(density) { bottomInset.toPx() }

            val initialOffsetXPx =
                (containerWidthPx - with(density) { (endPadding + fabSize).toPx() }).coerceAtLeast(0f)
            val initialOffsetYPx =
                (containerHeightPx - with(density) { (bottomPadding + bottomInset + fabSize).toPx() }).coerceAtLeast(0f)

            var stopButtonOffsetXPx by rememberSaveable { mutableFloatStateOf(initialOffsetXPx) }
            var stopButtonOffsetYPx by rememberSaveable { mutableFloatStateOf(initialOffsetYPx) }

            val maxX = (containerWidthPx - fabSizePx).coerceAtLeast(0f)
            val maxY = (containerHeightPx - fabSizePx - bottomInsetPx).coerceAtLeast(0f)

            // 屏幕尺寸变化（旋转/分屏）时，确保按钮仍然在可见区域内
            LaunchedEffect(maxX, maxY) {
                stopButtonOffsetXPx = stopButtonOffsetXPx.coerceIn(0f, maxX)
                stopButtonOffsetYPx = stopButtonOffsetYPx.coerceIn(0f, maxY)
            }

            AnimatedVisibility(
                visible = isSpeechSessionActive || isSpeechPaused || isAutoReadEnabled,
                enter = fadeIn() + slideInHorizontally(initialOffsetX = { it }),
                exit = fadeOut() + slideOutHorizontally(targetOffsetX = { it }),
                modifier = Modifier
                    .offset {
                        IntOffset(
                            stopButtonOffsetXPx.roundToInt(),
                            stopButtonOffsetYPx.roundToInt()
                        )
                    }
                    .pointerInput(maxX, maxY) {
                        detectDragGestures { change, dragAmount ->
                            change.consume()
                            stopButtonOffsetXPx = (stopButtonOffsetXPx + dragAmount.x).coerceIn(0f, maxX)
                            stopButtonOffsetYPx = (stopButtonOffsetYPx + dragAmount.y).coerceIn(0f, maxY)
                        }
                    }
            ) {
                Row(
                    verticalAlignment = Alignment.Top,
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    SmallFloatingActionButton(
                        modifier = Modifier.align(Alignment.Top),
                        onClick = {
                            AppLogger.d(
                                "ChatScreenContent",
                                "speechControls pauseClick session=$isSpeechSessionActive paused=$isSpeechPaused autoRead=$isAutoReadEnabled"
                            )
                            actualViewModel.pauseSpeaking()
                        },
                        containerColor = MaterialTheme.colorScheme.secondary,
                        contentColor = MaterialTheme.colorScheme.onSecondary
                    ) {
                        Icon(
                            imageVector = Icons.Filled.Pause,
                            contentDescription = stringResource(R.string.pause_reading),
                            modifier = Modifier.size(24.dp)
                        )
                    }

                    AnimatedVisibility(
                        visible = isSpeechPaused,
                        enter = fadeIn(),
                        exit = fadeOut(),
                        modifier = Modifier.align(Alignment.Top)
                    ) {
                        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                            SmallFloatingActionButton(
                                onClick = {
                                    AppLogger.d(
                                        "ChatScreenContent",
                                        "speechControls resumeClick session=$isSpeechSessionActive paused=$isSpeechPaused autoRead=$isAutoReadEnabled"
                                    )
                                    actualViewModel.resumeSpeaking()
                                },
                                containerColor = MaterialTheme.colorScheme.primary,
                                contentColor = MaterialTheme.colorScheme.onPrimary
                            ) {
                                Icon(
                                    imageVector = Icons.Filled.PlayArrow,
                                    contentDescription = stringResource(R.string.resume_reading),
                                    modifier = Modifier.size(24.dp)
                                )
                            }

                            SmallFloatingActionButton(
                                onClick = {
                                    AppLogger.d(
                                        "ChatScreenContent",
                                        "speechControls stopClick session=$isSpeechSessionActive paused=$isSpeechPaused autoRead=$isAutoReadEnabled"
                                    )
                                    actualViewModel.stopSpeaking()
                                },
                                containerColor = MaterialTheme.colorScheme.error,
                                contentColor = MaterialTheme.colorScheme.onError
                            ) {
                                Icon(
                                    imageVector = Icons.Filled.Stop,
                                    contentDescription = stringResource(R.string.stop_reading),
                                    modifier = Modifier.size(24.dp)
                                )
                            }
                        }
                    }
                }
            }
        }

        if (showDeleteSelectedConfirmDialog) {
            OrbitAwareAlertDialog(
                onDismissRequest = { showDeleteSelectedConfirmDialog = false },
                title = { Text(stringResource(R.string.confirm_delete)) },
                text = { Text(stringResource(R.string.chat_delete_selected_messages_confirm, selectedMessageIndices.size)) },
                confirmButton = {
                    TextButton(
                        onClick = {
                            actualViewModel.deleteMessagesByTimestamp(transcriptSelection.timestamps)
                            selectedMessageIndices = emptySet()
                            isMultiSelectMode = false
                            showDeleteSelectedConfirmDialog = false
                        }
                    ) { Text(stringResource(R.string.confirm_delete_action)) }
                },
                dismissButton = {
                    TextButton(onClick = { showDeleteSelectedConfirmDialog = false }) {
                        Text(stringResource(R.string.common_cancel))
                    }
                }
            )
        }

        if (showSharePreviewDialog) {
            LaunchedEffect(
                showSharePreviewDialog,
                selectedMessageIndices,
                sharePreviewThinkingExpanded,
                sharePreviewExpandThinkToolsGroups,
                sharePreviewIncludeBackground,
                sharePreviewBorderWidth
            ) {
                if (showSharePreviewDialog && selectedMessageIndices.isNotEmpty() && !isGeneratingImage) {
                    isGeneratingImage = true
                    actualViewModel.shareMessages(
                        context = context,
                        messageIndices = selectedMessageIndices,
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
                        initialThinkingExpanded = sharePreviewThinkingExpanded,
                        expandThinkToolsGroups = sharePreviewExpandThinkToolsGroups,
                        includeBackground = sharePreviewIncludeBackground,
                        borderWidthDp = sharePreviewBorderWidth,
                        forceShowThinkingProcess = true,
                        onSuccess = { uri ->
                            sharePreviewUri = uri
                            isGeneratingImage = false
                        },
                        onError = { error ->
                            isGeneratingImage = false
                            AppLogger.e("ChatScreenContent", "Generate share image failed: $error")
                            android.widget.Toast.makeText(context, error, android.widget.Toast.LENGTH_SHORT).show()
                        }
                    )
                }
            }
            ShareImagePreviewDialog(
                imageUri = sharePreviewUri,
                isGenerating = isGeneratingImage,
                thinkingExpanded = sharePreviewThinkingExpanded,
                expandThinkToolsGroups = sharePreviewExpandThinkToolsGroups,
                includeBackground = sharePreviewIncludeBackground,
                borderWidth = sharePreviewBorderWidth,
                onThinkingExpandedChange = { sharePreviewThinkingExpanded = it },
                onExpandThinkToolsGroupsChange = { sharePreviewExpandThinkToolsGroups = it },
                onIncludeBackgroundChange = { sharePreviewIncludeBackground = it },
                onBorderWidthChange = { sharePreviewBorderWidth = it },
                onDismiss = {
                    showSharePreviewDialog = false
                    sharePreviewUri = null
                },
                onShare = {
                    sharePreviewUri?.let { uri ->
                        try {
                            val shareIntent = Intent(Intent.ACTION_SEND).apply {
                                type = "image/png"
                                putExtra(Intent.EXTRA_STREAM, uri)
                                addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                            }
                            context.startActivity(Intent.createChooser(shareIntent, context.getString(R.string.share_selected)))
                            showSharePreviewDialog = false
                            isMultiSelectMode = false
                            selectedMessageIndices = emptySet()
                            sharePreviewUri = null
                        } catch (e: Exception) {
                            AppLogger.e("ChatScreenContent", "Share failed", e)
                            android.widget.Toast.makeText(context, context.getString(R.string.share_failed), android.widget.Toast.LENGTH_SHORT).show()
                        }
                    }
                },
                onSave = {
                    sharePreviewUri?.let { uri ->
                        coroutineScope.launch {
                            val saved = saveShareImageToGallery(context, uri)
                            android.widget.Toast.makeText(
                                context,
                                if (saved) context.getString(R.string.image_saved) else context.getString(R.string.save_failed),
                                android.widget.Toast.LENGTH_SHORT
                            ).show()
                        }
                    }
                }
            )
        }

        // 导出平台选择对话框
        if (showExportPlatformDialog) {
            ExportPlatformDialog(
                    onDismiss = { showExportPlatformDialog = false },
                    onSelectAndroid = { showAndroidExportDialog = true },
                    onSelectWindows = { showWindowsExportDialog = true }
            )
        }

        // Android导出设置对话框
        if (showAndroidExportDialog && webContentDir != null) {
            AndroidExportDialog(
                    workDir = webContentDir!!,
                    onDismiss = { showAndroidExportDialog = false },
                    onExport = { packageName, appName, iconUri, versionName, versionCode ->
                        showAndroidExportDialog = false
                        showExportProgressDialog = true
                        exportProgress = 0f
                        exportStatus = context.getString(R.string.chat_starting_export)

                        // 启动导出过程
                        exportJob = coroutineScope.launch {
                            exportAndroidApp(
                                    context = context,
                                    packageName = packageName,
                                    appName = appName,
                                    versionName = versionName,
                                    versionCode = versionCode,
                                    iconUri = iconUri,
                                    webContentDir = webContentDir!!,
                                    onProgress = { progress, status ->
                                        exportProgress = progress
                                        exportStatus = status
                                    },
                                    onComplete = { success, filePath, errorMessage ->
                                        showExportProgressDialog = false
                                        exportSuccess = success
                                        exportFilePath = filePath
                                        exportErrorMessage = errorMessage
                                        showExportCompleteDialog = true
                                    }
                            )
                        }
                    }
            )
        }

        // Windows导出设置对话框
        if (showWindowsExportDialog && webContentDir != null) {
            WindowsExportDialog(
                    workDir = webContentDir!!,
                    onDismiss = { showWindowsExportDialog = false },
                    onExport = { appName, iconUri ->
                        showWindowsExportDialog = false
                        showExportProgressDialog = true
                        exportProgress = 0f
                        exportStatus = context.getString(R.string.chat_starting_export)

                        // 启动导出过程
                        exportJob = coroutineScope.launch {
                            exportWindowsApp(
                                    context = context,
                                    appName = appName,
                                    iconUri = iconUri,
                                    webContentDir = webContentDir!!,
                                    onProgress = { progress, status ->
                                        exportProgress = progress
                                        exportStatus = status
                                    },
                                    onComplete = { success, filePath, errorMessage ->
                                        showExportProgressDialog = false
                                        exportSuccess = success
                                        exportFilePath = filePath
                                        exportErrorMessage = errorMessage
                                        showExportCompleteDialog = true
                                    }
                            )
                        }
                    }
            )
        }

        // 导出进度对话框
        if (showExportProgressDialog) {
            ExportProgressDialog(
                    progress = exportProgress,
                    status = exportStatus,
                    onCancel = { exportJob?.cancel(); showExportProgressDialog = false }
            )
        }

        // 导出完成对话框
        if (showExportCompleteDialog) {
            ExportCompleteDialog(
                    success = exportSuccess,
                    filePath = exportFilePath,
                    errorMessage = exportErrorMessage,
                    onDismiss = { showExportCompleteDialog = false },
                    onOpenFile = { filePath ->
                        try {
                            val file = File(filePath)
                            val fileUri =
                                    FileProvider.getUriForFile(
                                            context,
                                            context.applicationContext.packageName +
                                                    ".fileprovider",
                                            file
                                    )
                            val intent = Intent(Intent.ACTION_VIEW)
                            intent.setDataAndType(
                                    fileUri,
                                    "application/vnd.android.package-archive"
                            )
                            intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                            intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
                            context.startActivity(com.ai.assistance.operit.util.ApkInstallIntent.toInstaller(context, intent))
                        } catch (e: ActivityNotFoundException) {
                            AppLogger.e("ChatScreenContent", "无法打开文件: $filePath", e)
                        } catch (e: Exception) {
                            AppLogger.e("ChatScreenContent", "文件操作错误: ${e.message}", e)
                        }
                    }
            )
        }

        // 当需要编辑消息时，显示消息编辑器
        if (editingMessageIndex.value != null) {
            MessageEditor(
                editingMessageContent = editingMessageContent,
                memoryFragments = editingMemoryFragments.value,
                memoryAnchorTimestamp = editingMemoryFragments.value.firstOrNull {
                    it.messageIndex == editingMessageIndex.value
                }?.timestamp,
                onMemoryFragmentsChange = { updatedFragments ->
                    editingMemoryFragments.value = updatedFragments
                },
                busy = memorySaveInFlight,
                onCancel = {
                    editingMessageIndex.value = null
                    editingMessageContent.value = ""
                    editingMemoryFragments.value = emptyList()
                },
                onSave = {
                    val target = editingTarget
                    // The row the editor was opened on, found again by its time: a window refresh
                    // may have moved it, and another row may now sit at the old place.
                    val source = target?.takeIf { it.chatId == currentChatId }
                        ?.let { t -> chatHistory.firstOrNull { it.timestamp == t.timestamp } }
                    if (memorySaveInFlight) {
                        // A save is already on its way; the editor closes when it is stored.
                    } else if (editingMessageIndex.value != null && (target == null || source == null)) {
                        // Nothing to save into: the editor stays open so the text is not lost.
                        actualViewModel.showEditTargetGone()
                    } else if (target != null && source != null) {
                        val savedContent = editingMessageContent.value
                        val editedMessage =
                            source.copy(
                                content = savedContent,
                                contentStream = null
                            )
                        val fragments = editingMemoryFragments.value
                        memorySaveInFlight = true
                        actualViewModel.saveMemoryEdit(
                            chatId = target.chatId,
                            editedMessage = editedMessage,
                            fragmentContents =
                                fragments
                                    .filter { it.changed && it.timestamp != editedMessage.timestamp }
                                    .associate { fragment ->
                                        fragment.timestamp to
                                            if (fragment.isAssistant) fragment.body else collaborationBodyReplaced(
                                                fragment.content,
                                                fragment.body,
                                            )
                                    },
                            deletedFragments =
                                fragments.filter { it.deleted }.map { it.timestamp }.toSet(),
                        ) { saved ->
                            memorySaveInFlight = false
                            // Closed only once stored, and only if it still shows what was saved.
                            if (saved && editingTarget == target && editingMessageIndex.value != null &&
                                editingMessageContent.value == savedContent && editingMemoryFragments.value == fragments
                            ) {
                                editingMessageIndex.value = null
                                editingMessageContent.value = ""
                                editingMemoryFragments.value = emptyList()
                            }
                        }
                    }
                },
                onResend = {
                    val index = editingMessageIndex.value
                    val target = editingTarget
                    val editedContent = editingMessageContent.value
                    if (target != null && (index == null || target.chatId != currentChatId ||
                            !actualViewModel.composerReady(currentChatId) ||
                            editCheckJob[0]?.isActive == true || pendingRewind != null)
                    ) {
                        // Clicked, but this chat cannot take it now: the edit waits in its own chat.
                        actualViewModel.refuseEditResend(target.chatId, editedContent)
                    } else if (index != null && target != null) {
                        // 编辑并重发同样会删除此后的轮次，无论是否绑定工作区都要先确认改动不会被撤回。
                        // Entered at once: a cancel from now on always reaches the catch below.
                        editCheckJob[0] = editCheckScope.launch(start = kotlinx.coroutines.CoroutineStart.UNDISPATCHED) {
                            val check = try {
                                actualViewModel.checkEditResend(target.chatId, target.timestamp)
                            } catch (e: kotlinx.coroutines.CancellationException) {
                                // Left the screen while it was read: keep the edit, say it once.
                                actualViewModel.refuseEditResend(target.chatId, editedContent)
                                throw e
                            }
                            // Another chat opened while it was read (this scope outlives a switch):
                            // the confirmation would show in the wrong chat, so it is refused.
                            // Also refused when this screen became read-only or stopped taking messages meanwhile.
                            if (check?.tail == null || latestChatId != target.chatId || pendingRewind != null ||
                                !isActive || latestTranscriptLocked || !latestAdmission()
                            ) {
                                // Busy, or the history changed while it was read: refused now, with
                                // the edit kept in the message box, rather than after a confirmation.
                                actualViewModel.refuseEditResend(target.chatId, editedContent)
                                return@launch
                            }
                            pendingRewind =
                                MessageRevertRequest(
                                    index = index,
                                    removesToolCalls = check.removesToolCalls,
                                    editedContent = editedContent,
                                    targetTimestamp = target.timestamp,
                                    tail = check.tail,
                                    chatId = target.chatId,
                                    originalContent = target.originalContent,
                                )
                        }
                    }
                    editingMessageIndex.value = null
                    editingMessageContent.value = ""
                    editingMemoryFragments.value = emptyList()
                    editingTarget = null
                },
                showResendButton = editingMessageType == "user"
            )
        }

        val rollbackRequest = pendingRollback
        if (rollbackRequest != null) {
            MessageRevertConfirmDialog(
                mode = MessageRevertMode.ROLLBACK,
                removedRangeHasToolCalls = rollbackRequest.removesToolCalls,
                onConfirm = {
                    actualViewModel.rollbackToMessage(rollbackRequest.index)
                    pendingRollback = null
                },
                onDismiss = {
                    pendingRollback = null
                }
            )
        }

        val rewindRequest = pendingRewind
        val rewindEditedContent = rewindRequest?.editedContent
        val rewindTimestamp = rewindRequest?.targetTimestamp
        val rewindChatId = rewindRequest?.chatId
        val rewindOriginal = rewindRequest?.originalContent
        if (rewindRequest != null && rewindEditedContent != null && rewindTimestamp != null &&
            rewindChatId != null && rewindOriginal != null
        ) {
            MessageRevertConfirmDialog(
                mode = MessageRevertMode.EDIT_AND_RESEND,
                removedRangeHasToolCalls = rewindRequest.removesToolCalls,
                onConfirm = {
                    // Taken first, so a second tap cannot send it again.
                    if (pendingRewind === rewindRequest) {
                        pendingRewind = null
                        actualViewModel.rewindAndResendMessage(
                            rewindChatId, rewindTimestamp, rewindOriginal, rewindEditedContent, rewindRequest.tail, admissionAllowed,
                        )
                    }
                },
                onDismiss = {
                    // Not sent: the edit is kept in the chat's message box.
                    if (pendingRewind === rewindRequest) {
                        pendingRewind = null
                        actualViewModel.keepEditDraft(rewindChatId, rewindEditedContent)
                    }
                }
            )
        }
    }
}
}

@Composable
fun ChatHistorySelectorPanel(
        actualViewModel: ChatViewModel,
        chatHistories: List<ChatHistory>,
        orderingChatHistories: List<ChatHistory>,
        searchableChatHistories: List<ChatHistory>,
        currentChatId: String,
        showChatHistorySelector: Boolean,
        historyListState: LazyListState,
        onOpenHiddenChats: (() -> Unit)? = null,
        onChatScreenGestureConsumed: (Boolean) -> Unit,
        searchQuery: String,
        onSearchQueryChange: (String) -> Unit,
        activePrompt: ActivePrompt,
        historyDisplayMode: ChatHistoryDisplayMode,
        onDisplayModeChange: (ChatHistoryDisplayMode) -> Unit,
        autoSwitchCharacterCard: Boolean,
        onAutoSwitchCharacterCardChange: (Boolean) -> Unit,
        autoSwitchChatOnCharacterSelect: Boolean,
        onAutoSwitchChatOnCharacterSelectChange: (Boolean) -> Unit,
        selectedHistoryCategory: ChatHistoryCategory,
        onSelectedHistoryCategoryChange: (ChatHistoryCategory) -> Unit,
        collapsedHistoryGroups: Set<String>,
        onCollapsedHistoryGroupsChange: (Set<String>) -> Unit,
        collapsedHistoryCharacters: Set<String>,
        onCollapsedHistoryCharactersChange: (Set<String>) -> Unit,
) {
    // 历史选择器面板（不再包含遮罩层，遮罩层已在外部处理）
    // Wider on normal phones so titles and folder names fit; a strip stays visible to tap and close.
    // Sized from the real container so embedded chat screens keep that strip too.
    BoxWithConstraints {
    val panelWidth = (maxWidth * 0.86f).coerceAtMost(340.dp)
    Box(
            modifier =
                    Modifier.width(panelWidth)
                            .fillMaxHeight()
                            .background(
                                    color =
                                            MaterialTheme.colorScheme.surface.copy(
                                                    alpha = 0.95f
                                            ),
                                    shape = RoundedCornerShape(topEnd = 4.dp, bottomEnd = 4.dp)
                            )
    ) {
        val activeStreamingChatIds by actualViewModel.activeStreamingChatIds.collectAsState()
        val regeneratingTitleIds by actualViewModel.regeneratingTitleIds.collectAsState()
        val chatFolders by actualViewModel.chatFolders.collectAsState()
        // 直接使用ChatHistorySelector
        ChatHistorySelector(
                modifier = Modifier.fillMaxSize().padding(top = 8.dp),
                onNewChat = {
                    characterCardName,
                    characterGroupId,
                    inheritGroupFromCurrent ->
                    actualViewModel.createNewChat(
                        characterCardName = characterCardName,
                        characterGroupId = characterGroupId,
                        inheritGroupFromCurrent = inheritGroupFromCurrent,
                    )
                    // 创建新对话后自动收起侧边框
                    actualViewModel.showChatHistorySelector(false)
                },
                onCreateFolderWithInitialChat = {
                    parentFolderId,
                    folderName,
                    characterCardName,
                    characterGroupId,
                    onResult ->
                    actualViewModel.createFolderWithInitialChat(
                        parentFolderId = parentFolderId,
                        folderName = folderName,
                        characterCardName = characterCardName,
                        characterGroupId = characterGroupId,
                    ) { result ->
                        onResult(result)
                        if (result.isSuccess) {
                            actualViewModel.showChatHistorySelector(false)
                        }
                    }
                },
                onSelectChat = { chatId ->
                    actualViewModel.switchChat(chatId)
                    // 切换聊天后也自动收起侧边框
                    actualViewModel.showChatHistorySelector(false)
                },
                onDeleteChat = { chatId -> actualViewModel.deleteChatHistory(chatId) },
                onUpdateChatTitle = { chatId, newTitle ->
                    actualViewModel.updateChatTitle(chatId, newTitle)
                },
                onRegenerateChatTitle = actualViewModel::regenerateChatTitle,
                regeneratingTitleIds = regeneratingTitleIds,
                onUpdateChatBinding = { chatId, characterCardName, characterGroupId ->
                    actualViewModel.updateChatCharacterBinding(chatId, characterCardName, characterGroupId)
                },
                chatHistories = chatHistories,
                orderingChatHistories = orderingChatHistories,
                searchableChatHistories = searchableChatHistories,
                chatFolders = chatFolders,
                currentId = currentChatId,
                activeStreamingChatIds = activeStreamingChatIds,
                lazyListState = historyListState,
                onBack = { actualViewModel.toggleChatHistorySelector() },
                onOpenHiddenChats = onOpenHiddenChats,
                searchQuery = searchQuery,
                onSearchQueryChange = onSearchQueryChange,
                historyDisplayMode = historyDisplayMode,
                onDisplayModeChange = onDisplayModeChange,
                autoSwitchCharacterCard = autoSwitchCharacterCard,
                onAutoSwitchCharacterCardChange = onAutoSwitchCharacterCardChange,
                autoSwitchChatOnCharacterSelect = autoSwitchChatOnCharacterSelect,
                onAutoSwitchChatOnCharacterSelectChange = onAutoSwitchChatOnCharacterSelectChange,
                onQuickScrollInteractionChange = { consumed ->
                    GestureStateHolder.isChatScreenGestureConsumed = consumed
                    onChatScreenGestureConsumed(consumed)
                },
                activePrompt = activePrompt,
                selectedCategory = selectedHistoryCategory,
                onSelectedCategoryChange = onSelectedHistoryCategoryChange,
                collapsedGroups = collapsedHistoryGroups,
                onCollapsedGroupsChange = onCollapsedHistoryGroupsChange,
                collapsedCharacters = collapsedHistoryCharacters,
                onCollapsedCharactersChange = onCollapsedHistoryCharactersChange,
        )
    }
    }
}

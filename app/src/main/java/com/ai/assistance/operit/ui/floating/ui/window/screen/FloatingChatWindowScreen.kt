package com.ai.assistance.operit.ui.floating.ui.window.screen

import android.annotation.SuppressLint
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextAlign
import com.ai.assistance.operit.ui.features.chat.components.ChatAppearance
import com.ai.assistance.operit.ui.features.chat.components.ChatStyle
import com.ai.assistance.operit.ui.features.chat.components.rememberChatAppearance
import com.ai.assistance.operit.ui.features.chat.components.MessageFooterBar
import com.ai.assistance.operit.ui.features.chat.components.style.bubble.BubbleStyleChatMessage
import com.ai.assistance.operit.ui.features.chat.components.ChatMessageHeightMemory
import com.ai.assistance.operit.ui.features.chat.components.ScrollToBottomButton
import com.ai.assistance.operit.ui.features.chat.components.rememberChatMessageHeightMemory
import com.ai.assistance.operit.ui.features.chat.components.style.cursor.CursorStyleChatMessage
import com.ai.assistance.operit.ui.floating.ui.window.components.*
import androidx.compose.ui.unit.dp
import com.ai.assistance.operit.R
import com.ai.assistance.operit.data.model.ChatMessage
import com.ai.assistance.operit.data.model.InputProcessingState
import com.ai.assistance.operit.ui.floating.FloatContext
import com.ai.assistance.operit.ui.floating.FloatingMode
import com.ai.assistance.operit.data.preferences.UserPreferencesManager
import com.ai.assistance.operit.plugins.chatview.ChatViewEvent
import com.ai.assistance.operit.plugins.chatview.ChatViewHookParams
import com.ai.assistance.operit.plugins.chatview.ChatViewHookPluginRegistry
import java.util.UUID

/** The full-screen voice conversation. */
@Composable
fun FloatingConversation(floatContext: FloatContext) {
    ReportFloatingChatViewEffect(floatContext)
    // The window already moved to another mode and this page only animates out: the voice session ends
    // now. Kept on, the new mode would build it again here (greeting and recording twice).
    // Read from the window: floatContext.currentMode follows only after this frame.
    if ((floatContext.windowState?.currentMode?.value ?: floatContext.currentMode) != FloatingMode.FULLSCREEN) {
        Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.surface))
        return
    }
    val pendingVoice = floatContext.chatService?.hasPendingVoiceChat() == true
    LaunchedEffect(pendingVoice) {
        if (pendingVoice) {
            floatContext.voiceAutoTimeout = true
            floatContext.voiceMode = true
            floatContext.chatService?.consumeAutoEnterVoiceChat()
        }
    }
    if (pendingVoice && !floatContext.voiceMode) return
    com.ai.assistance.operit.ui.floating.ui.fullscreen.FloatingFullscreenMode(floatContext)
}

@Composable
private fun ReportFloatingChatViewEffect(floatContext: FloatContext) {
    val service = floatContext.chatService ?: return
    val chatCore = service.getChatCoreOrNull() ?: return
    val chatHistories = chatCore.chatHistories.collectAsState(initial = emptyList()).value
    val currentChatId = chatCore.currentChatId.collectAsState(initial = null).value
    val currentChat = remember(chatHistories, currentChatId) {
        chatHistories.find { it.id == currentChatId }
    }
    val viewId = rememberSaveable { UUID.randomUUID().toString() }
    val latestChatViewParams by rememberUpdatedState(
        ChatViewHookParams(
            context = service,
            viewId = viewId,
            chatId = currentChatId,
            workspacePath = currentChat?.workspace,
            workspaceEnv = currentChat?.workspaceEnv,
            runtime = "floating",
            title = currentChat?.title
        )
    )
    var hasDispatchedOpen by remember(viewId) { mutableStateOf(false) }
    LaunchedEffect(
        viewId,
        currentChatId,
        currentChat?.workspace,
        currentChat?.workspaceEnv,
        currentChat?.title
    ) {
        val event =
            if (hasDispatchedOpen) {
                ChatViewEvent.VIEW_UPDATED
            } else {
                hasDispatchedOpen = true
                ChatViewEvent.VIEW_OPENED
            }
        ChatViewHookPluginRegistry.dispatchAsync(event, latestChatViewParams)
    }
    DisposableEffect(viewId) {
        onDispose {
            ChatViewHookPluginRegistry.dispatchAsync(
                ChatViewEvent.VIEW_CLOSED,
                latestChatViewParams
            )
        }
    }
}

/** 聊天消息视图 */
@SuppressLint("SuspiciousIndentation")
@Composable
internal fun ChatMessagesView(
    floatContext: FloatContext,
) {
    val chatCore = floatContext.chatService?.getChatCoreOrNull()
    key(chatCore) {
        val currentChatId = chatCore?.currentChatId?.collectAsState()?.value
        val displayedChatId = chatCore?.displayedChatId?.collectAsState()?.value
        val history = chatCore?.getChatHistoryDelegate()
        val selectionResolved = history?.initialSelectionResolved?.collectAsState()?.value
        val openingChatId = history?.openingChatId?.collectAsState()?.value
        val failure = history?.initialLoadFailure?.collectAsState()?.value
        if (history != null && failure != null && failure.matchesSelection(currentChatId, openingChatId)) {
            com.ai.assistance.operit.ui.features.chat.components.ChatHistoryLoadError(Modifier.fillMaxSize()) {
                history.retryInitialLoad(failure)
            }
        } else if (chatCore == null || !floatingTranscriptReady(currentChatId, displayedChatId, openingChatId, selectionResolved)) {
            Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                CircularProgressIndicator(Modifier.size(24.dp))
            }
        } else key(currentChatId) {
            val messages by chatCore.chatHistory.collectAsState()
            FloatingTranscript(floatContext, chatCore, currentChatId, messages)
        }
    }
}

@Composable
private fun FloatingTranscript(
    floatContext: FloatContext,
    chatCore: com.ai.assistance.operit.services.ChatServiceCore?,
    currentChatId: String?,
    messages: List<ChatMessage>,
) {
    val processMetadata = chatCore?.currentChatProcessMetadata?.collectAsState()?.value.orEmpty()
    val hasOlderDisplayHistory = chatCore?.currentChatHasOlderDisplayHistory?.collectAsState()?.value ?: false
    val hasNewerDisplayHistory = chatCore?.currentChatHasNewerDisplayHistory?.collectAsState()?.value ?: false
    val isLoadingDisplayWindow = chatCore?.currentChatIsLoadingDisplayWindow?.collectAsState()?.value ?: false
    val scrollState = floatContext.messageListState
    val viewport: (String) -> LongRange? = remember(scrollState) {
        { chatId ->
            val layout = scrollState.layoutInfo
            floatingViewportRange(chatId, layout.visibleItemsInfo.asSequence().filter {
                it.size > 0 && it.offset < layout.viewportEndOffset && it.offset + it.size > layout.viewportStartOffset
            }.map { it.key })
        }
    }
    val inputProcessingState = floatContext.inputProcessingState.value
    val isLoading =
        inputProcessingState !is InputProcessingState.Idle &&
            inputProcessingState !is InputProcessingState.Error &&
            inputProcessingState !is InputProcessingState.Completed
    val messagesCount = messages.size
    val displayMessages =
        messages
            .filter { it.sender != "think" }
            .asReversed()
    val messageHeightMemory = rememberChatMessageHeightMemory(displayMessages)
    val coroutineScope = rememberCoroutineScope()
    val lastMessage = messages.lastOrNull()
    val appearance = rememberChatAppearance()
    val context = androidx.compose.ui.platform.LocalContext.current
    val preferences = remember(context) { UserPreferencesManager.getInstance(context) }
    val showTokenStats by preferences.showMessageTokenStats.collectAsState(initial = true)
    val showTimingStats by preferences.showMessageTimingStats.collectAsState(initial = true)
    val showTimestamp by preferences.showMessageTimestamp.collectAsState(initial = true)

    // 滚动状态
    val autoScrollToBottom = floatContext.autoScrollToBottom
    val onAutoScrollToBottomChange = remember { { it: Boolean -> floatContext.autoScrollToBottom = it } }
    LaunchedEffect(currentChatId) {
        if (floatContext.displayedChatId != currentChatId) {
            floatContext.displayedChatId = currentChatId
            floatContext.autoScrollToBottom = true
            scrollState.scrollToItem(0)
        }
    }

    LaunchedEffect(
        messagesCount,
        messages.firstOrNull()?.timestamp,
        messages.lastOrNull()?.timestamp,
        autoScrollToBottom,
        hasNewerDisplayHistory,
        isLoadingDisplayWindow,
        lastMessage?.content?.length,
    ) {
        if (autoScrollToBottom && hasNewerDisplayHistory && !isLoadingDisplayWindow && chatCore != null) {
            chatCore.showLatestMessagesForCurrentChat()
        } else if (messages.isNotEmpty() && autoScrollToBottom) {
            scrollState.animateScrollToItem(0)
        }
    }

    val showLoadingIndicator = isLoading &&
        (lastMessage?.sender == "user" || (lastMessage?.sender == "ai" && lastMessage.content.isBlank()))
    val loadMoreText = stringResource(id = R.string.load_more_history)
    val loadNewerText = stringResource(id = R.string.load_newer_history)
    val loadMoreTextStyle = MaterialTheme.typography.bodyMedium
    val responseProcessState =
        com.ai.assistance.operit.ui.features.chat.components.rememberResponseProcessState(
            messages, currentChatId,
            metadata = processMetadata,
            loadProcess = { key, earlier -> chatCore?.loadTranscriptProcess(key, earlier, viewport = viewport) },
        )
    // Not a chat row yet: a message sent into Orbit's running reply brings the list back to the
    // newest messages, and the typing dots added at the bottom come into view.
    val sending by com.ai.assistance.operit.services.floating.FloatingOrbit.sending.collectAsState()
    val sentIds = remember(sending, currentChatId) {
        sending.filter { it.chatId == currentChatId && it.savedAt == null }.map { it.id }
    }
    var seenSentIds by remember(currentChatId) { mutableStateOf(emptySet<Long>()) }
    LaunchedEffect(sentIds, showLoadingIndicator) {
        val justSent = sentIds.any { it !in seenSentIds }
        seenSentIds = sentIds.toSet()
        if (justSent) floatContext.autoScrollToBottom = true
        if ((justSent || autoScrollToBottom) && !hasNewerDisplayHistory && showLoadingIndicator) {
            scrollState.animateScrollToItem(0)
        }
    }
    val renderItems = buildList<Any> {
        if (hasNewerDisplayHistory) {
            add(FloatingLoadNewerItem)
        }
        if (showLoadingIndicator) {
            add(FloatingLoadingItem)
        }
        addAll(displayMessages)
        if (hasOlderDisplayHistory) {
            add(FloatingLoadOlderItem)
        }
    }

    Box(modifier = Modifier.fillMaxSize()) {
        LazyColumn(
            modifier = Modifier
                .fillMaxSize(),
            state = scrollState,
            reverseLayout = true,
            contentPadding = PaddingValues(horizontal = appearance.chatAreaHorizontalPadding.dp, vertical = 16.dp)
        ) {
            itemsIndexed(
                items = renderItems,
                key = { renderIndex, item ->
                    when (item) {
                        is ChatMessage -> FloatingMessageKey(currentChatId, item.sender, item.timestamp)
                        FloatingLoadOlderItem -> "floating_load_older_history"
                        FloatingLoadNewerItem -> "floating_load_newer_history"
                        FloatingLoadingItem -> "floating_loading_indicator"
                        else -> item.hashCode()
                    }
                },
            ) { renderIndex, item ->
                when (item) {
                    FloatingLoadOlderItem -> {
                        Text(
                            text = loadMoreText,
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable {
                                    if (
                                        hasOlderDisplayHistory &&
                                        !isLoadingDisplayWindow &&
                                        chatCore != null
                                    ) {
                                        chatCore.loadOlderMessagesForCurrentChat(viewport = viewport)
                                    }
                                }
                                .padding(vertical = 16.dp),
                            style = loadMoreTextStyle,
                            color = Color.Gray,
                            textAlign = TextAlign.Center
                        )
                        Spacer(modifier = Modifier.height(4.dp))
                    }

                    FloatingLoadNewerItem -> {
                        Text(
                            text = loadNewerText,
                            modifier = Modifier
                                .fillMaxWidth()
                                .clickable {
                                    if (
                                        hasNewerDisplayHistory &&
                                        !isLoadingDisplayWindow &&
                                        chatCore != null
                                    ) {
                                        chatCore.loadNewerMessagesForCurrentChat(viewport = viewport)
                                    }
                                }
                                .padding(vertical = 16.dp),
                            style = loadMoreTextStyle,
                            color = Color.Gray,
                            textAlign = TextAlign.Center,
                        )
                        Spacer(modifier = Modifier.height(4.dp))
                    }

                    is ChatMessage -> {
                        val actualIndex = messages.indexOfFirst { it.timestamp == item.timestamp && it.sender == item.sender }

                        com.ai.assistance.operit.ui.features.chat.components.ResponseProcessMessage(
                            responseProcessState, actualIndex, appearance.aiTextColor,
                        ) { messageIndex ->
                        val floatingMessage = messages[messageIndex]
                        FloatingMessageItem(
                            index = messageIndex,
                            message = floatingMessage,
                            // A reply written as several messages repeats its totals on each of them,
                            // like the main chat, where only the row that closes the card shows them.
                            // A collaboration row between two of them keeps the card open there, so it
                            // is not what closes this reply here either.
                            closesTurn =
                                floatingMessage.sentAt <= 0L ||
                                    messages
                                        .asSequence()
                                        .drop(messageIndex + 1)
                                        .firstOrNull { !it.displayMode.isCollaborationEvent }
                                        ?.sentAt != floatingMessage.sentAt,
                            showAssistantHeader =
                                !com.ai.assistance.operit.ui.features.chat.components.isAssistantContinuation(
                                    messages, messageIndex,
                                ),
                            appearance = appearance,
                            heightMemory = messageHeightMemory,
                            showTokenStats = showTokenStats,
                            showTimingStats = showTimingStats,
                            showTimestamp = showTimestamp,
                        )
                        Spacer(modifier = Modifier.height(8.dp))
                        }
                    }

                    FloatingLoadingItem -> {
                        Box(modifier = Modifier.fillMaxWidth().padding(start = 16.dp)) {
                            LoadingDotsIndicator(MaterialTheme.colorScheme.onSurface)
                        }
                    }

                    else -> Unit
                }
            }
        }

        // 滚动到底部按钮
        Box(Modifier.align(Alignment.BottomCenter).padding(bottom = 16.dp)) {
        ScrollToBottomButton(
            scrollState = scrollState,
            coroutineScope = coroutineScope,
            autoScrollToBottom = autoScrollToBottom,
            hasNewerDisplayHistory = hasNewerDisplayHistory,
            onRequestLatestMessages = {
                chatCore?.showLatestMessagesForCurrentChat()
            },
            reverseLayout = true,
            onAutoScrollToBottomChange = onAutoScrollToBottomChange,
        )
        }
    }
}

private data object FloatingLoadOlderItem

private data object FloatingLoadNewerItem

private data object FloatingLoadingItem

@Composable
private fun FloatingMessageItem(
    index: Int,
    message: ChatMessage,
    closesTurn: Boolean,
    appearance: ChatAppearance,
    heightMemory: ChatMessageHeightMemory,
    showTokenStats: Boolean,
    showTimingStats: Boolean,
    showTimestamp: Boolean,
    showAssistantHeader: Boolean,
) {
    // A reverse LazyColumn reverses separate roots within an item as well.
    Column(Modifier.fillMaxWidth()) {
        with(appearance) {
            when (chatStyle) {
                ChatStyle.CURSOR -> CursorStyleChatMessage(
                    message = message,
                    showAssistantHeader = showAssistantHeader,
                    userMessageColor = userMessageColor,
                    aiMessageColor = aiMessageColor,
                    userTextColor = userTextColor,
                    aiTextColor = aiTextColor,
                    systemMessageColor = systemMessageColor,
                    systemTextColor = systemTextColor,
                    thinkingBackgroundColor = thinkingBackgroundColor,
                    thinkingTextColor = thinkingTextColor,
                    userMessageLiquidGlassEnabled = cursorUserBubbleLiquidGlass,
                    userMessageWaterGlassEnabled = cursorUserBubbleWaterGlass,
                    heightMemory = heightMemory,
                    index = index,
                    enableDialogs = false,
                )
                ChatStyle.BUBBLE -> BubbleStyleChatMessage(
                    message = message,
                    showAssistantHeader = showAssistantHeader,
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
                    heightMemory = heightMemory,
                    index = index,
                    enableDialogs = false,
                )
            }
        }
        if (message.sender == "ai" && closesTurn) {
            MessageFooterBar(
                message = message,
                showMessageTokenStats = showTokenStats,
                showMessageTimingStats = showTimingStats,
                showMessageTimestamp = showTimestamp,
                allowVariantSelection = false,
                onSelectVariant = {},
            )
        }
    }
}

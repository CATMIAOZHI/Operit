package com.ai.assistance.operit.ui.features.chat.screens

import com.ai.assistance.operit.ui.features.orbit.OrbitAwareAlertDialog
import com.ai.assistance.operit.ui.features.chat.components.rememberChatAppearance

import android.os.Build
import android.provider.Settings
import androidx.annotation.RequiresApi
import com.ai.assistance.operit.util.AppLogger
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.compose.BackHandler
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutVertically
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.ScrollState
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Code
import androidx.compose.material.icons.filled.CodeOff
import androidx.compose.material.icons.filled.Terminal
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import com.ai.assistance.operit.ui.components.CustomScaffold
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.layout.Layout
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.tooling.preview.Preview
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.viewmodel.compose.viewModel
import com.ai.assistance.operit.R
import com.ai.assistance.operit.core.tools.AIToolHandler
import com.ai.assistance.operit.core.tools.ChatTodoTool
import com.ai.assistance.operit.data.model.AITool
import com.ai.assistance.operit.data.model.ApiProviderType
import com.ai.assistance.operit.data.model.AttachmentInfo
import com.ai.assistance.operit.data.model.CharacterCardChatModelBindingMode
import com.ai.assistance.operit.data.model.CharacterCardMemoryProfileBindingMode
import com.ai.assistance.operit.data.model.ChatKind
import com.ai.assistance.operit.data.model.InputProcessingState
import com.ai.assistance.operit.data.model.ToolParameter
import com.ai.assistance.operit.data.preferences.ApiPreferences
import com.ai.assistance.operit.data.preferences.DisplayPreferencesManager
import com.ai.assistance.operit.data.preferences.UserPreferencesManager
import com.ai.assistance.operit.data.preferences.WaifuPreferences
import com.ai.assistance.operit.data.repository.SubagentRunRepository
import com.ai.assistance.operit.features.reading.ReadingCompanionAudit
import com.ai.assistance.operit.ui.components.ErrorDialog
import com.ai.assistance.operit.ui.features.chat.components.*
import com.ai.assistance.operit.ui.features.chat.components.style.input.agent.AgentChatInputSection
import com.ai.assistance.operit.ui.features.chat.components.style.input.classic.ClassicChatInputSection
import com.ai.assistance.operit.ui.features.chat.components.style.input.common.ChatInputEvents
import com.ai.assistance.operit.ui.features.chat.components.style.input.common.ChatInputHookContext
import com.ai.assistance.operit.ui.features.chat.components.style.input.common.ChatInputHookResult
import com.ai.assistance.operit.ui.features.chat.components.style.input.common.ChatInputHookRegistry
import com.ai.assistance.operit.ui.features.chat.components.style.input.common.ChatInputSubmitActions
import com.ai.assistance.operit.ui.features.chat.components.style.input.classic.ClassicChatSettingsBar
import com.ai.assistance.operit.ui.features.chat.components.style.input.common.PendingQueueMessageItem
import com.ai.assistance.operit.ui.features.chat.components.style.bubble.BubbleImageStyleConfig
import com.ai.assistance.operit.ui.features.chat.components.AndroidExportDialog
import com.ai.assistance.operit.ui.features.chat.components.ExportCompleteDialog
import com.ai.assistance.operit.ui.features.chat.components.ExportPlatformDialog
import com.ai.assistance.operit.ui.features.chat.components.ExportProgressDialog
import com.ai.assistance.operit.ui.features.chat.components.WindowsExportDialog
import com.ai.assistance.operit.ui.features.chat.webview.MentionSuggestionPanelStyle
import com.ai.assistance.operit.ui.features.chat.webview.workspace.WorkspaceScreen
import com.ai.assistance.operit.ui.features.chat.webview.MentionSuggestionPanel
import com.ai.assistance.operit.ui.features.chat.webview.computer.ComputerScreen
import com.ai.assistance.operit.ui.features.chat.viewmodel.ChatViewModel
import com.ai.assistance.operit.ui.main.LocalTopBarActions
import com.ai.assistance.operit.ui.main.navigation.AppRouterGateway
import com.ai.assistance.operit.ui.main.components.LocalAppBarContentColor
import com.ai.assistance.operit.ui.main.screens.GestureStateHolder
import com.ai.assistance.operit.ui.main.SharedFileHandler
import java.io.File
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.sample
import kotlinx.coroutines.flow.flowOf
import com.ai.assistance.operit.data.preferences.CharacterCardManager
import com.ai.assistance.operit.data.preferences.CharacterGroupCardManager
import com.ai.assistance.operit.ui.common.rememberLocal
import com.ai.assistance.operit.ui.main.components.LocalIsCurrentScreen
import com.ai.assistance.operit.ui.main.components.LocalSetScreenSoftInputMode
import com.ai.assistance.operit.ui.main.components.LocalSetUseScreenImePadding
import kotlinx.coroutines.launch
import kotlinx.coroutines.delay
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.isActive
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.unit.Constraints
import androidx.compose.ui.unit.dp
import com.ai.assistance.operit.data.preferences.ActivePromptManager
import com.ai.assistance.operit.data.model.ActivePrompt
import com.ai.assistance.operit.ui.features.chat.viewmodel.ChatHistoryDisplayMode
import com.ai.assistance.operit.ui.features.chat.viewmodel.PendingMessageQueueState
import com.ai.assistance.operit.ui.theme.getTextColorForBackground
import com.ai.assistance.operit.plugins.chatview.ChatViewEvent
import com.ai.assistance.operit.plugins.chatview.ChatViewHookParams
import com.ai.assistance.operit.plugins.chatview.ChatViewHookPluginRegistry
import java.util.UUID

/** An empty chat header, for an audit record whose page shows its title in the top bar. */
private val NoChatHeader: @Composable () -> Unit = {}

@RequiresApi(Build.VERSION_CODES.O)
@OptIn(ExperimentalMaterial3Api::class)
@Composable
@Preview(showBackground = true)
fun AIChatScreen(
        padding: PaddingValues = PaddingValues(),
        viewModel: ChatViewModel? = null,
        isFloatingMode: Boolean = false,
        embedded: Boolean = false,
        onLoading: (Boolean) -> Unit = {},
        onError: (String) -> Unit = {},
        hasBackgroundImage: Boolean = false,
        onNavigateToTokenConfig: () -> Unit = {},
        onNavigateToSettings: () -> Unit = {},
        onNavigateToUserPreferences: () -> Unit = {},
        onNavigateToModelConfig: () -> Unit = {},
        // Null hides the notice about broken function bindings: Orbit sets its models on its own page.
        onNavigateToFunctionalConfig: (() -> Unit)? = onNavigateToSettings,
        onNavigateToOnboardingModelConfig: () -> Unit = {},
        onNavigateToModelPrompts: () -> Unit = {},
        onNavigateToPackageManager: () -> Unit = {},
        /** Opens the Orbit page, after something was shared to Orbit. Without it, sharing to Orbit is not offered. */
        onNavigateToOrbit: (() -> Unit)? = null,
        onNavigateBack: () -> Unit = {},
        onGestureConsumed: (Boolean) -> Unit = {},
        /** Keeps the screen on this chat, for pages that show one fixed chat such as Orbit. */
        chatIdOverride: String? = null,
        /** Replaces the chat header, for pages that show one fixed chat such as Orbit. */
        headerContent: (@Composable () -> Unit)? = null,
        /**
         * The audit record (a reading or memory audit chat) this page shows, read only: no input
         * box, chat list, panels, share prompt or run management. The page puts the record in the
         * main runtime itself and takes it out again when it closes.
         */
        transcriptChatId: String? = null,
        /** The token of the opening made for this record page; a page without its opening is turned away. */
        transcriptOpening: String? = null,
        /**
         * The record Orbit's app lock lets through (any record, for one that is not an Orbit's): the
         * page opens and shows a record only when it is this one.
         */
        recordUnlocked: String? = null,
        /** Told which record the page shows, once it is checked (null before), for the lock. */
        onRecordShown: (String?) -> Unit = {},
) {
    val context = LocalContext.current
    val density = LocalDensity.current
    val colorScheme = MaterialTheme.colorScheme
    val isCurrentScreen = LocalIsCurrentScreen.current
    val transcriptOnly = transcriptChatId != null
// Correctly initialize ViewModel using the viewModel() composable function
val actualViewModel: ChatViewModel = viewModel ?: viewModel { ChatViewModel(context.applicationContext) }

    // 设置权限系统的颜色方案
    LaunchedEffect(colorScheme) { actualViewModel.setPermissionSystemColorScheme(colorScheme) }

    // Monitor shared files from external apps
    val sharedFiles by SharedFileHandler.sharedFiles.collectAsState()
    val sharedFileText by SharedFileHandler.sharedFileText.collectAsState()
    val sharedText by SharedFileHandler.sharedText.collectAsState()

    // 添加麦克风权限请求启动器
    val requestMicrophonePermissionLauncher =
            rememberLauncherForActivityResult(
                    contract = ActivityResultContracts.RequestPermission()
            ) { isGranted ->
                if (isGranted) {
                    // This launcher is now used inside the ViewModel's permission check flow
                    // It's kept here because it's tied to the composable lifecycle.
                    // The actual logic is now triggered from within the ViewModel after the check.
                } else {
                    // 权限被拒绝
                    android.widget.Toast.makeText(
                                    context,
                                    context.getString(R.string.microphone_permission_denied),
                                    android.widget.Toast.LENGTH_SHORT
                            )
                            .show()
                }
            }

    // Get background image state
    val preferencesManager = remember { UserPreferencesManager.getInstance(context) }
    val displayPreferencesManager = remember { DisplayPreferencesManager.getInstance(context) }
    val useBackgroundImage by preferencesManager.useBackgroundImage.collectAsState(initial = false)
    val backgroundImageUri by preferencesManager.backgroundImageUri.collectAsState(initial = null)
    val chatHeaderTransparent by preferencesManager.chatHeaderTransparent.collectAsState(initial = false)
    val chatInputTransparentPref by preferencesManager.chatInputTransparent.collectAsState(initial = false)
    val chatInputFloatingPref by preferencesManager.chatInputFloating.collectAsState(initial = true)
    val chatInputLiquidGlassRaw by
        preferencesManager.chatInputLiquidGlass.collectAsState(initial = false)
    val chatInputWaterGlassPref by
        preferencesManager.chatInputWaterGlass.collectAsState(initial = false)
    val chatHeaderHistoryIconColor by preferencesManager.chatHeaderHistoryIconColor.collectAsState(
            initial = null
    )
    val chatHeaderPipIconColor by preferencesManager.chatHeaderPipIconColor.collectAsState(initial = null)
    val chatHeaderOverlayMode by preferencesManager.chatHeaderOverlayMode.collectAsState(initial = false)
    val showInputProcessingStatusPreference by preferencesManager.showInputProcessingStatus.collectAsState(initial = true)
    val enableEnterToSend by displayPreferencesManager.enableEnterToSend.collectAsState(initial = false)
    val showChatFloatingDotsAnimation by
        preferencesManager.showChatFloatingDotsAnimation.collectAsState(initial = true)
    val hasBackgroundImageFromPrefs = useBackgroundImage && backgroundImageUri != null

    val chatAppearance = rememberChatAppearance()
    // An Orbit chat always reads as message bubbles, whatever style regular chats use.
    val orbitLook = com.ai.assistance.operit.ui.features.chat.components.LocalOrbitChatLook.current
    val effectiveHasBackgroundImage = !orbitLook && (hasBackgroundImage || hasBackgroundImageFromPrefs)
    // Orbit's developer view is for reading what happened: no input box, nothing that rewrites
    // the conversation.
    val orbitDevView = com.ai.assistance.operit.ui.features.chat.components.LocalShowHiddenChatRows.current
    // Orbit has its own status at the end of the transcript.
    val showInputProcessingStatus = showInputProcessingStatusPreference && !orbitLook
    val chatStyle = if (orbitLook) ChatStyle.BUBBLE else chatAppearance.chatStyle
    // Orbit keeps its own input box: the default one, whatever input style regular chats use.
    val inputStyle = if (orbitLook) UserPreferencesManager.INPUT_STYLE_CLASSIC else chatAppearance.inputStyle
    val chatInputTransparent = !orbitLook && chatInputTransparentPref
    val chatInputFloating = orbitLook || chatInputFloatingPref
    val chatInputWaterGlass = !orbitLook && chatInputWaterGlassPref
    val chatInputLiquidGlass = !orbitLook && chatInputLiquidGlassRaw && !chatInputWaterGlass
    val cursorUserBubbleLiquidGlass = !orbitLook && chatAppearance.cursorUserBubbleLiquidGlass
    val cursorUserBubbleWaterGlass = !orbitLook && chatAppearance.cursorUserBubbleWaterGlass
    val bubbleUserBubbleLiquidGlass = !orbitLook && chatAppearance.bubbleUserBubbleLiquidGlass
    val bubbleUserBubbleWaterGlass = !orbitLook && chatAppearance.bubbleUserBubbleWaterGlass
    // Orbit replies are plain gray bubbles, like a messaging app; no glass effects.
    val bubbleAiBubbleLiquidGlass = !orbitLook && chatAppearance.bubbleAiBubbleLiquidGlass
    val bubbleAiBubbleWaterGlass = !orbitLook && chatAppearance.bubbleAiBubbleWaterGlass
    // Orbit's bubbles are always round, like a messaging app's.
    val bubbleUserRoundedCornersEnabled = orbitLook || chatAppearance.bubbleUserRoundedCornersEnabled
    val bubbleAiRoundedCornersEnabled = orbitLook || chatAppearance.bubbleAiRoundedCornersEnabled
    val userMessageColor = if (orbitLook) com.ai.assistance.operit.ui.features.orbit.LocalOrbitBubbleColor.current
        else chatAppearance.userMessageColor
    val orbitDarkBackground =
        androidx.compose.material3.MaterialTheme.colorScheme.background.luminance() < 0.5f
    val aiMessageColor =
        if (orbitLook) {
            if (orbitDarkBackground) Color(0xFF2C2C2E) else Color(0xFFE9E9EB)
        } else {
            chatAppearance.aiMessageColor
        }
    val userTextColor = if (orbitLook) {
        if (userMessageColor.luminance() > 0.5f) Color(0xFF1C1C1E) else Color(0xFFF2F2F7)
    } else chatAppearance.userTextColor
    val aiTextColor =
        if (orbitLook) {
            if (orbitDarkBackground) Color(0xFFF2F2F7) else Color(0xFF1C1C1E)
        } else {
            chatAppearance.aiTextColor
        }
    val systemMessageColor = chatAppearance.systemMessageColor
    val systemTextColor = chatAppearance.systemTextColor
    val thinkingBackgroundColor = chatAppearance.thinkingBackgroundColor
    val thinkingTextColor = chatAppearance.thinkingTextColor
    val bubbleUserImageStyle = if (orbitLook) null else chatAppearance.bubbleUserImageStyle
    val bubbleAiImageStyle = if (orbitLook) null else chatAppearance.bubbleAiImageStyle
    val bubbleUserContentPaddingLeft = chatAppearance.bubbleUserContentPaddingLeft
    val bubbleUserContentPaddingRight = chatAppearance.bubbleUserContentPaddingRight
    val bubbleAiContentPaddingLeft = chatAppearance.bubbleAiContentPaddingLeft
    val bubbleAiContentPaddingRight = chatAppearance.bubbleAiContentPaddingRight
    // Orbit's bubbles sit close to the screen edges, the same on both sides, like a messaging app.
    val chatAreaHorizontalPadding = if (orbitLook) 12f else chatAppearance.chatAreaHorizontalPadding

    // 添加编辑按钮和编辑状态
    val editingMessageIndex = remember { mutableStateOf<Int?>(null) }
    val editingMessageContent = remember { mutableStateOf("") }

    // Collect state from ViewModel
    val apiKey by actualViewModel.apiKey.collectAsState()
    val activeChatConfigId by actualViewModel.activeChatConfigId.collectAsState()
    val modelName by actualViewModel.modelName.collectAsState()
    val chatHistory by actualViewModel.chatHistory.collectAsState()
    val displayedChatId by actualViewModel.displayedChatId.collectAsState()
    val openingChatId by actualViewModel.openingChatId.collectAsState()
    val initialSelectionResolved by actualViewModel.initialSelectionResolved.collectAsState()
    // 仅对当前会话显示处理中状态（影响“停止/发送”按钮）
    val isLoading by actualViewModel.currentChatIsLoading.collectAsState()
    val errorMessage by actualViewModel.errorMessage.collectAsState()
    // 按会话隔离的输入处理状态（用于进度条文案）
    val inputProcessingState by actualViewModel.currentChatInputProcessingState.collectAsState()

    val featureStates by actualViewModel.featureToggles.collectAsState()
    val enableThinkingMode by actualViewModel.enableThinkingMode.collectAsState() // 收集思考模式状态
    val savedThinkingQualityLevel by actualViewModel.thinkingQualityLevel.collectAsState()
    val enableMemoryAutoUpdate by actualViewModel.enableMemoryAutoUpdate.collectAsState()
    val enableMaxContextMode by actualViewModel.enableMaxContextMode.collectAsState()
    val enableTools by actualViewModel.enableTools.collectAsState()
    val toolPromptVisibility by actualViewModel.toolPromptVisibility.collectAsState()
    val toolPromptOrder by actualViewModel.toolPromptOrder.collectAsState()
    val disableStreamOutput by actualViewModel.disableStreamOutput.collectAsState()
    val disableUserPreferenceDescription by
            actualViewModel.disableUserPreferenceDescription.collectAsState()
    val summaryTokenThreshold by actualViewModel.summaryTokenThreshold.collectAsState()
    val isAutoReadEnabled by actualViewModel.isAutoReadEnabled.collectAsState()
    // The workspace and the terminal belong to the normal chat page, the chat list to any chat
    // not shown on Orbit's behalf. The chat inside Orbit shares this view model but has no top
    // bar to close them, so it never shows them (they stay as they were for the chat page).
    val ownsChatPanels = !embedded && chatIdOverride == null && !transcriptOnly
    val chatHistorySelectorState by actualViewModel.showChatHistorySelector.collectAsState()
    val showChatHistorySelector = chatHistorySelectorState && chatIdOverride == null && !transcriptOnly
    val chatHistories by actualViewModel.chatHistories.collectAsState()
    val chatHistoriesLoaded by actualViewModel.chatHistoriesLoaded.collectAsState()
    val currentChatId by actualViewModel.currentChatId.collectAsState()
    if (chatIdOverride != null) {
        LaunchedEffect(chatIdOverride, currentChatId) {
            if (currentChatId != chatIdOverride) actualViewModel.switchChat(chatIdOverride, refreshWorkspace = false)
        }
    }
    val hasNewerDisplayHistory by actualViewModel.hasNewerDisplayHistory.collectAsState()
    val isLoadingDisplayWindow by actualViewModel.isLoadingDisplayWindow.collectAsState()
    val popupMessage by actualViewModel.popupMessage.collectAsState()
    val chatViewRuntime = if (isFloatingMode) "floating" else "main"
    val chatViewId = rememberSaveable { UUID.randomUUID().toString() }
    val currentChatView = remember(chatHistories, currentChatId) {
        chatHistories.find { it.id == currentChatId }
    }
    val isSubagentChat = currentChatView?.chatKind == ChatKind.SUBAGENT.name
    val isHiddenReadingAuditChat =
        (
            currentChatView?.isHidden == true &&
                (ReadingCompanionAudit.isPermanentHiddenReason(currentChatView.hiddenReason) ||
                    currentChatView.hiddenReason == "MEMORY_LEARNING")
        ) || com.ai.assistance.operit.core.chat.AuditChatNavigation.hasPendingReturnFor(currentChatId)
    val isReadOnlyTranscript = transcriptOnly || isSubagentChat || isHiddenReadingAuditChat
    // A record page shows the record the user picked: the one opened, or another of the same batch
    // picked in its header since. Nothing of it shows (and nothing is built) until the page was let
    // in by the opening made for it (never by a bare route), the pick was checked to be a record,
    // Orbit's lock let it through (when it is an Orbit's) and the main runtime has it open; the
    // runtime opens it only once the lock let it through. The pick and the chat to go back to stay
    // with the page when it is rebuilt; the pick is null until let in.
    var recordId by rememberSaveable(transcriptChatId) { mutableStateOf<String?>(null) }
    var recordReturnChatId by rememberSaveable(transcriptChatId) { mutableStateOf<String?>(null) }
    var recordChecked by remember(transcriptChatId) { mutableStateOf<String?>(null) }
    var leavingRecord by remember(transcriptChatId) { mutableStateOf(false) }
    // Every record this page let in for the main runtime, kept when the page is rebuilt, so
    // closing takes any of them back out.
    var recordsShown by rememberSaveable(transcriptChatId) { mutableStateOf<List<String>>(emptyList()) }
    val recordContentReady = !transcriptOnly || (
        recordId != null && recordChecked == recordId && recordUnlocked == recordId &&
            currentChatId == recordId && displayedChatId == recordId
        )
    if (transcriptChatId != null) {
        // The page's own name: the token of the opening made for it. Two pages on the same record
        // tell each other apart by it, so only the one holding the main runtime gives it back.
        val recordPage = transcriptOpening
        val chatDao = remember(context) {
            com.ai.assistance.operit.data.db.AppDatabase.getDatabase(context.applicationContext).chatDao()
        }
        val mainHistory = remember(context) {
            com.ai.assistance.operit.api.chat.ChatRuntimeHolder.getInstance(context.applicationContext)
                .getCore(com.ai.assistance.operit.api.chat.ChatRuntimeSlot.MAIN).getChatHistoryDelegate()
        }
        val stillHere by rememberUpdatedState(isCurrentScreen)
        // Leaves only from the front; a page already being taken away has nothing to leave.
        val leaveRecord = {
            if (!leavingRecord && stillHere) {
                leavingRecord = true
                onNavigateBack()
            }
        }
        // Let in once, by the opening made for this page; a rebuilt page was let in already.
        LaunchedEffect(transcriptChatId) {
            if (recordId != null) return@LaunchedEffect
            val opening = com.ai.assistance.operit.core.chat.AuditChatNavigation
                .takeOpening(transcriptChatId, transcriptOpening)
            if (opening == null) {
                leaveRecord()
                return@LaunchedEffect
            }
            recordReturnChatId = opening.returnChatId
            recordId = opening.chatId
        }
        // Each pick is checked to be a record before anything of it shows.
        LaunchedEffect(recordId) {
            val target = recordId ?: return@LaunchedEffect
            recordChecked = null
            // A pick that cannot be read is turned away like one that is not a record.
            val record = try {
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    chatDao.getChatById(target)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                AppLogger.w("AIChatScreen", "Record page could not read the record", e)
                null
            }?.takeIf { it.isHidden || it.chatKind == ChatKind.SUBAGENT.name }
            if (leavingRecord) return@LaunchedEffect
            if (record == null) {
                leaveRecord()
                return@LaunchedEffect
            }
            if (target !in recordsShown) recordsShown = ArrayList(recordsShown + target)
            recordChecked = target
        }
        val latestOnRecordShown by rememberUpdatedState(onRecordShown)
        LaunchedEffect(recordChecked) { latestOnRecordShown(recordChecked) }
        // The main runtime opens the checked record once the lock let it through, never as the
        // saved current chat, and opens it again when something else moved it off while this page
        // is in front (Orbit handing back its chat as it closes, for one). The page in front holds
        // the runtime, also when another page on the same record had put it there.
        LaunchedEffect(recordChecked, recordUnlocked, currentChatId, openingChatId, isCurrentScreen) {
            val target = recordChecked?.takeIf { it == recordId && it == recordUnlocked } ?: return@LaunchedEffect
            val page = recordPage ?: return@LaunchedEffect
            if (leavingRecord || !isCurrentScreen) return@LaunchedEffect
            com.ai.assistance.operit.core.chat.AuditChatNavigation.holdMain(page)
            if (openingChatId != target && (openingChatId != null || currentChatId != target)) {
                actualViewModel.switchChatLocally(target, scrollToBottom = false)
            }
        }
        // Closing runs once, however the page goes: by any way back (awaited before the page
        // leaves) or taken away with the other pages (a side menu entry, a shortcut). Only when
        // this page still holds the main runtime on one of its records does it come out; a chat
        // the next page is opening, or the same record another page holds, stays.
        // The runtime goes to the chat the record was opened from, or else the saved current chat,
        // or else the visible chat it is on, which also stops a record still opening from landing
        // after the page is gone; with none of them (or when they cannot be read) it shows no chat.
        val recordClosed = remember(transcriptChatId) { java.util.concurrent.atomic.AtomicBoolean(false) }
        val closeRecords: suspend () -> Unit = close@{
            leavingRecord = true
            if (!recordClosed.compareAndSet(false, true)) return@close
            val page = recordPage ?: return@close
            // Once begun, closing finishes even when the page's own work is cancelled on the way
            // (the window going away while the chats are read), so no record stays behind.
            kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                val navigation = com.ai.assistance.operit.core.chat.AuditChatNavigation
                val records = recordsShown.toSet() + listOfNotNull(recordId, transcriptChatId.takeIf { recordId != null })
                fun holds() = navigation.holdsMain(page) && mainHistory.holdsRecord(records)
                if (!holds()) {
                    navigation.releaseMain(page)
                    return@withContext
                }
                suspend fun visible(chatId: String?): String? =
                    chatId?.takeIf { it !in records }?.let { id ->
                        kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { chatDao.getChatById(id) }
                    }?.takeIf { !it.isHidden && it.chatKind != ChatKind.SUBAGENT.name }?.id
                val backTo = try {
                    visible(recordReturnChatId)
                        ?: visible(
                            com.ai.assistance.operit.data.repository.ChatHistoryManager.getInstance(context.applicationContext)
                                .persistedCurrentChatId.first(),
                        )
                        ?: visible(mainHistory.currentChatId.value)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    AppLogger.w("AIChatScreen", "Record page could not read the chat to go back to", e)
                    null
                }
                // Another page may have taken the runtime while the chats were read.
                if (holds()) mainHistory.leaveRecords(records, backTo)
                navigation.releaseMain(page)
            }
        }
        com.ai.assistance.operit.ui.main.navigation.RegisterRouteBackGuard {
            closeRecords()
            true
        }
        val hostActivity = remember(context) {
            generateSequence(context) { (it as? android.content.ContextWrapper)?.baseContext }
                .filterIsInstance<android.app.Activity>().firstOrNull()
        }
        DisposableEffect(transcriptChatId) {
            onDispose {
                // Rebuilt with the window (a rotation), the page comes back on the same record.
                if (!recordClosed.get() && hostActivity?.isChangingConfigurations != true) {
                    kotlinx.coroutines.CoroutineScope(
                        kotlinx.coroutines.SupervisorJob() + kotlinx.coroutines.Dispatchers.Main.immediate +
                            kotlinx.coroutines.CoroutineExceptionHandler { _, e ->
                                AppLogger.e("AIChatScreen", "Record page failed to give back the main chat", e)
                            },
                    ).launch { closeRecords() }
                }
            }
        }
    }
    // Orbit's WeChat channel: read here, answered in WeChat, so it has no input box of its own.
    val orbitChannel = com.ai.assistance.operit.ui.features.chat.components.LocalOrbitReadOnlyChannel.current
        ?.takeIf { orbitLook }
    val isOrbitWeixinChannel = orbitChannel != null
    val subagentRunRepository = remember(context) { SubagentRunRepository.getInstance(context) }
    val sharedCurrentSubagentRun =
        currentChatView
            ?.takeIf { isSubagentChat }
            ?.let { chat ->
                key(chat.id, subagentRunRepository) {
                    val runState =
                        remember { subagentRunRepository.observeByChildChatId(chat.id) }
                            .collectAsState(initial = null)
                    remember {
                        com.ai.assistance.operit.ui.features.chat.components.CurrentSubagentRunState(
                            chat.id,
                            runState,
                        )
                    }
                }
            }
    val currentSubagentRun =
        sharedCurrentSubagentRun?.run?.value?.takeIf { it.childChatId == currentChatView?.id }
    val sharedParentChatId =
        if (isSubagentChat) currentChatView?.parentChatId else currentChatView?.id
    val sharedParentRuns =
        sharedParentChatId?.let { parentId ->
            key(parentId, subagentRunRepository) {
                val runs = remember { subagentRunRepository.observeSummariesByParentChatId(parentId) }
                    .collectAsState(initial = emptyList())
                remember {
                    com.ai.assistance.operit.ui.features.chat.components.TranscriptRunSnapshot(parentId, runs)
                }
            }
        }
    val exitHiddenReadingAuditRun: () -> Unit = exit@{
        // A record page leaves through its route's back, which returns the main runtime once.
        if (transcriptOnly) {
            onNavigateBack()
            return@exit
        }
        val auditChildChatId = currentChatView?.id ?: currentChatId.orEmpty()
        val rememberedReturnChatId =
            ReadingCompanionAudit.takeReturnChat(auditChildChatId)
        val fallbackReturnChatId =
            chatHistories
                .firstOrNull { chat ->
                    chat.id != auditChildChatId &&
                        !chat.isHidden &&
                        chat.chatKind == ChatKind.NORMAL.name
                }
                ?.id
                ?: chatHistories
                    .firstOrNull { chat ->
                        chat.id != auditChildChatId && !chat.isHidden
                    }
                    ?.id
        if (rememberedReturnChatId != null) {
            actualViewModel.switchChatLocally(
                rememberedReturnChatId,
                scrollToBottom = false,
            )
        } else {
            fallbackReturnChatId?.let { returnChatId ->
                actualViewModel.switchChat(returnChatId, scrollToBottom = false)
            }
        }
        onNavigateBack()
    }
    // A chat shown on a host's behalf (Orbit's developer view) is left through the host's own
    // back, which also clears what it asked to show; going to the parent here would only be
    // switched back to the shown chat again.
    BackHandler(
        enabled =
            chatIdOverride == null && !transcriptOnly && (isHiddenReadingAuditChat ||
                (isSubagentChat && currentChatView?.parentChatId != null)),
    ) {
        if (isHiddenReadingAuditChat) {
            exitHiddenReadingAuditRun()
        } else {
            currentChatView?.parentChatId?.let { parentChatId ->
                actualViewModel.switchChat(parentChatId, scrollToBottom = false)
            }
        }
    }
    val latestChatViewParams by rememberUpdatedState(
        ChatViewHookParams(
            context = context,
            viewId = chatViewId,
            chatId = currentChatId,
            workspacePath = currentChatView?.workspace,
            workspaceEnv = currentChatView?.workspaceEnv,
            runtime = chatViewRuntime,
            title = currentChatView?.title
        )
    )
    var hasDispatchedChatViewOpen by remember(chatViewId) { mutableStateOf(false) }
    // A record page is not a chat view: plugins are told nothing of the record it shows.
    if (!transcriptOnly) {
        LaunchedEffect(
            chatViewId,
            currentChatId,
            currentChatView?.workspace,
            currentChatView?.workspaceEnv,
            currentChatView?.title,
            chatViewRuntime
        ) {
            val event =
                if (hasDispatchedChatViewOpen) {
                    ChatViewEvent.VIEW_UPDATED
                } else {
                    hasDispatchedChatViewOpen = true
                    ChatViewEvent.VIEW_OPENED
                }
            ChatViewHookPluginRegistry.dispatchAsync(event, latestChatViewParams)
        }
        DisposableEffect(chatViewId) {
            onDispose {
                ChatViewHookPluginRegistry.dispatchAsync(
                    ChatViewEvent.VIEW_CLOSED,
                    latestChatViewParams
                )
            }
        }
    }
    // 收集滚动事件
    // 从ViewModel收集新的状态
    val shouldShowConfigDialog by actualViewModel.shouldShowConfigDialog.collectAsState()
    val isWorkspaceOpen by actualViewModel.isWorkspaceOpen.collectAsState()
    val workspacePreparingState by actualViewModel.isWorkspacePreparing.collectAsState()
    val isWorkspacePreparing = workspacePreparingState && ownsChatPanels

    // 添加模型建议对话框状态
    var showModelSuggestionDialog by remember { mutableStateOf(false) }
    
    // 添加记忆文件夹选择对话框状态

    // 当模型名称加载后，检查是否为建议更换的模型
    LaunchedEffect(modelName) {
        if (modelName.isNotBlank() && modelName.contains("deepseek-r1-0528-qwen3-8b:free", ignoreCase = true)) {
            showModelSuggestionDialog = true
        }
    }

    // 模型建议对话框
    if (showModelSuggestionDialog && !transcriptOnly) {
        OrbitAwareAlertDialog(
            onDismissRequest = { showModelSuggestionDialog = false },
            title = { Text(stringResource(R.string.model_suggestion_title)) },
            text = { Text(stringResource(R.string.model_suggestion_message)) },
            confirmButton = {
                Row {
                    TextButton(onClick = {
                        showModelSuggestionDialog = false
                        // 如果用户已输入token，直接保存配置
                        actualViewModel.updateApiKey("")
                        actualViewModel.updateApiEndpoint(ApiPreferences.DEFAULT_API_ENDPOINT)
                        actualViewModel.updateModelName(ApiPreferences.DEFAULT_MODEL_NAME)
                        actualViewModel.updateApiProviderType(ApiProviderType.DEEPSEEK)
                        actualViewModel.saveApiSettings()

                    }) {
                        Text(stringResource(R.string.change_model))
                    }
                }
            },
            dismissButton = {
                TextButton(onClick = { showModelSuggestionDialog = false }) {
                    Text(stringResource(R.string.ignore))
                }
            }
        )
    }

    // 添加WebView刷新相关状态
    val webViewRefreshCounter by actualViewModel.webViewRefreshCounter.collectAsState()

    // Floating window mode state
    val isFloatingMode by actualViewModel.isFloatingMode.collectAsState()
    val canDrawOverlays = remember { mutableStateOf(Settings.canDrawOverlays(context)) }

    // UI state
    val historyListState = rememberLazyListState()
    var selectedHistoryCategoryName by
        rememberLocal(
            "chat_history_selected_category",
            ChatHistoryCategory.ALL.name,
        )
    val selectedHistoryCategory =
        runCatching { ChatHistoryCategory.valueOf(selectedHistoryCategoryName) }
            .getOrDefault(ChatHistoryCategory.ALL)
    var collapsedHistoryGroups by
        rememberLocal(
            "chat_history_collapsed_groups",
            emptySet<String>(),
        )
    var collapsedHistoryCharacters by
        rememberLocal(
            "chat_history_collapsed_characters",
            emptySet<String>(),
        )
    val coroutineScope = rememberCoroutineScope()
    val characterCardManager = remember { CharacterCardManager.getInstance(context) }
    val characterGroupCardManager = remember { CharacterGroupCardManager.getInstance(context) }
    val activePromptManager = remember { ActivePromptManager.getInstance(context) }
    val activePrompt by activePromptManager.activePromptFlow.collectAsState(
        initial = ActivePrompt.CharacterCard(CharacterCardManager.DEFAULT_CHARACTER_CARD_ID)
    )
    val activeCharacterCard by remember(activePrompt) {
        when (val prompt = activePrompt) {
            is ActivePrompt.CharacterCard -> characterCardManager.getCharacterCardFlow(prompt.id)
            is ActivePrompt.CharacterGroup -> flowOf(null)
        }
    }.collectAsState(initial = null)
    val activeCharacterGroup by remember(activePrompt) {
        when (val prompt = activePrompt) {
            is ActivePrompt.CharacterGroup -> characterGroupCardManager.getCharacterGroupCardFlow(prompt.id)
            is ActivePrompt.CharacterCard -> flowOf(null)
        }
    }.collectAsState(initial = null)
    var historyDisplayMode by rememberLocal(
        "chat_history_display_mode",
        ChatHistoryDisplayMode.BY_FOLDER
    )
    var autoSwitchCharacterCard by rememberLocal(
        "chat_history_auto_switch_character_card",
        false
    )
    var autoSwitchChatOnCharacterSelect by rememberLocal(
        "chat_history_auto_switch_chat_on_character_select",
        false
    )
    // Orbit chats belong to Orbit's own page and stay out of the normal chat list.
    val orbitChatIds by com.ai.assistance.operit.features.orbit.rememberOrbitChatIds()
    val visibleAllChatHistories = remember(chatHistories, orbitChatIds) {
        chatHistories.filter {
            it.chatKind != ChatKind.SUBAGENT.name && !it.isHidden && it.id !in orbitChatIds
        }
    }
    // Orbit's chat is this screen too; Orbit takes shares into its own input box, so only the
    // normal chat page in front asks where a share goes, offering the chats its list shows.
    if (chatIdOverride == null && !embedded && !transcriptOnly && isCurrentScreen) {
        SharedIncomingContentHandler(
            sharedFiles = sharedFiles,
            sharedFileText = sharedFileText,
            sharedText = sharedText,
            chatHistories = visibleAllChatHistories,
            currentChatId = currentChatId,
            onHandleSharedFiles = actualViewModel::handleSharedFiles,
            onHandleSharedText = actualViewModel::handleSharedText,
            onClearSharedFiles = SharedFileHandler::clearSharedFiles,
            onClearSharedText = SharedFileHandler::clearSharedText,
            onOpenOrbit = onNavigateToOrbit,
        )
    }
    // The normal chat page never stays on an Orbit chat: it can be left there when Orbit closes
    // with no earlier chat to return to, or when the app restarts on it. The short wait lets
    // Orbit's own hand-back finish first; any chat change cancels this check.
    if (chatIdOverride == null && !isFloatingMode && !embedded && !transcriptOnly) {
        LaunchedEffect(currentChatId, orbitChatIds, chatHistoriesLoaded, isCurrentScreen) {
            val stuckOn = currentChatId ?: return@LaunchedEffect
            if (!isCurrentScreen || !chatHistoriesLoaded || stuckOn !in orbitChatIds) return@LaunchedEffect
            delay(400)
            val fallback = visibleAllChatHistories.maxByOrNull { it.updatedAt }
            if (fallback != null) {
                actualViewModel.switchChat(fallback.id, scrollToBottom = false)
            } else {
                actualViewModel.createNewChat(inheritGroupFromCurrent = false)
            }
        }
    }
    // The chat the composer acts for: the one on screen. A side chat counts from the moment it is
    // shown; Orbit's chat, left over for a moment after leaving Orbit, never counts here.
    val composerChatId = when {
        chatIdOverride != null -> chatIdOverride
        !isFloatingMode && !embedded && currentChatId?.let { it in orbitChatIds } == true -> null
        else -> currentChatId
    }
    val composerReady = currentChatId == composerChatId &&
        com.ai.assistance.operit.services.core.chatWindowReady(composerChatId, displayedChatId, openingChatId, initialSelectionResolved)
    val composerSurface = rememberComposerSurface(
        actualViewModel, chatIdOverride, isCurrentScreen && !isReadOnlyTranscript && !orbitDevView && !isOrbitWeixinChannel, composerChatId,
    )
    var showMemoryFolderDialog by remember(composerReady, composerChatId) { mutableStateOf(false) }
    // The shown chat's own thinking level; a chat that never set one shows the saved level.
    val thinkingQualityLevel =
        com.ai.assistance.operit.ui.features.orbit.rememberChatThinkingLevel(composerChatId)
            ?: savedThinkingQualityLevel
    val localizedUserRoleName = stringResource(R.string.message_role_user)
    // Only the two names matter: the chat list and the run record change on every saved message
    // or tool call, which must not rebuild every row of a running subagent's transcript.
    val transcriptParentName =
        if (!isReadOnlyTranscript) ""
        else currentChatView?.characterCardName
            ?: chatHistories.firstOrNull { it.id == currentChatView?.parentChatId }?.characterCardName
            ?: activeCharacterCard?.name
            ?: ""
    val transcriptSubagentName =
        remember(isReadOnlyTranscript, currentSubagentRun?.agentConfigSnapshot, currentSubagentRun?.agentProfileId) {
            if (isReadOnlyTranscript) resolveSubagentAgentName(currentSubagentRun) else ""
        }
    // Renamed rows by the message they come from, so an unchanged message keeps the same row.
    val transcriptRows =
        remember(transcriptParentName, transcriptSubagentName, localizedUserRoleName) {
            java.util.IdentityHashMap<com.ai.assistance.operit.data.model.ChatMessage, com.ai.assistance.operit.data.model.ChatMessage>()
        }
    val displayedChatHistory =
        remember(
            chatHistory,
            isReadOnlyTranscript,
            transcriptRows,
            recordContentReady,
        ) {
            if (!recordContentReady) {
                emptyList()
            } else if (!isReadOnlyTranscript) {
                chatHistory
            } else {
                val previous = java.util.IdentityHashMap(transcriptRows)
                transcriptRows.clear()
                chatHistory.map { message ->
                    val row = previous[message] ?: run {
                        val displayedRoleName =
                            resolveSubagentTranscriptRoleName(
                                message = message,
                                parentAgentName = transcriptParentName,
                                subagentName = transcriptSubagentName,
                                localizedUserRoleName = localizedUserRoleName,
                            )
                        if (displayedRoleName == message.roleName) message
                        else message.copy(roleName = displayedRoleName)
                    }
                    transcriptRows[message] = row
                    row
                }
            }
        }
    // In an Orbit chat only what was said shows, as it is said; the work behind it opens from
    // Orbit's profile.
    val orbitStreaming = if (orbitLook) {
        // The reply being written, even when the user spoke again or a card landed below it.
        displayedChatHistory.lastOrNull { it.sender == "ai" && it.contentStream != null && !it.displayMode.isCollaborationEvent }
    } else null
    val orbitSpeakingRequest = remember(currentChatId) { mutableStateOf<String?>(null) }
    val orbitLiveSpeech = com.ai.assistance.operit.ui.features.chat.components.rememberOrbitLiveSpeech(
        orbitStreaming, orbitSpeakingRequest.takeIf { orbitLook },
    )
    // Only the newest turn can still be in progress; an older page of the chat is never held back.
    // Until the reply now loading has a row of its own, the last turn on screen is a finished one
    // and keeps its cards.
    val orbitTurnFloor = if (orbitLook) {
        com.ai.assistance.operit.ui.features.chat.components.rememberOrbitTurnFloor(
            currentChatId, isLoading, displayedChatHistory,
            // While switching chats the id changes first and the history follows; only a settled
            // history of this chat may set where its next reply starts.
            ready = displayedChatId == currentChatId && !isLoadingDisplayWindow,
        )
    } else null
    val orbitTurnBusy = isLoading && !hasNewerDisplayHistory &&
        com.ai.assistance.operit.ui.features.chat.components.orbitInCurrentTurn(displayedChatHistory.lastOrNull(), orbitTurnFloor)
    val orbitSpokenHistory = if (orbitLook) com.ai.assistance.operit.ui.features.chat.components.rememberOrbitWindowHistory(
        displayedChatId, displayedChatHistory, actualViewModel.processMetadata.collectAsState().value,
        actualViewModel.historyReload.collectAsState().value,
        actualViewModel.hasOlderDisplayHistory.collectAsState().value,
        hasNewerDisplayHistory, orbitTurnBusy,
    ) else null
    val orbitSpeechHistory = if (orbitSpokenHistory != null) com.ai.assistance.operit.ui.features.chat.components.rememberOrbitSpeechRows(
        displayedChatHistory, orbitSpokenHistory.rows, orbitLiveSpeech,
    ) else displayedChatHistory
    val displayedChatHistories = remember(
        chatHistories,
        activePrompt,
        activeCharacterCard,
        activeCharacterGroup,
        historyDisplayMode
    ) {
        when (historyDisplayMode) {
            ChatHistoryDisplayMode.CURRENT_CHARACTER_ONLY -> {
                when (activePrompt) {
                    is ActivePrompt.CharacterGroup -> {
                        val group = activeCharacterGroup ?: return@remember emptyList()
                        visibleAllChatHistories.filter { history ->
                            history.characterGroupId == group.id
                        }
                    }
                    is ActivePrompt.CharacterCard -> {
                        val activeCard = activeCharacterCard ?: return@remember emptyList()
                        visibleAllChatHistories.filter { history ->
                            val historyCard = history.characterCardName
                            if (activeCard.isDefault) {
                                historyCard == null || historyCard == activeCard.name
                            } else {
                                historyCard == activeCard.name
                            }
                        }
                    }
                }
            }
            else -> visibleAllChatHistories
        }
    }
    LaunchedEffect(autoSwitchCharacterCard) {
        actualViewModel.setAutoSwitchCharacterCard(autoSwitchCharacterCard)
    }
    LaunchedEffect(autoSwitchChatOnCharacterSelect) {
        actualViewModel.setAutoSwitchChatOnCharacterSelect(autoSwitchChatOnCharacterSelect)
    }
    LaunchedEffect(
        activePrompt,
        activeCharacterCard,
        activeCharacterGroup,
        displayedChatHistories,
        currentChatId,
        chatHistories,
        historyDisplayMode
    ) {
        if (historyDisplayMode != ChatHistoryDisplayMode.CURRENT_CHARACTER_ONLY) {
            return@LaunchedEffect
        }
        val hasActiveTarget = when (activePrompt) {
            is ActivePrompt.CharacterGroup -> activeCharacterGroup != null
            is ActivePrompt.CharacterCard -> activeCharacterCard != null
        }
        if (!hasActiveTarget || displayedChatHistories.isEmpty()) {
            return@LaunchedEffect
        }
        val currentId = currentChatId ?: ""
        if (currentId.isBlank()) {
            actualViewModel.switchChat(displayedChatHistories.first().id)
        }
    }
    val characterCardBoundChatModelConfigId =
        activeCharacterCard
            ?.takeIf {
                activePrompt is ActivePrompt.CharacterCard &&
                    CharacterCardChatModelBindingMode.normalize(it.chatModelBindingMode) ==
                    CharacterCardChatModelBindingMode.FIXED_CONFIG &&
                    !it.chatModelConfigId.isNullOrBlank()
            }
            ?.chatModelConfigId
    val characterCardBoundChatModelIndex =
        activeCharacterCard?.chatModelIndex?.coerceAtLeast(0) ?: 0
    val characterCardBoundMemoryProfileId =
        activeCharacterCard
            ?.takeIf {
                activePrompt is ActivePrompt.CharacterCard &&
                    CharacterCardMemoryProfileBindingMode.normalize(it.memoryProfileBindingMode) ==
                    CharacterCardMemoryProfileBindingMode.FIXED_PROFILE &&
                    !it.memoryProfileId.isNullOrBlank()
            }
            ?.memoryProfileId
    


    // 滚动状态
    var chatAutoScrollStates by rememberSaveable {
        mutableStateOf<Map<String, Boolean>>(emptyMap())
    }
    var autoScrollToBottom by remember(currentChatId) {
        mutableStateOf(chatAutoScrollStates[currentChatId.orEmpty()] ?: true)
    }
    val onAutoScrollToBottomChange =
        remember(currentChatId) {
            { enabled: Boolean ->
                autoScrollToBottom = enabled
                currentChatId?.let { chatId ->
                    chatAutoScrollStates = chatAutoScrollStates + (chatId to enabled)
                }
                Unit
            }
        }
    val requestAutoScrollToBottom =
        remember(currentChatId) {
            {
                autoScrollToBottom = true
                currentChatId?.let { chatId ->
                    chatAutoScrollStates = chatAutoScrollStates + (chatId to true)
                }
                Unit
            }
        }
    val imeBottomPx = WindowInsets.ime.getBottom(density)

    // 移除原有的 snackbar 错误处理
    val snackbarHostState = remember { SnackbarHostState() }

    // 用新的错误弹窗替换原有的错误显示逻辑
    // A record page shows the shared runtime's dialogs only with its record (never over the lock).
    errorMessage?.takeIf { recordContentReady }?.let { message ->
        ErrorDialog(errorMessage = message, onDismiss = { actualViewModel.dismissErrorDialog() })
    }

    val toastEvent by actualViewModel.toastEvent.collectAsState()

    // Save chat on app exit
    DisposableEffect(Unit) {
        onDispose {
            // This is handled by the ViewModel
        }
    }

    var isSavingInitialConfiguration by remember { mutableStateOf(false) }
    var initialConfigurationSaveFailed by
        rememberSaveable(activeChatConfigId) { mutableStateOf(false) }
    // A record is read without any model, so a missing key never covers it.
    val showConfig = !transcriptOnly && (
        shouldShowConfigDialog ||
            isSavingInitialConfiguration ||
            initialConfigurationSaveFailed)

    // 添加手势状态
    var chatScreenGestureConsumed by remember { mutableStateOf(false) }
    val onChatScreenGestureConsumedChange = remember {
        { it: Boolean -> chatScreenGestureConsumed = it }
    }

    // 添加累计滑动距离变量
    var currentDrag by remember { mutableStateOf(0f) }
    val onCurrentDragChange = remember { { it: Float -> currentDrag = it } }
    var verticalDrag by remember { mutableStateOf(0f) }
    val onVerticalDragChange = remember { { it: Float -> verticalDrag = it } }
    val dragThreshold = 40f // 与PhoneLayout保持一致
    val onSwitchCharacter = remember(actualViewModel) {
        { target: CharacterSelectorTarget ->
            actualViewModel.switchActiveCharacterTarget(target)
        }
    }

    // 收集WebView显示状态
    val showWebViewState by actualViewModel.showWebView.collectAsState()
    val showWebView = showWebViewState && ownsChatPanels
    // 收集AI电脑显示状态
    val showAiComputerState by actualViewModel.showAiComputer.collectAsState()
    val showAiComputer = showAiComputerState && ownsChatPanels
    com.ai.assistance.operit.pet.PetViewedChatObserver(
        currentChatId.takeIf {
            !isFloatingMode && isCurrentScreen && !showChatHistorySelector &&
                !showWebView && !showAiComputer && !isWorkspacePreparing && !showConfig &&
                displayedChatId == currentChatId && !isLoadingDisplayWindow &&
                !hasNewerDisplayHistory
        },
    )
    val shouldUseChatLocalImeHandling =
        embedded &&
            inputStyle == UserPreferencesManager.INPUT_STYLE_AGENT &&
            !showWebView &&
            !showAiComputer
    var hasEverShownWebView by remember { mutableStateOf(false) }
    LaunchedEffect(showWebView, isWorkspacePreparing) {
        if (showWebView || isWorkspacePreparing) {
            hasEverShownWebView = true
        }
    }
    // 当手势状态改变时，通知父组件
    LaunchedEffect(chatScreenGestureConsumed, showWebView) {
        val finalGestureState = chatScreenGestureConsumed
        // 同时更新全局状态持有者，确保PhoneLayout能够访问到状态
        GestureStateHolder.isChatScreenGestureConsumed = finalGestureState
        onGestureConsumed(finalGestureState)
    }

    // 处理文件选择器请求
    val fileChooserRequest by actualViewModel.uiStateDelegate.fileChooserRequest.collectAsState()
    val fileChooserLauncher =
            rememberLauncherForActivityResult(
                    contract = ActivityResultContracts.StartActivityForResult()
            ) { result ->
                // 处理文件选择结果
                actualViewModel.handleFileChooserResult(result.resultCode, result.data)
                // 清除请求
                actualViewModel.uiStateDelegate.clearFileChooserRequest()
            }

    // 启动文件选择器
    LaunchedEffect(fileChooserRequest) {
        fileChooserRequest?.let { fileChooserLauncher.launch(it) }
    }

    // 从CompositionLocal获取设置TopBar Actions的函数
    val setTopBarActions = LocalTopBarActions.current
    val appBarContentColor = LocalAppBarContentColor.current
    val setScreenSoftInputMode = LocalSetScreenSoftInputMode.current
    val setUseScreenImePadding = LocalSetUseScreenImePadding.current
    val requestedSoftInputMode =
        if (shouldUseChatLocalImeHandling) {
            android.view.WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING
        } else {
            android.view.WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
        }
    val shouldUseGlobalImePadding = !shouldUseChatLocalImeHandling
    val hasBoundWorkspace = !currentChatView?.workspace.isNullOrBlank()

    SideEffect {
        if (isCurrentScreen && !embedded) {
            setScreenSoftInputMode(requestedSoftInputMode)
            setUseScreenImePadding(shouldUseGlobalImePadding)
        }
    }


    // 当showWebView或showAiComputer状态改变时，更新TopAppBar的actions
    // 使用DisposableEffect确保当AIChatScreen离开组合时，actions被清空
    LaunchedEffect(isCurrentScreen, embedded, showWebView, showAiComputer, isWorkspacePreparing, appBarContentColor, hasBoundWorkspace) {
        if (isCurrentScreen && !embedded && !transcriptOnly) {
            setTopBarActions {
                // AI电脑模式切换按钮
                IconButton(
                        enabled = !isWorkspacePreparing,
                        onClick = {
                            actualViewModel.onAiComputerButtonClick()
                        }
                ) {
                    Icon(
                            imageVector = Icons.Default.Terminal,
                            contentDescription = stringResource(R.string.ai_computer),
                            tint =
                            if (showAiComputer) MaterialTheme.colorScheme.primaryContainer
                            else appBarContentColor
                    )
                }

                // Web开发模式切换按钮
                IconButton(
                        enabled = !isWorkspacePreparing,
                        onClick = {
                            actualViewModel.onWorkspaceButtonClick()
                        }
                ) {
                    if (isWorkspacePreparing) {
                        CircularProgressIndicator(
                                modifier = Modifier.size(18.dp),
                                strokeWidth = 2.dp,
                                color = appBarContentColor
                        )
                    } else {
                        Icon(
                                imageVector =
                                if (hasBoundWorkspace) Icons.Default.Code
                                else Icons.Default.CodeOff,
                                contentDescription =
                                if (hasBoundWorkspace) stringResource(R.string.workspace)
                                else stringResource(R.string.setup_workspace),
                                tint =
                                if (showWebView) MaterialTheme.colorScheme.primaryContainer
                                else appBarContentColor
                        )
                    }
                }
            }
        }
    }

    // 导出相关状态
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
    var showCharacterSelector by remember { mutableStateOf(false) }

    var bottomBarHeightPx by remember { mutableStateOf(0) }
    // Orbit's "added" note above its message box; the round button above the box steps over it.
    var orbitNoteHeightPx by remember { mutableStateOf(0) }
    val noteGapPx = with(density) { 8.dp.roundToPx() }
    var bottomDockHeightPx by remember { mutableStateOf(0) }
    var bottomDockRowCenterPx by remember { mutableStateOf(0) }
    val bottomBarHeightDp = with(density) { bottomBarHeightPx.toDp() }
    val bottomDockHeightDp = with(density) { bottomDockHeightPx.toDp() }
    val bottomDockRowCenterDp = with(density) { bottomDockRowCenterPx.toDp() }
    // The settings bar is a 28dp icon button frame with 8dp of vertical padding on either side, so
    // its centre sits 22dp above the bottom edge that `classicSettingsBarBottomPadding` positions.
    val classicSettingsButtonHalfHeightDp = 22.dp
    // The measured bottom bar also carries the todo / prefix-warning dock above the input card, and
    // the dock grows upward when its todo panel opens. Only the dock's own row may position the
    // settings button: the button centres on that row's content instead of floating one line above
    // it, and keeps its 6dp gap above the input card while the dock is empty.
    val inputBarHeightDp = (bottomBarHeightDp - bottomDockHeightDp).coerceAtLeast(0.dp)
    val classicSettingsBarBottomPadding =
        when {
            inputBarHeightDp <= 36.dp -> 18.dp
            bottomDockRowCenterDp > 0.dp ->
                inputBarHeightDp + bottomDockRowCenterDp - classicSettingsButtonHalfHeightDp
            // Unrelated to ChatTodoDock's 6dp row gap: this one is the settings button's own
            // clearance above the input card when the dock contributes no row to align with.
            else -> inputBarHeightDp - 6.dp
        }
    val inputBarTranslationYPx =
        if (shouldUseChatLocalImeHandling && imeBottomPx > 0) {
            imeBottomPx.toFloat()
        } else {
            0f
        }
    val chatViewportTranslationYPx = inputBarTranslationYPx
    // The chat settings button (model, thinking level and more). The WeChat channel has no composer
    // and shows it on its own row above its footer: its model and thinking level apply to the
    // replies Orbit writes there.
    val chatSettingsBar: @Composable (Modifier) -> Unit = { barModifier ->
        ClassicChatSettingsBar(
            modifier = barModifier,
            // The chat being shown: while a side chat's ID is still catching
            // up, a model picked here must not land on the chat before it.
            currentChatId = composerChatId,
            featureStates = featureStates,
            onToggleFeature = { featureKey ->
                actualViewModel.toggleFeature(featureKey)
            },
            inputMenuRuntime = chatViewRuntime,
            permissionStop =
                    actualViewModel.masterPermissionStop
                            .collectAsState()
                            .value,
            onSetPermissionStop = actualViewModel::setMasterPermissionStop,
            enableThinkingMode = enableThinkingMode,
            onToggleThinkingMode = { actualViewModel.toggleThinkingMode() },
            thinkingQualityLevel = thinkingQualityLevel,
            onThinkingQualityLevelChange = {
                actualViewModel.updateChatThinkingQualityLevel(composerChatId, it)
            },
            maxWindowSizeInK =
                    actualViewModel.maxWindowSizeInK.collectAsState().value,
            baseContextLengthInK =
                    actualViewModel.baseContextLengthInK.collectAsState().value,
            maxContextLengthInK =
                    actualViewModel.maxContextLengthInK.collectAsState().value,
            onContextLengthChange = {
                actualViewModel.updateContextLength(it)
            },
            enableMemoryAutoUpdate = enableMemoryAutoUpdate,
            onToggleMemoryAutoUpdate = {
                actualViewModel.toggleMemoryAutoUpdate()
            },
            enableMaxContextMode = enableMaxContextMode,
            onToggleEnableMaxContextMode = {
                actualViewModel.toggleEnableMaxContextMode()
            },
            summaryTokenThreshold = summaryTokenThreshold,
            onSummaryTokenThresholdChange = {
                actualViewModel.updateSummaryTokenThreshold(it)
            },
            onNavigateToUserPreferences = onNavigateToUserPreferences,
            onNavigateToModelConfig = onNavigateToModelConfig,
            onNavigateToModelPrompts = onNavigateToModelPrompts,
            onNavigateToPackageManager = onNavigateToPackageManager,
            isAutoReadEnabled = isAutoReadEnabled,
            onToggleAutoRead = { actualViewModel.toggleAutoRead() },
            enableTools = enableTools,
            onToggleTools = { actualViewModel.toggleTools() },
            toolPromptVisibility = toolPromptVisibility,
            onSaveToolPromptVisibilityMap = { visibilityMap ->
                actualViewModel.saveToolPromptVisibilityMap(visibilityMap)
            },
            toolOrder = toolPromptOrder,
            onSaveToolOrder = { order ->
                actualViewModel.saveToolPromptOrder(order)
            },
            disableStreamOutput = disableStreamOutput,
            onToggleDisableStreamOutput = {
                actualViewModel.toggleDisableStreamOutput()
            },
            disableUserPreferenceDescription =
                    disableUserPreferenceDescription,
            onToggleDisableUserPreferenceDescription = {
                actualViewModel.toggleDisableUserPreferenceDescription()
            },
            onManualMemoryUpdate = {
                actualViewModel.manuallyUpdateMemory()
            },
            characterCardBoundChatModelConfigId = characterCardBoundChatModelConfigId,
            characterCardBoundChatModelIndex = characterCardBoundChatModelIndex,
            characterCardBoundMemoryProfileId = characterCardBoundMemoryProfileId
        )
    }
    Box(modifier = Modifier.fillMaxSize()) {
        CustomScaffold(
                containerColor = Color.Transparent,
                snackbarHost = { SnackbarHost(snackbarHostState) },
        ) { paddingValues ->
            // 根据前面的逻辑条件决定是否显示配置界面
            if (showConfig) {
                ConfigurationScreen(
                        apiKey = apiKey,
                        isSaving = isSavingInitialConfiguration,
                        onSaveApiKey = { normalizedApiKey ->
                            if (!isSavingInitialConfiguration) {
                                coroutineScope.launch {
                                    isSavingInitialConfiguration = true
                                    initialConfigurationSaveFailed = false
                                    try {
                                        actualViewModel.saveDeepSeekConfiguration(
                                            activeChatConfigId,
                                            normalizedApiKey
                                        )
                                    } catch (e: CancellationException) {
                                        throw e
                                    } catch (e: Exception) {
                                        initialConfigurationSaveFailed = true
                                        actualViewModel.showErrorMessage(
                                            e.message ?: context.getString(R.string.save_failed)
                                        )
                                    } finally {
                                        isSavingInitialConfiguration = false
                                    }
                                }
                            }
                        },
                        onNavigateToTokenConfig = onNavigateToTokenConfig,
                        onNavigateToModelConfig = {
                            initialConfigurationSaveFailed = false
                            onNavigateToOnboardingModelConfig()
                        }
                )
            } else {
                Box(
                    modifier =
                        Modifier
                            .fillMaxSize()
                            .padding(paddingValues)
                            .clipToBounds()
                ) {
                    Box(
                        modifier =
                            Modifier
                                .matchParentSize()
                                .graphicsLayer { translationY = -chatViewportTranslationYPx }
                    ) {
                        // A long screenshot only scrolls the chat while nothing on this screen covers it.
                        val longScreenshotEnabled =
                            com.ai.assistance.operit.ui.features.chat.components.LocalLongScreenshotEnabled.current &&
                                !isFloatingMode && isCurrentScreen && !showChatHistorySelector && !showCharacterSelector &&
                                !showWebView && !showAiComputer && !isWorkspacePreparing && !showConfig
                        androidx.compose.runtime.CompositionLocalProvider(
                            com.ai.assistance.operit.ui.features.chat.components.LocalLongScreenshotEnabled provides longScreenshotEnabled,
                            com.ai.assistance.operit.ui.features.chat.components.LocalOrbitTurnFloor provides orbitTurnFloor,
                            com.ai.assistance.operit.ui.features.chat.components.LocalOrbitWindowCardsReady provides (orbitSpokenHistory?.cardsReady != false),
                            com.ai.assistance.operit.ui.features.chat.components.LocalOrbitWritingTimestamp provides orbitStreaming?.timestamp,
                            com.ai.assistance.operit.ui.features.chat.components.LocalOrbitLiveSpeech provides orbitLiveSpeech,
                            com.ai.assistance.operit.ui.features.chat.components.LocalOrbitSpeakingRequest provides orbitSpeakingRequest,
                            com.ai.assistance.operit.ui.features.chat.components.LocalOrbitBottomNoteLift provides
                                with(density) { orbitNoteHeightPx.toDp() },
                            com.ai.assistance.operit.ui.features.chat.components.LocalSubagentTranscriptRole provides
                                transcriptSubagentName.takeIf { isReadOnlyTranscript && it.isNotBlank() },
                            com.ai.assistance.operit.ui.features.chat.components.LocalTranscriptRuns provides sharedParentRuns,
                            com.ai.assistance.operit.ui.features.chat.components.LocalCurrentSubagentRun provides sharedCurrentSubagentRun,
                        ) {
                        ChatScreenContent(
                                modifier = Modifier.fillMaxSize(),
                                admissionAllowed = composerSurface,
                                expectedChatId = chatIdOverride,
                                // A record that is not a subagent's has no header: the normal one would
                                // offer the floating window and the character switcher. The page's own
                                // top bar has the title and back. Nothing shows before the record does
                                // or while it is locked.
                                headerContent =
                                    if (transcriptOnly && (!isSubagentChat || !recordContentReady)) NoChatHeader
                                    else headerContent,
                                onPickRecord = if (transcriptOnly) { picked -> recordId = picked } else null,
                                configurationNotice = {
                                    if (!isFloatingMode && !isReadOnlyTranscript && !embedded) {
                                        onNavigateToFunctionalConfig?.let { ModelConfigurationNotice(it) }
                                    }
                                },
                                paddingValues =
                                        PaddingValues(), // Padding is already handled by the parent Box
                                bottomInset = bottomBarHeightDp,
                                 actualViewModel = actualViewModel,
                                 enableMessageDialogs = !isFloatingMode,
                                 readOnlyTranscript = isReadOnlyTranscript,
                                 lockTranscript = orbitDevView || isOrbitWeixinChannel,
                                 showChatHistorySelector = showChatHistorySelector,
                                // Leaving the Orbit page, the normal chat page can appear a moment
                                // before Orbit hands the chat back; never show Orbit's messages here.
                                chatHistory =
                                    if (!recordContentReady) emptyList()
                                    else if (chatIdOverride == null && !isFloatingMode && !embedded && !transcriptOnly &&
                                        currentChatId?.let { it in orbitChatIds } == true
                                    ) emptyList()
                                    else if (orbitLook) orbitSpeechHistory
                                    else displayedChatHistory,
                                isLoading = isLoading,
                                userMessageColor = userMessageColor,
                                aiMessageColor = aiMessageColor,
                                userTextColor = userTextColor,
                                aiTextColor = aiTextColor,
                                systemMessageColor = systemMessageColor,
                                systemTextColor = systemTextColor,
                                thinkingBackgroundColor = thinkingBackgroundColor,
                                thinkingTextColor = thinkingTextColor,
                                hasBackgroundImage = effectiveHasBackgroundImage,
                                editingMessageIndex = editingMessageIndex,
                                editingMessageContent = editingMessageContent,
                                chatScreenGestureConsumed = chatScreenGestureConsumed,
                                onChatScreenGestureConsumed = onChatScreenGestureConsumedChange,
                                currentDrag = currentDrag,
                                onCurrentDragChange = onCurrentDragChange,
                                verticalDrag = verticalDrag,
                                onVerticalDragChange = onVerticalDragChange,
                                dragThreshold = dragThreshold,
                                autoScrollToBottom = autoScrollToBottom,
                                onAutoScrollToBottomChange = onAutoScrollToBottomChange,
                                coroutineScope = coroutineScope,
                                chatHistories = chatHistories,
                                currentChatId = currentChatId ?: "",
                                chatHeaderTransparent = chatHeaderTransparent,
                                chatHeaderHistoryIconColor = chatHeaderHistoryIconColor,
                                chatHeaderPipIconColor = chatHeaderPipIconColor,
                                chatHeaderOverlayMode = chatHeaderOverlayMode,
                                chatStyle = chatStyle, // Pass chat style
                                cursorUserBubbleLiquidGlass = cursorUserBubbleLiquidGlass,
                                cursorUserBubbleWaterGlass = cursorUserBubbleWaterGlass,
                                bubbleUserBubbleLiquidGlass = bubbleUserBubbleLiquidGlass,
                                bubbleUserBubbleWaterGlass = bubbleUserBubbleWaterGlass,
                                bubbleAiBubbleLiquidGlass = bubbleAiBubbleLiquidGlass,
                                bubbleAiBubbleWaterGlass = bubbleAiBubbleWaterGlass,
                                historyListState = historyListState,
                                showCharacterSelector = showCharacterSelector,
                                onShowCharacterSelectorChange = { showCharacterSelector = it },
                                onSwitchCharacter = onSwitchCharacter,
                                onOpenCharacterSettings = onNavigateToModelPrompts,
                                onExitHiddenReadingAuditRun = exitHiddenReadingAuditRun,
                                chatAreaHorizontalPadding = chatAreaHorizontalPadding,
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
                        }

                        if (
                            !isReadOnlyTranscript && !orbitDevView && !isOrbitWeixinChannel &&
                                inputStyle == UserPreferencesManager.INPUT_STYLE_CLASSIC
                        ) {
                            chatSettingsBar(
                                Modifier
                                    .align(Alignment.BottomEnd)
                                    .padding(end = 4.dp, bottom = classicSettingsBarBottomPadding)
                                    .graphicsLayer { translationY = -inputBarTranslationYPx }
                            )
                        }
                    }

                    if (!isReadOnlyTranscript && !orbitDevView && !isOrbitWeixinChannel) key(actualViewModel, composerChatId) {
                        Box(
                            modifier =
                                Modifier
                                    .align(Alignment.BottomCenter)
                                    .onGloballyPositioned {
                                        bottomBarHeightPx = it.size.height
                                    }
                                    .graphicsLayer { translationY = -inputBarTranslationYPx }
                        ) {
                            if (composerReady) ChatInputBottomBar(
                                actualViewModel = actualViewModel,
                                admissionAllowed = composerSurface,
                                inputStyle = inputStyle,
                                currentChatId = composerChatId,
                                inputMenuRuntime = chatViewRuntime,
                                enableEnterToSend = enableEnterToSend,
                                isLoading = isLoading,
                                inputState = inputProcessingState,
                                hasBackgroundImage = effectiveHasBackgroundImage,
                                chatInputTransparent = chatInputTransparent,
                                chatInputFloating = chatInputFloating,
                                chatInputLiquidGlass = chatInputLiquidGlass,
                                chatInputWaterGlass = chatInputWaterGlass,
                                showInputProcessingStatus = showInputProcessingStatus,
                                enableTools = enableTools,
                                isWorkspaceOpen = isWorkspaceOpen,
                                enableThinkingMode = enableThinkingMode,
                                thinkingQualityLevel = thinkingQualityLevel,
                                enableMaxContextMode = enableMaxContextMode,
                                featureStates = featureStates,
                                enableMemoryAutoUpdate = enableMemoryAutoUpdate,
                                isAutoReadEnabled = isAutoReadEnabled,
                                disableStreamOutput = disableStreamOutput,
                                disableUserPreferenceDescription =
                                        disableUserPreferenceDescription,
                                onNavigateToUserPreferences = onNavigateToUserPreferences,
                                onNavigateToPackageManager = onNavigateToPackageManager,
                                toolPromptVisibility = toolPromptVisibility,
                                toolPromptOrder = toolPromptOrder,
                                onSaveToolOrder = { order ->
                                    actualViewModel.saveToolPromptOrder(order)
                                },
                                onNavigateToModelConfig = onNavigateToModelConfig,
                                characterCardBoundChatModelConfigId =
                                        characterCardBoundChatModelConfigId,
                                characterCardBoundChatModelIndex =
                                        characterCardBoundChatModelIndex,
                                characterCardBoundMemoryProfileId =
                                        characterCardBoundMemoryProfileId,
                                onShowMemoryFolderDialog = {
                                    if (actualViewModel.composerReady(composerChatId)) showMemoryFolderDialog = true
                                },
                                onRequestAutoScrollToBottom = requestAutoScrollToBottom,
                                onDockHeightChange = { bottomDockHeightPx = it },
                                onDockRowCenterChange = { bottomDockRowCenterPx = it },
                            )
                        }
                    } else {
                        Box(
                            modifier =
                                Modifier
                                    .align(Alignment.BottomCenter)
                                    .onGloballyPositioned {
                                        bottomBarHeightPx = it.size.height
                                    }
                        ) {
                            // On a record page, only with its record (never before it is checked or unlocked).
                            if (ChatTodoTool.ENABLED && isSubagentChat && recordContentReady) {
                                val todos by actualViewModel.currentTodos.collectAsState()
                                ChatTodoDock(chatId = currentChatId, todos = todos)
                            }
                            if (orbitChannel != null && !orbitDevView) Column(Modifier.fillMaxWidth()) {
                                if (inputStyle == UserPreferencesManager.INPUT_STYLE_CLASSIC) {
                                    chatSettingsBar(Modifier.align(Alignment.End).padding(end = 4.dp))
                                }
                                if (orbitChannel.ready) {
                                    com.ai.assistance.operit.ui.features.orbit.OrbitWeixinChannelFooter(
                                        loginExpired = orbitChannel.loginExpired,
                                        onReconnect = orbitChannel.onReconnect,
                                    )
                                }
                            }
                        }
                    }

                    // Orbit: "added" notes and the like rise just above its message box, where the
                    // finger just was, instead of at the top of the page.
                    if (orbitLook) key(composerChatId) {
                        val notices by actualViewModel.chatNotices.collectAsState()
                        val chatNotice = notices[composerChatId]
                        ChatToastHost(
                            message = chatNotice ?: toastEvent,
                            onDismiss = {
                                if (chatNotice != null && composerChatId != null) actualViewModel.dismissChatNotice(composerChatId, chatNotice)
                                else actualViewModel.clearToastEvent()
                            },
                            modifier = Modifier
                                .align(Alignment.BottomCenter)
                                .graphicsLayer { translationY = -inputBarTranslationYPx }
                                .padding(start = 16.dp, end = 16.dp, bottom = bottomBarHeightDp + 8.dp)
                                // Its height (0 once gone) lifts the "back to the newest" button over it.
                                .onSizeChanged { orbitNoteHeightPx = if (it.height > 0) it.height + noteGapPx else 0 },
                            maxHeight = 200.dp,
                            fromBottom = true,
                        )
                    }

                    CharacterSelectorPanel(
                        isVisible = showCharacterSelector,
                        onDismiss = { showCharacterSelector = false },
                        onSelectCharacter = onSwitchCharacter,
                        onOpenCharacterSettings = onNavigateToModelPrompts
                    )

                    AnimatedVisibility(
                        visible = showChatHistorySelector,
                        enter = fadeIn(animationSpec = tween(300)),
                        exit = fadeOut(animationSpec = tween(300)),
                        modifier = Modifier.matchParentSize()
                    ) {
                        Box(
                            modifier = Modifier
                                .fillMaxSize()
                                .background(Color.Black.copy(alpha = 0.3f))
                                .clickable(
                                    interactionSource = remember { MutableInteractionSource() },
                                    indication = null
                                ) {
                                    actualViewModel.toggleChatHistorySelector()
                                }
                        )
                    }

                    AnimatedVisibility(
                        visible = showChatHistorySelector,
                        enter = androidx.compose.animation.slideInHorizontally(
                            initialOffsetX = { -it },
                            animationSpec = tween(300)
                        ),
                        exit = androidx.compose.animation.slideOutHorizontally(
                            targetOffsetX = { -it },
                            animationSpec = tween(300)
                        ),
                        modifier = Modifier.matchParentSize()
                    ) {
                        val chatHistorySearchQuery by actualViewModel.chatHistorySearchQuery.collectAsState()
                        Box(modifier = Modifier.fillMaxSize()) {
                            Box(modifier = Modifier.align(Alignment.TopStart)) {
                                ChatHistorySelectorPanel(
                                    actualViewModel = actualViewModel,
                                    chatHistories = displayedChatHistories,
                                    orderingChatHistories = chatHistories,
                                    searchableChatHistories = visibleAllChatHistories,
                                    currentChatId = currentChatId ?: "",
                                    showChatHistorySelector = showChatHistorySelector,
                                    historyListState = historyListState,
                                    onOpenHiddenChats = {
                                        AppRouterGateway.navigate(
                                            routeId = "native.hidden_chats",
                                            args = emptyMap(),
                                            source =
                                                com.ai.assistance.operit.ui.main.navigation
                                                    .RouteEntrySource.SCRIPT,
                                        )
                                    },
                                    onChatScreenGestureConsumed = onChatScreenGestureConsumedChange,
                                    searchQuery = chatHistorySearchQuery,
                                    onSearchQueryChange = actualViewModel::onChatHistorySearchQueryChange,
                                    activePrompt = activePrompt,
                                    historyDisplayMode = historyDisplayMode,
                                    onDisplayModeChange = { historyDisplayMode = it },
                                    autoSwitchCharacterCard = autoSwitchCharacterCard,
                                    onAutoSwitchCharacterCardChange = { autoSwitchCharacterCard = it },
                                    autoSwitchChatOnCharacterSelect = autoSwitchChatOnCharacterSelect,
                                    onAutoSwitchChatOnCharacterSelectChange = {
                                        autoSwitchChatOnCharacterSelect = it
                                    },
                                    selectedHistoryCategory = selectedHistoryCategory,
                                    onSelectedHistoryCategoryChange = {
                                        selectedHistoryCategoryName = it.name
                                    },
                                    collapsedHistoryGroups = collapsedHistoryGroups,
                                    onCollapsedHistoryGroupsChange = {
                                        collapsedHistoryGroups = it
                                    },
                                    collapsedHistoryCharacters = collapsedHistoryCharacters,
                                    onCollapsedHistoryCharactersChange = {
                                        collapsedHistoryCharacters = it
                                    },
                                )
                            }
                        }
                    }
                }
            }
        }

        // No "/" shortcuts or "@" mentions in Orbit's chat.
        if (composerReady && !orbitLook && !orbitDevView) MentionSuggestionOverlay(
            actualViewModel = actualViewModel,
            chatId = composerChatId,
            bottomBarHeightPx = bottomBarHeightPx,
            inputBarTranslationYPx = inputBarTranslationYPx,
            panelStyle =
                MentionSuggestionPanelStyle(
                    hasBackgroundImage = effectiveHasBackgroundImage,
                    chatInputTransparent = chatInputTransparent,
                    chatInputFloating = chatInputFloating,
                    chatInputLiquidGlass = chatInputLiquidGlass,
                    chatInputWaterGlass = chatInputWaterGlass,
                ),
        )

        val contextEditor by actualViewModel.contextEditor.collectAsState()
        val contextEditorSaving by actualViewModel.contextEditorSaving.collectAsState()
        contextEditor?.takeIf { recordContentReady }?.let { target ->
            com.ai.assistance.operit.ui.features.chat.components.ChatContextEditorDialog(
                target, actualViewModel::dismissContextEditor, actualViewModel::saveContextEditor, contextEditorSaving)
        }

        val workspaceOverlayModifier =
            if (!embedded && showWebView) {
                Modifier
                    .fillMaxSize()
                    .clipToBounds()
            } else {
                Modifier
                    .size(0.dp)
                    .clearAndSetSemantics {}
            }

        // Web开发模式作为浮层，现在位于Scaffold外部，可以覆盖整个屏幕
        Layout(
            modifier = workspaceOverlayModifier,
            content = {
                // The content is composed unconditionally, keeping it "alive"
                val currentChat = chatHistories.find { it.id == currentChatId }
                if (hasEverShownWebView && currentChat != null) {
                    WorkspaceScreen(
                        actualViewModel = actualViewModel,
                        currentChat = currentChat,
                        isVisible = !embedded && showWebView, // Pass visibility state
                        onExportClick = { workDir ->
                            webContentDir = workDir
                            AppLogger.d(
                                "AIChatScreen",
                                "正在导出工作区: ${workDir.absolutePath}, 聊天ID: $currentChatId"
                            )
                            showExportPlatformDialog = true
                        }
                    )
                }
            }
        ) { measurables, constraints ->
            if (measurables.isEmpty()) {
                layout(0, 0) {}
            } else {
                if (!embedded && showWebView) {
                    val placeable = measurables.first().measure(constraints)
                    layout(placeable.width, placeable.height) {
                        placeable.placeRelative(0, 0)
                    }
                } else {
                    // 当不可见时，我们让布局大小为0，并且完全不测量或放置子项。
                    // 这可以跳过子项昂贵的测量/布局过程，从而解决性能问题，
                    // 同时由于它仍在组合中，因此可以保持其状态。
                    layout(0, 0) {}
                }
            }
        }

        // AI电脑模式作为浮层：关闭时完全移出组合，确保 SurfaceView 被释放，避免机型相关残影
        if (!embedded && showAiComputer) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .clipToBounds()
            ) {
                ComputerScreen()
            }
        }

        AnimatedVisibility(
            visible = !embedded && isWorkspacePreparing,
            enter = fadeIn(animationSpec = tween(180)),
            exit = fadeOut(animationSpec = tween(120))
        ) {
            Box(
                modifier = Modifier
                    .fillMaxSize()
                    .background(MaterialTheme.colorScheme.surface.copy(alpha = 0.7f))
                    .clickable(
                        interactionSource = remember { MutableInteractionSource() },
                        indication = null
                    ) {},
                contentAlignment = Alignment.Center
            ) {
                ElevatedCard {
                    Column(
                        modifier = Modifier.padding(horizontal = 24.dp, vertical = 20.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                        verticalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        CircularProgressIndicator()
                        Text(
                            text = stringResource(R.string.workspace_opening),
                            style = MaterialTheme.typography.titleMedium
                        )
                        Text(
                            text = stringResource(R.string.workspace_opening_hint),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                    }
                }
            }
        }

        // 导出平台选择对话框
        if (showExportPlatformDialog) {
            ExportPlatformDialog(
                    onDismiss = { showExportPlatformDialog = false },
                    onSelectAndroid = {
                        showExportPlatformDialog = false
                        showAndroidExportDialog = true
                    },
                    onSelectWindows = {
                        showExportPlatformDialog = false
                        showWindowsExportDialog = true
                    }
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
                        exportStatus = context.getString(R.string.export_starting)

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
                        exportStatus = context.getString(R.string.export_starting)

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
                    onCancel = {
                        exportJob?.cancel()
                        showExportProgressDialog = false
                    }
            )
        }

        // 导出完成对话框
        if (showExportCompleteDialog) {
            ExportCompleteDialog(
                    success = exportSuccess,
                    filePath = exportFilePath,
                    errorMessage = exportErrorMessage,
                    onDismiss = { showExportCompleteDialog = false },
                    onOpenFile = { path ->
                        val tool = AITool(
                            name = if (path.endsWith(".apk", ignoreCase = true)) "install_app" else "open_file",
                            parameters = listOf(ToolParameter("path", path))
                        )
                        AIToolHandler.getInstance(context).executeTool(tool)
                    }
            )
        }

        // Orbit's own one sits above its message box, which the setup screen does not have.
        if (!orbitLook || showConfig) {
            ChatToastHost(
                message = toastEvent,
                onDismiss = { actualViewModel.clearToastEvent() },
                modifier = Modifier
                    .align(Alignment.TopCenter)
                    .padding(
                        start = 16.dp,
                        top = padding.calculateTopPadding() + 50.dp,
                        end = 16.dp
                    ),
                maxHeight = 280.dp
            )
        }
    }

    // Show popup message dialog when needed
    popupMessage?.takeIf { recordContentReady }?.let { message ->
        OrbitAwareAlertDialog(
                onDismissRequest = { actualViewModel.clearPopupMessage() },
                title = { Text(stringResource(R.string.dialog_title_prompt)) },
                text = { Text(message ?: "") },
                confirmButton = {
                    TextButton(onClick = { actualViewModel.clearPopupMessage() }) { Text(stringResource(R.string.ok)) }
                }
        )
    }

    // Check for overlay permission on resume
    LaunchedEffect(Unit) {
        canDrawOverlays.value = Settings.canDrawOverlays(context)

        // If floating mode is on but no permission, turn it off
        if (isFloatingMode && !canDrawOverlays.value) {
            actualViewModel.toggleFloatingMode()
            Toast.makeText(
                            context,
                            context.getString(R.string.floating_window_permission_denied),
                            Toast.LENGTH_SHORT
                    )
                    .show()
        }
    }
    
    // 记忆文件夹选择对话框
    MemoryFolderSelectionDialog(
        visible = showMemoryFolderDialog,
        onDismiss = { showMemoryFolderDialog = false },
        onConfirm = { selectedFolders ->
            actualViewModel.captureMemoryFolders(selectedFolders, composerChatId)
        }
    )
}

@Composable
private fun ChatInputBottomBar(
    actualViewModel: ChatViewModel,
    admissionAllowed: () -> Boolean,
    inputStyle: String,
    currentChatId: String?,
    inputMenuRuntime: String,
    enableEnterToSend: Boolean,
    isLoading: Boolean,
    inputState: InputProcessingState,
    hasBackgroundImage: Boolean,
    chatInputTransparent: Boolean,
    chatInputFloating: Boolean,
    chatInputLiquidGlass: Boolean,
    chatInputWaterGlass: Boolean,
    showInputProcessingStatus: Boolean,
    enableTools: Boolean,
    isWorkspaceOpen: Boolean,
    enableThinkingMode: Boolean,
    thinkingQualityLevel: Int,
    enableMaxContextMode: Boolean,
    featureStates: Map<String, Boolean>,
    enableMemoryAutoUpdate: Boolean,
    isAutoReadEnabled: Boolean,
    disableStreamOutput: Boolean,
    disableUserPreferenceDescription: Boolean,
    onNavigateToUserPreferences: () -> Unit,
    onNavigateToPackageManager: () -> Unit,
    toolPromptVisibility: Map<String, Boolean>,
    toolPromptOrder: List<String> = emptyList(),
    onSaveToolOrder: (List<String>) -> Unit = {},
    onNavigateToModelConfig: () -> Unit,
    characterCardBoundChatModelConfigId: String?,
    characterCardBoundChatModelIndex: Int,
    characterCardBoundMemoryProfileId: String?,
    onShowMemoryFolderDialog: () -> Unit,
    onRequestAutoScrollToBottom: () -> Unit,
    onDockHeightChange: (Int) -> Unit,
    onDockRowCenterChange: (Int) -> Unit,
) {
    val context = LocalContext.current
    val orbitChat = com.ai.assistance.operit.ui.features.chat.components.LocalOrbitChatLook.current
    val focusManager = LocalFocusManager.current
    val coroutineScope = rememberCoroutineScope()
    val waifuPreferences = remember(context) { WaifuPreferences.getInstance(context) }

    val userMessage by actualViewModel.userMessage.collectAsState()
    val composerPredictionState by actualViewModel.composerPredictionText.collectAsState()
    // Orbit's chat never suggests the user's next message.
    val composerPrediction = if (orbitChat) null else composerPredictionState
    val attachments by actualViewModel.attachments.collectAsState()
    val attachmentPanelState by actualViewModel.attachmentPanelState.collectAsState()
    // The quote shown is the composer's own chat's: while the view model still shows another chat
    // (a moment after switching), none is shown rather than the other chat's.
    val composerReply by actualViewModel.composerReply.collectAsState()
    val replyToMessage = composerReply?.takeIf { currentChatId != null && it.chatId == currentChatId }?.message
    val permissionStop by actualViewModel.masterPermissionStop.collectAsState()
    // Only a summary of this chat holds its queue; another chat's summary leaves it alone.
    val anySummarizing by actualViewModel.isSummarizing.collectAsState()
    val summarizingChatId by actualViewModel.summarizingChatId.collectAsState()
    val anySendTriggeredSummarizing by actualViewModel.isSendTriggeredSummarizing.collectAsState()
    val sendTriggeredSummarizingChatId by actualViewModel.sendTriggeredSummarizingChatId.collectAsState()
    val isSummarizing = anySummarizing && summarizingChatId == currentChatId
    val isSendTriggeredSummarizing = anySendTriggeredSummarizing && sendTriggeredSummarizingChatId == currentChatId
    val waifuModeSetting by waifuPreferences.enableWaifuModeFlow.collectAsState(initial = false)
    // The main app's waifu merge-send does not apply in an Orbit chat, including its developer view
    // (which draws with the normal look), so ask which chats belong to an Orbit.
    val orbitOwnedChatIds by com.ai.assistance.operit.features.orbit.rememberOrbitChatIds()
    val isWaifuModeEnabled = waifuModeSetting && !orbitChat && currentChatId !in orbitOwnedChatIds
    val isWaifuMergeSendEnabled by
        waifuPreferences.waifuEnableMergeSendFlow.collectAsState(initial = false)
    val waifuMergeSendDelayMs by
        waifuPreferences.waifuMergeSendDelayMsFlow.collectAsState(
            initial = WaifuPreferences.DEFAULT_WAIFU_MERGE_SEND_DELAY_MS
        )

    val isMessageProcessing =
        isLoading ||
            inputState is InputProcessingState.Connecting ||
            inputState is InputProcessingState.ExecutingTool ||
            inputState is InputProcessingState.ToolProgress ||
            inputState is InputProcessingState.Processing ||
            inputState is InputProcessingState.ProcessingToolResult ||
            inputState is InputProcessingState.Summarizing ||
            inputState is InputProcessingState.Receiving
    val isQueueBlocked = isMessageProcessing || isSummarizing || isSendTriggeredSummarizing

    val pendingQueueStates by actualViewModel.pendingMessageQueueStates.collectAsState()
    val pendingQueueState =
        currentChatId?.let(pendingQueueStates::get) ?: PendingMessageQueueState()
    val pendingQueueMessages = pendingQueueState.messages
    val isPendingQueueExpanded = pendingQueueState.isExpanded
    val waifuMergeBuffer = remember(currentChatId) {
        com.ai.assistance.operit.ui.features.chat.viewmodel.WaifuMergeBuffer()
    }
    val latestQueueBlocked = rememberUpdatedState(isQueueBlocked)

    fun buildChatInputHookContext(
        eventName: String,
        text: String = userMessage.text,
        selectionStart: Int = userMessage.selection.start,
        selectionEnd: Int = userMessage.selection.end,
        source: String = inputStyle,
        submitSource: String = "",
        chatId: String? = currentChatId,
        attachmentCount: Int = attachments.size,
    ): ChatInputHookContext {
        val normalizedSelectionStart = selectionStart.coerceIn(0, text.length)
        val normalizedSelectionEnd = selectionEnd.coerceIn(0, text.length)
        return ChatInputHookContext(
            context = context,
            eventName = eventName,
            chatId = chatId,
            text = text,
            selectionStart = normalizedSelectionStart,
            selectionEnd = normalizedSelectionEnd,
            hasAttachments = attachmentCount > 0,
            attachmentCount = attachmentCount,
            isProcessing = isMessageProcessing,
            inputStyle = inputStyle,
            source = source,
            submitSource = submitSource
        )
    }

    fun handleUserMessageChange(value: TextFieldValue) {
        if (!actualViewModel.updateUserMessage(value, currentChatId)) return
        ChatInputHookRegistry.dispatchNotification(
            buildChatInputHookContext(
                eventName = ChatInputEvents.INPUT_CHANGED,
                text = value.text,
                selectionStart = value.selection.start,
                selectionEnd = value.selection.end
            )
        )
    }

    fun showChatInputHookMessage(message: String?) {
        val normalizedMessage = message?.trim().orEmpty()
        if (normalizedMessage.isNotBlank()) {
            android.os.Handler(android.os.Looper.getMainLooper()).post {
                Toast.makeText(context.applicationContext, normalizedMessage, Toast.LENGTH_SHORT).show()
            }
        }
    }

    fun accepted(event: ChatInputHookContext, notices: List<String?>, keepFocus: Boolean) {
        ChatInputHookRegistry.dispatchNotification(event)
        notices.filterNotNull().distinct().forEach(::showChatInputHookMessage)
        coroutineScope.launch {
            if (!admissionAllowed() || !actualViewModel.composerReady(currentChatId)) return@launch
            if (!keepFocus) focusManager.clearFocus()
            onRequestAutoScrollToBottom()
        }
    }

    fun cancelBufferedMessages() {
        waifuMergeBuffer.cancel(actualViewModel::showBufferedRejection)
    }
    DisposableEffect(waifuMergeBuffer) { onDispose { cancelBufferedMessages() } }
    LaunchedEffect(
        currentChatId,
        admissionAllowed,
        waifuMergeBuffer.size,
        isWaifuModeEnabled,
        isWaifuMergeSendEnabled,
        waifuMergeSendDelayMs
    ) {
        if (!admissionAllowed() || !isWaifuModeEnabled || !isWaifuMergeSendEnabled) {
            cancelBufferedMessages()
            return@LaunchedEffect
        }
        if (waifuMergeBuffer.size == 0) {
            return@LaunchedEffect
        }

        delay(waifuMergeSendDelayMs.toLong())
        snapshotFlow { latestQueueBlocked.value }.first { blocked -> !blocked }

        val messages = waifuMergeBuffer.take()
        if (messages.isEmpty()) {
            return@LaunchedEffect
        }

        val buffered = messages.last()
        val triggerText = buffered.submittedText
        val event = buildChatInputHookContext(
                eventName = ChatInputEvents.SUBMITTED,
                text = triggerText,
                selectionStart = triggerText.length,
                selectionEnd = triggerText.length,
                source = "waifu_merge",
                submitSource = "waifu_merge",
                attachmentCount = 0,
            )
        actualViewModel.sendMergedVisibleMessage(buffered, admissionAllowed) {
            accepted(event, messages.map { it.noticeMessage }, keepFocus = false)
        }
    }

    fun restorePendingQueueItem(chatId: String, item: PendingQueueMessageItem) {
        actualViewModel.restorePendingQueueMessage(chatId, item)
    }

    fun removePendingQueueMessageById(id: Long): PendingQueueMessageItem? {
        val chatId = currentChatId ?: return null
        return actualViewModel.removePendingQueueMessage(chatId, id)
    }

    fun cancelPendingQueueMessageById(id: Long): PendingQueueMessageItem? {
        val chatId = currentChatId ?: return null
        if (!actualViewModel.composerReady(chatId)) return null
        return actualViewModel.cancelPendingQueueMessage(chatId, id)
    }

    val sendQueuedItemNow: (String, PendingQueueMessageItem) -> Unit =
        { queueChatId, item ->
            coroutineScope.launch(start = CoroutineStart.UNDISPATCHED) {
                var queueItemResolved = false
                try {
                    val submitDecision =
                        ChatInputHookRegistry.dispatchSubmitRequested(
                            buildChatInputHookContext(
                                eventName = ChatInputEvents.SUBMIT_REQUESTED,
                                text = item.text,
                                selectionStart = item.text.length,
                                selectionEnd = item.text.length,
                                source = "queue",
                                submitSource = "queue",
                                chatId = queueChatId,
                                attachmentCount = item.attachments.size,
                            )
                        )
                    if (!actualViewModel.isPendingQueueItemCurrent(queueChatId, item)) {
                        queueItemResolved = true
                        return@launch
                    }
                    when (submitDecision.action) {
                        ChatInputSubmitActions.BLOCK -> {
                            restorePendingQueueItem(queueChatId, item)
                            queueItemResolved = true
                            showChatInputHookMessage(submitDecision.message)
                            return@launch
                        }
                        ChatInputSubmitActions.CONSUME -> {
                            queueItemResolved = true
                            showChatInputHookMessage(submitDecision.message)
                            return@launch
                        }
                    }
                    val finalText = submitDecision.text ?: item.text
                    val event = buildChatInputHookContext(
                            eventName = ChatInputEvents.SUBMITTED,
                            text = finalText,
                            selectionStart = finalText.length,
                            selectionEnd = finalText.length,
                            source = "queue",
                            submitSource = "queue",
                            chatId = queueChatId,
                            attachmentCount = item.attachments.size,
                        )
                    val keepFocus = orbitChat || currentChatId in orbitOwnedChatIds
                    actualViewModel.sendQueuedTextMessage(
                        finalText, chatId = queueChatId, chatGeneration = item.chatGeneration,
                        attachments = item.attachments, replyToMessage = item.replyToMessage, queueItemId = item.id,
                    ) { wasAccepted ->
                        if (wasAccepted) accepted(event, listOf(submitDecision.noticeMessage), keepFocus)
                        else {
                            restorePendingQueueItem(queueChatId, item)
                            actualViewModel.showToast(context.getString(R.string.chat_queue_send_deferred))
                        }
                    }
                    queueItemResolved = true
                } finally {
                    if (!queueItemResolved) {
                        restorePendingQueueItem(queueChatId, item)
                    }
                }
            }
        }

    fun steerPendingQueueMessage(id: Long) {
        val chatId = currentChatId ?: return
        if (!admissionAllowed() || !actualViewModel.composerReady(chatId)) return actualViewModel.showComposerRejection()
        if (actualViewModel.steeringTurnId(chatId) == null && isSendTriggeredSummarizing) {
            // While the history is summarized before a send, the message goes out after that reply.
            actualViewModel.showToast(context.getString(R.string.chat_steer_after_compaction))
        }
        val item = removePendingQueueMessageById(id) ?: return
        coroutineScope.launch(start = CoroutineStart.UNDISPATCHED) {
            var resolved = false
            try {
                val decision = ChatInputHookRegistry.dispatchSubmitRequested(
                    buildChatInputHookContext(
                        eventName = ChatInputEvents.SUBMIT_REQUESTED,
                        text = item.text, selectionStart = item.text.length,
                        selectionEnd = item.text.length, source = "queue",
                        submitSource = "steer", chatId = chatId,
                        attachmentCount = item.attachments.size,
                    )
                )
                if (!admissionAllowed() || !actualViewModel.composerReady(chatId)) {
                    actualViewModel.showComposerRejection()
                    return@launch
                }
                when (decision.action) {
                    ChatInputSubmitActions.BLOCK -> {
                        showChatInputHookMessage(decision.message)
                        return@launch
                    }
                    ChatInputSubmitActions.CONSUME -> {
                        resolved = true
                        showChatInputHookMessage(decision.message)
                        return@launch
                    }
                }
                val finalItem = item.copy(text = decision.text ?: item.text)
                // Into the running reply; when it cannot take it (not open yet, or refused), the
                // message waits for the chat to be free in the shared line, so later ones (also the
                // floating window's) go after it.
                val expectedTurnId = actualViewModel.steeringTurnId(chatId)
                resolved = (expectedTurnId != null && actualViewModel.trySteerQueuedMessage(chatId, expectedTurnId, finalItem)) ||
                    actualViewModel.sendQueuedWhenFree(chatId, finalItem)
                if (!resolved) {
                    actualViewModel.showToast(context.getString(R.string.chat_steer_unavailable))
                } else {
                    showChatInputHookMessage(decision.noticeMessage)
                    ChatInputHookRegistry.dispatchNotification(
                        buildChatInputHookContext(
                            eventName = ChatInputEvents.SUBMITTED, text = finalItem.text,
                            selectionStart = finalItem.text.length, selectionEnd = finalItem.text.length,
                            source = "queue", submitSource = "steer", chatId = chatId,
                            attachmentCount = finalItem.attachments.size,
                        )
                    )
                }
            } finally {
                if (!resolved) restorePendingQueueItem(chatId, item)
            }
        }
    }

    LaunchedEffect(isQueueBlocked, pendingQueueMessages.size, currentChatId) {
        val queueChatId = currentChatId ?: return@LaunchedEffect
        if (actualViewModel.hasPendingQueueAutoDequeue(queueChatId, isQueueBlocked)) {
            delay(250)
            // Orbit's chat may be replying in the floating window's runtime, which this effect does
            // not observe: wait for it here, so the queue still goes out when it ends.
            while (actualViewModel.isFloatingOrbitBusy(queueChatId)) delay(300)
            if (!actualViewModel.isPendingQueueTargetBusy(queueChatId)) {
                actualViewModel.takeNextPendingQueueAutoDequeue(queueChatId)?.let { item ->
                    sendQueuedItemNow(queueChatId, item)
                }
            }
        }
    }

    val queueAddedMessage = stringResource(R.string.chat_queue_added)
    val attachmentStillAdding = stringResource(R.string.chat_processing_attachment)
    val orbitDeveloperMode = LocalOrbitDeveloperMode.current
    val manualCommand = (inputState as? InputProcessingState.Summarizing)?.manualCommand
    val cancelMessage: () -> Unit = {
        if (currentChatId != null && actualViewModel.composerReady(currentChatId)) {
            if (manualCommand == null) actualViewModel.cancelMessage(currentChatId)
            else if (manualCommand.chatId == currentChatId) manualCommand.stop()
        }
    }
    fun submitDraft(action: () -> Unit) {
        if (!admissionAllowed() || !actualViewModel.composerReady(currentChatId)) {
            actualViewModel.showComposerRejection()
            return
        }
        actualViewModel.submitMainComposerDraft(currentChatId, orbitDeveloperMode, isQueueBlocked, action)
    }
    fun enqueueDraftToPendingQueue() {
        val chatId = currentChatId ?: return

        actualViewModel.enqueuePendingQueueMessage(
            chatId = chatId,
            isQueueBlocked = isQueueBlocked,
        ) ?: return actualViewModel.showComposerRejection()
        actualViewModel.showToast(queueAddedMessage)
    }

    // In an Orbit chat a message sent while Orbit is replying goes straight into the current turn.
    // If that turn can no longer take it, it stays in the queue and is sent when the turn ends.
    val steerWhileBusy = orbitChat || currentChatId in orbitOwnedChatIds
    fun steerDraftIntoCurrentTurn() {
        val chatId = currentChatId ?: return
        val id = actualViewModel.enqueuePendingQueueMessage(
            chatId = chatId,
            isQueueBlocked = isQueueBlocked,
        ) ?: return actualViewModel.showComposerRejection()
        steerPendingQueueMessage(id)
        // The user just sent it: follow the newest messages again, so it shows.
        onRequestAutoScrollToBottom()
    }
    // In Orbit a message going into the current turn is already in the chat; the queue bar only
    // shows what still waits, so it does not flash up while the message is handed over.
    val shownQueueMessages = if (steerWhileBusy) pendingQueueMessages.filterNot { it.isSteering } else pendingQueueMessages
    val queueOrSteerDraft: () -> Unit = {
        // As for sending: the draft belongs to the chat the view model holds, so it waits until
        // that is the chat on screen.
        if (admissionAllowed() && actualViewModel.composerReady(currentChatId)) {
            // An attachment still being added (a long paste) would miss this message: wait a moment.
            if (actualViewModel.attachmentsPending(currentChatId)) {
                actualViewModel.showToast(attachmentStillAdding)
            } else if (steerWhileBusy) steerDraftIntoCurrentTurn() else enqueueDraftToPendingQueue()
        } else actualViewModel.showComposerRejection()
    }

    val sendMessage: () -> Unit = send@{
        val expectedChatId = currentChatId
        val click = actualViewModel.captureComposerClick(expectedChatId)
        if (!admissionAllowed() || click == null) {
            actualViewModel.showComposerRejection()
            return@send
        }
        val submitted = click.edit
        val snapshot = click.submission
        if (submitted.text.isBlank() && snapshot.attachments.isEmpty()) return@send
        if (actualViewModel.attachmentsPending(expectedChatId)) {
            actualViewModel.showToast(attachmentStillAdding)
            return@send
        }

        suspend fun applyDecision(submitDecision: ChatInputHookResult) {
            // A paste may have started becoming an attachment while the hook was waiting.
            if (actualViewModel.attachmentsPending(expectedChatId)) {
                actualViewModel.showToast(attachmentStillAdding)
                return
            }
            when (submitDecision.action) {
                ChatInputSubmitActions.BLOCK -> {
                    if (submitDecision.message.isNullOrBlank()) actualViewModel.showComposerRejection()
                    else showChatInputHookMessage(submitDecision.message)
                    return
                }
                ChatInputSubmitActions.CONSUME -> {
                    if (submitDecision.clearInput) {
                        actualViewModel.updateUserMessage(TextFieldValue(""), expectedChatId)
                        actualViewModel.resetAttachmentPanelState()
                    }
                    showChatInputHookMessage(submitDecision.message)
                    return
                }
            }
            val finalText = submitDecision.text ?: submitted.text
            val shouldUseWaifuMergeSend =
                isWaifuModeEnabled &&
                    isWaifuMergeSendEnabled &&
                    snapshot.attachments.isEmpty() &&
                    snapshot.reply == null &&
                    finalText.isNotBlank()
            if (shouldUseWaifuMergeSend && expectedChatId != null) {
                val visibleText = finalText.trim()
                val ownerJob = kotlinx.coroutines.currentCoroutineContext()[kotlinx.coroutines.Job]
                val buffered = kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) {
                    actualViewModel.addVisibleComposerMessage(click, visibleText, submitDecision.noticeMessage) {
                        ownerJob?.isActive == true && admissionAllowed()
                    }
                }
                if (buffered == null) {
                    actualViewModel.showComposerRejection()
                    return
                }
                if (!admissionAllowed() || !actualViewModel.composerReady(expectedChatId) ||
                    !kotlinx.coroutines.currentCoroutineContext().isActive) {
                    actualViewModel.showBufferedRejection()
                    return
                }
                waifuMergeBuffer.add(buffered)
                actualViewModel.resetAttachmentPanelState()
                focusManager.clearFocus()
                onRequestAutoScrollToBottom()
                return
            }
            // In an Orbit chat the keyboard stays up for the next message, like in a messenger.
            val event = buildChatInputHookContext(
                    eventName = ChatInputEvents.SUBMITTED,
                    text = finalText,
                    selectionStart = finalText.length,
                    selectionEnd = finalText.length,
                    attachmentCount = snapshot.attachments.size,
                    submitSource = "send"
                )
            click.submit(
                finalText,
                dispatch = { input, result ->
                    actualViewModel.sendCapturedComposerMessage(input, admissionAllowed = admissionAllowed, onResult = result)
                },
                onAccepted = { accepted(event, listOf(submitDecision.noticeMessage), keepFocus = steerWhileBusy) },
                onRejected = actualViewModel::showComposerRejection,
            )
        }
        coroutineScope.launch(start = CoroutineStart.UNDISPATCHED) {
            click.submitAfterHook(
                buildChatInputHookContext(
                    eventName = ChatInputEvents.SUBMIT_REQUESTED, text = submitted.text,
                    selectionStart = submitted.selection.start, selectionEnd = submitted.selection.end,
                    attachmentCount = snapshot.attachments.size, submitSource = "send",
                ),
                stillCurrent = { admissionAllowed() && actualViewModel.composerClickUnchanged(it) },
                onRejected = actualViewModel::showComposerRejection,
                proceed = ::applyDecision,
            )
        }
    }

    Column(modifier = Modifier.fillMaxWidth().padding(bottom = 12.dp)) {
        ChatTodoDock(
            chatId = currentChatId,
            // Orbit's to-do list is part of its work, which the chat does not show.
            todos = if (ChatTodoTool.ENABLED && !orbitChat) actualViewModel.currentTodos.collectAsState().value else emptyList(),
            modifier = Modifier.onGloballyPositioned { onDockHeightChange(it.size.height) },
            onRowCenterOffsetPx = onDockRowCenterChange,
        ) {
            if (!orbitChat) SystemPromptRebuildNotice(chatId = currentChatId, busy = isQueueBlocked)
        }

        if (inputStyle == UserPreferencesManager.INPUT_STYLE_AGENT) {
            AgentChatInputSection(
                actualViewModel = actualViewModel,
                userMessage = userMessage,
                composerPrediction = composerPrediction,
                onUserMessageChange = { value -> handleUserMessageChange(value) },
                enableEnterToSend = enableEnterToSend,
                onSendMessage = { submitDraft(sendMessage) },
                onQueueMessage = { submitDraft(queueOrSteerDraft) },
                onCancelMessage = cancelMessage,
                isLoading = isLoading,
                inputState = inputState,
                allowTextInputWhileProcessing = true,
                onAttachmentRequest = { actualViewModel.handleAttachment(it, currentChatId) },
                attachments = attachments,
                onRemoveAttachment = { actualViewModel.removeAttachment(it, currentChatId) },
                onInsertAttachment = { actualViewModel.insertAttachmentReference(it, currentChatId) },
                onEditAttachment = { path, file, name -> actualViewModel.replaceEditedImage(path, file, name, currentChatId) },
                onAttachScreenContent = { actualViewModel.captureScreenContent(currentChatId) },
                onAttachNotifications = { actualViewModel.captureNotifications(currentChatId) },
                onAttachLocation = { actualViewModel.captureLocation(currentChatId) },
                onAttachMemory = onShowMemoryFolderDialog,
                onAttachPackage = { actualViewModel.attachPackage(it, currentChatId) },
                onTakePhoto = { actualViewModel.handleTakenPhoto(it, currentChatId) },
                hasBackgroundImage = hasBackgroundImage,
                chatInputTransparent = chatInputTransparent,
                chatInputFloating = chatInputFloating,
                chatInputLiquidGlass = chatInputLiquidGlass,
                chatInputWaterGlass = chatInputWaterGlass,
                externalAttachmentPanelState = attachmentPanelState,
                onAttachmentPanelStateChange = actualViewModel::updateAttachmentPanelState,
                showInputProcessingStatus = showInputProcessingStatus,
                enableTools = enableTools,
                enableThinkingMode = enableThinkingMode,
                onToggleThinkingMode = actualViewModel::toggleThinkingMode,
                thinkingQualityLevel = thinkingQualityLevel,
                onThinkingQualityLevelChange = { actualViewModel.updateChatThinkingQualityLevel(currentChatId, it) },
                replyToMessage = replyToMessage,
                onClearReply = { actualViewModel.clearReplyToMessage(currentChatId) },
                isWorkspaceOpen = isWorkspaceOpen,
                enableMaxContextMode = enableMaxContextMode,
                onToggleEnableMaxContextMode = actualViewModel::toggleEnableMaxContextMode,
                currentChatId = currentChatId,
                featureStates = featureStates,
                onToggleFeature = actualViewModel::toggleFeature,
                inputMenuRuntime = inputMenuRuntime,
                permissionStop = permissionStop,
                onSetPermissionStop = actualViewModel::setMasterPermissionStop,
                enableMemoryAutoUpdate = enableMemoryAutoUpdate,
                onToggleMemoryAutoUpdate = actualViewModel::toggleMemoryAutoUpdate,
                isAutoReadEnabled = isAutoReadEnabled,
                onToggleAutoRead = actualViewModel::toggleAutoRead,
                onToggleTools = actualViewModel::toggleTools,
                disableStreamOutput = disableStreamOutput,
                onToggleDisableStreamOutput = actualViewModel::toggleDisableStreamOutput,
                disableUserPreferenceDescription = disableUserPreferenceDescription,
                onToggleDisableUserPreferenceDescription =
                    actualViewModel::toggleDisableUserPreferenceDescription,
                onNavigateToUserPreferences = onNavigateToUserPreferences,
                onNavigateToPackageManager = onNavigateToPackageManager,
                toolPromptVisibility = toolPromptVisibility,
                onSaveToolPromptVisibilityMap = actualViewModel::saveToolPromptVisibilityMap,
                toolOrder = toolPromptOrder,
                onSaveToolOrder = actualViewModel::saveToolPromptOrder,
                onManualMemoryUpdate = actualViewModel::manuallyUpdateMemory,
                onNavigateToModelConfig = onNavigateToModelConfig,
                characterCardBoundChatModelConfigId = characterCardBoundChatModelConfigId,
                characterCardBoundChatModelIndex = characterCardBoundChatModelIndex,
                characterCardBoundMemoryProfileId = characterCardBoundMemoryProfileId,
                pendingQueueMessages = shownQueueMessages,
                isPendingQueueExpanded = isPendingQueueExpanded,
                onPendingQueueExpandedChange = { expanded ->
                    currentChatId?.let { actualViewModel.setPendingQueueExpanded(it, expanded) }
                },
                onDeletePendingQueueMessage = { id ->
                    cancelPendingQueueMessageById(id)
                },
                onEditPendingQueueMessage = { id ->
                    // Taken back into the input box it belongs to: not while another chat's box still shows.
                    if (currentChatId != null && actualViewModel.composerReady(currentChatId)) cancelPendingQueueMessageById(id)?.let { queueItem ->
                        val text = queueItem.text
                        actualViewModel.restoreQueuedAttachments(currentChatId, queueItem)
                        actualViewModel.updateUserMessage(
                            TextFieldValue(
                                text = text,
                                selection = TextRange(text.length),
                            ),
                            currentChatId,
                        )
                    }
                },
                onSteerPendingQueueMessage = ::steerPendingQueueMessage,

            )
        } else {
            ClassicChatInputSection(
                actualViewModel = actualViewModel,
                currentChatId = currentChatId,
                userMessage = userMessage,
                composerPrediction = composerPrediction,
                onUserMessageChange = { value -> handleUserMessageChange(value) },
                enableEnterToSend = enableEnterToSend,
                onSendMessage = { submitDraft(sendMessage) },
                onQueueMessage = { submitDraft(queueOrSteerDraft) },
                onCancelMessage = cancelMessage,
                isLoading = isLoading,
                inputState = inputState,
                allowTextInputWhileProcessing = true,
                onAttachmentRequest = { actualViewModel.handleAttachment(it, currentChatId) },
                attachments = attachments,
                onRemoveAttachment = { actualViewModel.removeAttachment(it, currentChatId) },
                onInsertAttachment = { actualViewModel.insertAttachmentReference(it, currentChatId) },
                onEditAttachment = { path, file, name -> actualViewModel.replaceEditedImage(path, file, name, currentChatId) },
                onAttachScreenContent = { actualViewModel.captureScreenContent(currentChatId) },
                onAttachNotifications = { actualViewModel.captureNotifications(currentChatId) },
                onAttachLocation = { actualViewModel.captureLocation(currentChatId) },
                onAttachMemory = onShowMemoryFolderDialog,
                onAttachPackage = { actualViewModel.attachPackage(it, currentChatId) },
                onTakePhoto = { actualViewModel.handleTakenPhoto(it, currentChatId) },
                hasBackgroundImage = hasBackgroundImage,
                chatInputTransparent = chatInputTransparent,
                chatInputFloating = chatInputFloating,
                chatInputLiquidGlass = chatInputLiquidGlass,
                chatInputWaterGlass = chatInputWaterGlass,
                externalAttachmentPanelState = attachmentPanelState,
                onAttachmentPanelStateChange = actualViewModel::updateAttachmentPanelState,
                showInputProcessingStatus = showInputProcessingStatus,
                enableTools = enableTools,
                permissionStop = permissionStop,
                onSetPermissionStop = actualViewModel::setMasterPermissionStop,
                onToggleTools = actualViewModel::toggleTools,
                replyToMessage = replyToMessage,
                enableThinkingMode = enableThinkingMode,
                onSetThinkingMode = actualViewModel::setThinkingMode,
                thinkingQualityLevel = thinkingQualityLevel,
                onThinkingQualityLevelChange = { actualViewModel.updateChatThinkingQualityLevel(currentChatId, it) },
                onClearReply = { actualViewModel.clearReplyToMessage(currentChatId) },
                isWorkspaceOpen = isWorkspaceOpen,
                pendingQueueMessages = shownQueueMessages,
                isPendingQueueExpanded = isPendingQueueExpanded,
                onPendingQueueExpandedChange = { expanded ->
                    currentChatId?.let { actualViewModel.setPendingQueueExpanded(it, expanded) }
                },
                onDeletePendingQueueMessage = { id ->
                    cancelPendingQueueMessageById(id)
                },
                onEditPendingQueueMessage = { id ->
                    // Taken back into the input box it belongs to: not while another chat's box still shows.
                    if (currentChatId != null && actualViewModel.composerReady(currentChatId)) cancelPendingQueueMessageById(id)?.let { queueItem ->
                        val text = queueItem.text
                        actualViewModel.restoreQueuedAttachments(currentChatId, queueItem)
                        actualViewModel.updateUserMessage(
                            TextFieldValue(
                                text = text,
                                selection = TextRange(text.length),
                            ),
                            currentChatId,
                        )
                    }
                },
                onSteerPendingQueueMessage = ::steerPendingQueueMessage,

            )
        }
    }
}

@Composable
private fun MentionSuggestionOverlay(
    actualViewModel: ChatViewModel,
    chatId: String?,
    bottomBarHeightPx: Int,
    inputBarTranslationYPx: Float,
    panelStyle: MentionSuggestionPanelStyle,
) {
    val density = LocalDensity.current
    val showMentionSuggestionPanel by actualViewModel.showMentionSuggestionPanel.collectAsState()
    val bottomPaddingForSelector = with(density) { bottomBarHeightPx.toDp() }

    AnimatedVisibility(
        visible = showMentionSuggestionPanel,
        enter = fadeIn(animationSpec = tween(durationMillis = 180)),
        exit = fadeOut(animationSpec = tween(durationMillis = 150)),
    ) {
        Box(
            modifier = Modifier.fillMaxSize(),
            contentAlignment = Alignment.BottomCenter,
        ) {
            Box(
                modifier =
                    Modifier
                        .matchParentSize()
                        .clickable(
                            interactionSource = remember { MutableInteractionSource() },
                            indication = null,
                            onClick = actualViewModel::hideMentionSuggestionPanel,
                        ),
            )
            MentionSuggestionPanel(
                modifier =
                    Modifier
                        .padding(start = 12.dp, end = 12.dp, bottom = bottomPaddingForSelector + 8.dp)
                        .graphicsLayer { translationY = -inputBarTranslationYPx }
                        .animateEnterExit(
                            enter = slideInVertically(
                                animationSpec = tween(durationMillis = 240),
                            ) { it / 4 },
                            exit = slideOutVertically(
                                animationSpec = tween(durationMillis = 200),
                            ) { it / 4 },
                        ),
                viewModel = actualViewModel,
                currentChatId = chatId,
                panelStyle = panelStyle,
                onFileSelected = { relativePath ->
                    actualViewModel.selectMentionWorkspaceEntry(relativePath, chatId)
                },
                onPackageSelected = { actualViewModel.selectMentionPackage(it, chatId) },
            )
        }
    }
}

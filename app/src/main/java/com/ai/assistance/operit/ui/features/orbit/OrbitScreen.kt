package com.ai.assistance.operit.ui.features.orbit

import com.ai.assistance.operit.widget.LocalConsumeOrbitWidget
import com.ai.assistance.operit.widget.LocalOrbitWidgetLaunch
import com.ai.assistance.operit.widget.OrbitWidgetAction
import com.ai.assistance.operit.widget.OrbitWidgetLaunch

import androidx.compose.animation.animateContentSize
import android.Manifest
import android.net.Uri
import android.os.Build
import android.text.format.DateUtils
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.Crossfade
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.activity.compose.BackHandler
import androidx.compose.foundation.layout.ime
import androidx.compose.foundation.layout.captionBar
import androidx.compose.foundation.layout.exclude
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.animation.EnterTransition
import androidx.compose.animation.ExitTransition
import androidx.compose.animation.core.CubicBezierEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideInVertically
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.slideOutVertically
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.IntrinsicSize
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.systemBarsPadding
import androidx.compose.foundation.layout.consumeWindowInsets
import androidx.compose.foundation.layout.systemBars
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material.icons.rounded.Person
import androidx.compose.material3.Button
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.FilledTonalButton
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.key
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.zIndex
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.graphics.drawscope.draw
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.input.pointer.pointerInput
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.withContext
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onPlaced
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.isTraversalGroup
import androidx.compose.ui.semantics.paneTitle
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.core.app.NotificationManagerCompat
import coil.compose.rememberAsyncImagePainter
import com.ai.assistance.operit.R
import com.ai.assistance.operit.api.chat.ChatRuntimeHolder
import com.ai.assistance.operit.api.chat.ChatRuntimeSlot
import com.ai.assistance.operit.data.model.CharacterCard
import com.ai.assistance.operit.data.preferences.CharacterCardManager
import com.ai.assistance.operit.data.preferences.OrbitPreferences
import com.ai.assistance.operit.data.preferences.OrbitChatOrigin
import com.ai.assistance.operit.data.preferences.OrbitProfile
import com.ai.assistance.operit.data.preferences.OrbitRunOutcome
import com.ai.assistance.operit.data.preferences.OrbitSettings
import com.ai.assistance.operit.data.preferences.UserPreferencesManager
import com.ai.assistance.operit.features.orbit.OrbitChatFork
import com.ai.assistance.operit.features.orbit.OrbitCompanion
import com.ai.assistance.operit.ui.common.dynamicui.CardIcons
import com.ai.assistance.operit.ui.common.centeredMaxWidth
import com.ai.assistance.operit.ui.features.chat.components.LocalOrbitChatLook
import com.ai.assistance.operit.ui.features.settings.components.SettingsCard
import com.ai.assistance.operit.ui.features.settings.components.SettingsIconBadge
import com.ai.assistance.operit.ui.features.settings.components.SettingsInfoBanner
import com.ai.assistance.operit.ui.features.settings.components.SettingsNavRow
import com.ai.assistance.operit.ui.features.settings.components.SettingsRowDivider
import com.ai.assistance.operit.ui.features.settings.components.SettingsSectionTitle
import com.ai.assistance.operit.ui.features.settings.components.SettingsStatusRow
import com.ai.assistance.operit.ui.features.settings.components.SettingsSwitchRow
import com.ai.assistance.operit.ui.features.settings.components.settingsCardColor
import com.ai.assistance.operit.util.AppLogger
import com.ai.assistance.operit.util.FileUtils
import java.util.Locale
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch

private const val TAG = "OrbitScreen"

/** The longest entering the chat keeps its messages hidden; a slow chat then shows as it loads. */
private const val ORBIT_ENTRY_WAIT_MS = 2_500L

/** On a tablet Orbit's chat and its pages keep this width in the middle of the screen. */
internal val ORBIT_PAGE_MAX_WIDTH = 840.dp

/** Keeps a full-screen page's text at a readable width in the middle of a tablet; a phone is unchanged. */
internal val readableWidth: Modifier = Modifier.centeredMaxWidth(ORBIT_PAGE_MAX_WIDTH)
/** The narrower width of Orbit's forms on a tablet: the quick setup and the list of Orbits. */
internal val ORBIT_FORM_MAX_WIDTH = 640.dp
/** From this window width Orbit keeps its menu open at the left as a sidebar, like Muse on a tablet. */
internal val ORBIT_SIDEBAR_MIN_WINDOW = 720.dp
/** The sidebar's width, its outer margin included; the page sits to the right of it. */
internal val ORBIT_SIDEBAR_WIDTH = 300.dp

private fun lucide(name: String): ImageVector = CardIcons.get("lucide:$name") ?: Icons.Rounded.Person

private fun formatMinuteOfDay(minuteOfDay: Int): String =
    String.format(Locale.ROOT, "%02d:%02d", minuteOfDay / 60, minuteOfDay % 60)

private fun toast(context: android.content.Context, messageRes: Int) {
    Toast.makeText(context, context.getString(messageRes), Toast.LENGTH_SHORT).show()
}

/**
 * The Orbit page. While an Orbit is running it is that Orbit's chat, with its look and name on
 * top; while every Orbit is paused it lists them and lets the user start one.
 *
 * [chatContent] draws the regular chat screen for a chat id with the given header, so this page
 * keeps the model, thinking, permission, attachment and voice controls of the main chat. Its links
 * to settings go through the given [OrbitChatLinks], so they open Orbit's own pages.
 */
@Composable
fun OrbitScreen(
    hasBackgroundImage: Boolean,
    onOpenMemory: () -> Unit,
    chatContent: @Composable (chatId: String, links: OrbitChatLinks, header: @Composable () -> Unit) -> Unit,
) {
    val context = LocalContext.current
    val preferences = remember { OrbitPreferences.getInstance(context) }
    // Settings already read open the page at once; only the very first visit waits for them.
    val settings by preferences.settingsFlow.collectAsState(initial = preferences.loadedSnapshot())
    val loadedSettings = settings ?: return
    // Outside the lock, so locking again never hands the screen back to the chat from before.
    loadedSettings.activeOrbitId?.let { androidx.compose.runtime.key(it) { OrbitRestoresPreviousChat(it) } }
    // With the app lock on, nothing of Orbit draws until the system check is passed.
    OrbitAppLockGate(enabled = loadedSettings.appLock, orbit = loadedSettings.active) {
        OrbitScreenContent(loadedSettings, hasBackgroundImage, chatContent)
    }
}

/** Where the chat screen's links to settings go inside Orbit: Orbit's pages over the chat. */
@androidx.compose.runtime.Immutable
class OrbitChatLinks(
    /** The shared model configurations. */
    val openModelConfig: () -> Unit,
    /**
     * From the page asking for a missing key: the chat drops its own pick if that model has no key,
     * so it follows Orbit's main model again, and Orbit's models open to pick or add another.
     */
    val useOtherModel: (chatId: String) -> Unit,
    /** The role card library. */
    val openRoleCards: () -> Unit,
    /** Orbit's packages. */
    val openPackages: () -> Unit,
    /** Where to get a DeepSeek API key, in the browser. */
    val openDeepSeekKeys: () -> Unit,
)

/**
 * The chat screen follows the app-wide current chat. It shows this Orbit while the page is open;
 * put the chat the user had back when the page closes. Sending in an Orbit chat always uses
 * Orbit's own Soul.md, whatever role card is active elsewhere.
 */
@Composable
private fun OrbitRestoresPreviousChat(orbitId: String) {
    val context = LocalContext.current
    val lifecycle = androidx.lifecycle.compose.LocalLifecycleOwner.current.lifecycle
    DisposableEffect(orbitId) {
        val core = ChatRuntimeHolder.getInstance(context.applicationContext).getCore(ChatRuntimeSlot.MAIN)
        val orbitPreferences = OrbitPreferences.getInstance(context.applicationContext)
        fun isThisOrbit(chatId: String?) = orbitPreferences.snapshot.orbitForChat(chatId)?.id == orbitId
        // A page rebuilt without the user leaving it still owes the chat the first one took over.
        val previousChatId = (core.currentChatId.value?.takeIf { !isThisOrbit(it) } ?: orbitHandBack[orbitId])
            ?.also { orbitHandBack[orbitId] = it }
        onDispose {
            // Only when the user leaves the page in the app. A page torn down with the screen (the
            // app in the background, the activity rebuilt) comes back on the same chat; switching
            // away and back would reload it.
            if (previousChatId != null && lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED)) {
                orbitHandBack.remove(orbitId)
                CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate).launch {
                    // Read the settings fresh: a side chat made a moment ago may not be in the snapshot yet.
                    val shown = core.currentChatId.value
                    if (orbitPreferences.current().orbitForChat(shown)?.id == orbitId) {
                        core.switchChat(previousChatId, scrollToBottom = false)
                    }
                }
            }
        }
    }
}

/** The chat each Orbit page took over from the app, kept while the page is only rebuilt. */
private val orbitHandBack = java.util.concurrent.ConcurrentHashMap<String, String>()

/**
 * No Orbit is running (the first setup, or the list of paused Orbits), so no chat can take a share.
 * It is let go with a note, rather than turning up later in a chat started since.
 */
@Composable
private fun LetGoOfShareWithoutOrbit() {
    val context = LocalContext.current
    val handler = com.ai.assistance.operit.ui.main.SharedFileHandler
    val files by handler.sharedFiles.collectAsState()
    val text by handler.sharedText.collectAsState()
    LaunchedEffect(files, text) {
        if (files.isNullOrEmpty() && text.isNullOrBlank()) return@LaunchedEffect
        handler.clearSharedFiles()
        handler.clearSharedText()
        android.widget.Toast.makeText(context, context.getString(R.string.orbit_share_needs_orbit),
            android.widget.Toast.LENGTH_LONG).show()
    }
}

@Composable
private fun OrbitScreenContent(
    loadedSettings: OrbitSettings,
    hasBackgroundImage: Boolean,
    chatContent: @Composable (chatId: String, links: OrbitChatLinks, header: @Composable () -> Unit) -> Unit,
) {
    val context = LocalContext.current
    val activeOrbitId = loadedSettings.activeOrbitId

    // A fresh install with no Orbit yet starts with the quick setup (provider + key + models).
    // It stays up while setup runs, even after the new Orbit is saved, until every step is done.
    val setupRunning by com.ai.assistance.operit.features.orbit.OrbitSetup.inProgress.collectAsState()
    var showSetup by rememberSaveable { mutableStateOf(!com.ai.assistance.operit.features.orbit.OrbitSetup.skipped(context)) }
    val widgetLaunch = LocalOrbitWidgetLaunch.current
    val consumeWidget = LocalConsumeOrbitWidget.current
    var showRoleCards by rememberSaveable { mutableStateOf(false) }
    LaunchedEffect(widgetLaunch, activeOrbitId, setupRunning) {
        if (widgetLaunch != null && (activeOrbitId == null || setupRunning || loadedSettings.active?.deleting == true)) {
            if (!showRoleCards && loadedSettings.orbits.isEmpty()) showSetup = true
            consumeWidget(widgetLaunch)
        }
    }
    // A setup the app was closed in the middle of is undone first, then the setup page runs again.
    var recovering by remember { mutableStateOf(com.ai.assistance.operit.features.orbit.OrbitSetup.interrupted(context)) }
    if (recovering) LaunchedEffect(Unit) {
        com.ai.assistance.operit.features.orbit.OrbitSetup.recoverInterrupted(context)
        showSetup = true
        recovering = false
    }
    // A welcome that never reached Orbit (the app closed first) is sent now.
    LaunchedEffect(Unit) {
        com.ai.assistance.operit.features.orbit.OrbitSetup.resumeWelcome(context)
        // Chats a timed-out setup gave up on but that were made before the app closed.
        runCatching { com.ai.assistance.operit.features.orbit.OrbitCompanion.sweepLateChats(context) }
    }
    if (setupRunning || recovering || (activeOrbitId == null && showSetup && loadedSettings.orbits.isEmpty())) {
        val setupBack = rememberOrbitBackMotion()
        // Opened again from the list: back returns to the list. On first start it leaves the app.
        val fromList = com.ai.assistance.operit.features.orbit.OrbitSetup.skipped(context)
        OrbitBackHandler(setupBack, enabled = fromList || setupRunning, canDismiss = !setupRunning) {
            showSetup = false
        }
        LetGoOfShareWithoutOrbit()
        Box(Modifier.orbitDismissLayer(setupBack)) {
            com.ai.assistance.operit.ui.main.MarkLaunchReadyAfterFrame()
            OrbitSetupPage(onSkip = {
                com.ai.assistance.operit.features.orbit.OrbitSetup.skip(context)
                showSetup = false
            })
        }
        return
    }

    if (activeOrbitId == null) {
        com.ai.assistance.operit.ui.main.MarkLaunchReadyAfterFrame()
        LetGoOfShareWithoutOrbit()
        // The role card library slides in over the list, like Orbit's other pages.
        Box(Modifier.fillMaxSize()) {
            // The covered list is not read out or reachable by a screen reader.
            Box(Modifier.fillMaxSize().then(if (showRoleCards) Modifier.clearAndSetSemantics { } else Modifier)) {
                OrbitHome(
                    settings = loadedSettings,
                    hasBackgroundImage = hasBackgroundImage,
                    covered = showRoleCards,
                    onManageRoleCards = { showRoleCards = true },
                    onOpenSetup = { showSetup = true },
                )
            }
            OrbitCoverPage(visible = showRoleCards, onDismiss = { showRoleCards = false }, dim = 0.1f) {
                com.ai.assistance.operit.ui.theme.FillsCaptionStrips(MaterialTheme.colorScheme.background)
                // As wide as Orbit's other pages on a tablet, with the list hidden at the sides.
                Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
                    Box(readableWidth.fillMaxHeight()) {
                        OrbitRoleCardsPage(onBack = { showRoleCards = false })
                    }
                }
            }
        }
        return
    }

    // Make sure the running Orbit still has its chat (the user may have deleted it) before showing it.
    // A chat this Orbit already had ready shows at once while that check runs again.
    val readyChatId by
        produceState(initialValue = OrbitReadyChats.get(activeOrbitId), activeOrbitId) {
            value =
                try {
                    OrbitCompanion.ensureActiveChat(context)?.chatId
                } catch (e: kotlinx.coroutines.CancellationException) {
                    // Leaving this page (or switching Orbit) is not a failure; never pause for it.
                    throw e
                } catch (e: Exception) {
                    AppLogger.e(TAG, "Could not prepare the Orbit chat", e)
                    null
                }
            OrbitReadyChats.put(activeOrbitId, value)
            if (value == null) {
                // The chat could not be made: show the list instead.
                toast(context, R.string.orbit_open_chat_failed)
                OrbitCompanion.pause(context)
            }
        }
    val orbit = loadedSettings.active
    val chatId = readyChatId
    if (orbit == null || chatId == null || orbit.chatId != chatId) {
        Box(modifier = Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
            CircularProgressIndicator()
        }
        return
    }
    // The Feed and Ideas routines, like Muse's: made once per Orbit, then paused or rescheduled in
    // the schedule list. The Feed writes its first post right away.
    LaunchedEffect(orbit.id) {
        runCatching { com.ai.assistance.operit.features.orbit.OrbitRoutines.ensureFeed(context.applicationContext, orbit) }
            .exceptionOrNull()?.let { if (it is kotlinx.coroutines.CancellationException) throw it }
        runCatching { com.ai.assistance.operit.features.orbit.OrbitRoutines.ensureIdeas(context.applicationContext, orbit) }
            .exceptionOrNull()?.let { if (it is kotlinx.coroutines.CancellationException) throw it }
        // The nightly alignment review keeps the synthesis every chat carries, like Muse's dream.
        runCatching { com.ai.assistance.operit.features.orbit.OrbitRoutines.ensureAlignment(context.applicationContext, orbit) }
            .exceptionOrNull()?.let { if (it is kotlinx.coroutines.CancellationException) throw it }
        // The proactive check looks for what was decided but nobody follows up.
        runCatching { com.ai.assistance.operit.features.orbit.OrbitRoutines.ensureProactiveScan(context.applicationContext, orbit) }
            .exceptionOrNull()?.let { if (it is kotlinx.coroutines.CancellationException) throw it }
        // Goals made before the briefing existed get it too.
        runCatching { com.ai.assistance.operit.features.orbit.OrbitRoutines.ensureGoalBriefingIfGoals(context.applicationContext, orbit) }
            .exceptionOrNull()?.let { if (it is kotlinx.coroutines.CancellationException) throw it }
        // Muse's preinstalled skills, copied once into this Orbit's own skill folder.
        runCatching { com.ai.assistance.operit.features.orbit.OrbitBundledSkills.ensureInstalled(context.applicationContext, orbit.id) }
            .exceptionOrNull()?.let {
                if (it is kotlinx.coroutines.CancellationException) throw it
                AppLogger.w(TAG, "Could not install the bundled Orbit skills: ${it.message}")
            }
    }
    // The name the user gave it, for words about the companion inside its chat and pages.
    CompositionLocalProvider(com.ai.assistance.operit.ui.features.chat.components.LocalOrbitName provides orbitName(orbit)) {
        OrbitAppearanceTheme(orbit) {
            // Keep the background phone view inside this Orbit's colors and name.
            OrbitPhoneWatchHost()
            OrbitQuotaPauseNotice(orbit)
            Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
                // On a tablet the menu stays open at the left and the chat, the profile and every page
                // over them share one column to its right, so the moving picture and the sliding pages
                // keep one origin and stay inside it. On a phone that column is the whole screen.
                androidx.compose.foundation.layout.BoxWithConstraints(Modifier.fillMaxSize()) {
                    // Only on a tablet: a phone turned sideways is wide but too short for the sidebar.
                    val tablet = androidx.compose.ui.platform.LocalConfiguration.current.smallestScreenWidthDp >= 600
                    val wide = tablet && maxWidth >= ORBIT_SIDEBAR_MIN_WINDOW
                    OrbitChatPage(
                        orbit = orbit,
                        settings = loadedSettings,
                        hasBackgroundImage = false,
                        wide = wide,
                        chatContent = chatContent,
                    )
                }
            }
        }
    }
}

@Composable
private fun OrbitQuotaPauseNotice(orbit: OrbitProfile) {
    val context = LocalContext.current
    val quota by remember(context) { com.ai.assistance.operit.features.orbit.OrbitQuota.stateFlow(context) }
        .collectAsState(initial = com.ai.assistance.operit.features.orbit.OrbitQuota.lastState)
    var dismissedWeek by rememberSaveable(orbit.id) { mutableStateOf(0L) }
    LaunchedEffect(quota?.paused) {
        if (quota?.paused == false) dismissedWeek = 0L
    }
    val current = quota ?: return
    if (current.paused && dismissedWeek != current.weekStart) {
        val name = orbitName(orbit)
        OrbitInfoDialog(
            title = stringResource(R.string.orbit_quota_paused_title),
            message = stringResource(R.string.orbit_quota_paused_error, name, name,
                com.ai.assistance.operit.features.orbit.OrbitQuota.resetText(context, current.weekEnd)),
            onDismiss = { dismissedWeek = current.weekStart },
        )
    }
}

private fun OrbitWidgetAction.tab() = when (this) {
    OrbitWidgetAction.FEED -> OrbitTab.FEED
    OrbitWidgetAction.IDEAS -> OrbitTab.IDEAS
    OrbitWidgetAction.GOALS -> OrbitTab.GOALS
    OrbitWidgetAction.BUILDS -> OrbitTab.BUILDS
    else -> OrbitTab.CHAT
}

@Composable
private fun OrbitChatPage(
    orbit: OrbitProfile,
    settings: OrbitSettings,
    hasBackgroundImage: Boolean,
    wide: Boolean,
    chatContent: @Composable (chatId: String, links: OrbitChatLinks, header: @Composable () -> Unit) -> Unit,
) {
    val context = LocalContext.current
    val resources = LocalResources.current
    val widgetLaunch = LocalOrbitWidgetLaunch.current
    val consumeWidget = LocalConsumeOrbitWidget.current
    val entryTab = widgetLaunch?.takeIf { it.orbitId == orbit.id && !orbit.deleting }?.action?.tab()
    var composerLaunch by remember(orbit.id) { mutableStateOf<OrbitWidgetLaunch?>(null) }
    val leaveGuard = remember(orbit.id) { OrbitLeaveGuard() }
    val cardLeaveGuard = remember(orbit.id) { OrbitLeaveGuard() }
    var widgetRoot by rememberSaveable(orbit.id) { mutableStateOf<OrbitTab?>(null) }
    var widgetItem by rememberSaveable(orbit.id) { mutableStateOf<String?>(null) }
    var showProfile by rememberSaveable(orbit.id) { mutableStateOf(false) }
    val activityExpansion = rememberActivityExpansion(orbit.id)
    // The chat screen's own view model (same owner, same key), for quoting a post above its input box.
    val chatViewModel: com.ai.assistance.operit.ui.features.chat.viewmodel.ChatViewModel =
        androidx.lifecycle.viewmodel.compose.viewModel {
            com.ai.assistance.operit.ui.features.chat.viewmodel.ChatViewModel(context.applicationContext)
        }
    // Pages pushed over the profile, as names so the stack survives recreation.
    var stackNames by rememberSaveable(orbit.id) { mutableStateOf("") }
    val stack = remember(stackNames) {
        // Pages saved by an older build that no longer exist (Soul history, terminal mirrors) are dropped.
        stackNames.split(',').mapNotNull { name -> OrbitSubPage.entries.firstOrNull { it.name == name } }
    }
    val subPage = stack.lastOrNull()
    fun push(page: OrbitSubPage) { stackNames = (stack + page).joinToString(",") { it.name } }
    fun pop() { stackNames = stack.dropLast(1).joinToString(",") { it.name } }
    // Chat cards and the chat's own links open pages over the chat; this reads the stack when
    // tapped, so it can be kept. A page already on top is not opened twice.
    val openOver: (OrbitSubPage) -> Unit = remember(orbit.id) {
        { sub ->
            val current = stackNames.split(',').filter { it.isNotEmpty() }
            if (current.lastOrNull() != sub.name) stackNames = (current + sub.name).joinToString(",")
        }
    }
    val openCardPage: (OrbitCardPage) -> Unit = remember(orbit.id) {
        { page ->
            val sub = when (page) {
                OrbitCardPage.SPEECH_SETTINGS -> OrbitSubPage.SPEECH_SETTINGS
                OrbitCardPage.MODEL_CONFIG -> OrbitSubPage.MODEL_CONFIG
                OrbitCardPage.WEIXIN -> OrbitSubPage.WEIXIN
                OrbitCardPage.TOOL_ACCESS -> OrbitSubPage.TOOL_ACCESS
                OrbitCardPage.TOOL_PERMISSIONS -> OrbitSubPage.TOOL_PERMISSIONS
                OrbitCardPage.ORBIT_MODELS -> OrbitSubPage.MODELS
                OrbitCardPage.NOTIFICATIONS -> OrbitSubPage.NOTIFICATION_SETTINGS
                OrbitCardPage.MCP_CONFIG -> OrbitSubPage.MCP_CONFIG
                OrbitCardPage.CONNECTORS -> OrbitSubPage.CONNECTORS
                OrbitCardPage.ROLE_CARDS -> OrbitSubPage.ROLE_CARDS
                OrbitCardPage.PROXY -> OrbitSubPage.PROXY
            }
            openOver(sub)
        }
    }
    // A connector card opens the connectors page with that connector's sign-in shown (for one
    // account, when it has to be signed in to again).
    var openConnectorId by rememberSaveable(orbit.id) { mutableStateOf<String?>(null) }
    var openConnectorAccount by rememberSaveable(orbit.id) { mutableStateOf<String?>(null) }
    var openConnectorAccountId by rememberSaveable(orbit.id) { mutableStateOf<String?>(null) }
    var openConnectorChat by rememberSaveable(orbit.id) { mutableStateOf<String?>(null) }
    val openConnector: (String, String?, String?, String?) -> Unit = remember(orbit.id) {
        { id, account, accountId, chat ->
            openConnectorAccount = account
            openConnectorAccountId = accountId
            openConnectorChat = chat
            openConnectorId = id
            openOver(OrbitSubPage.CONNECTORS)
        }
    }
    val linkScope = rememberCoroutineScope()
    val chatLinks = remember(orbit.id) {
        OrbitChatLinks(
            openModelConfig = { openOver(OrbitSubPage.MODEL_CONFIG) },
            useOtherModel = { chatId ->
                val app = context.applicationContext
                linkScope.launch {
                    runCatching {
                        val configs = com.ai.assistance.operit.data.preferences.ModelConfigManager(app)
                        com.ai.assistance.operit.data.preferences.ChatModelSelections.getInstance(app)
                            .clearModelIf(chatId) { ref ->
                                // Only the pick the page asks a key for, the same test the chat uses:
                                // the app's chat model, still found, DeepSeek without a usable key.
                                val config = configs.getModelConfig(ref.configId)
                                val deepSeek = com.ai.assistance.operit.data.model.ApiProviderType.DEEPSEEK
                                val appChatConfigId = com.ai.assistance.operit.data.preferences.FunctionalConfigManager(app)
                                    .getConfigIdForFunction(com.ai.assistance.operit.data.model.FunctionType.CHAT)
                                config != null &&
                                    ref.configId == appChatConfigId &&
                                    ref.resolveIndex(config.modelName, config.apiProviderTypeId) >= 0 &&
                                    com.ai.assistance.operit.data.model.ApiProviderType
                                        .fromProviderTypeId(config.apiProviderTypeId) == deepSeek &&
                                    com.ai.assistance.operit.data.collects.ApiProviderConfigs
                                        .requiresApiKey(deepSeek, config.apiEndpoint) &&
                                    !com.ai.assistance.operit.data.model.ApiKeyFormatValidator.hasUsableKey(config)
                            }
                    }.exceptionOrNull()?.let {
                        if (it is kotlinx.coroutines.CancellationException) throw it
                        AppLogger.w(TAG, "Could not drop the chat's model without a key: ${it.message}")
                    }
                }
                openOver(OrbitSubPage.MODELS)
            },
            openRoleCards = { openOver(OrbitSubPage.ROLE_CARDS) },
            openPackages = { openOver(OrbitSubPage.PACKAGES) },
            openDeepSeekKeys = { openDeepSeekKeys(context) },
        )
    }
    // Models not chosen or deleted: a warning under the chat's header leads to the models page.
    val modelStatus by remember(orbit.id) {
        com.ai.assistance.operit.features.orbit.OrbitModelHealth.observe(context, orbit.id)
    }.collectAsState(initial = com.ai.assistance.operit.features.orbit.OrbitModelHealth.lastKnown(orbit.id))
    // Answers the user gave while Orbit could not hear them (the app closed while it was busy).
    LaunchedEffect(orbit.id) {
        runCatching { com.ai.assistance.operit.features.orbit.OrbitApprovals.deliverPending(context.applicationContext, orbit) }
            .exceptionOrNull()?.let { if (it is kotlinx.coroutines.CancellationException) throw it }
    }
    var openTaskId by rememberSaveable(orbit.id) { mutableStateOf<String?>(null) }
    var openSystemTasks by rememberSaveable(orbit.id) { mutableStateOf(false) }
    // Bumped by the tasks shortcut so the page drops a task or group it still had open.
    var tasksReset by rememberSaveable(orbit.id) { mutableStateOf(0) }
    // The account the Mi Home page opens with; null: the first that works.
    var openMijiaAccount by rememberSaveable(orbit.id) { mutableStateOf<String?>(null) }
    // The about page was opened by "update now" on the chat's update card: it starts the update.
    var aboutUpdates by remember(orbit.id) { mutableStateOf(false) }

    /** The page a shortcut at the top of the menu stands for. */
    fun shortcutPage(shortcut: OrbitShortcut): OrbitSubPage =
        when (shortcut) {
            OrbitShortcut.VAULT -> OrbitSubPage.VAULT
            OrbitShortcut.TOTP -> OrbitSubPage.TOTP
            OrbitShortcut.PROXY -> OrbitSubPage.PROXY
            OrbitShortcut.TASKS -> {
                openTaskId = null
                openSystemTasks = false
                tasksReset++
                OrbitSubPage.TASK
            }
            OrbitShortcut.FILES -> OrbitSubPage.FILES
            OrbitShortcut.AGENTS -> OrbitSubPage.AGENTS
            OrbitShortcut.MEMORY -> OrbitSubPage.MEMORY_LIBRARY
            OrbitShortcut.USAGE -> OrbitSubPage.USAGE
            OrbitShortcut.APPROVALS -> OrbitSubPage.APPROVAL_RECORDS
            OrbitShortcut.MODULES -> OrbitSubPage.MODULES
            OrbitShortcut.BACKUP -> OrbitSubPage.BACKUP
            OrbitShortcut.MIJIA -> {
                openMijiaAccount = null
                OrbitSubPage.MIJIA
            }
        }
    var openVaultEntryId by rememberSaveable(orbit.id) { mutableStateOf<String?>(null) }
    // One check of the vault holds for its pages and entries until the user leaves them all.
    val vaultLock = rememberVaultLockSession(
        orbit.id,
        open = stack.any { it == OrbitSubPage.VAULT || it == OrbitSubPage.TOTP || it == OrbitSubPage.VAULT_ENTRY },
    )
    // The record each PROCESS page shows, by its place in the stack: a record leads to its task and that
    // to another record. Not saved across process death; the page then just closes back to the profile.
    val openRecords = remember(orbit.id) { androidx.compose.runtime.mutableStateMapOf<Int, OrbitProcessTrail>() }
    fun showProcess(process: OrbitProcess) {
        openRecords[stack.size] = OrbitProcessTrail(process)
        push(OrbitSubPage.PROCESS)
    }
    // The task a TASK page opened from a record shows, by its place too; others show openTaskId.
    var recordTasks by rememberSaveable(orbit.id) { mutableStateOf(emptyMap<Int, String>()) }
    // Which of Orbit's chats is shown: the main chat or a side chat, at first the one shown last.
    // A deleted side chat falls back to main.
    var talkChatId by rememberSaveable(orbit.id) {
        mutableStateOf(if (entryTab == OrbitTab.CHAT) orbit.chatId else com.ai.assistance.operit.features.orbit.OrbitLastChat.get(context, orbit.id) ?: orbit.chatId)
    }
    // A side chat made a moment ago may not be in the settings yet; keep showing it meanwhile.
    var justCreatedChatId by remember(orbit.id) { mutableStateOf<String?>(null) }
    LaunchedEffect(orbit.talkChatIds) { if (justCreatedChatId in orbit.talkChatIds) justCreatedChatId = null }
    val currentChatId = talkChatId.takeIf { it in orbit.talkChatIds || it == justCreatedChatId } ?: orbit.chatId
    LaunchedEffect(orbit.id, currentChatId) {
        com.ai.assistance.operit.features.orbit.OrbitLastChat.set(context, orbit.id, currentChatId)
    }
    val currentSide = orbit.sideChats.firstOrNull { it.chatId == currentChatId }
    // The side chat WeChat writes to is a channel: read here, answered in WeChat, so nothing in it
    // sends. Until the link is read, an open side chat might be it and waits the same way.
    LaunchedEffect(orbit.id) { com.ai.assistance.operit.features.orbit.OrbitWeixin.refreshStatus(context, orbit.id) }
    val weixinLink by key(orbit.id) {
        // The link as it is now is taken once, when the Orbit is shown, not read again at each drawing.
        val initialLink = remember(orbit.id) { com.ai.assistance.operit.features.orbit.OrbitWeixin.channels.value[orbit.id] }
        remember(orbit.id) {
            com.ai.assistance.operit.features.orbit.OrbitWeixin.channels
                .map { it[orbit.id] }
                .distinctUntilChanged()
        }.collectAsState(initial = initialLink)
    }
    val weixinRead = weixinLink != null
    val channelChatId = orbitChannelChatId(orbit, weixinLink)
    val inChannel = currentChatId == channelChatId || (!weixinRead && currentSide != null)
    val openWeixinSettings = rememberUpdatedState { push(OrbitSubPage.WEIXIN) }
    val readOnlyChannel = if (!inChannel) null else {
        val expired = weixinRead && weixinLink?.loginExpired == true
        remember(weixinRead, expired) {
            com.ai.assistance.operit.ui.features.chat.components.OrbitReadOnlyChannel(
                ready = weixinRead, loginExpired = expired, onReconnect = { openWeixinSettings.value() },
            )
        }
    }
    // Entering the chat, its messages stay hidden until they are loaded, prepared and at the newest
    // one, then show together instead of one by one. On launch the mark opens on them instead.
    val entryPreparing = remember(orbit.id) { mutableStateOf(true) }
    var entering by remember(orbit.id) { mutableStateOf(true) }
    val entryAlpha = remember(orbit.id) { androidx.compose.animation.core.Animatable(0f) }
    val enteringChatId by rememberUpdatedState(currentChatId)
    LaunchedEffect(orbit.id) {
        val core = ChatRuntimeHolder.getInstance(context.applicationContext).getCore(ChatRuntimeSlot.MAIN)
        kotlinx.coroutines.withTimeoutOrNull(ORBIT_ENTRY_WAIT_MS) {
            // Its message window has loaded (an empty chat too).
            kotlinx.coroutines.flow.combine(core.currentChatId, core.displayedChatId, core.currentChatIsLoadingDisplayWindow) {
                    id, shown, loading -> id == enteringChatId && shown == enteringChatId && !loading
            }.first { it }
            // The messages reach the transcript on the next frame; then it reports their preparing.
            androidx.compose.runtime.withFrameNanos { }
            androidx.compose.runtime.snapshotFlow { entryPreparing.value }.first { !it }
        }
        // The list goes to the newest message over the next frames.
        repeat(3) { androidx.compose.runtime.withFrameNanos { } }
        entering = false
        if (com.ai.assistance.operit.ui.main.LaunchReveal.covering.value) {
            entryAlpha.snapTo(1f)
            androidx.compose.runtime.withFrameNanos { }
        } else {
            entryAlpha.animateTo(1f, tween(180))
        }
        com.ai.assistance.operit.ui.main.LaunchReveal.markReady()
    }
    var showChats by remember { mutableStateOf(false) }
    // On a tablet the menu is a sidebar kept open at the left; the menu button folds it away and back.
    var sidebarOpen by rememberSaveable(orbit.id) { mutableStateOf(true) }
    val wideNow by rememberUpdatedState(wide)
    fun openMenu() {
        if (wideNow) sidebarOpen = !sidebarOpen else showChats = true
    }
    // Widened while the phone menu was open: the sidebar takes over, so the overlay menu closes.
    LaunchedEffect(wide) { if (wide) showChats = false }
    // The tablet sidebar's search covers the whole page, chat included.
    var sidebarSearch by remember(orbit.id) { mutableStateOf(false) }
    // The search inside the chat on screen, opened from the round button at the top right.
    var chatSearchOpen by remember(orbit.id) { mutableStateOf(false) }
    // Outlives a message's menu, so keeping a message finishes after the menu closes.
    val messageScope = rememberCoroutineScope()
    var showImport by remember { mutableStateOf(false) }
    val pushState = remember(orbit.id) { OrbitPushState() }
    // Developer option: the same chat drawn as a normal Operit chat (thinking, tools, hidden turns,
    // the full long-press menu) instead of Orbit's messaging look. Turning the option off leaves it.
    var devChatView by rememberSaveable(orbit.id) { mutableStateOf(false) }
    val devView = devChatView && settings.developerMode
    // In the developer view: a subagent's chat shown instead of Orbit's own. A back preview only
    // changes what is drawn: keep the chat and its presentation selected until leaving is certain
    // (see leaveDevView), or the developer option is turned off.
    var devSubChatId by remember(orbit.id) { mutableStateOf<String?>(null) }
    LaunchedEffect(settings.developerMode) { if (!settings.developerMode) devSubChatId = null }
    // The developer view is opened from the profile and goes back to it, like a page pushed over it:
    // the profile stays where it was, kept but hidden, while the developer view shows. Leaving slides
    // it off to the right: 0 is in place, 1 is off screen. As the back starts, what the developer view
    // shows is recorded and the page it goes back to (the profile, or the Orbit chat if the profile
    // was closed meanwhile) shows underneath, so the recording slides away over it. Let go early and
    // it slides back and the same developer view is revealed, without switching chats.
    val devLeave = remember(orbit.id) { androidx.compose.animation.core.Animatable(0f) }
    var devLeaving by remember(orbit.id) { mutableStateOf(false) }
    var devGesture by remember(orbit.id) { mutableStateOf(false) }
    var devSettling by remember(orbit.id) { mutableStateOf(false) }
    // Opening slides the developer view in over the profile the same way, in reverse: its
    // recording comes in from the right while the profile waits a little to the left under it.
    var devEntering by remember(orbit.id) { mutableStateOf(false) }
    var devEnter by remember(orbit.id) { mutableStateOf<kotlinx.coroutines.Job?>(null) }
    // Whether the developer view's replies are still being prepared (reported by its transcript).
    val devPreparing = remember(orbit.id) { mutableStateOf(true) }
    var devPicture by remember(orbit.id) { mutableStateOf<android.graphics.Picture?>(null) }
    var devPictureWanted by remember(orbit.id) { mutableStateOf(false) }
    val devRecorded = remember(orbit.id) { arrayOfNulls<android.graphics.Picture>(1) }
    var devSwap by remember(orbit.id) { mutableStateOf<kotlinx.coroutines.Job?>(null) }
    val devScope = rememberCoroutineScope()
    // Records the developer view on the next frame, then shows the recording in its place.
    suspend fun swapToPicture() {
        // Recordings take image bitmaps only from Android 9; before that the view moves itself.
        if (devPicture != null || !devChatView || android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.P) {
            devPictureWanted = false
            return
        }
        devPictureWanted = true
        try {
            androidx.compose.runtime.withFrameNanos { }
            androidx.compose.runtime.withFrameNanos { }
            val picture = devRecorded[0]
            if (picture != null && devChatView) {
                devPicture = picture
            }
        } finally {
            // Cancelled or done, nothing recorded is kept past this point.
            devPictureWanted = false
            devRecorded[0] = null
        }
    }
    fun leaveDevView() {
        // A swipe still settling back owns the view until it is done; the button waits for it.
        if (devLeaving || devSettling || devEntering) return
        devLeaving = true
        devScope.launch {
            try {
                devSwap?.join()
                swapToPicture()
                // Without a recording there is nothing to slide; it goes straight to the Orbit chat.
                if (devPicture != null) {
                    val rest = (OrbitMotion.PUSH_MS * (1f - devLeave.value)).toInt().coerceAtLeast(120)
                    devLeave.animateTo(1f, tween(rest, easing = OrbitMotion.Easing))
                }
                devChatView = false
                devSubChatId = null
            } finally {
                devPicture = null
                devLeaving = false
                withContext(kotlinx.coroutines.NonCancellable) { devLeave.snapTo(0f) }
            }
        }
    }
    fun enterDevView() {
        if (devChatView || devLeaving || devSettling || devEntering) return
        devChatView = true
        stackNames = ""
        // Without recordings (Android 8) it shows at once.
        if (android.os.Build.VERSION.SDK_INT < android.os.Build.VERSION_CODES.P) return
        devEntering = true
        devPreparing.value = true
        devEnter = devScope.launch {
            try {
                // The recording starts off screen; the profile still covers the view while it is made.
                devLeave.snapTo(1f)
                // Recorded once its replies show, not their loading placeholder; the profile stays
                // in front meanwhile. A transcript that takes long shows at once, without the slide.
                androidx.compose.runtime.withFrameNanos { }
                androidx.compose.runtime.withFrameNanos { }
                val ready = kotlinx.coroutines.withTimeoutOrNull(800) {
                    androidx.compose.runtime.snapshotFlow { devPreparing.value }.first { !it }
                } != null
                if (ready) swapToPicture()
                if (devPicture != null) devLeave.animateTo(0f, tween(OrbitMotion.PUSH_MS, easing = OrbitMotion.Easing))
            } finally {
                devPicture = null
                devEntering = false
                withContext(kotlinx.coroutines.NonCancellable) { devLeave.snapTo(0f) }
            }
        }
    }
    // After a rollback: straight to the chat, where its text waits in the message box, as a regular
    // chat's rollback does. No slide: the chat is not drawn under the recording. Done even while a
    // back swipe moves or settles the view, which then only finishes its own animation.
    fun leaveDevViewToChat() {
        showProfile = false
        if (devLeaving) return
        devEnter?.cancel()
        devSwap?.cancel()
        devChatView = false
        devSubChatId = null
    }
    // Turning the developer option off leaves the developer view altogether, so turning it on
    // again does not reopen it.
    LaunchedEffect(settings.developerMode) {
        if (!settings.developerMode) {
            devEnter?.cancel()
            devSwap?.cancel()
            devPicture = null
            devChatView = false
            devSubChatId = null
        }
    }
    // A cancelled back only removes the recording; the live chat has stayed selected and composed.
    fun settleDevView() {
        devSettling = true
        devScope.launch {
            try {
                // Cancelled at once, so it can no longer swap the recording in behind this.
                val swap = devSwap
                swap?.cancel()
                if (devPicture == null) {
                    // Let go before the recording took over: the view never moved, so it stays put.
                    devLeave.snapTo(0f)
                    swap?.join()
                } else {
                    swap?.join()
                    devLeave.animateTo(0f, tween(220, easing = OrbitMotion.Easing))
                }
            } finally {
                devPicture = null
                devSettling = false
            }
        }
    }
    // Reports that reached a chat the user is not looking at show as a dot until it is opened.
    val unreadChats by com.ai.assistance.operit.features.orbit.OrbitDelivery.unreadChats.collectAsState()
    val reactions by remember(orbit.id, currentChatId) {
        com.ai.assistance.operit.features.orbit.OrbitReactions.of(context, orbit.id).observe(currentChatId)
    }.collectAsState(initial = emptyMap())
    // The user's own tapbacks on Orbit's messages, set from the long-press menu.
    // In the WeChat channel reactions are disabled, so skip loading/observing the user reaction store.
    val userReactionStore = remember(orbit.id, inChannel) {
        if (inChannel) null else com.ai.assistance.operit.features.orbit.OrbitReactions.ofUser(context, orbit.id)
    }
    val userReactionMap by remember(userReactionStore, currentChatId) {
        userReactionStore?.observe(currentChatId) ?: kotlinx.coroutines.flow.flowOf(emptyMap())
    }.collectAsState(initial = emptyMap())
    val reactionScope = rememberCoroutineScope()
    var forkingMessage by remember(orbit.id) { mutableStateOf(false) }
    fun forkMessage(origin: OrbitChatOrigin) {
        if (forkingMessage) return
        forkingMessage = true
        reactionScope.launch {
            try {
                val created = OrbitCompanion.forkSideChat(context, orbit.id, origin)
                justCreatedChatId = created.chatId
                talkChatId = created.chatId
            } catch (e: kotlinx.coroutines.CancellationException) {
                throw e
            } catch (e: Exception) {
                android.widget.Toast.makeText(context, resources.getString(R.string.orbit_chats_failed),
                    android.widget.Toast.LENGTH_SHORT).show()
            } finally {
                forkingMessage = false
            }
        }
    }
    val forkAction = remember(orbit, currentChatId, devView, inChannel) {
        OrbitChatFork.menuAction(orbit, currentChatId, devView, inChannel, ::forkMessage)
    }
    val haptic = androidx.compose.ui.platform.LocalHapticFeedback.current
    val userReactions = remember(userReactionStore, userReactionMap, currentChatId, haptic) {
        // The WeChat channel is read-only here: emoji reactions are disabled along with replies.
        val store = userReactionStore ?: return@remember null
        com.ai.assistance.operit.ui.features.chat.components.OrbitUserReactions(userReactionMap) { key, emoji, said ->
            // Taking a tapback off says nothing to Orbit; putting one on lets it decide what to do.
            val adding = userReactionMap[key] != emoji
            // Every tapback the user gives passes here (menu, picker, double tap, cards), so it is felt the same.
            if (adding) OrbitHaptics.reaction(haptic) else OrbitHaptics.reactionRemoved(haptic)
            val chatId = currentChatId
            reactionScope.launch {
                try {
                    store.toggle(chatId, key, emoji)
                    if (adding) OrbitReactionSender.onReacted(context, orbit.id, chatId, key, emoji, said)
                } catch (e: kotlinx.coroutines.CancellationException) {
                    throw e
                } catch (e: Exception) {
                    com.ai.assistance.operit.util.AppLogger.w(TAG, "Could not save a reaction: ${e.message}")
                }
            }
        }
    }
    // The bottom tabs. The chat stays composed under the other tabs so going back never reloads it.
    var tab by rememberSaveable(orbit.id) { mutableStateOf(entryTab ?: OrbitTab.CHAT) }
    var pageTab by rememberSaveable(orbit.id) { mutableStateOf(entryTab?.takeUnless { it == OrbitTab.CHAT } ?: OrbitTab.FEED) }
    // A file or text shared to the app from elsewhere goes into the input box of the chat open
    // here, as if the user had picked it; they finish the message and decide whether to send.
    val sharedFiles by com.ai.assistance.operit.ui.main.SharedFileHandler.sharedFiles.collectAsState()
    val sharedText by com.ai.assistance.operit.ui.main.SharedFileHandler.sharedText.collectAsState()
    // A side chat open before the WeChat link is read might be the channel: the share waits for it.
    val shareTargetKnown = weixinRead || currentSide == null
    LaunchedEffect(sharedFiles, sharedText, shareTargetKnown) {
        if (!shareTargetKnown) return@LaunchedEffect
        val handler = com.ai.assistance.operit.ui.main.SharedFileHandler
        // The WeChat channel takes no input: a share there goes to the main chat instead. The page
        // switches to it; the view model only keeps the share for that chat.
        val target = if (currentChatId == channelChatId) orbit.chatId else currentChatId
        // The chat comes to the front, closing any page over it, so the filled box is in view.
        fun showChat() {
            tab = OrbitTab.CHAT
            com.ai.assistance.operit.features.orbit.OrbitNavigation.openChat(target)
        }
        val files = sharedFiles
        if (!files.isNullOrEmpty()) {
            val note = handler.sharedFileText.value
            handler.clearSharedFiles()
            handler.clearSharedText()
            showChat()
            chatViewModel.handleSharedFiles(files, target, note, switchedByCaller = true)
            return@LaunchedEffect
        }
        val text = sharedText?.trim()
        if (!text.isNullOrBlank()) {
            handler.clearSharedText()
            showChat()
            chatViewModel.handleSharedText(text, target, switchedByCaller = true)
        }
    }
    // A button that asks Orbit for something: its prompt waits in the main chat's input box, and
    // every page over the chat closes so the user can finish it and decide whether to send.
    fun draftToChat(text: String) {
        draftToOrbit(context, orbit, text)
        talkChatId = orbit.chatId
        tab = OrbitTab.CHAT
        showProfile = false
        stackNames = ""
    }
    // A text file from the Builds tab opens full screen, over the bottom tabs, so a stray tap
    // on a tab cannot drop an unsaved edit.
    var editingFile by rememberSaveable(orbit.id) { mutableStateOf<String?>(null) }
    var filesVersion by remember(orbit.id) { mutableStateOf(0) }
    fun closeChatOverlays() {
        devEnter?.cancel()
        devSwap?.cancel()
        devPicture = null
        devChatView = false
        devSubChatId = null
        openTaskId = null
        openSystemTasks = false
        showProfile = false
        stackNames = ""
        showChats = false
        chatSearchOpen = false
        if (editingFile != null) { editingFile = null; filesVersion++ }
    }
    // An editor dialog keeps its window and unsaved input until the user finishes with it.
    val window = androidx.compose.ui.platform.LocalWindowInfo.current
    LaunchedEffect(widgetLaunch, orbit.id) {
        val request = widgetLaunch ?: return@LaunchedEffect
        if (entryTab == null) { consumeWidget(request); return@LaunchedEffect }
        androidx.compose.runtime.snapshotFlow {
            window.isWindowFocused || leaveGuard.readerWindows.any { it.isWindowFocused }
        }.first { it }
        cardLeaveGuard.awaitEditors()
        leaveGuard.awaitEditors()
        if (!cardLeaveGuard.tryLeave() || !leaveGuard.tryLeave()) {
            consumeWidget(request)
            return@LaunchedEffect
        }
        closeChatOverlays()
        showImport = false
        if (sidebarSearch) {
            sidebarOpen = false
            sidebarSearch = false
        }
        widgetRoot = entryTab.takeUnless { it == OrbitTab.CHAT }
        widgetItem = request.itemId
        if (entryTab == OrbitTab.CHAT) talkChatId = orbit.chatId else pageTab = entryTab
        tab = entryTab
        if (request.action == OrbitWidgetAction.DICTATE || request.action == OrbitWidgetAction.WRITE) composerLaunch = request
        else consumeWidget(request)
    }
    // A tapped report notification or a share opens that chat, over whatever page was showing.
    val openRequest by com.ai.assistance.operit.features.orbit.OrbitNavigation.pendingChat.collectAsState()
    LaunchedEffect(openRequest, orbit.talkChatIds) {
        val id = openRequest ?: return@LaunchedEffect
        // A page with an unsaved edit asks first, as a sidebar pick does; the jump is dropped then
        // (a tapped notification is already gone), and the user is pointed to the chat list instead.
        val canLeave = id in orbit.talkChatIds && cardLeaveGuard.tryLeave() && leaveGuard.tryLeave()
        if (id in orbit.talkChatIds && !canLeave) {
            android.widget.Toast.makeText(context, context.getString(R.string.orbit_open_blocked_unsaved),
                android.widget.Toast.LENGTH_LONG).show()
        }
        if (canLeave) {
            // An explicit chat navigation leaves the inspector too. Otherwise it would keep a
            // subagent selected after closing the profile that its back preview needs underneath.
            closeChatOverlays()
            talkChatId = id
            tab = OrbitTab.CHAT
        }
        com.ai.assistance.operit.features.orbit.OrbitNavigation.consume(id)
    }
    // A report counts as seen only while its chat is really on screen: chat tab, app in front.
    val lifecycleState by androidx.lifecycle.compose.LocalLifecycleOwner.current.lifecycle.currentStateFlow.collectAsState()
    // Covered by the menu, the profile or a full page over it, the chat is not being read.
    // The profile is revealed under the back preview without changing the selected chat.
    val profileShown = showProfile && (!devView || devPicture != null || devEntering)
    // Coming back onto a page other than the chat, the launch mark opens once that page has drawn.
    // It waits two frames, so a page that cannot come back (and goes back at once) does not count.
    if (subPage != null || profileShown || (!devView && tab != OrbitTab.CHAT)) {
        LaunchedEffect(subPage, profileShown, tab) {
            repeat(2) { androidx.compose.runtime.withFrameNanos { } }
            com.ai.assistance.operit.ui.main.LaunchReveal.markReady()
        }
    }
    val chatOnScreen = tab == OrbitTab.CHAT && !showChats && !profileShown && !sidebarSearch &&
        subPage == null && !showImport && !chatSearchOpen &&
        lifecycleState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED)
    LaunchedEffect(currentChatId, unreadChats, chatOnScreen) {
        if (chatOnScreen && currentChatId in unreadChats) com.ai.assistance.operit.features.orbit.OrbitDelivery.markSeen(currentChatId)
    }
    // The chat stays composed under the other tabs, its search and the pages over it; a voice
    // message playing there stops when one of them covers it, as there is no pause button to reach.
    val chatCovered = tab != OrbitTab.CHAT || profileShown || sidebarSearch || subPage != null || showImport || chatSearchOpen
    LaunchedEffect(chatCovered) {
        if (chatCovered) com.ai.assistance.operit.ui.common.markdown.stopVoicePlayback()
    }
    // Like a messenger: once the chat is in front of the user, its notifications are cleared.
    // The developer view may show one of its subagents instead; the chat itself is not read then.
    val chatReadable = chatOnScreen && !(devView && devSubChatId != null)
    LaunchedEffect(currentChatId, chatReadable) {
        if (chatReadable) kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            runCatching { com.ai.assistance.operit.features.orbit.OrbitDelivery.clearNotifications(context, currentChatId) }
        }
    }
    // Orbit's tapback on one of the user's messages lands with a tap, while that chat is in view.
    // The developer view can show one of the chat's subagents instead; its own chat is not in view then.
    val reactionFelt = rememberUpdatedState(chatOnScreen && !(devView && devSubChatId != null))
    LaunchedEffect(orbit.id, currentChatId) {
        com.ai.assistance.operit.features.orbit.OrbitReactions.of(context, orbit.id).reacted.collect { chatId ->
            if (chatId == currentChatId && reactionFelt.value) OrbitHaptics.reaction(haptic)
        }
    }
    val hasUnread = unreadChats.any { (it != currentChatId || !chatOnScreen) && it in orbit.talkChatIds }
    // The tab pages keep one header; it reads the newest unread state from here.
    val hasUnreadState = rememberUpdatedState(hasUnread)
    var memoryRetry by remember(orbit.id) { mutableStateOf(0) }
    val memoryResult by produceState<Result<String>?>(null, orbit.id, memoryRetry) {
        value = null
        value = try {
            Result.success(com.ai.assistance.operit.features.orbit.OrbitMemoryScope.ensureInitialized(context, orbit))
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            Result.failure(e)
        }
    }
    // Orbit's memory changes never wait for approval; clear any left from before, off the path
    // that opens the memory pages. A failure here only gets logged.
    val memorySpaceId = memoryResult?.getOrNull()
    LaunchedEffect(memorySpaceId) {
        val spaceId = memorySpaceId ?: return@LaunchedEffect
        try {
            com.ai.assistance.operit.features.orbit.OrbitMemoryScope.approveWaitingChanges(context, spaceId)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            com.ai.assistance.operit.util.AppLogger.w(TAG, "Could not approve waiting memory changes: ${e.message}")
        }
    }


    // The chat always stays underneath, so closing the profile never reloads it. The profile
    // grows out of Orbit's picture over it, and the pages opened from it slide in from the right.
    val sharedAvatar = remember(orbit.id) {
        OrbitSharedAvatar(androidx.compose.animation.core.Animatable(if (showProfile) 0f else 1f))
    }
    CompositionLocalProvider(
        LocalOrbitActivity provides rememberOrbitActivity(orbit, currentChatId),
        LocalOrbitSharedAvatar provides sharedAvatar,
    ) {
    // Every page that opens over the chat, shared by the page stack and, on a tablet, the settings card.
    val renderPage: @Composable (OrbitSubPage) -> Unit = { page ->
        val back = { pop() }
        when (page) {
            OrbitSubPage.SETTINGS -> OrbitSettingsPage(
                orbit = orbit,
                settings = settings,
                modelStatus = modelStatus,
                hasBackgroundImage = false,
                onBack = back,
                onOpenPrompts = { push(OrbitSubPage.PROMPTS) },
                onOpenPackages = { push(OrbitSubPage.PACKAGES) },
                onOpenToolPermissions = { push(OrbitSubPage.TOOL_PERMISSIONS) },
                onOpenToolAccess = { push(OrbitSubPage.TOOL_ACCESS) },
                onOpenVault = { push(OrbitSubPage.VAULT) },
                onOpenTotp = { push(OrbitSubPage.TOTP) },
                onOpenImport = { showImport = true },
                onOpenUsage = { push(OrbitSubPage.USAGE) },
                onOpenAppearance = { push(OrbitSubPage.APPEARANCE) },
                onOpenPet = { push(OrbitSubPage.PET) },
                onOpenModels = { push(OrbitSubPage.MODELS) },
                onOpenContext = { push(OrbitSubPage.CONTEXT) },
                onOpenPhonePermissions = { push(OrbitSubPage.PHONE_PERMISSIONS) },
                onOpenNotificationSettings = { push(OrbitSubPage.NOTIFICATION_SETTINGS) },
                onOpenSpeech = { push(OrbitSubPage.SPEECH_SETTINGS) },
                onOpenChannels = { push(OrbitSubPage.CHANNELS) },
                onOpenConnectors = { push(OrbitSubPage.CONNECTORS) },
                onOpenText = { push(OrbitSubPage.TEXT_SETTINGS) },
                onOpenAutomation = { push(OrbitSubPage.AUTOMATION_SETTINGS) },
                onOpenBackup = { push(OrbitSubPage.BACKUP) },
                onOpenAbout = { aboutUpdates = false; push(OrbitSubPage.ABOUT) },
                onOpenLanguage = { push(OrbitSubPage.LANGUAGE) },
                onOpenStorage = { push(OrbitSubPage.STORAGE) },
                onOpenComponents = { push(OrbitSubPage.COMPONENTS) },
                onOpenMcp = { push(OrbitSubPage.MCP_CONFIG) },
                onOpenModules = { push(OrbitSubPage.MODULES) },
                onOpenProxy = { push(OrbitSubPage.PROXY) },
                onOpenHelp = { push(OrbitSubPage.HELP) },
                onOpenAgreement = { push(OrbitSubPage.AGREEMENT) },
                onPause = back,
            )
            OrbitSubPage.CHANNELS -> OrbitChannelsPage(orbit, onBack = back,
                onOpenWeixin = { push(OrbitSubPage.WEIXIN) })
            OrbitSubPage.CONNECTORS -> OrbitConnectorsPage(orbit, onBack = back, startConnector = openConnectorId,
                startAccount = openConnectorAccount,
                startAccountId = openConnectorAccountId,
                startChat = openConnectorChat,
                // Also not while the side menu's chat search covers the page.
                isOnTop = {
                    stackNames.split(',').lastOrNull() == OrbitSubPage.CONNECTORS.name && !sidebarSearch
                },
                onStarted = {
                    openConnectorId = null
                    openConnectorAccount = null
                    openConnectorAccountId = null
                    openConnectorChat = null
                },
                onOpenMijia = { openMijiaAccount = it; push(OrbitSubPage.MIJIA) })
            OrbitSubPage.MIJIA -> OrbitMijiaPage(orbit, openMijiaAccount, onBack = back)
            OrbitSubPage.WEIXIN -> OrbitWeixinPage(orbit, onBack = back, onOpenChat = { chat ->
                talkChatId = chat
                tab = OrbitTab.CHAT
                showProfile = false
                stackNames = ""
            })
            OrbitSubPage.APPEARANCE -> OrbitAppearancePage(orbit, onBack = back)
            OrbitSubPage.PET -> OrbitPetSettingsPage(onBack = back)
            OrbitSubPage.MODELS -> OrbitModelsPage(orbit, modelStatus, onBack = back,
                onOpenModelConfig = { push(OrbitSubPage.MODEL_CONFIG) })
            OrbitSubPage.CONTEXT -> OrbitContextPage(orbit, onBack = back)
            OrbitSubPage.MODEL_CONFIG -> OrbitModelConfigPage(onBack = back)
            OrbitSubPage.ROLE_CARDS -> OrbitRoleCardsPage(onBack = back)
            OrbitSubPage.SPEECH_SETTINGS -> OrbitSpeechSettingsPage(orbit.id, onBack = back)
            OrbitSubPage.TEXT_SETTINGS -> OrbitTextSettingsPage(onBack = back)
            OrbitSubPage.AUTOMATION_SETTINGS -> OrbitAutomationSettingsPage(onBack = back)
            OrbitSubPage.BACKUP -> OrbitBackupSettingsPage(onBack = back)
            OrbitSubPage.ABOUT -> OrbitAboutPage(onBack = back, startUpdate = aboutUpdates,
                onUpdateStarted = { aboutUpdates = false },
                onOpenUpdateHistory = { push(OrbitSubPage.UPDATE_HISTORY) })
            OrbitSubPage.UPDATE_HISTORY -> OrbitUpdateHistoryPage(onBack = back)
            OrbitSubPage.LANGUAGE -> OrbitLanguagePage(onBack = back)
            OrbitSubPage.STORAGE -> OrbitStoragePage(onBack = back,
                onOpenComponents = { push(OrbitSubPage.COMPONENTS) }, onOpenBackup = { push(OrbitSubPage.BACKUP) })
            OrbitSubPage.COMPONENTS -> OrbitComponentsPage(onBack = back)
            OrbitSubPage.MODULES -> OrbitModulesPage(onBack = back, onOpenProxy = { push(OrbitSubPage.PROXY) })
            OrbitSubPage.PROXY -> OrbitProxyPage(onBack = back, onOpenModules = { push(OrbitSubPage.MODULES) })
            OrbitSubPage.MCP_CONFIG -> OrbitMcpConfigPage(onBack = back,
                onOpenStartupServices = { push(OrbitSubPage.TERMINAL_STARTUP) })
            OrbitSubPage.TERMINAL_STARTUP -> OrbitTerminalStartupPage(onBack = back)
            OrbitSubPage.HELP -> OrbitHelpPage(onBack = back)
            OrbitSubPage.AGREEMENT -> OrbitAgreementPage(onBack = back)
            OrbitSubPage.APP_COSTS -> OrbitAppCostsPage(onBack = back,
                onOpenPricing = { push(OrbitSubPage.APP_PRICING) }, onOpenGroups = { push(OrbitSubPage.APP_GROUPS) })
            OrbitSubPage.APP_PRICING -> OrbitAppPricingPage(pricing = true, onBack = back)
            OrbitSubPage.APP_GROUPS -> OrbitAppPricingPage(pricing = false, onBack = back)
            OrbitSubPage.PHONE_PERMISSIONS -> OrbitPhonePermissionsPage(onBack = back,
                onOpenDeviceAccess = { push(OrbitSubPage.DEVICE_ACCESS) })
            OrbitSubPage.DEVICE_ACCESS -> OrbitDeviceAccessPage(orbitName(orbit), onBack = back)
            OrbitSubPage.NOTIFICATION_SETTINGS -> OrbitNotificationSettingsPage(orbit, onBack = back)
            OrbitSubPage.USAGE -> OrbitUsagePage(orbit, onBack = back,
                onOpenTrends = { push(OrbitSubPage.USAGE_TRENDS) },
                onOpenAppCosts = { push(OrbitSubPage.APP_COSTS) },
                onOpenPricing = { push(OrbitSubPage.APP_PRICING) })
            OrbitSubPage.USAGE_TRENDS -> OrbitUsageTrendsPage(orbit, onBack = back)
            OrbitSubPage.SOUL -> OrbitSoulFilePage(orbit.id, onBack = back)
            OrbitSubPage.IDENTITY -> OrbitIdentityFilePage(orbit.id, onBack = back)
            OrbitSubPage.USER -> OrbitUserFilePage(orbit, onBack = back)
            OrbitSubPage.MEMORY -> OrbitMemoryFilePage(orbit, onBack = back)
            OrbitSubPage.PROMPT -> OrbitPromptFilePage(orbit.id, onBack = back)
            OrbitSubPage.ALIGNMENT -> OrbitAlignmentFilePage(orbit.id, onBack = back)
            OrbitSubPage.LESSONS -> OrbitLessonsFilePage(orbit.id, onBack = back)
            OrbitSubPage.DEVICES -> OrbitDevicesFilePage(orbit.id, onBack = back)
            OrbitSubPage.PROMPTS -> OrbitPromptLayersPage(
                orbit = orbit,
                onBack = back,
                onOpenPrompt = { push(OrbitSubPage.PROMPT) },
                onOpenSoul = { push(OrbitSubPage.SOUL) },
                onOpenIdentity = { push(OrbitSubPage.IDENTITY) },
                onOpenAlignment = { push(OrbitSubPage.ALIGNMENT) },
                onOpenLessons = { push(OrbitSubPage.LESSONS) },
                onOpenDevices = { push(OrbitSubPage.DEVICES) },
                onOpenMemory = { push(OrbitSubPage.MEMORY) },
                onOpenUser = { push(OrbitSubPage.USER) },
            )
            OrbitSubPage.PACKAGES -> OrbitPackagesPage(orbit, onBack = back,
                onOpenMcp = { push(OrbitSubPage.MCP_CONFIG) })
            OrbitSubPage.VAULT -> OrbitVaultPage(orbit, vaultLock, onBack = back, onOpenEntry = { id ->
                openVaultEntryId = id
                push(OrbitSubPage.VAULT_ENTRY)
            })
            // The vault opened on its two-step tab.
            OrbitSubPage.TOTP -> OrbitVaultPage(orbit, vaultLock, onBack = back, onOpenEntry = { id ->
                openVaultEntryId = id
                push(OrbitSubPage.VAULT_ENTRY)
            }, initialTab = VaultTab.TOTP)
            OrbitSubPage.VAULT_ENTRY -> {
                val id = openVaultEntryId
                // Leaves only while this page is still on top, read when it is asked:
                // a delete that finishes after the user went back must not pop the list.
                if (id != null) OrbitVaultEntryPage(orbit, vaultLock, id, onBack = {
                    val now = stackNames.split(',').filter { it.isNotEmpty() }
                    if (now.lastOrNull() == OrbitSubPage.VAULT_ENTRY.name) {
                        stackNames = now.dropLast(1).joinToString(",")
                    }
                }, onDraft = { draftToChat(it) })
                else LaunchedEffect(Unit) { pop() }
            }
            OrbitSubPage.TOOL_PERMISSIONS -> {
                if (settings.developerMode) OrbitToolPermissionsPage(onBack = back)
                else LaunchedEffect(Unit) { back() }
            }
            OrbitSubPage.TOOL_ACCESS -> OrbitToolAccessPage(onBack = back)
            OrbitSubPage.KEY_USE -> OrbitKeyUsePage(orbit, onBack = back)
            OrbitSubPage.APPROVAL_RECORDS -> OrbitApprovalRecordsPage(orbit, onBack = back)
            OrbitSubPage.AGENTS -> OrbitAgentsPage(orbit, onBack = back,
                onOpen = ::showProcess)
            OrbitSubPage.FILES -> OrbitFilesPage(orbit.id, onBack = back, onDraft = ::draftToChat)
            // No id opens the grouped list of every task.
            OrbitSubPage.TASK -> key(tasksReset) {
                // Only a record opens a task over another page.
                val fromRecord = recordTasks[LocalOrbitPushLevel.current].takeIf { LocalOrbitPushLevel.current > 0 }
                OrbitTasksPage(orbit.id, onBack = back, initialTaskId = fromRecord ?: openTaskId,
                    openSystem = fromRecord == null && openSystemTasks, onDraft = ::draftToChat,
                    onOpenProcess = ::showProcess)
            }
            OrbitSubPage.PROCESS -> {
                val level = LocalOrbitPushLevel.current
                val trail = openRecords[level]
                if (trail != null) {
                    OrbitProcessPage(trail, onBack = back, onOpenTask = { taskId ->
                        recordTasks = recordTasks + (stack.size to taskId)
                        push(OrbitSubPage.TASK)
                    }, developer = settings.developerMode)
                } else {
                    // Under a task restored over it, it waits for its turn to close.
                    val onTop = level == stack.lastIndex
                    LaunchedEffect(onTop) { if (onTop) pop() }
                }
            }
            OrbitSubPage.MEMORY_LIBRARY -> {
                val id = memoryResult?.getOrNull()
                if (id != null) {
                    OrbitLearningPage(id, orbit.chatId, back, onDraft = ::draftToChat)
                } else {
                    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                        Column(Modifier.fillMaxSize().statusBarsPadding().padding(24.dp),
                            verticalArrangement = Arrangement.Center,
                            horizontalAlignment = Alignment.CenterHorizontally) {
                            if (memoryResult == null) CircularProgressIndicator()
                            else {
                                Text(stringResource(R.string.orbit_memory_unavailable))
                                TextButton(onClick = { memoryRetry++ }) { Text(stringResource(R.string.orbit_memory_retry)) }
                            }
                            TextButton(onClick = back) { Text(stringResource(R.string.back)) }
                        }
                    }
                }
            }
        }
    }
    androidx.compose.runtime.SideEffect { sharedAvatar.onTab = tab != OrbitTab.CHAT }
    // The developer view is a page like the profile it opens from: on a tablet the sidebar stays.
    val docked = wide && sidebarOpen
    // Settings opened on a tablet show as a card in the middle of the screen, like Muse's, over
    // whatever page was open. Whether it is a card is decided when it opens and kept until it
    // closes, so resizing the window never moves its pages (and an edit in them) to another place.
    val settingsAt = stack.indexOf(OrbitSubPage.SETTINGS)
    var settingsCard by rememberSaveable(orbit.id) { mutableStateOf(wide) }
    androidx.compose.runtime.SideEffect { if (settingsAt < 0 && settingsCard != wide) settingsCard = wide }
    val settingsModal = settingsCard && settingsAt >= 0
    val pageStack = if (settingsModal) stack.take(settingsAt) else stack
    val cardStack = if (settingsModal) stack.drop(settingsAt) else emptyList()
    // Closing the card leaves the pages under it as they were.
    fun closeSettingsCard() {
        if (cardLeaveGuard.tryLeave()) stackNames = pageStack.joinToString(",") { it.name }
    }
    // The chat's text box sits under the card: drop its focus so typing never goes there.
    val pageFocus = androidx.compose.ui.platform.LocalFocusManager.current
    LaunchedEffect(settingsModal) { if (settingsModal) pageFocus.clearFocus(force = true) }
    // A review's details here point to Orbit's own per-tool rules, which its chats follow (Operit's
    // do not apply); that page is in developer mode, so without it they say how to get there.
    val toolPermissionsEntry = remember(orbit.id, settings.developerMode) {
        com.ai.assistance.operit.ui.permissions.ToolPermissionsEntry(
            orbit = true,
            open = if (!settings.developerMode) null else ({
                // Read when tapped, so the page goes over whatever is open then.
                val now = stackNames.split(',').filter { it.isNotEmpty() }
                stackNames = (now + OrbitSubPage.TOOL_PERMISSIONS.name).joinToString(",")
            }),
            hint = if (settings.developerMode) null else R.string.permission_review_orbit_tool_permissions_hint,
        )
    }
    androidx.compose.runtime.CompositionLocalProvider(
        com.ai.assistance.operit.ui.permissions.LocalToolPermissionsEntry provides toolPermissionsEntry,
    ) {
    Box(Modifier.fillMaxSize()) {
    Box(
        Modifier.fillMaxSize()
            .padding(start = if (docked) ORBIT_SIDEBAR_WIDTH else 0.dp)
            .then(if (wide) Modifier.centeredMaxWidth(ORBIT_PAGE_MAX_WIDTH) else Modifier)
            .clipToBounds()
            .then(if (settingsModal || sidebarSearch) Modifier.clearAndSetSemantics { } else Modifier)
    ) {
        val tabBack = rememberOrbitBackMotion()
        OrbitBackHandler(tabBack, enabled = tab != OrbitTab.CHAT && !showProfile && !devView && stack.isEmpty()) {
            tab = OrbitTab.CHAT
        }
        // The back swipe slides the developer view to the right under the finger, like leaving a page.
        // Stays on while the view moves, so a second back is swallowed here instead of leaving Orbit.
        androidx.activity.compose.PredictiveBackHandler(
            enabled = devLeaving || devGesture || devSettling || devEntering ||
                (devView && !showChats && stack.isEmpty())
        ) { events ->
            if (devLeaving || devSettling || devEntering) {
                events.collect { }
                return@PredictiveBackHandler
            }
            devGesture = true
            // Held in place until the recording takes over, so no bare page shows beside it.
            if (devChatView && android.os.Build.VERSION.SDK_INT >= android.os.Build.VERSION_CODES.P) devPictureWanted = true
            devSwap = devScope.launch { swapToPicture() }
            try {
                events.collect { devLeave.snapTo(it.progress) }
                leaveDevView()
                devGesture = false
            } catch (e: kotlinx.coroutines.CancellationException) {
                // Let go before the edge: it settles back in place.
                if (!devLeaving) settleDevView()
                devGesture = false
                throw e
            }
        }
        val pageColor = MaterialTheme.colorScheme.background
        // While the menu is open, screen readers only see the menu, not the page behind it.
        Column(
            Modifier.fillMaxSize().graphicsLayer {
                // A page opened from the settings over the chat moves it a little to the left, like iOS.
                // Leaving the developer view, the Orbit chat waits a little to the left under its
                // recording. The developer view itself never moves: without a recording (Android 8,
                // or a swipe let go before it was ready) it simply stays, so no bare page shows.
                translationX = (if (showProfile) 0f else -size.width * 0.3f * pushState.baseCover()) +
                    (if (devPicture != null && !showProfile) -size.width * 0.3f * (1f - devLeave.value) else 0f)
            }.drawWithContent {
                if (devPictureWanted && devView) {
                    // Recording the developer view once for its way out; drawn from the recording too.
                    val picture = devRecorded[0] ?: android.graphics.Picture().also { picture ->
                        val pictureCanvas = androidx.compose.ui.graphics.Canvas(
                            picture.beginRecording(size.width.toInt().coerceAtLeast(1), size.height.toInt().coerceAtLeast(1))
                        )
                        draw(this, layoutDirection, pictureCanvas, size) {
                            drawRect(pageColor)
                            this@drawWithContent.drawContent()
                        }
                        picture.endRecording()
                        devRecorded[0] = picture
                    }
                    drawIntoCanvas { it.nativeCanvas.drawPicture(picture) }
                } else if (devPicture == null) {
                    drawContent()
                } else {
                    // Keep the live chat laid out, but only draw its recording during the gesture.
                    drawRect(pageColor)
                }
            }.then(
                // Pages on the stack cover the chat; screen readers only see the top one.
                // The recording on its way out covers it too, until the Orbit chat is fully shown.
                if (showChats || chatSearchOpen || stack.isNotEmpty() || profileShown || editingFile != null || devPicture != null) Modifier.clearAndSetSemantics { }
                else Modifier
            )
        ) {
            Box(Modifier.weight(1f).fillMaxWidth()) {
                // A subagent's chat is switched to like a side chat, so back leaves the developer
                // view the same way the top-left button does, with the same slide.
                val chatCardsIndex = if (devView) null else rememberOrbitChatCardsIndex(currentChatId)
                val cardVisibleState = rememberUpdatedState(chatOnScreen && stack.isEmpty() && editingFile == null)
                CompositionLocalProvider(
                    LocalOrbitChatLook provides !devView,
                    LocalOrbitChatVisible provides cardVisibleState,
                    LocalOrbitChatAppearance provides orbit.appearance,
                    com.ai.assistance.operit.ui.features.chat.screens.LocalOrbitDeveloperMode provides settings.developerMode,
                    LocalOrbitWidgetLaunch provides composerLaunch?.takeIf { it === widgetLaunch },
                    com.ai.assistance.operit.ui.features.chat.screens.LocalComposerRouteVisible provides { expected ->
                        val shown = talkChatId.takeIf { it in orbit.talkChatIds || it == justCreatedChatId } ?: orbit.chatId
                        OrbitPreferences.getInstance(context).snapshot.activeOrbitId == orbit.id &&
                            expected == shown && !devChatView && tab == OrbitTab.CHAT && !showChats &&
                            !showProfile && !sidebarSearch && stackNames.isEmpty() && !chatSearchOpen &&
                            !showImport && editingFile == null && devPicture == null && !inChannel
                    },
                    LocalOrbitOpenPage provides openCardPage,
                    LocalOrbitOpenConnector provides openConnector,
                    // Keeping, copying and sharing messages of the chat on screen.
                    LocalOrbitMessageHost provides
                        if (devView) null else {
                            val name = orbitName(orbit)
                            val orbitNow = rememberUpdatedState(orbit)
                            val taskCards = rememberTaskCardIndex(orbit.id)
                            remember(orbit.id, name, currentChatId, messageScope) {
                                OrbitMessageHost(orbit.id, name, currentChatId, messageScope, taskCards, openTask = { id ->
                                    openTaskId = id
                                    openSystemTasks = false
                                    openOver(OrbitSubPage.TASK)
                                }) { orbitNow.value }
                            }
                        },
                    LocalOrbitForkMessage provides if (forkingMessage) null else forkAction,
                    com.ai.assistance.operit.ui.features.chat.components.LocalShowHiddenChatRows provides devView,
                    // A rollback in the developer view goes back to the chat, where its text waits in the
                    // message box, as in a regular chat.
                    com.ai.assistance.operit.ui.features.chat.components.LocalOrbitDeveloperRolledBack provides
                        if (devView && devSubChatId == null) {
                            {
                                // Checked again when it comes: a subagent's chat may have opened meanwhile.
                                if (devChatView && devSubChatId == null) devScope.launch {
                                    // The hidden profile is put away at once, so closing it does not
                                    // slide it out over the chat.
                                    if (showProfile) sharedAvatar.profile.snapTo(1f)
                                    leaveDevViewToChat()
                                }
                            }
                        } else null,
                    com.ai.assistance.operit.ui.features.chat.components.LocalOrbitReadOnlyChannel provides readOnlyChannel,
                    com.ai.assistance.operit.ui.features.chat.components.LocalTranscriptPreparing provides
                        (devPreparing.takeIf { devEntering } ?: entryPreparing.takeIf { entering }),
                    com.ai.assistance.operit.ui.features.chat.components.LocalTranscriptAlpha provides entryAlpha.asState(),
                    com.ai.assistance.operit.ui.features.chat.components.LocalOrbitOwnAvatar provides
                        // Only in Orbit's own chats and its task runs: a subagent may share its name.
                        (devSubChatId ?: currentChatId).takeIf { shown ->
                            devView && orbit.name.isNotBlank() &&
                                (shown in orbit.talkChatIds || shown.startsWith("orbit-task-"))
                        }?.let {
                            val orbitNow = rememberUpdatedState(orbit)
                            remember(orbit.name) {
                                com.ai.assistance.operit.ui.features.chat.components.OrbitOwnAvatar(orbit.name.trim()) {
                                    OrbitAvatar(orbitNow.value, 32, petVisible = false)
                                }
                            }
                        },
                    // A long screenshot only scrolls the chat while nothing covers it.
                    com.ai.assistance.operit.ui.features.chat.components.LocalLongScreenshotEnabled provides
                        (chatOnScreen && stack.isEmpty() && editingFile == null),
                    com.ai.assistance.operit.ui.features.chat.components.LocalOrbitReactions provides reactions,
                    com.ai.assistance.operit.ui.features.chat.components.LocalOrbitUserReactions provides userReactions,
                    // Orbit's browser cards, each where it first showed in the chat.
                    com.ai.assistance.operit.ui.features.chat.components.LocalOrbitChatFooter provides
                        if (chatCardsIndex == null) null else remember(chatCardsIndex) {
                            { color: androidx.compose.ui.graphics.Color, slot: com.ai.assistance.operit.ui.features.chat.components.OrbitCardSlot ->
                                OrbitChatCardsSlot(chatCardsIndex, color, cardVisibleState, slot)
                            }
                        },
                    com.ai.assistance.operit.ui.features.chat.components.LocalOrbitChatEnd provides
                        if (devView || currentChatId != orbit.chatId) null else remember(orbit.id, currentChatId) {
                            { color: androidx.compose.ui.graphics.Color ->
                                OrbitUpdateCard(currentChatId, color, onUpdate = {
                                    aboutUpdates = true
                                    openOver(OrbitSubPage.ABOUT)
                                })
                            }
                        },
                    // In the developer view a subagent row opens that subagent's chat right here.
                    com.ai.assistance.operit.ui.features.chat.components.LocalSubagentChatHost provides
                        if (devView) {
                            val parent = devSubChatId ?: currentChatId
                            remember(parent) {
                                com.ai.assistance.operit.ui.features.chat.components.SubagentChatHost(parent) { devSubChatId = it }
                            }
                        } else null,
                ) {
                    chatContent(if (devView) devSubChatId ?: currentChatId else currentChatId, chatLinks) {
                        if (devView) {
                            OrbitDevHeader(
                                orbit = orbit, currentChatId = devSubChatId ?: currentChatId,
                                onSelectChat = {
                                    devSubChatId = null
                                    talkChatId = it
                                },
                                onSelectSubagent = { devSubChatId = it },
                                onExit = { leaveDevView() },
                            )
                        } else {
                            Column {
                                OrbitHeader(
                                    orbit = orbit, sideTitle = currentSide?.title, hasUnread = hasUnread,
                                    activity = orbitActivity(),
                                    avatarAnimated = chatOnScreen,
                                    onOpenProfile = { showProfile = true }, onOpenMenu = { openMenu() },
                                    onOpenSearch = { chatSearchOpen = true },
                                )
                                OrbitModelWarning(modelStatus, onOpenModels = { openOver(OrbitSubPage.MODELS) })
                                currentSide?.forkOrigin?.takeIf { it.chatId in orbit.talkChatIds }?.let { origin ->
                                    val parent = orbit.sideChats.firstOrNull { it.chatId == origin.chatId }
                                    OrbitForkReference(origin, parent?.title, onOpenSource = {
                                        com.ai.assistance.operit.ui.features.chat.components.TranscriptJumpHost
                                            .requestMessage(origin.chatId, origin.messageId)
                                        talkChatId = origin.chatId
                                    })
                                }
                            }
                        }
                    }
                }
                // Tabs switch at once, like an iOS tab bar: a fade would let the chat underneath show
                // through for a moment. Each page draws the same header in the same place as the
                // chat, so Orbit's picture stays put on top while the content changes.
                // The tab layer stays composed on the chat tab (unplaced, header only), so a pet
                // avatar is not loaded again and does not flash each time a tab is opened.
                if (!devView) {
                    val onTab = tab != OrbitTab.CHAT
                    val tabHeader: @Composable ((@Composable () -> Unit)?) -> Unit = remember(orbit) {
                        { trailing ->
                            OrbitHeader(
                                orbit = orbit, sideTitle = null, hasUnread = hasUnreadState.value,
                                activity = orbitActivity(),
                                avatarAnimated = tab != OrbitTab.CHAT && !showProfile && !showChats &&
                                    stackNames.isEmpty() && editingFile == null && !showImport,
                                onOpenProfile = { showProfile = true }, onOpenMenu = { openMenu() },
                                onTabLayer = true,
                                trailing = trailing,
                            )
                        }
                    }
                    CompositionLocalProvider(LocalOrbitTabHeader provides tabHeader, LocalOrbitLeaveGuard provides leaveGuard) {
                        OrbitTabPage(orbit, pageTab, visible = onTab,
                            openRoot = onTab && widgetRoot == pageTab,
                            itemId = widgetItem,
                            onRootShown = { widgetRoot = null; widgetItem = null },
                            contentLayer = Modifier.orbitDismissLayer(tabBack),
                            onOpenProcess = ::showProcess,
                            onDraft = { text ->
                                // The prompt waits in the main chat's input box for the user to finish.
                                draftToOrbit(context, orbit, text)
                                talkChatId = orbit.chatId
                                tab = OrbitTab.CHAT
                            },
                            onQuote = { quoted ->
                                // Quoted above the main chat's input box, like replying to a message.
                                chatViewModel.setReplyToMessage(quoted, orbit.chatId)
                                talkChatId = orbit.chatId
                                tab = OrbitTab.CHAT
                            },
                            onQuoteFiles = { files ->
                                // In the input box of the chat the user was last in (main or side), as
                                // files the user picked; only their places are sent. The WeChat channel
                                // has no input box, so they go to the main chat's then.
                                val shown = currentChatId
                                val tabAtQuote = tab
                                fun quote(toMain: Boolean, show: Boolean) {
                                    if (show) {
                                        tab = OrbitTab.CHAT
                                        if (toMain) talkChatId = orbit.chatId
                                    }
                                    chatViewModel.attachOrbitFiles(files, if (toMain) orbit.chatId else shown)
                                }
                                if (weixinRead || currentSide == null) {
                                    quote(toMain = shown == channelChatId, show = true)
                                } else reactionScope.launch {
                                    // A side chat open before the link was read: the saved link decides. If the
                                    // user picked another chat meanwhile, the files still go, the page stays.
                                    val toMain = shown == com.ai.assistance.operit.features.orbit.OrbitWeixin.boundChatId(context, orbit.id)
                                    quote(toMain, show = talkChatId == shown && tab == tabAtQuote)
                                }
                            },
                            filesVersion = filesVersion, onOpenFile = { editingFile = it })
                    }
                }
            }
            // The keyboard slides over the tabs: as it rises the tab bar shrinks under it, and as it
            // goes down the bar comes back with it, frame by frame, so the input never jumps.
            // In a small (freeform) window the app already stands clear of the handle bar under
            // it (MainActivity), so only the keyboard above that bar covers the tabs.
            if (!devView) {
                OrbitBottomBar(selected = tab, onSelect = {
                    if (it != OrbitTab.CHAT) pageTab = it
                    tab = it
                }, modifier = Modifier.tuckUnderKeyboard(
                    androidx.compose.foundation.layout.WindowInsets.ime
                        .exclude(androidx.compose.foundation.layout.WindowInsets.captionBar)))
            }
        }
        // Orbit's own menu, opened only by the round button at the top left.
        OrbitSideMenu(
            visible = showChats,
            orbit = orbit, currentChatId = currentChatId, unread = unreadChats,
            channelChatId = channelChatId, channelRead = weixinRead,
            onSelect = {
                if (it !in orbit.talkChatIds) justCreatedChatId = it
                talkChatId = it
                tab = OrbitTab.CHAT
            },
            onDismiss = { showChats = false },
            onOpenSettings = { push(OrbitSubPage.SETTINGS) },
            shortcuts = settings.sidebarShortcuts,
            onShortcut = { push(shortcutPage(it)) },
        )
        // Search inside the chat on screen; a result opens its chat on that message.
        OrbitCoverPage(visible = chatSearchOpen && !devView, onDismiss = { chatSearchOpen = false }, fade = true) {
            OrbitChatSearchPage(
                orbit = orbit, chatId = currentChatId, active = chatSearchOpen,
                onOpen = { chatId, timestamp, piece ->
                    com.ai.assistance.operit.ui.features.chat.components.TranscriptJumpHost.requestMessage(chatId, timestamp, piece)
                    talkChatId = chatId
                    tab = OrbitTab.CHAT
                    chatSearchOpen = false
                },
                onClose = { chatSearchOpen = false },
            )
        }
        // Keeps the last file on screen while the page slides away.
        var shownFile by remember(orbit.id) { mutableStateOf(editingFile) }
        LaunchedEffect(editingFile) { editingFile?.let { shownFile = it } }
        OrbitCoverPage(
            visible = editingFile != null,
            onDismiss = { editingFile = null; filesVersion++ },
        ) {
            (editingFile ?: shownFile)?.let { path ->
                val files = remember(orbit.id) { com.ai.assistance.operit.features.orbit.OrbitFiles.of(context, orbit.id) }
                CompositionLocalProvider(LocalOrbitLeaveGuard provides leaveGuard) {
                    OrbitMadeFilePage(files, path, orbitName(orbit), onBack = { editingFile = null; filesVersion++ })
                }
            }
        }
        // The profile grows out of Orbit's picture while the picture itself moves on top into the
        // profile's place; the back swipe shrinks it back under the finger. Under the developer
        // view it is kept but not laid out, so it draws nothing and takes no touch, and comes
        // back exactly as it was; closed meanwhile, it finishes closing out of sight. Its back goes to
        // a dispatcher nobody presses until the developer view is fully gone. While the developer view
        // slides off, it waits a little to the left under it.
        val devOwnsBack = devView || devPicture != null || devLeaving || devGesture || devSettling || devEntering
        val realBackOwner = androidx.activity.compose.LocalOnBackPressedDispatcherOwner.current
        val inertBackOwner = rememberInertBackOwner()
        Box(
            Modifier.fillMaxSize()
                .then(
                    // Closed while hidden, it stays out of sight until the developer view is fully gone.
                    if ((devView && devPicture == null && !devEntering) || (!showProfile && devOwnsBack)) Modifier.layout { _, constraints ->
                        layout(constraints.maxWidth, constraints.maxHeight) {}
                    } else Modifier
                )
                .graphicsLayer {
                    if (devPicture != null) translationX = -size.width * 0.3f * (1f - devLeave.value)
                }
                // Screen readers reach it only once the developer view is gone.
                .then(if (devPicture != null) Modifier.clearAndSetSemantics { } else Modifier)
        ) {
        CompositionLocalProvider(
            androidx.activity.compose.LocalOnBackPressedDispatcherOwner provides
                (if (devOwnsBack || realBackOwner == null) inertBackOwner else realBackOwner),
        ) {
        OrbitCoverPage(
            visible = showProfile,
            onDismiss = { showProfile = false },
            backEnabled = stack.isEmpty(),
            progress = sharedAvatar.profile,
            zoom = { s -> sharedAvatar.pageZoom(this, s) },
        ) {
            Box(Modifier.fillMaxSize().onPlaced { sharedAvatar.profilePage = it }) {
                // Pushed pages move the profile a little to the left underneath them.
                Box(
                    Modifier.fillMaxSize().graphicsLayer { translationX = -size.width * 0.3f * pushState.baseCover() }
                        .then(if (stack.isNotEmpty()) Modifier.clearAndSetSemantics { } else Modifier)
                ) {
                    OrbitProfilePage(
                        orbit = orbit,
                        activityExpansion = activityExpansion,
                        visible = profileShown && subPage == null && !sidebarSearch,
                        onClose = { showProfile = false },
                        onOpenSettings = { push(OrbitSubPage.SETTINGS) },
                        onOpenTask = {
                            openTaskId = it
                            openSystemTasks = false
                            push(OrbitSubPage.TASK)
                        },
                        onOpenAllTasks = {
                            openTaskId = null
                            openSystemTasks = false
                            push(OrbitSubPage.TASK)
                        },
                        onOpenSystemTasks = {
                            openTaskId = null
                            openSystemTasks = true
                            push(OrbitSubPage.TASK)
                        },
                        onOpenProcess = ::showProcess,
                        onOpenAgents = { push(OrbitSubPage.AGENTS) },
                        onOpenKeyUse = { push(OrbitSubPage.KEY_USE) },
                        onOpenApprovalRecords = { push(OrbitSubPage.APPROVAL_RECORDS) },
                        onOpenSoul = { push(OrbitSubPage.SOUL) },
                        onOpenMemory = { push(OrbitSubPage.MEMORY) },
                        onOpenMemoryLibrary = { push(OrbitSubPage.MEMORY_LIBRARY) },
                        onOpenIdentity = { push(OrbitSubPage.IDENTITY) },
                        onOpenUser = { push(OrbitSubPage.USER) },
                        onOpenFiles = { push(OrbitSubPage.FILES) },
                        developerMode = settings.developerMode,
                        onDraft = ::draftToChat,
                        onBeforeRestart = { orbit.talkChatIds.forEach(chatViewModel::holdPendingQueue) },
                        onOpenRawChat = {
                            // The chat drawn as a normal Operit chat, over the profile it goes back to.
                            tab = OrbitTab.CHAT
                            enterDevView()
                        },
                    )
                }
            }
        }
        // Above the profile, under pages pushed from it: Orbit's picture always stays on top.
        // The one avatar plays only while one of its places is in view. With the avatar size set to
        // hidden the chat and tab headers have no place for it, so there it rests.
        val headerAvatar = orbit.appearance.avatarSize != com.ai.assistance.operit.data.preferences.OrbitAvatarSize.HIDDEN
        // The profile stays in view until its closing motion ends; the picture keeps playing so far.
        val profileOnScreen by remember(sharedAvatar) { androidx.compose.runtime.derivedStateOf { sharedAvatar.profile.value < 1f } }
        // On the profile it plays while moving there, or while its place is in view and uncovered.
        val profileSlotShown = sharedAvatar.isMoving.value ||
            (sharedAvatar.profileInView && !sharedAvatar.profileCovered)
        OrbitSharedAvatarLayer(
            orbit, sharedAvatar,
            playing = (headerAvatar && chatOnScreen) ||
                ((profileShown || profileOnScreen) && subPage == null && profileSlotShown) ||
                (headerAvatar && tab != OrbitTab.CHAT && !showProfile && !showChats && stackNames.isEmpty() &&
                    editingFile == null && !showImport &&
                    lifecycleState.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED)),
        )
        }
        }
        // Pages opened from the profile or the settings slide in over whatever is showing, so
        // opening one from the settings never shows the profile on the way. On a tablet the
        // settings and what opens from them show in a card over the whole screen instead.
        // Pages under the tablet's settings card or the sidebar's search are covered: not active.
        CompositionLocalProvider(
            LocalOrbitLeaveGuard provides leaveGuard,
            LocalOrbitPageActive provides (!settingsModal && !sidebarSearch),
        ) {
            OrbitPushHost(
                entries = pageStack,
                onPop = { pop() },
                state = pushState,
                page = renderPage,
            )
        }
    }
    if (wide) {
        // Tablet sidebar: the tabs, side chats, settings, search and a new side chat.
        // Drawn after the page so its search covers the whole screen. Picking something from it
        // shows that in the page and closes what was open over the page; a page with an unsaved
        // edit asks first, and the pick waits.
        fun showInPage(): Boolean {
            // A pick in the sidebar leaves the developer view; not while it slides.
            if (devLeaving || devSettling || devEntering || devGesture) return false
            if (!cardLeaveGuard.tryLeave() || !leaveGuard.tryLeave()) return false
            if (devChatView) {
                devChatView = false
                devSubChatId = null
            }
            showProfile = false
            stackNames = ""
            chatSearchOpen = false
            if (editingFile != null) { editingFile = null; filesVersion++ }
            return true
        }
        OrbitSideMenu(
            visible = docked,
            orbit = orbit, currentChatId = currentChatId, unread = unreadChats,
            channelChatId = channelChatId, channelRead = weixinRead,
            onSelect = {
                if (showInPage()) {
                    if (it !in orbit.talkChatIds) justCreatedChatId = it
                    talkChatId = it
                    tab = OrbitTab.CHAT
                }
            },
            onDismiss = { sidebarOpen = false },
            onOpenSettings = { if (settingsAt < 0) push(OrbitSubPage.SETTINGS) },
            docked = true,
            selectedTab = tab,
            onSelectTab = { picked ->
                if (showInPage()) {
                    if (picked == OrbitTab.CHAT) talkChatId = orbit.chatId else pageTab = picked
                    tab = picked
                }
            },
            onSearchShown = { sidebarSearch = it },
            blocked = settingsModal,
            shortcuts = settings.sidebarShortcuts,
            // Like a tab: what was open over the page closes (asking first about an unsaved edit), and
            // the tool's page is all that shows, so picking it again never stacks a second copy.
            onShortcut = { if (showInPage()) stackNames = shortcutPage(it).name },
        )
    }
    // The recorded developer view sliding over the page it opens from or goes back to, over every
    // page of this Orbit, with the usual dim over them; on a tablet beside the sidebar, like the
    // page it records. It takes every touch while it moves. The recording is played into its own
    // layer once and only the layer moves, so the swipe does not replay the whole page each frame.
    devPicture?.let { picture ->
            Box(
                Modifier.fillMaxSize()
                    .padding(start = if (docked) ORBIT_SIDEBAR_WIDTH else 0.dp)
                    .pointerInput(Unit) {
                        awaitPointerEventScope { while (true) awaitPointerEvent().changes.forEach { it.consume() } }
                    }
                    .drawBehind {
                        val dim = 0.1f * (1f - devLeave.value)
                        if (dim > 0f) drawRect(Color.Black.copy(alpha = dim))
                    }
            )
            Box(
                Modifier.fillMaxSize()
                    // The same place and centered column as the page it records.
                    .padding(start = if (docked) ORBIT_SIDEBAR_WIDTH else 0.dp)
                    .then(if (wide) Modifier.centeredMaxWidth(ORBIT_PAGE_MAX_WIDTH) else Modifier)
                    .clipToBounds()
                    // Resized while it moves (rotated, window split): the recording no longer fits,
                    // so the live page shows instead for the rest of the slide.
                    .onSizeChanged {
                        if (it.width != picture.width || it.height != picture.height) devPicture = null
                    }
                    .graphicsLayer { translationX = size.width * devLeave.value }
                    .drawBehind { drawIntoCanvas { it.nativeCanvas.drawPicture(picture) } }
            )
    }
    run {
        // The settings card. What it shows is kept while it fades away, so it does not empty on its way.
        var modalStack by remember(orbit.id) { mutableStateOf(emptyList<OrbitSubPage>()) }
        val shownModal = if (settingsModal) cardStack else modalStack
        androidx.compose.runtime.SideEffect { if (settingsModal) modalStack = cardStack }
        val modalPush = remember(orbit.id) { OrbitPushState() }
        val settingsTitle = stringResource(R.string.settings)
        OrbitCoverPage(visible = settingsModal, onDismiss = ::closeSettingsCard, fade = true, dim = 0.32f) {
            val outside = remember { androidx.compose.foundation.interaction.MutableInteractionSource() }
            Box(
                Modifier.fillMaxSize().clickable(
                    interactionSource = outside, indication = null,
                    onClickLabel = stringResource(R.string.close),
                ) { closeSettingsCard() },
                contentAlignment = Alignment.Center,
            ) {
                Surface(
                    shape = RoundedCornerShape(32.dp),
                    color = MaterialTheme.colorScheme.background,
                    shadowElevation = 16.dp,
                    modifier = Modifier
                        .systemBarsPadding()
                        .padding(24.dp)
                        .widthIn(max = 640.dp).fillMaxWidth(0.9f)
                        .heightIn(max = 960.dp).fillMaxHeight(0.9f)
                        .semantics { paneTitle = settingsTitle; isTraversalGroup = true }
                        // A tap on the card itself never closes it.
                        .pointerInput(Unit) { detectTapGestures { } },
                ) {
                    // The card sits inside the system bars, so its pages need no room for them.
                    Box(Modifier.fillMaxSize().consumeWindowInsets(androidx.compose.foundation.layout.WindowInsets.systemBars)) {
                        CompositionLocalProvider(
                            LocalOrbitLeaveGuard provides cardLeaveGuard,
                            LocalOrbitPageActive provides settingsModal,
                        ) {
                            OrbitPushHost(
                                entries = shownModal.drop(1),
                                onPop = { pop() },
                                state = modalPush,
                                base = {
                                    CompositionLocalProvider(LocalOrbitModalRoot provides true) { renderPage(OrbitSubPage.SETTINGS) }
                                },
                                page = renderPage,
                            )
                        }
                    }
                }
            }
        }
    }
    }

    }

    if (showImport) {
        OrbitImportMemorySheet(
            orbit = orbit,
            onDismiss = { showImport = false },
            onSent = {
                showImport = false
                talkChatId = orbit.chatId
                tab = OrbitTab.CHAT
                showProfile = false
                stackNames = ""
            },
        )
    }
    // Orbit asked for a login or a key: the secure entry card, over every page of this Orbit.
    val vaultRequest by key(orbit.id) {
        remember(orbit.id) {
            com.ai.assistance.operit.features.orbit.OrbitVault.request
                .map { it?.takeIf { req -> req.orbitId == orbit.id } }
                .distinctUntilChanged()
        }.collectAsState(
            initial = com.ai.assistance.operit.features.orbit.OrbitVault.request.value
                ?.takeIf { it.orbitId == orbit.id }
        )
    }
    vaultRequest?.let { OrbitVaultEntrySheet(orbit = orbit, request = it) }
    }
}

private enum class OrbitSubPage { SETTINGS, TASK, PROCESS, AGENTS, SOUL, MEMORY, MEMORY_LIBRARY, IDENTITY, USER, PROMPTS, PROMPT, ALIGNMENT, FILES, PACKAGES, TOOL_PERMISSIONS, TOOL_ACCESS, VAULT, VAULT_ENTRY, USAGE, USAGE_TRENDS, APPEARANCE, PET, MODELS, CONTEXT, MODEL_CONFIG, PHONE_PERMISSIONS, DEVICE_ACCESS, NOTIFICATION_SETTINGS, SPEECH_SETTINGS, CHANNELS, CONNECTORS, WEIXIN, TEXT_SETTINGS, AUTOMATION_SETTINGS, BACKUP, ABOUT, UPDATE_HISTORY, LANGUAGE, STORAGE, COMPONENTS, MCP_CONFIG, TERMINAL_STARTUP, HELP, AGREEMENT, APP_COSTS, APP_PRICING, APP_GROUPS, ROLE_CARDS, LESSONS, KEY_USE, APPROVAL_RECORDS, MODULES, PROXY, TOTP, DEVICES, MIJIA }

/** iOS-like timing: a quick start that settles softly (UIKit's default presentation curve). */
internal object OrbitMotion {
    val Easing = CubicBezierEasing(0.32f, 0.72f, 0f, 1f)
    const val PRESENT_MS = 500
    const val DISMISS_MS = 380
    const val PUSH_MS = 420
    /** The profile growing out of Orbit's picture, and shrinking back into it. */
    const val ZOOM_IN_MS = 360
    const val ZOOM_OUT_MS = 300
}

/**
 * Muse-style top over the chat: a round menu button on the left, and Orbit's look in the middle
 * with its name over its lower edge. The page color fades out below them, so messages that
 * scroll up slide softly under the header instead of running into it.
 */
@Composable
internal fun OrbitHeader(
    orbit: OrbitProfile,
    sideTitle: String?,
    hasUnread: Boolean,
    onOpenProfile: () -> Unit,
    onOpenMenu: () -> Unit,
    /** Opens the search inside this chat; null where the header has no search (the other tabs). */
    onOpenSearch: (() -> Unit)? = null,
    /** What Orbit is doing now ([orbitActivity]); null while it rests. */
    activity: String? = null,
    avatarAnimated: Boolean = true,
    /** The copy the other bottom tabs show, in the same place as the chat's. */
    onTabLayer: Boolean = false,
    /** A page's own button at the top right, where the chat has its search; the Builds tab's order. */
    trailing: (@Composable () -> Unit)? = null,
) {
    val pageColor = MaterialTheme.colorScheme.background
    val avatarSize = orbit.appearance.avatarSize.dp
    // In the main chat the activity line appears only while Orbit works. The name block then
    // reports its height without that line, so the header (and the chat's top padding, which
    // follows it) does not change and the messages never jump; the extra line just draws a
    // little lower. The line's own measured height is taken off, so no earlier idle frame is
    // needed, and the header still takes the taller of the name block and the menu button.
    val growsWithActivity = sideTitle == null && activity != null
    val activityLineHeight = remember { intArrayOf(0) }
    Box(
        modifier =
            Modifier
                .fillMaxWidth()
                .background(
                    Brush.verticalGradient(
                        0f to pageColor,
                        // Like iOS: solid behind the status bar, then messages show through more
                        // and more toward the name, so they fade out under the header.
                        0.22f to pageColor.copy(alpha = 0.94f),
                        0.55f to pageColor.copy(alpha = 0.72f),
                        0.82f to pageColor.copy(alpha = 0.32f),
                        1f to pageColor.copy(alpha = 0f),
                    )
                )
                .statusBarsPadding()
                .padding(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 22.dp)
    ) {
        // Orbit's own menu (its chats, settings, back to Operit). Only this button opens it.
        Box(Modifier.align(Alignment.TopStart)) {
            val unreadState = stringResource(R.string.orbit_chats_unread)
            OrbitCircleButton(
                icon = orbitIcon("equal"),
                contentDescription = stringResource(R.string.menu),
                onClick = onOpenMenu,
                modifier = Modifier.semantics {
                    if (hasUnread) stateDescription = unreadState
                },
            )
            // A new report waits in another of Orbit's chats.
            if (hasUnread) {
                Box(
                    Modifier.align(Alignment.TopEnd).padding(top = 4.dp, end = 4.dp).size(12.dp)
                        .clip(androidx.compose.foundation.shape.CircleShape)
                        .background(MaterialTheme.colorScheme.primary)
                )
            }
        }
        // Search this chat's history, at the top right like a messaging app.
        if (onOpenSearch != null) {
            OrbitCircleButton(
                icon = orbitIcon("search"),
                contentDescription = stringResource(R.string.orbit_chat_search_open),
                onClick = onOpenSearch,
                modifier = Modifier.align(Alignment.TopEnd),
            )
        } else if (trailing != null) {
            Box(Modifier.align(Alignment.TopEnd)) { trailing() }
        }
        Box(
            modifier = Modifier.align(Alignment.TopCenter)
                .layout { measurable, constraints ->
                    val placeable = measurable.measure(constraints)
                    val reported = if (growsWithActivity) {
                        (placeable.height - activityLineHeight[0]).coerceAtLeast(0)
                    } else placeable.height
                    layout(placeable.width, reported) { placeable.placeRelative(0, 0) }
                }
                .then(
                if (avatarSize == 0) Modifier.fillMaxWidth().padding(horizontal = 60.dp) else Modifier
            ),
            contentAlignment = Alignment.TopCenter,
        ) {
            val shared = LocalOrbitSharedAvatar.current
            if (avatarSize > 0 && shared != null) OrbitAvatarSlot(
                shared = shared,
                size = avatarSize,
                modifier = Modifier.zIndex(1f),
                onClickLabel = stringResource(R.string.orbit_profile_open, orbitName(orbit)),
                onClick = onOpenProfile,
                report = { if (onTabLayer) shared.tabHeader = it else shared.chatHeader = it },
            ) else if (avatarSize > 0) OrbitAvatar(
                orbit = orbit,
                size = avatarSize,
                modifier = Modifier.zIndex(1f),
                animatePet = true,
                petVisible = avatarAnimated,
                onClickLabel = stringResource(R.string.orbit_profile_open, orbitName(orbit)),
                onClick = onOpenProfile,
            )
            // The avatar stays above the pill's top edge; its overlap never covers the name.
            Surface(
                shape = RoundedCornerShape(50),
                color = MaterialTheme.colorScheme.surface,
                shadowElevation = 2.dp,
                modifier =
                    Modifier.padding(top = (avatarSize - 6).coerceAtLeast(12).dp)
                        .widthIn(max = 240.dp)
                        .clip(RoundedCornerShape(50))
                        .clickable(onClick = onOpenProfile),
            ) {
                Column(
                    horizontalAlignment = Alignment.CenterHorizontally,
                    modifier = (if (sideTitle != null) Modifier.animateContentSize(androidx.compose.animation.core.tween(180)) else Modifier)
                        .padding(start = 16.dp, end = 16.dp, top = if (avatarSize > 0) 10.dp else 6.dp, bottom = 6.dp),
                ) {
                    Text(
                        text = orbit.name.ifBlank { stringResource(R.string.nav_orbit) },
                        style = MaterialTheme.typography.titleSmall,
                        fontWeight = FontWeight.SemiBold,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                    )
                    // While Orbit works, what it does sits under the name; otherwise in a side chat
                    // its topic does, so the user knows where they are.
                    val subtitle = activity ?: sideTitle
                    if (subtitle != null) {
                        Text(
                            text = subtitle,
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.layout { measurable, constraints ->
                                val line = measurable.measure(constraints)
                                activityLineHeight[0] = line.height
                                layout(line.width, line.height) { line.placeRelative(0, 0) }
                            },
                        )
                    }
                }
            }
        }
    }
}

/**
 * Top of the developer view: the same chat drawn as a normal Operit chat. A round button leaves it,
 * and the pill in the middle names the chat and switches between Orbit's main and side chats.
 */
@Composable
private fun OrbitDevHeader(
    orbit: OrbitProfile,
    currentChatId: String,
    onSelectChat: (String) -> Unit,
    onSelectSubagent: (String) -> Unit,
    onExit: () -> Unit,
) {
    val pageColor = MaterialTheme.colorScheme.background
    val mainTitle = stringResource(R.string.orbit_chats_main)
    var pickerOpen by remember { mutableStateOf(false) }
    val context = LocalContext.current
    val resources = LocalResources.current
    var menuOpen by remember { mutableStateOf(false) }
    var devSheet by remember { mutableStateOf<OrbitDevSheet?>(null) }
    var exporting by remember { mutableStateOf(false) }
    var confirmExportChat by rememberSaveable { mutableStateOf<String?>(null) }
    val exportScope = rememberCoroutineScope()
    confirmExportChat?.let { chatToExport ->
        OrbitConfirmDialog(
            title = stringResource(R.string.orbit_dev_export),
            message = stringResource(R.string.orbit_dev_export_scope),
            confirmLabel = stringResource(R.string.orbit_export_confirm),
            onDismiss = { confirmExportChat = null },
            onConfirm = {
                confirmExportChat = null
                exporting = true
                exportScope.launch {
                    try {
                        val file = OrbitDevExport.export(context, chatToExport)
                        shareOrbitFile(context) { file }
                    } catch (e: kotlinx.coroutines.CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        Toast.makeText(context, R.string.orbit_dev_export_failed, Toast.LENGTH_SHORT).show()
                    } finally {
                        exporting = false
                    }
                }
            },
        )
    }
    val untitledTask = stringResource(R.string.orbit_turn_untitled, orbit.name.ifBlank { stringResource(R.string.nav_orbit) })
    val orbitName = orbit.name.ifBlank { stringResource(R.string.nav_orbit) }
    // The hidden chats behind Orbit's chats (subagents, automatic reviews, background task runs),
    // read again each time the list opens.
    val sources by androidx.compose.runtime.produceState(OrbitDevSources(), orbit.talkChatIds, pickerOpen) {
        value = try {
            // Every recent run, skipped and unchanged ones too, with its state and why; a run that
            // never reached the model has no chat and opens its details instead.
            val tasks = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                val runs = com.ai.assistance.operit.features.orbit.OrbitTaskRepository(context).dao.devRuns(orbit.id, DEV_TASK_RUNS)
                val chatIds = runs.map { OrbitProcess.TaskRun(it.id, it.generation, it.taskId, "", it.startedAt).chatId }
                val talked = if (chatIds.isEmpty()) emptySet() else
                    com.ai.assistance.operit.data.db.AppDatabase.getDatabase(context).chatContentDao().chatsWithMessages(chatIds).toHashSet()
                runs.zip(chatIds).map { (run, chatId) ->
                    OrbitDevChatEntry(
                        chatId, OrbitWork.listLine(run.title).ifBlank { untitledTask }, run.startedAt,
                        detail = devRunDetail(context, orbitName, run), noChat = chatId !in talked,
                    )
                }
            }
            // Background task runs start subagents and reviews too, so they are roots as well.
            val roots = orbit.talkChatIds + tasks.map { it.chatId }
            val workers = OrbitSubagents.underChats(context, roots)
            val reviews = OrbitSubagents.reviewsUnder(context, roots + workers.map { it.childChatId })
                .map { OrbitDevChatEntry(it.childChatId, OrbitSubagents.nameOf(it), it.createdAt) }
            OrbitDevSources(workers, reviews, tasks)
        } catch (e: kotlinx.coroutines.CancellationException) {
            throw e
        } catch (e: Exception) {
            value
        }
    }
    val subagents = sources.subagents
    val currentTitle = orbit.sideChats.firstOrNull { it.chatId == currentChatId }?.title
        ?: subagents.firstOrNull { it.childChatId == currentChatId }?.let { OrbitSubagents.nameOf(it) }
        ?: (sources.reviews + sources.tasks).firstOrNull { it.chatId == currentChatId }?.title
        ?: if (currentChatId in orbit.talkChatIds) mainTitle else stringResource(R.string.orbit_dev_chats_subagents)
    // Always open: subagents may start after this header showed, and the list reloads on open.
    val canSwitch = true
    Box(
        modifier =
            Modifier.fillMaxWidth()
                .background(
                    Brush.verticalGradient(
                        0f to pageColor,
                        0.6f to pageColor.copy(alpha = 0.94f),
                        1f to pageColor.copy(alpha = 0f),
                    )
                )
                .statusBarsPadding()
                .padding(start = 16.dp, end = 16.dp, top = 8.dp, bottom = 14.dp)
    ) {
        OrbitCircleButton(
            icon = orbitIcon("chevron-left"),
            contentDescription = stringResource(R.string.orbit_dev_view_exit),
            onClick = onExit,
            modifier = Modifier.align(Alignment.TopStart),
        )
        // What the chat itself does not show: the requests sent, a raw search, retries and repairs.
        Box(Modifier.align(Alignment.TopEnd)) {
            if (exporting) {
                // The export runs after the menu closes; this shows it is still going.
                val exportingLabel = stringResource(R.string.orbit_dev_exporting)
                Surface(
                    shape = CircleShape,
                    color = MaterialTheme.colorScheme.surface,
                    shadowElevation = 3.dp,
                    modifier = Modifier.size(52.dp).semantics { contentDescription = exportingLabel },
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        androidx.compose.material3.CircularProgressIndicator(Modifier.size(22.dp), strokeWidth = 2.dp)
                    }
                }
            } else {
                OrbitCircleButton(
                    icon = orbitIcon("ellipsis"),
                    contentDescription = stringResource(R.string.orbit_dev_more),
                    onClick = { menuOpen = true },
                )
            }
            OrbitDropdownMenu(expanded = menuOpen, onDismissRequest = { menuOpen = false }) {
                listOf(
                    Triple(OrbitDevSheet.REQUESTS, "send", R.string.orbit_dev_requests),
                    Triple(OrbitDevSheet.SEARCH, "search", R.string.orbit_dev_raw_search),
                    Triple(OrbitDevSheet.EVENTS, "history", R.string.orbit_dev_events),
                ).forEach { (sheet, icon, label) ->
                    androidx.compose.material3.DropdownMenuItem(
                        text = { Text(stringResource(label)) },
                        leadingIcon = { Icon(orbitIcon(icon), contentDescription = null, modifier = Modifier.size(20.dp)) },
                        onClick = {
                            menuOpen = false
                            devSheet = sheet
                        },
                    )
                }
                // The whole chat as stored, with what the developer view kept, as a zip to share.
                androidx.compose.material3.DropdownMenuItem(
                    text = { Text(stringResource(R.string.orbit_dev_export)) },
                    leadingIcon = { Icon(orbitIcon("share"), contentDescription = null, modifier = Modifier.size(20.dp)) },
                    enabled = !exporting,
                    onClick = {
                        menuOpen = false
                        confirmExportChat = currentChatId
                    },
                )
            }
        }
        // Between the two round buttons (52dp each plus a gap), so a long title never covers them.
        Box(
            Modifier.align(Alignment.TopCenter).fillMaxWidth().padding(start = 60.dp, end = 60.dp, top = 4.dp),
            contentAlignment = Alignment.TopCenter,
        ) {
            val switchLabel = stringResource(R.string.orbit_dev_view_switch_chat)
            Surface(
                shape = RoundedCornerShape(50),
                color = MaterialTheme.colorScheme.surface,
                border = androidx.compose.foundation.BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f)),
                shadowElevation = 3.dp,
                modifier =
                    Modifier.widthIn(max = 220.dp)
                        .clip(RoundedCornerShape(50))
                        .clickable(enabled = canSwitch, onClickLabel = switchLabel,
                            role = androidx.compose.ui.semantics.Role.DropdownList) { pickerOpen = true },
            ) {
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    modifier = Modifier.padding(start = 18.dp, end = if (canSwitch) 10.dp else 18.dp, top = 6.dp, bottom = 6.dp),
                ) {
                    Column(Modifier.weight(1f, fill = false), horizontalAlignment = Alignment.CenterHorizontally) {
                        Text(
                            text = stringResource(R.string.orbit_dev_view_title),
                            style = MaterialTheme.typography.labelSmall,
                            color = MaterialTheme.colorScheme.tertiary,
                            fontWeight = FontWeight.SemiBold,
                        )
                        Text(
                            text = "${orbit.name.ifBlank { stringResource(R.string.nav_orbit) }} · $currentTitle",
                            style = MaterialTheme.typography.titleSmall,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis,
                        )
                    }
                    if (canSwitch) {
                        Icon(
                            Icons.Filled.KeyboardArrowDown,
                            contentDescription = null,
                            tint = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(start = 4.dp).size(20.dp),
                        )
                    }
                }
            }
        }
    }
    if (pickerOpen) {
        OrbitDevChatSheet(orbit, currentChatId, subagents, sources.reviews, sources.tasks,
            onSelect = onSelectChat, onSelectSubagent = onSelectSubagent, onDismiss = { pickerOpen = false })
    }
    when (devSheet) {
        OrbitDevSheet.REQUESTS -> OrbitDevRequestSheet(currentChatId, onDismiss = { devSheet = null })
        OrbitDevSheet.SEARCH -> OrbitDevSearchSheet(currentChatId, onDismiss = { devSheet = null })
        OrbitDevSheet.EVENTS -> OrbitDevEventsSheet(currentChatId, onDismiss = { devSheet = null })
        null -> Unit
    }
}

/** The developer view's tool sheets. */
private enum class OrbitDevSheet { REQUESTS, SEARCH, EVENTS }

/** How many background task runs the developer view lists. */
private const val DEV_TASK_RUNS = 30

/**
 * What a task run did: its state, why it was skipped or handed on, and its error. Orbit's reason
 * keeps its line breaks for the opened details; the list shows it on one line.
 */
private fun devRunDetail(
    context: android.content.Context,
    name: String,
    run: com.ai.assistance.operit.data.dao.OrbitDevRunRow,
): String {
    val resources = context.resources
    val decision = run.decision
    val why = when {
        decision == com.ai.assistance.operit.data.model.OrbitRunEntity.UNCHANGED -> resources.getString(R.string.orbit_dev_task_unchanged)
        decision == com.ai.assistance.operit.data.model.OrbitRunEntity.SKIPPED -> resources.getString(R.string.orbit_dev_task_skipped)
        decision == com.ai.assistance.operit.data.model.OrbitRunEntity.IN_CHAT -> resources.getString(R.string.orbit_dev_task_in_chat)
        // Handed to the chat: what Orbit then did there (spoke, stayed quiet, failed) and why.
        com.ai.assistance.operit.features.orbit.OrbitChatDecision.isChat(decision) ->
            com.ai.assistance.operit.features.orbit.OrbitChatDecision.describe(context, decision, name)
        // Any other reason the runner wrote (a watch script that chose not to wake Orbit, say).
        else -> decision.trim().takeIf { it.isNotEmpty() }?.replace('\n', ' ')
    }
    val error = run.error.trim().takeIf { it.isNotEmpty() }?.replace('\n', ' ')
    return listOfNotNull(run.state, why, error).joinToString(" · ")
}

/** The hidden chats behind Orbit's chats that the developer view can open. */
private class OrbitDevSources(
    val subagents: List<com.ai.assistance.operit.data.model.SubagentRunEntity> = emptyList(),
    val reviews: List<OrbitDevChatEntry> = emptyList(),
    val tasks: List<OrbitDevChatEntry> = emptyList(),
)

/**
 * The picture an Orbit shows: only its own. Without one it shows the Orbit logo, never the
 * picture of the role card its chat runs under.
 */
internal fun orbitPictureUri(orbit: OrbitProfile): String? = orbit.avatarUri?.takeIf { it.isNotBlank() }

/** Orbit's own picture, or a role card's avatar in the picker. */
@Composable
internal fun OrbitAvatar(
    orbit: OrbitProfile?,
    size: Int,
    modifier: Modifier = Modifier,
    card: CharacterCard? = null,
    onClickLabel: String? = null,
    onClick: (() -> Unit)? = null,
    animatePet: Boolean = false,
    petVisible: Boolean = true,
) {
    val context = LocalContext.current
    val resources = LocalResources.current
    // An Orbit keeps the copy it made of its picture, so it never reads the role card again.
    val roleCardId = if (orbit == null) card?.id else null
    val customUri = orbit?.let(::orbitPictureUri)
    val avatarUri by
        produceState<String?>(initialValue = customUri, roleCardId, customUri) {
            value =
                customUri
                    ?: roleCardId?.let {
                        UserPreferencesManager.getInstance(context)
                            .getResolvedAiAvatarForCharacterCardFlow(it)
                            .first()
                    }
        }
    // A tap shrinks the round picture a little, like iOS, instead of a square ripple.
    val interaction = remember { androidx.compose.foundation.interaction.MutableInteractionSource() }
    val pressed by interaction.collectIsPressedAsState()
    val pressScale by animateFloatAsState(if (pressed) 0.93f else 1f, tween(140), label = "orbitAvatarPress")
    val petId = orbit?.avatarPetId
    val pet = if (petId != null) {
        val pets by remember(context) { com.ai.assistance.operit.pet.PetPreferences.get(context).pets }.collectAsState()
        pets.firstOrNull { it.id == petId }
    } else null
    var lastPetActivity by remember(orbit?.id, petId) { mutableStateOf(com.ai.assistance.operit.pet.PetActivity.IDLE) }
    val petActivity = if (animatePet && petVisible) LocalOrbitActivity.current.value.pet else lastPetActivity
    androidx.compose.runtime.SideEffect { if (petVisible) lastPetActivity = petActivity }
    val videoSet = orbit?.let { rememberOrbitVideoAvatar(it.id, it.avatarVideoId) }
    val live2dId = orbit?.avatarLive2dId
    val live2dUsable = live2dId != null && rememberLive2DUsable()
    // A see-through video avatar shows whole, like a pet; a plain video fills the circle like a photo.
    val fitsWhole = petId != null || videoSet?.transparent == true || live2dUsable
    Box(
        modifier =
            modifier.size(size.dp)
                .graphicsLayer { scaleX = pressScale; scaleY = pressScale }
                .clip(CircleShape)
                .then(
                    if (onClick != null) {
                        Modifier.clickable(
                            interactionSource = interaction,
                            indication = null,
                            onClickLabel = onClickLabel,
                            onClick = onClick,
                        )
                    } else Modifier
                )
                .background(Color.White)
                .border(2.dp, MaterialTheme.colorScheme.surface, CircleShape),
        contentAlignment = Alignment.Center,
    ) {
        val uri = avatarUri
        val still: @Composable () -> Unit = {
            if (!uri.isNullOrBlank()) {
                Image(
                    painter = rememberAsyncImagePainter(model = Uri.parse(uri)),
                    contentDescription = null,
                    modifier = Modifier.fillMaxSize(),
                    contentScale = if (fitsWhole) ContentScale.Fit else ContentScale.Crop,
                )
            } else if (orbit != null) {
                // An Orbit without a picture shows its own logo, which moves with what it is doing.
                OrbitLogoAvatar(
                    activity = if (animatePet) petActivity else com.ai.assistance.operit.pet.PetActivity.IDLE,
                    animate = animatePet && petVisible,
                    modifier = Modifier.fillMaxSize().padding((size * 0.18f).dp),
                    userColor = orbitLogoColor(orbit.appearance.logoUserColor),
                    orbitColor = orbitLogoColor(orbit.appearance.logoOrbitColor),
                )
            } else {
                Icon(
                    imageVector = Icons.Rounded.Person,
                    contentDescription = null,
                    tint = Color(0xFF47474B),
                    modifier = Modifier.size((size / 2).dp),
                )
            }
        }
        if (live2dId != null && live2dUsable && animatePet) {
            val speaking by com.ai.assistance.operit.api.voice.SpeechLevel.speaking.collectAsState()
            OrbitLive2DAvatar(
                modelId = live2dId,
                state = live2dState(LocalOrbitActivity.current.value.copy(pet = petActivity), speaking),
                playing = petVisible,
                modifier = Modifier.fillMaxSize(),
                placeholder = still,
            )
        } else if (videoSet != null && animatePet) {
            OrbitVideoAvatarMotion(
                set = videoSet,
                activity = petActivity,
                playing = petVisible,
                modifier = Modifier.fillMaxSize().padding(if (videoSet.transparent) 4.dp else 0.dp),
                placeholder = still,
            )
        } else if (pet != null && animatePet) {
            // Reuse the pet's own atlas rows / state artwork, with no floating-pet controls.
            com.ai.assistance.operit.pet.PetSprite(
                activity = petActivity,
                settings = pet.settings,
                interaction = 0,
                modifier = Modifier.fillMaxSize().padding(4.dp),
                playbackEnabled = petVisible,
                placeholder = still,
            )
        } else {
            Box(Modifier.fillMaxSize().padding(if (fitsWhole) 4.dp else 0.dp), contentAlignment = Alignment.Center) {
                still()
            }
        }
    }
}

/**
 * The settings, a full page on the same stack as the pages it opens, so going back from one of
 * them slides back to the settings, like iOS.
 */
@Composable
private fun OrbitSettingsPage(
    orbit: OrbitProfile,
    settings: OrbitSettings,
    /** The chat page's check of the models, so it is not run again here. */
    modelStatus: com.ai.assistance.operit.features.orbit.OrbitModelHealth.Status,
    hasBackgroundImage: Boolean,
    onBack: () -> Unit,
    onOpenPrompts: () -> Unit,
    onOpenPackages: () -> Unit,
    onOpenToolPermissions: () -> Unit,
    onOpenToolAccess: () -> Unit,
    onOpenVault: () -> Unit,
    onOpenTotp: () -> Unit,
    onOpenImport: () -> Unit,
    onOpenUsage: () -> Unit,
    onOpenAppearance: () -> Unit,
    onOpenPet: () -> Unit,
    onOpenModels: () -> Unit,
    onOpenContext: () -> Unit,
    onOpenPhonePermissions: () -> Unit,
    onOpenNotificationSettings: () -> Unit,
    onOpenSpeech: () -> Unit,
    onOpenChannels: () -> Unit,
    onOpenConnectors: () -> Unit,
    onOpenText: () -> Unit,
    onOpenAutomation: () -> Unit,
    onOpenBackup: () -> Unit,
    onOpenAbout: () -> Unit,
    onOpenLanguage: () -> Unit,
    onOpenStorage: () -> Unit,
    onOpenComponents: () -> Unit,
    onOpenMcp: () -> Unit,
    onOpenModules: () -> Unit,
    onOpenProxy: () -> Unit,
    onOpenHelp: () -> Unit,
    onOpenAgreement: () -> Unit,
    onPause: () -> Unit,
) {
    OrbitPageBack(onBack = onBack)
    val context = LocalContext.current
    val resources = LocalResources.current
    val scope = rememberCoroutineScope()
    val preferences = remember { OrbitPreferences.getInstance(context) }
    val cardColor = settingsCardColor(hasBackgroundImage)
    val toolPermissions = remember { com.ai.assistance.operit.ui.permissions.ToolPermissionSystem.getInstance(context) }
    val fullAccess by toolPermissions.orbitFullAccessFlow.collectAsState(initial = null)
    // Model choices deleted, or no longer able to see the images they are for: the models row says
    // so in red, and which is which under its title.
    val modelProblems = listOf(
        R.string.orbit_model_warning_broken to modelStatus.broken,
        R.string.orbit_model_warning_blind to modelStatus.blind,
    ).filter { it.second.isNotEmpty() }
        .map { (format, roles) -> stringResource(format, com.ai.assistance.operit.features.orbit.OrbitModelHealth.roles(context, roles)) }
        .takeIf { it.isNotEmpty() }
        ?.joinToString(stringResource(R.string.orbit_model_warning_separator))
    // A search over this page's rows, as in the app's settings; Back first clears it.
    var query by rememberSaveable { mutableStateOf("") }
    val searching = query.isNotBlank()
    val focusManager = androidx.compose.ui.platform.LocalFocusManager.current
    // The results follow the back swipe before the full settings page returns.
    val searchBack = rememberOrbitBackMotion()
    OrbitBackHandler(searchBack, enabled = searching) {
        query = ""
        focusManager.clearFocus()
    }
    // A switch found by the search is shown in place: the search clears and the page scrolls to it.
    val anchors = remember { mutableMapOf<String, Float>() }
    var pageTop by remember { mutableStateOf(0f) }
    var jumpTo by remember { mutableStateOf<String?>(null) }
    fun anchor(key: String) = Modifier.onGloballyPositioned { anchors[key] = it.positionInRoot().y }
    val searchEntries = orbitSettingsEntries(
        developerMode = settings.developerMode,
        onShowSwitch = { key -> jumpTo = key; query = "" },
        onOpenModels = onOpenModels, onOpenContext = onOpenContext,
        onOpenNotificationSettings = onOpenNotificationSettings, onOpenAppearance = onOpenAppearance,
        onOpenPet = onOpenPet, onOpenText = onOpenText, onOpenSpeech = onOpenSpeech,
        onOpenPhonePermissions = onOpenPhonePermissions, onOpenChannels = onOpenChannels,
        onOpenConnectors = onOpenConnectors,
        onOpenAutomation = onOpenAutomation, onOpenBackup = onOpenBackup,
        onOpenPrompts = onOpenPrompts, onOpenPackages = onOpenPackages,
        onOpenToolAccess = onOpenToolAccess, onOpenVault = onOpenVault, onOpenTotp = onOpenTotp, onOpenImport = onOpenImport,
        onOpenToolPermissions = onOpenToolPermissions, onOpenAbout = onOpenAbout,
        onOpenLanguage = onOpenLanguage, onOpenStorage = onOpenStorage, onOpenComponents = onOpenComponents,
        onOpenMcp = onOpenMcp, onOpenHelp = onOpenHelp, onOpenAgreement = onOpenAgreement,
        onOpenModules = onOpenModules, onOpenProxy = onOpenProxy,
    )
    // Kept while searching, so clearing the search returns to the same place on the page.
    val pageScroll = rememberScrollState()
    val jumpMargin = with(androidx.compose.ui.platform.LocalDensity.current) { 24.dp.toPx() }
    LaunchedEffect(jumpTo, searching) {
        val key = jumpTo ?: return@LaunchedEffect
        if (searching) return@LaunchedEffect
        androidx.compose.runtime.withFrameNanos { }
        anchors[key]?.let { y ->
            pageScroll.animateScrollTo((pageScroll.value + y - pageTop - jumpMargin).toInt().coerceAtLeast(0))
        }
        jumpTo = null
    }
    Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)) {
        if (searching) {
            Box(Modifier.fillMaxSize().orbitDismissLayer(searchBack)) {
                OrbitSettingsSearchResults(searchOrbitSettings(query, searchEntries), cardColor) { entry ->
                    focusManager.clearFocus()
                    entry.onClick()
                }
            }
        } else {
        Column(
            modifier =
                Modifier.fillMaxSize()
                    .onGloballyPositioned { pageTop = it.positionInRoot().y }
                    .statusBarsPadding()
                    .verticalScroll(pageScroll)
                    .padding(start = 16.dp, end = 16.dp, top = 8.dp)
                    .navigationBarsPadding()
                    .padding(bottom = OrbitSearchBarClearance),
            verticalArrangement = Arrangement.spacedBy(18.dp),
        ) {
            OrbitPageHeader(stringResource(R.string.orbit_settings), onBack, Modifier.padding(start = 4.dp))

            // Show the weekly and extra allowance together.
            OrbitQuotaCard(orbit = orbit, cardColor = cardColor, onOpenUsage = onOpenUsage)

            // A row names its page only; what a page holds is said on it, and the search finds it.
            @Composable
            fun Nav(
                title: Int,
                icon: String,
                onClick: () -> Unit,
                modifier: Modifier = Modifier,
                trailing: (@Composable () -> Unit)? = null,
                subtitle: String? = null,
            ) = SettingsNavRow(
                modifier = modifier,
                title = stringResource(title),
                subtitle = subtitle,
                icon = lucide(icon),
                searchable = false,
                onClick = onClick,
                trailing = trailing,
            )
            @Composable
            fun Group(title: Int?, icon: String, rows: @Composable androidx.compose.foundation.layout.ColumnScope.() -> Unit) {
                Column {
                    if (title != null) SettingsSectionTitle(text = stringResource(title), icon = lucide(icon))
                    SettingsCard(backgroundColor = cardColor, content = rows)
                }
            }

            // Every page row. "Frequently used" at the top repeats up to five of them; each row also
            // stays in its own group below, so it is where the user knows it.
            val links = listOf(
                OrbitSettingsLink("models", R.string.orbit_models_title, "brain", onOpenModels,
                    trailing = modelProblems?.let { _ -> {
                        Text(
                            text = stringResource(if (modelStatus.broken.isNotEmpty()) R.string.orbit_model_broken_mark
                                else R.string.orbit_model_blind_mark),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.error,
                            maxLines = 1,
                        )
                    } },
                    subtitle = modelProblems),
                OrbitSettingsLink("context", R.string.orbit_context_title, "archive", onOpenContext),
                OrbitSettingsLink("speech", R.string.orbit_speech_card_title, "audio-lines", onOpenSpeech),
                OrbitSettingsLink("notifications", R.string.orbit_notification_settings, "bell", onOpenNotificationSettings),
                OrbitSettingsLink("access", R.string.orbit_access_title, "shield", onOpenToolAccess, trailing = {
                    fullAccess?.let { full ->
                        Text(
                            text = stringResource(orbitAccessLabel(full)),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.primary,
                        )
                    }
                }),
                OrbitSettingsLink("packages", R.string.orbit_packages_title, "package", onOpenPackages),
                OrbitSettingsLink("channels", R.string.orbit_channels_title, "message-circle", onOpenChannels),
                OrbitSettingsLink("connectors", R.string.orbit_connectors_title, "plug", onOpenConnectors),
                OrbitSettingsLink("phone_permissions", R.string.orbit_phone_permissions, "hand", onOpenPhonePermissions),
                OrbitSettingsLink("automation", R.string.orbit_automation_settings_title, "scan-line", onOpenAutomation),
                OrbitSettingsLink("components", R.string.components_title, "boxes", onOpenComponents),
                OrbitSettingsLink("modules", R.string.orbit_modules_title, "puzzle", onOpenModules),
                OrbitSettingsLink("proxy", R.string.orbit_proxy_title, "globe-lock", onOpenProxy),
                OrbitSettingsLink("appearance", R.string.orbit_appearance_title, "paintbrush", onOpenAppearance),
                OrbitSettingsLink("pet", R.string.pet_title, "paw-print", onOpenPet),
                OrbitSettingsLink("text", R.string.orbit_text_settings_title, "type", onOpenText),
                OrbitSettingsLink("language", R.string.language_settings, "languages", onOpenLanguage),
                OrbitSettingsLink("vault", R.string.orbit_vault_row, "key-round", onOpenVault),
                OrbitSettingsLink("import", R.string.orbit_import_row, "download", onOpenImport),
                OrbitSettingsLink("backup", R.string.orbit_backup_title, "database-backup", onOpenBackup),
                OrbitSettingsLink("storage", R.string.storage_title, "hard-drive", onOpenStorage),
                OrbitSettingsLink("help", R.string.nav_help, "life-buoy", onOpenHelp),
                OrbitSettingsLink("about", R.string.nav_about, "info", onOpenAbout),
                OrbitSettingsLink("agreement", R.string.agreement_title, "scroll-text", onOpenAgreement),
                OrbitSettingsLink("prompts", R.string.orbit_prompt_layers, "layers", onOpenPrompts),
            )
            val linkByKey = links.associateBy { it.key }
            val favorites = settings.favoriteSettings.filter { it in linkByKey }.take(OrbitSettings.MAX_FAVORITE_SETTINGS)
            fun rowsOf(vararg keys: String) = keys.map(linkByKey::getValue)
            @Composable
            fun Rows(rows: List<OrbitSettingsLink>, dividerFirst: Boolean = false) {
                rows.forEachIndexed { index, link ->
                    if (index > 0 || dividerFirst) SettingsRowDivider(inset = false)
                    Nav(link.title, link.icon, link.onClick, trailing = link.trailing, subtitle = link.subtitle)
                }
            }
            @Composable
            fun LinkGroup(title: Int, icon: String, rows: List<OrbitSettingsLink>) = Group(title, icon) { Rows(rows) }

            // What the user opens most, right under the allowance; they choose what it holds.
            var editFavorites by rememberSaveable { mutableStateOf(false) }
            Column {
                OrbitFavoritesTitle(onEdit = { editFavorites = true })
                SettingsCard(backgroundColor = cardColor) {
                    if (favorites.isEmpty()) {
                        Text(
                            stringResource(R.string.orbit_favorites_empty),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.padding(horizontal = 8.dp, vertical = 12.dp),
                        )
                    } else {
                        Rows(favorites.map(linkByKey::getValue))
                    }
                }
            }
            if (editFavorites) {
                OrbitFavoritesSheet(
                    links = links,
                    favorites = favorites,
                    onChange = { keys -> scope.launch { preferences.setFavoriteSettings(keys) } },
                    onDismiss = { editFavorites = false },
                )
            }

            LinkGroup(R.string.orbit_section_models, "brain", rowsOf("models", "context"))
            LinkGroup(R.string.orbit_section_messages, "audio-lines", rowsOf("speech", "notifications"))

            // What Orbit can use and reach.
            LinkGroup(R.string.orbit_section_tools, "package", rowsOf("access", "packages", "channels", "connectors"))

            LinkGroup(R.string.orbit_section_device, "smartphone", rowsOf("phone_permissions", "automation", "components", "modules", "proxy"))

            // How Orbit looks and reads.
            LinkGroup(R.string.orbit_section_display, "paintbrush", rowsOf("appearance", "pet", "text", "language"))

            // Locks, passwords and logins, then what Orbit keeps.
            Group(R.string.orbit_section_privacy, "shield-check") {
                // Turning the lock on or off takes the same system check it asks for.
                var pendingLock by remember { mutableStateOf<Boolean?>(null) }
                val lockCheck = rememberOrbitDeviceCheck { ok ->
                    val target = pendingLock
                    pendingLock = null
                    if (ok && target != null) {
                        if (target) com.ai.assistance.operit.features.orbit.OrbitAppLock.markUnlocked()
                        CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate).launch {
                            preferences.setAppLock(target)
                        }
                    }
                }
                val lockTitleOn = stringResource(R.string.orbit_app_lock_turn_on)
                val lockTitleOff = stringResource(R.string.orbit_app_lock_turn_off)
                SettingsSwitchRow(
                    modifier = anchor(SWITCH_APP_LOCK),
                    title = stringResource(R.string.orbit_app_lock),
                    subtitle = stringResource(R.string.orbit_app_lock_desc),
                    checked = settings.appLock,
                    searchable = false,
                    onCheckedChange = { enabled ->
                        if (!com.ai.assistance.operit.features.orbit.OrbitAppLock.deviceSecure(context)) {
                            // With no screen lock left there is nothing to check; turning off is let through.
                            if (enabled) {
                                toast(context, R.string.orbit_app_lock_no_screen_lock)
                            } else {
                                CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate).launch {
                                    preferences.setAppLock(false)
                                }
                            }
                        } else if (pendingLock == null) {
                            pendingLock = enabled
                            lockCheck(if (enabled) lockTitleOn else lockTitleOff)
                        }
                    },
                )
                Rows(rowsOf("vault"), dividerFirst = true)
                val separateLoginsSupported = remember {
                    com.ai.assistance.operit.core.tools.defaultTool.websession.browser.BrowserProfiles.isSupported()
                }
                // Orbit keeps its own logins; only a WebView that cannot keep them apart is worth a row.
                if (!separateLoginsSupported) {
                    SettingsRowDivider(inset = false)
                    SettingsStatusRow(
                        modifier = anchor(SWITCH_SHARED_LOGIN),
                        title = stringResource(R.string.orbit_browser_login),
                        subtitle = stringResource(R.string.orbit_browser_login_shared_desc),
                        status = stringResource(R.string.orbit_browser_login_shared),
                        icon = lucide("link"),
                    )
                }
                // Said once to an Orbit that used the app's logins before they were kept apart.
                if (orbit.browserLoginSplitNotice && separateLoginsSupported) {
                    Column(modifier = Modifier.padding(horizontal = 8.dp, vertical = 4.dp)) {
                        SettingsInfoBanner(
                            text = stringResource(R.string.orbit_browser_login_split_notice),
                            backgroundColor = cardColor,
                        )
                        TextButton(
                            modifier = Modifier.align(Alignment.End),
                            onClick = { scope.launch { preferences.dismissBrowserLoginSplitNotice(orbit.id) } },
                        ) {
                            Text(stringResource(R.string.orbit_browser_login_split_notice_ok))
                        }
                    }
                }
                SettingsRowDivider(inset = false)
                // Signing out of sites is asked first; on a WebView that shares logins it signs the app out too.
                val clearsMainLogins = !separateLoginsSupported
                var askClearLogins by remember { mutableStateOf(false) }
                Nav(R.string.orbit_clear_logins_title, "cookie", { askClearLogins = true }, anchor(ROW_CLEAR_LOGINS))
                if (askClearLogins) {
                    TaskConfirmSheet(
                        icon = "cookie",
                        title = stringResource(R.string.orbit_clear_logins_confirm_title),
                        message =
                            if (clearsMainLogins) stringResource(R.string.orbit_clear_logins_confirm_shared)
                            else stringResource(R.string.orbit_clear_logins_confirm, orbitName(orbit)),
                        confirmText = stringResource(R.string.orbit_clear_logins_ok),
                        dismissText = stringResource(R.string.cancel),
                        destructive = true,
                        onDismiss = { askClearLogins = false },
                        onConfirm = {
                            askClearLogins = false
                            com.ai.assistance.operit.core.tools.defaultTool.websession.browser.BrowserProfiles
                                .clearOrbitLogins(orbit.id) { ok ->
                                    android.os.Handler(android.os.Looper.getMainLooper()).post {
                                        toast(context, if (ok) R.string.orbit_clear_logins_done else R.string.orbit_clear_logins_failed)
                                    }
                                }
                        },
                    )
                }
                Rows(rowsOf("import", "backup", "storage"), dividerFirst = true)
            }

            // Help, the logs to send when something goes wrong, and about.
            Box {
                OrbitLogExportSection(
                    cardColor = cardColor,
                    title = stringResource(R.string.orbit_section_help),
                    icon = lucide("life-buoy"),
                    before = {
                        rowsOf("help").forEach { link ->
                            Nav(link.title, link.icon, link.onClick)
                            SettingsRowDivider(inset = false)
                        }
                    },
                    after = {
                        Rows(rowsOf("about", "agreement"), dividerFirst = true)
                    },
                    // Each export is found at its own row.
                    appLogModifier = anchor(ROW_LOGS),
                    toolErrorsModifier = anchor(ROW_TOOL_ERRORS),
                )
            }

            Group(R.string.orbit_section_developer, "code-xml") {
                // What Orbit reads before each reply; open to everyone, it sits with the inner workings.
                rowsOf("prompts").forEach { link ->
                    Nav(link.title, link.icon, link.onClick)
                    SettingsRowDivider(inset = false)
                }
                SettingsSwitchRow(
                    modifier = anchor(SWITCH_DEVELOPER),
                    title = stringResource(R.string.orbit_developer_switch),
                    subtitle = stringResource(R.string.orbit_developer_switch_desc),
                    checked = settings.developerMode,
                    searchable = false,
                    onCheckedChange = { enabled -> scope.launch { preferences.setDeveloperMode(enabled) } },
                )
                if (settings.developerMode) {
                    SettingsRowDivider(inset = false)
                    Nav(R.string.orbit_tools_row, "shield-check", onOpenToolPermissions)
                    SettingsRowDivider(inset = false)
                    OrbitHeapSnapshotRow(modifier = anchor(ROW_HEAP_SNAPSHOT))
                }
            }

            Group(null, "") {
                SettingsNavRow(
                    title = stringResource(R.string.orbit_pause, orbitName(orbit)),
                    subtitle = stringResource(R.string.orbit_pause_desc),
                    icon = lucide("pause"),
                    searchable = false,
                    onClick = {
                        onPause()
                        // Closing the sheet cancels its scope, so pausing runs outside it.
                        CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate).launch {
                            OrbitCompanion.pause(context)
                        }
                    },
                )
            }
        }
        }

        OrbitSettingsSearchBar(
            query = query,
            onQueryChange = { query = it },
            onClear = {
                query = ""
                focusManager.clearFocus()
            },
            onDone = { focusManager.clearFocus() },
            modifier = Modifier.align(Alignment.BottomCenter),
        )
    }
}

private const val SWITCH_SHARED_LOGIN = "shared_login"
private const val SWITCH_DEVELOPER = "developer"
private const val SWITCH_APP_LOCK = "app_lock"
private const val ROW_CLEAR_LOGINS = "clear_logins"
private const val ROW_LOGS = "logs"
private const val ROW_TOOL_ERRORS = "tool_errors"
private const val ROW_HEAP_SNAPSHOT = "heap_snapshot"

/** The rows of Orbit's settings page for its search (same names and notes as shown): pages, and switches on it. */
@Composable
private fun orbitSettingsEntries(
    developerMode: Boolean,
    onShowSwitch: (String) -> Unit,
    onOpenModels: () -> Unit,
    onOpenContext: () -> Unit,
    onOpenNotificationSettings: () -> Unit,
    onOpenAppearance: () -> Unit,
    onOpenPet: () -> Unit,
    onOpenText: () -> Unit,
    onOpenSpeech: () -> Unit,
    onOpenPhonePermissions: () -> Unit,
    onOpenChannels: () -> Unit,
    onOpenConnectors: () -> Unit,
    onOpenAutomation: () -> Unit,
    onOpenBackup: () -> Unit,
    onOpenPrompts: () -> Unit,
    onOpenPackages: () -> Unit,
    onOpenToolAccess: () -> Unit,
    onOpenVault: () -> Unit,
    onOpenTotp: () -> Unit,
    onOpenImport: () -> Unit,
    onOpenToolPermissions: () -> Unit,
    onOpenAbout: () -> Unit,
    onOpenLanguage: () -> Unit,
    onOpenStorage: () -> Unit,
    onOpenComponents: () -> Unit,
    onOpenMcp: () -> Unit,
    onOpenHelp: () -> Unit,
    onOpenAgreement: () -> Unit,
    onOpenModules: () -> Unit = {},
    onOpenProxy: () -> Unit = {},
): List<OrbitSettingsEntry> {
    val models = stringResource(R.string.orbit_section_models)
    val messages = stringResource(R.string.orbit_section_messages)
    val display = stringResource(R.string.orbit_section_display)
    val device = stringResource(R.string.orbit_section_device)
    val tools = stringResource(R.string.orbit_section_tools)
    val privacy = stringResource(R.string.orbit_section_privacy)
    val help = stringResource(R.string.orbit_section_help)
    val developer = stringResource(R.string.orbit_section_developer)
    val permissionLevel by com.ai.assistance.operit.data.preferences.androidPermissionPreferences.preferredPermissionLevelFlow
        .collectAsState(initial = null)
    val rootChosen = permissionLevel == com.ai.assistance.operit.core.tools.system.AndroidPermissionLevel.ROOT
    @Composable
    fun entry(title: Int, subtitle: Int, icon: String, section: String, onClick: () -> Unit) =
        OrbitSettingsEntry(stringResource(title), stringResource(subtitle), lucide(icon), section, onClick)
    return buildList {
        add(entry(R.string.orbit_models_title, R.string.orbit_models_entry_note, "brain", models, onOpenModels))
        add(entry(R.string.orbit_context_title, R.string.orbit_context_row, "archive", models, onOpenContext))
        add(entry(R.string.orbit_appearance_title, R.string.orbit_appearance_note, "paintbrush", display, onOpenAppearance))
        add(entry(R.string.pet_title, R.string.orbit_pet_row, "paw-print", display, onOpenPet))
        add(entry(R.string.orbit_text_settings_title, R.string.orbit_text_settings_row, "type", display, onOpenText))
        add(entry(R.string.language_settings, R.string.orbit_language_row, "languages", display, onOpenLanguage))
        add(entry(R.string.orbit_notification_settings, R.string.orbit_phone_notify_note, "bell", messages, onOpenNotificationSettings))
        add(entry(R.string.orbit_speech_card_title, R.string.orbit_speech_row, "audio-lines", messages, onOpenSpeech))
        add(entry(R.string.orbit_channels_title, R.string.orbit_channels_row, "message-circle", tools, onOpenChannels))
        add(entry(R.string.orbit_connectors_title, R.string.orbit_connectors_row, "plug", tools, onOpenConnectors))
        add(entry(R.string.orbit_phone_permissions, R.string.orbit_phone_permissions_row, "hand", device, onOpenPhonePermissions))
        add(entry(R.string.orbit_automation_settings_title, R.string.orbit_automation_settings_row, "scan-line", device, onOpenAutomation))
        add(entry(R.string.components_title, R.string.orbit_components_row, "boxes", device, onOpenComponents))
        add(entry(R.string.orbit_modules_title, R.string.orbit_modules_row, "puzzle", device, onOpenModules))
        add(entry(R.string.orbit_proxy_title, R.string.orbit_proxy_row, "globe-lock", device, onOpenProxy))
        add(entry(R.string.orbit_access_title, R.string.orbit_access_row_desc, "shield", tools, onOpenToolAccess))
        add(entry(R.string.orbit_packages_title, R.string.orbit_packages_row_desc, "package", tools, onOpenPackages))
        add(entry(R.string.orbit_mcp_config_title, R.string.orbit_mcp_config_row, "server-cog", tools, onOpenMcp))
        add(entry(R.string.orbit_vault_row, R.string.orbit_vault_row_desc, "key-round", privacy, onOpenVault))
        add(entry(R.string.orbit_totp_title, R.string.orbit_totp_row_desc, "rectangle-ellipsis", privacy, onOpenTotp))
        add(entry(R.string.orbit_import_row, R.string.orbit_import_row_desc, "download", privacy, onOpenImport))
        add(entry(R.string.orbit_backup_title, R.string.orbit_backup_row, "database-backup", privacy, onOpenBackup))
        add(entry(R.string.storage_title, R.string.orbit_storage_row, "hard-drive", privacy, onOpenStorage))
        add(entry(R.string.orbit_prompt_layers, R.string.orbit_prompt_layers_desc, "layers", developer, onOpenPrompts))
        add(entry(R.string.nav_about, R.string.orbit_about_row, "info", help, onOpenAbout))
        add(entry(R.string.nav_help, R.string.orbit_help_row, "life-buoy", help, onOpenHelp))
        add(entry(R.string.agreement_title, R.string.orbit_agreement_row, "scroll-text", help, onOpenAgreement))
        add(entry(R.string.orbit_clear_logins_title, R.string.orbit_clear_logins_desc_own, "cookie", privacy) { onShowSwitch(ROW_CLEAR_LOGINS) })
        add(entry(R.string.orbit_web_wait_title, R.string.orbit_web_wait_desc, "timer", device, onOpenAutomation))
        add(entry(R.string.keep_screen_on, R.string.keep_screen_on_description, "monitor-smartphone", device, onOpenAutomation))
        // Found, these open their page at the very row.
        val keepAlive = stringResource(R.string.orbit_phone_keep_alive)
        add(entry(R.string.orbit_phone_keep_alive, R.string.orbit_phone_keep_alive_note, "battery-charging", device) {
            com.ai.assistance.operit.ui.features.settings.components.SettingsSearchFocus.request(keepAlive)
            onOpenPhonePermissions()
        })
        // The Root row shows only while Root is the chosen permission level.
        if (rootChosen) {
            val rootMode = stringResource(R.string.root_execution_mode_title)
            add(entry(R.string.root_execution_mode_title, R.string.root_execution_mode_description, "terminal", device) {
                com.ai.assistance.operit.ui.features.settings.components.SettingsSearchFocus.request(rootMode)
                onOpenAutomation()
            })
        }
        // Switches on the page itself: found, they are shown where they are.
        add(entry(R.string.orbit_log_export_app, R.string.orbit_log_export_app_desc, "scroll-text", help) { onShowSwitch(ROW_LOGS) })
        add(entry(R.string.orbit_log_export_tool_errors, R.string.orbit_log_export_tool_errors_desc, "file-warning", help) { onShowSwitch(ROW_TOOL_ERRORS) })
        add(entry(R.string.orbit_app_lock, R.string.orbit_app_lock_desc, "fingerprint", privacy) { onShowSwitch(SWITCH_APP_LOCK) })
        // The login row is on the page only while logins are shared with the app.
        if (!com.ai.assistance.operit.core.tools.defaultTool.websession.browser.BrowserProfiles.isSupported()) {
            add(entry(R.string.orbit_browser_login, R.string.orbit_browser_login_shared_desc, "link", privacy) {
                onShowSwitch(SWITCH_SHARED_LOGIN)
            })
        }
        add(entry(R.string.orbit_developer_switch, R.string.orbit_developer_switch_desc, "code-xml", developer) { onShowSwitch(SWITCH_DEVELOPER) })
        if (developerMode) {
            add(entry(R.string.orbit_tools_row, R.string.orbit_tools_row_desc, "shield-check", developer, onOpenToolPermissions))
            add(entry(R.string.orbit_heap_snapshot_row, R.string.orbit_heap_snapshot_row_desc, "cpu", developer) { onShowSwitch(ROW_HEAP_SNAPSHOT) })
        }
    }
}

/** The page while every Orbit is paused: what Orbit is, the user's Orbits, and how to start one. */
@Composable
private fun OrbitHome(
    settings: OrbitSettings,
    hasBackgroundImage: Boolean,
    /** True while a page covers the list: the app menu stays shut and names are read again after. */
    covered: Boolean,
    onManageRoleCards: () -> Unit,
    onOpenSetup: () -> Unit,
) {
    val context = LocalContext.current
    val resources = LocalResources.current
    val scope = rememberCoroutineScope()
    // The chat page puts its buttons in the top bar; this list has none.
    val setTopBarActions = com.ai.assistance.operit.ui.main.LocalTopBarActions.current
    LaunchedEffect(Unit) { setTopBarActions {} }
    val cardManager = remember { CharacterCardManager.getInstance(context) }
    val cardIds by cardManager.characterCardListFlow.collectAsState(initial = emptyList())
    val cards by
        // Read again when the role card page closes, since a card renamed there keeps its id.
        produceState(initialValue = emptyList<CharacterCard>(), cardIds, covered) {
            if (covered) return@produceState
            value = withContext(Dispatchers.Default) { cardManager.getAllCharacterCards() }
        }
    val cardColor = settingsCardColor(hasBackgroundImage)
    var pendingDelete by remember { mutableStateOf<OrbitProfile?>(null) }
    var starting by remember { mutableStateOf(false) }
    var removingId by remember { mutableStateOf<String?>(null) }
    val openDrawer = com.ai.assistance.operit.ui.main.LocalOpenAppDrawer.current
    // Only this list opens the app's menu inside Orbit; the tablet sidebar closes as soon as it goes
    // or a page covers it, so nothing in the menu can be tapped next to that page.
    val reportHome = com.ai.assistance.operit.ui.main.LocalOrbitHomeShown.current
    DisposableEffect(reportHome, covered) {
        if (covered) onDispose { } else {
            reportHome(true)
            onDispose { reportHome(false) }
        }
    }

    fun start(action: suspend () -> Unit) {
        if (starting) return
        starting = true
        scope.launch {
            try {
                action()
            } catch (e: kotlinx.coroutines.CancellationException) {
                // Starting an Orbit swaps this list for its chat, which cancels this scope. That is success.
                throw e
            } catch (e: Exception) {
                AppLogger.e(TAG, "Could not start Orbit", e)
                toast(context, R.string.orbit_open_chat_failed)
            }
            starting = false
        }
    }

    Column(
        modifier =
            Modifier.fillMaxSize()
                .statusBarsPadding()
                .verticalScroll(rememberScrollState())
                .centeredMaxWidth(ORBIT_FORM_MAX_WIDTH)
                .padding(horizontal = 16.dp, vertical = 12.dp),
        verticalArrangement = Arrangement.spacedBy(20.dp),
    ) {
        OrbitCircleButton(
            icon = orbitIcon("equal"),
            contentDescription = stringResource(R.string.menu),
            onClick = openDrawer,
        )
        OrbitHeroCard(cardColor = cardColor)

        if (settings.orbits.isEmpty()) {
            SettingsCard(backgroundColor = cardColor) {
                SettingsNavRow(
                    title = stringResource(R.string.orbit_setup_entry),
                    subtitle = stringResource(R.string.orbit_setup_entry_note),
                    icon = lucide("key-round"),
                    searchable = false,
                    onClick = onOpenSetup,
                )
            }
        }

        if (settings.orbits.isNotEmpty()) {
            Column {
                SettingsSectionTitle(
                    text = stringResource(R.string.orbit_section_my_orbits),
                    icon = lucide("orbit"),
                )
                SettingsCard(backgroundColor = cardColor) {
                    settings.orbits.sortedByDescending { it.createdAt }.forEachIndexed { index, orbit ->
                        if (index > 0) SettingsRowDivider()
                        val card = cards.firstOrNull { it.id == orbit.sourceRoleCardId }
                        OrbitRow(
                            orbit = orbit,
                            // New Orbits run under the default card; only older ones made from a role show it.
                            roleName = card?.name?.takeIf { orbit.sourceRoleCardId != CharacterCardManager.DEFAULT_CHARACTER_CARD_ID },
                            enabled = !starting && removingId == null,
                            removing = removingId == orbit.id,
                            onResume = { start { OrbitCompanion.resume(context, orbit.id) } },
                            onDelete = { pendingDelete = orbit },
                        )
                    }
                }
                Spacer(modifier = Modifier.height(10.dp))
                SettingsInfoBanner(
                    text = stringResource(R.string.orbit_paused_hint),
                    backgroundColor = cardColor,
                )
            }
        }

        SettingsCard(backgroundColor = cardColor) {
            SettingsNavRow(
                title = stringResource(R.string.orbit_manage_role_cards),
                subtitle = stringResource(R.string.orbit_manage_role_cards_desc),
                icon = lucide("square-user"),
                searchable = false,
                onClick = onManageRoleCards,
            )
        }

        // There is one Orbit: a new one can be made only when there is none.
        if (settings.orbits.isEmpty()) Button(
            enabled = !starting && removingId == null,
            // Starts with the main app's models and greets the user, like the setup page does.
            // Without a model that can answer, the quick setup opens instead of an Orbit that cannot talk.
            onClick = {
                start {
                    if (com.ai.assistance.operit.features.orbit.OrbitSetup.existing(context) == null) onOpenSetup()
                    else com.ai.assistance.operit.features.orbit.OrbitSetup.startWithExisting(context)
                }
            },
            modifier = Modifier.fillMaxWidth().heightIn(min = 52.dp),
        ) {
            if (starting) {
                CircularProgressIndicator(
                    modifier = Modifier.size(18.dp),
                    strokeWidth = 2.dp,
                    color = MaterialTheme.colorScheme.onPrimary,
                )
            } else {
                Icon(imageVector = lucide("orbit"), contentDescription = null, modifier = Modifier.size(20.dp))
            }
            Spacer(modifier = Modifier.width(8.dp))
            Text(stringResource(R.string.orbit_create))
        }
        Spacer(modifier = Modifier.height(8.dp))
    }

    pendingDelete?.let { orbit ->
        OrbitDeleteDialog(
            orbit = orbit,
            onDismiss = { pendingDelete = null },
            onConfirm = {
                if (removingId == null) {
                    pendingDelete = null
                    removingId = orbit.id
                    scope.launch {
                        try {
                            OrbitCompanion.remove(context, orbit.id)
                        } catch (e: kotlinx.coroutines.CancellationException) {
                            throw e
                        } catch (e: Exception) {
                            AppLogger.e(TAG, "Orbit deletion did not finish", e)
                            toast(context, R.string.orbit_delete_incomplete)
                        } finally {
                            removingId = null
                        }
                    }
                }
            },
        )
    }
}

@Composable
private fun OrbitRow(
    orbit: OrbitProfile,
    roleName: String?,
    enabled: Boolean,
    removing: Boolean,
    onResume: () -> Unit,
    onDelete: () -> Unit,
) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        OrbitAvatar(orbit = orbit, size = 44)
        Spacer(modifier = Modifier.width(12.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = orbit.name.ifBlank { stringResource(R.string.nav_orbit) },
                style = MaterialTheme.typography.titleMedium,
                fontWeight = FontWeight.SemiBold,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
            // The role card only seeded this Orbit; once it is deleted there is nothing to show.
            if (orbit.deleting) {
                Text(
                    stringResource(if (removing) R.string.orbit_deleting else R.string.orbit_delete_incomplete),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            } else if (roleName != null) {
                Text(
                    text = stringResource(R.string.orbit_role_label, roleName),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
        }
        IconButton(enabled = enabled, onClick = onDelete) {
            Icon(
                imageVector = lucide("trash-2"),
                contentDescription = stringResource(R.string.orbit_delete),
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
        FilledTonalButton(enabled = enabled, onClick = if (orbit.deleting) onDelete else onResume) {
            if (removing) CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
            else Text(stringResource(if (orbit.deleting) R.string.orbit_retry_delete else R.string.orbit_resume))
        }
    }
}

@Composable
private fun lastRunText(settings: OrbitSettings): String {
    val outcome = settings.lastRunOutcome ?: return stringResource(R.string.orbit_last_run_never)
    val time =
        DateUtils.getRelativeTimeSpanString(
            settings.lastRunAt,
            System.currentTimeMillis(),
            DateUtils.MINUTE_IN_MILLIS,
        ).toString()
    return when (outcome) {
        OrbitRunOutcome.SPOKE -> stringResource(R.string.orbit_last_run_spoke, time)
        OrbitRunOutcome.SILENT -> stringResource(R.string.orbit_last_run_silent, time)
        OrbitRunOutcome.FAILED -> stringResource(R.string.orbit_last_run_failed, time, settings.lastRunDetail)
    }
}

@Composable
private fun OrbitHeroCard(cardColor: Color) {
    SettingsCard(backgroundColor = cardColor, contentPadding = PaddingValues(18.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            SettingsIconBadge(
                icon = lucide("orbit"),
                size = 56,
                containerColor = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.05f),
                contentColor = MaterialTheme.colorScheme.onSurface,
            )
            Spacer(modifier = Modifier.width(16.dp))
            Column {
                Text(
                    text = stringResource(R.string.nav_orbit),
                    style = MaterialTheme.typography.headlineMedium,
                    fontWeight = FontWeight.Bold,
                )
                Text(
                    text = stringResource(R.string.orbit_tagline),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
        }
        HorizontalDivider(
            modifier = Modifier.padding(vertical = 16.dp),
            color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f),
        )
        Text(text = stringResource(R.string.orbit_intro), style = MaterialTheme.typography.bodyLarge)
        Spacer(modifier = Modifier.height(14.dp))
        val pillars =
            listOf(
                Triple("contact-round", R.string.orbit_pillar_role_title, R.string.orbit_pillar_role_desc),
                Triple("brain", R.string.orbit_pillar_memory_title, R.string.orbit_pillar_memory_desc),
                Triple("heart-handshake", R.string.orbit_pillar_proactive_title, R.string.orbit_pillar_proactive_desc),
                Triple("calendar-clock", R.string.orbit_pillar_task_title, R.string.orbit_pillar_task_desc),
            )
        BoxWithConstraints {
            // Two columns fit a six-character title from about 260dp; narrower screens stack them.
            val columns = if (maxWidth < 260.dp) 1 else 2
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                pillars.chunked(columns).forEach { rowPillars ->
                    Row(
                        modifier = Modifier.fillMaxWidth().height(IntrinsicSize.Min),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        rowPillars.forEach { (icon, title, description) ->
                            PillarTile(
                                icon = lucide(icon),
                                title = stringResource(title),
                                description = stringResource(description),
                                modifier = Modifier.weight(1f).fillMaxHeight(),
                            )
                        }
                    }
                }
            }
        }
    }
}

@Composable
private fun PillarTile(icon: ImageVector, title: String, description: String, modifier: Modifier = Modifier) {
    Column(
        modifier =
            modifier.clip(RoundedCornerShape(18.dp))
                .background(MaterialTheme.colorScheme.onSurface.copy(alpha = 0.05f))
                .padding(14.dp),
    ) {
        Icon(
            imageVector = icon,
            contentDescription = null,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.size(22.dp),
        )
        Spacer(modifier = Modifier.height(10.dp))
        Text(text = title, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
        Spacer(modifier = Modifier.height(4.dp))
        Text(
            text = description,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/** The chat each Orbit last had ready, so opening it again need not wait on a spinner. */
private object OrbitReadyChats {
    private val chats = java.util.concurrent.ConcurrentHashMap<String, String>()
    fun get(orbitId: String): String? = chats[orbitId]
    fun put(orbitId: String, chatId: String?) {
        if (chatId == null) chats.remove(orbitId) else chats[orbitId] = chatId
    }
}

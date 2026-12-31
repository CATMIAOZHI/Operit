package com.ai.assistance.operit.ui.features.orbit

import android.text.format.DateUtils
import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithCache
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.focus.focusProperties
import androidx.compose.ui.focus.onFocusChanged
import androidx.compose.foundation.focusGroup
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.layout.layout
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.LinkAnnotation
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextLinkStyles
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withLink
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.isSpecified
import androidx.compose.ui.unit.sp
import com.ai.assistance.operit.R
import com.ai.assistance.operit.api.chat.ChatRuntimeHolder
import com.ai.assistance.operit.api.chat.ChatRuntimeSlot
import com.ai.assistance.operit.data.model.OrbitArtifactVersionEntity
import com.ai.assistance.operit.data.model.OrbitGoalEntity
import com.ai.assistance.operit.data.model.OrbitTaskEntity
import com.ai.assistance.operit.data.preferences.OrbitPreferences
import com.ai.assistance.operit.data.preferences.OrbitProfile
import com.ai.assistance.operit.features.orbit.OrbitArtifactRepository
import com.ai.assistance.operit.features.orbit.OrbitBoardRepository
import com.ai.assistance.operit.features.orbit.OrbitBoardRepository.Board
import com.ai.assistance.operit.features.orbit.OrbitFeedGenerator
import com.ai.assistance.operit.features.orbit.OrbitFiles
import com.ai.assistance.operit.features.orbit.OrbitRoutines
import com.ai.assistance.operit.features.orbit.OrbitGoalRepository
import com.ai.assistance.operit.features.orbit.OrbitTaskRepository
import com.ai.assistance.operit.features.orbit.OrbitUploads
import com.ai.assistance.operit.util.AppLogger
import java.text.DateFormat
import java.util.Date
import java.util.UUID
import kotlin.math.abs
import kotlin.math.roundToInt
import kotlin.math.sign
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.withLock

private const val TABS_TAG = "OrbitTabs"

/** The five tabs at the bottom of the Orbit page, like Muse. */
internal enum class OrbitTab(val icon: String, val label: Int) {
    CHAT("message-circle", R.string.orbit_tab_chat),
    FEED("newspaper", R.string.orbit_tab_feed),
    IDEAS("lightbulb", R.string.orbit_tab_ideas),
    GOALS("square-check-big", R.string.orbit_tab_goals),
    BUILDS("shapes", R.string.orbit_tab_builds),
}

/**
 * The tab bar's height shrinks by however much of it the keyboard covers, read in the layout
 * step each frame of the keyboard's own animation. So the bar leaves and comes back exactly as
 * fast as the keyboard moves, with no wait for the keyboard to finish, and no recomposition.
 */
internal fun Modifier.tuckUnderKeyboard(ime: WindowInsets): Modifier = clipToBounds().layout { measurable, constraints ->
    val placeable = measurable.measure(constraints.copy(minHeight = 0))
    val height = (placeable.height - ime.getBottom(this)).coerceAtLeast(0)
    layout(placeable.width, height) { placeable.place(0, 0) }
}

/** Muse's floating pill of five icons; the selected one sits on a soft grey pill. */
@Composable
internal fun OrbitBottomBar(selected: OrbitTab, onSelect: (OrbitTab) -> Unit, modifier: Modifier = Modifier) {
    Box(
        modifier.fillMaxWidth().background(MaterialTheme.colorScheme.background)
            .padding(start = 16.dp, end = 16.dp, top = 4.dp, bottom = 10.dp)
    ) {
        Surface(
            shape = RoundedCornerShape(50),
            color = MaterialTheme.colorScheme.surface,
            border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f)),
            shadowElevation = 3.dp,
            // On a tablet the five icons stay a phone-sized pill in the middle.
            modifier = Modifier.align(Alignment.TopCenter).widthIn(max = 480.dp).fillMaxWidth(),
        ) {
            Row(Modifier.padding(6.dp)) {
                OrbitTab.entries.forEach { tab ->
                    val isSelected = tab == selected
                    val label = stringResource(tab.label)
                    Box(
                        contentAlignment = Alignment.Center,
                        modifier = Modifier.weight(1f).height(48.dp).clip(RoundedCornerShape(50))
                            .background(
                                if (isSelected) MaterialTheme.colorScheme.onSurface.copy(alpha = 0.07f) else Color.Transparent
                            )
                            .clickable(role = Role.Tab) { onSelect(tab) }
                            .semantics {
                                contentDescription = label
                                this.selected = isSelected
                            },
                    ) {
                        Icon(
                            orbitIcon(tab.icon), contentDescription = null,
                            tint = if (isSelected) MaterialTheme.colorScheme.onSurface else MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.size(24.dp),
                        )
                    }
                }
            }
        }
    }
}

/** Sends [text] into the Orbit chat as the user, the same as typing it. */
/**
 * Sends [text] alone to Orbit's main chat. What the user has in the input box (words, files, the
 * message they reply to) stays there for their own next message. False when Orbit could not take
 * it, for example while it is still answering.
 */
internal fun sendToOrbit(context: android.content.Context, orbit: OrbitProfile, text: String): Boolean =
    ChatRuntimeHolder.getInstance(context.applicationContext).getCore(ChatRuntimeSlot.MAIN)
        .trySendUserMessageToExistingChat(
            chatId = orbit.chatId, messageText = text,
            turnOptions = com.ai.assistance.operit.data.model.ChatTurnOptions(useComposerReply = false),
        )

/**
 * Per Orbit chat: what the user had typed before a button added its prompt, and the full text
 * that left in the box. A second tap swaps only the prompt; the user's own words stay.
 */
private val lastOrbitDraft = java.util.concurrent.ConcurrentHashMap<String, Pair<String, String>>()

/**
 * Puts [text] in the input box of Orbit's main chat without sending it; the user finishes it
 * and decides whether to send. Something the user typed there stays, with the text after it. A blank
 * [text] only takes back an earlier prompt that is still there untouched.
 */
internal fun draftToOrbit(context: android.content.Context, orbit: OrbitProfile, text: String) {
    val core = ChatRuntimeHolder.getInstance(context.applicationContext).getCore(ChatRuntimeSlot.MAIN)
    val current = core.draftForChat(orbit.chatId)
    val last = lastOrbitDraft[orbit.chatId]
    if (text.isBlank()) {
        if (last != null && current == last.second) core.setDraftForChat(orbit.chatId, last.first)
        lastOrbitDraft.remove(orbit.chatId)
        return
    }
    // Untouched since the last tap: keep what the user had typed before it, drop the old prompt.
    val own = if (last != null && current == last.second) last.first else current.trimEnd()
    val draft = if (own.isBlank()) text else own + "\n\n" + text
    lastOrbitDraft[orbit.chatId] = own to draft
    core.setDraftForChat(orbit.chatId, draft)
}

/** Loaded data stays with the tab host; visiting a tab starts only its own observations. */
private class OrbitTabData(context: android.content.Context, orbitId: String, private val scope: CoroutineScope) {
    val feedRepository by lazy { OrbitBoardRepository(context, orbitId, Board.FEED) }
    val ideasRepository by lazy { OrbitBoardRepository(context, orbitId, Board.IDEAS) }
    val trackingRepository by lazy { OrbitBoardRepository(context, orbitId, Board.TRACKING) }
    val notesRepository by lazy { OrbitBoardRepository(context, orbitId, Board.GOAL_NOTES) }
    val dao by lazy { OrbitTaskRepository(context).dao }
    private fun <T> Flow<List<T>?>.retained() =
        // Keeps the last list for a quick return, but stops watching the database while no tab shows it.
        catch { emit(emptyList()) }.stateIn(scope, SharingStarted.WhileSubscribed(5_000), null)

    val posts by lazy { feedRepository.observe().retained() }
    val ideas by lazy { ideasRepository.observe().retained() }
    val goals by lazy { dao.observeGoals(orbitId).retained() }
    val tasks by lazy { dao.observeTasks(orbitId).retained() }
    val tracking by lazy { trackingRepository.observe().retained() }
    val goalNotes by lazy { notesRepository.observe().retained() }
    val versions by lazy { dao.observeArtifacts(orbitId).retained() }

    var brief: String? = null
    var madeFiles: Result<List<OrbitFiles.Entry>>? = null
    var pins: List<String> = emptyList()
    var uploads: Result<List<OrbitUploads.Upload>>? = null
    var artifactText: Pair<String, Result<String>>? = null
    // The system files tab: the last folder read, and the list's place in each folder, kept for a quick return.
    var systemRows: Pair<String, Result<List<SystemEntry>>>? = null
    val folderPlaces = mutableMapOf<String, Pair<Int, Int>>()
}

/**
 * One of the Feed, Ideas, Goals and Builds pages. It is opaque because the chat stays underneath,
 * so going back to Chat never reloads it.
 */
@Composable
internal fun OrbitTabPage(
    orbit: OrbitProfile,
    tab: OrbitTab,
    /** Fills Orbit's main chat input with a prompt and shows the chat; nothing is sent. */
    onDraft: (String) -> Unit,
    /** Quotes something above Orbit's main chat input box, like a reply, and shows the chat. */
    onQuote: (com.ai.assistance.operit.data.model.ChatMessage) -> Unit = {},
    /** Puts some of Orbit's own files in its main chat input box, in place, and shows the chat. */
    onQuoteFiles: (List<java.io.File>) -> Unit = {},
    filesVersion: Int = 0,
    onOpenFile: (String) -> Unit = {},
    /**
     * False while the chat tab is shown. The page then keeps only Orbit's header alive, unplaced,
     * so the picture (a pet's animation especially) is not loaded again on every tab switch.
     */
    visible: Boolean = true,
    openRoot: Boolean = false,
    itemId: String? = null,
    onRootShown: () -> Unit = {},
    /**
     * The back swipe's look for the page under the header. The header itself stays put, in the
     * same place as the chat's, so only one picture of Orbit ever shows.
     */
    contentLayer: Modifier = Modifier,
    /** Opens the record of a piece of work over the tabs; a task's run going on now uses it. */
    onOpenProcess: ((OrbitProcess) -> Unit)? = null,
) {
    val context = LocalContext.current
    val data = key(orbit.id) {
        val scope = rememberCoroutineScope()
        remember { OrbitTabData(context.applicationContext, orbit.id, scope) }
    }
    val pageState = rememberSaveableStateHolder()
    var openTaskId by rememberSaveable(orbit.id) { mutableStateOf<String?>(null) }
    if (openRoot) androidx.compose.runtime.SideEffect {
        openTaskId = null
        onRootShown()
    }
    // Keeps the task on screen while its page slides away.
    var shownTaskId by remember(orbit.id) { mutableStateOf(openTaskId) }
    LaunchedEffect(openTaskId) { openTaskId?.let { shownTaskId = it } }
    // Leaving for the chat closes an open task, as leaving the tab always did.
    LaunchedEffect(visible) { if (!visible) openTaskId = null }
    // So does moving to another tab: a task stays with the tab it was opened from.
    var taskTab by rememberSaveable(orbit.id) { mutableStateOf(tab.name) }
    LaunchedEffect(tab) {
        if (taskTab != tab.name) {
            taskTab = tab.name
            openTaskId = null
        }
    }
    val header = LocalOrbitTabHeader.current
    // A page's button for the header's top right; the page sets it while it is shown.
    var headerAction by remember(orbit.id) { mutableStateOf<(@Composable () -> Unit)?>(null) }
    val setHeaderAction = remember(orbit.id) { { action: (@Composable () -> Unit)? -> headerAction = action } }
    val density = LocalDensity.current
    // Measured after the first frame; the guess is the header's usual size so nothing jumps.
    val statusBarTop = WindowInsets.statusBars.asPaddingValues().calculateTopPadding()
    var headerHeight by remember { mutableStateOf(statusBarTop + 120.dp) }
    Box(Modifier.fillMaxSize().then(if (visible) Modifier else Modifier.orbitKeptUnplaced())) {
        if (visible) {
            Surface(Modifier.fillMaxSize().then(contentLayer), color = MaterialTheme.colorScheme.background) {
                // A task page over the tab hides the tab from screen readers.
                Box(Modifier.fillMaxSize().then(if (openTaskId != null) Modifier.clearAndSetSemantics { } else Modifier)) {
                    CompositionLocalProvider(
                        LocalOrbitTabHeaderHeight provides if (header != null) headerHeight else null,
                        LocalOrbitTabHeaderAction provides if (header != null) setHeaderAction else null,
                    ) {
                        pageState.SaveableStateProvider("${orbit.id}:${tab.name}") {
                            when (tab) {
                                OrbitTab.CHAT -> Unit
                                OrbitTab.FEED -> OrbitFeedPage(orbit, data, onDraft, onQuote, openRoot, itemId)
                                OrbitTab.IDEAS -> OrbitIdeasPage(orbit, data, onDraft, onQuote, openRoot, itemId)
                                OrbitTab.GOALS -> OrbitGoalsPage(orbit, data, onOpenTask = { openTaskId = it },
                                    onDraft = onDraft, openRoot = openRoot, itemId = itemId)
                                OrbitTab.BUILDS -> OrbitBuildsPage(orbit, data, filesVersion, onOpenTask = { openTaskId = it }, onOpenFile = onOpenFile,
                                    onDraft = onDraft, onQuoteFiles = onQuoteFiles, openRoot = openRoot, place = itemId)
                            }
                        }
                    }
                }
            }
        }
        // One header for every tab, over each page's list and the pages it pushes, under a task.
        if (header != null) {
            Box(Modifier.fillMaxWidth().onSizeChanged { headerHeight = with(density) { it.height.toDp() } }) {
                header(headerAction.takeIf { visible && tab == OrbitTab.BUILDS })
            }
        }
        OrbitCoverPage(visible = visible && openTaskId != null, onDismiss = { openTaskId = null }) {
            (openTaskId ?: shownTaskId)?.let { taskId ->
                key(taskId) {
                    OrbitTasksPage(orbit.id, onBack = { openTaskId = null }, initialTaskId = taskId,
                        onDraft = { text -> openTaskId = null; onDraft(text) }, onOpenProcess = onOpenProcess)
                }
            }
        }
    }
}

/** Keeps the content composed (its state and loaded pictures) without placing, drawing or touching it. */
private fun Modifier.orbitKeptUnplaced(): Modifier = layout { measurable, constraints ->
    measurable.measure(constraints)
    layout(0, 0) { }
}

/**
 * Orbit's header (menu, picture and name) for the tab pages. [OrbitTabPage] draws one for every
 * tab, fixed on top in the same place as in the chat, so the picture never moves or reloads when
 * the user switches tabs.
 */
internal val LocalOrbitTabHeader = compositionLocalOf<(@Composable ((@Composable () -> Unit)?) -> Unit)?> { null }

/** The height of the shared tab header, for a page's top padding; null when no header is shown. */
private val LocalOrbitTabHeaderHeight = compositionLocalOf<Dp?> { null }

/** Puts a page's button at the header's top right (null takes it away); null when no header is shown. */
private val LocalOrbitTabHeaderAction = compositionLocalOf<(((@Composable () -> Unit)?) -> Unit)?> { null }

/**
 * The page frame: Orbit's fixed header, a large title and an optional action on the right. [info]
 * adds a small ⓘ beside the title that says what the page is for. Without a [title] the page
 * starts right under the header with its own first item.
 */
@Composable
private fun TabList(
    title: String?,
    action: (@Composable () -> Unit)? = null,
    info: (() -> Unit)? = null,
    state: androidx.compose.foundation.lazy.LazyListState = androidx.compose.foundation.lazy.rememberLazyListState(),
    content: LazyListScope.() -> Unit,
) {
    val headerHeight = LocalOrbitTabHeaderHeight.current
    val header = headerHeight
    Box(Modifier.fillMaxSize()) {
        LazyColumn(
            modifier = if (header == null) Modifier.fillMaxSize().statusBarsPadding() else Modifier.fillMaxSize(),
            state = state,
            contentPadding = PaddingValues(
                start = 20.dp, end = 20.dp, bottom = 24.dp,
                top = if (headerHeight == null) 8.dp else (headerHeight - 12.dp).coerceAtLeast(0.dp),
            ),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            item(key = "frame") {
                Column {
                    if (title != null) Row(
                        verticalAlignment = Alignment.CenterVertically,
                        modifier = Modifier.padding(bottom = 4.dp),
                    ) {
                        Text(
                            title, style = MaterialTheme.typography.headlineMedium, fontWeight = FontWeight.SemiBold,
                        )
                        if (info != null) {
                            IconButton(onClick = info, modifier = Modifier.size(40.dp)) {
                                Icon(
                                    orbitIcon("info"), stringResource(R.string.orbit_tab_info, title), Modifier.size(20.dp),
                                    tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                        Spacer(Modifier.weight(1f))
                        action?.invoke()
                    }
                }
            }
            content()
        }
    }
}

/** A short sheet that says what a tab is for, opened from the ⓘ beside its title. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun TabIntroSheet(emoji: String, title: String, lines: List<String>, onDismiss: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val scope = rememberCoroutineScope()
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    OrbitModalBottomSheet(onDismissRequest = onDismiss, sheetState = sheetState, containerColor = colors.surface) {
        OrbitReaderWindow()
        Column(
            Modifier.fillMaxWidth().navigationBarsPadding().verticalScroll(rememberScrollState())
                .padding(start = 24.dp, end = 24.dp, bottom = 16.dp),
        ) {
            Text(emoji, fontSize = 40.sp, lineHeight = 48.sp, maxLines = 1)
            Spacer(Modifier.height(8.dp))
            Text(title, style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.SemiBold)
            lines.forEach { line ->
                Spacer(Modifier.height(12.dp))
                Text(line, style = MaterialTheme.typography.bodyLarge, color = colors.onSurfaceVariant)
            }
            Spacer(Modifier.height(24.dp))
            Surface(
                onClick = { scope.launch { runCatching { sheetState.hide() }; onDismiss() } },
                shape = RoundedCornerShape(50), color = colors.onSurface,
                modifier = Modifier.fillMaxWidth().height(52.dp),
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Text(stringResource(R.string.orbit_tab_info_ok), style = MaterialTheme.typography.titleMedium, color = colors.surface)
                }
            }
        }
    }
}

@Composable
private fun PillButton(text: String, icon: String, onClick: () -> Unit, enabled: Boolean = true) {
    Surface(
        onClick = onClick, enabled = enabled, shape = RoundedCornerShape(50),
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f)),
        shadowElevation = 2.dp,
    ) {
        Row(Modifier.padding(horizontal = 16.dp, vertical = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(orbitIcon(icon), null, Modifier.size(18.dp))
            Spacer(Modifier.width(8.dp))
            Text(text, style = MaterialTheme.typography.labelLarge)
        }
    }
}

@Composable
private fun SoftCard(modifier: Modifier = Modifier, content: @Composable ColumnScope.() -> Unit) {
    Surface(
        shape = RoundedCornerShape(24.dp),
        color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.045f),
        modifier = modifier.fillMaxWidth(),
    ) {
        Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(8.dp), content = content)
    }
}

@Composable
private fun Hint(text: String) {
    Text(
        text, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.fillMaxWidth().padding(vertical = 24.dp, horizontal = 8.dp),
    )
}

@Composable
private fun GroupTitle(text: String) {
    Text(
        text, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold,
        modifier = Modifier.padding(top = 12.dp),
    )
}

internal fun shortDate(time: Long): String =
    DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(time))

private fun showToast(context: android.content.Context, text: String) =
    android.widget.Toast.makeText(context, text, android.widget.Toast.LENGTH_SHORT).show()

/** Runs a block off the click; a failure only shows its message. */
@Composable
private fun rememberAction(editorGuard: OrbitLeaveGuard? = null): (suspend () -> Unit) -> Unit {
    val context = LocalContext.current
    val resources = LocalResources.current
    val scope = rememberCoroutineScope()
    return remember(scope, editorGuard) {
        { block ->
            // A widget waiting for an editor dialog also waits for its confirmed write.
            val start = if (editorGuard == null) kotlinx.coroutines.CoroutineStart.DEFAULT else kotlinx.coroutines.CoroutineStart.UNDISPATCHED
            scope.launch(start = start) {
                editorGuard?.editorLoading()
                try {
                    block()
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    AppLogger.w(TABS_TAG, "Orbit tab action failed: ${e.message}")
                    showToast(context, orbitActionError(context, e))
                } finally {
                    editorGuard?.editorReady()
                }
            }
        }
    }
}

/**
 * What a failed page action tells the user. The app's own reasons are written in English for the
 * model; unless the page itself is in English (values-en), the user gets the localized sentence.
 */
internal fun orbitActionError(context: android.content.Context, e: Exception): String =
    e.message?.takeIf { it.isNotBlank() && context.resources.configuration.locales[0].language == "en" }
        ?: context.getString(com.ai.assistance.operit.R.string.orbit_action_failed)

// ---------------------------------------------------------------- Feed and Ideas: shared parts

/** Lets a row run edge to edge past the page's side padding, for its divider and the swipe colour. */
private fun Modifier.bleed(horizontal: Dp): Modifier = layout { measurable, constraints ->
    val extra = (horizontal * 2).roundToPx()
    val width = constraints.maxWidth + extra
    val placeable = measurable.measure(constraints.copy(minWidth = width, maxWidth = width))
    layout(constraints.maxWidth, placeable.height) { placeable.place(-extra / 2, 0) }
}

/**
 * A post's or an idea's title in the list: a little above the body text, bolder rather than larger.
 * Scaled from the theme's title, so it follows the app's text size setting with the body.
 */
@Composable
private fun boardTitleStyle(): androidx.compose.ui.text.TextStyle {
    val title = MaterialTheme.typography.titleLarge
    return title.copy(
        fontSize = if (title.fontSize.isSpecified) title.fontSize * (18f / 22f) else 18.sp,
        lineHeight = if (title.lineHeight.isSpecified) title.lineHeight * (24f / 28f) else title.lineHeight,
    )
}

/** The emoji beside a post or an idea, drawn large like Muse's little pictures. */
@Composable
private fun BoardEmoji(emoji: String, fallback: String) {
    // Kept small, so the text beside it gets most of the width.
    Box(Modifier.size(40.dp), contentAlignment = Alignment.Center) {
        Text(emoji.ifBlank { fallback }, fontSize = 28.sp, lineHeight = 32.sp, maxLines = 1)
    }
}

// A Markdown link's address runs to its closing bracket: any letters (Chinese paths too) and
// balanced brackets like Wikipedia's "Formula_One_(video_game)". A bare address in running Chinese
// text has no clear end, so it stops at the first character that is not plain URL ASCII.
private const val BARE_URL = """https?://(?:[A-Za-z0-9\-._~:/?#@!$&'*+,;=%]|\([A-Za-z0-9\-._~:/?#@!$&'*+,;=%]*\))+"""
// Inline Markdown, leftmost match wins: `code`, [label](url), a bare address, **bold**, ~~struck~~,
// *italic*, __bold__, _italic_. Italic needs non-space just inside the stars, so "2 * 3 * 4" stays
// as written; underscores count only outside a word, so snake_case names keep theirs. Bold and
// struck spans are capped in length so a run of unclosed markers cannot make matching slow; a bold
// span may not end inside "***", which leaves "***both***" and "**bold *italic***" to nest.
private val inlinePattern = Regex(
    """`([^`\n]+)`""" +
        """|\[([^\[\]\n]{1,300})]\((https?://(?:[^\s()]|\([^\s()]*\))+)\)""" +
        """|($BARE_URL)""" +
        """|\*\*(?!\s)(.{1,400}?)(?<!\s)\*\*(?!\*)""" +
        """|~~(?!\s)(.{1,400}?)(?<!\s)~~""" +
        """|(?<![*\w])\*(?![\s*])([^*\n]+?)(?<!\s)\*(?!\*)""" +
        """|(?<![\p{L}\p{N}_])__(?!\s)(.{1,400}?)(?<!\s)__(?![\p{L}\p{N}_])""" +
        """|(?<![\p{L}\p{N}_])_(?![\s_])([^_\n]{1,400}?)(?<!\s)_(?![\p{L}\p{N}_])""",
)
// Possessive spaces: a long line that fails to match is not scanned again from every space.
private val bulletLine = Regex("""^(\s*+)[-*+]\s++(.*)$""")
private val numberLine = Regex("""^(\s*+)(\d{1,3}[.)])\s++(.*)$""")
private val quoteLine = Regex("""^\s{0,3}>\s?(.*)$""")

private fun indentOf(line: String): Int = line.indexOfFirst { it != ' ' }.let { if (it < 0) line.length else it }

/** The text of a "# Title" line, or null. Closing hashes count only after a space, so "# C#" keeps its "#". */
private fun headingText(line: String): String? {
    if (indentOf(line) > 3) return null
    val rest = line.trimStart()
    val hashes = rest.takeWhile { it == '#' }.length
    if (hashes !in 1..6 || (rest.length > hashes && !rest[hashes].isWhitespace())) return null
    var text = rest.substring(hashes).trim()
    val closing = text.takeLastWhile { it == '#' }.length
    if (closing == text.length) text = ""
    else if (closing > 0 && text[text.length - closing - 1].isWhitespace()) text = text.dropLast(closing).trimEnd()
    return text
}

/** A "---", "***" or "___" line, spaces allowed between the marks. */
private fun isRule(line: String): Boolean {
    if (indentOf(line) > 3) return false
    val marks = line.filterNot { it.isWhitespace() }
    return marks.length >= 3 && marks[0] in "-*_" && marks.all { it == marks[0] }
}

/** The backtick count of a code fence line ("```kotlin" is 3), or 0. */
private fun fenceOf(line: String): Int = if (indentOf(line) > 3) 0 else line.trimStart().takeWhile { it == '`' }.length.takeIf { it >= 3 } ?: 0

/** An opening fence: its info text after the backticks has none of its own, so "```code```" is not one. */
private fun opensFence(line: String, ticks: Int): Boolean = ticks > 0 && '`' !in line.trimStart().substring(ticks)

/**
 * Feed and idea text with its Markdown shown as styling: headings, lists, quotes, code, bold,
 * italic, struck text and links. It stays one piece of text, so folding to a few lines and
 * selecting work as before. With [links] off, links show as plain colored words, for rows whose
 * whole surface is already a tap target.
 */
internal fun boardMarkdown(
    text: String, linkColor: Color, codeColor: Color, codeBackground: Color, links: Boolean = true,
): AnnotatedString =
    buildAnnotatedString {
        val linkStyle = TextLinkStyles(SpanStyle(color = linkColor, textDecoration = TextDecoration.Underline))
        val codeStyle = SpanStyle(fontFamily = FontFamily.Monospace, color = codeColor, background = codeBackground)

        fun link(url: String, label: String) {
            if (links) withLink(LinkAnnotation.Url(url, linkStyle)) { append(label) }
            else withStyle(SpanStyle(color = linkColor)) { append(label) }
        }

        fun inline(part: String) {
            var last = 0
            for (match in inlinePattern.findAll(part)) {
                append(part.substring(last, match.range.first))
                val g = match.groupValues
                when {
                    g[1].isNotEmpty() -> withStyle(codeStyle) { append(g[1]) }
                    g[2].isNotEmpty() -> link(g[3], g[2])
                    g[4].isNotEmpty() -> {
                        // A bare address keeps the punctuation that ends the sentence as plain text.
                        val url = g[4].trimEnd('.', ',', ';', ':', '!', '?', '\'')
                        link(url, url)
                        append(g[4].substring(url.length))
                    }
                    g[5].isNotEmpty() -> withStyle(SpanStyle(fontWeight = FontWeight.SemiBold)) { inline(g[5]) }
                    g[6].isNotEmpty() -> withStyle(SpanStyle(textDecoration = TextDecoration.LineThrough)) { inline(g[6]) }
                    g[7].isNotEmpty() -> withStyle(SpanStyle(fontStyle = FontStyle.Italic)) { inline(g[7]) }
                    g[8].isNotEmpty() -> withStyle(SpanStyle(fontWeight = FontWeight.SemiBold)) { inline(g[8]) }
                    else -> withStyle(SpanStyle(fontStyle = FontStyle.Italic)) { inline(g[9]) }
                }
                last = match.range.last + 1
            }
            append(part.substring(last))
        }

        // Backticks of the open code fence; a fence closes only on a line of at least as many.
        var fence = 0
        var first = true
        for (line in text.lines()) {
            val ticks = fenceOf(line)
            if (fence == 0 && opensFence(line, ticks)) { fence = ticks; continue }
            if (fence > 0 && ticks >= fence && line.trim().all { it == '`' }) { fence = 0; continue }
            if (fence == 0 && isRule(line)) continue
            if (!first) append('\n')
            first = false
            if (fence > 0) { withStyle(codeStyle) { append(line) }; continue }
            val heading = headingText(line)
            val bullet = bulletLine.matchEntire(line)
            val number = numberLine.matchEntire(line)
            val quote = quoteLine.matchEntire(line)
            when {
                heading != null -> withStyle(SpanStyle(fontWeight = FontWeight.SemiBold)) { inline(heading) }
                bullet != null -> { append(bullet.groupValues[1]); append("• "); inline(bullet.groupValues[2]) }
                number != null -> { append(number.groupValues[1]); append(number.groupValues[2]); append(' '); inline(number.groupValues[3]) }
                quote != null -> withStyle(SpanStyle(fontStyle = FontStyle.Italic)) { append("┃ "); inline(quote.groupValues[1]) }
                else -> inline(line)
            }
        }
    }

private fun ago(time: Long): String = DateUtils.getRelativeTimeSpanString(
    time, System.currentTimeMillis(), DateUtils.MINUTE_IN_MILLIS, DateUtils.FORMAT_ABBREV_RELATIVE,
).toString()

private val LikeGreen = Color(0xFF34C759)
private val DislikeRed = Color(0xFFFF3B30)

/**
 * A row the user can swipe like iOS mail: right uncovers a green thumbs up, left a red thumbs
 * down. Let go past the mark and [onVote] gets 1 or -1; the row always springs back.
 */
@Composable
private fun SwipeVoteRow(onVote: (Int) -> Unit, modifier: Modifier = Modifier, content: @Composable () -> Unit) {
    val scope = rememberCoroutineScope()
    val haptic = LocalHapticFeedback.current
    val density = LocalDensity.current
    val offset = remember { Animatable(0f) }
    // Where the finger has taken the row; the animation follows it.
    val target = remember { floatArrayOf(0f) }
    var width by remember { mutableIntStateOf(0) }
    val threshold = with(density) { maxOf(88.dp.toPx(), width * 0.25f) }
    var armed by remember { mutableIntStateOf(0) }
    val currentOnVote by rememberUpdatedState(onVote)
    val drag by rememberUpdatedState { delta: Float ->
        val now = target[0]
        // Past the mark the row pulls back like a rubber band.
        val next = now + if (abs(now) > threshold && sign(delta) == sign(now)) delta * 0.35f else delta
        target[0] = next
        scope.launch { offset.snapTo(next) }
        val direction = when {
            next >= threshold -> 1
            next <= -threshold -> -1
            else -> 0
        }
        if (direction != armed) {
            if (direction != 0) OrbitHaptics.threshold(haptic)
            armed = direction
        }
    }
    // A finished swipe past the mark votes; a touch the system takes away only springs back.
    fun settle(vote: Boolean, velocity: Float) {
        val direction = armed
        armed = 0
        target[0] = 0f
        if (vote && direction != 0) currentOnVote(direction)
        scope.launch {
            offset.animateTo(0f, spring(dampingRatio = 0.82f, stiffness = Spring.StiffnessMediumLow), initialVelocity = velocity)
        }
    }
    val currentSettle by rememberUpdatedState(::settle)
    Box(modifier.fillMaxWidth().onSizeChanged { width = it.width }) {
        // What the swipe uncovers: only the strip beside the row, its color growing from nothing,
        // so a slight drag does not flash the whole row green or red. Read while drawing, so a
        // drag never recomposes the row.
        Box(
            Modifier.matchParentSize().drawBehind {
                val x = offset.value
                if (x != 0f) {
                    val progress = (abs(x) / threshold).coerceIn(0f, 1f)
                    val strip = abs(x).coerceAtMost(size.width)
                    drawRect(
                        (if (x > 0) LikeGreen else DislikeRed).copy(alpha = 0.38f * progress),
                        topLeft = androidx.compose.ui.geometry.Offset(if (x > 0) 0f else size.width - strip, 0f),
                        size = androidx.compose.ui.geometry.Size(strip, size.height),
                    )
                }
            }
        )
        for (direction in listOf(1, -1)) {
            Icon(
                orbitIcon(if (direction > 0) "thumbs-up" else "thumbs-down"), null,
                Modifier.align(if (direction > 0) Alignment.CenterStart else Alignment.CenterEnd)
                    .padding(horizontal = 36.dp).size(26.dp)
                    .graphicsLayer {
                        val shown = (offset.value * direction / threshold).coerceIn(0f, 1f)
                        alpha = shown
                        val scale = if (armed == direction) 1.18f else 0.8f + 0.2f * shown
                        scaleX = scale
                        scaleY = scale
                    },
            )
        }
        Box(
            Modifier
                // Read before the row moves, so the finger's positions are not shifted by the slide.
                .pointerInput(Unit) {
                    val tracker = VelocityTracker()
                    detectHorizontalDragGestures(
                        onDragStart = {
                            tracker.resetTracking()
                            target[0] = offset.value
                        },
                        onDragEnd = { currentSettle(true, tracker.calculateVelocity().x) },
                        onDragCancel = { currentSettle(false, 0f) },
                        onHorizontalDrag = { change, amount ->
                            change.consume()
                            tracker.addPosition(change.uptimeMillis, change.position)
                            drag(amount)
                        },
                    )
                }
                .graphicsLayer {
                    translationX = offset.value
                    shape = RoundedCornerShape(28.dp)
                    clip = offset.value != 0f
                },
        ) { content() }
    }
}

@Composable
private fun VoteButton(icon: String, label: String, active: Boolean, onClick: () -> Unit) {
    IconButton(onClick = onClick, modifier = Modifier.semantics { selected = active }) {
        Icon(
            orbitIcon(icon), label, Modifier.size(22.dp),
            tint = if (active) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
        )
    }
}

// ---------------------------------------------------------------- Feed

@Composable
private fun OrbitFeedPage(
    orbit: OrbitProfile,
    data: OrbitTabData,
    onDraft: (String) -> Unit,
    onQuote: (com.ai.assistance.operit.data.model.ChatMessage) -> Unit,
    openRoot: Boolean,
    itemId: String?,
) {
    val who = orbitName(orbit)
    val context = LocalContext.current
    val resources = LocalResources.current
    val action = rememberAction()
    val repository = data.feedRepository
    val posts by data.posts.collectAsState()
    var briefVersion by remember { mutableIntStateOf(0) }
    // The brief the feed follows: the user's own, or the default one.
    val brief by produceState(data.brief, orbit.id, briefVersion) {
        value = try {
            OrbitFeedGenerator.effectiveBrief(context, orbit.id)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            OrbitFeedGenerator.defaultBrief(context)
        }.also { data.brief = it }
    }
    var editingBrief by remember { mutableStateOf(false) }
    var showIntro by rememberSaveable { mutableStateOf(false) }
    val quoteSender = stringResource(R.string.orbit_feed_quote_sender)
    // Links in posts and their cards ask before leaving for the browser.
    var pendingLink by remember { mutableStateOf<String?>(null) }
    val askingUriHandler = remember {
        object : androidx.compose.ui.platform.UriHandler {
            override fun openUri(uri: String) { pendingLink = uri }
        }
    }
    val askingOpenUrl = remember { { url: String -> pendingLink = url } }
    val listState = androidx.compose.foundation.lazy.rememberLazyListState()
    var scrollToPost by rememberSaveable(orbit.id) { mutableStateOf<String?>(null) }
    var expandPost by rememberSaveable(orbit.id) { mutableStateOf<String?>(null) }
    if (openRoot) androidx.compose.runtime.SideEffect {
        editingBrief = false
        showIntro = false
        pendingLink = null
        expandPost = null
        scrollToPost = itemId
    }
    LaunchedEffect(scrollToPost, posts, brief != null) {
        val id = scrollToPost ?: return@LaunchedEffect
        val list = posts ?: return@LaunchedEffect
        if (brief == null) return@LaunchedEffect
        val index = list.indexOfFirst { it.id == id }
        if (index < 0) return@LaunchedEffect // The retained tab can still show the previous list.
        listState.scrollToItem(index + 2) // the heading and the brief precede the posts
        expandPost = id
        scrollToPost = null
    }
    // Votes are saved in the order they were tapped, so the last tap is the vote that stays.
    val voteLock = remember { kotlinx.coroutines.sync.Mutex() }

    CompositionLocalProvider(
        androidx.compose.ui.platform.LocalUriHandler provides askingUriHandler,
        com.ai.assistance.operit.ui.common.dynamicui.LocalDynamicUiOpenUrl provides askingOpenUrl,
    ) {
        TabList(
            title = stringResource(R.string.orbit_tab_feed),
            info = { showIntro = true },
            state = listState,
            action = {
                // Asks Orbit in the chat; the request waits in the input box for the user to send.
                OrbitCircleButton(orbitIcon("refresh-cw"), stringResource(R.string.orbit_feed_write_now), {
                    onDraft(resources.getString(R.string.orbit_feed_refresh_message))
                })
            },
        ) {
            val currentBrief = brief
            if (currentBrief != null) {
                item(key = "brief") { BriefPill(currentBrief) { editingBrief = true } }
            }
            val list = posts
            when {
                list == null -> item(key = "loading") { LinearProgressIndicator(Modifier.fillMaxWidth()) }
                list.isEmpty() -> item(key = "empty") { Hint(stringResource(R.string.orbit_feed_posts_empty, who)) }
                else -> items(list, key = { it.id }) { post ->
                    FeedPostRow(
                        post = post,
                        reveal = expandPost == post.id,
                        onRevealed = { expandPost = null },
                        // A long post folded while its top is scrolled away would leave the list
                        // past its end for a frame; its top is brought back into view first.
                        beforeCollapse = {
                            val shown = listState.layoutInfo.visibleItemsInfo.firstOrNull { it.key == post.id }
                            // Queued, so the scroll and the fold are laid out together in one pass.
                            if (shown != null && shown.offset < 0) listState.requestScrollToItem(shown.index)
                        },
                        onVote = { vote, onSettled ->
                            action {
                                var saved = false
                                try {
                                    voteLock.withLock { repository.update(post.id, vote = vote) }
                                    saved = true
                                } finally {
                                    onSettled(saved)
                                }
                            }
                        },
                        onDiscuss = {
                            // The post is quoted above the input box, like a reply; the user writes the rest.
                            onQuote(
                                com.ai.assistance.operit.data.model.ChatMessage(
                                    sender = "ai",
                                    content = boardQuote(post, idea = false),
                                    timestamp = post.createdAt, roleName = quoteSender,
                                ),
                            )
                        },
                        cardOf = { repository.readCard(post.id) },
                        images = remember(post.id, post.images) {
                            OrbitBoardRepository.imageFiles(context, orbit.id, post)
                        },
                        onCardSubmit = { text ->
                            sendToOrbit(context, orbit, resources.getString(R.string.orbit_feed_card_message, post.title, text)).also { sent ->
                                // The card stays open to try again when Orbit is still answering.
                                if (!sent) showToast(context, resources.getString(R.string.orbit_feed_card_busy, who))
                            }
                        },
                        cardOwner = "orbit-feed:" + orbit.id,
                    )
                }
            }
        }
    }

    pendingLink?.let { link -> OrbitLinkDialog(link, onDismiss = { pendingLink = null }) }

    if (showIntro) {
        TabIntroSheet(
            "📰", stringResource(R.string.orbit_feed_intro_title),
            listOf(stringResource(R.string.orbit_feed_intro_1, who), stringResource(R.string.orbit_feed_intro_2)),
        ) { showIntro = false }
    }

    val saveBrief = rememberAction(LocalOrbitLeaveGuard.current)
    if (editingBrief) {
        BriefDialog(
            who = who,
            initial = brief.orEmpty(),
            onDismiss = { editingBrief = false },
            onSave = { text ->
                editingBrief = false
                saveBrief {
                    val started = OrbitFeedGenerator.saveBrief(context, orbit.id, text)
                    briefVersion++
                    showToast(
                        context,
                        resources.getString(
                            when {
                                started == false -> R.string.orbit_feed_brief_saved_paused
                                text.isBlank() -> R.string.orbit_feed_brief_cleared
                                started == null -> R.string.orbit_feed_brief_unchanged
                                else -> R.string.orbit_feed_brief_saved
                            },
                        ),
                    )
                }
            },
        )
    }
}

/** The feed's instructions in one line; tapping it opens them for editing. */
@Composable
private fun BriefPill(brief: String, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(50),
        color = colors.onSurface.copy(alpha = 0.045f),
        border = BorderStroke(1.dp, colors.outlineVariant.copy(alpha = 0.5f)),
        modifier = Modifier.fillMaxWidth().semantics { contentDescription = brief },
    ) {
        Text(
            brief.replace(Regex("\\s+"), " "), style = MaterialTheme.typography.bodyLarge, color = colors.onSurfaceVariant,
            maxLines = 1, overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(horizontal = 20.dp, vertical = 15.dp),
        )
    }
}

@Composable
private fun BriefDialog(who: String, initial: String, onDismiss: () -> Unit, onSave: (String) -> Unit) {
    var text by rememberSaveable { mutableStateOf(initial) }
    val changed = text.trim() != initial.trim()
    OrbitLeaveCheck { !changed }
    OrbitDialog(
        onDismissRequest = onDismiss,
        title = stringResource(R.string.orbit_feed_brief_dialog_title),
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Text(stringResource(R.string.orbit_feed_brief_hint, who))
                OutlinedTextField(
                    text, { if (it.length <= OrbitBoardRepository.MAX_BRIEF) text = it },
                    textStyle = MaterialTheme.typography.bodyLarge,
                    minLines = 6, maxLines = 12,
                    shape = RoundedCornerShape(20.dp),
                    modifier = Modifier.fillMaxWidth(),
                )
            }
        },
        confirmButton = {
            OrbitDialogAction(onClick = { onSave(text) }, enabled = changed) { Text(stringResource(R.string.save)) }
        },
        dismissButton = {
            OrbitDialogAction(onClick = onDismiss, secondary = true) { Text(stringResource(R.string.cancel)) }
        },
    )
}

/** A vote shown before the board has it: which tap made it, and whether saving it is done. */
private data class PendingVote(val tap: Int, val vote: Int, val saved: Boolean = false)

@Composable
private fun FeedPostRow(
    post: OrbitBoardRepository.Item,
    reveal: Boolean,
    onRevealed: () -> Unit,
    /** Saves the post's new vote (1, -1 or 0); [onSettled] tells whether it was saved. */
    onVote: (vote: Int, onSettled: (saved: Boolean) -> Unit) -> Unit,
    onDiscuss: () -> Unit,
    /** Reads the post's Dynamic UI card (only called when it has one). */
    cardOf: suspend () -> String?,
    /** A card's "send" goes to Orbit's main chat. */
    onCardSubmit: (String) -> Boolean,
    /** Groups the card's saved state (what the user ticked or typed) under this Orbit's feed. */
    cardOwner: String,
    /** The post's pictures, shown under the text like a moments post. */
    images: List<java.io.File> = emptyList(),
    /** Runs before the opened post folds again. */
    beforeCollapse: suspend () -> Unit = {},
) {
    val colors = MaterialTheme.colorScheme
    var expanded by rememberSaveable(post.id) { mutableStateOf(false) }
    if (reveal) androidx.compose.runtime.SideEffect { expanded = true; onRevealed() }
    // The tapped vote shows at once; saving the board takes a moment. Each tap is numbered, and
    // only the latest one hands over: on failure at once, once saved when the list shows it too.
    var pendingVote by remember(post.id) { mutableStateOf<PendingVote?>(null) }
    var voteTaps by remember(post.id) { mutableIntStateOf(0) }
    LaunchedEffect(post.vote, pendingVote) {
        val pending = pendingVote
        if (pending != null && pending.saved && pending.vote == post.vote) pendingVote = null
    }
    val shownVote = pendingVote?.vote ?: post.vote
    val vote: (Int) -> Unit = { choice ->
        // Tapping the chosen answer again takes it back.
        val next = if (shownVote == choice) 0 else choice
        val tap = ++voteTaps
        pendingVote = PendingVote(tap, next)
        onVote(next) { saved ->
            if (pendingVote?.tap == tap) pendingVote = if (saved) PendingVote(tap, next, saved = true) else null
        }
    }
    val scope = rememberCoroutineScope()
    val currentBeforeCollapse by rememberUpdatedState(beforeCollapse)
    val growth = remember(post.id) { GrowOnly() }
    val toggle: () -> Unit = {
        if (!expanded) { growth.open(); expanded = true }
        else { growth.fold(); scope.launch { currentBeforeCollapse(); expanded = false } }
    }
    var showWhy by rememberSaveable(post.id) { mutableStateOf(false) }
    // Whether the folded text is cut off (null until first measured); the card only shows once
    // the post is opened.
    var cutOff by remember(post.id) { mutableStateOf<Boolean?>(null) }
    // Posts written before card references were moved out of the text still carry the raw fence.
    val body = remember(post.body, colors.primary, colors.onSurface, colors.surfaceVariant) {
        boardMarkdown(
            com.ai.assistance.operit.features.orbit.OrbitBoardRepository.withoutCardFences(post.body),
            colors.primary, colors.onSurface, colors.surfaceVariant,
        )
    }
    // Folded, the pictures show their first row only; the rest come with the opened post.
    val hiddenImages = if (expanded) 0 else (images.size - feedImageColumns(images.size)).coerceAtLeast(0)
    Column(Modifier.bleed(20.dp)) {
        Box {
            // Opening or folding moves everything below the tap at once, so a press ripple would be
            // left flashing where the button or row used to be. These taps show no ripple.
            val rowTaps = remember { androidx.compose.foundation.interaction.MutableInteractionSource() }
            val toggleTaps = remember { androidx.compose.foundation.interaction.MutableInteractionSource() }
            Row(
                // Taps below the growing text land nowhere: the row clips them, its right margin
                // included, so the ⓘ button keeps its full touch area.
                Modifier.fillMaxWidth().clipToBounds()
                    .clickable(interactionSource = rowTaps, indication = null, onClick = toggle)
                    .padding(start = 12.dp, end = 20.dp, top = 16.dp, bottom = 4.dp),
            ) {
                BoardEmoji(post.emoji, "📰")
                Spacer(Modifier.width(8.dp))
                // Opening grows smoothly; folding is at once, since shrinking a long post frame by
                // frame made the list jump and stutter.
                // Clipped top to bottom only: the ⓘ button reaches into the margin on the right
                // and keeps its full touch area there.
                Column(Modifier.weight(1f).drawWithContent {
                    clipRect(
                        left = -size.width, right = size.width * 2, top = 0f, bottom = size.height,
                    ) { this@drawWithContent.drawContent() }
                }.layout { measurable, constraints ->
                    val placeable = measurable.measure(constraints)
                    val height = growth.heightFor(placeable.height, scope)
                    layout(placeable.width, height) { placeable.placeRelative(0, 0) }
                }) {
                    // Whether the text is cut off is only known once it is measured. The button is
                    // decided in that same layout pass, so it does not pop in a frame later.
                    androidx.compose.ui.layout.Layout(
                        contents = listOf(
                            {
                                Column {
                                    // Text owns the long press; links and the row's normal expand tap still work.
                                    // Keep interactive cards and action buttons outside the selection area.
                                    SelectionContainer {
                                        Column {
                                            Text(post.title, style = boardTitleStyle(), fontWeight = FontWeight.SemiBold)
                                            Spacer(Modifier.height(4.dp))
                                            Text(
                                                body, style = MaterialTheme.typography.bodyLarge,
                                                maxLines = if (expanded) Int.MAX_VALUE else 6, overflow = TextOverflow.Ellipsis,
                                                onTextLayout = { if (!expanded) cutOff = it.hasVisualOverflow },
                                            )
                                        }
                                    }
                                    FeedImages(images, post.title, folded = !expanded, onMore = toggle)
                                    if (post.card) FeedCardPeek(folded = !expanded, onOpen = toggle) {
                                        FeedPostCard(post, cardOf, onCardSubmit, cardOwner)
                                    }
                                }
                            },
                            {
                                // Always composed, even for short posts: if a width change makes
                                // the text overflow, the button must be ready in that same pass.
                                run {
                                    Text(
                                        stringResource(
                                            when {
                                                expanded -> R.string.orbit_feed_collapse
                                                post.card -> R.string.orbit_feed_expand_card
                                                else -> R.string.orbit_feed_expand
                                            },
                                        ),
                                        style = MaterialTheme.typography.bodyLarge,
                                        color = colors.primary,
                                        modifier = Modifier
                                            .clickable(interactionSource = toggleTaps, indication = null, role = Role.Button, onClick = toggle)
                                            .heightIn(min = 48.dp)
                                            .wrapContentHeight(Alignment.CenterVertically),
                                    )
                                }
                            },
                        ),
                    ) { (mainParts, buttonParts), constraints ->
                        val loose = constraints.copy(minHeight = 0)
                        val main = mainParts.first().measure(loose)
                        // Measuring the text above has just updated cutOff for this width.
                        val button = if (expanded || post.card || hiddenImages > 0 || cutOff == true) {
                            buttonParts.firstOrNull()?.measure(loose.copy(minWidth = 0))
                        } else {
                            null
                        }
                        val width = maxOf(main.width, button?.width ?: 0)
                            .coerceIn(constraints.minWidth, constraints.maxWidth)
                        val height = (main.height + (button?.height ?: 0))
                            .coerceIn(constraints.minHeight, constraints.maxHeight)
                        layout(width, height) {
                            main.placeRelative(0, 0)
                            button?.placeRelative(0, main.height)
                        }
                    }
                    if (showWhy && post.extra.isNotBlank()) {
                        Spacer(Modifier.height(10.dp))
                        Surface(shape = RoundedCornerShape(16.dp), color = colors.onSurface.copy(alpha = 0.05f)) {
                            SelectionContainer {
                                Column(Modifier.padding(12.dp)) {
                                    Text(stringResource(R.string.orbit_feed_why), style = MaterialTheme.typography.labelLarge)
                                    Text(post.extra, style = MaterialTheme.typography.bodyMedium)
                                }
                            }
                        }
                    }
                    // Like Muse: the buttons on the left, lined up with the text (their touch area
                    // reaches past it); the time and ⓘ at the right edge of the text, at any width.
                    // The row reaches 12dp into the left margin and, with an ⓘ, 13dp into the right
                    // one, so the icons line up with the text. Those margins count as room for the
                    // row: an offset would keep them, and with an ⓘ "Discuss" was cut to "Dis…".
                    val overhangRight = if (post.extra.isNotBlank()) 13.dp else 0.dp
                    Row(
                        Modifier.layout { measurable, constraints ->
                            val left = 12.dp.roundToPx()
                            val width = constraints.maxWidth + left + overhangRight.roundToPx()
                            val placeable = measurable.measure(constraints.copy(minWidth = width, maxWidth = width))
                            layout(constraints.maxWidth, placeable.height) { placeable.placeRelative(-left, 0) }
                        },
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.SpaceBetween,
                    ) {
                        // The time (short) and ⓘ take what they need; the buttons get the rest, and
                        // when narrow or with large text the discuss label shortens. A fixed share
                        // cut "Discuss" to "Dis…" on a normal phone.
                        Row(Modifier.weight(1f, fill = false), verticalAlignment = Alignment.CenterVertically) {
                            VoteButton("thumbs-up", stringResource(R.string.orbit_feed_like), shownVote > 0) { vote(1) }
                            VoteButton("thumbs-down", stringResource(R.string.orbit_feed_dislike), shownVote < 0) { vote(-1) }
                            TextButton(
                                onClick = onDiscuss, colors = ButtonDefaults.textButtonColors(contentColor = colors.onSurface),
                                modifier = Modifier.weight(1f, fill = false),
                            ) {
                                Icon(orbitIcon("message-circle"), null, Modifier.size(20.dp))
                                Spacer(Modifier.width(6.dp))
                                Text(
                                    stringResource(R.string.orbit_feed_discuss), style = MaterialTheme.typography.bodyLarge,
                                    maxLines = 1, overflow = TextOverflow.Ellipsis,
                                )
                            }
                        }
                        // Measured first, so it leaves room for the two vote buttons and the discuss
                        // icon (48dp each); past that, the time shortens instead of pushing them out.
                        Row(
                            Modifier.layout { measurable, constraints ->
                                val maxWidth = (constraints.maxWidth - 144.dp.roundToPx()).coerceAtLeast(0)
                                val placeable = measurable.measure(
                                    constraints.copy(minWidth = 0, maxWidth = maxWidth),
                                )
                                layout(placeable.width, placeable.height) { placeable.placeRelative(0, 0) }
                            },
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Text(
                                ago(post.createdAt), style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant,
                                maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f, fill = false),
                            )
                            if (post.extra.isNotBlank()) {
                                IconButton(onClick = { showWhy = !showWhy }) {
                                    Icon(orbitIcon("info"), stringResource(R.string.orbit_feed_why), Modifier.size(22.dp))
                                }
                            }
                        }
                    }
                }
            }
        }
        HorizontalDivider(Modifier.padding(top = 8.dp), color = colors.outlineVariant.copy(alpha = 0.5f))
    }
}

// ---------------------------------------------------------------- Ideas

/**
 * A post's pictures, at most nine, laid out like a moments post: one large, two or four in a
 * 2-column grid, otherwise three to a row. Tapping one opens it full screen, where a swipe goes
 * on to the post's other pictures. [folded] shows the first row only, its last picture marked
 * "+N"; tapping that one opens the post ([onMore]).
 */
@Composable
internal fun FeedImages(files: List<java.io.File>, title: String, folded: Boolean, onMore: () -> Unit) {
    if (files.isEmpty()) return
    var viewing by remember(files) { mutableStateOf<java.io.File?>(null) }
    val columns = feedImageColumns(files.size)
    val shown = if (folded) files.take(columns) else files
    val more = files.size - shown.size
    val shape = RoundedCornerShape(10.dp)
    val placeholder = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.06f)
    val resources = LocalContext.current.resources
    val moreLabel = stringResource(R.string.orbit_feed_expand)
    fun label(file: java.io.File) =
        resources.getString(R.string.orbit_feed_image_desc, title, files.indexOf(file) + 1, files.size)
    Column(
        Modifier.padding(top = 10.dp).fillMaxWidth(if (columns == 3) 1f else 0.7f),
        verticalArrangement = Arrangement.spacedBy(4.dp),
    ) {
        shown.chunked(columns).forEach { row ->
            Row(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                row.forEach { file ->
                    val opensPost = more > 0 && file == shown.last()
                    Box(
                        Modifier.weight(1f).aspectRatio(1f).clip(shape).background(placeholder)
                            .clickable(onClickLabel = if (opensPost) moreLabel else null) {
                                if (opensPost) onMore() else viewing = file
                            },
                        contentAlignment = Alignment.Center,
                    ) {
                        coil.compose.AsyncImage(
                            model = file,
                            contentDescription = label(file),
                            contentScale = androidx.compose.ui.layout.ContentScale.Crop,
                            modifier = Modifier.fillMaxSize(),
                        )
                        if (opensPost) {
                            Box(Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.4f)))
                            Text("+$more", color = Color.White, style = MaterialTheme.typography.titleLarge)
                        }
                    }
                }
                repeat(columns - row.size) { Spacer(Modifier.weight(1f)) }
            }
        }
    }
    viewing?.let { file -> OrbitImageViewer(files, files.indexOf(file), { label(it) }, { viewing = null }) }
}

/** How many pictures a feed post puts in a row: one large, two or four in two columns, else three. */
private fun feedImageColumns(count: Int) = when (count) { 1 -> 1; 2, 4 -> 2; else -> 3 }

/**
 * A feed card under a folded post shows only its top, fading out, and a tap there opens the post;
 * opened, the same card shows whole. It stays the one card either way, so opening never reads or
 * draws it again.
 */
@Composable
private fun FeedCardPeek(folded: Boolean, onOpen: () -> Unit, card: @Composable () -> Unit) {
    val density = LocalDensity.current
    val limit = with(density) { 160.dp.roundToPx() }
    val fade = with(density) { 56.dp.toPx() }
    var cut by remember { mutableStateOf(false) }
    val taps = remember { androidx.compose.foundation.interaction.MutableInteractionSource() }
    // A field typed into before folding would keep taking keys behind the fold: its focus goes.
    val focusManager = androidx.compose.ui.platform.LocalFocusManager.current
    var holdsFocus by remember { mutableStateOf(false) }
    LaunchedEffect(folded) { if (folded && holdsFocus) focusManager.clearFocus() }
    Box(
        Modifier
            .graphicsLayer {
                clip = true
                // The fade needs its own layer to cut the card's pixels; only then is it paid for.
                compositingStrategy = if (cut) androidx.compose.ui.graphics.CompositingStrategy.Offscreen
                else androidx.compose.ui.graphics.CompositingStrategy.Auto
            }
            .drawWithContent {
                drawContent()
                if (cut) drawRect(
                    androidx.compose.ui.graphics.Brush.verticalGradient(
                        listOf(Color.Black, Color.Transparent), startY = size.height - fade, endY = size.height,
                    ),
                    blendMode = androidx.compose.ui.graphics.BlendMode.DstIn,
                )
            }
            .layout { measurable, constraints ->
                // Folded, the card is still measured at its full height, then cut to the limit.
                val placeable = measurable.measure(
                    if (folded) constraints.copy(maxHeight = androidx.compose.ui.unit.Constraints.Infinity) else constraints,
                )
                val height = if (folded) minOf(placeable.height, limit) else placeable.height
                cut = placeable.height > height
                layout(placeable.width, height.coerceIn(constraints.minHeight, constraints.maxHeight)) {
                    placeable.placeRelative(0, 0)
                }
            }
            // The preview's buttons are out of reach, so screen readers skip it too.
            .then(if (folded) Modifier.clearAndSetSemantics {} else Modifier)
            .onFocusChanged { holdsFocus = it.hasFocus }
            // Nor can the keyboard's Tab or arrow keys move into it.
            .then(
                if (folded) Modifier.focusProperties { onEnter = { cancelFocusChange() } }
                else Modifier,
            )
            .focusGroup(),
    ) {
        CompositionLocalProvider(com.ai.assistance.operit.ui.common.dynamicui.LocalDynamicUiPeek provides folded) {
            card()
        }
        if (folded) Box(Modifier.matchParentSize().clickable(taps, indication = null, onClick = onOpen))
    }
}

/**
 * The height of a feed post. Only a growth the user asked for ([open]) is animated, and it keeps
 * following the content while it runs; anything else, folding, loading, or the first height,
 * is taken at once, so plain scrolling never animates.
 */
private class GrowOnly {
    private val height = Animatable(0f)
    private var last = -1
    /** Where a growth starts, until its animation has taken over. */
    private var startingFrom: Float? = null
    /** The user opened the post: the next growth is animated. */
    private var opening = false

    fun open() { opening = true }
    fun fold() { opening = false }

    /** The height to show for content measured at [target]; called while laying out. */
    fun heightFor(target: Int, scope: kotlinx.coroutines.CoroutineScope): Int {
        // Read every time, so the post is laid out again when an animation starts or stops.
        val running = height.isRunning
        val animating = running || startingFrom != null
        if (last >= 0 && target > last && (opening || animating)) {
            opening = false
            // From where it is now: the last height, or mid-way through an earlier opening.
            val from = startingFrom ?: if (running) height.value else last.toFloat()
            last = target
            startingFrom = from
            scope.launch {
                height.snapTo(from)
                startingFrom = null
                height.animateTo(target.toFloat(), androidx.compose.animation.core.tween(250, easing = androidx.compose.animation.core.FastOutSlowInEasing))
            }
            return from.roundToInt().coerceAtMost(target)
        }
        if (target != last) {
            last = target
            if (animating) {
                startingFrom = null
                scope.launch { height.stop() }
            }
            return target
        }
        startingFrom?.let { return it.roundToInt().coerceAtMost(target) }
        // Only an animation's frames read the value, so a resting post costs nothing per frame.
        return if (running) height.value.roundToInt().coerceAtMost(target) else target
    }
}

/**
 * A feed post's Dynamic UI card, under its text. It is read from its own file when the post
 * first scrolls into view and then kept in [feedCardCache], so scrolling back shows it at once
 * instead of growing in again. Ticks and typed values are kept like in the chat; "send" goes to
 * Orbit and only counts as sent when Orbit took it.
 */
@Composable
private fun FeedPostCard(
    post: OrbitBoardRepository.Item,
    cardOf: suspend () -> String?,
    onCardSubmit: (String) -> Boolean,
    cardOwner: String,
) {
    val cacheKey = cardOwner + "/" + post.id
    var reload by remember(cacheKey) { mutableIntStateOf(0) }
    // null while reading; a failure keeps the card's place with a way to try again.
    // The post says it has a card, so a missing or empty card file counts as a failure too.
    val card by produceState<Result<String>?>(feedCardCache.get(cacheKey)?.let { Result.success(it) }, cacheKey, reload) {
        if (value?.getOrNull() != null) return@produceState
        value = try {
            Result.success(checkNotNull(cardOf()) { "The card file is missing" }.also { feedCardCache.put(cacheKey, it) })
        } catch (e: CancellationException) { throw e } catch (e: Exception) { Result.failure(e) }
    }
    val result = card
    if (result == null) {
        // Read again after the cache let it go: hold the height it had, so the posts below stay put.
        val height = feedCardHeights.get(cacheKey) ?: return
        Spacer(Modifier.height(with(LocalDensity.current) { height.toDp() }))
        return
    }
    if (result.isFailure) {
        Row(Modifier.padding(top = 6.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(
                stringResource(R.string.orbit_feed_card_failed), style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.weight(1f, fill = false),
            )
            TextButton(onClick = { reload++ }) { Text(stringResource(R.string.orbit_memory_retry)) }
        }
        return
    }
    val document = result.getOrNull() ?: return
    val owner = remember(cardOwner, post.createdAt, document) {
        com.ai.assistance.operit.ui.common.dynamicui.DynamicUiOwner(cardOwner, post.createdAt, 0, document)
    }
    val currentSubmit by rememberUpdatedState(onCardSubmit)
    val submit = remember {
        { _: com.ai.assistance.operit.ui.common.dynamicui.DynamicUiOwner, text: String -> currentSubmit(text) }
    }
    Column(Modifier.onSizeChanged { if (it.height > 0) feedCardHeights.put(cacheKey, it.height) }) {
        Spacer(Modifier.height(10.dp))
        CompositionLocalProvider(
            com.ai.assistance.operit.ui.common.dynamicui.LocalDynamicUiOwner provides owner,
            com.ai.assistance.operit.ui.common.dynamicui.LocalDynamicUiSubmit provides submit,
        ) {
            com.ai.assistance.operit.ui.common.dynamicui.DynamicUiCard(document, closed = true, streaming = false, blockIndex = 0)
        }
    }
}

/** Feed cards already read, by "<owner>/<post id>": a post's card never changes. About 1 MB of text at most. */
private val feedCardCache = object : android.util.LruCache<String, String>(512 * 1024) {
    override fun sizeOf(key: String, value: String) = value.length
}

/** Each feed card's last height in pixels, kept longer than the cards themselves. */
private val feedCardHeights = android.util.LruCache<String, Int>(1024)

/** The name of each idea category. */
@Composable
private fun ideaCategoryName(category: String): String = stringResource(
    when (category) {
        "productivity" -> R.string.orbit_idea_category_productivity
        "money" -> R.string.orbit_idea_category_money
        "relationships" -> R.string.orbit_idea_category_relationships
        "health" -> R.string.orbit_idea_category_health
        "shopping" -> R.string.orbit_idea_category_shopping
        else -> R.string.orbit_idea_category_other
    }
)

/** How many of the newest ideas sit on top; the rest follow under their category's heading. */
private const val RECENT_IDEAS = 5

/**
 * The Ideas tab as one feed: the newest ideas on top, then the older ones under a large heading
 * for each category that has any, then the ideas Orbit already did. Any idea opens its details.
 * New ideas come from the Ideas routine every morning; the button asks it for some now.
 */
@Composable
private fun OrbitIdeasPage(
    orbit: OrbitProfile,
    data: OrbitTabData,
    onDraft: (String) -> Unit,
    onQuote: (com.ai.assistance.operit.data.model.ChatMessage) -> Unit,
    openRoot: Boolean,
    itemId: String?,
) {
    val who = orbitName(orbit)
    val context = LocalContext.current
    val resources = LocalResources.current
    val quoteSender = stringResource(R.string.orbit_idea_quote_sender)
    val action = rememberAction()
    val repository = data.ideasRepository
    val loadedIdeas by data.ideas.collectAsState()
    // The kept list may be older than an idea's end (the tab came back quickly, or the page stayed
    // open): filtered by the time now, and again when the next shown idea runs out.
    var now by remember { mutableStateOf(System.currentTimeMillis()) }
    // Coming back to the app (after sleep or a clock change) reads the time and plans again.
    var resumes by remember { mutableStateOf(0) }
    androidx.lifecycle.compose.LifecycleEventEffect(androidx.lifecycle.Lifecycle.Event.ON_RESUME) {
        // The time first, so the first frame back already leaves out ideas that ran out meanwhile.
        now = System.currentTimeMillis()
        resumes++
    }
    LaunchedEffect(loadedIdeas, resumes) {
        while (true) {
            now = System.currentTimeMillis()
            val next = loadedIdeas.orEmpty()
                .filter { it.state == "OPEN" && !it.liked && it.expiresAt > now }
                .minOfOrNull { it.expiresAt } ?: break
            kotlinx.coroutines.delay((next - now).coerceAtLeast(1L))
        }
    }
    val ideas = remember(loadedIdeas, now) {
        loadedIdeas?.filter { it.state != "OPEN" || it.liked || it.expiresAt == 0L || it.expiresAt > now }
    }
    var dismissing by remember { mutableStateOf<OrbitBoardRepository.Item?>(null) }
    var openedId by rememberSaveable(orbit.id) { mutableStateOf<String?>(null) }
    // Asks Orbit in the main chat; the request waits in the input box for the user to send.
    val askIdeas: () -> Unit = {
        onDraft(resources.getString(R.string.orbit_task_run_now_draft, resources.getString(R.string.orbit_routine_ideas)))
    }
    // Tapping the chosen answer again takes it back.
    fun vote(idea: OrbitBoardRepository.Item, vote: Int) =
        action { repository.update(idea.id, vote = if (idea.vote == vote) 0 else vote) }

    val list = ideas
    val open = remember(list) { list.orEmpty().filter { it.state == "OPEN" } }
    val recent = remember(open) { open.sortedByDescending { it.createdAt }.take(RECENT_IDEAS) }
    // The older ideas, newest first, in the categories' fixed order; empty categories are left out.
    val older = remember(open, recent) {
        val shown = recent.mapTo(HashSet()) { it.id }
        val grouped = open.filter { it.id !in shown }.sortedByDescending { it.createdAt }
            .groupBy { OrbitBoardRepository.categoryOf(it) }
        OrbitBoardRepository.IDEA_CATEGORIES.mapNotNull { name -> grouped[name]?.let { name to it } }
    }
    val done = remember(list) { list.orEmpty().filter { it.state == "BUILT" }.sortedByDescending { it.builtAt }.take(10) }
    var showIntro by rememberSaveable { mutableStateOf(false) }
    if (openRoot) androidx.compose.runtime.SideEffect {
        dismissing = null
        showIntro = false
        openedId = itemId
    }
    if (showIntro) {
        TabIntroSheet(
            "💡", stringResource(R.string.orbit_ideas_intro_title),
            listOf(stringResource(R.string.orbit_ideas_intro_1, who), stringResource(R.string.orbit_ideas_intro_2)),
        ) { showIntro = false }
    }

    TabList(
        title = stringResource(R.string.orbit_tab_ideas),
        info = { showIntro = true },
    ) {
        if (list == null) {
            item(key = "loading") { LinearProgressIndicator(Modifier.fillMaxWidth()) }
            return@TabList
        }
        if (open.isEmpty()) {
            item(key = "empty") {
                SoftCard {
                    Icon(orbitIcon("lightbulb"), null, Modifier.size(28.dp))
                    Text(stringResource(R.string.orbit_ideas_empty, who), style = MaterialTheme.typography.bodyLarge)
                    Spacer(Modifier.height(4.dp))
                    PillButton(stringResource(R.string.orbit_ideas_ask), "sparkles", askIdeas)
                }
            }
        } else {
            item(key = "hint") {
                Text(
                    stringResource(R.string.orbit_idea_swipe_hint), style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            items(recent, key = { it.id }, contentType = { "idea" }) { idea ->
                IdeaRow(idea, onOpen = { openedId = idea.id }, onVote = { vote(idea, it) })
            }
        }
        older.forEach { (name, ideasInCategory) ->
            item(key = "category-$name", contentType = "categoryTitle") { IdeaCategoryTitle(name) }
            items(ideasInCategory, key = { it.id }, contentType = { "idea" }) { idea ->
                IdeaRow(idea, onOpen = { openedId = idea.id }, onVote = { vote(idea, it) })
            }
        }
        if (open.isNotEmpty()) {
            item(key = "more") {
                Box(Modifier.fillMaxWidth().padding(top = 8.dp), contentAlignment = Alignment.Center) {
                    PillButton(stringResource(R.string.orbit_ideas_ask), "sparkles", askIdeas)
                }
            }
        }
        if (done.isNotEmpty()) {
            item(key = "doneTitle") { GroupTitle(stringResource(R.string.orbit_ideas_done)) }
            items(done, key = { "done-" + it.id }) { idea -> DoneIdeaRow(idea) { openedId = idea.id } }
        }
    }

    // The sheet follows the saved idea, so a vote shows at once; an idea that is gone closes it.
    val opened = openedId?.let { id -> list?.firstOrNull { it.id == id && it.state in setOf("OPEN", "BUILT") } }
    if (opened != null) key(opened.id) {
        IdeaSheet(
            idea = opened,
            onDismiss = { openedId = null },
            // Quoted above the main chat's input box, like discussing a feed post; the input stays
            // the user's. The idea stays open until Orbit has really done it.
            onStart = {
                openedId = null
                onQuote(
                    com.ai.assistance.operit.data.model.ChatMessage(
                        sender = "ai", content = boardQuote(opened, idea = true),
                        timestamp = opened.createdAt, roleName = quoteSender,
                    ),
                )
            },
            onVote = { vote(opened, it) },
            // Orbit changes the icon: the request waits in the chat input for the user to finish.
            onChangeIcon = {
                openedId = null
                onDraft(resources.getString(R.string.orbit_idea_change_icon_message, opened.title))
            },
            onClose = {
                openedId = null
                dismissing = opened
            },
        )
    }

    dismissing?.let { idea ->
        OrbitDialog(
            onDismissRequest = { dismissing = null },
            title = stringResource(R.string.orbit_idea_dismiss),
            text = { Text(stringResource(R.string.orbit_idea_dismiss_message)) },
            confirmButton = {
                OrbitDialogAction(onClick = {
                    dismissing = null
                    action { repository.update(idea.id, state = "DISMISSED") }
                }) { Text(stringResource(R.string.orbit_idea_dismiss_action)) }
            },
            dismissButton = { OrbitDialogAction(onClick = { dismissing = null }, secondary = true) { Text(stringResource(R.string.cancel)) } },
        )
    }
}

/** The large heading above one category's older ideas in the Ideas feed. */
@Composable
private fun IdeaCategoryTitle(category: String) {
    Text(
        ideaCategoryName(category), style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.SemiBold,
        maxLines = 1, overflow = TextOverflow.Ellipsis,
        modifier = Modifier.fillMaxWidth().padding(top = 16.dp).semantics { heading() },
    )
}

/** An idea Orbit already did: tap for its details. */
@Composable
private fun DoneIdeaRow(idea: OrbitBoardRepository.Item, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Column(Modifier.bleed(20.dp)) {
        Row(
            Modifier.fillMaxWidth().clickable(role = Role.Button, onClick = onClick)
                    .padding(start = 12.dp, end = 16.dp, top = 10.dp, bottom = 10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
                Box(Modifier.size(36.dp), contentAlignment = Alignment.Center) {
                    Text(idea.emoji.ifBlank { "💡" }, fontSize = 22.sp, lineHeight = 26.sp, maxLines = 1)
            }
                Spacer(Modifier.width(8.dp))
            Column(Modifier.weight(1f)) {
                Text(idea.title, style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis)
                Text(
                    stringResource(R.string.orbit_idea_done_at, shortDate(idea.builtAt)),
                    style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant,
                )
            }
            Icon(orbitIcon("chevron-right"), null, Modifier.size(20.dp), tint = colors.onSurfaceVariant.copy(alpha = 0.6f))
        }
    }
}

/** One idea in the feed: its picture, title and a few lines of what it is; swipe to vote. */
@Composable
private fun IdeaRow(idea: OrbitBoardRepository.Item, onOpen: () -> Unit, onVote: (Int) -> Unit) {
    val colors = MaterialTheme.colorScheme
    val likeLabel = stringResource(R.string.orbit_feed_like)
    val dislikeLabel = stringResource(R.string.orbit_feed_dislike)
    Column(Modifier.bleed(20.dp)) {
        SwipeVoteRow(onVote = onVote) {
            Row(
                Modifier.fillMaxWidth().background(colors.background).clickable(onClick = onOpen)
                    // Screen readers get the two swipes as actions on the row they focus.
                    .semantics {
                        customActions = listOf(
                            CustomAccessibilityAction(likeLabel) { onVote(1); true },
                            CustomAccessibilityAction(dislikeLabel) { onVote(-1); true },
                        )
                    }
                    .padding(start = 12.dp, end = 20.dp, top = 16.dp, bottom = 16.dp)
                    // An idea the user does not want fades back, so the rest stand out.
                    .graphicsLayer { alpha = if (idea.disliked) 0.5f else 1f },
            ) {
                BoardEmoji(idea.emoji, "💡")
                Spacer(Modifier.width(8.dp))
                Column(Modifier.weight(1f)) {
                    Row(verticalAlignment = Alignment.Top) {
                        Text(
                            idea.title, style = boardTitleStyle(), fontWeight = FontWeight.SemiBold,
                            modifier = Modifier.weight(1f),
                        )
                        if (idea.vote != 0) {
                            Icon(
                                orbitIcon(if (idea.liked) "thumbs-up" else "thumbs-down"),
                                if (idea.liked) likeLabel else dislikeLabel,
                                Modifier.padding(start = 8.dp, top = 4.dp).size(18.dp),
                                tint = if (idea.liked) LikeGreen else colors.onSurfaceVariant,
                            )
                        }
                    }
                    Spacer(Modifier.height(4.dp))
                    Text(
                        remember(idea.body, colors.primary, colors.onSurface, colors.surfaceVariant) {
                            boardMarkdown(idea.body, colors.primary, colors.onSurface, colors.surfaceVariant, links = false)
                        },
                        style = MaterialTheme.typography.bodyLarge, color = colors.onSurfaceVariant,
                        maxLines = 5, overflow = TextOverflow.Ellipsis,
                    )
                }
            }
        }
        HorizontalDivider(color = colors.outlineVariant.copy(alpha = 0.5f))
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun IdeaSheet(
    idea: OrbitBoardRepository.Item,
    onDismiss: () -> Unit,
    onStart: () -> Unit,
    onVote: (Int) -> Unit,
    onChangeIcon: () -> Unit,
    onClose: () -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    // An idea Orbit already did shows the same details; there is nothing left to start or dismiss.
    val done = idea.state == "BUILT"
    val scope = rememberCoroutineScope()
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    var menu by remember { mutableStateOf(false) }
    val body = remember(idea.body, colors.primary, colors.onSurface, colors.surfaceVariant) {
        boardMarkdown(idea.body, colors.primary, colors.onSurface, colors.surfaceVariant)
    }
    // The sheet slides down before the next thing happens.
    fun hideThen(block: () -> Unit) {
        scope.launch {
            runCatching { sheetState.hide() }
            block()
        }
    }
    OrbitModalBottomSheet(onDismissRequest = onDismiss, sheetState = sheetState, containerColor = colors.surface) {
        OrbitReaderWindow()
        Column(Modifier.fillMaxWidth().navigationBarsPadding()) {
            Column(Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState())) {
                Column(Modifier.padding(horizontal = 24.dp)) {
                    Text(idea.emoji.ifBlank { "💡" }, fontSize = 40.sp, lineHeight = 48.sp, maxLines = 1)
                    Spacer(Modifier.height(8.dp))
                    Text(idea.title, style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.SemiBold)
                    Spacer(Modifier.height(12.dp))
                    Text(body, style = MaterialTheme.typography.bodyLarge)
                    val note = when {
                        done -> stringResource(R.string.orbit_idea_done_at, shortDate(idea.builtAt))
                        // A liked idea stays until it is done or dismissed.
                        idea.liked -> stringResource(R.string.orbit_idea_kept)
                        idea.expiresAt > 0 -> {
                        val days = ((idea.expiresAt - System.currentTimeMillis()) / (24L * 60 * 60 * 1000)).toInt().coerceAtLeast(1)
                            stringResource(R.string.orbit_idea_expires, days)
                        }
                        else -> null
                    }
                    if (note != null) {
                        Spacer(Modifier.height(8.dp))
                        Text(note, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                    }
                }
                if (idea.parts.isNotEmpty()) {
                    HorizontalDivider(Modifier.padding(top = 20.dp), color = colors.outlineVariant.copy(alpha = 0.5f))
                    Column(Modifier.padding(horizontal = 24.dp, vertical = 16.dp), verticalArrangement = Arrangement.spacedBy(18.dp)) {
                        Row(verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                stringResource(R.string.orbit_idea_includes), style = MaterialTheme.typography.titleLarge,
                                modifier = Modifier.weight(1f),
                            )
                            Icon(orbitIcon("clipboard-list"), null, Modifier.size(26.dp), tint = colors.onSurfaceVariant)
                        }
                        idea.parts.forEach { part ->
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Column(Modifier.weight(1f)) {
                                    Text(part.title, style = MaterialTheme.typography.titleMedium)
                                    if (part.detail.isNotBlank()) {
                                        Text(part.detail, style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
                                    }
                                }
                                Spacer(Modifier.width(12.dp))
                                Box(
                                    Modifier.size(28.dp).background(colors.primary, CircleShape),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Icon(orbitIcon("check"), null, Modifier.size(16.dp), tint = colors.onPrimary)
                                }
                            }
                        }
                    }
                } else {
                    Spacer(Modifier.height(16.dp))
                }
            }
            Row(
                Modifier.fillMaxWidth().padding(horizontal = 24.dp, vertical = 12.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Box {
                    Surface(
                        onClick = { menu = true }, shape = CircleShape, color = colors.onSurface.copy(alpha = 0.06f),
                        modifier = Modifier.size(56.dp),
                    ) {
                        Box(contentAlignment = Alignment.Center) { Icon(orbitIcon("ellipsis"), stringResource(R.string.more)) }
                    }
                    OrbitDropdownMenu(expanded = menu, onDismissRequest = { menu = false }) {
                        OrbitReaderWindow()
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.orbit_feed_like)) },
                            leadingIcon = { Icon(orbitIcon("thumbs-up"), null, tint = if (idea.liked) LikeGreen else colors.onSurface) },
                            onClick = { menu = false; onVote(1) },
                        )
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.orbit_feed_dislike)) },
                            leadingIcon = { Icon(orbitIcon("thumbs-down"), null, tint = if (idea.disliked) colors.primary else colors.onSurface) },
                            onClick = { menu = false; onVote(-1) },
                        )
                        DropdownMenuItem(
                            text = { Text(stringResource(R.string.orbit_idea_change_icon)) },
                            leadingIcon = { Icon(orbitIcon("smile"), null) },
                            onClick = { menu = false; hideThen(onChangeIcon) },
                        )
                        if (!done) {
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.orbit_idea_dismiss_action), color = colors.error) },
                                leadingIcon = { Icon(orbitIcon("x"), null, tint = colors.error) },
                                onClick = { menu = false; hideThen(onClose) },
                            )
                        }
                    }
                }
                Spacer(Modifier.width(12.dp))
                if (done) {
                    // Shown where the start button would be, so the sheet keeps its shape.
                    Surface(
                        shape = RoundedCornerShape(50), color = colors.onSurface.copy(alpha = 0.06f),
                        modifier = Modifier.weight(1f).height(56.dp),
                    ) {
                        Row(horizontalArrangement = Arrangement.Center, verticalAlignment = Alignment.CenterVertically) {
                            Icon(orbitIcon("check"), null, Modifier.size(20.dp), tint = colors.onSurfaceVariant)
                            Spacer(Modifier.width(8.dp))
                            Text(
                                stringResource(R.string.orbit_idea_done_badge), style = MaterialTheme.typography.titleMedium,
                                color = colors.onSurfaceVariant,
                            )
                        }
                    }
                } else {
                    Button(
                        onClick = { hideThen(onStart) }, shape = RoundedCornerShape(50),
                        modifier = Modifier.weight(1f).height(56.dp),
                    ) {
                        Icon(orbitIcon("wand-sparkles"), null, Modifier.size(20.dp))
                        Spacer(Modifier.width(8.dp))
                        Text(stringResource(R.string.orbit_idea_start), style = MaterialTheme.typography.titleMedium)
                    }
                }
            }
        }
    }
}

// ---------------------------------------------------------------- Goals and tracking

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun OrbitGoalsPage(orbit: OrbitProfile, data: OrbitTabData, onOpenTask: (String) -> Unit, onDraft: (String) -> Unit,
    openRoot: Boolean, itemId: String?) {
    val who = orbitName(orbit)
    val context = LocalContext.current
    val resources = LocalResources.current
    val action = rememberAction()
    val goals by data.goals.collectAsState()
    val tasks by data.tasks.collectAsState()
    // Each goal's steps in the tasks' own order, found once rather than once per goal row.
    val stepsByGoal = remember(tasks) { tasks.orEmpty().groupBy { it.goalId } }
    val trackingRepository = data.trackingRepository
    val tracking by data.tracking.collectAsState()
    val notesRepository = data.notesRepository
    val goalNotes by data.goalNotes.collectAsState()
    var deletingNote by remember { mutableStateOf<String?>(null) }
    var goalSheet by rememberSaveable(orbit.id) { mutableStateOf<String?>(null) }
    var trackingSheet by remember { mutableStateOf<String?>(null) }
    var confirmDelete by remember { mutableStateOf<String?>(null) }
    var editor by remember { mutableStateOf<OrbitGoalEntity?>(null) }
    if (openRoot) androidx.compose.runtime.SideEffect {
        deletingNote = null
        trackingSheet = null
        confirmDelete = null
        editor = null
        goalSheet = itemId
    }
    // A new goal starts as a message the user finishes in the chat; Orbit then sets it up.
    val newGoal = { onDraft(resources.getString(R.string.orbit_goal_new_message)) }
    // A goal a background task cancelled stays listed, so the user can still read why. Reading the
    // histories of many cancelled goals is kept off the main thread; the last list shows meanwhile.
    val goalList = androidx.compose.runtime.produceState<List<OrbitGoalEntity>?>(null, goals) {
        value = goals?.let { all ->
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
                all.filter { it.state != "CANCELLED" || cancelledInBackground(it) }
            }
        }
    }.value

    TabList(
        title = stringResource(R.string.orbit_tab_goals),
        action = { OrbitCircleButton(orbitIcon("plus"), stringResource(R.string.orbit_goal_create), newGoal) },
    ) {
        when {
            goalList == null -> item(key = "loading") { LinearProgressIndicator(Modifier.fillMaxWidth()) }
            goalList.isEmpty() -> item(key = "goalsEmpty") { Hint(stringResource(R.string.orbit_goals_empty)) }
            else -> items(goalList, key = { it.id }) { goal ->
                val steps = stepsByGoal[goal.id].orEmpty()
                OrbitListRow(
                    icon = orbitIcon(if (goal.state == "ACTIVE") "target" else "circle-pause"),
                    title = goal.title,
                    detail = remember(goal.plan) { OrbitWork.listLine(goal.plan) }.ifBlank { null },
                    meta = goalStateText(goal.state) + " · " +
                        stringResource(R.string.orbit_goal_progress, steps.count { it.state == "DONE" }, steps.size),
                    onClick = { goalSheet = goal.id },
                    showChevron = true,
                )
            }
        }
        item(key = "trackingTitle") { GroupTitle(stringResource(R.string.orbit_tracking_section)) }
        val trackList = tracking
        val active = trackList.orEmpty().filter { it.state == "ACTIVE" }
        val done = trackList.orEmpty().filter { it.state == "DONE" }.take(20)
        if (trackList != null && active.isEmpty()) {
            item(key = "trackingEmpty") { Hint(stringResource(R.string.orbit_tracking_empty, who)) }
        }
        items(active, key = { "t-" + it.id }) { item ->
            val line = item.notes.lastOrNull()?.text ?: item.body
            OrbitListRow(
                orbitIcon("radar"), item.title, remember(line) { OrbitWork.listLine(line) }.ifBlank { null },
                shortDate(item.updatedAt), onClick = { trackingSheet = item.id }, showChevron = true,
            )
        }
        if (done.isNotEmpty()) {
            item(key = "trackingDoneTitle") { GroupTitle(stringResource(R.string.orbit_tracking_done_section)) }
            items(done, key = { "td-" + it.id }) { item ->
                val line = item.notes.lastOrNull()?.text ?: item.body
                OrbitListRow(
                    orbitIcon("circle-check"), item.title, remember(line) { OrbitWork.listLine(line) }.ifBlank { null },
                    shortDate(item.updatedAt), onClick = { trackingSheet = item.id },
                )
            }
        }
    }

    val sheetGoal = goalSheet?.let { id -> goals?.firstOrNull { it.id == id } }
    if (sheetGoal != null) key(sheetGoal.id) {
        val goal = sheetGoal
        OrbitModalBottomSheet(onDismissRequest = { goalSheet = null }) {
            OrbitReaderWindow()
            Column(
                Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).navigationBarsPadding()
                    .padding(horizontal = 20.dp).padding(bottom = 20.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(goal.title, style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.SemiBold)
                Text(goalStateText(goal.state), color = MaterialTheme.colorScheme.onSurfaceVariant)
                if (goal.plan.isNotBlank()) OrbitMarkdownText(goal.plan, style = MaterialTheme.typography.bodyLarge)
                if (goal.state != "CANCELLED") Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilledTonalButton(onClick = { goalSheet = null; editor = goal }) { Text(stringResource(R.string.orbit_goal_edit)) }
                    OutlinedButton(onClick = {
                        action {
                            OrbitGoalRepository(context).update(goal, goal.title, goal.plan, if (goal.state == "ACTIVE") "PAUSED" else "ACTIVE")
                        }
                    }) { Text(stringResource(if (goal.state == "ACTIVE") R.string.pause else R.string.orbit_resume)) }
                }
                val steps = stepsByGoal[goal.id].orEmpty()
                Text(stringResource(R.string.orbit_goal_steps), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                if (steps.isEmpty()) {
                    Text(
                        stringResource(R.string.orbit_goal_steps_help, who), style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                steps.forEach { task ->
                    OrbitListRow(
                        orbitIcon(if (task.state == "DONE") "circle-check" else "circle-dot"), task.title,
                        remember(task.lastObservation) { OrbitWork.listLine(task.lastObservation) }.ifBlank { null }, null,
                        onClick = { goalSheet = null; onOpenTask(task.id) }, showChevron = true,
                    )
                }
                GoalBackgroundHistory(goal, tasks.orEmpty())
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        stringResource(R.string.orbit_goal_notes), style = MaterialTheme.typography.titleMedium,
                        fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f),
                    )
                    if (goal.state != "CANCELLED") {
                        // Progress is logged by telling Orbit; the prompt waits in the chat box.
                        TextButton(onClick = {
                            goalSheet = null
                            onDraft(resources.getString(R.string.orbit_goal_note_draft, goal.title))
                        }) { Text(stringResource(R.string.orbit_goal_note_add)) }
                    }
                }
                val notes = goalNotes?.filter { it.extra == goal.id }?.sortedByDescending { it.createdAt }
                if (notes == null) {
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                } else if (notes.isEmpty()) {
                    Text(
                        stringResource(R.string.orbit_goal_notes_empty, who), style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
                notes.orEmpty().take(20).forEach { note -> GoalNoteCard(note, onDelete = { deletingNote = note.id }) }
                if (notes.orEmpty().size > 20) {
                    Text(
                        stringResource(R.string.orbit_goal_notes_recent), style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                    )
                }
            }
        }
    }

    deletingNote?.let { id ->
        OrbitDialog(
            onDismissRequest = { deletingNote = null },
            title = stringResource(R.string.orbit_goal_note_delete_confirm),
            confirmButton = {
                OrbitDialogAction(destructive = true, onClick = {
                    deletingNote = null
                    action { notesRepository.delete(id) }
                }) { Text(stringResource(R.string.delete)) }
            },
            dismissButton = { OrbitDialogAction(onClick = { deletingNote = null }, secondary = true) { Text(stringResource(R.string.cancel)) } },
        )
    }

    val sheetItem = trackingSheet?.let { id -> tracking?.firstOrNull { it.id == id } }
    if (sheetItem != null) {
        val item = sheetItem
        OrbitModalBottomSheet(onDismissRequest = { trackingSheet = null }) {
            OrbitReaderWindow()
            Column(
                Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).navigationBarsPadding()
                    .padding(horizontal = 20.dp).padding(bottom = 20.dp),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Text(item.title, style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.SemiBold)
                if (item.body.isNotBlank()) OrbitMarkdownText(item.body, style = MaterialTheme.typography.bodyLarge)
                if (item.notes.isNotEmpty()) {
                    Text(stringResource(R.string.orbit_tracking_notes), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                    item.notes.asReversed().forEach { note ->
                        Column {
                            Text(shortDate(note.at), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            OrbitMarkdownText(note.text, style = MaterialTheme.typography.bodyLarge)
                        }
                    }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FilledTonalButton(onClick = {
                        action { trackingRepository.update(item.id, state = if (item.state == "ACTIVE") "DONE" else "ACTIVE") }
                    }) {
                        Text(stringResource(if (item.state == "ACTIVE") R.string.orbit_tracking_complete else R.string.orbit_tracking_reopen))
                    }
                    TextButton(onClick = { confirmDelete = item.id }) {
                        Text(stringResource(R.string.delete), color = MaterialTheme.colorScheme.error)
                    }
                }
            }
        }
    }
    confirmDelete?.let { id ->
        OrbitDialog(
            onDismissRequest = { confirmDelete = null },
            title = stringResource(R.string.orbit_tracking_delete_confirm),
            confirmButton = {
                OrbitDialogAction(destructive = true, onClick = {
                    confirmDelete = null
                    trackingSheet = null
                    action { trackingRepository.delete(id) }
                }) { Text(stringResource(R.string.delete)) }
            },
            dismissButton = { OrbitDialogAction(onClick = { confirmDelete = null }, secondary = true) { Text(stringResource(R.string.cancel)) } },
        )
    }

    val saveGoal = rememberAction(LocalOrbitLeaveGuard.current)
    editor?.let { goal ->
        GoalEditor(
            goal = goal,
            onDismiss = { editor = null },
            onSave = { title, plan ->
                editor = null
                saveGoal { OrbitGoalRepository(context).update(goal, title, plan, goal.state) }
            },
        )
    }
}

private fun cancelledInBackground(goal: OrbitGoalEntity): Boolean = runCatching {
    org.json.JSONArray(goal.backgroundHistory).let { it.length() > 0 && it.getJSONObject(it.length() - 1).optString("action") == "cancel" }
}.getOrDefault(false)

/** Changes background tasks made under the user's delegation, newest first; folded to one line until opened. */
@Composable
private fun GoalBackgroundHistory(goal: OrbitGoalEntity, tasks: List<OrbitTaskEntity>) {
    val history = remember(goal.backgroundHistory) {
        runCatching { org.json.JSONArray(goal.backgroundHistory) }.getOrNull()?.let { all ->
            (all.length() - 1 downTo 0).map { all.getJSONObject(it) }
        }.orEmpty()
    }
    if (history.isEmpty()) return
    var open by remember(goal.id) { mutableStateOf(false) }
    Row(
        Modifier.fillMaxWidth().clickable { open = !open },
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Text(
            stringResource(R.string.orbit_goal_background_history, history.size), style = MaterialTheme.typography.titleMedium,
            fontWeight = FontWeight.SemiBold, modifier = Modifier.weight(1f),
        )
        Icon(orbitIcon(if (open) "chevron-up" else "chevron-down"), contentDescription = null)
    }
    if (!open) return
    val muted = MaterialTheme.colorScheme.onSurfaceVariant
    history.forEach { entry ->
        val date = remember(entry) { java.text.DateFormat.getDateTimeInstance().format(java.util.Date(entry.optLong("at"))) }
        val label = when (entry.optString("action")) {
            "update" -> R.string.orbit_goal_edit
            "pause" -> R.string.pause
            "resume" -> R.string.orbit_resume
            else -> R.string.cancel
        }
        val task = tasks.firstOrNull { it.id == entry.optString("task_id") }?.title
            ?: stringResource(R.string.orbit_goal_change_task_gone)
        Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text("${stringResource(label)} · $task", style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.Medium)
            Text(date, style = MaterialTheme.typography.bodySmall, color = muted)
            Text(entry.optString("reason"), style = MaterialTheme.typography.bodyMedium)
            entry.optString("condition").takeIf { it.isNotBlank() }?.let {
                Text(stringResource(R.string.orbit_goal_change_condition, it), style = MaterialTheme.typography.bodySmall, color = muted)
            }
            entry.optString("resume_when").takeIf { it.isNotBlank() }?.let {
                Text(stringResource(R.string.orbit_goal_resume_when, it), style = MaterialTheme.typography.bodySmall, color = muted)
            }
        }
    }
}

@Composable
private fun goalStateText(state: String) = stringResource(
    when (state) {
        "ACTIVE" -> R.string.orbit_task_active
        "PAUSED" -> R.string.orbit_task_paused
        else -> R.string.orbit_task_cancelled
    }
)

/** A briefing Orbit wrote in the background, or a progress entry; tap to read it all. */
@Composable
private fun GoalNoteCard(note: OrbitBoardRepository.Item, onDelete: () -> Unit) {
    var expanded by rememberSaveable(note.id) { mutableStateOf(false) }
    val briefing = note.state == "BRIEF"
    SoftCard(Modifier.clickable { expanded = !expanded }.animateContentSize()) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Icon(orbitIcon(if (briefing) "mail-open" else "pencil-line"), null, Modifier.size(18.dp),
                tint = MaterialTheme.colorScheme.onSurfaceVariant)
            Spacer(Modifier.width(8.dp))
            Text(
                stringResource(if (briefing) R.string.orbit_goal_note_briefing else R.string.orbit_goal_note_progress) +
                    " · " + shortDate(note.createdAt),
                style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.weight(1f),
            )
            IconButton(onClick = onDelete, modifier = Modifier.size(44.dp)) {
                Icon(orbitIcon("trash-2"), stringResource(R.string.delete), Modifier.size(16.dp),
                    tint = MaterialTheme.colorScheme.onSurfaceVariant)
            }
        }
        if (briefing && note.title.isNotBlank()) {
            Text(note.title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
        }
        val text = note.body
        // Folded, the whole card is the tap that opens it, so links and selection wait until then.
        OrbitMarkdownText(text, maxLines = if (expanded) Int.MAX_VALUE else 4, selectable = expanded, links = expanded)
    }
}

@Composable
private fun GoalEditor(goal: OrbitGoalEntity?, onDismiss: () -> Unit, onSave: (String, String) -> Unit) {
    var title by rememberSaveable { mutableStateOf(goal?.title.orEmpty()) }
    var plan by rememberSaveable { mutableStateOf(goal?.plan.orEmpty()) }
    OrbitLeaveCheck { title == goal?.title.orEmpty() && plan == goal?.plan.orEmpty() }
    OrbitDialog(
        onDismissRequest = onDismiss,
        title = stringResource(if (goal == null) R.string.orbit_goal_create else R.string.orbit_goal_edit),
        text = {
            Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                OutlinedTextField(
                    title, { if (it.length <= 80) title = it }, label = { Text(stringResource(R.string.orbit_goal_title)) },
                    singleLine = true, modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(20.dp),
                )
                OutlinedTextField(
                    plan, { if (it.length <= 8000) plan = it }, minLines = 4, maxLines = 8,
                    label = { Text(stringResource(R.string.orbit_goal_plan)) }, modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(20.dp),
                )
            }
        },
        confirmButton = {
            OrbitDialogAction(enabled = title.isNotBlank(), onClick = { onSave(title, plan) }) { Text(stringResource(android.R.string.ok)) }
        },
        dismissButton = { OrbitDialogAction(onClick = onDismiss, secondary = true) { Text(stringResource(R.string.cancel)) } },
    )
}

// ---------------------------------------------------------------- Builds

/** One row of the Builds tab's first part: a work Orbit saved, a file it made, or a folder of them. */
private sealed interface BuildEntry {
    val key: String
    val time: Long
    val name: String
    val size: Long

    data class Work(val latest: OrbitArtifactVersionEntity, val count: Int) : BuildEntry {
        override val key get() = "work:" + latest.artifactId
        override val time get() = latest.createdAt
        override val name get() = latest.name
        override val size get() = latest.byteCount
    }

    data class Made(val file: com.ai.assistance.operit.features.orbit.OrbitFiles.Entry) : BuildEntry {
        override val key get() = "file:" + file.path
        override val time get() = file.modifiedAt
        override val name get() = file.path.substringAfterLast('/')
        override val size get() = file.size.coerceAtLeast(0)
    }

    /** A folder inside files/, such as the chapters the reading tools copied (files/reading/<book>/text/). */
    data class Folder(val folder: MadeFolder) : BuildEntry {
        override val key get() = "folder:" + folder.path
        override val time get() = folder.modifiedAt
        override val name get() = folder.name
        override val size get() = folder.size
    }
}

/**
 * The Builds tab, like Muse: on top a switch between what Orbit made (its works and files), the
 * Library (the files the user sent Orbit in chat) and System files (all of Orbit's own folder, to
 * look through). Every row has a ⋮ for its actions.
 */
@Composable
private fun OrbitBuildsPage(
    orbit: OrbitProfile,
    data: OrbitTabData,
    filesVersion: Int,
    onOpenTask: (String) -> Unit,
    onOpenFile: (String) -> Unit,
    onDraft: (String) -> Unit,
    onQuoteFiles: (List<java.io.File>) -> Unit,
    openRoot: Boolean,
    /** With [openRoot]: what to open under System files, as OrbitNavigation.SystemFile names it; null for the page's own top. */
    place: String?,
) {
    val who = orbitName(orbit)
    val context = LocalContext.current
    val resources = LocalResources.current
    val versions by data.versions.collectAsState()
    var openArtifact by rememberSaveable(orbit.id) { mutableStateOf<String?>(null) }
    // 0: what Orbit made; 1: the Library of what the user sent; 2: all of Orbit's own folder, to look through.
    var section by rememberSaveable(orbit.id) { mutableIntStateOf(0) }
    // The folder shown in section 0, relative to files/; "" is the top, with the works and pins.
    var madeFolder by rememberSaveable(orbit.id) { mutableStateOf("") }
    // Each part keeps the order it was last set to; all three are read together, so a part never
    // shows with another part's order.
    val sortPreferences = remember(context) { BuildSortPreferences.getInstance(context) }
    val sorts by remember(sortPreferences) { sortPreferences.observeAll() }
        .collectAsState(BuildSortPreferences.defaults)
    // The folder shown in section 2, relative to Orbit's folder; "" is the top.
    var folder by rememberSaveable(orbit.id) { mutableStateOf("") }
    // Every file opens in Orbit first: its own viewer, or a page to open it in another app or share it.
    var previewFile by remember { mutableStateOf<java.io.File?>(null) }
    // The folder a path in the chat led to: back leaves it for the chat instead of going up. Only until the tab is left.
    var cameTo by remember(orbit.id) { mutableStateOf<String?>(null) }
    // Set before anything below reads it, so the page starts there: no other part shows, loads or slides away first.
    if (openRoot) {
        openArtifact = null
        madeFolder = ""
        if (place == null) {
            folder = ""
            section = 0
            cameTo = null
        } else {
            // A folder's place ends with "/", so this is the folder itself, or the one the file is in.
            folder = place.substringBeforeLast('/', "")
            section = 2
            cameTo = folder
            previewFile = if (place.endsWith('/')) null
                else java.io.File(OrbitPreferences.getInstance(context).orbitDir(orbit.id), place)
        }
    }
    val sort = sorts[section]
    var folderReload by remember { mutableIntStateOf(0) }
    // The task copies in tasks/ change in the background; the top folder and tasks/ follow them.
    val taskCopies by remember(orbit.id) {
        com.ai.assistance.operit.features.orbit.OrbitTaskFiles.versions
            .map { it[orbit.id] ?: 0 }.distinctUntilChanged()
    }.collectAsState(0)
    val tasksFolder = com.ai.assistance.operit.features.orbit.OrbitFiles.TASKS
    val taskCopiesVersion = if (section == 2 && (folder.isEmpty() || folder == tasksFolder ||
            folder.startsWith("$tasksFolder/"))) taskCopies else 0
    // Which folder the rows belong to, so another folder's rows never show under this one's path.
    val folderRows by produceState(data.systemRows, orbit.id, folder, folderReload, filesVersion, section, taskCopiesVersion) {
        if (section != 2) return@produceState
        val shown = folder
        val root = OrbitPreferences.getInstance(context).orbitDir(orbit.id)
        // A folder gone while open (tasks/ once the last task ended) goes up to the nearest one still there.
        val still = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
            generateSequence(shown) { if (it.isEmpty()) null else it.substringBeforeLast('/', "") }
                .first { it.isEmpty() || java.io.File(root, it).isDirectory }
        }
        if (still != shown) { folder = still; return@produceState }
        value = shown to try {
            Result.success(listOrbitFolder(root, shown))
        } catch (e: CancellationException) { throw e } catch (e: Exception) { Result.failure(e) }
            .also { data.systemRows = shown to it }
    }
    // Back goes up one folder, the rows following the swipe.
    val folderBack = rememberOrbitBackMotion()
    // The list's place in each folder, so going back up returns to where the user was; a new folder starts at the top.
    val tabList = androidx.compose.foundation.lazy.rememberLazyListState()
    // Kept with the page, and saved too, so every folder's place comes back after the system closed the app.
    val folderPlaces = rememberSaveable(
        orbit.id,
        saver = listSaver<MutableMap<String, Pair<Int, Int>>, Any>(
            // Only the shown folder and those above it are saved: those are the ones going back reaches.
            save = { places ->
                val made = MADE_PLACE + madeFolder
                places.filterKeys {
                    it.isEmpty() || it == folder || folder.startsWith("$it/") ||
                        it == MADE_PLACE || it == made || made.startsWith("$it/")
                }
                    .flatMap { (path, at) -> listOf(path, at.first, at.second) }
            },
            restore = { saved ->
                data.folderPlaces.apply {
                    if (isEmpty()) saved.chunked(3).forEach { (path, index, offset) -> put(path as String, index as Int to offset as Int) }
                }
            },
        ),
    ) { data.folderPlaces }
    if (openRoot && place != null) SideEffect { folderPlaces[folder] = 0 to 0 }
    fun openFolder(next: String) {
        if (next == folder) return
        // A folder entered fresh starts at the top; one gone back up to keeps its own place.
        if (next.length > folder.length || next !in folderPlaces) folderPlaces[next] = 0 to 0
        folder = next
    }
    // The made files' folders keep their places beside the system ones, under their own names.
    fun openMadeFolder(next: String) {
        if (next == madeFolder) return
        val place = MADE_PLACE + next
        if (next.length > madeFolder.length || place !in folderPlaces) folderPlaces[place] = 0 to 0
        madeFolder = next
    }
    val folderMotion = Modifier.graphicsLayer {
        val p = folderBack.progress
        translationX = p * 48.dp.toPx()
        alpha = 1f - 0.3f * p
    }
    // files/ in Orbit's folder: things made for the user (reports, voice messages, shared files).
    val orbitFiles = remember(orbit.id) { com.ai.assistance.operit.features.orbit.OrbitFiles.of(context, orbit.id) }
    var filesReload by remember { mutableIntStateOf(0) }
    // Chat can change these files while another tab is open. Keep their rows during the refresh.
    val madeShown = section == 0
    val madeFiles by produceState(data.madeFiles, orbit.id, filesReload, filesVersion, madeShown) {
        if (!madeShown) return@produceState
        value = try {
            Result.success(orbitFiles.list().filter { it.path.startsWith("files/") })
        } catch (e: CancellationException) { throw e } catch (e: Exception) { Result.failure(e) }
            .also { data.madeFiles = it }
    }
    // Only a folder read successfully takes part; an error page keeps the old place for after a retry.
    val folderReady = section == 2 && folderRows?.first == folder && folderRows?.second?.isSuccess == true
    // Works come from the database apart from the files; the place waits for both, so it is not
    // applied to a list still loading.
    val madeReady = section == 0 && madeFiles?.isSuccess == true && versions != null
    val placeKey = when (section) {
        0 -> MADE_PLACE + madeFolder
        2 -> folder
        else -> null
    }
    // Shown, a folder goes to its place and keeps it up to date, also for switching to another section and back.
    // With no place kept (the app was closed by the system meanwhile), the list stays where it was saved.
    LaunchedEffect(placeKey, folderReady || madeReady) {
        if (placeKey == null || !(folderReady || madeReady)) return@LaunchedEffect
        folderPlaces[placeKey]?.let { (index, offset) -> tabList.scrollToItem(index, offset) }
        androidx.compose.runtime.snapshotFlow { tabList.firstVisibleItemIndex to tabList.firstVisibleItemScrollOffset }
            .collect { folderPlaces[placeKey] = it }
    }
    OrbitBackHandler(
        folderBack,
        enabled = (section == 2 && folder.isNotEmpty() && folder != cameTo) || (section == 0 && madeFolder.isNotEmpty()),
    ) {
        if (section == 0) openMadeFolder(madeFolder.substringBeforeLast('/', ""))
        else openFolder(folder.substringBeforeLast('/', ""))
    }
    val pins by produceState(data.pins, orbit.id, filesReload, filesVersion, madeShown) {
        if (!madeShown) return@produceState
        value = try { orbitFiles.pins() } catch (e: CancellationException) { throw e } catch (e: Exception) { emptyList() }
            .also { data.pins = it }
    }
    var uploadsReload by remember { mutableIntStateOf(0) }
    // Read when the Library is shown, and again each time it is opened, so new uploads appear.
    val uploads by produceState(data.uploads, orbit.id, uploadsReload, section) {
        if (section != 1) return@produceState
        value = try {
            Result.success(com.ai.assistance.operit.features.orbit.OrbitUploads.list(context, orbit.id))
        } catch (e: CancellationException) { throw e } catch (e: Exception) { Result.failure(e) }
            .also { data.uploads = it }
    }
    var deletingUpload by remember { mutableStateOf<com.ai.assistance.operit.features.orbit.OrbitUploads.Upload?>(null) }
    // Deleting a made file is permanent, so it asks first.
    var deletingMade by remember { mutableStateOf<String?>(null) }
    fun viewFile(fileOf: () -> java.io.File) {
        val file = runCatching(fileOf).getOrNull()
        if (file != null && file.isFile) previewFile = file
        else openOrbitFile(context, fileOf = fileOf)
    }
    val action = rememberAction()
    // Quotes one file in the chat; the file is found off the main thread, as opening does.
    fun quote(fileOf: () -> java.io.File) = action {
        val file = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) { fileOf() }
        onQuoteFiles(listOf(file))
    }
    // Pinned files first, in pin order (at the top every pinned file, inside a folder its own);
    // then folders; then works and files in the chosen order.
    val made = madeFiles?.getOrNull()
    val madeSort = sorts[0]
    val entries = remember(versions, made, pins, madeFolder, madeSort, madeShown) {
        if (!madeShown) return@remember emptyList<BuildEntry>()
        val fileList = made.orEmpty()
        val (folders, own) = madeFolderView(fileList, madeFolder)
        val order = buildOrder<BuildEntry>(madeSort, { it.name }, { it.time }, { it.size }, { it is BuildEntry.Folder })
        val (pinnedOwn, rest) = own.partition { it.path in pins }
        if (madeFolder.isEmpty()) {
            val workRows = versions.orEmpty().groupBy { it.artifactId }.values
                .map { group -> BuildEntry.Work(group.maxBy { it.createdAt }, group.size) }
            val pinned = fileList.filter { it.path in pins }.sortedBy { pins.indexOf(it.path) }.map { BuildEntry.Made(it) }
            pinned + (rest.map { BuildEntry.Made(it) } +
                folders.map { BuildEntry.Folder(it) } + workRows).sortedWith(order)
        } else {
            pinnedOwn.sortedBy { pins.indexOf(it.path) }.map { BuildEntry.Made(it) } +
                (rest.map { BuildEntry.Made(it) } + folders.map { BuildEntry.Folder(it) }).sortedWith(order)
        }
    }
    // A folder emptied meanwhile (its last file deleted) is left at once for the nearest one still there.
    val madeGone = madeShown && madeFolder.isNotEmpty() && made != null && entries.isEmpty()
    LaunchedEffect(madeGone) {
        if (madeGone && made != null) openMadeFolder(nearestMadeFolder(made, madeFolder))
    }
    val uploadsSort = sorts[1]
    val uploadsShown = remember(uploads, uploadsSort) {
        uploads?.map { list -> list.sortedWith(buildOrder(uploadsSort, { it.name }, { it.addedAt }, { it.size })) }
    }
    val systemSort = sorts[2]
    val systemShown = remember(folderRows, systemSort) {
        folderRows?.let { (path, rows) ->
            path to rows.map { list ->
                list.sortedWith(buildOrder(systemSort, { it.name }, { it.modifiedAt }, { it.size }, { it.folder }))
            }
        }
    }

    val history = openArtifact?.let { id -> versions.orEmpty().filter { it.artifactId == id }.sortedByDescending { it.createdAt } }
    // Keeps the work on screen while its page slides away.
    var shownHistory by remember(orbit.id) { mutableStateOf(history) }
    SideEffect { if (!history.isNullOrEmpty()) shownHistory = history }
    // The order sits at the header's top right; a work's page over the list has no use for it.
    val setHeaderAction = LocalOrbitTabHeaderAction.current
    val shownSort by rememberUpdatedState(sort)
    val shownRecentLabel by rememberUpdatedState(if (section == 1) R.string.orbit_builds_sort_added else R.string.orbit_builds_sort_time)
    val chooseSort by rememberUpdatedState { chosen: BuildSort ->
        val part = section
        action { sortPreferences.set(part, chosen) }
    }
    // Read by the button itself, in the same frame the page changes; a work's page sliding away
    // still covers the list, so the order waits until it is gone.
    val detailSlide = remember(orbit.id) { androidx.compose.animation.core.Animatable(if (history.isNullOrEmpty()) 1f else 0f) }
    val sortShown by rememberUpdatedState(history.isNullOrEmpty())
    DisposableEffect(setHeaderAction) {
        setHeaderAction?.invoke {
            if (sortShown && detailSlide.value >= 1f) BuildSortButton(shownSort, shownRecentLabel) { chooseSort(it) }
        }
        onDispose { setHeaderAction?.invoke(null) }
    }
    // The list stays under an open work's page, hidden from screen readers while covered.
    Box(Modifier.fillMaxSize().then(if (!history.isNullOrEmpty()) Modifier.clearAndSetSemantics { } else Modifier)) {
    TabList(title = null, state = tabList) {
        item(key = "sections") { BuildSections(section) { section = it } }
        if (section == 0) {
            val works = versions
            val files = madeFiles
            if (works == null || files == null) {
                item(key = "loading") { LinearProgressIndicator(Modifier.fillMaxWidth()) }
            } else {
                if (madeFolder.isNotEmpty()) item(key = "made-path") {
                    Box(folderMotion) { SystemPath(stringResource(R.string.orbit_builds_made), madeFolder) { openMadeFolder(it) } }
                }
                if (files.isFailure) item(key = "files-failed") {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text(stringResource(R.string.orbit_file_load_failed), color = MaterialTheme.colorScheme.onSurfaceVariant,
                            modifier = Modifier.weight(1f))
                        TextButton(onClick = { filesReload++ }) { Text(stringResource(R.string.orbit_memory_retry)) }
                    }
                }
                // An emptied folder is left at once (above), so the hint is only for the top.
                if (entries.isEmpty() && files.isSuccess && madeFolder.isEmpty()) item(key = "empty") {
                    Hint(stringResource(R.string.orbit_builds_made_empty, who))
                }
                items(entries, key = { it.key }) { entry ->
                    Box(folderMotion) {
                    when (entry) {
                        is BuildEntry.Folder -> BuildRow(
                            tile = { FolderTile() },
                            title = entry.folder.name,
                            subtitle = androidx.compose.ui.res.pluralStringResource(
                                R.plurals.orbit_builds_folder_files, entry.folder.count, entry.folder.count) +
                                " · " + shortDate(entry.folder.modifiedAt),
                            onClick = { openMadeFolder(entry.folder.path) },
                        ) { close ->
                            DropdownMenuItem(text = { Text(stringResource(R.string.orbit_file_open)) },
                                onClick = { close(); openMadeFolder(entry.folder.path) })
                        }
                        is BuildEntry.Work -> {
                            // A task's result shows as the file it is, like the others; its page keeps the versions.
                            val latest = entry.latest
                            val isImage = com.ai.assistance.operit.features.orbit.OrbitFiles.kindOf(latest.name) ==
                                com.ai.assistance.operit.features.orbit.OrbitFiles.Kind.IMAGE
                            // A new version starts without the old one's picture.
                            val image by key(latest.id) {
                                produceState<java.io.File?>(null, isImage) {
                                    value = if (!isImage) null else kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                                        runCatching {
                                            val root = OrbitPreferences.getInstance(context).orbitDir(orbit.id).canonicalFile
                                            java.io.File(root, latest.relativePath).canonicalFile
                                                .takeIf { it.toPath().startsWith(root.toPath()) && it.isFile }
                                        }.getOrNull()
                                    }
                                }
                            }
                            BuildRow(
                                tile = { FileTile(latest.name, image = image, imageExpected = isImage) },
                                title = latest.name,
                                subtitle = typeLabel(latest.name) +
                                    (if (entry.count > 1) " · " + stringResource(R.string.orbit_builds_versions, entry.count) else "") +
                                    " · " + shortDate(latest.createdAt),
                                versioned = true,
                                onClick = { openArtifact = entry.latest.artifactId },
                            ) { close ->
                                DropdownMenuItem(text = { Text(stringResource(R.string.orbit_file_open)) },
                                    onClick = { close(); openArtifact = entry.latest.artifactId })
                                DropdownMenuItem(text = { Text(stringResource(R.string.orbit_artifact_source)) },
                                    onClick = { close(); onOpenTask(entry.latest.taskId) })
                                DropdownMenuItem(text = { Text(stringResource(R.string.orbit_artifact_revise)) }, onClick = {
                                    close(); onDraft(resources.getString(R.string.orbit_build_continue_draft, entry.latest.name))
                                })
                                DropdownMenuItem(text = { Text(stringResource(R.string.orbit_quote_menu)) }, onClick = {
                                    close()
                                    val version = entry.latest
                                    quote {
                                        val root = OrbitPreferences.getInstance(context).orbitDir(orbit.id).canonicalFile
                                        java.io.File(root, version.relativePath).canonicalFile.also {
                                            require(it.toPath().startsWith(root.toPath())) { "Not one of Orbit's files" }
                                        }
                                    }
                                })
                            }
                        }
                        is BuildEntry.Made -> {
                            val file = entry.file
                            val name = file.path.substringAfterLast('/')
                            val pinned = file.path in pins
                            val isImage = com.ai.assistance.operit.features.orbit.OrbitFiles.kindOf(file.path) ==
                                com.ai.assistance.operit.features.orbit.OrbitFiles.Kind.IMAGE
                            // Only pictures need the file; the safety checks touch the disk, so they run off the main thread.
                            val image by produceState<java.io.File?>(null, file.path, file.modifiedAt, isImage) {
                                value = if (!isImage) null else kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                                    runCatching { orbitFiles.fileFor(file.path) }.getOrNull()
                                }
                            }
                            BuildRow(
                                tile = { FileTile(name, image = image, imageExpected = isImage) },
                                title = name,
                                subtitle = typeLabel(name) + " · " + shortDate(file.modifiedAt),
                                pinned = pinned,
                                onClick = {
                                    // A web page opens as a page; its source is in the menu.
                                    if (OrbitWebPreview.canShow(file.path)) viewFile { orbitFiles.fileFor(file.path) }
                                    else if (com.ai.assistance.operit.features.orbit.OrbitFiles.isText(file.path)) onOpenFile(file.path)
                                    else viewFile { orbitFiles.fileFor(file.path) }
                                },
                            ) { close ->
                                if (OrbitWebPreview.canShow(file.path)) {
                                    DropdownMenuItem(text = { Text(stringResource(R.string.orbit_file_view_source)) },
                                        onClick = { close(); onOpenFile(file.path) })
                                }
                                DropdownMenuItem(
                                    text = { Text(stringResource(if (pinned) R.string.orbit_library_unpin else R.string.orbit_library_pin)) },
                                    onClick = { close(); action { orbitFiles.setPinned(file.path, !pinned); filesReload++ } },
                                )
                                DropdownMenuItem(text = { Text(stringResource(R.string.orbit_file_share)) },
                                    onClick = { close(); shareOrbitFile(context) { orbitFiles.fileFor(file.path) } })
                                DropdownMenuItem(text = { Text(stringResource(R.string.orbit_quote_menu)) },
                                    onClick = { close(); quote { orbitFiles.fileFor(file.path) } })
                                DropdownMenuItem(
                                    text = { Text(stringResource(R.string.orbit_file_delete), color = MaterialTheme.colorScheme.error) },
                                    onClick = { close(); deletingMade = file.path },
                                )
                            }
                        }
                    }
                    }
                }
            }
        } else if (section == 1) {
            val result = uploadsShown
            val list = result?.getOrNull()
            when {
                result == null -> item(key = "uploads-loading") { LinearProgressIndicator(Modifier.fillMaxWidth()) }
                list == null -> item(key = "uploads-failed") {
                    Column(Modifier.fillMaxWidth().padding(vertical = 16.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                        Text(stringResource(R.string.orbit_file_load_failed), color = MaterialTheme.colorScheme.onSurfaceVariant)
                        TextButton(onClick = { uploadsReload++ }) { Text(stringResource(R.string.orbit_memory_retry)) }
                    }
                }
                else -> {
                    item(key = "uploads-usage") { UploadsUsage(who, list.sumOf { it.size }) }
                    if (list.isEmpty()) item(key = "uploads-empty") { Hint(stringResource(R.string.orbit_uploads_empty, who)) }
                    items(list, key = { "upload:" + it.file.absolutePath }) { upload ->
                        val isImage = com.ai.assistance.operit.features.orbit.OrbitFiles.kindOf(upload.name) ==
                            com.ai.assistance.operit.features.orbit.OrbitFiles.Kind.IMAGE
                        BuildRow(
                            tile = { FileTile(upload.name, image = upload.file.takeIf { isImage }, imageExpected = isImage) },
                            title = upload.name,
                            subtitle = typeLabel(upload.name) + " · " +
                                android.text.format.Formatter.formatShortFileSize(context, upload.size) +
                                " · " + shortDate(upload.addedAt),
                            onClick = { viewFile { upload.file } },
                        ) { close ->
                            DropdownMenuItem(text = { Text(stringResource(R.string.orbit_file_open)) },
                                onClick = { close(); viewFile { upload.file } })
                            DropdownMenuItem(text = { Text(stringResource(R.string.orbit_file_share)) },
                                onClick = { close(); shareOrbitFile(context) { upload.file } })
                            DropdownMenuItem(text = { Text(stringResource(R.string.orbit_quote_menu)) },
                                onClick = { close(); onQuoteFiles(listOf(upload.file)) })
                            DropdownMenuItem(
                                text = { Text(stringResource(R.string.orbit_file_delete), color = MaterialTheme.colorScheme.error) },
                                onClick = { close(); deletingUpload = upload },
                            )
                        }
                    }
                }
            }
        } else {
            item(key = "system-path") {
                Column(folderMotion, verticalArrangement = Arrangement.spacedBy(6.dp)) {
                    if (folder.isEmpty()) {
                        Text(stringResource(R.string.orbit_system_hint, who), style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                    SystemPath(who, folder) { openFolder(it) }
                }
            }
            val rows = systemShown?.takeIf { it.first == folder }?.second
            val list = rows?.getOrNull()
            when {
                rows == null -> item(key = "system-loading") { LinearProgressIndicator(folderMotion.fillMaxWidth()) }
                list == null -> item(key = "system-failed") {
                    Column(folderMotion.fillMaxWidth().padding(vertical = 16.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                        Text(stringResource(R.string.orbit_file_load_failed), color = MaterialTheme.colorScheme.onSurfaceVariant)
                        TextButton(onClick = { folderReload++ }) { Text(stringResource(R.string.orbit_memory_retry)) }
                    }
                }
                list.isEmpty() -> item(key = "system-empty") { Box(folderMotion) { Hint(stringResource(R.string.orbit_system_empty)) } }
                else -> items(list, key = { "system:" + it.path }) { entry ->
                    val isImage = !entry.folder && com.ai.assistance.operit.features.orbit.OrbitFiles.kindOf(entry.name) ==
                        com.ai.assistance.operit.features.orbit.OrbitFiles.Kind.IMAGE
                    Box(folderMotion) {
                        BuildRow(
                            tile = { if (entry.folder) FolderTile() else FileTile(entry.name, image = entry.file.takeIf { isImage }, imageExpected = isImage) },
                            title = entry.name,
                            subtitle = if (entry.folder) {
                                stringResource(R.string.orbit_system_folder) + " · " + shortDate(entry.modifiedAt)
                            } else {
                                typeLabel(entry.name) + " · " + android.text.format.Formatter.formatShortFileSize(context, entry.size) +
                                    " · " + shortDate(entry.modifiedAt)
                            },
                            onClick = { if (entry.folder) openFolder(entry.path) else viewFile { entry.file } },
                        ) { close ->
                            if (!entry.folder) {
                                DropdownMenuItem(text = { Text(stringResource(R.string.orbit_file_open)) },
                                    onClick = { close(); viewFile { entry.file } })
                                DropdownMenuItem(text = { Text(stringResource(R.string.orbit_file_share)) },
                                    onClick = { close(); shareOrbitFile(context) { entry.file } })
                                DropdownMenuItem(text = { Text(stringResource(R.string.orbit_quote_menu)) },
                                    onClick = { close(); onQuoteFiles(listOf(entry.file)) })
                            }
                            DropdownMenuItem(text = { Text(stringResource(R.string.orbit_system_copy_path)) }, onClick = {
                                close()
                                context.getSystemService(android.content.ClipboardManager::class.java)
                                    ?.setPrimaryClip(android.content.ClipData.newPlainText("path", entry.file.absolutePath))
                                showToast(context, resources.getString(R.string.copied_to_clipboard))
                            })
                        }
                    }
                }
            }
        }
    }
    }
    deletingUpload?.let { upload ->
        OrbitDialog(
            onDismissRequest = { deletingUpload = null },
            title = stringResource(R.string.orbit_uploads_delete_title),
            text = { Text(stringResource(R.string.orbit_uploads_delete_text, upload.name)) },
            confirmButton = {
                OrbitDialogAction(destructive = true, onClick = {
                    deletingUpload = null
                    action {
                        try {
                            com.ai.assistance.operit.features.orbit.OrbitUploads.delete(context, orbit.id, upload)
                        } finally {
                            uploadsReload++
                        }
                    }
                }) { Text(stringResource(R.string.orbit_file_delete)) }
            },
            dismissButton = { OrbitDialogAction(onClick = { deletingUpload = null }, secondary = true) { Text(stringResource(R.string.cancel)) } },
        )
    }
    deletingMade?.let { path ->
        OrbitDialog(
            onDismissRequest = { deletingMade = null },
            title = stringResource(R.string.orbit_file_delete_title),
            text = { Text(path.substringAfterLast('/') + "\n" + stringResource(R.string.orbit_file_delete_text)) },
            confirmButton = {
                OrbitDialogAction(destructive = true, onClick = {
                    deletingMade = null
                    action {
                        try {
                            orbitFiles.delete(path)
                            showToast(context, resources.getString(R.string.orbit_file_deleted))
                        } finally {
                            filesReload++
                        }
                    }
                }) { Text(stringResource(R.string.orbit_file_delete)) }
            },
            dismissButton = { OrbitDialogAction(onClick = { deletingMade = null }, secondary = true) { Text(stringResource(R.string.cancel)) } },
        )
    }
    // A work's page slides in over the list; the back swipe slides it away under the finger.
    OrbitCoverPage(visible = !history.isNullOrEmpty(), onDismiss = { openArtifact = null }, progress = detailSlide) {
        (history?.takeIf { it.isNotEmpty() } ?: shownHistory)?.takeIf { it.isNotEmpty() }?.let { shown ->
            Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
                key(shown.first().artifactId) {
                    BuildDetail(orbit, data, shown, onBack = { openArtifact = null }, onOpenTask = onOpenTask, onDraft = onDraft)
                }
            }
        }
    }
    previewFile?.let { file -> OrbitMediaPreview.Screen(file) { previewFile = null } }
}

/** The switch at the top of the Builds tab: what Orbit made, the Library of what the user sent, or Orbit's own files. */
@Composable
private fun BuildSections(selected: Int, onSelect: (Int) -> Unit) {
    val colors = MaterialTheme.colorScheme
    Surface(
        shape = RoundedCornerShape(50), color = colors.surface,
        border = BorderStroke(1.dp, colors.outlineVariant.copy(alpha = 0.6f)),
        modifier = Modifier.fillMaxWidth().padding(bottom = 4.dp),
    ) {
        Row(Modifier.padding(6.dp)) {
            listOf(R.string.orbit_builds_made, R.string.orbit_builds_uploads, R.string.orbit_builds_system).forEachIndexed { index, label ->
                val chosen = index == selected
                Surface(
                    onClick = { onSelect(index) },
                    shape = RoundedCornerShape(50),
                    color = if (chosen) colors.onSurface.copy(alpha = 0.07f) else Color.Transparent,
                    modifier = Modifier.weight(1f).height(48.dp).semantics { this.selected = chosen },
                ) {
                    Box(contentAlignment = Alignment.Center) {
                        Text(
                            stringResource(label), style = MaterialTheme.typography.titleMedium,
                            color = if (chosen) colors.onSurface else colors.onSurfaceVariant,
                            maxLines = 1, overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
            }
        }
    }
}

/** Where the made files' folders keep their list places, apart from the system folders' paths. */
private const val MADE_PLACE = "\u0000made:"

/**
 * The order of the shown part: a round button at the header's top right; tapping it picks another.
 * [recentLabel] names the newest-first order: the Library orders by when a file was added.
 */
@Composable
private fun BuildSortButton(selected: BuildSort, recentLabel: Int, onSelect: (BuildSort) -> Unit) {
    val colors = MaterialTheme.colorScheme
    var open by remember { mutableStateOf(false) }
    @Composable
    fun label(sort: BuildSort) = stringResource(
        when (sort) {
            BuildSort.TIME -> recentLabel
            BuildSort.NAME -> R.string.orbit_builds_sort_name
            BuildSort.SIZE -> R.string.orbit_builds_sort_size
            BuildSort.TYPE -> R.string.orbit_builds_sort_type
        }
    )
    Box {
        OrbitCircleButton(
            icon = orbitIcon("arrow-up-down"),
            contentDescription = stringResource(R.string.orbit_builds_sort_current, label(selected)),
            onClick = { open = true },
        )
        OrbitDropdownMenu(expanded = open, onDismissRequest = { open = false }) {
            BuildSort.entries.forEach { sort ->
                DropdownMenuItem(
                    text = { Text(label(sort)) },
                    trailingIcon = {
                        if (sort == selected) Icon(orbitIcon("check"), null, Modifier.size(18.dp), tint = colors.primary)
                    },
                    onClick = { open = false; if (sort != selected) onSelect(sort) },
                    modifier = Modifier.semantics { this.selected = sort == selected },
                )
            }
        }
    }
}

/** One file or folder in Orbit's own folder. [path] is relative to it. */
internal data class SystemEntry(
    val name: String,
    val path: String,
    val file: java.io.File,
    val folder: Boolean,
    val size: Long,
    val modifiedAt: Long,
)

/** Lists [relative] inside Orbit's folder [root], unordered: the page orders it. Never reads outside [root]. */
internal suspend fun listOrbitFolder(root: java.io.File, relative: String): List<SystemEntry> =
    kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
        val base = root.canonicalFile
        val dir = (if (relative.isEmpty()) base else java.io.File(base, relative)).canonicalFile
        require(dir.toPath().startsWith(base.toPath()) && dir.isDirectory) { "Not one of Orbit's folders: $relative" }
        val children = dir.listFiles() ?: throw java.io.IOException("Cannot read $relative")
        // Leaving the folder stops reading a big one part way.
        val context = kotlinx.coroutines.currentCoroutineContext()
        val rows = children.mapNotNull { child ->
            context.ensureActive()
            // A link pointing out of Orbit's folder is left out.
            val real = runCatching { child.canonicalFile }.getOrNull() ?: return@mapNotNull null
            if (!real.toPath().startsWith(base.toPath())) return@mapNotNull null
            val isFolder = real.isDirectory
            SystemEntry(
                name = child.name,
                path = if (relative.isEmpty()) child.name else "$relative/${child.name}",
                file = real,
                folder = isFolder,
                size = if (isFolder) 0L else real.length(),
                modifiedAt = real.lastModified(),
            )
        }
        context.ensureActive()
        rows
    }

/** Where the system files list is: Orbit's name, then each folder; tapping one goes back up to it. */
@Composable
private fun SystemPath(who: String, folder: String, onGo: (String) -> Unit) {
    val colors = MaterialTheme.colorScheme
    val parts = if (folder.isEmpty()) emptyList() else folder.split('/')
    // A new path starts scrolled to its end, wherever the last one was dragged to.
    val scroll = remember(folder) { androidx.compose.foundation.ScrollState(0) }
    // Scrolled from the end, so the deepest folder stays in sight.
    Row(Modifier.fillMaxWidth().horizontalScroll(scroll, reverseScrolling = true), verticalAlignment = Alignment.CenterVertically) {
        (listOf(who) + parts).forEachIndexed { index, name ->
            if (index > 0) {
                Icon(orbitIcon("chevron-right"), null, Modifier.size(16.dp), tint = colors.onSurfaceVariant)
            }
            val last = index == parts.size
            Text(
                name,
                style = MaterialTheme.typography.titleSmall,
                color = if (last) colors.onSurface else colors.onSurfaceVariant,
                maxLines = 1,
                modifier = Modifier.clip(RoundedCornerShape(8.dp))
                    .then(if (last) Modifier else Modifier.clickable { onGo(parts.take(index).joinToString("/")) })
                    .padding(horizontal = 6.dp, vertical = 6.dp),
            )
        }
    }
}

/** The tile in front of a folder. */
@Composable
private fun FolderTile() {
    val colors = MaterialTheme.colorScheme
    Box(
        contentAlignment = Alignment.Center,
        modifier = Modifier.size(48.dp).clip(RoundedCornerShape(12.dp)).background(colors.primary.copy(alpha = 0.12f)),
    ) {
        Icon(orbitIcon("folder"), null, Modifier.size(24.dp), tint = colors.primary)
    }
}

/** How much of the Library's room is used, and what happens when it is full. */
@Composable
private fun UploadsUsage(who: String, used: Long) {
    val context = LocalContext.current
    val resources = LocalResources.current
    val preferences = remember { com.ai.assistance.operit.data.preferences.OrbitPreferences.getInstance(context) }
    val settings by preferences.settingsFlow.collectAsState(initial = preferences.loadedSnapshot())
    val limit = (settings?.libraryLimitGb ?: com.ai.assistance.operit.data.preferences.OrbitSettings.DEFAULT_LIBRARY_LIMIT_GB) *
        1024L * 1024 * 1024
    val autoDelete = settings?.libraryAutoDelete ?: true
    SoftCard {
        Text(
            stringResource(
                R.string.orbit_uploads_used,
                android.text.format.Formatter.formatShortFileSize(context, used),
                android.text.format.Formatter.formatShortFileSize(context, limit),
            ),
            style = MaterialTheme.typography.titleMedium,
        )
        LinearProgressIndicator(progress = { (used.toDouble() / limit).toFloat().coerceIn(0f, 1f) }, modifier = Modifier.fillMaxWidth())
        Text(
            stringResource(if (autoDelete) R.string.orbit_uploads_hint else R.string.orbit_uploads_hint_kept, who),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
        )
    }
}

/** One row of the Builds tab: a tile, the name and one line below it, and a ⋮ with its actions. */
@Composable
private fun BuildRow(
    tile: @Composable () -> Unit,
    title: String,
    subtitle: String,
    onClick: () -> Unit,
    pinned: Boolean = false,
    /** A task's result, kept with its versions: a small clock beside the name sets it apart from a plain file. */
    versioned: Boolean = false,
    menu: @Composable ColumnScope.(close: () -> Unit) -> Unit,
) {
    val colors = MaterialTheme.colorScheme
    var open by remember { mutableStateOf(false) }
    Row(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp)).clickable(onClick = onClick)
            .padding(start = 4.dp, top = 8.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        tile()
        Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(
                    title, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f, fill = false),
                )
                if (versioned) {
                    Icon(orbitIcon("history"), stringResource(R.string.orbit_builds_has_versions),
                        Modifier.padding(start = 6.dp).size(16.dp), tint = colors.onSurfaceVariant)
                }
                if (pinned) {
                    Icon(orbitIcon("pin"), stringResource(R.string.orbit_library_pinned),
                        Modifier.padding(start = 6.dp).size(16.dp), tint = colors.onSurfaceVariant)
                }
            }
            Text(
                subtitle, style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant.copy(alpha = 0.8f),
                maxLines = 1, overflow = TextOverflow.Ellipsis,
            )
        }
        Box {
            IconButton(onClick = { open = true }) {
                Icon(orbitIcon("ellipsis-vertical"), stringResource(R.string.orbit_library_more_actions), Modifier.size(20.dp),
                    tint = colors.onSurfaceVariant)
            }
            OrbitDropdownMenu(expanded = open, onDismissRequest = { open = false }) { menu { open = false } }
        }
    }
}

/** A file's type as shown under its name: the extension in capitals, or a word for a file without one. */
@Composable
internal fun typeLabel(name: String): String =
    name.substringAfterLast('.', "").uppercase().take(6).ifEmpty { stringResource(R.string.orbit_library_other) }

/**
 * The picture in front of a file: a picture's own preview; for a document, a small page with a
 * folded corner and its type on it, like a red PDF or a gray MD.
 */
@Composable
internal fun FileTile(
    name: String,
    image: java.io.File? = null,
    imageExpected: Boolean = false,
) {
    val colors = MaterialTheme.colorScheme
    val ext = name.substringAfterLast('.', "").lowercase()
    val kind = com.ai.assistance.operit.features.orbit.OrbitFiles.kindOf(name)
    val video = ext in setOf("mp4", "webm", "mov", "mkv")
    val audio = kind == com.ai.assistance.operit.features.orbit.OrbitFiles.Kind.AUDIO
    // A file named like a picture that cannot be read as one falls back to its type's page.
    var failed by remember(image) { mutableStateOf(false) }
    val picture = image.takeIf { !failed }
    val pictureExpected = imageExpected && !failed
    // Pictures, sound and video get a rounded square; documents get a page.
    if (picture != null || pictureExpected || audio || video) {
        val (background, content) = when {
            audio -> Color(0xFF8E59D9) to Color.White
            video -> Color(0xFF374151) to Color.White
            else -> colors.onSurface.copy(alpha = 0.06f) to colors.onSurfaceVariant
        }
        Box(
            contentAlignment = Alignment.Center,
            modifier = Modifier.size(48.dp).clip(RoundedCornerShape(12.dp)).background(background),
        ) {
            when {
                picture != null -> {
                    val context = LocalContext.current
                    // Coil reads the file's date for its cache key before its own threads; that stays off the main thread.
                    val request = remember(picture) {
                        coil.request.ImageRequest.Builder(context).data(picture)
                            .interceptorDispatcher(kotlinx.coroutines.Dispatchers.IO).build()
                    }
                    coil.compose.AsyncImage(
                        model = request,
                        contentDescription = null,
                        contentScale = androidx.compose.ui.layout.ContentScale.Crop, modifier = Modifier.fillMaxSize(),
                        onError = { failed = true },
                    )
                }
                // A picture keeps the plain tile until its file is ready, so no icon flashes first.
                pictureExpected -> Unit
                audio -> Icon(orbitIcon("audio-lines"), null, Modifier.size(24.dp), tint = content)
                else -> Icon(orbitIcon("film"), null, Modifier.size(24.dp), tint = content)
            }
        }
        return
    }
    val (page, label) = when (ext) {
        "pdf" -> Color(0xFFE5484D) to Color.White
        "doc", "docx", "rtf", "odt" -> Color(0xFF2F6FEB) to Color.White
        "xls", "xlsx", "csv" -> Color(0xFF1F9D55) to Color.White
        "ppt", "pptx" -> Color(0xFFE8743B) to Color.White
        "zip", "rar", "7z", "tar", "gz" -> Color(0xFFB7791F) to Color.White
        else -> colors.onSurface.copy(alpha = 0.07f) to colors.onSurfaceVariant
    }
    val fold = Color.Black.copy(alpha = 0.12f)
    Box(Modifier.size(48.dp), contentAlignment = Alignment.Center) {
        Box(
            Modifier.size(width = 38.dp, height = 46.dp).drawWithCache {
                val corner = size.width * 0.3f
                val radius = 5.dp.toPx()
                // The page, its top right corner cut off and folded down.
                val outline = androidx.compose.ui.graphics.Path().apply {
                    moveTo(radius, 0f)
                    lineTo(size.width - corner, 0f)
                    lineTo(size.width, corner)
                    lineTo(size.width, size.height - radius)
                    quadraticTo(size.width, size.height, size.width - radius, size.height)
                    lineTo(radius, size.height)
                    quadraticTo(0f, size.height, 0f, size.height - radius)
                    lineTo(0f, radius)
                    quadraticTo(0f, 0f, radius, 0f)
                    close()
                }
                val flap = androidx.compose.ui.graphics.Path().apply {
                    moveTo(size.width - corner, 0f)
                    lineTo(size.width - corner, corner - radius / 2)
                    quadraticTo(size.width - corner, corner, size.width - corner + radius / 2, corner)
                    lineTo(size.width, corner)
                    close()
                }
                onDrawBehind {
                    drawPath(outline, page)
                    drawPath(flap, fold)
                }
            },
            contentAlignment = Alignment.BottomCenter,
        ) {
            Text(
                ext.uppercase().take(4).ifEmpty { "•" }, color = label, fontSize = 11.sp, fontWeight = FontWeight.Bold,
                maxLines = 1, modifier = Modifier.padding(bottom = 6.dp),
            )
        }
    }
}

@Composable
private fun BuildDetail(
    orbit: OrbitProfile,
    data: OrbitTabData,
    history: List<OrbitArtifactVersionEntity>,
    onBack: () -> Unit,
    onOpenTask: (String) -> Unit,
    onDraft: (String) -> Unit,
) {
    val context = LocalContext.current
    val resources = LocalResources.current
    var versionId by rememberSaveable(history.first().artifactId) { mutableStateOf(history.first().id) }
    val version = history.firstOrNull { it.id == versionId } ?: history.first()
    val text by key(version.id) {
        produceState(data.artifactText?.takeIf { it.first == version.id }?.second, version.id) {
            if (value?.isSuccess == true) return@produceState
            value = try {
                Result.success(OrbitArtifactRepository(context).read(orbit.id, version.id))
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                Result.failure(e)
            }.also { data.artifactText = version.id to it }
        }
    }
    // Orbit's header (picture and name) is drawn over this page, so the page starts below it,
    // as the tab's own list does; otherwise the picture covers the title and the buttons.
    val headerHeight = LocalOrbitTabHeaderHeight.current
    // While Orbit works, a line under its name is drawn into the header's lower padding without
    // being counted in its height. With large text that line outgrows the padding; the page then
    // starts lower by the difference.
    val activityLine = MaterialTheme.typography.labelSmall.lineHeight.let { height ->
        if (height.isSp) with(androidx.compose.ui.platform.LocalDensity.current) { height.toDp() } else 0.dp
    }
    val activityOverflow = (activityLine - 18.dp).coerceAtLeast(0.dp)
    val markdown = remember(version.name) {
        version.name.substringAfterLast('/').substringAfterLast('.', "").lowercase() in setOf("md", "markdown", "mdx")
    }
    // A web page work also opens as the page itself, inside the app.
    val isPage = remember(version.name, version.relativePath) {
        OrbitWebPreview.canShow(version.name) || OrbitWebPreview.canShow(version.relativePath)
    }
    var previewPage by remember(version.id) { mutableStateOf<java.io.File?>(null) }
    val pageScope = rememberCoroutineScope()
    var showFrontMatter by rememberSaveable(version.id) { mutableStateOf(false) }
    // The formatted view is drawn, not text; the plain view is there to select and copy.
    var showSource by rememberSaveable(version.id) { mutableStateOf(false) }
    // Pages differ between the two views, so switching starts again at the first.
    var page by rememberSaveable(version.id, showSource) { mutableIntStateOf(0) }
    // Links ask before leaving for the browser, as in the feed.
    var pendingLink by remember { mutableStateOf<String?>(null) }
    val askingUriHandler = remember {
        object : androidx.compose.ui.platform.UriHandler {
            override fun openUri(uri: String) { pendingLink = uri }
        }
    }
    CompositionLocalProvider(androidx.compose.ui.platform.LocalUriHandler provides askingUriHandler) {
    LazyColumn(
        modifier = if (headerHeight == null) Modifier.fillMaxSize().statusBarsPadding() else Modifier.fillMaxSize(),
        contentPadding = PaddingValues(
            start = 20.dp, end = 20.dp, bottom = 24.dp,
            // The full header height: while Orbit works, a line under its name is drawn into the
            // header's lower edge, so the page does not tuck under it as the tab lists do.
            top = if (headerHeight == null) 8.dp else headerHeight + activityOverflow + 4.dp,
        ),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item {
            Row(verticalAlignment = Alignment.CenterVertically) {
                OrbitCircleButton(orbitIcon("chevron-left"), stringResource(R.string.back), onBack)
                Spacer(Modifier.width(12.dp))
                Text(
                    version.name, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold,
                    maxLines = 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f),
                )
            }
        }
        item {
            Row(Modifier.horizontalScroll(rememberScrollState()), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                PillButton(stringResource(R.string.orbit_artifact_source), "list", { onOpenTask(version.taskId) })
                // Revisions are asked of Orbit in chat; the prompt waits in the chat box.
                PillButton(stringResource(R.string.orbit_artifact_revise), "pencil", {
                    onDraft(resources.getString(R.string.orbit_build_continue_draft, version.name))
                })
                if (isPage) {
                    PillButton(stringResource(R.string.orbit_file_preview_web), "globe", {
                        pageScope.launch {
                            val file = runCatching {
                                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                                    val root = OrbitPreferences.getInstance(context).orbitDir(orbit.id).canonicalFile
                                    java.io.File(root, version.relativePath).canonicalFile.also {
                                        require(it.toPath().startsWith(root.toPath())) { "Not one of Orbit's files" }
                                    }
                                }
                            }.getOrNull()
                            if (file != null && file.isFile) previewPage = file
                            else android.widget.Toast.makeText(context, R.string.orbit_file_open_failed, android.widget.Toast.LENGTH_SHORT).show()
                        }
                    })
                }
            }
        }
        if (history.size > 1) {
            item {
                LazyRow(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    itemsIndexed(history, key = { _, item -> item.id }) { index, item ->
                        FilterChip(selected = item.id == version.id, onClick = { versionId = item.id }, label = { Text("v${history.size - index}") })
                    }
                }
            }
        }
        item {
            SoftCard {
                Text(shortDate(version.createdAt), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                val result = text
                when {
                    result == null -> LinearProgressIndicator(Modifier.fillMaxWidth())
                    result.isFailure -> Text(result.exceptionOrNull()?.message.orEmpty(), color = MaterialTheme.colorScheme.error)
                    else -> {
                        val body = result.getOrThrow()
                        // A Markdown work shows as formatted text; the YAML block on top is data for
                        // the app and Orbit, so it is folded away behind a small toggle. The plain view
                        // shows the whole file as saved, the block included.
                        val (frontMatter, content) = remember(body, markdown) {
                            if (markdown) splitFrontMatter(body) else null to body
                        }
                        val formatted = markdown && !showSource
                        val shown = if (formatted) content else body
                        val pages = remember(shown, formatted) { artifactPages(shown, formatted) }
                        val index = page.coerceIn(0, pages.lastIndex)
                        if (markdown) Row(horizontalArrangement = Arrangement.spacedBy(16.dp)) {
                            if (frontMatter != null && formatted && index == 0) {
                                TextButton(onClick = { showFrontMatter = !showFrontMatter }, contentPadding = PaddingValues(0.dp)) {
                                    Text(stringResource(if (showFrontMatter) R.string.orbit_artifact_hide_info else R.string.orbit_artifact_show_info))
                                }
                            }
                            TextButton(onClick = { showSource = !showSource }, contentPadding = PaddingValues(0.dp)) {
                                Text(stringResource(if (showSource) R.string.orbit_artifact_show_formatted else R.string.orbit_artifact_show_source))
                            }
                        }
                        if (frontMatter != null && formatted && index == 0 && showFrontMatter) {
                            SelectionContainer {
                                Text(
                                    // A very long block is cut here; the plain view has all of it.
                                    if (frontMatter.length > FRONT_MATTER_SHOWN) frontMatter.take(FRONT_MATTER_SHOWN) + "\n…"
                                    else frontMatter,
                                    style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                            }
                        }
                        val pageText = pages[index].let { it.opens + shown.substring(it.start, it.end) + it.closes }
                        if (formatted) {
                            com.ai.assistance.operit.ui.common.markdown.StreamMarkdownRenderer(
                                content = pageText,
                                backgroundColor = Color.Transparent,
                                onLinkClick = { pendingLink = it },
                                fillMaxWidth = true,
                            )
                        } else {
                            SelectionContainer { Text(pageText) }
                        }
                        Row {
                            if (index > 0) {
                                TextButton(onClick = { page = index - 1 }) { Text(stringResource(R.string.orbit_previous_page)) }
                            }
                            if (index < pages.lastIndex) {
                                TextButton(onClick = { page = index + 1 }) { Text(stringResource(R.string.orbit_next_page)) }
                            }
                        }
                    }
                }
            }
        }
    }
    }
    previewPage?.let { file -> OrbitWebPreview.Screen(file) { previewPage = null } }
    pendingLink?.let { link -> OrbitLinkDialog(link, onDismiss = { pendingLink = null }) }
}

/** Splits a leading `---` YAML block off a Markdown file: (the block, the rest); null when there is none. */
internal fun splitFrontMatter(text: String): Pair<String?, String> {
    val match = Regex("""\A\uFEFF?---[ \t]*\r?\n([\s\S]*?)\r?\n---[ \t]*(?:\r?\n|\z)""").find(text) ?: return null to text
    return match.groupValues[1].trimEnd() to text.substring(match.range.last + 1).trimStart('\r', '\n')
}

private const val ARTIFACT_PAGE = 20_000

/**
 * Lines outside code blocks after which a Markdown page ends at its next blank line, so a page of
 * many short headings or pictures stays light to draw while a table or list is not cut in two.
 */
private const val ARTIFACT_LINES = 300

/** Lines after which a Markdown page ends even without a blank line (a very long table). */
private const val ARTIFACT_LINES_MAX = 1500
private const val FRONT_MATTER_SHOWN = 4_000

/**
 * One page of a long work: [start] until [end] of the text, with [opens] put before it and [closes]
 * after it when a code block longer than a page had to be cut, so both halves still read as code.
 */
internal class ArtifactPage(val start: Int, val end: Int, val opens: String = "", val closes: String = "")

/** An open code fence: its character, how many of them, and the whole opening line (with the language). */
private class CodeFence(val char: Char, val length: Int, val line: String)

/** The fence a trimmed line opens, or null when it is not one. */
private fun openingFence(line: String): CodeFence? {
    val char = line.firstOrNull()?.takeIf { it == '`' || it == '~' } ?: return null
    val length = line.takeWhile { it == char }.length
    if (length < 3 || (char == '`' && line.drop(length).contains('`'))) return null
    return CodeFence(char, length, line)
}

/** Whether a trimmed line closes [fence]: the same character, at least as many, nothing after. */
private fun closesFence(line: String, fence: CodeFence): Boolean {
    val length = line.takeWhile { it == fence.char }.length
    return length >= fence.length && line.substring(length).isBlank()
}

/**
 * The pages of a long work, each at most [ARTIFACT_PAGE] characters of it; a Markdown page also ends
 * at the first blank line after [ARTIFACT_LINES] lines outside code blocks, or at
 * [ARTIFACT_LINES_MAX] lines. Markdown pages end at a blank line outside a code
 * block, so a code block, table or list is not cut in two and read wrongly on the next page. Only a
 * code block longer than a page is cut, at a line end, and closed and opened again around the cut.
 */
internal fun artifactPages(text: String, markdown: Boolean): List<ArtifactPage> {
    val pages = mutableListOf<ArtifactPage>()
    var start = 0
    // The code block the next page starts inside, if a long one was cut.
    var carried: CodeFence? = null
    while (true) {
        val opens = carried?.let { it.line + "\n" }.orEmpty()
        if (!markdown) {
            if (text.length - start <= ARTIFACT_PAGE) {
                pages += ArtifactPage(start, text.length)
                return pages
            }
            val limit = start + ARTIFACT_PAGE
            pages += ArtifactPage(start, limit)
            start = limit
            continue
        }
        val limit = minOf(start + ARTIFACT_PAGE, text.length)
        var fence = carried
        var blankCut = -1
        var lineCut = -1
        var lines = 0
        // Whether this page is full before the end of the text.
        var full = false
        var i = start
        // Only whole lines inside this page count.
        while (i < text.length) {
            // Looked for no further than this page: a very long line would be read to its end for every page of it.
            var end = i
            while (end < limit && text[end] != '\n') end++
            if (end == limit && limit < text.length) {
                full = true
                break
            }
            val next = minOf(end + 1, text.length)
            val line = text.substring(i, end).trim()
            val open = fence
            if (open != null) {
                if (closesFence(line, open)) fence = null
            } else {
                lines++
                val opened = openingFence(line)
                if (opened != null) fence = opened
                else if (line.isEmpty()) blankCut = next
            }
            lineCut = next
            i = next
            val atBlank = fence == null && blankCut == next
            if (i < text.length && ((lines >= ARTIFACT_LINES && atBlank) || lines >= ARTIFACT_LINES_MAX)) {
                full = true
                break
            }
        }
        if (!full) {
            pages += ArtifactPage(start, text.length, opens)
            return pages
        }
        if (blankCut > start) {
            pages += ArtifactPage(start, blankCut, opens)
            carried = null
            start = blankCut
        } else {
            val cut = if (lineCut > start) lineCut else limit
            val open = fence
            val closes = open?.let { (if (cut > 0 && text[cut - 1] == '\n') "" else "\n") + it.char.toString().repeat(it.length) }.orEmpty()
            pages += ArtifactPage(start, cut, opens, closes)
            carried = open
            start = cut
        }
    }
}

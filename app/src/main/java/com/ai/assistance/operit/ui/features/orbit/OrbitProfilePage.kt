package com.ai.assistance.operit.ui.features.orbit

import androidx.lifecycle.repeatOnLifecycle

import android.net.Uri
import android.text.format.DateUtils
import androidx.activity.compose.BackHandler
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.Info
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.runtime.produceState
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.DisposableEffect
import androidx.compose.ui.layout.boundsInWindow
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.MutableState
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.ai.assistance.operit.R
import com.ai.assistance.operit.data.dao.OrbitActionRow
import com.ai.assistance.operit.data.dao.OrbitActivityRow
import com.ai.assistance.operit.data.model.OrbitTaskEntity
import com.ai.assistance.operit.data.preferences.OrbitPreferences
import com.ai.assistance.operit.data.preferences.OrbitProfile
import com.ai.assistance.operit.features.orbit.OrbitBrowserWatch
import com.ai.assistance.operit.features.orbit.OrbitCompanion
import com.ai.assistance.operit.features.orbit.OrbitRoutines
import com.ai.assistance.operit.features.orbit.OrbitTaskRepository
import com.ai.assistance.operit.pet.displayName
import com.ai.assistance.operit.ui.features.chat.components.OrbitChatDay
import com.ai.assistance.operit.ui.features.chat.components.rememberOrbitChatToday
import java.text.DateFormat
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.flow.catch
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

private enum class OrbitProfileTab(val icon: String, val label: Int) {
    ACTIVITY("list", R.string.orbit_profile_tab_activity),
    APPROVALS("shield-check", R.string.orbit_profile_tab_approvals),
    BROWSER("monitor", R.string.orbit_profile_tab_browser),
    SCHEDULES("alarm-clock", R.string.orbit_profile_tab_schedules),
    IDENTITY("fingerprint", R.string.orbit_profile_tab_identity),
}

/** Kept above the profile cover so returning from the chat restores the user's choices, too. */
@Composable
internal fun rememberActivityExpansion(orbitId: String) =
    rememberSaveable(orbitId) { mutableStateOf(emptyMap<String, Boolean>()) }

/**
 * Muse-style profile of the running Orbit: its look, name and state on top, then four tabs for
 * what it did, what it needed approval for, what it has scheduled, and who it is.
 */
@Composable
internal fun OrbitProfilePage(
    orbit: OrbitProfile,
    visible: Boolean,
    onClose: () -> Unit,
    onOpenSettings: () -> Unit,
    onOpenTask: (String) -> Unit,
    /** Opens every task in groups, including finished and cancelled ones. */
    onOpenAllTasks: () -> Unit,
    /** Opens the page with Orbit's own built-in tasks (alignment review, patrol, Feed, Ideas...). */
    onOpenSystemTasks: () -> Unit,
    onOpenProcess: (OrbitProcess) -> Unit,
    /** The list of every subagent. */
    onOpenAgents: () -> Unit,
    /** The full list of saved keys and who used them. */
    onOpenKeyUse: () -> Unit,
    /** Every approval that has an answer. */
    onOpenApprovalRecords: () -> Unit,
    onOpenSoul: () -> Unit,
    onOpenMemory: () -> Unit,
    onOpenMemoryLibrary: () -> Unit,
    onOpenIdentity: () -> Unit,
    onOpenUser: () -> Unit,
    onOpenFiles: () -> Unit,
    developerMode: Boolean = false,
    onOpenRawChat: () -> Unit = {},
    /** Puts a prompt in Orbit's main chat box and shows the chat; nothing is sent. */
    onDraft: (String) -> Unit = {},
    /** Runs before Orbit restarts: messages queued in its chats wait instead of being sent once it stops. */
    onBeforeRestart: () -> Unit = {},
    activityExpansion: MutableState<Map<String, Boolean>> = rememberActivityExpansion(orbit.id),
) {
    val context = LocalContext.current
    val resources = LocalResources.current
    val who = orbitName(orbit)
    val dao = remember(context) { OrbitTaskRepository(context).dao }
    val running by OrbitCompanion.running.collectAsState()
    val doing = orbitActivity()
    val scope = rememberCoroutineScope()
    val browserWorks by OrbitBrowserWatch.works.collectAsState()
    val pages = remember(browserWorks, orbit.id) {
        browserWorks.values.filter { it.orbitId == orbit.id && !it.stopping && OrbitBrowserWatch.pageAlive(it) }
            .sortedByDescending { it.lastActionAt }
    }
    // Only what the rows show, to the minute: the user's touches on a screen update it many times a second.
    val apps by remember(orbit.id) {
        com.ai.assistance.operit.core.tools.phone.PhoneBackgroundControl.screens.map { all ->
            all.values.filter { it.orbitId == orbit.id && !it.stopping }
                .sortedByDescending { it.lastUsedAt }
                .map { AppRow(it.id, it.appLabel, it.control, it.doneAt != null, it.lastUsedAt / 60_000 * 60_000) }
        }.distinctUntilChanged()
    }.collectAsState(initial = emptyList())
    var tabIndex by rememberSaveable(orbit.id) { mutableIntStateOf(0) }
    val tab = OrbitProfileTab.entries[tabIndex]
    val listState = rememberLazyListState()
    // Work done while chatting. Read when the profile comes into view, then now and then while open.
    val lifecycle = androidx.lifecycle.compose.LocalLifecycleOwner.current.lifecycle
    val showingActivity = visible && tab == OrbitProfileTab.ACTIVITY
    // How many pages of past work the activity list reads; "Show earlier" asks for one more. Each
    // ask is new (attempt), so the same page can be asked for again after a failed read.
    val historyRequest = remember(orbit.id) { kotlinx.coroutines.flow.MutableStateFlow(HistoryRequest(1)) }
    val request by historyRequest.collectAsState()
    // The ask each source last finished reading, and whether that read failed. A failed read keeps
    // what is shown; the list then ends with a retry of the same ask.
    var runsDone by remember(orbit.id) { mutableStateOf(ReadDone(-1, false)) }
    var chatDone by remember(orbit.id) { mutableStateOf(ReadDone(-1, false)) }
    // Background runs, read only while the activity list is shown; what was read stays meanwhile.
    val activity by produceState<ActivityPage?>(null, orbit.id, showingActivity, lifecycle) {
        if (value?.orbitId != orbit.id) value = null
        if (!showingActivity) return@produceState
        lifecycle.repeatOnLifecycle(androidx.lifecycle.Lifecycle.State.STARTED) {
            @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
            val pages = historyRequest.flatMapLatest { asked ->
                // One row past the page tells whether older runs exist.
                dao.observeActivity(orbit.id, asked.pages * ACTIVITY_PAGE + 1)
                    .map { asked to it }
                    .catch { e ->
                        com.ai.assistance.operit.util.AppLogger.w("OrbitProfile", "Could not read activity: ${e.message}")
                        // What is shown stays; a first read that failed shows an empty list.
                        if (value == null) value = ActivityPage(orbit.id, asked.pages, emptyList())
                        runsDone = ReadDone(asked.attempt, true)
                    }
            }
            pages.collect { (asked, rows) ->
                value = ActivityPage(orbit.id, asked.pages, rows)
                runsDone = ReadDone(asked.attempt, false)
            }
        }
    }
    val approvals by remember(orbit.id) {
        com.ai.assistance.operit.features.orbit.OrbitApprovals.observe(context, orbit.id).catch { emit(emptyList()) }
    }.collectAsState(initial = null)
    var openApproval by remember(orbit.id) { mutableStateOf<com.ai.assistance.operit.features.orbit.OrbitApprovals.Approval?>(null) }
    val vaultUsage by remember(orbit.id) {
        com.ai.assistance.operit.features.orbit.OrbitVaultUsage.observe(context, orbit.id).catch { emit(emptyList()) }
    }.collectAsState(initial = emptyList())
    val tasks by remember(orbit.id) { dao.observeTasks(orbit.id).catch { emit(emptyList()) } }
        .collectAsState(initial = null)
    // Counts replies that just ended, so the list of finished turns is read again at once.
    var liveEnded by remember(orbit.id) { mutableIntStateOf(0) }
    // The pages the chat turns were read with, and the turns.
    val chatRead by produceState<Pair<Int, OrbitChatTurns>?>(null, orbit.talkChatIds, showingActivity, lifecycle, liveEnded, request) {
        if (!showingActivity) return@produceState
        val asked = request
        lifecycle.repeatOnLifecycle(androidx.lifecycle.Lifecycle.State.STARTED) {
        while (showingActivity) {
            val read = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
                OrbitWork.chatTurns(context, orbit.talkChatIds, asked.pages * OrbitWork.TURNS_PER_CHAT)
            }
            // A chat that could not be read must not take away the turns already shown.
            if (!read.failed || value == null) value = asked.pages to read
            chatDone = ReadDone(asked.attempt, read.failed)
            kotlinx.coroutines.delay(15_000)
        }
        }
    }
    val chatTurns = chatRead?.second
    // Replies Orbit is writing right now, in any of its chats; read every few seconds while shown.
    val liveTurns by produceState(emptyList<OrbitProcess.LiveTurn>(), orbit.talkChatIds, showingActivity, lifecycle) {
        if (!showingActivity) return@produceState
        lifecycle.repeatOnLifecycle(androidx.lifecycle.Lifecycle.State.STARTED) {
        while (showingActivity) {
            value = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
                OrbitWork.liveTurns(context, orbit.talkChatIds)
            }.also { now -> if (!now.map { it.chatId }.containsAll(value.map { it.chatId })) liveEnded++ }
            kotlinx.coroutines.delay(3_000)
        }
        }
    }
    // How many of Orbit's own background runs are at work, by the same measure as the subagents page.
    var liveRuns by remember(orbit.id) { mutableIntStateOf(0) }
    // Subagents still working; the work that sent them stays "going on" until they finish.
    val liveAgents by produceState(emptyList<OrbitSubagents.LiveOwner>(), orbit.id, showingActivity, lifecycle) {
        if (!showingActivity) return@produceState
        lifecycle.repeatOnLifecycle(androidx.lifecycle.Lifecycle.State.STARTED) {
        while (showingActivity) {
            value = try {
                OrbitSubagents.liveOwners(context)
            } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (e: Exception) { emptyList() }
            liveRuns = try {
                dao.countLiveBackgroundRuns(orbit.id)
            } catch (e: kotlinx.coroutines.CancellationException) { throw e } catch (e: Exception) { 0 }
            kotlinx.coroutines.delay(3_000)
        }
        }
    }
    val todayStart = rememberOrbitChatToday(context)
    val zone = remember(OrbitChatDay.formatEpoch) { ZoneId.systemDefault() }
    val today = remember(todayStart, zone) { Instant.ofEpochMilli(todayStart).atZone(zone).toLocalDate() }
    // Sorting and grouping a long history runs off the main thread; the shown list stays meanwhile.
    val history by produceState<OrbitActivityHistory?>(
        null, tab == OrbitProfileTab.ACTIVITY, activity, chatRead, liveTurns, liveAgents, orbit.talkChatIds, zone,
    ) {
        if (tab != OrbitProfileTab.ACTIVITY) return@produceState
        val page = activity ?: run { value = null; return@produceState }
        val pages = minOf(page.pages, chatRead?.first ?: page.pages)
        value = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
            orbitActivityHistory(page.runs, chatTurns, liveTurns, liveAgents, orbit.talkChatIds, zone, pages * ACTIVITY_PAGE)
        }
    }
    // "Show earlier" was tapped and a source has not finished that read yet.
    val loadingEarlier = request.attempt > 0 &&
        (runsDone.attempt != request.attempt || chatDone.attempt != request.attempt)
    val readFailed = !loadingEarlier &&
        ((runsDone.attempt == request.attempt && runsDone.failed) || (chatDone.attempt == request.attempt && chatDone.failed))
    val routineIds = remember(orbit.id) { OrbitRoutines.routineIds(orbit.id) }
    val schedules = remember(tasks, routineIds) { orbitUserSchedules(tasks.orEmpty(), routineIds) }
    val upcoming = if (tab == OrbitProfileTab.ACTIVITY) remember(schedules) {
        orbitUpcomingSchedules(schedules)
    } else emptyList()

    // Back is the screen's: it lowers this page with the swipe.
    CompositionLocalProvider(LocalProfileVisible provides visible) {
    LazyColumn(
        state = listState,
        modifier =
            // Always opaque: the chat stays underneath this page.
            Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background).statusBarsPadding(),
        contentPadding = PaddingValues(start = 20.dp, end = 20.dp, top = 8.dp, bottom = 32.dp),
    ) {
        item(key = "header") {
            Column(Modifier.fillMaxWidth(), horizontalAlignment = Alignment.CenterHorizontally) {
                Box(Modifier.fillMaxWidth()) {
                    OrbitCircleButton(
                        icon = orbitIcon("x"),
                        contentDescription = stringResource(R.string.close),
                        onClick = onClose,
                        modifier = Modifier.align(Alignment.TopStart),
                    )
                    OrbitCircleButton(
                        icon = orbitIcon("settings"),
                        contentDescription = stringResource(R.string.orbit_settings),
                        onClick = onOpenSettings,
                        modifier = Modifier.align(Alignment.TopEnd),
                    )
                    EditableOrbitAvatar(orbit = orbit, onDraft = onDraft, modifier = Modifier.align(Alignment.TopCenter))
                }
                Spacer(Modifier.height(16.dp))
                Text(
                    text = orbit.name.ifBlank { stringResource(R.string.nav_orbit) },
                    style = MaterialTheme.typography.headlineSmall,
                    fontWeight = FontWeight.SemiBold,
                    textAlign = TextAlign.Center,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Text(
                        text = doing ?: stringResource(if (running) R.string.orbit_profile_status_busy else R.string.orbit_profile_status_online),
                        style = MaterialTheme.typography.bodyLarge,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f, fill = false),
                    )
                    Spacer(Modifier.width(8.dp))
                    OrbitRestartButton(orbit, onBeforeRestart)
                }
                Spacer(Modifier.height(20.dp))
                OrbitTabBar(selected = tab, onSelect = { tabIndex = it.ordinal })
                Spacer(Modifier.height(12.dp))
            }
        }
        when (tab) {
            OrbitProfileTab.ACTIVITY -> {
                // Developer option: the whole conversation as stored, hidden turns included.
                if (developerMode) item(key = "developer-raw") {
                    OrbitListRow(
                        icon = orbitIcon("code-xml"),
                        title = stringResource(R.string.orbit_dev_raw_row),
                        detail = stringResource(R.string.orbit_dev_raw_row_desc),
                        meta = null,
                        iconTint = MaterialTheme.colorScheme.tertiary,
                        showChevron = true,
                        onClick = onOpenRawChat,
                    )
                }
                item(key = "agents") {
                    val busy = liveRuns + remember(liveAgents, orbit.id) {
                        val owners = com.ai.assistance.operit.data.preferences.OrbitPreferences.getInstance(context).snapshot
                        liveAgents.count { owners.ownerForChat(it.chatId)?.id == orbit.id }
                    }
                    OrbitListRow(
                        icon = orbitIcon("bot"),
                        title = stringResource(R.string.orbit_agents_title),
                        detail = if (busy > 0) pluralStringResource(R.plurals.orbit_agents_busy, busy, busy)
                            else stringResource(R.string.orbit_agents_row_desc),
                        meta = null,
                        showChevron = true,
                        onClick = onOpenAgents,
                    )
                }
                activitySection(
                    who, history, chatTurns, today, tasks, upcoming, activityExpansion, onOpenTask, onOpenProcess,
                    // The Schedules tab opens at its top, not where the activity list was scrolled.
                    onShowSchedules = {
                        tabIndex = OrbitProfileTab.SCHEDULES.ordinal
                        scope.launch { listState.scrollToItem(0) }
                    },
                    loadingEarlier = loadingEarlier,
                    readFailed = readFailed,
                    onShowEarlier = {
                        // A failed read asks for the same pages again; otherwise one page more.
                        val pages = if (readFailed) request.pages
                            else minOf(activity?.pages ?: 1, chatRead?.first ?: 1) + 1
                        historyRequest.value = HistoryRequest(pages, request.attempt + 1)
                    },
                )
            }
            OrbitProfileTab.APPROVALS -> approvalsSection(tasks, approvals, vaultUsage, onOpenKeyUse, onOpenApprovalRecords,
                onOpenTask) { openApproval = it }
            OrbitProfileTab.BROWSER -> browserSection(orbit, who, pages, apps, onOpenOwn = {
                scope.launch { OrbitBrowserWatch.openOwn(context, orbit.id) }
            }, onOpenApp = { screen ->
                com.ai.assistance.operit.core.tools.phone.PhoneBackgroundControl.watch(screen.id)
            }) { work ->
                if (OrbitBrowserWatch.pageAlive(work)) {
                    scope.launch { OrbitBrowserWatch.open(context, work.executorChatId) }
                } else {
                    android.widget.Toast.makeText(context, R.string.orbit_profile_browser_gone, android.widget.Toast.LENGTH_SHORT).show()
                }
            }
            OrbitProfileTab.SCHEDULES -> schedulesSection(routineIds, tasks, schedules, onOpenTask, onOpenAllTasks, onOpenSystemTasks)
            OrbitProfileTab.IDENTITY -> item(key = "identity") {
                IdentitySection(
                    orbit = orbit,
                    onOpenIdentity = onOpenIdentity,
                    onOpenSoul = onOpenSoul,
                    onOpenMemory = onOpenMemory,
                    onOpenMemoryLibrary = onOpenMemoryLibrary,
                    onOpenUser = onOpenUser,
                    onOpenFiles = onOpenFiles,
                )
            }
        }
    }
    }
    openApproval?.let { a ->
        // The newest copy, so an answer given from the chat card shows here at once.
        val current = approvals?.firstOrNull { it.id == a.id } ?: a
        OrbitApprovalSheet(orbit, current, onDismiss = { openApproval = null })
    }
}

internal fun orbitIcon(name: String): ImageVector =
    com.ai.assistance.operit.ui.common.dynamicui.CardIcons.get("lucide:$name")
        ?: Icons.Default.Info

/** The round floating button used on Orbit's pages instead of a top bar. */
@Composable
internal fun OrbitCircleButton(
    icon: ImageVector,
    contentDescription: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        onClick = onClick,
        shape = CircleShape,
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f)),
        shadowElevation = 3.dp,
        modifier = modifier.size(52.dp),
    ) {
        Box(contentAlignment = Alignment.Center) {
            Icon(icon, contentDescription = contentDescription, modifier = Modifier.size(24.dp))
        }
    }
}

/** Orbit's picture with a small pencil. Tapping either opens the avatar sheet. */
@Composable
private fun EditableOrbitAvatar(orbit: OrbitProfile, onDraft: (String) -> Unit, modifier: Modifier = Modifier) {
    var showSheet by rememberSaveable(orbit.id) { mutableStateOf(false) }
    // A picked photo waits here while the user frames it; the crop window then hands it to the chat.
    var cropSource by rememberSaveable(orbit.id) { mutableStateOf<Uri?>(null) }
    var showVideoSheet by rememberSaveable(orbit.id) { mutableStateOf(false) }
    var showLive2DSheet by rememberSaveable(orbit.id) { mutableStateOf(false) }
    val context = LocalContext.current
    val resources = LocalResources.current
    val shared = LocalOrbitSharedAvatar.current
    if (shared != null) {
        // A sheet over the picture (the Live2D one shows its own preview) pauses it.
        val covered = showSheet || cropSource != null || showVideoSheet || showLive2DSheet
        SideEffect { shared.profileCovered = covered }
        // Scrolled out of the list, the picture's place is gone: nothing of it is in view.
        DisposableEffect(shared) { onDispose { shared.profileCovered = false; shared.profileInView = false } }
    }
    LaunchedEffect(Unit) {
        // A restored crop already has its photo; do not reopen the picker sheet over it.
        if (cropSource != null) showSheet = false
    }
    Box(modifier) {
        // Orbit's one picture shows here; it moves in from the chat header on top of the page.
        if (shared != null) OrbitAvatarSlot(
            orbit = orbit,
            shared = shared,
            size = ORBIT_PROFILE_AVATAR_DP,
            onClickLabel = stringResource(R.string.orbit_change_avatar),
            onClick = { showSheet = true },
            report = {
                shared.profileAvatar = it
                // Plays only while some of its place shows, not merely while the header item does.
                shared.profileInView = it.isAttached && !it.boundsInWindow().isEmpty
            },
        ) else OrbitAvatar(
            orbit = orbit,
            size = ORBIT_PROFILE_AVATAR_DP,
            animatePet = true,
            petVisible = LocalProfileVisible.current && !showSheet && cropSource == null && !showVideoSheet && !showLive2DSheet,
            onClickLabel = stringResource(R.string.orbit_change_avatar),
            onClick = { showSheet = true },
        )
        Surface(
            onClick = { showSheet = true },
            shape = CircleShape,
            color = MaterialTheme.colorScheme.surface,
            shadowElevation = 2.dp,
            modifier = Modifier.align(Alignment.BottomEnd).offset(x = 4.dp, y = 2.dp).size(30.dp),
        ) {
            Box(contentAlignment = Alignment.Center) {
                Icon(
                    orbitIcon("pencil"),
                    contentDescription = stringResource(R.string.orbit_change_avatar),
                    modifier = Modifier.size(15.dp),
                )
            }
        }
    }
    if (showSheet) {
        OrbitAvatarSheet(
            orbitName(orbit),
            onDraft = onDraft,
            onPickedImage = { cropSource = it },
            onPickVideo = { showVideoSheet = true },
            onPickLive2D = { showLive2DSheet = true },
            onDismiss = { showSheet = false },
        )
    }
    if (showVideoSheet && !showSheet) {
        OrbitVideoAvatarSheet(orbit, onDraft = onDraft, onDismiss = { showVideoSheet = false })
    }
    if (showLive2DSheet && !showSheet) {
        OrbitLive2DSheet(orbit, onDraft = onDraft, onDismiss = { showLive2DSheet = false })
    }
    cropSource?.takeUnless { showSheet }?.let { source ->
        OrbitAvatarCropWindow(
            source = source,
            onCropped = { file ->
                // Attached to the chat box so Orbit gets the framed picture with the request.
                val attached = try {
                    com.ai.assistance.operit.api.chat.ChatRuntimeHolder.getInstance(context.applicationContext)
                        .getCore(com.ai.assistance.operit.api.chat.ChatRuntimeSlot.MAIN)
                        .handleAttachment(Uri.fromFile(file).toString())
                    true
                } catch (error: Exception) {
                    if (error is kotlinx.coroutines.CancellationException) throw error
                    file.delete()
                    false
                }
                if (attached) {
                    runCatching {
                        context.contentResolver.releasePersistableUriPermission(source, android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
                    }
                    cropSource = null
                    onDraft(resources.getString(R.string.orbit_avatar_draft_image))
                } else {
                    android.widget.Toast.makeText(
                        context, resources.getString(R.string.orbit_avatar_save_failed), android.widget.Toast.LENGTH_SHORT,
                    ).show()
                }
            },
            onDismiss = {
                runCatching {
                    context.contentResolver.releasePersistableUriPermission(source, android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
                }
                cropSource = null
            },
        )
    }
}

/**
 * One sheet for every way to ask for a new picture: a photo, the role card's own picture, or one
 * of the user's pets shown as round previews. A photo is framed first ([onPickedImage] opens the
 * crop window); every choice then goes to Orbit's chat box as a request, and Orbit changes its own
 * avatar (orbit_set_avatar).
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun OrbitAvatarSheet(
    who: String,
    onDraft: (String) -> Unit,
    onPickedImage: (Uri) -> Unit,
    onPickVideo: () -> Unit,
    onPickLive2D: () -> Unit,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val resources = LocalResources.current
    val scope = rememberCoroutineScope()
    var busy by remember { mutableStateOf(false) }
    var pickRoleCard by remember { mutableStateOf(false) }
    val sheetState = rememberModalBottomSheetState(
        skipPartiallyExpanded = true,
        confirmValueChange = remember {
            { value: androidx.compose.material3.SheetValue -> value != androidx.compose.material3.SheetValue.Hidden || !busy }
        },
    )
    fun failed() = android.widget.Toast.makeText(
        context, resources.getString(R.string.orbit_avatar_save_failed), android.widget.Toast.LENGTH_SHORT,
    ).show()
    /** Runs [block], then closes the sheet and hands its prompt to the chat. */
    fun ask(block: suspend () -> String?) {
        if (busy) return
        busy = true
        scope.launch {
            val text = try { block() } catch (error: Exception) {
                if (error is kotlinx.coroutines.CancellationException) throw error
                null
            } finally { busy = false }
            if (text == null) { failed(); return@launch }
            sheetState.hide()
            onDismiss()
            onDraft(text)
        }
    }
    val pickImage =
        rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri: Uri? ->
            if (uri == null || busy) return@rememberLauncherForActivityResult
            // Keep access while framing the photo, including after process recreation.
            runCatching {
                context.contentResolver.takePersistableUriPermission(uri, android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION)
            }
            onPickedImage(uri)
            busy = true
            scope.launch {
                try {
                    sheetState.hide()
                } finally {
                    busy = false
                    onDismiss()
                }
            }
        }
    val pets by remember { com.ai.assistance.operit.pet.PetPreferences.get(context).pets }.collectAsState()

    OrbitModalBottomSheet(onDismissRequest = onDismiss, sheetState = sheetState, dismissEnabled = !busy) {
        Column(
            Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).navigationBarsPadding()
                .padding(start = 20.dp, end = 20.dp, bottom = 24.dp),
        ) {
            Text(
                stringResource(R.string.orbit_change_avatar),
                style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.SemiBold,
                modifier = Modifier.padding(bottom = 4.dp),
            )
            Text(
                stringResource(R.string.orbit_avatar_sheet_note, who),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.padding(bottom = 16.dp),
            )
            // Rows of two, so each label has room on a narrow phone.
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    AvatarSourceTile(
                        icon = orbitIcon("image"),
                        label = stringResource(R.string.orbit_avatar_from_photos),
                        enabled = !busy,
                        onClick = { pickImage.launch(arrayOf("image/*")) },
                        modifier = Modifier.weight(1f),
                    )
                    AvatarSourceTile(
                        icon = orbitIcon("square-user"),
                        label = stringResource(R.string.orbit_reset_avatar),
                        enabled = !busy,
                        onClick = { pickRoleCard = !pickRoleCard },
                        modifier = Modifier.weight(1f),
                    )
                }
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    AvatarSourceTile(
                        icon = orbitIcon("orbit"),
                        label = stringResource(R.string.orbit_avatar_default),
                        enabled = !busy,
                        onClick = { ask { resources.getString(R.string.orbit_avatar_draft_default) } },
                        modifier = Modifier.weight(1f),
                    )
                    AvatarSourceTile(
                        icon = orbitIcon("palette"),
                        label = stringResource(R.string.orbit_avatar_logo_colors),
                        enabled = !busy,
                        onClick = { ask { resources.getString(R.string.orbit_avatar_logo_colors_draft) } },
                        modifier = Modifier.weight(1f),
                    )
                }
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    AvatarSourceTile(
                        icon = orbitIcon("pencil"),
                        label = stringResource(R.string.orbit_rename),
                        enabled = !busy,
                        onClick = { ask { resources.getString(R.string.orbit_rename_draft) } },
                        modifier = Modifier.weight(1f),
                    )
                    // Animated WebP, which the video avatar plays, needs Android 9.
                    if (com.ai.assistance.operit.features.orbit.OrbitVideoAvatar.supported) AvatarSourceTile(
                        icon = orbitIcon("clapperboard"),
                        label = stringResource(R.string.orbit_avatar_video),
                        enabled = !busy,
                        onClick = {
                            if (busy) return@AvatarSourceTile
                            busy = true
                            scope.launch {
                                try {
                                    sheetState.hide()
                                } finally {
                                    busy = false
                                    onPickVideo()
                                    onDismiss()
                                }
                            }
                        },
                        modifier = Modifier.weight(1f),
                    ) else Spacer(Modifier.weight(1f))
                }
                Row(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    AvatarSourceTile(
                        icon = orbitIcon("person-standing"),
                        label = stringResource(R.string.orbit_live2d_title),
                        enabled = !busy,
                        onClick = {
                            if (busy) return@AvatarSourceTile
                            busy = true
                            scope.launch {
                                try {
                                    sheetState.hide()
                                } finally {
                                    busy = false
                                    onPickLive2D()
                                    onDismiss()
                                }
                            }
                        },
                        modifier = Modifier.weight(1f),
                    )
                    Spacer(Modifier.weight(1f))
                }
            }
            if (pickRoleCard) {
                val cards by produceState<List<com.ai.assistance.operit.data.model.CharacterCard>?>(null) {
                    value = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                        runCatching {
                            com.ai.assistance.operit.data.preferences.CharacterCardManager.getInstance(context).getAllCharacterCards()
                        }.getOrDefault(emptyList())
                    }
                }
                Text(
                    stringResource(R.string.orbit_avatar_pick_role_card),
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 20.dp, bottom = 8.dp, start = 4.dp),
                )
                when {
                    cards == null -> Unit
                    cards!!.isEmpty() -> Text(
                        stringResource(R.string.orbit_avatar_no_role_cards),
                        style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(start = 4.dp),
                    )
                    else -> Surface(shape = RoundedCornerShape(18.dp), color = MaterialTheme.colorScheme.surfaceContainerHigh) {
                        androidx.compose.foundation.lazy.LazyColumn(Modifier.fillMaxWidth().heightIn(max = 280.dp)) {
                            items(cards!!, key = { it.id }) { card ->
                                Text(
                                    card.name,
                                    style = MaterialTheme.typography.bodyLarge,
                                    maxLines = 1,
                                    overflow = androidx.compose.ui.text.style.TextOverflow.Ellipsis,
                                    modifier = Modifier.fillMaxWidth()
                                        .clickable(enabled = !busy) {
                                            ask { resources.getString(R.string.orbit_avatar_draft_role_card, card.name, card.id) }
                                        }
                                        .padding(horizontal = 18.dp, vertical = 14.dp),
                                )
                            }
                        }
                    }
                }
            }
            if (pets.isNotEmpty()) {
                Text(
                    stringResource(R.string.orbit_avatar_use_pet),
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(top = 24.dp, bottom = 12.dp, start = 4.dp),
                )
                // A few columns of round previews; the list is short, so a plain flow layout is enough.
                pets.chunked(4).forEach { row ->
                    Row(Modifier.fillMaxWidth().padding(bottom = 14.dp)) {
                        row.forEach { pet ->
                            val petName = pet.settings.displayName()
                            PetAvatarChoice(
                                pet = pet,
                                enabled = !busy,
                                modifier = Modifier.weight(1f),
                                onClick = {
                                    ask {
                                        resources.getString(R.string.orbit_avatar_draft_pet, petName, pet.id)
                                    }
                                },
                            )
                        }
                        repeat(4 - row.size) { Spacer(Modifier.weight(1f)) }
                    }
                }
            }
        }
    }
}

@Composable
private fun AvatarSourceTile(
    icon: ImageVector,
    label: String,
    enabled: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    Surface(
        onClick = onClick,
        enabled = enabled,
        shape = RoundedCornerShape(22.dp),
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.55f),
        modifier = modifier,
    ) {
        Column(
            Modifier.fillMaxWidth().padding(vertical = 18.dp, horizontal = 12.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
        ) {
            Box(
                Modifier.size(44.dp).clip(CircleShape).background(MaterialTheme.colorScheme.surface),
                contentAlignment = Alignment.Center,
            ) {
                Icon(icon, contentDescription = null, modifier = Modifier.size(22.dp))
            }
            Spacer(Modifier.height(10.dp))
            Text(
                label,
                style = MaterialTheme.typography.bodyMedium,
                textAlign = TextAlign.Center,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}

@Composable
private fun PetAvatarChoice(
    pet: com.ai.assistance.operit.pet.PetProfile,
    enabled: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val resources = LocalResources.current
    val preview by produceState<androidx.compose.ui.graphics.ImageBitmap?>(null, pet) {
        value = com.ai.assistance.operit.pet.PetAvatar.preview(context, pet)
    }
    Column(
        modifier.clip(RoundedCornerShape(18.dp)).clickable(enabled = enabled, onClick = onClick).padding(vertical = 6.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
    ) {
        Box(
            Modifier.size(64.dp).clip(CircleShape).background(MaterialTheme.colorScheme.secondaryContainer),
            contentAlignment = Alignment.Center,
        ) {
            val image = preview
            if (image != null) {
                androidx.compose.foundation.Image(
                    bitmap = image,
                    contentDescription = null,
                    contentScale = androidx.compose.ui.layout.ContentScale.Crop,
                    modifier = Modifier.fillMaxSize(),
                )
            } else {
                Icon(orbitIcon("cat"), contentDescription = null, modifier = Modifier.size(26.dp))
            }
        }
        Spacer(Modifier.height(6.dp))
        Text(
            pet.settings.displayName(),
            style = MaterialTheme.typography.labelMedium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.padding(horizontal = 4.dp),
        )
    }
}

@Composable
private fun OrbitTabBar(selected: OrbitProfileTab, onSelect: (OrbitProfileTab) -> Unit) {
    Surface(
        shape = RoundedCornerShape(50),
        color = MaterialTheme.colorScheme.surface,
        border = BorderStroke(1.dp, MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.6f)),
        modifier = Modifier.fillMaxWidth(),
    ) {
        Row(Modifier.padding(6.dp)) {
            OrbitProfileTab.entries.forEach { tab ->
                val isSelected = tab == selected
                val label = stringResource(tab.label)
                Box(
                    contentAlignment = Alignment.Center,
                    modifier =
                        Modifier.weight(1f)
                            .height(48.dp)
                            .clip(RoundedCornerShape(50))
                            .background(
                                if (isSelected) MaterialTheme.colorScheme.onSurface.copy(alpha = 0.07f)
                                else Color.Transparent
                            )
                            .clickable(role = Role.Tab) { onSelect(tab) }
                            .semantics {
                                contentDescription = label
                                this.selected = isSelected
                            },
                ) {
                    Icon(
                        orbitIcon(tab.icon),
                        contentDescription = null,
                        tint =
                            if (isSelected) MaterialTheme.colorScheme.onSurface
                            else MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.size(24.dp),
                    )
                }
            }
        }
    }
}

/** One row of a profile list: a round icon, a title, up to two lines of detail and a time. */
@Composable
internal fun OrbitListRow(
    icon: ImageVector,
    title: String,
    detail: String?,
    meta: String?,
    onClick: () -> Unit,
    iconTint: Color = MaterialTheme.colorScheme.onSurfaceVariant,
    iconBackground: Color = MaterialTheme.colorScheme.onSurface.copy(alpha = 0.06f),
    showChevron: Boolean = false,
) {
    Row(
        modifier =
            Modifier.fillMaxWidth()
                .clip(RoundedCornerShape(16.dp))
                .clickable(onClick = onClick)
                .padding(vertical = 10.dp, horizontal = 4.dp),
        verticalAlignment = Alignment.Top,
    ) {
        Box(
            contentAlignment = Alignment.Center,
            modifier = Modifier.size(44.dp).clip(CircleShape).background(iconBackground),
        ) {
            Icon(icon, contentDescription = null, tint = iconTint, modifier = Modifier.size(22.dp))
        }
        Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f)) {
            Text(
                title,
                style = MaterialTheme.typography.titleMedium,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis,
            )
            if (!detail.isNullOrBlank()) {
                Text(
                    detail,
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            if (!meta.isNullOrBlank()) {
                Text(
                    meta,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.7f),
                )
            }
        }
        if (showChevron) {
            Icon(
                orbitIcon("chevron-right"),
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f),
                modifier = Modifier.padding(start = 8.dp, top = 10.dp).size(20.dp),
            )
        }
    }
}

@Composable
internal fun SectionTitle(text: String) {
    Text(
        text,
        style = MaterialTheme.typography.titleMedium,
        fontWeight = FontWeight.SemiBold,
        modifier = Modifier.padding(top = 18.dp, bottom = 4.dp),
    )
}

/** A section title with a "See all" on the right, for a list that shows only its latest rows here. */
@Composable
internal fun SectionTitle(text: String, onSeeAll: (() -> Unit)?) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Box(Modifier.weight(1f)) { SectionTitle(text) }
        if (onSeeAll != null) {
            TextButton(onClick = onSeeAll, modifier = Modifier.padding(top = 14.dp)) {
                Text(stringResource(R.string.orbit_files_show_all))
                Icon(orbitIcon("chevron-right"), contentDescription = null, modifier = Modifier.size(18.dp))
            }
        }
    }
}

@Composable
internal fun EmptyHint(text: String) {
    Text(
        text,
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        textAlign = TextAlign.Center,
        modifier = Modifier.fillMaxWidth().padding(vertical = 40.dp, horizontal = 16.dp),
    )
}

/** False while the page is kept but hidden (a sub page or the developer view covers it). */
private val LocalProfileVisible = compositionLocalOf { true }

private fun LazyListScope.loading() = item(key = "loading") {
    // The bar animates every frame, so a hidden page shows a still gap of the same size instead.
    if (LocalProfileVisible.current) {
        LinearProgressIndicator(Modifier.fillMaxWidth().padding(vertical = 24.dp))
    } else {
        Spacer(Modifier.fillMaxWidth().padding(vertical = 24.dp).height(4.dp))
    }
}

internal fun orbitActivityDate(day: LocalDate, today: LocalDate, locale: Locale): String {
    val pattern = if (locale.language == "zh") {
        if (day.year == today.year) "M月d日" else "yyyy年M月d日"
    } else {
        if (day.year == today.year) "MMM dd" else "MMM dd, yyyy"
    }
    return day.format(DateTimeFormatter.ofPattern(pattern, locale))
}

@Composable
internal fun dayLabel(day: LocalDate, today: LocalDate): String = when (day) {
    today -> stringResource(R.string.orbit_profile_today)
    today.minusDays(1) -> stringResource(R.string.orbit_profile_yesterday)
    else -> {
        val locale = LocalConfiguration.current.locales[0]
        remember(day, today, locale) { orbitActivityDate(day, today, locale) }
    }
}

@Composable
internal fun clockTime(time: Long): String {
    val context = LocalContext.current
    return remember(time, context, LocalConfiguration.current.locales[0], OrbitChatDay.formatEpoch) {
        android.text.format.DateFormat.getTimeFormat(context).format(Date(time))
    }
}

/** Registers only the header when collapsed. Each expanded row stays a separate lazy item. */
internal fun LazyListScope.activityHeader(
    key: String,
    expansion: MutableState<Map<String, Boolean>>,
    initiallyOpen: Boolean,
    title: @Composable () -> String,
): Boolean {
    val expanded = expansion.value[key] ?: initiallyOpen
    item(key = key, contentType = "activity-header") {
        val angle by animateFloatAsState(if (expanded) 180f else 0f, label = "activity-chevron")
        val state = stringResource(if (expanded) R.string.expanded else R.string.collapsed)
        Row(
            Modifier.animateItem().fillMaxWidth().clip(RoundedCornerShape(12.dp))
                .semantics { heading(); stateDescription = state }
                .clickable(role = Role.Button, onClickLabel = stringResource(if (expanded) R.string.collapse else R.string.expand)) {
                    expansion.value = expansion.value + (key to !expanded)
                }
                .heightIn(min = 48.dp).padding(horizontal = 4.dp, vertical = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Text(title(), Modifier.weight(1f), style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
            Icon(
                orbitIcon("chevron-down"),
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                modifier = Modifier.size(20.dp).graphicsLayer { rotationZ = angle },
            )
        }
    }
    return expanded
}

/** One row of the activity list: a background run or a chat turn Orbit worked on. */
internal sealed interface OrbitWorkRow {
    val key: String
    val time: Long
    data class Run(val run: OrbitActivityRow) : OrbitWorkRow {
        override val key get() = "run-${run.id}"
        override val time get() = run.startedAt
    }
    data class Turn(val turn: OrbitChatTurn) : OrbitWorkRow {
        override val key get() = "turn-${turn.process.chatId}-${turn.process.timestamps.lastOrNull()}"
        override val time get() = turn.process.time
    }
    /** Several turns of talk in a row, newest first, with no tool used in any of them. */
    data class Talk(val turns: List<OrbitChatTurn>) : OrbitWorkRow {
        // Named by its oldest turn, which stays put while newer talk joins the group.
        override val key get() = "talk-" + Turn(turns.last()).key
        override val time get() = turns.first().process.time
    }
}

/**
 * Within one day, neighbouring turns of plain talk (no tool used) in one chat become one row; a turn
 * that used a tool, or a background run, stays a row of its own and ends the group.
 */
private fun groupTalk(rows: List<OrbitWorkRow>): List<OrbitWorkRow> {
    val out = mutableListOf<OrbitWorkRow>()
    val talk = mutableListOf<OrbitChatTurn>()
    fun flush() {
        when (talk.size) {
            0 -> Unit
            1 -> out += OrbitWorkRow.Turn(talk.single())
            else -> out += OrbitWorkRow.Talk(talk.toList())
        }
        talk.clear()
    }
    rows.forEach { row ->
        val turn = (row as? OrbitWorkRow.Turn)?.turn?.takeIf { !it.usedTools }
        if (turn == null) {
            flush()
            out += row
            return@forEach
        }
        val last = talk.lastOrNull()
        if (last != null && last.process.chatId != turn.process.chatId) flush()
        talk += turn
    }
    flush()
    return out
}

internal data class OrbitActivityHistory(
    val live: List<OrbitProcess.LiveTurn>,
    val runningRuns: List<OrbitActivityRow>,
    val waitingTurns: List<OrbitChatTurn>,
    val loneAgents: List<OrbitProcess.Subagent>,
    val days: Map<LocalDate, List<OrbitWorkRow>>,
    /** Older rows exist past what was read; the list ends with "Show earlier". */
    val hasEarlier: Boolean = false,
) {
    val running = runningRuns.isNotEmpty() || live.isNotEmpty() || waitingTurns.isNotEmpty() || loneAgents.isNotEmpty()
}

internal fun orbitActivityHistory(
    /** Newest first; one row past [limit] means older runs exist. */
    readRuns: List<OrbitActivityRow>,
    chat: OrbitChatTurns?,
    live: List<OrbitProcess.LiveTurn>,
    agents: List<OrbitSubagents.LiveOwner>,
    talkChatIds: Collection<String>,
    zone: ZoneId,
    limit: Int = ACTIVITY_PAGE,
): OrbitActivityHistory {
    val moreRuns = readRuns.size > limit
    val runs = if (moreRuns) readRuns.take(limit) else readRuns
    // What Orbit is doing right now goes first: background runs still going, replies being
    // written, and finished work whose subagents are still at it.
    fun runHasAgents(run: OrbitActivityRow): Boolean {
        if (agents.isEmpty()) return false
        val chatId = OrbitProcess.TaskRun(run.id, run.generation, run.taskId, "", 0L).chatId
        return agents.any { it.chatId == chatId }
    }
    // A turn owns the subagents started from its first row until the next turn of that chat
    // begins: its reply row keeps the time it was started, so its own rows cannot bound it.
    val turnStarts: Map<String, List<Long>> = if (agents.isEmpty()) emptyMap() else
        (chat?.turns.orEmpty().mapNotNull { t -> t.process.timestamps.minOrNull()?.let { t.process.chatId to it } } +
            live.map { it.chatId to it.since })
            .groupBy({ it.first }, { it.second }).mapValues { it.value.distinct().sorted() }
    fun turnHasAgents(turn: OrbitChatTurn): Boolean {
        if (agents.isEmpty()) return false
        val from = turn.process.timestamps.minOrNull() ?: return false
        val until = OrbitWork.nextAfter(turnStarts[turn.process.chatId].orEmpty(), from) ?: Long.MAX_VALUE
        return agents.any { it.chatId == turn.process.chatId && it.startedAt >= from && it.startedAt < until }
    }
    val runningRuns = runs.filter { it.state == "RUNNING" || runHasAgents(it) }
    // chat.turns already leaves out the turn being written, so an earlier turn of a busy chat stays here.
    val waitingTurns = chat?.turns.orEmpty().filter { it.usedTools && turnHasAgents(it) }
    // Agents of Orbit's chats that no listed work owns: their turn ended quietly (a scheduled turn
    // with nothing to say) or is not listed. They are still going on, so they show on their own.
    val ownedAgents = agents.filter { owner ->
        // A reply being written owns what was asked for since it began, the way its record lists them.
        live.any { it.chatId == owner.chatId && owner.startedAt >= it.since } ||
            runningRuns.any { OrbitProcess.TaskRun(it.id, it.generation, it.taskId, "", 0L).chatId == owner.chatId } ||
            waitingTurns.any { turn ->
                val from = turn.process.timestamps.minOrNull() ?: return@any false
                val until = OrbitWork.nextAfter(turnStarts[turn.process.chatId].orEmpty(), from) ?: Long.MAX_VALUE
                turn.process.chatId == owner.chatId && owner.startedAt >= from && owner.startedAt < until
            }
    }.toSet()
    val loneAgents = agents.filter { it !in ownedAgents && it.chatId in talkChatIds }
        .mapNotNull { it.agent }.distinctBy { it.chatId }
    val runningIds = runningRuns.map { it.id }.toSet()
    val waitingKeys = waitingTurns.map { it.process.chatId to it.process.time }.toSet()
    val past = (runs.filter { it.id !in runningIds }.map { OrbitWorkRow.Run(it) } +
        chat?.turns.orEmpty().filter { (it.process.chatId to it.process.time) !in waitingKeys }.map { OrbitWorkRow.Turn(it) })
        .distinctBy { it.key }
    // Below the oldest run read, or the oldest turn of a chat cut short, some rows may be missing;
    // the list stops there, so no gap shows, and "Show earlier" reads on.
    val coveredFrom = listOfNotNull(runs.lastOrNull()?.startedAt?.takeIf { moreRuns }, chat?.coveredFrom).maxOrNull()
    val complete = if (coveredFrom == null) past else past.filter { it.time >= coveredFrom }
    val days = complete
        .sortedByDescending { it.time }
        .take(limit)
        .groupBy { Instant.ofEpochMilli(it.time).atZone(zone).toLocalDate() }
        .mapValues { groupTalk(it.value) }
    val hasEarlier = coveredFrom != null || complete.size > limit
    return OrbitActivityHistory(live, runningRuns, waitingTurns, loneAgents, days, hasEarlier)
}

private fun LazyListScope.activitySection(
    who: String,
    history: OrbitActivityHistory?,
    chat: OrbitChatTurns?,
    today: LocalDate,
    tasks: List<OrbitTaskEntity>?,
    schedules: List<OrbitTaskEntity>,
    expansion: MutableState<Map<String, Boolean>>,
    onOpenTask: (String) -> Unit,
    onOpenProcess: (OrbitProcess) -> Unit,
    onShowSchedules: () -> Unit,
    loadingEarlier: Boolean,
    readFailed: Boolean,
    onShowEarlier: () -> Unit,
) {
    if (history == null) return loading()
    if (history.running && activityHeader("running-title", expansion, initiallyOpen = true) {
            stringResource(R.string.orbit_profile_running)
        }) {
        items(history.live, key = { "live-${it.chatId}" }) { turn ->
            Box(Modifier.animateItem()) {
            OrbitListRow(
                icon = orbitIcon("loader"),
                title = turn.title,
                detail = stringResource(R.string.orbit_profile_running_chat),
                meta = clockTime(turn.time),
                showChevron = true,
                onClick = { onOpenProcess(turn) },
            )
            }
        }
        items(history.runningRuns, key = { "running-${it.id}" }) { run ->
            Box(Modifier.animateItem()) { RunRow(run, who, onOpenProcess, agentsWorking = run.state != "RUNNING") }
        }
        items(history.waitingTurns, key = { "waiting-${it.process.chatId}-${it.process.time}" }) { turn ->
            Box(Modifier.animateItem()) {
            OrbitListRow(
                icon = orbitIcon("loader"),
                title = turn.process.title.ifBlank { stringResource(R.string.orbit_turn_untitled, who) },
                detail = stringResource(R.string.orbit_profile_running_agents),
                meta = clockTime(turn.process.time),
                showChevron = true,
                onClick = { onOpenProcess(turn.process) },
            )
            }
        }
        items(history.loneAgents, key = { "agent-${it.chatId}" }) { agent ->
            Box(Modifier.animateItem()) {
            OrbitListRow(
                icon = orbitIcon("loader"),
                title = agent.title.ifBlank { agent.path },
                detail = stringResource(R.string.orbit_profile_running_agents),
                meta = clockTime(agent.time),
                showChevron = true,
                onClick = { onOpenProcess(agent) },
            )
            }
        }
    }
    // Folded at first: only the next few runs here, every schedule on the Schedules tab.
    if (schedules.isNotEmpty() && activityHeader("scheduled-title", expansion, initiallyOpen = false) {
            pluralStringResource(R.plurals.orbit_activity_scheduled, schedules.size, schedules.size)
        }) {
        items(schedules.take(LATEST_SHOWN), key = { "upcoming-${it.id}" }) { task ->
            Box(Modifier.animateItem()) { ScheduleRow(task, tasks.orEmpty(), onOpenTask) }
        }
        item(key = "upcoming-all") {
            CenteredAction(stringResource(R.string.orbit_activity_scheduled_all), Modifier.animateItem(), onClick = onShowSchedules)
        }
    }
    // Background runs show at once; the chat turns, read from every chat, join them when ready.
    if (chat == null || tasks == null) loading()
    if (chat?.failed == true) {
        item(key = "turns-failed") { EmptyHint(stringResource(R.string.orbit_activity_load_failed)) }
    }
    if (chat?.failed == false && tasks != null && !readFailed && !loadingEarlier &&
        history.days.isEmpty() && !history.running && schedules.isEmpty()
    ) {
        item(key = "empty") { EmptyHint(stringResource(R.string.orbit_profile_activity_empty)) }
    }
    history.days.forEach { (day, dayRows) ->
        val expanded = activityHeader("day-$day", expansion, initiallyOpen = day == today) { dayLabel(day, today) }
        if (!expanded) return@forEach
        items(dayRows, key = { it.key }) { row ->
            Box(Modifier.animateItem()) {
            when (row) {
                is OrbitWorkRow.Run -> RunRow(row.run, who, onOpenProcess)
                is OrbitWorkRow.Turn -> {
                    val turn = row.turn
                    OrbitListRow(
                        icon = orbitIcon("message-circle"),
                        title = turn.process.title.ifBlank { stringResource(R.string.orbit_turn_untitled, who) },
                        detail = turn.reply.ifBlank { stringResource(R.string.orbit_turn_no_reply) },
                        meta = clockTime(turn.process.time),
                        showChevron = true,
                        onClick = { onOpenProcess(turn.process) },
                    )
                }
                is OrbitWorkRow.Talk -> {
                    val newest = row.turns.first()
                    val title = stringResource(R.string.orbit_activity_talk_title, row.turns.size)
                    OrbitListRow(
                        icon = orbitIcon("messages-square"),
                        title = title,
                        detail = newest.process.title.ifBlank { newest.reply }
                            .ifBlank { stringResource(R.string.orbit_turn_no_reply) },
                        meta = clockTime(newest.process.time),
                        showChevron = true,
                        onClick = {
                            val oldest = row.turns.last()
                            onOpenProcess(
                                OrbitProcess.ChatTurn(
                                    chatId = oldest.process.chatId,
                                    timestamps = row.turns.flatMap { it.process.timestamps }.distinct().sorted(),
                                    title = title,
                                    time = oldest.process.time,
                                    // The merged turns end where the newest of them does.
                                    nextTurnAt = row.turns.maxByOrNull { it.process.time }?.process?.nextTurnAt,
                                )
                            )
                        },
                    )
                }
            }
            }
        }
    }
    if (history.hasEarlier || readFailed || loadingEarlier) {
        item(key = "show-earlier") {
            CenteredAction(
                stringResource(if (readFailed) R.string.orbit_activity_earlier_retry else R.string.orbit_activity_show_earlier),
                Modifier.animateItem(),
                loading = loadingEarlier,
                onClick = onShowEarlier,
            )
        }
    }
}

/** A quiet centered text action closing a list, like Muse's "View all scheduled tasks". */
@Composable
internal fun CenteredAction(
    text: String,
    modifier: Modifier = Modifier,
    loading: Boolean = false,
    onClick: () -> Unit,
) {
    Box(modifier.fillMaxWidth().padding(vertical = 4.dp), contentAlignment = Alignment.Center) {
        // While reading, a small spinner takes the label's place and taps do nothing.
        TextButton(onClick = onClick, enabled = !loading) {
            Box(contentAlignment = Alignment.Center) {
                Text(
                    text,
                    style = MaterialTheme.typography.titleSmall,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.graphicsLayer { alpha = if (loading) 0f else 1f },
                )
                if (loading) {
                    CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                }
            }
        }
    }
}

/** What the activity list asks to read: [pages] of past work; [attempt] makes each ask new. */
private data class HistoryRequest(val pages: Int, val attempt: Int = 0)

/** Background runs read for [pages] pages. */
private data class ActivityPage(val orbitId: String, val pages: Int, val runs: List<OrbitActivityRow>)

/** The ask (its attempt) a source last finished reading, and whether that read failed. */
private data class ReadDone(val attempt: Int, val failed: Boolean)

/**
 * The schedules the activity list previews, soonest first. Only active timed tasks have a real
 * next run; place triggers and event tasks have none, and paused ones come last.
 */
internal fun orbitUpcomingSchedules(schedules: List<OrbitTaskEntity>): List<OrbitTaskEntity> {
    fun timed(task: OrbitTaskEntity) = task.state == "ACTIVE" &&
        task.kind != com.ai.assistance.operit.features.orbit.OrbitGeofence.KIND && task.scheduleMode != "EVENT"
    return schedules.sortedWith(
        compareBy<OrbitTaskEntity> { if (timed(it)) 0 else if (it.state == "ACTIVE") 1 else 2 }
            .thenBy { if (timed(it)) it.nextRunAt else 0L }
    )
}

/** Rows the activity list reads at first, and how many more each "Show earlier" adds. */
private const val ACTIVITY_PAGE = 200

/** One background run in the activity list. */
@Composable
private fun RunRow(
    run: OrbitActivityRow,
    who: String,
    onOpenProcess: (OrbitProcess) -> Unit,
    /** The run itself is over, but subagents it sent are still working. */
    agentsWorking: Boolean = false,
) {
    val failed = run.state == "FAILED" || run.state == "INTERRUPTED"
    OrbitListRow(
        icon = orbitIcon(
            when {
                run.state == "RUNNING" || agentsWorking -> "loader"
                failed -> "circle-alert"
                run.kind == "DAILY" -> "heart-handshake"
                run.kind == "URL_CHANGE" -> "eye"
                run.kind == com.ai.assistance.operit.features.orbit.OrbitWatchSources.KIND -> "radar"
                else -> "sparkles"
            }
        ),
        title = OrbitWork.listLine(run.title).ifBlank { stringResource(R.string.orbit_turn_untitled, who) },
        detail = if (agentsWorking) stringResource(R.string.orbit_profile_running_agents) else runDetail(run),
        meta = clockTime(run.startedAt),
        iconTint = if (failed && !agentsWorking) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
        showChevron = true,
        onClick = {
            onOpenProcess(OrbitProcess.TaskRun(run.id, run.generation, run.taskId, OrbitWork.listLine(run.title),
                run.startedAt, running = run.state == "RUNNING" || agentsWorking))
        },
    )
}

@Composable
private fun runDetail(run: OrbitActivityRow): String = when (run.state) {
    "RUNNING" -> stringResource(R.string.orbit_task_running)
    "CANCELLED" -> stringResource(R.string.orbit_run_cancelled)
    // A run that was only skipped says so itself; "paused" is for one that left no reason.
    "INTERRUPTED" -> run.error.ifBlank { stringResource(R.string.orbit_profile_run_interrupted) }
    "FAILED" -> run.error.ifBlank { stringResource(R.string.orbit_run_failed_unknown) }
    else -> run.observation.ifBlank { stringResource(R.string.orbit_task_no_result) }
}.let(OrbitWork::listLine)

private fun LazyListScope.approvalsSection(
    tasks: List<OrbitTaskEntity>?,
    approvals: List<com.ai.assistance.operit.features.orbit.OrbitApprovals.Approval>?,
    usage: List<com.ai.assistance.operit.features.orbit.OrbitVaultUsage.Key>,
    onOpenKeyUse: () -> Unit,
    onOpenRecords: () -> Unit,
    onOpenTask: (String) -> Unit,
    onOpenApproval: (com.ai.assistance.operit.features.orbit.OrbitApprovals.Approval) -> Unit,
) {
    if (tasks == null || approvals == null) return loading()
    val waiting = tasks.filter { it.state == "WAITING_USER" || it.state == "VERIFY" }
    val asking = approvals.filter { it.pending }
    val records = approvals.filterNot { it.pending }
    if (waiting.isEmpty() && approvals.isEmpty() && usage.isEmpty()) {
        item(key = "empty") { EmptyHint(stringResource(R.string.orbit_profile_approvals_empty)) }
        return
    }
    if (asking.isNotEmpty() || waiting.isNotEmpty()) {
        item(key = "waiting-title") { SectionTitle(stringResource(R.string.orbit_profile_waiting)) }
        items(asking, key = { "asking-${it.id}" }) { a ->
            OrbitListRow(
                icon = orbitIcon(approvalIcon(a)),
                title = a.title,
                detail = OrbitWork.listLine(a.detail),
                meta = relativeTime(a.createdAt),
                iconTint = MaterialTheme.colorScheme.primary,
                iconBackground = MaterialTheme.colorScheme.primary.copy(alpha = 0.12f),
                showChevron = true,
                onClick = { onOpenApproval(a) },
            )
        }
        items(waiting, key = { "waiting-${it.id}" }) { task ->
            OrbitListRow(
                icon = orbitIcon("hand"),
                title = task.title,
                detail = taskState(task),
                meta = relativeTime(task.updatedAt),
                iconTint = MaterialTheme.colorScheme.primary,
                iconBackground = MaterialTheme.colorScheme.primary.copy(alpha = 0.12f),
                showChevron = true,
                onClick = { onOpenTask(task.id) },
            )
        }
    }
    // Which saved keys were used, one row per key, most recently used first; kept apart from the approvals.
    // Only the latest few show here; the rest are on their own pages.
    if (usage.isNotEmpty()) {
        item(key = "usage-title") {
            SectionTitle(stringResource(R.string.orbit_vault_usage_title), onOpenKeyUse.takeIf { usage.size > LATEST_SHOWN })
        }
        items(usage.take(LATEST_SHOWN), key = { "usage-${it.entryId}" }) { key -> VaultUsageRow(key) }
    }
    if (records.isNotEmpty()) {
        item(key = "actions-title") {
            SectionTitle(stringResource(R.string.orbit_profile_approval_records), onOpenRecords.takeIf { records.size > LATEST_SHOWN })
        }
        items(records.take(LATEST_SHOWN), key = { "record-${it.id}" }) { a -> ApprovalRecordRow(a) { onOpenApproval(a) } }
    }
}

/** How many key uses and approval records the profile shows before "See all". */
private const val LATEST_SHOWN = 3

/** One answered approval. */
@Composable
internal fun ApprovalRecordRow(a: com.ai.assistance.operit.features.orbit.OrbitApprovals.Approval, onClick: () -> Unit) {
    val vault = a.kind == com.ai.assistance.operit.features.orbit.OrbitApprovals.VAULT_SAVED
    // "Don't remind me" on a permission card is a choice, not a refusal, so it is not shown in red.
    val denied = a.state == com.ai.assistance.operit.features.orbit.OrbitApprovals.DENIED &&
        a.kind != com.ai.assistance.operit.features.orbit.OrbitApprovals.PERMISSION
    OrbitListRow(
        icon = orbitIcon(approvalIcon(a)),
        title = if (vault) stringResource(R.string.orbit_approval_vault_row, a.title) else a.title,
        detail = if (vault) null else OrbitWork.listLine(a.detail),
        meta = approvalStateText(a) + " · " + relativeTime(a.decidedAt.takeIf { it > 0 } ?: a.createdAt),
        iconTint = if (denied) MaterialTheme.colorScheme.error else MaterialTheme.colorScheme.onSurfaceVariant,
        onClick = onClick,
    )
}

/** One saved key's use: tap to see everyone who used it. */
@Composable
internal fun VaultUsageRow(key: com.ai.assistance.operit.features.orbit.OrbitVaultUsage.Key) {
    var open by rememberSaveable(key.entryId) { mutableStateOf(false) }
    Column {
        val first = key.callers.firstOrNull()
        OrbitListRow(
            icon = orbitIcon("key-round"),
            title = key.site,
            detail = first?.let {
                vaultCallerName(it) + if (key.callers.size > 1)
                    stringResource(R.string.orbit_vault_usage_more_callers, key.callers.size - 1) else ""
            },
            meta = stringResource(R.string.orbit_vault_usage_meta, key.total, relativeTime(key.last)),
            onClick = { open = !open },
        )
        if (open) {
            key.callers.forEach { c ->
                Text(
                    stringResource(R.string.orbit_vault_usage_caller, vaultCallerName(c), c.count, relativeTime(c.last)),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(start = 60.dp, end = 8.dp, bottom = 6.dp),
                )
            }
        }
    }
}

@Composable
private fun vaultCallerName(c: com.ai.assistance.operit.features.orbit.OrbitVaultUsage.Caller): String = when {
    c.key == com.ai.assistance.operit.features.orbit.OrbitVaultUsage.ORBIT -> stringResource(R.string.orbit_vault_usage_orbit)
    c.key == com.ai.assistance.operit.features.orbit.OrbitVaultUsage.BROWSER -> stringResource(R.string.orbit_vault_usage_browser)
    c.key == com.ai.assistance.operit.features.orbit.OrbitVaultUsage.SUBAGENT -> stringResource(R.string.orbit_vault_usage_subagent)
    c.key.startsWith("hook:") -> stringResource(R.string.orbit_vault_usage_hook,
        c.label.ifBlank { stringResource(R.string.orbit_vault_usage_hook_unnamed) })
    c.key.startsWith("package:") -> stringResource(R.string.orbit_vault_usage_package, c.key.removePrefix("package:"))
    else -> c.key
}

internal fun relativeTime(time: Long): String =
    DateUtils.getRelativeTimeSpanString(time, System.currentTimeMillis(), DateUtils.MINUTE_IN_MILLIS).toString()

/** A background screen as its row shows it; [usedAt] is to the minute. */
private data class AppRow(
    val id: String,
    val label: String,
    val control: com.ai.assistance.operit.core.tools.phone.PhoneBackgroundControl.Control,
    val done: Boolean,
    val usedAt: Long,
)

/**
 * The pages the Orbit has open in its browser and the apps it runs on a background screen;
 * tapping one shows it, and the user can take over there.
 */
private fun LazyListScope.browserSection(
    orbit: OrbitProfile,
    who: String,
    pages: List<OrbitBrowserWatch.Work>,
    apps: List<AppRow>,
    onOpenOwn: () -> Unit,
    onOpenApp: (AppRow) -> Unit,
    onOpen: (OrbitBrowserWatch.Work) -> Unit,
) {
    item(key = "browser-own") { OpenBrowserCard(orbit, onOpenOwn) }
    if (pages.isEmpty() && apps.isEmpty()) {
        item(key = "browser-empty") {
            EmptyHint(
                stringResource(R.string.orbit_profile_browser_empty) + "\n" +
                    stringResource(R.string.orbit_profile_browser_empty_desc, who),
            )
        }
        return
    }
    if (apps.isNotEmpty()) {
        item(key = "phone-count") { SectionTitle(stringResource(R.string.orbit_profile_phone_count, apps.size)) }
        items(apps, key = { "phone-${it.id}" }) { screen ->
            val label = remember(screen.label) { screen.label.replace(Regex("[\\r\\n\\[\\]<>]"), " ").trim() }
            OrbitListRow(
                icon = orbitIcon("smartphone"),
                title = label.ifBlank { stringResource(R.string.orbit_phone_card_title) },
                detail = when {
                    // The user's control wins over "done", as on the full view.
                    screen.control == com.ai.assistance.operit.core.tools.phone.PhoneBackgroundControl.Control.USER ->
                        stringResource(R.string.orbit_browser_watch_yours)
                    screen.control == com.ai.assistance.operit.core.tools.phone.PhoneBackgroundControl.Control.WAITING ->
                        stringResource(R.string.orbit_browser_watch_waiting, who)
                    screen.done -> stringResource(R.string.orbit_phone_card_done, who)
                    else -> stringResource(R.string.orbit_phone_card_working, who)
                },
                meta = relativeTime(screen.usedAt),
                showChevron = true,
                onClick = { onOpenApp(screen) },
            )
        }
    }
    if (pages.isEmpty()) return
    item(key = "browser-count") { SectionTitle(stringResource(R.string.orbit_profile_browser_count, pages.size)) }
    items(pages, key = { "browser-${it.executorChatId}" }) { work ->
        val host = remember(work.url) { runCatching { Uri.parse(work.url).host }.getOrNull()?.removePrefix("www.") }
        OrbitListRow(
            icon = orbitIcon("monitor"),
            title = work.title.ifBlank { host ?: work.url },
            detail = host ?: work.url.takeIf { it.isNotBlank() },
            meta = relativeTime(work.lastActionAt),
            showChevron = true,
            onClick = { onOpen(work) },
        )
    }
}

/**
 * Opens a browser window of the user's own: Orbit keeps using its pages meanwhile, and a site the
 * user signs in to here is signed in for Orbit too.
 */
@Composable
private fun OpenBrowserCard(orbit: OrbitProfile, onOpen: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Surface(
        onClick = onOpen,
        shape = RoundedCornerShape(24.dp),
        color = colors.primaryContainer.copy(alpha = 0.55f),
        modifier = Modifier.fillMaxWidth().padding(horizontal = 16.dp, vertical = 8.dp),
    ) {
        Box(Modifier.fillMaxWidth().height(200.dp)) {
            // A small browser window with the Orbit in it.
            Surface(
                shape = RoundedCornerShape(10.dp),
                color = colors.surface,
                shadowElevation = 2.dp,
                modifier = Modifier.align(Alignment.TopCenter).padding(top = 24.dp).width(200.dp).height(112.dp),
            ) {
                Column {
                    Row(
                        Modifier.fillMaxWidth().background(colors.surfaceVariant).padding(horizontal = 8.dp, vertical = 6.dp),
                        horizontalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        listOf(Color(0xFFFF5F57), Color(0xFFFEBC2E), Color(0xFF28C840)).forEach {
                            Box(Modifier.size(6.dp).clip(CircleShape).background(it))
                        }
                    }
                    Column(
                        Modifier.fillMaxWidth().padding(top = 10.dp),
                        horizontalAlignment = Alignment.CenterHorizontally,
                    ) {
                        OrbitAvatar(orbit = orbit, size = 28)
                        Box(
                            Modifier.padding(top = 10.dp).width(150.dp).height(12.dp)
                                .clip(CircleShape).background(colors.surfaceVariant),
                        )
                    }
                }
            }
            Surface(
                shape = CircleShape,
                color = colors.surface,
                modifier = Modifier.align(Alignment.BottomEnd).padding(12.dp),
            ) {
                Row(
                    Modifier.padding(horizontal = 16.dp, vertical = 10.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(8.dp),
                ) {
                    Text(stringResource(R.string.orbit_profile_browser_open), style = MaterialTheme.typography.bodyLarge)
                    Icon(orbitIcon("maximize-2"), contentDescription = null, modifier = Modifier.size(18.dp))
                }
            }
        }
    }
}

/** User schedules on both profile tabs. An internal ONCE check-in is distinct from an ONCE reminder. */
internal fun orbitUserSchedules(tasks: List<OrbitTaskEntity>, routineIds: Set<String>): List<OrbitTaskEntity> =
    tasks.filter { it.id !in routineIds && it.state != "CANCELLED" && it.state != "DONE" && it.kind != "ONCE" }

private fun LazyListScope.schedulesSection(
    routineIds: Set<String>,
    tasks: List<OrbitTaskEntity>?,
    live: List<OrbitTaskEntity>,
    onOpenTask: (String) -> Unit,
    onOpenAll: () -> Unit,
    onOpenSystem: () -> Unit,
) {
    if (tasks == null) return loading()
    // Finished, cancelled and one-off tasks are not schedules, but the user can still find them here.
    if (tasks.isNotEmpty()) item(key = "all-tasks") {
        OrbitListRow(
            icon = orbitIcon("list-checks"),
            title = stringResource(R.string.orbit_tasks_all),
            detail = stringResource(R.string.orbit_tasks_all_desc, tasks.size),
            meta = null,
            showChevron = true,
            onClick = onOpenAll,
        )
    }
    // Orbit's own routines sit together in one row at the bottom, so the groups show only the user's tasks.
    val system = tasks.filter { it.id in routineIds }
    if (live.isEmpty()) item(key = "empty") { EmptyHint(stringResource(R.string.orbit_profile_schedules_empty)) }
    val groups = listOf(
        R.string.orbit_geofence_group to live.filter { it.kind == com.ai.assistance.operit.features.orbit.OrbitGeofence.KIND },
        R.string.orbit_profile_schedule_once to live.filter { it.kind != "DAILY" && it.kind != com.ai.assistance.operit.features.orbit.OrbitGeofence.KIND && it.scheduleMode == "ONCE" }
            .sortedBy { it.nextRunAt },
        R.string.orbit_profile_schedule_daily to live.filter { it.kind == "DAILY" || it.scheduleMode == "DAILY" }
            .sortedBy { it.dailyMinute },
        R.string.orbit_profile_schedule_weekly to live.filter { it.kind != "DAILY" && it.scheduleMode == "WEEKLY" }
            .sortedBy { it.nextRunAt },
        R.string.orbit_profile_schedule_monthly to live.filter { it.kind != "DAILY" && it.scheduleMode == "MONTHLY" }
            .sortedBy { it.nextRunAt },
        R.string.orbit_profile_schedule_yearly to live.filter { it.kind != "DAILY" && it.scheduleMode == "YEARLY" }
            .sortedBy { it.nextRunAt },
        R.string.orbit_profile_schedule_interval to live.filter { it.kind != "DAILY" && it.kind != com.ai.assistance.operit.features.orbit.OrbitGeofence.KIND && it.scheduleMode == "INTERVAL" },
        R.string.orbit_profile_schedule_event to live.filter { it.kind != "DAILY" && it.scheduleMode == "EVENT" },
    )
    groups.forEach { (label, group) ->
        if (group.isEmpty()) return@forEach
        item(key = "schedule-title-$label") { SectionTitle(stringResource(label)) }
        items(group, key = { "schedule-${it.id}" }) { task ->
            ScheduleRow(task, tasks, onOpenTask)
        }
    }
    if (system.isNotEmpty()) {
        // A gap instead of a section title: the row's own title already says "System tasks".
        item(key = "system-gap") { Spacer(Modifier.height(16.dp)) }
        item(key = "system-tasks") {
            val waiting = system.count { it.state == "WAITING_USER" || it.state == "VERIFY" }
            OrbitListRow(
                icon = orbitIcon("settings-2"),
                title = stringResource(R.string.orbit_tasks_group_system),
                detail = system.joinToString(stringResource(R.string.orbit_tasks_system_separator)) { it.title },
                meta = if (waiting > 0) pluralStringResource(R.plurals.orbit_tasks_system_waiting, waiting, waiting) else null,
                showChevron = true,
                onClick = onOpenSystem,
            )
        }
    }
}

@Composable
private fun ScheduleRow(task: OrbitTaskEntity, tasks: List<OrbitTaskEntity>, onOpenTask: (String) -> Unit) {
    val (icon, detail) = taskIconAndSchedule(task, tasks)
    OrbitListRow(
        icon = orbitIcon(icon),
        title = task.title,
        detail = detail,
        meta = when {
            task.state != "ACTIVE" -> taskState(task)
            task.scheduleMode == "EVENT" || task.kind == com.ai.assistance.operit.features.orbit.OrbitGeofence.KIND -> null
            task.scheduleMode == "ONCE" -> clockTime(task.nextRunAt)
            else -> stringResource(R.string.orbit_task_next, relativeTime(task.nextRunAt))
        },
        showChevron = true,
        onClick = { onOpenTask(task.id) },
    )
}

/** The icon for a task's schedule; cheap, for rows that do not show the time text. */
internal fun taskScheduleIcon(task: OrbitTaskEntity): String = when {
    task.kind == com.ai.assistance.operit.features.orbit.OrbitGeofence.KIND -> "map-pin"
    task.kind == "DAILY" || task.scheduleMode == "DAILY" -> "calendar-clock"
    task.scheduleMode == "WEEKLY" -> "calendar-range"
    task.scheduleMode == "MONTHLY" -> "calendar-days"
    task.scheduleMode == "YEARLY" -> "calendar-heart"
    task.scheduleMode == "ONCE" -> "bell"
    task.scheduleMode == "EVENT" -> "zap"
    task.kind == com.ai.assistance.operit.features.orbit.OrbitWatchSources.KIND -> watchIcon(task)
    else -> "timer"
}

/** The icon and the "when" line of a task, the same in the schedule list and the task page. */
@Composable
internal fun taskIconAndSchedule(task: OrbitTaskEntity, tasks: List<OrbitTaskEntity>): Pair<String, String> {
    return when {
        task.kind == com.ai.assistance.operit.features.orbit.OrbitGeofence.KIND -> "map-pin" to geofenceSchedule(task)
        task.kind == "DAILY" || task.scheduleMode == "DAILY" -> "calendar-clock" to stringResource(
            R.string.orbit_profile_schedule_daily_at,
            String.format(Locale.ROOT, "%02d:%02d", task.dailyMinute / 60, task.dailyMinute % 60),
        )
        task.scheduleMode == "WEEKLY" -> "calendar-range" to calendarScheduleText(task)
        task.scheduleMode == "MONTHLY" -> "calendar-days" to calendarScheduleText(task)
        task.scheduleMode == "YEARLY" -> "calendar-heart" to calendarScheduleText(task)
        task.scheduleMode == "ONCE" -> "bell" to (DateFormat.getDateInstance(DateFormat.MEDIUM)
            .format(Date(task.nextRunAt)) + watchSuffix(task))
        task.scheduleMode == "EVENT" -> {
            val trigger = tasks.firstOrNull { it.id == task.triggerTaskId }?.title ?: task.triggerTaskId
            "zap" to (stringResource(R.string.orbit_task_event_wait, trigger) + watchSuffix(task))
        }
        task.kind == com.ai.assistance.operit.features.orbit.OrbitWatchSources.KIND ->
            watchIcon(task) to (watchLabel(task) + " · " + intervalText(task.intervalMinutes))
        else -> "timer" to intervalText(task.intervalMinutes)
    }
}

@Composable
internal fun intervalText(minutes: Int): String =
    if (minutes % 60 == 0) stringResource(R.string.orbit_profile_every_hours, minutes / 60)
    else stringResource(R.string.orbit_profile_every_minutes, minutes)

/** "每周一、周三 09:00", "每月 15 日 09:00" or "每年 12月3日 09:00" in the app's language. */
@Composable
private fun calendarScheduleText(task: OrbitTaskEntity): String {
    val locale = androidx.compose.ui.platform.LocalConfiguration.current.locales[0]
    val resources = LocalContext.current.resources
    val time = String.format(Locale.ROOT, "%02d:%02d", task.dailyMinute / 60, task.dailyMinute % 60)
    val schedule = com.ai.assistance.operit.features.orbit.OrbitCalendarSchedule
    return runCatching {
        when (task.scheduleMode) {
            "WEEKLY" -> resources.getString(
                R.string.orbit_profile_schedule_weekly_at,
                schedule.weekdays(task.calendarRule).joinToString(resources.getString(R.string.orbit_profile_weekday_separator)) {
                    schedule.dayOfWeek(it).getDisplayName(java.time.format.TextStyle.SHORT, locale)
                },
                time,
            )
            "MONTHLY" -> resources.getString(R.string.orbit_profile_schedule_monthly_at, task.calendarRule.toInt(), time)
            else -> {
                val (month, day) = schedule.monthDay(task.calendarRule)
                val pattern = android.text.format.DateFormat.getBestDateTimePattern(locale, "MMMd")
                val date = java.time.MonthDay.of(month, day)
                    .format(java.time.format.DateTimeFormatter.ofPattern(pattern, locale))
                resources.getString(R.string.orbit_profile_schedule_yearly_at, date, time)
            }
        }
    }.getOrDefault(time)
}

@Composable
private fun IdentitySection(
    orbit: OrbitProfile,
    onOpenIdentity: () -> Unit,
    onOpenSoul: () -> Unit,
    onOpenMemory: () -> Unit,
    onOpenMemoryLibrary: () -> Unit,
    onOpenUser: () -> Unit,
    onOpenFiles: () -> Unit,
) {
    val context = LocalContext.current
    val resources = LocalResources.current
    val lifecycle by androidx.lifecycle.compose.LocalLifecycleOwner.current.lifecycle.currentStateFlow.collectAsState()
    val visible = LocalProfileVisible.current && lifecycle.isAtLeast(androidx.lifecycle.Lifecycle.State.RESUMED)
    val hue by rememberSaveable(orbit.id) { mutableIntStateOf(kotlin.random.Random.nextInt(360)) }
    val dates by produceState<OrbitIdentityDates?>(null, orbit.id, visible) {
        while (visible) {
            value = loadOrbitIdentityDates(context, orbit.id)
            kotlinx.coroutines.delay(15_000)
        }
    }
    Column(Modifier.fillMaxWidth().padding(top = 8.dp)) {
        Text(
            orbit.name.ifBlank { stringResource(R.string.nav_orbit) },
            style = MaterialTheme.typography.titleMedium,
            modifier = Modifier.padding(bottom = 6.dp),
        )
        Text(
            stringResource(R.string.orbit_profile_identity_help, orbitName(orbit)),
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.padding(bottom = 12.dp),
        )
        // Like Muse: one wide button opens IDENTITY.md, Orbit's name, character and vibe.
        Surface(
            onClick = onOpenIdentity,
            shape = RoundedCornerShape(20.dp),
            color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f),
            modifier = Modifier.fillMaxWidth().padding(bottom = 18.dp),
        ) {
            Row(
                Modifier.fillMaxWidth().padding(vertical = 16.dp),
                horizontalArrangement = Arrangement.Center,
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Icon(orbitIcon("pencil"), contentDescription = null, modifier = Modifier.size(20.dp))
                Spacer(Modifier.width(10.dp))
                Text(stringResource(R.string.orbit_profile_edit_identity), style = MaterialTheme.typography.titleMedium)
            }
        }
        Row(horizontalArrangement = Arrangement.spacedBy(14.dp)) {
            OrbitIdentityCard(
                title = stringResource(R.string.orbit_profile_soul_card),
                icon = orbitIcon("heart"),
                hue = hue,
                modifiedAt = dates?.soul,
                animated = visible,
                onClick = onOpenSoul,
                modifier = Modifier.weight(1f),
            )
            OrbitIdentityCard(
                title = stringResource(R.string.orbit_profile_memory_card),
                icon = orbitIcon("brain"),
                hue = (hue + 115) % 360,
                modifiedAt = dates?.memory,
                animated = visible,
                onClick = onOpenMemory,
                modifier = Modifier.weight(1f),
            )
        }
        // user.md: what Orbit knows about the user. A wide card under the two square ones.
        OrbitIdentityCard(
            title = stringResource(R.string.orbit_profile_user_card),
            icon = orbitIcon("user-round"),
            hue = (hue + 230) % 360,
            modifiedAt = dates?.user,
            animated = visible,
            onClick = onOpenUser,
            compact = true,
            modifier = Modifier.fillMaxWidth().padding(top = 14.dp),
        )
        // The full memory library (profile, notes, skills, review history) sits below the cards;
        // the Memory card itself opens memory.md.
        IdentityNavRow("folder-open", stringResource(R.string.orbit_files_row), stringResource(R.string.orbit_files_row_desc), onOpenFiles)
        IdentityNavRow("sparkles", stringResource(R.string.orbit_memory_row), stringResource(R.string.orbit_memory_row_desc), onOpenMemoryLibrary)
        OrbitExportRow(orbit)
    }
}

/** Like Muse's data export: one zip with Orbit's files, memory, records and chat, handed to the share sheet. */
@Composable
private fun OrbitExportRow(orbit: OrbitProfile) {
    val context = LocalContext.current
    val resources = LocalResources.current
    val exporting by com.ai.assistance.operit.features.orbit.OrbitDataExport.running.collectAsState()
    // The zip holds every chat and memory, so a tap only asks first.
    var confirming by remember { mutableStateOf(false) }
    fun startExport() = startOrbitExport(context, orbit)
    IdentityNavRow(
        if (exporting) "loader" else "archive",
        stringResource(if (exporting) R.string.orbit_export_running else R.string.orbit_export_row),
        stringResource(R.string.orbit_export_row_desc),
    ) {
        if (!exporting) confirming = true
    }
    if (confirming) {
        OrbitDialog(
            onDismissRequest = { confirming = false },
            title = stringResource(R.string.orbit_export_confirm_title, orbitName(orbit)),
            text = { Text(stringResource(R.string.orbit_export_confirm_message)) },
            confirmButton = {
                OrbitDialogAction(onClick = {
                    confirming = false
                    startExport()
                }) { Text(stringResource(R.string.orbit_export_confirm)) }
            },
            dismissButton = {
                OrbitDialogAction(onClick = { confirming = false }, secondary = true) {
                    Text(stringResource(android.R.string.cancel))
                }
            },
        )
    }
}

@Composable
private fun IdentityNavRow(icon: String, title: String, description: String, onClick: () -> Unit) {
    Surface(
        onClick = onClick,
        shape = RoundedCornerShape(20.dp),
        color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f),
        modifier = Modifier.fillMaxWidth().padding(top = 14.dp),
    ) {
        Row(
            Modifier.fillMaxWidth().padding(horizontal = 18.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(orbitIcon(icon), contentDescription = null, modifier = Modifier.size(22.dp))
            Spacer(Modifier.width(14.dp))
            Column(Modifier.weight(1f)) {
                Text(title, style = MaterialTheme.typography.titleMedium)
                Text(
                    description,
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }
            Icon(orbitIcon("chevron-right"), contentDescription = null, modifier = Modifier.size(20.dp),
                tint = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

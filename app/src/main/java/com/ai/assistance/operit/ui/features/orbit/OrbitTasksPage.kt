package com.ai.assistance.operit.ui.features.orbit

import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import androidx.activity.compose.BackHandler
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.tween
import androidx.compose.animation.slideInHorizontally
import androidx.compose.animation.slideOutHorizontally
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.RectangleShape
import androidx.compose.ui.graphics.Shape
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.platform.LocalResources
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.IntOffset
import androidx.compose.ui.unit.dp
import com.ai.assistance.operit.R
import com.ai.assistance.operit.data.model.OrbitActionEntity
import com.ai.assistance.operit.data.model.OrbitDeliveryEntity
import com.ai.assistance.operit.data.model.OrbitRunEntity
import com.ai.assistance.operit.data.model.OrbitTaskEntity
import com.ai.assistance.operit.data.model.OrbitTaskInputEntity
import com.ai.assistance.operit.features.orbit.OrbitRoutines
import com.ai.assistance.operit.features.orbit.OrbitGeofence
import com.ai.assistance.operit.features.orbit.OrbitGeofenceDefinition
import com.ai.assistance.operit.features.orbit.OrbitChatDecision
import com.ai.assistance.operit.features.orbit.OrbitHookChecks
import com.ai.assistance.operit.features.orbit.OrbitTaskRepository
import com.ai.assistance.operit.features.orbit.OrbitTaskScheduler
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.text.DateFormat
import java.util.Date

/*
 * An Orbit task in the profile's look: a round back button instead of a top bar, quiet gray
 * cards, round icons, and one dark button for the main action. Opened from the schedule list or
 * a goal it shows one task; with no task given it lists them all in groups.
 */

private val TaskCardShape = RoundedCornerShape(20.dp)
private val TaskCardTop = RoundedCornerShape(topStart = 20.dp, topEnd = 20.dp)
private val TaskCardBottom = RoundedCornerShape(bottomStart = 20.dp, bottomEnd = 20.dp)

internal enum class TaskGroup(val title: Int) {
    ATTENTION(R.string.orbit_tasks_group_attention),
    ACTIVE(R.string.orbit_tasks_group_active),
    PAUSED(R.string.orbit_tasks_group_paused),
    FINISHED(R.string.orbit_tasks_group_finished),
    /** Orbit's own built-in routines (Feed, Ideas, alignment, patrol...). They live on one sub-page. */
    SYSTEM(R.string.orbit_tasks_group_system);

    /** [routine] comes from [OrbitRoutines.routineIds], worked out once per list. */
    fun contains(task: OrbitTaskEntity, routine: Boolean): Boolean {
        if (this == SYSTEM) return routine
        if (routine) return false
        return when (this) {
            ATTENTION -> needsUser(task)
            ACTIVE -> task.state == "ACTIVE"
            PAUSED -> task.state == "PAUSED"
            FINISHED -> task.state == "DONE" || task.state == "CANCELLED"
            SYSTEM -> false
        }
    }

    companion object {
        fun needsUser(task: OrbitTaskEntity) = task.state == "WAITING_USER" || task.state == "VERIFY"
    }
}

private sealed interface TaskPage {
    data class Group(val group: TaskGroup) : TaskPage
    data class Detail(val taskId: String) : TaskPage
}

/** What the list can be narrowed to; null shows every group. */
private val TASK_FILTERS: List<TaskGroup?> = listOf<TaskGroup?>(null) + TaskGroup.entries

/** The tasks a search for [query] left, and by task the piece of text it was found by when its row does not show that. */
internal class TaskSearch(
    val query: String,
    val groups: List<Pair<TaskGroup, List<OrbitTaskEntity>>>,
    val matches: Map<String, String> = emptyMap(),
)

/**
 * The tasks of [groups] with every word of [query] in them: in the title, in what the task was told
 * to do, in the page it follows or in the name of the side chat it belongs to. A built-in task goes
 * by its title; its instructions are Orbit's own. [check] runs before each task and may stop it all.
 */
internal fun searchTasks(
    groups: List<Pair<TaskGroup, List<OrbitTaskEntity>>>,
    query: String,
    chatTitle: (String) -> String?,
    check: () -> Unit = {},
): TaskSearch {
    val words = query.split(' ', '\u3000').filter { it.isNotEmpty() }
    val matches = HashMap<String, String>()
    val left = groups.map { (group, members) ->
        group to members.filter { task ->
            check()
            var line: String? = null
            for (word in words) {
                if (task.title.contains(word, ignoreCase = true)) continue
                if (group == TaskGroup.SYSTEM) return@filter false
                if (chatTitle(task.chatId)?.contains(word, ignoreCase = true) == true) continue
                val piece = around(task.instruction, word)
                    ?: task.source.takeIf { it.startsWith("http", ignoreCase = true) }?.let { around(it, word) }
                    ?: return@filter false
                if (line == null) line = piece
            }
            if (line != null) matches[task.id] = line
            true
        }
    }.filter { it.second.isNotEmpty() }
    return TaskSearch(query, left, matches)
}

private val BLANKS = Regex("\\s+")

/** The piece of [text] around the first [word] in it, on one line; null without one. */
private fun around(text: String, word: String): String? {
    val at = text.indexOf(word, ignoreCase = true)
    if (at < 0) return null
    var from = (at - 12).coerceAtLeast(0)
    var to = (at + word.length + 60).coerceAtMost(text.length)
    // An emoji is two characters; it is not cut in half.
    if (from > 0 && text[from].isLowSurrogate()) from--
    if (to < text.length && text[to].isLowSurrogate()) to++
    val piece = text.substring(from, to).replace(BLANKS, " ").trim()
    return (if (from > 0) "…" else "") + piece + (if (to < text.length) "…" else "")
}

@Composable
private fun taskCardColor(): Color = MaterialTheme.colorScheme.surfaceVariant.copy(alpha = 0.6f)

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun OrbitTasksPage(
    orbitId: String,
    onBack: () -> Unit,
    initialTaskId: String? = null,
    /** Opens straight on the page of Orbit's built-in tasks. */
    openSystem: Boolean = false,
    /** Puts a prompt in the main chat's input box and shows the chat; nothing is sent. */
    onDraft: (String) -> Unit,
    /** Opens the record of a run as it happens; without it the task page has no such button. */
    onOpenProcess: ((OrbitProcess) -> Unit)? = null,
) {
    val context = LocalContext.current
    val resources = LocalResources.current
    val repository = remember(context) { OrbitTaskRepository(context) }
    val scope = rememberCoroutineScope()
    var selected by rememberSaveable(orbitId) { mutableStateOf(initialTaskId) }
    var selectedGroup by rememberSaveable(orbitId) { mutableStateOf<TaskGroup?>(null) }
    var busy by remember { mutableStateOf(false) }
    var error by remember { mutableStateOf(false) }
    var errorDetail by remember { mutableStateOf<String?>(null) }
    var retry by remember { mutableIntStateOf(0) }
    // The task id is kept with the choice, so the answer lands on that task even if the page
    // has started going back to the list.
    var resolveReceipt by remember { mutableStateOf<Triple<String, String, Boolean>?>(null) }
    // The task whose run history is open.
    var historyTask by remember { mutableStateOf<String?>(null) }
    // Results of a button press show next to the buttons, where the user is looking.
    var actionError by remember { mutableStateOf<String?>(null) }
    var notice by remember { mutableStateOf<String?>(null) }
    val tasks by produceState<List<OrbitTaskEntity>?>(null, orbitId, retry) {
        value = null
        try { repository.dao.observeTasks(orbitId).collect { value = it } }
        catch (e: CancellationException) { throw e }
        catch (e: Exception) { error = true }
    }
    val groups = remember(tasks) {
        // Keep the DAO's newest-created-first order; background runs do not shuffle the list.
        // The retired daily check-in must not linger under "finished".
        val all = tasks.orEmpty().filterNot { OrbitTaskRepository.isRetiredCheckIn(it) }
        val routineIds = OrbitRoutines.routineIds(orbitId)
        val marked = all.map { it to (it.id in routineIds) }
        TaskGroup.entries.map { group -> group to marked.filter { (task, routine) -> group.contains(task, routine) }.map { it.first } }
            .filter { it.second.isNotEmpty() }
    }
    // A run put off (busy chat, the report interval) waits on its event; that is the real next time.
    val dues by produceState(emptyMap<String, Long>(), orbitId, retry) {
        try { repository.dao.observeTaskDues(orbitId).collect { rows -> value = rows.associate { it.taskId to it.dueAt } } }
        catch (e: CancellationException) { throw e }
        catch (e: Exception) { }
    }
    // Each task's newest run, so the list says how it last went (a skipped review included). Only the
    // list reads it; a page opened on one task follows that task's run itself. A running task renews
    // its lease every 20 seconds, which changes nothing shown, so those updates are let through once.
    val latestRuns by produceState(emptyMap<String, OrbitRunEntity>(), orbitId, retry, initialTaskId) {
        if (initialTaskId != null) return@produceState
        try {
            repository.dao.observeLatestRuns(orbitId)
                .map { rows -> rows.map { it.copy(leaseUntilElapsed = 0, leaseUntilWall = 0) } }
                .distinctUntilChanged()
                .collect { rows -> value = rows.associateBy { it.taskId } }
        }
        catch (e: CancellationException) { throw e }
        catch (e: Exception) { }
    }
    fun action(block: suspend () -> Unit) {
        if (busy) return
        busy = true
        actionError = null
        notice = null
        scope.launch {
            try { block() }
            catch (e: CancellationException) { throw e }
            catch (e: Exception) { actionError = orbitActionError(context, e) }
            finally { busy = false }
        }
    }
    // A message from one task's buttons does not follow the user to another task.
    fun clearFeedback() { actionError = null; notice = null }
    fun back() {
        clearFeedback()
        when {
            initialTaskId != null -> onBack()
            selected != null -> selected = null
            // Opened straight on the built-in tasks: leaving them goes back where the user came from.
            openSystem -> onBack()
            selectedGroup != null -> selectedGroup = null
            else -> onBack()
        }
    }
    // The host below leaves one level at a time, including its predictive back swipe.
    OrbitPageBack { back() }

    val listState = rememberLazyListState()
    var filter by rememberSaveable(orbitId) { mutableStateOf<TaskGroup?>(null) }
    var query by rememberSaveable(orbitId) { mutableStateOf("") }
    val errorBanner: LazyListScope.() -> Unit = {
        if (error) item(key = "error") {
            TaskErrorCard(errorDetail) { error = false; errorDetail = null; retry++ }
        }
    }
    val feedback: LazyListScope.() -> Unit = {
        actionError?.let { detail ->
            item(key = "action-error") {
                TaskErrorCard(detail, stringResource(R.string.orbit_task_dismiss)) { actionError = null }
            }
        }
        notice?.let { text ->
            item(key = "notice") {
                TaskCard(contentPadding = PaddingValues(horizontal = 16.dp, vertical = 12.dp)) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Icon(orbitIcon("circle-check"), null, Modifier.size(20.dp))
                        Spacer(Modifier.width(12.dp))
                        Text(text, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.weight(1f))
                    }
                }
            }
        }
    }
    val pageColor = MaterialTheme.colorScheme.background
    val detail: @Composable (String) -> Unit = { shown ->
        Box(Modifier.fillMaxSize().background(pageColor)) {
            key(shown) {
            TaskDetail(
                orbitId = orbitId,
                taskId = shown,
                tasks = tasks,
                dueAt = dues[shown],
                repository = repository,
                busy = busy,
                retry = retry,
                onError = { error = true },
                onBack = ::back,
                errorBanner = errorBanner,
                loadFailed = error,
                feedback = feedback,
                action = ::action,
                onNotice = { notice = it },
                // Pausing, resuming and cancelling go through Orbit: the request waits in the main
                // chat's input box for the user to send.
                onCancel = { onDraft(resources.getString(R.string.orbit_task_cancel_draft, it.title)) },
                onResolve = { id, completed -> resolveReceipt = Triple(shown, id, completed) },
                onRecord = { id -> historyTask = id },
                onDraft = onDraft,
                onOpenProcess = onOpenProcess,
            )
            }
        }
    }
    Box(Modifier.fillMaxSize().background(pageColor)) {
        if (initialTaskId != null) {
            // Opened on one task: back leaves the page.
            detail(initialTaskId)
        } else if (openSystem) {
            // Opened on the built-in tasks: they are the base page, and a task opens over them.
            OrbitPushHost(
                entries = listOfNotNull<TaskPage>(selected?.let { TaskPage.Detail(it) }),
                onPop = ::back,
                base = {
                    Box(Modifier.fillMaxSize().background(pageColor)) {
                        TaskGroupPage(
                            group = TaskGroup.SYSTEM,
                            members = groups.firstOrNull { it.first == TaskGroup.SYSTEM }?.second.orEmpty(),
                            tasks = tasks,
                            dues = dues,
                            latestRuns = latestRuns,
                            onBack = ::back,
                            errorBanner = errorBanner,
                            loadFailed = error,
                            onOpen = { clearFeedback(); selected = it },
                        )
                    }
                },
                page = { destination -> if (destination is TaskPage.Detail) detail(destination.taskId) },
            )
        } else {
            // Opening a task pushes its page in from the right over the list, like iOS; the back
            // swipe slides it away under the finger.
            OrbitPushHost(
                entries = listOfNotNull<TaskPage>(
                    selectedGroup?.let { TaskPage.Group(it) },
                    selected?.let { TaskPage.Detail(it) },
                ),
                onPop = ::back,
                base = {
                    Box(Modifier.fillMaxSize().background(pageColor)) {
                        TaskList(
                            who = rememberOrbitName(orbitId),
                            tasks = tasks,
                            groups = groups,
                            filter = filter,
                            query = query,
                            onNarrow = { group, words ->
                                // Other words go to the top once their tasks are found, not before.
                                val atOnce = group != filter || (words.isBlank() && query.isNotBlank())
                                filter = group
                                query = words
                                if (atOnce) listState.requestScrollToItem(0)
                            },
                            dues = dues,
                            latestRuns = latestRuns,
                            listState = listState,
                            onBack = ::back,
                            errorBanner = errorBanner,
                            loadFailed = error,
                            onOpenGroup = { selectedGroup = it },
                            onOpen = { clearFeedback(); selected = it },
                        )
                    }
                },
                page = { destination ->
                    when (destination) {
                        is TaskPage.Detail -> detail(destination.taskId)
                        is TaskPage.Group -> TaskGroupPage(
                            group = destination.group,
                            members = groups.firstOrNull { it.first == destination.group }?.second.orEmpty(),
                            tasks = tasks,
                            dues = dues,
                            latestRuns = latestRuns,
                            onBack = ::back,
                            errorBanner = errorBanner,
                            loadFailed = error,
                            onOpen = { clearFeedback(); selected = it },
                        )
                    }
                },
            )
        }
    }

    historyTask?.let { id ->
        tasks?.firstOrNull { it.id == id }?.let { task ->
            RunHistorySheet(
                orbitId, task, repository,
                // The sheet closes first, so the chat turn opens on top instead of under it.
                onOpenProcess = onOpenProcess?.let { open -> { process -> historyTask = null; open(process) } },
            ) { historyTask = null }
        }
    }
    resolveReceipt?.let { (taskId, id, completed) ->
        val label = stringResource(if (completed) R.string.orbit_action_verified else R.string.orbit_action_retry_allowed)
        TaskConfirmSheet(
            icon = if (completed) "circle-check" else "rotate-ccw",
            title = label,
            message = stringResource(R.string.orbit_action_verify_confirm),
            confirmText = label,
            dismissText = stringResource(R.string.cancel),
            destructive = false,
            onDismiss = { resolveReceipt = null },
        ) {
            resolveReceipt = null
            action { repository.resolveAction(orbitId, taskId, id, completed) }
        }
    }
}

/** How one run went, in a line: the skipped, unchanged and in-chat runs in words. */
@Composable
private fun runOutcome(run: OrbitRunEntity, task: OrbitTaskEntity): String {
    val context = LocalContext.current
    val resources = LocalResources.current
    val text = when {
        run.state == "RUNNING" -> stringResource(R.string.orbit_task_running)
        run.state == "CANCELLED" -> stringResource(R.string.orbit_run_cancelled)
        run.error.isNotBlank() -> com.ai.assistance.operit.features.orbit.OrbitWatchLegacyErrors.shown(context, run.error)
        run.state == "FAILED" -> stringResource(R.string.orbit_run_failed_unknown)
        run.decision == OrbitRunEntity.SKIPPED -> OrbitRoutines.skippedReason(context, task, run.observation)
        run.decision == OrbitRunEntity.UNCHANGED -> unchangedLabel(task)
        // Stopped partway and going on: why it stopped, not the hand-over it started as.
        run.state == "INTERRUPTED" && run.observation.isNotBlank() -> run.observation
        OrbitChatDecision.isChat(run.decision) -> OrbitChatDecision.describe(context, run.decision, rememberOrbitName(task.orbitId))
        run.observation.isNotBlank() -> run.observation
        run.decision.isNotBlank() -> run.decision
        else -> stringResource(R.string.orbit_task_no_result)
    }
    return OrbitWork.listLine(text)
}

private fun runIcon(run: OrbitRunEntity): String = when {
    run.state == "RUNNING" -> "loader"
    run.state == "CANCELLED" -> "circle-slash"
    run.state == "FAILED" || run.error.isNotBlank() -> "circle-alert"
    // Skipped, or stopped without an error and left to go on next time.
    run.decision == OrbitRunEntity.SKIPPED || run.state == "INTERRUPTED" -> "skip-forward"
    OrbitChatDecision.isChat(run.decision) -> "message-circle"
    else -> "circle-check"
}

/**
 * Every run of one task, newest first. A run opens to what it saw and, when it ran in the
 * background, its full transcript. A run handled in the chat shows why Orbit spoke or stayed
 * quiet and opens the chat turn itself; a skipped run says why there is no record.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun RunHistorySheet(
    orbitId: String,
    task: OrbitTaskEntity,
    repository: OrbitTaskRepository,
    onOpenProcess: ((OrbitProcess) -> Unit)? = null,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val resources = LocalResources.current
    val orbitName = rememberOrbitName(orbitId)
    // A read that fails says so with a retry; it is never shown as "no runs" or "no record".
    var reload by remember { mutableIntStateOf(0) }
    var listFailed by remember { mutableStateOf<String?>(null) }
    var recordFailed by remember { mutableStateOf<String?>(null) }
    val runs by produceState<List<OrbitRunEntity>?>(null, task.id, reload) {
        listFailed = null
        try { repository.dao.observeRuns(task.id, 50).collect { value = it } }
        catch (e: CancellationException) { throw e }
        catch (e: Exception) { listFailed = e.message ?: e.toString() }
    }
    var openRunId by remember(task.id) { mutableStateOf<String?>(null) }
    val openRun = openRunId?.let { id -> runs?.firstOrNull { it.id == id } }
    val format = remember { DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT) }
    // Kept outside the list, so coming back from one run returns to where the user was.
    val historyState = rememberLazyListState()
    OrbitModalBottomSheet(onDismissRequest = onDismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        val runBack = rememberOrbitBackMotion()
        OrbitBackHandler(runBack, enabled = openRun != null) { openRunId = null }
        Column(
            Modifier.fillMaxWidth().orbitDismissLayer(runBack).navigationBarsPadding().padding(horizontal = 20.dp).padding(bottom = 20.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            if (openRun == null) {
                Text(stringResource(R.string.orbit_run_history_title), style = MaterialTheme.typography.titleLarge,
                    fontWeight = FontWeight.SemiBold)
                Text(task.title, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                    maxLines = 2, overflow = TextOverflow.Ellipsis)
                val list = runs
                when {
                    listFailed != null -> TaskErrorCard(listFailed) { reload++ }
                    list == null -> TaskLoading()
                    list.isEmpty() -> EmptyHint(stringResource(R.string.orbit_run_history_empty))
                    else -> LazyColumn(Modifier.fillMaxWidth().heightIn(max = 560.dp), state = historyState) {
                        items(list, key = { it.id }, contentType = { "run" }) { run ->
                            val failed = run.state == "FAILED" || run.error.isNotBlank()
                            OrbitListRow(
                                icon = orbitIcon(runIcon(run)),
                                title = format.format(Date(run.startedAt)),
                                detail = runOutcome(run, task),
                                meta = relativeTime(run.finishedAt.takeIf { it > 0 } ?: run.startedAt),
                                iconTint = if (failed) com.ai.assistance.operit.ui.common.readableErrorColor()
                                    else MaterialTheme.colorScheme.onSurfaceVariant,
                                showChevron = true,
                                onClick = { openRunId = run.id },
                            )
                        }
                    }
                }
            } else {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    IconButton(onClick = { openRunId = null }) {
                        Icon(orbitIcon("arrow-left"), stringResource(R.string.back))
                    }
                    Column(Modifier.weight(1f)) {
                        Text(format.format(Date(openRun.startedAt)), style = MaterialTheme.typography.titleMedium,
                            fontWeight = FontWeight.SemiBold)
                        // A chat run that ended normally shows its reason in full below, so the line here
                        // is just the outcome; a failed, cancelled or running one keeps its usual line.
                        Text(
                            if (chatRunEndedWell(openRun)) OrbitChatDecision.label(context, openRun.decision, orbitName)
                            else runOutcome(openRun, task),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    }
                }
                val record by produceState<List<com.ai.assistance.operit.features.orbit.OrbitTaskRepository.RecordPart>?>(
                    null, openRun.id, openRun.state, reload,
                ) {
                    recordFailed = null
                    value = try { repository.runRecordParts(task.id, openRun.id) }
                        catch (e: CancellationException) { throw e }
                        catch (e: Exception) { recordFailed = e.message ?: e.toString(); null }
                }
                val body = record
                // Finding the chat turn belongs to this record: going back or opening another one
                // cancels it, and a second tap while it looks does nothing.
                var turnRequest by remember(openRun.id) { mutableIntStateOf(0) }
                var findingTurn by remember(openRun.id) { mutableStateOf(false) }
                if (onOpenProcess != null) LaunchedEffect(openRun.id, turnRequest) {
                    if (turnRequest == 0) return@LaunchedEffect
                    findingTurn = true
                    try {
                        val chats = listOf(task.chatId, com.ai.assistance.operit.data.preferences.OrbitPreferences
                            .getInstance(context).snapshot.orbits.firstOrNull { it.id == orbitId }?.chatId.orEmpty())
                        // A read that failed says so; only a read that worked and found nothing means the chat is gone.
                        val process = try {
                            Result.success(OrbitWork.wakeTurn(context, chats, task.title, openRun.startedAt,
                                openRun.finishedAt.takeIf { it > 0 } ?: Long.MAX_VALUE,
                                OrbitChatDecision.noticeOf(openRun.decision)))
                        } catch (e: CancellationException) { throw e } catch (e: Exception) { Result.failure(e) }
                        val found = process.getOrNull()
                        if (found != null) onOpenProcess(found)
                        else android.widget.Toast.makeText(context,
                            if (process.isFailure) resources.getString(R.string.orbit_run_turn_failed)
                            else resources.getString(R.string.orbit_run_turn_gone),
                            android.widget.Toast.LENGTH_SHORT).show()
                    } finally {
                        findingTurn = false
                    }
                }
                if (body == null && recordFailed != null) TaskErrorCard(recordFailed) { reload++ }
                else if (body != null && body.isEmpty() && OrbitChatDecision.isChat(openRun.decision)) {
                    ChatRunRecord(openRun, orbitName, finding = findingTurn,
                        onOpen = if (onOpenProcess != null) ({ if (!findingTurn) turnRequest++ }) else null)
                }
                else Surface(shape = RoundedCornerShape(16.dp), color = taskCardColor(), modifier = Modifier.fillMaxWidth()) {
                    if (body == null) TaskLoading()
                    else {
                        val recordModifier = Modifier.heightIn(max = 520.dp).verticalScroll(rememberScrollState()).padding(16.dp)
                        if (body.isEmpty()) OrbitMarkdownText(
                            // No background transcript: what the run saw, and why there is nothing more.
                            listOf(
                                com.ai.assistance.operit.features.orbit.OrbitWatchLegacyErrors.shown(context, openRun.error).ifBlank { openRun.observation.takeIf { openRun.decision != OrbitRunEntity.SKIPPED }.orEmpty() },
                                stringResource(R.string.orbit_run_record_none, orbitName),
                            ).filter { it.isNotBlank() }.joinToString("\n\n"),
                            recordModifier, style = MaterialTheme.typography.bodyMedium,
                        )
                        else OrbitStyledText(recordText(body), recordModifier, style = MaterialTheme.typography.bodyMedium)
                    }
                }
            }
        }
    }
}

/**
 * A run Orbit handled in the chat: why it spoke or stayed quiet, and a way to the chat turn
 * itself. The stock "handed to Orbit in the chat" note is left out; the outcome above says it.
 */
@Composable
private fun ChatRunRecord(run: OrbitRunEntity, orbitName: String, finding: Boolean, onOpen: (() -> Unit)?) {
    val reason = OrbitChatDecision.reason(run.decision)
    val problem = run.error.takeIf { it.isNotBlank() }?.let { com.ai.assistance.operit.features.orbit.OrbitWatchLegacyErrors.shown(LocalContext.current, it) }
    Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
        if (problem != null || reason.isNotBlank()) {
            Surface(shape = RoundedCornerShape(16.dp), color = taskCardColor(), modifier = Modifier.fillMaxWidth()) {
                SelectionContainer {
                    Column(Modifier.heightIn(max = 420.dp).verticalScroll(rememberScrollState()).padding(16.dp),
                        verticalArrangement = Arrangement.spacedBy(6.dp)) {
                        if (problem != null) Text(problem, style = MaterialTheme.typography.bodyMedium,
                            color = com.ai.assistance.operit.ui.common.readableErrorColor())
                        if (reason.isNotBlank()) {
                            Text(stringResource(R.string.orbit_run_why, orbitName), style = MaterialTheme.typography.labelLarge,
                                color = MaterialTheme.colorScheme.onSurfaceVariant)
                            OrbitMarkdownText(reason, style = MaterialTheme.typography.bodyMedium, selectable = false)
                        }
                    }
                }
            }
        }
        if (onOpen != null) TaskButton(
            if (finding) stringResource(R.string.orbit_run_turn_finding) else stringResource(R.string.orbit_run_open_turn, orbitName),
            "eye", enabled = !finding, onClick = onOpen,
            // Screen readers hear the button change to "looking…" and back.
            modifier = Modifier.semantics {
                liveRegion = androidx.compose.ui.semantics.LiveRegionMode.Polite
            },
        )
        else if (problem == null && reason.isBlank()) {
            Text(stringResource(R.string.orbit_run_turn_in_chat, orbitName), style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(horizontal = 4.dp))
        }
    }
}

/** A run handed to Orbit in the chat that ended without an error, cancel or still going. */
private fun chatRunEndedWell(run: OrbitRunEntity): Boolean =
    OrbitChatDecision.isChat(run.decision) && run.error.isBlank() && run.state !in setOf("RUNNING", "CANCELLED", "FAILED", "INTERRUPTED")

private val markdownBlockStart = Regex("""^\s{0,3}(#{1,6}(\s|$)|[-*+]\s|\d{1,3}[.)]\s|>|```)""")

/**
 * A run's record as one text, so it lays out once and selects across messages: each message under
 * who wrote it, its Markdown styled on its own, so a code block one leaves open stops at its end.
 * A message whose start was cut off is shown as written.
 */
@Composable
private fun recordText(parts: List<com.ai.assistance.operit.features.orbit.OrbitTaskRepository.RecordPart>): AnnotatedString {
    val colors = MaterialTheme.colorScheme
    val label = MaterialTheme.typography.labelMedium
    return remember(parts, colors.primary, colors.onSurface, colors.surfaceVariant, colors.onSurfaceVariant, label) {
        buildAnnotatedString {
            parts.forEachIndexed { index, part ->
                // A chat's heading and the omitted note open a section; a message follows closer.
                if (index > 0) append(if (part.text.isEmpty()) "\n\n\n" else "\n\n")
                withStyle(SpanStyle(color = colors.onSurfaceVariant, fontSize = label.fontSize, fontWeight = label.fontWeight)) {
                    append(part.label)
                }
                if (part.text.isNotEmpty()) {
                    append('\n')
                    if (part.cut) append(part.text)
                    else append(boardMarkdown(part.text, colors.primary, colors.onSurface, colors.surfaceVariant))
                }
            }
        }
    }
}

/**
 * Markdown that follows a label such as "Why:". One that opens with a heading, list, quote or
 * code block starts on the next line, where that block can be shown as one.
 */
private fun afterLabel(text: String): String =
    if (markdownBlockStart.containsMatchIn(text.lineSequence().firstOrNull().orEmpty())) "\n" + text else text

/** A confirmation as a bottom sheet: a round icon, what will happen, and two full-width pills. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun TaskConfirmSheet(
    icon: String,
    title: String,
    message: String,
    confirmText: String,
    /** Null for a notice with nothing to choose: only the confirm button. */
    dismissText: String?,
    destructive: Boolean,
    /** Extra controls between the message and the buttons, such as a choice of range. */
    extra: (@Composable ColumnScope.() -> Unit)? = null,
    /** Shown instead of the buttons while the confirmed work runs; the sheet cannot be dismissed then. */
    busyText: String? = null,
    onDismiss: () -> Unit,
    onConfirm: () -> Unit,
) {
    OrbitModalBottomSheet(onDismissRequest = { if (busyText == null) onDismiss() }, dismissEnabled = busyText == null,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        Column(
            // Scrolls when the screen is too short to show everything with the buttons.
            Modifier.fillMaxWidth().verticalScroll(androidx.compose.foundation.rememberScrollState())
                .navigationBarsPadding().padding(horizontal = 20.dp).padding(bottom = 20.dp),
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            TaskIcon(icon, size = 56.dp, iconSize = 26.dp, background = taskCardColor())
            Text(title, style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold, textAlign = TextAlign.Center)
            Text(message, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
                textAlign = TextAlign.Center, modifier = Modifier.padding(horizontal = 8.dp))
            extra?.invoke(this)
            Spacer(Modifier.height(4.dp))
            if (busyText != null) {
                Row(Modifier.heightIn(min = 52.dp), verticalAlignment = Alignment.CenterVertically) {
                    androidx.compose.material3.CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp)
                    Spacer(Modifier.width(10.dp))
                    Text(busyText, style = MaterialTheme.typography.bodyMedium)
                }
            } else {
                TaskButton(confirmText, icon, primary = !destructive, destructive = destructive, onClick = onConfirm)
                dismissText?.let { TaskButton(it, "x", onClick = onDismiss) }
            }
        }
    }
}

/**
 * The groups with their first few tasks. The search box and the buttons under it stay at the top; with
 * either in use, every task found shows.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
private fun TaskList(
    who: String,
    tasks: List<OrbitTaskEntity>?,
    groups: List<Pair<TaskGroup, List<OrbitTaskEntity>>>,
    filter: TaskGroup?,
    query: String,
    onNarrow: (TaskGroup?, String) -> Unit,
    dues: Map<String, Long>,
    latestRuns: Map<String, OrbitRunEntity>,
    listState: LazyListState,
    onBack: () -> Unit,
    errorBanner: LazyListScope.() -> Unit,
    loadFailed: Boolean,
    onOpenGroup: (TaskGroup) -> Unit,
    onOpen: (String) -> Unit,
) {
    val focus = LocalFocusManager.current
    val chats = rememberSideChatTitles()
    val words = query.trim()
    // With no task at all there is nothing to look through.
    val searchable = tasks == null || groups.isNotEmpty()
    // Looked through in the background; what was found last stays until the next search is done. Null
    // while there is nothing to show yet.
    val restored = remember { words }
    val search by produceState<TaskSearch?>(null, tasks == null, groups, words, chats) {
        val before = value
        value = when {
            tasks == null -> null
            words.isEmpty() -> TaskSearch("", groups)
            else -> withContext(Dispatchers.Default) { searchTasks(groups, words, { chats[it] }) { ensureActive() } }
                // Other words show from the first task on; the same ones, after a rotation, stay in place.
                .also { if ((before?.query ?: restored) != words) listState.requestScrollToItem(0) }
        }
    }
    val shown = if (tasks != null && words.isEmpty()) TaskSearch("", groups) else search
    val narrowed = searchable && (filter != null || (shown?.query ?: words).isNotEmpty())
    val density = LocalDensity.current
    var low by remember { mutableStateOf(false) }
    val short = low && WindowInsets.isImeVisible
    val open: (String) -> Unit = { focus.clearFocus(); onOpen(it) }
    Column(Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding().imePadding()
        .onSizeChanged { low = with(density) { it.height.toDp() } < SHORT_PAGE }) {
        Column(Modifier.padding(start = 20.dp, end = 20.dp, top = 8.dp)) {
            if (!short) OrbitPageHeader(stringResource(R.string.orbit_tasks_title), onBack)
            if (searchable) OrbitSearchField(query, onChange = { onNarrow(filter, it) }, stringResource(R.string.orbit_tasks_search))
        }
        if (searchable && !short) OrbitFilterChips(TASK_FILTERS, filter, onPick = { onNarrow(it, query) }) {
            stringResource(it?.title ?: R.string.orbit_agents_filter_all)
        }
        // A list with only the loading mark in it would lose the place kept for the tasks.
        val waiting = rememberLazyListState()
        LazyColumn(
            Modifier.fillMaxSize(), state = if (tasks == null || shown == null) waiting else listState,
            contentPadding = PaddingValues(start = 20.dp, end = 20.dp, bottom = 40.dp),
        ) {
            if (!narrowed) item(key = "help") {
                Text(stringResource(R.string.orbit_tasks_help, who), style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(top = 4.dp, bottom = 4.dp))
            }
            errorBanner()
            if (tasks == null || shown == null) {
                if (!loadFailed) item(key = "loading") { TaskLoading() }
                return@LazyColumn
            }
            if (narrowed) {
                val found = shown.groups.filter { filter == null || it.first == filter }
                if (found.isEmpty()) item(key = "none") {
                    EmptyHint(stringResource(if (words.isEmpty()) R.string.orbit_tasks_group_empty else R.string.orbit_agents_none))
                }
                found.forEach { (group, members) ->
                    // One group picked is named by its button already.
                    if (filter == null) item(key = "group-${group.name}") { SectionTitle(stringResource(group.title)) }
                    taskRows(members, tasks, dues, latestRuns, open, shown.matches)
                }
                return@LazyColumn
            }
            val system = groups.firstOrNull { it.first == TaskGroup.SYSTEM }?.second.orEmpty()
            val userGroups = groups.filter { it.first != TaskGroup.SYSTEM }
            if (userGroups.isEmpty()) item(key = "empty") { EmptyHint(stringResource(R.string.orbit_tasks_empty, who)) }
            userGroups.forEach { (group, members) ->
                item(key = "group-${group.name}") { SectionTitle(stringResource(group.title)) }
                taskRows(members.take(3), tasks, dues, latestRuns, open)
                if (members.size > 3) item(key = "more-${group.name}") {
                    TextButton(onClick = { focus.clearFocus(); onOpenGroup(group) }) {
                        Text(stringResource(R.string.orbit_tasks_show_all))
                    }
                }
            }
            // Orbit's own routines go last, so the list above shows only the user's tasks.
            if (system.isNotEmpty()) item(key = "system") {
                SystemTasksRow(system) { focus.clearFocus(); onOpenGroup(TaskGroup.SYSTEM) }
            }
        }
    }
}

/** One row for all built-in routines; tapping it opens them on their own page. */
@Composable
private fun SystemTasksRow(members: List<OrbitTaskEntity>, onClick: () -> Unit) {
    val waiting = members.count(TaskGroup::needsUser)
    Row(
        Modifier.fillMaxWidth().padding(top = 12.dp).clip(TaskCardShape).background(taskCardColor())
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        TaskIcon("settings-2")
        Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(stringResource(R.string.orbit_tasks_group_system), style = MaterialTheme.typography.bodyLarge,
                fontWeight = FontWeight.Medium)
            Text(members.joinToString(stringResource(R.string.orbit_tasks_system_separator)) { it.title },
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 2, overflow = TextOverflow.Ellipsis)
            if (waiting > 0) {
                Text(pluralStringResource(R.plurals.orbit_tasks_system_waiting, waiting, waiting),
                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.error)
            }
        }
        Text(members.size.toString(), style = MaterialTheme.typography.bodyMedium,
            color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(start = 8.dp))
        Icon(orbitIcon("chevron-right"), null, Modifier.padding(start = 4.dp).size(20.dp),
            tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f))
    }
}

@Composable
private fun TaskGroupPage(
    group: TaskGroup,
    members: List<OrbitTaskEntity>,
    tasks: List<OrbitTaskEntity>?,
    dues: Map<String, Long>,
    latestRuns: Map<String, OrbitRunEntity>,
    onBack: () -> Unit,
    errorBanner: LazyListScope.() -> Unit,
    loadFailed: Boolean,
    onOpen: (String) -> Unit,
) {
    // The push host keeps this state while a task is open above the group.
    val listState = rememberLazyListState()
    OrbitPageBack(onBack = onBack)
    LazyColumn(
        Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)
            .statusBarsPadding().navigationBarsPadding(),
        state = listState,
        contentPadding = PaddingValues(start = 20.dp, end = 20.dp, top = 8.dp, bottom = 40.dp),
    ) {
        item(key = "header") { OrbitPageHeader(stringResource(group.title), onBack) }
        errorBanner()
        if (tasks == null && !loadFailed) item(key = "loading") { TaskLoading() }
        else if (tasks != null && members.isEmpty()) item(key = "empty") {
            EmptyHint(stringResource(R.string.orbit_tasks_group_empty))
        }
        taskRows(members, tasks.orEmpty(), dues, latestRuns, onOpen)
    }
}

/** Both lists use the displayed slice for rounded corners, including the three-row preview. */
private fun LazyListScope.taskRows(
    members: List<OrbitTaskEntity>,
    tasks: List<OrbitTaskEntity>,
    dues: Map<String, Long>,
    latestRuns: Map<String, OrbitRunEntity>,
    onOpen: (String) -> Unit,
    /** By task, the piece of its text a search found it by. */
    matches: Map<String, String> = emptyMap(),
) {
    itemsIndexed(members, key = { _, task -> task.id }, contentType = { _, _ -> "task" }) { index, task ->
        val shape: Shape = when {
            members.size == 1 -> TaskCardShape
            index == 0 -> TaskCardTop
            index == members.lastIndex -> TaskCardBottom
            else -> RectangleShape
        }
        Column(Modifier.fillMaxWidth().padding(top = if (index == 0) 6.dp else 0.dp)
            .background(taskCardColor(), shape)) {
            if (index > 0) HorizontalDivider(
                Modifier.padding(start = 70.dp, end = 16.dp),
                color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f),
            )
            TaskListRow(task, tasks, dues[task.id], latestRuns[task.id], shape, matches[task.id]) { onOpen(task.id) }
        }
    }
}

@Composable
private fun TaskListRow(task: OrbitTaskEntity, tasks: List<OrbitTaskEntity>, dueAt: Long?, lastRun: OrbitRunEntity?,
    shape: Shape, match: String?, onClick: () -> Unit) {
    val icon = taskScheduleIcon(task)
    Row(
        Modifier.fillMaxWidth().clip(shape).clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 16.dp, vertical = 14.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        TaskIcon(taskIconName(task, icon))
        Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(task.title, style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.Medium,
                maxLines = 2, overflow = TextOverflow.Ellipsis)
            // A task made in a side chat runs and reports there; say which.
            rememberSideChatTitle(task.chatId)?.let { side ->
                Text(stringResource(R.string.orbit_task_in_side_chat, side), style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.primary, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            match?.let {
                Text(it, style = MaterialTheme.typography.bodySmall, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            Text(if (task.state == "ACTIVE") taskSchedule(task, tasks, dueAt) else taskState(task),
                style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                maxLines = 2, overflow = TextOverflow.Ellipsis)
            // How the last run went, so a quiet "nothing to review" still shows the task ran.
            lastRun?.let { run ->
                val time = run.finishedAt.takeIf { it > 0 } ?: run.startedAt
                Text(stringResource(R.string.orbit_task_last_run_line, relativeTime(time), runOutcome(run, task)),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.8f),
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
        Icon(orbitIcon("chevron-right"), null, Modifier.padding(start = 8.dp).size(20.dp),
            tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f))
    }
}

@Composable
private fun TaskDetail(
    orbitId: String,
    taskId: String,
    tasks: List<OrbitTaskEntity>?,
    dueAt: Long?,
    repository: OrbitTaskRepository,
    busy: Boolean,
    retry: Int,
    onError: () -> Unit,
    onBack: () -> Unit,
    errorBanner: LazyListScope.() -> Unit,
    loadFailed: Boolean,
    feedback: LazyListScope.() -> Unit,
    action: (suspend () -> Unit) -> Unit,
    onNotice: (String) -> Unit,
    onCancel: (OrbitTaskEntity) -> Unit,
    onResolve: (String, Boolean) -> Unit,
    onRecord: (String) -> Unit,
    onDraft: (String) -> Unit,
    onOpenProcess: ((OrbitProcess) -> Unit)? = null,
) {
    val context = LocalContext.current
    val resources = LocalResources.current
    val task = tasks?.firstOrNull { it.id == taskId }
    var userNote by rememberSaveable(taskId) { mutableStateOf("") }
    var pickChat by rememberSaveable(taskId) { mutableStateOf(false) }
    // Checked once here and shared with the sheet, so opening it does not query again.
    val movableChats = rememberMovableChats(orbitId, enabled = task != null && task.state != "CANCELLED" &&
        !OrbitRoutines.isRoutine(task))
    // Restored after a rotation, the sheet waits for the list instead of opening empty.
    if (pickChat && task != null && movableChats != null) {
        TaskChatSheet(orbitId, task, movableChats, onDismiss = { pickChat = false }) { chatId, title ->
            pickChat = false
            action {
                // Shown as a toast: the page's own feedback sits at the end of the list, out of sight
                // from the chat row the user just tapped.
                val moved = try {
                    // Finishes even if the user leaves the page right away.
                    kotlinx.coroutines.withContext(kotlinx.coroutines.NonCancellable) { repository.changeChat(orbitId, task.id, chatId) }
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    false
                }
                android.widget.Toast.makeText(context, if (moved) resources.getString(R.string.orbit_task_chat_moved, title)
                    else resources.getString(R.string.orbit_task_chat_move_failed), android.widget.Toast.LENGTH_SHORT).show()
            }
        }
    }
    val lastRun by produceState<OrbitRunEntity?>(null, taskId, retry) {
        try { repository.dao.observeLatestRun(taskId).collect { run -> value = run } }
        catch (e: CancellationException) { throw e }
        catch (e: Exception) { onError() }
    }
    // A draft answers one question: a newer one starts with an empty box.
    var noteFor by rememberSaveable(taskId) { mutableStateOf<String?>(null) }
    LaunchedEffect(lastRun?.id) {
        val runId = lastRun?.id ?: return@LaunchedEffect
        if (noteFor != null && noteFor != runId) userNote = ""
        noteFor = runId
    }
    // What Orbit did with the run's draft: told the user or left it out, and why.
    val lastItem by produceState<OrbitDeliveryEntity?>(null, lastRun?.id) {
        val runId = lastRun?.id ?: return@produceState
        try { repository.dao.observeDeliveryOfRun(runId).collect { value = it } }
        catch (e: CancellationException) { throw e }
        catch (e: Exception) { value = null }
    }
    val receipts by produceState(emptyList<OrbitActionEntity>(), taskId) {
        try { repository.dao.observeActions(taskId).collect { rows -> value = rows } }
        catch (e: CancellationException) { throw e }
        catch (e: Exception) { onError() }
    }
    val input by produceState<OrbitTaskInputEntity?>(null, taskId, task?.version, task?.state) {
        value = if (task == null) null else repository.dao.input(taskId)
    }
    val divider = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)
    LazyColumn(
        Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding().imePadding(),
        contentPadding = PaddingValues(start = 20.dp, end = 20.dp, top = 8.dp, bottom = 40.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        item(key = "header") { OrbitPageHeader(stringResource(R.string.orbit_task_detail_title), onBack) }
        errorBanner()
        if (task == null) {
            item(key = "missing") {
                if (tasks != null) EmptyHint(stringResource(R.string.orbit_task_missing)) else if (!loadFailed) TaskLoading()
            }
            return@LazyColumn
        }
        item(key = "hero") { TaskHero(task) }
        item(key = "about") {
            val routine = OrbitRoutines.isRoutine(task)
            TaskCard {
                if (routine) Text(
                    when (task.source) {
                        OrbitRoutines.GOALS_SOURCE -> stringResource(R.string.orbit_routine_goal_briefing_desc, rememberOrbitName(orbitId))
                        OrbitRoutines.FEED_SOURCE -> stringResource(R.string.orbit_routine_feed_desc, rememberOrbitName(orbitId))
                        OrbitRoutines.IDEAS_SOURCE -> stringResource(R.string.orbit_routine_ideas_desc, rememberOrbitName(orbitId))
                        OrbitRoutines.ALIGNMENT_SOURCE -> stringResource(R.string.orbit_routine_alignment_desc, rememberOrbitName(orbitId))
                        OrbitRoutines.PROACTIVE_SOURCE -> stringResource(R.string.orbit_routine_proactive_desc, rememberOrbitName(orbitId))
                        else -> stringResource(R.string.orbit_routine_self_review_desc, rememberOrbitName(orbitId))
                    },
                    style = MaterialTheme.typography.bodyLarge,
                )
                // What the user or Orbit wrote for the task, in the Markdown it is written in.
                else OrbitExpandableMarkdown(
                    task.instruction.ifBlank { stringResource(R.string.orbit_tasks_daily_default) },
                    key = "about-${task.id}", collapsedLines = 10,
                    style = MaterialTheme.typography.bodyLarge,
                )
            }
        }
        item(key = "plan") {
            CardLabel(stringResource(R.string.orbit_task_section_plan))
            TaskCard(contentPadding = PaddingValues(horizontal = 16.dp, vertical = 4.dp), spacing = 0.dp) {
                val (icon, whenText) = taskIconAndSchedule(task, tasks)
                InfoRow(taskIconName(task, icon), stringResource(R.string.orbit_task_row_when), whenText, divider, first = true)
                // The chat it runs and reports in; tapping opens it. Moving is a separate button,
                // shown only when there is another open chat to move to (routines stay put).
                val movable = movableChats.orEmpty().any { it.id != task.chatId }
                InfoRow("messages-square", stringResource(R.string.orbit_task_row_chat),
                    rememberSideChatTitle(task.chatId) ?: stringResource(R.string.orbit_chats_main), divider,
                    trailing = if (movable) stringResource(R.string.orbit_task_chat_change) to { pickChat = true } else null,
                    trailingEnabled = !busy,
                    onClick = { com.ai.assistance.operit.features.orbit.OrbitNavigation.openChat(task.chatId) })
                if (task.state == "ACTIVE" && task.scheduleMode != "EVENT" &&
                    (task.kind != OrbitGeofence.KIND || dueAt != null)) {
                    val next = dueAt ?: task.nextRunAt
                    InfoRow("clock", stringResource(R.string.orbit_task_row_next),
                        DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(next)) +
                            " · " + relativeTime(next), divider)
                }
                if (task.kind == OrbitGeofence.KIND) {
                    val place = remember(task.source) { OrbitGeofenceDefinition.parse(task.source) }
                    InfoRow("map-pin", stringResource(R.string.orbit_geofence_place),
                        stringResource(R.string.orbit_geofence_place_detail, place.name, place.radius.toInt(),
                            place.latitude.toString(), place.longitude.toString()), divider)
                } else if (task.source.isNotBlank()) InfoRow("eye", stringResource(R.string.orbit_task_row_watch), watchLabel(task), divider)
                InfoRow("message-circle", stringResource(R.string.orbit_task_row_report), stringResource(when (task.notifyPolicy) {
                    "ALWAYS" -> R.string.orbit_task_report_always
                    "DIGEST" -> R.string.orbit_report_digest
                    else -> R.string.orbit_task_report_changes
                }), divider)
                // Only a subagent's background run has a time limit; Orbit's own chat turn has none.
                val limit = OrbitTaskRepository.timeoutMinutes(task)
                InfoRow(if (task.useSubagent) "hourglass" else "messages-square", stringResource(R.string.orbit_task_row_run), when {
                    !task.useSubagent -> stringResource(R.string.orbit_task_in_chat, rememberOrbitName(orbitId))
                    limit >= 120 && limit % 60 == 0 -> stringResource(R.string.orbit_task_timeout_hours, limit / 60)
                    else -> stringResource(R.string.orbit_task_timeout, limit)
                }, divider)
            }
        }
        // A task woken in a chat answers with that chat's own model; only background runs pick one.
        if (task.useSubagent) item(key = "model") { OrbitTaskModelCard(task, onDraft) }
        if (task.kind == OrbitGeofence.KIND) item(key = "location-status") { GeofenceStatus(task) }
        item(key = "result") {
            val run = lastRun
            val running = run?.state == "RUNNING"
            CardLabel(stringResource(R.string.orbit_task_last_result))
            TaskCard {
                if (running) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        CircularProgressIndicator(Modifier.size(16.dp), strokeWidth = 2.dp)
                        Spacer(Modifier.width(10.dp))
                        Text(stringResource(R.string.orbit_task_running), style = MaterialTheme.typography.bodyLarge)
                    }
                    // A run going on now can be watched step by step.
                    if (onOpenProcess != null && run != null) {
                        TaskButton(stringResource(R.string.orbit_task_watch_run), "eye", primary = false) {
                            onOpenProcess(OrbitProcess.TaskRun(run.id, run.generation, run.taskId,
                                OrbitWork.listLine(task.title), run.startedAt, running = true))
                        }
                    }
                } else {
                    val failed = run?.state == "FAILED" && !run.error.isNullOrBlank()
                    // A skipped run keeps the previous observation; it says why it was skipped instead.
                    val skipped = run?.decision == OrbitRunEntity.SKIPPED && run.error.isBlank()
                    // A chat run's observation is only the stock "handed over" note; its outcome says more.
                    val chatOutcome = run?.takeIf { chatRunEndedWell(it) }
                        ?.let { OrbitChatDecision.label(context, it.decision, rememberOrbitName(orbitId)) }
                    OrbitExpandableMarkdown(
                        if (skipped) OrbitRoutines.skippedReason(context, task, run?.observation.orEmpty())
                        else chatOutcome ?: run?.error?.takeIf { it.isNotBlank() }?.let { com.ai.assistance.operit.features.orbit.OrbitWatchLegacyErrors.shown(context, it) } ?: run?.observation?.takeIf { it.isNotBlank() }
                            ?: stringResource(R.string.orbit_task_no_result),
                        key = "result-${run?.id}", collapsedLines = 12,
                        style = MaterialTheme.typography.bodyLarge,
                        color = if (failed) com.ai.assistance.operit.ui.common.readableErrorColor() else MaterialTheme.colorScheme.onSurface,
                    )
                }
                run?.decision?.takeIf { it.isNotBlank() && !running && it != OrbitRunEntity.SKIPPED }
                    // The outcome of a chat run is already the line above; only its reason is added.
                    ?.takeUnless { chatRunEndedWell(run) && OrbitChatDecision.reason(it).isBlank() }
                    ?.let { decision ->
                    OrbitMarkdownText(stringResource(R.string.orbit_task_decision, afterLabel(
                        if (OrbitChatDecision.isChat(decision))
                            if (chatRunEndedWell(run)) OrbitChatDecision.reason(decision)
                            else OrbitChatDecision.describe(context, decision, rememberOrbitName(orbitId))
                        else when (decision) {
                        OrbitRunEntity.UNCHANGED -> unchangedLabel(task)
                        OrbitRunEntity.IN_CHAT -> stringResource(R.string.orbit_decision_in_chat, rememberOrbitName(orbitId))
                        else -> decision
                    })), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 4)
                }
                lastItem?.takeIf { !running && it.verdict.isNotEmpty() }?.let { item ->
                    Text(proactiveVerdictText(item, rememberOrbitName(orbitId)),
                        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant,
                        maxLines = 3, overflow = TextOverflow.Ellipsis)
                }
                run?.finishedAt?.takeIf { it > 0 && !running }?.let {
                    Text(relativeTime(it), style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                // A watch that lost a permission says so; give the user the way to turn it back on.
                val permission = run?.error?.let { watchPermissionOf(context, it) }
                if (permission != null && run?.state == "FAILED") {
                    TaskButton(stringResource(R.string.orbit_watch_open_settings), "settings", primary = true) {
                        openWatchPermission(context, permission)
                    }
                }
                if (run != null) {
                    HorizontalDivider(color = divider)
                    Row(
                        Modifier.fillMaxWidth().heightIn(min = 48.dp).clip(RoundedCornerShape(12.dp))
                            .clickable(enabled = !busy, role = Role.Button) { onRecord(task.id) }
                            .padding(vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically,
                    ) {
                        Icon(orbitIcon("scroll-text"), null, Modifier.size(20.dp))
                        Spacer(Modifier.width(12.dp))
                        Text(stringResource(R.string.orbit_run_history_open), style = MaterialTheme.typography.bodyLarge,
                            modifier = Modifier.weight(1f))
                        Icon(orbitIcon("chevron-right"), null, Modifier.size(20.dp),
                            tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f))
                    }
                }
            }
        }
        if (task.state == "WAITING_USER") item(key = "waiting") {
            CardLabel(stringResource(R.string.orbit_tasks_group_attention))
            TaskCard {
                // The question and its draft load apart from the task; answer only once they match it.
                val ready = lastRun?.let { it.state == "WAITING_USER" && it.taskVersion == task.version && noteFor == it.id } == true
                // What the task asks, next to where it is answered.
                lastRun?.takeIf { ready }?.error?.takeIf { it.isNotBlank() }?.let { question ->
                    OrbitMarkdownText(question, style = MaterialTheme.typography.bodyLarge)
                }
                if (!input?.requestedUrl.isNullOrBlank()) {
                    Text(stringResource(R.string.orbit_browser_handoff_help), style = MaterialTheme.typography.bodyMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                    TaskButton(stringResource(R.string.orbit_browser_open), "globe", enabled = !busy && ready) {
                        action { com.ai.assistance.operit.features.orbit.OrbitBrowserHandoff.open(context, task) }
                    }
                }
                OutlinedTextField(
                    value = userNote, onValueChange = { if (it.length <= 4000) userNote = it },
                    modifier = Modifier.fillMaxWidth(), enabled = !busy && ready, shape = RoundedCornerShape(14.dp),
                    label = { Text(stringResource(R.string.orbit_task_user_note)) },
                )
                TaskButton(stringResource(R.string.orbit_task_continue), "check", primary = true, enabled = !busy && ready) {
                    action {
                        com.ai.assistance.operit.features.orbit.OrbitBrowserHandoff.resume(context, task, userNote)
                        userNote = ""
                    }
                }
            }
        }
        // Receipts to check come before the buttons: resuming waits on them.
        items(receipts, key = { "receipt-${it.id}" }, contentType = { "receipt" }) { receipt ->
            val unknown = receipt.state == "UNKNOWN"
            TaskCard {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    TaskIcon(if (unknown) "shield-alert" else "receipt", size = 36.dp, iconSize = 18.dp)
                    Spacer(Modifier.width(12.dp))
                    Text(stringResource(if (unknown) R.string.orbit_action_verify else R.string.orbit_action_receipt),
                        style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold)
                }
                OrbitMarkdownText(receipt.summary, style = MaterialTheme.typography.bodyMedium)
                if (unknown) {
                    Text(stringResource(R.string.orbit_action_verify_help), style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                    TaskButton(stringResource(R.string.orbit_action_verified), "check", primary = true,
                        enabled = !busy) { onResolve(receipt.id, true) }
                    TaskButton(stringResource(R.string.orbit_action_retry_allowed), "rotate-ccw",
                        enabled = !busy) { onResolve(receipt.id, false) }
                }
            }
        }
        if (task.state !in setOf("CANCELLED", "DONE")) item(key = "actions") {
            Column(Modifier.fillMaxWidth().padding(top = 4.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                if (task.state == "PAUSED" && OrbitHookChecks.needed(task) && !OrbitHookChecks.passed(context, task)) {
                    Text(stringResource(R.string.orbit_hook_needs_dry_run), style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                if (task.state != "WAITING_USER") {
                    val active = task.state == "ACTIVE"
                    val blocked = !active && receipts.any { it.state in setOf("STARTED", "UNKNOWN") }
                    val pauseOrResume: @Composable (Modifier) -> Unit = { modifier ->
                        // Orbit is told first: the request waits in the main chat's input box.
                        TaskButton(
                            stringResource(if (active) R.string.orbit_task_pause else R.string.orbit_task_resume),
                            if (active) "pause" else "play",
                            primary = !active,
                            enabled = !busy && !blocked,
                            modifier = modifier,
                        ) {
                            onDraft(resources.getString(
                                if (active) R.string.orbit_task_pause_draft else R.string.orbit_task_resume_draft, task.title))
                        }
                    }
                    val runNow: @Composable (Modifier) -> Unit = { modifier ->
                        // Asks Orbit in the main chat; the request waits in the input box for the
                        // user to send, so a tap only to see what happens runs nothing.
                        TaskButton(stringResource(R.string.orbit_run_now), "zap", primary = true,
                            enabled = !busy, modifier = modifier) {
                            onDraft(resources.getString(R.string.orbit_task_run_now_draft, task.title))
                        }
                    }
                    // Two pills side by side; with large text or a narrow screen they stack so
                    // neither label is cut off.
                    BoxWithConstraints(Modifier.fillMaxWidth()) {
                        val stack = LocalDensity.current.fontScale > 1.15f || maxWidth < 340.dp
                        if (!active || !stack) {
                            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                                pauseOrResume(Modifier.weight(1f))
                                if (active) runNow(Modifier.weight(1f))
                            }
                        } else {
                            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                                runNow(Modifier)
                                pauseOrResume(Modifier)
                            }
                        }
                    }
                    if (blocked) Text(stringResource(R.string.orbit_task_resume_blocked), style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant, textAlign = TextAlign.Center,
                        modifier = Modifier.fillMaxWidth().padding(horizontal = 8.dp))
                }
                // The Feed and Ideas routines only pause; the tabs live on them.
                if (task.kind != "DAILY" && !OrbitRoutines.isProtected(task)) TextButton(
                    enabled = !busy, onClick = { onCancel(task) },
                    modifier = Modifier.align(Alignment.CenterHorizontally).heightIn(min = 48.dp),
                ) { Text(stringResource(R.string.orbit_task_cancel), color = com.ai.assistance.operit.ui.common.readableErrorColor()) }
            }
        }
        feedback()
        if (busy) item(key = "busy") { LinearProgressIndicator(Modifier.fillMaxWidth().clip(CircleShape)) }
    }
}

/** Big round icon, the title and a state pill, centered like the profile's top. */
@Composable
private fun TaskHero(task: OrbitTaskEntity) {
    val icon = taskScheduleIcon(task)
    Column(
        Modifier.fillMaxWidth().padding(top = 4.dp, bottom = 4.dp),
        horizontalAlignment = Alignment.CenterHorizontally,
        verticalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        TaskIcon(taskIconName(task, icon), size = 76.dp, iconSize = 34.dp, background = taskCardColor())
        Text(task.title, style = MaterialTheme.typography.headlineSmall, fontWeight = FontWeight.SemiBold,
            textAlign = TextAlign.Center, maxLines = 3, overflow = TextOverflow.Ellipsis)
        StatePill(task)
    }
}

/** A colored dot and the state in words: green runs, orange waits for the user, gray is stopped. */
@Composable
private fun StatePill(task: OrbitTaskEntity) {
    val dot = when (task.state) {
        "ACTIVE" -> Color(0xFF34C759)
        "WAITING_USER", "VERIFY" -> Color(0xFFFF9500)
        else -> MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.5f)
    }
    Row(
        Modifier.clip(CircleShape).background(taskCardColor()).padding(horizontal = 12.dp, vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(8.dp).clip(CircleShape).background(dot))
        Spacer(Modifier.width(8.dp))
        Text(taskState(task), style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurface)
    }
}

/** Routines get their own picture; everything else uses the icon of its schedule. */
private fun taskIconName(task: OrbitTaskEntity, scheduleIcon: String): String = when {
    OrbitRoutines.isRoutine(task) && task.source == OrbitRoutines.GOALS_SOURCE -> "target"
    OrbitRoutines.isRoutine(task) && task.source == OrbitRoutines.FEED_SOURCE -> "newspaper"
    OrbitRoutines.isRoutine(task) && task.source == OrbitRoutines.IDEAS_SOURCE -> "lightbulb"
    OrbitRoutines.isRoutine(task) && task.source == OrbitRoutines.ALIGNMENT_SOURCE -> "compass"
    OrbitRoutines.isRoutine(task) && task.source == OrbitRoutines.PROACTIVE_SOURCE -> "radar"
    OrbitRoutines.isRoutine(task) -> "moon-star"
    task.kind == "DAILY" -> "heart-handshake"
    else -> scheduleIcon
}

@Composable
private fun TaskIcon(
    name: String,
    size: Dp = 40.dp,
    iconSize: Dp = 20.dp,
    background: Color = MaterialTheme.colorScheme.surface,
) {
    Box(Modifier.size(size).clip(CircleShape).background(background), contentAlignment = Alignment.Center) {
        Icon(orbitIcon(name), contentDescription = null, modifier = Modifier.size(iconSize))
    }
}

@Composable
internal fun TaskCard(
    contentPadding: PaddingValues = PaddingValues(16.dp),
    spacing: Dp = 10.dp,
    content: @Composable ColumnScope.() -> Unit,
) {
    Surface(shape = TaskCardShape, color = taskCardColor(), modifier = Modifier.fillMaxWidth()) {
        Column(Modifier.padding(contentPadding), verticalArrangement = Arrangement.spacedBy(spacing), content = content)
    }
}

@Composable
internal fun CardLabel(text: String) {
    Text(text, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold,
        color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(start = 4.dp, top = 6.dp, bottom = 8.dp))
}

/** One fact about the task: round icon, a small label and its value. */
@Composable
internal fun InfoRow(icon: String, label: String, value: String, divider: Color, first: Boolean = false,
    trailing: Pair<String, () -> Unit>? = null, trailingEnabled: Boolean = true, onClick: (() -> Unit)? = null) {
    if (!first) HorizontalDivider(Modifier.padding(start = 50.dp), color = divider)
    Row(Modifier.fillMaxWidth().then(if (onClick != null) Modifier.clickable(role = Role.Button, onClick = onClick) else Modifier)
        .padding(vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
        TaskIcon(icon, size = 36.dp, iconSize = 18.dp)
        Spacer(Modifier.width(14.dp))
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(label, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
            Text(value, style = MaterialTheme.typography.bodyLarge)
        }
        trailing?.let { (text, act) -> TextButton(onClick = act, enabled = trailingEnabled) { Text(text) } }
        if (onClick != null) Icon(orbitIcon("chevron-right"), null, Modifier.size(20.dp),
            tint = MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.6f))
    }
}

/** A chat a task can move to; [createdAt] tells apart side chats with the same title. */
private data class MovableChat(val id: String, val title: String, val createdAt: Long, val main: Boolean)

/** Picks the chat a task reports to: the main chat or an open side chat. The current one is checked. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun TaskChatSheet(orbitId: String, task: OrbitTaskEntity, chats: List<MovableChat>, onDismiss: () -> Unit,
    onPick: (String, String) -> Unit) {
    val divider = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)
    val createdLabel = stringResource(R.string.orbit_task_chat_created)
    // Side chats with the same name also show when each was started (to the second); two started in
    // the same second are numbered in the order shown.
    val notes = remember(chats, createdLabel) {
        val dateFormat = DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.MEDIUM)
        // A side chat named like the main chat counts as a repeat too.
        val repeated = chats.groupingBy { it.title }.eachCount().filterValues { it > 1 }.keys
        val raw = chats.associate { chat ->
            chat.id to if (!chat.main && chat.title in repeated)
                createdLabel.format(if (chat.createdAt > 0) dateFormat.format(Date(chat.createdAt)) else "?") else null
        }
        val seen = HashMap<Pair<String, String?>, Int>()
        val clashes = chats.groupingBy { it.title to raw[it.id] }.eachCount()
        chats.associate { chat ->
            val key = chat.title to raw[chat.id]
            val note = raw[chat.id]
            chat.id to if (note != null && (clashes[key] ?: 0) > 1) "$note · #${seen.merge(key, 1, Int::plus)}" else note
        }
    }
    OrbitModalBottomSheet(onDismissRequest = onDismiss, sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        Column(
            Modifier.fillMaxWidth().verticalScroll(androidx.compose.foundation.rememberScrollState())
                .navigationBarsPadding().padding(horizontal = 20.dp).padding(bottom = 20.dp),
            verticalArrangement = Arrangement.spacedBy(12.dp),
        ) {
            Text(stringResource(R.string.orbit_task_chat_pick_title), style = MaterialTheme.typography.titleLarge,
                fontWeight = FontWeight.SemiBold)
            Text(stringResource(R.string.orbit_task_chat_pick_desc, rememberOrbitName(orbitId)),
                style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
            TaskCard(contentPadding = PaddingValues(horizontal = 16.dp, vertical = 4.dp), spacing = 0.dp) {
              Column(Modifier.selectableGroup()) {
                chats.forEachIndexed { index, chat ->
                    if (index > 0) HorizontalDivider(Modifier.padding(start = 50.dp), color = divider)
                    val current = chat.id == task.chatId
                    val created = notes[chat.id]
                    Row(Modifier.fillMaxWidth().selectable(selected = current, role = Role.RadioButton) {
                        if (current) onDismiss() else onPick(chat.id, if (created != null) "${chat.title} · $created" else chat.title)
                    }.padding(vertical = 10.dp), verticalAlignment = Alignment.CenterVertically) {
                        TaskIcon(if (chat.main) "house" else "message-circle", size = 36.dp, iconSize = 18.dp)
                        Spacer(Modifier.width(14.dp))
                        Column(Modifier.weight(1f)) {
                            // Shown whole, so long titles that differ only at the end can be told apart.
                            Text(chat.title, style = MaterialTheme.typography.bodyLarge)
                            created?.let {
                                Text(it, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                        if (current) Icon(orbitIcon("check"), null, Modifier.size(20.dp), tint = MaterialTheme.colorScheme.primary)
                    }
                }
              }
            }
        }
    }
}

/**
 * The chats a task can move to: the main chat, then open side chats in the side menu's order
 * (pinned first, newest first), leaving out the WeChat channel and side chats whose history was
 * deleted from chat history settings. Null until checked; only looked up when [enabled].
 */
@Composable
private fun rememberMovableChats(orbitId: String, enabled: Boolean): List<MovableChat>? {
    val context = LocalContext.current.applicationContext
    val preferences = com.ai.assistance.operit.data.preferences.OrbitPreferences.getInstance(context)
    val settings by preferences.settingsFlow.collectAsState(initial = preferences.snapshot)
    val orbit = settings.orbits.firstOrNull { it.id == orbitId }
    val main = stringResource(R.string.orbit_chats_main)
    val untitled = stringResource(R.string.orbit_chats_side_section)
    val listed = remember(enabled, orbit?.chatId, orbit?.sideChats, main, untitled) {
        if (!enabled || orbit == null) emptyList()
        else listOf(MovableChat(orbit.chatId, main, 0L, true)) + orbit.sideChats.filter { !it.archived }
            .sortedWith(compareByDescending<com.ai.assistance.operit.data.preferences.OrbitSideChat> { it.pinnedAt }
                .thenByDescending { it.createdAt })
            .map { MovableChat(it.chatId, it.title.ifBlank { untitled }, it.createdAt, false) }
    }
    val chats by produceState<List<MovableChat>?>(null, listed) {
        // The last list stays while the new one is read, so an open sheet is not closed and reopened.
        if (listed.isEmpty()) { value = emptyList(); return@produceState }
        value = try {
            kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                val existing = com.ai.assistance.operit.data.db.AppDatabase.getDatabase(context).chatDao()
                    .existingChatIds(listed.map { it.id }).toSet()
                val channel = com.ai.assistance.operit.features.orbit.OrbitWeixin.channelChats(context, orbitId)
                listed.filter { it.id in existing && it.id !in channel }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            emptyList()
        }
    }
    return chats
}

/** The title of the side chat [chatId] is; null for an Orbit's main chat or a chat it no longer has. */
@Composable
internal fun rememberSideChatTitle(chatId: String): String? {
    val preferences = com.ai.assistance.operit.data.preferences.OrbitPreferences
        .getInstance(androidx.compose.ui.platform.LocalContext.current.applicationContext)
    val settings by preferences.settingsFlow.collectAsState(initial = preferences.snapshot)
    val untitled = stringResource(R.string.orbit_chats_side_section)
    return settings.orbits.firstNotNullOfOrNull { orbit -> orbit.sideChats.firstOrNull { it.chatId == chatId } }
        ?.let { it.title.ifBlank { untitled } }
}

/** The titles of all side chats, by the chat each one is. */
@Composable
private fun rememberSideChatTitles(): Map<String, String> {
    val preferences = com.ai.assistance.operit.data.preferences.OrbitPreferences
        .getInstance(LocalContext.current.applicationContext)
    val settings by preferences.settingsFlow.collectAsState(initial = preferences.snapshot)
    val untitled = stringResource(R.string.orbit_chats_side_section)
    return remember(settings.orbits, untitled) {
        settings.orbits.flatMap { it.sideChats }.associate { it.chatId to it.title.ifBlank { untitled } }
    }
}

/** A round pill button; the main action is dark like Orbit's send button, the other is gray. */
@Composable
private fun TaskButton(
    text: String,
    icon: String,
    modifier: Modifier = Modifier,
    primary: Boolean = false,
    destructive: Boolean = false,
    enabled: Boolean = true,
    onClick: () -> Unit,
) {
    val (red, onRed) = com.ai.assistance.operit.ui.common.destructiveButtonColors()
    Surface(
        onClick = onClick,
        enabled = enabled,
        shape = CircleShape,
        color = when { destructive -> red; primary -> MaterialTheme.colorScheme.onSurface; else -> taskCardColor() },
        contentColor = when { destructive -> onRed; primary -> MaterialTheme.colorScheme.surface; else -> MaterialTheme.colorScheme.onSurface },
        modifier = modifier.fillMaxWidth().heightIn(min = 52.dp).alpha(if (enabled) 1f else 0.4f),
    ) {
        Row(
            Modifier.padding(horizontal = 16.dp, vertical = 14.dp),
            horizontalArrangement = Arrangement.Center,
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(orbitIcon(icon), null, Modifier.size(18.dp))
            Spacer(Modifier.width(8.dp))
            Text(text, style = MaterialTheme.typography.bodyLarge, fontWeight = FontWeight.Medium,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

@Composable
private fun TaskErrorCard(detail: String?, actionLabel: String? = null, onRetry: () -> Unit) {
    Surface(shape = TaskCardShape, color = MaterialTheme.colorScheme.errorContainer,
        contentColor = MaterialTheme.colorScheme.onErrorContainer,
        modifier = Modifier.fillMaxWidth()) {
        Row(Modifier.padding(start = 16.dp, end = 8.dp, top = 12.dp, bottom = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(orbitIcon("circle-alert"), null, Modifier.size(20.dp))
            Spacer(Modifier.width(12.dp))
            Column(Modifier.weight(1f)) {
                Text(stringResource(R.string.orbit_task_action_failed), style = MaterialTheme.typography.bodyMedium,
                    fontWeight = FontWeight.Medium)
                detail?.takeIf { it.isNotBlank() }?.let {
                    Text(it, style = MaterialTheme.typography.bodySmall,
                        maxLines = 3, overflow = TextOverflow.Ellipsis)
                }
            }
            TextButton(onClick = onRetry) {
                Text(actionLabel ?: stringResource(R.string.orbit_memory_retry), color = MaterialTheme.colorScheme.onErrorContainer)
            }
        }
    }
}

@Composable
private fun TaskLoading() {
    Box(Modifier.fillMaxWidth().padding(vertical = 48.dp), contentAlignment = Alignment.Center) {
        CircularProgressIndicator(Modifier.size(28.dp), strokeWidth = 2.5.dp)
    }
}
@Composable
private fun taskSchedule(task: OrbitTaskEntity, tasks: List<OrbitTaskEntity>, dueAt: Long?): String =
    if (task.kind == OrbitGeofence.KIND) geofenceSchedule(task)
    else if (task.scheduleMode == "EVENT") stringResource(R.string.orbit_task_event_wait,
        tasks.firstOrNull { it.id == task.triggerTaskId }?.title ?: task.triggerTaskId)
    else stringResource(R.string.orbit_task_next, DateFormat.getDateTimeInstance(
        DateFormat.SHORT, DateFormat.SHORT).format(Date(dueAt ?: task.nextRunAt))) +
        if (task.scheduleMode == "INTERVAL") " · " + intervalText(task.intervalMinutes) else ""

@Composable
internal fun taskState(task: OrbitTaskEntity): String = taskState(task.state)

@Composable
internal fun taskState(state: String): String = stringResource(when (state) {
    "ACTIVE" -> R.string.orbit_task_active
    "PAUSED" -> R.string.orbit_task_paused
    "WAITING_USER" -> R.string.orbit_task_waiting_user
    "VERIFY" -> R.string.orbit_action_verify
    "DONE" -> R.string.orbit_task_done
    else -> R.string.orbit_task_cancelled
})

/** What a task reads: a web page as is, a WATCH task's source in words. */
@Composable
internal fun watchLabel(task: OrbitTaskEntity): String {
    if (task.kind == OrbitGeofence.KIND) return OrbitGeofenceDefinition.parse(task.source).name
    when (task.source) {
        com.ai.assistance.operit.features.orbit.OrbitRoutines.CHAT_SOURCE -> return stringResource(R.string.orbit_routine_source_chat)
        com.ai.assistance.operit.features.orbit.OrbitRoutines.IDEAS_SOURCE -> return stringResource(R.string.orbit_routine_source_chat)
        com.ai.assistance.operit.features.orbit.OrbitRoutines.ALIGNMENT_SOURCE -> return stringResource(R.string.orbit_routine_source_chat)
        com.ai.assistance.operit.features.orbit.OrbitRoutines.PROACTIVE_SOURCE -> return stringResource(R.string.orbit_routine_source_chat)
        com.ai.assistance.operit.features.orbit.OrbitRoutines.FEED_SOURCE -> return stringResource(R.string.orbit_routine_source_feed)
        com.ai.assistance.operit.features.orbit.OrbitRoutines.GOALS_SOURCE -> return stringResource(R.string.orbit_routine_source_goals)
    }
    if (task.kind != com.ai.assistance.operit.features.orbit.OrbitWatchSources.KIND) return task.source
    if (com.ai.assistance.operit.features.orbit.OrbitReadingWatch.isReading(task.source)) {
        val target = runCatching { com.ai.assistance.operit.features.orbit.OrbitReadingWatch.parse(task.source) }.getOrNull()
        val ahead = target?.ahead ?: com.ai.assistance.operit.features.orbit.OrbitReadingWatch.DEFAULT_AHEAD
        return stringResource(if (target?.book != null) R.string.orbit_watch_reading_book else R.string.orbit_watch_reading, ahead)
    }
    if (com.ai.assistance.operit.features.orbit.OrbitNotificationWatch.isNotifications(task.source)) {
        val spec = remember(task.source) {
            runCatching { com.ai.assistance.operit.features.orbit.OrbitNotificationWatch.parse(task.source) }.getOrNull()
        }
        val apps = spec?.apps.orEmpty().joinToString(",")
        val base = if (apps.isEmpty()) stringResource(R.string.orbit_watch_notifications)
            else stringResource(R.string.orbit_watch_notifications_apps, appNames(apps))
        val match = spec?.match.orEmpty().takeIf { it.isNotEmpty() }
            ?.let { stringResource(R.string.orbit_watch_notifications_match, it.replace("|", " / ")) }.orEmpty()
        val skip = spec?.skip.orEmpty().takeIf { it.isNotEmpty() }
            ?.let { words -> stringResource(R.string.orbit_watch_notifications_skip,
                words.split('|', ' ', '\t').filter { it.isNotBlank() }.joinToString(" / ")) }.orEmpty()
        return base + match + skip
    }
    val type = task.source.substringBefore(':')
    val arg = task.source.substringAfter(':', "").trim()
    return when (type) {
        "sms" -> if (arg.isEmpty()) stringResource(R.string.orbit_watch_sms) else stringResource(R.string.orbit_watch_sms_from, arg)
        "calendar" -> stringResource(R.string.orbit_watch_calendar, arg.toIntOrNull() ?: 7)
        else -> stringResource(R.string.orbit_watch_script,
            com.ai.assistance.operit.features.orbit.OrbitWatchSources.SCRIPT.matchEntire(task.source)?.groupValues?.get(1)
                ?.substringAfterLast('/')?.replace(SCRIPT_SUFFIX, "") ?: task.source)
    }
}

/** A check that found nothing new: for a notification watch, said as that. */
@Composable
private fun unchangedLabel(task: OrbitTaskEntity): String =
    if (task.kind == com.ai.assistance.operit.features.orbit.OrbitWatchSources.KIND &&
        com.ai.assistance.operit.features.orbit.OrbitNotificationWatch.isNotifications(task.source))
        stringResource(R.string.orbit_decision_no_new_notifications)
    else stringResource(R.string.orbit_decision_unchanged)

@Composable
internal fun geofenceSchedule(task: OrbitTaskEntity): String {
    val place = remember(task.source) { OrbitGeofenceDefinition.parse(task.source) }
    return stringResource(if (place.transition == "ENTER") R.string.orbit_geofence_enter else R.string.orbit_geofence_exit,
        place.name) + " · " + stringResource(if (task.scheduleMode == "ONCE")
        R.string.orbit_geofence_once else R.string.orbit_geofence_repeat)
}

@Composable
private fun GeofenceStatus(task: OrbitTaskEntity) {
    val context = LocalContext.current
    val resources = LocalResources.current
    val scope = rememberCoroutineScope()
    var problem by remember(task.id, task.version) { mutableStateOf(OrbitGeofence.status(context, task)) }
    LaunchedEffect(context, task.id, task.version) {
        OrbitGeofence.observeStatus(context, task).collect { problem = it }
    }
    androidx.lifecycle.compose.LifecycleEventEffect(androidx.lifecycle.Lifecycle.Event.ON_RESUME) {
        if (task.state == "ACTIVE") scope.launch {
            try {
                OrbitTaskScheduler.reschedule(context)
                problem = OrbitGeofence.status(context, task)
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { problem = resources.getString(R.string.orbit_geofence_unavailable) }
        }
    }
    TaskCard {
        Text(problem ?: stringResource(R.string.orbit_geofence_help), style = MaterialTheme.typography.bodyMedium)
        if (task.state == "ACTIVE" && OrbitGeofence.permissionProblem(context) != null) {
            TaskButton(stringResource(R.string.orbit_watch_open_settings), "settings", primary = true) {
                openWatchPermission(context, if (problem == resources.getString(R.string.orbit_geofence_needs_location)) "location" else "app")
            }
        }
    }
}

private val SCRIPT_SUFFIX = Regex("-[0-9a-f]{8}(?=\\.sh$)")

/** Package names shown as app names where the phone knows them. */
@Composable
private fun appNames(packages: String): String {
    val context = LocalContext.current
    val resources = LocalResources.current
    return remember(packages) {
        packages.split(',').map { it.trim() }.filter { it.isNotEmpty() }.joinToString(", ") { name ->
            runCatching {
                val pm = context.packageManager
                pm.getApplicationLabel(pm.getApplicationInfo(name, 0)).toString()
            }.getOrDefault(name)
        }
    }
}

/** " · what it watches" for rows whose main text is a date or a trigger. */
@Composable
internal fun watchSuffix(task: OrbitTaskEntity): String =
    if (task.kind == com.ai.assistance.operit.features.orbit.OrbitWatchSources.KIND) " · " + watchLabel(task) else ""

/** "Orbit told you: a deadline is coming", or why it left a draft out. */
@Composable
internal fun proactiveVerdictText(item: OrbitDeliveryEntity, name: String): String {
    val reason = stringResource(when {
        item.verdictNote == OrbitDeliveryEntity.EXPIRED -> R.string.orbit_item_reason_expired
        item.verdict == OrbitDeliveryEntity.UNREGISTERED -> R.string.orbit_item_reason_unregistered
        else -> when (item.verdictReason) {
            "time_sensitive" -> R.string.orbit_item_reason_time_sensitive
            "changed" -> R.string.orbit_item_reason_changed
            "requested" -> R.string.orbit_item_reason_requested
            "ready_for_decision" -> R.string.orbit_item_reason_ready
            "new_opportunity" -> R.string.orbit_item_reason_new
            "moot" -> R.string.orbit_item_reason_moot
            "already_handled" -> R.string.orbit_item_reason_handled
            "unconfirmed" -> R.string.orbit_item_reason_unconfirmed
            "preferences" -> R.string.orbit_item_reason_preferences
            "not_useful_now" -> R.string.orbit_item_reason_not_now
            else -> R.string.orbit_item_reason_undecided
        }
    })
    return stringResource(if (item.verdict == OrbitDeliveryEntity.SEND) R.string.orbit_item_told else R.string.orbit_item_skipped,
        name, reason)
}

/** Which permission a WATCH failure is about, from the saved reason. */
private fun watchPermissionOf(context: android.content.Context, error: String): String? = when (error) {
    context.getString(R.string.orbit_watch_needs_notifications), context.getString(R.string.orbit_watch_notifications_stuck) -> "notifications"
    context.getString(R.string.orbit_watch_needs_sms), context.getString(R.string.orbit_watch_needs_calendar) -> "app"
    in com.ai.assistance.operit.features.orbit.OrbitWatchLegacyErrors.notifications -> "notifications"
    in com.ai.assistance.operit.features.orbit.OrbitWatchLegacyErrors.appPermissions -> "app"
    else -> null
}

private fun openWatchPermission(context: android.content.Context, permission: String) {
    val intent = if (permission == "notifications")
        android.content.Intent(android.provider.Settings.ACTION_NOTIFICATION_LISTENER_SETTINGS)
    else if (permission == "location") android.content.Intent(android.provider.Settings.ACTION_LOCATION_SOURCE_SETTINGS)
    else android.content.Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
        android.net.Uri.fromParts("package", context.packageName, null))
    try {
        context.startActivity(intent.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK))
    } catch (e: Exception) {
        android.widget.Toast.makeText(context, R.string.orbit_watch_open_settings_failed, android.widget.Toast.LENGTH_SHORT).show()
    }
}

/** The list icon for a WATCH task, by what it watches. */
internal fun watchIcon(task: OrbitTaskEntity): String = if (com.ai.assistance.operit.features.orbit.OrbitReadingWatch.isReading(task.source)) "book-open-text"
    else when (task.source.substringBefore(':')) {
    "notifications" -> "bell-ring"
    "sms" -> "message-square-text"
    "calendar" -> "calendar-search"
    "reading" -> "book-open-text"
    else -> "terminal"
}

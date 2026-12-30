package com.ai.assistance.operit.ui.features.orbit

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.background
import androidx.compose.ui.draw.clip
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.size
import androidx.compose.material3.Icon
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import com.ai.assistance.operit.ui.features.chat.components.LocalSubagentChatHost
import com.ai.assistance.operit.ui.features.chat.components.SubagentChatHost
import com.ai.assistance.operit.ui.features.chat.components.part.formatToolExecutionDuration
import com.ai.assistance.operit.ui.features.chat.components.part.permissionDenialDisplayText
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.lifecycle.repeatOnLifecycle
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.ai.assistance.operit.R
import com.ai.assistance.operit.core.tools.TerminalTools
import com.ai.assistance.operit.data.model.ChatMessage
import com.ai.assistance.operit.data.model.OrbitDeliveryEntity
import com.ai.assistance.operit.data.model.OrbitRunEntity
import com.ai.assistance.operit.features.orbit.OrbitTaskRepository
import com.ai.assistance.operit.ui.features.chat.components.LocalOrbitChatLook
import com.ai.assistance.operit.ui.features.chat.components.LocalOrbitQuoteOpener
import com.ai.assistance.operit.ui.features.chat.components.LocalOrbitQuoteOpeners
import com.ai.assistance.operit.ui.features.chat.components.ReplyModel
import com.ai.assistance.operit.ui.features.chat.components.style.cursor.CursorStyleChatMessage
import java.text.DateFormat
import java.util.Date
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first

/** What the process page has read: the messages, whether reading failed, whether work goes on. */
private data class ProcessRecord(
    val messages: List<ChatMessage>,
    val failed: Boolean,
    val running: Boolean,
    /** The subagents this work started, oldest first. */
    val subagents: List<OrbitSubagentRecord> = emptyList(),
    /** Every tool the work itself called, oldest first, in words. */
    val steps: ProcessSteps = NO_STEPS,
    /** A background run's saved result, and the draft it left for Orbit, if any. */
    val run: com.ai.assistance.operit.data.model.OrbitRunEntity? = null,
    val delivery: com.ai.assistance.operit.data.model.OrbitDeliveryEntity? = null,
    /** Whether [delivery] was read: until then "no draft" is not known yet. */
    val deliveryKnown: Boolean = false,
    /** Who set it going; null for Orbit's own turns. */
    val origin: OrbitWorkOrigin? = null,
    /** The rounds of a subagent given work more than once; then no messages are read here. */
    val rounds: OrbitRoundDays? = null,
    /** For [rounds]: what it was first told to do, and the model that answered last. */
    val asked: String = "",
    val model: String = "",
)

/** The steps of a record, oldest first, and their kinds once there are enough to pick from. */
private class ProcessSteps(val all: List<OrbitSubagentStep>, val kinds: Map<String, StepKind>)
private val NO_STEPS = ProcessSteps(emptyList(), emptyMap())

/** A record page: the [process] it was opened on, and the records opened from there, up or down, in order. */
internal class OrbitProcessTrail(val process: OrbitProcess) {
    var opened by mutableStateOf(emptyList<OrbitProcess>())
}

/**
 * The full record of one piece of Orbit's work: what it was asked, how it thought, which tools it
 * called and what they returned, then each subagent it started (Muse's MAIN / SUBAGENT 01). Read
 * only; the chat itself shows only what was said. A subagent's whole record opens over this one, and
 * so does the record of whatever sent this work, up to the chat turn or background run it began in.
 * A subagent given work again and again shows its rounds instead, and each opens as such a record.
 */
@Composable
internal fun OrbitProcessPage(
    /** Kept by whoever shows the page, so a page opened over it does not lose the way back. */
    trail: OrbitProcessTrail,
    onBack: () -> Unit,
    onOpenTask: ((String) -> Unit)?,
    developer: Boolean = false,
) {
    val process = trail.process
    // Going up to a record already open below goes back to it, so up and down never pile pages up.
    val open: (OrbitProcess) -> Unit = { next ->
        val opened = trail.opened
        val at = opened.indexOfFirst { it.recordKey == next.recordKey }
        trail.opened = when {
            process.recordKey == next.recordKey -> emptyList()
            at >= 0 -> opened.take(at + 1)
            else -> opened + next
        }
    }
    OrbitPushHost(
        entries = trail.opened,
        onPop = { trail.opened = trail.opened.dropLast(1) },
        modifier = Modifier.background(MaterialTheme.colorScheme.background),
        base = { QuotesOfChat(process) { ProcessRecordPage(process, onBack, onOpenTask, developer, open) } },
    ) { sub ->
        QuotesOfChat(sub) {
            ProcessRecordPage(
                sub,
                // Leaves only while it is on top, so a late tap cannot pop another page.
                onBack = { if (trail.opened.lastOrNull() == sub) trail.opened = trail.opened.dropLast(1) },
                onOpenTask = onOpenTask,
                developer = developer,
                onOpen = open,
            )
        }
    }
}

/** A quote in the record of a turn stands in that turn's chat, whatever record it was opened from. */
@Composable
private fun QuotesOfChat(process: OrbitProcess, content: @Composable () -> Unit) {
    val openers = LocalOrbitQuoteOpeners.current
    val chat = when (process) {
        is OrbitProcess.ChatTurn -> process.chatId
        is OrbitProcess.LiveTurn -> process.chatId
        else -> null
    }
    val opener = remember(openers, chat) { chat?.let { openers?.invoke(it) } }
    CompositionLocalProvider(LocalOrbitQuoteOpener provides opener, content = content)
}

/** What makes two of these the same record: its hidden chat, or the turn's place in its chat. */
private val OrbitProcess.recordKey: String get() = when (this) {
    is OrbitProcess.ChatTurn -> "$chatId:${timestamps.minOrNull()}"
    is OrbitProcess.LiveTurn -> "$chatId:$since"
    is OrbitProcess.TaskRun -> chatId
    is OrbitProcess.Subagent -> chatId
    is OrbitProcess.Round -> "$chatId:$since"
    is OrbitProcess.Learning -> chatId
}

@Composable
private fun ProcessRecordPage(
    process: OrbitProcess,
    onBack: () -> Unit,
    onOpenTask: ((String) -> Unit)?,
    developer: Boolean,
    onOpen: (OrbitProcess) -> Unit,
) {
    val context = LocalContext.current
    val subagentCache = remember(process) { OrbitSubagents.Cache() }
    val stepCache = remember(process) { OrbitSubagents.StepCache() }
    val roundReader = remember(process) { (process as? OrbitProcess.Subagent)?.let { OrbitRounds.Reader(it.chatId) } }
    val briefs = remember(process) { OrbitRounds.Briefs() }
    OrbitPageBack(onBack = onBack)
    // Stop polling when covered, locked or in the background; keep the loaded record on screen.
    val lifecycle = androidx.lifecycle.compose.LocalLifecycleOwner.current.lifecycle
    val active = androidx.compose.runtime.rememberUpdatedState(LocalOrbitPageActive.current)
    // Back from a page opened from here: read again, and ask whether the work runs again (a
    // finished subagent can be given more work meanwhile).
    var returned by remember(process) { androidx.compose.runtime.mutableIntStateOf(0) }
    OrbitOnPageReturn { returned++ }
    // Work still going on (a background run, a subagent) is read again every few seconds until it ends.
    val record by produceState<ProcessRecord?>(null, process, developer, returned, lifecycle) {
        lifecycle.repeatOnLifecycle(androidx.lifecycle.Lifecycle.State.STARTED) {
        // The run as last read to see whether it still runs; the record shows that same read.
        var lastRun: com.ai.assistance.operit.data.model.OrbitRunEntity? = null
        // The round this page is of, as last read: the next one may begin while it shows.
        var round = process as? OrbitProcess.Round
        suspend fun selfRunning(): Boolean = try {
            when (process) {
                is OrbitProcess.TaskRun -> taskRun(context, process).also { lastRun = it }?.state == "RUNNING"
                is OrbitProcess.Learning -> kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    com.ai.assistance.operit.data.preferences.MemoryExtractionLogRepository(context, process.spaceId)
                        .list().firstOrNull { it.id == process.logId }?.status == "running"
                }
                is OrbitProcess.Subagent -> kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    com.ai.assistance.operit.data.db.AppDatabase.getDatabase(context).subagentRunDao()
                        .getSummaryByChildChatId(process.chatId)?.status in OrbitSubagents.LIVE
                }
                is OrbitProcess.Round -> OrbitRounds.live(context, round ?: process)
                is OrbitProcess.ChatTurn -> false
                // Stopped, answered, or a later turn begun: this one is over.
                is OrbitProcess.LiveTurn -> process.chatId in OrbitWork.streamingChats(context) &&
                    !OrbitWork.liveTurnFinished(context, process)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            false
        }
        var running = if (returned > 0 || value != null) selfRunning() else when (process) {
            // The opener's state can be old (a subagent opened from a tool card is passed as not
            // running), so a record that looks finished is asked once more.
            is OrbitProcess.TaskRun -> process.running || selfRunning()
            is OrbitProcess.Learning -> process.running || selfRunning()
            is OrbitProcess.Subagent -> process.running || selfRunning()
            is OrbitProcess.Round -> process.running || selfRunning()
            is OrbitProcess.ChatTurn -> false
            is OrbitProcess.LiveTurn -> true
        }
        var readMessages = true
        while (true) {
            androidx.compose.runtime.snapshotFlow { active.value }.first { it }
            value = try {
                val old = value
                val reading = readMessages || old == null
                val manager = com.ai.assistance.operit.data.repository.ChatHistoryManager.getInstance(context)
                val rounds = if (reading) roundReader?.read(manager).orEmpty() else old?.rounds?.rounds.orEmpty()
                if (rounds.size > 1) {
                    // Such a chat can hold thousands of steps, so only its outline is read; a round is read when opened.
                    val had = old?.takeIf { it.rounds != null }
                    val zone = java.time.ZoneId.systemDefault()
                    val chatId = rounds.last().chatId
                    ProcessRecord(
                        emptyList(), failed = false, running = running,
                        origin = OrbitWorkOrigin.read(context, process, old?.origin),
                        rounds = had?.rounds?.takeIf { it.rounds === rounds && it.zone == zone } ?: OrbitRounds.byDay(rounds, zone),
                        asked = had?.asked ?: OrbitRounds.firstTask(manager, chatId),
                        model = OrbitRounds.modelOf(manager, chatId),
                    )
                } else {
                    round = round?.let { OrbitRounds.now(manager, it) }
                    val shown = round ?: process
                    val messages = if (reading) OrbitWork.messages(context, shown, raw = developer) else old.messages
                    // A turn's agents are read whole each time: which agents work for it can change. So are
                    // a round's, which does not own all that its agents ever started.
                    val turn = process is OrbitProcess.ChatTurn || process is OrbitProcess.LiveTurn || process is OrbitProcess.Round
                    val subagents = old?.subagents?.takeIf { it.isNotEmpty() && !reading && !turn }
                        ?.let { OrbitSubagents.refresh(context, it, subagentCache) }
                        ?: OrbitSubagents.of(context, shown, messages, subagentCache)
                    val steps = if (reading) sorted(OrbitSubagents.workSteps(messages, stepCache), old?.steps) else old.steps
                    // Its result changes only while it runs.
                    val run = if (reading) (process as? OrbitProcess.TaskRun)?.let {
                        lastRun ?: taskRun(context, it)
                    } else old.run
                    lastRun = null
                    val origin = if (reading) OrbitWorkOrigin.read(context, process, old?.origin) else old.origin
                    // Once a later round has begun, whatever still works there is no part of this one.
                    val over = round?.until != null
                    ProcessRecord(messages, failed = false, running = !over && (running || subagents.any { it.busyHere }), subagents,
                        steps, run, origin = origin)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                com.ai.assistance.operit.util.AppLogger.w("OrbitProcess", "Could not load a process: ${e.message}")
                value?.copy(failed = false, running = running) ?: ProcessRecord(emptyList(), failed = true, running = running)
            }
            if (value?.running != true) break
            delay(5_000)
            androidx.compose.runtime.snapshotFlow { active.value }.first { it }
            // The work's own record grows only while it runs; after that only its subagents change.
            readMessages = running
            running = running && selfRunning()
        }
        }
    }
    // What became of the run's draft (told, left out, still waiting) changes after the run ends, so it is watched.
    val delivery by produceState<Pair<Boolean, com.ai.assistance.operit.data.model.OrbitDeliveryEntity?>>(false to null, process) {
        val runId = (process as? OrbitProcess.TaskRun)?.runId ?: return@produceState
        try { OrbitTaskRepository(context).dao.observeDeliveryOfRun(runId).collect { value = true to it } }
        catch (e: CancellationException) { throw e }
        catch (e: Exception) { com.ai.assistance.operit.util.AppLogger.w("OrbitProcess", "Could not watch a draft: ${e.message}") }
    }
    val time = remember(process.time) {
        DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(process.time))
    }
    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Column(Modifier.fillMaxSize().statusBarsPadding()) {
            Row(
                Modifier.fillMaxWidth().padding(start = 20.dp, end = 12.dp, top = 8.dp, bottom = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                OrbitCircleButton(orbitIcon("chevron-left"), stringResource(R.string.back), onBack)
                Spacer(Modifier.width(14.dp))
                Column(Modifier.weight(1f)) {
                    Text(
                        process.title.ifBlank { stringResource(R.string.orbit_turn_untitled, com.ai.assistance.operit.ui.features.chat.components.currentOrbitName()) },
                        style = MaterialTheme.typography.titleLarge,
                        maxLines = 2,
                        overflow = TextOverflow.Ellipsis,
                    )
                    Text(time, style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                }
                val taskId = (process as? OrbitProcess.TaskRun)?.taskId
                if (taskId != null && onOpenTask != null) {
                    TextButton(onClick = { onOpenTask(taskId) }, shape = RoundedCornerShape(50)) {
                        Text(stringResource(R.string.orbit_process_open_task))
                    }
                }
            }
            // An earlier try left no draft: the one of its run is from the try that finished.
            val current = record?.let { read ->
                if (process is OrbitProcess.TaskRun && read.run?.generation?.let { it != process.generation } == true) read
                else read.copy(delivery = delivery.second, deliveryKnown = delivery.first)
            }
            if (current?.running == true) {
                Column(Modifier.padding(horizontal = 20.dp, vertical = 4.dp)) {
                    LinearProgressIndicator(Modifier.fillMaxWidth())
                    Text(
                        stringResource(R.string.orbit_process_running),
                        style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(top = 6.dp),
                    )
                }
            }
            when {
                current == null -> Box(Modifier.fillMaxSize(), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator()
                }
                current.rounds != null -> OrbitRoundList(current.rounds, current.running, current.origin, current.model,
                    current.asked, briefs, onOpen)
                current.messages.isEmpty() && current.subagents.isEmpty() && !current.running && !hasSummary(current) ->
                    Box(Modifier.fillMaxSize().padding(32.dp), contentAlignment = Alignment.Center) {
                        Text(
                            stringResource(if (current.failed) R.string.orbit_process_failed else R.string.orbit_process_empty),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                            textAlign = TextAlign.Center,
                        )
                    }
                else -> {
                    val subagents = current.subagents
                    val host = remember(process, subagents) {
                        processChatId(process)?.let { parent ->
                            SubagentChatHost(parent) { child ->
                                onOpen(
                                    subagents.firstOrNull { it.run.childChatId == child }?.process()
                                        ?: OrbitProcess.Subagent(child, "", "", process.time)
                                )
                            }
                        }
                    }
                    CompositionLocalProvider(LocalSubagentChatHost provides host) {
                        ProcessMessages(current, developer,
                            assigned = process is OrbitProcess.Subagent || process is OrbitProcess.Round, chatId = processChatId(process),
                            roundSince = (process as? OrbitProcess.Round)?.since, onOpen = onOpen, onOpenTask = onOpenTask)
                    }
                }
            }
        }
    }
}

/** A background run's saved result; a missing one reads as none. */
private suspend fun taskRun(context: android.content.Context, process: OrbitProcess.TaskRun): OrbitRunEntity? = try {
    OrbitTaskRepository(context).dao.run(process.runId)?.asOf(process)
} catch (e: CancellationException) {
    throw e
} catch (e: Exception) {
    null
}

/** The chat a piece of work ran in, which its subagent rows belong to. */
private fun processChatId(process: OrbitProcess): String? = when (process) {
    is OrbitProcess.ChatTurn -> process.chatId
    is OrbitProcess.LiveTurn -> process.chatId
    is OrbitProcess.TaskRun -> process.chatId
    is OrbitProcess.Subagent -> process.chatId
    is OrbitProcess.Round -> process.chatId
    is OrbitProcess.Learning -> null
}

/** The model that answered last in [messages], by its config and name; empty while unknown. */
private fun modelOf(messages: List<ChatMessage>): String =
    messages.lastOrNull { it.sender == "ai" && it.modelName.isNotBlank() }?.let { ReplyModel(it.provider, it.modelName).label }.orEmpty()

@Composable
private fun ProcessMessages(
    record: ProcessRecord,
    developer: Boolean,
    /** A subagent's record: its first message is the task it was handed, not the user speaking. */
    assigned: Boolean,
    /** The chat these messages are in: a card here keeps the values chosen in the chat. */
    chatId: String?,
    /** When the round began that these messages are; null for other work, which says where it came from. */
    roundSince: Long?,
    onOpen: (OrbitProcess) -> Unit,
    onOpenTask: ((String) -> Unit)?,
) {
    val messages = record.messages
    val steps = record.steps.all
    val place = rememberLazyListState()
    // Of a long record's steps, the last few show, of the kind picked; the earlier ones are added a page at a time.
    val kinds = record.steps.kinds
    var picked by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf("") }
    val kind = picked.takeIf { it in kinds }.orEmpty()
    // Where the steps of that kind are; null while every step shows.
    val at = kinds[kind]?.at
    val found = at?.size ?: steps.size
    // Where the ones shown begin once more were asked for: it stays put while new steps come in.
    var from by androidx.compose.runtime.saveable.rememberSaveable { androidx.compose.runtime.mutableIntStateOf(-1) }
    val folded = (found - FOLDED_STEPS).coerceAtLeast(0)
    val start = if (from < 0) folded else minOf(from, folded)
    val subagents = record.subagents
    val hasOrigin = record.origin != null || roundSince != null
    val colors = MaterialTheme.colorScheme
    var openedSaid by remember { mutableStateOf<OrbitSaidDetails?>(null) }
    openedSaid?.let { OrbitSaidSheet(it) { openedSaid = null } }
    // The record always shows every step, whatever the chat's own display settings are.
    CompositionLocalProvider(LocalOrbitChatLook provides false) {
        com.ai.assistance.operit.ui.theme.ProvideAiMarkdownTextLayoutSettings {
            LazyColumn(
                Modifier.fillMaxSize().navigationBarsPadding(),
                state = place,
                contentPadding = PaddingValues(start = 12.dp, end = 12.dp, top = 8.dp, bottom = 24.dp),
                verticalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                // First, in plain words, what came of it and what it did; the full record follows.
                val summary = hasSummary(record)
                if (hasResult(record)) item(key = "result") { RunResult(record.run!!, record.delivery, record.deliveryKnown) }
                record.origin?.let { origin ->
                    item(key = "origin") {
                        OrbitOriginCard(origin, modelOf(messages), record.delivery, onOpen, onOpenTask)
                    }
                }
                if (roundSince != null) item(key = "round") {
                    OrbitRoundCard(roundSince, messages.lastOrNull { it.sender == "ai" }?.completedAt?.takeIf { it > 0 }, modelOf(messages))
                }
                if (steps.isNotEmpty()) {
                    item(key = "steps-title") {
                        SectionTitle(stringResource(R.string.orbit_process_steps_title, steps.size),
                            if (hasResult(record) || hasOrigin) Modifier.padding(top = 8.dp) else Modifier)
                    }
                    if (kinds.size > 1) item(key = "steps-kinds") {
                        OrbitFilterChips(listOf("") + kinds.keys, kind, onPick = { picked = it; from = -1 }, inset = 4.dp) { key ->
                            when (key) {
                                "" -> stringResource(R.string.orbit_agents_filter_all)
                                FAILED_STEPS -> stringResource(R.string.orbit_process_subagent_failed)
                                else -> toolLabel(kinds.getValue(key).tool)
                            } + " " + (kinds[key]?.at?.size ?: steps.size)
                        }
                    }
                    // Above the steps, where the earlier ones go.
                    if (start > 0) item(key = "steps-more") {
                        TextButton(onClick = { from = (start - STEPS_PAGE).coerceAtLeast(0) }, modifier = Modifier.padding(horizontal = 4.dp)) {
                            Text(stringResource(R.string.orbit_process_steps_more, minOf(start, STEPS_PAGE)))
                        }
                    }
                    // One row per item, so a long list unfolds without laying out every row at once.
                    val indexOf = { row: Int -> at?.get(start + row) ?: (start + row) }
                    items(found - start, key = { "step:${indexOf(it)}" }) { row ->
                        StepCard(steps[indexOf(row)], Modifier.padding(horizontal = 4.dp))
                    }
                    if (start < folded) item(key = "steps-less") {
                        TextButton(
                            onClick = {
                                from = -1
                                // The rows in view go away, so back to the title of what is left.
                                place.requestScrollToItem((if (hasResult(record)) 1 else 0) + (if (hasOrigin) 1 else 0))
                            },
                            modifier = Modifier.padding(horizontal = 4.dp),
                        ) {
                            Text(stringResource(R.string.orbit_process_steps_less))
                        }
                    }
                }
                // With subagents Orbit's work reads in parts, like Muse: the main agent first, then each one.
                if (messages.isNotEmpty() && (subagents.isNotEmpty() || summary)) {
                    item(key = "main-title") {
                        SectionTitle(
                            stringResource(if (subagents.isNotEmpty() && !assigned) R.string.orbit_process_main else R.string.orbit_process_full),
                            if (summary) Modifier.padding(top = 12.dp) else Modifier)
                    }
                }
                // A restored chat can hold two rows with one time; the position keeps keys unique.
                itemsIndexed(messages, key = { index, message -> "${message.timestamp}:$index" }) { index, message ->
                    if (message.sender == "user") {
                        // Developers can also open the text exactly as the model got it.
                        OrbitSaidCards(message, Modifier.padding(horizontal = 4.dp), assigned = assigned, original = developer,
                            onOpen = if (developer) { { openedSaid = it } } else null)
                    } else {
                        // Developers see who wrote each reply, when and with which model, and which rows the
                        // chat does not show, and why.
                        Column {
                            if (developer && message.sender == "ai") {
                                val hidden = when {
                                    message.displayMode != com.ai.assistance.operit.data.model.ChatMessageDisplayMode.NORMAL ->
                                        orbitHiddenLabel(message.displayMode)
                                    // Ended without a word for the user.
                                    message.completedAt > 0 && com.ai.assistance.operit.ui.features.chat.components.OrbitSpeech.of(message.content).isBlank() ->
                                        stringResource(R.string.orbit_dev_hidden_badge)
                                    else -> null
                                }
                                // A later step or part of a reply goes on under the top its first one drew.
                                val goesOn = com.ai.assistance.operit.ui.features.chat.components.isAssistantContinuation(messages, index) ||
                                    index > 0 && com.ai.assistance.operit.services.core.OrbitMessageBreaks.isPartOf(message, messages[index - 1])
                                // Lined up with the message text, which is inset 16dp.
                                if (!goesOn) {
                                    OrbitReplyHeader(message, hidden, Modifier.padding(start = 16.dp, end = 16.dp, bottom = 6.dp))
                                } else if (hidden != null) {
                                    com.ai.assistance.operit.ui.features.chat.components.OrbitDevMark(
                                        hidden, Modifier.padding(start = 16.dp, end = 16.dp, bottom = 4.dp))
                                }
                            }
                            CompositionLocalProvider(
                                com.ai.assistance.operit.ui.common.dynamicui.LocalDynamicUiOwner provides
                                    chatId?.takeIf { message.sender == "ai" && !message.isVariantPreview }?.let {
                                        com.ai.assistance.operit.ui.common.dynamicui.DynamicUiOwner(
                                            it, message.timestamp, message.selectedVariantIndex, message.content,
                                        )
                                    },
                                com.ai.assistance.operit.ui.common.dynamicui.LocalDynamicUiOrbitNumbering provides true,
                            ) {
                            CursorStyleChatMessage(
                                message = message,
                                userMessageColor = colors.surfaceContainerHigh,
                                aiMessageColor = Color.Transparent,
                                userTextColor = colors.onSurface,
                                aiTextColor = colors.onSurface,
                                systemMessageColor = colors.surfaceVariant,
                                systemTextColor = colors.onSurfaceVariant,
                                thinkingBackgroundColor = colors.surfaceContainerLow,
                                thinkingTextColor = colors.onSurfaceVariant,
                                supportToolMarkup = true,
                                forceShowThinkingProcess = true,
                                enableDialogs = true,
                                showAssistantHeader = false,
                            )
                            }
                        }
                    }
                }
                subagents.forEachIndexed { index, sub ->
                    item(key = "sub-title:${sub.run.id}") {
                        SectionTitle(stringResource(R.string.orbit_process_subagent, index + 1), Modifier.padding(top = 12.dp))
                    }
                    item(key = "sub:${sub.run.id}") { SubagentCard(sub) { onOpen(sub.process()) } }
                }
            }
        }
    }
}

@Composable
internal fun SectionTitle(text: String, modifier: Modifier = Modifier) {
    Text(
        text,
        style = MaterialTheme.typography.labelLarge,
        fontWeight = FontWeight.SemiBold,
        letterSpacing = 1.sp,
        modifier = modifier.padding(horizontal = 8.dp).semantics { heading() },
    )
}

/** Whether the record has anything to sum up: a background run's result, or steps it took. */
private fun hasSummary(record: ProcessRecord): Boolean = record.steps.all.isNotEmpty() || hasResult(record)

/** A background run that ended, or left a draft, has a result to show at the top. */
private fun hasResult(record: ProcessRecord): Boolean =
    record.run != null && (record.delivery != null || record.run.state != "RUNNING")

/** A finished background run that left Orbit nothing to tell. */
private fun quietRun(run: OrbitRunEntity, delivery: OrbitDeliveryEntity?) =
    run.state == "COMPLETED" && delivery == null && run.error.isBlank() &&
        !com.ai.assistance.operit.features.orbit.OrbitChatDecision.isChat(run.decision) && run.decision != OrbitRunEntity.IN_CHAT

/** A run that did not read anew (failed, skipped, nothing changed) carries the last run's observation; it is not this one's. */
private fun freshRun(run: OrbitRunEntity) = run.state != "RUNNING" && run.state != "FAILED" && run.error.isBlank() &&
    run.decision != OrbitRunEntity.SKIPPED && run.decision != OrbitRunEntity.UNCHANGED

/**
 * The top of a background run's record, for anyone: how it ended and whether the user was told
 * first, then its own conclusion and what it saw. What it prepared opens on a tap. The full record
 * below keeps every detail.
 */
@Composable
private fun RunResult(run: OrbitRunEntity, delivery: OrbitDeliveryEntity?, deliveryKnown: Boolean) {
    val colors = MaterialTheme.colorScheme
    val context = LocalContext.current
    val name = com.ai.assistance.operit.ui.features.chat.components.currentOrbitName()
    Surface(
        shape = RoundedCornerShape(20.dp),
        color = colors.surfaceContainerLow,
        modifier = Modifier.fillMaxWidth().padding(horizontal = 4.dp),
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Text(stringResource(R.string.orbit_process_result_title), style = MaterialTheme.typography.titleMedium)
            // How it ended, when not simply done.
            when {
                run.error.isNotBlank() || run.state == "FAILED" -> Text(
                    run.error.takeIf { it.isNotBlank() }?.let {
                        com.ai.assistance.operit.features.orbit.OrbitWatchLegacyErrors.shown(context, it)
                    } ?: stringResource(R.string.orbit_run_failed_unknown),
                    style = MaterialTheme.typography.bodyMedium, color = com.ai.assistance.operit.ui.common.readableErrorColor(),
                )
                run.state == "CANCELLED" -> Text(stringResource(R.string.orbit_run_cancelled),
                    style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
                // A run that stopped and went on keeps why in its observation ("skipped, next time as planned").
                run.state == "INTERRUPTED" -> Text(run.observation.ifBlank { stringResource(R.string.orbit_process_interrupted) },
                    style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
                run.decision == OrbitRunEntity.SKIPPED -> Text(stringResource(R.string.orbit_process_skipped),
                    style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
                run.decision == OrbitRunEntity.UNCHANGED -> Text(stringResource(R.string.orbit_decision_unchanged),
                    style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
            }
            // Whether the user was told: only a draft delivered in the chat counts as told.
            val told = when {
                delivery == null -> if (deliveryKnown && quietRun(run, null)) stringResource(R.string.orbit_process_nothing_to_tell) else null
                delivery.verdict.isNotEmpty() && delivery.verdict != OrbitDeliveryEntity.SEND -> proactiveVerdictText(delivery, name)
                delivery.state == "CANCELLED" -> stringResource(R.string.orbit_process_draft_dropped)
                delivery.state == "SENT" -> if (delivery.verdict == OrbitDeliveryEntity.SEND) proactiveVerdictText(delivery, name)
                    else stringResource(R.string.orbit_process_draft_sent, name)
                else -> stringResource(R.string.orbit_process_draft_waiting, name)
            }
            told?.let {
                Text(it, style = MaterialTheme.typography.bodyMedium, fontWeight = FontWeight.Medium,
                    color = if (delivery == null) colors.onSurfaceVariant else colors.onSurface)
            }
            // Its own conclusion ("read these chats, found nothing"), then what it saw.
            val decision = run.decision
            val conclusion = when {
                decision == OrbitRunEntity.IN_CHAT -> stringResource(R.string.orbit_decision_in_chat, name)
                com.ai.assistance.operit.features.orbit.OrbitChatDecision.isChat(decision) ->
                    com.ai.assistance.operit.features.orbit.OrbitChatDecision.describe(context, decision, name)
                decision.isBlank() || decision.startsWith("@") -> null
                else -> decision
            }
            // A stopped run's hand-off never finished, so it says nothing of what Orbit decided.
            conclusion?.takeIf { run.state != "RUNNING" && run.state != "INTERRUPTED" }?.let {
                OrbitExpandableMarkdown(it, key = "conclusion-${run.id}", collapsedLines = 4, style = MaterialTheme.typography.bodyLarge)
            }
            run.observation.takeIf { it.isNotBlank() && it != conclusion && freshRun(run) && run.state != "INTERRUPTED" }?.let {
                OrbitExpandableMarkdown(it, key = "outcome-${run.id}", collapsedLines = 4,
                    style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
            }
            // What it prepared is written for Orbit, so it opens only when asked for.
            delivery?.body?.takeIf { it.isNotBlank() }?.let { body ->
                var open by androidx.compose.runtime.saveable.rememberSaveable(delivery.id) { mutableStateOf(false) }
                Row(
                    Modifier.fillMaxWidth().clip(RoundedCornerShape(10.dp)).clickable { open = !open }.padding(vertical = 4.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Text(stringResource(R.string.orbit_process_draft_body), style = MaterialTheme.typography.labelLarge,
                        color = colors.primary, modifier = Modifier.weight(1f))
                    Icon(orbitIcon(if (open) "chevron-up" else "chevron-down"), contentDescription = null,
                        tint = colors.primary, modifier = Modifier.size(18.dp))
                }
                if (open) {
                    OrbitMarkdownText(body, style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                }
            }
        }
    }
}

/** The last steps shown at first, and how many earlier ones each "show earlier" adds. */
private const val FOLDED_STEPS = 5
private const val STEPS_PAGE = 50
/** With more steps than this they can be narrowed to one kind. */
private const val KINDS_FROM = 10
/** The kind of the steps that failed, next to the tools' own. */
private const val FAILED_STEPS = "!"

/** The steps of one kind: any of its tools (none for the failed ones), and their places among all steps. */
private class StepKind(val tool: String, val at: List<Int>)

/** [steps] by kind: the failed ones, then each tool, the most used first. [old] again when nothing changed. */
private suspend fun sorted(steps: List<OrbitSubagentStep>, old: ProcessSteps?): ProcessSteps =
    kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) {
        if (old != null && old.all == steps) return@withContext old
        ProcessSteps(steps, if (steps.size <= KINDS_FROM) emptyMap() else buildMap {
            steps.indices.filter { !steps[it].ok }.takeIf { it.isNotEmpty() }?.let { put(FAILED_STEPS, StepKind("", it)) }
            steps.indices.groupBy { toolKey(steps[it].tool) }.entries.sortedByDescending { it.value.size }
                .forEach { (key, at) -> put(key, StepKind(steps[at.first()].tool, at)) }
        })
    }

/** Tools a person knows by one name are one kind. */
private fun toolKey(tool: String): String = toolNameRes(tool)?.toString() ?: toolName(tool)

private fun toolName(tool: String): String = tool.trim().substringAfterLast(':')

private fun toolNameRes(tool: String): Int? {
    val lower = toolName(tool).lowercase()
    return when (lower) {
        "spawn_agent", "task" -> R.string.orbit_step_spawn_agent
        "wait_agent" -> R.string.orbit_step_wait_agent
        "send_message", "followup_task" -> R.string.orbit_step_message_agent
        TerminalTools.WAIT -> R.string.orbit_step_terminal_wait
        TerminalTools.SCREEN -> R.string.orbit_step_terminal_screen
        TerminalTools.INPUT -> R.string.orbit_step_terminal_input
        TerminalTools.CANCEL -> R.string.orbit_step_terminal_cancel
        else -> orbitToolNameRes(lower)
    }
}

/** A tool as a person calls it ("Browser", "Chat history", "Sent a subagent"); an unknown one by its own name. */
@Composable
internal fun toolLabel(tool: String): String = toolNameRes(tool)?.let { stringResource(it) } ?: toolName(tool)

/** A step of the record in its own card; a tap opens the whole call and what came back. */
@Composable
private fun StepCard(step: OrbitSubagentStep, modifier: Modifier = Modifier) {
    val colors = MaterialTheme.colorScheme
    val context = LocalContext.current
    val canOpen = step.input.isNotBlank() || step.output.isNotBlank()
    var open by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf(false) }
    Surface(shape = RoundedCornerShape(16.dp), color = colors.surfaceContainerLow, modifier = modifier.fillMaxWidth()) {
        Column {
            Row(
                Modifier.fillMaxWidth()
                    .then(
                        if (canOpen) Modifier.clickable(
                            role = Role.Button,
                            onClickLabel = stringResource(if (open) R.string.common_collapse else R.string.common_expand),
                        ) { open = !open } else Modifier
                    )
                    .padding(horizontal = 12.dp, vertical = 10.dp),
            ) {
                StepRow(step, Modifier.weight(1f))
                if (canOpen) Icon(orbitIcon(if (open) "chevron-up" else "chevron-down"), contentDescription = null,
                    tint = colors.onSurfaceVariant.copy(alpha = 0.6f), modifier = Modifier.padding(start = 8.dp, top = 2.dp).size(18.dp))
            }
            // Lined up with the words of the row above.
            if (open && canOpen) Column(Modifier.padding(start = 38.dp, end = 12.dp, bottom = 12.dp),
                verticalArrangement = Arrangement.spacedBy(10.dp)) {
                if (step.input.isNotBlank()) StepText(stringResource(R.string.tool_call_parameters), step.input)
                if (step.output.isNotBlank()) StepText(stringResource(R.string.orbit_step_returned),
                    if (step.ok) step.output else remember(step.output, context) { permissionDenialDisplayText(context, step.output) })
                if (step.cut) Text(stringResource(R.string.orbit_step_cut), style = MaterialTheme.typography.bodySmall,
                    color = colors.onSurfaceVariant)
            }
        }
    }
}

/** One side of an opened step, copyable. */
@Composable
private fun StepText(label: String, text: String) {
    Column {
        Text(label, style = MaterialTheme.typography.labelMedium, color = MaterialTheme.colorScheme.onSurfaceVariant)
        androidx.compose.foundation.text.selection.SelectionContainer(Modifier.padding(top = 2.dp)) {
            Text(text, style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace))
        }
    }
}

/** One step: done or failed, which tool, what it was called for, and the first line of what came back. */
@Composable
private fun StepRow(step: OrbitSubagentStep, modifier: Modifier = Modifier) {
    val colors = MaterialTheme.colorScheme
    val context = LocalContext.current
    Row(modifier, verticalAlignment = Alignment.Top) {
        Icon(
            orbitIcon(if (step.ok) "check" else "x"),
            contentDescription = stringResource(if (step.ok) R.string.orbit_process_subagent_done else R.string.orbit_process_subagent_failed),
            tint = if (step.ok) DONE_GREEN else colors.error,
            modifier = Modifier.padding(top = 2.dp).size(16.dp),
        )
        Spacer(Modifier.width(10.dp))
        Column(Modifier.weight(1f)) {
            // How it ended moves under the name when a narrow screen or large letters leave no room beside it.
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Text(toolLabel(step.tool), style = MaterialTheme.typography.bodyMedium, maxLines = 1,
                    overflow = TextOverflow.Ellipsis, modifier = Modifier.align(Alignment.CenterVertically))
                val ended = listOfNotNull(
                    step.exitCode?.let { stringResource(R.string.orbit_step_exit, it) },
                    step.durationMs?.let { formatToolExecutionDuration(context, it) },
                ).joinToString(" · ")
                if (ended.isNotEmpty()) Text(ended, style = MaterialTheme.typography.labelSmall,
                    color = colors.onSurfaceVariant, modifier = Modifier.align(Alignment.CenterVertically))
            }
            if (step.ask.isNotBlank()) {
                Text(step.ask, style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                    maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
            if (step.line.isNotBlank()) {
                Text(if (step.ok) step.line else remember(step.line, context) { permissionDenialDisplayText(context, step.line) },
                    style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant,
                    maxLines = if (step.ask.isBlank()) 2 else 1, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

/** A darker green that stays readable on light surfaces. */
internal val DONE_GREEN = Color(0xFF1E8E3E)

/** One subagent: its name and state, what it came back with, its last steps and a way into all of it. */
@Composable
private fun SubagentCard(sub: OrbitSubagentRecord, onOpen: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Surface(
        onClick = onOpen,
        shape = RoundedCornerShape(20.dp),
        color = colors.surfaceContainerLow,
        modifier = Modifier.fillMaxWidth().padding(horizontal = 4.dp),
    ) {
        Column(Modifier.padding(16.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Column(Modifier.weight(1f)) {
                    Text(sub.name, style = MaterialTheme.typography.titleMedium, maxLines = 1,
                        overflow = TextOverflow.Ellipsis)
                    // A nested agent says whose it is; the start of a long path gives way first.
                    if (sub.startedBy.isNotBlank()) {
                        Text(stringResource(R.string.orbit_process_subagent_started_by, sub.startedBy),
                            style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant,
                            maxLines = 1, overflow = TextOverflow.StartEllipsis)
                    }
                }
                Spacer(Modifier.width(8.dp))
                SubagentStatus(sub)
            }
            // What it was asked to do, before what it did.
            if (sub.task.isNotBlank()) {
                Text(stringResource(R.string.orbit_process_subagent_task_line, sub.task), style = MaterialTheme.typography.bodyMedium,
                    maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
            if (sub.result.isNotBlank()) {
                Text(sub.result, style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant, maxLines = 3,
                    overflow = TextOverflow.Ellipsis)
            }
            if (sub.steps.isEmpty()) {
                Text(stringResource(R.string.orbit_process_subagent_no_steps), style = MaterialTheme.typography.bodySmall,
                    color = colors.onSurfaceVariant)
            } else {
                if (sub.stepCount > sub.steps.size) {
                    Text(stringResource(R.string.orbit_process_subagent_earlier, sub.stepCount - sub.steps.size),
                        style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant)
                }
                sub.steps.forEach { StepRow(it) }
            }
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.orbit_process_subagent_open), style = MaterialTheme.typography.labelLarge,
                    color = colors.primary)
                Icon(orbitIcon("chevron-right"), contentDescription = null, tint = colors.primary, modifier = Modifier.size(18.dp))
            }
        }
    }
}

@Composable
private fun SubagentStatus(sub: OrbitSubagentRecord) {
    val colors = MaterialTheme.colorScheme
    val (label, tint) = when {
        sub.running -> R.string.orbit_process_subagent_running to colors.primary
        sub.failed -> R.string.orbit_process_subagent_failed to colors.error
        sub.stopped -> R.string.orbit_process_subagent_stopped to colors.onSurfaceVariant
        else -> R.string.orbit_process_subagent_done to DONE_GREEN
    }
    OrbitStatusPill(label, tint)
}

/** How a piece of work stands, in a word on its own colour. */
@Composable
internal fun OrbitStatusPill(label: Int, tint: Color) {
    Surface(shape = RoundedCornerShape(50), color = tint.copy(alpha = 0.12f)) {
        Text(stringResource(label), style = MaterialTheme.typography.labelMedium, color = tint,
            modifier = Modifier.padding(horizontal = 10.dp, vertical = 4.dp))
    }
}

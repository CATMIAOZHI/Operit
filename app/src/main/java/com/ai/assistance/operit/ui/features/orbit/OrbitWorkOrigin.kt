package com.ai.assistance.operit.ui.features.orbit

import android.content.Context
import android.text.format.DateUtils
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.padding
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.ai.assistance.operit.R
import com.ai.assistance.operit.data.db.AppDatabase
import com.ai.assistance.operit.data.model.OrbitDeliveryEntity
import com.ai.assistance.operit.data.model.OrbitRunEntity
import com.ai.assistance.operit.data.model.OrbitTaskEntity
import com.ai.assistance.operit.data.model.SubagentRunEntity
import com.ai.assistance.operit.data.preferences.OrbitPreferences
import com.ai.assistance.operit.data.repository.ChatHistoryManager
import com.ai.assistance.operit.features.orbit.OrbitNavigation
import com.ai.assistance.operit.features.orbit.OrbitRoutines
import com.ai.assistance.operit.features.orbit.OrbitRunTrigger
import com.ai.assistance.operit.features.orbit.OrbitTaskRunner
import com.ai.assistance.operit.ui.features.chat.components.formatCompactDuration
import com.ai.assistance.operit.util.AppLogger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Where a piece of background work came from: who set it going, when, and what it was told. */
internal sealed interface OrbitWorkOrigin {
    data class Agent(val run: SubagentRunEntity, val from: OrbitSubagents.Origin) : OrbitWorkOrigin

    data class Task(
        val run: OrbitRunEntity,
        val task: OrbitTaskEntity,
        /** The task whose end started this run, when one did. */
        val after: String?,
        /** The task's instruction as this run was given it; empty for the app's own routines. */
        val asked: String,
    ) : OrbitWorkOrigin

    companion object {
        /**
         * The origin of [process] as it is now; null for Orbit's own turns, which are where work begins.
         * What cannot change is taken from [known], an earlier read.
         */
        suspend fun read(context: Context, process: OrbitProcess, known: OrbitWorkOrigin?): OrbitWorkOrigin? = try {
            withContext(Dispatchers.IO) {
                val database = AppDatabase.getDatabase(context)
                when (process) {
                    is OrbitProcess.Subagent -> database.subagentRunDao().getSummaryByChildChatId(process.chatId)?.let { run ->
                        Agent(run, (known as? Agent)?.from ?: OrbitSubagents.originOf(context, run))
                    }
                    is OrbitProcess.TaskRun -> {
                        val dao = database.orbitTaskDao()
                        val run = dao.run(process.runId)?.asOf(process)
                        val task = run?.let { dao.task(it.taskId) }
                        val old = known as? Task
                        if (run == null || task == null) null else Task(
                            run, task,
                            if (old != null) old.after else OrbitRunTrigger.runBefore(run.eventId)
                                ?.let { dao.run(it) }?.let { dao.task(it.taskId) }?.title?.let(OrbitWork::listLine),
                            old?.asked?.takeIf { it.isNotEmpty() } ?: if (OrbitRoutines.isRoutine(task)) "" else
                                ChatHistoryManager.getInstance(context).loadChatMessagesAscAfter(process.chatId, Long.MIN_VALUE, 1)
                                    .firstOrNull()?.let { OrbitTaskRunner.askedIn(it.content) }.orEmpty(),
                        )
                    }
                    else -> null
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            AppLogger.w("OrbitWorkOrigin", "Could not read where work came from: ${e.message}")
            known
        }
    }
}

/**
 * This run as [process] shows it. A run taken up again after the app died goes on in a new hidden chat
 * under a new generation; what it came to belongs to that one, and the earlier try only stopped partway.
 */
internal fun OrbitRunEntity.asOf(process: OrbitProcess.TaskRun): OrbitRunEntity =
    if (generation == process.generation) this
    else copy(state = "INTERRUPTED", observation = "", error = "", decision = "", finishedAt = 0, handoffTurnId = "")

/**
 * The card that says where a record came from, each step up a tap away: for a subagent whoever sent it,
 * for a background run its task, what started it, the chat it reports to and what it was told.
 */
@Composable
internal fun OrbitOriginCard(
    origin: OrbitWorkOrigin,
    /** The config and model it last answered with; empty while unknown. */
    model: String,
    /** The draft a background run left for Orbit, which names the chat it went to. */
    delivery: OrbitDeliveryEntity?,
    onOpen: (OrbitProcess) -> Unit,
    onOpenTask: ((String) -> Unit)?,
    /** For a subagent given work more than once, what it was told first; its time then spans all of it. */
    firstAsked: String? = null,
) {
    val divider = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)
    Column(Modifier.padding(horizontal = 4.dp)) {
        CardLabel(stringResource(R.string.orbit_origin_title))
        TaskCard(contentPadding = PaddingValues(horizontal = 16.dp, vertical = 4.dp), spacing = 0.dp) {
            when (origin) {
                is OrbitWorkOrigin.Agent -> {
                    SenderRow(origin.from, onOpen)
                    origin.from.through.forEach { agent ->
                        InfoRow("bot", stringResource(R.string.orbit_origin_through), agent.title, divider, onClick = { onOpen(agent) })
                    }
                    if (firstAsked == null) TimeRow(origin.run.startedAt ?: origin.run.createdAt, origin.run.completedAt)
                    // It rested between its rounds, so how long it took in all says nothing.
                    else TimeRow(origin.run.createdAt, origin.run.completedAt, duration = false)
                }
                is OrbitWorkOrigin.Task -> {
                    val task = origin.task
                    InfoRow("hourglass", stringResource(R.string.orbit_origin_task), OrbitWork.listLine(task.title), divider, first = true,
                        onClick = onOpenTask?.let { open -> { open(task.id) } })
                    InfoRow("play", stringResource(R.string.orbit_origin_started), startedBy(origin), divider)
                    // The task may have moved to another chat since; a run that left nothing to tell went to none.
                    val to = if (origin.run.state == "RUNNING") task.chatId
                        else delivery?.takeIf { it.state != "CANCELLED" }?.chatId
                    if (to != null) {
                        val (name, there) = chatPlace(to)
                        InfoRow("messages-square", stringResource(R.string.orbit_origin_reports_to), name, divider,
                            onClick = if (there) ({ OrbitNavigation.openChat(to) }) else null)
                    }
                    TimeRow(origin.run.startedAt, origin.run.finishedAt.takeIf { it > 0 })
                }
            }
            if (model.isNotBlank()) InfoRow("cpu", stringResource(R.string.orbit_origin_model), model, divider)
            (firstAsked ?: (origin as? OrbitWorkOrigin.Task)?.asked)?.takeIf { it.isNotBlank() }?.let { asked ->
                HorizontalDivider(color = divider)
                Column(Modifier.padding(vertical = 12.dp)) {
                    Text(stringResource(R.string.orbit_origin_asked), style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                    OrbitFoldableText(asked, style = MaterialTheme.typography.bodyMedium, modifier = Modifier.padding(top = 4.dp),
                        selectable = true, foldedLines = 4)
                }
            }
        }
    }
}

/** The card of one round of a subagent: when it worked, till its answer if it gave one, and which model answered. */
@Composable
internal fun OrbitRoundCard(from: Long, until: Long?, model: String) {
    Column(Modifier.padding(horizontal = 4.dp)) {
        TaskCard(contentPadding = PaddingValues(horizontal = 16.dp, vertical = 4.dp), spacing = 0.dp) {
            TimeRow(from, until, first = true)
            if (model.isNotBlank()) InfoRow("cpu", stringResource(R.string.orbit_origin_model), model,
                MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
        }
    }
}

/** Who sent the first agent of the tree: a background task's run, or a turn of one of Orbit's chats. */
@Composable
private fun SenderRow(from: OrbitSubagents.Origin, onOpen: (OrbitProcess) -> Unit) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    var looking by remember { mutableStateOf(false) }
    val divider = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)
    val label = stringResource(R.string.orbit_origin_sender)
    if (from.taskTitle != null) {
        InfoRow("hourglass", label, stringResource(R.string.orbit_agents_from_task, from.taskTitle), divider, first = true,
            onClick = from.run?.let { run -> { onOpen(run) } })
        return
    }
    val (name, there) = chatPlace(from.topChatId)
    InfoRow("messages-square", label, name, divider, first = true, onClick = if (!there) null else ({
        if (!looking) {
            looking = true
            scope.launch {
                try {
                    val turn = try {
                        from.callId?.let { OrbitWork.turnWithCall(context, from.topChatId, it, from.sentAt) }
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        AppLogger.w("OrbitWorkOrigin", "Could not find the turn that sent an agent: ${e.message}")
                        null
                    }
                    // The turn that sent it, or the chat when that turn is no longer there.
                    if (turn != null) onOpen(turn) else OrbitNavigation.openChat(from.topChatId)
                } finally {
                    looking = false
                }
            }
        }
    }))
}

@Composable
private fun TimeRow(from: Long, until: Long?, duration: Boolean = true, first: Boolean = false) {
    val context = LocalContext.current
    val divider = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f)
    val text = remember(from, until, duration, context) {
        val flags = DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_SHOW_TIME or DateUtils.FORMAT_ABBREV_MONTH
        if (until == null || until <= from) DateUtils.formatDateTime(context, from, flags)
        else DateUtils.formatDateRange(context, from, until, flags) +
            if (duration) " · " + formatCompactDuration(context, until - from) else ""
    }
    InfoRow("clock", stringResource(R.string.orbit_origin_time), text, divider, first)
}

/** The name of the chat [chatId], and whether it is still there to open: a side chat may be deleted since. */
@Composable
private fun chatPlace(chatId: String): Pair<String, Boolean> {
    val preferences = OrbitPreferences.getInstance(LocalContext.current.applicationContext)
    val settings by preferences.settingsFlow.collectAsState(initial = preferences.snapshot)
    val there = settings.orbits.any { chatId in it.talkChatIds }
    return (rememberSideChatTitle(chatId)
        ?: stringResource(if (there) R.string.orbit_chats_main else R.string.orbit_origin_chat_gone)) to there
}

@Composable
private fun startedBy(origin: OrbitWorkOrigin.Task): String = when (OrbitRunTrigger.of(origin.run.eventId)) {
    OrbitRunTrigger.AFTER_TASK -> origin.after?.let { stringResource(R.string.orbit_origin_after_task, it) }
        ?: stringResource(R.string.orbit_origin_after_other)
    OrbitRunTrigger.MANUAL -> stringResource(R.string.orbit_origin_by_hand)
    OrbitRunTrigger.PLACE -> stringResource(R.string.orbit_origin_by_place)
    OrbitRunTrigger.USER_ANSWER -> stringResource(R.string.orbit_origin_by_answer)
    OrbitRunTrigger.SCHEDULE -> stringResource(R.string.orbit_origin_on_time)
}

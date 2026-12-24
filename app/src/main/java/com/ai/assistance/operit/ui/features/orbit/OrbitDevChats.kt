package com.ai.assistance.operit.ui.features.orbit

import android.content.Context
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.ai.assistance.operit.R
import com.ai.assistance.operit.data.dao.OrbitAgentRow
import com.ai.assistance.operit.data.dao.OrbitDevRunRow
import com.ai.assistance.operit.data.db.AppDatabase
import com.ai.assistance.operit.data.model.OrbitRunEntity
import com.ai.assistance.operit.data.model.SubagentRunStatus
import com.ai.assistance.operit.data.preferences.OrbitProfile
import com.ai.assistance.operit.features.orbit.OrbitChatDecision
import com.ai.assistance.operit.util.AppLogger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.withContext

/** One chat the developer view can show. */
@Immutable
internal data class OrbitDevChat(
    val id: String,
    val title: String,
    /** The icon of its row; null for a subagent, which has a mark of its own. */
    val icon: String?,
    /** When it last did something; 0 when not known. */
    val time: Long,
    val live: Boolean = false,
    val failed: Boolean = false,
    /** How it stands, like "Done"; empty for Orbit's own chats. */
    val state: String = "",
    /** Where it came from, or what a task run did and why. */
    val detail: String = "",
    /** A task run that never reached the model: it has details in place of a chat. */
    val noChat: Boolean = false,
) {
    fun matches(words: String) = title.contains(words, ignoreCase = true) || detail.contains(words, ignoreCase = true) ||
        state.contains(words, ignoreCase = true)
}

/** The chats Orbit's own hide, for the developer view: subagents, background task runs and automatic reviews. */
@Immutable
internal class OrbitDevChats(
    /** Subagents still working first, then the latest to end. */
    val agents: List<OrbitDevChat>,
    /** Task runs, newest first; skipped and unchanged ones too, with why. */
    val tasks: List<OrbitDevChat>,
    val reviews: List<OrbitDevChat>,
    /** When Orbit's own chats last got a message. */
    val lastMessageAt: Map<String, Long>,
) {
    private val byId by lazy(LazyThreadSafetyMode.PUBLICATION) { (reviews + tasks + agents).associateBy { it.id } }

    fun find(chatId: String): OrbitDevChat? = byId[chatId]

    companion object {
        /** The agents page has older ones. */
        const val AGENTS = 1_000
        const val TASKS = 100
        const val REVIEWS = 100

        /** The chats now, and again when an agent, a task run or a chat changed, at most every two seconds. */
        fun observe(context: Context, orbit: OrbitProfile): Flow<OrbitDevChats> = flow {
            // A new message changes its chat's row.
            OrbitSubagents.changes(context, "chats").collect {
                emit(load(context, orbit))
                delay(2_000)
            }
        }

        suspend fun load(context: Context, orbit: OrbitProfile): OrbitDevChats = withContext(Dispatchers.IO) {
            val database = AppDatabase.getDatabase(context)
            val (agents, reviews) = OrbitSubagents.agentsAndReviews(context, orbit, AGENTS, REVIEWS)
            val runs = database.orbitTaskDao().devRuns(orbit.id, TASKS)
            val runChats = runs.map { OrbitProcess.TaskRun(it.id, it.generation, it.taskId, "", it.startedAt).chatId }
            val talked = if (runChats.isEmpty()) emptySet() else database.chatContentDao().chatsWithMessages(runChats).toHashSet()
            OrbitDevChats(
                agents = agents.map { agentChat(context, orbit, it, icon = null, time = it.at) },
                tasks = runs.zip(runChats) { run, chatId -> taskChat(context, orbit, run, chatId, chatId !in talked) },
                reviews = reviews.map { agentChat(context, orbit, it, icon = "shield-check", time = it.createdAt) },
                lastMessageAt = database.chatDao().lastMessageTimes(orbit.talkChatIds).associate { it.id to it.lastMessageAt },
            )
        }

        private fun agentChat(context: Context, orbit: OrbitProfile, row: OrbitAgentRow, icon: String?, time: Long): OrbitDevChat {
            val top = OrbitWork.listLine(row.topTitle.orEmpty())
            val from = when {
                row.fromTask && top.isEmpty() -> context.getString(R.string.orbit_agents_background_task)
                row.fromTask -> context.getString(R.string.orbit_agents_from_task, top)
                row.topChatId == orbit.chatId -> context.getString(R.string.orbit_dev_chats_from, context.getString(R.string.orbit_chats_main))
                else -> (orbit.sideChats.firstOrNull { it.chatId == row.topChatId }?.title ?: top).takeIf { it.isNotBlank() }
                    ?.let { context.getString(R.string.orbit_dev_chats_from, it) }.orEmpty()
            }
            return OrbitDevChat(
                row.chatId, OrbitSubagents.titleOf(row), icon, time, row.live, row.status == SubagentRunStatus.FAILED.name,
                stateOf(context, row.status, row.live), from,
            )
        }

        private fun taskChat(context: Context, orbit: OrbitProfile, run: OrbitDevRunRow, chatId: String, noChat: Boolean): OrbitDevChat {
            val orbitName = orbit.name.ifBlank { context.getString(R.string.nav_orbit) }
            val live = run.state == "RUNNING"
            return OrbitDevChat(
                chatId, OrbitWork.listLine(run.title).ifBlank { context.getString(R.string.orbit_turn_untitled, orbitName) },
                "calendar-clock", run.startedAt, live, run.state == "FAILED", stateOf(context, run.state, live),
                whyOf(context, orbitName, run), noChat,
            )
        }

        private fun stateOf(context: Context, state: String, live: Boolean): String = when {
            live -> R.string.orbit_process_subagent_running
            state == "FAILED" -> R.string.orbit_process_subagent_failed
            state == "CANCELLED" || state == "INTERRUPTED" -> R.string.orbit_process_subagent_stopped
            state == "WAITING_USER" -> R.string.orbit_agents_asked_user
            state == "UNKNOWN" -> R.string.orbit_agents_unconfirmed
            state == "COMPLETED" -> R.string.orbit_process_subagent_done
            else -> null
        }?.let(context::getString) ?: state

        /**
         * What a task run did: why it was skipped or handed on, and its error. Orbit's reason keeps its
         * line breaks for the opened details; the list shows it on one line.
         */
        private fun whyOf(context: Context, orbitName: String, run: OrbitDevRunRow): String {
            val decision = run.decision
            val why = when {
                decision == OrbitRunEntity.UNCHANGED -> context.getString(R.string.orbit_dev_task_unchanged)
                decision == OrbitRunEntity.SKIPPED -> context.getString(R.string.orbit_dev_task_skipped)
                decision == OrbitRunEntity.IN_CHAT -> context.getString(R.string.orbit_dev_task_in_chat)
                // Handed to the chat: what Orbit then did there (spoke, stayed quiet, failed) and why.
                OrbitChatDecision.isChat(decision) -> OrbitChatDecision.describe(context, decision, orbitName)
                // Any other reason the runner wrote (a watch script that chose not to wake Orbit, say).
                else -> decision.trim().replace('\n', ' ')
            }
            return listOf(why, run.error.trim().replace('\n', ' ')).filter { it.isNotEmpty() }.joinToString(" · ")
        }
    }
}

/** Which chats the developer view's list shows. */
internal enum class OrbitDevChatKind { ALL, CHATS, AGENTS, TASKS, REVIEWS }

/**
 * The developer view's chat list between two openings: what it read, which kind it was on and how far
 * down, so going through several subagents goes on where it was left, and the chats shown before.
 */
@Stable
internal class OrbitDevPicker {
    var chats by mutableStateOf<OrbitDevChats?>(null)
        private set
    /** The last read failed; what an earlier one found stays. */
    var failed by mutableStateOf(false)
        private set
    private var attempt by mutableIntStateOf(0)
    var kind by mutableStateOf(OrbitDevChatKind.ALL)
        private set
    val list = LazyListState()
    private val seen = mutableStateListOf<String>()
    /** The chats of [seen] as last read, for their names once newer ones pushed them off the list. */
    private var kept by mutableStateOf<Map<String, OrbitDevChat>>(emptyMap())

    /** Lists [kind], from its row [at] on. */
    fun show(kind: OrbitDevChatKind, at: Int = 0) {
        this.kind = kind
        list.requestScrollToItem(at)
    }

    /** The first page opens at its top, where the main chat and those viewed before are; a kind where it was left. */
    fun opening() {
        if (kind == OrbitDevChatKind.ALL) list.requestScrollToItem(0)
    }

    fun retry() {
        failed = false
        attempt += 1
    }

    fun visited(chatId: String) {
        if (seen.firstOrNull() == chatId) return
        seen.remove(chatId)
        seen.add(0, chatId)
        if (seen.size > SEEN) seen.removeAt(seen.lastIndex)
    }

    /** The chats shown before, latest first. */
    fun seen(): List<String> = seen.toList()

    /** What the hidden chat [chatId] goes by, as far as it was read. */
    fun titleOf(chatId: String): String? = (chats?.find(chatId) ?: kept[chatId])?.title

    /**
     * Keeps [chats] up to date while the list is [open]. Closed, it is read once so the list opens filled,
     * and once for the name of a chat not known yet.
     */
    @Composable
    fun Load(orbit: OrbitProfile, currentChatId: String, open: Boolean) {
        val context = LocalContext.current
        val lifecycle = LocalLifecycleOwner.current.lifecycle
        val nameless = currentChatId.takeIf { it !in orbit.talkChatIds && titleOf(it) == null }
        LaunchedEffect(orbit.id, orbit.sideChats, lifecycle, open, attempt, if (open) null else nameless) {
            if (open) lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
                read { OrbitDevChats.observe(context, orbit).collect { took(it) } }
            } else if (chats == null || nameless != null) read { took(OrbitDevChats.load(context, orbit)) }
        }
    }

    private suspend fun read(block: suspend () -> Unit) {
        try {
            block()
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            AppLogger.w("OrbitDevChats", "Could not read the hidden chats: ${e.message}")
            failed = true
        }
    }

    private fun took(found: OrbitDevChats) {
        // One viewed since the last read is only in what that read found.
        val before = chats
        kept = seen.mapNotNull { id -> (found.find(id) ?: before?.find(id) ?: kept[id])?.let { id to it } }.toMap()
        chats = found
        failed = false
    }

    private companion object {
        const val SEEN = 8
    }
}

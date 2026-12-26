package com.ai.assistance.operit.ui.features.orbit

import android.content.Context
import com.ai.assistance.operit.R
import com.ai.assistance.operit.data.dao.OrbitAgentRow
import com.ai.assistance.operit.data.dao.SubagentRunCounts
import com.ai.assistance.operit.data.db.AppDatabase
import com.ai.assistance.operit.data.model.ChatMessage
import com.ai.assistance.operit.data.model.SubagentRunEntity
import com.ai.assistance.operit.data.model.SubagentRunStatus
import com.ai.assistance.operit.data.preferences.OrbitPreferences
import com.ai.assistance.operit.data.preferences.OrbitProfile
import com.ai.assistance.operit.data.repository.ChatHistoryManager
import com.ai.assistance.operit.ui.features.chat.components.OrbitSpeech
import com.ai.assistance.operit.ui.features.chat.components.collaborationDisplayMessages
import com.ai.assistance.operit.ui.features.chat.components.part.PersistedToolExecution
import com.ai.assistance.operit.ui.features.chat.components.part.collaborationCallAgentId
import com.ai.assistance.operit.ui.features.chat.components.part.parsePersistedToolExecutions
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext

/** A subagent that worked for a piece of Orbit's work: who it is, how it is doing, what it did. */
internal data class OrbitSubagentRecord(
    val run: SubagentRunEntity,
    /** Its place in the tree, like /root/browse_github. */
    val path: String,
    /** The last steps it took, oldest first. */
    val steps: List<OrbitSubagentStep>,
    val stepCount: Int,
    /** The first line of what it last said; empty while it has said nothing. */
    val result: String,
    /**
     * For a chat turn's record: whether it works on a request made during that turn now, the way
     * the activity list counts it. Null elsewhere, where any listed agent still running counts.
     */
    val workingHere: Boolean? = null,
    /** The first line of the task it was handed; empty before it was read. */
    val task: String = "",
) {
    val name: String get() = path.substringAfterLast('/').ifBlank { run.title }
    /** Who started a nested agent, like browse_github for /root/browse_github/read_issue; empty for /root's own. */
    val startedBy: String get() = path.removePrefix("/root/").takeIf { path.startsWith("/root/") }
        ?.substringBeforeLast('/', "").orEmpty()
    val running: Boolean get() = run.status in OrbitSubagents.LIVE
    /** Still doing this work, which keeps the record page "going on". */
    val busyHere: Boolean get() = workingHere ?: running
    val failed: Boolean get() = run.status == SubagentRunStatus.FAILED.name
    val stopped: Boolean get() =
        run.status == SubagentRunStatus.CANCELLED.name || run.status == SubagentRunStatus.INTERRUPTED.name

    fun process() = OrbitProcess.Subagent(run.childChatId, path, name, run.createdAt, running)
}

internal object OrbitSubagents {
    val LIVE = setOf(SubagentRunStatus.CREATED.name, SubagentRunStatus.QUEUED.name, SubagentRunStatus.RUNNING.name)
    private const val SHOWN_STEPS = 6
    private const val LINE_LENGTH = 80
    private const val MESSAGE_BATCH_SIZE = 64
    /** Runs started by Orbit's work: v1 task calls and v2 agents, not reviewers or memory helpers. */
    private val OWNERS = setOf(null, com.ai.assistance.operit.core.agent.collaboration.CollaborationCoordinator.OWNER_TYPE)
    private val envelope = Regex("^Message ID: [^\\n]*\\n(?:[A-Za-z ]+: [^\\n]*\\n)*Payload:\\n", RegexOption.MULTILINE)

    /**
     * The subagents behind a piece of work, in the order they were started. A background run or a
     * subagent owns every agent its chat started, and the agents those started.
     *
     * A chat turn owns the agents it started or handed more work to, the agents those started
     * while the turn was the latest, and — as the activity list counts them — any agent of the
     * chat's tree whose latest work was asked for during the turn (a follow-up between siblings).
     * Only those last, while running, keep the turn going on; see [OrbitSubagentRecord.workingHere].
     *
     * A subagent's round (as [OrbitRounds.now] last read it) owns the agents it started or handed
     * more work to in the same way; those still running keep only the latest round going on.
     */
    suspend fun of(context: Context, process: OrbitProcess, messages: List<ChatMessage>, cache: Cache): List<OrbitSubagentRecord> =
        withContext(Dispatchers.IO) {
            val dao = AppDatabase.getDatabase(context).subagentRunDao()
            val parentChatId = when (process) {
                is OrbitProcess.ChatTurn -> process.chatId
                is OrbitProcess.LiveTurn -> process.chatId
                is OrbitProcess.TaskRun -> process.chatId
                is OrbitProcess.Subagent -> process.chatId
                is OrbitProcess.Round -> process.chatId
                is OrbitProcess.Learning -> return@withContext emptyList()
            }
            val manager = ChatHistoryManager.getInstance(context)
            val runs = dao.getSummariesByParentChatId(parentChatId).filter(::isWorker)
            val window = turnWindow(AppDatabase.getDatabase(context).messageDao(), process, messages)
            if (window == null) {
                return@withContext (runs + descendants(dao, runs)).sortedBy { it.createdAt }
                    .map { run -> cache.record(manager, run) }
            }
            val collaboration = com.ai.assistance.operit.core.agent.collaboration.CollaborationCoordinator.getInstance(context)
            // Asked for during this turn; for v1 tasks, which keep no request time, when they began.
            fun askedHere(run: SubagentRunEntity) =
                (collaboration.workSince(run.childChatId) ?: run.startedAt ?: run.createdAt) in window
            // Under a subagent, work counts as asked for when the main agent did, before the round began.
            fun workingHere(run: SubagentRunEntity) = run.status in LIVE &&
                (if (process is OrbitProcess.Round) window.last == Long.MAX_VALUE else askedHere(run))
            val sent = messages.filter { it.sender == "ai" }.map(cache::sent)
            val calls = sent.flatMapTo(HashSet()) { it.calls }
            val reached = sent.flatMapTo(LinkedHashSet()) { it.reached }
            val byChat = runs.associateBy { it.childChatId }
            val owned = LinkedHashMap<String, SubagentRunEntity>()
            runs.filter { it.parentToolCallId in calls || (process is OrbitProcess.Round && it.createdAt in window) }
                .forEach { owned[it.childChatId] = it }
            reached.filterNot { it in owned }.forEach { chat ->
                (byChat[chat] ?: dao.getSummaryByChildChatId(chat)?.takeIf(::isWorker))?.let { owned[chat] = it }
            }
            collaboration.chatsWorkingSince(parentChatId, window).filterNot { it in owned }.forEach { chat ->
                (byChat[chat] ?: dao.getSummaryByChildChatId(chat)?.takeIf(::isWorker))?.let { owned[chat] = it }
            }
            if (owned.isEmpty()) return@withContext emptyList()
            // What they started belongs here when it was started during the turn or asked for in it.
            val nested = descendants(dao, owned.values.toList(), owned.keys.toHashSet())
                .filter { it.createdAt in window || askedHere(it) }
            (owned.values + nested).sortedBy { it.createdAt }
                .map { run -> cache.record(manager, run).copy(workingHere = workingHere(run)) }
        }

    /**
     * The chat of the agent [call] set to work again, which may sit deeper in the tree: a follow-up
     * always does, a message only when it found the agent done.
     */
    internal fun wokenBy(call: PersistedToolExecution): String? {
        val woke = call.success && (call.toolName == "followup_task" ||
            (call.toolName == "send_message" && startedDelivery.containsMatchIn(call.resultText)))
        return if (woke) collaborationCallAgentId(call.resultText) else null
    }

    private val startedDelivery = Regex("\"delivery\"\\s*:\\s*\"started\"")

    /**
     * The time a chat turn holds: from its first row until the next listed turn began, the way the
     * activity list bounds it. Without one known, until the user next wrote; quiet automatic turns
     * (a notice Orbit let pass) are not listed there and do not end it here either. Null for other
     * work, which owns its whole chat.
     */
    private suspend fun turnWindow(
        messageDao: com.ai.assistance.operit.data.dao.MessageDao,
        process: OrbitProcess,
        messages: List<ChatMessage>,
    ): LongRange? {
        val (chatId, from, last) = when (process) {
            // A live turn's rows include what the user added while it ran, so look past the last of them.
            is OrbitProcess.LiveTurn -> Triple(
                process.chatId, process.since, maxOf(process.since, process.time, messages.maxOfOrNull { it.timestamp } ?: Long.MIN_VALUE),
            )
            is OrbitProcess.ChatTurn -> Triple(
                process.chatId, process.timestamps.minOrNull() ?: process.time, process.timestamps.maxOrNull() ?: process.time,
            )
            is OrbitProcess.Round -> return process.since..(process.until?.minus(1) ?: Long.MAX_VALUE)
            else -> return null
        }
        val next = (process as? OrbitProcess.ChatTurn)?.nextTurnAt ?: messageDao.getNextTypedUserTimestamp(chatId, last)
        val until = next?.minus(1) ?: Long.MAX_VALUE
        return from..until
    }

    /** The chat a run's tree began in: a talk chat or a background run's chat. The tree is shallow. */
    private suspend fun topChat(dao: com.ai.assistance.operit.data.dao.SubagentRunDao, run: SubagentRunEntity): String {
        var top = run
        repeat(MAX_DEPTH) {
            top = dao.getSummaryByChildChatId(top.parentChatId)?.takeIf(::isWorker) ?: return top.parentChatId
        }
        return top.parentChatId
    }

    /**
     * The latest state of [records], for a record page that is still running. An agent still
     * working can start agents of its own meanwhile; those join the list.
     */
    suspend fun refresh(context: Context, records: List<OrbitSubagentRecord>, cache: Cache): List<OrbitSubagentRecord> =
        withContext(Dispatchers.IO) {
            val dao = AppDatabase.getDatabase(context).subagentRunDao()
            val manager = ChatHistoryManager.getInstance(context)
            val updated = records.map { old ->
                dao.getSummaryById(old.run.id)?.let { cache.record(manager, it) } ?: old
            }
            val known = updated.mapTo(HashSet()) { it.run.childChatId }
            // Also look under a run that just ended, or one woken and finished again between two
            // reads (its run row changed): it may have started agents meanwhile.
            val working = updated.zip(records).filter { (now, old) -> now.running || old.running || now.run != old.run }
                .map { it.first }
            val added = descendants(dao, working.map { it.run }, known)
            if (added.isEmpty()) updated
            else (updated + added.map { cache.record(manager, it) }).sortedBy { it.run.createdAt }
        }

    /** The agents [roots] started, and the ones those started, skipping chats in [known]. */
    private suspend fun descendants(
        dao: com.ai.assistance.operit.data.dao.SubagentRunDao,
        roots: List<SubagentRunEntity>,
        known: MutableSet<String> = roots.mapTo(HashSet()) { it.childChatId },
    ): List<SubagentRunEntity> {
        val found = mutableListOf<SubagentRunEntity>()
        var parents = roots.map { it.childChatId }
        var depth = 0
        while (parents.isNotEmpty() && depth++ < MAX_DEPTH) {
            val next = parents.flatMap { parent ->
                dao.getSummariesByParentChatId(parent).filter { isWorker(it) && known.add(it.childChatId) }
            }
            found += next
            parents = next.map { it.childChatId }
        }
        return found
    }

    /** Page-local summaries survive polling and returning from a child's record. */
    class Cache {
        private data class Summary(
            val steps: List<OrbitSubagentStep> = emptyList(),
            val stepCount: Int = 0,
            val result: String = "",
            val task: String = "",
        ) {
            fun append(reply: ChatMessage): Summary {
                val called = OrbitSteps.of(reply.content, whole = false, count = SHOWN_STEPS)
                val said = OrbitSpeech.words(reply.content, "")
                return Summary(
                    (steps + called.steps).takeLast(SHOWN_STEPS),
                    stepCount + called.total,
                    if (said.isNotBlank()) line(said) else result,
                    task,
                )
            }
        }

        private data class Entry(
            val record: OrbitSubagentRecord,
            val beforeLastReply: Summary,
            /** The last reply's text, by its hash, and all that was summed up with it. */
            val lastReplyHash: Int,
            val withLastReply: Summary,
            val lastReplyTimestamp: Long?,
            val throughTimestamp: Long,
        )

        private val entries = mutableMapOf<String, Entry>()

        /** A reply's calls, by their IDs, and the chats of the agents they set to work again. */
        internal class Sent(val hash: Int, val calls: List<String>, val reached: List<String>)

        private val sent = HashMap<Long, Sent>()

        /** What [reply] says of agents; one read again unchanged is not taken apart again. */
        internal fun sent(reply: ChatMessage): Sent {
            val hash = reply.content.hashCode()
            return sent[reply.timestamp]?.takeIf { it.hash == hash } ?: parsePersistedToolExecutions(reply.content).values.let { calls ->
                Sent(hash, calls.mapNotNull { it.callId?.takeIf(String::isNotBlank) }, calls.mapNotNull(::wokenBy))
            }.also { sent[reply.timestamp] = it }
        }

        suspend fun record(manager: ChatHistoryManager, run: SubagentRunEntity): OrbitSubagentRecord {
            val old = entries[run.id]
            if (old != null && !old.record.running && old.record.run == run) return old.record
            // Streaming rewrites the last assistant row in place. Rebuild that row from its
            // preceding summary, so updated tool results neither disappear nor count twice.
            var summary = old?.beforeLastReply ?: Summary()
            var beforeLastReply = summary
            var lastReplyHash = 0
            var lastReplyTimestamp = old?.lastReplyTimestamp
            var after = lastReplyTimestamp?.minus(1L) ?: old?.throughTimestamp ?: Long.MIN_VALUE
            while (true) {
                val messages = manager.loadChatMessagesAscAfter(
                    run.childChatId, after, MESSAGE_BATCH_SIZE, throwOnError = true,
                )
                for (reply in messages) {
                    // The first message is the task it was handed.
                    if (reply.sender == "user" && summary.task.isEmpty()) {
                        summary = summary.copy(task = line(payload(reply.content)).ifBlank { "…" })
                        beforeLastReply = beforeLastReply.copy(task = summary.task)
                        continue
                    }
                    if (reply.sender != "ai") continue
                    beforeLastReply = summary
                    lastReplyHash = reply.content.hashCode()
                    // Read again every few seconds while the agent works, mostly to find nothing new.
                    summary = old?.takeIf { it.lastReplyTimestamp == reply.timestamp && it.lastReplyHash == lastReplyHash }
                        ?.withLastReply ?: summary.append(reply)
                    lastReplyTimestamp = reply.timestamp
                }
                if (messages.isNotEmpty()) after = messages.last().timestamp
                if (messages.size < MESSAGE_BATCH_SIZE) break
            }
            val record = OrbitSubagentRecord(run, pathOf(run), summary.steps, summary.stepCount, summary.result,
                task = summary.task)
            entries[run.id] = Entry(record, beforeLastReply, lastReplyHash, summary, lastReplyTimestamp, after)
            return record
        }
    }

    /**
     * Every tool a piece of work called, oldest first, as lines a person can read; the background
     * run's own "save the result" call is left out, its result is shown on its own.
     * [cache] keeps each message's steps, so a record read again while it runs parses only what changed.
     */
    suspend fun workSteps(messages: List<ChatMessage>, cache: StepCache = StepCache()): List<OrbitSubagentStep> =
        withContext(Dispatchers.Default) {
            val seen = HashSet<String>()
            val steps = messages.withIndex().filter { it.value.sender == "ai" }.flatMap { (index, message) ->
                val key = "${message.timestamp}:$index"
                seen += key
                val hash = message.content.hashCode()
                cache.byMessage[key]?.takeIf { it.first == hash }?.second
                    ?: OrbitSteps.of(message.content, whole = true).steps
                        .filter { it.tool.substringAfterLast(':') != com.ai.assistance.operit.features.orbit.OrbitTaskRunner.FINISH }
                        .also { cache.byMessage[key] = hash to it }
            }
            cache.byMessage.keys.retainAll(seen)
            steps
        }

    /** Each message's steps by its place in the record, with the hash of the text they came from. */
    class StepCache { internal val byMessage = HashMap<String, Pair<Int, List<OrbitSubagentStep>>>() }

    private fun isWorker(run: SubagentRunEntity) = run.externalOwnerType in OWNERS &&
        run.agentProfileId != com.ai.assistance.operit.core.agent.AgentProfileRepository.PERMISSION_REVIEWER_ID

    /**
     * Where a subagent still working was started from: the top chat of its tree and when the main
     * agent asked for the work it is doing (see CollaborationAgent.workSince). Each live agent counts
     * on its own, since a follow-up can set any agent of the tree going from a later turn.
     */
    data class LiveOwner(
        val chatId: String,
        val startedAt: Long,
        /** The agent itself, so one no listed work owns can still be shown and opened. */
        val agent: OrbitProcess.Subagent? = null,
    )

    /**
     * Every subagent still working, traced up to the chat its tree began in (a talk chat or a
     * background run's chat), so work whose own answer is done still counts as going on.
     */
    suspend fun liveOwners(context: Context): List<LiveOwner> = withContext(Dispatchers.IO) {
        val dao = AppDatabase.getDatabase(context).subagentRunDao()
        val live = dao.getSummariesByStatuses(LIVE.toList()).filter(::isWorker)
        if (live.isEmpty()) return@withContext emptyList()
        val collaboration = com.ai.assistance.operit.core.agent.collaboration.CollaborationCoordinator.getInstance(context)
        live.map { run ->
            val since = collaboration.workSince(run.childChatId) ?: run.startedAt ?: run.createdAt
            LiveOwner(topChat(dao, run), since, OrbitProcess.Subagent(run.childChatId, pathOf(run), nameOf(run), since, running = true))
        }.distinct()
    }

    /** Its place in the tree, like /root/browse_github, or the run's title for a v1 task. */
    fun pathOf(run: SubagentRunEntity): String = pathOf(run.externalOwnerId, run.title)

    private fun pathOf(ownerId: String?, title: String): String =
        ownerId?.takeIf { it.startsWith("/") } ?: title.removePrefix("v2 ").trim()

    fun nameOf(run: SubagentRunEntity): String = pathOf(run).substringAfterLast('/').ifBlank { run.title }

    /** Its name as a list title: "read_issue" reads "Read issue"; a v1 task's title stays as written. */
    fun titleOf(run: SubagentRunEntity): String = titleOf(run.externalOwnerType, run.externalOwnerId, run.title)

    /** The same for a row of the agents page; a background run goes by its task's title. */
    fun titleOf(row: OrbitAgentRow): String =
        if (row.taskId.isNotEmpty()) OrbitWork.listLine(row.title) else titleOf(row.ownerType, row.ownerId, row.title)

    private fun titleOf(ownerType: String?, ownerId: String?, title: String): String {
        if (ownerType == null && !title.startsWith("v2 /root/")) return title
        return titleOfPath(pathOf(ownerId, title)).ifBlank { title }
    }

    /** The agent at [path] as a title: /root/read_issue reads "Read issue". */
    fun titleOfPath(path: String): String = path.substringAfterLast('/').let { name ->
        name.replace('_', ' ').trim().replaceFirstChar { it.uppercaseChar() }.ifEmpty { name }
    }

    /** The whole record of a row of the agents page. */
    fun processOf(row: OrbitAgentRow): OrbitProcess = titleOf(row).let { title ->
        if (row.taskId.isNotEmpty()) OrbitProcess.TaskRun(row.id, row.generation, row.taskId, title, row.createdAt, row.live)
        else OrbitProcess.Subagent(row.chatId, pathOf(row.ownerId, row.title), title, row.createdAt, row.live)
    }

    /** Where a row of the agents page came from, in words: the background task or the chat its tree began in. */
    fun sourceOf(context: Context, orbit: OrbitProfile, row: OrbitAgentRow): String {
        val place = placeOf(context, orbit, row)
        return when {
            // A background run goes by its task's title already.
            row.taskId.isNotEmpty() || (row.fromTask && place.isBlank()) -> context.getString(R.string.orbit_agents_background_task)
            row.fromTask -> context.getString(R.string.orbit_agents_from_task, place)
            place.isBlank() -> ""
            else -> context.getString(R.string.orbit_dev_chats_from, place)
        }
    }

    /** The name of the background task or the chat a row's tree began in. */
    private fun placeOf(context: Context, orbit: OrbitProfile, row: OrbitAgentRow): String =
        if (row.topChatId == orbit.chatId) context.getString(R.string.orbit_chats_main)
        else orbit.sideChats.firstOrNull { it.chatId == row.topChatId }?.title ?: OrbitWork.listLine(row.topTitle.orEmpty())

    /** Which agents the list page shows. */
    enum class Kind(internal val background: Boolean? = null) {
        ALL,
        WORKING,
        /** Ended without getting there: failed, stopped, asked the user, or nobody knows. */
        UNFINISHED,
        /** What background tasks did. */
        TASKS(true),
        /** Those sent from Orbit's chats. */
        CHATS(false);

        internal fun has(row: OrbitAgentRow): Boolean = when (this) {
            WORKING -> row.live
            UNFINISHED -> !row.live && row.status != SubagentRunStatus.COMPLETED.name
            else -> true
        }
    }

    /** What the list page is narrowed to: a kind, and words in the name of an agent, its background task or its chat. */
    data class Filter(val kind: Kind = Kind.ALL, val words: String = "")

    /** The first [limit] agents [filter] leaves, and how many it leaves in all and still working. */
    data class AgentList(val rows: List<OrbitAgentRow>, val total: Int, val live: Int, val limit: Int, val filter: Filter)

    /**
     * Every run of [orbit]'s background tasks that worked on its own, and every agent sent from those
     * runs and from Orbit's chats, those agents' own included, as far as [filter] leaves them: working
     * ones first, then the latest to end. Read again when a run changes, at most once a second: every
     * tool call of any agent changes one.
     */
    fun observeList(context: Context, orbit: OrbitProfile, limit: Int, filter: Filter): Flow<AgentList> = flow {
        val dao = AppDatabase.getDatabase(context).subagentRunDao()
        val (kind, words) = filter
        // Most likely the user is still typing.
        if (words.isNotEmpty()) delay(200)
        changes(context).collect {
            val skipped = leftBehind(context, orbit)
            suspend fun first(count: Int) = dao.getAgentRows(orbit.talkChatIds, orbit.id, skipped, OWNER, REVIEWER,
                kind.background, count, liveOnly = kind == Kind.WORKING)
            if (words.isEmpty() && kind != Kind.WORKING && kind != Kind.UNFINISHED) {
                for (last in listOf(false, true)) {
                    val rows = first(limit)
                    val live = rows.count { it.live }
                    // A page that is not full has them all.
                    val counts = if (rows.size < limit) SubagentRunCounts(rows.size, live)
                        else dao.countAgentRows(orbit.talkChatIds, orbit.id, skipped, OWNER, REVIEWER, kind.background)
                    // One began or ended between the two reads, so they do not belong together: read once more.
                    // Should that happen again, the counts follow what the page shows, till the change itself has
                    // the list read anew in a second.
                    if (!last && (minOf(counts.live, limit) != live || counts.total < rows.size)) continue
                    // The working ones come first: with an ended one on the page, it has them all.
                    emit(AgentList(rows, maxOf(counts.total, rows.size), if (live < rows.size) live else maxOf(counts.live, live), limit, filter))
                    break
                }
                delay(1_000)
            } else {
                // Names are worded here, so they are searched by looking at every row.
                val found = matching(context, orbit, first(Int.MAX_VALUE), filter)
                emit(AgentList(found.take(limit), found.size, found.count { it.live }, limit, filter))
                delay(2_000)
            }
        }
    }.flowOn(Dispatchers.IO)

    internal fun matching(context: Context, orbit: OrbitProfile, rows: List<OrbitAgentRow>, filter: Filter): List<OrbitAgentRow> {
        // The runs of one task share their name, and the agents of one tree the name of where it began.
        val names = HashMap<String, Boolean>()
        val places = HashMap<String, Boolean>()
        fun String.hit() = contains(filter.words, ignoreCase = true)
        return rows.filter { row ->
            filter.kind.has(row) && (filter.words.isEmpty() ||
                names.getOrPut(row.taskId.ifEmpty { row.id }) { titleOf(row).hit() } ||
                // A background run's own name is its task's.
                (row.taskId.isEmpty() && places.getOrPut(row.topChatId) { placeOf(context, orbit, row).hit() }))
        }
    }

    private const val OWNER = com.ai.assistance.operit.core.agent.collaboration.CollaborationCoordinator.OWNER_TYPE
    private const val REVIEWER = com.ai.assistance.operit.core.agent.AgentProfileRepository.PERMISSION_REVIEWER_ID

    /** Once at first, then whenever an agent, a background run or one of the tables [also] may have changed. */
    fun changes(context: Context, vararg also: String): Flow<Set<String>> = AppDatabase.getDatabase(context).invalidationTracker
        .createFlow("subagent_runs", "orbit_runs", "orbit_task_chats", "orbit_tasks", *also).conflate()

    /** The chats of background runs an Orbit used before [orbit] left behind, as the queries take them. */
    private suspend fun leftBehind(context: Context, orbit: OrbitProfile): String {
        val owners = OrbitPreferences.getInstance(context).current().chatOwners
        return AppDatabase.getDatabase(context).subagentRunDao().getTaskRunChatIds()
            .filter { chat -> owners[chat]?.let { it != orbit.id } == true }.joinToString(",")
    }

    /**
     * The first [limit] agents of the list page, background runs left out, and the latest [reviewLimit]
     * automatic permission reviews of what Orbit's chats, those runs and those agents did.
     */
    suspend fun agentsAndReviews(context: Context, orbit: OrbitProfile, limit: Int, reviewLimit: Int):
        Pair<List<OrbitAgentRow>, List<OrbitAgentRow>> = withContext(Dispatchers.IO) {
        val dao = AppDatabase.getDatabase(context).subagentRunDao()
        val skipped = leftBehind(context, orbit)
        dao.getAgentRows(orbit.talkChatIds, orbit.id, skipped, OWNER, REVIEWER, null, limit, runs = false) to
            dao.getReviewRows(orbit.talkChatIds, skipped, OWNER, REVIEWER, reviewLimit)
    }

    /** Who sent an agent, for its record. */
    data class Origin(
        /** The chat its tree began in: one of Orbit's chats, or a background run's own. */
        val topChatId: String,
        /** The background run its tree began in; null when a chat sent it, or that run is no longer kept. */
        val run: OrbitProcess.TaskRun?,
        /** The name of the background task its tree began in, its run kept or not; null when a chat sent it. */
        val taskTitle: String?,
        /** The tool call that sent the first agent of the tree, and when: they find the chat's turn. */
        val callId: String?,
        val sentAt: Long,
        /** The agents between the start of the tree and this one, first to last. */
        val through: List<OrbitProcess.Subagent>,
    )

    /** Follows [agent] up its tree to the chat or background run that set it going. */
    suspend fun originOf(context: Context, agent: SubagentRunEntity): Origin = withContext(Dispatchers.IO) {
        val database = AppDatabase.getDatabase(context)
        val dao = database.subagentRunDao()
        val through = ArrayDeque<OrbitProcess.Subagent>()
        var top = agent
        while (through.size < MAX_DEPTH) {
            top = dao.getSummaryByChildChatId(top.parentChatId)?.takeIf(::isWorker) ?: break
            through.addFirst(OrbitProcess.Subagent(top.childChatId, pathOf(top), titleOf(top), top.createdAt, top.status in LIVE))
        }
        val chatId = top.parentChatId
        val tasks = database.orbitTaskDao()
        val binding = tasks.binding(chatId)
        val run = binding?.let { tasks.run(it.runId) }
        val taskTitle = if (binding == null) null else
            OrbitWork.listLine(run?.let { tasks.task(it.taskId) }?.title ?: database.chatDao().getChatById(chatId)?.title.orEmpty())
        Origin(
            chatId,
            run?.let {
                OrbitProcess.TaskRun(it.id, binding.generation, it.taskId, taskTitle.orEmpty(), it.startedAt,
                    it.state == "RUNNING" && it.generation == binding.generation)
            },
            taskTitle, top.parentToolCallId, top.createdAt, through,
        )
    }

    /** One line for each agent of the list page, read when its row shows and kept until its run changes. */
    class Lines {
        private val known = java.util.concurrent.ConcurrentHashMap<String, Pair<OrbitAgentRow, String>>()
        // A fast scroll must not read a screenful of long records at once.
        private val reads = Semaphore(2)

        /** The last line read for [row], maybe from before it changed. */
        fun known(row: OrbitAgentRow): String? = known[row.id]?.second

        /**
         * Why it failed, else what it last said (what a background run found), else the task it was
         * handed; empty when there are no words.
         */
        suspend fun of(context: Context, row: OrbitAgentRow): String {
            // One still working says new things without its row changing.
            known[row.id]?.let { (then, line) -> if (then == row && !row.live) return line }
            val line = reads.withPermit {
                withContext(Dispatchers.IO) { read(context, row) }
            }
            // No words may also mean the read failed, so that is not kept.
            if (line.isNotEmpty()) known[row.id] = row to line
            return line
        }

        private suspend fun read(context: Context, row: OrbitAgentRow): String {
            val manager = ChatHistoryManager.getInstance(context)
            val database = AppDatabase.getDatabase(context)
            if (row.taskId.isNotEmpty()) {
                // Its first message is the app's own prompt, no words of the task's.
                if (row.live) return lastWords(manager, row.chatId)
                val run = database.orbitTaskDao().run(row.id) ?: return ""
                return sequenceOf(com.ai.assistance.operit.features.orbit.OrbitWatchLegacyErrors.shown(context, run.error),
                    run.observation, run.decision).map(::oneLine).firstOrNull { it.isNotEmpty() }.orEmpty()
            }
            if (row.status == SubagentRunStatus.FAILED.name) {
                oneLine(database.subagentRunDao().getSummaryById(row.id)?.error.orEmpty()).let { if (it.isNotEmpty()) return it }
            }
            lastWords(manager, row.chatId).let { if (it.isNotEmpty()) return it }
            val task = manager.loadChatMessagesAscAfter(row.chatId, Long.MIN_VALUE, 1).firstOrNull()
            return if (task?.sender == "user") oneLine(payload(task.content)) else ""
        }

        /** Its last message nearly always has words; each may hold a long record, so one at a time. */
        private suspend fun lastWords(manager: ChatHistoryManager, chatId: String): String {
            var before: Long? = null
            for (i in 0 until LAST_MESSAGES) {
                val message = manager.loadChatMessagesDesc(chatId, 1, before).firstOrNull() ?: break
                before = message.timestamp
                if (message.sender != "ai") continue
                oneLine(OrbitSpeech.words(message.content, "", remember = false)).let { if (it.isNotEmpty()) return it }
            }
            return ""
        }

        private companion object {
            const val LAST_MESSAGES = 3
        }
    }

    /** Every subagent working under [chatIds], their own subagents included, newest first. */
    suspend fun underChats(context: Context, chatIds: List<String>): List<SubagentRunEntity> =
        withContext(Dispatchers.IO) {
            val dao = AppDatabase.getDatabase(context).subagentRunDao()
            val seen = chatIds.toHashSet()
            val found = mutableListOf<SubagentRunEntity>()
            var parents = chatIds.distinct()
            var depth = 0
            while (parents.isNotEmpty() && depth++ < MAX_DEPTH) {
                parents = parents.flatMap { parent ->
                    dao.getSummariesByParentChatId(parent).filter { isWorker(it) && seen.add(it.childChatId) }
                }.also { found += it }.map { it.childChatId }
            }
            found.sortedByDescending { it.createdAt }
        }

    private const val MAX_DEPTH = 6

    /** The start of a text as one line of plain words, longer than a wide row shows. */
    internal fun oneLine(text: String): String =
        OrbitWork.plainText(text.take(LINE_SOURCE)).replace(spaces, " ").trim().take(ROW_LENGTH)

    private const val ROW_LENGTH = 200
    private val spaces = Regex("\\s+")

    /** The words of an agent message (a task handed over) without its envelope. */
    fun payload(content: String): String =
        collaborationDisplayMessages(content, "").joinToString("\n\n") { it.body }.takeIf { it != content }
            ?: envelope.find(content)?.let { content.substring(it.range.last + 1) } ?: content

    /** The first line of [text] with words in it, short enough for a row. */
    internal fun line(text: String): String =
        // Only the start of a long text can make the line; the rest is not cleaned up for nothing.
        OrbitWork.listLine(text.take(LINE_SOURCE)).let { if (it.length > LINE_LENGTH) it.take(LINE_LENGTH).trimEnd() + "…" else it }

    private const val LINE_SOURCE = 2_000
}

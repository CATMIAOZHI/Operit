package com.ai.assistance.operit.ui.features.orbit

import android.content.Context
import com.ai.assistance.operit.data.model.ChatMessage
import com.ai.assistance.operit.data.repository.ChatHistoryManager
import com.ai.assistance.operit.services.core.TranscriptStructure
import com.ai.assistance.operit.services.core.isAgentInputCard
import com.ai.assistance.operit.ui.features.chat.components.OrbitSpeech
import java.util.UUID
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * Where a row of Orbit's activity list leads: the record of one piece of work, read only.
 * A chat turn shows the user's message and every step Orbit took to answer it; a background run
 * shows the hidden chat it ran in.
 */
internal sealed interface OrbitProcess {
    val title: String
    val time: Long

    data class ChatTurn(
        val chatId: String,
        val timestamps: List<Long>,
        override val title: String,
        override val time: Long,
        /**
         * Where the next listed turn of the chat begins, which ends the time this turn owns (as on
         * the activity list, quiet automatic turns are not listed and do not end it). Null when
         * it is the latest or unknown.
         */
        val nextTurnAt: Long? = null,
    ) : OrbitProcess

    data class TaskRun(
        val runId: String,
        val generation: Long,
        val taskId: String,
        override val title: String,
        override val time: Long,
        /** Still working when opened; the record then keeps itself up to date. */
        val running: Boolean = false,
    ) : OrbitProcess {
        /** The hidden chat the run worked in; see OrbitTaskRunner. */
        val chatId: String get() =
            "orbit-task-" + UUID.nameUUIDFromBytes("$runId:$generation".toByteArray())
    }

    /** One memory extraction run: the hidden chat in which a helper read Orbit's talk and took notes. */
    data class Learning(
        val chatId: String,
        override val title: String,
        override val time: Long,
        val spaceId: String,
        val logId: String,
        /** Still sorting when opened; the record then keeps itself up to date. */
        val running: Boolean = false,
    ) : OrbitProcess

    /** A subagent's own chat: the task it was given and every step it took. */
    data class Subagent(
        val chatId: String,
        /** Its place in the tree, like /root/browse_github. */
        val path: String,
        override val title: String,
        override val time: Long,
        /** Still working when opened; the record then keeps itself up to date. */
        val running: Boolean = false,
    ) : OrbitProcess

    /** One round of a subagent given work more than once: from what it was told to its answer (see [OrbitRounds]). */
    data class Round(
        val chatId: String,
        /** The time of its first row. */
        val since: Long,
        /** Where the next round begins; null for the latest one when it was opened. */
        val until: Long?,
        override val title: String,
        override val time: Long,
        /** Still working when opened; the record then keeps itself up to date. */
        val running: Boolean = false,
        /** The times of its rows; null until [OrbitRounds.now] looked them up. */
        val timestamps: List<Long>? = null,
    ) : OrbitProcess

    /** A reply Orbit is working on right now in one of its chats: every row from [since] on. */
    data class LiveTurn(
        val chatId: String,
        val since: Long,
        override val title: String,
        override val time: Long,
    ) : OrbitProcess
}

/** One chat turn in which Orbit did work (thought or used tools) before it answered. */
internal data class OrbitChatTurn(
    val process: OrbitProcess.ChatTurn,
    /** What Orbit finally said, first line; empty when it said nothing. */
    val reply: String,
    /** Orbit called a tool in this turn; a turn of talk alone is listed together with its neighbours. */
    val usedTools: Boolean = false,
)

/**
 * Chat turns with work behind them; [failed] when some chat could not be read. [coveredFrom] is
 * set when some chat has older turns than were read: the newest time from which every chat is
 * complete, so a list mixing chats and runs never shows a gap above it.
 */
internal data class OrbitChatTurns(
    val turns: List<OrbitChatTurn>,
    val failed: Boolean,
    val coveredFrom: Long? = null,
)

internal object OrbitWork {
    /** Turns read from each chat at first; the activity list asks for more a page at a time. */
    const val TURNS_PER_CHAT = 60
    /** How far back from the end of a chat the turn going on now is looked for. */
    private const val LIVE_ROWS = 300
    private const val TITLE_LENGTH = 60
    /** Parts of one split reply are saved a few milliseconds apart at most. */
    private const val BREAK_GAP_MS = 100L
    /** The context the app adds to a user message; anything else the user typed stays. */
    private val contextMarkup = listOf(
        com.ai.assistance.operit.util.ChatMarkupRegex.replyToTag,
        com.ai.assistance.operit.util.ChatMarkupRegex.attachmentTag,
        com.ai.assistance.operit.util.ChatMarkupRegex.attachmentSelfClosingTag,
        com.ai.assistance.operit.util.ChatMarkupRegex.workspaceAttachmentTag,
        com.ai.assistance.operit.util.ChatMarkupRegex.memoryTag,
        com.ai.assistance.operit.util.ChatMarkupRegex.proxySenderTag,
    )
    private val attachmentMarkup = listOf(
        com.ai.assistance.operit.util.ChatMarkupRegex.attachmentTag,
        com.ai.assistance.operit.util.ChatMarkupRegex.attachmentSelfClosingTag,
        com.ai.assistance.operit.util.ChatMarkupRegex.workspaceAttachmentTag,
    )
    // Neither a label nor an address runs into the next link (an address may hold one pair of
    // brackets), so a line of unclosed links is passed over once.
    private val markdownImageOrLink = Regex("!?\\[([^\\[\\]]*)]\\((?:[^\\s()\\[\\]]|\\([^\\s()\\[\\]]*\\))*\\)")
    private val markdownCode = Regex("`([^`\\n]+)`")
    private val codeHolder = Regex("\uE000(\\d+)\uE001")
    private val markdownMarks = Regex("(\\*\\*|~~|`+)")
    // __bold__, *italic* and _italic_, matched as the feed matches them, so "2 * 3 * 4",
    // snake_case and foo__bar keep theirs.
    private val markdownUnderscoreBold = Regex("(?<![\\p{L}\\p{N}_])__(?!\\s)(.{1,400}?)(?<!\\s)__(?![\\p{L}\\p{N}_])")
    private val markdownItalic = Regex("(?<![*\\w])\\*(?![\\s*])([^*\\n]+?)(?<!\\s)\\*(?!\\*)")
    private val markdownUnderscoreItalic = Regex("(?<![\\p{L}\\p{N}_])_(?![\\s_])([^_\\n]{1,400}?)(?<!\\s)_(?![\\p{L}\\p{N}_])")
    private val markdownLineStart = Regex("^\\s*+(#{1,6}\\s+|>\\s*|[-*+]\\s+|\\d+[.)]\\s+)")

    /**
     * The newest turns with work behind them in Orbit's chats, newest first: replies in which Orbit
     * called tools, and turns it answered in several steps. A plain answer is already all there is
     * to see in the chat.
     */
    suspend fun chatTurns(context: Context, chatIds: List<String>, perChat: Int = TURNS_PER_CHAT): OrbitChatTurns {
        val manager = ChatHistoryManager.getInstance(context)
        val attachmentOnly = context.getString(com.ai.assistance.operit.R.string.orbit_user_sent_attachment)
        val reactionTitle = context.getString(com.ai.assistance.operit.R.string.orbit_work_reaction_title)
        val scheduledTitle = context.getString(com.ai.assistance.operit.R.string.orbit_work_scheduled_title)
        val cardOnly = context.getString(com.ai.assistance.operit.R.string.orbit_sent_card)
        // Chats with a reply being written right now; that reply has no complete record yet.
        val streaming = streamingChats(context)
        // Read before the chats are gone through: a change made meanwhile moves it past what is kept.
        val writes = manager.messageWriteCount()
        var failed = false
        val ids = chatIds.distinct()
        // Only the chats asked for now stay cached: an Orbit deleted or switched away is dropped.
        turnsCache.keys.retainAll(ids.toSet())
        var coveredFrom: Long? = null
        val turns = ids.flatMap { chatId ->
            try {
                val writingNow = chatId in streaming
                // While no message or variant was saved anywhere since the last read, every chat
                // gives the same turns; the activity list reads every 15 seconds, and a long chat is
                // costly to go through. Any saved change reads them all again, as before.
                val stamp = listOf(writes, writingNow, perChat, attachmentOnly, reactionTitle, scheduledTitle, cardOnly)
                    .joinToString("\u0000")
                val read = turnsCache[chatId]?.takeIf { it.first == stamp }?.second
                    ?: turnsOf(manager, chatId, attachmentOnly, reactionTitle, scheduledTitle, cardOnly, writingNow, perChat)
                        .also { turnsCache[chatId] = stamp to it }
                read.coveredFrom?.let { from -> coveredFrom = maxOf(coveredFrom ?: from, from) }
                read.turns
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                com.ai.assistance.operit.util.AppLogger.w("OrbitWork", "Could not read turns of a chat: ${e.message}")
                failed = true
                emptyList()
            }
        }.sortedByDescending { it.process.time }
        return OrbitChatTurns(turns, failed, coveredFrom)
    }

    /** One chat's newest turns; [coveredFrom] is the oldest of them when older ones were left out. */
    private class ChatRead(val turns: List<OrbitChatTurn>, val coveredFrom: Long?)

    /** Each chat's turns from its last read, with the change stamp they were read at. */
    private val turnsCache = java.util.concurrent.ConcurrentHashMap<String, Pair<String, ChatRead>>()

    /** Chats in which a reply is being written right now. */
    fun streamingChats(context: Context): Set<String> =
        com.ai.assistance.operit.api.chat.ChatRuntimeHolder.getInstance(context).streamingChatIdsNow()

    /**
     * What Orbit is answering right now in [chatIds], one entry per chat with a reply being
     * written: the message or hidden notice that started it, and where its rows begin.
     */
    suspend fun liveTurns(context: Context, chatIds: Collection<String>): List<OrbitProcess.LiveTurn> {
        val streaming = streamingChats(context)
        liveCache.keys.retainAll(streaming)
        val live = chatIds.distinct().filter { it in streaming }
        if (live.isEmpty()) return emptyList()
        val manager = ChatHistoryManager.getInstance(context)
        val attachmentOnly = context.getString(com.ai.assistance.operit.R.string.orbit_user_sent_attachment)
        val reactionTitle = context.getString(com.ai.assistance.operit.R.string.orbit_work_reaction_title)
        val scheduledTitle = context.getString(com.ai.assistance.operit.R.string.orbit_work_scheduled_title)
        val working = context.getString(com.ai.assistance.operit.R.string.orbit_profile_running_untitled)
        return live.mapNotNull { chatId ->
            try {
                liveTurnOf(manager, chatId, attachmentOnly, reactionTitle, scheduledTitle, working)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                com.ai.assistance.operit.util.AppLogger.w("OrbitWork", "Could not read the live turn of a chat: ${e.message}")
                null
            }
        }.sortedByDescending { it.time }
    }

    /** The live turn found per chat, by the send time of its steps; read again only for a new turn. */
    private val liveCache = java.util.concurrent.ConcurrentHashMap<String, Pair<Long, OrbitProcess.LiveTurn>>()

    private suspend fun liveTurnOf(
        manager: ChatHistoryManager,
        chatId: String,
        attachmentOnly: String,
        reactionTitle: String,
        scheduledTitle: String,
        working: String,
    ): OrbitProcess.LiveTurn? {
        // Only the end of the chat matters: the turn going on now is in its last rows.
        var rows = manager.loadRecentChatMessageProcessMetadata(chatId, LIVE_ROWS)
        if (rows.isEmpty()) return null
        // The same turn as last time: where it starts and what it is called have not changed.
        val current = rows.getOrNull(openStep(rows) ?: -1)?.sentAt ?: 0L
        if (current > 0) liveCache[chatId]?.takeIf { it.first == current }?.let { return it.second }
        // A very long turn may start before the window; then the whole chat is read once.
        if (rows.size >= LIVE_ROWS) {
            if (current > 0 && rows.first { it.sender == "ai" }.sentAt == current) {
                rows = manager.loadChatMessageProcessMetadata(chatId)
            }
        }
        // The steps of a turn share its send time, so the turn starts at the first reply row with
        // that time. No open step: the new turn has no reply row yet.
        val open = openStep(rows)
        val firstStep = open?.let { at ->
            val key = rows[at].sentAt
            if (key > 0) rows.indexOfFirst { it.sender == "ai" && it.sentAt == key } else at
        } ?: rows.size
        val started = startOf(manager, chatId, rows, firstStep, attachmentOnly, reactionTitle, scheduledTitle) ?: return null
        return OrbitProcess.LiveTurn(chatId, started.since, started.title.ifBlank { working }, started.at)
            // Kept even before the first reply row (time 0): an answer written between two reads
            // still finds this turn here.
            .also { liveCache[chatId] = current to it }
    }

    /** Where a turn's rows begin, and the message or hidden notice that started it with its time. */
    private class Started(val since: Long, val title: String, val at: Long)

    /** The start of the turn whose first reply row is at [firstStep] of [rows] (past their end when it has none yet). */
    private suspend fun startOf(
        manager: ChatHistoryManager,
        chatId: String,
        rows: List<com.ai.assistance.operit.data.model.ChatMessageProcessMetadata>,
        firstStep: Int,
        attachmentOnly: String,
        reactionTitle: String,
        scheduledTitle: String,
    ): Started? {
        var asked: Int? = null
        var hidden: Int? = null
        var i = firstStep - 1
        while (i >= 0 && rows[i].sender != "ai") {
            val row = rows[i]
            if (row.sender == "user" && asked == null &&
                row.displayMode == com.ai.assistance.operit.data.model.ChatMessageDisplayMode.NORMAL.name) asked = i
            if (row.sender == "user" && hidden == null &&
                row.displayMode == com.ai.assistance.operit.data.model.ChatMessageDisplayMode.HIDDEN_PLACEHOLDER.name) hidden = i
            if (asked != null && hidden != null) break
            i--
        }
        // The nearest of the two started the turn, as in [turnsOf].
        val start = listOfNotNull(asked, hidden).maxOrNull()
        val since = rows[listOfNotNull(asked, hidden, firstStep.takeIf { it < rows.size }).minOrNull() ?: return null].timestamp
        val title = start?.let { at ->
            manager.loadChatMessagesByTimestamps(chatId, listOf(rows[at].timestamp)).firstOrNull()?.content?.let { content ->
                if (at == hidden) noticeTitle(content, reactionTitle, scheduledTitle) else userLine(content, attachmentOnly)
            }
        }.orEmpty()
        return Started(since, title, start?.let { rows[it].timestamp } ?: since)
    }

    /**
     * The turn of [chatId] in which Orbit made the tool call [callId] at [time], going on or ended;
     * null when the chat no longer holds it.
     */
    suspend fun turnWithCall(context: Context, chatId: String, callId: String, time: Long): OrbitProcess? = withContext(Dispatchers.Default) {
        liveTurns(context, listOf(chatId)).firstOrNull { time >= it.since }?.let { return@withContext it }
        val manager = ChatHistoryManager.getInstance(context)
        val rows = manager.loadChatMessageProcessMetadataBefore(chatId, time + 1, LIVE_ROWS)
        val step = rows.indexOfLast { it.sender == "ai" }.takeIf { it >= 0 } ?: return@withContext null
        val key = rows[step].sentAt
        val started = startOf(
            manager, chatId, rows, if (key > 0) rows.indexOfFirst { it.sender == "ai" && it.sentAt == key } else step,
            context.getString(com.ai.assistance.operit.R.string.orbit_user_sent_attachment),
            context.getString(com.ai.assistance.operit.R.string.orbit_work_reaction_title),
            context.getString(com.ai.assistance.operit.R.string.orbit_work_scheduled_title),
        ) ?: return@withContext null
        // Messages deleted since may leave another turn there. The call is nearly always in the last message
        // written before it, and each may hold long results, so a few are read at a time from there back.
        val made = rows.filter { it.sender == "ai" && it.timestamp >= started.since }.map { it.timestamp }.asReversed().chunked(3)
            .any { some -> manager.loadChatMessagesByTimestamps(chatId, some).any { callId in it.content } }
        if (!made) return@withContext null
        val turn = turnRows(manager.loadChatMessageProcessMetadataBetween(chatId, started.since, time + TURN_SPAN_MS))
        OrbitProcess.ChatTurn(chatId, turn.timestamps, started.title, started.at)
    }

    /** Longer than any turn goes on after a call. */
    private const val TURN_SPAN_MS = 24 * 60 * 60_000L

    /** The finished answer that ends a turn; its other steps stay open or are in-between steps. */
    private fun isFinalStep(row: com.ai.assistance.operit.data.model.ChatMessageProcessMetadata): Boolean =
        row.sender == "ai" && row.completedAt > 0L &&
            row.displayMode != com.ai.assistance.operit.data.model.ChatMessageDisplayMode.ASSISTANT_INTERMEDIATE.name

    /**
     * In a chat still writing, the reply row of the turn going on now: the last one if it is not
     * a finished answer (steps of a turn the user spoke into stay unfinished for good). A finished
     * answer at the very end is saved a moment before the chat stops writing, so it still counts,
     * found past the extra messages of a split answer. Null when the new turn has no reply yet.
     */
    private fun openStep(rows: List<com.ai.assistance.operit.data.model.ChatMessageProcessMetadata>): Int? {
        val lastAi = rows.indexOfLast { it.sender == "ai" }
        if (lastAi < 0) return null
        if (!isFinalStep(rows[lastAi])) return lastAi
        if (lastAi != rows.lastIndex) return null
        var at = lastAi
        while (at > 0 && rows[at - 1].sender == "ai" && rows[at].timestamp - rows[at - 1].timestamp in 1..BREAK_GAP_MS) at--
        return at
    }

    /** The rows of a live turn: from its start to its answer, the user's messages into it included. */
    private class LiveRows(val timestamps: List<Long>, val finished: Boolean)

    private suspend fun liveRows(manager: ChatHistoryManager, process: OrbitProcess.LiveTurn): LiveRows =
        turnRows(manager.loadChatMessageProcessMetadataFrom(process.chatId, process.since))

    /** [rows] start where a turn starts; the turn is cut where its answer ends or a later turn begins. */
    private fun turnRows(rows: List<com.ai.assistance.operit.data.model.ChatMessageProcessMetadata>): LiveRows {
        // The turn's steps share the send time of its first reply row; a reply row with another
        // time belongs to a later turn, and the record stops before it.
        val key = rows.firstOrNull { it.sender == "ai" }?.sentAt ?: 0L
        val kept = ArrayList<com.ai.assistance.operit.data.model.ChatMessageProcessMetadata>()
        var finished = false
        for ((i, row) in rows.withIndex()) {
            if (row.sender == "ai" && key > 0 && row.sentAt != key) { finished = true; break }
            kept += row
            if (isFinalStep(row)) {
                // An answer sent as several messages is saved as reply rows right after it.
                var previous = row.timestamp
                for (j in i + 1 until rows.size) {
                    val next = rows[j]
                    if (next.sender != "ai" || next.timestamp - previous !in 1..BREAK_GAP_MS) break
                    kept += next
                    previous = next.timestamp
                }
                finished = true
                break
            }
        }
        return LiveRows(kept.map { it.timestamp }, finished)
    }

    /** Whether a live turn has ended: its answer is written or a later turn has begun. */
    suspend fun liveTurnFinished(context: Context, process: OrbitProcess.LiveTurn): Boolean =
        liveRows(ChatHistoryManager.getInstance(context), process).finished

    /**
     * The chat turn a due task woke Orbit for, from its hidden notice to Orbit's answer: the first
     * notice named [title] saved in any of [chatIds] between [from] and [until]. A run that has
     * ended ([until] is its end) opens as a fixed record that never follows later talk; only a run
     * still going ([until] is [Long.MAX_VALUE]) keeps itself up to date. Null when no notice with
     * that name is there, so another task's turn is never shown in its place.
     */
    suspend fun wakeTurn(
        context: Context,
        chatIds: List<String>,
        title: String,
        from: Long,
        until: Long,
        notice: Pair<String, Long>? = null,
    ): OrbitProcess? {
        val manager = ChatHistoryManager.getInstance(context)
        val running = until == Long.MAX_VALUE
        // A little past the run's end, for answer rows saved as the run was being closed.
        val readUntil = if (running) Long.MAX_VALUE else until + END_SLACK_MS
        val name = title.trim()
        var found: Triple<String, Long, List<com.ai.assistance.operit.data.model.ChatMessageProcessMetadata>>? = null
        if (notice != null) {
            // The run saved which notice woke it, so the task's title (which can be edited) is not needed.
            val (chatId, at) = notice
            val rows = manager.loadChatMessageProcessMetadataBetween(chatId, at, readUntil)
            if (rows.none { it.timestamp == at }) return null
            found = Triple(chatId, at, rows)
        } else for (chatId in chatIds.filter { it.isNotBlank() }.distinct()) {
            val rows = manager.loadChatMessageProcessMetadataBetween(chatId, from, readUntil)
            val hidden = rows.filter { it.timestamp <= until && it.sender == "user" &&
                it.displayMode == com.ai.assistance.operit.data.model.ChatMessageDisplayMode.HIDDEN_PLACEHOLDER.name }
                .map { it.timestamp }
            if (hidden.isEmpty()) continue
            val notice = manager.loadChatMessagesByTimestamps(chatId, hidden)
                .firstOrNull { com.ai.assistance.operit.features.orbit.OrbitWake.titleOf(it.content)?.trim() == name }
                ?: continue
            if (found == null || notice.timestamp < found.second) found = Triple(chatId, notice.timestamp, rows)
        }
        val (chatId, at, rows) = found ?: return null
        // After an ended run only late rows of the answer it had begun count: what the user wrote
        // then, or a reply when the run had none of its own, is later talk.
        val window = rows.subList(rows.indexOfFirst { it.timestamp == at }, rows.size)
            .let { tail ->
                if (running) tail else {
                    val answered = tail.any { it.sender == "ai" && it.timestamp <= until }
                    tail.filter { it.timestamp <= until || (answered && it.sender == "ai") }
                }
            }
        val turn = turnRows(window)
        return if (running && !turn.finished) OrbitProcess.LiveTurn(chatId, at, title, at)
            else OrbitProcess.ChatTurn(chatId, turn.timestamps, title, at)
    }

    private const val END_SLACK_MS = 60_000L

    /** A hidden notice named for the list: "you reacted 👍", "scheduled: …" and the like. */
    internal fun noticeTitle(content: String, reactionTitle: String, scheduledTitle: String): String? =
        com.ai.assistance.operit.features.orbit.OrbitReactionNotice.emojiOf(content)?.let { reactionTitle.format(it) }
            // Before the scheduled ones: older notes from another chat carry their marker.
            ?: com.ai.assistance.operit.features.orbit.OrbitChatNotice.titleOf(content)
            ?: com.ai.assistance.operit.features.orbit.OrbitWake.titleOf(content)?.let { scheduledTitle.format(it) }
            ?: com.ai.assistance.operit.features.orbit.OrbitVaultNotice.titleOf(content)
            ?: com.ai.assistance.operit.features.orbit.OrbitTaskBlock.titleOf(content)
            ?: com.ai.assistance.operit.features.orbit.OrbitQuota.titleOf(content)
            ?: com.ai.assistance.operit.features.orbit.OrbitPermissionCards.titleOf(content)
            ?: com.ai.assistance.operit.features.orbit.OrbitApprovals.titleOf(content)
            ?: com.ai.assistance.operit.features.orbit.OrbitSubagentNotice.titleOf(content)
            ?: com.ai.assistance.operit.features.orbit.OrbitComponents.titleOf(content)
            ?: com.ai.assistance.operit.features.orbit.OrbitBrowserNotice.titleOf(content)

    /** One turn found in a chat: its key time, final reply and every row it is made of. */
    private class Found(val key: Long, val finalTimestamp: Long, val members: Set<Long>, val byMarkup: Boolean = false)

    private suspend fun turnsOf(
        manager: ChatHistoryManager,
        chatId: String,
        attachmentOnly: String,
        reactionTitle: String,
        scheduledTitle: String,
        cardOnly: String,
        writingNow: Boolean,
        perChat: Int,
    ): ChatRead {
        val rows = manager.loadChatMessageProcessMetadata(chatId)
        if (rows.isEmpty()) return ChatRead(emptyList(), null)
        val indexOf = HashMap<Long, Int>(rows.size).apply { rows.forEachIndexed { i, row -> put(row.timestamp, i) } }
        val structure = TranscriptStructure(rows)
        // Most turns are one reply holding its thinking and tool calls; a turn the user spoke into
        // while it ran is several rows, which the transcript structure already groups.
        val single = manager.loadWorkReplyTimestamps(chatId)
            .distinct()
            .filter { it !in structure.turnByTimestamp }
            .mapNotNull { timestamp ->
                val row = rows.getOrNull(indexOf[timestamp] ?: return@mapNotNull null) ?: return@mapNotNull null
                Found(row.sentAt.takeIf { it > 0 } ?: timestamp, timestamp, setOf(timestamp), byMarkup = true)
            }
        // A reply still being written, or cut off before it finished, has no complete record; it
        // joins the list once it ends. The user may have spoken since, so it need not be last.
        // Only the last reply row can be one being written: earlier steps of a turn the user spoke
        // into stay marked unfinished for good.
        val writing = rows.lastOrNull { it.sender == "ai" }
            ?.takeIf { !isFinalStep(it) || (writingNow && it === rows.last()) }?.timestamp
        val candidates = (structure.turns.map { Found(it.key, it.finalTimestamp, it.memberTimestamps) } + single)
            .filter { writing == null || writing !in it.members }
            .sortedBy { it.key }
        val turns = candidates.takeLast(perChat)
        val coveredFrom = if (candidates.size > turns.size) turns.firstOrNull()?.key else null
        // The user's message that started each turn: the last one right before its first step.
        // A tapback the user put on Orbit's message, or a task coming due, starts a turn too,
        // through a hidden notice.
        val hiddenBefore = HashMap<Long, Long>()
        val askedBy = turns.associate { turn ->
            val first = turn.members.mapNotNull { indexOf[it] }.minOrNull() ?: -1
            var asked: Long? = null
            var i = first - 1
            while (i >= 0) {
                val row = rows[i]
                if (row.sender == "ai") break
                // Only a message the user really wrote; placeholders and delivered rows are skipped.
                if (row.sender == "user" && row.displayMode == com.ai.assistance.operit.data.model.ChatMessageDisplayMode.NORMAL.name) {
                    asked = row.timestamp
                    break
                }
                if (row.sender == "user" && turn.key !in hiddenBefore &&
                    row.displayMode == com.ai.assistance.operit.data.model.ChatMessageDisplayMode.HIDDEN_PLACEHOLDER.name) {
                    hiddenBefore[turn.key] = row.timestamp
                }
                i--
            }
            turn.key to asked
        }
        // Full message texts are read one batch of turns at a time and dropped once each turn is
        // summed up, so reading many pages back never holds every long tool output at once.
        val found = turns.chunked(TURNS_PER_CHAT).flatMap { batch ->
            kotlinx.coroutines.yield()
            // Rows that may hold a tool call; only those inside a listed turn are read to make sure.
            val toolRows = manager.loadToolReplyTimestamps(chatId, batch.flatMap { it.members })
            val wanted = batch.flatMap { turn -> listOfNotNull(turn.finalTimestamp, askedBy[turn.key], hiddenBefore[turn.key]) } + toolRows
            val bodies = manager.loadChatMessagesByTimestamps(chatId, wanted).associateBy { it.timestamp }
            val usedTools = toolRows.filterTo(hashSetOf()) { timestamp ->
                bodies[timestamp]?.let {
                    com.ai.assistance.operit.ui.features.chat.viewmodel.messageHasExecutableToolCall("ai", it.content)
                } == true
            }
            fun quiet(turn: Found) = bodies[turn.finalTimestamp]?.content?.let { content ->
                content.contains("name=\"${com.ai.assistance.operit.features.orbit.OrbitReactionNotice.NOTHING_TO_DO}\"") &&
                    OrbitSpeech.of(content).isBlank()
            } == true
            // The text search also matches a reply that only quotes markup; keep real work only.
            val listed = batch.filter { turn ->
                !turn.byMarkup || bodies[turn.finalTimestamp]?.let { hasWork(it.content) } == true
            }.mapNotNull { turn ->
                // The hidden notice that started it, named for the list: "you reacted 👍" or "scheduled: …".
                val reaction = hiddenBefore[turn.key]?.let { ts ->
                    bodies[ts]?.content?.let { content -> noticeTitle(content, reactionTitle, scheduledTitle) }?.let { ts to it }
                }
                // The nearest of the two started the turn: a tapback after the user's last message wins.
                val asked = if (reaction != null && (askedBy[turn.key] ?: Long.MIN_VALUE) < reaction.first) reaction.first
                    else askedBy[turn.key]
                val byUser = asked != null && asked != reaction?.first
                // Orbit stayed quiet after a tapback or a notice: nothing happened worth listing. A turn
                // the user started stays, even when it ended quietly (a subagent's note woke Orbit
                // after its answer, say): it holds what they asked and the agents it started.
                val quiet = quiet(turn)
                if (quiet && !byUser) return@mapNotNull null
                Triple(turn, asked, reaction to quiet)
            }
            // A quiet ending says nothing; such a turn shows the last thing Orbit said before it.
            val earlier = listed.filter { it.third.second }.flatMap { it.first.members }.filter { it !in bodies }
                .takeIf { it.isNotEmpty() }
                ?.let { manager.loadChatMessagesByTimestamps(chatId, it).associateBy { message -> message.timestamp } }
                .orEmpty()
            listed.map { (turn, asked, startAndQuiet) ->
                val (reaction, quiet) = startAndQuiet
                val title = if (reaction != null && asked == reaction.first) reaction.second
                    else asked?.let { bodies[it] }?.let { userLine(it.content, attachmentOnly) }.orEmpty()
                // A reply sent as several messages (message breaks) is saved as rows right after the
                // first one, a millisecond or so apart; they are all part of this turn's answer.
                val parts = mutableListOf<Long>()
                var at = indexOf[turn.finalTimestamp]
                if (at != null) {
                    var previous = rows[at].timestamp
                    while (++at < rows.size && rows[at].sender == "ai" && rows[at].timestamp - previous in 1..BREAK_GAP_MS) {
                        previous = rows[at].timestamp
                        parts += previous
                    }
                }
                OrbitChatTurn(
                    process = OrbitProcess.ChatTurn(
                        chatId = chatId,
                        // A hidden notice (a tapback, a task coming due) names the turn; its wording
                        // shows in the details only for developers (see [messages]).
                        timestamps = (listOfNotNull(asked, hiddenBefore[turn.key]) + turn.members + parts).distinct().sorted(),
                        title = title,
                        time = turn.key,
                    ),
                    reply = if (quiet) {
                        turn.members.sortedDescending().firstNotNullOfOrNull { ts ->
                            (bodies[ts] ?: earlier[ts])?.takeIf { it.sender == "ai" && !it.displayMode.isCollaborationEvent }
                                ?.let { listLine(OrbitSpeech.words(it.content, cardOnly)) }?.takeIf { it.isNotBlank() }
                        }.orEmpty()
                    } else bodies[turn.finalTimestamp]?.let {
                        listLine(OrbitSpeech.words(it.content, cardOnly))
                    }.orEmpty(),
                    usedTools = turn.members.any { it in usedTools },
                )
            }
        }
        // Each turn learns where the next listed one begins, so its record bounds its agents the
        // way the activity list does.
        val starts = found.mapNotNull { it.process.timestamps.minOrNull() }.distinct().sorted()
        return ChatRead(found.map { turn ->
            val from = turn.process.timestamps.minOrNull() ?: return@map turn
            turn.copy(process = turn.process.copy(nextTurnAt = nextAfter(starts, from)))
        }, coveredFrom)
    }

    /** The first of [sorted] (ascending, distinct) later than [from], found by halving. */
    internal fun nextAfter(sorted: List<Long>, from: Long): Long? {
        val at = sorted.binarySearch(from)
        val next = if (at >= 0) at + 1 else -at - 1
        return sorted.getOrNull(next)
    }

    /**
     * The messages of one piece of work, oldest first, as they were stored. [raw] (developer
     * option) keeps a background task's own instructions, which the normal view leaves out.
     */
    suspend fun messages(context: Context, process: OrbitProcess, raw: Boolean = false): List<ChatMessage> {
        val manager = ChatHistoryManager.getInstance(context)
        return when (process) {
            is OrbitProcess.ChatTurn -> manager.loadChatMessagesByTimestamps(process.chatId, process.timestamps)
                // Developers also see the hidden notice ("it is time", a tapback) that started the turn.
                .filter { raw || it.displayMode != com.ai.assistance.operit.data.model.ChatMessageDisplayMode.HIDDEN_PLACEHOLDER }
            // The task's own instructions open the hidden chat; the work starts after them. What its
            // agents reported and Orbit told it meanwhile is part of the work.
            is OrbitProcess.TaskRun -> manager.loadChatMessages(process.chatId)
                .filter { raw || it.sender != "user" || it.displayMode.isCollaborationEvent }
            // The whole run, its instructions included: that is what an audit of it needs.
            is OrbitProcess.Learning -> manager.loadChatMessages(process.chatId)
            // The task it was handed opens the chat; the record shows it as what it was asked.
            is OrbitProcess.Subagent -> manager.loadChatMessages(process.chatId)
                .filter { raw || it.displayMode != com.ai.assistance.operit.data.model.ChatMessageDisplayMode.HIDDEN_PLACEHOLDER }
            is OrbitProcess.Round -> manager.loadChatMessagesByTimestamps(process.chatId,
                process.timestamps ?: OrbitRounds.now(manager, process).timestamps.orEmpty())
                .filter { raw || it.displayMode != com.ai.assistance.operit.data.model.ChatMessageDisplayMode.HIDDEN_PLACEHOLDER }
            // Everything from the start of the reply on, the user's messages into it included.
            is OrbitProcess.LiveTurn -> manager.loadChatMessagesByTimestamps(process.chatId, liveRows(manager, process).timestamps)
                .filter { raw || it.displayMode != com.ai.assistance.operit.data.model.ChatMessageDisplayMode.HIDDEN_PLACEHOLDER }
        }
    }

    private val codeSpans = Regex("```[\\s\\S]*?(```|$)|`[^`\\n]*`")

    /** Whether a reply really called a tool or thought before answering; quoted examples don't count. */
    private fun hasWork(content: String): Boolean {
        if (com.ai.assistance.operit.ui.features.chat.viewmodel.messageHasExecutableToolCall("ai", content)) return true
        val outsideCode = content.replace(codeSpans, "").trim()
        return com.ai.assistance.operit.util.ChatUtils.removeThinkingContent(outsideCode) != outsideCode
    }

    /** What the user typed, without the context the app attached to the message. */
    private fun userLine(content: String, attachmentOnly: String): String =
        listLine(userText(content, attachmentOnly))

    /**
     * The user's own words in a stored message, all lines. A message that only carried files reads
     * as [attachmentOnly].
     */
    fun userText(content: String, attachmentOnly: String): String {
        val words = contextMarkup.fold(content) { text, markup -> text.replace(markup, "") }.trim()
        return words.ifEmpty { if (attachmentMarkup.any { it.containsMatchIn(content) }) attachmentOnly else "" }
    }

    /** One short line of plain words for a list row, from text that may be Markdown. */
    fun listLine(text: String): String =
        // Only as far as the first line with words: a row never needs the rest.
        firstLine(plainLines(text).firstOrNull { it.isNotBlank() }.orEmpty())

    /** All of a text's words without Markdown marks, for the search page. */
    fun plainText(text: String): String = plainLines(text).joinToString("\n")

    /** Markdown reduced to the words a list row can show: link and image labels, no marks. */
    private fun plainLines(text: String): Sequence<String> = text.lineSequence()
        .filterNot { it.trimStart().startsWith("```") }
        .map { plainLine(it) }

    /**
     * One line without its marks. `code` is set aside first and put back as written, so marks,
     * links and underscores inside it stay, and marks around it still go.
     */
    private fun plainLine(line: String): String {
        val codes = ArrayList<String>()
        val masked = markdownCode.replace(line.replace(markdownLineStart, "")) {
            codes += it.groupValues[1]
            "\uE000${codes.size - 1}\uE001"
        }
        val words = masked.replace(markdownImageOrLink, "$1").replace(markdownUnderscoreBold, "$1")
            .replace(markdownMarks, "").replace(markdownItalic, "$1").replace(markdownUnderscoreItalic, "$1")
        return if (codes.isEmpty()) words
        else codeHolder.replace(words) { m -> m.groupValues[1].toIntOrNull()?.let { codes.getOrNull(it) } ?: m.value }
    }

    private fun firstLine(text: String): String =
        text.lineSequence().map { it.trim() }.firstOrNull { it.isNotEmpty() }.orEmpty().let {
            if (it.length > TITLE_LENGTH) it.take(TITLE_LENGTH).trimEnd() + "…" else it
        }
}

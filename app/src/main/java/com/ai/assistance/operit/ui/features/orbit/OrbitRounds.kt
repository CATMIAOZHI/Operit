package com.ai.assistance.operit.ui.features.orbit

import android.content.Context
import com.ai.assistance.operit.data.db.AppDatabase
import com.ai.assistance.operit.data.model.ChatMessage
import com.ai.assistance.operit.data.model.ChatMessageDisplayMode
import com.ai.assistance.operit.data.model.ChatMessageProcessMetadata
import com.ai.assistance.operit.data.repository.ChatHistoryManager
import com.ai.assistance.operit.ui.features.chat.components.OrbitSpeech
import com.ai.assistance.operit.ui.features.chat.components.ReplyModel
import com.ai.assistance.operit.ui.features.chat.components.part.parsePersistedToolExecutions
import com.ai.assistance.operit.util.AppLogger
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.coroutines.withContext

/**
 * One round of a subagent that is given work again and again: from what it was told to its answer.
 * What it is told while it works belongs to the round going on.
 */
internal data class OrbitRound(
    val chatId: String,
    /** Its place among the agent's rounds, from 1. */
    val number: Int,
    /** The times of its rows, oldest first; never empty. */
    val timestamps: List<Long>,
    /** When its answer was done; 0 while it has none. */
    val answeredAt: Long,
    /** Its answer never got to its end: the agent works on it now, or was cut off (the app died). */
    val unanswered: Boolean,
    /** Where the next round begins; null for the latest. */
    val until: Long?,
) {
    val since: Long get() = timestamps.first()

    fun process(title: String, running: Boolean) =
        // The rows of an ended round stay as they are; the latest one's are looked up when it opens.
        OrbitProcess.Round(chatId, since, until, title, since, running, timestamps.takeIf { until != null })
}

/** An agent's [rounds], oldest first, and the same by day in [zone], the latest first. */
internal class OrbitRoundDays(
    val rounds: List<OrbitRound>,
    val zone: ZoneId,
    val days: List<Pair<LocalDate, List<OrbitRound>>>,
)

/** Splits a long-lived subagent's chat into its rounds, so its record can be read one at a time. */
internal object OrbitRounds {
    /**
     * The rounds in [rows] (oldest first). A message to the agent begins one once it has answered the
     * last, or when the one before it never got a reply (the app died). Those it gets while it works,
     * and the note with which another model goes on for one that could not answer, do not: these keep
     * a completedAt, or in older chats no send time after an in-between reply.
     */
    fun split(rows: List<ChatMessageProcessMetadata>): List<List<ChatMessageProcessMetadata>> {
        val rounds = ArrayList<MutableList<ChatMessageProcessMetadata>>()
        var reply: ChatMessageProcessMetadata? = null
        var asked = false
        for (row in rows) {
            val last = reply
            val begins = row.sender == "user" && row.completedAt <= 0 &&
                if (last == null) asked && row.sentAt > 0
                else last.displayMode != ChatMessageDisplayMode.ASSISTANT_INTERMEDIATE.name || row.sentAt > 0
            if (rounds.isEmpty() || begins) {
                rounds += mutableListOf<ChatMessageProcessMetadata>()
                reply = null
                asked = false
            }
            rounds.last() += row
            if (row.sender == "ai") reply = row
            if (row.sender == "user") asked = true
        }
        return rounds
    }

    /**
     * The rounds of the agent working in [chatId]; after the first read only the latest one is looked
     * at again. The same list as before when nothing changed.
     */
    class Reader(private val chatId: String) {
        private var rounds = emptyList<OrbitRound>()

        suspend fun read(manager: ChatHistoryManager): List<OrbitRound> = withContext(Dispatchers.Default) {
            var parts = split(manager.loadChatMessageProcessMetadataFrom(chatId, rounds.lastOrNull()?.since ?: Long.MIN_VALUE))
            if (parts.isEmpty() && rounds.isNotEmpty()) {
                // The latest round was deleted since.
                rounds = emptyList()
                parts = split(manager.loadChatMessageProcessMetadataFrom(chatId, Long.MIN_VALUE))
            }
            val ended = (rounds.size - 1).coerceAtLeast(0)
            val read = parts.mapIndexed { index, rows ->
                val reply = rows.lastOrNull { it.sender == "ai" }
                OrbitRound(
                    chatId, ended + index + 1, rows.map { it.timestamp },
                    answeredAt = reply?.completedAt ?: 0L,
                    // Replies saved before times were kept have neither time, and did end.
                    unanswered = reply == null || (reply.sentAt > 0 && reply.completedAt <= 0),
                    until = parts.getOrNull(index + 1)?.first()?.timestamp,
                )
            }
            if (read.singleOrNull()?.let { it == rounds.lastOrNull() } != true) rounds = rounds.take(ended) + read
            rounds
        }
    }

    suspend fun byDay(rounds: List<OrbitRound>, zone: ZoneId): OrbitRoundDays = withContext(Dispatchers.Default) {
        OrbitRoundDays(rounds, zone, rounds.asReversed().groupBy { Instant.ofEpochMilli(it.since).atZone(zone).toLocalDate() }.toList())
    }

    /** Whether its agent works on [round] now: no later one has begun, and the agent is not done. */
    suspend fun live(context: Context, round: OrbitProcess.Round): Boolean = round.until == null &&
        withContext(Dispatchers.IO) {
            AppDatabase.getDatabase(context).subagentRunDao().getSummaryByChildChatId(round.chatId)?.status in OrbitSubagents.LIVE
        }

    /** [round] as it is now: its rows, and where the next one begins once it has. */
    suspend fun now(manager: ChatHistoryManager, round: OrbitProcess.Round): OrbitProcess.Round =
        if (round.until != null && round.timestamps != null) round else withContext(Dispatchers.Default) {
            val parts = split(
                if (round.until == null) manager.loadChatMessageProcessMetadataFrom(round.chatId, round.since)
                else manager.loadChatMessageProcessMetadataBetween(round.chatId, round.since, round.until - 1)
            )
            round.copy(until = round.until ?: parts.getOrNull(1)?.first()?.timestamp,
                timestamps = parts.firstOrNull().orEmpty().map { it.timestamp })
        }

    /** The model that answered last, by its config and name; empty while no answer tells it. */
    suspend fun modelOf(manager: ChatHistoryManager, chatId: String): String =
        manager.loadLatestReplyModel(chatId)?.let { ReplyModel(it.provider, it.modelName).label }.orEmpty()

    /** What the agent in [chatId] was first told to do, without the envelope. */
    suspend fun firstTask(manager: ChatHistoryManager, chatId: String): String =
        withContext(Dispatchers.Default) {
            manager.loadChatMessagesAscAfter(chatId, Long.MIN_VALUE, 1).firstOrNull()?.takeIf { it.sender == "user" }
                ?.let { OrbitSubagents.payload(it.content).trim() }.orEmpty()
        }

    /** A round, or a part of one, summed up for its row. */
    data class Brief(
        /** The start of what it was told, and of what it answered. */
        val asked: String = "",
        val said: String = "",
        val steps: Int = 0,
        val failedSteps: Int = 0,
        /** The subagents it sent out itself. */
        val agents: Int = 0,
    ) {
        operator fun plus(later: Brief) = Brief(
            asked.ifEmpty { later.asked }, later.said.ifEmpty { said },
            steps + later.steps, failedSteps + later.failedSteps, agents + later.agents,
        )
    }

    /** What a row has to show: null while nothing was read; [failed] when the last try did not go through. */
    class Shown(val brief: Brief?, val failed: Boolean = false)

    /** Each round's [Brief], read when its row shows and kept: an ended round does not change. */
    class Briefs {
        internal class Entry(
            val round: OrbitRound,
            /** The rows before its last reply, which do not change any more, and how many times they have. */
            val before: Brief,
            val count: Int,
            /** The last reply, which grows while it is written, and what came after it. */
            val last: Brief,
            val replyAt: Long?,
            /** Read after the round had ended, so nothing is missing. */
            val whole: Boolean,
        ) {
            val brief = before + last
        }

        private val known = ConcurrentHashMap<Long, Entry>()
        // A fast scroll must not read a screenful of long rounds at once.
        private val reads = Semaphore(2)

        /** The last one read for [round], maybe from before it went on. */
        fun known(round: OrbitRound) = Shown(known[round.since]?.brief)

        /** [live]: the agent works on it now, so more may have come since the last read. */
        suspend fun of(context: Context, round: OrbitRound, live: Boolean): Shown {
            val old = known[round.since]
            if (old != null && old.whole && !live && old.round.answeredAt == round.answeredAt &&
                old.round.timestamps.size == round.timestamps.size) return Shown(old.brief)
            return try {
                val manager = ChatHistoryManager.getInstance(context)
                val read = reads.withPermit { read(round, old, live) { manager.loadChatMessagesByTimestamps(round.chatId, it) } }
                known[round.since] = read
                Shown(read.brief)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                AppLogger.w("OrbitRounds", "Could not sum up a round: ${e.message}")
                Shown(old?.brief, failed = true)
            }
        }

        /** Reads from the end, a few rows at a time: a reply may hold megabytes of what its tools returned. */
        internal suspend fun read(
            round: OrbitRound,
            old: Entry?,
            live: Boolean,
            /** The messages said at these times, oldest first. */
            load: suspend (List<Long>) -> List<ChatMessage>,
        ): Entry =
            withContext(Dispatchers.Default) {
                val times = round.timestamps.distinct()
                val kept = old?.takeIf { it.replyAt != null && times.getOrNull(it.count) == it.replyAt }
                var before = Brief()
                var last = Brief()
                var replyAt: Long? = null
                for (batch in times.drop(kept?.count ?: 0).asReversed().chunked(ROWS_AT_ONCE)) {
                    for (message in load(batch).asReversed()) {
                        ensureActive()
                        // Only the last words show, so earlier ones are not looked for.
                        val part = partOf(message, words = last.said.isEmpty() && before.said.isEmpty())
                        if (replyAt == null || message.timestamp == replyAt) last = part + last else before = part + before
                        if (replyAt == null && message.sender == "ai") replyAt = message.timestamp
                    }
                }
                Entry(round, kept?.before?.plus(before) ?: before, replyAt?.let(times::indexOf) ?: 0, last, replyAt, whole = !live)
            }

        private fun partOf(message: ChatMessage, words: Boolean): Brief = when {
            message.sender == "ai" -> {
                val calls = parsePersistedToolExecutions(message.content, texts = false).values
                Brief(
                    said = if (words) OrbitSubagents.oneLine(OrbitSpeech.words(message.content, "", remember = false)) else "",
                    steps = calls.size,
                    failedSteps = calls.count { !it.success },
                    agents = calls.count { it.success && it.toolName.substringAfterLast(':') in SENDS_AGENT },
                )
            }
            message.sender == "user" && message.displayMode != ChatMessageDisplayMode.HIDDEN_PLACEHOLDER &&
                message.displayMode != ChatMessageDisplayMode.RECALLED ->
                Brief(asked = OrbitSubagents.oneLine(OrbitSubagents.payload(message.content)))
            else -> Brief()
        }
    }

    private const val ROWS_AT_ONCE = 4
    private val SENDS_AGENT = setOf("spawn_agent", "task")
}

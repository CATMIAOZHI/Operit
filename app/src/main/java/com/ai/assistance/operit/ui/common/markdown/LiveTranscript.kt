package com.ai.assistance.operit.ui.common.markdown

import com.ai.assistance.operit.ui.features.chat.components.collectWithRevisions
import com.ai.assistance.operit.ui.features.chat.components.part.PersistedToolExecution
import com.ai.assistance.operit.ui.features.chat.components.part.readPersistedToolExecutions
import com.ai.assistance.operit.ui.features.chat.components.part.shouldRenderStandaloneToolResult
import com.ai.assistance.operit.util.AppLogger
import com.ai.assistance.operit.util.ChatMarkupRegex
import com.ai.assistance.operit.util.markdown.MarkdownNodeStable
import com.ai.assistance.operit.util.markdown.MarkdownProcessorType
import com.ai.assistance.operit.util.stream.SharedStream
import com.ai.assistance.operit.util.stream.Stream
import com.ai.assistance.operit.util.stream.TextStreamEventType
import com.ai.assistance.operit.util.streamnative.NativeMarkdownSplitter
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.launch

/** How often a growing reply is drawn again at most; a very long one less often, by its blocks. */
private const val REFRESH_MS = 250L
private const val BLOCKS_PER_MS = 15

/**
 * A reply still being written, block by block like a finished one, for a transcript that shows the
 * whole run (Orbit's developer view). All that was written before comes out as one document, so
 * opening a long run does not play it again; after that a new document follows as the reply grows.
 * Only what is new gets parsed. The last document stands until the finished message is prepared.
 */
internal fun liveTranscriptDocuments(
    stream: Stream<String>,
    grouper: MarkdownNodeGrouper,
): Flow<TranscriptMarkdownDocument> = channelFlow {
    val unread = UnreadText((stream as? SharedStream<String>)?.replayCount ?: 0)
    launch {
        try {
            stream.collectWithRevisions(onEvent = { event ->
                when (event.eventType) {
                    TextStreamEventType.SAVEPOINT -> unread.savepoint(event.id)
                    TextStreamEventType.ROLLBACK -> unread.rollback(event.id)
                }
            }) { unread.append(it) }
        } catch (error: Exception) {
            if (error is CancellationException) throw error
            // The service owns the turn error; this observer must not crash the UI.
            AppLogger.w("LiveTranscript", "Reply ended with an error", error)
        } finally {
            unread.finish()
        }
    }
    unread.caughtUp.await()
    val reply = LiveReply(grouper)
    var blocks = 0
    try {
        while (true) {
            val started = System.nanoTime()
            val next = unread.take()
            if (next.finished || next.cutTo != null || next.text.isNotEmpty() || !reply.drawn) {
                reply.read(next)
                val document = reply.document(live = !next.finished)
                blocks = document.nodes.size
                send(document)
            }
            if (next.finished) break
            // Its rows are laid out anew each time, so the longer it is, the longer the pause.
            delay(maxOf(REFRESH_MS, (System.nanoTime() - started) / 1_000_000 * 4, blocks.toLong() / BLOCKS_PER_MS))
            unread.changed.receive()
        }
    } finally {
        reply.close()
    }
}.flowOn(Dispatchers.Default).conflate()

/** What the reply gained, or lost to a retry, since it was last asked. [history] chunks were there before. */
internal class UnreadText(private val history: Int) {
    class Next(
        /** The length to cut the text already read back to, before [text] is added. */
        val cutTo: Int?,
        val text: String,
        val finished: Boolean,
    )

    private var added = StringBuilder()
    private var read = 0
    private var cutTo: Int? = null
    private var chunks = 0
    private var finished = false
    private val savepoints = HashMap<String, Int>()
    val changed = Channel<Unit>(Channel.CONFLATED)
    val caughtUp = CompletableDeferred<Unit>().apply { if (history == 0) complete(Unit) }

    fun append(text: String) {
        synchronized(this) {
            added.append(text)
            chunks++
            if (chunks == history) caughtUp.complete(Unit)
        }
        changed.trySend(Unit)
    }

    @Synchronized fun savepoint(id: String) { savepoints[id] = read + added.length }

    fun rollback(id: String) {
        synchronized(this) {
            val length = savepoints[id] ?: return
            if (length >= read) added.setLength(length - read)
            else {
                added.setLength(0)
                read = length
                cutTo = length
            }
            savepoints.values.removeAll { it > length }
        }
        changed.trySend(Unit)
    }

    fun finish() {
        synchronized(this) { finished = true }
        caughtUp.complete(Unit)
        changed.trySend(Unit)
    }

    @Synchronized fun take(): Next {
        val next = Next(cutTo, added.toString(), finished)
        read += added.length
        // The first take holds all of a long history; its room is not kept.
        if (added.capacity() > 1 shl 14) added = StringBuilder() else added.setLength(0)
        cutTo = null
        return next
    }
}

/** The blocks read so far. One native session reads the whole reply, so a tag cut in two waits for its rest. */
private class LiveReply(private val grouper: MarkdownNodeGrouper) {
    private class Block(val type: MarkdownProcessorType) {
        val text = StringBuilder()
    }

    /** Nodes with what the transcript asks of each, worked out once. */
    private class Nodes {
        val nodes = ArrayList<MarkdownNodeStable>()
        val invocations = ArrayList<Int?>()
        val hidden = HashSet<Int>()
        val executions = HashMap<Int, PersistedToolExecution>()
        var calls = 0

        fun add(node: MarkdownNodeStable, before: Nodes? = null) {
            val index = (before?.nodes?.size ?: 0) + nodes.size
            nodes += node
            val markup = node.type == MarkdownProcessorType.XML_BLOCK
            invocations += if (markup && ChatMarkupRegex.isToolCall(node.content)) (before?.calls ?: 0) + calls++ else null
            if (markup && !shouldRenderStandaloneToolResult(node.content)) {
                hidden += index
                executions += readPersistedToolExecutions(node.content)
            }
        }
    }

    private var session = NativeMarkdownSplitter.createBlockSession()
    private val written = StringBuilder()
    /** Everything up to a block that has ended and takes no part in what follows: nothing written later changes it. */
    private var settled = Nodes()
    /** The blocks after that; [open] is the one still growing. */
    private val blocks = ArrayList<Block>()
    private var open: Block? = null
    var drawn = false
        private set

    suspend fun read(next: UnreadText.Next) {
        val cut = next.cutTo
        if (cut != null) {
            // Taken back past what was read: rare (a retry), so the rest is simply read again.
            written.setLength(cut)
            session.destroy()
            session = NativeMarkdownSplitter.createBlockSession()
            settled = Nodes()
            blocks.clear()
            open = null
        }
        written.append(next.text)
        val fresh = if (cut != null) written.toString() else next.text
        if (fresh.isNotEmpty()) take(session.push(fresh))
        if (next.finished) take(session.finish())
        val last = blocks.indexOfLast { it.type in standalone && it !== open }
        if (last >= 0) {
            val done = blocks.subList(0, last + 1)
            nodesOf(done).forEach { settled.add(it) }
            done.clear()
        }
    }

    /** The splitter's answer: a kind with the place of its text, or the end of a block (a negative kind). */
    private fun take(segments: IntArray) {
        var i = 0
        while (i + 2 < segments.size) {
            val kind = segments[i]
            val start = segments[i + 1]
            val end = segments[i + 2]
            i += 3
            if (kind < 0) {
                open = null
                continue
            }
            if (start < 0 || end < start || end > written.length) continue
            val type = MarkdownProcessorType.entries.getOrNull(kind) ?: MarkdownProcessorType.PLAIN_TEXT
            val block = open?.takeIf { it.type == type } ?: Block(type).also {
                blocks += it
                open = it
            }
            block.text.append(written, start, end)
        }
    }

    private suspend fun nodesOf(blocks: List<Block>): List<MarkdownNodeStable> {
        // After a standalone block a message goes on just as it would start, so these can be read on their own.
        val builder = MarkdownNodeBuilder()
        blocks.forEach { builder.add(it.type, it.text.toString()) }
        return builder.nodes.map { it.toStableNode() }
    }

    suspend fun document(live: Boolean): TranscriptMarkdownDocument {
        drawn = true
        val tail = Nodes()
        nodesOf(blocks).forEach { tail.add(it, before = settled) }
        val nodes = settled.nodes + tail.nodes
        val items = grouper.group(nodes, "transcript")
        return TranscriptMarkdownDocument(
            nodes = nodes,
            items = items,
            invocationIndices = settled.invocations + tail.invocations,
            // The run is not over: words between two calls are not its answer yet.
            processEnd = -1,
            toolExecutions = settled.executions + tail.executions,
            hiddenNodes = settled.hidden + tail.hidden,
            live = live,
            openFrom = openFrom(nodes, items),
        ).also { it.toolThinking }
    }

    fun close() = session.destroy()
}

/**
 * Where the part of a run still under way begins: groups from this node on show open, as they do
 * while a reply is streamed. Words after a group mean the run moved on, and it folds.
 */
internal fun openFrom(nodes: List<MarkdownNodeStable>, items: List<MarkdownGroupedItem>): Int {
    val last = items.lastOrNull { item ->
        val node = (item as? MarkdownGroupedItem.Single)?.let { nodes[it.index] } ?: return@lastOrNull false
        when (node.type) {
            MarkdownProcessorType.PLAIN_TEXT -> node.content.isNotBlank() || node.children.any { it.content.isNotBlank() }
            MarkdownProcessorType.XML_BLOCK ->
                ChatMarkupRegex.normalizeToolLikeTagName(ChatMarkupRegex.extractOpeningTagName(node.content))
                    ?.lowercase() !in runTags
            else -> true
        }
    }
    return if (last is MarkdownGroupedItem.Single) last.index + 1 else 0
}

private val runTags = setOf("think", "thinking", "tool", "tool_result", "meta")

/** Blocks that nothing after them is ever joined to. */
private val standalone = setOf(MarkdownProcessorType.XML_BLOCK, MarkdownProcessorType.CODE_BLOCK, MarkdownProcessorType.TABLE)

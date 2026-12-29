package com.ai.assistance.operit.ui.features.chat.components

import com.ai.assistance.operit.data.model.ChatMessage
import com.ai.assistance.operit.ui.common.markdown.*
import com.ai.assistance.operit.util.markdown.MarkdownProcessorType
import com.ai.assistance.operit.util.stream.SharedStream
import com.ai.assistance.operit.util.stream.Stream
import java.lang.ref.WeakReference

internal data class TranscriptDocumentEntry(
    val content: String,
    val document: TranscriptMarkdownDocument,
    /** The stream [document] follows, for a reply drawn while it was written. Not kept alive from here. */
    val stream: WeakReference<Stream<String>>? = null,
    /** The version of the reply that was drawn while it was written; null for one only seen finished. */
    val followedVariant: Int? = null,
)

// Reprojecting a neighboring message must not invalidate every visible block through a new lambda.
private data class TranscriptExpansionAction(
    val id: String,
    val toggle: (String) -> Unit,
) : () -> Unit {
    override fun invoke() = toggle(id)
}

internal fun canSplitTranscriptMessage(message: ChatMessage): Boolean =
    message.sender == "ai" && message.contentStream == null &&
        !message.displayMode.isCollaborationEvent && message.content.length >= 4096

/** A reply being written that Orbit's developer view draws block by block, like a finished one. */
internal fun canFollowTranscriptMessage(message: ChatMessage): Boolean =
    message.sender == "ai" && message.contentStream != null && !message.displayMode.isCollaborationEvent

/** Whether [message] is the finished form of the reply [entry] followed: it stays in blocks, short or not. */
internal fun followedTranscriptMessage(message: ChatMessage, entry: TranscriptDocumentEntry?): Boolean =
    entry?.followedVariant != null && message.sender == "ai" && message.contentStream == null &&
        entry.followedVariant == message.selectedVariantIndex

/** Whether so much was written already that reading it takes a moment. */
internal fun hasLongTranscriptHistory(stream: Stream<String>): Boolean {
    val history = stream as? SharedStream<String> ?: return false
    if (history.replayCount >= 512) return true
    var chars = 0
    return (0 until history.replayCount).any { chars += history.replayAt(it)?.length ?: 0; chars >= 4096 }
}

internal fun transcriptGroupId(timestamp: Long, start: Int): String = "message:$timestamp:group:$start"
internal fun transcriptActivityId(timestamp: Long): String = "message:$timestamp:activity"
/** A group that shows open by itself, folded by the reader. */
internal fun foldedTranscriptGroupId(groupId: String): String = "$groupId:folded"

/** Stands for a reply that has nothing to show yet. */
private val nothingYet = TranscriptMarkdownDocument(emptyList(), emptyList(), emptyList(), -1, live = true, openFrom = 0)

/** The blocks [message] is drawn from now; null when it is not drawn in blocks, or [entry] is not of this text. */
internal fun drawnTranscriptDocument(
    message: ChatMessage,
    entry: TranscriptDocumentEntry?,
    developer: Boolean,
): TranscriptMarkdownDocument? = entry?.takeIf {
    val followed = developer && followedTranscriptMessage(message, it)
    if (developer && canFollowTranscriptMessage(message)) it.stream?.get() === message.contentStream
    // Only blocks that came from the stream stand in for a text not prepared yet.
    else followed && it.stream != null ||
        (followed || canSplitTranscriptMessage(message)) && it.content == message.content
}?.document

internal fun transcriptMarkdownRows(
    baseRows: List<TranscriptRow>,
    messages: List<ChatMessage>,
    documents: Map<Long, TranscriptDocumentEntry>,
    enabled: Boolean,
    collapse: Boolean,
    isExpanded: (String) -> Boolean,
    toggle: (String) -> Unit,
    processExpanded: (Long) -> Boolean = { true },
    /**
     * Orbit's developer view: thinking right before a tool call is drawn on the call's own line, and
     * a reply being written is drawn from its [liveTranscriptDocuments] too.
     */
    developer: Boolean = false,
    /** The replies being written whose earlier part is long and still being read. */
    behind: Set<Long> = emptySet(),
): List<TranscriptRow> {
    val rows = markdownRows(baseRows, messages, documents, enabled, collapse, isExpanded, toggle, processExpanded, developer, behind)
    return withCardEnds(rows, if (developer) replyCardEnds(rows, messages) else null)
}

private fun markdownRows(
    baseRows: List<TranscriptRow>,
    messages: List<ChatMessage>,
    documents: Map<Long, TranscriptDocumentEntry>,
    enabled: Boolean,
    collapse: Boolean,
    isExpanded: (String) -> Boolean,
    toggle: (String) -> Unit,
    processExpanded: (Long) -> Boolean,
    developer: Boolean,
    behind: Set<Long>,
): List<TranscriptRow> = baseRows.flatMap { row ->
    val message = messages.getOrNull(row.messageIndex)
    if (!enabled || message == null || row.section == ResponseMessageSection.HEADER) return@flatMap listOf(row)
    val entry = documents[message.timestamp]
    val live = developer && canFollowTranscriptMessage(message)
    // The blocks drawn while it was written stay until the finished text is prepared.
    val followed = developer && followedTranscriptMessage(message, entry)
    if (!live && !followed && !canSplitTranscriptMessage(message)) return@flatMap listOf(row)
    val slices = mutableListOf<Pair<String, TranscriptMarkdownSlice>>()
    val messageKey = "message:${message.timestamp}"
    fun nothing() = listOf(row.copy(markdownSlice = TranscriptMarkdownSlice(nothingYet, null, messageKey, true, true)))
    // Blocks from an earlier visit would show how far the run was then, so they are not drawn meanwhile.
    if (live && message.timestamp in behind) return@flatMap listOf(row.copy(preparingMarkdown = true))
    val document = drawnTranscriptDocument(message, entry, developer)
        ?: return@flatMap if (live) nothing() else listOf(row.copy(preparingMarkdown = true))
    val joined = if (developer) document.toolThinking.merged else emptySet()
    val processId = transcriptActivityId(message.timestamp)
    val internalProcess = row.group == null && collapse && document.processEnd >= 0
    val hideProcess = (internalProcess && !isExpanded(processId)) ||
        (row.group != null && !processExpanded(row.group.key))
    if (internalProcess) {
        slices += "activity" to TranscriptMarkdownSlice(document, null, messageKey, false, false,
            isExpanded(processId), TranscriptExpansionAction(processId, toggle), processHeader = true)
    }
    document.items.forEach { item ->
        val index = when (item) {
            is MarkdownGroupedItem.Single -> item.index
            is MarkdownGroupedItem.Group -> item.startIndex
        }
        val end = when (item) {
            is MarkdownGroupedItem.Single -> item.index
            is MarkdownGroupedItem.Group -> item.endIndexInclusive
        }
        if (hideProcess && end <= document.processEnd) return@forEach
        if (item is MarkdownGroupedItem.Single) {
            if (index in document.hiddenNodes || index in joined) return@forEach
            val node = document.nodes[index]
            if (node.type == MarkdownProcessorType.PLAIN_TEXT && node.content.isBlank() &&
                node.children.isEmpty()) return@forEach
        }
        val groupId = transcriptGroupId(message.timestamp, index)
        val opensItself = item is MarkdownGroupedItem.Group && index >= document.openFrom
        val id = if (opensItself) foldedTranscriptGroupId(groupId) else groupId
        val open = isExpanded(id) != opensItself
        slices += "node:$index" to TranscriptMarkdownSlice(document, item, messageKey, false, false,
            open, TranscriptExpansionAction(id, toggle))
        if (item is MarkdownGroupedItem.Group && open) {
            (item.startIndex..item.endIndexInclusive).forEach { child ->
                val node = document.nodes[child]
                if (node.type == MarkdownProcessorType.XML_BLOCK && child !in document.hiddenNodes && child !in joined) {
                    slices += "child:$child" to TranscriptMarkdownSlice(
                        document, MarkdownGroupedItem.Single(child), messageKey, false, false,
                        indented = true)
                }
            }
        }
    }
    // Without a slice the row would start reading the stream by itself.
    if (slices.isEmpty()) return@flatMap if (live) nothing() else listOf(row)
    // Amortize the message chrome/preferences across a few small nodes, without
    // making an entire tool run one lazy item. Group headers remain independent.
    val batches = mutableListOf<Pair<String, TranscriptMarkdownSlice>>()
    var batchChars = 0
    slices.forEach { (key, slice) ->
        val single = slice.item as? MarkdownGroupedItem.Single
        val chars = single?.let { document.nodeChars[it.index] } ?: Int.MAX_VALUE
        val previous = batches.lastOrNull()?.second
        if (single != null && previous?.item is MarkdownGroupedItem.Single &&
            previous.indented == slice.indented && previous.extraItems.size < 3 &&
            chars <= 2048 - batchChars) {
            batches[batches.lastIndex] = batches.last().first to
                previous.copy(extraItems = previous.extraItems + single)
            batchChars += chars
        } else {
            batches += key to slice
            batchChars = chars
        }
    }
    batches.mapIndexed { index, (key, slice) ->
        row.copy(
            key = if (index == 0) row.key else "${row.key}:$key",
            markdownSlice = slice.copy(first = index == 0, last = index == batches.lastIndex),
        )
    }
}

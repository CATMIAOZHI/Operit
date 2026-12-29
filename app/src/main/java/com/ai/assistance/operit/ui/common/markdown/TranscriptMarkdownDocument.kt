package com.ai.assistance.operit.ui.common.markdown

import androidx.compose.runtime.compositionLocalOf
import com.ai.assistance.operit.util.markdown.MarkdownNodeStable

/** Full-document indices remain intact when individual blocks are recycled by the timeline. */
internal data class TranscriptMarkdownDocument(
    val nodes: List<MarkdownNodeStable>,
    val items: List<MarkdownGroupedItem>,
    val invocationIndices: List<Int?>,
    val processEnd: Int,
    val toolExecutions: Map<Int, com.ai.assistance.operit.ui.features.chat.components.part.PersistedToolExecution> = emptyMap(),
    val hiddenNodes: Set<Int> = emptySet(),
    /** The reply is still being written (see [liveTranscriptDocuments]). */
    val live: Boolean = false,
    /** Groups from this node on show open unless the reader folds them; none in a finished message. */
    val openFrom: Int = Int.MAX_VALUE,
) {
    val nodeChars: List<Int> = nodes.map(::markdownNodeChars)

    /** Only Orbit's developer view asks for it. */
    val toolThinking: ToolThinking by lazy { toolThinking(nodes) }
}

private fun markdownNodeChars(node: MarkdownNodeStable): Int =
    (node.content.length.toLong() + node.children.sumOf { markdownNodeChars(it).toLong() })
        .coerceAtMost(Int.MAX_VALUE.toLong()).toInt()

internal data class TranscriptMarkdownSlice(
    val document: TranscriptMarkdownDocument,
    val item: MarkdownGroupedItem?,
    val messageKey: String,
    val first: Boolean,
    val last: Boolean,
    val expanded: Boolean = false,
    val toggle: () -> Unit = {},
    val processHeader: Boolean = false,
    val indented: Boolean = false,
    val extraItems: List<MarkdownGroupedItem> = emptyList(),
) {
    /**
     * Slices are the same when they draw the same. A reply being written gets a new document
     * several times a second, and only its rows that changed are to be drawn again.
     */
    override fun equals(other: Any?): Boolean = this === other || other is TranscriptMarkdownSlice &&
        item == other.item && extraItems == other.extraItems && messageKey == other.messageKey &&
        first == other.first && last == other.last && expanded == other.expanded && toggle == other.toggle &&
        processHeader == other.processHeader && indented == other.indented &&
        (document === other.document ||
            if (document.live && other.document.live) drawsAs(other.document) else document == other.document)

    override fun hashCode(): Int = 31 * messageKey.hashCode() + (item?.hashCode() ?: 0)

    private fun drawsAs(other: TranscriptMarkdownDocument): Boolean = (listOfNotNull(item) + extraItems).all { drawn ->
        when (drawn) {
            is MarkdownGroupedItem.Single -> {
                val index = drawn.index
                val call = document.invocationIndices.getOrNull(index)
                document.nodes.getOrNull(index) == other.nodes.getOrNull(index) &&
                    call == other.invocationIndices.getOrNull(index) &&
                    (call == null || document.toolExecutions[call] == other.toolExecutions[call]) &&
                    document.toolThinking.leadOf(index, document.nodes) == other.toolThinking.leadOf(index, other.nodes)
            }
            // Only its title: how many calls it holds.
            is MarkdownGroupedItem.Group -> (drawn.startIndex..drawn.endIndexInclusive).all {
                document.nodes.getOrNull(it) == other.nodes.getOrNull(it)
            }
        }
    }
}

internal val LocalTranscriptMarkdownSlice = compositionLocalOf<TranscriptMarkdownSlice?> { null }

/** The block being drawn belongs to a reply still being written, though it is drawn like a finished one. */
internal val LocalLiveTranscript = compositionLocalOf { false }

/** The nodes of the markdown being drawn; a node's index points into it. */
internal val LocalMarkdownCanvasNodes = compositionLocalOf<List<MarkdownNodeStable>?> { null }

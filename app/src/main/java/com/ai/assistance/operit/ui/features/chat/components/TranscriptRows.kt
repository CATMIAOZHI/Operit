package com.ai.assistance.operit.ui.features.chat.components

import androidx.compose.runtime.compositionLocalOf
import com.ai.assistance.operit.data.model.ChatMessage
import com.ai.assistance.operit.services.core.OrbitMessageBreaks
import com.ai.assistance.operit.ui.common.markdown.TranscriptMarkdownSlice

/**
 * Whether the row being composed opens or closes its turn's card. [statsSource] is the message the
 * closing row reads its token and timing totals from, when that is not its own.
 */
internal data class TranscriptCardEnds(
    val first: Boolean,
    val last: Boolean,
    val statsSource: ChatMessage? = null,
    /** This row's message already has its labels in the fold's header row above. */
    val headed: Boolean = false,
    /** Orbit's developer view: the card of the whole reply this row is a piece of; null outside a reply. */
    val reply: ReplyCardEnds? = null,
    /** The text is still being read: a spinner stands in for the words. */
    val preparing: Boolean = false,
)

/** Whether a piece of a reply is the [top] or the [bottom] of the reply's card. */
internal enum class ReplyCardEnds(val top: Boolean, val bottom: Boolean) {
    WHOLE(true, true), TOP(true, false), MIDDLE(false, false), BOTTOM(false, true);

    companion object {
        fun of(top: Boolean, bottom: Boolean) = if (top) { if (bottom) WHOLE else TOP } else if (bottom) BOTTOM else MIDDLE
    }
}

internal val LocalTranscriptCardEnds = compositionLocalOf { TranscriptCardEnds(true, true) }

internal data class TranscriptRow(
    val key: String,
    val messageIndex: Int,
    val section: ResponseMessageSection,
    val group: ResponseProcessGroup? = null,
    val loadMore: Boolean = false,
    val markdownSlice: TranscriptMarkdownSlice? = null,
    val preparingMarkdown: Boolean = false,
    /** Opens (closes) the card its turn shares; only those rows round the card off. */
    val cardFirst: Boolean = true,
    val cardLast: Boolean = true,
    val cardKey: String? = null,
    val loadEarlier: Boolean = false,
    /** See [replyCardEnds]. */
    val reply: ReplyCardEnds? = null,
)

/**
 * Mark which rows open and close the card their turn shares.
 *
 * One turn is drawn as one card: the rows carrying its content keep square corners and close spacing
 * so the whole reply reads as a single block, and only the first and last of those rows round the
 * card off. A row that belongs to no turn — a plain message, a card still waiting for a reply — is a
 * block of its own. The summary row stays out of this: it renders the identity, not the card.
 */
internal fun withCardEnds(rows: List<TranscriptRow>, replies: Array<ReplyCardEnds?>? = null): List<TranscriptRow> =
    rows.mapIndexed { index, row ->
        val reply = replies?.get(index)
        if (row.section == ResponseMessageSection.HEADER) return@mapIndexed if (reply == null) row else row.copy(reply = reply)
        val block = row.cardKey ?: row.group?.key?.toString() ?: "index:${row.messageIndex}"
        val previous =
            rows.getOrNull(index - 1)?.takeIf { it.section != ResponseMessageSection.HEADER }
        val next = rows.getOrNull(index + 1)?.takeIf { it.section != ResponseMessageSection.HEADER }
        row.copy(
            cardFirst = previous == null || (previous.cardKey ?: previous.group?.key?.toString() ?: "index:${previous.messageIndex}") != block,
            cardLast = next == null || (next.cardKey ?: next.group?.key?.toString() ?: "index:${next.messageIndex}") != block,
            reply = reply,
        )
    }

/**
 * The developer view draws a whole reply as one card, from its name to its last words: every step,
 * every part it was sent in, and the subagents' messages that came meanwhile. A message from anyone
 * else in between ends the card; what Orbit writes after it starts a new one. For each row, its
 * place in such a card, or null outside one.
 */
internal fun replyCardEnds(rows: List<TranscriptRow>, messages: List<ChatMessage>): Array<ReplyCardEnds?> {
    val inside = BooleanArray(rows.size)
    val opens = BooleanArray(rows.size)
    // The last row of the open card, and the last message Orbit wrote in it; null while none is open.
    var last: TranscriptRow? = null
    var said: ChatMessage? = null
    rows.forEachIndexed { index, row ->
        // Draws nothing: the card goes on past it.
        if (row.loadMore) return@forEachIndexed
        // Null for the bar of a fold whose own reply is not loaded.
        val message = messages.getOrNull(row.messageIndex)
        val sameTurn = last != null && row.cardKey != null && row.cardKey == last?.cardKey
        if (message != null && message.displayMode.isCollaborationEvent) {
            inside[index] = sameTurn
            last = if (sameTurn) row else null
        } else if (message == null || message.sender == "ai") {
            inside[index] = true
            opens[index] = last == null || !(sameTurn || message != null && (last?.messageIndex == row.messageIndex ||
                said?.let { OrbitMessageBreaks.isPartOf(message, it) } == true))
            last = row
            said = message
        } else last = null
    }
    val ends = arrayOfNulls<ReplyCardEnds>(rows.size)
    var goesOn = false
    for (index in rows.indices.reversed()) {
        if (rows[index].loadMore) continue
        if (inside[index]) ends[index] = ReplyCardEnds.of(opens[index], !goesOn)
        goesOn = inside[index] && !opens[index]
    }
    return ends
}

/**
 * For a card closed by a later part of a reply sent as several messages (`<message_break/>`), the
 * index of the first part, which holds the reply's totals; the later parts carry none. Only a first
 * part drawn in the same card counts, so the totals are never shown twice.
 */
internal fun splitReplyStatsSources(rows: List<TranscriptRow>, messages: List<ChatMessage>): Map<Int, Int> {
    var cardOf: HashMap<Int, String?>? = null
    // Each message's first part, worked out once in one pass when the first split reply turns up.
    var heads: IntArray? = null
    val sources = HashMap<Int, Int>()
    rows.forEach { row ->
        val index = row.messageIndex
        if (!row.cardLast || index <= 0 || index >= messages.size || index in sources) return@forEach
        if (!OrbitMessageBreaks.isPartOf(messages[index], messages[index - 1])) return@forEach
        val firstParts = heads ?: IntArray(messages.size).also { found ->
            for (i in found.indices) {
                found[i] = if (i > 0 && OrbitMessageBreaks.isPartOf(messages[i], messages[i - 1])) found[i - 1] else i
            }
            heads = found
        }
        val head = firstParts[index]
        val cards = cardOf ?: HashMap<Int, String?>().also { map ->
            rows.forEach { if (it.messageIndex >= 0 && it.messageIndex !in map) map[it.messageIndex] = it.cardKey }
            cardOf = map
        }
        if (head in cards && cards[head] == row.cardKey) sources[index] = head
    }
    return sources
}

/** Drawing continuity also applies while the turn is streaming, before a collapse group exists. */
private fun transcriptCardKeys(messages: List<ChatMessage>): Array<String?> {
    val keys = arrayOfNulls<String>(messages.size)
    fun assistantKey(row: ChatMessage) =
        if (row.sentAt > 0) "turn:${row.sentAt}" else "message:${row.timestamp}"
    var previousIntermediate: String? = null
    for ((index, message) in messages.withIndex()) {
        if (message.sender == "ai") keys[index] = assistantKey(message)
        else if (message.displayMode.isCollaborationEvent) keys[index] = previousIntermediate
        if (!message.displayMode.isCollaborationEvent) {
            previousIntermediate = keys[index]?.takeIf {
                message.displayMode != com.ai.assistance.operit.data.model.ChatMessageDisplayMode.NORMAL
            }
        }
    }
    var nextAssistant: String? = null
    for (index in messages.indices.reversed()) {
        if (!messages[index].displayMode.isCollaborationEvent) nextAssistant = keys[index]
        else if (keys[index] == null) keys[index] = nextAssistant
    }
    return keys
}

/** Summary keys survive body paging and completion, unlike the first visible process message. */
internal fun transcriptRows(
    messages: List<ChatMessage>,
    state: ResponseProcessState,
): List<TranscriptRow> {
    val keys = transcriptCardKeys(messages)
    return buildList<TranscriptRow> {
        val occurrences = mutableMapOf<Long, Int>()
        messages.forEachIndexed { index, message ->
            val occurrence = occurrences.getOrDefault(message.timestamp, 0)
            occurrences[message.timestamp] = occurrence + 1
            val messageKey = "message:${message.timestamp}" + if (occurrence == 0) "" else ":$occurrence"
            val group = state.groups[index]
            if (group == null) {
                add(TranscriptRow(messageKey, index, ResponseMessageSection.ALL))
            } else {
                if (index == group.firstIndex && state.showSummary) {
                    add(TranscriptRow("process:${group.key}", group.headerIndex, ResponseMessageSection.HEADER, group))
                }
                if (state.isExpanded(group.key) || index == group.finalIndex) {
                    if (index == group.firstIndex && state.isExpanded(group.key) && state.hasEarlier(group.key)) {
                        add(TranscriptRow("earlier:${group.key}", -1, ResponseMessageSection.BODY, group,
                            loadMore = true, loadEarlier = true))
                    }
                    if (index == group.finalIndex && state.isExpanded(group.key) && state.hasMore(group.key)) {
                        add(TranscriptRow("more:${group.key}", -1, ResponseMessageSection.BODY, group, true))
                    }
                    add(TranscriptRow(messageKey, index,
                        if (state.showSummary) ResponseMessageSection.BODY else ResponseMessageSection.ALL, group))
                }
            }
        }
    }.map { row -> row.copy(cardKey = row.group?.key?.let { "group:$it" } ?: keys.getOrNull(row.messageIndex)) }
}

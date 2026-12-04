package com.ai.assistance.operit.services.core

import com.ai.assistance.operit.data.model.ChatMessage

/** Visible message timestamps only. No message bodies or screen objects survive navigation here. */
internal object TranscriptViewport {
    private val ranges = LinkedHashMap<String, LongRange>()
    private val selectors = mutableMapOf<String, Int>()

    @Synchronized fun beginSelection(id: String) { selectors[id] = (selectors[id] ?: 0) + 1 }
    @Synchronized fun endSelection(id: String) {
        val count = selectors[id] ?: return
        if (count == 1) selectors.remove(id) else selectors[id] = count - 1
    }
    @Synchronized fun selecting(id: String) = id in selectors

    @Synchronized fun get(chatId: String): LongRange? = ranges[chatId]

    @Synchronized fun record(chatId: String, range: LongRange) {
        if (ranges[chatId] == range) return
        ranges.remove(chatId)
        ranges[chatId] = range
        if (ranges.size > 100) ranges.remove(ranges.keys.first())
    }
}

// Keep an overlap on either side of the page trigger so prepending/eviction cannot remove
// the measured anchor. A page size in user turns alone does not bound a tool-heavy conversation.
internal const val TRANSCRIPT_PAGE_ROWS = 48
internal const val TRANSCRIPT_WINDOW_ROWS = TRANSCRIPT_PAGE_ROWS * 3

internal fun canPrefetchTranscriptPage(
    request: Pair<Int, Long>, previous: Pair<Int, Long>?, pagesWithoutMovement: Int, hiddenSteps: Set<Long>,
): Boolean = request != previous && (pagesWithoutMovement < 3 || request.second in hiddenSteps)

/** Appending to a known window preserves its older boundary (including any eviction).
 * Only the first row of a fresh window needs an indexed lookup on both sides. */
internal suspend fun appendedTranscriptFlags(
    wasEmpty: Boolean, hadOlder: Boolean,
    beforeFirst: suspend () -> Boolean, afterLast: suspend () -> Boolean,
): Pair<Boolean, Boolean> = (hadOlder || (wasEmpty && beforeFirst())) to afterLast()

/** Final answers needed to present a physical page as folded reply processes. */
internal fun missingProcessFinals(structure: TranscriptStructure, timestamps: Set<Long>): List<Long> =
    timestamps.mapNotNull { structure.turnByTimestamp[it]?.finalTimestamp }
        .distinct().filterNot { it in timestamps }

internal fun appendToReadingWindow(rows: List<ChatMessage>, timestamp: Long, viewport: LongRange?): Boolean {
    if (rows.isEmpty()) return true
    if (timestamp <= rows.last().timestamp) return false
    return rows.size < TRANSCRIPT_PAGE_ROWS || viewport == null ||
        viewport.last >= rows[rows.size - TRANSCRIPT_PAGE_ROWS / 2].timestamp
}

internal fun processPage(turn: TranscriptTurn, present: Set<Long>, earlier: Boolean): List<Long> {
    val steps = turn.steps
    val first = present.asSequence().filter { it != turn.finalTimestamp && it in turn.memberTimestamps }.minOrNull()
    val firstIndex = first?.let { steps.binarySearch(it) } ?: 0
    if (earlier) return steps.subList((firstIndex - 32).coerceAtLeast(0), firstIndex)
    return buildList {
        for (i in firstIndex until steps.size) {
            if (steps[i] !in present) add(steps[i])
            if (size == 32) break
        }
    }
}

internal fun boundProcessBodies(
    messages: List<ChatMessage>, turn: TranscriptTurn, earlier: Boolean, visible: LongRange?,
): List<ChatMessage> {
    val members = messages.filter { it.timestamp != turn.finalTimestamp && it.timestamp in turn.memberTimestamps }
    if (members.size <= TRANSCRIPT_WINDOW_ROWS) return messages
    val firstVisible = members.indexOfFirst { visible != null && it.timestamp in visible }
    val lastVisible = members.indexOfLast { visible != null && it.timestamp in visible }
    val start = when {
        firstVisible < 0 -> if (earlier) 0 else members.size - TRANSCRIPT_WINDOW_ROWS
        earlier -> (lastVisible - TRANSCRIPT_WINDOW_ROWS + 1).coerceIn(0, firstVisible)
        else -> minOf(firstVisible, members.size - TRANSCRIPT_WINDOW_ROWS)
    }
    val low = members[start].timestamp
    val high = members[start + TRANSCRIPT_WINDOW_ROWS - 1].timestamp
    return messages.filter { row ->
        row.timestamp == turn.finalTimestamp || row.timestamp !in turn.memberTimestamps ||
            row.timestamp in low..high
    }
}

internal fun boundedTranscriptRows(
    messages: List<ChatMessage>,
    structure: TranscriptStructure,
    physical: Boolean,
    older: Boolean,
    viewport: LongRange?,
): List<ChatMessage> {
    val ordered = if ((1 until messages.size).any { messages[it - 1].timestamp > messages[it].timestamp })
        messages.sortedBy { it.timestamp } else messages
    val logical = if (physical) ordered else ordered.filter {
        (structure.turnByTimestamp[it.timestamp]?.finalTimestamp ?: it.timestamp) == it.timestamp
    }
    if (logical.isEmpty()) return ordered
    val pages = if (older) takeOldestDisplayPages(logical, 3).take(TRANSCRIPT_WINDOW_ROWS)
        else takeNewestDisplayPages(logical, 3).takeLast(TRANSCRIPT_WINDOW_ROWS)
    val visible = viewport?.takeUnless { it.isEmpty() }?.let { range ->
        val a = if (physical) range.first else structure.turnByTimestamp[range.first]?.finalTimestamp ?: range.first
        val b = if (physical) range.last else structure.turnByTimestamp[range.last]?.finalTimestamp ?: range.last
        minOf(a, b)..maxOf(a, b)
    }
    var start = logical.indexOfFirst { it.timestamp == pages.first().timestamp }
    var end = logical.indexOfLast { it.timestamp == pages.last().timestamp }
    if (visible != null) {
        val firstVisible = logical.indexOfFirst { it.timestamp in visible }
        val lastVisible = logical.indexOfLast { it.timestamp in visible }
        if (firstVisible >= 0) {
            start = minOf(start, firstVisible)
            end = maxOf(end, lastVisible)
            val budget = TRANSCRIPT_WINDOW_ROWS
            if (end - start + 1 > budget) {
                start = if (older) (lastVisible - budget + 1).coerceIn(start, firstVisible)
                    else minOf(firstVisible, end - budget + 1)
                end = start + budget - 1
            }
        }
    }
    val first = logical[start].timestamp
    val last = logical[end].timestamp
    return ordered.filter {
        val owner = if (physical) it.timestamp else structure.turnByTimestamp[it.timestamp]?.finalTimestamp ?: it.timestamp
        owner in first..last
    }
}

/** Paging expands the loaded range; concurrent in-memory updates win over the fetched page. */
internal fun mergeLoadedTranscriptMessages(
    current: List<ChatMessage>,
    incoming: List<ChatMessage>,
): List<ChatMessage> =
    (incoming + current).associateBy { it.timestamp }.values.sortedBy { it.timestamp }

/** The discarded page was entirely invisible. Keep its live tail and anything arriving during IO. */
internal fun backfillHiddenPage(current: List<ChatMessage>, older: List<ChatMessage>, tail: Long): List<ChatMessage> =
    mergeLoadedTranscriptMessages(current.filter { it.timestamp >= tail || it.contentStream != null }, older)

/** Keep the fetched edge and measured anchor when hidden steps separate them. The opposite edge
 * remains a cursor. A row updated while the page was read is re-evaluated by the UI. */
internal fun mergeOrbitPage(
    merged: List<ChatMessage>, structure: TranscriptStructure, hidden: Map<Long, ChatMessage>, viewport: LongRange?,
    older: Boolean,
): List<ChatMessage> {
    val oppositeEdge = if (older) merged.lastOrNull()?.timestamp else merged.firstOrNull()?.timestamp
    val visibleAndIncoming = merged.filter {
        val awayFromPage = viewport != null &&
            (if (older) it.timestamp >= viewport.first else it.timestamp <= viewport.last)
        awayFromPage || it.timestamp == oppositeEdge || it.contentStream != null || hidden[it.timestamp] !== it
    }
    return boundedTranscriptRows(visibleAndIncoming, structure, true, older, viewport)
}

/** Keep loaded history across refreshes, without restoring deleted bodies from stale memory. */
internal fun retainedTranscriptReloadTimestamps(
    structure: TranscriptStructure,
    loaded: List<Long>,
    hasNewer: Boolean,
    physical: Boolean = false,
): List<Long> {
    if (loaded.isEmpty()) return emptyList()
    val loadedSet = loaded.toHashSet()
    val start = loaded.min()
    val end = loaded.max()
    val logical = if (physical) structure.rows else structure.topLevelRows
    // A physical window may bridge pages of verified hidden steps. Reload just the bodies it
    // actually holds. Add one adjacent page at most when writes arrived while it was at the tail.
    val topLevel = if (physical) emptySet() else logical.asSequence()
        .filter { it.timestamp in start..end }.map { it.timestamp }.toSet()
    val appended = if (hasNewer) emptySet() else logical.asSequence().filter { it.timestamp > end }
        .take(TRANSCRIPT_PAGE_ROWS).map { it.timestamp }.toSet()
    return structure.rows.filter { it.timestamp in loadedSet || it.timestamp in topLevel || it.timestamp in appended }
        .map { it.timestamp }
}

/**
 * The developer view of an Orbit chat shares Orbit's window, which drops the rows Orbit does not
 * draw (a task's hidden wake-up message, a quiet reply) once it pages past them, though its first
 * and last rows still reach across them. This is that window made whole again: its rows plus every
 * missing standalone row between them (steps inside a reply load with their process), cut to
 * [TRANSCRIPT_WINDOW_ROWS] around [viewport] (the newest without one), so paging carries on from its
 * edges. What is on screen is never cut, up to [DEVELOPER_SCREEN_ROWS]: rows Orbit draws next to each
 * other may have many hidden ones between them. Null when nothing is missing.
 */
internal fun developerWindowTimestamps(structure: TranscriptStructure, loaded: List<Long>, viewport: LongRange?): List<Long>? {
    if (loaded.isEmpty()) return null
    val loadedSet = loaded.toHashSet()
    val low = loaded.min()
    val high = loaded.max()
    val top = structure.topLevelRows
    var i = top.binarySearchBy(low) { it.timestamp }.let { if (it < 0) -it - 1 else it }
    val all = ArrayList<Long>(loadedSet)
    var missing = false
    while (i < top.size && top[i].timestamp <= high) {
        val at = top[i].timestamp
        if (at !in loadedSet) { all += at; missing = true }
        i++
    }
    if (!missing) return null
    all.sort()
    if (all.size <= TRANSCRIPT_WINDOW_ROWS) return all
    val visible = viewport?.takeUnless { it.isEmpty() }
    val firstVisible = visible?.let { range -> all.indexOfFirst { it in range } } ?: -1
    val start = if (firstVisible < 0) all.size - TRANSCRIPT_WINDOW_ROWS else {
        val lastVisible = all.indexOfLast { it in visible!! }
        val shown = lastVisible - firstVisible + 1
        if (shown > TRANSCRIPT_WINDOW_ROWS) {
            return ArrayList(all.subList(firstVisible, firstVisible + minOf(shown, DEVELOPER_SCREEN_ROWS)))
        }
        val spare = TRANSCRIPT_WINDOW_ROWS - shown
        (firstVisible - spare / 2).coerceIn(0, all.size - TRANSCRIPT_WINDOW_ROWS)
    }
    // A copy, so the whole list does not stay alive with it.
    return ArrayList(all.subList(start, start + TRANSCRIPT_WINDOW_ROWS))
}

/** At most this many rows are kept for what is on screen in [developerWindowTimestamps]. */
internal const val DEVELOPER_SCREEN_ROWS = TRANSCRIPT_WINDOW_ROWS * 4

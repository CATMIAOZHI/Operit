package com.ai.assistance.operit.ui.features.chat.components

import androidx.compose.foundation.interaction.collectIsDraggedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListState
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.lazy.layout.LazyLayoutCacheWindow
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.filled.ArrowDownward
import androidx.compose.material.icons.filled.KeyboardArrowDown
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.nestedscroll.NestedScrollConnection
import androidx.compose.ui.input.nestedscroll.NestedScrollSource
import androidx.compose.ui.input.nestedscroll.nestedScroll
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.isTraversalGroup
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.ai.assistance.operit.R
import com.ai.assistance.operit.data.model.ChatMessage
import com.ai.assistance.operit.data.model.ChatMessageLocatorPreview
import com.ai.assistance.operit.ui.common.markdown.LocalResponseProcessExpanded
import com.ai.assistance.operit.ui.common.markdown.ResponseActivityHeader
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.filterNotNull
import androidx.compose.foundation.gestures.scrollBy
import androidx.compose.ui.layout.positionInRoot
import androidx.compose.ui.layout.onPlaced
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch
import androidx.compose.foundation.gestures.stopScroll
import kotlinx.coroutines.withTimeoutOrNull
import androidx.compose.ui.platform.LocalContext
import com.ai.assistance.operit.ui.common.markdown.LocalTranscriptMarkdownSlice
import com.ai.assistance.operit.ui.common.markdown.LocalVoiceScope
import com.ai.assistance.operit.ui.common.markdown.VoiceScope
import com.ai.assistance.operit.ui.common.markdown.stopVoiceIn
import com.ai.assistance.operit.ui.common.markdown.liveTranscriptDocuments
import com.ai.assistance.operit.ui.common.markdown.prepareTranscriptMarkdown
import com.ai.assistance.operit.data.preferences.DisplayPreferencesManager
import com.ai.assistance.operit.data.preferences.UserPreferencesManager
import com.ai.assistance.operit.data.preferences.ToolCollapseMode
import com.ai.assistance.operit.ui.features.chat.components.part.ThinkToolsXmlNodeGrouper
import com.ai.assistance.operit.ui.features.chat.components.style.bubble.LocalBubbleAiRenderSettings
import com.ai.assistance.operit.ui.features.chat.components.style.bubble.rememberBubbleAiRenderSettings
import androidx.compose.ui.text.rememberTextMeasurer
import com.ai.assistance.operit.ui.common.markdown.LocalTranscriptTextMeasurer
import com.ai.assistance.operit.services.core.canPrefetchTranscriptPage

private data class TranscriptBookmark(val key: String, val offset: Int, val timestamp: Long?, val lastTimestamp: Long?)
private object TranscriptBookmarks {
    private val entries = LinkedHashMap<String, TranscriptBookmark>()
    fun get(chatId: String) = entries[chatId]
    fun put(chatId: String, value: TranscriptBookmark) {
        entries.remove(chatId)
        entries[chatId] = value
        if (entries.size > 100) entries.remove(entries.keys.first())
        value.timestamp?.let { first ->
            val last = value.lastTimestamp ?: first
            com.ai.assistance.operit.services.core.TranscriptViewport.record(chatId, minOf(first, last)..maxOf(first, last))
        }
    }
}

@Composable
@OptIn(ExperimentalFoundationApi::class)
internal fun VirtualTranscript(
    chatId: String,
    messages: List<ChatMessage>,
    process: ResponseProcessState,
    following: Boolean,
    onFollowingChange: ((Boolean) -> Unit)?,
    hasOlder: Boolean,
    hasNewer: Boolean,
    loadingPage: Boolean,
    onOlder: ((preserveTail: Boolean, hiddenSteps: Set<Long>) -> Unit)?,
    onNewer: ((hiddenSteps: Set<Long>) -> Unit)?,
    onLatest: (() -> Unit)?,
    loadLocator: (suspend (String, String) -> List<ChatMessageLocatorPreview>)?,
    reveal: (suspend (Long) -> Boolean)?,
    onFavorite: ((Long, Boolean) -> Unit)?,
    textColor: Color,
    /** Behind a reply in Orbit's developer view. */
    replyColor: Color,
    horizontalPadding: Dp,
    topPadding: Dp,
    bottomPadding: Dp,
    modifier: Modifier,
    renderMessage: @Composable (Int) -> Unit,
    footer: @Composable () -> Unit,
    splitMarkdown: Boolean = true,
    skipMessage: ((ChatMessage) -> Boolean)? = null,
    /** Messages are being picked: the window keeps every row it loads, so it asks for no page itself. */
    selecting: Boolean = false,
    // True while something drawn at the top of a row (a model switch line) is still being read;
    // returning to a saved place waits for it, so the reply there is not pushed down after.
    holdRestore: Boolean = false,
) {
    if (!process.ready) {
        Box(modifier) { CircularProgressIndicator(Modifier.align(Alignment.Center)) }
        return
    }
    val context = LocalContext.current
    val displayPreferences = remember(context) { DisplayPreferencesManager.getInstance(context) }
    val userPreferences = remember(context) { UserPreferencesManager.getInstance(context) }
    val runRepository = remember(context) {
        com.ai.assistance.operit.data.repository.SubagentRunRepository.getInstance(context)
    }
    val inheritedSnapshot = LocalTranscriptRuns.current?.takeIf { it.chatId == chatId }
    val runSnapshot = inheritedSnapshot ?: key(chatId, runRepository) {
        val runs = remember { runRepository.observeSummariesByParentChatId(chatId) }
            .collectAsState(initial = emptyList())
        remember { TranscriptRunSnapshot(chatId, runs) }
    }
    // Voice started in this chat keeps playing while scrolled away and stops when the chat goes
    // (another chat, another page, the app lock).
    val voiceScope = remember(chatId) { VoiceScope() }
    DisposableEffect(voiceScope) { onDispose { stopVoiceIn(voiceScope) } }
    val toolModeValue by remember(displayPreferences) {
        displayPreferences.toolCollapseMode.map { it as ToolCollapseMode? }
    }.collectAsState(initial = TranscriptDisplayCache.toolMode)
    val showThinkingValue by remember(userPreferences) {
        userPreferences.showThinkingProcess.map { it as Boolean? }
    }.collectAsState(initial = TranscriptDisplayCache.showThinking)
    val collapseValue by remember(displayPreferences) {
        displayPreferences.collapseCompletedProcess.map { it as Boolean? }
    }.collectAsState(initial = TranscriptDisplayCache.collapse)
    val bubbleSettings = rememberBubbleAiRenderSettings()
    val toolLabelTextMeasurer = rememberTextMeasurer(cacheSize = 256)
    if (toolModeValue == null || showThinkingValue == null || collapseValue == null || bubbleSettings == null) {
        Box(modifier) { CircularProgressIndicator(Modifier.align(Alignment.Center)) }
        return
    }
    TranscriptDisplayCache.toolMode = toolModeValue
    TranscriptDisplayCache.showThinking = showThinkingValue
    TranscriptDisplayCache.collapse = collapseValue
    val toolMode = toolModeValue!!
    // Orbit's developer view shows all of Orbit's thinking, whatever the display setting.
    val devView = LocalShowHiddenChatRows.current
    val showThinking = showThinkingValue!! || devView
    val collapse = collapseValue!!
    val grouper = remember(toolMode, showThinking) { ThinkToolsXmlNodeGrouper(showThinking, toolCollapseMode = toolMode) }
    // Prepared replies are kept per way of grouping. Orbit's developer view groups with thinking
    // shown, so going to Orbit's look and back finds its long replies already split into the same
    // rows instead of preparing them again from nothing. A grouping not in use keeps only the
    // replies that were around the screen when it was left.
    val documentsByGrouping = remember(chatId) {
        HashMap<Pair<ToolCollapseMode, Boolean>, HashMap<Long, TranscriptDocumentEntry>>()
    }
    val nearbyByGrouping = remember(chatId) { HashMap<Pair<ToolCollapseMode, Boolean>, Set<Long>>() }
    var documentsVersion by remember(chatId) { mutableIntStateOf(0) }
    val grouping = toolMode to showThinking
    val documents = remember(grouping, documentsByGrouping) {
        documentsByGrouping.getOrPut(grouping) { HashMap() }
    }
    LaunchedEffect(chatId, grouping) {
        documentsByGrouping.forEach { (other, cached) ->
            if (other == grouping) return@forEach
            val nearby = nearbyByGrouping[other].orEmpty()
            val it = cached.keys.iterator()
            while (it.hasNext()) {
                val timestamp = it.next()
                // A long reply still being written is kept too, so coming back to it does not start over.
                if (timestamp !in nearby && cached[timestamp]?.stream?.get() == null) it.remove()
            }
        }
    }
    // Skipped rows are dropped before cards are formed, and each remaining row is a card of its own,
    // so a hidden step never squares off or merges the bubbles around it.
    val expandedIds = TranscriptExpansionState.expandedIds(chatId)
    val groupKeys = remember(process.groups) { process.groups.values.mapTo(hashSetOf()) { it.key } }
    val expandedProcesses = if (groupKeys.isEmpty()) emptySet() else groupKeys.filterTo(hashSetOf(), process.isExpanded)
    val incomplete = if (groupKeys.isEmpty()) emptySet() else groupKeys.filterTo(hashSetOf(), process.hasMore)
    val earlierProcesses = if (groupKeys.isEmpty()) emptySet() else groupKeys.filterTo(hashSetOf(), process.hasEarlier)
    val baseRows = remember(messages, process.groups, process.showSummary, expandedProcesses, incomplete, earlierProcesses, skipMessage) {
        val all = transcriptRows(messages, process)
        if (skipMessage == null) all
        // Rows without a message (a page's "more" link) are part of the hidden steps too.
        else all.filter { row -> messages.getOrNull(row.messageIndex)?.let { !skipMessage(it) } == true }
            .map { it.copy(cardKey = it.key) }
    }
    val currentFollowingChange by rememberUpdatedState(onFollowingChange)
    val toggleExpansion = remember(chatId) {
        { id: String ->
            currentFollowingChange?.invoke(false)
            TranscriptExpansionState.toggle(chatId, id)
        }
    }
    // Replies being written, which the developer view draws in blocks like finished ones, and those
    // of them that were already long when first seen: these wait for their earlier part to be read,
    // each time the view is opened anew.
    val liveReplies = remember(messages, devView, splitMarkdown) {
        if (devView && splitMarkdown) messages.filter(::canFollowTranscriptMessage) else emptyList()
    }
    val longHistory = remember(liveReplies.map { it.contentStream }) {
        liveReplies.filter { hasLongTranscriptHistory(it.contentStream!!) }.mapTo(hashSetOf()) { it.timestamp }
    }
    val caughtUp = remember(chatId, grouper, devView) {
        java.util.Collections.newSetFromMap(java.util.WeakHashMap<com.ai.assistance.operit.util.stream.Stream<String>, Boolean>())
    }
    val behind = remember(liveReplies, longHistory, caughtUp, documentsVersion) {
        liveReplies.filter { it.timestamp in longHistory && it.contentStream !in caughtUp }.mapTo(hashSetOf()) { it.timestamp }
    }
    val rows = remember(baseRows, messages, grouping, documentsVersion, splitMarkdown, collapse, expandedIds, expandedProcesses, devView) {
        transcriptMarkdownRows(baseRows, messages, documents, splitMarkdown, collapse,
            { it in expandedIds },
            toggleExpansion,
            { it in expandedProcesses },
            developer = devView,
            behind = behind)
    }
    // With every row a card of its own, each part closes its own card and nothing is borrowed.
    val splitStatsSources =
        if (skipMessage != null) emptyMap() else remember(rows, messages) { splitReplyStatsSources(rows, messages) }
    val bookmark = remember(chatId) { TranscriptBookmarks.get(chatId) }
    var restoring by remember(chatId) { mutableStateOf(bookmark != null) }
    var restoreUnavailable by remember(chatId) { mutableStateOf(false) }
    val restoreTimestamp = bookmark?.timestamp
    // Whether the saved place is on the page the chat opened with. Only then does the return wait
    // for the switch lines, under a cover lifted once the place is set (or after a short time);
    // a place on another page returns as it always did. Fixed when the chat opens.
    val restoreOnPage = remember(chatId) { bookmark != null && rows.any { it.key == bookmark.key } }
    // A saved row hidden in this look (shown only in the developer view) opens on the nearest shown row.
    val openingIndex = remember(chatId) {
        val exact = rows.indexOfFirst { it.key == bookmark?.key }
        if (exact >= 0 || bookmark == null) exact
        else messages.indexOfFirst { it.timestamp == bookmark.timestamp }.takeIf { it >= 0 }
            ?.let { nearestShownRow(rows, it) } ?: -1
    }
    var restoreCoverExpired by remember(chatId) { mutableStateOf(false) }
    LaunchedEffect(chatId) {
        if (restoreOnPage) {
            kotlinx.coroutines.delay(800)
            restoreCoverExpired = true
        }
    }
    val listState = remember(chatId) {
        LazyListState(
            cacheWindow = LazyLayoutCacheWindow(aheadFraction = 1f, behindFraction = 1f),
            firstVisibleItemIndex = openingIndex.coerceAtLeast(0),
            // The saved markdown slice may not exist until preparation finishes; when its row is
            // already here, start at the saved offset so the first frame is the saved place.
            firstVisibleItemScrollOffset = if (rows.any { it.key == bookmark?.key }) bookmark?.offset ?: 0 else 0,
        )
    }
    val scope = rememberCoroutineScope()
    /** Counts the reader's drags, so a jump or a return still waiting for its page gives way to one. */
    var userDrags by remember(chatId) { mutableStateOf(0) }
    // Orbit's developer view draws this chat with more rows than Orbit's own look. Each look keeps
    // the row it was on and whether it was following the newest message, so going to the other look
    // and back lands where it was. Read without observing, so scrolling never recomposes this.
    val look = LocalOrbitChatLook.current
    val lookAnchors = remember(chatId) { HashMap<Boolean, Triple<Any?, Int, Boolean>>() }
    val shownLook = remember(chatId) { booleanArrayOf(look) }
    val rowsForLook by rememberUpdatedState(rows)
    val behindForLook by rememberUpdatedState(behind)
    val followingForLook by rememberUpdatedState(following)
    if (shownLook[0] != look) {
        androidx.compose.runtime.snapshots.Snapshot.withoutReadObservation {
            val first = listState.firstVisibleItemIndex
            val row = listState.layoutInfo.visibleItemsInfo.firstOrNull { it.index == first }
            lookAnchors[shownLook[0]] = Triple(row?.key, listState.firstVisibleItemScrollOffset, followingForLook)
        }
        shownLook[0] = look
    }
    LaunchedEffect(chatId, look) {
        val anchor = lookAnchors[look] ?: return@LaunchedEffect
        val (key, offset, wasFollowing) = anchor
        val drags = userDrags
        try {
            // Following again goes to the newest message by itself; otherwise stop following first,
            // so it does not pull the list away from the row being restored.
            onFollowingChange?.invoke(wasFollowing)
            if (wasFollowing || key == null) return@LaunchedEffect
            // First the old follow has to be gone, or it would pull the list back to the newest message.
            withTimeoutOrNull(1_500) { snapshotFlow { followingForLook }.first { !it } } ?: return@LaunchedEffect
            // A long reply being written is only a placeholder until it is read up to now, however
            // long that takes; the reader scrolling meanwhile keeps the place scrolled to.
            snapshotFlow { behindForLook.isEmpty() || userDrags != drags }.first { it }
            // The row may still be preparing; wait a little for it, giving up if the reader scrolls.
            withTimeoutOrNull(1_500) {
                snapshotFlow { rowsForLook.indexOfFirst { it.key == key } }.first { it >= 0 || userDrags != drags }
            } ?: return@LaunchedEffect
            // A scroll of the list's own may still be running out.
            snapshotFlow { listState.isScrollInProgress }.first { !it }
            val index = rowsForLook.indexOfFirst { it.key == key }
            if (userDrags == drags && index >= 0) listState.scrollToItem(index, offset)
        } finally {
            // A newer anchor saved while this waited is left for its own restore.
            if (lookAnchors[look] === anchor) lookAnchors.remove(look)
        }
    }
    val dragging by listState.interactionSource.collectIsDraggedAsState()
    var direction by remember(chatId) { mutableStateOf(0) }
    // A system long screenshot is scrolling the list (see LongScreenshotBridgeView).
    var capturing by remember(chatId) { mutableStateOf(false) }
    var lastPageRequest by remember(chatId) { mutableStateOf<Pair<Int, Long>?>(null) }
    var pagesWithoutMovement by remember(chatId) { mutableStateOf(0) }
    // Each new drag may ask for a page again, even when the list already rests at the edge and
    // nothing else the page request watches has changed.
    var pageRetry by remember(chatId) { mutableStateOf(0) }
    LaunchedEffect(dragging) {
        if (dragging) {
            lastPageRequest = null
            pagesWithoutMovement = 0
            pageRetry++
        }
    }
    var pendingJump by remember(chatId) { mutableStateOf<Long?>(null) }
    /** For a jump to a picture or card bubble: the jump's message time and that bubble's key. */
    var pendingPiece by remember(chatId) { mutableStateOf<Pair<Long, String>?>(null) }
    /** The jump that already asked for the page after its target, so it asks once. */
    var jumpTopUp by remember(chatId) { mutableStateOf<Long?>(null) }
    /** The search jump being loaded and the drag count when it came. */
    var requestDrags by remember(chatId) { mutableStateOf<Pair<Long, Int>?>(null) }
    /** Changes with every search jump, so a new one to the same message replaces the one before. */
    var jumpToken by remember(chatId) { mutableStateOf(0L) }
    val pieceSpot = remember(chatId) { OrbitPieceSpot() }
    val listPlacement = remember { arrayOfNulls<androidx.compose.ui.layout.LayoutCoordinates>(1) }
    val topPaddingPx = with(androidx.compose.ui.platform.LocalDensity.current) { topPadding.toPx() }
    val currentRows by key(chatId) { rememberUpdatedState(rows) }
    val currentBaseRows by rememberUpdatedState(baseRows)
    val currentMessages by key(chatId) { rememberUpdatedState(messages) }
    val currentReveal by rememberUpdatedState(reveal)
    val prepareCandidates by remember(listState, grouper, devView) { derivedStateOf {
        // The map itself is not observed; this says that it changed.
        documentsVersion
        val visibleItems = listState.layoutInfo.visibleItemsInfo
        val indices = HashSet<Int>(visibleItems.size * 2)
        for (item in visibleItems) {
            val msgIdx = currentRows.getOrNull(item.index)?.messageIndex ?: -1
            if (msgIdx >= 0) indices.add(msgIdx)
        }
        var minPos = Int.MAX_VALUE
        var maxPos = -1
        for (pos in currentBaseRows.indices) {
            if (currentBaseRows[pos].messageIndex in indices) {
                if (pos < minPos) minPos = pos
                if (pos > maxPos) maxPos = pos
            }
        }
        val first = (if (minPos == Int.MAX_VALUE) 0 else minPos).minus(3).coerceAtLeast(0)
        val last = (if (maxPos < 0) 0 else maxPos).plus(3).coerceAtMost(currentBaseRows.lastIndex)
        val nearby = if (last < first) emptyList() else currentBaseRows.subList(first, last + 1)
            .filter { it.section != ResponseMessageSection.HEADER }
            .mapNotNull { currentMessages.getOrNull(it.messageIndex) }
        val restoreMessage = if (restoring) currentMessages.firstOrNull { it.timestamp == restoreTimestamp } else null
        (listOfNotNull(restoreMessage) + nearby)
            .filter { canSplitTranscriptMessage(it) ||
                devView && followedTranscriptMessage(it, documents[it.timestamp]) }
            .distinctBy { it.timestamp }
            .map { it.timestamp to it.content }
    } }
    /**
     * A run that moves on folds the group it was in, and one that ends folds all its steps. While
     * the reader is up there reading them, what they have open stays open.
     */
    fun keepOpen(timestamp: Long, old: TranscriptDocumentEntry?, new: com.ai.assistance.operit.ui.common.markdown.TranscriptMarkdownDocument) {
        val before = old?.takeIf { it.followedVariant != null }?.document ?: return
        if (followingForLook) return
        before.items.forEach { item ->
            if (item !is com.ai.assistance.operit.ui.common.markdown.MarkdownGroupedItem.Group ||
                item.startIndex < before.openFrom || item.startIndex >= new.openFrom) return@forEach
            val id = transcriptGroupId(timestamp, item.startIndex)
            if (foldedTranscriptGroupId(id) !in TranscriptExpansionState.expandedIds(chatId)) TranscriptExpansionState.expand(chatId, id)
        }
        if (before.processEnd < 0 && new.processEnd >= 0) TranscriptExpansionState.expand(chatId, transcriptActivityId(timestamp))
    }
    // Each reply is followed on its own, wherever the list is scrolled.
    liveReplies.forEach { message ->
        val stream = message.contentStream ?: return@forEach
        val timestamp = message.timestamp
        key(timestamp, stream) {
            LaunchedEffect(chatId, grouper) {
                val source = java.lang.ref.WeakReference(stream)
                liveTranscriptDocuments(stream, grouper).collect { document ->
                    keepOpen(timestamp, documents[timestamp], document)
                    documents[timestamp] = TranscriptDocumentEntry("", document, source, message.selectedVariantIndex)
                    caughtUp.add(stream)
                    documentsVersion++
                }
            }
        }
    }
    LaunchedEffect(chatId, prepareCandidates, grouper, splitMarkdown) {
        if (!splitMarkdown) return@LaunchedEffect
        // Keep block identities for the loaded window. Evicting a document solely because
        // it left the screen would turn its rows back into one placeholder during a fling.
        val keep = currentMessages.mapTo(hashSetOf()) { it.timestamp }
        val it = documents.keys.iterator()
        while (it.hasNext()) {
            if (it.next() !in keep) it.remove()
        }
        // Noted before preparing: leaving the grouping halfway through still keeps these.
        nearbyByGrouping[grouping] = prepareCandidates.mapTo(hashSetOf()) { it.first }
        prepareCandidates.forEach { (timestamp, content) ->
            val held = documents[timestamp]
            if (held?.content != content || held.stream != null) {
                val document = prepareTranscriptMarkdown(content, grouper)
                if (devView) kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) { document.toolThinking }
                val old = documents[timestamp]
                keepOpen(timestamp, old, document)
                val variant = currentMessages.firstOrNull { it.timestamp == timestamp }?.selectedVariantIndex
                documents[timestamp] = TranscriptDocumentEntry(content, document,
                    followedVariant = old?.followedVariant?.takeIf { it == variant })
                documentsVersion++
            }
        }
    }
    // Loading the missing anchor must survive row changes from asynchronous markdown preparation.
    // A rows-keyed effect can cancel the IO after marking it requested and never retry it.
    LaunchedEffect(chatId, bookmark, restoring) {
        if (restoring && restoreTimestamp != null &&
            currentMessages.none { it.timestamp == restoreTimestamp }) {
            restoreUnavailable = currentReveal?.invoke(restoreTimestamp) != true
        }
    }
    LocalTranscriptPreparing.current?.let { sink ->
        // Only rows that are actually being prepared (on screen, nearby or the restore target).
        // Long messages far off screen stay as placeholders and never finish preparing.
        val pending = remember(prepareCandidates, behind) { prepareCandidates.mapTo(HashSet(behind)) { it.first } }
        // Before the list's first layout nothing counts as nearby yet, so nothing would look pending.
        val laidOut by remember(listState) { derivedStateOf { listState.layoutInfo.visibleItemsInfo.isNotEmpty() } }
        val preparing = restoring || (rows.isNotEmpty() && !laidOut) || rows.any {
            it.preparingMarkdown && messages.getOrNull(it.messageIndex)?.timestamp in pending
        }
        SideEffect { sink.value = preparing }
    }
    // Waits for the switch lines only for a place on the opening page, and not past the cover.
    val restoreWaits = holdRestore && restoreOnPage && !restoreCoverExpired
    val restoreKeys = remember(rows) { rows.map { it.key to it.preparingMarkdown } }
    val rowKeys = remember(rows) { rows.map { it.key } }
    // Whether the saved message is loaded: a page loaded for it may show no rows at all.
    val restoreMessageIndex = if (restoring) messages.indexOfFirst { it.timestamp == restoreTimestamp } else -1
    LaunchedEffect(chatId, restoreKeys, restoring, restoreUnavailable, restoreWaits, restoreMessageIndex) {
        if (!restoring || bookmark == null || restoreWaits) return@LaunchedEffect
        onFollowingChange?.invoke(false)
        val index = rows.indexOfFirst { it.key == bookmark.key }
        val messageIndex = messages.indexOfFirst { it.timestamp == restoreTimestamp }
        if (messageIndex >= 0 && rows.any { it.messageIndex == messageIndex && it.preparingMarkdown }) {
            return@LaunchedEffect
        }
        if (index >= 0) {
            listState.scrollToItem(index, bookmark.offset)
            restoring = false
        } else if (messageIndex >= 0) {
            val fallback = rows.indexOfFirst { it.messageIndex == messageIndex }
            if (fallback >= 0) {
                listState.scrollToItem(fallback)
                restoring = false
            } else {
                // The saved row is hidden in this look (a summary or a subagent card shown only in
                // the developer view): go to the nearest row that is shown, or stop restoring when
                // the page shows none, so paging and following are not held back.
                val nearest = nearestShownRow(rows, messageIndex)
                if (nearest >= 0) listState.scrollToItem(nearest)
                restoring = false
            }
        } else if (restoreTimestamp == null || restoreUnavailable) {
            restoring = false
        }
    }
    // Following stops only once the reader has really left the newest message, not on a nudge at it.
    val followTolerancePx = with(androidx.compose.ui.platform.LocalDensity.current) { 32.dp.toPx() }
    fun distanceFromEnd(): Float {
        if (!listState.canScrollForward) return 0f
        val layout = listState.layoutInfo
        val last = layout.visibleItemsInfo.lastOrNull() ?: return 0f
        // The footer after the last row is often empty, so it leaves the screen on the first pixels
        // back; measuring from the last row then is close enough.
        if (last.index < layout.totalItemsCount - 2) return Float.MAX_VALUE
        return (last.offset + last.size - (layout.viewportEndOffset - layout.afterContentPadding))
            .coerceAtLeast(0).toFloat()
    }
    val connection = remember(chatId, listState, followTolerancePx) {
        object : NestedScrollConnection {
            private var before = 0 to 0
            override fun onPreScroll(available: Offset, source: NestedScrollSource): Offset {
                before = listState.firstVisibleItemIndex to listState.firstVisibleItemScrollOffset
                return Offset.Zero
            }
            override fun onPostScroll(consumed: Offset, available: Offset, source: NestedScrollSource): Offset {
                val after = listState.firstVisibleItemIndex to listState.firstVisibleItemScrollOffset
                // The list really moved (a drag or its fling), so loaded pages were not wasted.
                if (consumed.y != 0f) pagesWithoutMovement = 0
                // A drag or its fling that moved the list back past the tolerance ends following.
                if (consumed.y > 0f && followingForLook && distanceFromEnd() > followTolerancePx) {
                    currentFollowingChange?.invoke(false)
                }
                if (source == NestedScrollSource.UserInput &&
                    (before != after || available.y != 0f)
                ) {
                    restoring = false
                    pagesWithoutMovement = 0
                    direction = if (after.first < before.first ||
                        (after.first == before.first && after.second < before.second) || available.y > 0
                    ) -1 else 1
                    pendingJump = null
                    userDrags++
                }
                return Offset.Zero
            }
        }
    }
    fun currentBookmark(): TranscriptBookmark? {
        // visibleItemsInfo also contains rows in contentPadding; their key must not be paired
        // with another row's firstVisibleItemScrollOffset.
        val item = listState.layoutInfo.visibleItemsInfo.firstOrNull {
            it.index == listState.firstVisibleItemIndex
        } ?: return null
        val row = currentRows.firstOrNull { it.key == item.key.toString() } ?: return null
        val timestamp = currentMessages.getOrNull(row.messageIndex)?.timestamp
            ?: row.group?.let { currentMessages.getOrNull(it.finalIndex)?.timestamp }
        val lastTimestamp = listState.layoutInfo.visibleItemsInfo.asReversed().firstNotNullOfOrNull { visible ->
            currentRows.getOrNull(visible.index)?.takeIf { it.key == visible.key }
                ?.let { currentMessages.getOrNull(it.messageIndex)?.timestamp }
        }
        return TranscriptBookmark(row.key,listState.firstVisibleItemScrollOffset,timestamp,lastTimestamp)
    }
    LaunchedEffect(chatId, listState) {
        snapshotFlow { if (restoring) null else currentBookmark() }.collect { value ->
            if (value != null) TranscriptBookmarks.put(chatId,value)
        }
    }
    DisposableEffect(chatId,listState) {
        onDispose {
            // Flush the last frame when navigation disposes the collector before it can run.
            if (!restoring) currentBookmark()?.let { TranscriptBookmarks.put(chatId,it) }
        }
    }
    val atEnd by remember(listState) { derivedStateOf { !listState.canScrollForward } }
    val nearStart by remember(listState) { derivedStateOf {
        val layout = listState.layoutInfo
        val viewport = layout.viewportEndOffset - layout.viewportStartOffset
        layout.visibleItemsInfo.firstOrNull()?.let {
            it.index <= 2 && it.offset >= layout.viewportStartOffset - viewport
        } == true
    } }
    val nearEnd by remember(listState) { derivedStateOf {
        val layout = listState.layoutInfo
        val viewport = layout.viewportEndOffset - layout.viewportStartOffset
        layout.visibleItemsInfo.lastOrNull()?.let {
            it.index >= layout.totalItemsCount - 4 &&
                it.offset + it.size <= layout.viewportEndOffset + viewport
        } == true
    } }
    val processPrefetchKey by remember(listState) { derivedStateOf {
        val layout = listState.layoutInfo
        val viewport = layout.viewportEndOffset - layout.viewportStartOffset
        layout.visibleItemsInfo.firstNotNullOfOrNull { item ->
            val row = currentRows.getOrNull(item.index)
            val next = currentRows.getOrNull(item.index + 1)
            val sentinel = when {
                row?.loadMore == true -> row
                next?.loadMore == true && item.offset + item.size <= layout.viewportEndOffset + viewport ->
                    next
                else -> null
            }
            sentinel?.group?.let { group ->
                val edgeIndex = if (sentinel.loadEarlier) group.firstIndex else group.finalIndex
                // A page may replace exactly as many bodies as it adds.
                val edge = if (sentinel.loadEarlier) currentMessages.getOrNull(edgeIndex)?.timestamp
                    else currentMessages.getOrNull(edgeIndex - 1)?.timestamp
                Triple(group.key, sentinel.loadEarlier, edge)
            }
        }
    } }
    LaunchedEffect(processPrefetchKey, messages.size) {
        processPrefetchKey?.let { (key, earlier) ->
            if (earlier) process.loadEarlier(key) else process.loadMore(key)
        }
    }
    // A physical Orbit page can be entirely hidden tool steps, leaving no row to scroll from.
    val orbitCardsReady = LocalOrbitWindowCardsReady.current
    val hiddenSteps = remember(messages, baseRows, orbitCardsReady, skipMessage) {
        if (skipMessage == null || !orbitCardsReady) emptySet() else {
            val drawn = baseRows.mapTo(hashSetOf()) { it.messageIndex }
            messages.indices.filter { it !in drawn }.mapTo(hashSetOf()) { messages[it].timestamp }
        }
    }
    val emptyOrbitPage = skipMessage != null && orbitCardsReady && baseRows.isEmpty() && messages.isNotEmpty()
    var skippedEmptyPage by remember(chatId) { mutableStateOf<Pair<Boolean, Long>?>(null) }
    var fillNewer by remember(chatId) { mutableStateOf(false) }
    LaunchedEffect(emptyOrbitPage, messages.firstOrNull()?.timestamp, messages.lastOrNull()?.timestamp,
        direction, following, hasNewer, hasOlder, loadingPage, restoring) {
        if (!emptyOrbitPage) {
            skippedEmptyPage = null
            return@LaunchedEffect
        }
        if (loadingPage || restoring || (following && hasNewer)) return@LaunchedEffect
        if (skippedEmptyPage == null || direction != 0) fillNewer = direction > 0 || (direction == 0 && !hasOlder)
        val cursor = if (fillNewer) messages.last().timestamp else messages.first().timestamp
        val request = fillNewer to cursor
        if ((if (fillNewer) hasNewer else hasOlder) && request != skippedEmptyPage) {
            skippedEmptyPage = request
            if (fillNewer) onNewer?.invoke(hiddenSteps)
            else onOlder?.invoke(following && !hasNewer, hiddenSteps)
        }
    }
    // A page whose rows are mostly hidden (an Orbit chat's scheduled runs and tool steps) can leave
    // a row or two that do not fill the screen. Nothing then scrolls, so nothing asks for the page
    // before: it is asked for here, once per first row, until the screen is full or none is left.
    // Only Orbit's look hides rows this way; a page toward newer rows or the latest goes first.
    var underfillRequest by remember(chatId) { mutableStateOf<Long?>(null) }
    LaunchedEffect(chatId, listState, skipMessage != null, selecting, emptyOrbitPage, messages.firstOrNull()?.timestamp,
        hasOlder, hasNewer, following, direction, loadingPage, restoring, orbitCardsReady) {
        val first = messages.firstOrNull()?.timestamp ?: return@LaunchedEffect
        // Held only while the same page is shown (so a page that failed is not asked for again);
        // a window that moved on and came back to this page may ask once more.
        if (underfillRequest != first) underfillRequest = null
        if (skipMessage == null || selecting || emptyOrbitPage || !hasOlder || loadingPage || restoring || !orbitCardsReady ||
            ((following || direction > 0) && hasNewer) || underfillRequest == first) return@LaunchedEffect
        // Waits for the rows to be laid out: before that the list cannot scroll either way.
        snapshotFlow {
            listState.layoutInfo.visibleItemsInfo.isNotEmpty() &&
                !listState.canScrollBackward && !listState.canScrollForward
        }.first { it }
        underfillRequest = first
        // Merged with the rows shown (never the all-hidden page's backfill, which keeps only the tail).
        onOlder?.invoke(false, hiddenSteps)
    }
    LaunchedEffect(direction, nearStart, nearEnd, atEnd, loadingPage, hasOlder, hasNewer, pageRetry,
        restoring, orbitCardsReady, messages.firstOrNull()?.timestamp, messages.lastOrNull()?.timestamp) {
        if (loadingPage || restoring || !orbitCardsReady || emptyOrbitPage) return@LaunchedEffect
        val cursor = if (direction < 0) messages.firstOrNull()?.timestamp else messages.lastOrNull()?.timestamp
        val request = cursor?.let { direction to it }
        fun requestPage(load: (() -> Unit)?) {
            if (request != null && canPrefetchTranscriptPage(request, lastPageRequest, pagesWithoutMovement, hiddenSteps)) {
                lastPageRequest = request
                pagesWithoutMovement++
                load?.invoke()
            }
        }
        when {
            direction < 0 && nearStart && hasOlder -> requestPage {
                onFollowingChange?.invoke(false)
                onOlder?.invoke(false, hiddenSteps)
            }
            direction > 0 && nearEnd && hasNewer -> requestPage { onNewer?.invoke(hiddenSteps) }
            direction > 0 && atEnd && !hasNewer -> onFollowingChange?.invoke(true)
        }
    }
    LaunchedEffect(following, hasNewer, loadingPage, restoring) {
        if (following && hasNewer && !loadingPage && !restoring) onLatest?.invoke()
    }
    /**
     * The jump-to-latest button. A fling still running would keep following waiting (and could
     * turn it off again), so it is stopped first; then following takes the list to the end.
     */
    fun jumpToLatest() {
        scope.launch {
            listState.stopScroll(androidx.compose.foundation.MutatePriority.PreventUserInput)
            direction = 0
            restoring = false
            pendingJump = null
            onFollowingChange?.invoke(true)
            onLatest?.invoke()
        }
    }
    LaunchedEffect(chatId, following, hasNewer, loadingPage, restoring) {
        if (following && !hasNewer && !loadingPage && !restoring) {
            // Never take the list from the reader: a drag or its fling finishes first. Then the list
            // goes to the end only when something changed (new rows, a row on screen growing, such as
            // a reply or a loaded picture, a resized view): letting go just short of the end leaves it
            // there. Rows that only came into view are measured, not taken as growth.
            var lastShape: List<Int>? = null
            val knownSizes = HashMap<Any, Int>()
            snapshotFlow {
                val layout = listState.layoutInfo
                val count = layout.totalItemsCount
                val shape = listOf(count, layout.viewportSize.width, layout.viewportSize.height,
                    layout.afterContentPadding)
                val sizes = layout.visibleItemsInfo.associate { it.key to it.size }
                Triple(shape, sizes, listState.isScrollInProgress)
            }.distinctUntilChanged().collect { (shape, sizes, scrolling) ->
                // A long screenshot pauses between its steps; the list must stay where it took it.
                if (scrolling || capturing || currentRows.isEmpty()) return@collect
                val changed = shape != lastShape || sizes.any { (key, size) ->
                    knownSizes[key].let { it != null && it != size }
                }
                if (shape != lastShape) knownSizes.clear()
                lastShape = shape
                // Only rows on screen are kept, so the record stays as small as the screen.
                knownSizes.keys.retainAll(sizes.keys)
                knownSizes.putAll(sizes)
                if (!changed || !listState.canScrollForward) return@collect
                try {
                    // The footer's end (sent bubbles waiting for their rows can make it tall); the
                    // list stops at its end.
                    listState.scrollToItem(currentRows.size, Int.MAX_VALUE / 2)
                } catch (e: kotlinx.coroutines.CancellationException) {
                    // A scroll that won the list cancels only this jump; keep following afterwards.
                    kotlinx.coroutines.currentCoroutineContext().ensureActive()
                }
            }
        }
    }
    LaunchedEffect(pendingJump, jumpToken, rowKeys, loadingPage, orbitCardsReady) {
        val timestamp = pendingJump ?: run {
            pieceSpot.target = null
            pendingPiece = null
            jumpTopUp = null
            return@LaunchedEffect
        }
        if (loadingPage && jumpTopUp == timestamp) {
            // Waiting for the page after the target asked for below; one that never ends still ends the jump.
            kotlinx.coroutines.delay(10_000)
            pendingJump = null
            return@LaunchedEffect
        }
        val piece = pendingPiece?.takeIf { it.first == timestamp }?.second
        if (piece?.startsWith("card:") == true && !orbitCardsReady) return@LaunchedEffect
        val fork = com.ai.assistance.operit.features.orbit.OrbitChatFork
        // Orbit shows a turn's cards at the end of its reply, so a card lands where it shows now.
        val shownTimestamp = when {
            !look -> timestamp
            // Reading every loaded message for the card is kept off the main thread.
            else -> piece?.let { key -> val shown = messages; kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.Default) { fork.pieceTimestamp(shown, key) } }
                ?: fork.displayTimestamp(messages, timestamp)
        }
        val index = rows.indexOfFirst { row ->
            row.section != ResponseMessageSection.HEADER &&
                messages.getOrNull(row.messageIndex)?.timestamp == shownTimestamp
        }
        if (index >= 0) {
            val retry = jumpTopUp == timestamp
            // The page loaded for a jump ends with the target's turn, so a target among its last rows
            // could not reach the top: the next page comes first, and the jump lands once. The new
            // rows (or the page's loading) run this again; a page that never starts still lands it.
            if (!retry && hasNewer && onNewer != null && index >= rows.size - 3) {
                jumpTopUp = timestamp
                onNewer(hiddenSteps)
                kotlinx.coroutines.delay(3000)
            }
            // On the second pass the target is usually on screen already: it moves only by the rest.
            val onScreen = listState.layoutInfo.visibleItemsInfo.any { it.index == index }
            if (!(retry && piece != null && onScreen)) listState.scrollToItem(index)
            if (piece != null) {
                // Then that very bubble, not the words before it, goes to the top.
                pieceSpot.top = null
                pieceSpot.owner = null
                pieceSpot.target = piece
                // It stays held for a moment: pictures above it that finish loading grow and would
                // push it down. A drag ends the jump (and this) at once.
                kotlinx.coroutines.withTimeoutOrNull(1500) {
                    snapshotFlow { pieceSpot.top }.filterNotNull().collect { top ->
                        val listTop = listPlacement[0]?.takeIf { it.isAttached }?.positionInRoot()?.y
                            ?: return@collect
                        val off = top - listTop - topPaddingPx
                        if (kotlin.math.abs(off) > 1f) listState.scrollBy(off)
                    }
                }
                pieceSpot.target = null
            }
            repeat(2) { androidx.compose.runtime.withFrameNanos { } }
            if (!listState.canScrollForward && hasNewer && onNewer != null && jumpTopUp != timestamp) {
                // Taller rows than guessed above: the target still could not reach the top.
                jumpTopUp = timestamp
                onNewer(hiddenSteps)
                kotlinx.coroutines.delay(3000)
            }
            pendingJump = null
        } else {
            val messageIndex = messages.indexOfFirst { it.timestamp == timestamp }
            process.groups[messageIndex]?.let { process.expand(it.key) }
        }
    }
    // A reader can ask for one item of a conversation that was judged in another chat. The request is
    // filed before the switch and read here, because this is where the messages and the scroll state
    // are; the jump that lands on a message already exists for the locator, so the request only names
    // the exchange. It names the review's own message, and the landing spot is the answer to it: the
    // request is what the reader already knows, the verdict is what they came for.
    val jumpRequest = TranscriptJumpHost.pendingFor(chatId)
    var jumpSearched by remember(chatId) { mutableStateOf<Long?>(null) }
    var jumpLocatedAt by remember(chatId) { mutableStateOf<Long?>(null) }
    LaunchedEffect(jumpRequest?.token, rowKeys) {
        val request = jumpRequest ?: return@LaunchedEffect
        // A search result names its message: load the page holding it if needed, then land there.
        request.timestamp?.let { source ->
            // A drag while the target's page loads means the reader went their own way.
            val since = requestDrags?.takeIf { it.first == request.token }?.second
                ?: userDrags.also { requestDrags = request.token to it }
            val timestamp = if (look && (request.piece?.startsWith("card:") == true ||
                    (request.piece == null && messages.none { it.timestamp == source && !OrbitSpeech.hidden(it) }))) {
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    orbitJumpTimestamp(com.ai.assistance.operit.data.db.AppDatabase.getDatabase(context).chatContentDao(),
                        chatId, source, request.piece)
                }
            } else source
            if (messages.none { it.timestamp == timestamp } && reveal?.invoke(timestamp) != true) {
                TranscriptJumpHost.consume(request.token)
                return@LaunchedEffect
            }
            TranscriptJumpHost.consume(request.token)
            if (userDrags != since) return@LaunchedEffect
            restoring = false
            onFollowingChange?.invoke(false)
            jumpTopUp = null
            jumpToken = request.token
            pendingPiece = request.piece?.let { timestamp to it }
            pendingJump = timestamp
            return@LaunchedEffect
        }
        val requestIndex =
            messages.indexOfFirst { message -> message.content.contains(request.marker) }
        if (requestIndex >= 0) {
            TranscriptJumpHost.consume(request.token)
            // The reader asked for one exchange of this chat, so where they last left it is not where
            // they belong: the bookmark restore would take the scroll back, so it stops here.
            restoring = false
            onFollowingChange?.invoke(false)
            // A review still being written has only the request so far, and then that is where the
            // reader belongs.
            val target = messages.getOrNull(requestIndex + 1) ?: messages[requestIndex]
            pendingJump = target.timestamp
            return@LaunchedEffect
        }
        // A reviewer conversation holds one exchange per review, so the review the reader asked for can
        // sit in an earlier page than the one this chat opened on. The locator searches the whole
        // conversation rather than the loaded window, and revealing a message loads the page that holds
        // it, which is how the exchange is reached. The search runs once for this chat's composition.
        val searched = jumpSearched == request.token
        val located =
            if (searched) {
                jumpLocatedAt
            } else {
                loadLocator?.invoke(chatId, request.marker)?.firstOrNull()?.timestamp
            }
        // Recorded only once the search returned, and with what it found: an effect cancelled while it
        // was reading would otherwise never look again and the click would do nothing at all, while an
        // effect cancelled after it looked can go straight on to what it found.
        if (!searched) {
            jumpSearched = request.token
            jumpLocatedAt = located
        }
        if (located == null) {
            // Nothing carries the marker: the review is gone, or this is not the chat it ran in.
            // Dropping the request is what keeps it from pulling the list about later.
            TranscriptJumpHost.consume(request.token)
            return@LaunchedEffect
        }
        if (messages.any { it.timestamp == located }) {
            TranscriptJumpHost.consume(request.token)
            restoring = false
            onFollowingChange?.invoke(false)
            pendingJump = located
            return@LaunchedEffect
        }
        // The page this loads carries the answer as well, and the effect runs again once the page is
        // loaded: that is when the marker is found and the landing spot becomes the answer. Until that
        // page is confirmed to exist, the reader's own place in this chat is left where it was.
        if (reveal?.invoke(located) != true) {
            TranscriptJumpHost.consume(request.token)
            return@LaunchedEffect
        }
        restoring = false
        onFollowingChange?.invoke(false)
        pendingJump = located
    }
    var showLocator by remember(chatId) { mutableStateOf(false) }
    var locatorAnchor by remember(chatId) { mutableStateOf(0L) }
    var locatorEntries by remember(chatId) { mutableStateOf<List<ChatMessageLocatorPreview>>(emptyList()) }
    var locatorLoading by remember(chatId) { mutableStateOf(false) }
    var locatorFailed by remember(chatId) { mutableStateOf(false) }
    LaunchedEffect(showLocator, chatId) {
        if (!showLocator) return@LaunchedEffect
        locatorLoading = true
        locatorFailed = false
        try { locatorEntries = loadLocator?.invoke(chatId, "").orEmpty() }
        catch (e: kotlinx.coroutines.CancellationException) { throw e }
        catch (_: Exception) { locatorFailed = true }
        finally { locatorLoading = false }
    }
    com.ai.assistance.operit.ui.theme.ProvideAiMarkdownTextLayoutSettings {
    // Orbit's chat reads like a messenger: a time line above a message that comes after a pause.
    val timeRows = if (look) remember(rows, messages) {
        orbitChatTimeRows(rows.map { row -> row.key to messages.getOrNull(row.messageIndex) })
    } else emptyMap()
    // Xiaomi's long screenshot cannot see Compose lists; an empty real view behind this one stands in.
    var screenshotBridge by remember { mutableStateOf<LongScreenshotBridgeView?>(null) }
    val screenshotEnabled = LocalLongScreenshotEnabled.current
    val screenshotSteps = remember(chatId) {
        kotlinx.coroutines.channels.Channel<Float>(kotlinx.coroutines.channels.Channel.UNLIMITED)
    }
    LaunchedEffect(screenshotBridge, screenshotEnabled, listState) {
        val view = screenshotBridge ?: return@LaunchedEffect
        try {
            snapshotFlow { (screenshotEnabled && listState.canScrollForward) to (screenshotEnabled && listState.canScrollBackward) }
                .collect { (forward, backward) -> view.canForward = forward; view.canBackward = backward }
        } finally {
            view.canForward = false
            view.canBackward = false
        }
    }
    LaunchedEffect(chatId, listState) {
        // One step at a time, each finished before the next, so the system reads what really moved.
        for (step in screenshotSteps) {
            var used = 0f
            try {
                listState.scroll(androidx.compose.foundation.MutatePriority.PreventUserInput) { used = scrollBy(step) }
            } catch (e: kotlinx.coroutines.CancellationException) {
                kotlinx.coroutines.currentCoroutineContext().ensureActive()
            }
            if (used != 0f) pagesWithoutMovement = 0
            screenshotBridge?.moved(used)
        }
    }
    Box(modifier) {
        androidx.compose.ui.viewinterop.AndroidView(
            factory = { LongScreenshotBridgeView(it).also { view -> screenshotBridge = view } },
            modifier = Modifier.fillMaxSize().padding(top = topPadding, bottom = bottomPadding),
            update = { view ->
                view.onStep = { screenshotSteps.trySend(it) }
                view.onActive = { on ->
                    capturing = on
                    if (on) {
                        // It scrolls toward later messages: load newer pages. Like a drag, it drops any
                        // pending jump, including one still loading its page.
                        direction = 1
                        restoring = false
                        pendingJump = null
                        userDrags++
                    }
                }
            },
            onRelease = { view -> if (screenshotBridge === view) screenshotBridge = null },
        )
        val transcriptAlpha = LocalTranscriptAlpha.current
        // A place on the opening page is covered until it is set, so the list never shows at a
        // place it is about to leave; the cover lifts after a short time whatever happens.
        val waitingToRestore = restoreOnPage && restoring && !restoreCoverExpired
        LazyColumn(
            state = listState,
            modifier = Modifier.fillMaxSize()
                .then(
                    if (transcriptAlpha != null || waitingToRestore) {
                        Modifier.graphicsLayer { alpha = if (waitingToRestore) 0f else transcriptAlpha?.value ?: 1f }
                    } else {
                        Modifier
                    }
                )
                .nestedScroll(connection).onPlaced { listPlacement[0] = it },
            contentPadding = PaddingValues(
                start = horizontalPadding, end = horizontalPadding,
                // The space a message leaves in other chats; Orbit's messages leave none (see below).
                top = topPadding, bottom = bottomPadding + if (look) 24.dp else 16.dp,
            ),
        ) {
            items(rows, key = { it.key }, contentType = { it.section }) { row ->
                // Keep each chronological block together for accessibility traversal,
                // instead of geometrically sorting all of its descendants with other rows.
                Column(Modifier.semantics { isTraversalGroup = true }) {
                    timeRows[row.key]?.let { OrbitChatTimeLine(it) }
                    // Keep the paging sentinel key without cutting a transparent hole in the reply.
                    CompositionLocalProvider(
                        com.ai.assistance.operit.ui.common.dynamicui.LocalDynamicUiOwner provides
                            messages.getOrNull(row.messageIndex)?.takeIf { it.sender == "ai" && !it.isVariantPreview }?.let {
                                com.ai.assistance.operit.ui.common.dynamicui.DynamicUiOwner(
                                    chatId, it.timestamp, it.selectedVariantIndex, it.content,
                                )
                            },
                        LocalResponseMessageSection provides row.section,
                        LocalOrbitPieceSpot provides pieceSpot.takeIf { look },
                        LocalResponseProcessExpanded provides row.group?.let { process.isExpanded(it.key) },
                        LocalTranscriptMarkdownSlice provides row.markdownSlice,
                        LocalVoiceScope provides voiceScope,
                        LocalTranscriptRuns provides runSnapshot,
                        LocalTranscriptCardEnds provides
                            TranscriptCardEnds(row.cardFirst, row.cardLast,
                                splitStatsSources[row.messageIndex]?.let(messages::getOrNull),
                                headed = row.section == ResponseMessageSection.BODY && row.group?.headerIndex == row.messageIndex,
                                reply = row.reply, preparing = row.preparingMarkdown),
                        LocalBubbleAiRenderSettings provides bubbleSettings,
                        LocalTranscriptTextMeasurer provides toolLabelTextMeasurer,
                    ) {
                        // A reply's card in the developer view keeps its top and waits with a spinner inside.
                        if (row.preparingMarkdown && row.reply == null) {
                            Box(Modifier.fillMaxWidth().height(480.dp)) {
                                CircularProgressIndicator(Modifier.align(Alignment.Center).size(20.dp))
                            }
                        } else if (row.messageIndex >= 0) renderMessage(row.messageIndex)
                    }
                    if (row.section == ResponseMessageSection.HEADER && row.group != null) {
                        val card = row.reply?.let { Modifier.orbitReplyCard(replyColor, top = it.top && row.messageIndex < 0, bottom = it.bottom).padding(horizontal = 14.dp) }
                        Box(card ?: Modifier) {
                            ResponseActivityHeader(row.group.durationMs, process.isExpanded(row.group.key), textColor) {
                                onFollowingChange?.invoke(false)
                                process.toggle(row.group.key)
                            }
                        }
                    }
                    // Only the end of a reply leaves space outside its background. Orbit's bubbles sit
                    // closer: the edge each one keeps (ORBIT_BUBBLE_EDGE) is all the gap there is.
                    if (!look && (row.reply?.bottom ?: (row.cardLast && row.markdownSlice?.last != false))) {
                        Spacer(Modifier.height(8.dp))
                    }
                }
            }
            item("footer") { footer() }
        }
        Column(Modifier.align(Alignment.CenterEnd)) {
            // Orbit's chat reads like messages; jumping by raw records would show the hidden steps.
            if (skipMessage == null) {
            TranscriptPositionIndicator(
                progress = {
                    val layout = listState.layoutInfo
                    if (!listState.canScrollForward) 1f
                    else if (!listState.canScrollBackward) 0f
                    else {
                        val center = (layout.viewportStartOffset + layout.viewportEndOffset) / 2
                        val item = layout.visibleItemsInfo.asSequence().filter {
                            rows.getOrNull(it.index)?.messageIndex?.let { index ->
                                index in messages.indices
                            } == true
                        }.minByOrNull {
                            kotlin.math.abs(it.offset + it.size / 2 - center)
                        }
                        val messageIndex = item?.let { rows.getOrNull(it.index)?.messageIndex } ?: 0
                        messageIndex.coerceAtLeast(0).toFloat() / messages.lastIndex.coerceAtLeast(1)
                    }
                },
                onClick = {
                    val layout = listState.layoutInfo
                    val center = (layout.viewportStartOffset + layout.viewportEndOffset) / 2
                    locatorAnchor = layout.visibleItemsInfo
                        .filter { item ->
                            rows.getOrNull(item.index)?.messageIndex?.let { it in messages.indices } == true
                        }
                        .minByOrNull { kotlin.math.abs(it.offset + it.size / 2 - center) }
                        ?.let { item -> messages.getOrNull(rows[item.index].messageIndex)?.timestamp }
                        ?: messages.firstOrNull()?.timestamp ?: 0L
                    showLocator = true
                },
            )
            }
            if (!look && (!following || hasNewer)) {
                IconButton(onClick = ::jumpToLatest) {
                    Icon(Icons.Default.KeyboardArrowDown, stringResource(R.string.history_scroll_to_bottom))
                }
            }
        }
        // Orbit: a round button just above the message box, in the middle.
        if (look) {
        OrbitNoteLift(Modifier.align(Alignment.BottomCenter).padding(bottom = bottomPadding + 12.dp)) {
        androidx.compose.animation.AnimatedVisibility(
            visible = !following || hasNewer,
            enter = androidx.compose.animation.fadeIn(androidx.compose.animation.core.tween(150)) +
                androidx.compose.animation.scaleIn(androidx.compose.animation.core.tween(150), initialScale = 0.8f),
            exit = androidx.compose.animation.fadeOut(androidx.compose.animation.core.tween(120)) +
                androidx.compose.animation.scaleOut(androidx.compose.animation.core.tween(120), targetScale = 0.8f),
        ) {
            androidx.compose.material3.Surface(
                onClick = ::jumpToLatest,
                shape = androidx.compose.foundation.shape.CircleShape,
                color = MaterialTheme.colorScheme.surfaceContainerHigh,
                shadowElevation = 3.dp,
                modifier = Modifier.size(44.dp),
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(
                        Icons.Default.ArrowDownward, stringResource(R.string.history_scroll_to_bottom),
                        tint = MaterialTheme.colorScheme.onSurface, modifier = Modifier.size(22.dp),
                    )
                }
            }
        }
        }
        }
        if (loadingPage) CircularProgressIndicator(Modifier.align(Alignment.TopCenter).size(20.dp))
    }
    }
    if (showLocator) {
        ChatMessageLocatorDialog(
            locatorEntries, locatorAnchor, locatorLoading, locatorFailed,
            chatId, loadLocator, { showLocator = false }, onFavorite,
        ) { timestamp ->
            showLocator = false
            onFollowingChange?.invoke(false)
            pendingJump = timestamp
            if (messages.none { it.timestamp == timestamp }) scope.launch {
                if (reveal?.invoke(timestamp) != true) pendingJump = null
            }
        }
    }
    // The details of a tool call, opened from its line.
    if (devView) {
        DisposableEffect(chatId) {
            com.ai.assistance.operit.ui.features.chat.components.part.DevThinkingHost.onRead = { currentFollowingChange?.invoke(false) }
            onDispose {
                com.ai.assistance.operit.ui.features.chat.components.part.DevToolSheetHost.close()
                com.ai.assistance.operit.ui.features.chat.components.part.DevThinkingHost.clear()
            }
        }
        com.ai.assistance.operit.ui.features.chat.components.part.DevToolSheet(documentsVersion) { timestamp ->
            messages.firstOrNull { it.timestamp == timestamp }?.let { drawnTranscriptDocument(it, documents[timestamp], devView) }
        }
    }
}

/**
 * Display settings last read, so a transcript opened again draws at once with them instead of
 * showing a spinner for the frame or two the live values take; they replace these as they arrive.
 */
private object TranscriptDisplayCache {
    @Volatile var toolMode: ToolCollapseMode? = null
    @Volatile var showThinking: Boolean? = null
    @Volatile var collapse: Boolean? = null
}

/** The shown row whose message is closest to [messageIndex], or -1 when no row has a message. */
private fun nearestShownRow(rows: List<TranscriptRow>, messageIndex: Int): Int {
    var best = -1
    var bestDistance = Int.MAX_VALUE
    for (i in rows.indices) {
        val index = rows[i].messageIndex
        if (index < 0) continue
        val distance = kotlin.math.abs(index - messageIndex)
        if (distance < bestDistance) {
            best = i
            bestDistance = distance
        }
    }
    return best
}

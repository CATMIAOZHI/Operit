package com.ai.assistance.operit.ui.features.orbit

import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.outlined.Language
import androidx.compose.material.icons.outlined.TouchApp
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.ImageBitmap
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.ai.assistance.operit.R
import com.ai.assistance.operit.core.tools.phone.PhoneBackgroundControl
import com.ai.assistance.operit.features.orbit.OrbitBrowserWatch
import com.ai.assistance.operit.ui.features.chat.components.*
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.launch

/** How often the card's picture of the page is redrawn while it is on screen. */
private const val PREVIEW_MS = 2_000L
private val sanitizeCardText = Regex("[\\r\\n\\[\\]<>]")

@androidx.compose.runtime.Immutable
internal data class OrbitSlotCards(
    val browser: List<OrbitBrowserWatch.Card>,
    val phone: List<PhoneBackgroundControl.Card>,
) {
    val isEmpty: Boolean get() = browser.isEmpty() && phone.isEmpty()

    companion object {
        val EMPTY = OrbitSlotCards(emptyList(), emptyList())
    }
}

@androidx.compose.runtime.Immutable
internal class OrbitChatCardsIndex(
    val browser: List<OrbitBrowserWatch.Card>,
    val phone: List<PhoneBackgroundControl.Card>,
) {
    fun forSlot(slot: OrbitCardSlot): OrbitSlotCards {
        if (browser.isEmpty() && phone.isEmpty()) return OrbitSlotCards.EMPTY
        val matchedBrowser = matchCards(browser, slot, { it.anchorAt }, { it.createdAt })
        val matchedPhone = matchCards(phone, slot, { it.anchorAt }, { it.createdAt })
        return if (matchedBrowser.isEmpty() && matchedPhone.isEmpty()) OrbitSlotCards.EMPTY
        else OrbitSlotCards(matchedBrowser, matchedPhone)
    }

    private inline fun <T> matchCards(
        cards: List<T>,
        slot: OrbitCardSlot,
        anchorOf: (T) -> Long?,
        createdAtOf: (T) -> Long,
    ): List<T> {
        if (cards.isEmpty()) return emptyList()
        var out: MutableList<T>? = null
        for (card in cards) {
            val placed = anchorOf(card)
            val matches = if (placed != null && (placed == Long.MIN_VALUE || placed in slot.shown)) {
                placed == slot.anchor
            } else if (placed != null && (placed < slot.loadedFrom || placed > slot.loadedUntil)) {
                false
            } else {
                val created = createdAtOf(card)
                created >= slot.from && (slot.until == null || created < slot.until)
            }
            if (matches) {
                if (out == null) out = ArrayList(2)
                out.add(card)
            }
        }
        return out ?: emptyList()
    }
}

/**
 * Loads and pre-filters browser and background-phone cards once for [chatId], so ordinary message
 * rows with no cards render nothing and updates only recompose the one matching slot.
 */
@Composable
internal fun rememberOrbitChatCardsIndex(chatId: String): State<OrbitChatCardsIndex> {
    LaunchedEffect(Unit) {
        OrbitBrowserWatch.loadCards()
        PhoneBackgroundControl.loadCards()
    }
    return androidx.compose.runtime.key(chatId) {
        val flow = remember(chatId) {
            combine(
                OrbitBrowserWatch.cards.map { list -> list.filter { it.talkChatId == chatId } }.distinctUntilChanged(),
                PhoneBackgroundControl.cards.map { list -> list.filter { it.talkChatId == chatId } }.distinctUntilChanged(),
            ) { b, p -> OrbitChatCardsIndex(b, p) }
        }
        val initial = remember(chatId) {
            OrbitChatCardsIndex(
                OrbitBrowserWatch.cards.value.filter { it.talkChatId == chatId },
                PhoneBackgroundControl.cards.value.filter { it.talkChatId == chatId },
            )
        }
        flow.collectAsState(initial = initial)
    }
}

@Composable
internal fun OrbitChatCardsSlot(
    indexState: State<OrbitChatCardsIndex>,
    bubbleColor: Color,
    visibleState: State<Boolean>,
    slot: OrbitCardSlot,
) {
    val slotCards by remember(indexState, slot) {
        derivedStateOf { indexState.value.forSlot(slot) }
    }
    if (slotCards.isEmpty) return
    Column {
        if (slotCards.browser.isNotEmpty()) {
            OrbitBrowserCardItems(slotCards.browser, bubbleColor, visibleState.value, slot)
        }
        if (slotCards.phone.isNotEmpty()) {
            OrbitPhoneCardItems(slotCards.phone, bubbleColor, visibleState.value, slot)
        }
    }
}

@Composable
internal fun OrbitBrowserCardItems(
    mine: List<OrbitBrowserWatch.Card>,
    bubbleColor: Color,
    visible: Boolean,
    slot: OrbitCardSlot,
) {
    // The first place a card shows in becomes its place, so a reply that shows up later around it
    // (written after Orbit opened the browser) does not move it.
    LaunchedEffect(mine, slot.anchor) {
        mine.filter { it.anchorAt == null }.forEach { OrbitBrowserWatch.place(it, slot.anchor) }
    }
    // Cards above the first message keep the usual gap before it.
    Column(if (slot.anchor == Long.MIN_VALUE && slot.until != null) Modifier.padding(bottom = 8.dp) else Modifier) {
        mine.forEach { card ->
            androidx.compose.runtime.key(card.executorChatId, card.createdAt) {
                BrowserCardSlot(card, bubbleColor, visible)
            }
        }
    }
}

@Composable
private fun BrowserCardSlot(card: OrbitBrowserWatch.Card, bubbleColor: Color, visible: Boolean) {
    val isHandoff = card.kind == OrbitBrowserWatch.HANDOFF
    val workFlow = remember(card.executorChatId, card.createdAt, card.talkChatId, isHandoff) {
        OrbitBrowserWatch.works
            .map { works ->
                works[card.executorChatId]?.takeIf {
                    it.talkChatId == card.talkChatId &&
                        if (isHandoff) it.askAt == card.createdAt else it.createdAt == card.createdAt
                }
            }
            .distinctUntilChanged()
    }
    val initialWork = remember(card.executorChatId, card.createdAt, card.talkChatId, isHandoff) {
        OrbitBrowserWatch.works.value[card.executorChatId]?.takeIf {
            it.talkChatId == card.talkChatId &&
                if (isHandoff) it.askAt == card.createdAt else it.createdAt == card.createdAt
        }
    }
    val work by workFlow.collectAsState(initial = initialWork)
    if (isHandoff) {
        HandoffCard(card, work, bubbleColor)
        return
    }
    BrowserTaskOrExpiredCard(card, work, bubbleColor, visible)
}

/**
 * "<Orbit> asks you to take over": the AI needs the user on its page (a password, a human check).
 * The button opens the page already in the user's control; after they hand it back it says so.
 */
@Composable
private fun HandoffCard(card: OrbitBrowserWatch.Card, work: OrbitBrowserWatch.Work?, bubbleColor: Color) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val colors = MaterialTheme.colorScheme
    val name = LocalOrbitName.current.ifBlank { card.orbitName }.ifBlank { orbitNameFallback() }
    val host = runCatching { android.net.Uri.parse(work?.url ?: card.url).host }.getOrNull()?.removePrefix("www.").orEmpty()
    val reason = card.reason.replace(sanitizeCardText, " ").trim()
    val summary = stringResource(R.string.orbit_browser_handoff_summary, reason)
    val status = when {
        card.handled -> stringResource(R.string.orbit_browser_handoff_done, name)
        work == null -> stringResource(R.string.orbit_browser_card_expired)
        work.control == OrbitBrowserWatch.Control.USER -> stringResource(R.string.orbit_browser_watch_yours)
        // The page is still locked until the AI's last action ends.
        work.control == OrbitBrowserWatch.Control.WAITING -> stringResource(R.string.orbit_browser_watch_waiting, name)
        else -> null
    }
    OrbitCardPiece(summary, "handoff:${card.createdAt}:${card.executorChatId}", card.createdAt) {
        Surface(
            shape = RoundedCornerShape(20.dp),
            color = bubbleColor,
            modifier = Modifier.padding(top = 4.dp).widthIn(max = 320.dp),
        ) {
            Column(Modifier.padding(16.dp)) {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Surface(shape = RoundedCornerShape(14.dp), color = colors.surface, modifier = Modifier.size(52.dp)) {
                        Box(contentAlignment = Alignment.Center) {
                            Icon(Icons.Outlined.TouchApp, null, Modifier.size(26.dp),
                                tint = if (work != null) colors.onSurface else colors.onSurfaceVariant)
                        }
                    }
                    Spacer(Modifier.width(14.dp))
                    Column(Modifier.weight(1f)) {
                        Text(
                            stringResource(R.string.orbit_browser_handoff_title, name),
                            style = MaterialTheme.typography.titleMedium, maxLines = 2, overflow = TextOverflow.Ellipsis,
                            color = if (work != null) colors.onSurface else colors.onSurfaceVariant,
                        )
                        val line = listOfNotNull(status, host.takeIf { it.isNotBlank() }).joinToString(" · ")
                        if (line.isNotEmpty()) Text(
                            line, style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant,
                            maxLines = 1, overflow = TextOverflow.Ellipsis,
                        )
                    }
                }
                if (reason.isNotEmpty()) {
                    Spacer(Modifier.height(10.dp))
                    Text(reason, style = MaterialTheme.typography.bodyLarge,
                        color = if (work != null) colors.onSurface else colors.onSurfaceVariant)
                }
                if (work != null) {
                    Spacer(Modifier.height(12.dp))
                    val take = work.control == OrbitBrowserWatch.Control.NONE
                    Surface(
                        onClick = {
                            scope.launch {
                                if (take) OrbitBrowserWatch.openAndTakeOver(context, work.executorChatId)
                                else OrbitBrowserWatch.open(context, work.executorChatId)
                            }
                        },
                        enabled = !work.stopping,
                        shape = RoundedCornerShape(50),
                        color = if (take) colors.primary else colors.surface,
                        modifier = Modifier.fillMaxWidth().height(48.dp),
                    ) {
                        Box(contentAlignment = Alignment.Center) {
                            Text(
                                stringResource(if (take) R.string.orbit_browser_handoff_take else R.string.orbit_browser_card_open),
                                style = MaterialTheme.typography.titleSmall,
                                color = if (take) colors.onPrimary else colors.onSurface,
                            )
                        }
                    }
                }
            }
        }
    }
}

/** The reply, double-tap like, menu and reactions every Orbit card has, around [content]. */
@Composable
internal fun OrbitCardPiece(summary: String, key: String, time: Long, content: @Composable () -> Unit) {
    val context = LocalContext.current
    val piece = remember(summary, key) { OrbitPiece(summary, key, summary, true) }
    val reactions = LocalOrbitUserReactions.current
    val reply = LocalOrbitLiveCardReply.current
    val canReact = reactions != null
    val hasMenu = canReact || reply != null
    var menu by remember { mutableStateOf(false) }
    var picker by remember { mutableStateOf(false) }
    LaunchedEffect(hasMenu, canReact) {
        if (!hasMenu) menu = false
        if (!canReact) picker = false
    }
    fun react(emoji: String) {
        val r = reactions ?: return
        if (r.byMessage[piece.key] != emoji) OrbitEmojiUsage.record(context, emoji)
        r.toggle(piece.key, emoji, summary)
        menu = false
    }
    val latestReactions by rememberUpdatedState(reactions)
    val latestReply by rememberUpdatedState(reply)
    val latestContext by rememberUpdatedState(context)
    val pieceActions = remember(canReact, hasMenu, reply != null, piece, summary, time) {
        OrbitPieceActions(
            like = if (canReact) {
                {
                    val r = latestReactions
                    if (r != null && r.byMessage[piece.key] != OrbitQuickLike) {
                        OrbitEmojiUsage.record(latestContext, OrbitQuickLike)
                        r.toggle(piece.key, OrbitQuickLike, summary)
                        menu = false
                    }
                }
            } else null,
            menu = if (hasMenu) { { menu = true } } else null,
            reply = if (reply != null) { { latestReply?.invoke(summary, time) } } else null,
            cardHasMenu = hasMenu,
        )
    }
    androidx.compose.runtime.CompositionLocalProvider(LocalOrbitPieceActions provides pieceActions) {
        OrbitPieceFrame(piece) {
            Box {
                content()
                if (hasMenu) com.ai.assistance.operit.ui.features.chat.components.OrbitPieceMenu(
        expanded = menu, onDismiss = { menu = false },
        selected = reactions?.byMessage?.get(piece.key),
        onPick = if (canReact) ::react else null,
        onMore = if (canReact) { { menu = false; picker = true } } else null,
        onReply = reply?.let { r -> { menu = false; r(summary, time) } },
    )
            }
        }
    }
    if (picker && canReact) OrbitEmojiPickerSheet(
        selected = reactions.byMessage[piece.key],
        onPick = { react(it); picker = false },
        onDismiss = { picker = false },
    )
}

/**
 * Keeps [OrbitCardPiece] outside the active/expired split so an open menu or emoji picker stays
 * mounted when a browser task finishes or expires.
 */
@Composable
private fun BrowserTaskOrExpiredCard(
    card: OrbitBrowserWatch.Card,
    work: OrbitBrowserWatch.Work?,
    bubbleColor: Color,
    visible: Boolean,
) {
    val url = work?.url ?: card.url
    val rawTitle = work?.title ?: card.title
    val orbitName = work?.orbitName ?: card.orbitName
    val host = runCatching { android.net.Uri.parse(url).host }.getOrNull()?.removePrefix("www.").orEmpty()
    val title = rawTitle.ifBlank { host }.ifBlank { orbitName }.take(160)
        .replace(sanitizeCardText, " ").trim()
    val summary = stringResource(R.string.orbit_browser_task_card_summary, title)
    OrbitCardPiece(summary, "browser:${card.createdAt}:${card.executorChatId}", card.createdAt) {
        if (work != null) BrowserTaskCardBody(work, host, title, bubbleColor, visible)
        else ExpiredBrowserCardBody(host, title, bubbleColor)
    }
}

/** A card whose page is gone or replaced by a newer card: what it showed, no picture, no button. */
@Composable
private fun ExpiredBrowserCardBody(host: String, title: String, bubbleColor: Color) {
    val colors = MaterialTheme.colorScheme
    val status = stringResource(R.string.orbit_browser_card_expired)
    Surface(
        shape = RoundedCornerShape(20.dp),
        color = bubbleColor,
        modifier = Modifier.padding(top = 4.dp).widthIn(max = 320.dp),
    ) {
        Row(Modifier.padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
            Surface(shape = RoundedCornerShape(14.dp), color = colors.surface, modifier = Modifier.size(52.dp)) {
                Box(contentAlignment = Alignment.Center) {
                    Icon(Icons.Outlined.Language, null, Modifier.size(26.dp), tint = colors.onSurfaceVariant)
                }
            }
            Spacer(Modifier.width(14.dp))
            Column(Modifier.weight(1f)) {
                Text(
                    title.ifBlank { stringResource(R.string.orbit_browser_card_title) },
                    style = MaterialTheme.typography.titleMedium, color = colors.onSurfaceVariant,
                    maxLines = 1, overflow = TextOverflow.Ellipsis,
                )
                Text(
                    if (host.isNotBlank()) "$status · $host" else status,
                    style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant,
                    maxLines = 2, overflow = TextOverflow.Ellipsis,
                )
            }
        }
    }
}

@Composable
private fun BrowserTaskCardBody(
    work: OrbitBrowserWatch.Work,
    host: String,
    title: String,
    bubbleColor: Color,
    visible: Boolean,
) {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val colors = MaterialTheme.colorScheme
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    // Drawn on the main thread at the card's size, only while the card is on screen and the app in front.
    // The last picture stays while paused, so the card does not blink when the chat shows again.
    var preview by remember(work.sessionId) { mutableStateOf<ImageBitmap?>(null) }
    // Drawn at the picture's own width in pixels, so it is sharp; known once laid out.
    var previewWidth by remember { mutableStateOf(0) }
    // The width the stopped page was last pictured at: once is enough, at each width, each time it stops.
    var finalWidth by remember(work.sessionId, work.finished) { mutableStateOf(0) }
    LaunchedEffect(work.sessionId, lifecycle, visible, work.finished, previewWidth) {
        if (!visible || previewWidth <= 0) return@LaunchedEffect
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            // A stopped page no longer changes: one last picture of how it ended is enough, so it
            // is not redrawn every 2 seconds. Without one (the tab is gone), the picture before stays.
            if (work.finished) {
                if (finalWidth != previewWidth) {
                    OrbitBrowserWatch.preview(work.sessionId, previewWidth)?.let {
                        preview = it.asImageBitmap()
                        finalWidth = previewWidth
                    }
                }
                return@repeatOnLifecycle
            }
            while (true) {
                OrbitBrowserWatch.preview(work.sessionId, previewWidth)?.let { preview = it.asImageBitmap() }
                delay(PREVIEW_MS)
            }
        }
    }
    val status = if (work.stopping) stringResource(R.string.orbit_browser_task_stopping) else when (work.control) {
        OrbitBrowserWatch.Control.USER -> stringResource(R.string.orbit_browser_watch_yours)
        OrbitBrowserWatch.Control.WAITING -> stringResource(R.string.orbit_browser_watch_waiting, work.orbitName.ifBlank { orbitNameFallback() })
        OrbitBrowserWatch.Control.NONE -> stringResource(
            if (work.finished) R.string.orbit_browser_watch_finished else R.string.orbit_browser_watch_working)
    }
    Surface(
        shape = RoundedCornerShape(20.dp),
        color = bubbleColor,
        modifier = Modifier.padding(top = 4.dp).widthIn(max = 320.dp),
    ) {
        Column(Modifier.padding(16.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Surface(shape = RoundedCornerShape(14.dp), color = colors.surface, modifier = Modifier.size(52.dp)) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(Icons.Outlined.Language, null, Modifier.size(26.dp), tint = colors.onSurface)
                    }
                }
                Spacer(Modifier.width(14.dp))
                Column(Modifier.weight(1f)) {
                    Text(
                        title.ifBlank { stringResource(R.string.orbit_browser_card_title) },
                        style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    )
                    Text(
                        if (host.isNotBlank()) "$status · $host" else status,
                        style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant,
                        maxLines = 2, overflow = TextOverflow.Ellipsis,
                    )
                }
            }
            Spacer(Modifier.height(12.dp))
            Box(
                Modifier.fillMaxWidth().aspectRatio(16f / 10f).clip(RoundedCornerShape(14.dp))
                    .background(colors.surface.copy(alpha = 0.6f))
                    .onSizeChanged { previewWidth = it.width },
            ) {
                preview?.let {
                    Image(it, null, Modifier.fillMaxSize(), alignment = Alignment.TopCenter, contentScale = ContentScale.Crop)
                }
            }
            Spacer(Modifier.height(12.dp))
            Surface(
                onClick = { scope.launch { OrbitBrowserWatch.open(context, work.executorChatId) } },
                enabled = !work.stopping && work.sessionId?.let {
                    com.ai.assistance.operit.core.tools.defaultTool.standard.StandardBrowserSessionTools.sessions.containsKey(it)
                } == true,
                shape = RoundedCornerShape(50),
                color = colors.surface,
                modifier = Modifier.fillMaxWidth().height(48.dp),
            ) {
                Box(contentAlignment = Alignment.Center) {
                    Text(stringResource(R.string.orbit_browser_card_open), style = MaterialTheme.typography.titleSmall)
                }
            }
        }
    }
}

@Composable
private fun orbitNameFallback(): String = stringResource(R.string.nav_orbit)

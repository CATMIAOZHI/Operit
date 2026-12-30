package com.ai.assistance.operit.ui.features.chat.components

import androidx.compose.runtime.Composable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.ui.platform.LocalContext
import com.ai.assistance.operit.data.dao.ChatContentDao
import com.ai.assistance.operit.data.dao.OrbitCardSourceRow
import com.ai.assistance.operit.data.db.AppDatabase
import com.ai.assistance.operit.data.model.ChatMessage
import com.ai.assistance.operit.data.model.ChatMessageDisplayMode
import com.ai.assistance.operit.data.model.ChatMessageProcessMetadata
import com.ai.assistance.operit.features.orbit.OrbitChatCards
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

internal val LocalOrbitWindowCardsReady = compositionLocalOf { true }

/** A message steered into a reply has its arrival time in completedAt and no sentAt.
 * Keep this boundary in sync with ChatContentDao.orbitCardHost and orbitCardSources. */
internal fun startsOrbitTurn(sender: String, mode: String, sentAt: Long, completedAt: Long): Boolean =
    sender == "user" && mode != "COLLABORATION_EVENT" && mode != "COLLABORATION_TASK" &&
        !((mode == "NORMAL" || mode == "RECALLED") && sentAt == 0L && completedAt > 0L)

internal fun ChatMessage.startsOrbitTurn() = startsOrbitTurn(sender, displayMode.name, sentAt, completedAt)

internal fun List<ChatMessage>.orbitReplyStarted(floor: Long?): Boolean =
    orbitInCurrentTurn(lastOrNull { it.sender != OrbitChatCards.BACKGROUND_TASK_CARDS }, floor)

internal data class OrbitToolCard(val source: Long, val key: String, val json: String)
internal data class OrbitWindowHistory(
    val rows: List<ChatMessage>, val cardsReady: Boolean,
    val cardsByHost: Map<Long, List<OrbitToolCard>>,
)

/** The last drawn window of one chat. A fresh SQL result always replaces its whole prefix. */
internal class OrbitConfirmedCards {
    var byHost: Map<Long, List<OrbitToolCard>> = emptyMap()

    fun prefix(host: Long?, before: Long, metadata: List<ChatMessageProcessMetadata>): List<OrbitToolCard> {
        if (host == null) return emptyList()
        val cards = byHost[host] ?: return emptyList()
        // The current page owns every source from its first row on, including a changed variant
        // with no cards. A deleted source or a new user boundary in the known metadata wins too.
        // A task edited again keeps its position but now belongs to the later source.
        val firstSource = cards.minOf { it.source }
        val end = metadata.binarySearchBy(host) { it.timestamp }.let { if (it < 0) -it - 2 else it }
        var turnStart = Long.MIN_VALUE
        for (i in end downTo 0) {
            val row = metadata[i]
            if (row.timestamp < firstSource) break
            if (startsOrbitTurn(row.sender, row.displayMode, row.sentAt, row.completedAt)) {
                turnStart = row.timestamp
                break
            }
        }
        return cards.filter { card ->
            card.source < before && card.source >= turnStart &&
                (metadata.isEmpty() || card.source < metadata.first().timestamp || card.source > metadata.last().timestamp ||
                    metadata.binarySearchBy(card.source) { it.timestamp } >= 0)
        }
    }
}

private suspend fun ChatContentDao.orbitCardContent(chatId: String, source: OrbitCardSourceRow): String? {
    val variant = source.variantIndex
    return if (variant == null) getMessageByTimestamp(chatId, source.timestamp)?.content
    else getVariantForMessage(chatId, source.timestamp, variant)?.content
}

internal suspend fun readEarlierOrbitCards(dao: ChatContentDao, chatId: String, before: Long): List<OrbitToolCard> = buildList {
    if (before > Long.MIN_VALUE) {
        for (source in dao.orbitCardSources(chatId, Long.MIN_VALUE, before - 1)) {
            val content = dao.orbitCardContent(chatId, source) ?: continue
            if (source.wakeCard) addAll(OrbitSpeech.savedTaskCards(source.timestamp, content))
            else addAll(OrbitSpeech.keyedCards(source.timestamp, OrbitSpeech.splitCards(OrbitSpeech.of(content)).second))
        }
    }
}

/** The quote the rows before [before] left for the words of the same reply (see [OrbitSpeech.openQuote]). */
internal suspend fun readEarlierOrbitQuote(dao: ChatContentDao, chatId: String, before: Long): String? {
    for (row in dao.orbitQuoteRows(chatId, before)) {
        val content = dao.orbitCardContent(chatId, row) ?: continue
        OrbitSpeech.openQuote(content)?.let { return it }
        // Words said since stand under any quote before them; a card alone does not.
        if (OrbitSpeech.splitCards(OrbitSpeech.of(content, remember = false)).first.isNotBlank()) return null
    }
    return null
}

/** A jump naming only a message follows its cards when the source has no words of its own. */
internal suspend fun orbitJumpTimestamp(dao: ChatContentDao, chatId: String, source: Long, piece: String?): Long {
    if (piece == null) {
        val candidate = dao.orbitCardSources(chatId, source, source).firstOrNull() ?: return source
        if (!candidate.wakeCard) {
            val content = dao.orbitCardContent(chatId, candidate) ?: return source
            val (words, cards) = OrbitSpeech.splitCards(OrbitSpeech.of(content))
            if (words.isNotBlank() || cards.isEmpty()) return source
        }
    } else if (!piece.startsWith("card:") ||
        dao.getMessageRolesAt(chatId, source).any { it.sender == OrbitChatCards.BACKGROUND_TASK_CARDS }) return source
    return dao.orbitCardHost(chatId, source) ?: source
}

/** Backfilling a hidden page can leave a gap before the live tail. Each side has its own edges. */
internal fun orbitContiguousPages(
    messages: List<ChatMessage>, metadata: List<ChatMessageProcessMetadata>,
): List<List<ChatMessage>> {
    if (messages.size < 2 || metadata.isEmpty()) return listOf(messages)
    var start = 0
    val pages = mutableListOf<List<ChatMessage>>()
    for (i in 1 until messages.size) {
        val found = metadata.binarySearchBy(messages[i - 1].timestamp) { it.timestamp }
        val next = if (found >= 0) found + 1 else -(found + 1)
        if (next < metadata.size && metadata[next].timestamp < messages[i].timestamp) {
            pages += messages.subList(start, i)
            start = i
        }
    }
    if (start == 0) return listOf(messages)
    pages += messages.subList(start, messages.size)
    return pages
}

@Composable
internal fun rememberOrbitWindowHistory(
    chatId: String?, messages: List<ChatMessage>, metadata: List<ChatMessageProcessMetadata>,
    reload: Long, hasOlder: Boolean, hasNewer: Boolean, busy: Boolean,
): OrbitWindowHistory {
    val pages = remember(messages, metadata) { orbitContiguousPages(messages, metadata) }
    val confirmed = remember(chatId) { OrbitConfirmedCards() }
    val shown = pages.mapIndexed { index, page ->
        rememberOrbitPageHistory(chatId, page, index > 0 || hasOlder, index < pages.lastIndex || hasNewer,
            index == pages.lastIndex && busy, metadata, confirmed, reload)
    }
    val window = if (shown.size == 1) shown.single() else remember(shown) {
        OrbitWindowHistory(shown.flatMap { it.rows }, shown.all { it.cardsReady },
            buildMap { shown.forEach { putAll(it.cardsByHost) } })
    }
    SideEffect { confirmed.byHost = window.cardsByHost }
    return window
}

/** Interior turns are complete in memory. Only the two edges can borrow cards or have a later host. */
@Composable
private fun rememberOrbitPageHistory(
    chatId: String?, messages: List<ChatMessage>, hasOlder: Boolean, hasNewer: Boolean, busy: Boolean,
    metadata: List<ChatMessageProcessMetadata>, confirmed: OrbitConfirmedCards, reload: Long,
): OrbitWindowHistory {
    val context = LocalContext.current
    val (firstTurnHost, lastTurnHost) = remember(messages) {
        var first: Long? = null
        var last: Long? = null
        var beforeUser = true
        for (message in messages) {
            if (message.startsOrbitTurn()) {
                beforeUser = false
                last = null
            } else if ((message.sender == "ai" || message.sender == OrbitChatCards.WAKE_TASK_CARD) &&
                !message.displayMode.isCollaborationEvent &&
                message.displayMode != ChatMessageDisplayMode.HIDDEN_PLACEHOLDER) {
                if (beforeUser) first = message.timestamp
                last = message.timestamp
            }
        }
        first to last
    }
    val laterHost = if (hasNewer && lastTurnHost != null && chatId != null) {
        key(chatId, lastTurnHost, reload) {
            // While reading, keep cards off a row that may still be in the middle of its turn.
            val outside by produceState<Boolean?>(null) {
                val host = withContext(Dispatchers.IO) {
                    AppDatabase.getDatabase(context).chatContentDao().orbitCardHost(chatId, lastTurnHost)
                }
                value = host != null && host > lastTurnHost
            }
            outside
        }
    } else false
    val outside = laterHost ?: (lastTurnHost !in confirmed.byHost)
    val earlier = if (hasOlder && chatId != null && firstTurnHost != null &&
        (firstTurnHost != lastTurnHost || (!busy && !outside))) {
        val before = messages.first().timestamp
        key(chatId, firstTurnHost, before, reload) {
            val cards by produceState<List<OrbitToolCard>?>(null) {
                value = withContext(Dispatchers.IO) {
                    readEarlierOrbitCards(AppDatabase.getDatabase(context).chatContentDao(), chatId, before)
                }
            }
            cards
        }
    } else emptyList()
    // Its words can be on this page while the reply goes on, or is still being written.
    val earlierQuote = if (hasOlder && chatId != null && firstTurnHost != null) {
        val before = messages.first().timestamp
        key(chatId, before, reload) {
            val quote by produceState<String?>(null) {
                value = withContext(Dispatchers.IO) {
                    readEarlierOrbitQuote(AppDatabase.getDatabase(context).chatContentDao(), chatId, before)
                }
            }
            quote
        }
    } else null
    return remember(messages, busy, earlier, earlierQuote, outside, laterHost, confirmed, metadata) {
        val prefix = earlier ?: confirmed.prefix(firstTurnHost, messages.first().timestamp, metadata)
        val hosts = mutableMapOf<Long, List<OrbitToolCard>>()
        val rows = OrbitSpeech.windowHistory(messages, busy = busy, earlierCards = prefix,
            lastReplyOutside = outside, earlierQuote = earlierQuote,
            // Unknown while neither the next page nor its times are read: the cards then show no time
            // of their own yet, rather than one the next page may take back.
            nextTurnAt = if (hasNewer) messages.lastOrNull()?.timestamp?.let { metadata.nextOrbitTurnAfter(it) ?: it } else null,
            onTurnCards = { host, cards -> hosts[host] = cards })
        OrbitWindowHistory(rows, laterHost != null && earlier != null, hosts)
    }
}

/** When the turn after a page ending at [last] opens, also when that turn is not loaded. */
internal fun List<ChatMessageProcessMetadata>.nextOrbitTurnAfter(last: Long): Long? {
    val found = binarySearchBy(last) { it.timestamp }
    for (i in (if (found >= 0) found + 1 else -(found + 1)) until size) {
        val row = this[i]
        if (startsOrbitTurn(row.sender, row.displayMode, row.sentAt, row.completedAt)) return row.timestamp
    }
    return null
}

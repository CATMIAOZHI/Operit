package com.ai.assistance.operit.ui.features.orbit

import android.content.Context
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import com.ai.assistance.operit.R
import com.ai.assistance.operit.core.chat.AIMessageManager
import com.ai.assistance.operit.core.tools.OrbitQuoteTools
import com.ai.assistance.operit.data.model.ChatMessage
import com.ai.assistance.operit.data.preferences.OrbitProfile
import com.ai.assistance.operit.data.repository.ChatHistoryManager
import com.ai.assistance.operit.features.orbit.OrbitBoardRepository
import com.ai.assistance.operit.features.orbit.OrbitMailClient
import com.ai.assistance.operit.features.orbit.OrbitMailContent
import com.ai.assistance.operit.features.orbit.OrbitMailItem
import com.ai.assistance.operit.features.orbit.OrbitMailQuotes
import com.ai.assistance.operit.features.orbit.OrbitMailStore
import com.ai.assistance.operit.features.orbit.OrbitPostbox
import com.ai.assistance.operit.ui.features.chat.components.OrbitPiece
import com.ai.assistance.operit.ui.features.chat.components.OrbitQuoted
import com.ai.assistance.operit.ui.features.chat.components.OrbitSpeech
import com.ai.assistance.operit.ui.features.chat.components.SummaryAction
import com.ai.assistance.operit.ui.features.chat.components.buildOrbitReplyTarget
import com.ai.assistance.operit.ui.features.chat.components.part.DevCard
import com.ai.assistance.operit.ui.features.chat.components.rawChunks
import com.ai.assistance.operit.util.AppLogger
import com.ai.assistance.operit.util.QuoteExcerpt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.text.DateFormat
import java.util.Date

private const val TAG = "OrbitQuoteSheet"

/** What a quote in a chat is of, as it is now. */
internal sealed interface OrbitQuoteSource {
    /** [words]: what the quote itself says of the mail. */
    class Mail(val quoted: OrbitMailQuotes.Quoted, val words: String) : OrbitQuoteSource

    /** A message of the chat, still in it; [text] is as much of it as was quoted, or, [kept], what the quote has of words it no longer says. */
    class Message(val text: String, val mine: Boolean, val time: Long, val kept: Boolean = false) : OrbitQuoteSource

    /** A post of the feed, or an [idea]; [there]: its page still shows it. */
    class Board(val item: OrbitBoardRepository.Item, val idea: Boolean, val images: List<File>, val there: Boolean) : OrbitQuoteSource

    /** What it is of is gone, or was no message: the words the quote kept, or, [whole], all of them. */
    class Words(val text: String, val markdown: Boolean, val whole: Boolean) : OrbitQuoteSource
}

internal suspend fun findQuoted(context: Context, orbitId: String, chatId: String, quoted: OrbitQuoted): OrbitQuoteSource = withContext(Dispatchers.IO) {
    val picked = quoted.picked?.let { OrbitMessageActions.shownText(context, asShown(it)).ifBlank { null } }
    if (!quoted.byOrbit) OrbitMailQuotes.behind(context, orbitId, quoted.timestamp)
        ?.let { return@withContext OrbitQuoteSource.Mail(it, picked ?: quoted.excerpt) }
    val words = quoted.picked?.let { AIMessageManager.quotedWords(context, it.content) } ?: quoted.excerpt
    val said = orNull {
        ChatHistoryManager.getInstance(context).loadChatMessagesByTimestamps(chatId, listOf(quoted.timestamp))
            .filter { if (quoted.byOrbit) OrbitQuoteTools.shows(it) else it.sender == "ai" || it.sender == "user" }.map(::asShown)
    }.orEmpty()
    // Two rows of a restored chat can carry one time: only what says these words is what was quoted.
    said.forEach { message ->
        quotedPart(context, message, words)?.let { return@withContext OrbitQuoteSource.Message(picked ?: it, message.sender == "user", message.timestamp) }
    }
    // Words no message says, only Orbit's quote: never shown as what the user said.
    if (quoted.byOrbit) return@withContext OrbitQuoteSource.Words(quoted.excerpt, markdown = false, whole = false)
    board(context, orbitId, OrbitBoardRepository.Board.FEED, quoted.timestamp, words)?.let { return@withContext it }
    board(context, orbitId, OrbitBoardRepository.Board.IDEAS, quoted.timestamp, words)?.let { return@withContext it }
    // The message says something else now (it was changed, or a card has moved on): the quote has what was answered.
    said.firstOrNull()?.let { return@withContext OrbitQuoteSource.Message(picked ?: quoted.excerpt, it.sender == "user", it.timestamp, kept = picked == null) }
    OrbitQuoteSource.Words(picked ?: quoted.excerpt, markdown = quoted.picked?.sender == "ai", whole = picked != null)
}

/** A reply without its thinking and tools, as the chat has it. */
private fun asShown(message: ChatMessage): ChatMessage =
    if (message.sender == "ai") message.copy(content = OrbitSpeech.of(message.content, remember = false), contentStream = null) else message

/** The words of [message], or of its one bubble, that a reply quotes as [excerpt]; null when none of them. */
internal fun quotedPart(context: Context, message: ChatMessage, excerpt: String): String? {
    fun words(piece: OrbitPiece?): String? = buildOrbitReplyTarget(context, message, orbitLook = true, piece = piece)
        .takeIf { AIMessageManager.quotedWords(context, it.content) == excerpt }
        ?.let { OrbitMessageActions.shownText(context, it) }
    return words(null) ?: if (message.sender == "ai") OrbitMessageActions.bubbles(context, message).firstNotNullOfOrNull { words(it) }
        // Orbit quotes of the user's message what the chat shows, not the files sent with it.
        else OrbitMessageActions.shownText(context, message).takeIf { it.isNotBlank() && AIMessageManager.quotedWords(context, it) == excerpt }
}

/** What a reply to a post or an [idea] quotes. */
internal fun boardQuote(item: OrbitBoardRepository.Item, idea: Boolean): String =
    item.title + "\n\n" + if (idea) item.body else OrbitBoardRepository.withoutCardFences(item.body)

private suspend fun board(context: Context, orbitId: String, board: OrbitBoardRepository.Board, time: Long, words: String): OrbitQuoteSource.Board? = orNull {
    val (all, visible) = OrbitBoardRepository(context, orbitId, board).listAllAndVisible()
    val idea = board == OrbitBoardRepository.Board.IDEAS
    val item = all.firstOrNull { it.createdAt == time && AIMessageManager.quotedWords(context, boardQuote(it, idea)) == words } ?: return@orNull null
    OrbitQuoteSource.Board(item, idea, if (idea) emptyList() else OrbitBoardRepository.imageFiles(context, orbitId, item),
        there = visible.any { it.id == item.id && (!idea || it.state == "OPEN" || it.state == "BUILT") })
}

private suspend fun <T> orNull(read: suspend () -> T?): T? = try {
    read()
} catch (e: CancellationException) {
    throw e
} catch (e: Exception) {
    AppLogger.w(TAG, "Could not look up a quote: ${e.javaClass.simpleName}")
    null
}

/** A text in parts short enough to be laid out one at a time, each cut out of it only when it shows. */
private class QuotePages(val markdown: Boolean, val size: Int, val at: (Int) -> String)

private fun pagesOf(text: String, markdown: Boolean): QuotePages {
    if (!markdown) return rawChunks(text).let { QuotePages(false, it.size, it::get) }
    val pages = artifactPages(text, markdown = true).filterNot { page -> (page.start until page.end).all { text[it].isWhitespace() } }
    // Markdown parts end at an empty line, which stays between them.
    return QuotePages(true, pages.size.coerceAtLeast(1)) { at ->
        pages.getOrNull(at)?.let { it.opens + text.substring(it.start, it.end) + it.closes }.orEmpty()
    }
}

private fun pagesOf(source: OrbitQuoteSource): QuotePages = when (source) {
    is OrbitQuoteSource.Mail -> pagesOf(source.words, markdown = false)
    is OrbitQuoteSource.Message -> pagesOf(source.text, markdown = !source.mine && !source.kept)
    is OrbitQuoteSource.Board -> pagesOf(OrbitBoardRepository.withoutCardFences(source.item.body), markdown = true)
    is OrbitQuoteSource.Words -> pagesOf(source.text, source.markdown)
}

/** A quoted mail being read: from no [box] when it was disconnected, and without [content] while there is none or a [problem]. */
private class QuotedMail(val box: OrbitPostbox?, val item: OrbitMailItem? = null, val content: OrbitMailContent? = null, val problem: Int? = null)

/** All of what [quoted] in the chat [chatId] is of, for the user to see what a message replies to. [onOpen] goes to where it is. */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun OrbitQuoteSheet(orbit: OrbitProfile, chatId: String, quoted: OrbitQuoted, onOpen: (OrbitQuoteSource) -> Unit, onDismiss: () -> Unit) {
    val context = LocalContext.current
    val found by produceState<Pair<OrbitQuoteSource, QuotePages>?>(null, orbit.id, chatId, quoted) {
        value = findQuoted(context, orbit.id, chatId, quoted).let { it to withContext(Dispatchers.Default) { pagesOf(it) } }
    }
    val (source, pages) = found ?: return
    var attempt by remember { mutableIntStateOf(0) }
    val mail by produceState<QuotedMail?>(null, source, attempt) {
        val wanted = (source as? OrbitQuoteSource.Mail)?.quoted ?: return@produceState
        value = null
        value = try {
            val box = OrbitMailClient.boxes(context, orbit.id).firstOrNull { it.id == wanted.box }
            if (box == null) QuotedMail(null, problem = R.string.orbit_mail_box_gone)
            else {
                val store = OrbitMailStore.of(context, orbit.id)
                val item = store.find(box.id, wanted.id)
                val held = store.held(box.id, wanted.id)
                if (held == null) value = QuotedMail(box, item)
                try {
                    QuotedMail(box, item, held ?: store.open(box, wanted.id))
                } catch (e: CancellationException) {
                    throw e
                } catch (e: Exception) {
                    QuotedMail(box, item, problem = OrbitMailClient.problem(e))
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            AppLogger.w(TAG, "Could not read a quoted mail: ${e.javaClass.simpleName}")
            QuotedMail(null, problem = R.string.orbit_connectors_err_other)
        }
    }
    val mailText = mail?.content?.text
    val mailParts by produceState<List<String>?>(null, mailText) { value = mailText?.let { withContext(Dispatchers.Default) { mailPieces(it) } } }
    val scope = rememberCoroutineScope()
    val sheet = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    fun open() { scope.launch { runCatching { sheet.hide() }; onOpen(source) } }
    val who = orbitName(orbit)
    val icon: String
    val title: Int
    val detail: String
    val action: Pair<String, Int>?
    val copy: String?
    when (source) {
        is OrbitQuoteSource.Mail -> {
            icon = "mail"; title = R.string.orbit_quote_mail
            detail = mail?.box?.email.orEmpty()
            action = ("mail-open" to R.string.orbit_mail_open).takeIf { mail?.box != null && mail?.problem != R.string.orbit_mail_err_gone }
            copy = mailText ?: source.words.takeIf { mail?.problem != null }
        }
        is OrbitQuoteSource.Message -> {
            icon = "reply"; title = R.string.orbit_quote_message
            detail = (if (source.mine) stringResource(R.string.orbit_transcript_me) else who) + " · " + quoteTime(source.time)
            action = "message-circle" to R.string.orbit_quote_in_chat
            copy = source.text
        }
        is OrbitQuoteSource.Board -> {
            icon = if (source.idea) OrbitTab.IDEAS.icon else OrbitTab.FEED.icon
            title = if (source.idea) R.string.orbit_quote_idea else R.string.orbit_quote_post
            detail = quoteTime(source.item.createdAt)
            action = (icon to if (source.idea) R.string.orbit_quote_in_ideas else R.string.orbit_quote_in_feed).takeIf { source.there }
            copy = source.item.title + "\n\n" + OrbitBoardRepository.withoutCardFences(source.item.body)
        }
        is OrbitQuoteSource.Words -> {
            icon = "reply"; title = R.string.orbit_quote_message
            detail = listOfNotNull(quoted.sender.ifBlank { null }, quoted.timestamp.takeIf { it > 0 }?.let(::quoteTime)).joinToString(" · ")
            action = null
            copy = source.text
        }
    }
    var link by remember { mutableStateOf<String?>(null) }
    OrbitModalBottomSheet(onDismissRequest = onDismiss, sheetState = sheet) {
        OrbitReaderWindow()
        LazyColumn(Modifier.fillMaxWidth(), contentPadding = PaddingValues(bottom = 28.dp)) {
            item("head") {
                Column(Modifier.padding(start = 20.dp, end = 20.dp, bottom = 12.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                    OrbitSaidHeader(icon, stringResource(title), detail)
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                        action?.let { SummaryAction(it.first, stringResource(it.second)) { open() } }
                        SummaryAction("copy", stringResource(R.string.copy), enabled = !copy.isNullOrBlank()) { orbitDevCopy(context, copy.orEmpty()) }
                    }
                }
            }
            when (source) {
                is OrbitQuoteSource.Mail -> {
                    val read = mail
                    val box = read?.box
                    if (box != null) item("mail-head") { Column { MailHead(read.content, read.item, box) } }
                    when {
                        read?.content != null -> when {
                            read.content.text.isBlank() -> item("mail") { MailText("") {} }
                            else -> mailParts?.let { parts -> items(parts.size) { MailPiece(parts[it]) { url -> link = url } } } ?: item("reading") { OrbitDelayedSpinner() }
                        }
                        read?.problem != null -> {
                            item("problem") {
                                val again = read.problem.takeIf { it != R.string.orbit_mail_box_gone && it != R.string.orbit_mail_err_gone && it != R.string.orbit_mail_err_sign_in }
                                MailBanner("circle-alert", stringResource(read.problem), again?.let { stringResource(R.string.orbit_mail_retry) }) { attempt++ }
                            }
                            if (box == null || read.item == null) quotedText(pages)
                        }
                        else -> item("reading") { OrbitDelayedSpinner() }
                    }
                }
                is OrbitQuoteSource.Message -> {
                    if (source.kept && QuoteExcerpt.isCut(source.text)) cutNote()
                    quotedText(pages)
                }
                is OrbitQuoteSource.Board -> {
                    item("title") {
                        SelectionContainer {
                            Text(source.item.title, Modifier.padding(start = 20.dp, end = 20.dp, bottom = 12.dp).semantics { heading() },
                                style = MaterialTheme.typography.titleLarge, fontWeight = FontWeight.SemiBold)
                        }
                    }
                    quotedText(pages)
                    if (source.images.isNotEmpty()) item("images") {
                        Column(Modifier.padding(horizontal = 16.dp)) { FeedImages(source.images, source.item.title, folded = false, onMore = {}) }
                    }
                }
                is OrbitQuoteSource.Words -> {
                    if (!source.whole && QuoteExcerpt.isCut(source.text)) cutNote()
                    quotedText(pages)
                }
            }
        }
        link?.let { OrbitLinkDialog(it, onDismiss = { link = null }) }
    }
}

private fun quoteTime(time: Long): String = DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT).format(Date(time))

/** Said above words whose middle the quote left out. */
private fun LazyListScope.cutNote() = item("cut") {
    Text(stringResource(R.string.orbit_quote_cut), Modifier.padding(start = 20.dp, end = 20.dp, bottom = 12.dp),
        style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
}

private fun LazyListScope.quotedText(pages: QuotePages) = items(pages.size) { at ->
    val last = at == pages.size - 1
    Column(Modifier.padding(horizontal = 16.dp)) {
        DevCard(first = at == 0, last = last) {
            val text = remember(pages, at) { pages.at(at).trim('\n').ifBlank { "…" } + if (pages.markdown && !last) "\n" else "" }
            if (pages.markdown) OrbitMarkdownText(text, Modifier.fillMaxWidth(), style = MaterialTheme.typography.bodyLarge)
            else SelectionContainer { Text(text, Modifier.fillMaxWidth(), style = MaterialTheme.typography.bodyLarge) }
        }
    }
}

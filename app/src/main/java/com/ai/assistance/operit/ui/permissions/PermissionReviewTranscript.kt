package com.ai.assistance.operit.ui.permissions

import com.ai.assistance.operit.data.model.ChatMessage
import com.ai.assistance.operit.data.model.ChatMessageDisplayMode
import com.ai.assistance.operit.services.ChatServiceCore
import com.ai.assistance.operit.util.ChatUtils
import kotlinx.coroutines.CancellationException

internal const val MAX_TRANSCRIPT_CANDIDATES = 24
internal const val MAX_TRANSCRIPT_MESSAGE_CHARS = 4_000
internal const val MAX_TRANSCRIPT_CHARS = 16_000

/** No ceiling of the window's own: only the candidate tail and the character budget bound it. */
internal const val NO_MESSAGE_CAP = Int.MAX_VALUE

/**
 * The reviewer's ceiling. It is deliberately [NO_MESSAGE_CAP]: the blocking reviewer has to see the
 * whole budget, and it is pinned here so a count cap cannot come back unnoticed. Only the
 * asynchronous classifier keeps a ceiling of its own.
 */
internal const val REVIEWER_MAX_TRANSCRIPT_MESSAGES = NO_MESSAGE_CAP

internal const val NO_TRANSCRIPT_TEXT = "(no transcript available)"
internal const val OMITTED_ENTRIES_NOTICE =
    "Host notice: older transcript entries are omitted, so this view is partial. Missing context is not a grant."
internal const val USER_ANCHOR_PREFIX = "[user anchor; older messages omitted]"

/**
 * What a delivered turn is called in the window. The reviewer has to read a turn the app delivered
 * as a delivery, and the row's own role name is the owner's, so the label is where that shows.
 */
internal const val DELIVERED_TURN_LABEL = "user turn delivered by the app"

/** One parent message offered to the transcript window. */
internal data class PermissionReviewTranscriptMessage(
    val timestamp: Long,
    val sender: String,
    val roleName: String,
    val content: String,
    val displayMode: ChatMessageDisplayMode = ChatMessageDisplayMode.NORMAL,
) {
    val isUser: Boolean
        get() =
            sender.equals("user", ignoreCase = true) || roleName.equals("user", ignoreCase = true)

    /**
     * Who the entry reads as: the owner, the agent path a collaboration row came from, or the
     * delivery a tool or the host made into this chat.
     */
    val label: String
        get() =
            if (displayMode.isDeliveredTurn) DELIVERED_TURN_LABEL
            else roleName.ifBlank { sender }
}

/** One rendered transcript entry, with the sender class the anchor fallback needs. */
internal data class PermissionReviewTranscriptEntry(val rendered: String, val isUser: Boolean)

/** Renders the sanitized entries, dropping blank content and the entry a live message replaces. */
internal fun permissionReviewTranscriptEntries(
    candidates: List<PermissionReviewTranscriptMessage>,
    maxMessageChars: Int,
    skipTimestamp: Long? = null,
): List<PermissionReviewTranscriptEntry> =
    candidates.mapNotNull { message ->
        if (skipTimestamp != null && message.timestamp == skipTimestamp) {
            return@mapNotNull null
        }
        val content =
            permissionReviewTranscriptContent(
                sender = message.sender,
                roleName = message.roleName,
                content = message.content,
                maxMessageChars = maxMessageChars,
            )
        if (content.isBlank()) return@mapNotNull null
        PermissionReviewTranscriptEntry(
            rendered = "[${message.label}]\n$content\n",
            isUser = message.isUser,
        )
    }

/**
 * Renders the newest entries that fit the character budget, oldest first.
 *
 * The window takes entries from the end, so growing the turn appends and the text an earlier review
 * already sent stays put while the budget holds. A provider that caches prompt prefixes then charges
 * the shared part at its cache price instead of the full input price, which is what makes a wider
 * window affordable: the entries gained here are the ones an earlier count cap used to cut, and a
 * restriction the owner stated early stays readable.
 *
 * The stability ends once the budget is full: the oldest entries then fall out and what is left
 * moves, so the guarantee is "stable while the budget holds", never "stable for a whole turn". Both
 * that and any ceiling are reported rather than silent: [OMITTED_ENTRIES_NOTICE] tells the reviewer
 * its view is partial, and a window that lost its user turn re-adds the last user entry so an action
 * is never read without the request it answers.
 *
 * [olderEntriesOmitted] is how the caller reports material that was cut before the window saw it,
 * which the window cannot notice on its own; the candidate tail a caller applies is the case that
 * needs it.
 */
internal fun renderPermissionReviewTranscriptWindow(
    entries: List<PermissionReviewTranscriptEntry>,
    maxMessages: Int,
    maxChars: Int,
    olderEntriesOmitted: Boolean = false,
): String {
    val newestFirst = mutableListOf<PermissionReviewTranscriptEntry>()
    var selectedChars = 0
    var omitted = false
    for (entry in entries.asReversed()) {
        if (newestFirst.size >= maxMessages) {
            omitted = true
            break
        }
        if (selectedChars + entry.rendered.length > maxChars) {
            omitted = true
            continue
        }
        newestFirst += entry
        selectedChars += entry.rendered.length
    }
    val selected = newestFirst.asReversed()
    val rendered = mutableListOf<String>()
    if (omitted || olderEntriesOmitted) rendered += "$OMITTED_ENTRIES_NOTICE\n"
    if (selected.none { entry -> entry.isUser }) {
        entries.lastOrNull { entry -> entry.isUser }?.let { anchor ->
            rendered += "$USER_ANCHOR_PREFIX\n${anchor.rendered}"
        }
    }
    rendered += selected.map { entry -> entry.rendered }
    return rendered.joinToString(separator = "").ifBlank { NO_TRANSCRIPT_TEXT }
}

private const val PERMISSION_REVIEW_HISTORY_PAGE_SIZE = 32

private fun ChatMessage.toPermissionReviewTranscriptMessage() =
    PermissionReviewTranscriptMessage(
        timestamp = timestamp,
        sender = sender,
        roleName = roleName,
        content = content,
        displayMode = displayMode,
    )

/**
 * Reads the parent history the way the window and the continuation cursor both need it: every entry
 * passes through the prefix hash, but only the newest ones are kept. A long-lived chat is never held
 * whole, and nothing of it outlives this call except that tail and the hashes. [cursorSize] is the
 * prefix a remembered cursor names, so its hash is ready to be checked. An unreadable history reads
 * as an empty one, as it always has.
 */
internal suspend fun loadPermissionReviewHistory(
    chatCore: ChatServiceCore,
    parentChatId: String,
    cursorSize: Int?,
    timingScopeId: String?,
): PermissionReviewHistory {
    val builder = PermissionReviewHistoryBuilder(wantedPrefixSize = cursorSize, timingScopeId = timingScopeId)
    try {
        chatCore.getChatHistoryDelegate().forEachChatHistoryPage(
            parentChatId,
            PERMISSION_REVIEW_HISTORY_PAGE_SIZE,
        ) { page ->
            page.forEach { message -> builder.add(message.toPermissionReviewTranscriptMessage()) }
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        return PermissionReviewHistory.EMPTY
    }
    return builder.build()
}

/**
 * The newest part of the parent history, enough for one window: the candidate tail and one entry
 * more, so a history longer than the tail still reports the omission.
 */
internal suspend fun loadRecentPermissionReviewTranscriptMessages(
    chatCore: ChatServiceCore,
    parentChatId: String,
): List<PermissionReviewTranscriptMessage> =
    try {
        chatCore.getChatHistoryDelegate()
            .getChatHistoryTail(parentChatId, MAX_TRANSCRIPT_CANDIDATES + 1)
            .map { message -> message.toPermissionReviewTranscriptMessage() }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        emptyList()
    }

/**
 * The persisted copy of the answer under review, looked up by its time when it is older than the
 * recent part of the history: a regenerated older reply keeps its time and so its label.
 */
private suspend fun loadPersistedLiveAssistant(
    chatCore: ChatServiceCore,
    parentChatId: String,
    timingScopeId: String?,
): PermissionReviewTranscriptMessage? {
    val timestamp = timingScopeId?.toLongOrNull() ?: return null
    return try {
        chatCore.getChatHistoryDelegate()
            .getMessageSpeakersAt(parentChatId, timestamp)
            .map { message -> message.toPermissionReviewTranscriptMessage() }
            .let { rows -> persistedLiveAssistantMessage(rows, timingScopeId) }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        null
    }
}

/**
 * Renders the recent parent transcript shared by the blocking reviewer and the asynchronous risk
 * classifier, bounded by [maxChars] and by the ceiling the caller passes. The reviewer passes
 * [REVIEWER_MAX_TRANSCRIPT_MESSAGES] and so has no count ceiling of its own, which makes its window a
 * superset of the window a count cap used to produce; the classifier passes its own smaller ceiling.
 * The classifier additionally receives the retained user instructions, so a restriction that scrolled
 * out of this window is still visible to it.
 *
 * The candidate tail bounds the history the window is even offered, so a history beyond it is
 * reported as an omission: the reviewer prompt reads a missing [OMITTED_ENTRIES_NOTICE] as "nothing
 * was left out", and a conversation whose tail fits the budget would otherwise look complete. The
 * check is made on the offered messages, so it reports an omission whenever the tail was cut rather
 * than only when an entry was really dropped, which errs towards saying the view is partial.
 */
internal suspend fun buildPermissionReviewTranscript(
    chatCore: ChatServiceCore,
    parentChatId: String,
    timingScopeId: String?,
    liveAssistantContent: CharSequence?,
    maxMessages: Int,
    maxMessageChars: Int = MAX_TRANSCRIPT_MESSAGE_CHARS,
    maxChars: Int = MAX_TRANSCRIPT_CHARS,
): String {
    val history = loadRecentPermissionReviewTranscriptMessages(chatCore, parentChatId)
    val persistedLiveAssistant =
        if (liveAssistantContent == null) {
            null
        } else {
            persistedLiveAssistantMessage(history, timingScopeId)
                ?: loadPersistedLiveAssistant(chatCore, parentChatId, timingScopeId)
        }
    return buildPermissionReviewTranscript(
        history = history,
        timingScopeId = timingScopeId,
        liveAssistantContent = liveAssistantContent,
        maxMessages = maxMessages,
        maxMessageChars = maxMessageChars,
        maxChars = maxChars,
        findPersistedLiveAssistant = { persistedLiveAssistant },
    )
}

/**
 * The same window over a history the caller already loaded, so one review reads the history once and
 * uses the same list for its window and for its continuation cursor.
 */
internal fun buildPermissionReviewTranscript(
    history: List<PermissionReviewTranscriptMessage>,
    timingScopeId: String?,
    liveAssistantContent: CharSequence?,
    maxMessages: Int,
    maxMessageChars: Int = MAX_TRANSCRIPT_MESSAGE_CHARS,
    maxChars: Int = MAX_TRANSCRIPT_CHARS,
    /** Where the persisted copy of the live answer is, when [history] holds only part of the chat. */
    findPersistedLiveAssistant: () -> PermissionReviewTranscriptMessage? = {
        persistedLiveAssistantMessage(history, timingScopeId)
    },
): String {
    val sanitizedLiveAssistant =
        sanitizedLiveAssistantContent(liveAssistantContent, maxMessageChars)
    val persistedLiveAssistant =
        sanitizedLiveAssistant?.let { findPersistedLiveAssistant() }

    val candidates = history.takeLast(MAX_TRANSCRIPT_CANDIDATES)
    val entries =
        permissionReviewTranscriptEntries(
                candidates = candidates,
                maxMessageChars = maxMessageChars,
                skipTimestamp = persistedLiveAssistant?.timestamp,
            )
            .toMutableList()
    sanitizedLiveAssistant?.let { liveContent ->
        val role =
            persistedLiveAssistant?.let { message -> message.roleName.ifBlank { message.sender } }
                ?: "assistant"
        val rendered = "[$role]\n$liveContent\n"
        entries += PermissionReviewTranscriptEntry(rendered = rendered, isUser = false)
    }

    return renderPermissionReviewTranscriptWindow(
        entries = entries,
        maxMessages = maxMessages,
        maxChars = maxChars,
        olderEntriesOmitted = candidates.size < history.size,
    )
}

/** The live assistant text a review may show, or null when there is nothing worth showing. */
internal fun sanitizedLiveAssistantContent(
    liveAssistantContent: CharSequence?,
    maxMessageChars: Int,
): String? =
    liveAssistantContent
        ?.let { content ->
            permissionReviewTranscriptContent(
                sender = "ai",
                roleName = "assistant",
                content = content,
                maxMessageChars = maxMessageChars,
            )
        }
        ?.takeIf(String::isNotBlank)

/** The persisted message a live assistant entry stands in for, matched by the turn's scope id. */
internal fun persistedLiveAssistantMessage(
    history: List<PermissionReviewTranscriptMessage>,
    timingScopeId: String?,
): PermissionReviewTranscriptMessage? =
    history.lastOrNull { message ->
        isAssistantTranscriptMessage(message.sender, message.roleName) &&
            message.timestamp.toString() == timingScopeId
    }

/**
 * One entry's text, cut to [maxMessageChars].
 *
 * Assistant text is stripped of thinking blocks and cut in a single bounded pass, so a turn that
 * grew to megabytes is never copied in full for the few thousand characters the review shows. User
 * and delivered turns keep their text as delivered and are cut on their own. [maxMessageChars]
 * defaults to the budget the transcript itself cuts to, so leaving it out is the review's own cut
 * rather than a read of the whole entry.
 */
internal fun permissionReviewTranscriptContent(
    sender: String,
    roleName: String,
    content: CharSequence,
    maxMessageChars: Int = MAX_TRANSCRIPT_MESSAGE_CHARS,
): String =
    if (sender.equals("ai", ignoreCase = true) ||
        roleName.equals("assistant", ignoreCase = true)
    ) {
        truncateTranscriptMessage(
            ChatUtils.removeThinkingContentWindow(content, maxMessageChars)
        )
    } else {
        truncateTranscriptMessage(content, maxMessageChars)
    }

internal fun truncateTranscriptMessage(value: CharSequence, maxMessageChars: Int): String {
    if (value.length <= maxMessageChars) return value.toString()
    val omitted = value.length - maxMessageChars
    val marker = "\n<transcript_truncated omitted_chars=\"$omitted\" />\n"
    val available = (maxMessageChars - marker.length).coerceAtLeast(0)
    val prefix = available / 2
    return value.take(prefix).toString() + marker + value.takeLast(available - prefix)
}

/**
 * [truncateTranscriptMessage] for a text the scan already windowed, in the same shape.
 *
 * The window holds the head and the tail of the trimmed visible text under the same budget it was
 * scanned for, so the two slices this cuts are the slices the unwindowed call would have cut,
 * without the copy of the whole text.
 */
internal fun truncateTranscriptMessage(window: ChatUtils.DisplayOnlyVisibleText): String {
    val maxMessageChars = window.windowChars
    if (window.length <= maxMessageChars) return window.headWindow
    val omitted = window.length - maxMessageChars
    val marker = "\n<transcript_truncated omitted_chars=\"$omitted\" />\n"
    val available = (maxMessageChars - marker.length).coerceAtLeast(0)
    val prefix = available / 2
    return window.headWindow.take(prefix) +
        marker +
        window.tailWindow.takeLast(available - prefix)
}

internal fun isAssistantTranscriptMessage(sender: String, roleName: String): Boolean =
    sender.equals("ai", ignoreCase = true) || roleName.equals("assistant", ignoreCase = true)

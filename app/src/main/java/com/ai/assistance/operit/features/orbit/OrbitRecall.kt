package com.ai.assistance.operit.features.orbit

import android.content.Context
import com.ai.assistance.operit.R
import com.ai.assistance.operit.api.chat.llmprovider.MediaLinkParser
import com.ai.assistance.operit.core.chat.hooks.PromptTurn
import com.ai.assistance.operit.core.chat.hooks.PromptTurnKind
import com.ai.assistance.operit.data.model.AttachmentInfo
import com.ai.assistance.operit.data.model.ChatMessage
import com.ai.assistance.operit.data.model.ChatMessageDisplayMode
import com.ai.assistance.operit.util.ChatMarkupRegex
import com.ai.assistance.operit.util.MediaPoolManager
import com.ai.assistance.operit.util.QuoteExcerpt
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update

/**
 * Taking back a message. For two minutes after sending it the user can recall what they wrote in an
 * Orbit chat: its row stays as a note that a message was recalled, and its text is deleted, so Orbit
 * reads only the note. What it said is kept in memory alone, for the user to edit and send again and
 * for a reply already being written to lose it too (see [scrub]).
 */
internal object OrbitRecall {
    const val WINDOW_MS = 2 * 60_000L

    /** What the model reads in the place of a recalled message. */
    const val NOTE = "[orbit-recall] The user recalled the message that was here. Its text has been deleted."

    /** The last messages of a chat kept for editing again; older ones are forgotten. */
    private const val KEEP = 20

    private val _recalled = MutableStateFlow<Map<String, List<ChatMessage>>>(emptyMap())

    /** Chat id to its recalled messages as they were, while the app runs. */
    val recalled: StateFlow<Map<String, List<ChatMessage>>> = _recalled.asStateFlow()

    /** When the user sent [message]; one slipped into a running reply is saved later than that. */
    fun sentAt(message: ChatMessage): Long =
        if (message.completedAt in 1 until message.timestamp) message.completedAt else message.timestamp

    /** The user's own words, sent at most two minutes before [now]. */
    fun canRecall(message: ChatMessage, now: Long): Boolean = message.sender == "user" &&
        message.displayMode == ChatMessageDisplayMode.NORMAL && now - sentAt(message) <= WINDOW_MS

    fun keep(chatId: String, message: ChatMessage) = _recalled.update { all ->
        all + (chatId to (all[chatId].orEmpty().filterNot { it.timestamp == message.timestamp } + message).takeLast(KEEP))
    }

    fun forget(chatId: String, timestamp: Long) = _recalled.update { all ->
        val left = all[chatId]?.filterNot { it.timestamp == timestamp } ?: return@update all
        if (left.isEmpty()) all - chatId else all + (chatId to left)
    }

    fun find(chatId: String, timestamp: Long): ChatMessage? =
        _recalled.value[chatId]?.firstOrNull { it.timestamp == timestamp }

    /** The recalled messages of [chatId], another list after each recall; null when there are none. */
    fun of(chatId: String?): List<ChatMessage>? = chatId?.let { _recalled.value[it] }

    /** What the chat shows in the place of a recalled message, and of its words where another message quotes it. */
    fun shown(context: Context): String = context.getString(R.string.orbit_recalled_message)

    /** Chat id to the message its title was made from, by time, and that title. */
    private val titles = ConcurrentHashMap<String, Pair<Long, String>>()

    /** [title] was made from the message at [timestamp]. */
    fun titled(chatId: String, timestamp: Long, title: String) {
        titles[chatId] = timestamp to title
    }

    /** The title made from the message at [timestamp], asked for once: it goes with that message. */
    fun takeTitle(chatId: String, timestamp: Long): String? =
        titles[chatId]?.takeIf { it.first == timestamp && titles.remove(chatId, it) }?.second

    /**
     * [history] of a turn already running in [chatId], with the messages recalled since it read the
     * chat replaced by [NOTE], and their words gone from the quotes of them. The same list when it has
     * none. A user message starts with the time it was sent, which tells it from another of the same words.
     */
    fun scrub(context: Context, chatId: String?, history: List<PromptTurn>): List<PromptTurn> {
        val gone = of(chatId) ?: return history
        val shown = shown(context)
        val said = gone.map { message ->
            fun stamped(text: String) = OrbitMessageTime.stamp(context, PromptTurn(PromptTurnKind.USER, text), sentAt(message)).content
            stamped(message.content.trimEnd()) to stamped(NOTE)
        }
        fun withoutThem(text: String) = said.fold(text) { left, (words, note) -> withoutMessage(left, words, note) }
        var changed = false
        val left = history.map { turn ->
            val user = turn.kind == PromptTurnKind.USER
            val before = if (user) withoutThem(turn.content) else turn.content
            var text = withoutQuotes(before, gone, shown)
            // One that quotes another was kept as it was, or, taken back after that one, without its words.
            if (user && text != before) text = withoutThem(text)
            if (text == turn.content) turn else turn.copy(content = text).also { changed = true }
        }
        return if (changed) left else history
    }

    /**
     * The [turns] of a running turn that a summary put in its request [at] stands for, the [earlier]
     * summary of that turn among them. A summary may tell of a message the user then takes back; what
     * it read is held while one still can be. [kept] is the request it took in that also follows it
     * word for word, if any.
     */
    class Summarized(
        private val turns: List<PromptTurn>, private val kept: PromptTurn?, private val at: Long, private val earlier: Summarized?,
    ) {
        /**
         * [request] with the turns themselves in the place of its summary when that one, or one before
         * it, [read] a message, and what the summary still left in it stands for. Null when none did.
         */
        fun putBack(request: List<PromptTurn>, read: (List<PromptTurn>) -> Boolean): Pair<List<PromptTurn>, Summarized?>? {
            val before = earlier?.putBack(turns, read)
            if (before == null && !read(turns)) return null
            return inPlace(request, before?.first ?: turns) to if (before == null) earlier else before.second
        }

        /** [whole]: [turns], or with those an earlier summary stood for back among them too. */
        private fun inPlace(request: List<PromptTurn>, whole: List<PromptTurn>): List<PromptTurn> {
            val summary = request.indexOfLast { it.kind == PromptTurnKind.SUMMARY }
            if (summary < 0) return request
            val after = request.subList(summary + 1, request.size)
            fun holds(turns: List<PromptTurn>, words: String) = turns.any { it.kind == PromptTurnKind.USER && words in it.content }
            val again = kept?.content?.takeIf { holds(turns, it) || holds(whole, it) }
            val first = after.firstOrNull()?.takeIf { it.kind == PromptTurnKind.USER }
            // What the user sent right after the kept request may have joined it, and stays.
            val rest = when {
                again == null || first == null -> after
                first.content == again -> after.drop(1)
                first.content.startsWith(again + "\n") -> listOf(first.copy(content = first.content.drop(again.length + 1))) + after.drop(1)
                else -> after
            }
            return whole + rest
        }

        /** Only the summaries put in since [time]. */
        fun since(time: Long): Summarized? {
            if (at < time) return null
            val left = earlier?.since(time)
            return if (left === earlier) this else Summarized(turns, kept, at, left)
        }
    }

    /** The end of a message within a turn: of the turn too, or the next message's time follows. */
    private val messageEnd = Regex("\\s*?(?:\\z|\\n\\[\\d{4}-\\d\\d-\\d\\d )")

    /** A user turn can hold several messages; only a whole one is taken out, not the start of a longer one. */
    private fun withoutMessage(text: String, words: String, note: String): String {
        var at = text.indexOf(words)
        while (at >= 0) {
            if (messageEnd.matchesAt(text, at + words.length)) return text.replaceRange(at, at + words.length, note)
            at = text.indexOf(words, at + 1)
        }
        return text
    }

    /** [text] of [chatId] without the words its quotes hold of messages recalled there. */
    fun withoutQuotes(context: Context, chatId: String?, text: String): String =
        of(chatId)?.let { withoutQuotes(text, it, shown(context)) } ?: text

    /** The user's quotes (a reply tag) and Orbit's own (its quoting tool's result) of [gone] say [shown] instead. */
    fun withoutQuotes(text: String, gone: List<ChatMessage>, shown: String): String {
        // A long reply is looked through every second while it is written: most hold no quote at all.
        if ("<reply_to" !in text && "\"message_id\":" !in text) return text
        return gone.fold(text) { said, message ->
            val time = message.timestamp
            var left = said
            if ("timestamp=\"$time\"" in left) left = left.replace(
                Regex("(<reply_to\\s+sender=\"[^\"]*\"\\s+timestamp=\"$time\">[^<\"]*)\"[^<]*\"(</reply_to>)")
            ) { it.groupValues[1] + "\"" + shown + "\"" + it.groupValues[2] }
            if ("\"message_id\":$time," in left) left = left.replace(
                Regex("(\"message_id\":$time,\"from\":\"user\",\"excerpt\":)\"[^\"\\\\]*+(?:\\\\.[^\"\\\\]*+)*+\"")
            ) { it.groupValues[1] + org.json.JSONObject.quote(shown) }
            left
        }
    }

    /** What goes back above and into the input box to edit a message again. */
    class Draft(val text: String, val attachments: List<AttachmentInfo>, val reply: ChatMessage?)

    /** [message] as the input box held it before it was sent. Blocking IO. */
    fun draftOf(context: Context, message: ChatMessage): Draft {
        // A workspace's state is written anew when the message is sent.
        val content = message.content.replace(ChatMarkupRegex.workspaceAttachmentTag, "")
        val text = listOf(
            ChatMarkupRegex.replyToTag, ChatMarkupRegex.attachmentTag, ChatMarkupRegex.attachmentSelfClosingTag,
            ChatMarkupRegex.memoryTag, ChatMarkupRegex.proxySenderTag,
        ).fold(content) { rest, tag -> rest.replace(tag, "") }
        // Put before an image's content when it is sent, and again the next time.
        val unread = context.getString(R.string.ai_message_image_attached_on_demand_notice)
        val attachments = ChatMarkupRegex.attachmentDataTag.findAll(content).map { tag ->
            AttachmentInfo(
                filePath = tag.groupValues[1], fileName = tag.groupValues[2], mimeType = tag.groupValues[3],
                fileSize = tag.groupValues[4].toLongOrNull() ?: 0L, content = tag.groupValues[5].removePrefix(unread).trim(),
                // It was sent once, and by its path: taking it out of the input box deletes no file, and
                // sending it again gives the model its path again.
                orbitReference = true,
            )
        }.filter { !File(it.filePath).isAbsolute || File(it.filePath).exists() }.toList() +
            MediaLinkParser.extractMediaLinkTags(content).mapNotNull { clipOf(context, it.type, it.id) }
        val reply = ChatMarkupRegex.replyToTag.find(content)?.let { tag ->
            val at = tag.groupValues[2].toLongOrNull() ?: return@let null
            val name = tag.groupValues[1]
            ChatMessage(
                sender = when {
                    OrbitMailQuotes.isQuote(context, at) -> OrbitMailQuotes.SENDER
                    name == context.getString(R.string.message_role_user) || name == context.getString(R.string.ai_message_user) -> "user"
                    else -> "ai"
                },
                content = QuoteExcerpt.wordsIn(tag.groupValues[3]), timestamp = at, roleName = name,
            )
        }
        return Draft(MediaLinkParser.removeMediaLinks(MediaLinkParser.removeImageLinks(text)).trim(), attachments, reply)
    }

    /** A sound or video given to the model itself is stored without its file: written out as one again. */
    private fun clipOf(context: Context, type: String, id: String): AttachmentInfo? {
        if (type != "audio" && type != "video") return null
        val mime = MediaPoolManager.mimeTypeOf(id) ?: return null
        val ending = android.webkit.MimeTypeMap.getSingleton().getExtensionFromMimeType(mime) ?: mime.substringAfter('/')
        val folder = File(context.cacheDir, "orbit_recall").apply { mkdirs() }
        folder.listFiles()?.forEach { if (System.currentTimeMillis() - it.lastModified() > CLIP_KEPT_MS) it.delete() }
        val file = File(folder, "${File(id).name}.$ending")
        // Tapped twice, it is written once.
        synchronized(clipLock) {
            if (file.isFile) return@synchronized
            val partial = File(folder, "${file.name}.tmp")
            if (!MediaPoolManager.writeDecoded(id, partial) || !partial.renameTo(file)) {
                partial.delete()
                return null
            }
        }
        return AttachmentInfo(filePath = file.absolutePath, fileName = "$type.$ending", mimeType = mime, fileSize = file.length())
    }

    private val clipLock = Any()

    /** A clip written out is put in the media pool again when it is sent; older files are left over. */
    private const val CLIP_KEPT_MS = 24 * 60 * 60_000L
}

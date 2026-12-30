package com.ai.assistance.operit.core.tools

import android.content.Context
import com.ai.assistance.operit.api.chat.enhance.ToolExecutionManager
import com.ai.assistance.operit.core.chat.AIMessageManager
import com.ai.assistance.operit.data.db.AppDatabase
import com.ai.assistance.operit.data.model.AITool
import com.ai.assistance.operit.data.model.ChatMessage
import com.ai.assistance.operit.data.model.ChatMessageDisplayMode
import com.ai.assistance.operit.data.model.ToolParameterSchema
import com.ai.assistance.operit.data.model.ToolPrompt
import com.ai.assistance.operit.data.model.ToolResult
import com.ai.assistance.operit.data.preferences.OrbitPreferences
import com.ai.assistance.operit.data.repository.ChatHistoryManager
import com.ai.assistance.operit.features.orbit.OrbitWeixin
import com.ai.assistance.operit.ui.features.chat.components.OrbitPiece
import com.ai.assistance.operit.ui.features.chat.components.OrbitSpeech
import com.ai.assistance.operit.ui.features.chat.components.buildOrbitReplyTarget
import com.ai.assistance.operit.ui.features.chat.components.startsOrbitTurn
import com.ai.assistance.operit.ui.features.orbit.OrbitMessageActions
import kotlinx.coroutines.CancellationException
import org.json.JSONObject

/**
 * Orbit replies to one message in particular, as the user does with "Reply": what it says next shows
 * under a quote of that message. The result carries the quote; the chat reads it there (see [OrbitSpeech]).
 */
internal object OrbitQuoteTools {
    const val NAME = "orbit_quote"
    /** In the result: the message quoted. */
    const val QUOTED = "quoted"
    const val MESSAGE_ID = "message_id"
    const val EXCERPT = "excerpt"

    private const val PAGE = 80
    /** How many older messages with the words, maybe only in a tool's output or in thinking, are looked into. */
    private const val TRIES = 100
    /** Spaces and Markdown marks, which Orbit copies or leaves out: words are compared without them. ChatContentDao.lastSaidAt has the same. */
    private const val PASSED = " \n\r\t\u00A0\u202F\u3000*_`~"
    private val PARTS = Regex("[A-Za-z]+|[^A-Za-z]")

    val prompt = ToolPrompt(
        name = NAME,
        description = "引用当前聊天里的一条消息来回复，就像用户长按消息点「回复」：你接下来写的第一段话，上方会显示被引用的原话，用户点一下能看全文。",
        parametersStructured = listOf(
            ToolParameterSchema("text", description = "要引用的消息里的一小段原话，照抄，不用抄全；会在整个聊天里找最近一条包含它的消息", required = false),
            ToolParameterSchema("from", description = "配合 text：user（默认）找用户说的，you 找你自己说过的", required = false),
            ToolParameterSchema(MESSAGE_ID, description = "orbit_chat read 或 search_chat_history 返回的 message_id，指定就引用这一条；可以再填 text 核对是不是那条，你自己的消息分成几个气泡时，会只引用有这句话的气泡", required = false),
        ),
        details = """
  - 都不填，就引用用户最新的一条消息。
  - 先调用它，再写回复。引用只挂在后面的第一个气泡上；要分别回几条消息，就引用、写回复，再引用、再写回复。还没写话就又调用一次，以最后一次为准。
  - 什么时候用：用户一连发了好几条，你在回其中一条；回头接前面聊过的事；用户要你引用。正常一问一答不用引用，不要每条都引用。
  - 被引用的话会自动显示，回复里不要再抄一遍。
  - 很早的、已经不在你上下文里的消息也能引用：先用 search_chat_history 搜到它，再填 message_id。text 找的是最近一条：用户这次的话里也有那几个字、或者说过好几次时，会找成别的那条，要用 message_id。
  - 只能引用当前聊天里看得见的消息，别的聊天里的不行。
""",
    )

    fun execute(context: Context, tool: AITool): ToolResult = runBlockingIoPreservingToolRuntimeContext {
        try {
            val chatId = ToolExecutionManager.currentToolRuntimeContext()?.callerChatId
            val orbit = checkNotNull(OrbitPreferences.getInstance(context).current().orbitForChat(chatId)) {
                "Quoting only works in a chat with the user"
            }
            checkNotNull(chatId)
            require(chatId !in OrbitWeixin.channelChats(context, orbit.id)) {
                "This chat is read in WeChat, which cannot show a quote; just reply in words"
            }
            val args = tool.parameters.associate { it.name to it.value.trim() }.filterValues { it.isNotEmpty() }
            val history = ChatHistoryManager.getInstance(context)
            val id = args[MESSAGE_ID]
            val text = args["text"]
            val (message, excerpt) = if (id != null) {
                val number = id.toLongOrNull()
                    ?: error("$MESSAGE_ID must be the whole number orbit_chat read or search_chat_history returned, got \"${id.take(40)}\"")
                // orbit_chat numbers a message by its time, search_chat_history by its row, which never gets as large.
                val said = history.loadChatMessagesByTimestamps(chatId, listOf(number))
                    .ifEmpty { listOfNotNull(history.loadChatMessageByRow(chatId, number)) }.filter(::shows)
                require(said.isNotEmpty()) {
                    "No visible message $id in this chat, and one of another chat cannot be quoted here. For this chat's ids use " +
                        "orbit_chat read with chat_id=$chatId, or search_chat_history with session_id=$chatId"
                }
                val words = text?.let(::plain)?.ifEmpty { null }
                said.firstNotNullOfOrNull { m -> excerptOf(context, m, words)?.let { m to it } }
                    ?: error(if (words == null) NO_WORDS else "Message $id does not show those words; leave text out to quote it from its start")
            } else {
                val own = when (args["from"]?.lowercase()) {
                    null, "user" -> false
                    "you" -> true
                    else -> error("from must be user or you, got \"${args["from"]?.take(40)}\"")
                }
                require(!own || text != null) { "from=you needs text: some words of your own message" }
                val dao = AppDatabase.getDatabase(context).chatContentDao()
                val bare = bare(text.orEmpty())
                val parts = parts(text.orEmpty())
                find(chatId, text, own, history.loadChatMessagesDesc(chatId, PAGE), { before ->
                    dao.lastSaidAt(chatId, if (own) "ai" else "user", bare, parts, before)
                        ?.let { it to history.loadChatMessagesByTimestamps(chatId, listOf(it)) }
                }) { m, words -> excerptOf(context, m, words) }
            }
            ToolResult(NAME, true, StringResultData(JSONObject()
                .put(QUOTED, JSONObject().put(MESSAGE_ID, message.timestamp)
                    .put("from", if (message.sender == "user") "user" else "you").put(EXCERPT, excerpt))
                .put("note", "Now write the reply. The quote shows by itself above the next words you write; do not repeat it.").toString()))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            ToolResult(NAME, false, StringResultData(""), error = e.message ?: e.toString())
        }
    }

    private const val NO_WORDS = "That message has no words to quote; just reply"

    /** Whether the chat shows [m] as someone's words; also what Orbit said before the user slipped a message into its reply. */
    internal fun shows(m: ChatMessage) = when (m.displayMode) {
        ChatMessageDisplayMode.NORMAL -> m.sender == "user" || m.sender == "ai"
        ChatMessageDisplayMode.ASSISTANT_INTERMEDIATE -> m.sender == "ai"
        else -> false
    }

    /**
     * The newest message saying [text], the user's or Orbit's [own]; without [text], the user's newest. It is
     * among the [latest] rows of the chat, newest first, or, however old, one [older] finds: from before
     * a time, the next with the words anywhere in its text, with its time.
     */
    internal suspend fun find(
        chatId: String, text: String?, own: Boolean,
        latest: List<ChatMessage>,
        older: suspend (before: Long) -> Pair<Long, List<ChatMessage>>?,
        excerpt: (ChatMessage, words: String?) -> String?,
    ): Pair<ChatMessage, String> {
        val words = text?.let(::plain)
        require(words == null || words.isNotEmpty()) { "text needs some words of the message" }
        val search = "search_chat_history with session_id=$chatId and pass its $MESSAGE_ID"
        fun said(m: ChatMessage): Pair<ChatMessage, String>? {
            if (!shows(m) || m.sender != if (own) "ai" else "user") return null
            val found = excerpt(m, words)
            if (found == null && words == null) error(NO_WORDS)
            return found?.let { m to it }
        }
        // What Orbit said since this turn began is the reply being written.
        var past = !own
        for (m in latest) {
            if (past) said(m)?.let { return it }
            if (m.startsOrbitTurn()) past = true
        }
        if (latest.size >= PAGE) {
            // A row written at the very time of the last one may be outside the page.
            var before = latest.last().timestamp + 1
            var tries = 0
            while (true) {
                val (time, rows) = older(before) ?: break
                rows.firstNotNullOfOrNull(::said)?.let { return it }
                if (++tries == TRIES) error("Looked into $TRIES older messages with these words and none shows them to the user, " +
                    "so there may be an older one. Find it by its time with $search")
                before = time
            }
        }
        if (words == null) error("No message of the user's to quote")
        error("No message of ${if (own) "yours" else "the user's"} in this chat was found with those words. Copy fewer of them exactly, set " +
            "from=${if (own) "user" else "you"} if ${if (own) "the user" else "you"} said it, or find it with $search")
    }

    /**
     * What a quote keeps of [message], as when the user replies to it, so a tap on the quote finds it
     * again; with [words], only if it says them, and then of the bubble that does. Null when nothing.
     */
    internal fun excerptOf(context: Context, message: ChatMessage, words: String?): String? {
        val ai = message.sender == "ai"
        // Of the user's message, what the chat shows: a file sent with it is no part of the words.
        val shown = message.copy(contentStream = null, content = if (ai) OrbitSpeech.of(message.content, remember = false)
            else OrbitMessageActions.shownText(context, message))
        fun quote(piece: OrbitPiece?): String? {
            val target = buildOrbitReplyTarget(context, shown, orbitLook = true, piece = piece)
            if (words != null && !plain(OrbitMessageActions.shownText(context, target)).contains(words)) return null
            return AIMessageManager.quotedWords(context, target.content).takeIf { it.isNotBlank() }
        }
        if (words != null && ai) {
            OrbitMessageActions.bubbles(context, shown).firstNotNullOfOrNull { quote(it) }?.let { return it }
        }
        return quote(null)
    }

    /** [text] to compare by: Orbit copies words with or without their line breaks and Markdown marks. */
    private fun plain(text: String): String = bare(text).lowercase()

    internal fun bare(text: String): String = text.filterNot { it in PASSED }

    /**
     * What a message saying [text] is LIKE: its characters in order, whatever stands between them, but English
     * words whole, or any long log would do. The first ones are enough.
     */
    internal fun parts(text: String): String = PARTS.findAll(text).map { it.value }.filter { it[0] !in PASSED }.take(40)
        .joinToString("%", "%", "%") { it.replace("\\", "\\\\").replace("%", "\\%") }
}

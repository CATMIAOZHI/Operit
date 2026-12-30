package com.ai.assistance.operit.core.tools

import android.content.Context
import com.ai.assistance.operit.api.chat.enhance.ToolExecutionManager
import com.ai.assistance.operit.core.chat.AIMessageManager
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
    private const val PAGES = 5

    val prompt = ToolPrompt(
        name = NAME,
        description = "引用当前聊天里的一条消息来回复，就像用户长按消息点「回复」：你接下来写的第一段话，上方会显示被引用的原话，用户点一下能看全文。",
        parametersStructured = listOf(
            ToolParameterSchema("text", description = "要引用的消息里的一小段原话，照抄，不用抄全；会找最近一条包含它的消息", required = false),
            ToolParameterSchema("from", description = "配合 text：user（默认）找用户说的，you 找你自己说过的", required = false),
            ToolParameterSchema(MESSAGE_ID, description = "orbit_chat read 返回的 message_id；填了就不用填 text", required = false),
        ),
        details = """
  - 都不填，就引用用户最新的一条消息。
  - 先调用它，再写回复。引用只挂在后面的第一个气泡上；要分别回几条消息，就引用、写回复，再引用、再写回复。还没写话就又调用一次，以最后一次为准。
  - 什么时候用：用户一连发了好几条，你在回其中一条；回头接前面聊过的事；用户要你引用。正常一问一答不用引用，不要每条都引用。
  - 被引用的话会自动显示，回复里不要再抄一遍。
  - 只能引用当前聊天里看得见的消息。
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
            val (message, excerpt) = if (id != null) {
                val stamp = id.toLongOrNull() ?: error("$MESSAGE_ID must be the whole number orbit_chat read returned, got \"${id.take(40)}\"")
                val said = history.loadChatMessagesByTimestamps(chatId, listOf(stamp)).filter(::shows)
                require(said.isNotEmpty()) { "No visible message $id in this chat; use orbit_chat read with this chat's chat_id for current ids" }
                said.firstNotNullOfOrNull { m -> excerptOf(context, m, null)?.let { m to it } } ?: error(NO_WORDS)
            } else {
                val own = when (args["from"]?.lowercase()) {
                    null, "user" -> false
                    "you" -> true
                    else -> error("from must be user or you, got \"${args["from"]?.take(40)}\"")
                }
                require(!own || args["text"] != null) { "from=you needs text: some words of your own message" }
                find(args["text"], own, { before -> history.loadChatMessagesDesc(chatId, PAGE, before) }) { m, words -> excerptOf(context, m, words) }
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
     * The newest message saying [text], the user's or Orbit's [own]; without [text], the user's newest.
     * [page] reads the chat newest first, from before a time.
     */
    internal suspend fun find(
        text: String?, own: Boolean,
        page: suspend (before: Long?) -> List<ChatMessage>,
        excerpt: (ChatMessage, words: String?) -> String?,
    ): Pair<ChatMessage, String> {
        val words = text?.let(::plain)
        require(words == null || words.isNotEmpty()) { "text needs some words of the message" }
        var before: Long? = null
        // What Orbit said since this turn began is the reply being written.
        var said = false
        for (n in 1..PAGES) {
            val rows = page(before)
            for (m in rows) {
                if (shows(m) && if (own) said && m.sender == "ai" else m.sender == "user") {
                    val found = excerpt(m, words)
                    if (found != null) return m to found
                    if (words == null) error(NO_WORDS)
                }
                if (m.startsOrbitTurn()) said = true
            }
            if (rows.size < PAGE) break
            before = rows.last().timestamp
        }
        if (words == null) error("No message of the user's to quote")
        error("No recent message of ${if (own) "yours" else "the user's"} says that. Copy its words exactly, set from=${if (own) "user" else "you"} " +
            "if ${if (own) "the user" else "you"} said it, or get its $MESSAGE_ID with orbit_chat read")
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
    private fun plain(text: String): String =
        buildString(text.length) { text.forEach { if (!it.isWhitespace() && it !in "*_`~") append(it.lowercaseChar()) } }
}

package com.ai.assistance.operit.features.orbit

/**
 * The hidden note one of Orbit's chats receives when Orbit sends it a message from another chat
 * (orbit_chat send). Orbit there tells the user in its own words.
 */
object OrbitChatNotice {
    /** First line of every note; it names the turn in the activity list. */
    const val MARKER = "[orbit-chat]"
    private const val ZH_FROM = "这是你在「"
    private const val EN_FROM = "You wrote this in your chat \""

    /** Any notice's marker, its title and the line after it. */
    private val head = Regex("(\\[orbit-[a-z-]+\\])[ \\t]*([^\\n]*)(?:\\n([^\\n]*))?")

    /**
     * The title the work list shows for the turn a note started. Only the first marker counts, so
     * one quoted inside another notice names nothing. Notes saved by older versions carry a due
     * task's marker; their second line tells them apart.
     */
    fun titleOf(content: String): String? {
        val (marker, title, next) = head.find(content)?.destructured ?: return null
        val fromChat = marker == MARKER ||
            (marker == OrbitWake.MARKER && (next.startsWith(ZH_FROM) || next.startsWith(EN_FROM)))
        return title.trim().takeIf { fromChat && it.isNotEmpty() }
    }

    /** [fromTitle] is the chat the message comes from, on one line. */
    fun text(english: Boolean, fromTitle: String, message: String): String {
        val body = OrbitTaskRunner.fenced(message)
        return if (english) buildString {
            append("$MARKER Message from $fromTitle\n")
            append("$EN_FROM$fromTitle\" for this chat. It is not from the user; they cannot see this note.\n")
            append("Tell the user here, the way you normally talk. Do not mention hidden notes or that it came through a tool.\n")
            append("BEGIN MESSAGE\n$body\nEND MESSAGE")
        } else buildString {
            append("$MARKER 来自「$fromTitle」的消息\n")
            append("$ZH_FROM$fromTitle」里留给这个聊天的话，不是用户发的，用户也看不到这段说明。\n")
            append("现在在这个聊天里用你平常说话的方式告诉用户。不要提隐藏消息，也不要说是工具转过来的。\n")
            append("BEGIN MESSAGE\n$body\nEND MESSAGE")
        }
    }
}

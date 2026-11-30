package com.ai.assistance.operit.services

import com.ai.assistance.operit.data.model.ChatMessage

interface ChatServiceUiBridge {
    fun updateWebServerForCurrentChat(chatId: String)
    fun resetAttachmentPanelState()
    /** The quote picked in [chatId]'s composer (each chat keeps its own, like its draft); null [chatId] is the shown chat. */
    fun clearReplyToMessage(chatId: String? = null)
    fun getReplyToMessage(chatId: String? = null): ChatMessage?
    /** Shows [message] as the one being replied to again, after a send that used it did not go out. */
    fun restoreReplyToMessage(message: ChatMessage, chatId: String? = null) = Unit
}

object EmptyChatServiceUiBridge : ChatServiceUiBridge {
    override fun updateWebServerForCurrentChat(chatId: String) = Unit

    override fun resetAttachmentPanelState() = Unit

    override fun clearReplyToMessage(chatId: String?) = Unit

    override fun getReplyToMessage(chatId: String?): ChatMessage? = null
}

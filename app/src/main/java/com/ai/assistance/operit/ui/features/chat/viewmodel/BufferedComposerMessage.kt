package com.ai.assistance.operit.ui.features.chat.viewmodel

import androidx.compose.runtime.mutableStateListOf
import com.ai.assistance.operit.data.model.ChatMessage
import com.ai.assistance.operit.services.core.MessageCoordinationDelegate

/** The visible user row a delayed Waifu send will replace with the submitted message. */
internal class BufferedComposerMessage(
    val message: ChatMessage,
    click: MainComposerClick,
    val noticeMessage: String?,
) {
    val submission = click.submission.withText(message.content, takeDraft = false)
    val chatId = requireNotNull(submission.sourceChatId)
    val submittedText get() = submission.text
    val selectionGeneration = click.selectionGeneration
    fun canSubmit(ready: (String) -> Boolean, visibleTail: ChatMessage?): Boolean =
        ready(chatId) && visibleTail?.sender == "user" &&
            visibleTail.timestamp == message.timestamp && visibleTail.content == submittedText

    /** [replacing] swaps the visible bubble for the sent turn only once the send is taken. */
    fun submit(
        delegate: MessageCoordinationDelegate,
        admissionAllowed: () -> Boolean,
        replacing: com.ai.assistance.operit.data.model.EditedUserMessage,
        onResult: (Boolean) -> Unit,
    ): Boolean =
        delegate.trySendCapturedComposerMessage(
            submission,
            admissionAllowed = admissionAllowed, onComposerResult = onResult,
            turnOptions = com.ai.assistance.operit.data.model.ChatTurnOptions(replacedUserMessage = replacing),
        )
}

internal class WaifuMergeBuffer {
    private val pending = mutableStateListOf<BufferedComposerMessage>()
    val size get() = pending.size

    fun add(message: BufferedComposerMessage) { pending.add(message) }

    fun take(): List<BufferedComposerMessage> = pending.toList().also { pending.clear() }

    fun cancel(onRejected: () -> Unit) {
        if (take().isNotEmpty()) onRejected()
    }
}

internal fun draftWithRejectedEdit(draft: String, edited: String): String = when {
    draft.isEmpty() || draft == edited -> edited
    edited.isEmpty() -> draft
    else -> "$draft\n\n$edited"
}

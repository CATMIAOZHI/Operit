package com.ai.assistance.operit.services.core

import com.ai.assistance.operit.data.model.AttachmentInfo
import com.ai.assistance.operit.data.model.ChatMessage
import com.ai.assistance.operit.data.model.ChatTurnOptions
import com.ai.assistance.operit.data.model.EditedUserMessage
import com.ai.assistance.operit.services.ChatServiceUiBridge

/** Input held across first-chat creation, group planning and asynchronous model preparation. */
internal class ComposerSubmission private constructor(
    val sourceChatId: String?,
    val text: String,
    val draftToClear: String?,
    val attachments: List<AttachmentInfo>,
    val originalReply: ChatMessage?,
    val reply: ChatMessage?,
    /** False when the sent text is not the message box's: its text stays, its files and quote still go. */
    val clearsDraftText: Boolean = true,
) {
    constructor(
        sourceChatId: String?, draft: String, messageTextOverride: String?, takeDraft: Boolean,
        attachments: List<AttachmentInfo>, reply: ChatMessage?,
    ) : this(
        sourceChatId, messageTextOverride ?: draft, draft.takeIf { takeDraft },
        if (takeDraft) attachments.toList() else emptyList(), reply.takeIf { takeDraft }, if (takeDraft) reply?.copy() else null,
    )

    fun withText(text: String, takeDraft: Boolean = true, takeDraftText: Boolean = takeDraft) = ComposerSubmission(
        sourceChatId, text, draftToClear.takeIf { takeDraft }, if (takeDraft) attachments else emptyList(),
        originalReply.takeIf { takeDraft }, reply.takeIf { takeDraft }, clearsDraftText && takeDraftText,
    )

    fun stillQuotes(current: ChatMessage?): Boolean =
        current != null && current === originalReply && current == reply

    fun restoreFirstChatFilesAndReply(createdChatId: String, files: AttachmentDelegate, uiBridge: ChatServiceUiBridge) {
        if (sourceChatId != null) return
        files.moveSubmittedAttachments(null, createdChatId, attachments)
        if (reply != null && uiBridge.getReplyToMessage(createdChatId) == null) {
            uiBridge.restoreReplyToMessage(reply, createdChatId)
        }
    }
}

/** Keep the box's draft. The developer view edits the whole stored request, with its own files and quote. */
internal fun MessageCoordinationDelegate.submitEditedQuestion(
    submission: ComposerSubmission, edit: EditedUserMessage, content: String,
    allowed: () -> Boolean, onResult: (Boolean) -> Unit,
) = trySendCapturedComposerMessage(
    submission.withText(content, takeDraft = edit.orbitDeveloperAdmission == null, takeDraftText = false),
    admissionAllowed = allowed,
    onComposerResult = onResult,
    turnOptions = ChatTurnOptions(replacedUserMessage = edit),
)

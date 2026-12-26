package com.ai.assistance.operit.ui.features.chat.viewmodel

import androidx.compose.ui.text.input.TextFieldValue
import com.ai.assistance.operit.data.model.AttachmentInfo
import com.ai.assistance.operit.data.model.ChatMessage
import com.ai.assistance.operit.services.core.ComposerSubmission
import com.ai.assistance.operit.ui.features.chat.components.style.input.common.ChatInputHookContext
import com.ai.assistance.operit.ui.features.chat.components.style.input.common.ChatInputHookRegistry
import com.ai.assistance.operit.ui.features.chat.components.style.input.common.ChatInputHookResult
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.isActive

internal data class MainComposerClick(
    val submission: ComposerSubmission,
    val edit: TextFieldValue,
    val draftRevision: Long,
    val selectionGeneration: Long,
) {
    fun matches(
        revision: Long,
        generation: Long,
        attachments: List<AttachmentInfo>,
        reply: ChatMessage?,
    ): Boolean = draftRevision == revision && selectionGeneration == generation &&
        submission.attachments.size == attachments.size &&
        submission.attachments.indices.all { submission.attachments[it] === attachments[it] } &&
        submission.originalReply === reply && submission.reply == reply

    suspend fun submitAfterHook(
        request: ChatInputHookContext,
        stillCurrent: (MainComposerClick) -> Boolean,
        onRejected: () -> Unit,
        proceed: suspend (ChatInputHookResult) -> Unit,
    ) {
        val decision = try {
            ChatInputHookRegistry.dispatchSubmitRequested(request)
        } catch (e: CancellationException) {
            onRejected()
            throw e
        }
        if (currentCoroutineContext().isActive && stillCurrent(this)) proceed(decision)
        else onRejected()
    }

    fun submit(
        text: String,
        dispatch: (ComposerSubmission, (Boolean) -> Unit) -> Unit,
        onAccepted: () -> Unit,
        onRejected: () -> Unit,
    ) {
        dispatch(submission.withText(text)) { accepted ->
            if (accepted) onAccepted() else onRejected()
        }
    }
}

internal fun draftWithRejectedEdit(draft: String, edited: String): String = when {
    draft.isEmpty() || draft == edited -> edited
    edited.isEmpty() -> draft
    else -> "$draft\n\n$edited"
}

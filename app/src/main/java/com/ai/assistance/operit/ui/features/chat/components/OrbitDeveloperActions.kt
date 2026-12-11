package com.ai.assistance.operit.ui.features.chat.components

import androidx.compose.runtime.Composable
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.platform.LocalContext
import com.ai.assistance.operit.R
import com.ai.assistance.operit.data.model.ChatMessage
import com.ai.assistance.operit.data.model.ChatMessageDisplayMode
import com.ai.assistance.operit.ui.features.chat.viewmodel.ChatViewModel
import com.ai.assistance.operit.util.AppLogger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/** Only the raw view provides these. Its extra rows have no index in the shared chat window. */
internal val LocalOrbitDeveloperActions = compositionLocalOf<OrbitDeveloperActions?> { null }

/** Leaves the developer view for the chat itself, where a rolled-back question waits in the message box. */
val LocalOrbitDeveloperRolledBack = compositionLocalOf<(() -> Unit)?> { null }

internal class OrbitDeveloperActions(
    val lastReply: Long?,
    val reload: Long,
    val edit: (ChatMessage) -> Unit,
    val delete: (ChatMessage) -> Unit,
    val revert: (ChatMessage, MessageRevertMode) -> Unit,
)

internal fun lastOrbitReply(rows: List<ChatMessage>, hasNewer: Boolean): Long? {
    if (hasNewer) return null
    val reply = rows.lastOrNull { it.sender == "ai" || (it.sender == "user" && !it.displayMode.isCollaborationEvent) }
        ?: return null
    if (reply.sender != "ai" || reply.displayMode != ChatMessageDisplayMode.NORMAL || reply.contentStream != null) return null
    val question = rows.lastOrNull { it.sender == "user" && !it.displayMode.isCollaborationEvent }
    return reply.timestamp.takeIf {
        question == null || (question.displayMode == ChatMessageDisplayMode.NORMAL && question.content.isNotBlank())
    }
}

private class DeveloperRevert(
    val mode: MessageRevertMode,
    val question: ChatMessage,
    val check: ChatViewModel.EditResendCheck,
)

@Composable
internal fun rememberOrbitDeveloperActions(
    chatId: String, viewModel: ChatViewModel, lastReply: Long?, reload: Long, follow: (Boolean) -> Unit,
): OrbitDeveloperActions {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val latestFollow by rememberUpdatedState(follow)
    val latestReply by rememberUpdatedState(lastReply)
    val latestRolledBack by rememberUpdatedState(LocalOrbitDeveloperRolledBack.current)
    var editing by remember { mutableStateOf<ChatMessage?>(null) }
    var editError by remember { mutableStateOf<String?>(null) }
    var deleting by remember { mutableStateOf<ChatMessage?>(null) }
    val text = remember { mutableStateOf("") }
    var pending by remember { mutableStateOf<DeveloperRevert?>(null) }
    var busy by remember { mutableStateOf(false) }

    fun closeEditor() {
        editing = null
        text.value = ""
        editError = null
    }

    fun runIdle(action: suspend () -> Boolean) {
        if (busy) return
        busy = true
        editError = null
        fun report(id: Int) {
            val message = context.getString(id)
            if (editing == null) viewModel.showToast(message) else editError = message
        }
        scope.launch {
            try {
                if (!viewModel.developerChatAvailable(chatId) || !viewModel.developerWorkersIdle(chatId)) {
                    report(R.string.orbit_dev_edit_busy)
                } else if (!action()) {
                    report(R.string.orbit_dev_edit_changed)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                AppLogger.e("OrbitDeveloperActions", "Could not edit Orbit history", e)
                report(R.string.orbit_dev_edit_failed)
            } finally {
                busy = false
            }
        }
    }

    fun confirm(source: ChatMessage, mode: MessageRevertMode) = runIdle {
        val regenerate = mode == MessageRevertMode.REGENERATE
        val question = if (regenerate) viewModel.developerQuestion(chatId) else source
        if (question == null || (regenerate && question.content.isBlank())) {
            viewModel.showToast(context.getString(R.string.orbit_dev_no_question))
            return@runIdle true
        }
        val check = viewModel.checkEditResend(chatId, question.timestamp) ?: return@runIdle false
        if (check.tail == null || question.displayMode != ChatMessageDisplayMode.NORMAL ||
            question.sender != "user" || (regenerate && (source.timestamp != latestReply ||
                question.timestamp >= source.timestamp || !viewModel.isLatestDeveloperReply(chatId, source.timestamp)))
        ) return@runIdle false
        pending = DeveloperRevert(mode, question, check)
        true
    }

    editing?.let { source ->
        MessageEditor(
            editingMessageContent = text,
            memoryFragments = emptyList(),
            onMemoryFragmentsChange = {},
            editError = editError,
            resendNeedsText = true,
            busy = busy,
            onCancel = ::closeEditor,
            onSave = {
                if (source.content == text.value) closeEditor()
                else runIdle {
                    viewModel.editDeveloperMessage(chatId, source, text.value, null) { scope.isActive }
                        .also { if (it) closeEditor() }
                }
            },
            onResend = { confirm(source, MessageRevertMode.EDIT_AND_RESEND) },
            showResendButton = source.sender == "user",
        )
    }
    deleting?.let { source ->
        MessageDeleteConfirmDialog(
            text = context.getString(R.string.orbit_dev_delete_confirm),
            onDismiss = { deleting = null },
            onConfirm = {
                if (deleting === source) {
                    deleting = null
                    runIdle { viewModel.editDeveloperMessage(chatId, source, null, null) { scope.isActive } }
                }
            },
        )
    }
    pending?.let { request ->
        MessageRevertConfirmDialog(
            mode = request.mode,
            removedRangeHasToolCalls = request.check.removesToolCalls,
            onDismiss = { pending = null },
            onConfirm = {
                if (pending === request) {
                    pending = null
                    runIdle {
                        val source = request.question
                        if (request.mode == MessageRevertMode.ROLLBACK) {
                            viewModel.editDeveloperMessage(chatId, source, null, checkNotNull(request.check.tail)) { scope.isActive }
                                .also { if (it) latestRolledBack?.invoke() }
                        } else {
                            val content = if (request.mode == MessageRevertMode.REGENERATE) source.content else text.value
                            val result = CompletableDeferred<Boolean>()
                            viewModel.rewindAndResendMessage(
                                chatId, source.timestamp, source.content, content, request.check.tail,
                                admissionAllowed = { scope.isActive && viewModel.developerChatAvailable(chatId, sending = true) },
                                developerResult = { result.complete(it) },
                            )
                            if (!result.await()) return@runIdle false
                            closeEditor()
                            latestFollow(true)
                            true
                        }
                    }
                }
            },
        )
    }
    return remember(lastReply, reload) {
        OrbitDeveloperActions(
            lastReply, reload,
            edit = { message ->
                runIdle {
                    editing = message.copy()
                    text.value = message.content
                    true
                }
            },
            delete = { message ->
                val snapshot = message.copy()
                runIdle {
                    deleting = snapshot
                    true
                }
            },
            revert = ::confirm,
        )
    }
}

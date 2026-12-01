package com.ai.assistance.operit.integrations.externalchat

import android.content.Context
import com.ai.assistance.operit.api.chat.ChatRuntimeHolder
import com.ai.assistance.operit.api.chat.ChatRuntimeSlot
import com.ai.assistance.operit.core.tools.ChatCreationResultData
import com.ai.assistance.operit.core.tools.ChatListResultData
import com.ai.assistance.operit.core.tools.MessageSendResultData
import com.ai.assistance.operit.core.tools.defaultTool.standard.MessageSendStreamSession
import com.ai.assistance.operit.core.tools.defaultTool.standard.MessageSendStreamStartResult
import com.ai.assistance.operit.core.tools.defaultTool.standard.StandardChatManagerTool
import com.ai.assistance.operit.data.model.AITool
import com.ai.assistance.operit.data.model.ToolResult
import com.ai.assistance.operit.data.model.ToolParameter
import com.ai.assistance.operit.services.ChatServiceCore
import com.ai.assistance.operit.services.core.chatWindowReady
import com.ai.assistance.operit.ui.floating.FloatingMode
import com.ai.assistance.operit.util.AppLogger
import java.util.UUID
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.first

class ExternalChatStreamingSession(
    val requestId: String,
    val message: String,
    val chatId: String,
    val responseStreamSession: MessageSendStreamSession,
    private val cleanupAction: () -> Unit
) {
    private val cleanedUp = AtomicBoolean(false)

    fun cleanup() {
        if (cleanedUp.compareAndSet(false, true)) {
            cleanupAction()
        }
    }
}

sealed class ExternalChatStreamingStartResult {
    data class Started(val session: ExternalChatStreamingSession) : ExternalChatStreamingStartResult()

    data class Failed(val result: ExternalChatResult) : ExternalChatStreamingStartResult()
}

/** The floating runtime's selected and displayed chat, including a confirmed empty composer. */
internal suspend fun readyScreenOcrChat(core: ChatServiceCore): String? {
    val history = core.getChatHistoryDelegate()
    return combine(core.currentChatId, core.displayedChatId, history.openingChatId,
        history.initialSelectionResolved, history.initialLoadFailure) { selected, displayed, opening, resolved, failure ->
        if (failure != null && failure.chatId == selected && (opening == null || opening == selected)) {
            error("Failed to load chat: $selected")
        }
        selected to chatWindowReady(selected, displayed, opening, resolved)
    }.first { it.second }.first
}

class ExternalChatRequestExecutor(context: Context) {

    private val appContext = context.applicationContext

    suspend fun execute(request: ExternalChatRequest): ExternalChatResult {
        return try {
            when (val preparation = prepareRequest(request)) {
                is PreparationResult.Failed -> preparation.result
                is PreparationResult.Ready -> {
                    try {
                        val sendResult = preparation.chatTool.sendMessageToAI(preparation.sendTool)
                        toExternalChatResult(
                            requestId = preparation.requestId,
                            sendResult = sendResult,
                            returnToolStatus = preparation.returnToolStatus
                        )
                    } finally {
                        preparation.cleanup()
                    }
                }
            }
        } catch (e: Exception) {
            AppLogger.e(TAG, "Failed to execute external chat request", e)
            ExternalChatResult(
                requestId = request.requestId?.trim()?.takeIf { it.isNotBlank() },
                success = false,
                error = e.message ?: "Unknown error"
            )
        }
    }

    suspend fun startStreaming(request: ExternalChatRequest): ExternalChatStreamingStartResult {
        return try {
            when (val preparation = prepareRequest(request)) {
                is PreparationResult.Failed -> ExternalChatStreamingStartResult.Failed(preparation.result)
                is PreparationResult.Ready -> {
                    when (val startResult = preparation.chatTool.startMessageToAIStream(preparation.sendTool)) {
                        is MessageSendStreamStartResult.Failed -> {
                            preparation.cleanup()
                            ExternalChatStreamingStartResult.Failed(
                                toExternalChatResult(
                                    requestId = preparation.requestId,
                                    sendResult = startResult.result,
                                    returnToolStatus = preparation.returnToolStatus
                                )
                            )
                        }

                        is MessageSendStreamStartResult.Started -> {
                            ExternalChatStreamingStartResult.Started(
                                ExternalChatStreamingSession(
                                    requestId = preparation.resolvedRequestId,
                                    message = preparation.message,
                                    chatId = startResult.session.chatId,
                                    responseStreamSession = startResult.session,
                                    cleanupAction = {
                                        preparation.cleanup()
                                    }
                                )
                            )
                        }
                    }
                }
            }
        } catch (e: Exception) {
            AppLogger.e(TAG, "Failed to start external chat streaming request", e)
            ExternalChatStreamingStartResult.Failed(
                ExternalChatResult(
                    requestId = request.requestId?.trim()?.takeIf { it.isNotBlank() },
                    success = false,
                    error = e.message ?: "Unknown error"
                )
            )
        }
    }

    private suspend fun prepareRequest(request: ExternalChatRequest): PreparationResult {
        val requestId = request.requestId?.trim()?.takeIf { it.isNotBlank() }
        val resolvedRequestId = requestId ?: UUID.randomUUID().toString()
        val message = request.message?.trim()
        if (message.isNullOrBlank()) {
            return PreparationResult.Failed(
                ExternalChatResult(
                    requestId = requestId,
                    success = false,
                    error = "Missing extra: message"
                )
            )
        }

        val chatTool = StandardChatManagerTool(appContext)

        val ocrCore = if (request.showFloating &&
            request.initialMode?.trim().equals(FloatingMode.SCREEN_OCR.name, ignoreCase = true))
            ChatRuntimeHolder.getInstance(appContext).getCore(ChatRuntimeSlot.FLOATING) else null

        suspend fun startWindow(screenOcrChatId: String? = null): PreparationResult.Failed? {
            val params = mutableListOf<ToolParameter>()
            request.initialMode?.trim()?.takeIf { it.isNotBlank() }?.let {
                params += ToolParameter(name = "initial_mode", value = it)
            }
            if (request.autoExitAfterMs > 0) {
                params += ToolParameter(name = "timeout_ms", value = request.autoExitAfterMs.toString())
            }
            val startResult = chatTool.startChatService(
                AITool(
                    name = "start_chat_service",
                    parameters = params
                ), screenOcrChatId
            )
            if (!startResult.success) {
                return PreparationResult.Failed(
                    ExternalChatResult(
                        requestId = requestId,
                        success = false,
                        error = startResult.error?.takeIf { it.isNotBlank() }
                            ?: "Failed to start chat service"
                    )
                )
            }
            return null
        }

        if (request.showFloating && ocrCore == null) startWindow()?.let { return it }
        var targetChatId = request.chatId?.trim()?.takeIf { it.isNotEmpty() }
        if (ocrCore != null && !request.createNewChat && targetChatId == null) {
            targetChatId = readyScreenOcrChat(ocrCore)
        }
        if (!request.createNewChat && targetChatId == null && !request.createIfNone) {
            val currentChatId = if (ocrCore == null) {
                val listResult = chatTool.listChats(AITool(name = "list_chats"))
                (listResult.result as? ChatListResultData)?.currentChatId
            } else null
            if (currentChatId.isNullOrBlank()) {
                return PreparationResult.Failed(
                    ExternalChatResult(
                        requestId = requestId,
                        success = false,
                        error = "No current chat and create_if_none=false"
                    )
                )
            }
        }

        if (request.createNewChat || (ocrCore != null && targetChatId == null)) {
            val params = mutableListOf<ToolParameter>()
            if (request.createNewChat) {
                request.group?.trim()?.takeIf { it.isNotBlank() }?.let {
                    params += ToolParameter(name = "group", value = it)
                }
                request.folderId?.trim()?.takeIf { it.isNotBlank() }?.let {
                    params += ToolParameter(name = "folder_id", value = it)
                }
            }
            val createResult = chatTool.createNewChat(
                AITool(
                    name = "create_new_chat",
                    parameters = params
                ), ocrCore
            )
            targetChatId =
                (createResult.result as? ChatCreationResultData)
                    ?.chatId
                    ?.takeIf { createResult.success && it.isNotBlank() }
            if (targetChatId == null) {
                return PreparationResult.Failed(
                    ExternalChatResult(
                        requestId = requestId,
                        success = false,
                        error =
                            createResult.error?.takeIf { it.isNotBlank() }
                                ?: "Failed to create chat",
                    )
                )
            }
        }
        if (ocrCore != null) {
            val id = requireNotNull(targetChatId)
            if (ocrCore.getChatMetadata(id)?.isHidden != false) return PreparationResult.Failed(
                ExternalChatResult(requestId = requestId, success = false, error = "Specified chat does not exist: $id")
            )
            startWindow(id)?.let { return it }
        }

        val sendParams = mutableListOf(
            ToolParameter(name = "message", value = message)
        )
        targetChatId?.let { sendParams += ToolParameter(name = "chat_id", value = it) }
        if (request.timeoutMs > 0) {
            sendParams += ToolParameter(name = "timeout_ms", value = request.timeoutMs.toString())
        }

        return PreparationResult.Ready(
            requestId = requestId,
            resolvedRequestId = resolvedRequestId,
            message = message,
            returnToolStatus = request.returnToolStatus,
            chatTool = chatTool,
            sendTool = AITool(
                name = "send_message_to_ai",
                parameters = sendParams
            ),
            cleanupAction = {
                if (request.stopAfter) {
                    runCatching {
                        runBlocking {
                            chatTool.stopChatService(AITool(name = "stop_chat_service"))
                        }
                    }
                }
            }
        )
    }

    private suspend fun toExternalChatResult(
        requestId: String?,
        sendResult: ToolResult,
        returnToolStatus: Boolean
    ): ExternalChatResult {
        val resultData = sendResult.result as? MessageSendResultData
        return ExternalChatResult(
            requestId = requestId,
            success = sendResult.success,
            chatId = resultData?.chatId?.takeIf { it.isNotBlank() },
            aiResponse = ExternalChatResponseSanitizer.sanitize(resultData?.aiResponse, returnToolStatus),
            error = sendResult.error?.takeIf { it.isNotBlank() }
        )
    }

    private sealed class PreparationResult {
        data class Ready(
            val requestId: String?,
            val resolvedRequestId: String,
            val message: String,
            val returnToolStatus: Boolean,
            val chatTool: StandardChatManagerTool,
            val sendTool: AITool,
            val cleanupAction: () -> Unit
        ) : PreparationResult() {
            fun cleanup() {
                cleanupAction()
            }
        }

        data class Failed(val result: ExternalChatResult) : PreparationResult()
    }

    companion object {
        private const val TAG = "ExternalChatExecutor"
    }
}

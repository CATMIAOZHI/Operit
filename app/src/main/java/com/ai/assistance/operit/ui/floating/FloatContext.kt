package com.ai.assistance.operit.ui.floating

import android.content.Context
import android.widget.Toast
import androidx.compose.animation.core.*
import androidx.compose.runtime.*
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.Density
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.ai.assistance.operit.R
import com.ai.assistance.operit.data.model.AttachmentInfo
import com.ai.assistance.operit.data.model.ChatMessage
import com.ai.assistance.operit.data.model.InputProcessingState
import com.ai.assistance.operit.data.model.PromptFunctionType
import com.ai.assistance.operit.services.FloatingChatService
import com.ai.assistance.operit.services.ChatServiceCore
import com.ai.assistance.operit.services.floating.FloatingWindowState
import com.ai.assistance.operit.ui.floating.ui.window.models.ResizeEdge
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

data class FloatingComposerTarget(
    val core: ChatServiceCore,
    val chatId: String?,
    val selectionGeneration: Long = 0,
    val windowGeneration: Long = 0,
) {
    internal fun matchesRoute(boundCore: ChatServiceCore?, generation: Long): Boolean =
        boundCore === core && generation == windowGeneration && core.getChatHistoryDelegate().let {
            selectionGeneration == it.selectionGeneration.value && it.composerReady(chatId)
        }
}
/** One screen selection, bound once after the window has finished routing. */
internal class FloatingScreenOcrEntry(
    target: FloatingComposerTarget? = null,
) {
    var expectedCore by mutableStateOf(target?.core)
        private set
    private var expectedChatId: String? = target?.chatId
    var target by mutableStateOf(target)
        private set

    fun routed(core: ChatServiceCore, chatId: String?) {
        expectedChatId = chatId
        expectedCore = core
    }

    fun matches(ready: FloatingComposerTarget) =
        ready.core === expectedCore && (expectedChatId == null || ready.chatId == expectedChatId)

    fun bind(ready: FloatingComposerTarget?) {
        if (target == null && ready != null && matches(ready)) target = ready
    }
}
typealias FloatingSendResult = (owner: FloatingComposerTarget, accepted: Boolean, rejectionHint: String?) -> Unit
typealias FloatingSend = (FloatingComposerTarget, String, PromptFunctionType, FloatingSendResult) -> Boolean
typealias FloatingAttachmentAction = (FloatingComposerTarget, String) -> Unit

/** 简化后的FloatContext类，移除了路由耦合逻辑 */
@Composable
fun rememberFloatContext(
        messages: List<ChatMessage>,
        width: Dp,
        height: Dp,
        onClose: () -> Unit,
        onResize: (Dp, Dp, Boolean) -> Unit,
        ballSize: Dp = 48.dp,
        windowScale: Float = 1.0f,
        onScaleChange: (Float) -> Unit,
        currentMode: FloatingMode,
        previousMode: FloatingMode = FloatingMode.WINDOW,
        onModeChange: (FloatingMode) -> Unit,
        onMove: (Float, Float, Float) -> Unit = { _, _, _ -> },
        snapToEdge: (Boolean) -> Unit = { _ -> },
        isAtEdge: Boolean = false,
        screenWidth: Dp = 1080.dp,
        screenHeight: Dp = 2340.dp,
        currentX: Float = 0f,
        currentY: Float = 0f,
        saveWindowState: (() -> Unit)? = null,
        onSendMessage: FloatingSend? = null,
        onCancelMessage: (() -> Unit)? = null,
        onAttachmentRequest: FloatingAttachmentAction? = null,
        attachments: List<AttachmentInfo> = emptyList(),
        onRemoveAttachment: FloatingAttachmentAction? = null,
        onInputFocusRequest: ((Boolean) -> Unit)? = null,
        chatService: FloatingChatService? = null,
        windowState: FloatingWindowState? = null,
        inputProcessingState: State<InputProcessingState> = mutableStateOf(InputProcessingState.Idle)
): FloatContext {
    val density = LocalDensity.current
    val appContext = LocalContext.current.applicationContext
    val scope = rememberCoroutineScope()

    // 创建稳定的 FloatContext 实例，只依赖真正不会改变的架构性参数
    // 这样可以避免不必要的实例重建，提高性能
    val floatContext = remember(
            chatService,      // 服务实例通常是稳定的
            windowState,      // 窗口状态实例是稳定的
            density,          // Density 在配置改变前是稳定的
            scope             // CoroutineScope 是稳定的
    ) {
        FloatContext(
                initialMessages = messages,
                initialWidth = width,
                initialHeight = height,
                ballSize = ballSize,
                initialWindowScale = windowScale,
                initialMode = currentMode,
                initialPreviousMode = previousMode,
                initialIsAtEdge = isAtEdge,
                screenWidth = screenWidth,
                screenHeight = screenHeight,
                initialX = currentX,
                initialY = currentY,
                initialAttachments = attachments,
                density = density,
                coroutineScope = scope,
                chatService = chatService,
                windowState = windowState,
                inputProcessingState = inputProcessingState,
                applicationContext = appContext,
        )
    }

    // 使用 rememberUpdatedState 来持有最新的回调函数，避免作为 remember 的 key
    val currentOnClose by rememberUpdatedState(onClose)
    val currentOnResize by rememberUpdatedState(onResize)
    val currentOnScaleChange by rememberUpdatedState(onScaleChange)
    val currentOnModeChange by rememberUpdatedState(onModeChange)
    val currentOnMove by rememberUpdatedState(onMove)
    val currentSnapToEdge by rememberUpdatedState(snapToEdge)
    val currentSaveWindowState by rememberUpdatedState(saveWindowState)
    val currentOnSendMessage by rememberUpdatedState(onSendMessage)
    val currentOnCancelMessage by rememberUpdatedState(onCancelMessage)
    val currentOnAttachmentRequest by rememberUpdatedState(onAttachmentRequest)
    val currentOnRemoveAttachment by rememberUpdatedState(onRemoveAttachment)
    val currentOnInputFocusRequest by rememberUpdatedState(onInputFocusRequest)

    // 使用 SideEffect 更新回调函数和频繁变化的状态
    SideEffect {
        // 更新回调函数
        floatContext.onClose = currentOnClose
        floatContext.onResize = currentOnResize
        floatContext.onScaleChange = currentOnScaleChange
        floatContext.onModeChange = currentOnModeChange
        floatContext.onMove = currentOnMove
        floatContext.snapToEdge = currentSnapToEdge
        floatContext.saveWindowState = currentSaveWindowState
        floatContext.onSendMessage = currentOnSendMessage
        floatContext.onCancelMessage = currentOnCancelMessage
        floatContext.onAttachmentRequest = currentOnAttachmentRequest
        floatContext.onRemoveAttachment = currentOnRemoveAttachment
        floatContext.onInputFocusRequest = currentOnInputFocusRequest
        
        // 更新频繁变化的数据
        floatContext.messages = messages
        floatContext.windowWidthState = width
        floatContext.windowHeightState = height
        floatContext.windowScale = windowScale
        floatContext.currentMode = currentMode
        floatContext.previousMode = previousMode
        floatContext.isAtEdge = isAtEdge
        floatContext.currentX = currentX
        floatContext.currentY = currentY
    }

    return floatContext
}

/** 简化的悬浮窗状态与回调上下文 */
class FloatContext(
        initialMessages: List<ChatMessage>,
        initialWidth: Dp,
        initialHeight: Dp,
        val ballSize: Dp,
        initialWindowScale: Float,
        initialMode: FloatingMode,
        initialPreviousMode: FloatingMode,
        initialIsAtEdge: Boolean,
        val screenWidth: Dp,
        val screenHeight: Dp,
        initialX: Float,
        initialY: Float,
        initialAttachments: List<AttachmentInfo>,
        val density: Density,
        val coroutineScope: CoroutineScope,
        val chatService: FloatingChatService? = null,
        val windowState: FloatingWindowState? = null,
        val inputProcessingState: State<InputProcessingState>,
        private val applicationContext: Context,
) {
    // 回调函数使用 var 以便通过 SideEffect 更新
    var onClose: () -> Unit = {}
    var onResize: (Dp, Dp, Boolean) -> Unit = { _, _, _ -> }
    var onScaleChange: (Float) -> Unit = {}
    var onModeChange: (FloatingMode) -> Unit = {}

    internal fun returnToModeOrClose(mode: FloatingMode) {
        if (mode.available) onModeChange(mode) else onClose()
    }
    var onMove: (Float, Float, Float) -> Unit = { _, _, _ -> }
    var snapToEdge: (Boolean) -> Unit = {}
    var saveWindowState: (() -> Unit)? = null
    var onSendMessage by mutableStateOf<FloatingSend?>(null)
    var onCancelMessage: (() -> Unit)? = null
    var onAttachmentRequest: FloatingAttachmentAction? = null
    var onRemoveAttachment: FloatingAttachmentAction? = null
    var onInputFocusRequest: ((Boolean) -> Unit)? = null

    // 使用 mutableStateOf 让 Compose 能感知变化
    var messages by mutableStateOf(initialMessages)
    var windowWidthState by mutableStateOf(initialWidth)
    var windowHeightState by mutableStateOf(initialHeight)
    var windowScale by mutableStateOf(initialWindowScale)
    var currentMode by mutableStateOf(initialMode)
    var previousMode by mutableStateOf(initialPreviousMode)
    var isAtEdge by mutableStateOf(initialIsAtEdge)
    var currentX by mutableStateOf(initialX)
    var currentY by mutableStateOf(initialY)
    var attachments by mutableStateOf(initialAttachments)
    // inputProcessingState is a State object, accessed directly

    // 动画与转换相关状态
    val animatedAlpha = Animatable(1f)
    val transitionFeedback = Animatable(0f)

    // 大小调整相关状态
    var isEdgeResizing by mutableStateOf(false)
    var activeEdge: ResizeEdge = ResizeEdge.NONE
    var initialWindowWidth: Float = 0f
    var initialWindowHeight: Float = 0f

    // 对话框与内容显示状态
    var showInputDialog: Boolean by mutableStateOf(false)
    companion object {
        // A window can be closed while the app/runtime stays alive. Its unsent drafts survive it.
        private val drafts = mutableStateMapOf<String, String>()
        private data class EmptyDraft(val text: String, val selection: Long, val window: Long)
        private val emptyDrafts = java.util.WeakHashMap<ChatServiceCore, MutableState<EmptyDraft>>()
        private fun emptyDraft(core: ChatServiceCore) =
            emptyDrafts.getOrPut(core) { mutableStateOf(EmptyDraft("", -1, -1)) }

        internal fun draft(target: FloatingComposerTarget): String =
            target.chatId?.let { drafts[it].orEmpty() } ?: emptyDraft(target.core).value.text

        internal fun storeDraft(target: FloatingComposerTarget, text: String) {
            val id = target.chatId
            if (id == null) emptyDraft(target.core).value = EmptyDraft(text, target.selectionGeneration, target.windowGeneration)
            else if (text.isEmpty()) drafts.remove(id) else drafts[id] = text
        }

        /**
         * Adds words heard for [target] to its draft. A late result for an empty composer that has
         * since been replaced joins the shared empty draft without taking it over from the
         * composer now showing it, so that composer's own send still recognises its draft.
         */
        internal fun retainDraft(target: FloatingComposerTarget, addition: String) {
            if (target.chatId != null) {
                storeDraft(target, mergeFloatingDraftText(draft(target), addition))
                return
            }
            val slot = emptyDraft(target.core)
            val current = slot.value
            // Generations only grow: a slot last written by a newer composer is not this one's.
            val ours = target.selectionGeneration >= current.selection && target.windowGeneration >= current.window
            val merged = mergeFloatingDraftText(current.text, addition)
            slot.value = if (ours) {
                EmptyDraft(merged, target.selectionGeneration, target.windowGeneration)
            } else {
                current.copy(text = merged)
            }
        }

        fun hasDraft(chatId: String): Boolean = !drafts[chatId].isNullOrEmpty()

        /** Puts a message that did not go out back as [chatId]'s draft (callers check [hasDraft] first). */
        fun restoreDraft(chatId: String, text: String) {
            if (text.isNotBlank()) drafts[chatId] = text
        }

    }
    var composerTarget by mutableStateOf<FloatingComposerTarget?>(null)
    var packageSelectorTarget by mutableStateOf<FloatingComposerTarget?>(null)

    fun isComposerTargetCurrent(target: FloatingComposerTarget?): Boolean =
        target != null && target == composerTarget && chatService?.acceptsComposerTarget(target) == true

    internal fun startScreenOcr(target: FloatingComposerTarget) {
        if (windowState == null || !isComposerTargetCurrent(target)) return
        windowState.screenOcrEntry.value = FloatingScreenOcrEntry(target = target)
        onModeChange(FloatingMode.SCREEN_OCR)
    }

    fun updateDraft(target: FloatingComposerTarget?, text: String) {
        if (target != null && isComposerTargetCurrent(target)) {
            storeDraft(target, text)
        }
    }

    internal fun showSendRejection(hint: String?) {
        val kept = applicationContext.getString(R.string.chat_send_rejected_draft_kept)
        val notice = listOfNotNull(kept, hint).joinToString("\n")
        Toast.makeText(applicationContext, notice, Toast.LENGTH_LONG).show()
    }

    fun sendTo(target: FloatingComposerTarget?, text: String, promptType: PromptFunctionType,
               consumeDraft: Boolean = true, onRejected: (FloatingComposerTarget) -> Unit = {}, onAccepted: () -> Unit = {}): Boolean {
        if (target == null) {
            showSendRejection(null)
            return false
        }
        val submit = onSendMessage
        if (!isComposerTargetCurrent(target) || submit == null) {
            onRejected(target)
            showSendRejection(null)
            return false
        }
        val originalEmpty = if (target.chatId == null) emptyDraft(target.core).value else null
        val original = originalEmpty?.text ?: draft(target)
        return submit(target, text, promptType) { owner, accepted, hint ->
            val submittedDraft = consumeDraft && original == text
            if (originalEmpty != null && owner.chatId != null) {
                val latest = emptyDraft(target.core).value
                // Include edits made by this empty composer, leaving a later empty selection's
                // draft in its own slot even when the service finishes after an A -> B -> A switch.
                val ours = latest === originalEmpty ||
                    (latest.selection == target.selectionGeneration && latest.window == target.windowGeneration)
                val source = if (ours) latest.text else original
                if (ours) storeDraft(target, "")
                val remaining = when {
                    !accepted -> mergeFloatingDraftText(source, text)
                    submittedDraft && source == original -> ""
                    else -> source
                }
                if (remaining.isNotEmpty()) storeDraft(owner, mergeFloatingDraftText(draft(owner), remaining))
            } else if (accepted && submittedDraft && draft(target) == original) {
                storeDraft(target, "")
            }
            if (accepted) onAccepted() else {
                onRejected(owner)
                showSendRejection(hint)
            }
        }
    }

    fun attachTo(target: FloatingComposerTarget?, request: String) {
        if (target != null && isComposerTargetCurrent(target)) onAttachmentRequest?.invoke(target, request)
    }

    fun removeFrom(target: FloatingComposerTarget?, filePath: String) {
        if (target != null && isComposerTargetCurrent(target)) onRemoveAttachment?.invoke(target, filePath)
    }
    val userMessage: String
        get() = composerTarget?.let(::draft).orEmpty()
    var displayedChatId: String? = null
    val messageListState = androidx.compose.foundation.lazy.LazyListState()
    var autoScrollToBottom by mutableStateOf(true)
    var voiceMode by mutableStateOf(false)
    var voiceAutoTimeout: Boolean = false
    var contentVisible: Boolean by mutableStateOf(true)
    var showAttachmentPanel: Boolean by mutableStateOf(false)
    var showPackageSelector: Boolean by mutableStateOf(false)
    
}

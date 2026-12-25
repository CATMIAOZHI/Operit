package com.ai.assistance.operit.ui.floating

import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.scaleIn
import androidx.compose.animation.scaleOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.ai.assistance.operit.data.model.AttachmentInfo
import com.ai.assistance.operit.data.model.ChatMessage
import com.ai.assistance.operit.data.model.InputProcessingState
import com.ai.assistance.operit.services.FloatingChatService
import com.ai.assistance.operit.services.floating.FloatingWindowState
import com.ai.assistance.operit.ui.features.chat.components.ChatToastHost
import com.ai.assistance.operit.ui.floating.ui.ball.FloatingResultDisplay
import com.ai.assistance.operit.ui.floating.ui.ball.FloatingVoiceBallMode
import com.ai.assistance.operit.ui.floating.ui.screenocr.FloatingScreenOcrMode
import com.ai.assistance.operit.ui.floating.ui.window.screen.FloatingConversation

/** The overlay window: the voice screen, the voice ball, a spoken result or the screen reader. */
@Composable
fun FloatingChatWindow(
        messages: List<ChatMessage>,
        onClose: () -> Unit,
        ballSize: Dp = 48.dp,
        currentMode: FloatingMode,
        previousMode: FloatingMode? = null,
        onModeChange: (FloatingMode) -> Unit = {},
        onMove: (Float, Float) -> Unit = { _, _ -> },
        saveWindowState: (() -> Unit)? = null,
        onSendMessage: FloatingSend? = null,
        attachments: List<AttachmentInfo> = emptyList(),
        chatService: FloatingChatService? = null,
        windowState: FloatingWindowState? = null,
        inputProcessingState: State<InputProcessingState> = mutableStateOf(InputProcessingState.Idle)
) {
    val floatContext =
            rememberFloatContext(
                    messages = messages,
                    onClose = onClose,
                    ballSize = ballSize,
                    currentMode = currentMode,
                    previousMode = previousMode,
                    onModeChange = onModeChange,
                    onMove = onMove,
                    saveWindowState = saveWindowState,
                    onSendMessage = onSendMessage,
                    attachments = attachments,
                    chatService = chatService,
                    windowState = windowState,
                    inputProcessingState = inputProcessingState
            )
    val chatCore = chatService?.getChatCoreOrNull()
    val selectedChatId = key(chatCore) { chatCore?.currentChatId?.collectAsState()?.value }
    val composerTarget = key(chatCore) {
        val history = chatCore?.getChatHistoryDelegate()
        val shown = history?.displayedChatId?.collectAsState()?.value
        val opening = history?.openingChatId?.collectAsState()?.value
        val resolved = history?.initialSelectionResolved?.collectAsState()?.value
        val generation = history?.selectionGeneration?.collectAsState()?.value
        if (chatCore != null && chatService != null && generation != null &&
            com.ai.assistance.operit.services.core.chatWindowReady(selectedChatId, shown, opening, resolved))
            FloatingComposerTarget(chatCore, selectedChatId, generation, chatService.routeGeneration) else null
    }
    SideEffect {
        floatContext.composerTarget = composerTarget
        floatContext.attachments = composerTarget?.let { it.core.getAttachmentDelegate().attachmentsFor(it.chatId) }.orEmpty()
    }
    val toastEventState =
        chatCore?.getUiStateDelegate()?.toastEvent?.collectAsState(initial = null)
            ?: remember { mutableStateOf<String?>(null) }
    val toastEvent by toastEventState
    if (com.ai.assistance.operit.ui.floating.ui.window.screen.FloatingOrbitLockScreen(floatContext, selectedChatId)) return
    // 根据currentMode参数渲染对应界面，使用AnimatedContent添加炫酷过渡动画
    Box {
        AnimatedContent(
            targetState = currentMode, // 只监听 currentMode，避免消息更新时触发动画
            transitionSpec = {
                val targetMode = targetState
                val initialMode = initialState

                // 判断是否从球模式切换到其他模式，或从其他模式切换到球模式
                val isToBall = targetMode == FloatingMode.VOICE_BALL
                val isFromBall = initialMode == FloatingMode.VOICE_BALL

                if (isToBall && !isFromBall) {
                    // 其他模式 -> 球模式：窗口快速缩小消失，球从极小爆炸式出现
                    (fadeIn(animationSpec = tween(350, delayMillis = 150, easing = FastOutSlowInEasing)) +
                     scaleIn(initialScale = 0.0f, animationSpec = tween(350, delayMillis = 150, easing = FastOutSlowInEasing)))
                        .togetherWith(
                            fadeOut(animationSpec = tween(150)) +
                            scaleOut(targetScale = 0.0f, animationSpec = tween(150))
                        )
                } else if (isFromBall && !isToBall) {
                    // 球模式 -> 其他模式：球瞬间消失，窗口从中心炸开展现
                    (fadeIn(animationSpec = tween(400, delayMillis = 100, easing = FastOutSlowInEasing)) +
                     scaleIn(initialScale = 0.0f, animationSpec = tween(400, delayMillis = 100, easing = FastOutSlowInEasing)))
                        .togetherWith(
                            fadeOut(animationSpec = tween(100)) +
                            scaleOut(targetScale = 0.0f, animationSpec = tween(100))
                        )
                } else {
                    // 其他切换（如全屏 ↔ 识屏）：快速交叉淡入淡出
                    fadeIn(animationSpec = tween(250, delayMillis = 100))
                        .togetherWith(fadeOut(animationSpec = tween(100)))
                }
            },
            label = "mode_transition"
        ) { mode -> // 只接收 currentMode，不是整个 context
            when (mode) {
                FloatingMode.VOICE_BALL -> FloatingVoiceBallMode(floatContext = floatContext)
                FloatingMode.FULLSCREEN -> FloatingConversation(floatContext = floatContext)
                FloatingMode.RESULT_DISPLAY -> FloatingResultDisplay(floatContext = floatContext)
                FloatingMode.SCREEN_OCR -> FloatingScreenOcrMode(floatContext = floatContext)
            }
        }

        ChatToastHost(
            message = toastEvent,
            onDismiss = { chatCore?.getUiStateDelegate()?.clearToastEvent() },
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 12.dp),
            maxWidth = 360.dp,
            maxHeight = 200.dp
        )
    }
}

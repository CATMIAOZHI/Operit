package com.ai.assistance.operit.services.floating

import android.content.Context
import android.graphics.PixelFormat
import android.os.Build
import android.os.Handler
import android.os.Looper
import com.ai.assistance.operit.util.AppLogger
import com.ai.assistance.operit.util.disableMoveAnimation
import android.view.Gravity
import android.view.View
import android.view.WindowManager
import android.view.animation.DecelerateInterpolator
import android.view.inputmethod.InputMethodManager
import androidx.compose.animation.core.LinearEasing
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.wrapContentSize
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.Typography
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import com.ai.assistance.operit.ui.theme.LocalBackgroundPlaybackEnabled
import androidx.compose.runtime.State
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.RoundRect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.PathOperation
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipPath
import androidx.compose.ui.platform.ComposeView
import androidx.compose.ui.unit.dp
import com.ai.assistance.operit.pet.FloatingPetEntry
import com.ai.assistance.operit.pet.FloatingPetEntryMode
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.ViewModelStoreOwner
import androidx.lifecycle.setViewTreeLifecycleOwner
import androidx.lifecycle.setViewTreeViewModelStoreOwner
import androidx.savedstate.SavedStateRegistryOwner
import androidx.savedstate.setViewTreeSavedStateRegistryOwner
import com.ai.assistance.operit.R
import com.ai.assistance.operit.api.chat.AIForegroundService
import com.ai.assistance.operit.data.model.AttachmentInfo
import com.ai.assistance.operit.data.model.ChatMessage
import com.ai.assistance.operit.data.model.InputProcessingState
import com.ai.assistance.operit.data.model.PromptFunctionType
import com.ai.assistance.operit.services.FloatingChatService
import com.ai.assistance.operit.ui.common.displays.RainbowBorderOverlay
import com.ai.assistance.operit.ui.floating.FloatingChatWindow
import com.ai.assistance.operit.ui.floating.FloatingComposerTarget
import com.ai.assistance.operit.ui.floating.FloatingSendResult
import com.ai.assistance.operit.ui.floating.FloatingMode
import com.ai.assistance.operit.ui.floating.FloatingWindowTheme

enum class StatusIndicatorStyle {
    FULLSCREEN_RAINBOW,
    TOP_BAR
}

interface FloatingWindowCallback {
    fun onClose()
    fun onSendMessage(target: FloatingComposerTarget, message: String, promptType: PromptFunctionType,
                      onResult: FloatingSendResult): Boolean
    fun getMessages(): List<ChatMessage>
    fun getAttachments(): List<AttachmentInfo>
    fun saveState()
    fun getColorScheme(): ColorScheme?
    fun getTypography(): Typography?
    fun getInputProcessingState(): State<InputProcessingState>
    fun getStatusIndicatorStyle(): StatusIndicatorStyle
}

class FloatingWindowManager(
        private val context: Context,
        private val state: FloatingWindowState,
        private val lifecycleOwner: LifecycleOwner,
        private val viewModelStoreOwner: ViewModelStoreOwner,
        private val savedStateRegistryOwner: SavedStateRegistryOwner,
        private val callback: FloatingWindowCallback
) {
    private val TAG = "FloatingWindowManager"
    private val windowManager = context.getSystemService(Context.WINDOW_SERVICE) as WindowManager
    private var composeView: ComposeView? = null
    private var statusIndicatorView: ComposeView? = null
    private var isViewAdded = false
    private var isIndicatorAdded = false
    private var windowDisplayEnabled by mutableStateOf(true)
    private var windowPersistentHidden by mutableStateOf(false)
    private var indicatorDisplayEnabled: Boolean = true
    private var indicatorPersistentEnabled: Boolean = false

    private fun cancelFocusBeforeExit() {
        val view = composeView ?: return
        val imm = context.getSystemService(Context.INPUT_METHOD_SERVICE) as InputMethodManager
        try {
            view.clearFocus()
        } catch (_: Exception) {
        }
        try {
            imm.hideSoftInputFromWindow(view.windowToken, 0)
        } catch (_: Exception) {
        }
        updateViewLayout { params ->
            params.flags = params.flags or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
            params.softInputMode = WindowManager.LayoutParams.SOFT_INPUT_STATE_UNSPECIFIED
        }
    }

    fun prepareForExit() {
        cancelFocusBeforeExit()
    }

    companion object {
        private const val FULLSCREEN_BLUR_RADIUS_DP = 48
    }

    private fun resolveSoftInputModeForMode(mode: FloatingMode): Int =
        if (mode == FloatingMode.FULLSCREEN) WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE
        else WindowManager.LayoutParams.SOFT_INPUT_STATE_UNSPECIFIED

    fun show(): Boolean {
        if (isViewAdded) {
            AppLogger.d(TAG, "Floating view already added")
            return true
        }
        val mode = state.currentMode.value ?: return false

        try {
            composeView =
                    ComposeView(context).apply {
                        visibility = View.GONE
                        setViewTreeLifecycleOwner(lifecycleOwner)
                        setViewTreeViewModelStoreOwner(viewModelStoreOwner)
                        setViewTreeSavedStateRegistryOwner(savedStateRegistryOwner)

                        setContent {
                            FloatingWindowTheme(
                                    followAppTheme = true,
                                    colorScheme = callback.getColorScheme(),
                                    typography = callback.getTypography()
                            ) { FloatingChatUi() }
                        }
                    }

            val params = createLayoutParams(mode)
            windowManager.addView(composeView, params)
            isViewAdded = true
            refreshWindowAndIndicatorVisibility()
            AppLogger.d(TAG, "Floating view added at (${params.x}, ${params.y})")
            return true
        } catch (e: Exception) {
            AppLogger.e(TAG, "Error creating floating view", e)
            return false
        }
    }

    fun destroy() {
        FloatingPetEntry.mode.value = FloatingPetEntryMode.NONE
        FloatingPetEntry.chatId.value = null
        hideStatusIndicator()
        if (isViewAdded) {
            composeView?.let {
                cancelFocusBeforeExit()
                try {
                    windowManager.removeView(it)
                } catch (e: Exception) {
                    AppLogger.e(TAG, "Error removing view", e)
                }
                composeView = null
                isViewAdded = false
            }
        }
    }

    @Composable
    private fun FloatingChatUi() {
        val mode = state.currentMode.value ?: return
        CompositionLocalProvider(
            LocalBackgroundPlaybackEnabled provides (!windowPersistentHidden && windowDisplayEnabled)
        ) {
        FloatingChatWindow(
                messages = callback.getMessages(),
                onClose = {
                    cancelFocusBeforeExit()
                    callback.onClose()
                },
                currentMode = mode,
                previousMode = state.previousMode,
                ballSize = state.ballSize.value,
                onModeChange = { newMode -> switchMode(newMode) },
                onMove = ::moveBall,
                saveWindowState = { callback.saveState() },
                onSendMessage = callback::onSendMessage,
                attachments = callback.getAttachments(),
                chatService = context as? FloatingChatService,
                windowState = state,
                inputProcessingState = callback.getInputProcessingState()
        )
        }
    }

    fun setFloatingWindowVisible(visible: Boolean) {
        windowDisplayEnabled = visible
        refreshWindowAndIndicatorVisibility()
        AppLogger.d(TAG, "Floating window visibility set to: $visible.")
    }

    fun setFloatingWindowPersistentHidden(hidden: Boolean) {
        windowPersistentHidden = hidden
        refreshWindowAndIndicatorVisibility()
        AppLogger.d(TAG, "Floating window persistent hidden set to: $hidden.")
    }

    fun setStatusIndicatorVisible(visible: Boolean) {
        indicatorDisplayEnabled = visible
        refreshWindowAndIndicatorVisibility()
        AppLogger.d(TAG, "Status indicator visibility set to: $visible.")
    }

    fun setStatusIndicatorPersistentVisible(visible: Boolean) {
        indicatorPersistentEnabled = visible
        refreshWindowAndIndicatorVisibility()
        AppLogger.d(TAG, "Status indicator persistent visibility set to: $visible.")
    }

    private fun refreshWindowAndIndicatorVisibility() {
        val currentMode = state.currentMode.value
        val view = composeView

        val windowVisible = isViewAdded && !windowPersistentHidden && windowDisplayEnabled
        FloatingPetEntry.mode.value = when {
            !isViewAdded -> FloatingPetEntryMode.NONE
            !windowVisible -> FloatingPetEntryMode.HIDDEN
            currentMode == FloatingMode.VOICE_BALL -> FloatingPetEntryMode.VOICE_BALL
            else -> FloatingPetEntryMode.NONE
        }
        AIForegroundService.setWakeListeningSuspendedForFloatingFullscreen(
            context.applicationContext,
            windowVisible && (currentMode == FloatingMode.FULLSCREEN || currentMode == FloatingMode.SCREEN_OCR),
        )

        view?.let { v ->
            v.visibility = if (windowVisible) View.VISIBLE else View.GONE
            if (windowVisible) {
                updateViewLayout { params ->
                    params.flags = params.flags and WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE.inv()
                }
            }
        }

        val indicatorShouldShow = when {
            !indicatorDisplayEnabled && !indicatorPersistentEnabled -> false
            indicatorPersistentEnabled -> true
            else -> !windowVisible && currentMode == FloatingMode.FULLSCREEN
        }

        if (indicatorShouldShow) {
            showStatusIndicator()
        } else {
            hideStatusIndicator()
        }
    }

    @Composable
    private fun TopBarStatusIndicator() {
        Card(
            modifier = Modifier
                .padding(16.dp)
                .wrapContentSize(),
            shape = RoundedCornerShape(24.dp),
            elevation = CardDefaults.cardElevation(defaultElevation = 8.dp),
            colors = CardDefaults.cardColors(
                containerColor = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.9f)
            )
        ) {
            Row(
                modifier = Modifier.padding(horizontal = 16.dp, vertical = 8.dp),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                CircularProgressIndicator(
                    modifier = Modifier.size(20.dp),
                    color = MaterialTheme.colorScheme.onSecondaryContainer,
                    strokeWidth = 2.5.dp
                )
                Text(
                    text = context.getString(R.string.ui_automation_in_progress),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSecondaryContainer
                )
            }
        }
    }

    private fun showStatusIndicator() {
        if (isIndicatorAdded) return
        val style = callback.getStatusIndicatorStyle()
        statusIndicatorView = ComposeView(context).apply {
            // Set the necessary owners for the ComposeView to work correctly.
            setViewTreeLifecycleOwner(lifecycleOwner)
            setViewTreeViewModelStoreOwner(viewModelStoreOwner)
            setViewTreeSavedStateRegistryOwner(savedStateRegistryOwner)

            setContent {
                FloatingWindowTheme(
                    followAppTheme = true,
                    colorScheme = callback.getColorScheme(),
                    typography = callback.getTypography()
                ) {
                    when (style) {
                        StatusIndicatorStyle.FULLSCREEN_RAINBOW -> FullscreenRainbowStatusIndicator()
                        StatusIndicatorStyle.TOP_BAR -> TopBarStatusIndicator()
                    }
                }
            }
        }
        val params = when (style) {
            StatusIndicatorStyle.FULLSCREEN_RAINBOW -> WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                        WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE or
                        WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                        WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS or
                        @Suppress("DEPRECATION")
                        WindowManager.LayoutParams.FLAG_FULLSCREEN,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.START
                applyFullscreenOverlayWindowPolicy(this, true)
            }
            StatusIndicatorStyle.TOP_BAR -> WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                        WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE,
                PixelFormat.TRANSLUCENT
            ).apply {
                gravity = Gravity.TOP or Gravity.CENTER_HORIZONTAL
                y = (context.resources.displayMetrics.density * 16).toInt()
            }
        }
        windowManager.addView(statusIndicatorView, params)
        isIndicatorAdded = true
        AppLogger.d(TAG, "Status indicator shown.")
    }

    private fun hideStatusIndicator() {
        if (isIndicatorAdded) {
            statusIndicatorView?.let {
                try {
                    windowManager.removeView(it)
                } catch (e: Exception) {
                    AppLogger.e(TAG, "Error removing status indicator view", e)
                }
            }
            statusIndicatorView = null
            isIndicatorAdded = false
            AppLogger.d(TAG, "Status indicator hidden.")
        }
    }

    fun setStatusIndicatorAlpha(alpha: Float) {
        val view = statusIndicatorView ?: return
        if (Looper.myLooper() == Looper.getMainLooper()) {
            view.alpha = alpha
        } else {
            val latch = java.util.concurrent.CountDownLatch(1)
            Handler(Looper.getMainLooper()).post {
                statusIndicatorView?.alpha = alpha
                latch.countDown()
            }
            try {
                latch.await(200, java.util.concurrent.TimeUnit.MILLISECONDS)
            } catch (e: InterruptedException) {
                AppLogger.e(TAG, "setStatusIndicatorAlpha interrupted", e)
                Thread.currentThread().interrupt()
            }
        }
    }

    @Composable
    private fun FullscreenRainbowStatusIndicator() {
        RainbowBorderOverlay()
    }

    private fun createLayoutParams(mode: FloatingMode): WindowManager.LayoutParams {
        val displayMetrics = context.resources.displayMetrics
        val screenWidth = displayMetrics.widthPixels
        val screenHeight = displayMetrics.heightPixels
        val density = displayMetrics.density

        val params =
                WindowManager.LayoutParams(
                        0, // width
                        0, // height
                        WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                        0, // flags
                        PixelFormat.TRANSLUCENT
                )
        params.gravity = Gravity.TOP or Gravity.START

        // Disable system move animations to allow custom animations to take full control
        params.disableMoveAnimation()

        when (mode) {
            FloatingMode.FULLSCREEN, FloatingMode.SCREEN_OCR -> {
                params.width = WindowManager.LayoutParams.MATCH_PARENT
                params.height = WindowManager.LayoutParams.MATCH_PARENT
                params.flags =
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                        WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
                state.x = 0
                state.y = 0
            }
            FloatingMode.VOICE_BALL -> {
                val ballSizeInPx = (state.ballSize.value.value * density).toInt()
                params.width = ballSizeInPx
                params.height = ballSizeInPx
                params.flags =
                        WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                                WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS

                val safeMargin = (16 * density).toInt()
                val minVisible = ballSizeInPx / 2
                state.x =
                        state.x.coerceIn(
                                -ballSizeInPx + minVisible + safeMargin,
                                screenWidth - minVisible - safeMargin
                        )
                state.y = state.y.coerceIn(safeMargin, screenHeight - minVisible - safeMargin)
            }
            FloatingMode.RESULT_DISPLAY -> {
                params.width = WindowManager.LayoutParams.WRAP_CONTENT
                params.height = WindowManager.LayoutParams.WRAP_CONTENT
                params.flags =
                    WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                            WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
                
                // 保持位置逻辑与球体类似，确保可见
                val ballSizeInPx = (state.ballSize.value.value * density).toInt()
                val minVisible = ballSizeInPx / 2
                state.x = state.x.coerceIn(-ballSizeInPx + minVisible, screenWidth - minVisible)
                state.y = state.y.coerceIn(0, screenHeight - minVisible)
            }
        }

        params.softInputMode = resolveSoftInputModeForMode(mode)
        params.x = state.x
        params.y = state.y
        applyFullscreenOverlayWindowPolicy(
            params,
            mode == FloatingMode.FULLSCREEN ||
                mode == FloatingMode.SCREEN_OCR
        )

        applyFullscreenBlur(params, mode == FloatingMode.FULLSCREEN)

        return params
    }

    private fun applyFullscreenOverlayWindowPolicy(
        params: WindowManager.LayoutParams,
        enabled: Boolean
    ) {
        val conversation = state.currentMode.value == FloatingMode.FULLSCREEN
        if (conversation) {
            // Fit the actual overlay to system bars and IME once. Compose must not subtract
            // the same overlay insets again (on-device this collapsed the entire composer).
            params.flags = params.flags and WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS.inv() and
                WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN.inv()
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
                params.setFitInsetsTypes(android.view.WindowInsets.Type.systemBars() or android.view.WindowInsets.Type.ime())
            }
        } else if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.R) {
            // OCR uses screen coordinates; do not carry the chat window's IME fitting into it.
            params.setFitInsetsTypes(
                if (state.currentMode.value == FloatingMode.SCREEN_OCR) 0
                else android.view.WindowInsets.Type.systemBars()
            )
        }
        if (!enabled) return
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
            params.layoutInDisplayCutoutMode =
                WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }
    }

    private fun applyFullscreenBlur(params: WindowManager.LayoutParams, enabled: Boolean) {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
            AppLogger.d(TAG, "Fullscreen blur skipped: API < 31")
            state.fullscreenSystemBlurActive.value = false
            return
        }
        val crossWindowBlurEnabled = windowManager.isCrossWindowBlurEnabled
        if (enabled) {
            params.flags = params.flags or WindowManager.LayoutParams.FLAG_BLUR_BEHIND
            val density = context.resources.displayMetrics.density
            val blurRadiusPx = (FULLSCREEN_BLUR_RADIUS_DP * density).toInt()
            params.setBlurBehindRadius(blurRadiusPx)
            AppLogger.d(
                TAG,
                "Fullscreen blur enabled: radiusPx=$blurRadiusPx, crossWindowBlurEnabled=$crossWindowBlurEnabled"
            )
        } else {
            params.flags = params.flags and WindowManager.LayoutParams.FLAG_BLUR_BEHIND.inv()
            params.setBlurBehindRadius(0)
            AppLogger.d(
                TAG,
                "Fullscreen blur disabled: crossWindowBlurEnabled=$crossWindowBlurEnabled"
            )
        }
        state.fullscreenSystemBlurActive.value = enabled && crossWindowBlurEnabled
    }

    private fun updateViewLayout(configure: (WindowManager.LayoutParams) -> Unit = {}) {
        composeView?.let { view ->
            val params = view.layoutParams as WindowManager.LayoutParams
            configure(params)
            windowManager.updateViewLayout(view, params)
        }
    }

    private fun calculateCenteredPosition(
            fromX: Int,
            fromY: Int,
            fromWidth: Int,
            fromHeight: Int,
            toWidth: Int,
            toHeight: Int
    ): Pair<Int, Int> {
        val centerX = fromX + fromWidth / 2
        val centerY = fromY + fromHeight / 2
        val newX = centerX - toWidth / 2
        val newY = centerY - toHeight / 2
        return Pair(newX, newY)
    }

    fun switchMode(newMode: FloatingMode) {
        if (state.isTransitioning || state.currentMode.value == newMode) return
        state.isTransitioning = true

        if (newMode == FloatingMode.VOICE_BALL) {
            cancelFocusBeforeExit()
        }

        val wasFullscreen =
            state.currentMode.value == FloatingMode.FULLSCREEN ||
                state.currentMode.value == FloatingMode.SCREEN_OCR
        val willFullscreen = newMode == FloatingMode.FULLSCREEN || newMode == FloatingMode.SCREEN_OCR

        val view = composeView ?: return
        val currentParams = view.layoutParams as WindowManager.LayoutParams

        val displayMetrics = context.resources.displayMetrics
        val screenWidth = displayMetrics.widthPixels
        val screenHeight = displayMetrics.heightPixels
        val density = displayMetrics.density

        val startWidth = currentParams.width
        val startHeight = currentParams.height
        val startX = currentParams.x
        val startY = currentParams.y
        
        com.ai.assistance.operit.util.AppLogger.d("FloatingWindowManager", 
            "switchMode: from=${state.currentMode.value} to=$newMode, " +
            "startPos=($startX,$startY), startSize=($startWidth,$startHeight), " +
            "screenSize=($screenWidth,$screenHeight)")

        // Logic for leaving a mode
        state.previousMode = state.currentMode.value
        if (state.currentMode.value == FloatingMode.VOICE_BALL) {
            state.lastBallPositionX = currentParams.x
            state.lastBallPositionY = currentParams.y
        }

        state.setMode(newMode)
        callback.saveState()

        if (wasFullscreen != willFullscreen) {
            try {
                AIForegroundService.setWakeListeningSuspendedForFloatingFullscreen(
                    context.applicationContext,
                    willFullscreen
                )
            } catch (_: Exception) {
            }
        }

        // 计算目标尺寸和位置
        data class TargetParams(
            val width: Int,
            val height: Int,
            val x: Int,
            val y: Int,
            val flags: Int,
            val gravity: Int = Gravity.TOP or Gravity.START,
            val blurEnabled: Boolean = false
        )

        val target = when (newMode) {
                FloatingMode.VOICE_BALL -> {
                val flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                                    WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
                    val ballSizeInPx = (state.ballSize.value.value * density).toInt()
                
                // 如果从全屏模式切换，球应该出现在屏幕右侧中间位置
                val (newX, newY) = if (state.previousMode == FloatingMode.FULLSCREEN) {
                    // 球出现在屏幕右侧，垂直居中
                    val rightX = screenWidth - ballSizeInPx
                    val centerY = (screenHeight - ballSizeInPx) / 2
                    Pair(rightX, centerY)
                } else if (state.previousMode == FloatingMode.RESULT_DISPLAY) {
                    // 从结果展示模式切回时，直接恢复到原来的位置
                    Pair(state.lastBallPositionX, state.lastBallPositionY)
                } else {
                    // 处理 MATCH_PARENT (-1) 的情况，使用实际屏幕尺寸
                    val actualStartWidth = if (startWidth == WindowManager.LayoutParams.MATCH_PARENT) {
                        screenWidth
                    } else {
                        startWidth
                    }
                    val actualStartHeight = if (startHeight == WindowManager.LayoutParams.MATCH_PARENT) {
                        screenHeight
                    } else {
                        startHeight
                    }
                    
                    calculateCenteredPosition(
                        startX, startY, actualStartWidth, actualStartHeight,
                        ballSizeInPx, ballSizeInPx
                    )
                }
                
                com.ai.assistance.operit.util.AppLogger.d("FloatingWindowManager", 
                    "Ball target before coerce: newPos=($newX,$newY), ballSize=$ballSizeInPx")
                    val minVisible = ballSizeInPx / 2
                val finalX = newX.coerceIn(-ballSizeInPx + minVisible, screenWidth - minVisible)
                val finalY = newY.coerceIn(0, screenHeight - minVisible)
                com.ai.assistance.operit.util.AppLogger.d("FloatingWindowManager", 
                    "Ball target after coerce: finalPos=($finalX,$finalY)")
                TargetParams(ballSizeInPx, ballSizeInPx, finalX, finalY, flags)
                }
            FloatingMode.FULLSCREEN, FloatingMode.SCREEN_OCR -> {
                val flags =
                    WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN or
                        WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
                TargetParams(
                    WindowManager.LayoutParams.MATCH_PARENT,
                    WindowManager.LayoutParams.MATCH_PARENT,
                    0,
                    0,
                    flags,
                    blurEnabled = newMode == FloatingMode.FULLSCREEN
                )
            }
            FloatingMode.RESULT_DISPLAY -> {
                val flags = WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
                        WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
                
                val ballSizeInPx = (state.ballSize.value.value * density).toInt()
                val ballCenter = startX + ballSizeInPx / 2
                
                val finalGravity: Int
                val finalX: Int
                
                if (ballCenter > screenWidth / 2) {
                    // 球在右半屏，结果显示在球左侧（右对齐）
                    finalGravity = Gravity.TOP or Gravity.END
                    // x 是距离右边的距离
                    finalX = screenWidth - (startX + ballSizeInPx)
                } else {
                    // 球在左半屏，结果显示在球右侧（左对齐）
                    finalGravity = Gravity.TOP or Gravity.START
                    finalX = startX
                }

                TargetParams(
                    WindowManager.LayoutParams.WRAP_CONTENT, 
                    WindowManager.LayoutParams.WRAP_CONTENT, 
                    finalX, 
                    startY, 
                    flags,
                    finalGravity
                )
            }
        }

        // 判断是否在球模式和其他模式之间切换
        val isToBall = newMode == FloatingMode.VOICE_BALL
        val isFromBall = state.previousMode == FloatingMode.VOICE_BALL

        if (isToBall || isFromBall) {
            // 球模式切换：需要与 Compose AnimatedContent 动画同步
            if (isToBall) {
                // 其他模式 -> 球模式
                // AnimatedContent: 旧内容在 150ms 内 fadeOut + scaleOut，新内容延迟 150ms 后用 350ms fadeIn + scaleIn
                // 策略：延迟 150ms 后再改变窗口物理尺寸，这样旧内容先消失，然后窗口变小，球再出现
                android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
                    updateViewLayout { params ->
                        params.width = target.width
                        params.height = target.height
                        params.x = target.x
                        params.y = target.y
                        params.flags = target.flags
                        params.gravity = target.gravity
                        params.softInputMode = resolveSoftInputModeForMode(newMode)
                        applyFullscreenOverlayWindowPolicy(params, willFullscreen)
                        applyFullscreenBlur(params, target.blurEnabled)
                        
                        // Sync state with params
                        state.x = params.x
                        state.y = params.y
                    }
                }, 150) // 与 fadeOut/scaleOut 的时长匹配
                
            } else {
                // 球模式 -> 其他模式：触发淡出动画，球平滑消失
                // 1. 触发淡出动画（100ms）
                state.ballExploding.value = true
                
                // 2. 延迟 100ms 后改变窗口尺寸（此时球已经淡出消失）
                android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
                    updateViewLayout { params ->
                        params.width = target.width
                        params.height = target.height
                        params.x = target.x
                        params.y = target.y
                        params.flags = target.flags
                        params.gravity = target.gravity
                        params.softInputMode = resolveSoftInputModeForMode(newMode)
                        applyFullscreenOverlayWindowPolicy(params, willFullscreen)
                        applyFullscreenBlur(params, target.blurEnabled)
                        
                        // Sync state with params
                        state.x = params.x
                        state.y = params.y
                    }
                    
                    // 重置淡出状态
                    state.ballExploding.value = false
                }, 100) // 与淡出动画时长匹配
            }

            // 延迟标记过渡完成，与 AnimatedContent 动画时长匹配
            android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
                state.isTransitioning = false
            }, 500) // 匹配 AnimatedContent 的最长动画时长
        } else {
            // 非球模式切换（如全屏↔识屏）：立即改变窗口尺寸
            updateViewLayout { params ->
                params.width = target.width
                params.height = target.height
                params.x = target.x
                params.y = target.y
                params.flags = target.flags
                params.gravity = target.gravity
                params.softInputMode = resolveSoftInputModeForMode(newMode)
                applyFullscreenOverlayWindowPolicy(params, willFullscreen)
                applyFullscreenBlur(params, target.blurEnabled)

                // Sync state with params
                state.x = params.x
                state.y = params.y
            }

            // 立即标记过渡完成
            state.isTransitioning = false
        }
        refreshWindowAndIndicatorVisibility()
    }

    private fun moveBall(dx: Float, dy: Float) {
        if (state.currentMode.value != FloatingMode.VOICE_BALL) return
        updateViewLayout { params ->
            val displayMetrics = context.resources.displayMetrics
            val ballSize = (state.ballSize.value.value * displayMetrics.density).toInt()
            val minVisible = ballSize / 2
            params.x = (params.x + dx.toInt()).coerceIn(-ballSize + minVisible, displayMetrics.widthPixels - minVisible)
            params.y = (params.y + dy.toInt()).coerceIn(0, displayMetrics.heightPixels - minVisible)
            state.x = params.x
            state.y = params.y
        }
    }

    /**
     * 获取当前使用的ComposeView实例
     * @return View? 当前的ComposeView实例，如果未创建则返回null
     */
    fun getComposeView(): View? {
        return composeView
    }
}

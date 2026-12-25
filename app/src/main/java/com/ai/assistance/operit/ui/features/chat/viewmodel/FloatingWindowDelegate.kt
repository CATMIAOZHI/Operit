package com.ai.assistance.operit.ui.features.chat.viewmodel

import android.content.BroadcastReceiver
import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.content.ServiceConnection
import android.os.Build
import android.os.IBinder
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.Typography
import com.ai.assistance.operit.data.model.InputProcessingState
import com.ai.assistance.operit.data.model.toSerializable
import com.ai.assistance.operit.services.FloatingChatService
import com.ai.assistance.operit.util.AppLogger
import com.ai.assistance.operit.ui.floating.FloatingMode
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch

/** 委托类，负责从主界面打开、关闭语音窗口 */
class FloatingWindowDelegate(
    private val context: Context,
    private val coroutineScope: CoroutineScope,
    private val inputProcessingState: StateFlow<InputProcessingState>
) {
    companion object {
        private const val TAG = "FloatingWindowDelegate"
    }

    // 悬浮窗状态
    private val _isFloatingMode = MutableStateFlow(false)
    val isFloatingMode: StateFlow<Boolean> = _isFloatingMode.asStateFlow()

    // 悬浮窗服务
    private var floatingService: FloatingChatService? = null

    private var floatingBinder: FloatingChatService.LocalBinder? = null

    private var isBoundToService: Boolean = false

    private val serviceLifecycleReceiver =
        object : BroadcastReceiver() {
            override fun onReceive(context: Context?, intent: Intent?) {
                when (intent?.action) {
                    FloatingChatService.ACTION_FLOATING_CHAT_SERVICE_STARTED -> {
                        tryBindToRunningService()
                    }
                    FloatingChatService.ACTION_FLOATING_CHAT_SERVICE_STOPPED -> {
                        disconnectFromService(updateFloatingMode = false)
                    }
                    FloatingChatService.ACTION_FLOATING_CHAT_WINDOW_SHOW_FAILED -> {
                        disconnectFromService(updateFloatingMode = true)
                    }
                }
            }
        }

    // 服务连接
    private val serviceConnection =
        object : ServiceConnection {
            override fun onServiceConnected(name: ComponentName?, service: IBinder?) {
                val binder = service as FloatingChatService.LocalBinder
                floatingService = binder.getService()
                floatingBinder = binder
                // 设置回调，允许服务通知委托关闭
                binder.setCloseCallback {
                    closeFloatingWindow()
                }
            }

            override fun onServiceDisconnected(name: ComponentName?) {
                try {
                    floatingBinder?.clearCallbacks()
                } catch (_: Exception) {
                }
                floatingBinder = null
                floatingService = null
                isBoundToService = false
            }

            override fun onNullBinding(name: ComponentName?) {
                // 被停用或初始化失败的服务没有可用 Binder，释放绑定才能完成停止。
                disconnectFromService(updateFloatingMode = true)
            }
        }

    init {
        try {
            val filter = IntentFilter().apply {
                addAction(FloatingChatService.ACTION_FLOATING_CHAT_SERVICE_STARTED)
                addAction(FloatingChatService.ACTION_FLOATING_CHAT_SERVICE_STOPPED)
                addAction(FloatingChatService.ACTION_FLOATING_CHAT_WINDOW_SHOW_FAILED)
            }
            if (Build.VERSION.SDK_INT >= 33) {
                context.registerReceiver(serviceLifecycleReceiver, filter, Context.RECEIVER_NOT_EXPORTED)
            } else {
                @Suppress("DEPRECATION")
                context.registerReceiver(serviceLifecycleReceiver, filter)
            }
        } catch (_: Exception) {
        }

        // If the service is already running (started by wake/workflow/widget), bind to it.
        tryBindToRunningService()
        setupInputStateCollection()
    }

    private fun tryBindToRunningService() {
        if (isBoundToService) return
        if (FloatingChatService.getInstance() == null) return
        try {
            val intent = Intent(context, FloatingChatService::class.java)
            // Bind without auto-create: only succeed if service is already running.
            val ok = context.bindService(intent, serviceConnection, 0)
            if (ok) {
                isBoundToService = true
                AppLogger.d(TAG, "已绑定到已运行的悬浮窗服务")
            }
        } catch (e: Exception) {
            AppLogger.e(TAG, "绑定到已运行的悬浮窗服务失败", e)
        }
    }

    /**
     * 用户在主界面显式进入悬浮窗，视为对崩溃停用保护的重新授权：
     * 清除停用标记与持久化崩溃计数，让服务可以再次启动。
     * 若同一崩溃仍在，服务会再次连崩 4 次后重新停用，形成闭环。
     */
    private fun clearFloatingCrashDisableFlag() {
        try {
            context
                .getSharedPreferences("floating_chat_prefs", Context.MODE_PRIVATE)
                .edit()
                .remove("service_disabled_due_to_crashes")
                .remove("crash_count")
                .remove("last_crash_time")
                .apply()
        } catch (e: Exception) {
            AppLogger.e(TAG, "清除悬浮窗崩溃停用标记失败", e)
        }
    }

    /** 用户在主界面关闭语音窗口 */
    fun close() {
        floatingService?.onClose()
    }

    /** 打开全屏语音界面 */
    fun launchVoice(colorScheme: ColorScheme? = null, typography: Typography? = null) {
        val mode = FloatingMode.FULLSCREEN
        if (_isFloatingMode.value && floatingService != null) {
            // 如果服务已在运行，直接切换模式（仍按“从 App 打开”决定是否显示 Orbit）
            floatingService?.routeOpenedFromApp()
            floatingService?.switchToMode(mode)
            AppLogger.d(TAG, "悬浮窗已在运行，直接切换到模式: $mode")
            return
        }

        _isFloatingMode.value = true

        clearFloatingCrashDisableFlag()

        // 先启动并绑定服务
        val intent = Intent(context, FloatingChatService::class.java)
            .putExtra(FloatingChatService.EXTRA_OPENED_FROM_APP, true)
        // 添加初始模式参数
        intent.putExtra("INITIAL_MODE", mode.name)

        colorScheme?.let {
            intent.putExtra("COLOR_SCHEME", it.toSerializable())
        }
        typography?.let {
            intent.putExtra("TYPOGRAPHY", it.toSerializable())
        }
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
            context.startForegroundService(intent)
        } else {
            context.startService(intent)
        }
        isBoundToService = context.bindService(intent, serviceConnection, Context.BIND_AUTO_CREATE)
    }

    /**
     * 由服务回调或用户操作调用，用于关闭悬浮窗并更新状态
     */
    private fun closeFloatingWindow() {
        disconnectFromService(updateFloatingMode = true)
    }

    private fun disconnectFromService(updateFloatingMode: Boolean) {
        if (updateFloatingMode && _isFloatingMode.value) {
            _isFloatingMode.value = false
        }
        if (isBoundToService) {
            try {
                context.unbindService(serviceConnection)
            } catch (_: Exception) {
            }
        }
        try {
            floatingBinder?.clearCallbacks()
        } catch (_: Exception) {
        }
        floatingBinder = null
        floatingService = null
        isBoundToService = false
    }

    private fun setupInputStateCollection() {
        coroutineScope.launch {
            inputProcessingState.collect { state ->
                val isUiToolExecuting = state is InputProcessingState.ExecutingTool

                // Update UI busy state directly on the window state
                // floatingService?.windowState?.isUiBusy?.value = isUiToolExecuting
            }
        }
    }

    /** 清理资源 */
    fun cleanup() {
        try {
            context.unregisterReceiver(serviceLifecycleReceiver)
        } catch (_: Exception) {
        }
        // 解绑服务
        disconnectFromService(updateFloatingMode = false)
    }
}

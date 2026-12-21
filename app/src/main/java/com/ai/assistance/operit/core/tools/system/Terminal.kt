package com.ai.assistance.operit.core.tools.system

import android.content.Context
import android.os.Build
import com.ai.assistance.operit.util.AppLogger
import androidx.annotation.RequiresApi
import com.ai.assistance.operit.terminal.CommandExecutionEvent
import com.ai.assistance.operit.terminal.BoundedTerminalOutput
import com.ai.assistance.operit.terminal.SessionDirectoryEvent
import com.ai.assistance.operit.terminal.TerminalManager
import com.ai.assistance.operit.terminal.TerminalSessionCloseOutcome
import com.ai.assistance.operit.terminal.data.TerminalState
import com.ai.assistance.operit.terminal.provider.type.HiddenExecResult
import com.ai.assistance.operit.terminal.provider.type.TerminalType
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.transformWhile
import kotlinx.coroutines.flow.onSubscription
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.channelFlow
import kotlinx.coroutines.flow.collect
import java.util.UUID

/**
 * 终端管理器
 * 提供应用程序级别的终端服务管理和访问
 */
@RequiresApi(Build.VERSION_CODES.O)
class Terminal internal constructor(private val terminalManager: TerminalManager) {
    init {
        terminalManager.lifecycleLogger = { message, error ->
            if (error == null) AppLogger.i("TerminalLifecycle", message)
            else AppLogger.e("TerminalLifecycle", message, error)
        }
    }

    companion object {
        @Volatile
        private var INSTANCE: Terminal? = null

        fun getInstance(context: Context): Terminal {
            return INSTANCE ?: synchronized(this) {
                INSTANCE ?: Terminal(TerminalManager.getInstance(context.applicationContext)).also { INSTANCE = it }
            }
        }

        private const val TAG = "Terminal"
    }

    // 从 TerminalManager 暴露状态和事件流
    val commandEvents: SharedFlow<CommandExecutionEvent> = terminalManager.commandExecutionEvents
    val directoryEvents: SharedFlow<SessionDirectoryEvent> = terminalManager.directoryChangeEvents
    val terminalState: StateFlow<TerminalState> = terminalManager.terminalState
    val sessions = terminalManager.sessions
    val currentSessionId = terminalManager.currentSessionId
    val currentDirectory = terminalManager.currentDirectory
    val isInteractiveMode = terminalManager.isInteractiveMode
    val interactivePrompt = terminalManager.interactivePrompt
    val isFullscreen = terminalManager.isFullscreen

    /**
     * 初始化终端管理器
     */
    suspend fun initialize(): Boolean {
        return terminalManager.initializeEnvironment()
    }

    /**
     * 销毁终端管理器
     */
    fun destroy() {
        terminalManager.cleanup()
    }

    /**
     * 创建新的终端会话 - 同步等待初始化完成
     */
    suspend fun createSession(title: String? = null, automation: Boolean = false, makeCurrent: Boolean = true): String {
        AppLogger.d(TAG, "Creating new terminal session and waiting for initialization")
        val newSession = terminalManager.createNewSession(title, makeCurrent = makeCurrent, automation = automation)
        AppLogger.d(TAG, "Session ${newSession.id} initialized successfully")
        return newSession.id
    }

    /** Closes the session started ahead for the next tool, if any. */
    fun dropSpareSession() = terminalManager.dropSpare()

    /** Create a local session without changing the terminal currently shown to the user. */
    suspend fun createLocalBackgroundSession(title: String? = null): String {
        val newSession = terminalManager.createNewSession(
            title = title,
            terminalTypeOverride = TerminalType.LOCAL,
            makeCurrent = false
        )
        return newSession.id
    }

    /**
     * 切换到指定会话
     */
    fun switchToSession(sessionId: String) {
        terminalManager.switchToSession(sessionId)
    }

    /**
     * 关闭终端会话
     */
    fun closeSession(sessionId: String) {
        terminalManager.closeSession(sessionId)
    }

    /** [sessionId] before a run, to close it once the run is over; see TerminalManager.sessionUseMark. */
    fun sessionUseMark(sessionId: String): TerminalManager.SessionUseMark? = terminalManager.sessionUseMark(sessionId)

    /** Closes [sessionId] once its one run [commandId] is over and idle; see TerminalManager.closeSessionIfIdle. */
    fun closeSessionIfIdle(sessionId: String, mark: TerminalManager.SessionUseMark, commandId: String): Boolean? =
        terminalManager.closeSessionIfIdle(sessionId, mark, commandId)

    /** Closes [sessionId] if never used; see TerminalManager.closeSessionIfUnused. */
    fun closeSessionIfUnused(sessionId: String): Boolean = terminalManager.closeSessionIfUnused(sessionId)

    /** [sessionId] as a tool just made it, to close it once quiet; see TerminalManager.quietMark. */
    fun quietMark(sessionId: String): TerminalManager.SessionUseMark? = terminalManager.quietMark(sessionId)

    /** Closes [sessionId] if it sits quiet; see TerminalManager.closeSessionIfQuiet. */
    fun closeSessionIfQuiet(sessionId: String, mark: TerminalManager.SessionUseMark, stillWanted: () -> Boolean): Boolean =
        terminalManager.closeSessionIfQuiet(sessionId, mark, stillWanted)

    suspend fun closeSessionAndAwait(sessionId: String, timeoutMs: Long): Boolean =
        terminalManager.closeSessionAndAwait(sessionId, timeoutMs)

    /** Closes [sessionId] unless the user took it over (null, left open); see TerminalManager. */
    suspend fun closeSessionUnlessAttachedAndAwait(sessionId: String, timeoutMs: Long): Boolean? =
        terminalManager.closeSessionUnlessAttachedAndAwait(sessionId, timeoutMs)

    suspend fun closeSessionWithOutcomeAndAwait(
        sessionId: String,
        timeoutMs: Long,
    ): TerminalSessionCloseOutcome =
        terminalManager.closeSessionWithOutcomeAndAwait(sessionId, timeoutMs)

    /** Send a command to a session without waiting for the command to finish. */
    suspend fun launchCommand(
        sessionId: String,
        command: String,
        commandId: String = UUID.randomUUID().toString()
    ): String = terminalManager.sendCommandToSession(sessionId, command, commandId)

    /**
     * 执行命令并等待其完成（不切换当前会话）
     */
    suspend fun executeCommand(sessionId: String, command: String): String? {
        // The flow owns its subscriber and cancels it (and this command) if the caller leaves.
        val tail = BoundedTerminalOutput()
        executeCommandFlow(sessionId, command).collect { event ->
            tail.append(event)
        }
        return tail.preview()
    }

    suspend fun executeHiddenCommand(
        command: String,
        executorKey: String = "default",
        timeoutMs: Long = 120000L,
        local: Boolean = false,
        quiet: Boolean = false
    ): HiddenExecResult {
        return terminalManager.executeHiddenCommand(
            command = command,
            executorKey = executorKey,
            timeoutMs = timeoutMs,
            local = local,
            quiet = quiet
        )
    }

    /**
     * 执行命令 - Flow版本
     * 返回命令执行过程中的所有事件，直到命令完成
     */
    fun executeCommandFlow(
        sessionId: String,
        command: String,
        commandId: String = UUID.randomUUID().toString()
    ): Flow<CommandExecutionEvent> {
        return channelFlow {
            val collectorReady = CompletableDeferred<Unit>()
            var completed = false

            val collectorJob = launch {
                commandEvents
                    .onSubscription { collectorReady.complete(Unit) }
                    .filter { it.sessionId == sessionId && it.commandId == commandId }
                    .transformWhile { event ->
                        emit(event)
                        !event.isCompleted
                    }
                    .collect { sentEvent ->
                        if (sentEvent.isCompleted) completed = true
                        send(sentEvent)
                    }
            }

            // 先确保事件收集器就绪，再发送命令，避免快命令输出在订阅前丢失。
            try {
                collectorReady.await()
                terminalManager.sendCommandToSession(sessionId, command, commandId)
                collectorJob.join()
            } finally {
                collectorJob.cancel()
                if (!completed) terminalManager.cancelCommand(sessionId, commandId)
            }
        }
    }
    
    /**
     * 发送输入到当前会话
     */
    fun sendInput(sessionId: String, input: String) {
        terminalManager.sendInput(input, sessionId)
    }

    /**
     * 发送中断信号 (Ctrl+C)
     */
    fun sendInterruptSignal(sessionId: String) {
        terminalManager.sendInterruptSignal(sessionId)
    }

    suspend fun cancelCommand(sessionId: String, commandId: String) =
        terminalManager.cancelCommand(sessionId, commandId)

    /**
     * 检查服务是否已连接 (现在总是返回 true)
     */
    fun isConnected(): Boolean {
        return true
    }
}

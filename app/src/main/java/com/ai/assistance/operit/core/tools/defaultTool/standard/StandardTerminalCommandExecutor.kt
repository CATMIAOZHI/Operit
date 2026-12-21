package com.ai.assistance.operit.core.tools.defaultTool.standard

import android.content.Context
import com.ai.assistance.operit.R
import com.ai.assistance.operit.util.AppLogger
import com.ai.assistance.operit.core.tools.*
import com.ai.assistance.operit.data.model.AITool
import com.ai.assistance.operit.data.model.ToolResult
import com.ai.assistance.operit.core.tools.system.Terminal
import com.ai.assistance.operit.core.tools.system.TerminalTaskRegistry
import com.ai.assistance.operit.terminal.BoundedTerminalOutput
import com.ai.assistance.operit.terminal.provider.type.HiddenExecResult
import com.ai.assistance.operit.terminal.TerminalManager
import com.ai.assistance.operit.terminal.view.domain.ansi.TerminalChar
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.flow
import kotlinx.coroutines.flow.filter
import java.util.concurrent.ConcurrentHashMap

/** 终端命令执行工具 - 非流式输出版本 执行终端命令并一次性收集全部输出后返回 */
class StandardTerminalCommandExecutor(private val context: Context) {

    private val TAG = "TerminalCommandExecutor"

    companion object {
        private val taskRegistry = TerminalTaskRegistry(CoroutineScope(SupervisorJob() + Dispatchers.IO))
        // The chat that created each automation session (create_terminal_session made it for that chat).
        private val sessionOwners = ConcurrentHashMap<String, String>()

        /** For the memory samples: terminal runs still going, and the output characters kept for all runs. */
        fun taskStats(): Pair<Int, Long> = taskRegistry.stats()

        /** Runs the chat [chatId] started that are still going, other than [except]. */
        fun runningFor(chatId: String?, except: String): List<String> = taskRegistry.stillRunning(chatId, except)

        private val idleCloseScope = CoroutineScope(SupervisorJob() + Dispatchers.IO)
        /** One-run sessions not yet given their run; only the first run started in one may close it. */
        private val oneRunSessions = ConcurrentHashMap.newKeySet<String>()

        /**
         * Closes the one-run session [sessionId] once its run is over, nothing uses it and it has no
         * process it did not have at [mark], before the run. A server or other job the command left
         * running keeps it open, so that job keeps running.
         */
        private fun closeWhenIdle(terminal: Terminal, sessionId: String, mark: TerminalManager.SessionUseMark, runId: String) {
            idleCloseScope.launch {
                // The command's own processes may take a moment to exit after its prompt returned.
                var interval = 1_000L
                while (true) {
                    delay(interval)
                    when (terminal.closeSessionIfIdle(sessionId, mark, runId)) {
                        null -> {
                            if (terminal.terminalState.value.sessions.none { it.id == sessionId }) forget(sessionId)
                            return@launch
                        }
                        false -> interval = (interval * 2).coerceAtMost(300_000L)
                        true -> {
                            forget(sessionId)
                            return@launch
                        }
                    }
                }
            }
        }

        private fun forget(sessionId: String) {
            oneRunSessions.remove(sessionId)
            sessionOwners.remove(sessionId)
            quietSessions.remove(sessionId)
        }

        /** A chat's own session a tool made: its processes when new, and when a tool last used it (elapsed realtime). */
        private class QuietSession(val mark: TerminalManager.SessionUseMark, @Volatile var lastUsed: Long)
        private val quietSessions = ConcurrentHashMap<String, QuietSession>()
        private var quietSweep: Job? = null
        /** How long a chat's session may sit unused before it is closed (its shell, thread and memory freed). */
        private const val QUIET_CLOSE_MS = 30 * 60_000L

        /**
         * Watches [sessionId], a session a tool just made for a chat. Every subagent gets its own,
         * and nothing else closes them: left alone they pile up, each holding a shell and a thread.
         * Once unused for [QUIET_CLOSE_MS], with nothing running and no process it did not start
         * with, it is closed; the next call opens a fresh one and reports context_preserved=false.
         */
        private fun watchQuiet(terminal: Terminal, sessionId: String) {
            val mark = terminal.quietMark(sessionId) ?: return
            quietSessions[sessionId] = QuietSession(mark, android.os.SystemClock.elapsedRealtime())
            synchronized(quietSessions) {
                if (quietSweep?.isActive == true) return
                quietSweep = idleCloseScope.launch {
                    while (true) {
                        delay(60_000L)
                        // Watched ones first: a session registered after this cannot be missing from the open list.
                        val watched = quietSessions.entries.map { it.key to it.value }
                        val sessions = terminal.terminalState.value.sessions.associateBy { it.id }
                        watched.forEach { (id, session) ->
                            fun unused() = android.os.SystemClock.elapsedRealtime() - session.lastUsed >= QUIET_CLOSE_MS
                            val live = sessions[id]
                            when {
                                live == null || live.commandLifecycle.closed -> forget(id)
                                // The user took it over: theirs now, never closed for sitting idle.
                                live.commandLifecycle.attached -> quietSessions.remove(id)
                                unused() && terminal.closeSessionIfQuiet(id, session.mark, ::unused) -> forget(id)
                            }
                        }
                        synchronized(quietSessions) {
                            if (quietSessions.isEmpty()) {
                                quietSweep = null
                                return@launch
                            }
                        }
                    }
                }
            }
        }

        private fun touch(sessionId: String?) {
            sessionId?.let { quietSessions[it]?.lastUsed = android.os.SystemClock.elapsedRealtime() }
        }

        /**
         * Marks [session] used and tells whether it is still open, under the lock its closing takes:
         * a quiet close either finished already or now sees the fresh use and leaves it.
         */
        private fun takeForUse(session: com.ai.assistance.operit.terminal.data.TerminalSessionData): Boolean =
            synchronized(session.commandLifecycle) {
                touch(session.id)
                !session.commandLifecycle.closed
            }

        /** Closes the one-run session [sessionId] whose run never started, unless someone took it over. */
        fun discardOneRunSession(context: Context, sessionId: String) {
            oneRunSessions.remove(sessionId)
            if (Terminal.getInstance(context).closeSessionIfUnused(sessionId)) forget(sessionId)
        }

        /** The open terminal session [sessionId] was created by the chat [chatId] for itself. */
        fun chatOwnsSession(context: Context, chatId: String, sessionId: String): Boolean {
            if (sessionOwners[sessionId] != chatId) return false
            val open = Terminal.getInstance(context).terminalState.value.sessions.any {
                it.id == sessionId && it.automation && !it.commandLifecycle.closed
            }
            if (!open) sessionOwners.remove(sessionId)
            return open
        }

        /**
         * Sessions whose start failed and whose shell had not exited yet when it gave up, by the
         * chat that asked for them: nothing else would end them, so restarting that chat's Orbit does.
         */
        private val stuckSessions = ConcurrentHashMap<String, String>()

        /**
         * Restarting an Orbit: stops the terminal runs its chats ([owned]) started and closes the
         * sessions they made, stuck starts included. The next call opens a fresh session. True once
         * every run ended and every session's shell exited in time.
         */
        suspend fun resetOwned(context: Context, owned: (String) -> Boolean): Boolean = coroutineScope {
            // Runs and sessions together: a run may only end once its session's shell is gone.
            val runs = async { taskRegistry.cancelOwned(owned) }
            val terminal = Terminal.getInstance(context)
            // The one started ahead goes too: the next call starts from a fresh shell.
            terminal.dropSpareSession()
            val sessions = (sessionOwners.entries + stuckSessions.entries)
                .filter { owned(it.value) }.map { it.key }.distinct()
            var closed = true
            for (id in sessions) {
                // One the user took over is theirs now and stays open.
                when (terminal.closeSessionUnlessAttachedAndAwait(id, 5_000L)) {
                    true -> { forget(id); stuckSessions.remove(id) }
                    false -> {
                        closed = false
                        AppLogger.w("TerminalCommandExecutor", "Session $id did not exit in time while restarting its Orbit")
                    }
                    null -> { forget(id); stuckSessions.remove(id) }
                }
            }
            val runsEnded = runs.await()
            if (!runsEnded) AppLogger.w("TerminalCommandExecutor", "Terminal runs did not end in time while restarting their Orbit")
            runsEnded && closed
        }
    }

    /**
     * Starts, polls or cancels a run. [oneRun]: the start is the one background run of a session
     * just made for it by [createOrGetSession] with oneRun, which it then closes once idle.
     */
    fun terminalTask(tool: AITool, action: String, oneRun: Boolean = false): ToolResult {
        val runtime = com.ai.assistance.operit.api.chat.enhance.ToolExecutionManager.currentToolRuntimeContext()
        val chatId = runtime?.callerChatId
        // The calling turn's own inbox, whichever window (main or floating Orbit) runs it.
        val inbox = runtime?.turnInputInbox
        return runBlocking {
        var startedId: String? = null
        try {
            fun param(name: String) = tool.parameters.find { it.name == name }?.value
            val terminal = Terminal.getInstance(context)
            val yieldMs = param("yield_ms")?.toLongOrNull() ?: 10_000L
            require(yieldMs in 0..30_000L) { "yield_ms must be between 0 and 30000." }
            val id = if (action == "start") {
                val sessionId = requireNotNull(param("session_id")) { "session_id is required." }
                val command = requireNotNull(param("command")) { "command is required." }
                require(command.isNotBlank()) { "command must not be empty." }
                val timeoutMs = param("timeout_ms")?.toLongOrNull() ?: 1_800_000L
                require(timeoutMs >= 3_000L) { "timeout_ms must be at least 3000." }
                // The one run of a one-run session closes it when the run leaves nothing behind.
                val mark = if (oneRun && oneRunSessions.remove(sessionId)) terminal.sessionUseMark(sessionId) else null
                val onDone = mark?.let { m -> { runId: String -> closeWhenIdle(terminal, sessionId, m, runId) } }
                taskRegistry.start(chatId, sessionId, timeoutMs, onDone) { commandId ->
                    terminal.executeCommandFlow(sessionId, command, commandId)
                }.also { startedId = it }
            } else {
                // A chat only sees and stops the runs it started.
                param("run_id") ?: param("session_id")?.let { taskRegistry.latest(chatId, it) }
                    ?: error("No terminal task found. Pass the runId returned by terminal.")
            }
            val result = if (action == "cancel") taskRegistry.cancel(chatId, id) else taskRegistry.poll(
                chatId, id, yieldMs, inbox?.let { { it.awaitInput() } },
            )
            touch(result.sessionId)
            val session = terminal.terminalState.value.sessions.find { it.id == result.sessionId }
            val status = if (result.status == "running" && session != null &&
                synchronized(session.commandLifecycle) { session.commandQueue.any { it.id == result.runId } }
            ) "queued" else result.status
            // A finished command's output already holds what the screen showed; repeating it doubles the result.
            // Not when the screen shows a full-screen program: that picture never reaches the output.
            // Nor after a timeout or cancel: the run's last line (a prompt waiting for input) may be
            // only on the screen.
            val finished = status in setOf("completed", "failed") &&
                result.output.isNotBlank() && !result.screenFullscreen
            ToolResult(tool.name, true, TerminalTaskResultData(
                result.runId, result.sessionId, status, result.output,
                result.outputTruncated, result.terminationReason,
                outputMode = "head_tail_snapshot", timedOut = result.status == "timed_out",
                exitCode = result.exitCode, sessionExitCode = result.sessionExitCode,
                screen = result.screen.takeUnless { finished }
            ))
        } catch (e: CancellationException) {
            startedId?.let { withContext(NonCancellable) { taskRegistry.cancel(chatId, it) } }
            throw e
        } catch (e: Exception) {
            ToolResult(tool.name, false, StringResultData(""), e.message)
        }
        }
    }

    /**
     * 创建或获取一个终端会话。With [oneRun], always a new session for one background run: it does
     * not replace the terminal shown to the user, and the first run started in it closes it once
     * that run is over and idle.
     */
    fun createOrGetSession(tool: AITool, oneRun: Boolean = false): ToolResult {
        return runBlocking {
            try {
                val sessionName = tool.parameters.find { it.name == "session_name" }?.value
                if (sessionName.isNullOrBlank()) {
                    return@runBlocking ToolResult(
                        toolName = tool.name,
                        success = false,
                        result = StringResultData(""),
                        error = context.getString(R.string.terminal_error_missing_session_name)
                    )
                }

                val terminal = Terminal.getInstance(context)
                val chatId = com.ai.assistance.operit.api.chat.enhance.ToolExecutionManager
                    .currentToolRuntimeContext()?.callerChatId?.takeIf { it.isNotBlank() }
                // Only looking: never start a session, and in a chat only find one that chat created
                // (a session of the same name is not enough).
                val existingOnly = tool.parameters.find { it.name == "existing_only" }?.value?.trim() == "true"

                // 修正：直接检查 Terminal 单例中是否已存在同名会话，而不是依赖本地缓存
                // A quiet close that runs meanwhile either finished (look again) or now sees the use and leaves it.
                val existingSession = if (oneRun) null else terminal.terminalState.value.sessions.firstOrNull {
                    it.title == sessionName && it.automation && !it.spare && !it.commandLifecycle.closed &&
                        (!existingOnly || chatId == null || sessionOwners[it.id] == chatId) && takeForUse(it)
                }
                if (existingSession != null) {
                    return@runBlocking ToolResult(
                        toolName = tool.name,
                        success = true,
                        result = TerminalSessionCreationResultData(
                            sessionId = existingSession.id,
                            sessionName = sessionName,
                            isNewSession = false
                        )
                    )
                }

                if (existingOnly) {
                    return@runBlocking ToolResult(
                        toolName = tool.name,
                        success = false,
                        result = StringResultData(""),
                        error = context.getString(R.string.terminal_error_no_chat_session)
                    )
                }

                // 如果 Terminal 中不存在，则创建新会话
                val newSessionId = terminal.createSession(sessionName, automation = true, makeCurrent = !oneRun)
                // Sessions closed since (by a tool, the user or their process) leave no owner behind.
                // One lock keeps a concurrent creation's fresh owner out of an older snapshot's sweep.
                synchronized(sessionOwners) {
                    val openIds = terminal.terminalState.value.sessions
                        .filter { !it.commandLifecycle.closed }.mapTo(HashSet()) { it.id }
                    sessionOwners.keys.retainAll(openIds)
                    chatId?.let { sessionOwners[newSessionId] = it }
                }
                if (oneRun) oneRunSessions += newSessionId
                else if (chatId != null) watchQuiet(terminal, newSessionId)

                ToolResult(
                    toolName = tool.name,
                    success = true,
                    result = TerminalSessionCreationResultData(
                        sessionId = newSessionId,
                        sessionName = sessionName,
                        isNewSession = true
                    )
                )
            } catch (e: Exception) {
                // A start that gave up with its shell still running: remembered for the chat's Orbit to end.
                (e as? com.ai.assistance.operit.terminal.TerminalSessionCleanupPendingException)?.let { stuck ->
                    com.ai.assistance.operit.api.chat.enhance.ToolExecutionManager.currentToolRuntimeContext()
                        ?.callerChatId?.takeIf { it.isNotBlank() }?.let { stuckSessions[stuck.sessionId] = it }
                }
                AppLogger.e(TAG, "创建或获取终端会话时出错", e)
                ToolResult(
                    toolName = tool.name,
                    success = false,
                    result = StringResultData(""),
                    error = context.getString(R.string.terminal_error_create_session, e.message ?: "")
                )
            }
        }
    }

    /** 在指定的终端会话中执行命令 */
    fun executeCommandInSession(tool: AITool): ToolResult {
        return runBlocking {
            try {
                val command = tool.parameters.find { param -> param.name == "command" }?.value ?: ""
                val sessionId = tool.parameters.find { param -> param.name == "session_id" }?.value

                if (sessionId.isNullOrBlank()) {
                    return@runBlocking ToolResult(
                        toolName = tool.name,
                        success = false,
                        result = StringResultData(""),
                        error = context.getString(R.string.terminal_error_missing_session_id)
                    )
                }

                val timeout =
                        tool.parameters
                                .find { param -> param.name == "timeout_ms" }
                                ?.value
                                ?.toLongOrNull()
                                ?: 1800000L // 30 分钟

                val terminal = Terminal.getInstance(context)

                // 检查会话是否存在
                if (terminal.terminalState.value.sessions.none { it.id == sessionId }) {
                    forget(sessionId)
                    return@runBlocking ToolResult(
                        toolName = tool.name,
                        success = false,
                        result = StringResultData(""),
                        error = context.getString(R.string.terminal_error_session_not_exist, sessionId)
                    )
                }

                val outputFlow = terminal.executeCommandFlow(sessionId, command)
                touch(sessionId)

                if (outputFlow != null) {
                    val output = BoundedTerminalOutput()
                    var exitCode = 0
                    var hasCompleted = false
                    var didTimeout = false

                    try {
                        withTimeout(timeout) {
                            outputFlow.collect { event ->
                                output.append(event)
                                if (event.isCompleted) {
                                    exitCode = if (event.terminationReason == null) 0 else -1
                                    hasCompleted = true
                                }
                            }
                        }
                    } catch (e: TimeoutCancellationException) {
                        AppLogger.w(TAG, "Command execution timed out after ${timeout}ms")
                        hasCompleted = true
                        exitCode = -1
                        didTimeout = true
                    }

                    val fullOutput = output.preview()
                    touch(sessionId)
                    // Only the size: output can carry a password or key loaded into the terminal, and is masked later.
                    AppLogger.d(TAG, "Command output collected: ${fullOutput.length} chars, exitCode: $exitCode")
                    val errorMessage =
                            when {
                                didTimeout -> commandTimeoutMessage(terminal, sessionId, timeout)
                                exitCode != 0 -> context.getString(R.string.terminal_error_command_failed)
                                !hasCompleted -> context.getString(R.string.terminal_error_command_failed)
                                else -> null
                            }

                    ToolResult(
                            toolName = tool.name,
                            success = errorMessage == null,
                            result = TerminalCommandResultData(
                                    command = command,
                                    output = fullOutput,
                                    exitCode = exitCode,
                                    sessionId = sessionId,
                                    timedOut = didTimeout
                            ),
                            error = errorMessage
                    )
                } else {
                    ToolResult(
                        toolName = tool.name,
                        success = false,
                        result = StringResultData(""),
                        error = context.getString(R.string.terminal_error_command_failed)
                    )
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                AppLogger.e(TAG, "执行终端命令时出错", e)
                ToolResult(
                        toolName = tool.name,
                        success = false,
                        result = StringResultData(""),
                        error = context.getString(R.string.terminal_error_execute_command, e.message ?: "")
                )
            }
        }
    }

    /** 在指定的终端会话中执行命令并流式返回输出 */
    fun executeCommandInSessionResult(tool: AITool): Flow<ToolResult> =
        executeCommandInSessionStream(tool).filter { it.result !is TerminalStreamEventData }

    fun executeCommandInSessionStream(tool: AITool): Flow<ToolResult> = flow {
        try {
            val command = tool.parameters.find { param -> param.name == "command" }?.value ?: ""
            val sessionId = tool.parameters.find { param -> param.name == "session_id" }?.value

            if (sessionId.isNullOrBlank()) {
                emit(
                    ToolResult(
                        toolName = tool.name,
                        success = false,
                        result = StringResultData(""),
                        error = context.getString(R.string.terminal_error_missing_session_id)
                    )
                )
                return@flow
            }

            val timeout =
                tool.parameters
                    .find { param -> param.name == "timeout_ms" }
                    ?.value
                    ?.toLongOrNull()
                    ?: 1800000L

            val terminal = Terminal.getInstance(context)

            if (terminal.terminalState.value.sessions.none { it.id == sessionId }) {
                forget(sessionId)
                emit(
                    ToolResult(
                        toolName = tool.name,
                        success = false,
                        result = StringResultData(""),
                        error = context.getString(R.string.terminal_error_session_not_exist, sessionId)
                    )
                )
                return@flow
            }

            emit(
                ToolResult(
                    toolName = tool.name,
                    success = true,
                    result =
                        TerminalStreamEventData(
                            type = "start",
                            command = command,
                            sessionId = sessionId,
                            chunkIndex = 0,
                            receivedChars = 0
                        ),
                    error = ""
                )
            )

            val outputFlow = terminal.executeCommandFlow(sessionId, command)
            val output = BoundedTerminalOutput()
            var exitCode = 0
            var hasCompleted = false
            var didTimeout = false
            var chunkIndex = 0
            touch(sessionId)

            try {
                withTimeout(timeout) {
                    outputFlow.collect { event ->
                        output.append(event)
                        if (event.isCompleted) {
                            exitCode = if (event.terminationReason == null) 0 else -1
                            hasCompleted = true
                            return@collect
                        }

                        val chunk = event.outputChunk
                        if (chunk.isEmpty()) {
                            // A line that may be asking for input is not output yet: passed on as it
                            // was when this command's output paused there, not kept.
                            val prompt = event.inputPrompt
                            if (prompt != null) {
                                emit(
                                    ToolResult(
                                        toolName = tool.name,
                                        success = true,
                                        result = TerminalStreamEventData(
                                            type = "prompt",
                                            command = command,
                                            sessionId = sessionId,
                                            chunk = prompt,
                                            chunkIndex = chunkIndex,
                                            receivedChars = output.total.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
                                        ),
                                        error = ""
                                    )
                                )
                                chunkIndex += 1
                            }
                            return@collect
                        }

                        emit(
                            ToolResult(
                                toolName = tool.name,
                                success = true,
                                result =
                                    TerminalStreamEventData(
                                        type = "chunk",
                                        command = command,
                                        sessionId = sessionId,
                                        chunk = chunk,
                                        chunkIndex = chunkIndex,
                                        receivedChars = output.total.coerceAtMost(Int.MAX_VALUE.toLong()).toInt()
                                    ),
                                error = ""
                            )
                        )
                        chunkIndex += 1
                    }
                }
            } catch (e: TimeoutCancellationException) {
                AppLogger.w(TAG, "Command execution timed out after ${timeout}ms")
                hasCompleted = true
                exitCode = -1
                didTimeout = true
            }

            val fullOutput = output.preview()
            touch(sessionId)
            val errorMessage =
                when {
                    didTimeout -> commandTimeoutMessage(terminal, sessionId, timeout)
                    exitCode != 0 -> context.getString(R.string.terminal_error_command_failed)
                    !hasCompleted -> context.getString(R.string.terminal_error_command_failed)
                    else -> null
                }

            emit(
                ToolResult(
                    toolName = tool.name,
                    success = errorMessage == null,
                    result =
                        TerminalCommandResultData(
                            command = command,
                            output = fullOutput,
                            exitCode = exitCode,
                            sessionId = sessionId,
                            timedOut = didTimeout
                        ),
                    error = errorMessage
                )
            )
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            AppLogger.e(TAG, "流式执行终端命令时出错", e)
            emit(
                ToolResult(
                    toolName = tool.name,
                    success = false,
                    result = StringResultData(""),
                    error = context.getString(R.string.terminal_error_execute_command, e.message ?: "")
                )
            )
        }
    }

    /** 在隐藏终端执行器中执行命令 */
    fun executeHiddenCommand(tool: AITool): ToolResult {
        return runBlocking {
            try {
                val command = tool.parameters.find { it.name == "command" }?.value ?: ""
                if (command.isBlank()) {
                    return@runBlocking ToolResult(
                        toolName = tool.name,
                        success = false,
                        result = StringResultData(""),
                        error = context.getString(R.string.terminal_error_missing_command)
                    )
                }

                val executorKey =
                    tool.parameters
                        .find { it.name == "executor_key" }
                        ?.value
                        ?.trim()
                        ?.ifEmpty { "default" }
                        ?: "default"
                val timeoutMs =
                    tool.parameters
                        .find { it.name == "timeout_ms" }
                        ?.value
                        ?.toLongOrNull()
                        ?: 120000L

                val terminal = Terminal.getInstance(context)
                val hiddenResult =
                    terminal.executeHiddenCommand(
                        command = command,
                        executorKey = executorKey,
                        timeoutMs = timeoutMs
                    )
                val output = extractHiddenExecOutput(hiddenResult)
                val didTimeout = hiddenResult.state == HiddenExecResult.State.TIMEOUT
                val errorMessage =
                    when {
                        didTimeout -> null
                        !hiddenResult.isOk ->
                            context.getString(
                                R.string.terminal_error_execute_hidden_command,
                                buildHiddenExecFailureDetail(hiddenResult)
                            )
                        else -> null
                    }

                ToolResult(
                    toolName = tool.name,
                    success = errorMessage == null,
                    result =
                        HiddenTerminalCommandResultData(
                            command = command,
                            output = output,
                            exitCode = hiddenResult.exitCode,
                            executorKey = executorKey,
                            timedOut = didTimeout
                        ),
                    error = errorMessage
                )
            } catch (e: Exception) {
                AppLogger.e(TAG, "执行隐藏终端命令时出错", e)
                ToolResult(
                    toolName = tool.name,
                    success = false,
                    result = StringResultData(""),
                    error =
                        context.getString(
                            R.string.terminal_error_execute_hidden_command,
                            e.message ?: ""
                        )
                )
            }
        }
    }

    /** 向指定的终端会话写入输入 */
    fun inputInSession(tool: AITool): ToolResult {
        return runBlocking {
            val sessionId = tool.parameters.find { it.name == "session_id" }?.value
            try {
                if (sessionId.isNullOrBlank()) {
                    return@runBlocking ToolResult(
                        toolName = tool.name,
                        success = false,
                        result = StringResultData(""),
                        error = context.getString(R.string.terminal_error_missing_session_id)
                    )
                }

                val inputParam = tool.parameters.find { it.name == "input" }
                val hasInput = inputParam != null
                val input = inputParam?.value ?: ""
                val control = normalizeControl(tool.parameters.find { it.name == "control" }?.value)

                if (!hasInput && control == null) {
                    return@runBlocking ToolResult(
                        toolName = tool.name,
                        success = false,
                        result = StringResultData(""),
                        error = context.getString(R.string.terminal_error_missing_input_or_control)
                    )
                }

                val terminal = Terminal.getInstance(context)

                // 检查会话是否存在
                if (terminal.terminalState.value.sessions.none { it.id == sessionId }) {
                    forget(sessionId)
                    return@runBlocking ToolResult(
                        toolName = tool.name,
                        success = false,
                        result = StringResultData(""),
                        error = context.getString(R.string.terminal_error_session_not_exist, sessionId)
                    )
                }

                val acceptedChars = applyTerminalInput(
                    terminal = terminal,
                    sessionId = sessionId,
                    hasInput = hasInput,
                    input = input,
                    control = control
                )

                ToolResult(
                    toolName = tool.name,
                    success = true,
                    result = StringResultData(
                        context.getString(
                            R.string.terminal_input_sent,
                            sessionId,
                            acceptedChars
                        )
                    )
                )
            } catch (e: IllegalArgumentException) {
                ToolResult(
                    toolName = tool.name,
                    success = false,
                    result = StringResultData(""),
                    error = e.message ?: context.getString(R.string.terminal_error_input)
                )
            } catch (e: Exception) {
                AppLogger.e(TAG, "向终端会话写入输入时出错", e)
                ToolResult(
                    toolName = tool.name,
                    success = false,
                    result = StringResultData(""),
                    error = context.getString(R.string.terminal_error_input_with_reason, e.message ?: "")
                )
            }
        }
    }

    /** 关闭一个终端会话 */
    fun closeSession(tool: AITool): ToolResult {
        return runBlocking {
            val sessionId = tool.parameters.find { it.name == "session_id" }?.value
            try {
                if (sessionId.isNullOrBlank()) {
                    return@runBlocking ToolResult(
                        toolName = tool.name,
                        success = false,
                        result = StringResultData(""),
                        error = context.getString(R.string.terminal_error_missing_session_id)
                    )
                }

                val terminal = Terminal.getInstance(context)
                terminal.closeSession(sessionId)

                forget(sessionId)

                ToolResult(
                    toolName = tool.name,
                    success = true,
                    result = TerminalSessionCloseResultData(
                        sessionId = sessionId,
                        success = true,
                        message = context.getString(R.string.terminal_session_closed, sessionId)
                    )
                )
            } catch (e: Exception) {
                AppLogger.e(TAG, "关闭终端会话时出错", e)
                ToolResult(
                    toolName = tool.name,
                    success = false,
                    result = StringResultData(""),
                    error = context.getString(R.string.terminal_error_close_session, sessionId, e.message ?: "")
                )
            }
        }
    }

    /** 获取终端会话当前屏幕内容（不包含历史滚动缓冲） */
    fun getSessionScreen(tool: AITool): ToolResult {
        return runBlocking {
            val sessionId = tool.parameters.find { it.name == "session_id" }?.value
            try {
                if (sessionId.isNullOrBlank()) {
                    return@runBlocking ToolResult(
                        toolName = tool.name,
                        success = false,
                        result = StringResultData(""),
                        error = context.getString(R.string.terminal_error_missing_session_id)
                    )
                }

                val terminal = Terminal.getInstance(context)
                val session = terminal.terminalState.value.sessions.find { it.id == sessionId }?.takeIf(::takeForUse)
                if (session == null) {
                    forget(sessionId)
                    return@runBlocking ToolResult(
                        toolName = tool.name,
                        success = false,
                        result = StringResultData(""),
                        error = context.getString(R.string.terminal_error_session_not_exist, sessionId)
                    )
                }

                val screen = session.ansiParser.getScreenContent()
                val content = renderSingleScreen(screen)
                val rows = screen.size
                val cols = if (rows > 0) screen[0].size else 0

                ToolResult(
                    toolName = tool.name,
                    success = true,
                    result = TerminalSessionScreenResultData(
                        sessionId = sessionId,
                        rows = rows,
                        cols = cols,
                        content = content
                    )
                )
            } catch (e: Exception) {
                AppLogger.e(TAG, "获取终端会话屏幕内容时出错", e)
                ToolResult(
                    toolName = tool.name,
                    success = false,
                    result = StringResultData(""),
                    error = context.getString(R.string.terminal_error_get_screen, e.message ?: "")
                )
            }
        }
    }

    private fun renderSingleScreen(screen: Array<Array<TerminalChar>>): String {
        val lines = screen.map { row ->
            buildString {
                row.forEach { cell -> append(cell.char) }
            }.trimEnd()
        }.toMutableList()

        while (lines.isNotEmpty() && lines.last().isEmpty()) {
            lines.removeAt(lines.lastIndex)
        }

        return lines.joinToString("\n")
    }

    private fun commandTimeoutMessage(terminal: Terminal, sessionId: String, timeoutMs: Long): String {
        val sessionExists = terminal.terminalState.value.sessions.any {
            it.id == sessionId && !it.commandLifecycle.closed
        }
        return context.getString(
            if (sessionExists) R.string.terminal_error_timeout_session_retained
            else R.string.terminal_error_timeout_session_closed,
            timeoutMs
        )
    }

    private fun extractHiddenExecOutput(result: HiddenExecResult): String {
        return result.output.ifBlank { result.rawOutputPreview }
    }

    private fun buildHiddenExecFailureDetail(result: HiddenExecResult): String {
        val summary =
            buildString {
                append("state=")
                append(result.state.name)
                val error = result.error.trim()
                if (error.isNotEmpty()) {
                    append(", error=")
                    append(error)
                }
            }
        val preview = result.rawOutputPreview.trim()
        return if (preview.isNotEmpty()) {
            "$summary\n$preview"
        } else {
            summary
        }
    }

    private fun normalizeControl(rawControl: String?): String? {
        val value = rawControl?.trim()?.lowercase()
        if (value.isNullOrEmpty()) return null
        return when (value) {
            "return" -> "enter"
            "escape" -> "esc"
            "arrowup" -> "up"
            "arrowdown" -> "down"
            "arrowleft" -> "left"
            "arrowright" -> "right"
            "pgup", "page_up" -> "pageup"
            "pgdn", "page_down" -> "pagedown"
            "del" -> "delete"
            else -> value
        }
    }

    private fun applyTerminalInput(
        terminal: Terminal,
        sessionId: String,
        hasInput: Boolean,
        input: String,
        control: String?
    ): Int {
        if (control == null) {
            if (hasInput && input.isNotEmpty()) {
                terminal.sendInput(sessionId, input)
            }
            return if (hasInput) input.length else 0
        }

        if (isModifierControl(control)) {
            return applyModifierControl(terminal, sessionId, control, hasInput, input)
        }

        val controlSequence = controlToSequence(control)
            ?: throw IllegalArgumentException(context.getString(R.string.terminal_error_unsupported_control, control))

        if (hasInput && input.isNotEmpty()) {
            terminal.sendInput(sessionId, input)
        }
        terminal.sendInput(sessionId, controlSequence)
        return (if (hasInput) input.length else 0) + controlSequence.length
    }

    private fun isModifierControl(control: String): Boolean {
        return control == "ctrl" || control == "control" || control == "alt" || control == "shift" || control == "meta" || control == "cmd"
    }

    private fun applyModifierControl(
        terminal: Terminal,
        sessionId: String,
        control: String,
        hasInput: Boolean,
        input: String
    ): Int {
        if (!hasInput) {
            throw IllegalArgumentException(context.getString(R.string.terminal_error_control_requires_input, control))
        }

        return when (control) {
            "ctrl", "control" -> applyCtrlCombination(terminal, sessionId, input)
            "alt", "meta", "cmd" -> {
                val payload = "\u001b$input"
                terminal.sendInput(sessionId, payload)
                payload.length
            }
            "shift" -> {
                val payload = input.uppercase()
                terminal.sendInput(sessionId, payload)
                payload.length
            }
            else -> throw IllegalArgumentException(context.getString(R.string.terminal_error_unsupported_control, control))
        }
    }

    private fun applyCtrlCombination(terminal: Terminal, sessionId: String, input: String): Int {
        if (input.length != 1) {
            throw IllegalArgumentException(context.getString(R.string.terminal_error_ctrl_input_single_char))
        }

        val value = input[0]
        if (value.equals('c', ignoreCase = true)) {
            terminal.sendInterruptSignal(sessionId)
            return 1
        }

        val code =
            when (val upper = value.uppercaseChar()) {
                in 'A'..'Z' -> upper.code - 'A'.code + 1
                '@' -> 0
                '[' -> 27
                '\\' -> 28
                ']' -> 29
                '^' -> 30
                '_' -> 31
                '?' -> 127
                else ->
                    throw IllegalArgumentException(
                        context.getString(
                            R.string.terminal_error_ctrl_input_unsupported,
                            input
                        )
                    )
            }

        terminal.sendInput(sessionId, code.toChar().toString())
        return 1
    }

    private fun controlToSequence(control: String): String? {
        return when (control) {
            "enter" -> "\r"
            "tab" -> "\t"
            "esc" -> "\u001b"
            "up" -> "\u001b[A"
            "down" -> "\u001b[B"
            "left" -> "\u001b[D"
            "right" -> "\u001b[C"
            "home" -> "\u001b[H"
            "end" -> "\u001b[F"
            "pageup" -> "\u001b[5~"
            "pagedown" -> "\u001b[6~"
            "backspace" -> "\u007f"
            "delete" -> "\u001b[3~"
            else -> null
        }
    }
}

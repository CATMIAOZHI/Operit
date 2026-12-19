package com.ai.assistance.operit.core.tools.system

import com.ai.assistance.operit.terminal.CommandExecutionEvent
import com.ai.assistance.operit.terminal.BoundedTerminalOutput
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.collect
import java.util.UUID

/**
 * Owns command collectors independently of any individual start/poll request. Each run belongs to
 * the chat that started it ([start]'s owner, null without one): only that chat can poll or cancel it,
 * like a shell task.
 */
internal class TerminalTaskRegistry(
    private val scope: CoroutineScope,
    private val capacity: Int = 32,
    private val outputLimit: Int = 64_000,
) {
    internal data class Snapshot(
        val runId: String,
        val sessionId: String,
        val status: String,
        val output: String,
        val outputTruncated: Boolean,
        val terminationReason: String?,
        val exitCode: Int?,
        val sessionExitCode: Int?,
        val screen: String?,
        /** [screen] shows a full-screen program; its content never reached [output]. */
        val screenFullscreen: Boolean = false,
    )

    private class Run(val id: String, val sessionId: String, val owner: String?, outputLimit: Int) {
        val done = CompletableDeferred<Unit>()
        lateinit var job: Job
        var status = "running"
        val output = BoundedTerminalOutput(outputLimit)
        var truncated = false
        var reason: String? = null
        var exitCode: Int? = null
        var sessionExitCode: Int? = null
        var screen: String? = null
        var screenFullscreen = false
    }

    private val runs = linkedMapOf<String, Run>()

    /** For the memory samples: runs still going, and the output characters all kept runs hold. */
    @Synchronized
    fun stats(): Pair<Int, Long> =
        runs.values.count { !it.done.isCompleted } to runs.values.sumOf { it.output.length.toLong() + (it.screen?.length ?: 0) }

    /** Runs the chat [owner] started that are still going, other than [except]; none without a chat. */
    @Synchronized
    fun stillRunning(owner: String?, except: String): List<String> =
        if (owner.isNullOrBlank()) emptyList()
        else runs.values.filter { it.owner == owner && it.id != except && !it.done.isCompleted }.map { it.id }

    @Synchronized
    fun start(
        owner: String?,
        sessionId: String,
        timeoutMs: Long,
        /** Called with the run's id (its command's id) once it is over (done, failed, timed out or cancelled); must not block. */
        onDone: ((String) -> Unit)? = null,
        collect: (String) -> Flow<CommandExecutionEvent>,
    ): String {
        while (runs.size >= capacity) {
            val expired = runs.entries.firstOrNull { it.value.done.isCompleted }
                ?: error("Too many active terminal tasks; wait for or cancel an existing task.")
            runs.remove(expired.key)
        }
        val id = UUID.randomUUID().toString()
        val run = Run(id, sessionId, owner, outputLimit)
        runs[id] = run
        run.job = scope.launch(start = CoroutineStart.LAZY) {
            try {
                withTimeout(timeoutMs) {
                    collect(id).collect { event ->
                        synchronized(this@TerminalTaskRegistry) {
                            if (event.outputChunk.isNotEmpty()) {
                                run.output.append(event, separator = "\n")
                                run.truncated = run.truncated || run.output.omitted > 0
                            }
                            run.truncated = run.truncated || event.outputCut || event.screenCut
                            event.screen?.let {
                                run.screen = it.takeLast(12_000)
                                run.screenFullscreen = event.screenFullscreen
                            }
                            // The final screen was left out: an earlier one is no longer the last.
                            if (event.screenCut) {
                                run.screen = null
                                run.screenFullscreen = false
                            }
                            if (event.isCompleted) {
                                run.exitCode = event.exitCode
                                run.sessionExitCode = event.sessionExitCode
                                run.reason = event.terminationReason
                                run.status = when (event.terminationReason) {
                                    null -> "completed"
                                    "cancelled" -> "cancelled"
                                    else -> "failed"
                                }
                            }
                        }
                    }
                }
                synchronized(this@TerminalTaskRegistry) {
                    if (run.status == "running") {
                        run.status = "failed"
                        run.reason = "missing_completion"
                    }
                }
            } catch (e: TimeoutCancellationException) {
                finish(run, "timed_out", "execution_timeout")
            } catch (e: CancellationException) {
                finish(run, "cancelled", "cancelled")
            } catch (e: Exception) {
                finish(run, "failed", e.message ?: e.javaClass.simpleName)
            } finally {
                run.done.complete(Unit)
            }
        }
        run.job.invokeOnCompletion { cause ->
            synchronized(this) {
                if (!run.done.isCompleted) {
                    if (run.status == "running" || run.status == "cancelling") {
                        run.status = if (cause is CancellationException) "cancelled" else "failed"
                        run.reason = cause?.message ?: "missing_completion"
                    }
                    run.done.complete(Unit)
                }
            }
            onDone?.let { runCatching { it(id) } }
        }
        run.job.start()
        return id
    }

    @Synchronized private fun finish(run: Run, status: String, reason: String) {
        run.status = status
        run.reason = reason
    }

    @Synchronized private fun get(owner: String?, id: String): Run =
        runs[id]?.takeIf { it.owner == owner }
            ?: error("Terminal task not found or expired; do not rerun the command automatically.")

    /** The newest run [owner] started in [sessionId]. */
    @Synchronized fun latest(owner: String?, sessionId: String): String? =
        runs.values.lastOrNull { it.sessionId == sessionId && it.owner == owner }?.id

    suspend fun poll(owner: String?, id: String, yieldMs: Long, awaitInput: (suspend () -> Unit)? = null): Snapshot {
        val run = get(owner, id)
        if (yieldMs > 0) withTimeoutOrNull(yieldMs.coerceAtMost(30_000L)) {
            if (awaitInput == null) run.done.await()
            else coroutineScope {
                val input = async { awaitInput() }
                try {
                    kotlinx.coroutines.selects.select<Unit> {
                        run.done.onAwait { }
                        input.onAwait { }
                    }
                } finally { input.cancelAndJoin() }
            }
        }
        return synchronized(this) {
            Snapshot(run.id, run.sessionId, run.status, run.output.preview(12_000),
                run.truncated || run.output.length > 12_000, run.reason,
                run.exitCode, run.sessionExitCode, run.screen, run.screenFullscreen)
        }
    }

    suspend fun cancel(owner: String?, id: String): Snapshot {
        val run = get(owner, id)
        synchronized(this) { if (!run.done.isCompleted) run.status = "cancelling" }
        // executeCommandFlow's finally cancels precisely this command, including queued work.
        run.job.cancel()
        withTimeoutOrNull(10_000L) { run.done.await() }
        return poll(owner, id, 0)
    }

    /** Cancels every run still going that a chat [owned] started; true once all of them ended. */
    suspend fun cancelOwned(owned: (String) -> Boolean): Boolean {
        val going = synchronized(this) {
            runs.values.filter { run -> run.owner?.let(owned) == true && !run.done.isCompleted }.onEach {
                if (it.status == "running") it.status = "cancelling"
            }
        }
        going.forEach { it.job.cancel() }
        return withTimeoutOrNull(10_000L) { going.forEach { it.done.await() } } != null
    }
}

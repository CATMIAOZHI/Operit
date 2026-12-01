package com.ai.assistance.operit.util

import android.content.Context
import android.os.Debug
import android.os.Process
import android.os.SystemClock
import com.ai.assistance.operit.BuildConfig
import java.io.File
import java.util.concurrent.atomic.AtomicInteger
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

/** Automatic metadata-only diagnostics. No forced GC, heap dumps, prompts or account identifiers. */
internal object MemoryDiagnostics {
    private var started = false
    private var store: MemoryDiagnosticStore? = null
    private val trimLevel = AtomicInteger(-1)

    @Synchronized
    private fun store(context: Context): MemoryDiagnosticStore =
        store ?: MemoryDiagnosticStore(File(context.noBackupFilesDir, "memory-diagnostics"))
            .also { store = it }

    @Synchronized
    fun start(context: Context) {
        if (started) return
        val target = try { store(context) } catch (_: Exception) { return }
        started = true
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            val policy = MemoryDiagnosticPolicy()
            val history = ArrayDeque<String>()
            while (isActive) {
                try {
                    val runtime = Runtime.getRuntime()
                    val elapsed = SystemClock.elapsedRealtime()
                    val used = runtime.totalMemory() - runtime.freeMemory()
                    val max = runtime.maxMemory()
                    val counters = MemoryDiagnosticMetrics.sample()
                    val terminal = terminalCounters()
                    val trim = trimLevel.getAndSet(-1)
                    val line = "wall_ms=${System.currentTimeMillis()} elapsed_ms=$elapsed " +
                        "pid=${Process.myPid()} version=${BuildConfig.VERSION_NAME} " +
                        "heap_used_bytes=$used heap_max_bytes=$max " +
                        "native_allocated_bytes=${Debug.getNativeHeapAllocatedSize()} trim_level=$trim " +
                        "streams=${counters.streams} replay_events=${counters.replayEvents} " +
                        "max_backlog_events=${counters.maxBacklog} subscribers=${counters.subscribers} " +
                        "display_buffers=${counters.displayBuffers} display_chars=${counters.displayChars} " +
                        "chat_services=${com.ai.assistance.operit.api.chat.EnhancedAIService.chatInstanceCount()} " +
                        "image_pool_chars=${ImagePoolManager.memoryChars()} " +
                        "terminal_sessions=${terminal.sessions} terminal_running_tasks=${terminal.runningTasks} " +
                        "terminal_session_chars=${terminal.sessionChars} terminal_task_chars=${terminal.taskChars} " +
                        "metrics_scope=latest_512_live_sources"
                    history.addLast(line)
                    if (history.size > 20) history.removeFirst()
                    target.append(line)
                    val reason = policy.observe(MemoryDiagnosticPolicy.Point(elapsed, used, max))
                    if (reason != null) {
                        target.append("incident=$reason\n${history.joinToString("\n")}\nend_incident", true)
                    }
                } catch (_: Exception) {
                    // Diagnostic I/O is best effort; never feed an overloaded main logger queue.
                } catch (_: OutOfMemoryError) {
                    // The pre-OOM samples are already on disk. Stop rather than allocate a report.
                    break
                }
                delay(15_000)
            }
        }
    }

    fun onTrimMemory(level: Int) { trimLevel.set(level) }

    private class TerminalCounters(val sessions: Int, val runningTasks: Int, val sessionChars: Long, val taskChars: Long)

    /**
     * Open terminal sessions with the output text each one still holds (its current command's pages
     * and buffers), and the terminal runs still going with the output kept for all runs. -1 when it
     * could not be read. Never starts the terminal.
     */
    private fun terminalCounters(): TerminalCounters {
        val (running, taskChars) = try {
            com.ai.assistance.operit.core.tools.defaultTool.standard.StandardTerminalCommandExecutor.taskStats()
        } catch (_: Exception) {
            -1 to -1L
        }
        // The terminal's own manager: the terminal screen and service start it without the app's wrapper.
        val (sessions, sessionChars) = try {
            com.ai.assistance.operit.terminal.TerminalManager.peek()?.outputStats() ?: (0 to 0L)
        } catch (_: Exception) {
            -1 to -1L
        }
        return TerminalCounters(sessions, running, sessionChars, taskChars)
    }
    fun hasRecords(context: Context): Boolean = store(context).hasRecords()
    fun exportTo(context: Context, zip: ZipOutputStream) = store(context).exportTo(zip)
}

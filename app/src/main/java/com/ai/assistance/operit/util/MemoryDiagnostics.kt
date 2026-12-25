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

/**
 * Automatic metadata-only diagnostics: no forced GC, prompts or account identifiers. The one
 * exception is [HeapSnapshot]: with Orbit's developer mode on, a nearly full heap is dumped once.
 */
internal object MemoryDiagnostics {
    private var started = false
    private var store: MemoryDiagnosticStore? = null
    private val trimLevel = AtomicInteger(-1)

    @Synchronized
    private fun store(context: Context): MemoryDiagnosticStore =
        store ?: MemoryDiagnosticStore(File(context.noBackupFilesDir, "memory-diagnostics"))
            .also { store = it }

    @Synchronized
    fun start(context: Context, mainProcess: Boolean) {
        if (started) return
        val target = try { store(context) } catch (_: Exception) { return }
        started = true
        val appContext = context.applicationContext
        CoroutineScope(SupervisorJob() + Dispatchers.IO).launch {
            // Snapshots are written and removed by the main process only (the crash page reads them).
            if (mainProcess) quietly { HeapSnapshot.cleanUp(appContext) }
            val policy = MemoryDiagnosticPolicy()
            val history = ArrayDeque<String>()
            var samples = 0L
            var imagesReleased = false
            while (isActive) {
                try {
                    // A snapshot past its week is removed even while the app runs on for days.
                    if (mainProcess && ++samples % SAMPLES_PER_HOUR == 0L) quietly { HeapSnapshot.cleanUp(appContext) }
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
                    // A log that cannot be written (disk full) does not stop the checks below.
                    quietly { target.append(line) }
                    // The system never tells an app that its own heap is nearly full. Once per rise, so
                    // images in use are not read back from disk every few seconds; near the end, always.
                    if (mainProcess && max > 0) {
                        val ratio = used.toDouble() / max
                        if (ratio >= 0.92 || (ratio >= 0.80 && !imagesReleased)) {
                            ImagePoolManager.releaseMemory()
                            imagesReleased = true
                        } else if (ratio < 0.65) {
                            imagesReleased = false
                        }
                    }
                    val reason = policy.observe(MemoryDiagnosticPolicy.Point(elapsed, used, max))
                    if (reason != null) {
                        quietly { target.append("incident=$reason\n${history.joinToString("\n")}\nend_incident", true) }
                        if (mainProcess && reason == "critical_heap" && developerMode(appContext)) {
                            HeapSnapshot.captureOnce(appContext, used, max)?.let { note -> quietly { target.append(note, true) } }
                        }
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

    private const val SAMPLES_PER_HOUR = 240L

    /** A write that fails (disk full) is skipped; running out of memory still stops the loop above. */
    private inline fun quietly(block: () -> Unit) {
        try {
            block()
        } catch (_: Exception) {
        }
    }

    /** Read from the settings themselves: right after start the kept copy may not be filled yet. */
    private suspend fun developerMode(context: Context): Boolean = try {
        com.ai.assistance.operit.data.preferences.OrbitPreferences.getInstance(context).developerModeNow()
    } catch (e: kotlinx.coroutines.CancellationException) {
        throw e
    } catch (_: Exception) {
        false
    }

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

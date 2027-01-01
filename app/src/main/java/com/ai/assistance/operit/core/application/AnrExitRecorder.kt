package com.ai.assistance.operit.core.application

import android.app.ActivityManager
import android.app.ApplicationExitInfo
import android.content.Context
import android.os.Build
import androidx.annotation.RequiresApi
import com.ai.assistance.operit.util.LogcatExportHelper
import com.ai.assistance.operit.util.AppLogger
import java.io.Writer

/**
 * A run the system ended as not responding (ANR) leaves no crash mark, and the next start begins a
 * new log. The system keeps a record of it, with the main thread's stack: this keeps that record and
 * stack among the saved crash logs, with the run's own log when that run is the one just before this
 * start, so later log exports carry them (Android 11 and up).
 */
internal object AnrExitRecorder {
    private const val TAG = "AnrExitRecorder"
    private const val PREFS = "anr_exit_recorder"
    /** The newest ANR recorded, by the system's time of it; older ones are never recorded again. */
    private const val KEY_LAST = "last_recorded_exit"
    private const val MAX_EXITS = 16
    /** The stacks are cut at this many characters; a dump of every thread can be far longer. */
    private const val MAX_TRACE_CHARS = 2_000_000
    private const val KEEP_MS = 7L * 24 * 60 * 60 * 1000
    /** In the background: long enough for the log's thread to get through a busy start. */
    private const val FLUSH_WAIT_MS = 30_000L

    /**
     * Off the main thread, once per main-process start, after the start's log reset was asked for.
     * [logOfRunBefore] is false when that reset was skipped (a crash's first start keeps its log as
     * it is): the log of the run before is not at hand then.
     */
    fun record(context: Context, logOfRunBefore: Boolean) {
        val previousLog = AppLogger.previousRunLogFile()
        // Whether the reset is known done: only then is the file there the run before's, and only
        // then may it be deleted (a reset still to come would put that run's log there after).
        var resetDone = !logOfRunBefore
        try {
            if (Build.VERSION.SDK_INT < Build.VERSION_CODES.R) return
            // The reset moves the log of the run before aside on the log's own thread, queued before
            // this; the queue written out up to now includes it.
            if (logOfRunBefore) resetDone = AppLogger.flushFileLogsWithResult(FLUSH_WAIT_MS).let { it.pendingRecords == 0L && !it.interrupted } &&
                AppLogger.previousRunLogHandedOver
            val manager = context.getSystemService(ActivityManager::class.java) ?: return
            val prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE)
            val last = prefs.getLong(KEY_LAST, 0L)
            val oldest = System.currentTimeMillis() - KEEP_MS
            // This app's own exits, newest first; a browser's helper processes have their own names.
            val main = manager.getHistoricalProcessExitReasons(context.packageName, 0, MAX_EXITS)
                .filter { it.processName == context.packageName }
            val anrs = main.filter { it.reason == ApplicationExitInfo.REASON_ANR && it.timestamp > maxOf(last, oldest) }
                .sortedBy { it.timestamp }
            // The run just before this start is the app's newest exit; its log, when that run ended
            // in an ANR, is kept under the ANR's id first, so a report that fails below leaves it kept.
            val newest = main.firstOrNull()?.takeIf { newest -> anrs.any { it === newest } }
            if (newest != null && logOfRunBefore && resetDone && previousLog != null && previousLog.isFile &&
                previousLog.length() > 0 && !LogcatExportHelper.crashedLog(context, idOf(newest)).isFile) {
                runCatching { LogcatExportHelper.keepLogForReport(context, idOf(newest), previousLog) }
                    .onFailure { AppLogger.w(TAG, "Could not keep the log of the ANR of ${newest.timestamp}", it) }
            }
            var recordedUpTo = last
            for (exit in anrs) {
                // The same id each time: a start that dies halfway is finished by the next one.
                val id = idOf(exit)
                val done = runCatching {
                    if (!LogcatExportHelper.hasReport(context, id)) {
                        val logKept = LogcatExportHelper.crashedLog(context, id).isFile
                        LogcatExportHelper.saveReport(context, id) { writeReport(it, exit, logKept) }
                    }
                }.onFailure { AppLogger.w(TAG, "Could not record the ANR of ${exit.timestamp}", it) }.isSuccess
                // Remembered only once saved, in order: one that failed is tried again at the next start.
                if (!done) break
                recordedUpTo = exit.timestamp
            }
            if (recordedUpTo > last) prefs.edit().putLong(KEY_LAST, recordedUpTo).apply()
        } catch (e: Exception) {
            AppLogger.w(TAG, "Could not check for an ANR in the runs before", e)
        } finally {
            // Kept only for its own ANR, and then moved: anything left is not needed. Left alone when
            // the reset is not known done; the next start's reset replaces it.
            if (resetDone) runCatching { previousLog?.takeIf { it.exists() }?.delete() }
        }
    }

    @RequiresApi(Build.VERSION_CODES.R)
    private fun idOf(exit: ApplicationExitInfo) = "${exit.timestamp}_${exit.pid}"

    @RequiresApi(Build.VERSION_CODES.R)
    private fun writeReport(out: Writer, exit: ApplicationExitInfo, logKept: Boolean) {
        out.write("Orbit was stopped by the system as not responding (ANR).\n")
        out.write("time=" + java.text.SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", java.util.Locale.US)
            .format(java.util.Date(exit.timestamp)) + "\n")
        out.write("pid=${exit.pid} importance=${exit.importance} pss=${exit.pss}KB rss=${exit.rss}KB\n")
        out.write("description=${exit.description.orEmpty()}\n")
        out.write(
            if (logKept) "log=kept: the app log of the run before the next start (the app's processes share it, so lines of another of its processes may be in it)\n"
            else "log=not kept (only the run just before a start has its log at hand)\n"
        )
        out.write("\n--- main thread and other stacks (from the system) ---\n")
        val trace = runCatching { exit.traceInputStream }.getOrNull()
        if (trace == null) {
            out.write("(the system kept no stack for this ANR)\n")
            return
        }
        trace.bufferedReader().use { reader ->
            // Copied in pieces: a whole dump is never held in memory at once.
            val buffer = CharArray(8192)
            var total = 0
            while (total < MAX_TRACE_CHARS) {
                val n = reader.read(buffer, 0, minOf(buffer.size, MAX_TRACE_CHARS - total))
                if (n < 0) break
                out.write(buffer, 0, n)
                total += n
            }
            if (total >= MAX_TRACE_CHARS) out.write("\n(cut at $MAX_TRACE_CHARS characters)\n")
        }
    }
}

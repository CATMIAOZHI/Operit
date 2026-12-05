package com.ai.assistance.operit.ui.features.toolbox.screens.logcat

import android.content.ContentValues
import android.content.Context
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import com.ai.assistance.operit.R
import com.ai.assistance.operit.util.AppLogger
import com.ai.assistance.operit.util.LogFlushResult
import com.ai.assistance.operit.util.MemoryDiagnostics
import java.io.BufferedOutputStream
import java.io.BufferedWriter
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream
import java.io.OutputStreamWriter
import java.io.Writer
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

data class LogcatExportResult(
    val message: String,
    val success: Boolean,
    /** The saved file, ready to share; null when nothing was saved. */
    val uri: android.net.Uri? = null,
    val fileName: String? = null,
    /** False when some of the newest records may not have reached the file; [message] says why. */
    val complete: Boolean = true,
    /** How many saved crash logs went along, and a line saying so ([message] has it too); null for none. */
    val crashLogsNote: String? = null,
)

object LogcatExportHelper {

    private const val CRASH_LOG_DIR = "crash_logs"
    private const val CRASH_LOG_KEEP_MS = 7L * 24 * 60 * 60 * 1000
    private const val CRASH_LOG_MAX_FILES = 10
    /** All kept crash logs together stay under this; the oldest go first. */
    private const val CRASH_LOG_MAX_BYTES = 64L * 1024 * 1024
    private const val CRASH_LOG_PREFIX = "orbit_crash_"
    /** The crashed run's raw log, moved aside the moment it crashed, until its zip is written. */
    private const val CRASHED_LOG_PREFIX = "crashed_"
    /** A crash's zip holds at most this much of the end of its log, so one crash stays well under the total. */
    private const val CRASH_LOG_TAIL_BYTES = 32L * 1024 * 1024

    /** Out of the system backup: these hold chat pieces and stay on the phone until the user exports them. */
    private fun crashLogDir(context: Context) = File(context.noBackupFilesDir, CRASH_LOG_DIR)

    fun cleanUpSavedCrashes(context: Context) {
        runCatching { pruneCrashLogs(crashLogDir(context)) }
            .onFailure { AppLogger.w("LogcatExportHelper", "Could not clean up saved crashes", it) }
    }

    /**
     * Called in the crashing process, after its log reached the file. Keeps the crash under one id:
     * "crashed_<id>.report" holds [crashReport] and whether the log was fully written ([flushed]),
     * and the log is moved aside to "crashed_<id>.log" (a rename, instant), so the next start of the
     * app cannot reset or reuse it. The crash page turns both into a zip; when it never does, later
     * exports carry the two files as they are. Returns the id, or null when nothing could be kept
     * (the crash page then reads the live log).
     */
    fun setAsideCrashedLog(context: Context, crashReport: String, flushed: Boolean): String? {
        val dir = crashLogDir(context).apply { mkdirs() }
        val id = "${System.currentTimeMillis()}_${java.util.UUID.randomUUID().toString().take(8)}"
        // Written whole first, then put in place: a report cut off halfway is never taken for one.
        val reportKept = runCatching {
            val part = File(dir, "$CRASHED_LOG_PREFIX$id.report.part")
            try {
                part.writeText("flushed=$flushed\n$crashReport")
                check(part.renameTo(crashedReport(dir, id)))
            } finally {
                part.delete()
            }
        }.isSuccess
        val log = AppLogger.getLogFile()?.takeIf { it.isFile && it.length() > 0 }
        val aside = crashedLog(dir, id)
        val moved = log != null && log.renameTo(aside)
        // Its time is the crash's from now on (the rename keeps the log's last write time).
        if (moved) aside.setLastModified(System.currentTimeMillis())
        // Kept within its limits even when no crash page ever saves them (a few small files to list).
        runCatching { pruneCrashLogs(dir, keep = setOf(aside, crashedReport(dir, id))) }
        return id.takeIf { reportKept || moved }
    }

    fun crashedLog(dir: File, id: String) = File(dir, "$CRASHED_LOG_PREFIX$id.log")

    /**
     * Keeps [log], the log of a run that ended in an ANR, as crash [id]'s log: moved (a rename) when
     * it is no longer than an export carries, else only its last [CRASH_LOG_TAIL_BYTES] are copied and
     * the rest is dropped (kept whole when the copy cannot be written). False when nothing could be kept.
     */
    fun keepLogForReport(context: Context, id: String, log: File): Boolean {
        val dir = crashLogDir(context).apply { mkdirs() }
        val aside = crashedLog(dir, id)
        val kept = if (log.length() <= CRASH_LOG_TAIL_BYTES) {
            log.renameTo(aside)
        } else runCatching {
            val part = File(dir, "$CRASHED_LOG_PREFIX$id.log.part")
            try {
                java.io.RandomAccessFile(log, "r").use { input ->
                    FileOutputStream(part).use { output ->
                        val source = input.channel
                        val end = source.size()
                        var position = (end - CRASH_LOG_TAIL_BYTES).coerceAtLeast(0L)
                        while (position < end) {
                            val moved = source.transferTo(position, end - position, output.channel)
                            if (moved <= 0) break
                            position += moved
                        }
                        // Cut short: not taken for the log's end; the whole log is kept instead.
                        check(position == end)
                    }
                }
                check(part.renameTo(aside))
            } finally {
                part.delete()
            }
            log.delete()
        }.isSuccess ||
            // No room for the copy: kept whole rather than lost, the one case a kept crash can be
            // over the limits (the newest crash stays even alone over the total, see pruneCrashLogs).
            log.renameTo(aside)
        if (kept) runCatching { pruneCrashLogs(dir, keep = setOf(aside)) }
        return kept
    }

    /** Whether crash [id]'s report is saved. */
    fun hasReport(context: Context, id: String) = crashedReport(crashLogDir(context), id).isFile

    /**
     * Saves crash [id]'s report, as [write] writes it, beside its log if one is kept; carried by
     * later exports for 7 days. Written whole first, then put in place: a report cut off halfway is
     * never taken for one. Throws when it could not be saved.
     */
    fun saveReport(context: Context, id: String, write: (Writer) -> Unit) {
        val dir = crashLogDir(context).apply { mkdirs() }
        val part = File(dir, "$CRASHED_LOG_PREFIX$id.report.part")
        try {
            part.bufferedWriter().use { out ->
                // The first line is a crash report's: whether the log was written whole, not known here.
                out.write("flushed=false\n")
                write(out)
            }
            check(part.renameTo(crashedReport(dir, id)))
        } finally {
            part.delete()
        }
        runCatching { pruneCrashLogs(dir, keep = setOfNotNull(crashedReport(dir, id), crashedLog(dir, id).takeIf { it.isFile })) }
    }
    private fun crashedReport(dir: File, id: String) = File(dir, "$CRASHED_LOG_PREFIX$id.report")
    fun crashedLog(context: Context, id: String) = crashedLog(crashLogDir(context), id)

    /**
     * Whether crash [id] still waits for its zip: no zip of it is saved yet and its report or log is
     * still there. A saved zip wins even if the page ended before tidying up after it. A crash past
     * its 7 days waits for nothing.
     */
    fun crashWaitsForZip(context: Context, id: String) =
        !crashExpired(id) && savedZipFor(context, id) == null &&
            (crashedReport(crashLogDir(context), id).isFile || crashedLog(context, id).isFile)

    /** When crash [id] happened: an id is "<time>_<random>"; anything else has no time. */
    private fun crashTimeOf(id: String) = if ('_' in id) id.substringBefore('_').toLongOrNull() else null

    /** Whether crash [id] is past its 7 days. */
    fun crashExpired(id: String) =
        crashTimeOf(id)?.let { it < System.currentTimeMillis() - CRASH_LOG_KEEP_MS } ?: false

    /** A kept file's time: its crash's, else (no crash time in its name) the file's own. */
    private fun keptTimeOf(file: File) = crashTimeOf(crashUnitOf(file)) ?: file.lastModified()

    /** The zip saved for crash [id] in the last 7 days, if any; a whole one before one with lines missing. */
    fun savedZipFor(context: Context, id: String): File? =
        savedZipIn(crashLogDir(context), id)

    private fun savedZipIn(dir: File, id: String, wholeOnly: Boolean = false): File? {
        return crashFilesNow(dir, id).filter { it.name.endsWith(".zip") && !(wholeOnly && isPartialZip(it)) }
            .maxWithOrNull(compareBy<File> { !isPartialZip(it) }.thenBy { it.lastModified() })
    }

    /**
     * What is kept of crash [id] in [dir] right now, within its 7 days (counted from the crash; a
     * file with no crash time in its name, from the file's time): its zips, report and log.
     */
    private fun crashFilesNow(dir: File, id: String): List<File> {
        val oldest = System.currentTimeMillis() - CRASH_LOG_KEEP_MS
        val crashTime = crashTimeOf(id)
        if (crashTime != null && crashTime < oldest) return emptyList()
        return dir.listFiles { file ->
            file.isFile && crashUnitOf(file) == id &&
                (isCrashedFile(file) || file.name.endsWith(".zip")) && (crashTime != null || file.lastModified() >= oldest)
        }.orEmpty().toList()
    }

    /**
     * Saves the crashed run's log ([log], opened when the crash page opened) with its crash report in
     * the app's own files: the next start begins a new log, so without this a crash not exported at
     * once was gone. Kept 7 days (at most [CRASH_LOG_MAX_FILES] and [CRASH_LOG_MAX_BYTES]); later log
     * exports from the app carry them along. [sourceFlushed] is false when the crashed process could
     * not get all its lines into the file. Crash [crashId]'s report file goes once the zip is saved
     * (the zip has the report); its moved-aside log only once the zip holds that log. A zip that is
     * not whole (lines missing, or only the end of a very long log) is named "_partial".
     */
    fun saveCrashLog(context: Context, crashReport: String, log: LogSnapshot?, sourceFlushed: Boolean, crashId: String?): File? {
        var partial: File? = null
        return try {
            val dir = crashLogDir(context).apply { mkdirs() }
            val aside = crashId?.let { crashedLog(dir, it) }
            val reportFile = crashId?.let { crashedReport(dir, it) }
            val timestamp = SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US).format(Date())
            // Its own name even for two saves in the same moment or after the clock went back; the
            // crash's id is in it, so the zip can be found for that crash again.
            val unique = crashId ?: java.util.UUID.randomUUID().toString().take(8)
            val base = "$CRASH_LOG_PREFIX${timestamp}_$unique"
            // Room first: old ones go before the new one is written.
            pruneCrashLogs(dir, keep = setOfNotNull(aside, reportFile))
            val part = File.createTempFile("${base}_", ".part", dir)
            partial = part
            val flush = AppLogger.flushFileLogsWithResult()
            val logLineCount = log?.let { runCatching { it.countLines() }.getOrDefault(0L) } ?: 0L
            val outcome = FileOutputStream(part).use { output ->
                writeZipLog(context, output, "operit_log_$timestamp.txt", log, logLineCount, flush, crashReport,
                    sourceFlushed = sourceFlushed)
            }
            val target = File(dir, if (outcome.complete) "$base.zip" else "${base}_partial.zip")
            // Past its days while being written: not kept after all.
            if (crashId != null && crashExpired(crashId) || !part.renameTo(target)) {
                part.delete()
                null
            } else {
                // Its 7 days count from the crash, not from when its page got to saving it.
                crashId?.let(::crashTimeOf)?.let { target.setLastModified(it) }
                // Only once its log is in the zip: a zip without it leaves the log, and the report
                // saying whether that log was written whole, to be exported as they are.
                if (outcome.logIncluded) {
                    reportFile?.delete()
                    aside?.delete()
                }
                // The one just saved stays even if the clock went back and its name sorts as oldest.
                pruneCrashLogs(dir, keep = setOfNotNull(target, aside?.takeIf { it.exists() }))
                target
            }
        } catch (e: Exception) {
            partial?.delete()
            AppLogger.e("LogcatExportHelper", "Crash log could not be saved", e)
            null
        }
    }

    /**
     * What is kept of the crashes of the last 7 days, oldest first: their zips, and for a crash whose
     * page did not save one, its report and moved-aside log as they are.
     */
    private fun savedCrashLogs(context: Context): List<File> {
        val dir = crashLogDir(context)
        if (!dir.isDirectory) return emptyList()
        pruneCrashLogs(dir)
        // Only what is within its days, also a file that could not be deleted.
        val oldest = System.currentTimeMillis() - CRASH_LOG_KEEP_MS
        return dir.listFiles { file ->
            file.isFile && (file.name.endsWith(".zip") || isCrashedFile(file)) && keptTimeOf(file) >= oldest
        }.orEmpty().sortedBy(::keptTimeOf)
    }

    /** A crash's report or moved-aside log, not yet in a zip. */
    private fun isCrashedFile(file: File) =
        file.name.startsWith(CRASHED_LOG_PREFIX) && (file.name.endsWith(".log") || file.name.endsWith(".report"))

    private fun isPartialZip(file: File) = file.name.endsWith("_partial.zip")

    /**
     * The crash a kept file belongs to, by its id: "crashed_<id>.log/.report" and
     * "orbit_crash_<yyyyMMdd_HHmmss_SSS>_<id>[_partial].zip" are one crash. Anything else is its own.
     */
    private fun crashUnitOf(file: File): String {
        val name = file.name
        if (isCrashedFile(file)) return name.removePrefix(CRASHED_LOG_PREFIX).substringBeforeLast('.')
        if (name.startsWith(CRASH_LOG_PREFIX) && name.endsWith(".zip")) {
            val parts = name.removePrefix(CRASH_LOG_PREFIX).removeSuffix(".zip").removeSuffix("_partial").split('_')
            if (parts.size > 3) return parts.drop(3).joinToString("_")
        }
        return name
    }

    /** Whether crash [id] wrote its whole log, as its report says. */
    private fun crashedFlushedId(dir: File?, id: String): Boolean {
        val report = crashedReport(dir ?: return false, id)
        if (!report.isFile) return false
        return runCatching { report.bufferedReader().use { it.readLine() } }.getOrNull() == "flushed=true"
    }

    /**
     * Drops what is past 7 days, the count or the total size (each crash counted once, its files
     * together, newest kept first); never one of [keep]. The newest crash stays even when it alone
     * is over the size. A crash with a whole zip drops its report and log, which the zip holds.
     */
    private fun pruneCrashLogs(dir: File, keep: Set<File> = emptySet()) {
        val files = dir.listFiles().orEmpty().filter { it.isFile }
        val now = System.currentTimeMillis()
        val oldest = now - CRASH_LOG_KEEP_MS
        // A ".part" is a save still being written, unless it was left an hour ago.
        val abandoned = now - 60 * 60 * 1000L
        val left = files.filterNot {
            it !in keep && (if (it.name.endsWith(".part")) it.lastModified() < abandoned else keptTimeOf(it) < oldest) &&
                it.delete()
        }
        val units = left.filter { it.name.endsWith(".zip") || isCrashedFile(it) }.groupBy(::crashUnitOf)
            .mapValues { (_, unit) ->
                val zips = unit.filter { it.name.endsWith(".zip") }
                if (zips.none { !isPartialZip(it) }) return@mapValues unit
                unit.filterNot {
                    it !in keep && isCrashedFile(it) && it.delete()
                }
            }.filterValues { it.isNotEmpty() }
        var total = 0L
        var count = 0
        // Kept ones first, then newest first.
        units.values.sortedWith(compareByDescending<List<File>> { unit -> unit.any { it in keep } }
            .thenByDescending { unit -> unit.maxOf(::keptTimeOf) })
            .forEach { unit ->
                val size = unit.sumOf { it.length() }
                total += size
                count++
                val over = count > CRASH_LOG_MAX_FILES || (total > CRASH_LOG_MAX_BYTES && count > 1)
                if (over && unit.none { it in keep }) {
                    unit.forEach { it.delete() }
                    // Gone: it no longer counts against the ones after it.
                    total -= size
                    count--
                }
            }
    }

    /**
     * The log file as it was when opened (from [start] on), read through that one handle: deleting or
     * restarting the file by path afterwards changes nothing here.
     */
    class LogSnapshot private constructor(
        private val input: java.io.FileInputStream, private val start: Long, private val end: Long,
    ) : java.io.Closeable {
        fun reader(): java.io.BufferedReader {
            input.channel.position(start)
            val bounded = object : java.io.InputStream() {
                private var left = end - start
                override fun read(): Int = if (left <= 0) -1 else input.read().also { if (it >= 0) left-- }
                override fun read(b: ByteArray, off: Int, len: Int): Int {
                    if (left <= 0) return -1
                    val n = input.read(b, off, minOf(len.toLong(), left).toInt())
                    if (n > 0) left -= n
                    return n
                }
            }
            val reader = bounded.bufferedReader(Charsets.UTF_8)
            // Started inside a line: that cut line is skipped.
            if (start > 0) reader.readLine()
            return reader
        }

        /** Only the end of the file is read (it was longer than asked for). */
        val truncated: Boolean get() = start > 0

        fun countLines(): Long {
            var count = 0L
            reader().useLines { lines -> lines.forEach { if (it.isNotBlank()) count++ } }
            return count
        }

        override fun close() = input.close()

        companion object {
            /** [tailBytes] keeps only that much of the end. */
            fun open(file: File, tailBytes: Long = Long.MAX_VALUE): LogSnapshot {
                val input = java.io.FileInputStream(file)
                return try {
                    val size = input.channel.size()
                    LogSnapshot(input, (size - tailBytes).coerceAtLeast(0L), size)
                } catch (e: Exception) {
                    input.close()
                    throw e
                }
            }

            /** For a crash: a log that is gone or cannot be opened leaves the report on its own. */
            fun openOrNull(file: File?, tailBytes: Long = Long.MAX_VALUE): LogSnapshot? =
                file?.takeIf { it.isFile && it.length() > 0 }?.let { runCatching { open(it, tailBytes) }.getOrNull() }

            /** The end of the log a crash's zip keeps. */
            fun openCrashTail(file: File?): LogSnapshot? = openOrNull(file, CRASH_LOG_TAIL_BYTES)
        }
    }

    /**
     * Saves the app log as a zip in Downloads; [crashReport], when given, goes in first as
     * crash-report.txt, with [crashLog] (the crashed run's log, opened on the crash page) as its log.
     */
    suspend fun exportLogs(
        context: Context, crashReport: String? = null, crashLog: LogSnapshot? = null, sourceFlushed: Boolean = true,
        /** For a crash export: this crash's zip already saved, when its log can no longer be opened. */
        savedCrashZip: File? = null,
    ): LogcatExportResult = withContext(Dispatchers.IO) {
        try {
            val flush = AppLogger.flushFileLogsWithResult()
            // The crash page keeps its log open itself (it may export again); a plain export opens
            // the live log for this once.
            val ownSnapshot = if (crashReport == null) {
                AppLogger.getLogFile()?.takeIf { it.isFile && it.length() > 0 }?.let { LogSnapshot.open(it) }
            } else null
            val snapshot = if (crashReport == null) ownSnapshot else crashLog
            ownSnapshot.use {
                // With a crash report the export must not fail on the log: the report alone still goes out.
                val logLineCount = snapshot?.let {
                    if (crashReport == null) it.countLines() else runCatching { it.countLines() }.getOrDefault(0L)
                } ?: 0L
                // A plain export from the app carries the crashes saved in the last 7 days; those
                // alone are worth saving too. A crash export holds just its own crash.
                val crashLogs = if (crashReport == null) savedCrashLogs(context) else listOfNotNull(savedCrashZip)
                if (logLineCount == 0L && crashReport == null && crashLogs.isEmpty() && !MemoryDiagnostics.hasRecords(context)) {
                    return@withContext LogcatExportResult(
                        message = context.getString(R.string.logcat_no_logs_to_save),
                        success = false
                    )
                }

                val timestamp = SimpleDateFormat("yyyyMMdd_HHmmss", Locale.getDefault()).format(Date())
                // 日志约九成是请求体转储，压成 zip 后只有原来的三成左右，所以导出统一压缩，
                // 既保留完整正文，又不用来回传几十 MB 的文本文件。
                val entryName = "operit_log_$timestamp.txt"
                val fileName = if (crashReport != null) "orbit_crash_$timestamp.zip" else "$entryName.zip"
                val saved = if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
                    saveUsingMediaStore(context, fileName, entryName, snapshot, logLineCount, flush, crashReport, crashLogs, sourceFlushed)
                } else {
                    saveUsingFileSystem(context, fileName, entryName, snapshot, logLineCount, flush, crashReport, crashLogs, sourceFlushed)
                }
                val filePath = saved.path
                val logIncluded = saved.outcome.logIncluded
                val whole = saved.outcome.fromSavedZip || flush.complete && sourceFlushed
                val note = crashLogsNote(context, saved.outcome)

                LogcatExportResult(
                    message = (if (!logIncluded) context.getString(R.string.logcat_crash_log_missing, filePath)
                        else if (whole) context.getString(R.string.logcat_saved_to, filePath)
                        else {
                            val reasons = buildList {
                                if (flush.pendingRecords > 0) add(context.getString(R.string.logcat_export_pending, flush.pendingRecords))
                                if (flush.droppedRecords > 0) add(context.getString(R.string.logcat_export_dropped, flush.droppedRecords))
                                if (flush.writeFailed) add(context.getString(R.string.logcat_export_write_failed))
                                if (flush.interrupted) add(context.getString(R.string.logcat_export_interrupted))
                            }
                            context.getString(R.string.logcat_flush_incomplete, filePath) + "\n" + reasons.joinToString("\n")
                        }) + (note?.let { "\n" + it } ?: ""),
                    success = true,
                    uri = saved.uri,
                    fileName = fileName,
                    complete = whole && logIncluded,
                    crashLogsNote = note,
                )
            }
        } catch (e: Exception) {
            LogcatExportResult(
                message = context.getString(
                    R.string.logcat_save_failed,
                    e.message ?: context.getString(R.string.logcat_unknown_error)
                ),
                success = false
            )
        }
    }

    /**
     * What went in: the app log, and how many crashes' saved logs went along (each crash once, its
     * zip, or its report and log), how many of them are not whole, and how many files could not be read.
     */
    /** [fromSavedZip]: a crash export whose own log could not be read carries this crash's whole saved zip instead. */
    private class ZipOutcome(
        val logIncluded: Boolean, val complete: Boolean, val crashLogs: Int = 0, val crashLogsFailed: Int = 0,
        val crashLogsPartial: Int = 0, val fromSavedZip: Boolean = false,
    )

    private class SavedExport(val path: String, val uri: android.net.Uri, val outcome: ZipOutcome)

    private fun crashLogsNote(context: Context, outcome: ZipOutcome): String? = buildList {
        if (outcome.crashLogs > 0) add(context.getString(R.string.logcat_crash_logs_included, outcome.crashLogs))
        if (outcome.crashLogsPartial > 0) add(context.getString(R.string.logcat_crash_logs_partial, outcome.crashLogsPartial))
        if (outcome.crashLogsFailed > 0) add(context.getString(R.string.logcat_crash_logs_failed, outcome.crashLogsFailed))
    }.takeIf { it.isNotEmpty() }?.joinToString("\n")

    /** Returns how many log lines went in. */
    private fun writeLogContent(
        context: Context,
        writer: Writer,
        log: LogSnapshot?,
        logLineCount: Long
    ): Long {
        val exportTime = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.getDefault()).format(Date())
        writer.appendLine(context.getString(R.string.logcat_header))
        writer.appendLine(context.getString(R.string.logcat_date, exportTime))
        writer.appendLine(context.getString(R.string.logcat_total_count, logLineCount))
        writer.appendLine("===================================")
        writer.appendLine()

        var written = 0L
        log?.reader()?.useLines { lines ->
            lines.forEach { line ->
                if (line.isNotBlank()) {
                    writer.appendLine(line)
                    written++
                }
            }
        }
        return written
    }

    /**
     * 把日志写进 zip 中的文本条目。
     *
     * 条目内容与原来的纯文本日志完全一致，只是整体做了一次 deflate 压缩：请求体转储这类
     * 高度重复的 JSON 文本压缩比约 3:1（实测 27 MB 的日志压到约 8 MB，约三成），解压后按原样
     * 阅读和检索。
     */
    /**
     * The whole app log as the zip the export saves, written to [outputStream]; with [withSavedCrashes],
     * also the crashes and ANRs of the last 7 days kept on the phone, under crash-logs/.
     */
    fun writeZipTo(context: Context, outputStream: OutputStream, entryName: String, withSavedCrashes: Boolean = false): Boolean {
        val flush = AppLogger.flushFileLogsWithResult()
        val snapshot = AppLogger.getLogFile()?.takeIf { it.isFile && it.length() > 0 }?.let { LogSnapshot.open(it) }
        snapshot.use {
            val logLineCount = snapshot?.countLines() ?: 0L
            val crashLogs = if (withSavedCrashes) savedCrashLogs(context) else emptyList()
            if (logLineCount == 0L && crashLogs.isEmpty() && !MemoryDiagnostics.hasRecords(context)) return false
            writeZipLog(context, outputStream, entryName, snapshot, logLineCount, flush, crashLogs = crashLogs)
            return true
        }
    }

    /**
     * Writes the zip; the app log counts as missing when, for a crash export, it is missing or could
     * not be read whole. A plain log export keeps its old meaning: it fails on a read error instead.
     * [crashLogs] go in under crash-logs/.
     */
    private fun writeZipLog(
        context: Context,
        outputStream: OutputStream,
        entryName: String,
        log: LogSnapshot?,
        logLineCount: Long,
        flush: LogFlushResult,
        crashReport: String? = null,
        crashLogs: List<File> = emptyList(),
        sourceFlushed: Boolean = true,
    ): ZipOutcome {
        var logFailure: java.io.IOException? = null
        var written = 0L
        var crashLogsIn = 0
        var crashLogsFailed = 0
        var crashLogsPartial = 0
        var tailOnly = false
        var fromSavedZip = false
        var logIncluded = false
        var complete = false
        ZipOutputStream(BufferedOutputStream(outputStream)).use { zip ->
            if (crashReport != null) {
                zip.putNextEntry(ZipEntry("crash-report.txt"))
                zip.write(crashReport.toByteArray(Charsets.UTF_8))
                zip.closeEntry()
            }
            zip.putNextEntry(ZipEntry(entryName))
            val writer = BufferedWriter(OutputStreamWriter(zip, Charsets.UTF_8))
            logFailure = try {
                written = writeLogContent(context, writer, log, logLineCount)
                null
            } catch (e: java.io.IOException) {
                // Only a crash export goes on without the log; a plain log export fails as before.
                if (crashReport == null) throw e
                e
            }
            // Only the end of a very long log went in.
            tailOnly = log?.truncated == true
            writer.flush()
            zip.closeEntry()
            logFailure?.let { failure ->
                zip.putNextEntry(ZipEntry("log-export-error.txt"))
                zip.write("The app log could not be read: ${failure.message}\n".toByteArray(Charsets.UTF_8))
                zip.closeEntry()
            }
            if (crashReport == null) {
                MemoryDiagnostics.exportTo(context, zip)
            } else {
                // The crash report already in the file is worth more than the memory samples.
                try {
                    MemoryDiagnostics.exportTo(context, zip)
                } catch (e: java.io.IOException) {
                    runCatching { zip.closeEntry() }
                    zip.putNextEntry(ZipEntry("memory-diagnostics-error.txt"))
                    zip.write("Memory diagnostics could not be read: ${e.message}\n".toByteArray(Charsets.UTF_8))
                    zip.closeEntry()
                }
            }
            // Each crash as saved when it happened, counted once: a whole zip of it on its own,
            // otherwise everything kept of it. A plain export takes each crash as it is now: its page
            // may have saved a zip (and removed the rest) since the list was made; a file gone when
            // opened has the crash looked at once more. A file is opened before its entry starts, so
            // one removed meanwhile leaves no empty entry; one that cannot be read whole is named in
            // an error entry.
            crashLogs.groupBy(::crashUnitOf).forEach { (id, listed) ->
                val dir = listed.first().parentFile
                fun current(): List<File> {
                    val now = if (crashReport == null && dir != null) crashFilesNow(dir, id) else listed.filter { it.isFile }
                    val whole = now.filter { it.name.endsWith(".zip") && !isPartialZip(it) }.maxByOrNull { it.lastModified() }
                    return if (whole != null) listOf(whole) else now
                }
                var anyIn = false
                var anyFailed = false
                var fullLogIn = false
                // What went in, not what was looked for: a whole zip copied, the report's own first line.
                var wholeZipIn = false
                var reportFlushed = false
                var files = current()
                var gone = false
                for (attempt in 0..1) {
                    gone = false
                    files.forEach { saved ->
                        val input = try {
                            saved.inputStream()
                        } catch (_: java.io.FileNotFoundException) {
                            if (saved.exists()) anyFailed = true else gone = true
                            return@forEach
                        } catch (_: java.io.IOException) { anyFailed = true; return@forEach }
                        input.use { source ->
                            val rawLog = saved.name.endsWith(".log")
                            val offset = try {
                                if (rawLog) {
                                    (source.channel.size() - CRASH_LOG_TAIL_BYTES).coerceAtLeast(0L)
                                        .also { if (it > 0L) source.channel.position(it) }
                                } else 0L
                            } catch (_: java.io.IOException) {
                                anyFailed = true
                                return@forEach
                            }
                            zip.putNextEntry(ZipEntry("crash-logs/${saved.name}"))
                            var readError: java.io.IOException? = null
                            val buffer = ByteArray(64 * 1024)
                            var head: String? = null
                            while (true) {
                                val n = try { source.read(buffer) } catch (e: java.io.IOException) { readError = e; -1 }
                                if (n < 0) break
                                if (head == null) head = String(buffer, 0, minOf(n, 64), Charsets.UTF_8)
                                zip.write(buffer, 0, n)
                            }
                            zip.closeEntry()
                            if (readError == null) {
                                anyIn = true
                                if (rawLog && offset == 0L) fullLogIn = true
                                if (saved.name.endsWith(".zip") && !isPartialZip(saved)) wholeZipIn = true
                                if (saved.name.endsWith(".report")) reportFlushed = head?.startsWith("flushed=true\n") == true
                            } else {
                                anyFailed = true
                                zip.putNextEntry(ZipEntry("crash-logs/${saved.name}.error.txt"))
                                zip.write("This crash log could not be read whole: ${readError?.message}\n".toByteArray(Charsets.UTF_8))
                                zip.closeEntry()
                            }
                        }
                    }
                    // Taken away while being exported (its zip was just saved): looked at again.
                    if (!gone || attempt == 1 || crashReport != null) break
                    val again = current().filter { it !in files }
                    if (again.isEmpty()) break
                    files = again
                }
                // All of it gone meanwhile (past its days): nothing to count.
                if (!anyIn && !anyFailed) return@forEach
                when {
                    !anyIn -> crashLogsFailed++
                    else -> {
                        crashLogsIn++
                        // Not whole: a file of it could not be read, or no whole zip and its log is
                        // missing or was not fully written when it crashed.
                        val whole = !anyFailed &&
                            (wholeZipIn || (fullLogIn && (reportFlushed || crashedFlushedId(dir, id))))
                        if (!whole) crashLogsPartial++
                    }
                }
            }
            val ownLogIncluded = logFailure == null && (crashReport == null || written > 0)
            // A crash export whose log went whole into this crash's zip saved earlier carries that
            // zip instead; a "_partial" one may hold the report alone, so it does not count.
            fromSavedZip = crashReport != null && !ownLogIncluded && crashLogsIn > 0 && crashLogsPartial == 0
            logIncluded = ownLogIncluded || fromSavedZip
            complete = fromSavedZip || (flush.complete && sourceFlushed && ownLogIncluded && !tailOnly)
            // Last, so it says what the file holds, the crash logs too.
            zip.putNextEntry(ZipEntry("export-status.txt"))
            zip.write(
                ("scope=records submitted before export started\n" +
                    "complete=$complete\ncrashed_process_flushed=$sourceFlushed\nlog_tail_only=$tailOnly\npending_records=${flush.pendingRecords}\n" +
                    "dropped_records=${flush.droppedRecords}\nwrite_failed=${flush.writeFailed}\n" +
                    "interrupted=${flush.interrupted}\napp_log_included=$logIncluded\n" +
                    "app_log_from_saved_crash_zip=$fromSavedZip\n" +
                    "crash_logs_included=$crashLogsIn\ncrash_logs_partial=$crashLogsPartial\n" +
                    "crash_logs_failed=$crashLogsFailed\n").toByteArray(Charsets.UTF_8)
            )
            zip.closeEntry()
        }
        return ZipOutcome(logIncluded, complete, crashLogsIn, crashLogsFailed, crashLogsPartial, fromSavedZip)
    }

    @androidx.annotation.RequiresApi(Build.VERSION_CODES.Q)
    private fun saveUsingMediaStore(
        context: Context,
        fileName: String,
        entryName: String,
        log: LogSnapshot?,
        logLineCount: Long,
        flush: LogFlushResult,
        crashReport: String?,
        crashLogs: List<File>,
        sourceFlushed: Boolean,
    ): SavedExport {
        try {
            val contentValues = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, fileName)
                put(MediaStore.MediaColumns.MIME_TYPE, "application/zip")
                put(MediaStore.MediaColumns.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/operit")
                // Hidden from other apps until it is whole; one left half-written is removed below.
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            val uri = context.contentResolver.insert(
                MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                contentValues
            ) ?: throw Exception(context.getString(R.string.logcat_cannot_create_file))

            val outcome = try {
                val written = context.contentResolver.openOutputStream(uri)?.use { outputStream ->
                    writeZipLog(context, outputStream, entryName, log, logLineCount, flush, crashReport, crashLogs, sourceFlushed)
                } ?: throw Exception(context.getString(R.string.logcat_cannot_open_output_stream))
                val published = context.contentResolver.update(
                    uri, ContentValues().apply { put(MediaStore.MediaColumns.IS_PENDING, 0) }, null, null)
                if (published <= 0) throw Exception(context.getString(R.string.logcat_cannot_create_file))
                written
            } catch (e: Exception) {
                runCatching { context.contentResolver.delete(uri, null, null) }
                throw e
            }

            val downloadsDir =
                Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
            return SavedExport("${downloadsDir.absolutePath}/operit/$fileName", uri, outcome)
        } catch (e: Exception) {
            throw Exception(context.getString(R.string.logcat_mediestore_save_failed, e.message ?: ""))
        }
    }

    private fun saveUsingFileSystem(
        context: Context,
        fileName: String,
        entryName: String,
        log: LogSnapshot?,
        logLineCount: Long,
        flush: LogFlushResult,
        crashReport: String?,
        crashLogs: List<File>,
        sourceFlushed: Boolean,
    ): SavedExport {
        try {
            val downloadsDir =
                Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS)
            if (downloadsDir == null || !downloadsDir.exists() && !downloadsDir.mkdirs()) {
                throw Exception(context.getString(R.string.logcat_cannot_create_download_dir))
            }
            val operitDir = File(downloadsDir, "operit")
            if (!operitDir.exists() && !operitDir.mkdirs()) {
                throw Exception(context.getString(R.string.logcat_cannot_create_operit_dir))
            }
            val file = File(operitDir, fileName)
            val outcome = try {
                FileOutputStream(file).use { outputStream ->
                    writeZipLog(context, outputStream, entryName, log, logLineCount, flush, crashReport, crashLogs, sourceFlushed)
                }
            } catch (e: Exception) {
                file.delete()
                throw e
            }
            if (!file.exists() || file.length() == 0L) {
                throw Exception(context.getString(R.string.logcat_file_create_failed))
            }
            return SavedExport(file.absolutePath,
                androidx.core.content.FileProvider.getUriForFile(context, context.packageName + ".fileprovider", file),
                outcome)
        } catch (e: Exception) {
            throw Exception(context.getString(R.string.logcat_filesystem_save_failed, e.message ?: ""))
        }
    }
}

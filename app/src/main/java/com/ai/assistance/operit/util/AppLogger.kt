package com.ai.assistance.operit.util

import android.content.Context
import android.util.Log
import android.os.Looper
import com.ai.assistance.operit.core.application.OperitApplication
import java.io.File
import java.io.FileWriter
import java.io.IOException
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.regex.Pattern

/**
 * App-wide logger with an API closely mirroring [com.ai.assistance.operit.util.AppLogger].
 *
 * It forwards all logs to the system Log and also persists them to
 * an internal file so that the app can export logs for debugging.
 */
object AppLogger {

    // Mirror com.ai.assistance.operit.util.AppLogger priority constants
    const val VERBOSE: Int = Log.VERBOSE
    const val DEBUG: Int = Log.DEBUG
    const val INFO: Int = Log.INFO
    const val WARN: Int = Log.WARN
    const val ERROR: Int = Log.ERROR
    const val ASSERT: Int = Log.ASSERT

    // Log file configuration
    private const val LOG_DIR_NAME = "logs"
    private const val LOG_FILE_NAME = "operit.log"
    /** The log of the run before, kept by a start's reset until it is known whether that run ended in an ANR. */
    private const val PREVIOUS_RUN_LOG_FILE_NAME = "operit.previous.log"
    private const val PACKAGE_LOG_DIR_NAME = "packageLogs"
    private const val TOOLPKG_LOG_TAG = "ToolPkg"
    private const val MAX_LOG_MESSAGE_CHARS = 12_000
    private const val MAX_LOG_THROWABLE_CHARS = 24_000

    // Simple date formatter for log lines
    private val dateFormat = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS", Locale.US)
    private val startupFileDateFormat = SimpleDateFormat("yyyyMMdd_HHmmss_SSS", Locale.US)
    private val packageIdRegexes = listOf(
        Pattern.compile("""\btoolPkgId=([A-Za-z0-9._:-]+)\b"""),
        Pattern.compile("""\bpackage(?:/subpackage)?=([A-Za-z0-9._:-]+)\b"""),
        Pattern.compile("""\bcontainer=([A-Za-z0-9._:-]+)\b"""),
        Pattern.compile("""\btarget=([A-Za-z0-9._:-]+)\b""")
    )
    private val scriptRegexes = listOf(
        Pattern.compile("""\bscript=([^\s,]+)"""),
        Pattern.compile("""\bpath=([^\s,]+)"""),
        Pattern.compile("""\bscreen=([^\s,]+)"""),
        Pattern.compile("""\bfunction=([A-Za-z0-9_.$:-]+)\b""")
    )
    private val pluginRegexes = listOf(
        Pattern.compile("""\bplugin=([A-Za-z0-9._:-]+)\b"""),
        Pattern.compile("""\bpluginId=([A-Za-z0-9._:-]+)\b"""),
        Pattern.compile("""\bhookId=([A-Za-z0-9._:-]+)\b""")
    )

    /**
     * Optional external switch to completely disable file logging if needed.
     * System AppLogger.* calls will still be performed.
     */
    @Volatile
    var enableFileLogging: Boolean = true

    /**
     * LLM 请求体转储开关，默认关闭。
     *
     * 转储占导出日志的约 90%（实测一次 27 MB 的会话里占 24 MB），而且是在发请求前同步写的：
     * 长对话（约 1.5 MB 请求体）每次要多花约 0.3 秒才能发出去。所以默认关掉，每次请求的
     * 模型、大小和分段耗时仍会写在 LlmPerf 那一行里。排障需要看请求内容时把这处置 true，
     * 按 RequestBodyLog 的规则记录（文字不截断，工具列表和图片 base64 只记占位说明）。
     */
    @Volatile
    var logRequestBodies: Boolean = false

    /** Opt in to dumping the complete successful model output during diagnostics. */
    @Volatile
    var logResponseBodies: Boolean = false

    @Volatile
    private var logFile: File? = null
    @Volatile
    private var packageLogFile: File? = null

    @Volatile
    private var boundContext: Context? = null
    private data class Record(
        val priority: Int = INFO, val tag: String = "", val message: String = "",
        val throwable: String? = null, val timestamp: Long = System.currentTimeMillis(),
        val reset: Boolean = false, val keepPrevious: Boolean = false,
    )
    private val fileQueue = BatchLogQueue<Record>(sink = ::writeBatch)
    private var batchLogWriter: java.io.BufferedWriter? = null
    private var batchPackageWriter: java.io.BufferedWriter? = null
    private var batchFailed = false

    @JvmStatic
    fun bindContext(context: Context) {
        if (boundContext == null) {
            // While the Application is still being attached it has no application context yet;
            // its base context reaches the same files.
            boundContext = context.applicationContext ?: context
        }
    }

    private fun resolveLogFile(): File? {
        val existing = logFile
        if (existing != null) return existing

        return try {
            val appContext: Context = try {
                OperitApplication.instance.applicationContext
            } catch (_: Throwable) {
                boundContext ?: return null
            }
            val dir = File(appContext.filesDir, LOG_DIR_NAME)
            if (!dir.exists()) {
                dir.mkdirs()
            }
            File(dir, LOG_FILE_NAME).also { file ->
                logFile = file
            }
        } catch (e: Throwable) {
            null
        }
    }

    private fun resolvePackageLogFile(): File? {
        val existing = packageLogFile
        if (existing != null) return existing

        return try {
            val appContext: Context = try {
                OperitApplication.instance.applicationContext
            } catch (_: Throwable) {
                boundContext ?: return null
            }
            val dir = File(OperitPaths.operitRootDir(), PACKAGE_LOG_DIR_NAME)
            if (!dir.exists()) {
                dir.mkdirs()
            }
            val startupMs = OperitApplication.appStartupTimeMs.takeIf { it > 0L } ?: System.currentTimeMillis()
            val fileName = startupFileDateFormat.format(Date(startupMs)) + ".log"
            File(dir, fileName).also { file ->
                packageLogFile = file
            }
        } catch (_: Throwable) {
            null
        }
    }

    // --- Public API mirroring com.ai.assistance.operit.util.AppLogger ---

    @JvmStatic
    fun v(tag: String, msg: String): Int {
        writeToFile(VERBOSE, tag, msg, null)
        return Log.v(tag, msg)
    }

    @JvmStatic
    fun v(tag: String, msg: String, tr: Throwable): Int {
        writeToFile(VERBOSE, tag, msg, tr)
        return Log.v(tag, msg, tr)
    }

    @JvmStatic
    fun d(tag: String, msg: String): Int {
        writeToFile(DEBUG, tag, msg, null)
        return Log.d(tag, msg)
    }

    @JvmStatic
    fun d(tag: String, msg: String, tr: Throwable): Int {
        writeToFile(DEBUG, tag, msg, tr)
        return Log.d(tag, msg, tr)
    }

    @JvmStatic
    fun i(tag: String, msg: String): Int {
        writeToFile(INFO, tag, msg, null)
        return Log.i(tag, msg)
    }

    @JvmStatic
    fun i(tag: String, msg: String, tr: Throwable): Int {
        writeToFile(INFO, tag, msg, tr)
        return Log.i(tag, msg, tr)
    }

    @JvmStatic
    fun w(tag: String, msg: String): Int {
        writeToFile(WARN, tag, msg, null)
        return Log.w(tag, msg)
    }

    @JvmStatic
    fun w(tag: String, msg: String, tr: Throwable): Int {
        writeToFile(WARN, tag, msg, tr)
        return Log.w(tag, msg, tr)
    }

    @JvmStatic
    fun w(tag: String, tr: Throwable): Int {
        writeToFile(WARN, tag, "", tr)
        return Log.w(tag, tr)
    }

    @JvmStatic
    fun e(tag: String, msg: String): Int {
        writeToFile(ERROR, tag, msg, null)
        return Log.e(tag, msg)
    }

    @JvmStatic
    fun e(tag: String, msg: String, tr: Throwable): Int {
        writeToFile(ERROR, tag, msg, tr)
        return Log.e(tag, msg, tr)
    }

    @JvmStatic
    fun wtf(tag: String, msg: String): Int {
        writeToFile(ASSERT, tag, msg, null)
        return Log.wtf(tag, msg)
    }

    @JvmStatic
    fun wtf(tag: String, msg: String, tr: Throwable): Int {
        writeToFile(ASSERT, tag, msg, tr)
        return Log.wtf(tag, msg, tr)
    }

    @JvmStatic
    fun wtf(tag: String, tr: Throwable): Int {
        writeToFile(ASSERT, tag, "", tr)
        return Log.wtf(tag, tr)
    }

    @JvmStatic
    fun isLoggable(tag: String, level: Int): Boolean {
        return Log.isLoggable(tag, level)
    }

    @JvmStatic
    fun println(priority: Int, tag: String, msg: String): Int {
        writeToFile(priority, tag, msg, null)
        return Log.println(priority, tag, msg)
    }

    @JvmStatic
    fun getStackTraceString(tr: Throwable): String {
        return ThrowableTextFormatter.format(tr, MAX_LOG_THROWABLE_CHARS)
    }

    /**
     * Returns the current log file (if available) so that callers can export it.
     */
    @JvmStatic
    fun getLogFile(): File? = resolveLogFile()

    /**
     * Starts a new log. With [keepAsPreviousRun] the old one is moved to [previousRunLogFile] (in
     * place of the one kept there before) instead of deleted; on the writer's thread either way.
     */
    @JvmStatic
    fun resetLogFile(keepAsPreviousRun: Boolean = false) {
        fileQueue.reset(Record(reset = true, keepPrevious = keepAsPreviousRun))
    }

    /** Where [resetLogFile] keeps the log of the run before; read only after [flushFileLogs]. */
    fun previousRunLogFile(): File? = resolveLogFile()?.let { File(it.parentFile, PREVIOUS_RUN_LOG_FILE_NAME) }

    /**
     * Whether the last reset that kept the run before's log left [previousRunLogFile] holding only
     * that log (or nothing): false when an older one there could not be cleared first.
     */
    @Volatile
    var previousRunLogHandedOver: Boolean = false
        private set

    /** Call from a background export path, never block the UI waiting for storage. */
    fun flushFileLogs(timeoutMs: Long = 5000): Boolean = fileQueue.flush(timeoutMs)

    fun flushFileLogsWithResult(timeoutMs: Long = 5000): LogFlushResult = fileQueue.flushResult(timeoutMs)

    private fun resetLogFileSync(keepPrevious: Boolean): Boolean {
        return try {
            val file = resolveLogFile() ?: return false
            if (keepPrevious) {
                // Never one from an older run left in its place.
                val previous = File(file.parentFile, PREVIOUS_RUN_LOG_FILE_NAME)
                val cleared = !previous.exists() || previous.delete()
                previousRunLogHandedOver = cleared
                // Not moved over an older one: the run's log is then only cleared, as without keeping.
                if (file.exists() && !(cleared && file.renameTo(previous)) && !file.delete()) return false
            } else if (file.exists() && !file.delete()) return false
            logFile = null
            packageLogFile = null
            true
        } catch (e: Throwable) {
            false
        }
    }

    // --- Internal helpers ---

    private fun writeToFile(priority: Int, tag: String, msg: String, tr: Throwable?) {
        if (!enableFileLogging) return
        // Bound retained memory before enqueueing; never retain a Throwable's object graph.
        val record = Record(priority, tag.take(256), normalizeLogMessage(msg),
            tr?.let { ThrowableTextFormatter.format(it, MAX_LOG_THROWABLE_CHARS) })
        val accepted = fileQueue.submit(record, Looper.myLooper() != Looper.getMainLooper())
        if (!accepted) {
            Log.w("OperitAppLogger", "File log queue overloaded; UI record omitted (count will be saved)")
        }
    }

    private fun writeBatch(records: List<Record>, dropped: Long): Boolean {
        batchFailed = false
        fun closeWriters() {
            try { batchLogWriter?.close() } catch (_: IOException) { batchFailed = true }
            try { batchPackageWriter?.close() } catch (_: IOException) { batchFailed = true }
            batchLogWriter = null
            batchPackageWriter = null
        }
        try {
            records.forEach { record ->
                if (record.reset) {
                    closeWriters()
                    if (!resetLogFileSync(record.keepPrevious)) batchFailed = true
                } else writeToFileSync(record)
            }
            if (dropped > 0) writeToFileSync(Record(WARN, "OperitAppLogger",
                "File log queue overload: $dropped UI/interrupted records omitted; background producers use backpressure."))
        } finally { closeWriters() }
        return !batchFailed
    }

    private fun writeToFileSync(record: Record) {
        if (!enableFileLogging) return
        val file = resolveLogFile() ?: run { batchFailed = true; return }
        val (priority, tag, normalizedMessage, throwableText) = record

        val time = dateFormat.format(Date(record.timestamp))
        val levelChar = when (priority) {
            VERBOSE -> 'V'
            DEBUG -> 'D'
            INFO -> 'I'
            WARN -> 'W'
            ERROR -> 'E'
            ASSERT -> 'A'
            else -> '?'
        }

        val builder = StringBuilder()
        builder.append(time)
            .append(" ")
            .append(levelChar)
            .append("/")
            .append(tag)
            .append(": ")
            .append(normalizedMessage)

        if (throwableText != null) {
            builder.append("\n").append(throwableText)
        }

        builder.append('\n')

        try {
            val writer = batchLogWriter ?: FileWriter(file, true).buffered().also { batchLogWriter = it }
            writer.write(builder.toString())
        } catch (e: IOException) {
            batchFailed = true
        }

        writeToPackageLogIfNeeded(
            tag = tag,
            msg = normalizedMessage,
            throwableText = throwableText,
            time = time,
            levelChar = levelChar
        )
    }

    private fun writeToPackageLogIfNeeded(
        tag: String,
        msg: String,
        throwableText: String?,
        time: String,
        levelChar: Char
    ) {
        if (!shouldMirrorToPackageLog(tag, msg)) {
            return
        }
        val file = resolvePackageLogFile() ?: return
        val packageId = extractFirstMatch(msg, packageIdRegexes)
        val scriptId = extractFirstMatch(msg, scriptRegexes)
        val pluginId = extractFirstMatch(msg, pluginRegexes)

        val builder = StringBuilder()
        builder.append(time)
            .append(" ")
            .append(levelChar)
            .append("/")
            .append(TOOLPKG_LOG_TAG)
            .append(" ")

        if (!packageId.isNullOrBlank()) {
            builder.append("[PKG:")
                .append(packageId)
                .append("]")
        }
        if (!scriptId.isNullOrBlank()) {
            builder.append("[SCRIPT:")
                .append(scriptId)
                .append("]")
        }
        if (!pluginId.isNullOrBlank()) {
            builder.append("[PLUGIN:")
                .append(pluginId)
                .append("]")
        }
        if (builder.isNotEmpty() && builder[builder.length - 1] != ' ') {
            builder.append(" ")
        }
        builder
            .append(msg)

        if (throwableText != null) {
            builder.append("\n").append(throwableText)
        }
        builder.append('\n')

        try {
            val writer = batchPackageWriter ?: FileWriter(file, true).buffered().also { batchPackageWriter = it }
            writer.write(builder.toString())
        } catch (_: IOException) {
            batchFailed = true
        }
    }

    private fun shouldMirrorToPackageLog(tag: String, msg: String): Boolean {
        if (!tag.equals(TOOLPKG_LOG_TAG, ignoreCase = true)) {
            return false
        }
        return true
    }

    private fun normalizeLogMessage(msg: String): String {
        return ThrowableTextFormatter.truncateText(msg, MAX_LOG_MESSAGE_CHARS)
    }

    private fun extractFirstMatch(text: String, patterns: List<Pattern>): String? {
        for (pattern in patterns) {
            val matcher = pattern.matcher(text)
            if (matcher.find()) {
                val value = matcher.group(1)?.trim().orEmpty()
                if (value.isNotEmpty()) {
                    return value
                }
            }
        }
        return null
    }
}

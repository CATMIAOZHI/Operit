package com.ai.assistance.operit.ui.error

import android.app.Activity
import android.app.AlarmManager
import android.app.PendingIntent
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.os.Build
import android.os.Bundle
import android.widget.Toast
import androidx.activity.ComponentActivity
import androidx.activity.compose.setContent
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.ui.Alignment
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Card
import androidx.compose.material3.CardDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.unit.dp
import com.ai.assistance.operit.R
import com.ai.assistance.operit.core.config.DistributionConfig
import com.ai.assistance.operit.ui.common.OperitUtilityTheme
import com.ai.assistance.operit.ui.features.toolbox.screens.logcat.LogcatExportHelper
import com.ai.assistance.operit.ui.features.toolbox.screens.logcat.LogcatExportResult
import com.ai.assistance.operit.ui.main.MainActivity
import com.ai.assistance.operit.util.AppLogger
import com.ai.assistance.operit.util.ThrowableTextFormatter
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import android.app.Application
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import androidx.lifecycle.viewmodel.compose.viewModel

/** Holds the export while it runs and its outcome, so turning the phone neither cuts it off nor loses it. */
class CrashReportViewModel(application: Application) : AndroidViewModel(application) {
    var exporting by mutableStateOf(false)
        private set
    var result by mutableStateOf<LogcatExportResult?>(null)
        private set
    /** The crash's own copy in the app's files is still being written; reopening waits for it. */
    var saving by mutableStateOf(false)
        private set
    var reopening by mutableStateOf(false)
        private set
    private var autoSave: kotlinx.coroutines.Job? = null
    private var manualExport: kotlinx.coroutines.Job? = null
    /**
     * The memory snapshot taken shortly before this crash (developer mode only), or null. Older
     * ones belong to an earlier run and are not offered here.
     */
    var heapSnapshot by mutableStateOf<com.ai.assistance.operit.util.HeapSnapshot.Info?>(null)
        private set
    var exportingHeap by mutableStateOf(false)
        private set
    /** The exported snapshot's address and file name, or the error that stopped it. */
    var heapExported by mutableStateOf<com.ai.assistance.operit.util.HeapSnapshot.Exported?>(null)
        private set
    var heapExportFailed by mutableStateOf(false)
        private set
    private var heapExport: kotlinx.coroutines.Job? = null

    init {
        viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            heapSnapshot = runCatching { com.ai.assistance.operit.util.HeapSnapshot.latest(getApplication()) }
                .getOrNull()
                ?.takeIf { System.currentTimeMillis() - it.takenAt <= HEAP_SNAPSHOT_RECENT_MS }
        }
    }
    /** Done once [exportLog] and [savedZip] are set. */
    private val opened = kotlinx.coroutines.CompletableDeferred<Unit>()
    @Volatile private var exportLog: LogcatExportHelper.LogSnapshot? = null
    @Volatile private var savedZip: java.io.File? = null
    /** Set once the page is gone: a handle opened after that is closed at once. */
    private var cleared = false
    private var logFlushed = true
    private var crashId: String? = null

    /** Keeps [snapshot] for exporting, or closes it when the page is already gone. */
    private fun keepExportLog(snapshot: LogcatExportHelper.LogSnapshot?) {
        val late = synchronized(this) {
            if (cleared) true else { exportLog = snapshot; false }
        }
        if (late) runCatching { snapshot?.close() }
    }

    /**
     * Opens the crashed run's log (moved aside under [crashId] when it crashed), then keeps it with
     * [report] in the app's files, so it survives the next start even when the user never exports it
     * here. A crash with an id whose log could not be moved has the report alone: the live log is
     * another run's by now. The live log is a fallback only for main-process crashes for which
     * nothing could be kept. Once per crash page, not again on rotation.
     */
    fun saveOnce(report: String, crashId: String?, flushed: Boolean, mainProcessCrash: Boolean) {
        if (autoSave != null) return
        logFlushed = flushed
        this.crashId = crashId
        val context: Application = getApplication()
        saving = true
        autoSave = viewModelScope.launch(kotlinx.coroutines.Dispatchers.IO) {
            try {
                // A crash past its 7 days keeps nothing: the page shows its report alone.
                val expired = crashId != null && LogcatExportHelper.crashExpired(crashId)
                val aside = crashId?.takeUnless { expired }?.let { LogcatExportHelper.crashedLog(context, it) }?.takeIf { it.isFile }
                // Back after this process was ended: the crash's zip was already written. Its log,
                // if still here (the zip could not hold it), is exported itself; else that zip.
                if (crashId != null && !LogcatExportHelper.crashWaitsForZip(context, crashId)) {
                    val log = LogcatExportHelper.LogSnapshot.openOrNull(aside)
                    keepExportLog(log)
                    if (log == null) savedZip = LogcatExportHelper.savedZipFor(context, crashId)
                    return@launch
                }
                val source = when {
                    crashId != null -> aside
                    mainProcessCrash -> AppLogger.getLogFile()
                    else -> null
                }
                // The export's handle is opened first, before the save may remove the moved log; the
                // saving one where it is used, so it is always closed.
                keepExportLog(LogcatExportHelper.LogSnapshot.openOrNull(source))
                opened.complete(Unit)
                LogcatExportHelper.LogSnapshot.openCrashTail(source).use {
                    LogcatExportHelper.saveCrashLog(context, report, it, flushed, crashId)
                }
            } finally {
                opened.complete(Unit)
                saving = false
            }
        }
    }

    /** Reopens the app once the saving and any export are done: reopening ends this process. */
    fun reopen(activity: Activity) {
        if (reopening) return
        reopening = true
        viewModelScope.launch {
            // A snapshot being zipped is stopped at once (its half file removed): it can take minutes.
            heapExport?.cancel()
            autoSave?.join()
            manualExport?.join()
            heapExport?.join()
            restartApp(activity)
        }
    }

    fun exportHeapSnapshot() {
        val info = heapSnapshot ?: return
        if (exportingHeap || reopening) return
        exportingHeap = true
        heapExportFailed = false
        heapExport = viewModelScope.launch {
            // Set the moment the zip is published, so a stop that comes just after still shows it.
            var done: com.ai.assistance.operit.util.HeapSnapshot.Exported? = null
            try {
                kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                    val job = coroutineContext[kotlinx.coroutines.Job]
                    done = com.ai.assistance.operit.util.HeapSnapshot.export(getApplication(), info) { job?.ensureActive() }
                }
                heapExported = done
            } catch (e: kotlinx.coroutines.CancellationException) {
                // Stopped too late to undo: the zip is saved, so it is shown (to share or delete).
                done?.let { heapExported = it }
                throw e
            } catch (e: Throwable) {
                AppLogger.e("CrashReportActivity", "Failed to export the memory snapshot", e)
                heapExportFailed = true
            } finally {
                exportingHeap = false
            }
        }
    }

    /** Stops a snapshot being zipped; the button comes back to try again. */
    fun cancelHeapExport() {
        heapExport?.cancel()
    }

    private companion object {
        /** A snapshot this recent was taken in the run that just crashed (or one just before it). */
        const val HEAP_SNAPSHOT_RECENT_MS = 60L * 60 * 1000
    }

    override fun onCleared() {
        val log = synchronized(this) {
            cleared = true
            exportLog.also { exportLog = null }
        }
        runCatching { log?.close() }
    }

    fun export(report: String) {
        // Not once reopening started: reopening ends this process and would cut the file off.
        if (exporting || reopening) return
        exporting = true
        manualExport = viewModelScope.launch {
            try {
                opened.await()
                // Past its 7 days by now (the page stayed open): the report on screen goes alone.
                val expired = crashId?.let(LogcatExportHelper::crashExpired) == true
                result = LogcatExportHelper.exportLogs(
                    getApplication(), crashReport = report, crashLog = exportLog.takeUnless { expired },
                    sourceFlushed = logFlushed, savedCrashZip = savedZip.takeUnless { expired },
                )
            } finally {
                exporting = false
            }
        }
    }
}

/**
 * Shown in its own process after the app crashed. The flag that keeps the crashed run's log is
 * left for the next start of the app itself, so the log can still be exported from the settings
 * after reopening.
 */
class CrashReportActivity : ComponentActivity() {

    companion object {
        const val EXTRA_STACK_TRACE = "extra_stack_trace"
        const val EXTRA_CRASHED_LOG = "extra_crashed_log"
        const val EXTRA_LOG_FLUSHED = "extra_log_flushed"
        const val EXTRA_MAIN_PROCESS_CRASH = "extra_main_process_crash"
        private const val MAX_CRASH_REPORT_CHARS = 24_000
    }

    override fun onCreate(savedInstanceState: Bundle?) {
        super.onCreate(savedInstanceState)
        val stackTrace = ThrowableTextFormatter.truncateText(
            intent.getStringExtra(EXTRA_STACK_TRACE) ?: "No stack trace available.",
            MAX_CRASH_REPORT_CHARS
        )

        AppLogger.e("CrashReportActivity", "Displaying crash report, chars=${stackTrace.length}")
        AppLogger.e("CrashReportActivity", "Stack trace:\n$stackTrace")
        androidx.lifecycle.ViewModelProvider(this)[CrashReportViewModel::class.java].saveOnce(
            stackTrace,
            intent.getStringExtra(EXTRA_CRASHED_LOG),
            intent.getBooleanExtra(EXTRA_LOG_FLUSHED, true),
            intent.getBooleanExtra(EXTRA_MAIN_PROCESS_CRASH, false),
        )
        setContent { OperitUtilityTheme { CrashReportScreen(stackTrace = stackTrace) } }
    }
}

@OptIn(ExperimentalLayoutApi::class)
@Composable
fun CrashReportScreen(stackTrace: String) {
    val context = LocalContext.current
    val model: CrashReportViewModel = viewModel()
    val exporting = model.exporting
    val exported = model.result
    var showDetails by rememberSaveable { mutableStateOf(false) }

    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Column(
            Modifier
                .fillMaxSize()
                .safeDrawingPadding()
                .verticalScroll(rememberScrollState())
                .padding(horizontal = 24.dp, vertical = 32.dp),
        ) {
            Text(stringResource(R.string.crash_page_title), style = MaterialTheme.typography.headlineSmall)
            Spacer(Modifier.height(12.dp))
            Text(
                stringResource(R.string.crash_page_body),
                style = MaterialTheme.typography.bodyLarge,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
            Spacer(Modifier.height(16.dp))
            Card(
                Modifier.fillMaxWidth(),
                shape = RoundedCornerShape(16.dp),
                colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
            ) {
                Text(
                    stringResource(R.string.crash_page_interrupted),
                    Modifier.padding(16.dp),
                    style = MaterialTheme.typography.bodyMedium,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            }

            Spacer(Modifier.height(28.dp))
            // Not while the file is written: reopening ends this process and would cut it off. The
            // automatic copy is waited for after the tap.
            Button(
                onClick = { (context as? Activity)?.let(model::reopen) ?: restartApp(context) },
                // A snapshot still zipping is stopped by reopening; only the crash log is waited for.
                enabled = !exporting && !model.reopening,
                modifier = Modifier.fillMaxWidth(),
            ) {
                if (model.reopening) {
                    CircularProgressIndicator(Modifier.size(ButtonDefaults.IconSize), strokeWidth = 2.dp)
                    Spacer(Modifier.size(ButtonDefaults.IconSpacing))
                    Text(stringResource(R.string.crash_page_saving_log))
                } else {
                    Text(stringResource(R.string.crash_page_reopen))
                }
            }
            Spacer(Modifier.height(12.dp))
            OutlinedButton(
                onClick = { model.export(stackTrace) },
                enabled = !exporting && !model.reopening,
                modifier = Modifier.fillMaxWidth(),
            ) {
                if (exporting) {
                    CircularProgressIndicator(Modifier.size(ButtonDefaults.IconSize), strokeWidth = 2.dp)
                    Spacer(Modifier.size(ButtonDefaults.IconSpacing))
                }
                Text(stringResource(R.string.crash_page_export))
            }
            Spacer(Modifier.height(6.dp))
            Text(
                stringResource(R.string.crash_page_export_hint),
                style = MaterialTheme.typography.bodySmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )

            exported?.let { result ->
                val ok = result.success && result.complete
                Spacer(Modifier.height(12.dp))
                Card(
                    Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(16.dp),
                    colors = CardDefaults.cardColors(
                        containerColor = if (ok) MaterialTheme.colorScheme.secondaryContainer
                            else MaterialTheme.colorScheme.errorContainer
                    ),
                ) {
                    Column(Modifier.padding(16.dp)) {
                        SelectionContainer {
                            Text(
                                result.message,
                                style = MaterialTheme.typography.bodySmall,
                                color = if (ok) MaterialTheme.colorScheme.onSecondaryContainer
                                    else MaterialTheme.colorScheme.onErrorContainer,
                            )
                        }
                        val uri = result.uri
                        if (result.success && uri != null) {
                            TextButton(onClick = { shareFile(context, uri, result.fileName.orEmpty()) }) {
                                Text(stringResource(R.string.crash_page_share))
                            }
                        }
                    }
                }
            }

            model.heapSnapshot?.let { snapshot ->
                // Leaving the page while the snapshot zips stops it instead of losing its result.
                androidx.activity.compose.BackHandler(enabled = model.exportingHeap) { model.cancelHeapExport() }
                Spacer(Modifier.height(12.dp))
                Card(
                    Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(16.dp),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
                ) {
                    Column(Modifier.padding(16.dp)) {
                        Text(stringResource(R.string.crash_page_heap_title), style = MaterialTheme.typography.titleSmall)
                        Spacer(Modifier.height(6.dp))
                        Text(
                            stringResource(
                                R.string.crash_page_heap_body,
                                java.text.DateFormat.getTimeInstance(java.text.DateFormat.SHORT).format(java.util.Date(snapshot.takenAt)),
                                android.text.format.Formatter.formatShortFileSize(context, snapshot.heapUsedBytes),
                            ),
                            style = MaterialTheme.typography.bodyMedium,
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                        Spacer(Modifier.height(6.dp))
                        Text(
                            stringResource(R.string.crash_page_heap_warning),
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.error,
                        )
                        Spacer(Modifier.height(8.dp))
                        val heapExported = model.heapExported
                        when {
                            model.exportingHeap -> Row(verticalAlignment = Alignment.CenterVertically) {
                                CircularProgressIndicator(Modifier.size(ButtonDefaults.IconSize), strokeWidth = 2.dp)
                                Spacer(Modifier.size(ButtonDefaults.IconSpacing))
                                Text(
                                    stringResource(R.string.crash_page_heap_exporting),
                                    Modifier.weight(1f),
                                    style = MaterialTheme.typography.bodySmall,
                                )
                                TextButton(onClick = model::cancelHeapExport) {
                                    Text(stringResource(android.R.string.cancel))
                                }
                            }
                            heapExported != null -> {
                                Text(
                                    heapExported.folder?.let { stringResource(R.string.crash_page_heap_saved_at, "$it/${heapExported.fileName}") }
                                        ?: stringResource(R.string.crash_page_heap_saved, heapExported.fileName),
                                    style = MaterialTheme.typography.bodySmall,
                                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                                )
                                TextButton(onClick = { shareFile(context, heapExported.uri, heapExported.fileName) }) {
                                    Text(stringResource(R.string.crash_page_heap_share))
                                }
                            }
                            else -> {
                                if (model.heapExportFailed) {
                                    Text(
                                        stringResource(R.string.crash_page_heap_failed),
                                        style = MaterialTheme.typography.bodySmall,
                                        color = MaterialTheme.colorScheme.error,
                                    )
                                }
                                OutlinedButton(
                                    onClick = model::exportHeapSnapshot,
                                    enabled = !model.reopening,
                                ) {
                                    Text(stringResource(R.string.crash_page_heap_export))
                                }
                            }
                        }
                    }
                }
            }

            Spacer(Modifier.height(12.dp))
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                TextButton(onClick = { copyToClipboard(context, stackTrace) }) {
                    Text(stringResource(R.string.crash_page_copy))
                }
                TextButton(onClick = { openIssues(context) }) {
                    Text(stringResource(R.string.crash_page_report))
                }
                TextButton(onClick = { showDetails = !showDetails }) {
                    Text(stringResource(if (showDetails) R.string.crash_page_hide_details else R.string.crash_report_details_title))
                }
            }

            if (showDetails) {
                Spacer(Modifier.height(8.dp))
                Card(
                    Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(12.dp),
                    colors = CardDefaults.cardColors(containerColor = MaterialTheme.colorScheme.surfaceVariant),
                ) {
                    SelectionContainer {
                        Text(
                            text = stackTrace,
                            modifier = Modifier
                                .heightIn(max = 420.dp)
                                .verticalScroll(rememberScrollState())
                                .horizontalScroll(rememberScrollState())
                                .padding(12.dp),
                            style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace),
                            color = MaterialTheme.colorScheme.onSurfaceVariant,
                        )
                    }
                }
            }
        }
    }
}

private fun copyToClipboard(context: Context, text: String) {
    val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
    clipboard.setPrimaryClip(ClipData.newPlainText("error_stack_trace", text))
    Toast.makeText(context, R.string.crash_report_copy_success, Toast.LENGTH_SHORT).show()
}

private fun shareFile(context: Context, uri: Uri, name: String) {
    try {
        val intent = Intent(Intent.ACTION_SEND).setType("application/zip")
            .putExtra(Intent.EXTRA_STREAM, uri)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        context.startActivity(Intent.createChooser(intent, name).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    } catch (e: Exception) {
        AppLogger.e("CrashReportActivity", "Failed to share the crash log", e)
        Toast.makeText(context, R.string.orbit_file_share_failed, Toast.LENGTH_LONG).show()
    }
}

private fun openIssues(context: Context) {
    val url = "https://github.com/${DistributionConfig.OWNER}/${DistributionConfig.SOURCE_REPOSITORY}/issues"
    try {
        context.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    } catch (e: Exception) {
        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        clipboard.setPrimaryClip(ClipData.newPlainText("issues", url))
        Toast.makeText(context, R.string.crash_page_report_copied, Toast.LENGTH_LONG).show()
    }
}

private fun restartApp(context: Context) {
    val intent = context.packageManager.getLaunchIntentForPackage(context.packageName)
        ?: Intent(context, MainActivity::class.java)
    intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TASK)

    val flags = PendingIntent.FLAG_CANCEL_CURRENT or
        (if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.M) PendingIntent.FLAG_IMMUTABLE else 0)
    val pendingIntent = PendingIntent.getActivity(context, 0, intent, flags)

    val alarmManager = context.getSystemService(Context.ALARM_SERVICE) as AlarmManager
    alarmManager.set(
        AlarmManager.RTC,
        System.currentTimeMillis() + 200,
        pendingIntent
    )

    (context as? Activity)?.finishAffinity()
    android.os.Process.killProcess(android.os.Process.myPid())
    kotlin.system.exitProcess(0)
}

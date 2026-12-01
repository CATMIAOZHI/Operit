package com.ai.assistance.operit.ui.features.orbit

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.text.format.Formatter
import android.widget.Toast
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.size
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.FilterChip
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Text
import androidx.compose.material.icons.rounded.Build
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.unit.dp
import com.ai.assistance.operit.R
import com.ai.assistance.operit.core.tools.ToolErrorRepository
import com.ai.assistance.operit.ui.common.dynamicui.CardIcons
import com.ai.assistance.operit.ui.features.settings.components.SettingsCard
import com.ai.assistance.operit.ui.features.settings.components.SettingsNavRow
import com.ai.assistance.operit.ui.features.settings.components.SettingsRowDivider
import com.ai.assistance.operit.ui.features.settings.components.SettingsSectionTitle
import com.ai.assistance.operit.ui.features.toolbox.screens.logcat.LogcatExportHelper
import com.ai.assistance.operit.ui.features.toolbox.screens.logcat.ToolErrorExportHelper
import com.ai.assistance.operit.util.AppLogger
import com.ai.assistance.operit.util.HeapSnapshot
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

private enum class LogExport { APP, TOOL_ERRORS }

/** Ranges offered for tool errors, the same as the app's tool-error page: days back, 0 for all. */
private val TOOL_ERROR_RANGES = listOf(
    0 to R.string.tool_errors_all_time,
    1 to R.string.tool_errors_day,
    7 to R.string.tool_errors_week,
    14 to R.string.tool_errors_fortnight,
    30 to R.string.tool_errors_month,
)

/** [warning]: set when the newest log lines may be missing from the file. */
private class SavedLog(val name: String, val uri: Uri, val warning: String? = null)

/**
 * Settings rows that save the app log or the tool-error records to Download/operit, ready to share,
 * in one card under [title] with the rows [before] and [after] them.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun OrbitLogExportSection(
    cardColor: Color,
    title: String,
    icon: androidx.compose.ui.graphics.vector.ImageVector,
    before: @Composable androidx.compose.foundation.layout.ColumnScope.() -> Unit = {},
    after: @Composable androidx.compose.foundation.layout.ColumnScope.() -> Unit = {},
    appLogModifier: Modifier = Modifier,
    toolErrorsModifier: Modifier = Modifier,
) {
    val context = LocalContext.current
    val resources = androidx.compose.ui.platform.LocalResources.current
    val scope = rememberCoroutineScope()
    var running by remember { mutableStateOf<LogExport?>(null) }
    var saved by remember { mutableStateOf<SavedLog?>(null) }
    // Each export asks first; tool errors also pick how far back to go.
    var asking by remember { mutableStateOf<LogExport?>(null) }
    var toolDays by remember { mutableStateOf(0) }
    var toolCount by remember { mutableStateOf<Long?>(null) }

    fun sinceFor(days: Int) = if (days == 0) 0L else System.currentTimeMillis() - days * 86_400_000L

    fun export(kind: LogExport, days: Int) {
        if (running != null) return
        running = kind
        scope.launch {
            try {
                saved = when (kind) {
                    LogExport.APP -> {
                        val result = LogcatExportHelper.exportLogs(context)
                        val uri = result.uri
                        if (!result.success || uri == null) {
                            logToast(context, result.message)
                            null
                        } else SavedLog(
                            result.fileName.orEmpty(), uri,
                            // The full message already ends with the crash-log line.
                            if (!result.complete) result.message else result.crashLogsNote,
                        )
                    }
                    LogExport.TOOL_ERRORS -> {
                        val since = sinceFor(days)
                        if (ToolErrorRepository.getInstance(context).count(null, since) == 0L) {
                            logToast(context, resources.getString(
                                if (days == 0) R.string.orbit_log_export_no_tool_errors
                                else R.string.orbit_log_export_no_tool_errors_range,
                            ))
                            null
                        } else {
                            val result = ToolErrorExportHelper.export(context, null, since)
                            SavedLog(result.name, result.uri)
                        }
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                logToast(context, resources.getString(R.string.orbit_log_export_failed, e.message ?: e.javaClass.simpleName))
            } finally {
                running = null
            }
        }
    }

    Column {
        SettingsSectionTitle(text = title, icon = icon)
        SettingsCard(backgroundColor = cardColor) {
            before()
            LogExportRow(
                modifier = appLogModifier,
                title = stringResource(R.string.orbit_log_export_app),
                icon = "scroll-text",
                running = running == LogExport.APP,
                onClick = { if (running == null) asking = LogExport.APP },
            )
            SettingsRowDivider(inset = false)
            LogExportRow(
                modifier = toolErrorsModifier,
                title = stringResource(R.string.orbit_log_export_tool_errors),
                icon = "file-warning",
                running = running == LogExport.TOOL_ERRORS,
                onClick = { if (running == null) asking = LogExport.TOOL_ERRORS },
            )
            after()
        }
    }

    // How many tool errors the chosen range holds, shown before exporting.
    LaunchedEffect(asking, toolDays) {
        if (asking != LogExport.TOOL_ERRORS) return@LaunchedEffect
        toolCount = null
        toolCount = try {
            ToolErrorRepository.getInstance(context).count(null, sinceFor(toolDays))
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            null
        }
    }

    when (asking) {
        LogExport.APP -> TaskConfirmSheet(
            icon = "scroll-text",
            title = stringResource(R.string.orbit_log_export_app_confirm_title),
            message = stringResource(R.string.orbit_log_export_app_confirm),
            confirmText = stringResource(R.string.orbit_log_export_confirm_ok),
            dismissText = stringResource(R.string.cancel),
            destructive = false,
            onDismiss = { asking = null },
            onConfirm = {
                asking = null
                export(LogExport.APP, 0)
            },
        )
        LogExport.TOOL_ERRORS -> TaskConfirmSheet(
            icon = "file-warning",
            title = stringResource(R.string.orbit_log_export_tool_errors_confirm_title),
            message = stringResource(R.string.orbit_log_export_tool_errors_confirm),
            confirmText = stringResource(R.string.orbit_log_export_confirm_ok),
            dismissText = stringResource(R.string.cancel),
            destructive = false,
            onDismiss = { asking = null },
            onConfirm = {
                asking = null
                export(LogExport.TOOL_ERRORS, toolDays)
            },
            extra = {
                FlowRow(
                    Modifier.fillMaxWidth(),
                    horizontalArrangement = Arrangement.spacedBy(8.dp, androidx.compose.ui.Alignment.CenterHorizontally),
                ) {
                    TOOL_ERROR_RANGES.forEach { (days, label) ->
                        FilterChip(
                            selected = toolDays == days,
                            onClick = { toolDays = days },
                            label = { Text(stringResource(label)) },
                        )
                    }
                }
                Text(
                    text = toolCount?.let { stringResource(R.string.orbit_log_export_tool_errors_count, it) }
                        ?: stringResource(R.string.orbit_log_export_counting),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                )
            },
        )
        null -> Unit
    }

    saved?.let { log ->
        TaskConfirmSheet(
            icon = "file-check",
            title = stringResource(R.string.orbit_log_export_done),
            message = stringResource(R.string.orbit_log_export_done_message, log.name) +
                (log.warning?.let { "\n\n" + it } ?: ""),
            confirmText = stringResource(R.string.orbit_log_export_share),
            dismissText = stringResource(R.string.orbit_log_export_ok),
            destructive = false,
            onDismiss = { saved = null },
            onConfirm = {
                saved = null
                shareLog(context, log)
            },
        )
    }
}

@Composable
private fun LogExportRow(
    title: String, icon: String, running: Boolean, onClick: () -> Unit, modifier: Modifier = Modifier,
) {
    SettingsNavRow(
        modifier = modifier,
        title = title,
        // Only a running export says something under its name, like the other rows on the page.
        subtitle = if (running) stringResource(R.string.orbit_log_export_running) else null,
        icon = CardIcons.get("lucide:$icon"),
        searchable = false,
        onClick = onClick,
        trailing = if (running) ({ CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp) }) else null,
    )
}

private fun shareLog(context: Context, log: SavedLog) {
    try {
        val intent = Intent(Intent.ACTION_SEND).setType("application/zip")
            .putExtra(Intent.EXTRA_STREAM, log.uri)
            .addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        context.startActivity(Intent.createChooser(intent, log.name).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
    } catch (e: Exception) {
        logToast(context, context.getString(R.string.orbit_file_share_failed))
    }
}

private fun logToast(context: Context, message: String) {
    Toast.makeText(context, message, Toast.LENGTH_LONG).show()
}

/**
 * Developer-mode settings row to inspect, export, or manually capture a local heap snapshot.
 * Leaving the page cancels any in-flight zip export so no half-written file stays in Downloads.
 */
@Composable
internal fun OrbitHeapSnapshotRow(modifier: Modifier = Modifier) {
    val context = LocalContext.current
    val resources = androidx.compose.ui.platform.LocalResources.current
    val pageActive = LocalOrbitPageActive.current
    val pageActiveState = rememberUpdatedState(pageActive)
    val scope = rememberCoroutineScope()
    var loaded by remember { mutableStateOf(false) }
    var refreshing by remember { mutableStateOf(false) }
    var snapshot by remember { mutableStateOf<HeapSnapshot.Info?>(null) }
    var capturing by remember { mutableStateOf(false) }
    var exporting by remember { mutableStateOf(false) }
    var exportJob by remember { mutableStateOf<Job?>(null) }
    var sheetOpen by remember { mutableStateOf(false) }
    var recaptureConfirmOpen by remember { mutableStateOf(false) }
    var cancelSheetOpen by remember { mutableStateOf(false) }
    var exported by remember { mutableStateOf<HeapSnapshot.Exported?>(null) }

    suspend fun refreshLatest(): HeapSnapshot.Info? {
        val latest = withContext(Dispatchers.IO) {
            runCatching { HeapSnapshot.latest(context.applicationContext) }.getOrNull()
        }
        snapshot = latest
        loaded = true
        return latest
    }

    LaunchedEffect(pageActive) {
        if (pageActive) {
            refreshLatest()
        } else {
            // Pushing a subpage or dismissing the settings card keeps this composable alive
            // during transitions; cancel in-flight export and hide sheets so nothing pops over
            // another page.
            exportJob?.cancel()
            sheetOpen = false
            recaptureConfirmOpen = false
            cancelSheetOpen = false
            exported = null
        }
    }

    fun startCapture() {
        if (capturing || exporting || refreshing) return
        capturing = true
        scope.launch {
            try {
                val result = withContext(Dispatchers.IO) {
                    HeapSnapshot.captureNow(context.applicationContext)
                }
                when (result) {
                    is HeapSnapshot.CaptureResult.Saved -> {
                        snapshot = result.info
                        val size = Formatter.formatShortFileSize(context, result.info.heapUsedBytes)
                        logToast(context, resources.getString(R.string.orbit_heap_snapshot_captured, size))
                    }
                    HeapSnapshot.CaptureResult.NoSpace -> {
                        refreshLatest()
                        logToast(context, resources.getString(R.string.orbit_heap_snapshot_no_space))
                    }
                    is HeapSnapshot.CaptureResult.Failed -> {
                        refreshLatest()
                        logToast(context, resources.getString(R.string.orbit_heap_snapshot_capture_failed, result.reason))
                    }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                AppLogger.e("OrbitHeapSnapshotRow", "Failed to capture heap snapshot", e)
                refreshLatest()
                logToast(context, resources.getString(R.string.orbit_heap_snapshot_capture_failed, e.javaClass.simpleName))
            } finally {
                capturing = false
            }
        }
    }

    fun startExport(info: HeapSnapshot.Info) {
        if (capturing || exporting || refreshing) return
        exporting = true
        exportJob = scope.launch {
            var done: HeapSnapshot.Exported? = null
            try {
                withContext(Dispatchers.IO) {
                    val job = coroutineContext[Job]
                    done = HeapSnapshot.export(context.applicationContext, info) { job?.ensureActive() }
                }
                if (pageActiveState.value) exported = done
            } catch (e: CancellationException) {
                if (pageActiveState.value) done?.let { exported = it }
                throw e
            } catch (e: Exception) {
                AppLogger.e("OrbitHeapSnapshotRow", "Failed to export heap snapshot", e)
                val stillExists = withContext(Dispatchers.IO) { info.file.isFile }
                if (!stillExists) {
                    refreshLatest()
                    logToast(context, resources.getString(R.string.orbit_heap_snapshot_stale))
                } else {
                    logToast(context, resources.getString(R.string.crash_page_heap_failed))
                }
            } finally {
                exporting = false
                cancelSheetOpen = false
                exportJob = null
            }
        }
    }

    fun openSheetFresh() {
        if (!loaded || capturing || exporting || refreshing) return
        refreshing = true
        scope.launch {
            try {
                refreshLatest()
                if (pageActiveState.value) sheetOpen = true
            } finally {
                refreshing = false
            }
        }
    }

    val current = snapshot
    val subtitle = when {
        capturing -> stringResource(R.string.orbit_heap_snapshot_capturing)
        exporting -> stringResource(R.string.crash_page_heap_exporting)
        !loaded -> null
        current != null -> stringResource(
            R.string.orbit_heap_snapshot_saved_subtitle,
            HeapSnapshot.formatTakenAt(current.takenAt),
            Formatter.formatShortFileSize(context, current.heapUsedBytes),
        )
        else -> stringResource(R.string.orbit_heap_snapshot_empty_subtitle)
    }
    val busy = capturing || exporting

    SettingsNavRow(
        modifier = modifier,
        title = stringResource(R.string.orbit_heap_snapshot_row),
        subtitle = subtitle,
        icon = CardIcons.get("lucide:cpu"),
        searchable = false,
        onClick = {
            when {
                !loaded || capturing || refreshing -> Unit
                exporting -> cancelSheetOpen = true
                else -> openSheetFresh()
            }
        },
        trailing = if (busy) ({ CircularProgressIndicator(Modifier.size(18.dp), strokeWidth = 2.dp) }) else null,
    )

    if (pageActive && sheetOpen && !busy) {
        if (current != null) {
            val timeText = HeapSnapshot.formatTakenAt(current.takenAt)
            val sizeText = Formatter.formatShortFileSize(context, current.heapUsedBytes)
            TaskConfirmSheet(
                icon = "cpu",
                title = stringResource(R.string.orbit_heap_snapshot_row),
                message = stringResource(R.string.orbit_heap_snapshot_sheet_body, timeText, sizeText),
                confirmText = stringResource(R.string.crash_page_heap_export),
                dismissText = stringResource(R.string.cancel),
                destructive = false,
                extra = {
                    OutlinedButton(
                        onClick = {
                            sheetOpen = false
                            recaptureConfirmOpen = true
                        },
                    ) {
                        Text(stringResource(R.string.orbit_heap_snapshot_recapture))
                    }
                },
                onDismiss = { sheetOpen = false },
                onConfirm = {
                    sheetOpen = false
                    startExport(current)
                },
            )
        } else {
            TaskConfirmSheet(
                icon = "cpu",
                title = stringResource(R.string.orbit_heap_snapshot_capture_title),
                message = stringResource(R.string.orbit_heap_snapshot_capture_body),
                confirmText = stringResource(R.string.orbit_heap_snapshot_capture_now),
                dismissText = stringResource(R.string.cancel),
                destructive = false,
                onDismiss = { sheetOpen = false },
                onConfirm = {
                    sheetOpen = false
                    startCapture()
                },
            )
        }
    }

    if (pageActive && recaptureConfirmOpen && !busy) {
        TaskConfirmSheet(
            icon = "cpu",
            title = stringResource(R.string.orbit_heap_snapshot_recapture_title),
            message = stringResource(R.string.orbit_heap_snapshot_recapture_body),
            confirmText = stringResource(R.string.orbit_heap_snapshot_capture_now),
            dismissText = stringResource(R.string.cancel),
            destructive = false,
            onDismiss = { recaptureConfirmOpen = false },
            onConfirm = {
                recaptureConfirmOpen = false
                startCapture()
            },
        )
    }

    if (pageActive && cancelSheetOpen && exporting) {
        TaskConfirmSheet(
            icon = "cpu",
            title = stringResource(R.string.orbit_heap_snapshot_exporting_title),
            message = stringResource(R.string.crash_page_heap_exporting),
            confirmText = stringResource(R.string.orbit_heap_snapshot_cancel_export),
            dismissText = stringResource(R.string.orbit_log_export_ok),
            destructive = true,
            onDismiss = { cancelSheetOpen = false },
            onConfirm = {
                cancelSheetOpen = false
                exportJob?.cancel()
            },
        )
    }

    if (pageActive) exported?.let { saved ->
        val message = saved.folder?.let {
            stringResource(R.string.crash_page_heap_saved_at, "$it/${saved.fileName}")
        } ?: stringResource(R.string.crash_page_heap_saved, saved.fileName)
        TaskConfirmSheet(
            icon = "file-check",
            title = stringResource(R.string.orbit_heap_snapshot_export_done),
            message = message,
            confirmText = stringResource(R.string.crash_page_heap_share),
            dismissText = stringResource(R.string.orbit_log_export_ok),
            destructive = false,
            onDismiss = { exported = null },
            onConfirm = {
                exported = null
                shareLog(context, SavedLog(saved.fileName, saved.uri))
            },
        )
    }
}

package com.ai.assistance.operit.ui.features.orbit

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.ai.assistance.operit.R
import com.ai.assistance.operit.core.tools.ToolCallRepairLogger
import com.ai.assistance.operit.core.tools.ToolCallRepairRouter
import com.ai.assistance.operit.ui.features.settings.components.SettingsAlertDialog
import com.ai.assistance.operit.ui.features.settings.components.SettingsDialogTextButton
import java.text.DateFormat
import java.util.Date
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.flow.collectLatest
import org.json.JSONObject

@Composable
internal fun ToolRepairPanel(modifier: Modifier = Modifier) {
    val context = LocalContext.current
    var page by rememberSaveable { mutableStateOf(0) }
    var refresh by remember { mutableStateOf(0) }
    var data by remember { mutableStateOf<ToolCallRepairLogger.Page?>(null) }
    var loading by remember { mutableStateOf(true) }
    var failure by remember { mutableStateOf<String?>(null) }
    var detail by remember { mutableStateOf<String?>(null) }
    val listState = rememberLazyListState()
    var previousPage by rememberSaveable { mutableStateOf(page) }
    val dateFormat = remember { DateFormat.getDateTimeInstance(DateFormat.SHORT, DateFormat.MEDIUM) }
    LaunchedEffect(page, refresh) {
        loading = true
        failure = null
        if (previousPage != page) {
            data = null
            // Only asked for, never waited for: the list leaves the screen until the page is read.
            listState.requestScrollToItem(0)
        }
        previousPage = page
        ToolCallRepairLogger.changes.collectLatest {
            try {
                data = ToolCallRepairLogger.load(context, page)
                failure = null
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                failure = e.message ?: e.javaClass.simpleName
            } finally {
                loading = false
            }
        }
    }
    val header: @Composable () -> Unit = {
        Column {
            Text(stringResource(R.string.tool_repairs_scope), style = MaterialTheme.typography.bodySmall)
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween,
                verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.tool_repairs_total, data?.total ?: 0))
                TextButton(enabled = !loading, onClick = { refresh++ }) {
                    Text(stringResource(R.string.tool_repairs_refresh))
                }
            }
        }
    }

    Column(modifier.padding(horizontal = 16.dp), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (loading) LinearProgressIndicator(Modifier.fillMaxWidth().height(4.dp))
        else Spacer(Modifier.height(4.dp))
        failure?.let {
            Text(it, color = MaterialTheme.colorScheme.error, maxLines = 3, overflow = TextOverflow.Ellipsis)
        }
        val snapshot = data
        if (snapshot == null) {
            // The list waits for its records: shown without them, it would forget how far it was scrolled.
            Column(Modifier.weight(1f).verticalScroll(rememberScrollState())) { header() }
        } else LazyColumn(Modifier.weight(1f), state = listState) {
            // The header scrolls away with the records, so a short window still has room for them.
            item(key = "header") { header() }
            if (!loading && failure == null && snapshot.total == 0) {
                item { Text(stringResource(R.string.tool_repairs_empty)) }
            }
            itemsIndexed(snapshot.records) { _, raw ->
                val record = remember(raw) { runCatching { JSONObject(raw) }.getOrNull() }
                Column(Modifier.fillMaxWidth().clickable(enabled = !loading) { detail = raw }
                    .padding(vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                    if (record == null) {
                        Text(stringResource(R.string.tool_repairs_invalid_record))
                    } else {
                        Text("${record.optString("originalToolName")} → ${record.optString("targetToolName")}",
                            style = MaterialTheme.typography.titleSmall)
                        Text(dateFormat.format(Date(record.optLong("occurredAt"))),
                            style = MaterialTheme.typography.labelSmall)
                        val rules = record.optJSONArray("rules")?.let { array ->
                            (0 until array.length()).map { array.optString(it) }
                        } ?: listOf(record.optString("rule"))
                        rules.forEach { rule ->
                            val label = when (rule) {
                                ToolCallRepairRouter.READ_FILE_LINE_RANGE -> R.string.tool_repairs_line_range
                                ToolCallRepairRouter.TERMINAL_SEPARATOR -> R.string.tool_repairs_separator
                                ToolCallRepairRouter.TERMINAL_TIMEOUT -> R.string.tool_repairs_timeout
                                ToolCallRepairRouter.TERMINAL_PROXY_YIELD -> R.string.tool_repairs_proxy_yield
                                ToolCallRepairRouter.REDUNDANT_PACKAGE_NAME -> R.string.tool_repairs_package
                                ToolCallRepairRouter.PROXY_FLATTENED_TOOL_NAME -> R.string.tool_repairs_flattened_proxy
                                ToolCallRepairRouter.MEMORY_ARGUMENT_ALIAS -> R.string.tool_repairs_memory_argument
                                ToolCallRepairRouter.MEMORY_FINISH_ALIAS -> R.string.tool_repairs_memory_finish
                                ToolCallRepairRouter.SPILLED_PARAMETER -> R.string.tool_repairs_spilled_parameter
                                ToolCallRepairRouter.ACTION_IN_TOOL_NAME -> R.string.tool_repairs_action_in_name
                                ToolCallRepairRouter.TERMINAL_PROXY_TIMEOUT -> R.string.tool_repairs_proxy_timeout
                                ToolCallRepairRouter.REDUNDANT_PARAMS_TOOL_NAME -> R.string.tool_repairs_params_tool_name
                                ToolCallRepairRouter.WRITE_FILE_NEW_ALIAS -> R.string.tool_repairs_write_file_new
                                ToolCallRepairRouter.LEGACY_TERMINAL_NAME -> R.string.tool_repairs_legacy_terminal
                                ToolCallRepairRouter.BUILTIN_AS_PACKAGE -> R.string.tool_repairs_builtin_as_package
                                ToolCallRepairRouter.MEMORY_ACTION_IN_ARGUMENTS -> R.string.tool_repairs_memory_action_in_arguments
                                else -> null
                            }
                            Text(if (label == null) rule else stringResource(label))
                        }
                        Text(stringResource(R.string.tool_errors_parameters,
                            record.optJSONArray("parameterNames")?.let { array ->
                                (0 until array.length()).joinToString { array.optString(it) }
                            }.orEmpty()), maxLines = 2, overflow = TextOverflow.Ellipsis)
                    }
                }
                HorizontalDivider()
            }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            TextButton(enabled = !loading && page > 0, onClick = {
                page--
            }) { Text(stringResource(R.string.tool_errors_previous)) }
            Text(stringResource(R.string.tool_errors_page, page + 1,
                (((data?.total ?: 0) + ToolCallRepairLogger.PAGE_SIZE - 1) / ToolCallRepairLogger.PAGE_SIZE).coerceAtLeast(1)))
            TextButton(enabled = !loading && (page + 1L) * ToolCallRepairLogger.PAGE_SIZE < (data?.total ?: 0),
                onClick = { page++ }) { Text(stringResource(R.string.tool_errors_next)) }
        }
    }
    detail?.let { raw ->
        SettingsAlertDialog(onDismissRequest = { detail = null },
            title = { Text(stringResource(R.string.tool_repairs_title)) },
            text = { SelectionContainer {
                LazyColumn(Modifier.heightIn(max = 480.dp)) {
                    item { Text(runCatching { JSONObject(raw).toString(2) }.getOrDefault(raw)) }
                }
            } },
            confirmButton = { SettingsDialogTextButton(onClick = { detail = null }) {
                Text(stringResource(R.string.tool_errors_close))
            } })
    }
}

package com.ai.assistance.operit.ui.features.chat.components.part

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyListScope
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import com.ai.assistance.operit.R
import com.ai.assistance.operit.data.model.ToolExecutionState
import com.ai.assistance.operit.ui.common.markdown.TranscriptMarkdownDocument
import com.ai.assistance.operit.ui.features.chat.components.rawChunks
import com.ai.assistance.operit.ui.features.orbit.DONE_GREEN
import com.ai.assistance.operit.ui.features.orbit.OrbitModalBottomSheet
import com.ai.assistance.operit.ui.features.orbit.OrbitStatusPill
import com.ai.assistance.operit.ui.features.orbit.OrbitSteps
import com.ai.assistance.operit.ui.features.orbit.orbitDevCopy
import com.ai.assistance.operit.ui.features.orbit.orbitIcon
import com.ai.assistance.operit.ui.features.orbit.toolLabel
import com.ai.assistance.operit.util.markdown.MarkdownProcessorType
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * The call whose details are open. Kept outside its line: a list that follows a running reply
 * takes the line off the screen, and the details have to stay.
 */
internal object DevToolSheetHost {
    data class Request(val call: DevToolCall, val persisted: PersistedToolExecution?, val live: Boolean)

    var request by mutableStateOf<Request?>(null)
        private set

    fun open(next: Request) { request = next }

    /** Shows [next] in place of [shown], unless something else was opened meanwhile. */
    fun update(shown: Request, next: Request) { if (request === shown && next != shown) request = next }

    fun close() { request = null }
}

/**
 * The call as its message [document] has it now: its arguments may have grown and its result may
 * have come, whether its line is on the screen or not.
 */
internal fun DevToolSheetHost.Request.followedIn(document: TranscriptMarkdownDocument): DevToolSheetHost.Request {
    val place = call.index?.let(document.invocationIndices::indexOf)?.takeIf { it >= 0 } ?: call.node
    val content = place?.let(document.nodes::getOrNull)?.takeIf { it.type == MarkdownProcessorType.XML_BLOCK }?.content
    val index = place?.let(document.invocationIndices::getOrNull)
    val now = content?.let { devToolCall(it, call.scopeId, index, place) }
    // A retry can put something else in its place; the details then stay as they were.
    return if (now == null || now.rawName != call.rawName) copy(live = document.live)
    else DevToolSheetHost.Request(now, index?.let { document.toolExecutions[it] } ?: persisted, document.live)
}

/** One argument, or one field of a result. */
internal class DevToolField(val name: String, val text: String) {
    /** Fits beside its name. */
    val short = '\n' !in text && text.length <= 40
    /** Its beginning, or null when all of it can be shown at once. */
    val head: String? = run {
        var end = 0
        repeat(HEAD_LINES) {
            if (end >= 0) end = text.indexOf('\n', if (it == 0) 0 else end + 1)
        }
        val cut = minOf(if (end < 0) text.length else end, HEAD_CHARS)
        // A few more words are shown at once rather than behind a button.
        if (text.length - cut < 80) null else text.take(cut).trimEnd()
    }
    /** All of it, in pieces a list can hold. Made with the field, which is not made on the main thread. */
    val parts: List<String> = if (head == null) listOf(text) else rawChunks(text)

    private companion object {
        const val HEAD_LINES = 14
        const val HEAD_CHARS = 1200
    }
}

private val prettyJson = Json { prettyPrint = true }

private fun JsonElement.written(): String = when (this) {
    is JsonNull -> ""
    is JsonPrimitive -> content
    else -> prettyJson.encodeToString(JsonElement.serializer(), this)
}

/** A result by its fields, the long ones (what was read or printed) first. Null when it is not data. */
internal fun devToolResultFields(result: String, params: List<Pair<String, String>>): List<DevToolField>? {
    val start = result.trimStart().firstOrNull()
    if (start != '{' && start != '[') return null
    val data = runCatching { Json.parseToJsonElement(result) }.getOrNull() ?: return null
    if (data is JsonArray) return listOf(DevToolField("", data.written()))
    return (data as? JsonObject)?.entries
        ?.filter { it.key != "__type" }
        ?.map { it.key to it.value.written() }
        // Nothing to read, or only what was asked said again.
        ?.filter { (name, text) -> text.isNotBlank() && params.none { it.first == name && it.second == text } }
        ?.map { (name, text) -> DevToolField(name, text) }
        ?.sortedBy { it.short }
}

private class DevToolDiff(val path: String, val text: String) {
    val parts = rawChunks(text.trimEnd())
    val changes = text.lineSequence().let { lines -> "+${lines.count { it.startsWith("+") }}  −${lines.count { it.startsWith("-") }}" }
}

private class DevToolContent(
    val params: List<DevToolField>,
    /** Empty when nothing came back. */
    val result: List<DevToolField>,
    val diff: DevToolDiff?,
    /** The result as it came, when [result] or [diff] says it differently. */
    val raw: DevToolField?,
)

private fun contentOf(call: DevToolCall, result: String, success: Boolean): DevToolContent {
    val params = OrbitSteps.byWeight(call.params.filter { it.second.isNotEmpty() }).map { (name, text) -> DevToolField(name, text) }
    val diff = parseFileDiffResult(call.name, result, success)?.let { DevToolDiff(it.path, it.diffContent) }
    // A result with nothing to tidy is shown as it came.
    val fields = if (success && diff == null) devToolResultFields(result, call.params)?.takeIf { it.isNotEmpty() } else null
    val whole = DevToolField("", result.trim())
    return DevToolContent(
        params = params,
        result = fields ?: if (result.isBlank() || diff != null) emptyList() else listOf(whole),
        diff = diff,
        raw = whole.takeIf { fields != null || diff != null },
    )
}

/** What a copy of [fields] holds: all of them, each after its name. */
private fun written(fields: List<DevToolField>): String =
    fields.singleOrNull()?.text ?: fields.joinToString("\n") { "${it.name}: ${it.text}" }

/**
 * The details of the call open in [DevToolSheetHost], if any: what went in and what came back.
 * They go on with the call's message, which [documentOf] has by its time; [version] says it changed.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun DevToolSheet(version: Int, documentOf: (Long) -> TranscriptMarkdownDocument?) {
    val request = DevToolSheetHost.request ?: return
    val call = request.call
    LaunchedEffect(call.scopeId, call.node, version) {
        val document = call.scopeId?.toLongOrNull()?.let(documentOf) ?: return@LaunchedEffect
        val shown = DevToolSheetHost.request ?: return@LaunchedEffect
        DevToolSheetHost.update(shown, withContext(Dispatchers.Default) { shown.followedIn(document) })
    }
    val context = LocalContext.current
    val colors = MaterialTheme.colorScheme
    val now = call.index?.let { rememberToolExecution(call.scopeId, it, request.persisted, request.live, call.name) }
    // The live record of a call goes away some time after its run; what was shown then stays.
    val seen = remember(call.scopeId, call.node) { arrayOfNulls<ToolExecution>(1) }
    if (now?.state != null) seen[0] = now
    val execution = seen[0] ?: now
    val result = rememberDevToolResult(execution)
    val status = rememberDevToolStatus(call, execution, request.live, result)
    val success = execution?.success == true
    val content by produceState<DevToolContent?>(null, call, result, success) {
        value = withContext(Dispatchers.Default) { contentOf(call, result, success) }
    }
    var raw by remember(call.scopeId, call.node) { mutableStateOf(false) }
    val open = remember(call.scopeId, call.node) { mutableStateMapOf<String, Boolean>() }
    OrbitModalBottomSheet(
        onDismissRequest = DevToolSheetHost::close,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
    ) {
        Column(Modifier.fillMaxWidth()) {
            Row(Modifier.fillMaxWidth().padding(start = 20.dp, end = 20.dp, bottom = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                Surface(shape = CircleShape, color = colors.surfaceContainerHighest, modifier = Modifier.size(44.dp)) {
                    Box(contentAlignment = Alignment.Center) {
                        Icon(orbitIcon(devToolIcon(call.name)), contentDescription = null, tint = colors.onSurface, modifier = Modifier.size(22.dp))
                    }
                }
                Spacer(Modifier.width(14.dp))
                Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
                    val label = toolLabel(call.name)
                    Text(label, style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.semantics { heading() })
                    if (label != call.name) Text(call.name, style = MaterialTheme.typography.labelMedium,
                        fontFamily = FontFamily.Monospace, color = colors.onSurfaceVariant)
                }
            }
            if (status != null) FlowRow(
                Modifier.fillMaxWidth().padding(start = 20.dp, end = 20.dp, bottom = 4.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp), itemVerticalAlignment = Alignment.CenterVertically,
            ) {
                OrbitStatusPill(status.label, status.tint)
                if (status.note.isNotEmpty() && status.note != stringResource(status.label)) {
                    Text(status.note, style = MaterialTheme.typography.labelMedium, color = colors.onSurfaceVariant)
                }
            }
            execution?.review?.let { review ->
                Box(Modifier.padding(horizontal = 20.dp, vertical = 4.dp)) {
                    PermissionReviewLifecycleDisplay(review, enableDialogs = true, indent = 0.dp)
                }
            }
            val shown = content
            // Read before the list: its builder cannot ask for strings.
            val paramsTitle = stringResource(R.string.tool_call_parameters)
            val resultTitle = stringResource(R.string.orbit_step_returned)
            val noParams = stringResource(R.string.orbit_dev_tool_no_params)
            val ended = status == null || execution?.state == ToolExecutionState.COMPLETED || execution?.state == ToolExecutionState.NOT_EXECUTED
            val noResult = stringResource(if (ended) R.string.orbit_dev_tool_no_result else R.string.orbit_dev_tool_pending)
            val failed = execution?.state != null && result.isNotEmpty() && !success
            LazyColumn(
                Modifier.fillMaxWidth().weight(1f, fill = false).heightIn(min = 160.dp),
                contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = 28.dp),
            ) {
                if (shown == null) return@LazyColumn
                item("params") {
                    DevSectionTitle(paramsTitle, copy = shown.params.takeIf { it.isNotEmpty() }?.let { fields ->
                        { orbitDevCopy(context, written(fields)) }
                    })
                }
                if (shown.params.isEmpty()) item("no-params") { DevNothing(noParams) }
                // The first says what the call was for, so it gets its own card however short it is.
                else fields("param", listOf(shown.params.first()) + shown.params.drop(1).filterNot { it.short },
                    shown.params.drop(1).filter { it.short }, open)
                item("result") {
                    DevSectionTitle(resultTitle, copy = if (result.isBlank()) null else {
                        { orbitDevCopy(context, if (raw || shown.raw == null) result else shown.diff?.text ?: written(shown.result)) }
                    }, raw = raw.takeIf { shown.raw != null }, onRaw = { raw = !raw })
                }
                val asItCame = shown.raw?.takeIf { raw }
                when {
                    asItCame != null -> fields("raw", listOf(asItCame), emptyList(), open)
                    shown.diff != null -> diff(shown.diff)
                    shown.result.isEmpty() -> item("no-result") { DevNothing(noResult) }
                    else -> fields("result", shown.result.filterNot { it.short }, shown.result.filter { it.short }, open, failed)
                }
            }
        }
    }
}

@Composable
private fun DevSectionTitle(title: String, copy: (() -> Unit)?, raw: Boolean? = null, onRaw: () -> Unit = {}) {
    Row(Modifier.fillMaxWidth().padding(start = 4.dp, top = 8.dp).heightIn(min = 44.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(title, style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold,
            modifier = Modifier.weight(1f).semantics { heading() })
        if (raw != null) TextButton(onClick = onRaw) {
            Text(stringResource(if (raw) R.string.orbit_dev_tool_tidy else R.string.orbit_dev_tool_raw))
        }
        if (copy != null) IconButton(onClick = copy) {
            Icon(orbitIcon("copy"), contentDescription = stringResource(R.string.copy) + " " + title,
                tint = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.size(18.dp))
        }
    }
}

@Composable
private fun DevNothing(text: String) {
    Text(text, style = MaterialTheme.typography.bodyMedium, color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(start = 4.dp, bottom = 8.dp))
}

/** Each of [long] in a card of its own, folded when it is long, then the [short] ones together. */
private fun LazyListScope.fields(
    section: String,
    long: List<DevToolField>,
    short: List<DevToolField>,
    open: MutableMap<String, Boolean>,
    failed: Boolean = false,
) {
    long.forEachIndexed { place, field ->
        val id = "$section:$place:${field.name}"
        val head = field.head
        if (head == null || open[id] != true) {
            item(id) {
                DevCard(first = true, last = true, failed) {
                    DevFieldName(field.name)
                    DevCode(head ?: field.text)
                    if (head != null) DevFold(open = false) { open[id] = true }
                }
            }
        } else {
            // A long log in one piece would hold up the list, so it is drawn in parts that read as one card.
            val parts = field.parts
            items(parts.size, key = { "$id:$it" }) { part ->
                DevCard(first = part == 0, last = part == parts.lastIndex, failed) {
                    if (part == 0) {
                        DevFieldName(field.name)
                        DevFold(open = true) { open[id] = false }
                    }
                    DevCode(parts[part])
                    if (part == parts.lastIndex) DevFold(open = true) { open[id] = false }
                }
            }
        }
    }
    if (short.isNotEmpty()) item("$section:short") {
        DevCard(first = true, last = true, failed) {
            short.forEach { field ->
                Row(Modifier.fillMaxWidth().padding(vertical = 3.dp), horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                    if (field.name.isNotEmpty()) Text(field.name, style = MaterialTheme.typography.bodySmall,
                        color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.weight(0.4f))
                    SelectionContainer(Modifier.weight(0.6f)) {
                        Text(field.text, style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
                    }
                }
            }
        }
    }
}

private fun LazyListScope.diff(diff: DevToolDiff) {
    val parts = diff.parts
    item("diff:path") {
        Column(Modifier.padding(start = 4.dp, bottom = 8.dp), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(diff.path, style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace)
            Text(stringResource(R.string.orbit_dev_tool_changes, diff.changes), style = MaterialTheme.typography.labelMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
    items(parts.size, key = { "diff:$it" }) { part ->
        val removed = MaterialTheme.colorScheme.error
        DevCard(first = part == 0, last = part == parts.lastIndex) {
            DevCode(remember(parts[part], removed) { diffText(parts[part], DONE_GREEN, removed) })
        }
    }
}

private fun diffText(text: String, added: Color, removed: Color): AnnotatedString = buildAnnotatedString {
    text.split('\n').forEachIndexed { index, line ->
        if (index > 0) append('\n')
        val color = when {
            line.startsWith("+") -> added
            line.startsWith("-") -> removed
            else -> null
        }
        if (color == null) append(line)
        else withStyle(SpanStyle(color = color, background = color.copy(alpha = 0.1f))) { append(line) }
    }
}

/** A quiet card, or a slice of one that is too long for one item of the list. */
@Composable
internal fun DevCard(first: Boolean, last: Boolean, failed: Boolean = false, content: @Composable () -> Unit) {
    val top = if (first) 16.dp else 0.dp
    val bottom = if (last) 16.dp else 0.dp
    Surface(
        shape = RoundedCornerShape(top, top, bottom, bottom),
        color = if (failed) MaterialTheme.colorScheme.errorContainer.copy(alpha = 0.45f) else MaterialTheme.colorScheme.surfaceContainerHighest.copy(alpha = 0.6f),
        modifier = Modifier.fillMaxWidth().padding(bottom = if (last) 8.dp else 0.dp),
    ) {
        Column(Modifier.padding(start = 14.dp, end = 14.dp, top = if (first) 12.dp else 0.dp, bottom = if (last) 12.dp else 0.dp)) { content() }
    }
}

@Composable
private fun DevFieldName(name: String) {
    if (name.isNotEmpty()) Text(name, style = MaterialTheme.typography.labelMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant, modifier = Modifier.padding(bottom = 4.dp))
}

@Composable
internal fun DevCode(text: String) = DevCode(AnnotatedString(text))

@Composable
private fun DevCode(text: AnnotatedString) {
    SelectionContainer {
        Text(text, style = MaterialTheme.typography.bodySmall, fontFamily = FontFamily.Monospace, modifier = Modifier.fillMaxWidth())
    }
}

@Composable
internal fun DevFold(open: Boolean, onClick: () -> Unit) {
    TextButton(onClick = onClick, contentPadding = PaddingValues(horizontal = 0.dp)) {
        Text(stringResource(if (open) R.string.common_collapse else R.string.orbit_show_all))
    }
}

package com.ai.assistance.operit.ui.features.chat.components.part

import androidx.compose.animation.AnimatedVisibility
import androidx.compose.animation.animateContentSize
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.animation.expandVertically
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.shrinkVertically
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.clickable
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableLongStateOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import com.ai.assistance.operit.R
import com.ai.assistance.operit.data.model.ToolExecutionState
import com.ai.assistance.operit.ui.common.markdown.LocalDevNode
import com.ai.assistance.operit.ui.common.markdown.LocalToolLead
import com.ai.assistance.operit.ui.common.markdown.StreamMarkdownRenderer
import com.ai.assistance.operit.ui.common.markdown.StreamMarkdownRendererState
import com.ai.assistance.operit.ui.features.orbit.DONE_GREEN
import com.ai.assistance.operit.ui.features.orbit.OrbitSteps
import com.ai.assistance.operit.ui.features.orbit.orbitIcon
import com.ai.assistance.operit.ui.permissions.PermissionReviewStatus
import com.ai.assistance.operit.util.ChatMarkupRegex
import com.ai.assistance.operit.util.ChatUtils
import kotlinx.coroutines.delay

/** One tool call as Orbit's developer view shows it. */
@Immutable
internal data class DevToolCall(
    /** The message the call stands in. */
    val scopeId: String?,
    /** Its place among the message's calls; null while it is still being written. */
    val index: Int?,
    /** The place of its block in the message, which it keeps from its first letter on. */
    val node: Int?,
    /** As the model wrote it. */
    val rawName: String,
    /** The tool it reaches. */
    val name: String,
    val params: List<Pair<String, String>>,
    val closed: Boolean,
)

private val paramStart = Regex("<param\\s+name\\s*=\\s*(?:\"([^\"]+)\"|'([^']+)')\\s*>", RegexOption.IGNORE_CASE)
private const val PARAM_END = "</param>"
private const val CDATA = "<![CDATA["
private const val CDATA_END = "]]>"

/** The arguments written so far, as they stand in the markup; the last one may still be growing. */
private fun writtenParams(content: String): List<Pair<String, String>> = buildList {
    var at = 0
    while (true) {
        val start = paramStart.find(content, at) ?: break
        val from = start.range.last + 1
        val opened = (from until content.length).firstOrNull { !content[it].isWhitespace() }?.takeIf { content.startsWith(CDATA, it) }
        // Marked as plain text, it may hold closing tags of its own.
        val closed = if (opened == null) from else content.indexOf(CDATA_END, opened + CDATA.length)
        val end = if (closed < 0) -1 else content.indexOf(PARAM_END, closed, ignoreCase = true)
        val value = if (end >= 0) content.substring(from, end) else {
            // Without the start of a closing tag that is only half there.
            val rest = content.substring(from)
            val cut = rest.lastIndexOf('<')
            if (cut >= 0 && PARAM_END.startsWith(rest.substring(cut))) rest.substring(0, cut) else rest
        }
        add(start.groupValues[1].ifEmpty { start.groupValues[2] } to value.trim().removePrefix(CDATA).removeSuffix(CDATA_END))
        if (end < 0) break
        at = end + PARAM_END.length
    }
}

private fun List<Pair<String, String>>.decoded() = map { (name, value) -> name to value.decodeToolXmlText() }

/** The arguments written so far, as the tool gets them. */
internal fun devToolParams(content: String): List<Pair<String, String>> = writtenParams(content).decoded()

internal fun devToolCall(content: String, scopeId: String?, index: Int?, node: Int? = null): DevToolCall {
    val rawName = ChatMarkupRegex.nameAttr.find(content)?.groupValues?.get(1).orEmpty()
    val markup = writtenParams(content)
    val written = markup.decoded()
    // It reads a proxy's arguments out of the markup itself.
    val reached = resolveToolRequestPresentation(rawName, markup.toMap())
    // A call through the package proxy reads as the tool it reached, once that much is written.
    val direct = rawName != "package_proxy" && rawName != "proxy"
    return DevToolCall(
        scopeId = scopeId,
        index = index,
        node = node,
        rawName = rawName,
        name = reached.toolName,
        params = if (direct || reached.forwardedParams.isEmpty()) written else reached.forwardedParams.toList(),
        closed = isXmlFullyClosedForRendering(content),
    )
}

/** A picture for the kind of tool. */
internal fun devToolIcon(name: String): String {
    val tool = name.substringAfterLast(':').lowercase()
    fun has(vararg words: String) = words.any { it in tool }
    return when {
        has("terminal", "shell", "exec", "command") -> "square-terminal"
        has("agent") || tool == "task" -> "bot"
        has("memory", "recall") -> "brain"
        has("package", "skill") -> "package"
        has("browser", "web", "visit", "http", "download") -> "globe"
        has("search", "find", "grep", "query") -> "search"
        has("write", "edit", "create_file", "apply_file") -> "file-pen"
        has("file", "read", "folder", "directory") -> "file-text"
        has("mail") -> "mail"
        has("calendar", "schedule") -> "calendar"
        has("image", "picture", "screenshot") -> "image"
        has("sleep", "wait") -> "hourglass"
        has("tap", "swipe", "click", "ui_", "app") -> "smartphone"
        has("database", "sql") -> "database"
        else -> "wrench"
    }
}

/** How a call stands now, in a word or a time and a sign. */
internal class DevToolStatus(
    val label: Int,
    val tint: Color,
    /** Null while [busy]. */
    val icon: String?,
    /** What stands next to the sign: how long it took, or why it waits. */
    val note: String,
    val busy: Boolean = false,
)

/** The state of [call], or null when nothing is known of it, such as one cut off before it ran. */
@Composable
internal fun rememberDevToolStatus(
    call: DevToolCall,
    execution: ToolExecution?,
    live: Boolean,
    /** What came back, once it did. */
    result: String,
): DevToolStatus? {
    val context = LocalContext.current
    val colors = MaterialTheme.colorScheme
    val running = execution?.live?.takeIf { execution.state == ToolExecutionState.RUNNING }
    var elapsed by remember(running?.startedAtElapsedMs) { mutableLongStateOf(resolveElapsedMs(running)) }
    LaunchedEffect(running?.startedAtElapsedMs) {
        while (running != null) {
            elapsed = resolveElapsedMs(running)
            delay(100L)
        }
    }
    val took = execution?.durationMs?.let { formatToolExecutionDuration(context, it) }.orEmpty()
    return when (execution?.state) {
        null ->
            if (!live) null
            else if (call.closed) DevToolStatus(R.string.tool_waiting_execution, colors.onSurfaceVariant, null, "", busy = true)
            else DevToolStatus(R.string.orbit_dev_tool_writing, colors.onSurfaceVariant, null, "", busy = true)
        ToolExecutionState.WAITING_AUTHORIZATION -> {
            val label = if (execution.review?.status == PermissionReviewStatus.IN_PROGRESS) R.string.tool_waiting_auto_review
                else R.string.tool_waiting_authorization
            DevToolStatus(label, colors.tertiary, "shield-question", stringResource(label))
        }
        ToolExecutionState.WAITING_EXECUTION ->
            DevToolStatus(R.string.tool_waiting_execution, colors.onSurfaceVariant, "hourglass", stringResource(R.string.tool_waiting_execution))
        ToolExecutionState.RUNNING ->
            DevToolStatus(R.string.orbit_process_subagent_running, colors.primary, null, formatToolExecutionDuration(context, elapsed), busy = true)
        ToolExecutionState.COMPLETED -> {
            val exit = remember(result) { OrbitSteps.exitCodeOf(result) }
            if (!execution.success) DevToolStatus(R.string.orbit_process_subagent_failed, colors.error, "x", took)
            else if (exit != null) DevToolStatus(R.string.orbit_process_subagent_done, colors.error, "circle-alert",
                listOf(stringResource(R.string.orbit_step_exit, exit), took).filter { it.isNotEmpty() }.joinToString(" · "))
            else DevToolStatus(R.string.orbit_process_subagent_done, DONE_GREEN, "check", took)
        }
        ToolExecutionState.NOT_EXECUTED ->
            DevToolStatus(R.string.tool_not_executed, colors.error, "ban", stringResource(R.string.tool_not_executed))
    }
}

/** What came back from [execution], empty while it has not ended. */
@Composable
internal fun rememberDevToolResult(execution: ToolExecution?): String {
    val context = LocalContext.current
    val ended = execution?.state == ToolExecutionState.COMPLETED || execution?.state == ToolExecutionState.NOT_EXECUTED
    return remember(context, execution?.live, execution?.persisted, ended) {
        if (execution == null || !ended) ""
        else resolveResultText(context, execution.live, execution.persisted,
            execution.success && execution.state == ToolExecutionState.COMPLETED)
    }
}

/**
 * A call on one line: the thinking before it, the tool, what it was called for and how it ended.
 * Opened, the thinking takes the room above the tool, in the order it happened.
 */
@Composable
internal fun DevToolLine(
    call: DevToolCall,
    persisted: PersistedToolExecution?,
    /** The reply is still being written. */
    live: Boolean,
    enableDetails: Boolean,
    textColor: Color,
    modifier: Modifier = Modifier,
) {
    val lead = LocalToolLead.current
    val execution = call.index?.let { rememberToolExecution(call.scopeId, it, persisted, live, call.name) }
    val result = rememberDevToolResult(execution)
    val status = rememberDevToolStatus(call, execution, live, result)
    val ask = remember(call.params) { OrbitSteps.askOf(call.params) }
    val thoughts = lead?.nodes.orEmpty()
    val thinkingOpen = DevThinkingHost.isOpen(call.scopeId, thoughts)
    Box(modifier.fillMaxWidth()) {
        Column(Modifier.fillMaxWidth()) {
            if (lead != null && lead.takesOver) AnimatedVisibility(thinkingOpen, enter = thinkingEnter, exit = thinkingExit) {
                Column {
                    DevThinkingRoom()
                    DevThinkingBody(lead.thinking, remember(call.scopeId, thoughts) { DevThinkingHost.reading(call.scopeId, thoughts) }, textColor)
                }
            }
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                if (lead != null) DevThinkingRoom()
                Row(
                    Modifier.weight(1f).heightIn(min = 36.dp).clip(RoundedCornerShape(10.dp))
                        .then(
                            if (enableDetails) Modifier.clickable(
                                role = Role.Button, onClickLabel = stringResource(R.string.orbit_dev_tool_open),
                            ) { DevToolSheetHost.open(DevToolSheetHost.Request(call, persisted, live)) } else Modifier
                        )
                        .padding(horizontal = 6.dp),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    Icon(orbitIcon(devToolIcon(call.name)), contentDescription = null, tint = MaterialTheme.colorScheme.primary,
                        modifier = Modifier.size(16.dp))
                    // One text, so that on a narrow screen it is what gets shorter, and the sign at the end stays.
                    val nameStyle = MaterialTheme.typography.labelMedium.toSpanStyle().copy(color = MaterialTheme.colorScheme.primary)
                    Text(
                        remember(call.name, ask, nameStyle) {
                            buildAnnotatedString {
                                withStyle(nameStyle) { append(call.name) }
                                if (ask.isNotEmpty()) append("  $ask")
                            }
                        },
                        style = MaterialTheme.typography.bodySmall, color = textColor.copy(alpha = 0.7f),
                        maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f).padding(horizontal = 6.dp),
                    )
                    if (status != null) DevToolStatusSign(status)
                }
            }
        }
        // Over the room kept for it, so it stays under the finger while the tool moves down and back.
        if (lead != null && lead.takesOver) DevThinkingPill(thinkingOpen, textColor) {
            DevThinkingHost.set(call.scopeId, thoughts, !thinkingOpen)
        }
    }
}

@Composable
private fun DevToolStatusSign(status: DevToolStatus) {
    val label = stringResource(status.label)
    if (status.note.isNotEmpty()) {
        Text(status.note, style = MaterialTheme.typography.labelSmall, maxLines = 1, overflow = TextOverflow.Ellipsis,
            modifier = Modifier.widthIn(max = 88.dp),
            color = if (status.tint == DONE_GREEN) MaterialTheme.colorScheme.onSurfaceVariant else status.tint)
        Spacer(Modifier.width(6.dp))
    }
    if (status.busy) CircularProgressIndicator(Modifier.size(12.dp).semantics { contentDescription = label },
        color = status.tint, strokeWidth = 1.5.dp)
    else status.icon?.let { Icon(orbitIcon(it), contentDescription = label, tint = status.tint, modifier = Modifier.size(14.dp)) }
}

/** Opens the thinking a line starts with. */
@Composable
private fun DevThinkingPill(open: Boolean, textColor: Color, onClick: () -> Unit) {
    val turn by animateFloatAsState(if (open) 90f else 0f, label = "devThinking")
    val tint = if (open) MaterialTheme.colorScheme.primary else textColor.copy(alpha = 0.7f)
    val label = stringResource(R.string.thinking_process)
    DevThinkingShape(
        tint, turn,
        Modifier.clip(RoundedCornerShape(10.dp)).clickable(role = Role.Button,
            onClickLabel = stringResource(if (open) R.string.common_collapse else R.string.common_expand), onClick = onClick)
            .semantics { contentDescription = label },
    )
}

/** The room of a [DevThinkingPill], so the calls made after the same thinking line up under the first. */
@Composable
private fun DevThinkingRoom() = DevThinkingShape(Color.Transparent, 0f, Modifier.alpha(0f).clearAndSetSemantics { })

@Composable
private fun DevThinkingShape(tint: Color, turn: Float, modifier: Modifier) {
    Box(
        Modifier.heightIn(min = 36.dp).then(modifier).padding(end = 2.dp),
        contentAlignment = Alignment.Center,
    ) {
        Surface(shape = RoundedCornerShape(50), color = tint.copy(alpha = 0.1f)) {
            Row(Modifier.padding(start = 8.dp, end = 4.dp, top = 3.dp, bottom = 3.dp).clearAndSetSemantics { },
                verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(R.string.orbit_dev_thinking), style = MaterialTheme.typography.labelSmall, color = tint, maxLines = 1)
                Icon(orbitIcon("chevron-right"), contentDescription = null, tint = tint, modifier = Modifier.size(12.dp).rotate(turn))
            }
        }
    }
}

private val thinkingEnter = fadeIn(tween(220)) + expandVertically(tween(220), expandFrom = Alignment.Top)
private val thinkingExit = fadeOut(tween(220)) + shrinkVertically(tween(220), shrinkTowards = Alignment.Top)

/**
 * The thinking the reader has open, by the place of its block. Kept outside its line: thinking moves
 * from a line of its own to the head of the call it led to, and stays open there.
 */
internal object DevThinkingHost {
    /** Where the reader is in open thinking, and its text as it is drawn. */
    class Reading(key: String) {
        val scroll = ScrollState(0)
        /** Shown at its whole length rather than in a window of its own. */
        var full by mutableStateOf(false)
            private set
        val text = StreamMarkdownRendererState("dev-thinking-$key")

        fun toggleFull() {
            if (!full) onRead?.invoke()
            full = !full
        }
    }

    /** Told when the reader opens thinking, before it grows: the list then stops following the newest line. */
    var onRead: (() -> Unit)? = null
    private val open = mutableStateMapOf<String, Boolean>()
    private val readings = HashMap<String, Reading>()

    fun isOpen(scopeId: String?, nodes: List<Int>): Boolean = nodes.any { open["$scopeId:$it"] == true }

    fun set(scopeId: String?, nodes: List<Int>, value: Boolean) {
        if (value) onRead?.invoke()
        nodes.forEach {
            val key = "$scopeId:$it"
            if (value) open[key] = true
            else {
                open.remove(key)
                readings.remove(key)
            }
        }
    }

    fun reading(scopeId: String?, nodes: List<Int>): Reading = "$scopeId:${nodes.first()}".let { key -> readings.getOrPut(key) { Reading(key) } }

    fun clear() {
        open.clear()
        readings.clear()
        onRead = null
    }
}

/** Thinking no call follows, or not yet: the same line with its own first words instead of a tool. */
@Composable
internal fun DevThinkingLine(content: String, scopeId: String?, writing: Boolean, textColor: Color, modifier: Modifier = Modifier) {
    val place = listOfNotNull(LocalDevNode.current)
    val open = DevThinkingHost.isOpen(scopeId, place)
    val turn = { DevThinkingHost.set(scopeId, place, !open) }
    val words = remember(content, writing) {
        val lines = thinkingText(content).lineSequence().map { it.replace("**", "").trim() }.filter { it.isNotEmpty() }
        // While it is written the newest words show that it goes on.
        (if (writing) lines.lastOrNull() else lines.firstOrNull())?.take(160).orEmpty()
    }
    Column(modifier.fillMaxWidth()) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            DevThinkingPill(open, textColor, turn)
            Row(
                Modifier.weight(1f).heightIn(min = 36.dp).clip(RoundedCornerShape(10.dp)).clickable(onClick = turn)
                    .padding(horizontal = 6.dp),
                verticalAlignment = Alignment.CenterVertically,
            ) {
                Text(words, style = MaterialTheme.typography.bodySmall, color = textColor.copy(alpha = 0.6f),
                    maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
                if (writing) CircularProgressIndicator(Modifier.padding(start = 8.dp).size(12.dp),
                    color = MaterialTheme.colorScheme.primary, strokeWidth = 1.5.dp)
            }
        }
        if (place.isNotEmpty()) AnimatedVisibility(open, enter = thinkingEnter, exit = thinkingExit) {
            DevThinkingBody(listOf(content), remember(scopeId, place) { DevThinkingHost.reading(scopeId, place) }, textColor)
        }
    }
}

private fun thinkingText(content: String): String =
    ChatUtils.decodeProviderReasoningForDisplay(content, extractXmlContentForRendering(content).trim())

@Composable
private fun DevThinkingBody(contents: List<String>, reading: DevThinkingHost.Reading, textColor: Color) {
    val text = remember(contents) { contents.joinToString("\n\n", transform = ::thinkingText) }
    val typography = MaterialTheme.typography
    Surface(
        shape = RoundedCornerShape(14.dp), color = textColor.copy(alpha = 0.05f),
        modifier = Modifier.fillMaxWidth().padding(top = 2.dp, bottom = 6.dp),
    ) {
        // A tap on the text shows all of it, another one makes it a window again.
        Box(
            Modifier.animateContentSize(tween(240))
                .then(if (reading.full) Modifier else Modifier.heightIn(max = 300.dp).verticalScroll(reading.scroll))
                .clickable(
                    interactionSource = remember { MutableInteractionSource() }, indication = null,
                    onClickLabel = stringResource(if (reading.full) R.string.common_collapse else R.string.orbit_show_all),
                    onClick = reading::toggleFull,
                )
                .padding(12.dp)
        ) {
            MaterialTheme(
                colorScheme = MaterialTheme.colorScheme,
                typography = remember(typography) { typography.copy(bodyMedium = typography.bodySmall) },
                shapes = MaterialTheme.shapes,
            ) {
                StreamMarkdownRenderer(
                    content = text,
                    modifier = Modifier.fillMaxWidth(),
                    textColor = textColor.copy(alpha = 0.75f),
                    backgroundColor = Color.Transparent,
                    // Kept while the thinking grows, so what is already there stays while the rest is read.
                    state = reading.text,
                    enableDialogs = false,
                )
            }
        }
    }
}

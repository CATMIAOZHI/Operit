package com.ai.assistance.operit.ui.features.websession.browser

import android.net.Uri
import androidx.compose.foundation.ExperimentalFoundationApi
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.text.BasicTextField
import androidx.compose.foundation.text.KeyboardActions
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.Stable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.referentialEqualityPolicy
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import com.ai.assistance.operit.R
import com.ai.assistance.operit.core.tools.defaultTool.websession.browser.BrowserInspector
import com.ai.assistance.operit.core.tools.defaultTool.websession.browser.InspectedConsole
import com.ai.assistance.operit.core.tools.defaultTool.websession.browser.InspectedLine
import com.ai.assistance.operit.core.tools.defaultTool.websession.browser.InspectedNode
import com.ai.assistance.operit.core.tools.defaultTool.websession.browser.InspectedRequest
import com.ai.assistance.operit.core.tools.defaultTool.websession.browser.InspectedStorage
import com.ai.assistance.operit.core.tools.defaultTool.websession.browser.InspectedValue
import com.ai.assistance.operit.core.tools.defaultTool.websession.browser.MAX_COPY_CHARS
import com.ai.assistance.operit.core.tools.defaultTool.websession.browser.MAX_STORED_CHARS
import com.ai.assistance.operit.ui.features.orbit.orbitIcon
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch

private const val CONSOLE_POLL_MS = 400L
private const val NETWORK_POLL_MS = 700L
private const val HALF = 0.5f
private const val TALL = 0.85f

private enum class DevPane(val label: Int) {
    CONSOLE(R.string.web_session_dev_console),
    ELEMENTS(R.string.web_session_dev_elements),
    NETWORK(R.string.web_session_dev_network),
    STORAGE(R.string.web_session_dev_storage),
}

private val codeStyle: TextStyle
    @Composable get() = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace)

/**
 * The developer tools of the page above them: its console, its elements, what it asked the network
 * for and what it stored. The page stays in use while they show.
 */
@Composable
internal fun WebSessionDevTools(
    inspector: BrowserInspector,
    sessionId: String,
    url: String,
    isLoading: Boolean,
    /** Nothing is followed while nobody can see it. */
    onScreen: Boolean,
    /** Kept by the caller, so typing an address or going to another pane finds them as they were. */
    elements: ElementsState,
    onClose: () -> Unit,
    modifier: Modifier = Modifier,
) {
    var pane by rememberSaveable { mutableStateOf(DevPane.CONSOLE) }
    var tall by rememberSaveable { mutableStateOf(false) }
    var refresh by remember { mutableIntStateOf(0) }
    val panes = rememberSaveableStateHolder()
    val colors = MaterialTheme.colorScheme
    Surface(
        color = colors.surface,
        contentColor = colors.onSurface,
        modifier = modifier.fillMaxWidth().fillMaxHeight(if (tall) TALL else HALF),
    ) {
        Column(Modifier.fillMaxSize()) {
            HorizontalDivider(color = colors.outlineVariant)
            Row(Modifier.fillMaxWidth().padding(start = 8.dp), verticalAlignment = Alignment.CenterVertically) {
                // The names may be wider than a small screen has room for.
                Row(Modifier.weight(1f).horizontalScroll(rememberScrollState()).selectableGroup()) {
                    DevPane.entries.forEach { choice ->
                        val selected = pane == choice
                        val place = remember { BringIntoViewRequester() }
                        LaunchedEffect(selected) { if (selected) place.bringIntoView() }
                        Text(
                            stringResource(choice.label),
                            style = MaterialTheme.typography.labelLarge,
                            fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal,
                            color = if (selected) colors.primary else colors.onSurfaceVariant,
                            maxLines = 1,
                            modifier = Modifier.bringIntoViewRequester(place).selectable(selected, role = Role.Tab) { pane = choice }
                                .padding(horizontal = 7.dp, vertical = 14.dp),
                        )
                    }
                }
                when (pane) {
                    DevPane.CONSOLE ->
                        HeaderButton(orbitIcon("trash-2"), stringResource(R.string.web_session_dev_clear)) { inspector.clearConsole(sessionId) }
                    DevPane.ELEMENTS, DevPane.STORAGE ->
                        HeaderButton(orbitIcon("refresh-cw"), stringResource(R.string.web_session_dev_reload)) { refresh++ }
                    DevPane.NETWORK -> Unit
                }
                HeaderButton(
                    orbitIcon(if (tall) "chevron-down" else "chevron-up"),
                    stringResource(if (tall) R.string.web_session_dev_shorter else R.string.web_session_dev_taller),
                ) { tall = !tall }
                HeaderButton(orbitIcon("x"), stringResource(R.string.web_session_dev_close), onClose)
            }
            HorizontalDivider(color = colors.outlineVariant.copy(alpha = 0.5f))
            Box(Modifier.weight(1f).fillMaxWidth()) {
                panes.SaveableStateProvider("$sessionId-$pane") {
                    when (pane) {
                        DevPane.CONSOLE -> ConsolePane(inspector, sessionId, onScreen)
                        DevPane.ELEMENTS -> ElementsPane(elements, url, isLoading, refresh, onScreen)
                        DevPane.NETWORK -> NetworkPane(inspector, sessionId, onScreen)
                        DevPane.STORAGE -> StoragePane(inspector, sessionId, url, isLoading, refresh, onScreen)
                    }
                }
            }
        }
    }
}

@Composable
private fun HeaderButton(icon: ImageVector, label: String, onClick: () -> Unit) {
    IconButton(onClick = onClick, modifier = Modifier.size(44.dp)) {
        Icon(icon, contentDescription = label, modifier = Modifier.size(20.dp))
    }
}

@Composable
private fun PaneNote(text: String) {
    Text(
        text,
        style = MaterialTheme.typography.bodyMedium,
        color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = Modifier.padding(16.dp),
    )
}

@Composable
private fun ConsolePane(inspector: BrowserInspector, sessionId: String, onScreen: Boolean) {
    val scope = rememberCoroutineScope()
    val list = rememberLazyListState()
    var shown by remember { mutableStateOf<InspectedConsole?>(null) }
    var code by rememberSaveable { mutableStateOf("") }
    LaunchedEffect(onScreen) {
        while (onScreen) {
            inspector.console(sessionId, shown?.version)?.let { shown = it }
            delay(CONSOLE_POLL_MS)
        }
    }
    val lines = shown?.lines.orEmpty()
    // The newest line is at the bottom, and stays in view unless the user scrolled up.
    LaunchedEffect(shown?.version) { if (list.firstVisibleItemIndex == 0) list.scrollToItem(0) }
    val run = {
        val typed = code.trim()
        if (typed.isNotEmpty()) {
            code = ""
            scope.launch {
                list.scrollToItem(0)
                inspector.run(sessionId, typed)
            }
        }
    }
    Column(Modifier.fillMaxSize()) {
        LazyColumn(Modifier.weight(1f).fillMaxWidth(), state = list, reverseLayout = true, verticalArrangement = Arrangement.Top) {
            items(lines.size, key = { lines[lines.lastIndex - it].number }) { ConsoleLine(lines[lines.lastIndex - it], inspector) }
            if (shown != null && lines.isEmpty()) {
                item(key = "empty") { PaneNote(stringResource(R.string.web_session_dev_console_empty)) }
            }
        }
        HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
        Row(Modifier.fillMaxWidth().padding(start = 12.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(
                orbitIcon("chevron-right"),
                contentDescription = null,
                tint = MaterialTheme.colorScheme.primary,
                modifier = Modifier.size(18.dp),
            )
            val label = stringResource(R.string.web_session_dev_console_input)
            Box(Modifier.weight(1f).padding(horizontal = 6.dp, vertical = 12.dp), contentAlignment = Alignment.CenterStart) {
                if (code.isEmpty()) Text(label, style = codeStyle, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1)
                BasicTextField(
                    value = code,
                    onValueChange = { code = it },
                    singleLine = true,
                    textStyle = codeStyle.copy(color = MaterialTheme.colorScheme.onSurface),
                    cursorBrush = SolidColor(MaterialTheme.colorScheme.primary),
                    keyboardOptions = KeyboardOptions(autoCorrectEnabled = false, imeAction = ImeAction.Send),
                    keyboardActions = KeyboardActions(onSend = { run() }),
                    modifier = Modifier.fillMaxWidth().semantics { contentDescription = label },
                )
            }
            IconButton(onClick = run, enabled = code.isNotBlank()) {
                Icon(orbitIcon("corner-down-left"), stringResource(R.string.web_session_dev_run), Modifier.size(20.dp))
            }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun ConsoleLine(line: InspectedLine, inspector: BrowserInspector) {
    val colors = MaterialTheme.colorScheme
    var open by rememberSaveable { mutableStateOf(false) }
    val level = line.entry.level.lowercase()
    val color = when (level) {
        "error" -> colors.error
        "warning", "warn" -> colors.tertiary
        "input" -> colors.primary
        "debug", "verbose" -> colors.onSurfaceVariant
        else -> colors.onSurface
    }
    Column(
        Modifier.fillMaxWidth()
            .background(if (level == "error") colors.errorContainer.copy(alpha = 0.25f) else Color.Transparent)
            .combinedClickable(
                onLongClickLabel = stringResource(R.string.web_session_dev_copy),
                onLongClick = { inspector.copy(line.entry.message) },
                onClick = { open = !open },
            )
            .padding(horizontal = 12.dp, vertical = 6.dp),
    ) {
        val mark = when (level) {
            "input" -> "> "
            "result" -> "< "
            else -> ""
        }
        Text(mark + line.entry.message, style = codeStyle, color = color, maxLines = if (open) Int.MAX_VALUE else 4, overflow = TextOverflow.Ellipsis)
        val source = line.entry.sourceId
        if (!source.isNullOrBlank()) {
            Text(
                (if (open) source else fileName(source)) + (line.entry.lineNumber?.let { ":$it" } ?: ""),
                style = codeStyle,
                color = colors.onSurfaceVariant,
                maxLines = if (open) Int.MAX_VALUE else 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
    HorizontalDivider(color = colors.outlineVariant.copy(alpha = 0.3f))
}

/** The last part of an address: what a file is called there. */
private fun fileName(url: String): String =
    runCatching { Uri.parse(url).lastPathSegment }.getOrNull()?.takeIf { it.isNotBlank() } ?: siteHost(url)

/** Which elements are open, and what was read of them. Paths lead there from the document. */
@Stable
internal class ElementsState(private val inspector: BrowserInspector, private val sessionId: String) {
    var children by mutableStateOf<Map<List<Int>, List<InspectedNode>>>(emptyMap())
        private set
    var open by mutableStateOf<Set<List<Int>>>(emptySet())
        private set
    /** By reference: the same element read again is another selection, with details of its own. */
    var selected by mutableStateOf<InspectedNode?>(null, referentialEqualityPolicy())
        private set
    var details by mutableStateOf<List<Pair<String, String>>>(emptyList())
        private set
    var failed by mutableStateOf(false)
        private set
    private var readFor: String? = null

    /** Changes with every new tree: what was asked of the one before no longer fits. */
    private var round = 0

    /** Reads the page: what was open stays open, a page seen for the first time opens to its body. */
    suspend fun load(url: String) {
        if (readFor != url) reset()
        val known = open
        val read = HashMap<List<Int>, List<InspectedNode>>()
        val ok = if (known.isNotEmpty()) {
            inspector.children(sessionId, known)?.also { read.putAll(it) } != null
        } else {
            var path: List<Int>? = emptyList()
            var answered = true
            for (next in listOf("html", "body", null)) {
                val at = path ?: break
                val list = inspector.children(sessionId, listOf(at))?.get(at)
                if (list == null) {
                    answered = at.isNotEmpty()
                    break
                }
                read[at] = list
                path = next?.let { name -> list.firstOrNull { it.tag == name }?.path }
            }
            answered
        }
        if (!ok) {
            reset()
            failed = true
            return
        }
        round++
        failed = false
        readFor = url
        children = read
        open = read.keys.toSet()
        val before = selected ?: return
        val now = before.path.lastOrNull()?.let { read[before.path.dropLast(1)]?.getOrNull(it) }
        if (now != null && now.tag == before.tag) select(now, show = false) else unselect()
    }

    private fun reset() {
        round++
        readFor = null
        children = emptyMap()
        open = emptySet()
        failed = false
        unselect()
    }

    suspend fun toggle(node: InspectedNode) {
        if (node.path in open) {
            // With everything under it, so reading again does not read what is not seen.
            fun under(path: List<Int>) = path.size >= node.path.size && path.subList(0, node.path.size) == node.path
            open = open.filterNot(::under).toSet()
            children = children.filterKeys { !under(it) }
            return
        }
        val asked = round
        val list = inspector.children(sessionId, listOf(node.path))?.get(node.path) ?: return
        if (asked != round) return
        children = children + (node.path to list)
        open = open + setOf(node.path)
    }

    suspend fun select(node: InspectedNode, show: Boolean = true) {
        selected = node
        details = emptyList()
        val read = if (node.tag == null) emptyList() else inspector.styles(sessionId, node.path, show).orEmpty()
        if (selected === node) details = read
    }

    fun unselect() {
        selected = null
        details = emptyList()
    }

    /** Null when the element is gone; otherwise whether all of it was copied. */
    suspend fun copy(node: InspectedNode): Boolean? {
        val html = inspector.html(sessionId, node.path) ?: return null
        inspector.copy(html)
        return html.length <= MAX_COPY_CHARS
    }
}

/** A row of the tree; [hidden] more nodes were left out after it when there is no [node]. */
private class ElementRow(val node: InspectedNode?, val depth: Int, val hidden: Int, val key: String)

private fun elementRows(children: Map<List<Int>, List<InspectedNode>>, open: Set<List<Int>>): List<ElementRow> = buildList {
    fun walk(path: List<Int>, count: Int, depth: Int) {
        val list = children[path] ?: return
        list.forEach { node ->
            add(ElementRow(node, depth, 0, node.path.joinToString(".")))
            if (node.path in open) walk(node.path, node.children, depth + 1)
        }
        if (count > list.size) add(ElementRow(null, depth, count - list.size, path.joinToString(".") + "+"))
    }
    walk(emptyList(), 0, 0)
}

@Composable
private fun ElementsPane(state: ElementsState, url: String, isLoading: Boolean, refresh: Int, onScreen: Boolean) {
    val scope = rememberCoroutineScope()
    LaunchedEffect(state, url, isLoading, refresh, onScreen) { if (onScreen) state.load(url) }
    val rows = remember(state.children, state.open) { elementRows(state.children, state.open) }
    Column(Modifier.fillMaxSize()) {
        LazyColumn(Modifier.weight(1f).fillMaxWidth()) {
            if (state.failed) item(key = "failed") { PaneNote(stringResource(R.string.web_session_dev_no_answer)) }
            items(rows, key = { it.key }) { row ->
                val node = row.node
                if (node == null) {
                    Text(
                        stringResource(R.string.web_session_dev_more_nodes, row.hidden),
                        style = codeStyle,
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        modifier = Modifier.padding(start = indent(row.depth) + 30.dp, top = 6.dp, bottom = 6.dp),
                    )
                } else {
                    ElementLine(
                        node, row.depth,
                        open = node.path in state.open,
                        selected = state.selected?.path == node.path,
                    ) {
                        scope.launch { state.select(node) }
                        if (node.children > 0) scope.launch { state.toggle(node) }
                    }
                }
            }
        }
        state.selected?.let { node -> ElementDetails(state, node) }
    }
}

/** Deep trees stop moving right, so their text still has room. */
private fun indent(depth: Int) = (minOf(depth, 14) * 10).dp

@Composable
private fun ElementLine(node: InspectedNode, depth: Int, open: Boolean, selected: Boolean, onClick: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    Row(
        Modifier.fillMaxWidth()
            .background(if (selected) colors.primaryContainer.copy(alpha = 0.5f) else Color.Transparent)
            .clickable(onClick = onClick)
            .padding(start = 8.dp + indent(depth), end = 12.dp, top = 6.dp, bottom = 6.dp),
    ) {
        Box(Modifier.size(18.dp)) {
            if (node.children > 0) {
                Icon(
                    orbitIcon(if (open) "chevron-down" else "chevron-right"),
                    contentDescription = stringResource(if (open) R.string.web_session_dev_fold else R.string.web_session_dev_unfold),
                    tint = colors.onSurfaceVariant,
                    modifier = Modifier.size(16.dp),
                )
            }
        }
        val tag = node.tag
        val text = if (tag == null) {
            buildAnnotatedString {
                val shown = node.text.orEmpty().trim()
                withStyle(SpanStyle(color = if (node.comment) colors.onSurfaceVariant else colors.onSurface)) {
                    append(if (node.comment) "<!-- $shown -->" else shown)
                }
            }
        } else {
            buildAnnotatedString {
                withStyle(SpanStyle(color = colors.primary)) { append("<$tag") }
                node.attributes.forEach { (name, value) ->
                    withStyle(SpanStyle(color = colors.tertiary)) { append(" $name") }
                    if (value.isNotEmpty()) withStyle(SpanStyle(color = colors.onSurfaceVariant)) { append("=\"$value\"") }
                }
                withStyle(SpanStyle(color = colors.primary)) { append(if (node.children > 0 && !open) ">…" else ">") }
            }
        }
        Text(text, style = codeStyle, maxLines = if (selected) 12 else 2, overflow = TextOverflow.Ellipsis, modifier = Modifier.weight(1f))
    }
}

@Composable
private fun ElementDetails(state: ElementsState, node: InspectedNode) {
    val scope = rememberCoroutineScope()
    var copied by remember(node) { mutableStateOf<Boolean?>(null) }
    HorizontalDivider(color = MaterialTheme.colorScheme.outlineVariant.copy(alpha = 0.5f))
    Row(Modifier.fillMaxWidth().padding(start = 12.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(
            node.tag?.let { "<$it>" } ?: stringResource(if (node.comment) R.string.web_session_dev_comment else R.string.web_session_dev_text),
            style = codeStyle,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
            modifier = Modifier.weight(1f),
        )
        TextButton(onClick = { scope.launch { copied = state.copy(node) } }) {
            Text(
                when (copied) {
                    null -> stringResource(R.string.web_session_dev_copy_html)
                    true -> stringResource(R.string.web_session_dev_copied)
                    false -> stringResource(R.string.web_session_dev_copied_part, MAX_COPY_CHARS)
                }
            )
        }
        HeaderButton(orbitIcon("x"), stringResource(R.string.web_session_dev_close_details), state::unselect)
    }
    if (state.details.isNotEmpty()) {
        Column(
            Modifier.fillMaxWidth().heightIn(max = 130.dp).verticalScroll(rememberScrollState())
                .padding(start = 12.dp, end = 12.dp, bottom = 10.dp),
            verticalArrangement = Arrangement.spacedBy(3.dp),
        ) {
            state.details.forEach { (name, value) ->
                NameValue(if (name == "size") stringResource(R.string.web_session_dev_size) else name, value, Int.MAX_VALUE)
            }
        }
    }
}

@Composable
private fun NameValue(name: String, value: String, maxLines: Int) {
    val colors = MaterialTheme.colorScheme
    Text(
        buildAnnotatedString {
            withStyle(SpanStyle(color = colors.tertiary)) { append(name) }
            withStyle(SpanStyle(color = colors.onSurfaceVariant)) { append(": ") }
            append(value)
        },
        style = codeStyle,
        maxLines = maxLines,
        overflow = TextOverflow.Ellipsis,
        modifier = Modifier.fillMaxWidth(),
    )
}

@Composable
private fun NetworkPane(inspector: BrowserInspector, sessionId: String, onScreen: Boolean) {
    var requests by remember { mutableStateOf<List<InspectedRequest>?>(null) }
    var open by rememberSaveable { mutableStateOf<Long?>(null) }
    LaunchedEffect(onScreen) {
        while (onScreen) {
            requests = inspector.requests(sessionId)
            delay(NETWORK_POLL_MS)
        }
    }
    LazyColumn(Modifier.fillMaxSize()) {
        if (requests?.isEmpty() == true) item(key = "empty") { PaneNote(stringResource(R.string.web_session_dev_network_empty)) }
        items(requests.orEmpty(), key = { it.number }) { request ->
            RequestLine(request, inspector, sessionId, open == request.number) {
                open = if (open == request.number) null else request.number
            }
        }
    }
}

private enum class BodyState { NONE, READING, SHOWN, NOT_TEXT, GONE }

@Composable
private fun RequestLine(request: InspectedRequest, inspector: BrowserInspector, sessionId: String, open: Boolean, onToggle: () -> Unit) {
    val colors = MaterialTheme.colorScheme
    val bad = request.failure != null || (request.status ?: 0) >= 400
    Column(Modifier.fillMaxWidth().background(if (open) colors.surfaceContainerLow else Color.Transparent)) {
        Row(
            Modifier.fillMaxWidth().clickable(onClick = onToggle).padding(horizontal = 12.dp, vertical = 8.dp),
            horizontalArrangement = Arrangement.spacedBy(10.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Column(Modifier.weight(1f)) {
                Text(
                    remember(request.url) { fileName(request.url) },
                    style = codeStyle,
                    color = if (bad) colors.error else colors.onSurface,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
                Text(
                    listOfNotNull(request.method, remember(request.url) { siteHost(request.url) }, request.mimeType).joinToString(" · "),
                    style = MaterialTheme.typography.labelSmall,
                    color = colors.onSurfaceVariant,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis,
                )
            }
            Text(
                when {
                    request.failure != null -> stringResource(R.string.web_session_dev_failed)
                    request.status != null -> request.status.toString()
                    else -> "…"
                },
                style = codeStyle,
                color = if (bad) colors.error else colors.onSurfaceVariant,
            )
        }
        if (open) RequestDetails(request, inspector, sessionId)
        HorizontalDivider(color = colors.outlineVariant.copy(alpha = 0.3f))
    }
}

@Composable
private fun RequestDetails(request: InspectedRequest, inspector: BrowserInspector, sessionId: String) {
    val scope = rememberCoroutineScope()
    var step by remember { mutableStateOf(BodyState.NONE) }
    var body by remember { mutableStateOf("") }
    var copied by remember { mutableStateOf(false) }
    Column(Modifier.fillMaxWidth().padding(start = 12.dp, end = 12.dp, bottom = 6.dp)) {
        Text(request.url, style = codeStyle, color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 8, overflow = TextOverflow.Ellipsis)
        request.failure?.let { Text(it, style = codeStyle, color = MaterialTheme.colorScheme.error) }
        Row {
            TextButton(onClick = {
                inspector.copy(request.url)
                copied = true
            }) { Text(stringResource(if (copied) R.string.web_session_dev_copied else R.string.web_session_dev_copy_url)) }
            val id = request.requestId
            if (id != null && request.failure == null) {
                TextButton(
                    enabled = step != BodyState.READING,
                    onClick = {
                        step = BodyState.READING
                        scope.launch {
                            val read = inspector.body(sessionId, id)
                            body = read.orEmpty()
                            step = when {
                                read == null -> BodyState.GONE
                                read.isEmpty() -> BodyState.NOT_TEXT
                                else -> BodyState.SHOWN
                            }
                        }
                    },
                ) { Text(stringResource(R.string.web_session_dev_body)) }
            }
        }
        when (step) {
            BodyState.SHOWN ->
                Text(
                    body,
                    style = codeStyle,
                    modifier = Modifier.fillMaxWidth().heightIn(max = 220.dp).verticalScroll(rememberScrollState()).padding(bottom = 8.dp),
                )
            BodyState.NOT_TEXT, BodyState.GONE ->
                Text(
                    stringResource(if (step == BodyState.GONE) R.string.web_session_dev_body_gone else R.string.web_session_dev_body_not_text),
                    style = MaterialTheme.typography.bodySmall,
                    color = MaterialTheme.colorScheme.onSurfaceVariant,
                    modifier = Modifier.padding(bottom = 8.dp),
                )
            BodyState.NONE, BodyState.READING -> Unit
        }
    }
}

@Composable
private fun StoragePane(inspector: BrowserInspector, sessionId: String, url: String, isLoading: Boolean, refresh: Int, onScreen: Boolean) {
    // What another page stored is gone from here at once.
    var storage by remember(url) { mutableStateOf<InspectedStorage?>(null) }
    var failed by remember(url) { mutableStateOf(false) }
    LaunchedEffect(url, isLoading, refresh, onScreen) {
        if (!onScreen) return@LaunchedEffect
        storage = inspector.storage(sessionId, url)
        failed = storage == null
    }
    LazyColumn(Modifier.fillMaxSize()) {
        if (failed) item(key = "failed") { PaneNote(stringResource(R.string.web_session_dev_no_answer)) }
        val shown = storage ?: return@LazyColumn
        listOf("Cookie" to shown.cookies, "localStorage" to shown.local, "sessionStorage" to shown.session).forEach { (name, values) ->
            item(key = name) {
                Text(
                    "$name (${values.size})",
                    style = MaterialTheme.typography.labelLarge,
                    color = MaterialTheme.colorScheme.primary,
                    modifier = Modifier.padding(start = 12.dp, end = 12.dp, top = 12.dp, bottom = 4.dp),
                )
            }
            // Two cookies may have the same name, for different paths.
            items(values.size, key = { "$name-$it" }) { StorageLine(values[it], inspector) }
        }
    }
}

@OptIn(ExperimentalFoundationApi::class)
@Composable
private fun StorageLine(stored: InspectedValue, inspector: BrowserInspector) {
    var open by rememberSaveable { mutableStateOf(false) }
    Column(
        Modifier.fillMaxWidth().combinedClickable(
            onLongClickLabel = stringResource(R.string.web_session_dev_copy),
            onLongClick = { inspector.copy(stored.value) },
            onClick = { open = !open },
        ).padding(horizontal = 12.dp, vertical = 7.dp),
    ) {
        NameValue(stored.name, stored.value, if (open) Int.MAX_VALUE else 1)
        if (stored.cut) {
            Text(
                stringResource(R.string.web_session_dev_value_cut, MAX_STORED_CHARS),
                style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
            )
        }
    }
}

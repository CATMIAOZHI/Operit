package com.ai.assistance.operit.ui.features.orbit

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.WindowInsets
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.isImeVisible
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.ai.assistance.operit.R
import com.ai.assistance.operit.data.dao.OrbitAgentRow
import com.ai.assistance.operit.data.model.SubagentRunStatus
import com.ai.assistance.operit.data.preferences.OrbitProfile
import com.ai.assistance.operit.ui.common.readableErrorColor
import com.ai.assistance.operit.util.AppLogger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay

/** Agents read at first, and how many more each "show more" adds. */
private const val AGENTS_PAGE = 50
/** With less height than this while typing, as on a phone held sideways, only the search box stays above the list. */
internal val SHORT_PAGE = 280.dp

/**
 * Every background run of Orbit's tasks and every subagent Orbit or those runs sent, each on its own:
 * those still working first, then the ones that ended, latest first. A search and the buttons under it
 * narrow the list. Tapping one opens its whole record.
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun OrbitAgentsPage(orbit: OrbitProfile, onBack: () -> Unit, onOpen: (OrbitProcess) -> Unit) {
    OrbitPageBack(onBack = onBack)
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val focus = LocalFocusManager.current
    // Covered, locked or in the background the page stops reading and keeps what it showed.
    val active = LocalOrbitPageActive.current
    var limit by rememberSaveable(orbit.id) { mutableIntStateOf(AGENTS_PAGE) }
    var kind by rememberSaveable(orbit.id) { mutableStateOf(OrbitSubagents.Kind.ALL) }
    var query by rememberSaveable(orbit.id) { mutableStateOf("") }
    val filter = OrbitSubagents.Filter(kind, query.trim())
    // A new number reads again after a failure.
    var attempt by remember(orbit.id) { mutableIntStateOf(0) }
    var failed by remember(orbit.id) { mutableStateOf(false) }
    val lines = remember(orbit.id) { OrbitSubagents.Lines() }
    val current by produceState<OrbitSubagents.AgentList?>(
        null, orbit.id, orbit.chatId, orbit.sideChats, limit, filter, attempt, active, lifecycle,
    ) {
        if (active) lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            try {
                OrbitSubagents.observeList(context, orbit, limit, filter).collect {
                    value = it
                    failed = false
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                AppLogger.w("OrbitAgents", "Could not read the subagents: ${e.message}")
                failed = true
            }
        }
    }
    // The times are to the minute, so they are worded anew once a minute.
    val now by produceState(System.currentTimeMillis(), active, lifecycle) {
        if (active) lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            while (true) {
                value = System.currentTimeMillis()
                delay(60_000)
            }
        }
    }
    val retry: () -> Unit = { failed = false; attempt += 1 }
    // Kept from before the page was made again (a rotation), so only the list with its rows takes
    // it: laid out with less, it would jump to the top.
    val place = rememberLazyListState()
    fun narrow(newKind: OrbitSubagents.Kind, newQuery: String) {
        val same = newKind == kind && newQuery.trim() == query.trim()
        kind = newKind
        query = newQuery
        if (same) return
        limit = AGENTS_PAGE
        failed = false
        place.requestScrollToItem(0)
    }
    // What was found before stays until the new agents are read. That there was nothing says nothing
    // of another kind, but from one search to the next it stays too, so typing does not blink.
    val list = current?.takeIf {
        it.filter == filter || (!failed && (it.rows.isNotEmpty() || (it.filter.words.isNotEmpty() && filter.words.isNotEmpty())))
    }
    // Rows found before take no taps, and fade when the new ones take longer than a moment.
    val ready = list == null || list.filter == filter
    val shade by animateFloatAsState(if (ready) 1f else 0.4f, tween(150, delayMillis = if (ready) 0 else 300), label = "agents-shade")
    val density = LocalDensity.current
    var low by remember { mutableStateOf(false) }
    val short = low && WindowInsets.isImeVisible
    Surface(Modifier.fillMaxSize(), color = MaterialTheme.colorScheme.background) {
        Column(Modifier.fillMaxSize().statusBarsPadding().navigationBarsPadding().imePadding()
            .onSizeChanged { low = with(density) { it.height.toDp() } < SHORT_PAGE }) {
            Column(Modifier.padding(start = 20.dp, end = 20.dp, top = 8.dp)) {
                if (!short) OrbitPageHeader(stringResource(R.string.orbit_agents_title), onBack)
                OrbitSearchField(query, onChange = { narrow(kind, it) }, stringResource(R.string.orbit_agents_search))
            }
            if (!short) OrbitFilterChips(OrbitSubagents.Kind.entries, kind, onPick = { narrow(it, query) }) {
                stringResource(when (it) {
                    OrbitSubagents.Kind.ALL -> R.string.orbit_agents_filter_all
                    OrbitSubagents.Kind.WORKING -> R.string.orbit_agents_filter_working
                    OrbitSubagents.Kind.UNFINISHED -> R.string.orbit_agents_filter_unfinished
                    OrbitSubagents.Kind.TASKS -> R.string.orbit_agents_filter_tasks
                    OrbitSubagents.Kind.CHATS -> R.string.orbit_agents_filter_chats
                })
            }
            when {
                list != null && list.rows.isNotEmpty() -> LazyColumn(
                    Modifier.fillMaxSize().graphicsLayer { alpha = shade }, state = place,
                    contentPadding = PaddingValues(start = 20.dp, end = 20.dp, bottom = 32.dp),
                ) {
                    // Never changes, so at the top the list stays there when one starts working above the others.
                    item(key = "top") { Spacer(Modifier.height(1.dp)) }
                    val (working, ended) = list.rows.partition { it.live }
                    fun rows(runs: List<OrbitAgentRow>) = items(runs, key = { it.id }) { run ->
                        AgentRow(orbit, run, lines, now, ready, Modifier.animateItem()) {
                            focus.clearFocus()
                            onOpen(it)
                        }
                    }
                    if (working.isNotEmpty()) {
                        item(key = "working-title") {
                            AgentsTitle(stringResource(R.string.orbit_agents_working, list.live), Modifier.animateItem())
                        }
                        rows(working)
                    }
                    if (ended.isNotEmpty()) {
                        item(key = "ended-title") {
                            AgentsTitle(stringResource(R.string.orbit_agents_ended, list.total - list.live), Modifier.animateItem())
                        }
                        rows(ended)
                    }
                    val left = list.total - list.rows.size
                    if (left > 0 || failed) item(key = "more") {
                        CenteredAction(
                            if (failed) stringResource(R.string.orbit_activity_earlier_retry)
                                else stringResource(R.string.orbit_agents_more, minOf(left, AGENTS_PAGE)),
                            loading = !failed && (list.limit != limit || !ready),
                            onClick = { if (failed) retry() else limit += AGENTS_PAGE },
                        )
                    }
                }
                failed -> CenteredAction(stringResource(R.string.orbit_activity_earlier_retry), Modifier.padding(top = 24.dp), onClick = retry)
                list == null -> OrbitDelayedSpinner()
                else -> Box(Modifier.graphicsLayer { alpha = shade }) {
                    EmptyHint(if (filter.words.isNotEmpty()) stringResource(R.string.orbit_agents_none) else when (kind) {
                        OrbitSubagents.Kind.ALL -> stringResource(R.string.orbit_agents_empty, orbitName(orbit))
                        OrbitSubagents.Kind.WORKING -> stringResource(R.string.orbit_agents_empty_working)
                        OrbitSubagents.Kind.UNFINISHED -> stringResource(R.string.orbit_agents_empty_unfinished)
                        OrbitSubagents.Kind.TASKS -> stringResource(R.string.orbit_agents_empty_tasks)
                        OrbitSubagents.Kind.CHATS -> stringResource(R.string.orbit_agents_empty_chats)
                    })
                }
            }
        }
    }
}

@Composable
private fun AgentsTitle(text: String, modifier: Modifier = Modifier) {
    Text(text, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = modifier.padding(start = 4.dp, top = 12.dp, bottom = 4.dp).semantics { heading() })
}

/**
 * One agent: its mark, its name and when it last worked, then one line of what it last said and where
 * it came from.
 */
@Composable
private fun AgentRow(
    orbit: OrbitProfile,
    run: OrbitAgentRow,
    lines: OrbitSubagents.Lines,
    now: Long,
    enabled: Boolean,
    modifier: Modifier,
    onOpen: (OrbitProcess) -> Unit,
) {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val colors = MaterialTheme.colorScheme
    val active = LocalOrbitPageActive.current
    val running = run.live
    val title = remember(run.title, run.ownerId, run.taskId) { OrbitSubagents.titleOf(run) }
    val source = remember(run.topChatId, run.topTitle, run.taskId, orbit, context) { OrbitSubagents.sourceOf(context, orbit, run) }
    val latest = rememberUpdatedState(run)
    // Read only for rows on the screen; one still working is read again every few seconds.
    val line by produceState(lines.known(run), run.id, run.status, run.at, active, lifecycle) {
        if (active) lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            do {
                value = lines.of(context, latest.value)
                if (running) delay(4_000)
            } while (running)
        }
    }
    Row(
        modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp))
            .clickable(enabled = enabled, role = Role.Button) { onOpen(OrbitSubagents.processOf(run)) }
            .padding(horizontal = 4.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(40.dp), contentAlignment = Alignment.Center) {
            OrbitAgentMark(run.chatId, spinning = running && active, Modifier.size(28.dp))
        }
        Spacer(Modifier.width(10.dp))
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(title, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f))
                Spacer(Modifier.width(8.dp))
                Text(agentTime(run.at, now),
                    style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant.copy(alpha = 0.7f), maxLines = 1)
            }
            // One line high from the start, so the row does not grow when its words arrive.
            Text(agentLine(run, line), style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (source.isNotEmpty()) {
                Text(source, style = MaterialTheme.typography.labelSmall, color = colors.onSurfaceVariant.copy(alpha = 0.7f),
                    maxLines = 1, overflow = TextOverflow.Ellipsis, modifier = Modifier.padding(top = 2.dp))
            }
        }
    }
}

/** How it ended when that was not well, then its [line]; one without words says only its state. */
@Composable
private fun agentLine(run: OrbitAgentRow, line: String?) = buildAnnotatedString {
    val failed = run.status == SubagentRunStatus.FAILED.name
    val status = when {
        failed -> R.string.orbit_process_subagent_failed
        run.status == SubagentRunStatus.CANCELLED.name || run.status == SubagentRunStatus.INTERRUPTED.name ->
            R.string.orbit_process_subagent_stopped
        // How a background run ended; the user may have answered or checked since.
        run.status == "WAITING_USER" -> R.string.orbit_agents_asked_user
        run.status == "UNKNOWN" -> R.string.orbit_agents_unconfirmed
        line != "" -> null
        run.live -> R.string.orbit_process_subagent_running
        else -> R.string.orbit_process_subagent_done
    }
    if (status != null) {
        withStyle(SpanStyle(color = if (failed) readableErrorColor() else MaterialTheme.colorScheme.onSurfaceVariant)) {
            append(stringResource(status))
        }
        if (!line.isNullOrEmpty()) append(" · ")
    }
    append(line.orEmpty())
}

@Composable
private fun agentTime(time: Long, now: Long): String =
    if (now - time < 60_000) stringResource(R.string.time_just_now) else remember(time, now) { relativeTime(time) }

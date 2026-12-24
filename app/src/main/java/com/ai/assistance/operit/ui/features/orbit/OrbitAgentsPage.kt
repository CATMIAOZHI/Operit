package com.ai.assistance.operit.ui.features.orbit

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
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
import androidx.compose.ui.platform.LocalContext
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
import com.ai.assistance.operit.data.model.SubagentRunEntity
import com.ai.assistance.operit.data.model.SubagentRunStatus
import com.ai.assistance.operit.data.preferences.OrbitProfile
import com.ai.assistance.operit.ui.common.readableErrorColor
import com.ai.assistance.operit.util.AppLogger
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay

/** Agents read at first, and how many more each "show more" adds. */
private const val AGENTS_PAGE = 50

/**
 * Every subagent Orbit sent, each on its own: those still working first, then the ones that ended,
 * latest first. Tapping one opens its whole record.
 */
@Composable
internal fun OrbitAgentsPage(orbit: OrbitProfile, onBack: () -> Unit, onOpen: (OrbitProcess.Subagent) -> Unit) {
    OrbitPageBack(onBack = onBack)
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    // Covered, locked or in the background the page stops reading and keeps what it showed.
    val active = LocalOrbitPageActive.current
    var limit by rememberSaveable(orbit.id) { mutableIntStateOf(AGENTS_PAGE) }
    // A new number reads again after a failure.
    var attempt by remember(orbit.id) { mutableIntStateOf(0) }
    var failed by remember(orbit.id) { mutableStateOf(false) }
    val lines = remember(orbit.id) { OrbitSubagents.Lines() }
    val current by produceState<OrbitSubagents.AgentList?>(null, orbit.id, orbit.talkChatIds, limit, attempt, active, lifecycle) {
        if (active) lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            try {
                OrbitSubagents.observeList(context, orbit, limit).collect {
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
    val title = stringResource(R.string.orbit_agents_title)
    val list = current
    if (list == null || list.rows.isEmpty()) {
        HistoryList(title, onBack) {
            when {
                failed -> item(key = "failed") {
                    CenteredAction(stringResource(R.string.orbit_activity_earlier_retry), onClick = retry)
                }
                list == null -> loadingRow()
                else -> item(key = "empty") { EmptyHint(stringResource(R.string.orbit_agents_empty, orbitName(orbit))) }
            }
        }
        return
    }
    HistoryList(title, onBack, place) {
        val (working, ended) = list.rows.partition { it.status in OrbitSubagents.LIVE }
        if (working.isNotEmpty()) {
            item(key = "working-title") {
                AgentsTitle(stringResource(R.string.orbit_agents_working, list.live), Modifier.animateItem())
            }
            items(working, key = { it.id }) { run -> AgentRow(run, lines, now, Modifier.animateItem(), onOpen) }
        }
        if (ended.isNotEmpty()) {
            item(key = "ended-title") {
                AgentsTitle(stringResource(R.string.orbit_agents_ended, list.total - list.live), Modifier.animateItem())
            }
            items(ended, key = { it.id }) { run -> AgentRow(run, lines, now, Modifier.animateItem(), onOpen) }
        }
        val left = list.total - list.rows.size
        if (left > 0 || failed) item(key = "more") {
            CenteredAction(
                if (failed) stringResource(R.string.orbit_activity_earlier_retry)
                    else stringResource(R.string.orbit_agents_more, minOf(left, AGENTS_PAGE)),
                loading = !failed && list.limit != limit,
                onClick = { if (failed) retry() else limit += AGENTS_PAGE },
            )
        }
    }
}

@Composable
private fun AgentsTitle(text: String, modifier: Modifier = Modifier) {
    Text(text, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant,
        modifier = modifier.padding(start = 4.dp, top = 12.dp, bottom = 4.dp).semantics { heading() })
}

/** One agent: its mark, its name and when it last worked, then one line of what it last said. */
@Composable
private fun AgentRow(
    run: SubagentRunEntity,
    lines: OrbitSubagents.Lines,
    now: Long,
    modifier: Modifier,
    onOpen: (OrbitProcess.Subagent) -> Unit,
) {
    val context = LocalContext.current
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val colors = MaterialTheme.colorScheme
    val active = LocalOrbitPageActive.current
    val running = run.status in OrbitSubagents.LIVE
    val title = remember(run.title, run.externalOwnerId) { OrbitSubagents.titleOf(run) }
    val latest = rememberUpdatedState(run)
    // Read only for rows on the screen; one still working is read again every few seconds.
    val line by produceState(lines.known(run), run.id, run.status, run.completedAt, active, lifecycle) {
        if (active) lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            do {
                value = lines.of(context, latest.value)
                if (running) delay(4_000)
            } while (running)
        }
    }
    Row(
        modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp))
            .clickable(role = Role.Button) {
                onOpen(OrbitProcess.Subagent(run.childChatId, OrbitSubagents.pathOf(run), title, run.createdAt, running))
            }
            .padding(horizontal = 4.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Box(Modifier.size(40.dp), contentAlignment = Alignment.Center) {
            OrbitAgentMark(run.childChatId, spinning = running && active, Modifier.size(28.dp))
        }
        Spacer(Modifier.width(10.dp))
        Column(Modifier.weight(1f)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(title, style = MaterialTheme.typography.titleMedium, maxLines = 1, overflow = TextOverflow.Ellipsis,
                    modifier = Modifier.weight(1f))
                Spacer(Modifier.width(8.dp))
                Text(agentTime(run.completedAt ?: run.startedAt ?: run.createdAt, now),
                    style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant.copy(alpha = 0.7f), maxLines = 1)
            }
            // One line high from the start, so the row does not grow when its words arrive.
            Text(agentLine(run, line), style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

/** How it ended when that was not well, then its [line]; one without words says only its state. */
@Composable
private fun agentLine(run: SubagentRunEntity, line: String?) = buildAnnotatedString {
    val failed = run.status == SubagentRunStatus.FAILED.name
    val status = when {
        failed -> R.string.orbit_process_subagent_failed
        run.status == SubagentRunStatus.CANCELLED.name || run.status == SubagentRunStatus.INTERRUPTED.name ->
            R.string.orbit_process_subagent_stopped
        line != "" -> null
        run.status in OrbitSubagents.LIVE -> R.string.orbit_process_subagent_running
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

package com.ai.assistance.operit.ui.features.orbit

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.pluralStringResource
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.ai.assistance.operit.R
import com.ai.assistance.operit.data.model.SubagentRunStatus
import com.ai.assistance.operit.ui.common.readableErrorColor
import com.ai.assistance.operit.ui.features.chat.components.part.formatToolExecutionDuration
import com.ai.assistance.operit.ui.features.chat.components.rememberOrbitChatToday
import java.time.Instant
import kotlinx.coroutines.delay

/** With this many rounds or fewer every day is open at first. */
private const val FEW_ROUNDS = 10

/**
 * The record of a subagent that was given work more than once: who sent it and what it is for, then
 * its rounds by day, the latest first. A round opens as a record of its own, with every step.
 */
@Composable
internal fun OrbitRoundList(
    grouped: OrbitRoundDays,
    /** It works on the latest round now. */
    running: Boolean,
    origin: OrbitWorkOrigin?,
    model: String,
    /** What it was told to do at the very start. */
    asked: String,
    briefs: OrbitRounds.Briefs,
    onOpen: (OrbitProcess) -> Unit,
) {
    val todayStart = rememberOrbitChatToday(LocalContext.current)
    val rounds = grouped.rounds
    val days = grouped.days
    val today = remember(todayStart, grouped.zone) { Instant.ofEpochMilli(todayStart).atZone(grouped.zone).toLocalDate() }
    val expansion = rememberSaveable { mutableStateOf(emptyMap<String, Boolean>()) }
    // The days open at first: the latest there was, so none folds away when the next day begins.
    val openFrom = rememberSaveable { (if (rounds.size <= FEW_ROUNDS) days.last() else days.first()).first.toEpochDay() }
    val run = (origin as? OrbitWorkOrigin.Agent)?.run
    LazyColumn(
        Modifier.fillMaxSize().navigationBarsPadding(),
        contentPadding = PaddingValues(start = 12.dp, end = 12.dp, top = 8.dp, bottom = 24.dp),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        if (origin != null) item(key = "origin") {
            OrbitOriginCard(origin, model, delivery = null, onOpen, onOpenTask = null, firstAsked = asked)
        }
        item(key = "title") {
            val count = pluralStringResource(R.plurals.orbit_rounds_count, rounds.size, rounds.size)
            val steps = run?.toolInvocationCount ?: 0
            SectionTitle(
                stringResource(R.string.orbit_rounds_title,
                    if (steps > 0) count + " · " + pluralStringResource(R.plurals.orbit_round_steps, steps, steps) else count),
                Modifier.padding(top = 8.dp),
            )
        }
        days.forEach { (day, ofDay) ->
            val open = activityHeader("day-$day", expansion, initiallyOpen = day.toEpochDay() >= openFrom) {
                dayLabel(day, today) + " · " + pluralStringResource(R.plurals.orbit_rounds_count, ofDay.size, ofDay.size)
            }
            if (open) items(ofDay, key = { it.since }) { round ->
                RoundCard(round, running && round.until == null, run?.status.takeIf { round.until == null }, briefs, Modifier.animateItem(), onOpen)
            }
        }
    }
}

/** One round: when, what it was told, what it answered, and how much it did for that. */
@Composable
private fun RoundCard(
    round: OrbitRound,
    live: Boolean,
    /** How the agent's latest work stands; null for an earlier round. */
    status: String?,
    briefs: OrbitRounds.Briefs,
    modifier: Modifier,
    onOpen: (OrbitProcess) -> Unit,
) {
    val context = LocalContext.current
    val colors = MaterialTheme.colorScheme
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val active = LocalOrbitPageActive.current
    // Read only for rounds on the screen. The one going on is read again every few seconds, and once
    // more when it ends; new rows meanwhile do not cut a read short.
    val now by rememberUpdatedState(round)
    val shown by produceState(briefs.known(round), round.since, round.takeUnless { live }, active, lifecycle) {
        if (active) lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            var tries = 0
            do {
                value = briefs.of(context, now, live)
                val again = live || (value.failed && ++tries < 3)
                if (again) delay(5_000)
            } while (again)
        }
    }
    val brief = shown.brief
    val unread = brief == null && shown.failed
    val title = stringResource(R.string.orbit_round_title, round.number)
    Surface(
        onClick = { onOpen(round.process(title, live)) },
        shape = RoundedCornerShape(16.dp),
        color = colors.surfaceContainerLow,
        modifier = modifier.fillMaxWidth().padding(horizontal = 4.dp).semantics { role = Role.Button },
    ) {
        Column(Modifier.padding(horizontal = 16.dp, vertical = 12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(clockTime(round.since), style = MaterialTheme.typography.titleSmall, fontWeight = FontWeight.SemiBold,
                    modifier = Modifier.weight(1f))
                when {
                    live -> OrbitStatusPill(R.string.orbit_process_subagent_running, colors.primary)
                    status == SubagentRunStatus.FAILED.name -> OrbitStatusPill(R.string.orbit_process_subagent_failed, colors.error)
                    status == SubagentRunStatus.CANCELLED.name || status == SubagentRunStatus.INTERRUPTED.name || round.unanswered ->
                        OrbitStatusPill(R.string.orbit_process_subagent_stopped, colors.onSurfaceVariant)
                }
            }
            // Room is kept until its words are read, so the list hardly moves when they come.
            if (unread) {
                Text(stringResource(R.string.orbit_round_unread), style = MaterialTheme.typography.bodyMedium, color = colors.onSurfaceVariant)
            } else if (brief?.asked != "") {
                Text(brief?.let { stringResource(R.string.orbit_process_subagent_task_line, it.asked) }.orEmpty(),
                    style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            if (!unread && brief?.said != "") {
                Text(brief?.said.orEmpty(), style = MaterialTheme.typography.bodyMedium,
                    minLines = if (brief == null) 2 else 1, maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
            // What shows is from while it went on, and may lack how it ended.
            if (brief != null && shown.failed && !live) {
                Text(stringResource(R.string.orbit_round_stale), style = MaterialTheme.typography.bodySmall, color = readableErrorColor())
            }
            Text(
                buildAnnotatedString {
                    append(title)
                    if (round.answeredAt > round.since) append(" · " + formatToolExecutionDuration(context, round.answeredAt - round.since))
                    brief?.let {
                        if (it.steps > 0) append(" · " + pluralStringResource(R.plurals.orbit_round_steps, it.steps, it.steps))
                        if (it.failedSteps > 0) {
                            append(" · ")
                            withStyle(SpanStyle(color = readableErrorColor())) {
                                append(stringResource(R.string.orbit_round_steps_failed, it.failedSteps))
                            }
                        }
                        if (it.agents > 0) append(" · " + pluralStringResource(R.plurals.orbit_round_agents, it.agents, it.agents))
                    }
                },
                style = MaterialTheme.typography.labelSmall, color = colors.onSurfaceVariant,
            )
        }
    }
}

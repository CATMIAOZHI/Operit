package com.ai.assistance.operit.ui.features.orbit

import android.content.Context
import android.text.format.DateUtils
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.runtime.withFrameNanos
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.heading
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.SpanStyle
import androidx.compose.ui.text.buildAnnotatedString
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.text.withStyle
import androidx.compose.ui.unit.dp
import com.ai.assistance.operit.R
import com.ai.assistance.operit.api.chat.ChatRuntimeHolder
import com.ai.assistance.operit.data.preferences.OrbitProfile
import com.ai.assistance.operit.data.preferences.OrbitSideChat
import com.ai.assistance.operit.ui.common.readableErrorColor
import kotlinx.coroutines.launch

/** Orbit's own chats: the main one, the open side chats (pinned, then the latest used) and the archived ones. */
private class OwnChats(val main: OrbitDevChat, val side: List<OrbitDevChat>, val archived: List<OrbitDevChat>) {
    val all = listOf(main) + side + archived
}

private fun ownChats(orbit: OrbitProfile, mainTitle: String, lastMessageAt: Map<String, Long>): OwnChats {
    fun used(side: OrbitSideChat) = lastMessageAt[side.chatId] ?: side.createdAt
    fun row(side: OrbitSideChat, icon: String) = OrbitDevChat(side.chatId, side.title, icon, used(side))
    val (archived, open) = orbit.sideChats.partition { it.archived }
    return OwnChats(
        OrbitDevChat(orbit.chatId, mainTitle, "house", lastMessageAt[orbit.chatId] ?: 0L),
        open.sortedWith(compareByDescending<OrbitSideChat> { it.pinnedAt }.thenByDescending(::used))
            .map { row(it, if (it.pinned) "pin" else "message-circle") },
        archived.sortedByDescending(::used).map { row(it, "archive") },
    )
}

/** One group of the list. Of a long one the first page shows the start; [kind] shows it whole. */
private class DevChatGroup(
    val key: String, val title: Int, val kind: OrbitDevChatKind, val chats: List<OrbitDevChat>,
    /** Older ones were not read. */
    val more: Boolean = false,
)

/** How many chats of each group the first page shows, and how many viewed before. */
private const val GROUP_START = 5
private const val SEEN_SHOWN = 3
/** Up to this many chats need no search and no kinds. */
private const val FEW_CHATS = 6

/**
 * Picks which of Orbit's chats the developer view shows. The first page has the main chat, those viewed
 * before and the start of each group; the buttons on top, or a group's "see all", show one kind whole.
 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun OrbitDevChatSheet(
    orbit: OrbitProfile,
    currentChatId: String,
    picker: OrbitDevPicker,
    onSelect: (String) -> Unit,
    /** A chat Orbit's own hide. */
    onSelectHidden: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)
    val scope = rememberCoroutineScope()
    val runtimes = remember(context) { ChatRuntimeHolder.getInstance(context.applicationContext) }
    val streaming by remember(runtimes) { runtimes.streamingChatIds }.collectAsState(runtimes.streamingChatIdsNow())
    val mainTitle = stringResource(R.string.orbit_chats_main)
    val hidden = picker.chats
    val own = remember(orbit, mainTitle, hidden) { ownChats(orbit, mainTitle, hidden?.lastMessageAt.orEmpty()) }
    val groups = remember(own, hidden) {
        listOf(
            DevChatGroup("side", R.string.orbit_chats_side_section, OrbitDevChatKind.CHATS, own.side),
            DevChatGroup("agent", R.string.orbit_dev_chats_subagents, OrbitDevChatKind.AGENTS, hidden?.agents.orEmpty(),
                more = (hidden?.agents?.size ?: 0) >= OrbitDevChats.AGENTS),
            DevChatGroup("task", R.string.orbit_dev_chats_tasks, OrbitDevChatKind.TASKS, hidden?.tasks.orEmpty(),
                more = (hidden?.tasks?.size ?: 0) >= OrbitDevChats.TASKS),
            DevChatGroup("review", R.string.orbit_dev_chats_reviews, OrbitDevChatKind.REVIEWS, hidden?.reviews.orEmpty(),
                more = (hidden?.reviews?.size ?: 0) >= OrbitDevChats.REVIEWS),
            DevChatGroup("archived", R.string.orbit_chats_archived_title, OrbitDevChatKind.CHATS, own.archived),
        ).filter { it.chats.isNotEmpty() }
    }
    // Settled as the sheet opens, so it does not change its height under the finger.
    val tall = remember { picker.chats == null || groups.sumOf { it.chats.size } > FEW_CHATS }
    // A run that never reached the model: its details, in place of an empty chat.
    var runInfo by remember { mutableStateOf<OrbitDevChat?>(null) }
    var query by remember { mutableStateOf("") }
    val words = query.trim()
    val kind = if (tall) picker.kind else OrbitDevChatKind.ALL
    // Only as the sheet opens: the chat picked last must not move while it closes.
    val seen = remember { picker.seen().filter { it != currentChatId && it != orbit.chatId } }
    fun pick(chat: OrbitDevChat) {
        if (chat.noChat) {
            runInfo = chat
            return
        }
        // The sheet slides down first, then the chat changes under it.
        scope.launch { sheetState.hide() }.invokeOnCompletion {
            onDismiss()
            if (chat.id != currentChatId) if (chat.id in orbit.talkChatIds) onSelect(chat.id) else onSelectHidden(chat.id)
        }
    }
    OrbitModalBottomSheet(
        onDismissRequest = onDismiss,
        sheetState = sheetState,
        containerColor = MaterialTheme.colorScheme.surfaceContainerHigh,
    ) {
        Column(
            Modifier.fillMaxWidth().then(if (tall) Modifier.fillMaxHeight(0.85f) else Modifier).navigationBarsPadding().imePadding(),
        ) {
            Text(
                stringResource(R.string.orbit_dev_view_switch_chat),
                style = MaterialTheme.typography.titleLarge,
                modifier = Modifier.padding(start = 24.dp, end = 24.dp, bottom = 12.dp).semantics { heading() },
            )
            if (tall) {
                Box(Modifier.padding(horizontal = 20.dp)) {
                    SearchPill(query, {
                        query = it
                        picker.list.requestScrollToItem(0)
                    }, placeholder = stringResource(R.string.orbit_dev_chats_search))
                }
                KindChips(kind, groups.mapTo(HashSet()) { it.kind }, onPick = picker::show)
            }
            val found = remember(groups, words, kind) {
                groups.filter { kind == OrbitDevChatKind.ALL || it.kind == kind }.mapNotNull { group ->
                    val chats = if (words.isEmpty()) group.chats else group.chats.filter { it.matches(words) }
                    if (chats.isEmpty()) null else group to chats
                }
            }
            val showMain = (kind == OrbitDevChatKind.ALL || kind == OrbitDevChatKind.CHATS) && own.main.matches(words)
            // What a search finds shows whole on the first page too.
            val brief = kind == OrbitDevChatKind.ALL && words.isEmpty() && tall
            val seenShown = remember(brief, seen, own, hidden) {
                if (!brief) emptyList() else seen.mapNotNull { id -> own.all.firstOrNull { it.id == id } ?: hidden?.find(id) }.take(SEEN_SHOWN)
            }
            LazyColumn(
                Modifier.fillMaxWidth().weight(1f, fill = tall),
                state = picker.list,
                contentPadding = PaddingValues(start = 12.dp, end = 12.dp, bottom = 16.dp),
            ) {
                fun rows(key: String, chats: List<OrbitDevChat>) = items(chats, key = { "$key:${it.id}" }) { chat ->
                    DevChatRow(chat, chat.id == currentChatId, chat.live || chat.id in streaming, Modifier.animateItem()) { pick(chat) }
                }
                if (showMain) rows("main", listOf(own.main))
                if (seenShown.isNotEmpty()) {
                    item(key = "seen-title") { GroupTitle(stringResource(R.string.orbit_dev_chats_seen), Modifier.animateItem()) }
                    rows("seen", seenShown)
                }
                found.forEach { (group, chats) ->
                    // The chat shown now stays in its group, however far down it is.
                    val shown = if (!brief) chats else chats.filterIndexed { index, chat -> index < GROUP_START || chat.id == currentChatId }
                    // The archived chats come after the main chat and the side chats under their title.
                    val at = if (group.key == "archived") 1 + (if (own.side.isEmpty()) 0 else own.side.size + 1) else 0
                    item(key = "${group.key}-title") {
                        GroupTitle(
                            "${stringResource(group.title)} · ${chats.size}${if (group.more && words.isEmpty()) "+" else ""}",
                            Modifier.animateItem(),
                            onAll = if (shown.size < chats.size) ({ picker.show(group.kind, at) }) else null,
                        )
                    }
                    rows(group.key, shown)
                }
                when {
                    picker.failed -> item(key = "failed") {
                        CenteredAction(stringResource(R.string.orbit_activity_earlier_retry), onClick = picker::retry)
                    }
                    hidden == null -> loadingRow()
                    !showMain && found.isEmpty() -> item(key = "none") { EmptyHint(stringResource(R.string.orbit_dev_chats_none)) }
                }
            }
        }
    }
    runInfo?.let { chat -> RunInfoDialog(chat) { runInfo = null } }
}

/** What to list, side by side; only kinds there are, and the one picked, which stays in sight. */
@Composable
private fun KindChips(selected: OrbitDevChatKind, there: Set<OrbitDevChatKind>, onPick: (OrbitDevChatKind) -> Unit) {
    val picked = remember { BringIntoViewRequester() }
    LaunchedEffect(selected) {
        // The row is laid out by the next frame.
        withFrameNanos { }
        picked.bringIntoView()
    }
    Row(
        Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(horizontal = 20.dp, vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        OrbitDevChatKind.entries.forEach { kind ->
            // Orbit's main chat is always there.
            if (kind != OrbitDevChatKind.ALL && kind != OrbitDevChatKind.CHATS && kind != selected && kind !in there) return@forEach
            FilterChip(
                selected = kind == selected,
                onClick = { onPick(kind) },
                label = {
                    Text(stringResource(when (kind) {
                        OrbitDevChatKind.ALL -> R.string.orbit_agents_filter_all
                        OrbitDevChatKind.CHATS -> R.string.orbit_chats_title
                        OrbitDevChatKind.AGENTS -> R.string.orbit_dev_chats_subagents
                        OrbitDevChatKind.TASKS -> R.string.orbit_dev_chats_tasks
                        OrbitDevChatKind.REVIEWS -> R.string.orbit_dev_chats_reviews
                    }), maxLines = 1)
                },
                modifier = if (kind == selected) Modifier.bringIntoViewRequester(picked) else Modifier,
            )
        }
    }
}

@Composable
private fun GroupTitle(title: String, modifier: Modifier = Modifier, onAll: (() -> Unit)? = null) {
    Row(modifier.fillMaxWidth().padding(top = 8.dp).heightIn(min = 40.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(title, style = MaterialTheme.typography.labelLarge, color = MaterialTheme.colorScheme.onSurfaceVariant,
            modifier = Modifier.weight(1f).padding(start = 12.dp).semantics { heading() })
        if (onAll != null) TextButton(onClick = onAll) { Text(stringResource(R.string.orbit_dev_chats_all)) }
    }
}

/** One chat: its name, then when it last did something, how it stands and where it came from. */
@Composable
private fun DevChatRow(chat: OrbitDevChat, current: Boolean, live: Boolean, modifier: Modifier, onClick: () -> Unit) {
    val context = LocalContext.current
    val colors = MaterialTheme.colorScheme
    val time = remember(chat.time, context) { if (chat.time > 0) timeOf(context, chat.time) else null }
    Row(
        modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp))
            .then(if (current) Modifier.background(colors.onSurface.copy(alpha = 0.07f)) else Modifier)
            .clickable(role = Role.Button, onClick = onClick)
            .semantics { selected = current }
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (chat.icon == null) Box(Modifier.size(36.dp), contentAlignment = Alignment.Center) {
            OrbitAgentMark(chat.id, spinning = live, Modifier.size(26.dp))
        } else Box(Modifier.size(36.dp).clip(CircleShape).background(colors.surface), contentAlignment = Alignment.Center) {
            Icon(orbitIcon(chat.icon), contentDescription = null, modifier = Modifier.size(18.dp))
        }
        Spacer(Modifier.width(12.dp))
        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(2.dp)) {
            Text(chat.title, style = MaterialTheme.typography.bodyLarge,
                fontWeight = if (current) FontWeight.SemiBold else FontWeight.Normal,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
            val failedColor = readableErrorColor()
            // On one line here; the opened details keep the line breaks.
            val parts = listOf(time.orEmpty(), chat.state, chat.detail.replace('\n', ' '))
            if (parts.any { it.isNotEmpty() }) {
                Text(
                    buildAnnotatedString {
                        parts.forEachIndexed { index, part ->
                            if (part.isEmpty()) return@forEachIndexed
                            if (length > 0) append(" · ")
                            if (index == 1 && chat.failed) withStyle(SpanStyle(color = failedColor)) { append(part) } else append(part)
                        }
                    },
                    style = MaterialTheme.typography.bodySmall, color = colors.onSurfaceVariant,
                    maxLines = 2, overflow = TextOverflow.Ellipsis,
                )
            }
        }
        // A subagent's mark turns while it works; the others show the side menu's circle.
        if (live && chat.icon != null) {
            val running = stringResource(R.string.orbit_chats_running)
            CircularProgressIndicator(
                Modifier.padding(start = 10.dp).size(16.dp).semantics { contentDescription = running }, strokeWidth = 2.dp,
            )
        }
        if (current) Icon(orbitIcon("check"), contentDescription = null, modifier = Modifier.padding(start = 10.dp).size(18.dp))
    }
}

/** The clock time today, else the day too: runs of one task are often only minutes apart. */
private fun timeOf(context: Context, time: Long): String = DateUtils.formatDateTime(
    context, time,
    if (DateUtils.isToday(time)) DateUtils.FORMAT_SHOW_TIME
    else DateUtils.FORMAT_SHOW_DATE or DateUtils.FORMAT_SHOW_TIME or DateUtils.FORMAT_ABBREV_MONTH,
)

@Composable
private fun RunInfoDialog(run: OrbitDevChat, onDismiss: () -> Unit) {
    val context = LocalContext.current
    OrbitAwareAlertDialog(
        onDismissRequest = onDismiss,
        title = { Text(run.title) },
        text = {
            SelectionContainer {
                Column(Modifier.verticalScroll(rememberScrollState()), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(stringResource(R.string.orbit_dev_task_no_chat), style = MaterialTheme.typography.bodyMedium)
                    Text(
                        listOf(timeOf(context, run.time), run.state, run.detail).filter { it.isNotEmpty() }.joinToString("\n"),
                        style = MaterialTheme.typography.bodySmall,
                        fontFamily = FontFamily.Monospace,
                    )
                }
            }
        },
        confirmButton = { TextButton(onClick = onDismiss) { Text(stringResource(R.string.floating_close)) } },
    )
}

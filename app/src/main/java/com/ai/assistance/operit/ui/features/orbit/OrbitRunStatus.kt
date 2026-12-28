package com.ai.assistance.operit.ui.features.orbit

import android.content.Context
import androidx.annotation.StringRes
import androidx.compose.animation.AnimatedContent
import androidx.compose.animation.Crossfade
import androidx.compose.animation.core.tween
import androidx.compose.animation.fadeIn
import androidx.compose.animation.fadeOut
import androidx.compose.animation.togetherWith
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.State
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.snapshotFlow
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalWindowInfo
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.LiveRegionMode
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.liveRegion
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.ai.assistance.operit.R
import com.ai.assistance.operit.api.chat.ChatRuntimeHolder
import com.ai.assistance.operit.api.chat.ChatRuntimeSlot
import com.ai.assistance.operit.api.chat.llmprovider.ChatWait
import com.ai.assistance.operit.api.chat.llmprovider.LlmNetwork
import com.ai.assistance.operit.api.chat.llmprovider.LlmWait
import com.ai.assistance.operit.core.agent.collaboration.CollaborationCoordinator
import com.ai.assistance.operit.core.agent.collaboration.CollaborationTools
import com.ai.assistance.operit.core.tools.ToolExecutionTimingKey
import com.ai.assistance.operit.core.tools.ToolExecutionTimingRepository
import com.ai.assistance.operit.core.tools.ToolExecutionTimingSnapshot
import com.ai.assistance.operit.data.model.InputProcessingState
import com.ai.assistance.operit.data.model.ToolExecutionState
import com.ai.assistance.operit.data.preferences.OrbitAppearance
import com.ai.assistance.operit.features.orbit.OrbitBrowserControl
import com.ai.assistance.operit.pet.PetActivity
import com.ai.assistance.operit.services.ChatServiceCore
import com.ai.assistance.operit.ui.features.chat.components.LocalOrbitSpeakingRequest
import com.ai.assistance.operit.ui.theme.RainyPinkHover
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.flatMapLatest
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.transform
import kotlinx.coroutines.flow.transformLatest

// Orbit keeps the transcript composed behind its other pages. Stop collecting and animating there.
internal val LocalOrbitChatVisible = compositionLocalOf<State<Boolean>?> { null }
internal val LocalOrbitChatAppearance = compositionLocalOf { OrbitAppearance() }

internal enum class OrbitRunIndicator { NONE, DOTS, DETAILS }

/** The detailed row observes its own run, including scheduled turns and manual compaction. */
internal fun OrbitAppearance.runIndicator(
    loading: Boolean, userWaiting: Boolean, waitingForSummary: Boolean,
    /** Its request cannot get out: dots alone would look stuck. */
    waitingForConnection: Boolean = false,
): OrbitRunIndicator = when {
    detailedRunStatus || waitingForConnection -> OrbitRunIndicator.DETAILS
    (loading && userWaiting) || waitingForSummary -> OrbitRunIndicator.DOTS
    else -> OrbitRunIndicator.NONE
}

/** What the chat waits for while a model request it needs cannot get out. */
@Composable
internal fun connectionWaitOf(chatId: String): LlmWait? {
    val app = LocalContext.current.applicationContext
    return remember(chatId, app) { connectionWait(chatId, LlmNetwork.waiting) { orbitRun(app, chatId) } }.collectAsState(null).value
}

/** A summary written ahead counts only while the chat is being compacted, which then waits for it. */
@OptIn(ExperimentalCoroutinesApi::class)
internal fun connectionWait(
    chatId: String,
    waiting: Flow<Map<String, ChatWait>>,
    run: () -> Flow<InputProcessingState?>,
): Flow<LlmWait?> = waiting.map { it[chatId] }.distinctUntilChanged().flatMapLatest { wait ->
    if (wait?.now != null || wait?.ahead == null) flowOf(wait?.now)
    else run().map { state -> wait.ahead.takeIf { state is InputProcessingState.Summarizing } }
}.distinctUntilChanged()

/** The chat's run in the main window or the floating one. */
private fun orbitRun(app: Context, chatId: String): Flow<InputProcessingState?> {
    val holder = ChatRuntimeHolder.getInstance(app)
    val main = holder.getCore(ChatRuntimeSlot.MAIN).orbitRun(chatId)
    val floating = holder.observeFloating<InputProcessingState?>(null) { it.orbitRun(chatId) }
    return combine(main, floating) { here, there -> here ?: there }.distinctUntilChanged()
}

internal data class OrbitRunStatus(
    @param:StringRes val label: Int,
    @param:StringRes val tool: Int? = null,
    val count: Int = 0,
)

@Composable
@OptIn(ExperimentalCoroutinesApi::class)
internal fun OrbitRunStatusRow(chatId: String) {
    if (LocalOrbitChatVisible.current?.value != true) return
    val app = LocalContext.current.applicationContext
    val speech = LocalOrbitSpeakingRequest.current
    val status by remember(chatId, app, speech) {
        val holder = ChatRuntimeHolder.getInstance(app)
        val core = holder.getCore(ChatRuntimeSlot.MAIN)
        val run = orbitRun(app, chatId)
        val browser = OrbitBrowserControl.waitingForUser.flatMapLatest { waiting ->
            if (waiting.isEmpty()) return@flatMapLatest flowOf(BrowserWait.NONE)
            val coordinator by lazy { CollaborationCoordinator.getInstance(app) }
            combine(
                core.activeStreamingChatIds, core.inputProcessingStateByChatId,
                holder.observeFloating(emptySet()) { it.activeStreamingChatIds },
                holder.observeFloating(emptyMap()) { it.inputProcessingStateByChatId },
                ToolExecutionTimingRepository.timings,
            ) { active, states, floatingActive, floatingStates, timings ->
                browserWait(chatId, waiting, active + floatingActive, timings, rootOf = { coordinator.rootChatOf(it) }) { id ->
                    if (id in active) states[id] else floatingStates[id]
                }
            }
        }.distinctUntilChanged().flowOn(Dispatchers.Default)
        val connection = connectionWait(chatId, LlmNetwork.waiting) { run }
        orbitRunStatuses(run, snapshotFlow { speech?.value }, browser, connection).holdOrbitStatuses()
    }.collectAsState(initial = null)
    // Only enter/exit fades the whole row. The mark keeps turning across label changes.
    AnimatedContent(
        targetState = status,
        contentKey = { it != null },
        transitionSpec = { (fadeIn(tween(150)) togetherWith fadeOut(tween(150))).using(null) },
        label = "Orbit run",
    ) { shown ->
        if (shown != null) OrbitRunLabel(shown)
    }
}

@Composable
private fun OrbitRunLabel(shown: OrbitRunStatus) {
    val text = when {
        shown.tool != null -> stringResource(shown.label, stringResource(shown.tool), shown.count)
        shown.count > 1 -> stringResource(shown.label, shown.count)
        else -> stringResource(shown.label)
    }
    val color = MaterialTheme.colorScheme.onSurfaceVariant
    Row(
        modifier = Modifier.padding(start = 4.dp, top = 6.dp, bottom = 6.dp).clearAndSetSemantics {
            contentDescription = text
            liveRegion = LiveRegionMode.Polite
        },
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        OrbitRunLogo()
        Crossfade(text, animationSpec = tween(180), label = "Orbit run status") { label ->
            Text(label, style = MaterialTheme.typography.bodySmall, color = color,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
    }
}

@Composable
private fun OrbitRunLogo() {
    // Only the layer rotates. At 20 dp, 30 updates/s move its rim by less than a dp per update.
    val angle = remember { mutableFloatStateOf(0f) }
    if (LocalWindowInfo.current.isWindowFocused) LaunchedEffect(Unit) {
        val scale = coroutineContext[MotionDurationScale]
        var last = android.os.SystemClock.uptimeMillis()
        while (true) {
            val rate = scale?.scaleFactor ?: 1f
            if (rate == 0f) {
                snapshotFlow { scale?.scaleFactor }.first { it != 0f }
                last = android.os.SystemClock.uptimeMillis()
            } else {
                delay(33)
                val now = android.os.SystemClock.uptimeMillis()
                angle.floatValue = (angle.floatValue + (now - last) * 0.15f / rate) % 360f
                last = now
            }
        }
    }
    val appearance = LocalOrbitChatAppearance.current
    // A companion may customize just the core or ring. Use the avatar's own defaults for the
    // other part, and the pink launcher mark only if neither color has been chosen.
    val useBrandMark = appearance.logoUserColor == null && appearance.logoOrbitColor == null
    OrbitLogoAvatar(
        PetActivity.IDLE, animate = false,
        userColor = if (useBrandMark) RainyPinkHover else orbitLogoColor(appearance.logoUserColor),
        orbitColor = if (useBrandMark) RainyPinkHover else orbitLogoColor(appearance.logoOrbitColor),
        modifier = Modifier.size(20.dp).graphicsLayer { rotationZ = angle.floatValue },
    )
}

// Each window retains the states of old runs. Only a running chat (including scheduled wake-ups)
// or a summary before / between runs may speak for this chat.
private fun ChatServiceCore.orbitRun(chatId: String): Flow<InputProcessingState?> =
    combine(activeStreamingChatIds, inputProcessingStateByChatId) { active, states ->
        val state = states[chatId]
        when {
            state is InputProcessingState.Summarizing -> state
            chatId in active -> state ?: InputProcessingState.Idle
            else -> null
        }
    }.distinctUntilChanged()

internal enum class BrowserWait { NONE, HERE, AGENT }

internal fun browserWait(
    chatId: String,
    waiting: Set<String>,
    active: Set<String>,
    timings: Map<ToolExecutionTimingKey, ToolExecutionTimingSnapshot>,
    rootOf: (String) -> String,
    stateOf: (String) -> InputProcessingState?,
): BrowserWait {
    if (waiting.isEmpty() || chatId !in active) return BrowserWait.NONE
    if (chatId in waiting) return BrowserWait.HERE
    // wait_agent can resume on any descendant's result, including a sibling of a held browser.
    val agents = active.filter { it != chatId && rootOf(it) == chatId }
    fun waitsOnAgents(id: String): Boolean {
        val batch = stateOf(id) as? InputProcessingState.ExecutingTool ?: return false
        return batch.currentToolStatus(timings).label == R.string.orbit_run_wait_agents
    }
    return if (agents.any { it in waiting } && agents.all { it in waiting || waitsOnAgents(it) }) {
        BrowserWait.AGENT
    } else BrowserWait.NONE
}

@OptIn(ExperimentalCoroutinesApi::class)
internal fun orbitRunStatuses(
    run: Flow<InputProcessingState?>,
    speakingRequest: Flow<String?>,
    browser: Flow<BrowserWait>,
    /** What this chat's model request waits for. */
    connection: Flow<LlmWait?> = flowOf(null),
): Flow<OrbitRunStatus?> = run.flatMapLatest { state ->
    when (state) {
        null -> flowOf(null)
        is InputProcessingState.Summarizing -> flowOf(OrbitRunStatus(R.string.pet_summarizing))
        is InputProcessingState.ExecutingTool -> runningTools(state)
        is InputProcessingState.ToolProgress -> flowOf(orbitToolStatus(listOf(state.toolName)))
        is InputProcessingState.Receiving -> speakingRequest.map { spoken ->
            if (spoken != null && spoken == state.samplingId) OrbitRunStatus(R.string.orbit_profile_running_untitled)
            else OrbitRunStatus(R.string.pet_thinking)
        }
        else -> flowOf(OrbitRunStatus(R.string.pet_thinking))
    }
}.combine(connection) { status, waiting ->
    if (status != null && waiting != null) OrbitRunStatus(waiting.label) else status
}.combine(browser) { status, waiting ->
    val agentHeld = waiting == BrowserWait.AGENT && status?.label == R.string.orbit_run_wait_agents
    if (status != null && (waiting == BrowserWait.HERE || agentHeld)) OrbitRunStatus(R.string.orbit_run_wait_browser)
    else status
}.distinctUntilChanged()

private fun InputProcessingState.ExecutingTool.currentToolStatus(
    timings: Map<ToolExecutionTimingKey, ToolExecutionTimingSnapshot>,
): OrbitRunStatus {
    val scope = timingScopeId ?: return orbitToolStatus(listOf(toolName))
    // Each timing record identifies one call, even when a package target contains a comma.
    val running = mutableListOf<String>()
    var waiting = false
    for ((index, name) in invocations) {
        when (timings[ToolExecutionTimingKey(scope, index)]?.state) {
            ToolExecutionState.RUNNING -> running += name
            ToolExecutionState.WAITING_AUTHORIZATION -> waiting = true
            else -> Unit
        }
    }
    return when {
        running.isNotEmpty() -> orbitToolStatus(running)
        waiting -> OrbitRunStatus(R.string.tool_waiting_authorization)
        else -> OrbitRunStatus(R.string.pet_thinking)
    }
}

@OptIn(ExperimentalCoroutinesApi::class)
private fun runningTools(batch: InputProcessingState.ExecutingTool): Flow<OrbitRunStatus> =
    ToolExecutionTimingRepository.timings.map { batch.currentToolStatus(it) }.distinctUntilChanged().transformLatest { status ->
        // Automatic permission checks and the gap between serial groups are often only a few ms.
        if (status.label == R.string.tool_waiting_authorization || status.label == R.string.pet_thinking) delay(200)
        emit(status)
    }

/**
 * Hold each displayed label for two seconds. While held there is only one pending slot,
 * overwritten even by idle. Returning to the same label never restarts its clock. Idle
 * clears the row at the deadline without holding up the next run.
 */
internal fun Flow<OrbitRunStatus?>.holdOrbitStatuses(): Flow<OrbitRunStatus?> =
    conflate().distinctUntilChanged().transform { status ->
        emit(status)
        if (status != null) delay(2_000)
    }

internal fun orbitToolStatus(names: List<String>): OrbitRunStatus {
    val tools = names.map { it.trim().substringAfterLast(':').lowercase() }
    if (tools.all { it == "wait_agent" || it == "task" }) return OrbitRunStatus(R.string.orbit_run_wait_agents)
    val first = tools.firstNotNullOfOrNull(::orbitToolNameRes)
    return when {
        first == null && tools.size == 1 -> OrbitRunStatus(R.string.orbit_activity_tool)
        first == null -> OrbitRunStatus(R.string.orbit_run_calling_count, count = tools.size)
        tools.size == 1 -> OrbitRunStatus(R.string.orbit_run_calling, first)
        else -> OrbitRunStatus(R.string.orbit_run_calling_many, first, tools.size)
    }
}

// ExecutingTool supplies resolved names, not localized titles. Never show a package or tool id.
@StringRes
internal fun orbitToolNameRes(name: String): Int? = when {
    CollaborationTools.isCollaborationTool(name) -> R.string.orbit_dev_chats_subagents
    name == "visit_web" || name == "fetch_page" -> R.string.toolreg_visit_web_desc
    name == "orbit_read_web" -> R.string.toolreg_visit_web_desc
    name == "orbit_write_artifact" -> R.string.orbit_run_write_file
    name == "orbit_wait_for_user" -> R.string.orbit_step_wait_user
    name == "orbit_review_read" -> R.string.orbit_step_review_read
    "browser" in name || "web_session" in name -> R.string.orbit_browser_card_title
    name == "search_weather" -> R.string.tool_weather
    name == "search_chat_history" || name == "orbit_chat" -> R.string.chat_records_label
    name == "query_memory" || name == "get_memory_by_title" -> R.string.memory_search_hint2
    name == "memory_notes" || name == "orbit_goal_note" -> R.string.orbit_quote_notes
    "memory" in name || name == "link_memories" -> R.string.memory
    name == "list_files" -> R.string.list_files_test
    name == "find_files" || name == "grep_code" -> R.string.search_files
    name.startsWith("read_file") -> R.string.orbit_run_read_file
    name.startsWith("write_file") -> R.string.orbit_run_write_file
    name.startsWith("file_") || "_file" in name -> R.string.tool_category_file_management
    "terminal" in name || "shell" in name -> R.string.terminal
    "search" in name -> R.string.tool_web_search
    "skill" in name -> R.string.skills
    "package" in name -> R.string.orbit_packages_title
    name == "calculate" -> R.string.tool_calculator
    name == "get_time" || name == "get_current_date" -> R.string.orbit_run_time
    name == "device_info" || name == "orbit_device" -> R.string.device_info
    name == "orbit_task" -> R.string.orbit_profile_tab_activity
    name == "orbit_goal" || name == "orbit_goals" -> R.string.orbit_tab_goals
    name == "orbit_feed" -> R.string.orbit_tab_feed
    name == "orbit_idea" -> R.string.orbit_tab_ideas
    name == "orbit_tracking" -> R.string.orbit_tracking_section
    name == "orbit_voice" -> R.string.orbit_find_voice
    name == "orbit_models" -> R.string.orbit_models_title
    name == "orbit_current_model" -> R.string.orbit_current_model_title
    name == "orbit_app_version" -> R.string.orbit_app_version_title
    name.startsWith("orbit_calendar") -> R.string.orbit_phone_calendar
    name.startsWith("orbit_mail") || name.startsWith("orbit_imap_mail") -> R.string.token_activity_email
    else -> null
}

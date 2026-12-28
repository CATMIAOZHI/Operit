package com.ai.assistance.operit.ui.features.orbit

import com.ai.assistance.operit.R
import com.ai.assistance.operit.api.chat.llmprovider.ChatWait
import com.ai.assistance.operit.api.chat.llmprovider.LlmWait
import com.ai.assistance.operit.core.tools.ToolExecutionTimingRepository
import com.ai.assistance.operit.data.model.AITool
import com.ai.assistance.operit.data.model.InputProcessingState
import com.ai.assistance.operit.data.model.ToolInvocation
import com.ai.assistance.operit.data.preferences.OrbitAppearance
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.currentTime
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Test

@OptIn(ExperimentalCoroutinesApi::class)
class OrbitRunStatusTest {
    private val thinking = OrbitRunStatus(R.string.pet_thinking)
    private val replying = OrbitRunStatus(R.string.orbit_profile_running_untitled)
    private val reading = OrbitRunStatus(R.string.orbit_run_calling, R.string.orbit_run_read_file)

    @Test fun typingDotsOnlyShowForUserRepliesAndQueuedSendsWhenDetailsAreOff() {
        val classic = OrbitAppearance()
        assertEquals(OrbitRunIndicator.NONE, classic.runIndicator(loading = false, userWaiting = true, waitingForSummary = false))
        assertEquals(OrbitRunIndicator.NONE, classic.runIndicator(loading = true, userWaiting = false, waitingForSummary = false))
        assertEquals(OrbitRunIndicator.DOTS, classic.runIndicator(loading = false, userWaiting = false, waitingForSummary = true))
        fun reply(appearance: OrbitAppearance) =
            appearance.runIndicator(loading = true, userWaiting = true, waitingForSummary = false)
        val detailed = classic.copy(detailedRunStatus = true)
        assertEquals(OrbitRunIndicator.DOTS, reply(classic))
        assertEquals(OrbitRunIndicator.DETAILS, reply(detailed))
        assertEquals(OrbitRunIndicator.DOTS, reply(detailed.copy(detailedRunStatus = false)))
        assertEquals(OrbitRunIndicator.DETAILS, detailed.runIndicator(loading = true, userWaiting = false, waitingForSummary = false))
        assertEquals(OrbitRunIndicator.DETAILS, detailed.runIndicator(loading = false, userWaiting = false, waitingForSummary = true))
    }

    @Test fun showsOnlyTheLatestAtEachDeadlineAndDropsPendingWorkWhenFinished() = runTest {
        val source = MutableStateFlow<OrbitRunStatus?>(null)
        val shown = mutableListOf<Pair<Long, OrbitRunStatus?>>()
        source.holdOrbitStatuses().onEach { shown += currentTime to it }.launchIn(backgroundScope)
        runCurrent()
        source.value = thinking
        advanceTimeBy(500)
        source.value = reading
        advanceTimeBy(1_499)
        source.value = replying
        runCurrent()
        assertEquals(listOf(0L to null, 0L to thinking), shown)
        advanceTimeBy(1)
        runCurrent()
        assertEquals(2_000L to replying, shown.last())
        source.value = reading
        advanceTimeBy(500)
        source.value = null
        advanceTimeBy(1_499)
        assertEquals(3, shown.size)
        advanceTimeBy(1)
        runCurrent()
        assertEquals(4_000L to null, shown.last())
        source.value = reading
        runCurrent()
        assertEquals(4_000L to reading, shown.last())
    }

    @Test fun returningToTheSameTextDoesNotExtendItsMinimumAndCancellationDropsPendingChanges() = runTest {
        val source = MutableStateFlow<OrbitRunStatus?>(thinking)
        val shown = mutableListOf<Pair<Long, OrbitRunStatus?>>()
        val job = source.holdOrbitStatuses().onEach { shown += currentTime to it }.launchIn(backgroundScope)
        advanceTimeBy(1_000)
        source.value = reading
        advanceTimeBy(500)
        source.value = thinking
        advanceTimeBy(600)
        source.value = replying
        runCurrent()
        assertEquals(listOf(0L to thinking, 2_100L to replying), shown)
        source.value = reading
        runCurrent()
        job.cancel()
        advanceTimeBy(3_000)
        assertEquals(2, shown.size)
    }

    @Test fun receivingOnlyCountsNewVisibleSpeechAfterToolsAndIdleIgnoresHandoff() = runTest {
        val run = MutableStateFlow<InputProcessingState?>(InputProcessingState.Receiving("", "one"))
        val words = MutableStateFlow<String?>(null)
        val held = MutableStateFlow(BrowserWait.NONE)
        val shown = mutableListOf<OrbitRunStatus?>()
        orbitRunStatuses(run, words, held).onEach { shown += it }.launchIn(backgroundScope)
        runCurrent()
        words.value = "one"
        runCurrent()
        run.value = InputProcessingState.ProcessingToolResult("read_file")
        runCurrent()
        run.value = InputProcessingState.Receiving("", "two")
        runCurrent()
        assertEquals(listOf(thinking, replying, thinking), shown)
        // A fresh collector after returning from the profile must also ignore the old words.
        assertEquals(thinking, orbitRunStatuses(run, words, held).first())
        words.value = "two"
        runCurrent()
        assertEquals(replying, shown.last())
        held.value = BrowserWait.AGENT
        runCurrent()
        assertEquals(replying, shown.last())
        run.value = InputProcessingState.ExecutingTool("wait_agent")
        runCurrent()
        assertEquals(OrbitRunStatus(R.string.orbit_run_wait_browser), shown.last())
        held.value = BrowserWait.HERE
        run.value = InputProcessingState.ExecutingTool("browser_click")
        runCurrent()
        assertEquals(OrbitRunStatus(R.string.orbit_run_wait_browser), shown.last())
        run.value = null
        runCurrent()
        assertEquals(null, shown.last())
        held.value = BrowserWait.NONE
        run.value = InputProcessingState.Summarizing("")
        runCurrent()
        assertEquals(OrbitRunStatus(R.string.pet_summarizing), shown.last())
    }

    @Test fun aRunWithoutAConnectionSaysSoUntilItGoesOnOrEnds() = runTest {
        val run = MutableStateFlow<InputProcessingState?>(InputProcessingState.Receiving("", "one"))
        val connection = MutableStateFlow<LlmWait?>(LlmWait.NETWORK)
        val shown = mutableListOf<OrbitRunStatus?>()
        orbitRunStatuses(run, flowOf(null), flowOf(BrowserWait.NONE), connection).onEach { shown += it }.launchIn(backgroundScope)
        runCurrent()
        connection.value = null
        runCurrent()
        connection.value = LlmWait.SERVER
        runCurrent()
        run.value = null
        runCurrent()
        assertEquals(
            listOf(OrbitRunStatus(R.string.orbit_run_wait_network), thinking, OrbitRunStatus(R.string.orbit_run_wait_server), null),
            shown,
        )
        val classic = OrbitAppearance()
        assertEquals(OrbitRunIndicator.DETAILS,
            classic.runIndicator(loading = true, userWaiting = true, waitingForSummary = false, waitingForConnection = true))
    }

    @Test fun aSummaryWrittenAheadIsWaitedForOnlyWhileCompacting() = runTest {
        val waiting = MutableStateFlow(mapOf("chat" to ChatWait(now = null, ahead = LlmWait.NETWORK)))
        val run = MutableStateFlow<InputProcessingState?>(InputProcessingState.Receiving("", "one"))
        val shown = mutableListOf<LlmWait?>()
        connectionWait("chat", waiting) { run }.onEach { shown += it }.launchIn(backgroundScope)
        runCurrent()
        run.value = InputProcessingState.Summarizing("")
        runCurrent()
        run.value = null
        runCurrent()
        waiting.value = mapOf("chat" to ChatWait(now = LlmWait.SERVER, ahead = LlmWait.NETWORK))
        runCurrent()
        waiting.value = emptyMap()
        runCurrent()
        assertEquals(listOf(null, LlmWait.NETWORK, null, LlmWait.SERVER, null), shown)
    }

    @Test fun timingScopeAndInvocationIndexSelectActualRunningCallsAndAuthorization() = runTest {
        val call = ToolInvocation(AITool("read_file"), "", IntRange.EMPTY, callId = "test", invocationIndex = 3)
        val second = call.copy(tool = AITool("package_proxy"), callId = "other", invocationIndex = 4)
        val timings = ToolExecutionTimingRepository
        val scope = "orbit-row"
        timings.register(scope, call)
        timings.register(scope, second)
        try {
            timings.markWaitingAuthorization(scope, call)
            suspend fun status(row: String = scope, first: Int = 3, name: String = "read_file") = orbitRunStatuses(
                flowOf(InputProcessingState.ExecutingTool(
                    "$name, super_admin:terminal", row, mapOf(first to name, first + 1 to "super_admin:terminal"),
                )),
                flowOf(null), flowOf(BrowserWait.NONE),
            ).first()
            assertEquals(thinking, status("other-chat"))
            assertEquals(thinking, status(first = 6))
            assertEquals(OrbitRunStatus(R.string.tool_waiting_authorization), status())
            timings.markRunning(scope, call, 1)
            assertEquals(reading, status())
            timings.markRunning(scope, second, 2)
            assertEquals(OrbitRunStatus(R.string.orbit_run_calling_many, R.string.orbit_run_read_file, 2), status())
            timings.markWaitingExecution(scope, call)
            assertEquals(OrbitRunStatus(R.string.orbit_run_calling, R.string.terminal), status())
            assertEquals(OrbitRunStatus(R.string.orbit_run_calling, R.string.terminal), status(name = "pkg:foo, read_file"))
            val batch = InputProcessingState.ExecutingTool(
                "read_file, wait_agent", scope, mapOf(3 to "read_file", 4 to "wait_agent"),
            )
            fun wait() = browserWait(
                "root", setOf("held"), setOf("root", "parent", "held"), timings.timings.value, rootOf = { "root" },
            ) { batch }
            assertEquals(BrowserWait.AGENT, wait())
            timings.markRunning(scope, call, 3)
            assertEquals(BrowserWait.NONE, wait())
        } finally {
            timings.clearScope(scope)
        }
    }

    @Test fun heldAgentOnlyBlocksItsRootWhileNoOtherAgentCanRespond() {
        fun waiting(vararg active: String) = browserWait(
            "root", setOf("held"), active.toSet() + "root", emptyMap(), rootOf = { if (it == "unrelated") "other" else "root" },
        ) { if (it == "parent") InputProcessingState.ExecutingTool("wait_agent") else null }
        assertEquals(BrowserWait.NONE, waiting("working"))
        assertEquals(BrowserWait.NONE, waiting("held", "working"))
        assertEquals(BrowserWait.AGENT, waiting("held", "parent", "unrelated"))
    }

    @Test fun toolBatchesUseOnlyLocalizedNames() {
        assertEquals(reading, orbitToolStatus(listOf("read_file")))
        assertEquals(OrbitRunStatus(R.string.orbit_run_wait_agents), orbitToolStatus(listOf("wait_agent")))
        assertEquals(OrbitRunStatus(R.string.orbit_run_wait_agents), orbitToolStatus(listOf("task")))
        assertEquals(OrbitRunStatus(R.string.orbit_activity_tool), orbitToolStatus(listOf("unknown:custom")))
        assertEquals(OrbitRunStatus(R.string.orbit_run_calling_count, count = 2), orbitToolStatus(listOf("custom", "unknown")))
        assertEquals(OrbitRunStatus(R.string.orbit_run_calling_many, R.string.tool_web_search, 3),
            orbitToolStatus(listOf("google_search:search_web", "visit_web", "read_file")))
    }
}

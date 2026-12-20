package com.ai.assistance.operit.core.tools.phone

import com.ai.assistance.operit.core.tools.StringResultData
import com.ai.assistance.operit.data.model.ToolResult
import java.util.UUID
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Job
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import org.junit.Assert.*
import org.junit.Test

class PhoneActStreamTest {
    private companion object { const val TURN = "turn-1"; const val CHAT = "chat-1" }

    private class Started(val args: Map<String, String>, val rows: PhoneActionRows, val done: CompletableDeferred<ToolResult>)

    private fun tap(started: MutableList<Started>, direct: Boolean = true, proxy: Boolean = true, job: Job = Job()) =
        PhoneActTap(TURN, CHAT, direct, proxy, { args, rows, done, _ ->
            started += Started(args, rows, done); job
        }, null)

    /** Feeds [text] the way a provider does: a growing prefix, one chunk at a time. */
    private fun PhoneActTap.stream(name: String, text: String, chunk: Int = 7, index: Int = 0) {
        var end = 0
        while (end < text.length) {
            end = minOf(text.length, end + chunk)
            val prefix = text.substring(0, end)
            onArguments(index, name) { prefix }
        }
    }

    @Test fun eachActionStartsAsSoonAsItIsComplete() {
        val obs = UUID.randomUUID().toString()
        val started = mutableListOf<Started>()
        val tap = tap(started)
        val head = """{"session_id":"s1","observation_id":"$obs","actions":[{"action":"tap","element_index":3}"""
        tap.stream("phone_control:act", head)
        assertEquals(1, started.size)
        assertEquals("s1", started[0].args["session_id"])
        assertEquals(listOf(mapOf("action" to "tap", "element_index" to "3")), started[0].rows.snapshot())
        // A half-written second action is not sent.
        tap.onArguments(0, "phone_control:act") { "$head,{\"action\":\"type\",\"text\":\"blue" }
        assertEquals(1, started[0].rows.size)
        tap.onArguments(0, "phone_control:act") { "$head,{\"action\":\"type\",\"text\":\"blue\\\"tooth\"}]}" }
        assertEquals("blue\"tooth", started[0].rows.snapshot()[1]["text"])
        assertFalse(started[0].rows.isClosed)
    }

    @Test fun proxyCallStreamsOnlyForPhoneAct() {
        val obs = UUID.randomUUID().toString()
        val started = mutableListOf<Started>()
        tap(started).stream("package_proxy",
            """{"tool_name":"phone_control:act","params":{"session_id":"s","observation_id":"$obs","actions":[{"action":"back"},{"action":"tap","x":10,"y":20}]}}""")
        assertEquals(2, started.single().rows.size)
        val other = mutableListOf<Started>()
        tap(other).stream("package_proxy",
            """{"tool_name":"other:act","params":{"session_id":"s","observation_id":"${UUID.randomUUID()}","actions":[{"action":"back"}]}}""")
        assertTrue(other.isEmpty())
    }

    @Test fun onlyTheReplysFirstToolCallMayStream() {
        val started = mutableListOf<Started>()
        val tap = tap(started)
        tap.onArguments(0, "use_package") { """{"package_name":"x"}""" }
        tap.stream("phone_control:act",
            """{"session_id":"s","observation_id":"${UUID.randomUUID()}","actions":[{"action":"back"}]}""", index = 1)
        assertTrue(started.isEmpty())
    }

    @Test fun aFirstToolCallWithoutStreamedArgumentsStillHoldsTheFirstPlace() {
        val started = mutableListOf<Started>()
        val tap = tap(started)
        // Its start is told before any arguments (they may come whole, or never as deltas).
        tap.onArguments(0, "use_package") { "" }
        tap.stream("phone_control:act",
            """{"session_id":"s","observation_id":"${UUID.randomUUID()}","actions":[{"action":"back"}]}""", index = 1)
        assertTrue(started.isEmpty())
    }

    @Test fun aRetriedRequestThatWritesOtherActionsStopsTheAct() {
        val obs = UUID.randomUUID().toString()
        val started = mutableListOf<Started>()
        val tap = tap(started)
        tap.stream("phone_control:act", """{"session_id":"s","observation_id":"$obs","actions":[{"action":"back"}""")
        // The provider retries: the call is written again from the start, differently.
        tap.stream("phone_control:act", """{"session_id":"s","observation_id":"$obs","actions":[{"action":"tap","x":1,"y":2},{"action":"back"}]}""")
        val rows = started.single().rows
        assertEquals(PhoneActStreams.CHANGED, rows.cutReason)
        assertEquals(1, rows.size)
    }

    @Test fun aRetriedRequestThatWritesTheSameActionsGoesOn() {
        val obs = UUID.randomUUID().toString()
        val started = mutableListOf<Started>()
        val tap = tap(started)
        tap.stream("phone_control:act", """{"session_id":"s","observation_id":"$obs","actions":[{"action":"back"}""")
        tap.stream("phone_control:act", """{"session_id":"s","observation_id":"$obs","actions":[{"action":"back"},{"action":"tap","x":1,"y":2}]}""")
        val rows = started.single().rows
        assertNull(rows.cutReason)
        assertEquals(2, rows.size)
    }

    @Test fun aDeclinedRunLeavesTheFinishedCallToTheUsualPath() = runBlocking {
        val obs = UUID.randomUUID().toString()
        val started = mutableListOf<Started>()
        tap(started).stream("phone_control:act", """{"session_id":"s","observation_id":"$obs","actions":[{"action":"back"}]}""")
        started.single().done.complete(PhoneActStreams.DECLINED)
        assertNull(PhoneActStreams.claim(mapOf("session_id" to "s", "observation_id" to obs, "actions" to """[{"action":"back"}]"""), TURN, CHAT))
    }

    @Test fun onlyTheCallThatStartedTheActJoinsIt() = runBlocking {
        val obs = UUID.randomUUID().toString()
        val started = mutableListOf<Started>()
        tap(started).stream("phone_control:act", """{"session_id":"s","observation_id":"$obs","actions":[{"action":"back"}""")
        val rows = started.single().rows
        val args = mapOf("session_id" to "s", "observation_id" to obs, "actions" to """[{"action":"back"},{"action":"back"}]""")
        // Another chat, another turn, or another screen gets nothing, and adds nothing.
        assertNull(PhoneActStreams.claim(args, TURN, "other-chat"))
        assertNull(PhoneActStreams.claim(args, "other-turn", CHAT))
        assertNull(PhoneActStreams.claim(args + ("session_id" to "s2"), TURN, CHAT))
        assertEquals(1, rows.size)
        assertFalse(rows.isClosed)
    }

    @Test fun aRetryAddsNothingUntilItSaysWhichScreenItIsFor() {
        val obs = UUID.randomUUID().toString()
        val started = mutableListOf<Started>()
        val tap = tap(started)
        tap.stream("phone_control:act", """{"session_id":"s","observation_id":"$obs","actions":[{"action":"back"}""")
        // Written again with the actions first: the second waits for the identity.
        tap.onArguments(0, "phone_control:act") { """{"actions":[{"action":"back"},{"action":"tap","x":1,"y":2}],""" }
        val rows = started.single().rows
        assertEquals(1, rows.size)
        tap.onArguments(0, "phone_control:act") { """{"actions":[{"action":"back"},{"action":"tap","x":1,"y":2}],"session_id":"other",""" }
        assertEquals(PhoneActStreams.CHANGED, rows.cutReason)
        assertEquals(1, rows.size)
    }

    @Test fun stoppingTheWaitingCallStopsTheAct() = runBlocking {
        val obs = UUID.randomUUID().toString()
        val started = mutableListOf<Started>()
        val job = Job()
        tap(started, job = job).stream("phone_control:act", """{"session_id":"s","observation_id":"$obs","actions":[{"action":"back"}""")
        val claim = async { PhoneActStreams.claim(mapOf("session_id" to "s", "observation_id" to obs, "actions" to """[{"action":"back"}]"""), TURN, CHAT) }
        val rows = started.single().rows
        withTimeout(2_000) { while (!rows.isClosed) delay(10) }
        claim.cancel()
        withTimeout(2_000) { while (!job.isCancelled) delay(10) }
        assertEquals(PhoneActStreams.STOPPED, rows.cutReason)
    }

    @Test fun aRunCancelledBeforeItBeganStillAnswers() = runBlocking {
        val obs = UUID.randomUUID().toString()
        val started = mutableListOf<Started>()
        val job = Job()
        tap(started, job = job).stream("phone_control:act", """{"session_id":"s","observation_id":"$obs","actions":[{"action":"back"}]}""")
        job.cancel()
        val result = withTimeout(2_000) { started.single().done.await() }
        assertEquals(PhoneActStreams.STOPPED, result.error)
    }

    @Test fun callsThatWouldBeAskedAboutDoNotStream() {
        val started = mutableListOf<Started>()
        tap(started, direct = false).stream("phone_control:act",
            """{"session_id":"s","observation_id":"${UUID.randomUUID()}","actions":[{"action":"back"}]}""")
        assertTrue(started.isEmpty())
    }

    @Test fun aResentCallNeverActsTwice() {
        val obs = UUID.randomUUID().toString()
        val text = """{"session_id":"s","observation_id":"$obs","actions":[{"action":"back"}]}"""
        val first = mutableListOf<Started>()
        tap(first).stream("phone_control:act", text)
        val second = mutableListOf<Started>()
        tap(second).stream("phone_control:act", text)
        assertEquals(1, first.size)
        assertTrue(second.isEmpty())
    }

    @Test fun finishedCallAddsTheRestAndCollectsTheResult() = runBlocking {
        val obs = UUID.randomUUID().toString()
        val started = mutableListOf<Started>()
        tap(started).stream("phone_control:act",
            """{"session_id":"s","observation_id":"$obs","actions":[{"action":"back"}""")
        val run = started.single()
        val claim = async {
            PhoneActStreams.claim(mapOf("session_id" to "s", "observation_id" to obs,
                "actions" to """[{"action":"back"},{"action":"wait","duration_ms":100}]""", "post_observe" to "none"), TURN, CHAT)
        }
        withTimeout(2_000) { while (!run.rows.isClosed) delay(10) }
        assertEquals(2, run.rows.size)
        assertEquals("none", run.rows.finalArgs?.get("post_observe"))
        assertNull(run.rows.cutReason)
        run.done.complete(ToolResult("phone_control:act", true, StringResultData("ok")))
        assertTrue(withTimeout(2_000) { claim.await() }!!.success)
        // Collected once; the same call again does not act again.
        assertNull(PhoneActStreams.claim(mapOf("observation_id" to obs), TURN, CHAT))
    }

    @Test fun changedCallStopsAfterWhatWasSent() = runBlocking {
        val obs = UUID.randomUUID().toString()
        val started = mutableListOf<Started>()
        tap(started).stream("phone_control:act",
            """{"session_id":"s","observation_id":"$obs","actions":[{"action":"back"}""")
        val run = started.single()
        val claim = async {
            PhoneActStreams.claim(mapOf("session_id" to "s", "observation_id" to obs, "actions" to """[{"action":"tap","x":1,"y":1}]"""), TURN, CHAT)
        }
        withTimeout(2_000) { while (!run.rows.isClosed) delay(10) }
        assertEquals(PhoneActStreams.CHANGED, run.rows.cutReason)
        run.done.complete(ToolResult("phone_control:act", false, StringResultData(""), run.rows.cutReason))
        assertFalse(withTimeout(2_000) { claim.await() }!!.success)
    }

    @Test fun userMessageDuringSamplingCutsTheRest() = runBlocking {
        val started = mutableListOf<Started>()
        val tap = tap(started)
        tap.stream("phone_control:act",
            """{"session_id":"s","observation_id":"${UUID.randomUUID()}","actions":[{"action":"back"}""")
        tap.finish(PhoneActStreams.USER_MESSAGE)
        val rows = started.single().rows
        assertEquals(PhoneActStreams.USER_MESSAGE, rows.cutReason)
        assertNull(rows.finalArgs)
        assertNull(rows.await(0))
    }

    @Test fun streamedBatchWaitsForActionsAndStopsWhenCut() = runBlocking {
        val rows = PhoneActionRows.streaming()
        rows.add(mapOf("action" to "back"))
        val sent = mutableListOf<Int>()
        val batch = async { runPhoneBatch(rows, before = {}, perform = { sent += it; null }) }
        withTimeout(2_000) { while (sent.size < 1) delay(5) }
        rows.add(mapOf("action" to "back"))
        withTimeout(2_000) { while (sent.size < 2) delay(5) }
        rows.cut("stopped")
        val progress = withTimeout(2_000) { batch.await() }
        assertEquals(PhoneBatchProgress(2, 2, 2, "stopped"), progress)
    }

    @Test fun anActionCutWhileBeingPreparedIsNotSent() = runBlocking {
        val rows = PhoneActionRows.of(listOf(mapOf("action" to "back"), mapOf("action" to "back")))
        val sent = mutableListOf<Int>()
        // The cut comes while the second action's checks run (say, reading the controls).
        val progress = runPhoneBatch(rows, before = { if (it == 1) rows.cut("taken over") },
            perform = { sent += it; null })
        assertEquals(listOf(0), sent)
        assertEquals(PhoneBatchProgress(1, 1, 2, "taken over"), progress)
        // Also when the cut comes inside perform, right before the input.
        val again = PhoneActionRows.of(listOf(mapOf("action" to "back")))
        val inside = runPhoneBatch(again, before = {}, perform = { again.cut("stopped"); again.requireGoing(); null })
        assertEquals(PhoneBatchProgress(0, 0, 1, "stopped"), inside)
    }

    @Test fun partialJsonKeepsOnlyFinishedValues() {
        val root = PartialJson.parse("""{"a":"x","n":12,"arr":[{"k":1},{"k":2""") as PartialJson.Obj
        assertEquals("x", root.fields["a"])
        assertEquals(PartialJson.Raw("12"), root.fields["n"])
        val arr = root.fields["arr"] as PartialJson.Arr
        assertEquals(2, arr.items.size)
        assertTrue((arr.items[0] as PartialJson.Obj).closed)
        assertFalse((arr.items[1] as PartialJson.Obj).closed)
        // A number at the very end may still go on.
        assertFalse("n" in (PartialJson.parse("""{"n":12""") as PartialJson.Obj).fields)
    }

    private fun browserTap(started: MutableList<Started>) = PhoneActTap(TURN, CHAT, listOf(
        ActTarget(PhoneActStreams.PHONE_ACT, PhoneActStreams.PHONE_IDS, booleans = false, directAllowed = true,
            proxyAllowed = true, launch = { _, _, _, _ -> Job() }),
        ActTarget("browser:act", listOf("page_id"), booleans = true, directAllowed = true, proxyAllowed = true,
            launch = { args, rows, done, _ -> started += Started(args, rows, done); Job() }),
    ), null)

    @Test fun aBrowserActStreamsWithTrueAndFalse() {
        val page = "t1.2.${UUID.randomUUID().hashCode().toLong() and 0xffff}"
        val started = mutableListOf<Started>()
        browserTap(started).stream("browser:act",
            """{"page_id":"$page","actions":[{"action":"type","ref":"e3","text":"hi","submit":true},{"action":"click","ref":"e4"}""")
        assertEquals(page, started.single().args["page_id"])
        assertEquals(listOf(mapOf("action" to "type", "ref" to "e3", "text" to "hi", "submit" to "true"),
            mapOf("action" to "click", "ref" to "e4")), started.single().rows.snapshot())
    }

    @Test fun aPhoneActStillStopsStreamingAtTrueOrFalse() {
        val started = mutableListOf<Started>()
        tap(started).stream("phone_control:act",
            """{"session_id":"s","observation_id":"${UUID.randomUUID()}","actions":[{"action":"back","x":true}]}""")
        assertTrue(started.isEmpty())
    }

    @Test fun aBrowserActThroughTheProxyStreamsToo() {
        val started = mutableListOf<Started>()
        browserTap(started).stream("package_proxy",
            """{"tool_name":"browser:act","params":{"page_id":"t1.1.${UUID.randomUUID().hashCode()}","actions":[{"action":"press_key","key":"Enter"}]}}""")
        assertEquals(1, started.single().rows.size)
    }
}

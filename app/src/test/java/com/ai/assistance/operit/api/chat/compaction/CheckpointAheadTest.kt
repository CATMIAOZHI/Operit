package com.ai.assistance.operit.api.chat.compaction

import com.ai.assistance.operit.core.chat.hooks.PromptTurn
import com.ai.assistance.operit.core.chat.hooks.PromptTurnKind
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class CheckpointAheadTest {
    private val request = listOf(PromptTurn(PromptTurnKind.USER, "task"), PromptTurn(PromptTurnKind.ASSISTANT, "call"),
        PromptTurn(PromptTurnKind.TOOL_RESULT, "result"))
    private val next = listOf(PromptTurn(PromptTurnKind.ASSISTANT, "call 2"), PromptTurn(PromptTurnKind.TOOL_RESULT, "result 2"))
    private val limit = 1_000
    private var written = 0

    private fun CheckpointAhead.start(text: String? = "checkpoint") =
        prepare(request, 1) { written++; CompletableDeferred(text) }

    @Test fun coversTheRequestItWasStartedAtAndLeavesWhatCameAfter(): Unit = runBlocking {
        val ahead = CheckpointAhead()
        ahead.startedBelow()
        ahead.start()
        ahead.start()
        assertEquals("one at a time", 1, written)
        val ready = ahead.take(request + next, limit)!!
        assertEquals("checkpoint", ready.text)
        assertEquals(next, (request + next).drop(ready.covered))
        assertEquals(1, ready.inputs)
        assertNull("used up", ahead.take(request + next, limit))
    }

    @Test fun aTurnThatBeganCloseToTheLineWritesNone(): Unit = runBlocking {
        val ahead = CheckpointAhead()
        ahead.start()
        assertEquals(0, written)
        assertNull(ahead.take(request, limit))
    }

    @Test fun waitsForOneStillBeingWritten(): Unit = runBlocking {
        val ahead = CheckpointAhead()
        val job = CompletableDeferred<String?>()
        ahead.startedBelow()
        ahead.prepare(request, 1) { job }
        val taken = async(start = CoroutineStart.UNDISPATCHED) { ahead.take(request + next, limit) }
        assertTrue(taken.isActive)
        job.complete("late")
        assertEquals("late", taken.await()?.text)
    }

    @Test fun isLeftOutWhenTheRequestChangedOrGrewTooMuch(): Unit = runBlocking {
        val ahead = CheckpointAhead()
        ahead.startedBelow()
        ahead.start()
        assertNull(ahead.take(next, limit))
        ahead.startedBelow()
        ahead.start()
        assertNull(ahead.take(request + PromptTurn(PromptTurnKind.TOOL_RESULT, "x".repeat(10_000)), limit))
    }

    @Test fun givesUpAfterTwoFailuresAndStopsWithTheTurn(): Unit = runBlocking {
        val ahead = CheckpointAhead()
        ahead.startedBelow()
        repeat(4) { ahead.start(text = null) }
        assertEquals(2, written)
        val job = CompletableDeferred<String?>()
        val other = CheckpointAhead()
        other.startedBelow()
        other.prepare(request, 1) { job }
        other.end()
        assertTrue(job.isCancelled)
    }
}

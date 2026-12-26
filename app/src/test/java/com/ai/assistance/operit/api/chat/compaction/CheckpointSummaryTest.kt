package com.ai.assistance.operit.api.chat.compaction

import com.ai.assistance.operit.api.chat.llmprovider.HttpStatusCodeException
import com.ai.assistance.operit.core.chat.hooks.PromptTurn
import com.ai.assistance.operit.core.chat.hooks.PromptTurnKind
import com.ai.assistance.operit.util.ChatMarkupRegex
import java.io.IOException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class CheckpointSummaryTest {
    private class Rejected(override val statusCode: Int, message: String) : IOException(message), HttpStatusCodeException

    /** What OpenCode answered when a subagent's checkpoint request was too long, wrapped as the provider wraps it. */
    private fun tooLong() = IOException(
        "API request failed",
        Rejected(
            400,
            "{\"error\":{\"message\":\"Your request resulted in more tokens than this model's maximum context " +
                "length allows. Please reduce the length of the messages or run compaction.\"," +
                "\"type\":\"invalid_request_error\",\"code\":\"context_length_exceeded\"}}",
        ),
    )

    private fun steps(count: Int) = listOf(
        PromptTurn(PromptTurnKind.SYSTEM, "system prompt"),
        PromptTurn(PromptTurnKind.SUMMARY, "earlier checkpoint"),
        PromptTurn(PromptTurnKind.USER, "the task"),
    ) + (1..count).flatMap { step ->
        listOf(
            PromptTurn(PromptTurnKind.ASSISTANT, "<think>idea $step. ${"pondering ".repeat(500)}</think>said $step."),
            PromptTurn(PromptTurnKind.TOOL_RESULT, "result $step. " + "x".repeat(1_000)),
        )
    }

    @Test
    fun thinkingIsQuotedAndProviderDataIsNot() = runBlocking {
        val reply = "<think>first plan</think>Found it." + ChatMarkupRegex.openAiResponsesReasoningMetaTag("b3BhcXVl")
        val history = listOf(
            PromptTurn(PromptTurnKind.SYSTEM, "system prompt"),
            PromptTurn(PromptTurnKind.USER, "Explain the <think> tag"),
            PromptTurn(PromptTurnKind.ASSISTANT, reply),
            PromptTurn(PromptTurnKind.ASSISTANT, "<think>only thinking</think>"),
        )
        var sent = ""
        val summary = CheckpointSummary.write(history, 100_000) { sent = it.single().content; "done" }
        assertEquals("done", summary)
        listOf("Explain the <think> tag", "first plan", "Found it.", "only thinking").forEach { assertTrue(it, sent.contains(it)) }
        listOf("b3BhcXVl", "system prompt").forEach { assertFalse(it, sent.contains(it)) }
    }

    @Test
    fun leavingThinkingOutKeepsAThinkTagInAToolCall() = runBlocking {
        // A reply holds its whole round: thinking, tool calls and text.
        val round = "<think>plan ${"pondering ".repeat(5_000)}</think><tool_a1 name=\"terminal\"><param name=\"command\">" +
            "grep -n '<think>' app.log</param></tool_a1>\nThe log is clean."
        var sent = ""
        CheckpointSummary.write(listOf(PromptTurn(PromptTurnKind.ASSISTANT, round)), 5_000) { sent = it.single().content; "done" }
        assertFalse(sent.contains("pondering"))
        assertTrue(sent.contains("app.log"))
        assertTrue(sent.contains("The log is clean."))
    }

    @Test
    fun theOldestThinkingGivesWayBeforeAnyStep() = runBlocking {
        // With all its thinking this history is more than twice the budget.
        var sent = ""
        CheckpointSummary.write(steps(50), 40_000) { sent = it.single().content; "done" }
        assertTrue(sent.contains("the task"))
        (1..50).forEach { assertTrue("result $it", sent.contains("result $it.")) }
        assertFalse(sent.contains("idea 1."))
        assertTrue(sent.contains("idea 50."))
        assertTrue(ContextCompaction.estimateTokens(sent) < 42_000)
    }

    @Test
    fun aRejectedRequestIsSentAgainShorter() = runBlocking {
        val sizes = mutableListOf<Int>()
        val summary = CheckpointSummary.write(steps(50), 100_000) { input ->
            val text = input.single().content
            sizes += text.length
            assertTrue(text.contains("earlier checkpoint"))
            assertTrue(text.contains("result 50."))
            if (sizes.size < 4) throw tooLong()
            "checkpoint"
        }
        assertEquals("checkpoint", summary)
        assertEquals(4, sizes.size)
        assertEquals(sizes.sortedDescending().distinct(), sizes)
    }

    @Test
    fun theLastRejectionAndAnyOtherErrorAreReported() = runBlocking {
        val sizes = mutableListOf<Int>()
        var last: Exception? = null
        val rejected = runCatching {
            CheckpointSummary.write(steps(50), 100_000) { input ->
                sizes += ContextCompaction.estimateTokens(input.single().content)
                throw tooLong().also { last = it }
            }
        }.exceptionOrNull()
        assertSame(last, rejected)
        assertEquals(sizes.sortedDescending().distinct(), sizes)
        assertTrue(sizes.last() < 6_000)

        var tries = 0
        val offline = IOException("offline")
        assertSame(offline, runCatching { CheckpointSummary.write(steps(3), 100_000) { tries++; throw offline } }.exceptionOrNull())
        assertEquals(1, tries)
    }

    @Test
    fun aSmallSummaryModelStillReadsEveryStepWithoutThinking() = runBlocking {
        // Little is said, but much was thought: only without the thinking does it fit this model.
        val history = listOf(PromptTurn(PromptTurnKind.USER, "the task")) + (1..5).map {
            PromptTurn(PromptTurnKind.ASSISTANT, "<think>${"pondering ".repeat(900)}</think>said $it. " + "w".repeat(1_300))
        }
        var sent = ""
        val summary = CheckpointSummary.write(history, 100_000) { input ->
            sent = input.single().content
            if (ContextCompaction.estimateTokens(sent) > 4_000) throw tooLong()
            "checkpoint"
        }
        assertEquals("checkpoint", summary)
        (1..5).forEach { assertTrue(sent.contains("said $it.")) }
    }

    @Test
    fun oneHugeResultIsClippedToTheBudget() = runBlocking {
        val history = listOf(
            PromptTurn(PromptTurnKind.USER, "the task"),
            PromptTurn(PromptTurnKind.TOOL_RESULT, "start" + "y".repeat(400_000) + "end"),
        )
        var sent = ""
        CheckpointSummary.write(history, 10_000) { sent = it.single().content; "done" }
        assertTrue(sent.contains("start"))
        assertTrue(sent.contains("yend"))
        assertTrue(ContextCompaction.estimateTokens(sent) < 11_000)
    }
}

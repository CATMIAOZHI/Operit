package com.ai.assistance.operit.api.chat.compaction

import com.ai.assistance.operit.core.chat.hooks.PromptTurn
import com.ai.assistance.operit.core.chat.hooks.PromptTurnKind
import com.ai.assistance.operit.data.model.ChatMessage
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

class ContextCompactionTest {
    private fun message(sender: String, at: Long, text: String = "x") =
        ChatMessage(sender = sender, content = text, timestamp = at)

    @Test
    fun keepsTheNewestExchangesAfterTheSummary() {
        val long = "a".repeat(30_000) // about 9k tokens
        val messages = listOf(
            message("user", 10, long), message("ai", 20, long),
            message("user", 30), message("ai", 40),
            message("user", 50), message("ai", 60),
        )
        // The two short exchanges fit; the long one before them is summarized.
        assertEquals(2, ContextCompaction.summaryPosition(messages, keepTokens = 1_000))
    }

    @Test
    fun fallsBackToAfterTheLastReplyWhenNothingFits() {
        val long = "a".repeat(30_000)
        val messages = listOf(message("user", 10), message("ai", 20), message("user", 30, long))
        assertEquals(2, ContextCompaction.summaryPosition(messages, keepTokens = 1_000))
    }

    @Test
    fun needsRoomForTheSummaryTimestamp() {
        val messages = listOf(
            message("user", 10), message("ai", 20),
            message("user", 21), message("ai", 30),
        )
        // 21 directly follows 20, so the summary cannot go before it.
        assertEquals(4, ContextCompaction.summaryPosition(messages, keepTokens = 1_000))
    }

    @Test
    fun leavesSomethingBeforeTheKeptPartAfterAnEarlierSummary() {
        val messages = listOf(message("summary", 5), message("user", 10), message("ai", 20))
        assertEquals(3, ContextCompaction.summaryPosition(messages, keepTokens = 1_000))
    }

    @Test
    fun shrinkingClipsThenDropsTheOldest() {
        val transcript = List(10) { "user" to "b".repeat(20_000) }
        val shrunk = ContextCompaction.shrinkTranscript(transcript, targetTokens = 1_000)
        assertTrue(shrunk.isNotEmpty())
        assertEquals(transcript.last().first, shrunk.last().first)
        assertTrue(shrunk.sumOf { ContextCompaction.estimateTokens(it.second) } <= 1_000 || shrunk.size == 1)
    }

    @Test
    fun shrinkingLeavesOutTheOldestThinkingFirst() {
        val transcript = (1..4).flatMap {
            listOf("user" to "question $it", "assistant" to "#$it: <think>idea $it ${"b".repeat(10_000)}</think>answer $it")
        }
        val tries = ContextCompaction.shorterTranscripts(transcript).toList()
        val half = tries.first().joinToString("\n") { it.second }
        (1..4).forEach { assertTrue(half.contains("question $it")); assertTrue(half.contains("answer $it")) }
        assertFalse(half.contains("idea 1"))
        assertTrue(half.contains("idea 4"))
        assertEquals(transcript.map { (role, text) -> role to text.replace(Regex("<think>.*</think>"), "") }, tries[1])
    }

    @Test
    fun aRejectedTranscriptIsNeverSentAgainUnchanged() {
        // All the thinking is in one reply: leaving out half of it leaves out all of it.
        val transcript = List(20) { "user" to "question $it ${"q".repeat(3_000)}" } +
            ("assistant" to "<think>${"b".repeat(60_000)}</think>answer")
        val tries = listOf(transcript) + ContextCompaction.shorterTranscripts(transcript)
        assertEquals(tries.distinct(), tries)
        assertEquals("answer", tries[1].last().second)
    }

    @Test
    fun aToolCallInThinkingBecomesText() {
        val call = "<tool_a1 name=\"terminal\"><param name=\"command\">ls</param></tool_a1>"
        val text = ContextCompaction.withToolsInThinkingAsText("#1: <think>maybe $call?</think>Running it. $call")
        assertEquals("#1: <think>maybe ${call.replace("<tool", "&lt;tool").replace("</tool", "&lt;/tool")}?</think>Running it. $call", text)
        // Without a call in the thinking the reply is not copied, whatever it holds outside.
        val plain = "<think>plan</think>Running it. $call"
        assertSame(plain, ContextCompaction.withToolsInThinkingAsText(plain))
    }

    @Test
    fun withoutThinkingEachRetryTakesAShareOfTheFirstSize() {
        assertEquals(listOf(8_500, 7_000, 5_000, 3_500), ContextCompaction.shrinkTargets(10_000, 10_000))
    }

    @Test
    fun aLoneMessageKeepsItsNewestPart() {
        val text = "start" + "c".repeat(50_000) + "end"
        val shrunk = ContextCompaction.shrinkTranscript(listOf("user" to text), targetTokens = 1_000).single().second
        assertTrue(shrunk.endsWith("end"))
        assertTrue(shrunk.length < text.length)
    }

    @Test
    fun fingerprintSeesEdits() {
        val messages = listOf(message("user", 10, "hi"), message("ai", 20, "hello"))
        val edited = listOf(message("user", 10, "hi"), message("ai", 20, "hellO"))
        assertNotEquals(ContextCompaction.fingerprint(messages), ContextCompaction.fingerprint(edited))
    }

    @Test
    fun inStreamOverflowIsToldApartFromRateLimits() {
        assertTrue(ContextCompaction.isOverflowError("context_length_exceeded", "too big"))
        assertTrue(ContextCompaction.isOverflowError(null, "This model's maximum context length is 128000 tokens"))
        assertFalse(ContextCompaction.isOverflowError("rate_limit_exceeded", "Request too large: tokens per min limit"))
        assertTrue(ContextCompaction.isContextOverflow(java.io.IOException("x", ContextOverflowException("too long"))))
    }

    @Test
    fun aTurnsSummaryStopsAtItsLatestReply() {
        fun turn(kind: PromptTurnKind) = PromptTurn(kind, kind.name)
        // The latest reply (its text and its tool call) stays with its results; everything before is summarized.
        val steps = listOf(
            turn(PromptTurnKind.SYSTEM), turn(PromptTurnKind.SUMMARY), turn(PromptTurnKind.USER),
            turn(PromptTurnKind.ASSISTANT), turn(PromptTurnKind.TOOL_RESULT),
            turn(PromptTurnKind.ASSISTANT), turn(PromptTurnKind.TOOL_CALL), turn(PromptTurnKind.TOOL_RESULT),
        )
        assertEquals(5, ContextCompaction.stepAnchor(steps))
        // Nothing but the system prompt and an earlier summary before the reply: nothing to summarize.
        assertEquals(null, ContextCompaction.stepAnchor(listOf(turn(PromptTurnKind.SYSTEM), turn(PromptTurnKind.SUMMARY), turn(PromptTurnKind.ASSISTANT), turn(PromptTurnKind.TOOL_RESULT))))
        // No reply yet.
        assertEquals(null, ContextCompaction.stepAnchor(listOf(turn(PromptTurnKind.SYSTEM), turn(PromptTurnKind.USER))))
    }

    private fun from(kind: PromptTurnKind, vararg rows: Long) = PromptTurn(
        kind, "x", metadata = mapOf(com.ai.assistance.operit.core.chat.hooks.PROMPT_SOURCE_ROWS to rows.joinToString(",")),
    )

    @Test
    fun cutsTheRequestWhereTheKeptRowsStart() {
        // System prompt, rows 1–2 summarized (row 2 split into a tool call and its result), rows 3–4 kept, then the turn.
        val history = listOf(
            PromptTurn(PromptTurnKind.SYSTEM, "s"),
            from(PromptTurnKind.USER, 1), from(PromptTurnKind.TOOL_CALL, 2), from(PromptTurnKind.TOOL_RESULT, 2),
            from(PromptTurnKind.USER, 3), from(PromptTurnKind.ASSISTANT, 4),
            from(PromptTurnKind.USER, 9),
        )
        assertEquals(4, ContextCompaction.heldCut(history, leading = 1, start = 6, dropped = setOf(1L, 2L), kept = setOf(3L, 4L)))
        // Nothing kept: the whole chat before the turn goes into the summary.
        assertEquals(6, ContextCompaction.heldCut(history, 1, 6, dropped = setOf(1L, 2L, 3L, 4L), kept = emptySet()))
    }

    @Test
    fun noCutWhereItCannotBeTold() {
        val merged = listOf(
            PromptTurn(PromptTurnKind.SYSTEM, "s"),
            from(PromptTurnKind.USER, 1), from(PromptTurnKind.USER, 2, 3), from(PromptTurnKind.ASSISTANT, 4),
            from(PromptTurnKind.USER, 9),
        )
        // Rows 2 and 3 were merged into one turn across the cut.
        assertEquals(null, ContextCompaction.heldCut(merged, 1, 4, dropped = setOf(1L, 2L), kept = setOf(3L, 4L)))
        val unknown = listOf(
            PromptTurn(PromptTurnKind.SYSTEM, "s"),
            from(PromptTurnKind.USER, 1), PromptTurn(PromptTurnKind.USER, "added by a hook"), from(PromptTurnKind.ASSISTANT, 4),
            from(PromptTurnKind.USER, 9),
        )
        assertEquals(null, ContextCompaction.heldCut(unknown, 1, 4, dropped = setOf(1L), kept = setOf(4L)))
        // A kept row before a summarized one: the order does not match the summary.
        val outOfOrder = listOf(
            PromptTurn(PromptTurnKind.SYSTEM, "s"),
            from(PromptTurnKind.USER, 3), from(PromptTurnKind.ASSISTANT, 1),
            from(PromptTurnKind.USER, 9),
        )
        assertEquals(null, ContextCompaction.heldCut(outOfOrder, 1, 3, dropped = setOf(1L), kept = setOf(3L)))
        // Nothing before the cut: the summary would leave nothing out.
        val allKept = listOf(PromptTurn(PromptTurnKind.SYSTEM, "s"), from(PromptTurnKind.USER, 3), from(PromptTurnKind.USER, 9))
        assertEquals(null, ContextCompaction.heldCut(allKept, 1, 2, dropped = setOf(1L), kept = setOf(3L)))
    }

    @Test
    fun startsWritingAFixedLeadBeforeTheLine() {
        // A large window: 60k tokens before the line.
        assertEquals(800_000 - 60_000, ContextCompaction.precomputeFrom(800_000))
        // A small one: no further than the summary still goes in at the line, with the part kept beside it.
        assertEquals(50_000 - (25_000 - 10_000), ContextCompaction.precomputeFrom(50_000))
    }
}

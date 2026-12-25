package com.ai.assistance.operit.ui.features.orbit

import com.ai.assistance.operit.data.model.ChatMessage
import com.ai.assistance.operit.data.model.ChatMessageProcessMetadata
import com.ai.assistance.operit.data.model.ToolExecutionState
import com.ai.assistance.operit.ui.features.chat.components.part.PersistedToolExecution
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

/** Where one round of a long-lived subagent ends and the next begins. */
class OrbitRoundsTest {
    private var clock = 0L

    private fun row(sender: String, mode: String, sentAt: Long, done: Boolean) =
        ChatMessageProcessMetadata(++clock, sender, mode, sentAt, if (done) clock else 0, 0, 0)

    /** A task that starts the agent's turn; [late] ones slip into the turn going on, and keep when they came. */
    private fun task(late: Boolean = false) = row("user", "COLLABORATION_TASK", if (late) 0 else 100, done = late)
    /** With this another model goes on for one that could not answer. */
    private fun goOn() = row("user", "COLLABORATION_TASK", 100, done = true)
    private fun step() = row("ai", "ASSISTANT_INTERMEDIATE", 100, done = false)
    private fun answer(done: Boolean = true) = row("ai", "NORMAL", 100, done)
    private fun summary() = row("summary", "NORMAL", 0, done = false)

    private fun sizes(vararg rows: ChatMessageProcessMetadata) = OrbitRounds.split(rows.toList()).map { it.size }

    @Test
    fun eachTaskAfterAnAnswerBeginsARound() {
        assertEquals(emptyList<Int>(), sizes())
        assertEquals(listOf(2, 2, 1), sizes(task(), answer(), task(), answer(), task()))
    }

    @Test
    fun whatItIsToldWhileItWorksStaysInTheRound() {
        assertEquals(listOf(5, 2), sizes(task(), step(), task(late = true), task(late = true), answer(), task(), answer()))
    }

    /** Its history is summed up in the middle of a round or after it; neither begins one. */
    @Test
    fun aSummaryBeginsNoRound() {
        assertEquals(listOf(4, 3, 2), sizes(task(), step(), summary(), answer(), task(), answer(), summary(), task(), answer()))
    }

    /** The app died in the middle of a round, with or without words slipped in: the next task is a new round. */
    @Test
    fun aTaskAfterACutOffReplyBeginsARound() {
        assertEquals(listOf(2, 2), sizes(task(), answer(done = false), task(), answer()))
        assertEquals(listOf(2, 2), sizes(task(), step(), task(), answer()))
        // It died before a word of the reply was saved.
        assertEquals(listOf(1, 2), sizes(task(), task(), answer()))
        assertEquals(listOf(2, 2), sizes(task(), task(late = true), task(), answer()))
    }

    @Test
    fun anotherModelGoesOnWithTheRound() {
        assertEquals(listOf(4, 2), sizes(task(), answer(done = false), goOn(), answer(), task(), answer()))
        assertEquals(listOf(4), sizes(task(), step(), goOn(), answer()))
    }

    /** Rows saved before send times were kept. */
    @Test
    fun oldRowsSplitAtEachMessage() {
        fun old(sender: String) = row(sender, "NORMAL", 0, done = false)
        assertEquals(listOf(2, 2), sizes(old("user"), old("ai"), old("user"), old("ai")))
    }

    /** A follow-up always sets an agent to work, a message only when it finds it done. */
    @Test
    fun aMessageWakesOnlyAnAgentThatWasDone() {
        fun woken(tool: String, result: String, success: Boolean = true) =
            OrbitSubagents.wokenBy(PersistedToolExecution("c", tool, ToolExecutionState.COMPLETED, 1, success, result))
        val reached = """{"accepted":true,"agent_id":"chat-1""""
        assertEquals("chat-1", woken("followup_task", "$reached,\"delivery\":\"running\"}"))
        assertEquals("chat-1", woken("send_message", "$reached,\"delivery\":\"started\"}"))
        assertNull(woken("send_message", "$reached,\"delivery\":\"running\"}"))
        assertNull(woken("send_message", "$reached,\"delivery\":\"queued\"}"))
        assertNull(woken("send_message", "$reached}"))
        assertNull(woken("followup_task", "$reached}", success = false))
    }

    /** A round summed up while it goes on counts each step once and reads only what is new. */
    @Test
    fun aRoundIsSummedUpAsItGrows() = runBlocking {
        fun step(index: Int, ok: Boolean = true) = """<tool_result name="read_file" status="${if (ok) "success" else "error"}" """ +
            """call_id="c$index" invocation_index="$index" final="true"><content>text</content></tool_result>"""
        val chat = sortedMapOf<Long, ChatMessage>()
        fun say(at: Long, sender: String, content: String) { chat[at] = ChatMessage(sender = sender, content = content, timestamp = at) }
        val loaded = mutableListOf<Long>()
        var entry: OrbitRounds.Briefs.Entry? = null
        suspend fun read(live: Boolean = true): OrbitRounds.Brief {
            loaded.clear()
            val round = OrbitRound("chat", 1, chat.keys.toList(), 0, live, null)
            return OrbitRounds.Briefs().read(round, entry, live) { times -> loaded += times; times.sorted().map(chat::getValue) }
                .also { entry = it }.brief
        }

        say(1, "user", "Look at it")
        assertEquals(OrbitRounds.Brief(asked = "Look at it"), read())
        for (at in 2L..7L) say(at, "ai", "Part $at" + step(0))
        assertEquals(OrbitRounds.Brief("Look at it", "Part 7", steps = 6), read())
        // The last reply grows, words slip in, and another follows.
        say(7, "ai", "Part 7" + step(0) + step(1, ok = false))
        assertEquals(OrbitRounds.Brief("Look at it", "Part 7", steps = 7, failedSteps = 1), read())
        assertEquals(listOf(7L), loaded)
        say(8, "user", "And this")
        say(9, "ai", step(0))
        assertEquals(OrbitRounds.Brief("Look at it", "Part 7", steps = 8, failedSteps = 1), read())
        assertEquals(listOf(7L, 8L, 9L), loaded.sorted())
        say(9, "ai", step(0) + "Done")
        assertEquals(OrbitRounds.Brief("Look at it", "Done", steps = 8, failedSteps = 1), read(live = false))
        assertEquals(listOf(9L), loaded)
    }
}

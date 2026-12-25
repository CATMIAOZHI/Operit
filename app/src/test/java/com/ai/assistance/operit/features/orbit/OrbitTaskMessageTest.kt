package com.ai.assistance.operit.features.orbit

import com.ai.assistance.operit.ui.features.chat.components.collaborationDisplayMessages
import com.ai.assistance.operit.ui.features.orbit.OrbitSubagents
import org.junit.Assert.assertEquals
import org.junit.Test

class OrbitTaskMessageTest {
    /** The record page and the lists find the words by the envelope every agent's message has. */
    @Test
    fun whatOrbitTellsABackgroundRunReadsAsItsOwnWords() {
        val words = "Only look at this week.\n\nPayload:\nskip the ads"
        val content = OrbitTaskRunner.chatMessage(words)

        val said = collaborationDisplayMessages(content, OrbitTaskRunner.CHAT_SENDER).single()
        assertEquals(OrbitTaskRunner.CHAT_SENDER, said.sender)
        assertEquals("MESSAGE", said.kind)
        assertEquals(words, said.body)
        assertEquals(words, OrbitSubagents.payload(content))
    }

    /** An instruction can hold a line like the one after it in the prompt; none of it may be lost. */
    @Test
    fun theInstructionARunWasGivenIsReadBackWhole() {
        val goal = "Check the mail\nReporting policy: only urgent ones\nDo not reply"
        assertEquals(goal, OrbitTaskRunner.askedIn("""
                Perform this Orbit task: Mail
                Time limit for this run: 60 minutes.
                User goal: $goal
                Reporting policy: CHANGES. CHANGES means stay quiet unless there is useful new information.
                The user's proactive message preferences
        """.trimIndent()))
    }
}

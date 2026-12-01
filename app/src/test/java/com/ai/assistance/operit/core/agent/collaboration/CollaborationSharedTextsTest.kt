package com.ai.assistance.operit.core.agent.collaboration

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Test

class CollaborationSharedTextsTest {
    private fun text(seed: String) = StringBuilder().apply { repeat(400) { append(seed) } }.toString()

    @Test
    fun siblingsShareTheParentPromptAndTurns() {
        val first = CollaborationAgent("root", "/root/a", "a", systemPrompt = "own a",
            inheritedSystem = text("p"), inheritedHistory = listOf(CollaborationTurn("USER", text("u"))))
        val second = CollaborationAgent("root", "/root/b", "b", systemPrompt = "own b",
            inheritedSystem = text("p"), inheritedHistory = listOf(CollaborationTurn("USER", text("u"))))
        assertNotSame(first.inheritedSystem, second.inheritedSystem)

        val shared = CollaborationTextSharing.share(second, listOf(first))

        assertSame(first.inheritedSystem, shared.inheritedSystem)
        assertSame(first.inheritedHistory.single().content, shared.inheritedHistory.single().content)
        assertEquals(second, shared)
    }

    @Test
    fun anotherTreeIsNotShared() {
        val first = CollaborationAgent("root1", "/root/a", "a", inheritedSystem = text("p"))
        val second = CollaborationAgent("root2", "/root/a", "b", inheritedSystem = text("p"))

        assertSame(second.inheritedSystem, CollaborationTextSharing.share(second, listOf(first)).inheritedSystem)
    }

    @Test
    fun diskKeepsTheWholePromptAndReadsBackSplitAndShared() {
        val first = CollaborationAgent("root", "/root/a", "a", systemPrompt = "own a", inheritedSystem = text("p"))
        val second = CollaborationAgent("root", "/root/b", "b", systemPrompt = "own b", inheritedSystem = text("p"))

        val onDisk = listOf(first, second).map(CollaborationTextSharing::forDisk)
        assertEquals("", onDisk[0].inheritedSystem)
        assertEquals(first.fullSystemPrompt(), onDisk[0].systemPrompt)

        val read = CollaborationTextSharing.fromDisk(onDisk)
        assertEquals(listOf(first, second), read)
        assertSame(read[0].inheritedSystem, read[1].inheritedSystem)
    }

    @Test
    fun aPromptSplitInTwoGivesTheSamePromptBack() {
        val combined = CollaborationPromptHistory.withInheritedSystem(text("p"), "own rules")
        val (inherited, own) = CollaborationPromptHistory.splitInheritedSystem(combined)
        val agent = CollaborationAgent("root", "/root/a", "a", systemPrompt = own, inheritedSystem = inherited!!)

        assertEquals(combined, agent.fullSystemPrompt())
        assertEquals("own rules", CollaborationAgent("root", "/root/b", "b", systemPrompt = "own rules").fullSystemPrompt())
    }
}

package com.ai.assistance.operit.core.agent.collaboration

import org.junit.Assert.*
import org.junit.Test

class RunningChildrenCheckpointTest {
    @Test fun `only this parents active direct children are recorded and other summaries stay identical`() {
        val root = CollaborationAgent("chat", "/root", "chat")
        val child = root.copy(path = "/root/read", parentPath = "/root", chatId = "reader", status = CollaborationStatus.RUNNING)
        val grand = child.copy(path = "/root/read/look", parentPath = child.path, chatId = "nested")
        val unrelated = child.copy(rootChatId = "other", chatId = "other-child", path = "/root/other")
        val summary = "Keep the user's task."
        val revised = CollaborationCheckpoint.withRunningChildren("chat", summary, listOf(root, child, grand, unrelated))
        assertTrue(revised.startsWith(summary))
        assertTrue(revised.contains(child.path))
        assertFalse(revised.contains(grand.path))
        assertFalse(revised.contains(unrelated.path))
        assertSame(summary, CollaborationCheckpoint.withRunningChildren("chat", summary,
            listOf(root, child.copy(archived = true), child.copy(status = CollaborationStatus.COMPLETED), grand, unrelated)))
    }
}

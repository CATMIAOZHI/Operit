package com.ai.assistance.operit.core.agent.collaboration

import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.ExecutionException
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test

class ComposerPredictionCollaborationGateTest {
    @Test fun `reader observes previous and pending blockers while storage is stalled`() {
        val prior = CollaborationAgent("old", "/root/a", "a", status = CollaborationStatus.RUNNING)
        val next = CollaborationAgent("new", "/root/b", "b", status = CollaborationStatus.RUNNING)
        val gate = ComposerPredictionCollaborationGate(listOf(prior))
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val threads = Executors.newFixedThreadPool(2)
        try {
            val writer = threads.submit {
                gate.duringCommit(listOf(next)) {
                    entered.countDown()
                    check(release.await(10, TimeUnit.SECONDS))
                    throw IOException("storage failure")
                }
            }
            assertTrue(entered.await(5, TimeUnit.SECONDS))
            val reader = threads.submit<List<Boolean>> { listOf("old", "new", "other").map(gate::blocks) }
            assertEquals(listOf(true, true, false), reader.get(2, TimeUnit.SECONDS))
            assertTrue(gate.hasActiveWorkers("old"))
            assertTrue(gate.hasActiveWorkers("new"))
            release.countDown()
            assertTrue(assertThrows(ExecutionException::class.java) { writer.get(5, TimeUnit.SECONDS) }.cause is IOException)
            assertTrue(gate.blocks("old"))
            assertFalse(gate.blocks("new"))
            gate.duringCommit(listOf(next)) { }
            assertFalse(gate.blocks("old"))
            assertTrue(gate.blocks("new"))
        } finally {
            release.countDown()
            threads.shutdownNow()
        }
    }

    @Test fun `runtime gates clear independently and archived child remains ineligible`() {
        val old = CollaborationAgent("r", "/root/old", "archived-chat", archived = true)
        val gate = ComposerPredictionCollaborationGate(listOf(old))
        gate.updateRuntime(setOf("root:one:/root/a"), setOf("reserved:/root/b"), setOf("deleting"), setOf("stopping"))
        for (id in listOf("root:one", "reserved", "deleting", "stopping", old.chatId)) assertTrue(gate.blocks(id))
        assertTrue(gate.hasActiveWorkers("root:one"))
        assertTrue(gate.hasActiveWorkers("reserved"))
        assertFalse(gate.blocks("root"))
        assertFalse(gate.blocks(old.rootChatId))
        gate.updateRuntime(emptySet(), emptySet(), emptySet(), emptySet())
        assertFalse(gate.hasActiveWorkers("root:one"))
        for (id in listOf("root:one", "reserved", "deleting", "stopping")) assertFalse(gate.blocks(id))
        assertTrue(gate.blocks(old.chatId))
    }
}

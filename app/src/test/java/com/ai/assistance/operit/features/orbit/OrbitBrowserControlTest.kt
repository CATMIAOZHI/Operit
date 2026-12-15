package com.ai.assistance.operit.features.orbit

import org.junit.Assert.*
import org.junit.Test

class OrbitBrowserControlTest {
    @Test fun `independent tasks overlap while same task queues`() {
        // These executor IDs deliberately collide: distinct tasks must never share a queue.
        val taskA = "Aa"
        val taskB = "BB"
        assertEquals(taskA.hashCode(), taskB.hashCode())
        val started = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        val sameTask = java.util.concurrent.CountDownLatch(1)
        val first = Thread {
            OrbitBrowserControl.callForTask(taskA) {
                started.countDown()
                check(release.await(5, java.util.concurrent.TimeUnit.SECONDS))
            }
        }.apply { start() }
        assertTrue(started.await(5, java.util.concurrent.TimeUnit.SECONDS))
        val second = Thread { OrbitBrowserControl.callForTask(taskA) { sameTask.countDown() } }.apply { start() }
        try {
            OrbitBrowserControl.callForTask(taskB) {
                assertFalse(OrbitBrowserControl.idle(taskA))
                assertEquals(taskB, com.ai.assistance.operit.core.tools.defaultTool.websession.browser.BrowserTaskScope.current())
            }
            assertFalse(sameTask.await(150, java.util.concurrent.TimeUnit.MILLISECONDS))
        } finally { release.countDown() }
        first.join(5_000)
        second.join(5_000)
        assertEquals(0, sameTask.count.toInt())
        assertTrue(OrbitBrowserControl.idle())
    }

    @Test fun `taking one task leaves another task running and fences only its own callbacks`() {
        assertThrows(IllegalStateException::class.java) {
        OrbitBrowserControl.callForTask("takeover-a") {
            val old = OrbitBrowserControl.token()
            assertTrue(OrbitBrowserControl.takeOver("watch:takeover-a"))
            try {
                OrbitBrowserControl.callForTask("takeover-b") {
                    OrbitBrowserControl.check(OrbitBrowserControl.token())
                }
                assertThrows(IllegalStateException::class.java) { OrbitBrowserControl.check(old) }
            } finally { OrbitBrowserControl.handBack("watch:takeover-a", "takeover-a", null) }
            // The original action remains invalid even after handing back.
            assertThrows(IllegalStateException::class.java) { OrbitBrowserControl.check(old) }
        }
        }
    }

    @Test fun `failed task reservation releases its action and scope`() {
        assertThrows(IllegalStateException::class.java) {
            OrbitBrowserControl.callForTask("full", begin = { error("3 tasks occupied") }) {
                fail("No page action should execute")
            }
        }
        assertTrue(OrbitBrowserControl.idle())
        assertNull(com.ai.assistance.operit.core.tools.defaultTool.websession.browser.BrowserTaskScope.current())
    }

    @Test fun `human ownership rejects AI and fences delayed callbacks even after release`() {
        var old: Long? = null
        OrbitBrowserControl.aiCall { old = OrbitBrowserControl.token() }
        OrbitBrowserControl.acquire("task")
        try {
            assertThrows(IllegalStateException::class.java) { OrbitBrowserControl.aiCall { error("Must not execute") } }
            assertThrows(IllegalStateException::class.java) { OrbitBrowserControl.check(old) }
        } finally { OrbitBrowserControl.release("task") }
        assertThrows(IllegalStateException::class.java) { OrbitBrowserControl.check(old) }
        OrbitBrowserControl.aiCall { OrbitBrowserControl.check(OrbitBrowserControl.token()) }
    }

    @Test fun `handoff waits for in-flight call and failure releases call count`() {
        assertThrows(IllegalArgumentException::class.java) {
            OrbitBrowserControl.aiCall {
                assertThrows(IllegalStateException::class.java) { OrbitBrowserControl.acquire("task") }
                throw IllegalArgumentException("test")
            }
        }
        OrbitBrowserControl.acquire("task")
        try { assertTrue(OrbitBrowserControl.isOwner("task")) }
        finally { OrbitBrowserControl.release("task") }
    }

    @Test fun `watch takeover makes AI calls wait until the user hands back`() {
        assertTrue(OrbitBrowserControl.takeOver("watch:t"))
        assertFalse(OrbitBrowserControl.takeOver("watch:other"))
        val ran = java.util.concurrent.CountDownLatch(1)
        val worker = Thread { OrbitBrowserControl.aiCall { ran.countDown() } }.apply { start() }
        try {
            assertFalse(ran.await(300, java.util.concurrent.TimeUnit.MILLISECONDS))
        } finally {
            OrbitBrowserControl.handBack("watch:t", "t", null)
        }
        assertTrue(ran.await(5, java.util.concurrent.TimeUnit.SECONDS))
        worker.join()
        assertTrue(OrbitBrowserControl.idle())
    }

    @Test fun `hand back note goes once to the next call of that chat only`() {
        assertTrue(OrbitBrowserControl.takeOver("watch:t"))
        OrbitBrowserControl.handBack("watch:t", "t", "look again")
        // A call for no Orbit chat runs normally and leaves the note for its chat.
        OrbitBrowserControl.aiCall { }
        val error = assertThrows(IllegalStateException::class.java) { OrbitBrowserControl.beginAi("t") }
        assertEquals("look again", error.message)
        assertTrue(OrbitBrowserControl.idle())
    }

    @Test fun `a call that stops waiting for the user stops the others and the hand back wakes the AI once`() {
        val wait = OrbitBrowserControl.userWaitMs
        OrbitBrowserControl.userWaitMs = 200
        try {
            assertTrue(OrbitBrowserControl.takeOver("watch:slow"))
            val first = assertThrows(IllegalStateException::class.java) {
                OrbitBrowserControl.callForTask("slow") { fail("Must not act while the user holds the page") }
            }
            assertTrue(first.message!!.contains("You will be told"))
            // Later calls in the same take-over stop at once instead of waiting again.
            val started = System.currentTimeMillis()
            assertThrows(IllegalStateException::class.java) {
                OrbitBrowserControl.callForTask("slow") { fail("Must not act on the page the user changed") }
            }
            assertTrue(System.currentTimeMillis() - started < 150)
            // A call for no Orbit chat is not promised a wake.
            val other = assertThrows(IllegalStateException::class.java) { OrbitBrowserControl.callForTask(null) { } }
            assertFalse(other.message!!.contains("You will be told"))
            // Handing back asks for a wake after the turn; a call of that turn hears it first instead.
            val wake = OrbitBrowserControl.handBack("watch:slow", "slow", "look again")
            assertTrue(wake != 0L)
            assertTrue(OrbitBrowserControl.wakePending("slow", wake))
            assertEquals("look again", assertThrows(IllegalStateException::class.java) {
                OrbitBrowserControl.callForTask("slow") { }
            }.message)
            assertFalse(OrbitBrowserControl.takeWake("slow", wake))
            OrbitBrowserControl.callForTask("slow") { }
            assertTrue(OrbitBrowserControl.takeOver("watch:slow"))
            assertEquals(0L, OrbitBrowserControl.handBack("watch:slow", "slow", null))
        } finally {
            OrbitBrowserControl.userWaitMs = wait
            OrbitBrowserControl.handBack("watch:slow", "slow", null)
        }
        assertTrue(OrbitBrowserControl.idle())
    }

    @Test fun `calls that waited together all stop once one gives up, even after the hand back`() {
        val wait = OrbitBrowserControl.userWaitMs
        OrbitBrowserControl.userWaitMs = 300
        val acted = java.util.concurrent.atomic.AtomicInteger()
        val failed = java.util.concurrent.atomic.AtomicInteger()
        try {
            assertTrue(OrbitBrowserControl.takeOver("watch:pair"))
            fun call() = Thread {
                runCatching { OrbitBrowserControl.callForTask("pair") { acted.incrementAndGet() } }
                    .onFailure { failed.incrementAndGet() }
            }.apply { start() }
            val first = call()
            Thread.sleep(150)
            val second = call()
            first.join(5_000)
            // The user hands back right after the first gave up, before the second may look again.
            assertTrue(OrbitBrowserControl.handBack("watch:pair", "pair", null) != 0L)
            second.join(5_000)
            assertEquals(0, acted.get())
            assertEquals(2, failed.get())
            // Woken at once (no turn running), an earlier pending wake is dropped.
            assertEquals(0, acted.get())
        } finally {
            OrbitBrowserControl.userWaitMs = wait
            OrbitBrowserControl.handBack("watch:pair", "pair", null)
        }
    }

    @Test fun `a later hand back takes over the wake, with the newest page`() {
        assertTrue(OrbitBrowserControl.takeOver("watch:again"))
        val first = OrbitBrowserControl.handBack("watch:again", "again", "look again", asked = true)
        assertTrue(OrbitBrowserControl.wakePending("again", first))
        // Taken and handed back again while the turn still runs: the wake goes on, as the newer one.
        assertTrue(OrbitBrowserControl.takeOver("watch:again"))
        val second = OrbitBrowserControl.handBack("watch:again", "again", "look at the new page")
        assertTrue(second != 0L && second != first)
        assertFalse(OrbitBrowserControl.takeWake("again", first))
        // Handed back once more after the turn ended: woken at once, the waiting wake is dropped.
        assertTrue(OrbitBrowserControl.takeOver("watch:again"))
        assertTrue(OrbitBrowserControl.handBack("watch:again", "again", null) != 0L)
        assertFalse(OrbitBrowserControl.takeWake("again", second))
    }
}

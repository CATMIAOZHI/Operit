package com.ai.assistance.operit.core.tools.defaultTool.websession.browser

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class BrowserConsoleLogTest {
    @Test fun evictedErrorsRemainAccountedForWhenTheFilterMatchesNothing() {
        val log = BrowserConsoleLog()
        log.append(BrowserConsoleEntry("error", "first"))
        log.append(BrowserConsoleEntry("error", "second"))
        val marker = log.sequence
        repeat(501) { log.append(BrowserConsoleEntry("info", "later")) }

        val all = requireNotNull(log.render(level = "error"))
        assertTrue(all.text.contains("No matching messages among the retained entries."))
        assertTrue(all.text.endsWith(requireNotNull(all.retentionNote)))
        assertTrue(all.text.contains("#1 through #3"))
        assertTrue(requireNotNull(log.render(after = marker)?.retentionNote).contains("#3 through #3"))
        assertNull(log.render(after = log.sequence))

        log.clear()
        assertNull(log.render())
        log.append(BrowserConsoleEntry("info", "new document"))
        val next = requireNotNull(log.render(after = marker))
        assertNull(next.retentionNote)
        assertEquals("- [info] new document", next.text)
    }

    @Test fun characterBudgetDropsEntriesEvenBeforeTheCountLimit() {
        val log = BrowserConsoleLog()
        val entry = BrowserConsoleEntry("log", "x".repeat(4_000), "s".repeat(800))
        repeat(125) { log.append(entry) }
        val result = requireNotNull(log.render())
        assertTrue(result.text.contains("4000 total"))
        assertTrue(result.text.contains("800 total"))
        assertTrue(result.text.endsWith(requireNotNull(result.retentionNote)))
    }
}

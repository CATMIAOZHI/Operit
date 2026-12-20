package com.ai.assistance.operit.core.tools

import com.ai.assistance.operit.ui.permissions.BROWSER_CONTROL_TOOLS
import com.ai.assistance.operit.ui.permissions.PermissionLevel
import com.ai.assistance.operit.ui.permissions.browserCallNeedsReview
import com.ai.assistance.operit.ui.permissions.orbitDefaultPermissionLevel
import org.junit.Assert.*
import org.junit.Test

class BrowserActToolsTest {
    @Test fun actionsKeepEachFieldAsWritten() {
        val rows = BrowserActTools.actions(mapOf("actions" to
            """[{"action":"type","ref":"e1","text":"a","submit":true},{"action":"wait_for","time":0.5}]"""))
        assertEquals(mapOf("action" to "type", "ref" to "e1", "text" to "a", "submit" to "true"), rows[0])
        assertEquals("0.5", rows[1]["time"])
    }

    @Test fun actionsRefuseListsAndObjects() {
        assertThrows(IllegalArgumentException::class.java) {
            BrowserActTools.actions(mapOf("actions" to """[{"action":"select_option","ref":"e1","values":["a"]}]"""))
        }
        assertThrows(IllegalArgumentException::class.java) { BrowserActTools.actions(mapOf("actions" to "[]")) }
    }

    @Test fun orbitRunsTheBuiltInBrowserActionsWithoutReview() {
        BROWSER_CONTROL_TOOLS.forEach { name ->
            assertEquals(name, PermissionLevel.ALLOW, orbitDefaultPermissionLevel(name, false) { true })
        }
        // Scripts are still reviewed, and so is a package of the same name that is not the app's own.
        assertNotEquals(PermissionLevel.ALLOW, orbitDefaultPermissionLevel("browser:run_code", false) { true })
        assertNotEquals(PermissionLevel.ALLOW, orbitDefaultPermissionLevel("browser:act", false) { false })
    }

    @Test fun savingToAChosenFileOrLeavingTheWebIsReviewed() {
        fun call(name: String, vararg params: Pair<String, String>) = com.ai.assistance.operit.data.model.AITool(
            name, params.map { com.ai.assistance.operit.data.model.ToolParameter(it.first, it.second) })
        val needsReview = ::browserCallNeedsReview
        assertFalse(needsReview(call("browser:snapshot")))
        assertTrue(needsReview(call("browser:snapshot", "filename" to "/sdcard/x.yml")))
        assertTrue(needsReview(call("browser:take_screenshot", "filename" to "a.png")))
        assertFalse(needsReview(call("browser:goto", "url" to "https://example.com")))
        assertTrue(needsReview(call("browser:goto", "url" to "file:///data/data/x")))
        assertTrue(needsReview(call("browser:goto", "url" to "javascript:alert(1)")))
    }
}

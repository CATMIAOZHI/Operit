package com.ai.assistance.operit.features.orbit

import com.ai.assistance.operit.data.model.ToolParameter
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OrbitConnectorSendTest {
    @Test
    fun mailSendingAlwaysAsksButReadingDoesNot() {
        assertTrue(OrbitConnectorSend.isSendTool("orbit_mail_send"))
        assertFalse(OrbitConnectorSend.isSendTool("orbit_mail"))
        // Even with full access, a mail goes out only after the user's OK on its card.
        val builtIn: (String) -> Boolean = { false }
        assertEquals(com.ai.assistance.operit.ui.permissions.PermissionLevel.ASK,
            com.ai.assistance.operit.ui.permissions.orbitDefaultPermissionLevel("orbit_mail_send", true, builtIn))
        assertEquals(com.ai.assistance.operit.ui.permissions.PermissionLevel.ALLOW,
            com.ai.assistance.operit.ui.permissions.orbitDefaultPermissionLevel("orbit_mail", false, builtIn))
        // Calendar changes likewise; reading the calendar does not ask.
        assertEquals(com.ai.assistance.operit.ui.permissions.PermissionLevel.ASK,
            com.ai.assistance.operit.ui.permissions.orbitDefaultPermissionLevel("orbit_calendar_change", true, builtIn))
        assertEquals(com.ai.assistance.operit.ui.permissions.PermissionLevel.ALLOW,
            com.ai.assistance.operit.ui.permissions.orbitDefaultPermissionLevel("orbit_calendar", false, builtIn))
        // Each mail and calendar change gets its own card, never "always allow".
        assertTrue(OrbitConnectorSend.confirmsEach("orbit_calendar_change"))
        assertTrue(OrbitConnectorSend.confirmsEach("orbit_mail_send"))
        assertFalse(OrbitConnectorSend.confirmsEach("orbit_calendar"))
    }

    @Test
    fun connectorPackageToolsKeepTheSameRules() {
        val builtIn: (String) -> Boolean = { false }
        // The Gmail and Outlook packages' sending and changing tools always ask, card by card.
        for (name in listOf("orbit_gmail:mail_send", "orbit_outlook:mail_send", "orbit_gmail:calendar_change", "orbit_outlook:calendar_change")) {
            assertTrue(name, OrbitConnectorSend.isSendTool(name))
            assertTrue(name, OrbitConnectorSend.confirmsEach(name))
            assertEquals(name, com.ai.assistance.operit.ui.permissions.PermissionLevel.ASK,
                com.ai.assistance.operit.ui.permissions.orbitDefaultPermissionLevel(name, true, builtIn))
        }
        // Their reading tools run without a review, like Orbit's own tools.
        for (name in listOf("orbit_gmail:mail", "orbit_outlook:calendar")) {
            assertFalse(name, OrbitConnectorSend.isSendTool(name))
            assertEquals(name, com.ai.assistance.operit.ui.permissions.PermissionLevel.ALLOW,
                com.ai.assistance.operit.ui.permissions.orbitDefaultPermissionLevel(name, false, builtIn))
        }
        // Another package that only shares the prefix is reviewed like any other.
        assertEquals(com.ai.assistance.operit.ui.permissions.PermissionLevel.AUTO_REVIEW,
            com.ai.assistance.operit.ui.permissions.orbitDefaultPermissionLevel("orbit_gmail:delete_all", false, builtIn))
    }

    @Test
    fun publicParametersAreAccepted() {
        val parameters = listOf(ToolParameter("text", "hello"), ToolParameter("recipient", "123"))
        assertEquals(parameters, OrbitConnectorSend.publicParameters(parameters))
    }

    @Test
    fun proxyHostContextIsRemovedBeforeApproval() {
        val parameters = listOf(ToolParameter("text", "hello"), ToolParameter("recipient", "123"))
        val proxyParameters = parameters + listOf(
            ToolParameter("__operit_package_chat_id", "chat"),
            ToolParameter("__operit_package_caller_name", "Orbit"),
            ToolParameter("__operit_package_caller_card_id", "card"),
        )
        assertEquals(parameters, OrbitConnectorSend.publicParameters(proxyParameters))
    }

    @Test
    fun hiddenExecutableParametersAreRejected() {
        for (name in listOf("__operit_inline_function_source", "__operit_inline_function_name", "__operit_execution_context_key")) {
            val error = runCatching {
                OrbitConnectorSend.publicParameters(listOf(
                    ToolParameter("text", "hello"), ToolParameter("__operit_package_chat_id", "chat"), ToolParameter(name, "hidden"),
                ))
            }.exceptionOrNull()
            assertTrue("$name must be rejected", error is IllegalArgumentException)
        }
    }
}

package com.ai.assistance.operit.core.tools.phone

import com.ai.assistance.operit.data.model.AITool
import com.ai.assistance.operit.ui.permissions.PermissionLevel
import com.ai.assistance.operit.ui.permissions.orbitDefaultPermissionLevel
import org.junit.Assert.*
import org.junit.Test

class PhoneControlToolPolicyTest {
    @Test fun legacyBridgeWithoutCallerIdentityCannotBypassControl() {
        PhoneControlTools.retiredNames.forEach { name ->
            assertNotNull(name, PhoneControlTools.legacyBlockReason(AITool(name, emptyList())))
        }
        assertNull(PhoneControlTools.legacyBlockReason(AITool("phone_control:act", emptyList())))
        assertNull(PhoneControlTools.legacyBlockReason(AITool("list_installed_apps", emptyList())))
    }

    @Test fun orbitRunsTheBuiltInPhoneControlWithoutReview() {
        PhoneControlTools.names.forEach { name ->
            assertEquals(name, PermissionLevel.ALLOW, orbitDefaultPermissionLevel(name, false) { true })
        }
        // A package of the same name that is not the app's own copy is reviewed.
        assertNotEquals(PermissionLevel.ALLOW, orbitDefaultPermissionLevel("phone_control:act", false) { false })
    }
}

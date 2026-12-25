package com.ai.assistance.operit.data.preferences

import org.junit.Assert.assertEquals
import org.junit.Test

class LegacyStorageRestorePolicyTest {

    @Test
    fun `pre-feature restore reconstructs all missing switches`() {
        val repaired =
            repairMissingLegacyReadSwitches(
                current = LegacyReadSwitchValues(null, null),
                defaults = LegacyReadSwitchValues(true, false),
            )

        assertEquals(LegacyReadSwitchValues(true, false), repaired)
    }

    @Test
    fun `repair preserves explicit restored choices and fills only missing keys`() {
        val repaired =
            repairMissingLegacyReadSwitches(
                current = LegacyReadSwitchValues(false, null),
                defaults = LegacyReadSwitchValues(true, true),
            )

        assertEquals(LegacyReadSwitchValues(false, true), repaired)
    }
}

package com.ai.assistance.operit.data.preferences

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Test

class OrbitAppearanceTest {
    @Test fun oldProfileWithoutAppearanceKeepsUsableDefaults() {
        assertEquals(OrbitAppearance(), OrbitAppearance.fromJson(null))
    }

    @Test fun detailedRunStatusIsOptInAndCanBeTurnedBackOff() {
        val old = OrbitAppearance.fromJson(JSONObject().put("logoOrbitColor", "#914DBB"))
        assertEquals(false, old.detailedRunStatus)
        val enabled = old.copy(detailedRunStatus = true)
        assertEquals(enabled, OrbitAppearance.fromJson(JSONObject(enabled.toJson().toString())))
        assertEquals(old, OrbitAppearance.fromJson(enabled.copy(detailedRunStatus = false).toJson()))
    }

    @Test fun persistedSelectionsRoundTripIncludingHiddenAndDark() {
        val appearance = OrbitAppearance(OrbitChatPalette.INK, OrbitAvatarSize.HIDDEN, OrbitColorMode.DARK)
        assertEquals(appearance, OrbitAppearance.fromJson(JSONObject(appearance.toJson().toString())))
    }

    @Test fun unknownValuesFallBackIndividually() {
        val json = JSONObject().put("palette", "future").put("avatarSize", "SMALL").put("mode", JSONObject.NULL)
        assertEquals(OrbitAppearance(avatarSize = OrbitAvatarSize.SMALL), OrbitAppearance.fromJson(json))
    }
}

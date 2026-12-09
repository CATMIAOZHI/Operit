package com.ai.assistance.operit.widget

import com.ai.assistance.operit.data.preferences.OrbitAppearance
import com.ai.assistance.operit.data.preferences.OrbitProfile
import com.ai.assistance.operit.data.preferences.OrbitSettings
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class OrbitWidgetIdentityTest {
    private val orbit = OrbitProfile(id = "one", chatId = "chat", sourceRoleCardId = "card", name = "Orbit")
    private fun identity(profile: OrbitProfile) =
        OrbitWidgetIdentity.from(OrbitSettings(orbits = listOf(profile), activeOrbitId = profile.id))

    @Test fun desktopReflectsRenamesPicturesAndLogoColorsButIgnoresBackgroundChatWork() {
        val initial = identity(orbit)
        assertNotEquals(initial, identity(orbit.copy(name = "June")))
        assertNotEquals(initial, identity(orbit.copy(avatarUri = "file:///still.png")))
        assertNotEquals(initial, identity(orbit.copy(appearance = OrbitAppearance(logoUserColor = "#FF4422"))))
        assertEquals(initial, identity(orbit.copy(ownedChatIds = setOf("worker"), messageNotifications = false)))
    }

    @Test fun missingPausedAndDeletingCompanionsHaveNoActionTarget() {
        val empty = OrbitWidgetIdentity.from(OrbitSettings())
        assertNull(empty.id)
        assertFalse(empty.paused)
        val paused = OrbitWidgetIdentity.from(OrbitSettings(orbits = listOf(orbit)))
        assertTrue(paused.paused)
        assertNull(paused.id)
        assertEquals(paused, identity(orbit.copy(deleting = true)))
    }
}

package com.ai.assistance.operit.ui.features.chat.screens

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ComposerSurfaceTest {
    @Test
    fun pendingOrbitSendRejectsAClosedPageWhileItsChatRemainsSelected() {
        var page = "Orbit"
        val route = ComposerSurface { page == "Orbit" }
        val selected = ComposerSurface(route)
        page = "Settings"
        assertFalse(selected())
        route.close()
        page = "Orbit"
        assertFalse(selected())
    }

    @Test
    fun replacingTheChatBindingPreservesFirstSendPageAndInvalidatesOldSelection() {
        val firstSend = ComposerSurface { true }
        val chatA = ComposerSurface(firstSend)
        chatA.close()
        val chatB = ComposerSurface(firstSend)
        assertFalse(chatA())
        assertTrue(chatB())
        assertTrue(firstSend())
        firstSend.close()
        assertFalse(chatB())
    }
}

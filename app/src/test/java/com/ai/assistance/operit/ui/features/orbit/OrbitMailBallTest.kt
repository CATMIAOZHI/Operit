package com.ai.assistance.operit.ui.features.orbit

import android.app.Application
import androidx.compose.foundation.ScrollState
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.runtime.setValue
import androidx.compose.runtime.snapshots.Snapshot
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.getBoundsInRoot
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithContentDescription
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.unit.dp
import androidx.test.core.app.ApplicationProvider
import com.ai.assistance.operit.R
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class, qualifiers = "w392dp-h850dp-xhdpi")
class OrbitMailBallTest {
    @get:Rule val compose = createComposeRule()
    private val label = ApplicationProvider.getApplicationContext<Application>().getString(R.string.orbit_mail_ball_open)
    private val state = OrbitMailBallState()
    private var shown by mutableStateOf(true)
    private var opened = 0
    private var closed = 0

    private fun ball() {
        compose.setContent {
            Box(Modifier.fillMaxSize()) { OrbitMailBall(state, shown, covered = false, onOpen = { opened++ }, onClose = { closed++; shown = false }) }
        }
        compose.waitForIdle()
    }

    /** Drags the ball's middle to a place of the screen, given in parts of it. */
    private fun drag(x: Float, y: Float, from: Offset = middle()) {
        val page = compose.onRoot().fetchSemanticsNode().size
        compose.onRoot().performTouchInput {
            down(from)
            repeat(20) { moveTo(from + (Offset(page.width * x, page.height * y) - from) * ((it + 1) / 20f)) }
            up()
        }
        compose.waitForIdle()
    }

    private fun middle(): Offset = compose.onNodeWithContentDescription(label).fetchSemanticsNode().boundsInRoot.center

    @Test
    fun aTapBringsTheMailBackAndMovesNothing() {
        ball()
        val before = middle()
        compose.onNodeWithContentDescription(label).performClick()
        compose.waitForIdle()
        assertEquals(1, opened)
        assertEquals(0, closed)
        assertEquals(before, middle())
    }

    @Test
    fun letGoAnywhereItGoesToTheNearerEdge() {
        ball()
        drag(0.3f, 0.5f)
        assertEquals(0, opened)
        assertEquals(0, closed)
        assertFalse(state.right)
        val page = compose.onRoot().getBoundsInRoot()
        val at = compose.onNodeWithContentDescription(label).getBoundsInRoot()
        assertTrue("${at.left}", at.left < 12.dp)
        // At the bottom it stays clear of the tabs.
        drag(0.9f, 0.99f)
        assertTrue(state.right)
        assertEquals(0, closed)
        assertTrue(compose.onNodeWithContentDescription(label).getBoundsInRoot().bottom <= page.bottom - 80.dp)
    }

    @Test
    fun itStaysClearOfTheInputBoxInTheChatOnly() {
        state.composer.intValue = with(compose.density) { 130.dp.roundToPx() }
        ball()
        val page = compose.onRoot().getBoundsInRoot()
        fun bottom() = compose.onNodeWithContentDescription(label).getBoundsInRoot().bottom
        drag(0.9f, 0.99f)
        // The tabs, the input box on them and the button above that.
        assertTrue("${bottom()}", bottom() <= page.bottom - (80 + 130 + 40).dp)
        // The box grows, by the quoted mail or a few lines, and shrinks again: the ball makes way and comes back.
        val rested = bottom()
        state.composer.intValue *= 2
        compose.waitForIdle()
        assertTrue(bottom() <= rested - 129.dp)
        state.composer.intValue /= 2
        compose.waitForIdle()
        assertEquals(rested, bottom())
        // Other tabs have no input box.
        state.overChat = false
        compose.waitForIdle()
        drag(0.9f, 0.99f)
        assertTrue(bottom() > page.bottom - 100.dp)
    }

    @Test
    fun letGoOnTheCrossItCloses() {
        ball()
        drag(0.5f, 0.92f)
        assertEquals(1, closed)
        assertEquals(0, opened)
        compose.onNodeWithContentDescription(label).assertDoesNotExist()
        // The next one is back where the ball last rested.
        shown = true
        compose.waitForIdle()
        assertTrue(state.right)
        assertTrue(middle().x > compose.onRoot().fetchSemanticsNode().size.width / 2)
    }

    @Test
    fun aPagePutAsideComesBackAsItWasAndAClosedOneAnew() {
        var stack by mutableStateOf(listOf("mail"))
        var aside by mutableStateOf(false)
        var left = 0
        val push = OrbitPushState()
        compose.setContent {
            val place = rememberSaveableStateHolder()
            OrbitForgetLeftPage(place, "mail", kept = aside || "mail" in stack, push = push) { left++ }
            OrbitPushHost(entries = stack, onPop = { stack = stack.dropLast(1) }, state = push) { name ->
                if (name == "mail") place.SaveableStateProvider(name) {
                    var read by rememberSaveable { mutableIntStateOf(0) }
                    Text("read $read", Modifier.clickable { read++ })
                } else Text(name)
            }
        }
        compose.onNodeWithText("read 0").performClick()
        compose.onNodeWithText("read 1").assertExists()
        // Covered by two pages it is not even drawn, and still the same after.
        stack = listOf("mail", "a", "b")
        compose.waitForIdle()
        stack = listOf("mail")
        compose.waitForIdle()
        compose.onNodeWithText("read 1").assertExists()
        aside = true
        stack = emptyList()
        compose.waitForIdle()
        compose.onNodeWithText("read 1").assertDoesNotExist()
        stack = listOf("mail")
        aside = false
        compose.waitForIdle()
        compose.onNodeWithText("read 1").performClick()
        assertEquals(0, left)
        stack = emptyList()
        compose.waitForIdle()
        stack = listOf("mail")
        compose.waitForIdle()
        compose.onNodeWithText("read 0").performClick()
        assertEquals(1, left)
        // Everything closed at once while other pages lay over it, as a pick in the tablet's sidebar does.
        stack = listOf("mail", "a", "b")
        compose.waitForIdle()
        stack = emptyList()
        compose.waitForIdle()
        stack = listOf("mail")
        compose.waitForIdle()
        compose.onNodeWithText("read 0").performClick()
        assertEquals(2, left)
        // The ball on the cross, and the mail opened again right after.
        aside = true
        stack = emptyList()
        compose.waitForIdle()
        compose.mainClock.autoAdvance = false
        aside = false
        // With the clock moved by hand, nothing else tells the page of the change.
        Snapshot.sendApplyNotifications()
        compose.mainClock.advanceTimeBy(100)
        assertEquals(3, left)
        stack = listOf("mail")
        compose.mainClock.autoAdvance = true
        compose.waitForIdle()
        compose.onNodeWithText("read 0").assertExists()
    }

    @Test
    fun aMailComesBackWhereItWasReadOnceItsPageIsDrawn() {
        var open by mutableStateOf(true)
        var drawn by mutableStateOf(true)
        lateinit var scroll: ScrollState
        compose.setContent {
            val place = rememberSaveableStateHolder()
            if (open) place.SaveableStateProvider("mail") {
                scroll = rememberMailScroll()
                Column(Modifier.fillMaxSize().verticalScroll(scroll)) { Box(Modifier.fillMaxWidth().height(if (drawn) 4_000.dp else 40.dp)) }
            }
        }
        compose.runOnIdle { runBlocking { scroll.scrollTo(1_500) } }
        compose.waitForIdle()
        open = false
        compose.waitForIdle()
        drawn = false
        open = true
        compose.runOnIdle { assertEquals(0, scroll.value) }
        drawn = true
        compose.waitForIdle()
        compose.runOnIdle { assertEquals(1_500, scroll.value) }
    }
}

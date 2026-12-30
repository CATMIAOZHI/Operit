package com.ai.assistance.operit.core.tools.phone

import android.app.Application
import android.view.KeyEvent
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** What goes out key by key where a web page hides its text field. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class PhoneTextInputTest {
    @Test
    fun anIdNumberEndingInXIsTypedAsItIs() {
        val keys = checkNotNull(PhoneTextInput.keys("11010119900307001X"))
        assertEquals(18, keys.size)
        assertEquals(KeyEvent.KEYCODE_1, keys.first().first)
        assertEquals(KeyEvent.KEYCODE_X, keys.last().first)
        assertEquals(KeyEvent.META_SHIFT_ON, keys.last().second and KeyEvent.META_SHIFT_ON)
    }

    @Test
    fun whatWouldLeaveTheFieldIsNotTyped() {
        assertNull(PhoneTextInput.keys("1\n2"))
        assertNull(PhoneTextInput.keys("1\t2"))
    }

    /** "attempted" is what the model must not send again: a field already half changed is. */
    @Test
    fun textCutOffHalfwayCountsAsTried() = runBlocking {
        val stop: () -> Unit = { throw PhoneActionsCut("The user took over.") }
        assertEquals(0, runPhoneBatch(1, before = {}, perform = { stop(); null }).attempted)
        assertEquals(1, runPhoneBatch(1, before = {}, perform = { PhoneTextInput.begun(stop)(); null }).attempted)
    }
}

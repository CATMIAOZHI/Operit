package com.ai.assistance.operit.core.tools.phone

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PhoneTouchWatchTest {
    @Test
    fun `touchscreens need finger positions and a way to tell a touch`() {
        val listing = """
            add device 1: /dev/input/event9
              name:     "waipio-mtp-snd-card Button Jack"
                KEY (0001): KEY_VOLUMEDOWN        KEY_VOLUMEUP
            add device 3: /dev/input/event7
              name:     "goodix_ts"
                KEY (0001): KEY_POWER             KEY_WAKEUP            BTN_TOOL_FINGER       BTN_TOUCH
                ABS (0003): ABS_X                 : value 0, min 0, max 14400, fuzz 0, flat 0, resolution 0
                            ABS_MT_POSITION_X     : value 0, min 0, max 14400, fuzz 0, flat 0, resolution 0
                            ABS_MT_TRACKING_ID    : value 0, min 0, max 65535, fuzz 0, flat 0, resolution 0
            add device 4: /dev/input/event4
              name:     "ids_only"
                ABS (0003): ABS_MT_SLOT           : value 0, min 0, max 9, fuzz 0, flat 0, resolution 0
                            ABS_MT_POSITION_X     : value 0, min 0, max 1080, fuzz 0, flat 0, resolution 0
                            ABS_MT_TRACKING_ID    : value 0, min 0, max 65535, fuzz 0, flat 0, resolution 0
            add device 5: /dev/input/event5
              name:     "positions_only"
                ABS (0003): ABS_MT_POSITION_X     : value 0, min 0, max 1080, fuzz 0, flat 0, resolution 0
            add device 7: /dev/input/event3
              name:     "ids_without_slots"
                ABS (0003): ABS_MT_POSITION_X     : value 0, min 0, max 1080, fuzz 0, flat 0, resolution 0
                            ABS_MT_TRACKING_ID    : value 0, min 0, max 65535, fuzz 0, flat 0, resolution 0
            add device 6: /dev/input/event2
              name:     "joystick"
                ABS (0003): ABS_X                 : value 0, min 0, max 255, fuzz 0, flat 0, resolution 0
        """.trimIndent()
        assertEquals(mapOf("/dev/input/event7" to true, "/dev/input/event4" to false), PhoneTouchWatch.touchscreens(listing))
    }

    private fun key(t: String, v: String) = "[   $t] EV_KEY       BTN_TOUCH            $v"

    @Test
    fun `a double tap is timed by event times`() {
        val tracker = PhoneTouchWatch.TapTracker(mapOf("/dev/input/event7" to true))
        assertFalse(tracker.line(key("100.000000", "DOWN")))
        assertFalse(tracker.line("[   100.010000] EV_ABS       ABS_MT_TRACKING_ID   00000001"))
        assertFalse(tracker.line(key("100.050000", "UP")))
        assertTrue(tracker.line(key("100.200000", "DOWN")))
    }

    @Test
    fun `slow taps and held fingers are not double taps`() {
        val tracker = PhoneTouchWatch.TapTracker(mapOf("/dev/input/event7" to true))
        assertFalse(tracker.line(key("100.000000", "DOWN")))
        assertFalse(tracker.line(key("100.050000", "UP")))
        assertFalse(tracker.line(key("100.500000", "DOWN")))
        // Still down: a repeated DOWN without UP is not a new touch.
        assertFalse(tracker.line(key("100.600000", "DOWN")))
    }

    @Test
    fun `contact slots are followed where there is no touch key`() {
        val tracker = PhoneTouchWatch.TapTracker(mapOf("/dev/input/event4" to false))
        fun abs(t: String, code: String, v: String) = "[   $t] /dev/input/event4: EV_ABS       $code   $v"
        assertFalse(tracker.line(abs("5.000000", "ABS_MT_TRACKING_ID", "00000010")))
        // A second finger, and the first given a new id without lifting: still one touch.
        assertFalse(tracker.line(abs("5.010000", "ABS_MT_SLOT", "00000001")))
        assertFalse(tracker.line(abs("5.010000", "ABS_MT_TRACKING_ID", "00000011")))
        assertFalse(tracker.line(abs("5.020000", "ABS_MT_SLOT", "00000000")))
        assertFalse(tracker.line(abs("5.020000", "ABS_MT_TRACKING_ID", "00000012")))
        assertFalse(tracker.line(abs("5.050000", "ABS_MT_TRACKING_ID", "ffffffff")))
        assertFalse(tracker.line(abs("5.060000", "ABS_MT_SLOT", "00000001")))
        assertFalse(tracker.line(abs("5.060000", "ABS_MT_TRACKING_ID", "ffffffff")))
        assertTrue(tracker.line(abs("5.200000", "ABS_MT_TRACKING_ID", "00000013")))
    }

    @Test
    fun `one tap on each of two screens is not a double tap`() {
        val tracker = PhoneTouchWatch.TapTracker(mapOf("/dev/input/event7" to true, "/dev/input/event8" to true))
        fun on(t: String, device: String, v: String) = "[   $t] $device: EV_KEY       BTN_TOUCH            $v"
        assertFalse(tracker.line(on("1.000000", "/dev/input/event7", "DOWN")))
        assertFalse(tracker.line(on("1.100000", "/dev/input/event8", "DOWN")))
    }
}

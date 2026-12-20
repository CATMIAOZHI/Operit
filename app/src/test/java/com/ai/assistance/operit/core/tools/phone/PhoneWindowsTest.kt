package com.ai.assistance.operit.core.tools.phone

import org.junit.Assert.*
import org.junit.Test

class PhoneWindowsTest {
    /** Shaped like the K60 (Android 14) output, an empty background screen listed last. */
    private val dump = """
Display #0 (activities from top to bottom):
  * Task{98aa559 #4433 type=standard A=10413:com.rainy.operitry.dev U=0 visible=true visibleRequested=true mode=fullscreen translucent=false sz=1}
    topResumedActivity=ActivityRecord{2808ea3 u0 com.rainy.operitry.dev/com.ai.assistance.operit.ui.main.MainActivity t4433}
    * Hist  #0: ActivityRecord{2808ea3 u0 com.rainy.operitry.dev/com.ai.assistance.operit.ui.main.MainActivity t4433}
  * Task{5b19942 #1 type=home U=0 visible=false visibleRequested=false mode=fullscreen translucent=true sz=1}
      * Hist  #0: ActivityRecord{b185ada u0 com.miui.home/.launcher.Launcher t2}
Display #541 (activities from top to bottom):
  * Task{676eeb #4434 type=standard A=1000:com.android.settings.root U=0 visible=true visibleRequested=true mode=fullscreen translucent=false sz=2}
    topResumedActivity=ActivityRecord{bf097f6 u0 com.android.settings/.SubSettings t4434}
    * Hist  #1: ActivityRecord{bf097f6 u0 com.android.settings/.SubSettings t4434}
Display #587 (activities from top to bottom):
  ResumedActivity: ActivityRecord{2808ea3 u0 com.rainy.operitry.dev/com.ai.assistance.operit.ui.main.MainActivity t4433}
      * Task{98aa559 #4433 type=standard A=10413:com.rainy.operitry.dev U=0 visible=true visibleRequested=true mode=fullscreen translucent=false sz=1}
      * Task{2a552c4 #7 type=undefined U=0 rootTaskId=6 visible=false visibleRequested=false mode=pinned translucent=true sz=0}
ActivityTaskSupervisor state:
Display #9 (activities from top to bottom):
    * Hist  #0: ActivityRecord{1 u0 com.example.other/.Main t1}
""".trimIndent()

    @Test fun theGlobalResumedActivityBelongsToNoDisplay() {
        val windows = PhoneWindows.parse(dump)
        assertEquals("com.rainy.operitry.dev", windows.top[0]?.first)
        assertEquals("com.android.settings" to ".SubSettings", windows.top[541])
        // The phone's own resumed app (Orbit) is not on the empty background screen listed last.
        assertNull(windows.top[587])
        assertTrue(windows.empty(587))
        assertFalse(windows.empty(541))
        // Tasks listed again after the display sections do not make it floating.
        assertFalse(587 in windows.floating)
        // Nothing after the next section counts.
        assertNull(windows.top[9])
    }

    @Test fun anUnreadableListIsNotTakenForAnEmptyScreen() {
        // Nothing recognized at all: it is unknown, not empty.
        assertFalse(PhoneWindows.parse("garbage").empty(587))
        val odd = PhoneWindows.parse("""
Display #0 (activities from top to bottom):
    * Hist  #0: ActivityRecord{1 u0 com.example.home/.Main t1}
Display #587 (activities from top to bottom):
    * Hist  #0: ActivityRecord{2 u0 com.example-app/.Main t2}
""".trimIndent())
        assertFalse(odd.empty(587))
        // A screen the list does not mention at all is unknown too, even with apps read elsewhere.
        val mainOnly = PhoneWindows.parse("""
Display #0 (activities from top to bottom):
    * Hist  #0: ActivityRecord{1 u0 com.example.home/.Main t1}
""".trimIndent())
        assertFalse(mainOnly.empty(587))
    }
}

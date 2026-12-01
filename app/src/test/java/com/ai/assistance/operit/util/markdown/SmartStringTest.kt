package com.ai.assistance.operit.util.markdown

import org.junit.Assert.assertEquals
import org.junit.Assert.assertSame
import org.junit.Test

class SmartStringTest {
    @Test fun `cached static text can be edited again without losing its prefix`() {
        val text = SmartString("初")
        text.append("稿")
        val snapshot = text.toString()
        text.compact()
        assertSame(snapshot, text.toString())
        assertEquals("初", text.take(1))
        text.append('!')
        assertEquals("初稿!", text.toString())
        text.compact()
        text.truncate(1)
        text.append("版")
        assertEquals("初版", text.toString())
        text.clear()
        text.compact()
        text.replace("new").append('!')
        assertEquals("new!", text.toString())
    }
}

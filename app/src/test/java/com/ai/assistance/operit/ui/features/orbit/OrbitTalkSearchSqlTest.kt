package com.ai.assistance.operit.ui.features.orbit

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OrbitTalkSearchSqlTest {
    @Test
    fun cjkQueryAddsExactAnchorsAndDirectLikeFastPath() {
        val (sql, args) = OrbitTalkSearch.buildSqlCondition("性能优化方案")
        assertEquals(sql.count { it == '?' }, args.size)
        assertTrue(sql.contains("INSTR(content,?)>0"))
        assertTrue(sql.contains("content LIKE ? ESCAPE '\\'"))
        // Anchors pick start, middle, end CJK chars; last 3 args are bareLike, bareLike, inOrderLike.
        assertEquals(listOf("性", "化", "案"), args.take(3))
        assertEquals("%性能优化方案%", args[3])
        assertEquals("%性能优化方案%", args[4])
        assertEquals("%性%能%优%化%方%案%", args[5])
    }

    @Test
    fun asciiQueryUsesCaseFoldedAnchors() {
        val (sql, args) = OrbitTalkSearch.buildSqlCondition("Orbit")
        assertEquals(sql.count { it == '?' }, args.size)
        assertTrue(sql.contains("(INSTR(content,?)>0 OR INSTR(content,?)>0)"))
        // 3 ASCII letters => 6 anchor args + 3 LIKE args.
        assertEquals(9, args.size)
        assertEquals(listOf("o", "O", "b", "B", "t", "T"), args.take(6))
    }

    @Test
    fun casedNonAsciiOnlyQuerySkipsAnchorsToAvoidCaseMismatch() {
        val (sql, args) = OrbitTalkSearch.buildSqlCondition("Éé")
        assertEquals(sql.count { it == '?' }, args.size)
        assertFalse(sql.contains("INSTR(content,?)>0"))
        assertEquals(3, args.size)
    }

    @Test
    fun marksOnlyQueryFallsBackToRawLike() {
        val (sql, args) = OrbitTalkSearch.buildSqlCondition("###")
        assertEquals("content LIKE ? ESCAPE '\\'", sql)
        assertEquals(listOf("%###%"), args)
    }

    @Test
    fun queryWithNulPreservesOriginalPredicate() {
        val (sql, args) = OrbitTalkSearch.buildSqlCondition("a\u0000b")
        assertFalse(sql.contains("INSTR(content,?)>0"))
        assertEquals(2, args.size)
        assertEquals(sql.count { it == '?' }, args.size)
    }
}

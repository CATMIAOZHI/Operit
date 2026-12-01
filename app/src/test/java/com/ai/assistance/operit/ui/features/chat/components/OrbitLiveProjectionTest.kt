package com.ai.assistance.operit.ui.features.chat.components

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OrbitLiveProjectionTest {
    @Test fun incrementalTextAgreesWithStoredSpeechAfterEveryChunkAndRollback() {
        val projection = OrbitLiveProjection()
        var raw = ""
        fun feed(chunk: String) {
            raw += chunk
            val shown = if (projection.accepts(chunk)) projection.extend(chunk) else projection.rebuild(raw)
            assertEquals(OrbitSpeech.live(raw), shown)
        }
        listOf(" \n", "一段", "\n\n", "\n二段", "<think>", "隐藏", "</think>", " 继续", "。", "\n").forEach(::feed)
        raw = "<think>途中"
        assertEquals(OrbitSpeech.live(raw), projection.rebuild(raw))
        listOf(" 不露出", "</think>", "  新答案 ", "正文", "\n\n\n末尾").forEach(::feed)
    }

    @Test fun ordinaryMarkdownContinuesAcrossEveryFenceAndLineWithoutReparsing() {
        val raw = "正文 `inline` 和 [链接](url)\n```kotlin\nval a = array[1]\n```\n~~~txt\n内容\n~~~"
        val projection = OrbitLiveProjection()
        raw.forEachIndexed { index, c ->
            val delta = c.toString()
            assertTrue("offset $index", projection.accepts(delta))
            assertEquals(OrbitSpeech.live(raw.take(index + 1)), projection.extend(delta))
        }
    }

    @Test fun codeLinesAfterAHiddenStepStillUseOnlyTheirNewCharacters() {
        val projection = OrbitLiveProjection()
        var raw = "已知<tool name=\"demo\">隐藏</tool>\n正文\n```kotlin\n"
        assertEquals(OrbitSpeech.live(raw), projection.rebuild(raw))
        for (chunk in listOf("val x = 1\n", "\n", "\n", "val y = x + 1\n")) {
            assertTrue(projection.accepts(chunk))
            raw += chunk
            assertEquals(OrbitSpeech.live(raw), projection.extend(chunk))
        }
    }

    @Test fun canonicalCleanupAgreesAtEverySplitOfHiddenAndVisibleMarkup() {
        val messages = listOf(
            "开头``` \torbit-card\nsecret\n```之后\n\n\n正文",
            "A[[orbit-options:1234567890]]B[[orbit-options:fake]]C",
            "<think>\n`[]` 保密\n</think>\n```kotlin\nval n = 3\n```\n继续",
            "A<tool name=\"demo\"><param name=\"x\">`secret`</param></tool>\n`code`\nB",
            "A``` or<think>x</think>bit-card\nsecret\n```B",
        )
        for (raw in messages) for (split in 0..raw.length) {
            val projection = OrbitLiveProjection()
            val prefix = raw.take(split)
            assertEquals(OrbitSpeech.live(prefix), projection.rebuild(prefix))
            for (i in split until raw.length) {
                val delta = raw[i].toString()
                val partial = raw.take(i + 1)
                val shown = if (projection.accepts(delta)) projection.extend(delta) else projection.rebuild(partial)
                assertEquals("split $split at $i in $raw", OrbitSpeech.live(partial), shown)
            }
        }
    }

    @Test fun rollbackRestoresOffsetAndRechecksAMarkerSplitAtTheSavepoint() {
        val projection = OrbitLiveProjection()
        val base = "正文 ".repeat(1500) + "\n``` orbit-ca"
        projection.extend(base)
        projection.extend("t\n可见")
        projection.rewind(base.length)
        assertEquals(base.length, projection.rawLength)
        val amended = base + "rd\n不可见\n```恢复"
        val delta = amended.substring(projection.rawLength)
        assertFalse(projection.accepts(delta))
        assertEquals(OrbitSpeech.live(amended), projection.rebuild(amended))

        val revised = "新文本 `code`"
        projection.rewind(0)
        assertEquals(0, projection.rawLength)
        assertTrue(projection.accepts(revised))
        assertEquals(OrbitSpeech.live(revised), projection.extend(revised))
    }
}

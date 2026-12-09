package com.ai.assistance.operit.api.chat.llmprovider

import com.ai.assistance.operit.core.chat.hooks.PromptTurn
import com.ai.assistance.operit.core.chat.hooks.PromptTurnKind
import org.junit.Assert.*
import org.junit.Test

class MediaRequestBudgetTest {
    private fun photo(id: Int) = PromptTurn(PromptTurnKind.USER, """caption <link type="image" id="$id"></link>""")

    @Test fun `crossing the limit omits old pictures and keeps the next request prefix stable`() {
        val budget = MediaRequestBudget(images = true)
        val history = (1..9).map(::photo)
        val first = budget.prepare(history, { 3L shl 20 })
        assertEquals(4, first.history.count { "omitted" in it.content })
        assertEquals(history.last(), first.history.last())
        assertEquals(first.history, budget.prepare(history + photo(10), { 3L shl 20 }).history.dropLast(1))
        assertEquals(0, history.count { "omitted" in it.content })
    }

    @Test fun `uses only known supported clips and never drops the current photos`() {
        val turn = PromptTurn(PromptTurnKind.USER, photo(1).content + photo(2).content +
            """<link type="audio" id="clip"></link><link type="video" id="v"></link>""")
        val prepared = MediaRequestBudget(images = true, audio = true).prepare(listOf(turn), { 16L shl 20 }, {
            assertEquals("clip", it); 65_000
        })
        assertEquals(listOf(turn), prepared.history)
        assertEquals(612, prepared.extraTokens)
        assertEquals(0, MediaRequestBudget(false).prepare(listOf(turn), { error("unneeded") }).extraTokens)
    }

    @Test fun `a long tool loop prunes old screenshots and preserves the users original attachment after a steer`() {
        val budget = MediaRequestBudget(images = true, toolImages = true)
        val images = (2..11).map { photo(it).copy(kind = PromptTurnKind.TOOL_RESULT) }
        val follow = photo(12).copy(metadata = mapOf(MediaRequestBudget.CONTINUATION to true))
        val history = listOf(photo(1)) + images.dropLast(1) + follow + images.last()
        val sent = budget.prepare(history, { 3L shl 20 }).history
        assertEquals(photo(1), sent.first())
        assertEquals(follow, sent[sent.lastIndex - 1])
        assertEquals(images.last(), sent.last())
        assertTrue("omitted" in sent[1].content)
        val endingWithFollowup = listOf(photo(1), images.last(), follow)
        assertEquals(endingWithFollowup, budget.prepare(endingWithFollowup, { 12L shl 20 }).history)
    }

    @Test fun `old tool audio evicted in a full Gemini replay changes the measured request prefix`() {
        val source = (1..6).flatMap {
            listOf(PromptTurn(PromptTurnKind.TOOL_CALL, "read_file"), PromptTurn(PromptTurnKind.TOOL_RESULT,
                """read file $it <link type="audio" id="clip$it"></link>"""))
        }
        val budget = MediaRequestBudget(images = false, audio = true, gemini = true)
        val first = budget.prepare(source.take(8), clipSize = { 8L shl 20 })
        val second = budget.prepare(source, clipSize = { 8L shl 20 })
        assertEquals(source, second.history)
        assertTrue("clip1" in first.measuredHistory[1].content)
        assertTrue("omitted" in second.measuredHistory[1].content)
        assertEquals(limitGeminiAudioReplay(source, sizeOf = { 8L shl 20 }), second.measuredHistory)
        val xml = MediaRequestBudget(images = false, audio = true, gemini = true, nativeGeminiTools = false)
            .prepare(source, clipSize = { 8L shl 20 })
        val compiled = StructuredToolCallBridge.compileHistoryForProvider(source, useToolCall = false)
        assertEquals(compiled, limitGeminiAudioReplay(compiled, sizeOf = { 8L shl 20 }))
        assertEquals(source, xml.measuredHistory)
        assertTrue(xml.extraTokens > second.extraTokens)
    }

    @Test fun `evicted export and native media roles affect budget without reading payloads`() {
        val recovered = PromptTurn(PromptTurnKind.ASSISTANT, """<link type="image" id="old" src="/export/p.png"></link>""")
        val summary = photo(2).copy(kind = PromptTurnKind.SUMMARY)
        val toolAudio = PromptTurn(PromptTurnKind.TOOL_RESULT, """<link type="audio" id="clip"></link>""")
        val sent = MediaRequestBudget(images = true, audio = true, toolImages = true, gemini = true).prepare(
            listOf(recovered, summary, toolAudio), { if (it == "old") null else 10 }, { 6500 },
            { assertEquals("/export/p.png", it); 1000 })
        assertEquals(522, sent.extraTokens)
    }
}

package com.ai.assistance.operit.features.orbit

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.ai.assistance.operit.R
import com.ai.assistance.operit.core.chat.AIMessageManager
import com.ai.assistance.operit.core.chat.hooks.PromptTurn
import com.ai.assistance.operit.core.chat.hooks.PromptTurnKind
import com.ai.assistance.operit.data.model.AttachmentInfo
import com.ai.assistance.operit.data.model.ChatMessage
import com.ai.assistance.operit.data.model.ChatMessageDisplayMode
import java.io.File
import org.json.JSONObject
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class OrbitRecallTest {
    private val context = ApplicationProvider.getApplicationContext<Application>()
    private val chat = "recall-chat"

    @After fun forgetAll() {
        OrbitRecall.recalled.value[chat].orEmpty().forEach { OrbitRecall.forget(chat, it.timestamp) }
    }

    @Test fun onlyTheUsersOwnWordsOfTheLastTwoMinutesCanBeTakenBack() {
        val sent = ChatMessage("user", "hello", 1_000_000)
        assertTrue(OrbitRecall.canRecall(sent, 1_120_000))
        assertFalse(OrbitRecall.canRecall(sent, 1_120_001))
        assertFalse(OrbitRecall.canRecall(ChatMessage("ai", "hello", 1_000_000), 1_000_000))
        ChatMessageDisplayMode.entries.filter { it != ChatMessageDisplayMode.NORMAL }.forEach {
            assertFalse(it.name, OrbitRecall.canRecall(sent.copy(displayMode = it), 1_000_000))
        }
        // Slipped into a running reply: saved later than it was sent.
        assertFalse(OrbitRecall.canRecall(sent.copy(completedAt = 900_000), 1_050_000))
    }

    @Test fun aRunningTurnLosesTheWordsButNotTheSameWordsSaidAtAnotherTime() {
        fun sent(text: String, at: Long) = OrbitMessageTime.stamp(context, PromptTurn(PromptTurnKind.USER, text), at)
        val gone = ChatMessage("user", "same words", 1_700_000_000_000)
        val history = listOf(sent("same words", 1_600_000_000_000), sent("same words", gone.timestamp),
            PromptTurn(PromptTurnKind.ASSISTANT, "same words"))
        assertSame(history, OrbitRecall.scrub(context, chat, history))
        OrbitRecall.keep(chat, gone)
        val left = OrbitRecall.scrub(context, chat, history)
        assertEquals(history[0], left[0])
        assertFalse("same words" in left[1].content)
        assertTrue(OrbitRecall.NOTE in left[1].content)
        assertEquals(history[2], left[2])
        assertSame(history, OrbitRecall.scrub(context, "another chat", history))
    }

    @Test fun onlyTheWholeMessageGoesFromATurnOfSeveralSentInOneSecond() {
        val at = 1_700_000_000_000
        fun said(text: String) = OrbitMessageTime.stamp(context, PromptTurn(PromptTurnKind.USER, text), at).content
        OrbitRecall.keep(chat, ChatMessage("user", "ok", at))
        fun left(vararg texts: String) =
            OrbitRecall.scrub(context, chat, listOf(PromptTurn(PromptTurnKind.USER, texts.joinToString("\n") { said(it) }))).single().content
        assertEquals(said("ok then") + "\n" + said(OrbitRecall.NOTE), left("ok then", "ok"))
        assertEquals(said(OrbitRecall.NOTE) + "\n" + said("ok then"), left("ok", "ok then"))
    }

    @Test fun aQuoteOfARecalledMessageLosesItsWordsAndNoOtherQuoteDoes() {
        val shown = OrbitRecall.shown(context)
        fun reply(time: Long, words: String) = "<reply_to sender=\"User\" timestamp=\"$time\">Replying:\"$words\"</reply_to>"
        fun result(time: Long, words: String) = "<tool_result name=\"orbit_quote\" status=\"success\"><content>" +
            JSONObject().put("quoted", JSONObject().put("message_id", time).put("from", "user").put("excerpt", words)).put("note", "n") +
            "</content></tool_result>"
        OrbitRecall.keep(chat, ChatMessage("user", "my \"secret\" \\ plan", 5))
        fun left(text: String) = OrbitRecall.withoutQuotes(context, chat, text)
        assertEquals("yes " + reply(5, shown), left("yes " + reply(5, "my \"secret\" \\ plan")))
        assertEquals(result(5, shown) + "ok", left(result(5, "my \"secret\" \\ plan") + "ok"))
        for (other in listOf(reply(55, "secret"), result(51, "secret"), "\"message_id\":5, secret")) assertEquals(other, left(other))
        val turn = PromptTurn(PromptTurnKind.TOOL_RESULT, result(5, "secret"))
        assertEquals(result(5, shown), OrbitRecall.scrub(context, chat, listOf(turn)).single().content)
    }

    @Test fun aRecalledMessageThatQuotesAnotherOneGoesWhicheverWentFirst() {
        fun sent(text: String, at: Long) = OrbitMessageTime.stamp(context, PromptTurn(PromptTurnKind.USER, text), at)
        fun quoting(words: String) = "and this <reply_to sender=\"User\" timestamp=\"1700000000000\">Replying:\"$words\"</reply_to>"
        val first = ChatMessage("user", "the secret", 1_700_000_000_000)
        val history = listOf(sent(first.content, first.timestamp), sent(quoting("the secret"), 1_700_000_060_000))
        // Taken back before the first one, the second still held its words; after it, no more.
        for (kept in listOf(quoting("the secret"), quoting(OrbitRecall.shown(context)))) {
            OrbitRecall.keep(chat, first)
            OrbitRecall.keep(chat, ChatMessage("user", kept, 1_700_000_060_000))
            assertEquals(listOf(sent(OrbitRecall.NOTE, first.timestamp), sent(OrbitRecall.NOTE, 1_700_000_060_000)).map { it.content },
                OrbitRecall.scrub(context, chat, history).map { it.content })
            forgetAll()
        }
    }

    @Test fun whatASummaryStandsForGoesBackInItsPlaceOnce() {
        fun user(text: String) = PromptTurn(PromptTurnKind.USER, text)
        val system = PromptTurn(PromptTurnKind.SYSTEM, "system")
        val reply = PromptTurn(PromptTurnKind.ASSISTANT, "reply")
        val next = PromptTurn(PromptTurnKind.TOOL_RESULT, "result")
        fun summary(text: String) = PromptTurn(PromptTurnKind.SUMMARY, text)
        val read = listOf(system, user("[1] first\n[2] second"), reply)
        fun of(word: String) = { turns: List<PromptTurn> -> turns.any { word in it.content } }
        val steps = OrbitRecall.Summarized(read, null, 10, null)
        assertNull(steps.putBack(listOf(system, summary("s"), reply), of("third")))
        assertEquals(read + reply + next, steps.putBack(listOf(system, summary("s"), reply, next), of("first"))?.first)
        // The request the summary took in also follows it, alone or with what was sent right after.
        val whole = OrbitRecall.Summarized(read, user("[2] second"), 10, null)
        fun after(text: String) = whole.putBack(listOf(system, summary("s"), user(text), reply), of("first"))?.first
        assertEquals(read + reply, after("[2] second"))
        assertEquals(read + user("[3] third") + reply, after("[2] second\n[3] third"))
        assertEquals(read + user("[3] third") + reply, after("[3] third"))
        // Summarized once more with both in one turn, and that one kept: neither comes back twice.
        val again = OrbitRecall.Summarized(listOf(system, summary("s"), user("[2] second\n[3] third")), user("[2] second\n[3] third"), 20, whole)
        assertEquals(read + user("[3] third") + reply,
            again.putBack(listOf(system, summary("t"), user("[2] second\n[3] third"), reply), of("first"))?.first)
    }

    @Test fun onlyTheSummariesThatReadTheMessageGoAndEachIsHeldForItsOwnTime() {
        fun turn(kind: PromptTurnKind, text: String) = PromptTurn(kind, text)
        val first = listOf(turn(PromptTurnKind.USER, "one"), turn(PromptTurnKind.ASSISTANT, "a"))
        val between = listOf(turn(PromptTurnKind.USER, "two"), turn(PromptTurnKind.ASSISTANT, "b"))
        val earlier = OrbitRecall.Summarized(first, null, 10, null)
        val later = OrbitRecall.Summarized(listOf(turn(PromptTurnKind.SUMMARY, "s1")) + between, null, 20, earlier)
        val request = listOf(turn(PromptTurnKind.SUMMARY, "s2"), turn(PromptTurnKind.ASSISTANT, "c"))
        fun of(word: String) = { turns: List<PromptTurn> -> turns.any { it.content == word } }
        val both = later.putBack(request, of("one"))!!
        assertEquals(first + between + request.last(), both.first)
        assertNull(both.second)
        val one = later.putBack(request, of("two"))!!
        assertEquals(listOf(turn(PromptTurnKind.SUMMARY, "s1")) + between + request.last(), one.first)
        assertSame(earlier, one.second)
        assertSame(later, later.since(10))
        assertNull(later.since(15)!!.putBack(request, of("one")))
        assertNull(later.since(21))
    }

    @Test fun editingAgainBringsBackTheWordsTheFilesAndTheQuote() {
        val picture = File(context.cacheDir, "picture.png").apply { writeText("x") }
        fun tag(path: String) = AIMessageManager.buildOnDemandImageAttachmentTag(
            AttachmentInfo(path, "picture.png", "image/png", 1),
            context.getString(R.string.ai_message_image_attached_on_demand_notice))
        val content = "look at\nthis ${tag(picture.absolutePath)} ${tag(File(context.cacheDir, "deleted.png").absolutePath)} " +
            "<workspace_attachment>state</workspace_attachment> " +
            "<reply_to sender=\"Orbit\" timestamp=\"42\">${context.getString(R.string.ai_message_replying_to_previous)}\"earlier words\"</reply_to>"
        val draft = OrbitRecall.draftOf(context, ChatMessage("user", content, 50))
        assertEquals("look at\nthis", draft.text)
        assertEquals(listOf(picture.absolutePath), draft.attachments.map { it.filePath })
        assertEquals("", draft.attachments.single().content)
        assertEquals("ai", draft.reply?.sender)
        assertEquals(42L, draft.reply?.timestamp)
        assertEquals("earlier words", draft.reply?.content)
    }

    @Test fun aTitleGoesOnceWithTheMessageItWasMadeFrom() {
        OrbitRecall.titled(chat, 7, "secret plan")
        assertNull(OrbitRecall.takeTitle(chat, 8))
        assertEquals("secret plan", OrbitRecall.takeTitle(chat, 7))
        assertNull(OrbitRecall.takeTitle(chat, 7))
    }
}

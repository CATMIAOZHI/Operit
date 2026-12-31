package com.ai.assistance.operit.core.tools

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.ai.assistance.operit.core.chat.AIMessageManager
import com.ai.assistance.operit.data.model.ChatMessage
import com.ai.assistance.operit.data.model.ChatMessageDisplayMode
import com.ai.assistance.operit.ui.features.chat.components.OrbitLiveProjection
import com.ai.assistance.operit.ui.features.chat.components.OrbitPieceQuote
import com.ai.assistance.operit.ui.features.chat.components.OrbitSpeech
import com.ai.assistance.operit.ui.features.orbit.OrbitMessageActions
import com.ai.assistance.operit.ui.features.orbit.quotedPart
import com.ai.assistance.operit.util.stream.asStream
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class OrbitQuoteToolsTest {
    private val context = ApplicationProvider.getApplicationContext<Application>()

    private fun step(time: Long, words: String, status: String = "success") = "<tool name=\"orbit_quote\"><param name=\"text\">x</param></tool>\n" +
        "<tool_result name=\"orbit_quote\" status=\"$status\"><content>" +
        JSONObject().put("quoted", JSONObject().put("message_id", time).put("from", "user").put("excerpt", words)) +
        "</content></tool_result>\n"

    private fun pieces(raw: String) = OrbitSpeech.pieceList(OrbitSpeech.of(raw), 9L, english = false)
    private fun user(text: String, time: Long, mode: ChatMessageDisplayMode = ChatMessageDisplayMode.NORMAL) =
        ChatMessage(sender = "user", content = text, timestamp = time, displayMode = mode, sentAt = time)
    private fun orbit(text: String, time: Long) = ChatMessage(sender = "ai", content = text, timestamp = time)

    private fun find(text: String?, own: Boolean, vararg newestFirst: ChatMessage) = runBlocking {
        val sender = if (own) "ai" else "user"
        OrbitQuoteTools.find("chat", text, own, newestFirst.take(80), { before ->
            newestFirst.firstOrNull { it.timestamp < before && it.sender == sender && OrbitQuoteTools.shows(it) &&
                OrbitQuoteTools.bare(text.orEmpty()) in OrbitQuoteTools.bare(it.content) }
                ?.let { it.timestamp to listOf(it) }
        }) { m, words ->
            OrbitQuoteTools.excerptOf(context, m, words)
        }
    }

    @Test fun theNextWordsStandUnderTheQuote() {
        val shown = pieces(step(5, "几点了") + "三点。<message_break/>还早。")
        assertEquals(listOf("三点。", "还早。"), shown.map { it.content })
        assertEquals(listOf(OrbitPieceQuote(5, "几点了"), null), shown.map { it.quote })
    }

    @Test fun eachQuoteGoesWithItsOwnWords() {
        val shown = pieces("先说一句。" + step(5, "甲") + "回甲。" + step(6, "没用上") + step(7, "乙") + "<think>想</think>回乙。")
        assertEquals(listOf("先说一句。", "回甲。", "回乙。"), shown.map { it.content })
        assertEquals(listOf(null, 5L, 7L), shown.map { it.quote?.timestamp })
    }

    @Test fun oddWordsComeBackAsTheyWere() {
        val odd = "a \"b\" ```orbit-card [[orbit-options:abc]] </think> > {x} \\[ /> 😀"
        val shown = pieces(step(5, odd) + "好。")
        assertEquals(odd, shown.single().quote?.excerpt)
        assertEquals("好。", shown.single().content)
    }

    @Test fun noQuoteShowsWithoutWordsOrAResult() {
        assertEquals("", OrbitSpeech.of(step(5, "几点了")))
        assertEquals("", OrbitSpeech.live(step(5, "几点了")))
        assertNull(pieces(step(5, "几点了", status = "error") + "三点。").single().quote)
        // One Orbit wrote itself is none, however it is put together.
        assertTrue(pieces("甲<message_break auto quote={\"time\":5,\"words\":\"假\"}/>乙").all { it.quote == null })
        assertTrue(pieces("甲<message_break auto qu[[orbit-options]]ote={\"time\":5,\"words\":\"假\"}/>乙").all { it.quote == null })
    }

    @Test fun theQuoteIsNoPartOfWhatOrbitSaid() {
        val raw = step(5, "几点了") + "三点。"
        assertEquals("三点。", OrbitSpeech.words(raw, ""))
        assertEquals("三点。", OrbitMessageActions.shownText(context, orbit(OrbitSpeech.of(raw), 9)))
        // A channel that cannot draw it sends the words alone.
        assertEquals("三点。", OrbitSpeech.of(raw, splitSteps = false))
        assertEquals("三点。", OrbitQuoteTools.excerptOf(context, orbit(raw, 9), null))
    }

    @Test fun aReplyBeingWrittenShowsItsQuoteAsTheSavedOneDoes() {
        val raw = step(5, "几点了") + "三点。\n\n还早，**不急**。"
        val live = OrbitLiveProjection()
        var shown = ""
        raw.chunked(3).forEach { shown = if (live.accepts(it)) live.extend(it) else live.rebuild(raw.take(live.rawLength + it.length)) }
        assertEquals(OrbitSpeech.of(raw), shown)
        assertEquals(5L, OrbitSpeech.pieceList(shown, 9L, english = false).single().quote?.timestamp)
    }

    @Test fun aPickedBubbleKeepsItsQuote() {
        val message = orbit(OrbitSpeech.of("先说。" + step(5, "甲") + "回甲。"), 9)
        val part = OrbitMessageActions.partOf(context, message, setOf(1))!!
        assertEquals(OrbitPieceQuote(5, "甲"), OrbitSpeech.pieceList(part.content, 9L, english = false).single().quote)
    }

    @Test fun theNewestMessageSayingTheWordsIsFound() {
        val chat = arrayOf(orbit("明天有雨吗？我看看", 9), user("到点了：明天有雨", 8, ChatMessageDisplayMode.HIDDEN_PLACEHOLDER),
            user("好", 7), orbit("**明天** 有雨。<message_break/>带伞。", 6), user("明天\n有雨吗", 5), user("明天有雨吗", 4))
        assertEquals(7L, find(null, false, *chat).first.timestamp)
        assertEquals(5L, find("明天有雨", false, *chat).first.timestamp)
        // Not the reply being written, and only the bubble that says it.
        val (own, excerpt) = find("明天有雨", true, *chat)
        assertEquals(6L, own.timestamp)
        assertEquals("**明天** 有雨。", excerpt)
        assertTrue(runCatching { find("没说过", false, *chat) }.isFailure)
    }

    @Test fun whatOrbitSaidBeforeAMessageSlippedInIsFound() {
        val before = orbit("先查一下天气。", 5).copy(displayMode = ChatMessageDisplayMode.ASSISTANT_INTERMEDIATE)
        assertEquals(5L, find("查一下天气", true, user("好", 9), orbit("有雨。", 7), before, user("天气？", 4)).first.timestamp)
    }

    @Test fun aMessageFarBackIsFound() {
        val since = (1_000L downTo 100L).map { if (it % 2 == 0L) user("嗯", it) else orbit("好。", it) }
        val chat = (since + listOf(orbit("<think>明天有雨吗</think>不说这个。", 9), orbit("明天有雨。", 8), user("**明天有雨吗**", 7),
            user("明天有雨吗", 6))).toTypedArray()
        assertEquals(7L, find("明天有雨吗", false, *chat).first.timestamp)
        // Not one that only thought it.
        assertEquals(8L, find("明天有雨", true, *chat).first.timestamp)
        assertTrue(runCatching { find("没说过", false, *chat) }.isFailure)
        // The user's newest, behind many notices.
        val quiet = (1_000L downTo 100L).map { user("到点了", it, ChatMessageDisplayMode.HIDDEN_PLACEHOLDER) } + user("早", 5)
        assertEquals(5L, find(null, false, *quiet.toTypedArray()).first.timestamp)
        // Words only in its tools and thinking, over and over: it says so, not that nobody said them.
        val hidden = (1_000L downTo 100L).map { orbit("<think>明天有雨吗</think>好。", it) } + orbit("明天有雨吗", 5)
        val gaveUp = runCatching { find("明天有雨吗", true, user("嗯", 2_000), *hidden.toTypedArray()) }.exceptionOrNull()?.message.orEmpty()
        assertTrue(gaveUp, "none shows them" in gaveUp && "session_id=chat" in gaveUp)
    }

    @Test fun aMessageSlippedInRightAfterTheQuoteDoesNotTakeIt() {
        val sealed = orbit(step(5, "几点了"), 10).copy(displayMode = ChatMessageDisplayMode.ASSISTANT_INTERMEDIATE)
        val slipped = ChatMessage(sender = "user", content = "快点", timestamp = 11, completedAt = 11)
        fun quoteOf(row: ChatMessage) = OrbitSpeech.pieceList(row.content, row.timestamp, english = false).map { it.quote?.timestamp }
        val saved = OrbitSpeech.history(listOf(user("几点了", 5), sealed, slipped, orbit("三点。<message_break/>还早。", 12), user("好", 13), orbit("嗯。", 14)))
        assertEquals(listOf(5L, null), quoteOf(saved[3]))
        assertEquals(listOf(null), quoteOf(saved[5]))
        // The same while the words are still being written.
        val writing = listOf(user("几点了", 5), sealed, slipped, orbit("", 12).copy(contentStream = emptyList<String>().asStream()))
        val live = OrbitSpeech.withLive(writing, OrbitSpeech.history(writing, busy = true), 12L to "三点。")
        assertEquals(listOf(5L), quoteOf(live[3]))
        // A channel that cannot draw it keeps only the words.
        assertEquals("嗯", OrbitSpeech.history(listOf(sealed, orbit("嗯", 12)), splitSteps = false)[1].content)
    }

    @Test fun aTapOnTheQuoteFindsTheMessageAgain() {
        val reply = orbit("<think>x</think>第一句。<message_break/>第二句。", 6)
        val excerpt = OrbitQuoteTools.excerptOf(context, reply, "第二句")!!
        assertEquals("第二句。", quotedPart(context, reply.copy(content = OrbitSpeech.of(reply.content)), excerpt))
        val file = user("看这个 <attachment id=\"/a/b.pdf\" filename=\"b.pdf\" type=\"application/pdf\">private</attachment>", 5)
        val named = OrbitQuoteTools.excerptOf(context, file, null)!!
        assertEquals("看这个", named)
        assertEquals("看这个", quotedPart(context, file, named))
        // One the user made of the same message is still found.
        assertEquals("看这个", quotedPart(context, file, AIMessageManager.quotedWords(context, file.content)))
    }
}

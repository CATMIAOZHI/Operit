package com.ai.assistance.operit.ui.features.orbit

import android.app.Application
import androidx.test.core.app.ApplicationProvider
import com.ai.assistance.operit.core.chat.AIMessageManager
import com.ai.assistance.operit.data.model.ChatMessage
import com.ai.assistance.operit.ui.features.chat.components.OrbitSpeech
import com.ai.assistance.operit.ui.features.chat.components.buildOrbitReplyTarget
import com.ai.assistance.operit.util.QuoteExcerpt
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class OrbitQuotedPartTest {
    private val context = ApplicationProvider.getApplicationContext<Application>()

    private fun reply(content: String) = ChatMessage(sender = "ai", content = OrbitSpeech.of(content), timestamp = 5L)

    /** What the sent message keeps of [message], or of its bubble at [bubble]. */
    private fun excerpt(message: ChatMessage, bubble: Int? = null): String = AIMessageManager.quotedWords(context,
        buildOrbitReplyTarget(context, message, orbitLook = true, piece = bubble?.let { OrbitMessageActions.bubbles(context, message)[it] }).content)

    @Test
    fun aLongMessageIsFoundWholeByItsCutQuote() {
        val words = (1..80).joinToString("\n\n") { "Line $it of a **long** answer." }
        val message = reply("<think>private</think>$words")
        val quote = excerpt(message)
        assertTrue(QuoteExcerpt.isCut(quote))
        assertEquals(words, quotedPart(context, message, quote))
    }

    @Test
    fun aQuotedBubbleIsNotTheWholeReply() {
        val message = reply("First thing.\n<message_break/>\nSecond \"thing\".")
        assertEquals("Second \"thing\".", quotedPart(context, message, excerpt(message, bubble = 1)))
    }

    @Test
    fun theUsersOwnWordsAreFoundWithoutWhatTheyQuoted() {
        val message = ChatMessage(sender = "user", content = "<reply_to sender=\"Orbit\" timestamp=\"1\">Quoted: \"old\"</reply_to>My answer", timestamp = 6L)
        assertEquals("My answer", quotedPart(context, message, excerpt(message)))
    }

    @Test
    fun aMessageThatChangedIsNotTakenForTheQuote() {
        val quote = excerpt(reply("Before."))
        assertNull(quotedPart(context, reply("After."), quote))
        assertFalse(QuoteExcerpt.isCut(quote))
    }
}

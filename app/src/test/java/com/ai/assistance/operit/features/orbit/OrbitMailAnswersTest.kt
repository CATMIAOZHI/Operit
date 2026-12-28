package com.ai.assistance.operit.features.orbit

import android.app.Application
import com.ai.assistance.operit.features.orbit.OrbitMailAssist.Ask.SUMMARY
import com.ai.assistance.operit.features.orbit.OrbitMailAssist.Ask.TRANSLATE
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import javax.crypto.KeyGenerator

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [34], application = Application::class)
class OrbitMailAnswersTest {
    @get:Rule val folder = TemporaryFolder()
    private val key = KeyGenerator.getInstance("AES").apply { init(256) }.generateKey()
    private val stored by lazy { File(folder.root, "answers.bin") }
    private var boxes: Set<String>? = setOf("a", "b")

    /** As the app has it after a start. */
    private fun answers() = OrbitMailAnswers({ OrbitSecretFile(stored, OrbitMailAnswers.MAX_BYTES) { key } }, { boxes })

    private fun mail(text: String = "text", box: String = "a", id: String = "1", date: Long = 1L, file: String? = null) =
        OrbitMailContent(id, box, "A <a@example.com>", "me@example.com", "", "", "Hi", date, false, text, null, false,
            listOfNotNull(file?.let { OrbitMailAttachment(1, it, "application/pdf", 1L) }), "", "")

    @Test
    fun anAnswerIsThereAgainAfterARestart(): Unit = runBlocking {
        val first = answers()
        assertNull(first.find(mail(), SUMMARY, false))
        first.keep(mail(), SUMMARY, false, "short words")
        first.keep(mail(), TRANSLATE, false, "other words")
        first.keep(mail(), SUMMARY, false, "newer words")
        assertFalse("words" in stored.readText(Charsets.ISO_8859_1))
        listOf(first, answers()).forEach {
            assertEquals("newer words", it.find(mail(), SUMMARY, false))
            assertEquals("other words", it.find(mail(), TRANSLATE, false))
        }
    }

    @Test
    fun itBelongsToTheMailAndNotToItsNumber(): Unit = runBlocking {
        val answers = answers()
        answers.keep(mail(id = "inbox-7"), SUMMARY, false, "words")
        // Archived, the same mail has another number.
        assertEquals("words", answers.find(mail(id = "archive-3"), SUMMARY, false))
        // Another mail under the same number, another day's mail that reads the same, and another language.
        assertNull(answers.find(mail("something else", id = "inbox-7"), SUMMARY, false))
        assertNull(answers.find(mail(date = 2L), SUMMARY, false))
        assertNull(answers.find(mail(file = "bill.pdf"), SUMMARY, false))
        assertNull(answers.find(mail(), SUMMARY, true))
        assertNull(answers.find(mail(box = "b"), SUMMARY, false))
    }

    @Test
    fun aDisconnectedMailboxLeavesNothing(): Unit = runBlocking {
        val answers = answers()
        answers.keep(mail(box = "a"), SUMMARY, false, "of a")
        answers.keep(mail(box = "b"), SUMMARY, false, "of b")
        answers.forgetBox("a")
        // One that was still being written.
        answers.keep(mail(box = "a"), TRANSLATE, false, "late")
        listOf(answers, answers()).forEach {
            assertNull(it.find(mail(box = "a"), SUMMARY, false))
            assertNull(it.find(mail(box = "a"), TRANSLATE, false))
            assertEquals("of b", it.find(mail(box = "b"), SUMMARY, false))
        }
        // Disconnected, but the app was closed before this was told: it goes with the next look.
        boxes = setOf("a")
        assertNull(answers().find(mail(box = "b"), SUMMARY, false))
        assertFalse(stored.exists())
    }

    @Test
    fun theOldestMakeWayForNewOnes(): Unit = runBlocking {
        val answers = answers()
        val long = "字".repeat(OrbitMailAnswers.MAX_CHARS / 4)
        (1..4).forEach { answers.keep(mail("mail $it"), TRANSLATE, false, long) }
        // Written anew, it is the newest.
        answers.keep(mail("mail 1"), TRANSLATE, false, long)
        answers.keep(mail("mail 5"), TRANSLATE, false, long)
        // One too long for all of the room leaves the others alone.
        answers.keep(mail("mail 6"), TRANSLATE, false, long.repeat(5))
        listOf(answers, answers()).forEach {
            assertNull(it.find(mail("mail 2"), TRANSLATE, false))
            listOf(1, 3, 4, 5).forEach { n -> assertEquals(long, it.find(mail("mail $n"), TRANSLATE, false)) }
        }
    }

    @Test
    fun aBrokenFileIsStartedOverAndADeletedOrbitWritesNothing(): Unit = runBlocking {
        stored.writeBytes(ByteArray(80) { 1 })
        val answers = answers()
        assertNull(answers.find(mail(), SUMMARY, false))
        answers.keep(mail(), SUMMARY, false, "words")
        assertTrue(stored.delete())
        answers.close()
        answers.keep(mail(), TRANSLATE, false, "late")
        assertFalse(stored.exists())
    }
}
